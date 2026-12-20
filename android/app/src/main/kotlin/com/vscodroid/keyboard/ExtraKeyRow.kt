package com.vscodroid.keyboard

import android.content.Context
import android.content.res.Configuration
import android.graphics.Point
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.text.TextUtils
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.viewpager2.widget.ViewPager2
import com.vscodroid.R
import com.vscodroid.util.Logger

/**
 * Diameter of one page dot, and the floor the page-indicator band reserves so a
 * latched-modifier badge appearing beside the dots cannot change the height of
 * the row. Named rather than repeated: the two sites have to agree or the band
 * moves the moment a modifier is latched.
 */
private const val DOT_SIZE_DP = 8

/**
 * Height of the swipeable key pages, which is the larger half of what this row
 * costs the page below it. Named because [ExtraKeyRow.rowHeightPx] has to agree
 * with the layout parameter it is derived from.
 */
private const val PAGER_HEIGHT_DP = 56

/**
 * How much page has to survive this row before it is allowed to take any.
 *
 * The row takes its height OUT of the WebView rather than covering it, which is
 * the whole point of the vertical layout it sits in, and until now it took that
 * height whatever was left. On a landscape phone there is nothing left to take:
 * measured on an API 36 emulator at 1080x2424, density 2.625, the keyboard's own
 * inset is 662px of a 1080px window and the status bar another 137px, so with this
 * row's 197px the page was handed 84px, about 32dp. The title bar and the status
 * bar overlapped and no line of the file showed at all, so the row was offering
 * keys for an editor nobody could see.
 *
 * This is a threshold for taking, NOT a promise of what is left. Landscape on a
 * phone gives the page 107dp once the row stands down, which is still cramped:
 * the keyboard alone is 61% of that window and nothing here can change it. What
 * the number says is that a row costing 75dp is not worth paying for out of a
 * page that would then hold less than a title bar, a tab strip and a line. Above
 * the threshold nothing changes at all, which is every phone in portrait and every
 * tablet in either orientation.
 *
 * Suppressing the row rather than shrinking it, because there is no shrink worth
 * having. The pages are already at [MIN_TOUCH_TARGET_DP], the accessibility floor
 * every key is sized against, so the only height that could be given back without
 * going under it is the page-indicator band, about 19dp against a shortfall near
 * 90. What suppression costs is real and is not softened here: Tab, Escape, the
 * modifiers, the arrows and every bracket go with it, and in a terminal that
 * includes Ctrl+C. It buys the only thing that makes any of them useful, which is
 * being able to see what they did.
 */
private const val MIN_PAGE_HEIGHT_DP = 120

/**
 * The page height that clears [ExtraKeyRow.suppressedForHeight] again.
 *
 * Twice [MIN_PAGE_HEIGHT_DP], so nothing that merely nudges the boundary can
 * toggle the row, and a portrait phone with the keyboard up is comfortably past
 * it: measured on an API 36 emulator at 1080x2424, portrait with the keyboard
 * up leaves the page 1202px, which is 458dp.
 */
private const val RELEASE_PAGE_HEIGHT_DP = MIN_PAGE_HEIGHT_DP * 2

class ExtraKeyRow @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : LinearLayout(context, attrs, defStyleAttr) {

    private val tag = "ExtraKeyRow"

    var keyInjector: KeyInjector? = null

    // The modifiers are not stored here. These read and write the adapter's
    // toggle map, which is also what a (re)bound button is painted from, so the
    // value handed to KeyInjector and the value on screen are one value rather
    // than two kept equal by hand. Writing one repaints the live button too, so
    // no site has to remember a second call, forgetting that is what left this
    // row believing Ctrl was held while the map it paints from said otherwise.
    private var ctrlActive: Boolean
        get() = adapter.isToggleActive("Ctrl")
        set(value) { adapter.setToggleState("Ctrl", value); updateModifierBadge() }

    private var altActive: Boolean
        get() = adapter.isToggleActive("Alt")
        set(value) { adapter.setToggleState("Alt", value); updateModifierBadge() }

    private var shiftActive: Boolean
        get() = adapter.isToggleActive("Shift")
        set(value) { adapter.setToggleState("Shift", value); updateModifierBadge() }

    /**
     * The pages this row shows, sized for the window it is in.
     *
     * A var, because `smallestScreenWidthDp` tracks the ACTIVITY's window and
     * not the device: dropping a full-screen session into a narrow split-screen
     * pane lowers it, `MainActivity` declares `smallestScreenSize` in its
     * `configChanges` so the activity survives that resize, and a row that kept
     * the page set it was built with went on dividing a much narrower window by
     * it, putting every key back under [MIN_TOUCH_TARGET_DP] until the activity
     * was next created. [onConfigurationChanged] repacks it. Rotation does not
     * reach that, because the smallest side of a screen does not change when it
     * turns.
     */
    private var pages: List<KeyPage> =
        KeyPages.forSmallestWidthDp(resources.configuration.smallestScreenWidthDp)

    private val viewPager: ViewPager2
    private val dotContainer: LinearLayout
    private val dots = mutableListOf<ImageView>()

    /**
     * What is latched, for a user who has swiped away from the modifiers.
     *
     * Ctrl, Alt and Shift live on page 1 only, and a latch deliberately survives
     * a page swipe: Ctrl+F5 is not reachable any other way, since the function
     * keys are on a later page. That left the latch reported by the button's own
     * background and by nothing else, and that button is off screen from every
     * page but the first, so swiping to F5 with a forgotten Ctrl ran Ctrl+F5 with
     * no cue anywhere. The dots beside it report the page and nothing more.
     */
    private val modifierBadge = TextView(context).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        setTextColor(context.getColor(R.color.colorPrimaryText))
        // Off, so the height this reports is its line height and nothing else.
        // The container below reserves exactly that, and a font-padding band
        // that varies by typeface would make the reservation wrong.
        includeFontPadding = false
        // One line, whatever the font scale. This sits in a horizontal
        // LinearLayout with WRAP_CONTENT width, so it is measured against
        // whatever the dots left over: on a 320dp phone that is 9 dots (or 10
        // with separate arrows) plus an 8dp margin against "Ctrl+Alt+Shift" at
        // the largest accessibility font scale, and a second line would take
        // the band past the floor reserved for it and resize the WebView on
        // every latch again. Ellipsized rather than clipped so the cut is
        // legible as a cut.
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        visibility = View.GONE
        // Drawn only. What it means is published on `dotContainer` instead, by
        // [pageIndicatorText]. That container carries a description of its own,
        // and a ViewGroup that speaks is where a reader stops: a description on
        // a non-actionable child inside it is collapsed into the parent's and
        // read by nobody. The dots beside it are excluded for the same reason.
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    private lateinit var adapter: KeyPageAdapter

