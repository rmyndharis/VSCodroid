package com.vscodroid.keyboard

import androidx.annotation.StringRes
import com.vscodroid.R

/**
 * One entry in a key's long-press popup, on the same terms as [KeyItem.Button].
 *
 * [contentDescriptionRes] carries no default for the reason the button's does
 * not: the popup drew each alternate with its glyph and nothing else, so the
 * only thing a screen reader could announce was the character itself. That is
 * the failure the row's descriptions exist to prevent, and this layer is the
 * one place it survived; `)`, `'` and `\` are on no page at all, so the popup is
 * their only route and the popup said nothing about them. Requiring the
 * resource makes an unnamed alternate a compile error rather than a silent one,
 * and puts the words where a translator can reach them.
 */
data class AlternateKey(
    val label: String,
    val value: String,
    @StringRes val contentDescriptionRes: Int,
)

/**
 * The modifiers a key sends as its own, for the keys that do not take the row's.
 *
 * Ctrl, Alt and Shift are the three the row can latch and [KeyInjector] can
 * send, so these are exactly those.
 */
data class KeyModifiers(
    val ctrl: Boolean = false,
    val alt: Boolean = false,
    val shift: Boolean = false,
)

sealed class KeyItem {
    /**
     * One key on the row: what it types, what is drawn on it, and what is said.
     *
     * The three are deliberately different kinds of thing. [value] is a DOM key
     * name the page receives and [label] is the glyph painted on the key. Both
     * are characters rather than language, and neither belongs in strings.xml:
     * resolving [label] through a locale would change what the keyboard shows
     * and, for the many keys whose label is their value, what it types.
     *
     * [contentDescriptionRes] is the half a screen reader reads, so it is the
     * half that is a sentence and the only half a translator ever sees. It
     * carries no default. It used to default to [label], which meant a key added
     * without one compiled and shipped, and a reader hearing "{}" was told
     * nothing at all; requiring it makes that a compile error instead of
     * something a test has to catch afterwards.
     *
     * [fixedModifiers] makes the key a shortcut for a workbench command instead
     * of something typed. A tap sends [value] with exactly these modifiers, and
     * the latches the row holds are neither added to them nor kept past the
     * press (see [pressModifiers]). It is dispatched at the page's body and not
     * at the focused element (see [sendKeyPress]). A one-letter [value] on such
     * a key is the key of a chord, so it is not a character the row types.
     */
    data class Button(
        val label: String,
        val value: String,
        @StringRes val contentDescriptionRes: Int,
        val isToggle: Boolean = false,
        val alternates: List<AlternateKey> = emptyList(),
        val fixedModifiers: KeyModifiers? = null,
        val repeatable: Boolean = false,
    ) : KeyItem()

    // No description here, deliberately. It used to carry one and nothing ever
    // read it: KeyPageAdapter resolves contentDescriptionRes in the Button
    // branch only, so the description actually spoken is the one GestureTrackpad
    // sets on itself. A field that looks like the place to change the label, and
    // silently is not, is worse than no field.
    data object GesturePad : KeyItem() {
        val directionIndicators: List<String> = listOf("←", "↑", "↓", "→")
    }
}

data class KeyPage(val items: List<KeyItem>)

/**
 * The smallest side a touch target is allowed to have, in dp.
 *
 * Android's own guideline, and the number [ExtraKeyButton] already asks for
 * through `minWidth`. That request is inert on this row: every child is given a
 * weight and a zero width, so `LinearLayout` remeasures it with an EXACTLY spec
 * at its share and the clamp never runs. Dividing the row is therefore the only
 * lever there is, which is what [KeyPages.forSmallestWidthDp] pulls.
 */
internal const val MIN_TOUCH_TARGET_DP = 48

/**
 * The share of the row a key and a trackpad each claim, in tenths of a weight
 * unit.
 *
 * In tenths so the packing arithmetic below stays integer: the pad's share is
 * one and a half. `keyLayoutParams` and `padLayoutParams` build the real
 * `LayoutParams` from these same two numbers, and they have to. They used to be
 * written out twice, here and as `1f` and `1.5f` in `KeyPageAdapter`, so
 * widening the pad over there would have left [KeyPages.forSmallestWidthDp]
 * packing pages against the old share, putting every key on a narrow phone back
 * under the touch target with the whole JVM suite green.
 */
