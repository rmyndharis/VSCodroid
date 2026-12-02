package com.jayvirbhai.pocode.webview

import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.jayvirbhai.pocode.ToolchainActivity
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * Real Android WebView verification of [VSCodroidWebViewClient.interceptCrossPortLoopback].
 *
 * Exercises the production [VSCodroidWebView.configure] settings (leaving third-party
 * cookies disabled) and a three-level frame tree mirroring VSCodroid's extension webviews
 * (`http://127.0.0.1:<editorPort>` -> `https://test-webview.vscode-cdn.net` -> subframe
 * targeting `http://127.0.0.1:<otherPort>`). Proves on a real Chromium WebView that:
 * - the SHA-256-CSP redirect script preserves `#fragment` values (including special
 *   characters) onto `http://localhost:<otherPort>`,
 * - `127.0.0.1:<otherPort>` is never contacted and `vscode-tkn` is neither sent nor readable,
 * - same-origin `POST /auth` and `localStorage` succeed without globally enabling third-party
 *   cookies, and
 * - script-disabled frames fall back via `<noscript>` meta-refresh.
 */
@RunWith(AndroidJUnit4::class)
class CrossPortLoopbackWebViewTest {

    private data class RecordedRequest(
        val method: String,
        val path: String,
        val headers: Map<String, String>,
        val body: String,
    )

    private data class ServerReply(
        val status: Int,
        val headers: Map<String, String>,
        val body: String,
        val afterFlush: (() -> Unit)? = null,
    )

    private class TinyLoopbackServer(
        private val handler: (RecordedRequest) -> ServerReply,
    ) : AutoCloseable {
        val socket = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        val port: Int get() = socket.localPort
        val requests = CopyOnWriteArrayList<RecordedRequest>()
        val unexpectedError = AtomicReference<Throwable?>(null)
        private val closed = AtomicBoolean(false)
        private val activeClients = ConcurrentHashMap.newKeySet<Socket>()

        private val acceptThread = thread(isDaemon = true, name = "loopback-test-$port") {
            while (!closed.get()) {
                val client = try {
                    socket.accept()
                } catch (_: SocketException) {
                    break
                } catch (_: IOException) {
                    if (closed.get()) break else continue
                } catch (t: Throwable) {
                    if (!closed.get()) unexpectedError.compareAndSet(null, t)
                    break
                }
                if (closed.get()) {
                    runCatching { client.close() }
                    break
                }
                activeClients.add(client)
                if (closed.get()) {
                    activeClients.remove(client)
                    runCatching { client.close() }
                    break
                }
                thread(isDaemon = true, name = "loopback-conn-$port") {
                    try {
                        client.use { conn ->
                            conn.soTimeout = 5_000
                            val input = BufferedInputStream(conn.getInputStream())
                            val headerBytes = readHeaderBlock(input) ?: return@use
                            val headerLines = String(headerBytes, StandardCharsets.ISO_8859_1).split("\r\n")
                            val requestLine = headerLines.firstOrNull().orEmpty()
                            val parts = requestLine.split(' ')
                            if (parts.size < 2) return@use
                            val method = parts[0]
                            val path = parts[1]
                            val headers = LinkedHashMap<String, String>()
                            for (idx in 1 until headerLines.size) {
                                val line = headerLines[idx]
                                if (line.isEmpty()) break
                                val colon = line.indexOf(':')
                                if (colon > 0) {
                                    headers[line.substring(0, colon).trim().lowercase()] =
                                        line.substring(colon + 1).trim()
                                }
                            }
                            val contentLength = headers["content-length"]?.toIntOrNull()?.coerceIn(0, 65_536) ?: 0
                            val bodyBytes = ByteArray(contentLength)
                            var read = 0
                            while (read < contentLength) {
                                val n = input.read(bodyBytes, read, contentLength - read)
                                if (n < 0) break
                                read += n
                            }
                            if (read < contentLength || closed.get()) return@use
                            val req = RecordedRequest(
                                method,
                                path,
                                headers,
                                String(bodyBytes, 0, read, StandardCharsets.UTF_8),
                            )
                            requests.add(req)
                            val reply = handler(req)
                            val respBytes = reply.body.toByteArray(StandardCharsets.UTF_8)
                            val reason = when (reply.status) {
                                200 -> "OK"
                                403 -> "Forbidden"
                                else -> "Error"
                            }
                            val out = conn.getOutputStream()
                            val head = buildString {
                                append("HTTP/1.1 ").append(reply.status).append(' ').append(reason).append("\r\n")
                                append("Content-Length: ").append(respBytes.size).append("\r\n")
                                append("Connection: close\r\n")
                                for ((k, v) in reply.headers) {
                                    append(k).append(": ").append(v).append("\r\n")
                                }
                                append("\r\n")
                            }
                            out.write(head.toByteArray(StandardCharsets.ISO_8859_1))
                            out.write(respBytes)
                            out.flush()
                            reply.afterFlush?.invoke()
                        }
                    } catch (_: IOException) {
                        // Expected on speculative preconnects, timeouts, or teardown aborts.
                    } catch (t: Throwable) {
                        unexpectedError.compareAndSet(null, t)
                    } finally {
                        activeClients.remove(client)
                    }
                }
            }
        }

        private fun readHeaderBlock(input: BufferedInputStream): ByteArray? {
            val out = ByteArrayOutputStream(512)
            var matched = 0
            while (out.size() < 65_536) {
                val b = input.read()
                if (b < 0) return null
                out.write(b)
                matched = when {
                    matched == 0 && b == '\r'.code -> 1
                    matched == 1 && b == '\n'.code -> 2
                    matched == 2 && b == '\r'.code -> 3
                    matched == 3 && b == '\n'.code -> return out.toByteArray()
                    b == '\r'.code -> 1
                    else -> 0
                }
            }
            return null
        }

        override fun close() {
            closed.set(true)
            runCatching { socket.close() }
            acceptThread.join(1_000)
            for (client in activeClients) {
                runCatching { client.close() }
            }
            activeClients.clear()
        }
    }

