package com.vscodroid.webview

import android.webkit.JsResult
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import io.mockk.verify
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * Who gets to answer "are you sure you want to leave this page".
 *
 * Reaching this callback at all is the workbench refusing to shut down: the
 * WebView raises it only for a `beforeunload` the page cancelled, and what
 * cancels it here is a veto over a modified file whose backup has not been
 * written yet, or a save still in flight (or a modifier key the workbench saw go
 * down and not come up, under its browser default for `window.confirmBeforeClose`).
 * So the answer decides whether that work survives.
 *
 * Two directions, and a fix that gets one of them right is worse than none. For
 * a navigation this app started, the user has already chosen through the app's
 * own UI and a browser's modal on top of it is noise: measured, a same-origin
 * `window.open` drew "Changes you made may not be saved" over a navigation that
 * was working. For anything else the dialog is the only place the choice is
 * offered, and answering it for them loses the edits with nothing on screen.
 * A third answer belongs to the reload the app starts when a folder arrives in
 * the projects directory: nobody chose it, so it keeps the page and is tried
 * again, and no dialog asks about a reload nobody asked for.
 */
class BeforeUnloadTest {

    /**
     * The refusal branch logs, and `android.util.Log` throws on a plain JVM.
     * Unmocked afterwards because mockkStatic replaces the class for the whole
     * process and this suite runs in one JVM; see BridgeTokenUniformityTest.
     */
    @BeforeEach
    fun setUp() {
        mockkStatic(android.util.Log::class)
        every { android.util.Log.i(any(), any()) } returns 0
    }

    @AfterEach
    fun tearDown() = unmockkAll()

    private fun client(ours: Boolean) = VSCodroidWebChromeClient({ ours }) { true }

    @Test
    fun `a navigation this app started is let through`() {
        val result = mockk<JsResult>(relaxed = true)

        val handled = client(ours = true)
            .onJsBeforeUnload(null, "http://127.0.0.1:13337/", "", result)

        assertTrue(
            handled,
            "the client reported the confirm as unhandled, so the platform draws the " +
                "browser's own modal over a navigation the user already chose",
        )
        verify(exactly = 1) { result.confirm() }
        verify(exactly = 0) { result.cancel() }
    }

    @Test
    fun `anything else keeps the platform's dialog`() {
        val result = mockk<JsResult>(relaxed = true)

        val handled = client(ours = false)
            .onJsBeforeUnload(null, "http://127.0.0.1:13337/", "", result)

        assertFalse(
            handled,
            "the client claimed a page-initiated navigation. Reaching here means the " +
                "editor vetoed leaving because it has work it cannot yet recover, and " +
                "confirming for the user throws that away with nothing on screen",
        )
        verify(exactly = 0) { result.confirm() }
        verify(exactly = 0) { result.cancel() }
    }

    @Test
    fun `a reload the app started on its own keeps the page, with no dialog`() {
        val result = mockk<JsResult>(relaxed = true)

        val handled = VSCodroidWebChromeClient({ false }, reloadWaits = { true }) { true }
            .onJsBeforeUnload(null, "http://127.0.0.1:13337/", "", result)

        assertTrue(handled, "the platform's dialog asks about a reload nobody asked for, without saying why")
        verify(exactly = 1) { result.cancel() }
        verify(exactly = 0) { result.confirm() }
    }

    @Test
    fun `a navigation this app started is let through while a reload waits, and leaves its mark`() {
        val result = mockk<JsResult>(relaxed = true)
        var asked = 0

        val handled = VSCodroidWebChromeClient({ true }, reloadWaits = { asked++; true }) { true }
            .onJsBeforeUnload(null, "http://127.0.0.1:13337/", "", result)

        assertTrue(handled)
        verify(exactly = 1) { result.confirm() }
        verify(exactly = 0) { result.cancel() }
        assertTrue(asked == 0) { "the waiting reload's mark was spent on a navigation the person chose" }
    }