internal const val KEY_WEIGHT_TENTHS = 10
internal const val PAD_WEIGHT_TENTHS = 15

/** The share of the row one item claims, in tenths, per `KeyPageAdapter`. */
private fun KeyItem.weightTenths(): Int = when (this) {
    is KeyItem.Button -> KEY_WEIGHT_TENTHS
    is KeyItem.GesturePad -> PAD_WEIGHT_TENTHS
}

object KeyPages {
    /**
     * Page 6: shortcuts for the workbench commands a phone reaches most.
     *
     * Each key sends one of the editor's default bindings with the modifiers
     * that binding holds and none of the row's latches, so a command that took
     * Ctrl on page 1 and a letter on the soft keyboard is one tap. The
     * bindings, as the workbench registers them and none of them behind a
     * `when` clause: F1 (Show All Commands, which Ctrl+Shift+P also runs),
     * Ctrl+P (Go to File), Ctrl+` (Toggle Terminal), Ctrl+B (Toggle Primary
     * Side Bar), Ctrl+J (Toggle Panel), Ctrl+S (Save) and Ctrl+Z (Undo).
     *
     * The label is the shortcut, `^P` for Ctrl+P as a terminal's menus write
     * it, so it is a key legend like every other label here and is not
     * translated. What a screen reader speaks is the command.
     *
     * Seven keys claim seven shares of the row, clearing the 48dp touch target
     * down to 336dp, so every 360dp phone and wider keeps them on a single
     * page. Narrower windows (such as 320dp) split them evenly across two pages
     * (4 and 3) via [packEvenly] rather than stranding a single key alone.
     *
     * They are dispatched at the page's body and not at the focused element,
     * for the terminal's sake. It hands the workbench only the commands on its
     * skip list and sends every other key to the shell: F1, Ctrl+P, Ctrl+` and
     * Ctrl+J are on the list, Ctrl+B, Ctrl+S and Ctrl+Z are not, and a
     * terminal reads Ctrl+S as XOFF and Ctrl+Z as SIGTSTP. At the body no
     * widget sees the key, and the workbench's listener on the window resolves
     * it in its root context, so all seven act on the editor even with the
     * terminal focused. A Ctrl latched on page 1 and a letter from the soft
     * keyboard go to the focused element, and reach the shell there.
     */
    private val quickActions = KeyPage(listOf(
        KeyItem.Button("F1", "F1", R.string.key_desc_quick_commands,
            fixedModifiers = KeyModifiers()),
        KeyItem.Button("^P", "p", R.string.key_desc_quick_open,
            fixedModifiers = KeyModifiers(ctrl = true)),
        KeyItem.Button("^`", "`", R.string.key_desc_quick_terminal,
            fixedModifiers = KeyModifiers(ctrl = true)),
        KeyItem.Button("^B", "b", R.string.key_desc_quick_side_bar,
            fixedModifiers = KeyModifiers(ctrl = true)),
        KeyItem.Button("^J", "j", R.string.key_desc_quick_panel,
            fixedModifiers = KeyModifiers(ctrl = true)),
        KeyItem.Button("^S", "s", R.string.key_desc_quick_save,
            fixedModifiers = KeyModifiers(ctrl = true)),
        KeyItem.Button("^Z", "z", R.string.key_desc_quick_undo,
            fixedModifiers = KeyModifiers(ctrl = true)),
    ))

    internal val separateArrowButtons: List<KeyItem.Button> = listOf(
        KeyItem.Button("←", "ArrowLeft", R.string.key_desc_arrow_left, repeatable = true),
        KeyItem.Button("↑", "ArrowUp", R.string.key_desc_arrow_up, repeatable = true),
        KeyItem.Button("↓", "ArrowDown", R.string.key_desc_arrow_down, repeatable = true),
        KeyItem.Button("→", "ArrowRight", R.string.key_desc_arrow_right, repeatable = true),
    )