    /** True while [separateArrowKeys] or [onConfigurationChanged] rebuilds the pager. */
    private var repacking = false

    /** The alternates window, while one is open. See [showLongPressPopup]. */
    private var longPressPopup: LongPressPopup? = null

    /**
     * How many fingers are on the row, as of the touch event it last passed on.
     * See [dispatchTouchEvent], and [ExtraKeyButton.anotherFingerOnRow] for the
     * one question it answers.
     */
    private var fingersDown = 0

    /**
     * How many modifier triples have been pushed at the page.
     *
     * Not a modifier's state and not a copy of one: the row keeps none of that,
     * and `ExtraKeyToggleStateTest` holds it to that. This counts pushes, which
     * is the one thing about the page the poll cannot read back off it.
     *
     * The answer to [KeyInjector.queryModifierState] is a snapshot the renderer
     * took when the query script ran, and scripts run in the order they were
     * submitted, so a push made after the query was submitted cannot be in that
     * answer: the modifier the user has just latched comes back clear. Read
     * before the question and again in the answer, this is what separates "the
     * page has spent this modifier", which is what the poll exists to notice,
     * from "the page has not been told about it yet", which looks identical.
     */
    private var modifierPushCount = 0

    /**
     * Polls JS modifier flags to detect when the soft keyboard consumed a modifier.
     * When the JS interceptor handles Ctrl+key from the soft keyboard, it resets the
     * JS flags. This runnable detects that and syncs the Kotlin visual state.
     *
     * Shift is spent by the same listener without being intercepted, so it arrives
     * here too. It has to: the row itself clears a Shift only after one of its own
     * keys and when it hides, and the poll only stops once every modifier is idle,
     * so a latch that never came back false would leave this round trip running
     * for as long as the keyboard was open.
     */
    private val modifierSyncRunnable: Runnable = object : Runnable {
        /**
         * The one [KeyInjector.queryModifierState] allowed to be waiting for its
         * answer, held as the injector that was asked. See [OutstandingModifierQuery].
         *
         * The re-post below is unconditional, which is what keeps the chain alive
         * when no answer ever comes. On its own that also gave up the bound the old
         * callback-anchored re-post got for free: a renderer slow to reply was sent
         * a fresh query every 200 ms with nothing waiting on the last one, for as
         * long as a modifier stayed latched. Asking again only once the previous
         * answer is in restores exactly one outstanding query, without making the
         * poll depend on an answer arriving. Only once, or after a bounded silence:
         * a reply lost while the injector that owes it is still this row's is
         * displaced by nothing, and a slot with no way out of that is a poll that
         * ticks forever without ever asking again.
         *
         * On the runnable rather than on the row, because it is the poll's own
         * bookkeeping and no other member reads it. It is deliberately not a
         * modifier's state, which this class keeps nowhere and reads from the
         * adapter instead; `ExtraKeyToggleStateTest` holds the row to that.
         */
        private val outstanding = OutstandingModifierQuery()

        override fun run() {
            val injector = keyInjector
            if (injector == null) {
                // There is no page on the other side to be holding a modifier
                // for. The injector is dropped when the renderer dies
                // (MainActivity.recreateWebView), and the page that was told
                // about this latch went with it, so a row still painted as
                // latched is promising a modifier to a page that never heard of
                // it. Clearing also ends the chain, at a place that decided to.
                //
                // Reached only where no replacement injector has arrived: the
                // Activity being destroyed, and the crash during a cold start,
                // where recreateWebView rebuilds the injector through loadVSCode
                // and therefore only once a port is bound. A crash with the
                // editor up hands this row a new injector on the same main
                // thread turn, before this tick runs at all. Either way the
                // answer still owed is owed by an injector that is gone, so it
                // is given up here rather than left standing over the next one.
                outstanding.abandon()
                resetModifiersIfNeeded()
                return
            }
            // Queued before the question is asked, never from inside its answer.
            // That answer comes back through WebView.evaluateJavascript, and on
            // the renderer-crash path the WebView being asked is destroyed before
            // it can reply, so a re-post living in the callback ended the poll for
            // good on precisely the event it exists to recover from: the
            // replacement page starts with every flag clear while this row still
            // shows Ctrl held, and nothing else clears a modifier while the
            // keyboard is up. Ending the chain is now stated rather than implied,
            // below and in startModifierSync and resetModifiersIfNeeded, which are
            // the three places that know it should stop.
            postDelayed(modifierSyncRunnable, 200)
            // The tick is what survives an answer that never comes; the answer is
            // what says whether asking again is worth anything. See [outstanding]
            // for why the two are separated, and [OutstandingModifierQuery] for why
            // the question is "does this injector owe an answer" rather than "is an
            // answer owed": the second is unanswerable once the injector that owed
            // it is gone, and stays true for the life of the row.
            if (!outstanding.claim(injector)) return
            // Taken before the question, because [modifierPushCount] is only
            // meaningful against the moment the query was submitted.
            val pushedWhenAsked = modifierPushCount
            injector.queryModifierState { jsCtrl, jsAlt, jsShift ->
                if (!outstanding.release(injector)) {
                    // An answer about a page this row no longer has: it was asked
                    // of an injector that has since been replaced or dropped. Its
                    // flags describe a page that is gone, and releasing here would
                    // free the claim the current injector's query is holding.
                    return@queryModifierState
                }
                if (modifierPushCount != pushedWhenAsked) {
                    // A modifier was latched while this answer was in the air, so
                    // the answer predates it and reports it as clear. Applying it
                    // would darken the key the user has just pressed while the
                    // page goes on holding the modifier, and this is the one
                    // place a modifier is cleared without pushing the new value
                    // out, so nothing would correct that: the next ordinary
                    // character typed on the soft keyboard is cancelled and
                    // delivered as a chord instead. Ending the chain is skipped
                    // with the rest; the push that moved the count came from
                    // handleKeyAction, which calls startModifierSync after it and
                    // is the site that decides whether the poll goes on at all.
                    return@queryModifierState
                }
                if (ctrlActive && !jsCtrl) {
                    ctrlActive = false
                    Logger.d(tag, "Ctrl consumed by soft keyboard")
                }
                if (altActive && !jsAlt) {
                    altActive = false
                    Logger.d(tag, "Alt consumed by soft keyboard")
                }
                if (shiftActive && !jsShift) {
                    shiftActive = false
                    Logger.d(tag, "Shift consumed by soft keyboard")
                }
                if (!ctrlActive && !altActive && !shiftActive) {
                    removeCallbacks(modifierSyncRunnable)
                }
            }
        }
    }

