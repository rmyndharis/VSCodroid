package com.vscodroid.keyboard

import com.vscodroid.SourceScan
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * What one press of an extra key reports, and the premises the long-press
 * behaviour rests on.
 *
 * [ExtraKeyButton] is a `View` whose initialiser reaches resources, colours and
 * display metrics, so it cannot be constructed in a JVM unit test and its
 * gesture callbacks cannot be invoked here at all. Say that plainly rather than
 * write something that looks like coverage: what is pinned below is the
 * arithmetic of a press, the shape of the key row, and, by reading the source,
 * how the button configures its `GestureDetector`. What the detector then does
 * with a finger is `ExtraKeyButtonTouchInstrumentedTest`'s, on a device. Every
 * press goes through `emitPress`, so a tap, a hold and an assistive click
 * cannot report different things.
 */
class ExtraKeyPressStateTest {

    /** The button's source with comments blanked, so prose naming a call is not a call. */
    private fun button(): String = SourceScan.withoutComments(
        SourceScan.read("src/main/kotlin/com/vscodroid/keyboard/ExtraKeyButton.kt"),
    )

    /** The block every touch on the key goes through before and after the detector. */
    private fun touchListener(source: String): String = SourceScan.body(source, "setOnTouchListener {")

    /** What a touch's end does, with each run of whitespace made one space so a condition can wrap. */
    private fun touchEnd(): String = SourceScan.body(touchListener(button()), "MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->")
        .replace(Regex("""\s+"""), " ")

    /** The start of the condition under which a cancel puts a held modifier back. */
    private val restore = "if (event.action == MotionEvent.ACTION_CANCEL && before != null && before != isToggleActive"

    /**
     * The defect, as arithmetic.
     *
     * A long press on a modifier reported a hard-coded `true` while a tap
     * reported the flipped state. So a long press could only ever switch a
     * modifier on, never off, and it never told the button to change appearance
     * -- Ctrl went live inside `ExtraKeyRow` while the key still looked idle,
     * and the next tap then read as "switch on" from the button and arrived as
     * "switch off" at the row.
     *
     * Replacing this body with a constant `true` -- which is precisely the bug
     * -- turns the second assertion red.
     */
    @Test
    fun `a toggle reports the state it is moving to`() {
        assertTrue(pressedState(isToggle = true, isActive = false), "an idle modifier must switch on")
        assertFalse(
            pressedState(isToggle = true, isActive = true),
            "an active modifier must switch off; reporting a constant true is what made a long " +
                "press unable to release a modifier"
        )
    }

    /**
     * The other half, and what stops the test above being satisfiable by
     * inverting everything: an ordinary key is not a toggle and every press of
     * it is a press.
     */
    @Test
    fun `an ordinary key always reports a press`() {
        assertTrue(pressedState(isToggle = false, isActive = false))
        assertTrue(
            pressedState(isToggle = false, isActive = true),
            "a non-toggle has no active state to invert; `isActive` must not be consulted"
        )
    }

    /**
     * The premise behind not implementing auto-repeat, checked rather than
     * asserted in a comment.
     *
     * The keys that would justify repeating are Backspace and the arrows, and
     * neither is a button on this row: the soft keyboard owns backspace, and the
     * arrows come from the gesture pad, whose drag already emits them
     * continuously through three acceleration gears. What is left with no
     * alternates is Tab, Esc and punctuation, where a repeat turns one
     * over-long hold into `;;;;;;;;` in a source file.
     *
     * If this fails, someone has put a key on the row that wants repeating, and
     * the decision recorded beside `ExtraKeyButton.onLongPress` needs revisiting
     * rather than the test.
     */
    @Test
    fun `no key on the row is one that would want auto-repeat`() {
        val repeatWanting = setOf(
            "Backspace", "Delete", "ArrowUp", "ArrowDown", "ArrowLeft", "ArrowRight",
        )

        val offenders = KeyPages.defaults
            .flatMap { it.items }
            .filterIsInstance<KeyItem.Button>()
            .filter { it.value in repeatWanting }
            .map { it.value }

        assertEquals(
            emptyList<String>(), offenders,
            "these keys are on the default extra key row and are the kind that wants held-key repeat; " +
                "a hold on a default ExtraKeyButton presses once and deliberately does not repeat",
        )

        val separateModeButtons = KeyPages.pages(separateArrows = true)
            .flatMap { it.items }
            .filterIsInstance<KeyItem.Button>()
        val repeatableValues = separateModeButtons.filter { it.repeatable }.map { it.value }
        assertEquals(
            listOf("ArrowLeft", "ArrowUp", "ArrowDown", "ArrowRight"),
            repeatableValues,
            "only the four dedicated arrow buttons in separate-arrows mode may enable hold auto-repeat",
        )
        val unrepeatableOffenders = separateModeButtons
            .filter { it.value in repeatWanting && !it.repeatable }
            .map { it.value }
        assertEquals(
            emptyList<String>(),
            unrepeatableOffenders,
            "every repeat-wanting key in separate-arrows mode must set repeatable = true",
        )
    }