    val defaults: List<KeyPage> = listOf(
        // Page 1: Essential coding keys
        KeyPage(listOf(
            KeyItem.Button("tab", "Tab", R.string.key_desc_tab),
            KeyItem.Button("esc", "Escape", R.string.key_desc_escape),
            KeyItem.Button("ctrl", "Ctrl", R.string.key_desc_ctrl, isToggle = true),
            KeyItem.Button("alt", "Alt", R.string.key_desc_alt, isToggle = true),
            KeyItem.Button("shift", "Shift", R.string.key_desc_shift, isToggle = true),
            KeyItem.GesturePad,
            KeyItem.Button("{}", "{", R.string.key_desc_curly_braces,
                alternates = listOf(
                    AlternateKey("[", "[", R.string.key_desc_left_bracket),
                    AlternateKey("<", "<", R.string.key_desc_less_than),
                )),
            // `)` is here because no other route on the row reaches it. The key
            // itself sends `(`, and a latched Shift cannot resolve the pair the
            // way it resolves `}` over `]`: shiftedForm returns `(` unchanged
            // because it already requires Shift, and `)` sits on Digit0, which
            // no page carries. Auto-closing brackets supply it most of the time,
            // which is why it went unnoticed, and never when the pair was not
            // auto-closed or the setting is off.
            KeyItem.Button("()", "(", R.string.key_desc_parentheses,
                alternates = listOf(
                    AlternateKey(")", ")", R.string.key_desc_closing_parenthesis),
                    AlternateKey("]", "]", R.string.key_desc_right_bracket),
                    AlternateKey(">", ">", R.string.key_desc_greater_than),
                )),
        )),
        // Page 2: Common symbols
        KeyPage(listOf(
            KeyItem.Button(";", ";", R.string.key_desc_semicolon),
            KeyItem.Button(":", ":", R.string.key_desc_colon),
            KeyItem.Button("\"", "\"", R.string.key_desc_double_quote,
                alternates = listOf(
                    AlternateKey("'", "'", R.string.key_desc_apostrophe),
                    AlternateKey("`", "`", R.string.key_desc_backtick),
                )),
            KeyItem.Button("/", "/", R.string.key_desc_forward_slash,
                alternates = listOf(AlternateKey("\\", "\\", R.string.key_desc_backslash))),
            KeyItem.Button("|", "|", R.string.key_desc_pipe),
            KeyItem.Button("`", "`", R.string.key_desc_backtick,
                alternates = listOf(AlternateKey("~", "~", R.string.key_desc_tilde))),
            KeyItem.Button("&", "&", R.string.key_desc_ampersand),
            KeyItem.Button("_", "_", R.string.key_desc_underscore),
        )),
        // Page 3: Brackets & operators
        KeyPage(listOf(
            KeyItem.Button("[", "[", R.string.key_desc_left_bracket),
            KeyItem.Button("]", "]", R.string.key_desc_right_bracket),
            KeyItem.Button("<", "<", R.string.key_desc_less_than),
            KeyItem.Button(">", ">", R.string.key_desc_greater_than),
            KeyItem.Button("=", "=", R.string.key_desc_equals),
            KeyItem.Button("!", "!", R.string.key_desc_exclamation),
            KeyItem.Button("#", "#", R.string.key_desc_hash),
            KeyItem.Button("@", "@", R.string.key_desc_at_sign),
        )),
        // Pages 4 and 5: function and navigation keys. Nothing else on the row
        // reaches them. No other page carries one, and the trackpad emits arrows
        // only (TrackpadGesture.accumulate), so any binding on a function key or
        // on Home, End, PageUp and PageDown wanted a hardware keyboard.
        //
        // Sixteen keys are split over two pages of eight rather than crowded
        // onto one, and eight is a ceiling rather than a preference. Every
        // button gets LayoutParams(0, MATCH_PARENT, 1f) in KeyPageAdapter, so
        // LinearLayout measures it with an EXACTLY spec at its share of the row
        // and ExtraKeyButton's own 48dp minWidth cannot widen it back. Sixteen
        // on a 360dp portrait row leaves about 18.5dp a key, well under the
        // 48dp minimum touch target, and four-character labels like PgDn clip
        // rather than merely shrink. Eight leaves about 45dp, which is what
        // pages 2 and 3 already carry, and is still short: [forSmallestWidthDp]
        // is what takes the pages the rest of the way on a narrow phone.
        // Page 4: F1 to F8
        KeyPage(listOf(
            KeyItem.Button("F1", "F1", R.string.key_desc_f1),
            KeyItem.Button("F2", "F2", R.string.key_desc_f2),
            KeyItem.Button("F3", "F3", R.string.key_desc_f3),
            KeyItem.Button("F4", "F4", R.string.key_desc_f4),
            KeyItem.Button("F5", "F5", R.string.key_desc_f5),
            KeyItem.Button("F6", "F6", R.string.key_desc_f6),
            KeyItem.Button("F7", "F7", R.string.key_desc_f7),
            KeyItem.Button("F8", "F8", R.string.key_desc_f8),
        )),
        // Page 5: F9 to F12 and the four navigation keys
        KeyPage(listOf(
            KeyItem.Button("F9", "F9", R.string.key_desc_f9),
            KeyItem.Button("F10", "F10", R.string.key_desc_f10),
            KeyItem.Button("F11", "F11", R.string.key_desc_f11),
            KeyItem.Button("F12", "F12", R.string.key_desc_f12),
            KeyItem.Button("home", "Home", R.string.key_desc_home),
            KeyItem.Button("end", "End", R.string.key_desc_end),
            KeyItem.Button("PgUp", "PageUp", R.string.key_desc_page_up),
            KeyItem.Button("PgDn", "PageDown", R.string.key_desc_page_down),
        )),
        // Page 6: quick actions, kept last so that the five pages before it
        // are where they always were.
        quickActions,
    )

