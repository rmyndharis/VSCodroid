package com.vscodroid.keyboard

import android.view.KeyEvent
import android.webkit.ValueCallback
import android.webkit.WebView
import com.vscodroid.util.Logger

/**
 * @param keyEventsFor how a character becomes key presses. Defaulted rather than
 * called directly so the routing can be exercised on the JVM: `KeyCharacterMap`
 * and `KeyEvent` are android.jar stubs that throw off a device.
 * @param navigationEventsFor how a [NAVIGATION_KEYS] entry becomes its press,
 * defaulted for the same reason.
 */
class KeyInjector(
    private val webView: WebView,
    private val keyEventsFor: (String) -> List<KeyEvent>? = ::virtualKeyboardEvents,
    private val navigationEventsFor: (keyCode: Int, scanCode: Int, metaState: Int) -> List<KeyEvent> =
        ::navigationKeyEvents,
) {
    private val tag = "KeyInjector"

    /**
     * Delivers one press of [key], by whichever of the three routes it needs.
     *
     * A character is typed as a real key press, because a synthetic DOM event
     * performs no default action and inserts nothing; [isTextEntry] says which
     * presses those are. A key in [NAVIGATION_KEYS] is pressed for real too,
     * with any latched modifier as its meta state. Everything else, and any
     * character held with Ctrl, Alt or Meta, is announced as a DOM event,
     * because that is what the workbench resolves its bindings from;
     * [NAVIGATION_KEYS] says why the trackpad's Up and Down, Tab and Escape
     * stay there. Either way the modifiers a press carried come up after it,
     * on the same route ([modifierReleases] says why).
     *
     * [toWorkbench] is for a key that is a shortcut for a workbench command, not
     * a key for whatever has focus. It is always announced, never typed or
     * pressed, and at the page's body instead of the focused element. The
     * workbench resolves a binding in the context of the element the event
     * lands on, and the terminal hands it only the commands on its skip list,
     * turning every other key, Ctrl+B and Ctrl+S among them, into input for the
     * shell. At the body no widget has a handler to take the key, and the
     * listener the workbench keeps on the window resolves it in its root
     * context wherever focus is. Read from the 1.139.1 workbench's terminal key
     * handler and keybinding service; not measured on a device.
     */
    fun injectKey(
        key: String,
        ctrlKey: Boolean = false,
        altKey: Boolean = false,
        shiftKey: Boolean = false,
        metaKey: Boolean = false,
        toWorkbench: Boolean = false
    ) {
        if (toWorkbench) {
            announceKeystroke(key, ctrlKey, altKey, shiftKey, metaKey, toWorkbench = true)
            return
        }
        // A latched Shift changes WHICH character is typed, not whether it is
        // typed. The row offers no other route to `?`, `+`, `}` and the rest,
        // so resolving it here is what makes those reachable at all.
        val typed = if (shiftKey) KeyMapping.shiftedForm(key) ?: key else key
        if (isTextEntry(typed, ctrlKey, altKey, metaKey) && typeCharacter(typed)) return
        NAVIGATION_KEYS[key]?.let { (keyCode, scanCode) ->
            val metaState = navigationMetaState(ctrlKey, altKey, shiftKey, metaKey)
            if (press(key, navigationEventsFor(keyCode, scanCode, metaState))) return
        }
        announceKeystroke(key, ctrlKey, altKey, shiftKey, metaKey)
    }

    /**
     * Types [key] through the WebView's own key handling. False when the layout
     * has no press for it, which leaves the caller to fall back.
     *
     * Read that fallback for what it is. The path it falls back to is the one
     * that inserts nothing, which is the whole defect this routing exists to
     * fix, so for such a character nothing is recovered: the press is preserved
     * as a keystroke the page can see and the text still does not arrive.
     * Swallowing the key would be worse, which is why it stays, but "fell back"
     * must not be read as "handled".
     *
     * The [Logger.w] below is the only signal that a key on the row cannot type
     * on the layout in force, and it is deliberately a warning rather than a
     * debug line: `Logger.d` is gated on a debuggable build, so on the builds
     * users run it would say nothing at all. On the US layout this is expected
     * to be no keys, and "expected to be none" on a layout nobody here chose is
     * exactly the claim worth instrumenting rather than assuming.
     */
    private fun typeCharacter(key: String): Boolean {
        val events = keyEventsFor(key)
        if (events.isNullOrEmpty()) {
            Logger.w(tag, "no press types '$key' on the virtual keyboard layout")
            return false
        }
        return press(key, events)
    }

    /**
     * Dispatches [events] at the WebView, false when the view refused one.
     *
     * True means the WebView took the events, not that the page acted on them:
     * while the soft keyboard is connected, the WebView queues a key event
     * behind the keyboard's own input and answers true whatever happens next.
     */
    private fun press(key: String, events: List<KeyEvent>): Boolean {
        var handled = true
        for (event in events) handled = webView.dispatchKeyEvent(event) && handled
        if (!handled) {
            // The view refused the press: the renderer is being rebuilt after a
            // crash, or the WebView is detached mid folder switch. Reporting
            // success here would swallow the key entirely, so say so and let the
            // caller fall back to the path that at least reaches the page.
            Logger.w(tag, "the WebView refused the press for '$key'")
            return false
        }
        Logger.d(tag, "pressed key=$key presses=${events.size}")
        return true
    }

    private fun announceKeystroke(
        key: String,
        ctrlKey: Boolean,
        altKey: Boolean,
        shiftKey: Boolean,
        metaKey: Boolean,
        toWorkbench: Boolean = false
    ) {
        val keyDef = KeyMapping.getKeyDefOrLetter(key)
        // Quoted by [KeyMapping.jsQuote], which is the table's own escaper and
        // the only one in this package that is correct.
        //
        // What was here escaped `'` and `"` and left `\` alone, which is exactly
        // the character the table holds as a key. For the `\` entry it rendered
        // `key: '\',` : the backslash escapes the closing quote, the string
        // runs on into the rest of the object, and the whole injected IIFE is a
        // SyntaxError. `evaluateJavascript` reports a parse failure to a null
        // callback, so the key did nothing at all and did it silently. It is
        // reachable: the `/` key offers `\` as its long-press alternate.
        //
        // jsQuote emits a double-quoted literal, so these are no longer wrapped
        // in quotes here; doing both would produce a quoted quote.
        val jsKey = KeyMapping.jsQuote(keyDef.key)
        val jsCode = KeyMapping.jsQuote(keyDef.code)
        // Force shiftKey=true for characters that require Shift on a physical keyboard
        val effectiveShift = shiftKey || keyDef.requiresShift
        // Where the keystroke lands. See injectKey for the one case that is not
        // the focused element.
        val dispatchAt = if (toWorkbench) "document.body" else "document.activeElement || document.body"
        // VS Code's CoreEditingCommands.Undo checks document.activeElement before
        // falling back to the active code editor: while a terminal's hidden
        // textarea.xterm-helper-textarea or another workbench input is focused,
        // dispatching Ctrl+Z on document.body still runs execCommand('undo') on
        // that box and consumes the command. Blurring a non-editor activeElement
        // when a visible Monaco editor is open lets the fallback focus that
        // editor and undo its model, both on the first async activation and on
        // subsequent synchronous runs.
        val blurNonEditorForUndoJs = if (toWorkbench && key == "z" && ctrlKey && !altKey && !shiftKey && !metaKey) {
            """
                var active = document.activeElement;
                var inEditorText = active && active.closest &&
                    active.closest('.monaco-editor') && !active.closest('.find-widget');
                var hasVisibleEditor = Array.prototype.some.call(
                    document.querySelectorAll('.editor-instance .monaco-editor'),
                    function(el) { return el.offsetParent !== null; }
                );
                if (active && active !== document.body && !inEditorText &&
                    hasVisibleEditor && typeof active.blur === 'function') {
                    active.blur();
                }
            """.trimIndent()
        } else {
            ""
        }

        val js = """
            (function() {
                $RELEASE_MODIFIERS_JS
                $blurNonEditorForUndoJs
                var target = $dispatchAt;
                var eventInit = {
                    key: ${jsKey},
                    code: ${jsCode},
                    keyCode: ${keyDef.keyCode},
                    which: ${keyDef.keyCode},
                    ctrlKey: ${ctrlKey},
                    altKey: ${altKey},
                    shiftKey: ${effectiveShift},
                    metaKey: ${metaKey},
                    bubbles: true,
                    cancelable: true,
                    composed: true
                };
                target.dispatchEvent(new KeyboardEvent('keydown', eventInit));
                target.dispatchEvent(new KeyboardEvent('keyup', eventInit));
                releaseModifiers(target, eventInit);
                return target === document.body ? 'body' : (target.tagName || 'unknown');
            })();
        """.trimIndent()

        // The callback is attached only where something reads it. Passing one
        // makes the renderer serialize the script's return value back across
        // the process boundary, and the body below is `Logger.d`, which does
        // nothing on a build that is not debuggable. The trackpad is what makes
        // that matter: its Up and Down are announced, so every one comes through
        // here, and one MOVE delta in the fast gear pays out several arrows,
        // each of which was buying a round trip to discard the answer.
        //
        // The script itself is still one per arrow, and knowingly so. The
        // trackpad invokes its callback once per direction, so a MOVE that pays
        // out three builds and posts three of these. Collapsing them needs a
        // second entry point taking a list and an IIFE that loops, which is a
        // shape the text-entry routing above does not generalise to, and the
        // remaining cost is a one-way post with no reply to wait for. It is
        // worth doing when a fast flick is measured and this is what it costs,
        // not before.
        val report = if (Logger.debugEnabled) {
            ValueCallback<String> { target ->
                // What this can honestly report is where the event went, not
                // what the page did with it: a synthetic KeyboardEvent runs the
                // workbench's bindings and performs no default action, so "it
                // was delivered" and "something happened" are different claims
                // and only the first is observable from here. The line this
                // replaced said "Injected key={" for a press that inserted
                // nothing, on every tap, for as long as that key had been
                // broken.
                Logger.d(tag, "sent key=$key to $target ctrl=$ctrlKey alt=$altKey shift=$effectiveShift")
            }
        } else {
            null
        }
        webView.evaluateJavascript(js, report)
    }


    /**
     * Installs a JS `beforeinput` listener that intercepts soft keyboard text input
     * when ExtraKeyRow modifiers (Ctrl/Alt) are active. Instead of inserting text,
     * it dispatches modified KeyboardEvents so VS Code shortcuts work, then a keyup
     * for each modifier the chord carried ([modifierReleases] says why).
     *
     * It also stops, at the window, every keyup of a modifier whose key this page
     * did not see go down, paired by `code` so that each of two Shifts held at
     * once counts. That is what the row's releases look like, from a chord here
     * or from a real press. A keyboard's release follows its own keydown and goes
     * on, in an extension webview too: the webview's frame passes a modifier's
     * keydown and keyup to the workbench, which dispatches them again on this
     * window. A key that went down in another window, or in a frame that passes
     * nothing on, such as the page Simple Browser nests in its webview, has its
     * release stopped, and a key released there after going down here lets one
     * later release from the row through. The workbench reads which modifiers
     * are held from capture listeners on the window, so those still hear it. A
     * quick pick opened with quick navigate, as Ctrl+Tab's is, does not: it
     * accepts on a modifier's keyup in its own container. Opened in the Command
     * Palette it keeps the palette's input box, and with it the focus, the
     * keyboard and the key row, so a Ctrl+Tab from the row is typed inside that
     * container and its release would open the highlighted editor at once
     * instead of leaving the list for the next Ctrl+Tab to move down. Opened
     * from a file it focuses its list instead, and the keyboard goes down and
     * takes the row with it: Chromium hides the keyboard whenever focus leaves
     * an editable element.
     *
     * The listener resolves each character through [KeyMapping]'s table, serialized in
     * here as a lookup object, so it answers from the same definitions [injectKey] uses
     * for the key row. Deriving the fields from the character instead only works for
     * letters and digits, where the character's own code point happens to equal the
     * keyCode; for punctuation the two differ and VS Code matches no binding.
     *
     * A Shift held on its own is not intercepted but is spent: the page keeps the
     * character it was about to insert, and the flag is cleared, so a latch cannot
     * carry over into a key the user taps minutes later. A Ctrl or Alt that meets
     * input this listener has no chord for, a paste, a composition update in a
     * text box that adds more or other than one character, or a composition on
     * the EditContext path that the swap below does not catch, is spent the same
     * way and for the same reason.
     *
     * Backspace, Delete and Enter reach the page from here rather than from the key
     * row, because a soft keyboard reports all three as an edit and not as a key,
     * and no page of the row carries one. They are listed in `COMMANDS` below.
     *
     * A keyboard that composes, as Gboard 12.4 composes every word, reports each
     * letter in a text box as `insertCompositionText`, which cannot be cancelled:
     * the letter is the box's before anything here can refuse it. So when such an
     * edit adds one character with a key to the composition, in a focused `input`
     * or `textarea`, the terminal's included, its `beforeinput` and `input` are
     * kept from the box's own listeners, and in the next task the box gets back
     * the text and selection it had before the character, unless something
     * changed them in between. Putting the text back ends the composition with no
     * `compositionend`: Blink's composition range goes with the text it covered,
     * and the keyboard's next edit starts a new composition (read in Blink, and
     * measured below). Then the character comes back to this listener as the
     * `insertText` a keyboard that commits would have sent, which makes the
     * chord. The character still reaches the box's listeners in its
     * `compositionupdate`, and a box that reads its text only once a composition
     * is over, as the action list's filter and the find widget of the terminal,
     * webviews and chat do, reads it when the keyboard's next one ends.
     *
     * The terminal's textarea alone is first blurred and focused again, which is
     * Blink's own end of a composition, with the `compositionend` the terminal
     * sends what it composed on. A chord the terminal hands to the workbench
     * never reaches its composition handling, so without the blur the word typed
     * before such a chord would stay unsent. It sends the word in a zero timeout,
     * reading it back from its textarea, which empties itself on blur (read from
     * the shipped xterm). So the text goes back after the blur, and only if
     * nothing changed it in between, and the chord waits for that read, as every
     * letter's chord there does (below), so the word reaches the shell first.
     * Quick Open, which the terminal hands on, focuses its own box before the
     * chord's keydown is over, so a chord sent in the blur's task would empty the
     * textarea before the read. That is read from the shipped workbench, and a
     * composed chord sent without the wait was not tried.
     * Quick Open does not stay open there: the chord's keyup goes to the
     * textarea, as its keydown did, and the terminal lets it through, since with
     * Quick Open showing Ctrl+P resolves to a command it does not keep from the
     * shell, and takes the focus back, so Quick Open closes again at once, as it
     * does for any Ctrl+P from the row in the terminal (read from the shipped
     * xterm and workbench, and measured below). The blur costs this: a terminal
     * program that asked to hear focus changes hears focus go and come back.
     * Anywhere else it costs more, which is why no other box gets it. The debug
     * view's inline boxes, for a watch expression, a value, or a breakpoint's
     * name or condition, the terminal tab rename box and the Ports view's commit
     * what they hold when they lose the focus, the letter included, and most of
     * them close; the quick input forgets which element to give the focus back to
     * when it closes; and a box that reads its text on `compositionend` reads the
     * letter.
     *
     * Measured on an API 33 emulator with WebView 153 and Gboard 12.4, while every
     * box's chord still waited a task after its text was put back, as only the
     * terminal's does now: in the Search view's box Ctrl, held past the long-press
     * delay or tapped, then `p` opened Quick Open and left the box empty, and over
     * an underlined `fo` left `fo`, which got the focus back when Quick Open
     * closed; Ctrl then `a` over `fo` selected it, and the next letter replaced it;
     * and no `compositionend` reached the box. In a watch expression box Ctrl then
     * `a` over an underlined `foo` selected it with the box still open, and Esc
     * closed it with nothing added, where a blur and a refocus of the same box
     * committed `foo` and closed it. In the terminal Ctrl then `c` stopped a
     * running `cat`, over an underlined `ab` gave `ab^C`, and Ctrl then `p` over an
     * underlined `ab` left `ab` at the prompt, Quick Open taking the focus in the
     * chord's keydown and the terminal taking it back on its keyup. Before, the
     * letter joined the word and the latch was spent. The editor's own textarea
     * host, which reads compositions itself, is left as it was, and so is an
     * `input` with no selection API, such as an email box, whose selection could
     * not be put back: each keeps the letter, and the latch is spent.
     *
     * A keyboard that commits, as Gboard 18 commits every letter, meets a read of
     * the terminal's textarea too. Its keydown of key code 229 comes before the
     * letter, and on it the terminal keeps the textarea's text and, in a zero
     * timeout, reads it back and sends what changed, a delete if the text got
     * shorter (read from the shipped xterm). A chord sent from the letter's
     * `beforeinput` that takes the focus, as Quick Open's does, emptied the
     * textarea before that read, and the shell lost the last letter typed:
     * measured on an API 36 emulator with WebView 153 and Gboard 18.4.1, `ab` at
     * the prompt, then Ctrl and `p`, left `a`, where Ctrl and `c`, which leave the
     * focus there, gave `ab^C`. So in the terminal the chord of an `insertText` is
     * sent a task later, after that read, which finds the text as it was, the
     * letter being cancelled. The same task is the wait a composed letter's chord
     * needs there, after the read its blur started. For a letter a keyboard
     * commits the wait is read from the shipped xterm and was not measured on a
     * device.
     *
     * This is live on both edit paths, not only the legacy one, but not for
     * everything on the EditContext path. The workbench uses `NativeEditContext`
     * wherever `globalThis.EditContext` exists, and an element with an
     * `EditContext` attached still receives the `beforeinput` of an edit a key
     * press makes, such as Enter's `insertParagraph`, which the workbench's own
     * `NativeEditContext` reads to type the newline. Text a keyboard composes or
     * commits does not reach the element as a `beforeinput`: Chromium reports it
     * to the `EditContext` object, as `textupdate` beside the composition and
     * format events, and the element gets only the keydown and keyup of key code
     * 229. So on that path a letter the soft keyboard types becomes a chord only
     * through the swap described below.
     *
     * Three inputs reach the page with no `beforeinput` at all. Two get a hook of
     * their own below so the latch is still spent: a composition on the
     * EditContext path, and typing inside a frame, which no event in this
     * document can see: a latch standing when focus goes into a frame is spent at
     * that blur, and one set while a frame has focus is spent when focus comes
     * back. The third, a letter committed outright on the EditContext
     * path, as Gboard 18 commits one, is taken by the same swap while Ctrl or Alt
     * is latched; without it the letter is typed and the latch stays on for the
     * next key. A lone Shift has no swap, so a `textupdate` that carries text
     * spends it. Measured on an API
     * 36 emulator with WebView 153 and Gboard 18.4.1, before the swap: Ctrl
     * latched, then `p` gave a keydown 229, a `textupdate` and a keyup, and no
     * `beforeinput`, and `p` was typed with Ctrl still lit. A fourth is the soft
     * keyboard's Enter when a keybinding accepts it.
     * `MainActivity.injectComposingEnter` spends a lone Shift on the Enter whose
     * empty `code` it fills and on a trusted plain Enter with a `code`, without
     * applying that latch to either event.
     *
     * Spending is all the composition hook can do, and a keyboard that composes
     * every word made the latch useless: Gboard 12.4 types each letter on the
     * EditContext path as a composition, which the editor types before this
     * script hears of it, so Ctrl then `p` typed `p` and opened nothing, and over
     * an underlined word the letter joined the word and Ctrl stayed latched for
     * the next key. So while Ctrl or Alt is latched, the focused EditContext host
     * is lent an empty EditContext of this script's own, which takes the next
     * character; the editor's is given back, and the character goes to the
     * `beforeinput` listener as the event it never got, which sends its chord
     * through the same table and spends the latch. A word still composing is
     * ended first and stays as typed. Measured on an API 33 emulator with Gboard
     * 12.4, with the swap installed over DevTools: Ctrl then `p` opened Quick
     * Open with no `p` in the file, from an empty line and over an underlined
     * word. A letter a keyboard commits outright reaches the EditContext as a
     * `textupdate` too, so the empty one takes it the same way, and built in,
     * Gboard 12.4 on the same emulator committed the letter over the empty
     * EditContext rather than composing it.
     * A host that takes focus after the latch was set is lent one too, a task
     * after the focus change. Measured on an API 33 emulator with WebView 153 and
     * Gboard 12.4: Ctrl latched with focus in the Search box or in the terminal,
     * then a tap into the editor and `p`, opened Quick Open with no `p` in the
     * file; before, from the Search box, the editor took the `p` and the latch
     * was spent with no chord.
     * A Backspace finds nothing to delete in it, so Gboard sends that as a key
     * press, which the editor bound to a plain Backspace with the latch still
     * on; measured on the same emulator, Ctrl then Backspace deleted one
     * character and left Ctrl lit. The press is turned into the delete edit
     * the listener makes Ctrl+Backspace of. Once the chord has run and the
     * editor's EditContext is back, the host is blurred and focused again if
     * it still has focus, which restarts input: the keyboard keeps its own copy
     * of the text, the chord's letter stayed in it, and Gboard 12.4 on the same
     * emulator built its next word from that copy, so `ab`, Ctrl, `s` and `c`
     * left `ababsc`.
     * A commit containing several code units has no single-key chord. It
     * replaces the editor's current selection through its own EditContext,
     * then spends the latch and restarts input. A real `beforeinput` keeps its
     * ordinary insertion path instead.
     *
     * The same script guards Left and Right, the only arrows pressed for real,
     * at the edge of a text box. A real arrow turns WebView spatial navigation
     * on until the next touch on the page, and the trackpad is not on the page,
     * so it stays on while the user types. Under it, an arrow that leaves a
     * collapsed caret where it was, at the start or the end of the text, moves
     * focus to the nearest control instead. A control that takes no text drops
     * the soft keyboard and this row with it, and the Explorer's rename box
     * commits the half-typed name when it loses focus. Cancelling such a press
     * ends it where a desktop would.
     *
     * Spatial navigation ignores an arrow held with Ctrl, Shift or Meta, and a
     * selection that collapses has moved, so those are left alone. A number or
     * email box takes text but has no selection API, so its caret cannot be
     * read and every unmodified Left and Right there is cancelled, as the
     * announced arrow they replaced did nothing there either; Home, End and a
     * tap still move it. Alt is not ignored. Before Chromium 149, Blink on
     * Android has no command for Alt+Left or Alt+Right, so the press reaches
     * spatial navigation wherever the caret is, in a text box and on the
     * editor's EditContext host alike, and below 149, read from the user agent,
     * it is cancelled on both. From 149 they move to the start and end of the
     * line, which Blink counts as handled even where the caret already is, so
     * they are left to it. Home, End, PageUp and PageDown are not arrows, and
     * spatial navigation never moves focus for them.
     *
     * The press is decided on the box itself, after the box's own listeners,
     * and a key one of them already cancelled is left alone. A box whose own
     * handler or container stops the key's propagation, as the Problems,
     * Output, Debug Console and Comments filters and the chat model picker's
     * filter do, hides it from a listener on the window, and its default action
     * and spatial navigation run all the same. The listener that decides is
     * added to the box for that one key and removed by a timer once the key is
     * over, so a box that stops the key before it, as the terminal's textarea
     * does with every arrow, keeps none. Cancelling stops no binding: the
     * workbench's keybinding service listens on the window, after the box, and
     * does not read `defaultPrevented`. It covers this document only, so a text
     * box inside an extension webview, a frame of another origin, is not
     * guarded. It applies to a hardware keyboard's Left and Right too. For a
     * collapsed caret in text with a right-to-left run, Blink's Selection.modify
     * probes the visual step: when the caret does not move, the press is at a
     * visual edge and is cancelled; when it does, the selection is put back and
     * the native move runs so the box still scrolls to its caret. Logical offsets
     * cannot identify visual edges there; left-to-right text skips the probe and
     * is cancelled only at its logical ends.
     *
     * The same script keeps the soft keyboard, and with it this row, up while a
     * chord that the row started is pending. The workbench answers a chord's first
     * key by moving focus from the editor to a read-only textarea, which takes the
     * keyboard down for the five seconds the chord waits, so two ordinary taps on
     * Esc, or on Ctrl and a letter, could not finish Esc Esc or Ctrl+K Ctrl+S. For
     * a synthetic key, which is every key the row sends, that move is not made. A
     * trusted key moves focus as before. That is a hardware key, and also a key
     * event from a soft keyboard that sends its own, whose users still lose the
     * keyboard at the first key of a chord. A hardware key keeps the move because,
     * with the IME on, Gboard turns a physical letter into key code 229 and a chord
     * such as Ctrl+K then Z would never see it.
     *
     * Focus and the IME stay on the editor for that chord, so a plain letter typed
     * while it waits reaches the workbench as key code 229, which no keybinding
     * takes, and would go into the file with the chord still waiting. So the
     * character that comes next is the chord's second key: the editor is lent the
     * empty EditContext, as it is for a latched Ctrl or Alt, and the character is
     * sent as a key press with no modifier, which ends the chord. Ctrl+K then Z is
     * three taps, and so is Ctrl+K then M. A latch still works for a second key that
     * needs a modifier, as in Ctrl+K Ctrl+S. A letter from a hardware keyboard is
     * code 229 here as well and is taken the same way.
     *
     * The wait begins where the workbench is seen to move focus for a chord, and
     * ends at the next key that is not a modifier, apart from the keyboard's 229,
     * when the workbench focuses its host again, at five seconds, or when focus
     * leaves that editor, so text typed elsewhere or after the chord is over is typed as ever. A
     * word that a prediction chip commits in one piece while the chord waits is
     * inserted as text and leaves the chord waiting.
     *
     * Ctrl then c or x supplies Copy or Cut when no binding takes the synthetic
     * key. The terminal's xterm and any workbench or extension binding keep their
     * own keys. Ctrl with Shift or Alt is another chord and is left as it was.
     *
     * The editor fills a DataTransfer for a copy event. Its text goes to Android
     * through the existing clipboard bridge, and a cut event follows only after
     * that write succeeds. Copy with no selection still copies the line. A text
     * box supplies its selection directly and deletes it only after a successful
     * write, preserving its undo stack. Only plain text crosses; the HTML an
     * editor copy can carry does not reach Android's clipboard from here. The
     * terminal, password boxes and other targets are left alone.
     *
     * Call once after the page finishes loading.
     */
    fun setupModifierInterceptor() {
        val keyLookup = KeyMapping.toJsLookup()
        val js = """
            (function() {
                if (window.__vscodroid_modifier_interceptor) return;
                window.__vscodroid_modifier_interceptor = true;
                window.__vscodroid = window.__vscodroid || {};
                window.__vscodroid.ctrl = false;
                window.__vscodroid.alt = false;
                window.__vscodroid.shift = false;

                var KEYS = $keyLookup;

                $RELEASE_MODIFIERS_JS

                // A modifier's keyup with no keydown of it is the row releasing
                // a latch, from releaseModifiers or, for a real press, from
                // Chromium at whatever has focus. It ends at this window's
                // capture listeners, where the workbench reads what is held, so
                // a quick pick below cannot accept on it. See the KDoc. A
                // keyboard presses a modifier before releasing it, so its own
                // release goes on. Paired by code, the physical key: paired by
                // key, a keyboard holding both Shifts would have its second
                // release stopped.
                var MODIFIERS = { Alt: 1, Control: 1, Shift: 1, Meta: 1 };
                var pressed = {};
                window.addEventListener('keydown', function(e) {
                    if (MODIFIERS.hasOwnProperty(e.key)) pressed[e.code] = true;
                }, true);
                window.addEventListener('keyup', function(e) {
                    if (!MODIFIERS.hasOwnProperty(e.key)) return;
                    if (pressed[e.code]) delete pressed[e.code];
                    else e.stopPropagation();
                }, true);

                // The edits a soft keyboard reports instead of a key, and the
                // key each one stands for. Built once rather than per event.
                //
                // Enter is here because the editor never sees it as a key press
                // on either edit path: the textarea path reports it as
                // insertLineBreak and the EditContext path as insertParagraph,
                // which is the event the workbench's own NativeEditContext
                // listener reads to type the newline. Both used to fall into the
                // catch-all below, which spends the latch and leaves the page to
                // insert a plain newline, so Ctrl+Enter could not be produced
                // from this row by any route: no page carries an Enter key
                // either, and shiftedForm cannot manufacture one. It is a real
                // binding here, for open-to-the-side and for submitting in the
                // chat view of the extension that ships in the APK.
                var COMMANDS = {
                    deleteContentBackward: ['Backspace', 8],
                    deleteContentForward: ['Delete', 46],
                    insertParagraph: ['Enter', 13],
                    insertLineBreak: ['Enter', 13]
                };

                // Only supply copy and cut when no binding took the key.
                var CLIPBOARD_KEYS = { c: 'copy', x: 'cut' };

                function editorHost(box) {
                    return box.classList.contains('native-edit-context') || box.classList.contains('inputarea');
                }

                // Copy first; an editor cut must wait for Android to accept
                // the text. Text boxes use their selection and undo-aware delete.
                function clipboardDefault(box, kind) {
                    var token = (window.__vscodroid || {}).authToken;
                    if (!token || typeof AndroidBridge === 'undefined') return;
                    var classes = box.classList;
                    var editor = editorHost(box);
                    var plain = !editor && !classes.contains('xterm-helper-textarea') &&
                        !classes.contains('ime-text-area') && box.type !== 'password' &&
                        (box.tagName === 'TEXTAREA' || (box.tagName === 'INPUT' && box.selectionStart !== null));
                    if (!editor && !plain) return;
                    // As the browser's own: a cut from a box that cannot be
                    // written to does nothing, not even the copy.
                    if (plain && kind === 'cut' && (box.readOnly || box.disabled)) return;
                    var data;
                    var copied;
                    if (editor) {
                        data = new DataTransfer();
                        box.dispatchEvent(new ClipboardEvent('copy', {
                            clipboardData: data, bubbles: true, cancelable: true, composed: true
                        }));
                        copied = data.getData('text/plain');
                    } else {
                        copied = box.value.substring(box.selectionStart, box.selectionEnd);
                    }
                    if (!copied || !AndroidBridge.copyToClipboard(token, copied)) return;
                    if (kind === 'cut') {
                        if (editor) {
                            box.dispatchEvent(new ClipboardEvent('cut', {
                                clipboardData: data, bubbles: true, cancelable: true, composed: true
                            }));
                        } else document.execCommand('delete');
                    }
                }

                // What a keyboard is composing in a text box, and what it was
                // before its latest update. Blink fires compositionupdate with
                // the whole composition just before the beforeinput that puts
                // it in. A composition on the EditContext path fires at the
                // EditContext, not here.
                var composition = { text: '', previous: '' };
                function compositionOver() {
                    composition.text = '';
                    composition.previous = '';
                }
                document.addEventListener('compositionstart', compositionOver, true);
                document.addEventListener('compositionend', compositionOver, true);
                document.addEventListener('compositionupdate', function(e) {
                    composition.previous = composition.text;
                    composition.text = e.data || '';
                }, true);

                // A character a composing keyboard adds in a text box, as Gboard
                // 12.4 adds every letter, made the chord it would have been from
                // a keyboard that commits. See the KDoc. True when this takes the
                // event, or leaves it to the page because a chord is pending.
                var chordPending = false;
                function chordComposed(e) {
                    if (chordPending) return true;
                    var box = e.target;
                    var data = e.data || '';
                    var previous = composition.previous;
                    var ch = data.charAt(previous.length);
                    if (box !== document.activeElement ||
                        !(box.tagName === 'TEXTAREA' || (box.tagName === 'INPUT' && box.selectionStart !== null)) ||
                        box.classList.contains('inputarea') ||
                        data.length !== previous.length + 1 || data.slice(0, previous.length) !== previous ||
                        !(KEYS[ch] || /[a-zA-Z0-9]/.test(ch))) return false;
                    e.stopImmediatePropagation();
                    chordPending = true;
                    var before = { value: box.value, start: box.selectionStart, end: box.selectionEnd,
                        direction: box.selectionDirection };
                    var after = null;
                    // The input event the letter's insertion fires, kept from
                    // the box as the beforeinput was.
                    function hide(ev) {
                        if (ev.target !== box) return;
                        document.removeEventListener('input', hide, true);
                        after = box.value;
                        ev.stopImmediatePropagation();
                    }
                    document.addEventListener('input', hide, true);
                    // A later task, once the insertion is over: a chord sent now
                    // would move focus before the letter is put in, and the
                    // letter would land in whatever took it.
                    setTimeout(function() {
                        document.removeEventListener('input', hide, true);
                        var untouched = after !== null && box.value === after;
                        // Only the terminal's textarea is blurred, since the
                        // terminal sends a composition only once it ends. A box
                        // that commits on blur, as the debug view's inline
                        // editors and the terminal tab rename box do, would
                        // commit the letter and close. See the KDoc.
                        if (document.activeElement === box && box.classList.contains('xterm-helper-textarea')) {
                            // Marked, so the terminal script's blur hook leaves the send of the
                            // composition this blur ends to xterm's own timer, which runs after the
                            // field's text is put back below. Only when it will be put back: where
                            // something changed the field in between it is not, xterm empties it on
                            // the blur, and that timer would then send nothing of the word.
                            if (untouched) window.__vscodroidChordBlur = box;
                            try { box.blur(); } finally { window.__vscodroidChordBlur = null; }
                            box.focus();
                        }
                        if (untouched) {
                            box.value = before.value;
                            box.setSelectionRange(before.start, before.end, before.direction);
                        }
                        // The chord, which in the terminal waits a task more,
                        // for the read the blur's compositionend queued there.
                        chordPending = false;
                        box.dispatchEvent(new InputEvent('beforeinput', {
                            inputType: 'insertText', data: ch, bubbles: true, cancelable: true, composed: true
                        }));
                    }, 0);
                    return true;
                }

                document.addEventListener('beforeinput', function(e) {
                    var mod = window.__vscodroid;
                    // Shift alone is not intercepted: the soft keyboard's own
                    // insertText is the only thing that types the character, and
                    // cancelling it in favour of a synthetic keydown leaves the
                    // tap producing nothing. Shift exists here for the row's own
                    // keys, which arrive by injectKey with the modifier set.
                    //
                    // It is still SPENT here, and that is not the same thing as
                    // acting on it: no preventDefault, so the page's own
                    // insertion is untouched, and the only change is that the
                    // latch does not outlive the character it was meant for.
                    // The only other things that clear it while the keyboard is
                    // up are the hooks below, for a composition, for a text
                    // update that is no composition, and for focus going into a
                    // frame or coming back from one, and the soft keyboard Enter
                    // script in MainActivity, on a filled or trusted plain Enter,
                    // which a keybinding may accept with no beforeinput to
                    // follow. A
                    // latch that survives no longer produces nothing: injectKey
                    // resolves it into a DIFFERENT character, so a Shift the
                    // user has forgotten turns a later tap on `/` into `?`,
                    // `;` into `:` and `[` into `{`. Ctrl and Alt are cleared
                    // on every branch below, on the same principle: the two
                    // this listener acts on spend them by acting, and the rest
                    // spend them by reaching the end of the character they were
                    // meant for.
                    if (!mod.ctrl && !mod.alt && !chordLive()) {
                        mod.shift = false;
                        return;
                    }

                    var target = document.activeElement || document.body;
                    var init;

                    // The edits that stand for a key: a delete becomes
                    // Ctrl+Backspace and its neighbours, and Enter becomes the
                    // key press the editor otherwise never sees. See COMMANDS.
                    //
                    // hasOwnProperty rather than a bare lookup: e.inputType is
                    // an arbitrary string from the page, and a plain index would
                    // answer with an inherited member for one that happens to
                    // name it.
                    var command = COMMANDS.hasOwnProperty(e.inputType) ? COMMANDS[e.inputType] : null;
                    if (command) {
                        e.preventDefault();
                        e.stopImmediatePropagation();
                        init = {
                            key: command[0],
                            code: command[0],
                            keyCode: command[1],
                            which: command[1],
                            ctrlKey: !!mod.ctrl,
                            altKey: !!mod.alt,
                            shiftKey: !!mod.shift,
                            metaKey: false,
                            bubbles: true,
                            cancelable: true,
                            composed: true
                        };
                        target.dispatchEvent(new KeyboardEvent('keydown', init));
                        target.dispatchEvent(new KeyboardEvent('keyup', init));
                        releaseModifiers(target, init);
                        mod.ctrl = false;
                        mod.alt = false;
                        mod.shift = false;
                        return;
                    }

                    // A character a composing keyboard adds in a text box. Its
                    // chord comes from chordComposed, in a later task.
                    if (e.inputType === 'insertCompositionText' && chordComposed(e)) return;

                    // Everything else the page can insert: a paste, any other
                    // composition update, an autocorrect replacement, a word
                    // delete. There is no chord to send for one, and cancelling
                    // it would leave the tap producing nothing, so it is left to
                    // the page exactly as a lone Shift is.
                    //
                    // A multi-character insertText belongs here for the same
                    // reason, and used to be the one case that did not get it. A
                    // next-word prediction chip commits a whole word in one
                    // event, and there is one chord per character and none for a
                    // word: the insertion was cancelled and a chord ran for
                    // every letter in its place, so a Ctrl held over `hello` fired
                    // Replace, Ctrl+E, Ctrl+L twice and Open File, and typed
                    // nothing.
                    //
                    // The latch is still spent. A Ctrl that survives here does
                    // not stay harmless: it attaches to whichever character is
                    // typed next, and that character is then CANCELLED in favour
                    // of a chord the user never asked for, so typing `a` after a
                    // paste selects the document instead of inserting a letter,
                    // and the keystroke after that replaces the selection.
                    if (e.inputType !== 'insertText' || !e.data || e.data.length !== 1) {
                        mod.ctrl = false;
                        mod.alt = false;
                        mod.shift = false;
                        return;
                    }

                    e.preventDefault();
                    e.stopImmediatePropagation();

                    var ch = e.data;
                    var def = KEYS[ch];
                    var code, keyCode, shiftKey = !!mod.shift;
                    if (def) {
                        code = def[0];
                        keyCode = def[1];
                        // The character carries Shift on a US layout, so the event
                        // has to as well or VS Code sees a different chord.
                        if (def[2]) shiftKey = true;
                    } else {
                        var upper = ch.toUpperCase();
                        code = /[a-zA-Z]/.test(ch) ? 'Key' + upper :
                               /[0-9]/.test(ch) ? 'Digit' + ch : '';
                        keyCode = upper.charCodeAt(0);
                        // A capital is a shifted key, and the table above says so
                        // for punctuation and cannot for letters: it carries no
                        // letters at all, so `def` is null here and shiftKey kept
                        // whatever the ROW's Shift said, which for a capital typed
                        // on the soft keyboard is false.
                        //
                        // What that costs is the chord. Measured on an API 37
                        // emulator against the shipped build: latch Ctrl on the
                        // row, type a capital P, and the page receives
                        // {key:"P", code:"KeyP", ctrl:true, shift:false} and opens
                        // Quick Open, "Search files by name". The same event with
                        // shift true opens the Command Palette, "Type the name of
                        // a command to run". So Ctrl+Shift+anything was
                        // unreachable from this row by the one route a phone
                        // offers for it, and it failed by doing something else
                        // plausible rather than nothing.
                        //
                        // [A-Z] and not `ch !== ch.toLowerCase()`: a capital
                        // outside ASCII gets no `code` two lines up, so there is
                        // no chord for a modifier to belong to, and claiming
                        // Shift for it would describe a US layout that has no such
                        // key.
                        if (/[A-Z]/.test(ch)) shiftKey = true;
                    }

                    init = {
                        key: ch,
                        code: code,
                        keyCode: keyCode,
                        which: keyCode,
                        ctrlKey: !!mod.ctrl,
                        altKey: !!mod.alt,
                        shiftKey: shiftKey,
                        metaKey: false,
                        bubbles: true,
                        cancelable: true,
                        composed: true
                    };
                    var clipboardKind = (init.ctrlKey && !init.altKey && !init.shiftKey && !init.metaKey &&
                        CLIPBOARD_KEYS.hasOwnProperty(ch)) ? CLIPBOARD_KEYS[ch] : null;
                    var untaken = true;
                    function chord() {
                        untaken = target.dispatchEvent(new KeyboardEvent('keydown', init));
                        target.dispatchEvent(new KeyboardEvent('keyup', init));
                        releaseModifiers(target, init);
                    }
                    // In the terminal the chord waits a task, for xterm's read
                    // of its textarea: the one the keyboard's keydown of 229
                    // started, or the one chordComposed's blur did. A chord
                    // that takes the focus empties the textarea before it,
                    // and xterm sends a delete, or loses the composed word.
                    // See the KDoc.
                    if (target.classList.contains('xterm-helper-textarea')) setTimeout(chord, 0);
                    else chord();

                    mod.ctrl = false;
                    mod.alt = false;
                    mod.shift = false;

                    // Spend the latch before clipboard callbacks run.
                    if (clipboardKind && untaken) clipboardDefault(target, clipboardKind);
                }, true);

                // A composing IME on the EditContext edit path. Chromium reports
                // a composition to the EditContext object alone: compositionstart,
                // then a textupdate per keystroke, and the element receives no
                // beforeinput for any of it, where the editor's textarea path
                // reports the same keystrokes as insertCompositionText, which the
                // branch above spends there. A latch that survives the first
                // composed character attaches to the first one the IME commits
                // outright, which is the space that ends the word: the space was
                // cancelled and Ctrl+Space opened suggestions in its place.
                //
                // compositionstart rather than compositionend, because it is the
                // earliest signal and the one the textarea path already spends
                // at: the character is the page's from its first update, and
                // however the IME then closes the composition, by committing the
                // word or the space after it, the latch is already gone. A
                // latch held to compositionend would show Ctrl over characters
                // the page had already inserted. The EditContext is read off the
                // focused element's editContext attribute, which is where the
                // workbench attaches it, and hooked once per object. The element
                // focused when this installs is hooked as well: the editor is
                // usually focused before this runs and would otherwise wait for
                // the next focus change. It also records which EditContexts hold
                // a composition, for the swap below.
                var composingContexts = new WeakSet();
                function hookComposition(el) {
                    var ec = el && el.editContext;
                    if (!ec || ec.__vscodroid_hooked) return;
                    ec.__vscodroid_hooked = true;
                    ec.addEventListener('compositionstart', function() {
                        composingContexts.add(ec);
                        var mod = window.__vscodroid;
                        mod.ctrl = false;
                        mod.alt = false;
                        mod.shift = false;
                    });
                    // A letter a keyboard commits on this path, as Gboard 18 commits
                    // every one, is a textupdate with no beforeinput and no
                    // composition, so a lone Shift met nothing that spends it and
                    // stayed lit through the typing. Only Shift: Ctrl and Alt are
                    // the swap's below, which spends them with its chord. An update
                    // with no text is a selection the keyboard sets, and no letter.
                    ec.addEventListener('textupdate', function(e) {
                        if (e.text) window.__vscodroid.shift = false;
                    });
                    ec.addEventListener('compositionend', function() {
                        composingContexts.delete(ec);
                    });
                }
                document.addEventListener('focusin', function(e) {
                    // Focus coming back from a frame, with a latch set while it was in
                    // one: see latchedInFrame.
                    if (latchedInFrame && e.target && e.target.tagName !== 'IFRAME') spendLatches();
                    hookComposition(e.target);
                }, true);
                hookComposition(document.activeElement);

                // A latch over a keyboard that composes. Gboard 12.4 types every
                // letter on the EditContext path as a composition, and the
                // editor's own textupdate listener, added before this script
                // ran, types it before anything here could cancel it, with no
                // beforeinput for the listener above to make a chord of. So
                // while Ctrl or Alt is latched, the focused host is given an
                // empty EditContext of this script's own: the next character
                // lands there, the editor's EditContext is put back, and the
                // character goes to the listener above as the beforeinput it
                // never got, which sends the chord and spends the latch. A
                // letter a keyboard commits outright reaches the EditContext as
                // a textupdate as well, and the empty one takes it the same
                // way. Spending or clearing the latch
                // puts the editor's EditContext back, and so does focus leaving
                // the host.
                //
                // Putting it back is not enough on its own. The keyboard keeps
                // its own copy of the text: it saw the empty EditContext, and
                // the chord's letter went into that copy. Given the editor's
                // back it is told at most that the caret moved, and nothing at
                // all where both carets have the same offset, so it went on
                // from a copy holding the letter. On an API 33 emulator with
                // Gboard 12.4, `ab`, Ctrl, `s` (the file saved) and `c` left
                // `ababsc`; on an API 37 emulator with Gboard 17.7.4, Ctrl then
                // `s` at the start of `ell` left `s` in the suggestion strip,
                // and tapping `so` there wrote `o ell`. So while the host keeps
                // focus it is blurred and focused again once the EditContext is
                // back, which restarts input, and the keyboard reads the
                // editor's text, as it does when a composing word is ended
                // below. A chord that takes focus elsewhere, such as Quick
                // Open, leaves that to the focus change.
                var held = { ctrl: !!window.__vscodroid.ctrl, alt: !!window.__vscodroid.alt, shift: !!window.__vscodroid.shift };
                var lent = null;

                // A latch set while a frame has focus. What is typed in a frame is
                // out of this document's reach, so nothing here sees the character
                // that should have spent it: the blur hook below spends a latch that
                // was there when focus went into the frame, and this is the one the
                // row set afterwards. It stood until the editor had focus again and
                // attached to the first letter typed there: Ctrl then `a` selected
                // the file and the next letter replaced it. It is spent at the first
                // focusin of this document that follows, and only if it was set in a
                // frame: a latch set in any other box is spent by the character
                // typed there, so it is the one still standing that a tap into the
                // editor is meant to carry over (see the lend on focusin below).
                // Set and cleared with the latch, never with the frame alone.
                var latchedInFrame = false;
                function spendLatches() {
                    var mod = window.__vscodroid;
                    mod.ctrl = false;
                    mod.alt = false;
                    mod.shift = false;
                }

                // A chord the row started waits for its second key, and that is
                // a latch with no modifier: the next character is the key, through
                // the same lend and the same listener. Without it a plain letter
                // from the soft keyboard reaches the workbench as key code 229,
                // which it cannot read as a key, and goes into the file while the
                // chord waits. See the KDoc.
                //
                // It begins where the workbench is seen to switch its IME off, in
                // the focus wrapper at the end of this script, and ends at a key
                // that is not a modifier, apart from the keyboard's 229, or at the
                // workbench's return to its host, or at five seconds. It holds only
                // while focus is on the editor it began in: text elsewhere is no chord's key.
                var chordWaiting = false;
                var chordHost = null;
                var chordFirst = null;
                var chordSerial = 0;
                function chordLive() {
                    return chordWaiting && !!chordHost && document.activeElement === chordHost;
                }
                function wantsNext() {
                    return held.ctrl || held.alt || chordLive();
                }
                function chordOver() {
                    if (!chordWaiting) return;
                    chordWaiting = false;
                    chordSerial++;
                    if (!wantsNext()) giveBack();
                }
                function chordBegins(e) {
                    chordWaiting = true;
                    chordHost = document.activeElement;
                    chordFirst = e;
                    var serial = ++chordSerial;
                    setTimeout(function() { if (serial === chordSerial) chordOver(); }, 5000);
                    setTimeout(takeNextCharacter, 0);
                }
                // The key that ends it is read after the workbench has read it, a
                // task later. The one that began it is not that key.
                window.addEventListener('keydown', function(e) {
                    if (!chordWaiting || e === chordFirst || e.keyCode === 229 ||
                        MODIFIERS.hasOwnProperty(e.key)) return;
                    setTimeout(chordOver, 0);
                }, true);
                function giveBack() {
                    if (!lent) return;
                    var l = lent;
                    lent = null;
                    if (l.host.editContext !== l.empty) return;
                    l.host.editContext = l.own;
                    if (document.activeElement === l.host) {
                        l.host.blur();
                        l.host.focus();
                    }
                }
                function takeNextCharacter() {
                    // Already lent to the host that has focus: lending again
                    // would only restart its input. It is also what makes the
                    // focus listener below safe to run for the restarts made
                    // here, which are focus moves into the host as far as it can
                    // tell.
                    if (lent && lent.host === document.activeElement &&
                        lent.host.editContext === lent.empty) return;
                    // A host that has gone from the page, or lost focus without
                    // telling, still has the empty one.
                    giveBack();
                    var host = document.activeElement;
                    if (!wantsNext() || !host || !host.editContext ||
                        typeof EditContext !== 'function') return;
                    // A word still composing goes into the editor as typed, and
                    // only then is the EditContext lent out.
                    if (composingContexts.has(host.editContext)) {
                        host.blur();
                        host.focus();
                        // An empty commit ends a composition with no compositionend,
                        // and the blur has nothing left to end then, so the mark
                        // would stand and restart input at every later latch.
                        composingContexts.delete(host.editContext);
                    }
                    var empty = new EditContext();
                    // Kept from the composition hook above, which a blur and
                    // focus while it is lent would otherwise attach: the hook
                    // spends the latch at compositionstart, so a keyboard that
                    // composes over this EditContext would lose its letter to
                    // the give-back, with no chord.
                    empty.__vscodroid_hooked = true;
                    empty.addEventListener('textupdate', function(e) {
                        // A selection-only update is not the character, and an
                        // EditContext already given back takes nothing.
                        if (!e.text || !lent || lent.empty !== empty) return;
                        if (e.text.length !== 1) {
                            var own = lent.own;
                            var lo = Math.min(own.selectionStart, own.selectionEnd);
                            var hi = Math.max(own.selectionStart, own.selectionEnd);
                            // A synthetic beforeinput has no insertion default.
                            own.updateText(lo, hi, e.text);
                            var nextStart = Math.max(0, Math.min(own.text.length, lo + e.selectionStart));
                            var nextEnd = Math.max(0, Math.min(own.text.length, lo + e.selectionEnd));
                            own.updateSelection(nextStart, nextEnd);
                            own.dispatchEvent(new TextUpdateEvent('textupdate', {
                                text: e.text, updateRangeStart: lo, updateRangeEnd: hi,
                                selectionStart: nextStart, selectionEnd: nextEnd
                            }));
                            var mod = window.__vscodroid;
                            mod.ctrl = false;
                            mod.alt = false;
                            mod.shift = false;
                            giveBack();
                            return;
                        }
                        // The chord first, so that the keyboard reads the text
                        // again after the chord has changed it.
                        host.dispatchEvent(new InputEvent('beforeinput', {
                            inputType: 'insertText', data: e.text,
                            bubbles: true, cancelable: true, composed: true
                        }));
                        giveBack();
                    });
                    lent = { host: host, own: host.editContext, empty: empty };
                    host.editContext = empty;
                }
                ['ctrl', 'alt', 'shift'].forEach(function(name) {
                    Object.defineProperty(window.__vscodroid, name, {
                        configurable: true,
                        enumerable: true,
                        get: function() { return held[name]; },
                        set: function(value) {
                            var was = wantsNext();
                            held[name] = !!value;
                            var active = document.activeElement;
                            if (held[name] && active && active.tagName === 'IFRAME') latchedInFrame = true;
                            else if (!held.ctrl && !held.alt && !held.shift) latchedInFrame = false;
                            if (!wantsNext()) giveBack();
                            else if (!was) setTimeout(takeNextCharacter, 0);
                        }
                    });
                });
                // Not while focus is still on its way out. Blink deactivates the
                // EditContext the element has once the focus change is done, so
                // swapped in here the editor's own was deactivated instead, the
                // empty one stayed active, and it took everything typed in the
                // element focus went to: on an API 33 emulator with Gboard 12.4,
                // `sugg` typed in Quick Open after Ctrl then `p` left the box
                // empty. A blur and focus in one task, as the keyboard guard
                // makes, and the window losing focus and getting it back leave
                // focus where it was and the EditContext lent.
                document.addEventListener('focusout', function(e) {
                    if (!lent || e.target !== lent.host) return;
                    setTimeout(function() {
                        if (lent && document.activeElement !== lent.host) giveBack();
                    }, 0);
                }, true);
                // A host that takes focus while the latch is already held. The
                // swap is made for the host that has focus when the latch is set,
                // so one focused afterwards had nothing lent: a composing
                // keyboard typed the letter into the editor and spent the latch
                // with no chord. Scheduled for the same reason as the swap
                // above, a task after the focus change, and not for a host it has
                // lent already, which a blur and focus in one task leaves lent.
                document.addEventListener('focusin', function(e) {
                    if (!wantsNext() || !e.target || !e.target.editContext ||
                        (lent && lent.host === e.target)) return;
                    setTimeout(takeNextCharacter, 0);
                }, true);
                // A keyboard's Backspace over the empty EditContext. With
                // nothing before the caret there to delete, Gboard sends it as
                // a key press rather than the edit it sends over text, and the
                // editor's own binding deleted one character with the latch
                // still on. It goes to the listener above as that edit, which
                // makes it Ctrl+Backspace.
                //
                // Not for the keydown that listener makes of it. With no Ctrl or
                // Alt latched, a chord the row started still waits for its second
                // key and gets a Backspace with no modifier at this host, which
                // this listener took for the keyboard's own again, and again, until
                // the stack gave out: the workbench never saw the key and the chord
                // stayed pending. That keydown is the chord's second key, and goes
                // on to the workbench.
                var relaying = false;
                document.addEventListener('keydown', function(e) {
                    if (relaying || !lent || e.target !== lent.host || e.key !== 'Backspace' ||
                        e.ctrlKey || e.altKey || e.metaKey) return;
                    e.preventDefault();
                    e.stopImmediatePropagation();
                    relaying = true;
                    try {
                        lent.host.dispatchEvent(new InputEvent('beforeinput', {
                            inputType: 'deleteContentBackward',
                            bubbles: true, cancelable: true, composed: true
                        }));
                    } finally {
                        relaying = false;
                    }
                    giveBack();
                }, true);

                // Focus moving into a frame. An event never leaves the document
                // it fires in, so what is typed in a frame is out of the
                // listener's reach whatever its origin, and every frame the
                // workbench opens, extension webviews, the Simple Browser and
                // notebook output among them, is served from the vscode-cdn.net
                // origin and cannot be entered from here either. Chromium fires
                // blur on the window whose frame loses focus, with activeElement
                // already answering with the frame's element, and that is the
                // one signal this document gets. No chord can follow the focus,
                // so the latch is spent: standing, it attached to the first
                // character typed back in the editor. A latch set after that,
                // while the frame has focus, meets no blur: it is spent when focus
                // comes back (latchedInFrame, above). A blur for any other
                // reason, the app losing the window or a popup taking it, leaves
                // activeElement where it was and passes through.
                window.addEventListener('blur', function() {
                    var active = document.activeElement;
                    if (!active || active.tagName !== 'IFRAME') return;
                    var mod = window.__vscodroid;
                    mod.ctrl = false;
                    mod.alt = false;
                    mod.shift = false;
                });

                // A Left or Right at the edge of a text box ends there instead
                // of moving focus. See the KDoc for why the edge is dangerous.
                var EDGE = { ArrowLeft: -1, ArrowRight: 1 };
                // Alt+Left and Alt+Right have no command on Android before
                // Chromium 149. A user agent with no version counts as older:
                // a lost line move costs less than lost focus.
                var version = /Chrome\/(\d+)/.exec(navigator.userAgent);
                var altUnhandled = !version || +version[1] < 149;
                // Only text with a right-to-left run has a visual edge that a logical
                // offset does not name. Selection.modify does not scroll the box, so
                // when its probe moves the caret the selection is put back and the
                // native move runs.
                // Scripts outside the BMP (Adlam) are not matched and keep the logical
                // edge, until a Unicode-aware class is worth the cost.
                var RTL = /[\u0590-\u08FF\u200F\u202B\u202E\u2067\uFB1D-\uFDFF\uFE70-\uFEFC]/;
                // Probe the renderer's visual move before spatial navigation. A
                // number or email box takes text but reports no caret, so any
                // press there may be the one at its edge.
                function leaves(e, t) {
                    var at = t.selectionStart;
                    var box = t.tagName === 'TEXTAREA' || (t.tagName === 'INPUT' && at !== null);
                    var blind = t.tagName === 'INPUT' && (t.type === 'number' || t.type === 'email');
                    if (e.altKey) return altUnhandled && (box || blind || !!t.editContext);
                    if (box && at === t.selectionEnd && RTL.test(t.value)) {
                        var selection = window.getSelection && window.getSelection();
                        if (selection && typeof selection.modify === 'function') {
                            if (!t.matches(':focus')) return false;
                            selection.modify('move', EDGE[e.key] < 0 ? 'left' : 'right', 'character');
                            if (t.selectionStart === at && t.selectionEnd === at) return true;
                            if (typeof t.setSelectionRange !== 'function') return true;
                            t.setSelectionRange(at, at);
                            return false;
                        }
                    }
                    return blind || (box && at === t.selectionEnd && at === (EDGE[e.key] < 0 ? 0 : t.value.length));
                }
                // Decided on the innermost target, by a listener added there
                // while the key is on its way down. It runs after the target's
                // own listeners and before the key bubbles to any container,
                // so neither can hide the key with stopPropagation in the
                // bubble phase.
                // Only for its own event, and removed by a timer once that
                // event is over, whether or not it ran. A key stopped before
                // the listener's turn never runs it, so removing it from
                // inside, as `once` did, left it there: the terminal's textarea
                // stops every arrow in its own capture listener, and each
                // trackpad step in a terminal left one more behind. The timer
                // runs in a later task, after the whole dispatch. A microtask
                // would not: the browser runs microtasks between the listeners
                // of a key it dispatches itself, so one queued here would
                // remove the listener before the key reached the box.
                window.addEventListener('keydown', function(e) {
                    if (!EDGE.hasOwnProperty(e.key) || e.ctrlKey || e.shiftKey || e.metaKey) return;
                    var t = e.composedPath()[0];
                    if (!t) return;
                    function decide(ev) {
                        if (ev === e && !e.defaultPrevented && leaves(e, t)) e.preventDefault();
                    }
                    t.addEventListener('keydown', decide);
                    setTimeout(function() { t.removeEventListener('keydown', decide); }, 0);
                }, true);

                // The first key of a chord makes the workbench switch its IME
                // off, and the editor does that by moving focus to a read-only
                // textarea. A soft keyboard cannot stay up over a read-only box,
                // so the keyboard and this row went away with it and the second
                // key of Esc Esc or Ctrl+K Ctrl+S had nothing to be tapped on.
                // A synthetic key, which is every key this row sends, leaves
                // focus in the editor. A trusted key moves it as before: a
                // hardware key, and also a key event from a soft keyboard that
                // sends its own, whose users keep the old behaviour. With the
                // IME on, Gboard hands even a physical letter over as key code
                // 229, which no keybinding takes, so Ctrl+K then Z from a
                // hardware keyboard would stop working. The editor keeping
                // focus is what chordBegins answers: the next character is the
                // chord's second key, as it would be for a latch. The call is
                // made inside the keydown's own dispatch, which is why the
                // event under dispatch tells the two apart.
                if (typeof HTMLElement === 'function') {
                    var focusNatively = HTMLElement.prototype.focus;
                    HTMLElement.prototype.focus = function() {
                        var e = window.event;
                        if (e && e.type === 'keydown' && !e.isTrusted &&
                            this.classList && this.classList.contains('ime-text-area')) {
                            chordBegins(e);
                            return;
                        }
                        if (this === chordHost && document.activeElement === this) chordOver();
                        return focusNatively.apply(this, arguments);
                    };
                }
            })();
        """.trimIndent()

        webView.evaluateJavascript(js, null)
        Logger.d(tag, "Modifier interceptor installed")
    }

    /**
     * Updates the JS-side modifier flags. Called by ExtraKeyRow when Ctrl/Alt/Shift toggles.
     */
    fun setModifierState(ctrl: Boolean, alt: Boolean, shift: Boolean) {
        webView.evaluateJavascript(
            "window.__vscodroid&&(window.__vscodroid.ctrl=$ctrl,window.__vscodroid.alt=$alt,window.__vscodroid.shift=$shift);",
            null
        )
    }

    /**
     * Queries the JS-side modifier flags and calls back with the current state.
     * Used by ExtraKeyRow to detect when the JS interceptor consumed a modifier
     * (e.g., user typed on soft keyboard after toggling Ctrl).
     */
    fun queryModifierState(callback: (ctrl: Boolean, alt: Boolean, shift: Boolean) -> Unit) {
        webView.evaluateJavascript(
            "(function(){var m=window.__vscodroid||{};return JSON.stringify({c:!!m.ctrl,a:!!m.alt,s:!!m.shift})})()"
        ) { result ->
            try {
                // Result is like '{"c":true,"a":false,"s":false}' (quoted string)
                val cleaned = result.trim('"').replace("\\", "")
                val ctrl = cleaned.contains("\"c\":true")
                val alt = cleaned.contains("\"a\":true")
                val shift = cleaned.contains("\"s\":true")
                callback(ctrl, alt, shift)
            } catch (_: Exception) {
                callback(false, false, false)
            }
        }
    }
}

