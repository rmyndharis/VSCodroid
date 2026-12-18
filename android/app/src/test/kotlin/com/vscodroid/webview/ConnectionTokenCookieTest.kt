package com.vscodroid.webview

import android.content.Context
import android.net.Uri
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import com.vscodroid.MainActivity
import com.vscodroid.activeProductPrefixLoader
import com.vscodroid.applyConnectionToken
import com.vscodroid.applyEditorLanguage
import com.vscodroid.parseServerPathPrefix
import com.vscodroid.scheduleProductPrefixLoad
import com.vscodroid.warmProductPathPrefixOnIo
import com.vscodroid.service.NodeService
import com.vscodroid.service.mockEditorGateway
import com.vscodroid.util.Logger
import io.mockk.ConstantMatcher
import io.mockk.EqMatcher
import io.mockk.FunctionMatcher
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread

/**
 * Verifies path-scoped `vscode-tkn` cookie cleanup and upstream `Set-Cookie` stripping so
 * rotated server tokens under `Path=/` are never shadowed by stale `/<quality>-<commit>` cookies.
 */
class ConnectionTokenCookieTest {

    @TempDir
    lateinit var temp: File

    private val port = 41234
    private val cookies = mutableListOf<Pair<String, String>>()
    private val manager = mockk<CookieManager>(relaxed = true)

    @BeforeEach
    fun setUp() {
        cookies.clear()
        mockEditorGateway().bind(port)
        mockkObject(Logger)
        every { Logger.d(any(), any()) } just Runs
        every { Logger.i(any(), any()) } just Runs
        every { Logger.w(any(), any()) } just Runs
        every { Logger.w(any(), any(), any()) } just Runs
        every { Logger.e(any(), any()) } just Runs
        every { Logger.e(any(), any(), any()) } just Runs

        mockkStatic(CookieManager::class)
        every { CookieManager.getInstance() } returns manager
        every { manager.setCookie(any(), any()) } answers {
            synchronized(cookies) {
                cookies += firstArg<String>() to secondArg<String>()
            }
        }
    }

    @AfterEach
    fun tearDown() = unmockkAll()

    private fun setField(target: Any, name: String, value: Any?) {
        generateSequence<Class<*>>(target.javaClass) { it.superclass }
            .mapNotNull { runCatching { it.getDeclaredField(name) }.getOrNull() }
            .first()
            .apply { isAccessible = true }
            .set(target, value)
    }

    private fun client() = VSCodroidWebViewClient(
        allowedPort = { port },
        resourceRules = noResourceRules(),
        openFolder = { null },
        connectionToken = { "live-token" },
        onCrash = {},
        onPageLoaded = {},
        onRetryServer = {},
    )

    @Test
    fun `expiredConnectionTokenCookie formats Max-Age=0 with exact path`() {
        assertEquals(
            "vscode-tkn=; Max-Age=0; SameSite=Lax; path=/stable-abc",
            VSCodroidWebViewClient.expiredConnectionTokenCookie("/stable-abc"),
        )
        assertEquals(
            "vscode-tkn=; Max-Age=0; SameSite=Lax; path=/stable-abc/",
            VSCodroidWebViewClient.expiredConnectionTokenCookie("/stable-abc/"),
        )
    }