    fun pages(separateArrows: Boolean = false): List<KeyPage> {
        if (!separateArrows) return defaults
        val page1WithoutPad = KeyPage(defaults[0].items.filterNot { it is KeyItem.GesturePad })
        val arrowPage = KeyPage(separateArrowButtons)
        return listOf(page1WithoutPad, arrowPage) + defaults.drop(1)
    }

    /**
     * [pages], repacked so that no key on a row [smallestWidthDp] dp wide is
     * narrower than [MIN_TOUCH_TARGET_DP].
     *
     * That holds at every width, not only at the ones a phone has. The single
     * exception is a row with no room for even one item at that size, where the
     * loop below gives that item a page to itself and it is already as wide as
     * the row can make it. No window Android hands out is that narrow.
     *
     * The pages above are sized for the width this was built on. A row divides
     * itself exactly, so page 1's 8.5 shares are 48.4dp at 411dp and 42.4dp at
     * 360dp, which is a very common portrait width and well under the guideline;
     * at 320dp it is 37.6dp. Every key of every page is affected, on the control
     * this app's whole touch story rests on, so the fix cannot be per key.
     *
     * The argument is `smallestScreenWidthDp` rather than the current width,
     * deliberately. Rotating does not move it, so a phone turned on its side
     * keeps the portrait page count and gets keys wider than they need to be,
     * which is the harmless direction to be wrong in and costs no rebuild.
     *
     * Multi-window is the direction that is not harmless. The value tracks the
     * ACTIVITY's window, not the device, so dropping a full-screen session into
     * a narrow split-screen pane lowers it, and `MainActivity` declares
     * `smallestScreenSize` in its `configChanges`, so the activity survives
     * that resize. Keys sized for 411dp then divide a row half that wide and go
     * back under [MIN_TOUCH_TARGET_DP]. [ExtraKeyRow.onConfigurationChanged]
     * repacks for it, comparing this function's result against the pages the
     * row is already showing so that a change which does not move a page
     * boundary rebuilds nothing: a rebuild keeps the pager at the same page
     * number, which after a change of the page count shows other keys, and hands
     * the adapter's toggle map, which is where a latched modifier lives, across
     * by hand.
     *
     * Repacked from [defaults] rather than written out a second time: two hand-
     * maintained page sets is two places for a key to go missing from, and the
     * one nobody develops on is the one it goes missing from. Order is preserved,
     * so a key stays in the same neighbourhood it was in.
     *
     * The one exception to "the same neighbourhood" is the quick actions page,
     * which is packed on its own and put after the rest. Poured into the same
     * run it would be cut where the function keys end, and on a 360dp phone
     * Command Palette and Go to File would sit on a page with F12 and PgDn:
     * a page of shortcuts that is no longer a page. Packed alone, seven keys
     * fit one page at every width from 336dp (360dp phones and wider), and split
     * evenly (4 and 3) on narrower 320dp windows.
     */
    @JvmOverloads
    fun forSmallestWidthDp(smallestWidthDp: Int, separateArrows: Boolean = false): List<KeyPage> {
        // A width that cannot belong to a device is no information, not an
        // instruction to put one key on a page: `Configuration` reports
        // SMALLEST_SCREEN_WIDTH_DP_UNDEFINED, which is 0, for a value it has not
        // resolved, and 0 divided by anything would repack the row into one key
        // a page. 320dp is Android's own floor for a phone, so that is what an
        // unresolved width is read as. `<= 0` and not `== 0` because a negative
        // is just as much not a width, and would pack the same page per key.
        //
        // A sentinel test and NOT `coerceAtLeast(320)`, which is the shape this
        // guard first took. 320 is a floor on a phone's screen, and what arrives
        // here is a window's smallest side: the activity is resizeable and
        // declares `smallestScreenSize`, so a freeform or multi-pane window
        // narrower than that reports its real width and keeps this row alive
        // across the resize. A floor sizes those pages for 320 while the row
        // goes on dividing the width it actually has, which puts every key back
        // under [MIN_TOUCH_TARGET_DP] in exactly the case this function exists
        // for, and does it silently.
        val widthDp = if (smallestWidthDp <= 0) 320 else smallestWidthDp
        val maxTenths = widthDp * 10 / MIN_TOUCH_TARGET_DP
        val base = pages(separateArrows)
        if (base.all { page -> page.items.sumOf { it.weightTenths() } <= maxTenths }) {
            return base
        }
        if (!separateArrows) {
            val flowing = defaults.filter { it !== quickActions }.flatMap { it.items }
            return pack(flowing, maxTenths) + packEvenly(quickActions.items, maxTenths)
        }
        val page1 = base[0].items
        val arrowPage = base[1].items
        val middle = base.subList(2, base.size - 1).flatMap { it.items }
        val page1Packed = pack(page1, maxTenths)
        val firstPage = page1Packed.first()
        val page1Overflow = page1Packed.drop(1).flatMap { it.items }
        return listOf(firstPage) +
            packEvenly(arrowPage, maxTenths) +
            pack(page1Overflow + middle, maxTenths) +
            packEvenly(quickActions.items, maxTenths)
    }

