package com.vscodroid.webview

import android.net.Uri
import android.webkit.ConsoleMessage
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebView
import com.vscodroid.util.Logger
import com.vscodroid.util.redactSecrets

/**
 * Whether a console message came from a script of the editor's own origin, `http://127.0.0.1:<port>`,
 * read off the script's address. A webview document, a remote page in the Simple Browser and a dev server
 * on another port are none of them it. A `blob:` of that origin is, since the extension host's worker is
 * made from one.
 */
internal fun consoleSourceIsEditor(sourceId: String?, port: Int): Boolean {
    if (port <= 0 || sourceId == null) return false
    val origin = "http://127.0.0.1:$port/"
    return sourceId.startsWith(origin) || sourceId.startsWith("blob:$origin")
}

/**
 * @param editorPort the port the editor is served on, or 0 while there is none. Only a message from a script
 *   of that origin is written at a shipping level, see [onConsoleMessage].
 * @param reloadWaits whether the navigation being vetoed is a reload the app started on its own that waits
 *   for the work instead, see [onJsBeforeUnload]. Asked only when [navigationIsOurs] is false.
 * @param onBeforeUnloadPrompt invoked right before returning false so the platform confirmation dialog
 *   protects unsaved edits when neither [navigationIsOurs] nor [reloadWaits] handles the veto.
 * @param openFileChooser starts the device file picker and reports whether it
 *   actually got dispatched. `allowMultiple` carries what the page asked for.
 */