    @Test
    fun `client tracks observed static prefixes cleanly and bounds capacity`() {
        val c = client()
        val view = mockk<WebView>(relaxed = true)
        val staticUri = mockk<Uri>(relaxed = true)
        every { staticUri.scheme } returns "http"
        every { staticUri.host } returns "127.0.0.1"
        every { staticUri.port } returns port
        every { staticUri.path } returns "/stable-deadbeef/static/out/vs/workbench/services/extensions/worker/webWorkerExtensionHostIframe.html"
        every { staticUri.encodedPath } returns "/stable-deadbeef/static/out/vs/workbench/services/extensions/worker/webWorkerExtensionHostIframe.html"
        val req = mockk<WebResourceRequest>(relaxed = true)
        every { req.url } returns staticUri
        every { req.method } returns "GET"
        every { req.isForMainFrame } returns false
        every { req.requestHeaders } returns mapOf("Accept" to "text/html")

        assertNull(c.shouldInterceptRequest(view, req))
        assertTrue("stable-deadbeef" in c.observedStaticPrefixes())

        // Invalid or traversal prefixes are never recorded, and the cache stays bounded.
        c.recordStaticPrefix("..")
        c.recordStaticPrefix("bad/slash")
        c.recordStaticPrefix("bad;attr")
        repeat(32) { idx -> c.recordStaticPrefix("stable-$idx") }

        val recorded = c.observedStaticPrefixes()
        assertFalse(".." in recorded)
        assertFalse("bad/slash" in recorded)
        assertFalse("bad;attr" in recorded)
        assertTrue(recorded.size <= 16, "prefix cache exceeded cap: ${recorded.size}")
    }

    @Test
    fun `applyConnectionToken expires observed client prefixes when setting root path`() {
        val c = client()
        c.recordStaticPrefix("stable-abc123")
        val view = mockk<WebView>(relaxed = true)
        every { view.webViewClient } returns c

        val service = mockk<NodeService>(relaxed = true)
        every { service.getConnectionToken() } returns "rotated-token"

        val appContext = mockk<Context>(relaxed = true)
        val screen = mockk<MainActivity>(relaxed = true)
        every { screen.applicationContext } returns appContext
        setField(screen, "tag", "MainActivity")
        setField(screen, "nodeService", service)
        screen.webView = view

        screen.applyConnectionToken(port)

        val snapshot = synchronized(cookies) { cookies.toList() }
        assertTrue(
            snapshot.contains("http://127.0.0.1/" to "vscode-tkn=rotated-token; Max-Age=604800; SameSite=Lax; path=/"),
            "missing live Path=/ cookie: $snapshot",
        )
        assertTrue(
            snapshot.contains(
                "http://127.0.0.1/stable-abc123/" to "vscode-tkn=; Max-Age=0; SameSite=Lax; path=/stable-abc123",
            ),
            "missing Max-Age=0 cleanup for /stable-abc123: $snapshot",
        )
        assertTrue(
            snapshot.contains(
                "http://127.0.0.1/stable-abc123/" to "vscode-tkn=; Max-Age=0; SameSite=Lax; path=/stable-abc123/",
            ),
            "missing Max-Age=0 cleanup for /stable-abc123/: $snapshot",
        )
    }

    @Test
    fun `applyConnectionToken loads product prefix off main thread and expires stale cookies`() {
        val filesDir = File(temp, "files")
        val productFile = File(filesDir, "server/vscode-reh/product.json").apply {
            parentFile!!.mkdirs()
            writeText("""{"quality":"stable","commit":"feedface1234"}""")
        }
        assertTrue(productFile.isFile)
        assertEquals("stable-feedface1234", parseServerPathPrefix(productFile.readText()))

        val service = mockk<NodeService>(relaxed = true)
        every { service.getConnectionToken() } returns "fresh-token"

        val appContext = mockk<Context>(relaxed = true)
        every { appContext.filesDir } returns filesDir
        val screen = mockk<MainActivity>(relaxed = true)
        every { screen.applicationContext } returns appContext
        setField(screen, "tag", "MainActivity")
        setField(screen, "nodeService", service)

        val loaderThread = screen.scheduleProductPrefixLoad(appContext, port)
        assertNotNull(loaderThread, "background product.json loader was not started")
        assertFalse(loaderThread === Thread.currentThread(), "product.json load must run off main thread")
        loaderThread!!.join(5_000)

        val afterLoad = synchronized(cookies) { cookies.toList() }
        assertTrue(
            afterLoad.contains(
                "http://127.0.0.1/stable-feedface1234/" to
                    "vscode-tkn=; Max-Age=0; SameSite=Lax; path=/stable-feedface1234",
            ),
            "background product load did not expire stale prefix cookie: $afterLoad",
        )

        synchronized(cookies) { cookies.clear() }
        screen.applyConnectionToken(port)
        val onSubsequentApply = synchronized(cookies) { cookies.toList() }
        assertTrue(
            onSubsequentApply.contains(
                "http://127.0.0.1/" to "vscode-tkn=fresh-token; Max-Age=604800; SameSite=Lax; path=/",
            ),
        )
        assertTrue(
            onSubsequentApply.contains(
                "http://127.0.0.1/stable-feedface1234/" to
                    "vscode-tkn=; Max-Age=0; SameSite=Lax; path=/stable-feedface1234",
            ),
            "cached product prefix was not expired during applyConnectionToken: $onSubsequentApply",
        )
        assertTrue(
            onSubsequentApply.contains(
                "http://127.0.0.1/stable-feedface1234/" to
                    "vscode-tkn=; Max-Age=0; SameSite=Lax; path=/stable-feedface1234/",
            ),
        )
    }