    init {
        orientation = VERTICAL
        // A real arrow the page leaves unused makes the WebView hand focus to the
        // nearest focusable view, and ViewPager2's RecyclerView below it is one,
        // even in touch mode; losing focus hides the keyboard. Nothing on the row
        // needs input focus: its keys are not focusable (ExtraKeyButton).
        descendantFocusability = FOCUS_BLOCK_DESCENDANTS
        setBackgroundColor(context.getColor(R.color.colorSurface))

        // ViewPager2 for swipeable key pages
        viewPager = ViewPager2(context).apply {
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, dpToPx(PAGER_HEIGHT_DP))
            offscreenPageLimit = 1
        }
        addView(viewPager)

        // Dot page indicator
        dotContainer = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER
            // A floor, so latching a modifier cannot change the height of the
            // row. The badge is GONE until something is latched, and with a
            // plain WRAP_CONTENT container the tallest child was an 8dp dot one
            // moment and an 11sp text line the next. Measured before this floor
            // existed, by reading the view bounds out of `dumpsys activity top`
            // on an API 37 emulator at density 2.625: the row went 184px to 202px
            // the moment Ctrl was latched and the WebView beside it 1215px to
            // 1197px. With the floor the row is 202px in both states there, and
            // 269px in both at density 3.5. Without it the workbench relaid out on
            // Ctrl press and an open terminal took a PTY resize with it.
            //
            // Derived from the badge's own paint rather than written in dp,
            // because the badge grows with the user's font scale and a literal
            // would start clipping it at the first step above the default.
            //
            // descent-ascent, not bottom-top: the badge sets includeFontPadding
            // false and is held to one line, and that is the pair a single-line
            // TextView measures itself with. top and bottom are the font's
            // padded extents, so reserving those would leave a band taller than
            // any badge that fills it, by a margin that varies by typeface.
            val badgeMetrics = modifierBadge.paint.fontMetricsInt
            minimumHeight = maxOf(dpToPx(DOT_SIZE_DP), badgeMetrics.descent - badgeMetrics.ascent)
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = dpToPx(2)
                bottomMargin = dpToPx(4)
            }
        }
        addView(dotContainer)

        setupAdapter()
        setupDots()
        setupPageChangeCallback()
    }

    /**
     * What this row costs the page, decided before it has ever been measured.
     *
     * The inset listener has to know the cost while the row is still GONE, when
     * its measured height is zero, so this is derived from the same three figures
     * the views above are built from rather than read back off them. The band's
     * floor is [android.view.View.getMinimumHeight] rather than a literal because
     * the badge grows with the user's font scale, which is exactly why the floor
     * is derived from paint metrics up there.
     *
     * Pinned against the real measurement by
     * `KeyRowAccessibilityInstrumentedTest.latchingAModifierDoesNotChangeTheHeightOfTheRow`,
     * so this copy cannot drift from the row it is describing without a test
     * saying so.
     */
    val rowHeightPx: Int
        get() = dpToPx(PAGER_HEIGHT_DP) + dotContainer.minimumHeight + dpToPx(2) + dpToPx(4)

    private var densityDpi = resources.configuration.densityDpi

    /**
     * Whether the row has stood down because the page had no height to spare.
     *
     * Latched rather than recomputed per dispatch. Insets are re-dispatched on
     * every change in the keyboard's own height, and an emoji panel or a voice
     * panel moves the boundary; a row appearing and disappearing under a user's
     * thumb would relayout the workbench and resize every PTY with it each time.
     * That is the same cost the band floor above exists to prevent.
     *
     * It is released two ways, and the second is not redundant. The keyboard
     * going away clears it outright. So does the page growing back past
     * [RELEASE_PAGE_HEIGHT_DP], which is what a rotation back to portrait does
     * while the keyboard stays up: without that, the row would stay gone for the
     * rest of the typing session on a screen with room for it. Measured on an
     * API 36 emulator, that rotation happens to take the keyboard down and back
     * up, which clears the latch by the first route; but whether an IME does
     * that is the IME's business and not something to depend on.
     *
     * The release threshold is deliberately far above the suppress threshold
     * rather than equal to it. Equal thresholds oscillate: a panel that moves
     * the page a pixel either side of the line would toggle the row on every
     * inset dispatch, which is the cost this latch exists to avoid.
     */
    private var suppressedForHeight = false

    /**
     * Whether the soft keyboard was up at the last inset dispatch, or null before
     * the first. The page reads it: the touch menu script keeps focus in the editor
     * only while the keyboard is up, because that is when moving it resizes the
     * window.
     */
    var imeVisible: Boolean? = null
        private set

    /** Called on the main thread when [imeVisible] changes. */
    var onImeVisibilityChanged: ((Boolean) -> Unit)? = null

    /**
     * Whether the user has turned the row off, with VSCodroid: Toggle Extra Key Row.
     *
     * For typing on a hardware keyboard, which carries every key the row offers,
     * while the soft keyboard stays up beside it: some keyboard apps keep a
     * toolbar or the whole keyboard showing, and the row then takes its height out
     * of the editor for nothing. Persisted by `MainActivity`, which is the only
     * writer.
     *
     * The setter decides nothing itself. It asks for a fresh inset dispatch, and
     * the listener below folds this into the one decision it already makes, so
     * hiding leaves through the same branch the keyboard going away does: the
     * alternates window is dismissed and a latched modifier is cleared on the page
     * as well as on the row. Writing `visibility` here would skip both, and the
     * next letter typed on the soft keyboard would go out as a chord.
     */
    var hiddenByUser = false
        set(value) {
            if (field == value) return
            field = value
            ViewCompat.requestApplyInsets(this)
        }

    /**
     * Whether the last key typed came from a hardware keyboard and no finger has
     * left the screen since, as `MainActivity` tells it through [HardwareTyping].
     *
     * The same row-off decision as [hiddenByUser], reached automatically for the
     * length of a run of typing: the row repeats keys a hardware keyboard has, and
     * a soft keyboard kept up beside one gave it height of the editor for
     * nothing. Transient where that one is persisted, because it is what the row
     * does for now and not a choice, so a restart starts with the row where the
     * soft keyboard puts it. It folds into the one decision below for the same
     * reason the other does: leaving by the door the keyboard going away uses
     * dismisses the alternates window and clears a latched modifier on the page as
     * well as on the row.
     */
    var hiddenForHardwareKeyboard = false
        set(value) {
            if (field == value) return
            field = value
            ViewCompat.requestApplyInsets(this)
        }

    /**
     * Whether the row replaces the swipeable trackpad on page 1 with four
     * separate arrow buttons on their own page.
     *
     * Derived from [pages] so the row holds no second copy of its layout state
     * and cannot disagree with the pages currently bound.
     */
    var separateArrowKeys: Boolean
        get() = pages.none { page -> page.items.any { it is KeyItem.GesturePad } }
        set(value) {
            if (separateArrowKeys == value) return
            longPressPopup?.dismiss()
            longPressPopup = null
            val selectedPage = viewPager.currentItem
            pages = KeyPages.forSmallestWidthDp(resources.configuration.smallestScreenWidthDp, value)
            val targetPage = selectedPage.coerceAtMost(pages.lastIndex)
            repacking = true
            try {
                setupDots(targetPage)
                setupAdapter()
                viewPager.setCurrentItem(targetPage, false)
                updateDots(targetPage)
            } finally {
                repacking = false
            }
            requestLayout()
            ViewCompat.requestApplyInsets(this)
        }

    fun setupWithRootView(rootView: View) {
        ViewCompat.setOnApplyWindowInsetsListener(rootView) { v, insets ->
            // The display cutout is its own inset type, not part of systemBars().
            // Portrait hides that: the status bar is at least as tall as the
            // cutout. Landscape does not: the punch-hole sits on a side edge
            // where systemBars() reports 0, putting the camera over the
            // activity bar. Combining the types takes the max per edge.
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            val imeVisible = insets.isVisible(WindowInsetsCompat.Type.ime())

            // Pad container: top for status bar, bottom for max(nav bar, keyboard).
            // This ensures the WebView content area shrinks when the keyboard opens.
            // The container is a vertical LinearLayout, so this row then takes its
            // own height out of the WebView rather than covering the page.
            val bottomInset = maxOf(bars.bottom, ime.bottom)
            v.setPadding(bars.left, bars.top, bars.right, bottomInset)

            // What the page would be left with if this row took its height too.
            //
            // The window's own height, not the root view's: this runs during the
            // inset dispatch, before the traversal that would give the view a
            // height for this configuration, so reading the view here would answer
            // for the previous one. [windowHeightPx] takes it from the configuration,
            // which is already updated, and says why below Android 15 that is not
            // the display metrics alone.
            val pageHeightPx = windowHeightPx(insets) - bars.top - bottomInset - rowHeightPx
            if (!imeVisible) {
                suppressedForHeight = false
            } else if (pageHeightPx < dpToPx(MIN_PAGE_HEIGHT_DP)) {
                suppressedForHeight = true
            } else if (pageHeightPx >= dpToPx(RELEASE_PAGE_HEIGHT_DP)) {
                suppressedForHeight = false
            }
            val showRow = imeVisible && !suppressedForHeight && !hiddenByUser && !hiddenForHardwareKeyboard
            if (this.imeVisible != imeVisible) {
                this.imeVisible = imeVisible
                onImeVisibilityChanged?.invoke(imeVisible)
            }

            visibility = if (showRow) View.VISIBLE else View.GONE
            // Standing down for height leaves through the same door the keyboard
            // going away already used, and needs everything that is done there.
            if (!showRow) {
                // The popup is a window of its own and the row going GONE does
                // not take it with it: nothing here is its parent. Measured on an
                // API 37 emulator, long press `{}`, then let the keyboard go: the
                // row disappears and the two alternates are left floating over
                // the middle of the editor, with no key under them and nothing to
                // say what they belong to. Dismissing it here is the same
                // reasoning as the modifier reset beside it: the row is leaving,
                // so everything it put on the screen leaves with it.
                //
                // It cannot fire while a popup is legitimately open, and that is
                // measured rather than assumed: the popup sets
                // INPUT_METHOD_NOT_NEEDED so the IME goes on targeting the
                // activity window, and on an API 37 emulator a Ctrl latched on
                // the row was still latched with the alternates up, which the
                // reset on this same branch would have cleared had the branch
                // run.
                longPressPopup?.dismiss()
                longPressPopup = null
                resetModifiersIfNeeded()
                // A hold under way outlives the row: going GONE sends its key no
                // cancel and the finger can still slide. The cancel the pager
                // then sends would put back a latch the hold had switched off,
                // latching a modifier after the reset above, on a row that is
                // gone.
                adapter.dropPendingRestores()
            }
            Logger.d(
                tag,
                "IME visible=$imeVisible, bottomInset=$bottomInset, " +
                    "pageHeight=${pageHeightPx}px, row=${if (showRow) "shown" else "hidden"}"
            )
            insets
        }
    }

    private fun setupAdapter() {
        // A replacement takes the latches before it is attached, never after.
        // Attaching it removes the pages of the adapter it replaces, which
        // cancels a touch still on one of their keys from inside the swap: a
        // modifier its hold had switched can be switched back, and a trackpad
        // drag ends, which spends the latches. Both go through this row, which
        // pushes what the adapter holds and starts or stops the poll from it.
        // Written back after the swap, the latches would repaint the row over
        // whatever the swap had done, unpushed and unpolled: a hold's cancel
        // switches a modifier back on both sides, and the write-back would
        // undo that on the row alone. While they were written back there, a
        // resize during a trackpad drag left its latch unspent, lit on the row
        // and held on the page, with the poll stopped.
        val carried = if (::adapter.isInitialized) Triple(ctrlActive, altActive, shiftActive) else null
        adapter = KeyPageAdapter(
            pages = pages,
            onKeyAction = { key, isActive, button -> handleKeyAction(key, isActive, button) },
            onArrowKey = { direction ->
                // Don't reset modifiers here: trackpad fires many arrows per drag.
                // Shift must stay active during the entire drag for text selection.
                keyInjector?.injectKey(direction, ctrlKey = ctrlActive, altKey = altActive, shiftKey = shiftActive)
            },
            onDragEnd = {
                resetModifiersIfNeeded()
            },
            onLongPress = { button, alternates -> showLongPressPopup(button, alternates) },
            anotherFingerOnRow = { fingersDown > 1 },
        )
        carried?.let { (ctrl, alt, shift) ->
            ctrlActive = ctrl
            altActive = alt
            shiftActive = shift
        }
        viewPager.adapter = adapter
    }

    private fun setupDots(selectedPosition: Int = 0) {
        val pageCount = pages.size
        dotContainer.removeAllViews()
        dots.clear()

        val dotMarginPx = dpToPx(if (pageCount > 10) 2 else 4)
        for (i in 0 until pageCount) {
            val size = dpToPx(DOT_SIZE_DP)
            val dot = ImageView(context).apply {
                val drawable = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setSize(size, size)
                }
                setImageDrawable(drawable)
                layoutParams = LayoutParams(size, size).apply {
                    marginStart = dotMarginPx
                    marginEnd = dotMarginPx
                }
                // One 8dp circle a page, saying which one is showing in colour
                // and in nothing else. A screen reader stopped on each of them
                // in turn and had nothing to read out, so the row ended in a
                // silent stop per page. The page they encode is published once,
                // on the container, by [updateDots].
                importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            dots.add(dot)
            dotContainer.addView(dot)
        }
        dotContainer.addView(
            modifierBadge,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginStart = dpToPx(8)
            },
        )
        updateDots(selectedPosition.coerceIn(0, (pageCount - 1).coerceAtLeast(0)))
    }

    private fun updateDots(selectedPosition: Int) {
        val activeColor = context.getColor(R.color.colorExtraKeyActive)
        val inactiveColor = context.getColor(R.color.colorExtraKeyPageDotIdle)
        for ((i, dot) in dots.withIndex()) {
            (dot.drawable as? GradientDrawable)?.setColor(
                if (i == selectedPosition) activeColor else inactiveColor
            )
        }
        dotContainer.contentDescription = pageIndicatorText(selectedPosition)
    }

    /**
     * How many pages the row has, which one it is showing, and what is latched
     * while it is, as one sentence.
     *
     * The latch belongs in here rather than on [modifierBadge] because the band
     * is one accessibility node: `dotContainer` carries this description, and a
     * description on a child inside a speaking ViewGroup is collapsed into the
     * parent's and never read. So the badge draws the cue, this says it, and the
     * two places that can change either, [updateDots] and [updateModifierBadge],
     * both write it.
     */
    private fun pageIndicatorText(position: Int): String {
        val held = latchedModifierLabel(ctrlActive, altActive, shiftActive)
            ?: return context.getString(R.string.key_page_indicator, position + 1, pages.size)
        return context.getString(R.string.key_page_indicator_held, position + 1, pages.size, held)
    }

    private fun setupPageChangeCallback() {
        viewPager.registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
            override fun onPageSelected(position: Int) {
                updateDots(position)
                // A swipe replaces every key on the row and moves accessibility
                // focus nowhere, so the description written above is only read
                // by someone who goes looking for the dots. Said out loud, it
                // is the only signal that the keys under the finger changed.
                // Programmatic repacks suppress this so TalkBack does not hear
                // a transient page 1 or stale count while the adapter swaps.
                if (!repacking) {
                    dotContainer.announceForAccessibility(pageIndicatorText(position))
                }
            }

            override fun onPageScrollStateChanged(state: Int) {
                if (state != ViewPager2.SCROLL_STATE_DRAGGING) return
                // A swipe that starts slowly on a key with alternates opens them
                // before the pager takes the drag, and the page then slides away
                // from under a popup that is a window of its own. Measured on an
                // API 36 emulator: `{}` held 0.6 s, then swiped, left `[` and `<`
                // over the editor on the next page until a tap outside them.
                // No later drag can meet an open popup: it is focusable and
                // touch modal, so the next touch anywhere goes to it and closes
                // it. Only the gesture that opened it is still the row's.
                longPressPopup?.dismiss()
                longPressPopup = null
            }
        })
    }

    private fun handleKeyAction(key: String, isActive: Boolean, button: ExtraKeyButton) {
        when (key) {
            "Ctrl" -> {
                ctrlActive = isActive
                syncModifierState()
                startModifierSync()
                Logger.d(tag, "Ctrl toggled: $ctrlActive")
            }
            "Alt" -> {
                altActive = isActive
                syncModifierState()
                startModifierSync()
                Logger.d(tag, "Alt toggled: $altActive")
            }
            "Shift" -> {
                shiftActive = isActive
                syncModifierState()
                startModifierSync()
                Logger.d(tag, "Shift toggled: $shiftActive")
            }
            else -> {
                sendKeyPress(keyInjector, key, button.fixedModifiers, KeyModifiers(ctrlActive, altActive, shiftActive))
                if (!button.isRepeating) {
                    resetModifiersIfNeeded()
                }
            }
        }
    }

    private fun showLongPressPopup(button: ExtraKeyButton, alternates: List<AlternateKey>) {
        // Held rather than discarded, because the popup is a window and not a
        // child of this row: nothing tears it down with the view it is anchored
        // to. A row detached with one open, which is what an activity being
        // finished or recreated does, leaves a window on a dead token, and the
        // only other way to close it is the user touching outside it. Keeping
        // the last one also means a second long press replaces the popup rather
        // than stacking a window over it.
        longPressPopup?.dismiss()
        longPressPopup = LongPressPopup(context, alternates) { selectedKey ->
            keyInjector?.injectKey(selectedKey, ctrlKey = ctrlActive, altKey = altActive, shiftKey = shiftActive)
            resetModifiersIfNeeded()
        }.also { it.show(button, this) }
    }

    /**
     * Repacks the row when a resize changes how many keys fit on a page.
     *
     * `MainActivity` handles `smallestScreenSize` itself, so a split-screen
     * resize does not recreate it and nothing else rebuilds this row. See
     * [pages] for what that cost: keys sized for a full-screen window dividing
     * a pane half that wide, under the touch target the packer exists to hold.
     *
     * Decided on the packing rather than on the width. Every change in that
     * `configChanges` list arrives here, rotation and `uiMode` among them, and a
     * rebuild is not free. Comparing the packed pages returns from unchanged
     * packing, except for density changes when moving to another display: those
     * must rebuild the keys and their pixel sizes even at the same logical width.
     * The selected page number (capped at the new last page) and latched
     * modifiers survive that rebuild; a repack that changes the page count can
     * show other keys under that number. A font-scale
     * change still recreates the activity to resolve its text resources again.
     *
     * When it does rebuild, the latched modifiers have to be carried across by
     * hand: the toggle map lives on [KeyPageAdapter] and the replacement starts
     * empty, so [setupAdapter] copies them off the outgoing adapter, before the
     * swap for the reason it gives. Without that, a resize leaves the row
     * painted idle while [KeyInjector] still holds the modifier that was pushed
     * at the page, and the next key goes out as a chord nobody asked for.
     * [setupDots] then repaints the band's spoken description from the new page
     * count; the badge names the latches alone and is the same view throughout.
     */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // Before the early return below, not after it, and that ordering is the
        // whole of it. `smallestScreenWidthDp` is by definition the SMALLER of
        // the two dimensions, so it does not move when the phone is turned over:
        // a rotation always repacks to the same pages and always takes that
        // return. The dismiss therefore never ran on the one configuration change
        // every user performs. Measured on an API 37 emulator: long press `{}` in
        // portrait, rotate, and the alternates are left sitting in the middle of
        // the soft keyboard, a screen's width from the key they belong to, until
        // the user taps somewhere else.
        //
        // The popup is a window anchored to a key that a repack destroys with the
        // page holding it, and nothing tears it down with that key: the same
        // reason [onDetachedFromWindow] dismisses it. A rotation that changes
        // nothing else still moves the key out from under it.
        longPressPopup?.dismiss()
        longPressPopup = null
        val densityChanged = densityDpi != newConfig.densityDpi
        densityDpi = newConfig.densityDpi
        val repacked = KeyPages.forSmallestWidthDp(newConfig.smallestScreenWidthDp, separateArrowKeys)
        if (repacked == pages && !densityChanged) return
        val selectedPage = viewPager.currentItem
        pages = repacked
        if (densityChanged) {
            viewPager.layoutParams.height = dpToPx(PAGER_HEIGHT_DP)
            modifierBadge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            val metrics = modifierBadge.paint.fontMetricsInt
            dotContainer.minimumHeight = maxOf(dpToPx(DOT_SIZE_DP), metrics.descent - metrics.ascent)
            dotContainer.layoutParams = (dotContainer.layoutParams as LayoutParams).apply {
                topMargin = dpToPx(2)
                bottomMargin = dpToPx(4)
            }
        }
        val targetPage = selectedPage.coerceAtMost(pages.lastIndex)
        repacking = true
        try {
            setupDots(targetPage)
            setupAdapter()
            viewPager.setCurrentItem(targetPage, false)
            updateDots(targetPage)
        } finally {
            repacking = false
        }
        requestLayout()
        ViewCompat.requestApplyInsets(this)
        Logger.d(tag, "Repacked into ${pages.size} pages for ${newConfig.smallestScreenWidthDp}dp")
    }

    /**
     * Counts the fingers whose events reach the row, the only ones the pager
     * can drag with, before the pager sees the event: it cancels the keys under
     * them from inside this dispatch when it takes a drag. A finger lifting is
     * still in its own ACTION_POINTER_UP, so that one is taken off.
     *
     * A cancel ends the gesture on this row, so the count resets to zero
     * instead of reading pointers from the event (up to API 35 ViewGroup hands
     * a cancel on unsplit, so it can carry a finger that is on another view) or
     * leaving a prior multi-finger count stuck.
     */
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_CANCEL -> fingersDown = 0
            MotionEvent.ACTION_POINTER_UP -> fingersDown = ev.pointerCount - 1
            else -> fingersDown = ev.pointerCount
        }
        return super.dispatchTouchEvent(ev)
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(modifierSyncRunnable)
        longPressPopup?.dismiss()
        longPressPopup = null
        super.onDetachedFromWindow()
    }

    /** Push current Kotlin modifier state to the JS interceptor. */
    private fun syncModifierState() {
        val injector = keyInjector ?: return
        // Counted only where a push actually happens. With no injector there is
        // no page to have been told anything, so nothing an outstanding answer
        // could be describing has moved. See [modifierPushCount].
        modifierPushCount += 1
        injector.setModifierState(ctrlActive, altActive, shiftActive)
    }

    /** Start polling JS state to detect when soft keyboard consumed a modifier. */
    private fun startModifierSync() {
        removeCallbacks(modifierSyncRunnable)
        if (ctrlActive || altActive || shiftActive) {
            postDelayed(modifierSyncRunnable, 200)
        }
    }

    private fun resetModifiersIfNeeded() {
        // Guarded rather than assigned unconditionally: a write repaints the
        // button, and this runs after every ordinary key press, so clearing three
        // already-idle modifiers would rebuild three backgrounds per keystroke.
        val latched = ctrlActive || altActive || shiftActive
        if (ctrlActive) ctrlActive = false
        if (altActive) altActive = false
        if (shiftActive) shiftActive = false
        // The push is guarded on the same grounds the writes above are, and was
        // not. It runs after every ordinary key press, after every trackpad drag
        // and tap, after every long-press alternate, and from the insets listener
        // on every dispatch where the IME is hidden, which includes attach,
        // rotation and each bar change: with nothing latched, each of those was
        // an evaluateJavascript writing the three flags the values they already
        // held. Cancelling the poll stays unconditional, because it is cheap and
        // it is the one call here that is not decided by state this row can see.
        if (latched) syncModifierState()
        removeCallbacks(modifierSyncRunnable)
    }

    /**
     * Repaints the latch cue beside the page dots. See [modifierBadge].
     *
     * Called from the three modifier setters, which is every write there is: the
     * row keeps no modifier state of its own, so those setters are the single
     * funnel and no caller has to remember a second call.
     */
    private fun updateModifierBadge() {
        val label = latchedModifierLabel(ctrlActive, altActive, shiftActive)
        modifierBadge.text = label.orEmpty()
        modifierBadge.visibility = if (label == null) View.GONE else View.VISIBLE
        // The spoken half of the same cue, and the reason the badge carries no
        // description of its own: see [pageIndicatorText].
        dotContainer.contentDescription = pageIndicatorText(viewPager.currentItem)
    }

    /**
     * The height of the window the page is laid out in, as the inset dispatch
     * handing over [insets] sees it. See [windowHeightForInsets] for the arithmetic.
     *
     * The navigation bar is read ignoring its visibility here, the opposite of the
     * padding in [setupWithRootView], and both are right. The padding has to follow
     * the bar: hidden in full screen, it frees its room for the page. This has to
     * follow what the configuration reserved for the bar, and that reservation stays
     * when the bar is hidden: measured on Android 10 in full screen with the keyboard
     * up, the display metrics still said 2274 of the 2400px window.
     */
    private fun windowHeightPx(insets: WindowInsetsCompat): Int {
        val navigationBars = insets.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.navigationBars())
        val cutout = insets.getInsets(WindowInsetsCompat.Type.displayCutout())
        return windowHeightForInsets(
            sdkInt = Build.VERSION.SDK_INT,
            displayMetricsHeightPx = resources.displayMetrics.heightPixels,
            navigationBarBottomPx = navigationBars.bottom,
            cutoutTopPx = cutout.top,
            cutoutBottomPx = cutout.bottom,
            displayHeightPx = ::displayHeightPx,
        )
    }

    /**
     * The full height of the display the row is on, in its current rotation, or
     * no bound at all before the row is attached to one.
     *
     * `getRealSize` is deprecated from Android 12 in favour of window metrics, which
     * Android 10 does not have; [windowHeightForInsets] only asks for this below
     * Android 15.
     */
    @Suppress("DEPRECATION")
    private fun displayHeightPx(): Int =
        display?.let { shown -> Point().also { shown.getRealSize(it) }.y } ?: Int.MAX_VALUE

    private fun dpToPx(dp: Int): Int =
        (dp * resources.displayMetrics.density + 0.5f).toInt()
}

