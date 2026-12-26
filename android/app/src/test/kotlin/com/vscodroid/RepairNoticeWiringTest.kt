package com.vscodroid

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Where the notice of a file repair is said, read out of the sources as [SplashFirstRunRepairsTest] reads the
 * repairs, because no JVM test here can build the Activity.
 *
 * The file repairs run on an I/O thread, where nothing can be shown (a toast needs a looper, a dialog a window),
 * so a repair that has something to tell the person only records it, in
 * [com.vscodroid.setup.FirstRunSetup.noteRepair]. The screen that started the repairs says it once they have
 * ended, on its own thread, through `AppNotices` as every other notice is, so that a text too long for a toast is a
 * dialog and the launch waits for it instead of finishing the screen over it. What the repair records and when is
 * tested by behaviour in `TruncatedRepairRetryTest`.
 */
class RepairNoticeWiringTest {

    private val splash = SourceScan.read("src/main/kotlin/com/vscodroid/SplashActivity.kt")
    private val create = SourceScan.withoutComments(SourceScan.body(splash, "override fun onCreate("))

    @Test
    fun `the screen says what the file repairs recorded once they have ended, on the main thread`() {
        val files = SourceScan.body(create, "fun repairFiles(")
        val rest = SourceScan.body(create, "fun continueAfterRepairs(")

        assertFalse("showRepairNotices" in files || "AppNotices" in files) {
            "the block that runs on the I/O thread shows a notice, where nothing can be shown"
        }
        assertTrue("showRepairNotices()" in rest) {
            "the block that runs after the repairs does not say what they recorded"
        }
        assertTrue(rest.indexOf("showRepairNotices()") < rest.indexOf("repairInstalledToolchains")) {
            "the notices are asked for after the toolchain pass has started, which can outlast the screen"
        }
        val shower = SourceScan.withoutComments(SourceScan.body(splash, "private fun showRepairNotices("))
        assertTrue("FirstRunSetup.takeRepairNotices().forEach { AppNotices.showNotice(this, it) }" in shower) {
            "what the repairs recorded is not said through AppNotices on this screen"
        }
    }

    /** Setup records them too, on its own I/O thread: every route from it to the editor passes here. */
    @Test
    fun `what setup recorded is said before the screen moves on`() {
        val after = SourceScan.withoutComments(SourceScan.body(splash, "private fun continueAfterSetup("))
        val said = after.indexOf("showRepairNotices()")

        assertTrue(said >= 0 && said < after.indexOf("launchMain()") && said < after.indexOf("showToolchainPicker(")) {
            "the editor or the picker comes without what setup had to tell"
        }
    }

    @Test
    fun `the repair records its notice only once the file is rewritten and the copy kept`() {
        val config = SourceScan.withoutComments(
            SourceScan.read("src/main/kotlin/com/vscodroid/setup/FirstRunShellConfig.kt"),
        )
        val repair = SourceScan.body(config, "internal fun FirstRunSetup.repairTruncatedSetupFilesImpl(")
        val rewritten = repair.indexOf("if (rewritten) {")
        val noted = repair.indexOf("FirstRunSetup.noteRepair(R.string.setup_bashrc_replaced)")

        assertTrue(rewritten >= 0 && noted > rewritten) {
            "the notice is recorded outside the branch where the rewrite succeeded, so it can say a file was " +
                "replaced that was not"
        }
        assertTrue("if (beyondHeader) FirstRunSetup.noteRepair" in repair) {
            "the notice is recorded for a replacement that kept nothing of the person's, which has nothing to say"
        }
    }
}