    @Test
    fun `applyEditorLanguage followed by applyConnectionToken expires product prefix on cold start`() {
        val filesDir = File(temp, "cold-start-files")
        File(filesDir, "server/vscode-reh/product.json").apply {
            parentFile!!.mkdirs()
            writeText("""{"quality":"stable","commit":"c01d57a7"}""")
        }

        val service = mockk<NodeService>(relaxed = true)
        every { service.getConnectionToken() } returns "cold-token"

        val appContext = mockk<Context>(relaxed = true)
        every { appContext.filesDir } returns filesDir
        val screen = mockk<MainActivity>(relaxed = true)
        every { screen.applicationContext } returns appContext
        setField(screen, "tag", "MainActivity")
        setField(screen, "nodeService", service)

        // Mimic loadVSCode order: applyEditorLanguage() starts loading with port=0,
        // then applyConnectionToken(port) runs immediately afterwards.
        screen.applyEditorLanguage()
        screen.applyConnectionToken(port)
        activeProductPrefixLoader(appContext)?.join(5_000)

        val snapshot = synchronized(cookies) { cookies.toList() }
        assertTrue(
            snapshot.contains(
                "http://127.0.0.1/" to "vscode-tkn=cold-token; Max-Age=604800; SameSite=Lax; path=/",
            ),
            "missing Path=/ cookie: $snapshot",
        )
        assertTrue(
            snapshot.contains(
                "http://127.0.0.1/stable-c01d57a7/" to
                    "vscode-tkn=; Max-Age=0; SameSite=Lax; path=/stable-c01d57a7",
            ),
            "cold-start applyEditorLanguage + applyConnectionToken missed /stable-c01d57a7 cleanup: $snapshot",
        )
        assertTrue(
            snapshot.contains(
                "http://127.0.0.1/stable-c01d57a7/" to
                    "vscode-tkn=; Max-Age=0; SameSite=Lax; path=/stable-c01d57a7/",
            ),
            "cold-start applyEditorLanguage + applyConnectionToken missed /stable-c01d57a7/ cleanup: $snapshot",
        )
    }

    @Test
    fun `warmProductPathPrefixOnIo allows immediate synchronous prefix expiry on applyConnectionToken`() {
        val filesDir = File(temp, "sync-warm-files")
        File(filesDir, "server/vscode-reh/product.json").apply {
            parentFile!!.mkdirs()
            writeText("""{"quality":"stable","commit":"51c01d00"}""")
        }

        val service = mockk<NodeService>(relaxed = true)
        every { service.getConnectionToken() } returns "warm-token"

        val appContext = mockk<Context>(relaxed = true)
        every { appContext.filesDir } returns filesDir
        val screen = mockk<MainActivity>(relaxed = true)
        every { screen.applicationContext } returns appContext
        setField(screen, "tag", "MainActivity")
        setField(screen, "nodeService", service)

        assertEquals("stable-51c01d00", warmProductPathPrefixOnIo(screen))
        screen.applyConnectionToken(port)
        assertNull(activeProductPrefixLoader(appContext), "already-warmed prefix should not spawn a background thread")

        val snapshot = synchronized(cookies) { cookies.toList() }
        assertTrue(
            snapshot.contains(
                "http://127.0.0.1/stable-51c01d00/" to
                    "vscode-tkn=; Max-Age=0; SameSite=Lax; path=/stable-51c01d00",
            ),
            "applyConnectionToken did not synchronously expire warmed prefix: $snapshot",
        )
        assertTrue(
            snapshot.contains(
                "http://127.0.0.1/stable-51c01d00/" to
                    "vscode-tkn=; Max-Age=0; SameSite=Lax; path=/stable-51c01d00/",
            ),
            "applyConnectionToken did not synchronously expire warmed prefix/: $snapshot",
        )
    }