/**
 * The height of the window the key row's page is laid out in, from what the
 * platform hands the row's inset listener: the activity's display metrics, the
 * navigation bar's bottom inset whether or not the bar is showing, and the
 * display cutout's top and bottom insets.
 *
 * The display metrics follow the window's configuration, which is already current
 * when the insets arrive, a turn of the screen included. From Android 15, for an
 * app that targets it as this one does, they are the whole window, and they are
 * returned as they are. Below it they are the window less the bands the platform
 * reserves for the navigation bar and the cutout. Measured with the keyboard up on
 * 1080x2400 emulators: 2274 on Android 10 and 12 (a 126px three-button bar), 2358
 * on Android 10 with gesture navigation (a 42px bar), 2201 on Android 13 and 14 (a
 * 63px gesture bar and a 136px cutout), and the full 2400 on Android 15 with the
 * same bar and cutout. The row subtracts the bars from this height
 * itself, so taken as it was it decided from a page 42 to 199px short, up to 76dp
 * against a 120dp threshold, and stood down over pages that had room for it.
 *
 * So below Android 15 those bands are counted back: the cutout at the top, and at
 * the bottom the navigation bar's inset, which is measured from the window's
 * bottom edge and so already holds a cutout under the bar. That is why the bottom
 * is the larger of the two and not their sum: with an 84px cutout at each end and
 * three buttons, Android 10 held back 294px of 2400, and the bar's inset was 210.
 * A bar beside the page, as three buttons are in landscape, adds nothing, and the
 * metrics hold the full height there.
 *
 * The sum is held to [displayHeightPx], because Android 10 does not always
 * recompute the metrics when the navigation mode changes in Settings: they keep
 * describing the old bar until the display is next reconfigured, a turn of the
 * screen for one, which on a phone locked to portrait can be a long time, while
 * the insets already describe the new one.
 * Measured going from gesture navigation to three buttons, the metrics stayed at
 * 2358 with a 126px bar, and the sum of 2484 ran past the 2400px display, which no
 * window on it can. Going the other way the sum comes out short instead, 84px on
 * that screen against the 126px the metrics alone were short by. [displayHeightPx]
 * is only asked below Android 15, so a later release does exactly what it did.
 *
 * Split out of [ExtraKeyRow] for the reason [latchedModifierLabel] is: this is the
 * half a JVM test can run, with the release passed in, as
 * [com.vscodroid.util.Environment.projectsDirFor] takes it.
 */