    /**
     * The coupling that decides what a hold on a modifier does.
     *
     * A key with alternates has a long press, which opens them, and a modifier
     * has one that switches it; `onLongPress` tells the two apart by whether the
     * key has alternates. The three modifiers have none, which is why holding
     * Ctrl past the long press latches it while the finger is still down. Give
     * one an alternate and a hold opens a popup instead, which `emitPress` and
     * the row's latch handling do not describe.
     */
    @Test
    fun `the modifier toggles have no alternates so a hold switches them`() {
        val toggles = KeyPages.defaults
            .flatMap { it.items }
            .filterIsInstance<KeyItem.Button>()
            .filter { it.isToggle }

        check(toggles.isNotEmpty()) { "no toggles found; this test would prove nothing" }
        for (toggle in toggles) {
            assertTrue(
                toggle.alternates.isEmpty(),
                "'${toggle.value}' is a toggle with alternates, so a hold on it now opens a popup " +
                    "instead of switching the modifier"
            )
        }
    }

    /**
     * Only a modifier or a key with alternates has a long press, so a swipe
     * from any other key presses nothing.
     *
     * The detector's long press fires once a finger has stayed inside the touch
     * slop for the long-press timeout, and every key used to press itself
     * there. A swipe across the row that starts slowly does exactly that, so the
     * key went out, then the pager took the drag and turned the page, and the
     * ACTION_CANCEL it sent could not take the key back. Measured on an API 36
     * emulator: F7 held 0.5 s and then swiped moved the caret and turned the
     * page.
     *
     * NEGATIVE CONTROL, measured: the button as it was at 54352514, which kept
     * the long press on for every key and pressed from `onLongPress`, and one
     * that turned it on in the `alternates` setter for keys with alternates
     * alone, both fail at the slice, deciding nothing at a touch. Turning the
     * long press on for every key or for keys with alternates alone, or
     * pressing from `onLongPress` for a key with alternates too, each fails an
     * assertion.
     */
    @Test
    fun `only a modifier, a repeatable arrow key, or a key with alternates has a long press`() {
        assertFalse(shouldEnableLongPress(isToggle = false, hasAlternates = false, repeatable = false))
        assertTrue(shouldEnableLongPress(isToggle = true, hasAlternates = false, repeatable = false))
        assertTrue(shouldEnableLongPress(isToggle = false, hasAlternates = true, repeatable = false))
        assertTrue(shouldEnableLongPress(isToggle = false, hasAlternates = false, repeatable = true))

        val source = button()
        assertTrue(
            source.contains("private val gestureDetector = GestureDetector(context,"),
            "the button no longer builds the detector this case reads, so its verdict is worth nothing",
        )

        val down = SourceScan.body(touchListener(source), "if (event.action == MotionEvent.ACTION_DOWN) {")
        assertTrue(
            down.contains("shouldEnableLongPress(isToggle, alternates.isNotEmpty(), repeatable)"),
            "the long press is not decided at each touch by shouldEnableLongPress. It reads:\n$down",
        )
        val longPress = SourceScan.body(source, "override fun onLongPress(")
        val modifier = SourceScan.body(longPress, "if (alternates.isEmpty()) {")
        assertFalse(
            longPress.replace(modifier, "").contains("emitPress()"),
            "a long press on a key with alternates delivers a press as well. It reads:\n$longPress",
        )
        assertTrue(
            source.contains("override fun onDetachedFromWindow()") &&
                source.contains("removeCallbacks(repeatRunnable)"),
            "ExtraKeyButton must cancel repeat callbacks on detach to avoid leaking messages",
        )
    }

