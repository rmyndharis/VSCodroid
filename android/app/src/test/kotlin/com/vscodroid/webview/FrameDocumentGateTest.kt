package com.vscodroid.webview

import android.net.Uri
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import com.vscodroid.isWorkbenchUrl
import com.vscodroid.parseServerPathPrefix
import com.vscodroid.service.EditorGateway
import com.vscodroid.service.mockEditorGateway
import com.vscodroid.util.Logger
import io.mockk.ConstantMatcher
import io.mockk.EqMatcher
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkObject
import io.mockk.unmockkAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * Which documents a frame may load from the editor's own origin.
 *
 * A script in a webview is same-origin with its host frame, so a notebook output of a cloned repository
 * can make a frame navigate to `/vscode-remote-resource?path=<a workspace file>`. Loaded there, that file
 * runs at the workbench's origin and can read what the page holds and the secrets it seals. The only
 * thing in the way was the cookie's `SameSite=Lax`, which applies to a navigation another site started
 * and says nothing about the rest, and the app now writes the cookie itself. So the client refuses it.
 *
 * `WebResourceRequest.isForMainFrame` is true for the main document only; every request a frame makes,
 * script and image included, reads false. What tells a document from the rest is the `Accept` the browser
 * writes on a navigation, which is what is delivered here: the cases below send it, and `Sec-Fetch-Mode`
 * where it is.
 */
class FrameDocumentGateTest {

