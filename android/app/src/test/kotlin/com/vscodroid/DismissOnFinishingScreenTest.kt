package com.vscodroid

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * That a dialog is taken down while its screen is finishing, and the dismissal skipped only once the
 * screen is destroyed.
 *
 * Dismissing a dialog whose window has gone throws, which is why each of these is guarded. A screen
 * that is finishing still has its window until it is destroyed, so a guard that also skipped a
 * finishing screen left the dialog over the closing screen, and the platform logged its window as
 * leaked when the screen went.
 *
 * Source reading: the dialogs belong to an Activity and its window, which a plain JVM test cannot
 * build. Read by statement and not by line, so a reflow, braces round a guarded call or a guard
 * written as a `takeIf` change nothing: what is refused is `isFinishing` standing in the same
 * statement as a `dismiss()`, in a condition before it or in a lambda chained to it.
 */
class DismissOnFinishingScreenTest {

    private val code = SourceScan.withoutComments(SourceScan.readAll(SourceScan.MAIN_ACTIVITY_FILES))

    /** Every `if (...)` whose body, in braces or not, reaches a `dismiss()` before the statement ends. */
    private val guards = Regex("""\bif\s*\(((?:[^()]|\([^()]*\))*)\)\s*\{?\s*[^;{}]*?\.dismiss\(\)""")

    /** `isFinishing` ahead of a `dismiss()` within one statement: in a chain, or a skip written as `return`. */
    private val finishingBeforeDismiss = Regex("""isFinishing[^;{]*?\.dismiss\(\)""")

    @Test
    fun `no dialog is left up for a screen that is only finishing`() {
        // The control: the sync dialog's handlers, the unanswered removal question and the
        // away-from-home notice under a crash page are guarded dismissals today. A reading that stopped
        // seeing any would report green over a screen that still leaves its dialog up.
        val conditions = guards.findAll(code).map { it.groupValues[1].trim() }.toList()
        assertTrue(conditions.any { "isDestroyed" in it }) {
            "no dismissal guarded on isDestroyed was found in the MainActivity sources, so this case " +
                "reads too little: $conditions"
        }

        assertEquals(
            emptyList<String>(),
            conditions.filter { "isFinishing" in it },
            "a dialog is left up over a screen that is finishing but still has its window; guard the " +
                "dismissal on isDestroyed alone",
        )
        assertEquals(
            emptyList<String>(),
            finishingBeforeDismiss.findAll(code).map { it.value.replace(Regex("\\s+"), " ") }.toList(),
            "a dismissal is skipped or conditioned on isFinishing; a finishing screen still has its window",
        )
    }

    /** Both readings are alive: a guard on `isFinishing` written in either shape is found. */
    @Test
    fun `the readings find a guard however it is spelled`() {
        val braced = "if (isFinishing) {\n    dialog.dismiss()\n}"
        val chained = "dialog.takeIf { !isFinishing }?.dismiss()"
        val skipped = "if (isFinishing) return\n    dialog.dismiss()"
        val single = "if (!isDestroyed) dialog.dismiss()"

        assertEquals(listOf("isFinishing"), guards.findAll(braced).map { it.groupValues[1] }.toList())
        assertTrue(finishingBeforeDismiss.containsMatchIn(chained))
        assertTrue(finishingBeforeDismiss.containsMatchIn(skipped))
        assertEquals(listOf("!isDestroyed"), guards.findAll(single).map { it.groupValues[1] }.toList())
        assertTrue(!finishingBeforeDismiss.containsMatchIn(single))
    }
}