    /**
     * Holding a modifier latches it at the long press, and a drag the pager
     * takes leaves it as it was before the touch.
     *
     * The latch has to be on while the finger is still down, so that what is
     * typed during the hold meets it as it would after a tap: the modifier
     * interceptor acts on a letter only while Ctrl is latched. A latch that came
     * on release would let a letter typed during the hold go out plain and meet
     * the keystroke after it instead. A slow swipe that starts on Ctrl reaches
     * the same long press before the pager takes the drag, so the ACTION_CANCEL
     * that follows has to switch the latch back, or the swipe latches Ctrl.
     *
     * NEGATIVE CONTROL, measured: the button with the long press on only for
     * keys with alternates fails at the slice, its `onLongPress` having no
     * branch for a modifier. Dropping the switch from that branch, noting the
     * latch after it, or dropping the switch back on ACTION_CANCEL each fails
     * an assertion.
     */
    @Test
    fun `a modifier held past the long press latches, and a drag the pager takes puts it back`() {
        val source = button()
        val modifier = SourceScan.body(SourceScan.body(source, "override fun onLongPress("), "if (alternates.isEmpty()) {")
        val recorded = modifier.indexOf("latchBeforeHold = isToggleActive")
        assertTrue(
            recorded >= 0 && modifier.indexOf("emitPress()") > recorded,
            "a hold on a modifier does not latch it while the finger is down, or switches it before " +
                "noting where it was. It reads:\n$modifier",
        )
        val end = touchEnd()
        assertTrue(
            end.contains(restore) && SourceScan.body(end.substringAfter(restore), ") {").contains("emitPress()"),
            "a drag the pager takes after a hold leaves the modifier as the hold switched it. " +
                "It reads:\n$end",
        )
    }

    /**
     * A swipe by another finger leaves a modifier held under the first as the
     * hold switched it.
     *
     * The pager drags with the finger that went down last and cancels every key
     * under a finger when it takes the drag, so the cancel that reaches a held
     * Ctrl can be another finger's swipe. Holding Ctrl with one thumb and
     * swiping to F5 with the other is how Ctrl+F5 is reached, and a cancel that
     * switched Ctrl back there too would make that run F5. The cancel cannot say
     * whose drag it was, so the row counts the fingers on it before the pager
     * sees an event, and every key asks it.
     *
     * NEGATIVE CONTROL, measured: the button, adapter and row with no finger
     * count, whose cancel put a held modifier back whichever finger swiped,
     * fail the first assertion. Dropping the question from the cancel, the
     * adapter not handing it on, the row answering one finger or more,
     * counting after the pager has seen the event, counting a finger in its
     * own lift, or counting the pointers of a cancel, each fails an assertion.
     */
    @Test
    fun `a cancel with another finger on the row leaves a held modifier latched`() {
        val end = touchEnd()
        assertTrue(
            end.contains("$restore && !anotherFingerOnRow() ) {"),
            "a cancel puts a held modifier back whichever finger the pager took the drag from. " +
                "It reads:\n$end",
        )
        val adapter = SourceScan.body(
            SourceScan.withoutComments(SourceScan.read("src/main/kotlin/com/vscodroid/keyboard/KeyPageAdapter.kt")),
            "override fun onBindViewHolder(",
        )
        assertTrue(
            adapter.contains("anotherFingerOnRow = this@KeyPageAdapter.anotherFingerOnRow"),
            "the adapter does not hand its keys the row's answer, so each asks a default that " +
                "sees no other finger. It reads:\n$adapter",
        )
        val row = SourceScan.withoutComments(SourceScan.read("src/main/kotlin/com/vscodroid/keyboard/ExtraKeyRow.kt"))
        val setup = SourceScan.body(row, "private fun setupAdapter(")
        assertTrue(
            setup.contains("anotherFingerOnRow = { fingersDown > 1 },"),
            "the row does not answer whether another finger is on it. It reads:\n$setup",
        )
        val dispatch = SourceScan.body(row, "override fun dispatchTouchEvent(ev: MotionEvent): Boolean")
        val count = SourceScan.body(dispatch, "when (ev.actionMasked) {")
        assertTrue(
            dispatch.indexOf("super.dispatchTouchEvent(ev)") > dispatch.indexOf(count),
            "the row does not count its fingers before the pager sees the event, so a key the " +
                "pager cancels from inside the dispatch reads the count of the event before. " +
                "It reads:\n$dispatch",
        )
        assertTrue(
            count.contains("MotionEvent.ACTION_CANCEL -> fingersDown = 0") &&
                count.contains("MotionEvent.ACTION_POINTER_UP -> fingersDown = ev.pointerCount - 1") &&
                count.contains("else -> fingersDown = ev.pointerCount"),
            "the row counts a finger in its own lift, reads pointers from a cancel, or fails " +
                "to reset fingersDown on ACTION_CANCEL, leaving a stale count after a cancelled " +
                "multi-finger gesture. It reads:\n$count",
        )
    }