/**
 * `releaseModifiers(target, init)`, defined in each script that sends a chord
 * and called right after the chord's own keyup: a keyup at `target` for each
 * modifier `init` holds, as a hardware keyboard sends one when the key comes
 * up. Alt, Ctrl, Shift and Meta, in that order and each with the flags still
 * held, which is what [modifierReleases] gives a real press; it says why a
 * chord needs them.
 *
 * At the chord's own target, not at whatever has focus by then, so that the
 * window hears the release exactly when it heard the chord's keyup. A chord
 * that takes its target out of the document goes unheard from there on, and a
 * release heard after an Alt chord whose keyup was not reads as an Alt pressed
 * and released alone, which focuses the menu bar.
 *
 * The target alone does not keep the release out of a quick pick: a Ctrl+Tab
 * typed in the Command Palette has its target inside the picker it opens. The
 * modifier interceptor, which every workbench page gets, stops a release at
 * the window ([setupModifierInterceptor] says why).
 *
 * Called from the chord's script, so it reaches the page after the chord, and
 * defined in each of the two rather than shared on `window`: an announced
 * chord works without the modifier interceptor, and so should its release.
 *
 * Indented to the sixteen columns both scripts interpolate it at. Lines at
 * column 0 would leave `trimIndent()` no margin to take off either script, and
 * both would go out as indented as this source.
 */
private val RELEASE_MODIFIERS_JS = """
    function releaseModifiers(target, init) {
        var held = { altKey: init.altKey, ctrlKey: init.ctrlKey, shiftKey: init.shiftKey, metaKey: init.metaKey };
        [['altKey', 'Alt', 'AltLeft', 18], ['ctrlKey', 'Control', 'ControlLeft', 17],
            ['shiftKey', 'Shift', 'ShiftLeft', 16], ['metaKey', 'Meta', 'MetaLeft', 91]].forEach(function(m) {
            if (!held[m[0]]) return;
            held[m[0]] = false;
            target.dispatchEvent(new KeyboardEvent('keyup', { key: m[1], code: m[2], keyCode: m[3], which: m[3],
                location: 1, altKey: held.altKey, ctrlKey: held.ctrlKey, shiftKey: held.shiftKey,
                metaKey: held.metaKey, bubbles: true, cancelable: true, composed: true }));
        });
    }
""".replaceIndent(" ".repeat(16)).trimStart()
