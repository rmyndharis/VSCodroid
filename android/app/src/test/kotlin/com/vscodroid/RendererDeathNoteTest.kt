package com.vscodroid

import android.content.Context
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebView
import com.vscodroid.service.mockEditorGateway
import com.vscodroid.util.Environment
import com.vscodroid.util.Logger
import com.vscodroid.webview.VSCodroidWebViewClient
import com.vscodroid.webview.noResourceRules
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * That every renderer death is noted for the bug report, whichever client is
 * installed when it happens.
 *
 * Two clients answer `onRenderProcessGone` over one WebView's life: the
 * workbench's [VSCodroidWebViewClient], and the bootstrap client `MainActivity`
 * installs until the server is ready and again after every rebuild. A renderer
 * killed under the memory a starting server takes dies under the second, so a
 * note made by one of them alone misses the deaths of the other.
 *
 * NEGATIVE CONTROL, run: with the `CrashReporter.recordRendererDeath` call
 * removed from either override, the case for it reddens.
 */
class RendererDeathNoteTest {

    @TempDir
    lateinit var tempDir: File

    @AfterEach
    fun tearDown() = unmockkAll()

    @Test
    fun `the workbench client notes a renderer death before the view is rebuilt`() {
        mockEditorGateway()
        mockkObject(Logger)
        every { Logger.e(any(), any(), any()) } just Runs
        mockkObject(Environment)
        every { Environment.getLogsDir(any()) } returns File(tempDir, "logs").absolutePath
        val order = mutableListOf<String>()
        val context = mockk<Context>()
        val view = mockk<WebView> { every { this@mockk.context } returns context }
        val detail = mockk<RenderProcessGoneDetail>(relaxed = true)
        // The real note runs, so its read of the priority marks it: that read is
        // its first line, on the calling thread, and nothing else on this path
        // makes it. Stubbing recordRendererDeath itself would mean stubbing a
        // function that returns a Thread, which MockK cannot do on JDK 25.
        every { detail.rendererPriorityAtExit() } answers {
            order += "noted"
            WebView.RENDERER_PRIORITY_IMPORTANT
        }
        val client = VSCodroidWebViewClient(
            allowedPort = { 13337 },
            resourceRules = noResourceRules(),
            openFolder = { null },
            connectionToken = { null },
            onCrash = { order += "rebuilt" },
            onPageLoaded = {},
            onRetryServer = {},
        )

        assertTrue(
            client.onRenderProcessGone(view, detail),
            "answering false ends the app process",
        )
        Thread.getAllStackTraces().keys
            .filter { it.name == "renderer-death-note" }
            .forEach { it.join(5_000) }
        assertEquals(
            listOf("noted", "rebuilt"), order,
            "a renderer death has to be noted for the bug report, with the view it died " +
                "in, before the WebView is rebuilt",
        )
        val rendererLog = File(tempDir, "logs/renderer.log")
        assertTrue(
            rendererLog.isFile && rendererLog.length() > 0,
            "the renderer death note has to reach renderer.log",
        )
    }

    @Test
    fun `the bootstrap client notes a renderer death before the view is rebuilt`() {
        val bootstrap = SourceScan.body(
            SourceScan.read("src/main/kotlin/com/vscodroid/MainActivity.kt"),
            "private fun bootstrapClient()",
        )
        val handler = SourceScan.withoutComments(
            SourceScan.body(bootstrap, "override fun onRenderProcessGone("),
        )

        val noted = handler.indexOf("CrashReporter.recordRendererDeath(view.context, detail)")
        val rebuilt = handler.indexOf("recreateWebView()")
        assertTrue(rebuilt >= 0) {
            "the bootstrap client no longer rebuilds the WebView, so this case is " +
                "measuring nothing"
        }
        assertTrue(noted in 0 until rebuilt) {
            "a renderer that dies before the workbench has loaded is rebuilt without a " +
                "note, so the bug report says nothing about the deaths a starting server " +
                "is most likely to cause"
        }
    }
}