class VSCodroidWebChromeClient(
    private val navigationIsOurs: () -> Boolean,
    private val editorPort: () -> Int = { 0 },
    private val previousEditorPort: () -> Int = { 0 },
    private val reloadWaits: () -> Boolean = { false },
    private val onBeforeUnloadPrompt: () -> Unit = { },
    private val openFileChooser: (allowMultiple: Boolean) -> Boolean,
) : WebChromeClient() {

    private val tag = "WebChromeClient"

    /**
     * The one `<input type=file>` still waiting for an answer, or null.
     *
     * Kept per client rather than per Activity because that is the lifetime the
     * waiting element has: a renderer crash replaces this client along with the
     * page, and the replacement must not inherit a callback belonging to a
     * document that no longer exists.
     */
    private var pendingFileChooser: ValueCallback<Array<Uri>>? = null

    /**
     * Whether an `<input type=file>` is still waiting for the picker.
     *
     * Read by the Activity on the way back from the background. The picker runs
     * in another app, so browsing storage backgrounds this one exactly as a
     * sign-in does, and the resume rule reloads the page after five minutes: a
     * file chosen at the end of a long browse would arrive at a document that is
     * being torn down, and be lost with nothing said.
     */
    val hasPendingFileChooser: Boolean
        get() = pendingFileChooser != null

    /**
     * Answers the browser's "are you sure you want to leave" for a navigation
     * this app started, and leaves it to the user for any other.
     *
     * This callback is not a browser artifact and reaching it is not routine.
     * The WebView raises it only for a `beforeunload` the page CANCELLED, and
     * the one thing in this build that cancels it is the workbench vetoing its
     * own shutdown: a modified file whose backup has not been written yet
     * (`veto.backups`, which logs "Unload veto: pending backups"), or a save
     * still in flight (`veto.textFiles`). So the callback firing is the editor
     * saying there is work it cannot yet recover, and answering `confirm()` for
     * everything threw exactly that away, silently. A backup is written a second
     * or two after the last change, a notebook's ten seconds after it, and page
     * timers are throttled while the app is in the background. The
     * workbench vetoes once more under `window.confirmBeforeClose`, whose
     * browser default asks while a modifier key it saw go down has not come up
     * (`veto.confirmBeforeClose`): measured with a Ctrl+Shift sent over remote
     * debugging and never released. The key row releases every modifier it
     * latched, so its chords do not leave one down.
     *
     * The split is by who asked. A navigation this app performs over a page that
     * is no editor, its loading page or the bare page of a folder that was asked
     * about, has already been decided by the user through the app's own UI, and
     * putting a browser's modal in front of it is the noise this override was
     * added to remove: measured, a same-origin `window.open` drew "Changes you
     * made may not be saved" over a navigation that was working. Anything else,
     * including a navigation the page starts on its own, keeps the platform's
     * dialog, which is the only place the user is offered the choice at all.
     *
     * Returning false is what leaves that dialog standing; the platform then
     * answers the result itself, so the page is never left hanging on an
     * unanswered confirm.
     *
     * A load the app starts over an editor ([reloadWaits]) is neither: the
     * reload for a folder nobody trusted that arrived in what the open page
     * shows, the one after a server restart, and the folder just chosen. The
     * work is not thrown away for it. Its veto is answered `cancel()`, which
     * keeps the page as it is, and the app tries the load again once the work
     * has had time to reach a backup; the last try leaves the dialog to the
     * person.
     */
    override fun onJsBeforeUnload(
        view: WebView?,
        url: String?,
        message: String?,
        result: android.webkit.JsResult?,
    ): Boolean {
        val port = editorPort()
        val prevPort = previousEditorPort()
        if ((port > 0 || prevPort > 0) &&
            (url.isNullOrEmpty() || (!consoleSourceIsEditor(url, port) && !consoleSourceIsEditor(url, prevPort)))
        ) {
            return false
        }
        if (navigationIsOurs()) {
            result?.confirm()
            return true
        }
        if (reloadWaits()) {
            Logger.i(tag, "The editor has unsaved work; the app reload waits for it")
            result?.cancel()
            return true
        }
        Logger.i(tag, "The editor has unsaved work and something asked to leave the page")
        onBeforeUnloadPrompt()
        return false
    }

    override fun onConsoleMessage(consoleMessage: ConsoleMessage): Boolean {
        // Redacted as one string, which covers both halves that can carry the
        // connection token: `sourceId` is a script URL and `message` is arbitrary
        // text the page chose to print. Neither is ours, and the ERROR and WARNING
        // branches below are not gated on a debuggable build, so anything either
        // one carries ships in release. See [redactToken].
        //
        // Whether the token ever actually reaches here is not established -- the
        // server consumes it on `/` and redirects, so the document URL afterwards
        // should not hold it. "Should" is the reason this is redacted anyway.
        val message = redactSecrets(redactToken(
            "[JS:${consoleMessage.sourceId()}:${consoleMessage.lineNumber()}] " +
                consoleMessage.message()
        ))
        // Errors and warnings reach a shipping level only from the editor's own scripts. The message is
        // whatever the frame chose to print, from any frame (a webview of a cloned repository, a remote
        // page in the Simple Browser), once per call and as often as it likes, into a log `READ_LOGS` can
        // read: the rule the resource arm of `VSCodroidWebViewClient` applies to its refusals.
        val ours = consoleSourceIsEditor(consoleMessage.sourceId(), editorPort())
        when (consoleMessage.messageLevel()) {
            ConsoleMessage.MessageLevel.ERROR -> if (ours) Logger.e(tag, message) else Logger.d(tag, message)
            ConsoleMessage.MessageLevel.WARNING -> if (ours) Logger.w(tag, message) else Logger.d(tag, message)
            ConsoleMessage.MessageLevel.LOG -> Logger.d(tag, message)
            ConsoleMessage.MessageLevel.DEBUG -> Logger.d(tag, message)
            ConsoleMessage.MessageLevel.TIP -> Logger.d(tag, message)
            else -> Logger.d(tag, message)
        }
        return true
    }

    /**
     * Opens the device file picker for an `<input type=file>`.
     *
     * The Explorer's `Upload...` command is the caller that matters: it appends
     * a multiple-selection input to the document and waits on its `input` event.
     * Without this override the default client declines, no chooser opens, and
     * the command waits forever with nothing said.
     *
     * Returning true takes ownership of [filePathCallback], which must then be
     * invoked exactly once. Returning true and never invoking it wedges the
     * element for good: the page keeps one request outstanding, so every later
     * Upload on that document does nothing at all, and only a reload clears it.
     * Every path below therefore answers, the failing ones included.
     *
     * The pairing to avoid is answering *and* declining: a callback invoked here
     * on a path that also returns false hands a request back to the framework
     * that has already been answered. What the framework does with a request
     * declined without an answer was not measured here, so nothing below leans
     * on it either way.
     */
    override fun onShowFileChooser(
        webView: WebView,
        filePathCallback: ValueCallback<Array<Uri>>,
        fileChooserParams: FileChooserParams
    ): Boolean {
        // Only one request can be tracked, so anything still outstanding is
        // answered before it is displaced rather than dropped. A displaced
        // callback nobody answers is the permanent wedge described above, and
        // the likeliest way to reach one is a result that never came back.
        answerFileChooser(emptyArray())
        pendingFileChooser = filePathCallback
        if (!openFileChooser(fileChooserParams.mode == FileChooserParams.MODE_OPEN_MULTIPLE)) {
            Logger.w(tag, "No file picker started; answering the page with nothing")
            answerFileChooser(emptyArray())
        }
        return true
    }

    /**
     * Hands the picker's answer back to the page.
     *
     * An empty list is a cancellation, which the page still has to be told
     * about. Safe to call with nothing outstanding: a result can arrive for a
     * page that has since been replaced, and there is then nobody to answer.
     */
    fun onFileChooserResult(uris: List<Uri>) = answerFileChooser(uris.toTypedArray())

    private fun answerFileChooser(uris: Array<Uri>) {
        val callback = pendingFileChooser ?: return
        pendingFileChooser = null
        callback.onReceiveValue(uris)
    }
}
