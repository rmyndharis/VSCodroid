package com.vscodroid.webview

import android.net.Uri
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import com.vscodroid.MainActivity
import com.vscodroid.applyConnectionToken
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
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread

/**
 * Verifies path-scoped `vscode-tkn` cookie cleanup and upstream `Set-Cookie` stripping so
 * rotated server tokens under `Path=/` are never shadowed by stale `/<quality>-<commit>` cookies.
 */
class ConnectionTokenCookieTest {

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
        every { manager.setCookie(any(), any()) } answers { cookies += firstArg<String>() to secondArg<String>() }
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
    fun `the token goes into the root cookie, and the cookies of the server's own path are ended`() {
        val service = mockk<NodeService>(relaxed = true)
        every { service.getConnectionToken() } returns "rotated-token"
        val screen = mockk<MainActivity>(relaxed = true)
        setField(screen, "tag", "MainActivity")
        setField(screen, "nodeService", service)

        screen.applyConnectionToken(port, serverPath = "stable-abc123")

        val live = "http://127.0.0.1/" to "vscode-tkn=rotated-token; Max-Age=604800; SameSite=Lax; path=/"
        assertEquals(
            listOf(
                live,
                "http://127.0.0.1/stable-abc123/" to "vscode-tkn=; Max-Age=0; SameSite=Lax; path=/stable-abc123",
                "http://127.0.0.1/stable-abc123/" to "vscode-tkn=; Max-Age=0; SameSite=Lax; path=/stable-abc123/",
            ),
            cookies,
        )

        cookies.clear()
        screen.applyConnectionToken(port, serverPath = "")
        assertEquals(listOf(live), cookies, "a build without a server tree has no path to name")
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