    @Test
    fun `crash recovery cancels first to allow backup flush and falls back to platform dialog when veto persists`() {
        var remainingFlushWaits = 2
        var prompts = 0
        val client = VSCodroidWebChromeClient(
            navigationIsOurs = { false },
            reloadWaits = {
                if (remainingFlushWaits > 0) {
                    remainingFlushWaits--
                    true
                } else {
                    false
                }
            },
            onBeforeUnloadPrompt = { prompts++ },
        ) { true }

        repeat(2) {
            val result = mockk<JsResult>(relaxed = true)
            assertTrue(client.onJsBeforeUnload(null, "http://127.0.0.1:13337/", "", result))
            verify(exactly = 1) { result.cancel() }
            verify(exactly = 0) { result.confirm() }
        }
        assertTrue(prompts == 0, "platform prompt callback fired while backup flush was still waiting")

        val finalResult = mockk<JsResult>(relaxed = true)
        assertFalse(
            client.onJsBeforeUnload(null, "http://127.0.0.1:13337/", "", finalResult),
            "persistent veto (such as hotExit=off) after the flush window must fall back to the platform dialog",
        )
        verify(exactly = 0) { finalResult.confirm() }
        verify(exactly = 0) { finalResult.cancel() }
        assertTrue(prompts == 1, "platform prompt callback must run when falling back to the platform dialog")
    }

    @Test
    fun `prompt callback is skipped when app confirms or reload waits`() {
        var prompts = 0
        val result = mockk<JsResult>(relaxed = true)

        assertTrue(
            VSCodroidWebChromeClient(
                navigationIsOurs = { true },
                reloadWaits = { false },
                onBeforeUnloadPrompt = { prompts++ },
            ) { true }.onJsBeforeUnload(null, "http://127.0.0.1:13337/", "", result),
        )
        assertTrue(
            VSCodroidWebChromeClient(
                navigationIsOurs = { false },
                reloadWaits = { true },
                onBeforeUnloadPrompt = { prompts++ },
            ) { true }.onJsBeforeUnload(null, "http://127.0.0.1:13337/", "", result),
        )
        assertTrue(prompts == 0)
    }

    @Test
    fun `a missing result is not a crash`() {
        assertTrue(
            client(ours = true).onJsBeforeUnload(null, "http://127.0.0.1:13337/", "", null),
            "the platform passes a null result on some paths, and throwing here takes " +
                "the renderer's navigation with it",
        )
    }

    @Test
    fun `foreign origin beforeunload does not consume app navigation marks or fire prompt callback`() {
        var oursChecked = 0
        var reloadChecked = 0
        var prompts = 0
        val result = mockk<JsResult>(relaxed = true)
        val chrome = VSCodroidWebChromeClient(
            navigationIsOurs = { oursChecked++; true },
            reloadWaits = { reloadChecked++; true },
            onBeforeUnloadPrompt = { prompts++ },
            editorPort = { 13337 },
        ) { true }

        val handled = chrome.onJsBeforeUnload(null, "https://example.com/page", "", result)

        assertFalse(handled)
        assertTrue(oursChecked == 0, "foreign origin consumed navigationIsOurs")
        assertTrue(reloadChecked == 0, "foreign origin consumed reloadWaits")
        assertTrue(prompts == 0, "foreign origin triggered editor prompt callback")
        verify(exactly = 0) { result.confirm() }
        verify(exactly = 0) { result.cancel() }
    }

    @Test
    fun `empty url is declined when editor port is active and previousEditorPort matches port transitions`() {
        var oursChecked = 0
        val result = mockk<JsResult>(relaxed = true)
        val chrome = VSCodroidWebChromeClient(
            navigationIsOurs = { oursChecked++; true },
            editorPort = { 24444 },
            previousEditorPort = { 13337 },
        ) { true }

        assertFalse(chrome.onJsBeforeUnload(null, "", "", result))
        assertFalse(chrome.onJsBeforeUnload(null, null, "", result))
        assertTrue(oursChecked == 0, "null/empty url must not consume editor marks when port is active")

        assertTrue(chrome.onJsBeforeUnload(null, "http://127.0.0.1:13337/", "", result))
        assertTrue(oursChecked == 1, "previousEditorPort must allow beforeunload from retiring workbench")
        verify(exactly = 1) { result.confirm() }
    }
}
