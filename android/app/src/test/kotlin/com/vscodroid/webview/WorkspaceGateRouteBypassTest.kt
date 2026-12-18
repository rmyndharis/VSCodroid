package com.vscodroid.webview

import android.content.res.AssetManager
import android.net.Uri
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import com.vscodroid.service.mockEditorGateway
import com.vscodroid.util.Logger
import com.vscodroid.webview.VSCodroidWebViewClient.Companion.SECRET_KEY_PATH
import io.mockk.ConstantMatcher
import io.mockk.EqMatcher
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkObject
import io.mockk.unmockkAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.File

/**
 * Verifies that main-frame requests on the editor origin outside `/` are refused with 403 in
 * `shouldInterceptRequest`, closing history-traversal and `history.replaceState` route bypasses
 * around `WorkspaceGate` while preserving `/` holding, subframe static routes, NLS bundles, and
 * secret-key requests.
 */
class WorkspaceGateRouteBypassTest {

    @TempDir
    lateinit var temp: File

    private val port = 41234
    private val logged = mutableListOf<String>()
    private val keyBytes = ByteArray(32) { (it + 1).toByte() }

    private lateinit var base: File
    private lateinit var projects: File
    private lateinit var copies: File
    private lateinit var untitled: File
    private lateinit var prefs: InMemoryPreferences
    private lateinit var trust: WorkspaceTrust
    private lateinit var host: RecordingHost
    private lateinit var gate: WorkspaceGate
    private val view = mockk<WebView>(relaxed = true)

    private class RecordingHost : WorkspaceGate.Host {
        var raised = 0
        override fun raise() { raised++ }
        override fun load(url: String) {}
        override fun openEmptyWindow() {}
    }

    @BeforeEach
    fun setUp() {
        logged.clear()
        mockEditorGateway().bind(port)
        mockkObject(Logger)
        every { Logger.d(any(), any()) } answers { logged += secondArg<String>() }
        every { Logger.i(any(), any()) } answers { logged += secondArg<String>() }
        every { Logger.w(any(), any()) } answers { logged += secondArg<String>() }
        every { Logger.w(any(), any(), any()) } answers { logged += secondArg<String>() }
        every { Logger.e(any(), any()) } answers { logged += secondArg<String>() }
        every { Logger.e(any(), any(), any()) } answers { logged += secondArg<String>() }

        base = temp.canonicalFile
        projects = File(base, "files/projects").also { check(it.mkdirs()) }
        copies = File(base, "files/saf-mirrors").also { check(it.mkdirs()) }
        untitled = File(base, "files/untitled-workspaces").also { check(it.mkdirs()) }
        prefs = InMemoryPreferences()
        trust = WorkspaceTrust(prefs, { projects.path }, { copies.path }, { untitled.path })
        host = RecordingHost()
        gate = WorkspaceGate(trust, { File(it).name }, host)

        mockkConstructor(WebResourceResponse::class)
        every { anyConstructed<WebResourceResponse>().reasonPhrase } returns "OTHER"
        every {
            constructedWith<WebResourceResponse>(
                EqMatcher("text/plain"), EqMatcher("utf-8"), EqMatcher(403), EqMatcher("Forbidden"),
                EqMatcher(mapOf("Cache-Control" to "no-store")), ConstantMatcher<Any>(true),
            ).reasonPhrase
        } returns "FORBIDDEN"
        every {
            constructedWith<WebResourceResponse>(
                EqMatcher("text/html"), EqMatcher("utf-8"), EqMatcher(200), EqMatcher("OK"),
                ConstantMatcher<Any>(true), ConstantMatcher<Any>(true),
            ).reasonPhrase
        } returns "BARE_PAGE"
        every {
            constructedWith<WebResourceResponse>(
                EqMatcher("application/octet-stream"), ConstantMatcher<Any>(true), EqMatcher(200), EqMatcher("OK"),
                EqMatcher(mapOf("Cache-Control" to "no-store")), ConstantMatcher<Any>(true),
            ).reasonPhrase
        } returns "KEY"
        every {
            constructedWith<WebResourceResponse>(
                EqMatcher("text/javascript"), EqMatcher("utf-8"), EqMatcher(200), EqMatcher("OK"),
                EqMatcher(mapOf("Cache-Control" to "no-store")), ConstantMatcher<Any>(true),
            ).reasonPhrase
        } returns "NLS_BUNDLE"
    }

    @AfterEach
    fun tearDown() = unmockkAll()

    private fun client(assets: AssetManager? = null) = VSCodroidWebViewClient(
        allowedPort = { port },
        resourceRules = noResourceRules(),
        openFolder = { null },
        connectionToken = { null },
        onCrash = {},
        onPageLoaded = {},
        onRetryServer = {},
        interfaceTranslations = assets,
        secretStorageKey = { keyBytes.copyOf() },
        workspaceGate = gate,
    )