internal fun windowHeightForInsets(
    sdkInt: Int,
    displayMetricsHeightPx: Int,
    navigationBarBottomPx: Int,
    cutoutTopPx: Int,
    cutoutBottomPx: Int,
    displayHeightPx: () -> Int,
): Int =
    if (sdkInt >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
        displayMetricsHeightPx
    } else {
        minOf(
            displayMetricsHeightPx + cutoutTopPx + maxOf(navigationBarBottomPx, cutoutBottomPx),
            displayHeightPx(),
        )
    }

/**
 * The modifiers latched right now, drawn as one label, or null for none.
 *
 * The names are key labels rather than language, on the same terms as
 * [KeyItem.Button.label]: "ctrl" is what is written on the key the user pressed,
 * lower case like a hardware keyboard's legends, and a translated badge would
 * name a key the row does not have. The sentence a screen reader hears is the
 * one resource this needs, and the caller resolves it.
 *
 * Split out of [ExtraKeyRow] for the reason [pressedState] is split out of
 * [ExtraKeyButton]: the row is a `View` whose initialiser reaches resources on
 * its first line, so this is the half a JVM test can run.
 */
internal fun latchedModifierLabel(ctrl: Boolean, alt: Boolean, shift: Boolean): String? {
    val held = buildList {
        if (ctrl) add("ctrl")
        if (alt) add("alt")
        if (shift) add("shift")
    }
    return if (held.isEmpty()) null else held.joinToString("+")
}