    private val port = 41234
    private val logged = mutableListOf<String>()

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
        // The stub android.jar cannot build a response. Each kind this client makes is named by what
        // it was built with, so a case can say which one it got.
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
                EqMatcher("text/plain"), EqMatcher("utf-8"), EqMatcher(503), EqMatcher("Service Unavailable"),
                EqMatcher(mapOf("Cache-Control" to "no-store")), ConstantMatcher<Any>(true),
            ).reasonPhrase
        } returns "UNAVAILABLE"
        every {
            constructedWith<WebResourceResponse>(
                EqMatcher("text/html"), EqMatcher("utf-8"), EqMatcher(200), EqMatcher("OK"),
                ConstantMatcher<Any>(true), ConstantMatcher<Any>(true),
            ).reasonPhrase
        } returns "REDIRECT"
    }

    @AfterEach
    fun tearDown() = unmockkAll()

    private fun client() = VSCodroidWebViewClient(
        allowedPort = { port },
        resourceRules = noResourceRules(),
        openFolder = { null },
        connectionToken = { null },
        onCrash = {},
        onPageLoaded = {},
        onRetryServer = {},
    )

    private fun request(
        path: String,
        headers: Map<String, String>,
        mainFrame: Boolean = false,
        uriPort: Int = port,
        method: String = "GET",
    ): WebResourceRequest {
        val uri = mockk<Uri>(relaxed = true)
        every { uri.scheme } returns "http"
        every { uri.host } returns "127.0.0.1"
        every { uri.port } returns uriPort
        every { uri.path } returns path
        every { uri.encodedPath } returns path
        every { uri.pathSegments } returns path.split('/').filter { it.isNotEmpty() }
        every { uri.toString() } returns "http://127.0.0.1:$uriPort$path"
        val request = mockk<WebResourceRequest>(relaxed = true)
        every { request.url } returns uri
        every { request.method } returns method
        every { request.isForMainFrame } returns mainFrame
        every { request.requestHeaders } returns headers
        return request
    }

    private val navigation = mapOf("Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
    private val webView = mockk<WebView>(relaxed = true)

    private fun intercepted(request: WebResourceRequest): WebResourceResponse? =
        client().shouldInterceptRequest(webView, request)

    private val remoteResource = "/vscode-remote-resource"
    // As the packaged workbench loads its extension host: /<quality>-<commit>/static/out/..., with the
    // 40 hex digits of a real commit. `ExtensionHostFrameWireTest` ties this shape to the shipped tree.
    private val extensionHostFrame = "/stable-16507d91be0d4b9e0a0b6cc2b5f6d3a4c1e2f3a4/static/out/vs/workbench/" +
        "services/extensions/worker/webWorkerExtensionHostIframe.html"

    @Test
    fun `a document in a frame outside the static route is refused`() {
        val answer = intercepted(request(remoteResource, navigation))

        assertNotNull(answer, "the navigation was left to the network, with the workbench's cookie")
        assertEquals("FORBIDDEN", answer!!.reasonPhrase)
        assertTrue(logged.any { it.contains("frame document") }, "the refusal was not logged: $logged")
        assertTrue(logged.none { it.contains(remoteResource) }, "the page's path was logged: $logged")
    }

    @Test
    fun `Sec-Fetch-Mode navigate is read where it is delivered`() {
        val answer = intercepted(request(remoteResource, mapOf("Sec-Fetch-Mode" to "navigate")))

        assertEquals("FORBIDDEN", answer?.reasonPhrase)
    }

    @Test
    fun `a form posted into a frame is a document as well`() {
        val answer = intercepted(request(remoteResource, navigation, method = "POST"))

        assertEquals("FORBIDDEN", answer?.reasonPhrase)
    }

    @Test
    fun `the root and any other page of the origin are refused in a frame`() {
        for (path in listOf("/", "/callback", "/stable-abc123/web-extension-resource/x/index.html", "/_nls/a/b/en/x")) {
            assertEquals("FORBIDDEN", intercepted(request(path, navigation))?.reasonPhrase, path)
        }
    }

    @Test
    fun `the extension host's frame under the static route still loads`() {
        assertNull(intercepted(request(extensionHostFrame, navigation)), "the extension host frame was refused")
        assertNull(intercepted(request(extensionHostFrame, mapOf("Sec-Fetch-Mode" to "navigate"))))
    }

    @Test
    fun `a subresource outside the static route is left to the server`() {
        // What the Markdown preview, the image preview and an extension's webview load from
        // /vscode-remote-resource: no document, so no gate.
        for (accept in listOf(
            "image/avif,image/webp,image/apng,image/svg+xml,image/*,*/*;q=0.8",
            "*/*",
            "text/css,*/*;q=0.1",
            "application/json",
        )) {
            assertNull(intercepted(request(remoteResource, mapOf("Accept" to accept))), accept)
        }
        assertNull(intercepted(request(remoteResource, emptyMap())), "a request with no Accept at all is not a document")
        assertNull(
            intercepted(request(remoteResource, mapOf("Sec-Fetch-Mode" to "cors", "Accept" to "text/html"))),
            "Sec-Fetch-Mode, where it is delivered, decides over Accept",
        )
    }

    @Test
    fun `only the workbench path is left to the server for the main frame`() {
        assertNull(intercepted(request("/", navigation, mainFrame = true)))
        val nonWorkbench = intercepted(request(remoteResource, navigation, mainFrame = true))
        assertNotNull(nonWorkbench, "non-workbench main-frame navigation must not reach the server")
        assertEquals("FORBIDDEN", nonWorkbench!!.reasonPhrase)
        assertTrue(logged.none { it.contains(remoteResource) }, "the page's path was logged: $logged")
    }

    @Test
    fun `a frame navigation to another loopback port still gets the localhost redirect`() {
        // The cross-port isolation, which has to keep answering the frames of a dev server preview.
        val answer = intercepted(request("/app", navigation, uriPort = 5173))

        assertEquals("REDIRECT", answer?.reasonPhrase)
    }

    @Test
    fun `an origin the app does not hold is refused before anything else`() {
        EditorGateway.instance.release(port)

        assertEquals("UNAVAILABLE", intercepted(request(extensionHostFrame, navigation))?.reasonPhrase)
        assertEquals("UNAVAILABLE", intercepted(request(remoteResource, navigation))?.reasonPhrase)
    }

    @Test
    fun `a navigation of a frame outside the static route is declined before it loads`() {
        val view = mockk<WebView>(relaxed = true)
        every { view.url } returns "http://127.0.0.1:$port/?folder=%2Fhome"

        assertTrue(client().shouldOverrideUrlLoading(view, request(remoteResource, emptyMap())), "a frame page was loaded")
        assertFalse(
            client().shouldOverrideUrlLoading(view, request(extensionHostFrame, emptyMap())),
            "the extension host frame was declined",
        )
        // The main frame keeps its own rule: only `/` is the page.
        assertTrue(client().shouldOverrideUrlLoading(view, request(remoteResource, emptyMap(), mainFrame = true)))
        assertFalse(client().shouldOverrideUrlLoading(view, request("/", emptyMap(), mainFrame = true)))
    }

    @Test
    fun `only a path under the static route is a static path`() {
        val static = VSCodroidWebViewClient.Companion::isStaticPath
        assertTrue(static("/stable-abc/static/out/x.html"))
        assertTrue(static("/insider-1f/static/a"))
        assertTrue(static("/stable-abc/static/"))
        assertFalse(static("/stable-abc/static"), "no route without the slash after it")
        assertFalse(static("/vscode-remote-resource"))
        assertFalse(static("/static/x/y"), "the first segment is the product, not the route")
        assertFalse(static("/stable-abc/%73tatic/x"), "the server's prefix is the raw path")
        assertFalse(static("/stable-abc/static%2Fx"))
        assertFalse(static("//static/x/y"))
        assertFalse(static("/vscode-remote-resource/x/static/y"))
        assertFalse(static(""))
        assertFalse(static(null))
    }

    @Test
    fun `a request is a document by Sec-Fetch-Mode when it is there and by Accept when it is not`() {
        val document = VSCodroidWebViewClient.Companion::isDocumentRequest
        assertTrue(document(mapOf("accept" to "text/html,application/xhtml+xml")), "header names are not case sensitive")
        assertTrue(document(mapOf("Sec-Fetch-Mode" to "Navigate")))
        assertFalse(document(mapOf("Sec-Fetch-Mode" to "no-cors", "Accept" to "text/html")))
        assertFalse(document(mapOf("Accept" to "*/*")))
        assertFalse(document(emptyMap()))
        assertFalse(document(null))
    }

    @Test
    fun `non-main-frame prefixed root path is refused and root path does not throw`() {
        assertEquals("FORBIDDEN", intercepted(request("/stable-abc/", emptyMap()))?.reasonPhrase)
        assertNull(intercepted(request("/", emptyMap())))
    }

    @Test
    fun `https loopback URLs are not treated as workbench URLs and null product fields do not become literal null`() {
        assertFalse(isWorkbenchUrl("https://127.0.0.1:$port/", port))
        assertTrue(isWorkbenchUrl("http://127.0.0.1:$port/", port))
        assertEquals("oss-abc123", parseServerPathPrefix("""{"quality": null, "commit": "abc123"}"""))
        assertEquals("stable-dev", parseServerPathPrefix("""{"quality": "stable", "commit": null}"""))
        assertEquals("oss-dev", parseServerPathPrefix("""{"quality": null, "commit": null}"""))
        assertEquals("stable-abc123", parseServerPathPrefix("""{"quality": "stable", "commit": "abc123"}"""))
    }
}