    private lateinit var editorServer: TinyLoopbackServer
    private lateinit var otherServer: TinyLoopbackServer

    private fun serverErrorsSummary(): String =
        "editorServerError=${editorServer.unexpectedError.get()}, otherServerError=${otherServer.unexpectedError.get()}"

    private fun setCookieAndAwait(url: String, value: String) {
        val committed = CountDownLatch(1)
        val accepted = AtomicBoolean(false)
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val cm = CookieManager.getInstance()
            cm.setAcceptCookie(true)
            cm.setCookie(url, value) { result ->
                accepted.set(result == true)
                committed.countDown()
            }
            cm.flush()
        }
        assertTrue("timed out committing cookie for $url", committed.await(5, TimeUnit.SECONDS))
        assertTrue("CookieManager.setCookie returned false for $url", accepted.get())
    }

    @Before
    fun setUp() {
        setCookieAndAwait("http://127.0.0.1/", "vscode-tkn=editor-secret-token; path=/")
    }

    @After
    fun tearDown() {
        if (::otherServer.isInitialized) otherServer.close()
        if (::editorServer.isInitialized) editorServer.close()
        setCookieAndAwait("http://127.0.0.1/", "vscode-tkn=; Max-Age=0; path=/")
    }

    @Test
    fun subframeCrossPortRedirectPreservesFragmentAndIsolatesEditorCookieAndCompletesAuth() {
        val reported = CountDownLatch(1)
        val payloadRef = AtomicReference<JSONObject?>(null)
        val interceptedCrossPort = AtomicBoolean(false)
        val thirdPartyCookiesEnabled = AtomicBoolean(true)

        otherServer = TinyLoopbackServer { req ->
            when {
                req.method == "POST" && req.path == "/auth" -> {
                    val body = JSONObject(req.body)
                    val ok = req.headers["host"] == "localhost:${otherServer.port}" &&
                        req.headers["origin"] == "http://localhost:${otherServer.port}" &&
                        body.optString("bootstrapToken") == "boot-123"
                    if (ok) {
                        ServerReply(
                            200,
                            mapOf("Content-Type" to "application/json", "Cache-Control" to "no-store"),
                            """{"sessionToken":"csrf-ok"}""",
                        )
                    } else {
                        ServerReply(403, mapOf("Content-Type" to "text/plain"), "Forbidden Origin")
                    }
                }
                req.method == "POST" && req.path == "/report" -> {
                    payloadRef.set(JSONObject(req.body))
                    ServerReply(
                        200,
                        mapOf("Content-Type" to "text/plain"),
                        "ok",
                        afterFlush = { reported.countDown() },
                    )
                }
                else -> {
                    val page = """
                        <!doctype html><meta charset="utf-8"><script>
                        (async function() {
                          var hash = window.location.hash;
                          var match = hash.match(/[#&]t=([^&]+)/);
                          var tok = match ? decodeURIComponent(match[1]) : '';
                          var authStatus = 0;
                          var sessionToken = '';
                          if (tok) {
                            var resp = await fetch('/auth', {
                              method: 'POST',
                              headers: { 'Content-Type': 'application/json' },
                              body: JSON.stringify({ bootstrapToken: tok })
                            });
                            authStatus = resp.status;
                            if (resp.ok) {
                              sessionToken = (await resp.json()).sessionToken || '';
                            }
                          }
                          var localStorageOk = false;
                          try {
                            window.localStorage.setItem('agy_test_key', sessionToken);
                            localStorageOk = window.localStorage.getItem('agy_test_key') === sessionToken;
                          } catch (e) {
                            localStorageOk = false;
                          }
                          await fetch('/report', {
                            method: 'POST',
                            headers: { 'Content-Type': 'application/json' },
                            body: JSON.stringify({
                              href: window.location.href,
                              hostname: window.location.hostname,
                              port: window.location.port,
                              pathname: window.location.pathname,
                              search: window.location.search,
                              hash: hash,
                              cookie: document.cookie,
                              authStatus: authStatus,
                              sessionToken: sessionToken,
                              localStorageOk: localStorageOk
                            })
                          });
                        })();
                        </script>
                    """.trimIndent()
                    ServerReply(200, mapOf("Content-Type" to "text/html; charset=utf-8", "Cache-Control" to "no-store"), page)
                }
            }
        }

        editorServer = TinyLoopbackServer {
            val html = """
                <!doctype html><meta charset="utf-8">
                <iframe src="https://test-webview.vscode-cdn.net/host.html"></iframe>
            """.trimIndent()
            ServerReply(200, mapOf("Content-Type" to "text/html; charset=utf-8", "Cache-Control" to "no-store"), html)
        }

        val subframeUrl = "http://127.0.0.1:${otherServer.port}/app?a=1&amp;b=2#t=boot-123&amp;next=1"
        val middleHostHtml = """
            <!doctype html><meta charset="utf-8">
            <iframe id="jetski-frame" src="$subframeUrl"
              sandbox="allow-scripts allow-same-origin allow-popups allow-forms allow-popups-to-escape-sandbox allow-downloads"></iframe>
        """.trimIndent()

        runInWebView(
            editorPort = editorServer.port,
            otherPort = otherServer.port,
            middleHostHtml = middleHostHtml,
            onWebViewConfigured = { view ->
                thirdPartyCookiesEnabled.set(CookieManager.getInstance().acceptThirdPartyCookies(view))
            },
            onInterceptedCrossPort = { interceptedCrossPort.set(true) },
        ) {
            assertTrue(
                "timed out waiting for redirected iframe report (${serverErrorsSummary()})",
                reported.await(15, TimeUnit.SECONDS),
            )
        }

        assertNull("unexpected editorServer error", editorServer.unexpectedError.get())
        assertNull("unexpected otherServer error", otherServer.unexpectedError.get())
        assertFalse(
            "production WebView configuration must keep third-party cookies disabled",
            thirdPartyCookiesEnabled.get(),
        )
        assertTrue(
            "positive control failed: editorServer did not receive vscode-tkn cookie",
            editorServer.requests.any { it.headers["cookie"]?.contains("vscode-tkn=editor-secret-token") == true },
        )
        assertTrue(
            "expected shouldInterceptRequest to intercept the cross-port 127.0.0.1 navigation",
            interceptedCrossPort.get(),
        )
        val report = requireNotNull(payloadRef.get()) { "missing iframe report payload" }
        assertEquals("localhost", report.getString("hostname"))
        assertEquals(otherServer.port.toString(), report.getString("port"))
        assertEquals("/app", report.getString("pathname"))
        assertEquals("?a=1&b=2", report.getString("search"))
        assertEquals("#t=boot-123&next=1", report.getString("hash"))
        assertFalse(
            "editor vscode-tkn cookie leaked into document.cookie on localhost",
            report.getString("cookie").contains("vscode-tkn"),
        )
        assertEquals("POST /auth must succeed on localhost without enabling third-party cookies", 200, report.getInt("authStatus"))
        assertEquals("csrf-ok", report.getString("sessionToken"))
        assertTrue("localStorage must remain writable on localhost under default WebView settings", report.getBoolean("localStorageOk"))

        assertTrue(
            "127.0.0.1:<otherPort> must never receive a network request",
            otherServer.requests.none { it.headers["host"]?.startsWith("127.0.0.1") == true },
        )
        assertTrue(
            "vscode-tkn cookie must never accompany requests to otherPort",
            otherServer.requests.none { it.headers["cookie"]?.contains("vscode-tkn") == true },
        )
        val authReq = otherServer.requests.firstOrNull { it.method == "POST" && it.path == "/auth" }
        assertNotNull("POST /auth request was never sent", authReq)
        assertEquals("http://localhost:${otherServer.port}", authReq!!.headers["origin"])
    }

    @Test
    fun subframeCrossPortRedirectPreservesSpecialFragmentCharactersWithoutXssOrOpenRedirect() {
        val reported = CountDownLatch(1)
        val payloadRef = AtomicReference<JSONObject?>(null)
        val interceptedCrossPort = AtomicBoolean(false)

        // Fragment carries characters (semicolon, single/double quotes, angle brackets, @host)
        // that would break meta-refresh sanitization or attempt attribute/script injection if
        // interpolated into HTML.
        val rawFragment = "#t=a%26b%3Dc;url=https://evil.example@bad&q=\"'<script>window.__xss=1</script>"
        val rawFragmentJsLiteral = JSONObject.quote(rawFragment).replace("</", "<\\/")
        val rawFragmentHtmlAttr = rawFragment
            .replace("&", "&amp;")
            .replace("\"", "&quot;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")

        otherServer = TinyLoopbackServer { req ->
            if (req.method == "POST" && req.path == "/report") {
                payloadRef.set(JSONObject(req.body))
                ServerReply(
                    200,
                    mapOf("Content-Type" to "text/plain"),
                    "ok",
                    afterFlush = { reported.countDown() },
                )
            } else {
                val page = """
                    <!doctype html><meta charset="utf-8"><script>
                    var rawFragment = $rawFragmentJsLiteral;
                    var expectedHash = new URL('http://localhost/app?x=1' + rawFragment).hash;
                    fetch('/report', {
                      method: 'POST',
                      headers: { 'Content-Type': 'application/json' },
                      body: JSON.stringify({
                        hostname: window.location.hostname,
                        port: window.location.port,
                        pathname: window.location.pathname,
                        search: window.location.search,
                        hash: window.location.hash,
                        expectedHash: expectedHash,
                        xssTriggered: Boolean(window.__xss)
                      })
                    });
                    </script>
                """.trimIndent()
                ServerReply(200, mapOf("Content-Type" to "text/html; charset=utf-8", "Cache-Control" to "no-store"), page)
            }
        }

        editorServer = TinyLoopbackServer {
            val html = """
                <!doctype html><meta charset="utf-8">
                <iframe src="https://test-webview.vscode-cdn.net/host.html"></iframe>
            """.trimIndent()
            ServerReply(200, mapOf("Content-Type" to "text/html; charset=utf-8", "Cache-Control" to "no-store"), html)
        }

        val subframeUrlAttr = "http://127.0.0.1:${otherServer.port}/app?x=1$rawFragmentHtmlAttr"
        val middleHostHtml = """
            <!doctype html><meta charset="utf-8">
            <iframe src="$subframeUrlAttr" sandbox="allow-scripts allow-same-origin"></iframe>
        """.trimIndent()

        runInWebView(
            editorPort = editorServer.port,
            otherPort = otherServer.port,
            middleHostHtml = middleHostHtml,
            onInterceptedCrossPort = { interceptedCrossPort.set(true) },
        ) {
            assertTrue(
                "timed out waiting for special-fragment iframe report (${serverErrorsSummary()})",
                reported.await(15, TimeUnit.SECONDS),
            )
        }

        assertNull("unexpected editorServer error", editorServer.unexpectedError.get())
        assertNull("unexpected otherServer error", otherServer.unexpectedError.get())
        assertTrue(
            "expected shouldInterceptRequest to intercept the special-fragment 127.0.0.1 navigation",
            interceptedCrossPort.get(),
        )
        val report = requireNotNull(payloadRef.get()) { "missing special-fragment report payload" }
        assertEquals("localhost", report.getString("hostname"))
        assertEquals(otherServer.port.toString(), report.getString("port"))
        assertEquals("/app", report.getString("pathname"))
        assertEquals("?x=1", report.getString("search"))
        val actualHash = report.getString("hash")
        val expectedHash = report.getString("expectedHash")
        assertEquals(expectedHash, actualHash)
        assertTrue("fragment lost semicolon, @host, or ampersand payload: $actualHash", actualHash.startsWith("#t=a%26b%3Dc;url=https://evil.example@bad&q="))
        assertTrue("fragment lost double quote: $actualHash", actualHash.contains("\"") || actualHash.contains("%22"))
        assertTrue("fragment lost single quote: $actualHash", actualHash.contains("'"))
        assertTrue(
            "fragment lost script payload: $actualHash",
            actualHash.contains("<script>window.__xss=1</script>") || actualHash.contains("%3Cscript%3Ewindow.__xss=1%3C/script%3E"),
        )
        assertFalse("injected script in fragment must never execute", report.getBoolean("xssTriggered"))
        assertTrue(
            "127.0.0.1:<otherPort> must never receive a network request",
            otherServer.requests.none { it.headers["host"]?.startsWith("127.0.0.1") == true },
        )
    }

    @Test
    fun scriptDisabledIframeFallsBackToNoscriptMetaRefresh() {
        val landed = CountDownLatch(1)

        otherServer = TinyLoopbackServer { req ->
            val matched = req.method == "GET" &&
                req.path == "/noscript?a=1&b=2" &&
                req.headers["host"] == "localhost:${otherServer.port}"
            ServerReply(
                200,
                mapOf("Content-Type" to "text/html; charset=utf-8", "Cache-Control" to "no-store"),
                "<!doctype html>ok",
                afterFlush = if (matched) ({ landed.countDown() }) else null,
            )
        }

        editorServer = TinyLoopbackServer {
            val html = """
                <!doctype html><meta charset="utf-8">
                <iframe src="https://test-webview.vscode-cdn.net/host.html"></iframe>
            """.trimIndent()
            ServerReply(200, mapOf("Content-Type" to "text/html; charset=utf-8", "Cache-Control" to "no-store"), html)
        }

        // Disable JavaScript at the WebView level so the inline script cannot run and
        // <noscript><meta http-equiv="refresh"> must perform the redirect to localhost.
        val middleHostHtml = """
            <!doctype html><meta charset="utf-8">
            <iframe src="http://127.0.0.1:${otherServer.port}/noscript?a=1&amp;b=2"></iframe>
        """.trimIndent()

        runInWebView(
            editorPort = editorServer.port,
            otherPort = otherServer.port,
            middleHostHtml = middleHostHtml,
            javaScriptEnabled = false,
        ) {
            assertTrue(
                "timed out waiting for <noscript> fallback redirect to localhost (${serverErrorsSummary()})",
                landed.await(15, TimeUnit.SECONDS),
            )
        }

        assertNull("unexpected editorServer error", editorServer.unexpectedError.get())
        assertNull("unexpected otherServer error", otherServer.unexpectedError.get())
        assertTrue(
            "127.0.0.1:<otherPort> must never receive a network request",
            otherServer.requests.none { it.headers["host"]?.startsWith("127.0.0.1") == true },
        )
        assertTrue(
            "vscode-tkn cookie must never accompany requests to otherPort",
            otherServer.requests.none { it.headers["cookie"]?.contains("vscode-tkn") == true },
        )
    }

    private fun runInWebView(
        editorPort: Int,
        otherPort: Int,
        middleHostHtml: String,
        javaScriptEnabled: Boolean = true,
        onWebViewConfigured: ((WebView) -> Unit)? = null,
        onInterceptedCrossPort: ((WebResourceRequest) -> Unit)? = null,
        awaitBlock: () -> Unit,
    ) {
        var webView: WebView? = null
        ActivityScenario.launch(ToolchainActivity::class.java).use { scenario ->
            var testFailure: Throwable? = null
            try {
                scenario.onActivity { activity ->
                    val view = WebView(activity)
                    webView = view
                    VSCodroidWebView.configure(view)
                    onWebViewConfigured?.invoke(view)
                    if (!javaScriptEnabled) {
                        view.settings.javaScriptEnabled = false
                    }
                    activity.setContentView(view)
                    view.webViewClient = object : WebViewClient() {
                        override fun shouldInterceptRequest(
                            view: WebView,
                            request: WebResourceRequest,
                        ): WebResourceResponse? {
                            val uri = request.url
                            if (uri?.host == "127.0.0.1" && uri.port == otherPort) {
                                onInterceptedCrossPort?.invoke(request)
                            }
                            VSCodroidWebViewClient.interceptCrossPortLoopback(request, editorPort)?.let { return it }
                            if (uri?.host == "test-webview.vscode-cdn.net" && uri.path == "/host.html") {
                                return WebResourceResponse(
                                    "text/html",
                                    "utf-8",
                                    200,
                                    "OK",
                                    mapOf("Cache-Control" to "no-store"),
                                    ByteArrayInputStream(middleHostHtml.toByteArray(StandardCharsets.UTF_8)),
                                )
                            }
                            return null
                        }

                        override fun onRenderProcessGone(
                            view: WebView,
                            detail: RenderProcessGoneDetail,
                        ): Boolean = true
                    }
                    view.loadUrl("http://127.0.0.1:$editorPort/")
                }
                awaitBlock()
            } catch (t: Throwable) {
                testFailure = t
                throw t
            } finally {
                val cleanupError = runCatching {
                    scenario.onActivity {
                        webView?.let { view ->
                            view.stopLoading()
                            (view.parent as? ViewGroup)?.removeView(view)
                            view.destroy()
                        }
                    }
                }.exceptionOrNull()
                if (cleanupError != null) {
                    if (testFailure != null) {
                        testFailure.addSuppressed(cleanupError)
                    } else {
                        throw cleanupError
                    }
                }
            }
        }
    }
}
