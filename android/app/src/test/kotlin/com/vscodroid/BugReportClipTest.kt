package com.vscodroid

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.os.PersistableBundle
import com.vscodroid.util.AppNotices
import com.vscodroid.util.CrashReporter
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * That the bug report is not drawn on screen on its way to the clipboard.
 *
 * `CrashReporter.generateBugReport` gathers the last 200 lines of server output
 * and the text of the three most recent crash logs, and two screens offer to copy
 * all of it. Android 13 and later render a preview of whatever is put on the
 * clipboard, so without `ClipDescription.EXTRA_IS_SENSITIVE` that material is
 * shown over the editor at the one moment the user is most likely to be handing
 * the device to somebody or taking a screenshot of it. The key and the preview
 * are both API 33, so `copyBugReport` sets it under a version guard and a
 * release without the preview is not handed an extra nothing reads.
 *
 * `copyBugReport` runs here, on an activity whose framework half is mocked, and the clip it
 * hands to the clipboard is what is asserted: the flag, its value and its place before the hand-over.
 * `SDK_INT` is 0 on the JVM, so the release is a parameter, as in `Environment.projectsDirFor`.
 */
class BugReportClipTest {

    /** What `copyBugReport` did to the clip and the clipboard, in order. */
    private val events = mutableListOf<String>()
    private val flags = mutableListOf<Pair<String, Boolean>>()
    private var builtOn: Thread? = null
    private var handedOver: ClipData? = null
    private val clip = mockk<ClipData>(relaxed = true)
    private val description = mockk<ClipDescription>(relaxed = true)
    private val clipboard = mockk<ClipboardManager>(relaxed = true)
    private val activity = mockk<MainActivity>(relaxed = true)

    @BeforeEach
    fun setUp() {
        mockkObject(CrashReporter)
        every { CrashReporter.generateBugReport(any()) } answers {
            builtOn = Thread.currentThread()
            "the report"
        }
        mockkStatic(ClipData::class)
        every { ClipData.newPlainText("VSCodroid Bug Report", "the report") } returns clip
        every { clip.description } returns description
        every { description.setExtras(any()) } answers { events += "extras" }
        mockkConstructor(PersistableBundle::class)
        every { anyConstructed<PersistableBundle>().putBoolean(any(), any()) } answers {
            flags += firstArg<String>() to secondArg<Boolean>()
            events += "flag"
        }
        every { clipboard.setPrimaryClip(any()) } answers {
            handedOver = firstArg()
            events += "handed over"
        }
        every { activity.getSystemService(ClipboardManager::class.java) } returns clipboard
        mockkObject(AppNotices)
        every { AppNotices.showNotice(any(), any<CharSequence>(), any(), any(), any(), any()) } answers {
            events += "notice"
        }
    }

    @AfterEach
    fun tearDown() = unmockkAll()

    @Test
    fun `the copied bug report is marked sensitive before it reaches the clipboard`() {
        runBlocking { activity.copyBugReport(sdkInt = 33) }

        assertEquals(
            listOf(ClipDescription.EXTRA_IS_SENSITIVE to true), flags,
            "the clip is not marked sensitive, or marked as not: Android 13 and later draw a preview of " +
                "the last 200 lines of server output and three crash logs, rendered over the editor",
        )
        assertEquals(
            listOf("flag", "extras", "handed over", "notice"), events,
            "the flag must be on the description before the clip is handed to the clipboard, which is " +
                "after the preview has been drawn",
        )
        assertEquals(clip, handedOver, "the clipboard was given another clip than the marked one")
    }

    @Test
    fun `a release without the preview is handed no extra`() {
        runBlocking { activity.copyBugReport(sdkInt = 32) }

        assertEquals(emptyList<Pair<String, Boolean>>(), flags)
        assertEquals(listOf("handed over", "notice"), events)
    }

    @Test
    fun `the report is built off the caller's thread, before the clip exists`() {
        val caller = Thread.currentThread()

        runBlocking { activity.copyBugReport(sdkInt = 33) }

        assertNotNull(builtOn, "the report was never built")
        assertNotSame(
            caller, builtOn,
            "generateBugReport ran on the caller's thread: it reads three crash files and all of " +
                "server.log under the lock a rotation holds, a stall on a screen the user cannot leave",
        )
    }

    /**
     * And nothing writes a second clip beside it.
     *
     * A re-inlined copy in either screen, without the flag, would leave the cases above green, since
     * they run `copyBugReport` itself. Counting the hand-over is what refuses that: there is one
     * writer, so there is one place the rule has to hold.
     */
    @Test
    fun `the clipboard is written from exactly one place`() {
        val source = SourceScan.readAll(SourceScan.MAIN_ACTIVITY_FILES)
        val writes = Regex("setPrimaryClip\\(").findAll(SourceScan.withoutComments(source)).count()

        assertEquals(1, writes) {
            "MainActivity writes the clipboard from $writes places. The bug report has one " +
                "writer on purpose, copyBugReport, because EXTRA_IS_SENSITIVE is the part " +
                "that gets left out of a second copy."
        }
    }

    /**
     * And both screens still route through it.
     *
     * The control for the case above: one writer proves nothing if neither screen reaches it any more.
     */
    @Test
    fun `both screens copy through the shared function`() {
        val src = SourceScan.withoutComments(SourceScan.readAll(SourceScan.MAIN_ACTIVITY_FILES))

        assertTrue(SourceScan.body(src, "internal fun MainActivity.checkPreviousCrash(").contains("copyBugReport()")) {
            "the crash dialog no longer copies the bug report"
        }
        assertTrue(SourceScan.body(src, "internal fun MainActivity.copyDiagnostics(").contains("copyBugReport()")) {
            "the server-gave-up page's copy control no longer copies the bug report"
        }
    }
}
