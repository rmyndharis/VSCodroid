package com.vscodroid.webview

import android.webkit.ConsoleMessage
import com.vscodroid.util.Logger
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * Which scripts may write to a shipping log level through the console.
 *
 * `onConsoleMessage` hears every frame: the workbench, a webview of a cloned repository, a remote
 * page in the Simple Browser, a dev server on another port. Errors and warnings went to `Logger.e` and
 * `Logger.w`, which are not gated on a debuggable build, so any of those frames could write what it
 * liked, as often as it liked, into a log `READ_LOGS` can read. The rule the resource arm applies to
 * its refusals is the one here: debug unless the script is the editor's own.
 */
class ConsoleLogLevelTest {

    private val port = 41234
    private val levels = mutableListOf<String>()

    @BeforeEach
    fun setUp() {
        levels.clear()
        mockkObject(Logger)
        every { Logger.d(any(), any()) } answers { levels += "d" }
        every { Logger.i(any(), any()) } answers { levels += "i" }
        every { Logger.w(any(), any()) } answers { levels += "w" }
        every { Logger.w(any(), any(), any()) } answers { levels += "w" }
        every { Logger.e(any(), any()) } answers { levels += "e" }
        every { Logger.e(any(), any(), any()) } answers { levels += "e" }
    }

    @AfterEach
    fun tearDown() = unmockkAll()

    private fun levelOf(source: String, level: ConsoleMessage.MessageLevel, forPort: Int = port): String {
        levels.clear()
        val client = VSCodroidWebChromeClient(navigationIsOurs = { false }, editorPort = { forPort }) { false }
        val console = mockk<ConsoleMessage>(relaxed = true)
        every { console.messageLevel() } returns level
        every { console.lineNumber() } returns 7
        every { console.sourceId() } returns source
        every { console.message() } returns "something the script chose to say"
        client.onConsoleMessage(console)
        return levels.single()
    }

    @Test
    fun `the editor's own scripts keep their error and warning levels`() {
        for (source in listOf(
            "http://127.0.0.1:$port/?folder=%2Fhome",
            "http://127.0.0.1:$port/stable-abc/static/out/vs/workbench/workbench.js",
            "blob:http://127.0.0.1:$port/6f1d2c30-9a4b-4c1e-8f77-2b0a5d3e91cc",
        )) {
            assertEquals("e", levelOf(source, ConsoleMessage.MessageLevel.ERROR), source)
            assertEquals("w", levelOf(source, ConsoleMessage.MessageLevel.WARNING), source)
        }
    }

    @Test
    fun `any other frame's errors and warnings are written at debug level`() {
        for (source in listOf(
            "https://0f7c2b1a-uuid.vscode-cdn.net/stable/abc/out/vs/workbench/contrib/webview/browser/pre/index.html",
            "https://evil.example/app.js",
            "http://127.0.0.1:5173/src/main.js",
            "http://localhost:$port/a.js",
            // Neither of these is an address on the editor's origin, whatever it starts with.
            "http://127.0.0.1:$port@evil.example/a.js",
            "http://127.0.0.1:${port}0/a.js",
            "blob:https://evil.example/6f1d2c30",
            "",
        )) {
            assertEquals("d", levelOf(source, ConsoleMessage.MessageLevel.ERROR), "error from '$source'")
            assertEquals("d", levelOf(source, ConsoleMessage.MessageLevel.WARNING), "warning from '$source'")
        }
    }

    @Test
    fun `with no editor port nothing is the editor's own`() {
        assertEquals("d", levelOf("http://127.0.0.1:0/a.js", ConsoleMessage.MessageLevel.ERROR, forPort = 0))
        assertFalse(consoleSourceIsEditor(null, port))
        assertTrue(consoleSourceIsEditor("http://127.0.0.1:$port/", port))
    }

    @Test
    fun `the lower levels were debug already and stay there`() {
        for (level in listOf(
            ConsoleMessage.MessageLevel.LOG, ConsoleMessage.MessageLevel.DEBUG, ConsoleMessage.MessageLevel.TIP,
        )) {
            assertEquals("d", levelOf("http://127.0.0.1:$port/", level), level.name)
        }
    }
}