/**
 * The modifiers one press of a row key carries: its own when it has [fixed]
 * ones, the row's [latched] ones otherwise.
 *
 * A shortcut key does not take the latches, not even to add to its own. They
 * are on page 1, a swipe away from the page the shortcuts are on, and a latch
 * left lit there would turn a shortcut into a chord nothing is bound to: Alt
 * over Ctrl+S, or Shift over Ctrl+P, which is Ctrl+Shift+P and opens the Command
 * Palette instead of Go to File. The press clears the latches afterwards, as any
 * key's does.
 *
 * Split out of [ExtraKeyRow] for the reason [latchedModifierLabel] is: the row is
 * a `View` whose initialiser reaches resources, so this is the half a JVM test
 * can run.
 */
internal fun pressModifiers(fixed: KeyModifiers?, latched: KeyModifiers): KeyModifiers =
    fixed ?: latched

/**
 * One press of a row key, delivered: [key] with the modifiers [pressModifiers]
 * gives it, and a key with [fixed] modifiers, a shortcut, at the workbench
 * rather than at the focused element (see [KeyInjector.injectKey]).
 *
 * Every other key keeps the route it had: the latched modifiers, and the focused
 * element as the target, which is where a chord from page 1 has to land.
 *
 * Split out of [ExtraKeyRow] for the reason [pressModifiers] is, so that where a
 * key lands can be run on the JVM.
 */