    /**
     * Equal-weight [items] in order on the fewest pages that keep each under
     * [maxTenths], distributed evenly so a narrow screen does not strand a
     * single shortcut or arrow key alone on the final page.
     */
    private fun packEvenly(items: List<KeyItem>, maxTenths: Int): List<KeyPage> {
        if (items.isEmpty()) return emptyList()
        if (items.sumOf { it.weightTenths() } <= maxTenths) return listOf(KeyPage(items))
        val itemWeight = items.first().weightTenths()
        if (items.any { it.weightTenths() != itemWeight }) return pack(items, maxTenths)
        val maxPerPage = (maxTenths / itemWeight).coerceAtLeast(1)
        val pageCount = (items.size + maxPerPage - 1) / maxPerPage
        val baseSize = items.size / pageCount
        val extra = items.size % pageCount
        val packed = mutableListOf<KeyPage>()
        var index = 0
        for (page in 0 until pageCount) {
            val count = baseSize + if (page < extra) 1 else 0
            packed.add(KeyPage(items.subList(index, index + count)))
            index += count
        }
        return packed
    }

    /** [items] in order, on as few pages as keep each under [maxTenths]. */
    private fun pack(items: List<KeyItem>, maxTenths: Int): List<KeyPage> {
        val packed = mutableListOf<KeyPage>()
        var current = mutableListOf<KeyItem>()
        var tenths = 0
        for (item in items) {
            val share = item.weightTenths()
            // `current.isNotEmpty()` so an item wider than a whole row still gets
            // a page rather than an endless empty one. No device is that narrow;
            // the loop must terminate anyway.
            if (current.isNotEmpty() && tenths + share > maxTenths) {
                packed.add(KeyPage(current))
                current = mutableListOf()
                tenths = 0
            }
            current.add(item)
            tenths += share
        }
        if (current.isNotEmpty()) packed.add(KeyPage(current))
        // Avoid leaving a single orphan key (for example PgDn alone on 393dp
        // phones) when pulling one item from the previous page stays within
        // maxTenths and keeps at least two items on both pages.
        if (packed.size >= 2 && packed.last().items.size == 1) {
            val prev = packed[packed.lastIndex - 1].items
            val tail = packed.last().items
            if (prev.size >= 3 && prev.last().weightTenths() + tail.sumOf { it.weightTenths() } <= maxTenths) {
                packed[packed.lastIndex - 1] = KeyPage(prev.dropLast(1))
                packed[packed.lastIndex] = KeyPage(listOf(prev.last()) + tail)
            }
        }
        return packed
    }
}