    /**
     * A row standing down drops the latch a hold would put back.
     *
     * The keyboard going away takes the row down and clears every latch, but
     * going GONE sends the key under a finger no cancel, and that finger still
     * reaches the key. So a hold that has switched a lit Ctrl off can slide on
     * once the keyboard is gone, the pager takes the drag, and without the drop
     * its cancel would switch Ctrl back on, on the row and on the page, with the
     * row hidden. The user guide says all three modifiers clear when the
     * keyboard hides.
     *
     * NEGATIVE CONTROL, measured: the button, adapter and row with no
     * `dropPendingRestore`, whose stand-down cleared the latches but not the
     * one a hold had noted, fail the first assertion. Dropping the call from
     * the stand-down, making it on every inset dispatch instead, which would
     * also drop the latch while the row stays up, the adapter reaching no key,
     * and the key keeping its latch each fail an assertion.
     */
    @Test
    fun `a row standing down drops the latch a hold would put back`() {
        val row = SourceScan.withoutComments(SourceScan.read("src/main/kotlin/com/vscodroid/keyboard/ExtraKeyRow.kt"))
        val hiding = SourceScan.body(SourceScan.body(row, "fun setupWithRootView("), "if (!showRow)")
        assertTrue(
            hiding.contains("resetModifiersIfNeeded()") && hiding.contains("adapter.dropPendingRestores()"),
            "the row stands down leaving a hold able to put back a latch it had switched off, " +
                "so a slide after the keyboard went away latches the modifier again. It reads:\n$hiding",
        )
        val adapter = SourceScan.body(
            SourceScan.withoutComments(SourceScan.read("src/main/kotlin/com/vscodroid/keyboard/KeyPageAdapter.kt")),
            "fun dropPendingRestores()",
        )
        assertTrue(
            adapter.contains("toggleButtons.values.forEach(ExtraKeyButton::dropPendingRestore)"),
            "the adapter does not reach the modifiers, the only keys a hold notes a latch on. " +
                "It reads:\n$adapter",
        )
        val drop = SourceScan.body(button(), "fun dropPendingRestore()")
        assertTrue(
            drop.contains("latchBeforeHold = null"),
            "the key keeps the latch its hold would put back. It reads:\n$drop",
        )
    }

    /**
     * Two quick taps on a key are two presses.
     *
     * The listener is a `SimpleOnGestureListener`, which is also an
     * `OnDoubleTapListener`, and the detector looks for double taps whenever it
     * has one: a second tap within 300 ms of the first went to `onDoubleTap`,
     * which the button does not override, and never became a press. Measured on
     * an API 36 emulator: two taps on F7 about 200 ms apart moved the caret
     * once, 650 ms apart twice.
     *
     * NEGATIVE CONTROL, measured: the button as it was at 54352514 fails at the
     * slice, having no setup block for the detector; dropping only
     * `setOnDoubleTapListener(null)` fails the assertion.
     */
    @Test
    fun `a second quick tap on a key is a second press`() {
        val setup = SourceScan.body(button(), "}).apply {")
        assertTrue(
            setup.contains("setOnDoubleTapListener(null)"),
            "the detector still looks for double taps, so the second of two quick taps on a key " +
                "is dropped. It reads:\n$setup",
        )
    }
}