internal fun sendKeyPress(injector: KeyInjector?, key: String, fixed: KeyModifiers?, latched: KeyModifiers) {
    val sent = pressModifiers(fixed, latched)
    injector?.injectKey(
        key, ctrlKey = sent.ctrl, altKey = sent.alt, shiftKey = sent.shift, toWorkbench = fixed != null,
    )
}

/**
 * The one modifier query allowed to be in the air, and whose answer it is.
 *
 * The poll re-posts itself before it asks anything, so the tick survives an
 * answer that never comes. This is the other half: it keeps exactly one query
 * outstanding, so a renderer slow to reply is not sent a fresh one five times a
 * second for as long as a modifier stays latched.
 *
 * What it records is the injector that was asked, not merely that something was.
 * The injector owns the answer's lifetime and therefore this record's: an answer
 * travels back through `WebView.evaluateJavascript`, so a WebView destroyed
 * before it replies never delivers one. A plain "a query is out" flag would then
 * stay set for the rest of the Activity, because the row outlives the page.
 * `MainActivity.recreateWebView` replaces only the WebView: it drops the
 * injector, then reaches `initBridge` through `loadVSCode` on the same main
 * thread turn and hands this same row a new `KeyInjector`, so the poll's
 * no-injector branch is not even reached on that path. Every later tick would
 * have returned at the guard without asking, and the row would never again learn
 * that the page had spent a latched modifier: the next row key goes out as a
 * chord, and a whole trackpad drag does, since the arrow path deliberately keeps
 * the modifier.
 *
 * Asked against the injector, that cannot happen: a claim by an injector other
 * than the one owing an answer displaces it, because an answer nobody can
 * deliver is an answer nobody is waiting for. The record is therefore released
 * on four occasions and can be stuck on none of them: [claim] by a new injector,
 * [release] by the answer arriving, [abandon] when the row is left with no
 * injector at all, and [claim] again by the SAME injector once it has stayed
 * silent for [UNANSWERED_TICKS] of them. Bounded at one reference, and that
 * reference is replaced or dropped rather than accumulated.
 *
 * That fourth one is the case the other three cannot reach: a reply lost while
 * the injector it was asked of is still the row's. Nothing then displaces the
 * claim and nothing abandons it, so every later tick returned at the guard and
 * the poll went silent for the life of the page while going on ticking. It is
 * the same end state the plain flag had, arrived at by a narrower door, and the
 * cost is the same: a modifier the page has spent stays lit on the row and the
 * next key goes out as a chord. Giving the slot up after a bounded silence
 * closes it without giving back the bound, which is the whole reason the slot
 * exists: a renderer that never answers is asked once a second instead of five
 * times.
 *
 * Main thread only, which is where both writers run: the tick is a
 * `View.postDelayed` and the answer is an `evaluateJavascript` callback.
 */