    @Test
    fun `proxyToLocalhost strips Set-Cookie headers from upstream static responses`() {
        mockkStatic(Uri::class)
        every { Uri.encode(any()) } answers { firstArg<String>() }
        mockkConstructor(WebResourceResponse::class)

        var capturedHeaders: Map<String, String>? = null
        val headerMatcher = FunctionMatcher<Map<String, String>>(
            { headers -> capturedHeaders = headers; true },
            Map::class as kotlin.reflect.KClass<Map<String, String>>,
        )
        every { anyConstructed<WebResourceResponse>().reasonPhrase } returns "OTHER"
        every {
            constructedWith<WebResourceResponse>(
                EqMatcher("application/javascript"),
                EqMatcher("utf-8"),
                EqMatcher(200),
                ConstantMatcher<Any>(true),
                headerMatcher,
                ConstantMatcher<Any>(true),
            ).reasonPhrase
        } returns "PROXIED_200"

        ServerSocket(0, 0, InetAddress.getByName("127.0.0.1")).use { server ->
            val worker = thread(name = "proxy-cookie-strip-stub", isDaemon = true) {
                server.accept().use { socket ->
                    val reader = socket.getInputStream().bufferedReader()
                    while (!reader.readLine().isNullOrEmpty()) { }
                    val body = "console.log('ok');"
                    val response = buildString {
                        append("HTTP/1.1 200 OK\r\n")
                        append("Content-Type: application/javascript; charset=utf-8\r\n")
                        append("Set-Cookie: vscode-tkn=stale-shadow; Max-Age=604800; Path=/stable-abc\r\n")
                        append("set-cookie: extra=1\r\n")
                        append("X-Test-Header: preserved\r\n")
                        append("Content-Length: ${body.length}\r\n")
                        append("Connection: close\r\n\r\n")
                        append(body)
                    }
                    socket.getOutputStream().apply {
                        write(response.toByteArray(Charsets.UTF_8))
                        flush()
                    }
                }
            }
            try {
                val uri = mockk<Uri>(relaxed = true)
                every { uri.host } returns "0f7c2b1a.vscode-cdn.net"
                every { uri.path } returns "/stable/abc/out/vs/workbench/workbench.js"
                every { uri.query } returns null
                every { uri.toString() } returns "https://0f7c2b1a.vscode-cdn.net/stable/abc/out/vs/workbench/workbench.js"
                val req = mockk<WebResourceRequest>(relaxed = true)
                every { req.url } returns uri
                every { req.method } returns "GET"

                val resp = VSCodroidWebViewClient.interceptCdnRequest(
                    req,
                    server.localPort,
                    { "live-token" },
                    emptyList(),
                    emptyList(),
                    { null },
                    tokenWaitMs = 0,
                )
                assertNotNull(resp)
                assertEquals("PROXIED_200", resp!!.reasonPhrase)
                val headers = checkNotNull(capturedHeaders)
                assertFalse(
                    headers.keys.any { it.equals("Set-Cookie", ignoreCase = true) },
                    "Set-Cookie leaked through proxyToLocalhost: $headers",
                )
                assertEquals("preserved", headers["X-Test-Header"])
                assertEquals("public, max-age=31536000, immutable", headers["Cache-Control"])
            } finally {
                worker.join(5_000)
            }
        }
    }
}