    private fun request(
        path: String?,
        query: String? = null,
        mainFrame: Boolean = true,
        method: String = "GET",
        headers: Map<String, String> = mapOf("Accept" to "text/html,application/xhtml+xml"),
        encodedPath: String? = path,
    ): WebResourceRequest {
        val uri = mockk<Uri>(relaxed = true)
        every { uri.scheme } returns "http"
        every { uri.host } returns "127.0.0.1"
        every { uri.port } returns port
        every { uri.path } returns path
        every { uri.encodedPath } returns encodedPath
        every { uri.encodedQuery } returns query
        every { uri.pathSegments } returns (path ?: "").split('/').filter { it.isNotEmpty() }
        every { uri.toString() } returns "http://127.0.0.1:$port${path ?: ""}${query?.let { "?$it" } ?: ""}"
        val request = mockk<WebResourceRequest>(relaxed = true)
        every { request.url } returns uri
        every { request.method } returns method
        every { request.isForMainFrame } returns mainFrame
        every { request.requestHeaders } returns headers
        return request
    }

    @Test
    fun `main-frame quality-commit routes are refused with 403 across HTTP methods`() {
        val untrusted = File(projects, "untrusted-repo").also { check(it.mkdirs()) }
        val c = client()
        val commitBase = "/stable-16507d91be0d4b9e0a0b6cc2b5f6d3a4c1e2f3a4"
        val paths = listOf(
            "$commitBase/",
            commitBase,
            "$commitBase/static/out/vs/workbench/services/extensions/worker/webWorkerExtensionHostIframe.html",
        )
        for (method in listOf("GET", "POST", "HEAD", "PUT")) {
            for (path in paths) {
                val resp = c.shouldInterceptRequest(
                    view,
                    request(path, query = "folder=${untrusted.path}", mainFrame = true, method = method),
                )
                assertNotNull(resp, "$method $path returned null and would reach Node")
                assertEquals("FORBIDDEN", resp!!.reasonPhrase, "$method $path was not refused with 403")
            }
        }
        assertEquals(0, host.raised)
        assertNull(gate.question())
        assertTrue(logged.none { it.contains("untrusted-repo") })
        assertTrue(logged.none { it.contains("16507d91be0d4b9e0a0b6cc2b5f6d3a4c1e2f3a4") })
    }

    @Test
    fun `main-frame remote resource and other non-workbench routes return 403`() {
        val c = client()
        for (path in listOf("/vscode-remote-resource", "/callback", "//", "/.")) {
            val resp = c.shouldInterceptRequest(
                view,
                request(path, query = "path=/etc/hosts", mainFrame = true),
            )
            assertNotNull(resp, "$path returned null")
            assertEquals("FORBIDDEN", resp!!.reasonPhrase, "$path was not refused with 403")
        }
    }

    @Test
    fun `main-frame non-GET requests to workbench root are refused with 403`() {
        val untrusted = File(projects, "untrusted-repo").also { check(it.mkdirs()) }
        val c = client()
        for (method in listOf("POST", "HEAD", "PUT", "DELETE")) {
            val resp = c.shouldInterceptRequest(
                view,
                request("/", query = "folder=${untrusted.path}", mainFrame = true, method = method),
            )
            assertNotNull(resp, "$method / returned null and would bypass WorkspaceGate")
            assertEquals("FORBIDDEN", resp!!.reasonPhrase, "$method / was not refused with 403")
        }
        assertEquals(0, host.raised)
        assertNull(gate.question())
    }

    @Test
    fun `main-frame workbench root with untrusted folder still holds via WorkspaceGate`() {
        val untrusted = File(projects, "untrusted-repo").also { check(it.mkdirs()) }
        val resp = client().shouldInterceptRequest(
            view,
            request("/", query = "folder=${untrusted.path}&tkn=T", mainFrame = true, method = "GET"),
        )
        assertNotNull(resp)
        assertEquals("BARE_PAGE", resp!!.reasonPhrase)
        assertEquals(1, host.raised)
        assertEquals("untrusted-repo", gate.question()?.name)
    }

    @Test
    fun `subframe static route, nls bundle, and secret key requests remain unaffected`() {
        val assets = mockk<AssetManager>()
        every { assets.list("nls") } returns arrayOf("ja.json")
        every { assets.open("nls/ja.json") } answers { ByteArrayInputStream("[\"ok\"]".toByteArray()) }
        val c = client(assets)

        val framePath = "/stable-16507d91be0d4b9e0a0b6cc2b5f6d3a4c1e2f3a4/static/out/vs/workbench/" +
            "services/extensions/worker/webWorkerExtensionHostIframe.html"
        assertNull(
            c.shouldInterceptRequest(view, request(framePath, mainFrame = false)),
            "subframe static document must still reach the local server",
        )

        val nlsResp = c.shouldInterceptRequest(
            view,
            request(
                "/_nls/16507d91/1.150.0/ja/nls.messages.js",
                mainFrame = false,
                headers = emptyMap(),
            ),
        )
        assertEquals("NLS_BUNDLE", nlsResp?.reasonPhrase)

        val secretResp = c.shouldInterceptRequest(
            view,
            request(
                SECRET_KEY_PATH,
                mainFrame = false,
                method = "POST",
                headers = mapOf("Origin" to "http://127.0.0.1:$port", "Sec-Fetch-Site" to "same-origin"),
            ),
        )
        assertEquals("KEY", secretResp?.reasonPhrase)
    }
}