internal class OutstandingModifierQuery {

    /**
     * The injector owing an answer, or null when none is.
     *
     * Identity only. It is never called through and never dereferenced; it says
     * whose answer is still owed, which is the one thing a boolean could not.
     */
    private var askedOf: KeyInjector? = null

    /**
     * How many claims [askedOf] has refused since it was taken.
     *
     * Zero whenever the slot is free, so it never has to be read together with
     * [askedOf] to mean anything.
     */
    private var unanswered = 0

    /**
     * Takes the single outstanding slot for [injector], reporting whether the
     * caller may now ask. False while that same injector already owes an answer
     * and has owed it for fewer than [UNANSWERED_TICKS] calls, which is the
     * back-pressure; a different injector always takes it, displacing a claim
     * whose answer can no longer arrive.
     *
     * The count is what keeps the back-pressure from becoming a deadlock. It is
     * kept in calls and not in milliseconds because this has no clock: the caller
     * is a 200 ms tick, so five of them is the second the class doc names, and a
     * caller that ticked at some other rate would get its own five ticks rather
     * than a wrong second.
     */
    fun claim(injector: KeyInjector): Boolean {
        if (askedOf === injector) {
            unanswered += 1
            if (unanswered < UNANSWERED_TICKS) return false
        }
        askedOf = injector
        unanswered = 0
        return true
    }

    /**
     * Frees the slot for an answer from [injector], reporting whether that
     * answer is the one being waited for. False for an answer from an injector
     * that has since been replaced or dropped: it describes a page that is gone,
     * and it must not free a slot a later query is holding.
     */
    fun release(injector: KeyInjector): Boolean {
        if (askedOf !== injector) return false
        askedOf = null
        unanswered = 0
        return true
    }

    /** Gives up on the answer entirely, for a row left with no injector. */
    fun abandon() {
        askedOf = null
        unanswered = 0
    }

    private companion object {
        /**
         * How many ticks one injector may stay silent before it is asked again.
         *
         * Inside the class rather than beside it: a file-level `const` written
         * above the declaration lands between this class's KDoc and the class,
         * which orphans thirty lines explaining the whole invariant onto a
         * number.
         *
         * Five, against the poll's 200 ms tick, so a lost reply costs about a
         * second of a row painted stale rather than the rest of the page's life,
         * and a renderer that answers nothing is asked once a second rather than
         * five times.
         */
        const val UNANSWERED_TICKS = 5
    }
}
