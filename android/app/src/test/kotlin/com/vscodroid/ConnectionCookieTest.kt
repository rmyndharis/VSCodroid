package com.vscodroid

import android.os.SystemClock
import android.webkit.CookieManager
import com.vscodroid.service.EditorGateway
import com.vscodroid.service.NodeService
import com.vscodroid.service.mockEditorGateway
import com.vscodroid.util.AppNotices
import com.vscodroid.util.Logger
import com.vscodroid.webview.VSCodroidWebViewClient
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import io.mockk.verify
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/**
 * That the app keeps the editor's own cookie alive, and only for the origin it holds.
 *
 * The server authenticates every route but three by the `vscode-tkn` cookie it sets, for seven days,
 * on the one request that carries `tkn`. The app sends `tkn` on its own navigations and nowhere else,
 * so an activity left in Recents for a week, which the foreground service makes ordinary, reloaded into
 * "Forbidden." and nothing announced readiness again. The app writes the same cookie itself, from the
 * token it holds, whenever the server is ready: at every load, which also covers a new token, and on
 * every return to the foreground, before the reload.
 *
 * Cookies are per host and never per port, and any app can bind a loopback port, so the value is written
 * only while the app's own listener holds the port the page was loaded from, and it is never logged.
 */
class ConnectionCookieTest {

    private val port = 41234
    private val cookies = mutableListOf<Pair<String, String>>()
    private val logged = mutableListOf<String>()
    private val order = mutableListOf<String>()
    private val manager = mockk<CookieManager>(relaxed = true)

    @BeforeEach
    fun setUp() {
        cookies.clear()
        logged.clear()
        order.clear()
        mockEditorGateway().bind(port)
        mockkObject(Logger)
        every { Logger.d(any(), any()) } answers { logged += secondArg<String>() }
        every { Logger.i(any(), any()) } answers { logged += secondArg<String>() }
        every { Logger.w(any(), any()) } answers { logged += secondArg<String>() }
        every { Logger.w(any(), any(), any()) } answers { logged += secondArg<String>() }
        every { Logger.e(any(), any()) } answers { logged += secondArg<String>() }
        every { Logger.e(any(), any(), any()) } answers { logged += secondArg<String>() }
        mockkStatic(CookieManager::class)
        every { CookieManager.getInstance() } returns manager
        every { manager.setCookie(any(), any()) } answers {
            cookies += firstArg<String>() to secondArg<String>()
            if (firstArg<String>() == ROOT) order += "cookie"
        }
        mockkObject(AppNotices)
    }

    @AfterEach
    fun tearDown() = unmockkAll()

    private fun cookieOf(token: String?, forPort: Int = port) =
        VSCodroidWebViewClient.connectionTokenCookie(forPort) { token }

    @Test
    fun `the cookie is the one the server sets, with its name, path and attributes`() {
        // The server writes `vscode-tkn=<token>; Max-Age=604800; SameSite=Lax` on a request to `/`, so
        // its path is `/` and its domain the host alone: this cookie has the same identity and replaces it.
        assertEquals("vscode-tkn=0f8e-AB_9; Max-Age=604800; SameSite=Lax; path=/", cookieOf("0f8e-AB_9"))
    }

    @Test
    fun `nothing is written while the listener does not hold the port`() {
        assertNull(cookieOf("token", forPort = port + 1), "a port the page was not loaded from")
        assertNull(cookieOf("token", forPort = 0))
        EditorGateway.instance.release(port)
        assertNull(cookieOf("token"), "the listener was given up, and anything may hold the port now")
    }

    @Test
    fun `nothing is written without a token, or for one the server would not accept`() {
        // The server keeps a token file only when it matches [0-9A-Za-z_-]+ and otherwise makes its own,
        // so anything else is not its token, and in a cookie it would be a second attribute.
        for (token in listOf(null, "", " ", "a b", "a;b", "a=b", "a\r\nSet-Cookie: x=y", "tok,en", "to\"ken", "../x")) {
            assertNull(cookieOf(token), "written for ${token?.let { "'$it'" }}")
        }
    }

    private fun screen(service: NodeService): MainActivity {
        val screen = mockk<MainActivity>(relaxed = true)
        setField(screen, "tag", "MainActivity")
        setField(screen, "nodeService", service)
        return screen
    }

    private fun setField(target: Any, name: String, value: Any?) {
        generateSequence<Class<*>>(target.javaClass) { it.superclass }
            .mapNotNull { runCatching { it.getDeclaredField(name) }.getOrNull() }
            .first()
            .apply { isAccessible = true }
            .set(target, value)
    }

    private fun load(screen: MainActivity, onPort: Int = port) {
        every { screen["loadVSCode"](any<Int>(), any<String>(), any<String>()) } answers { callOriginal() }
        MainActivity::class.java.getDeclaredMethod(
            "loadVSCode", Int::class.javaPrimitiveType, String::class.java, String::class.java,
        ).apply { isAccessible = true }.invoke(screen, onPort, "/projects", null)
    }

    private fun tokenOf(cookie: String) = cookie.substringAfter("vscode-tkn=").substringBefore(';')

    @Test
    fun `a load writes the token the server holds, and a restart's new token replaces it`() {
        val service = mockk<NodeService>(relaxed = true)
        val screen = screen(service)
        every { service.getConnectionToken() } returns "first-token"
        load(screen)
        every { service.getConnectionToken() } returns "second-token"
        load(screen)

        val written = cookies.filter { it.first == ROOT && it.second.startsWith("vscode-tkn=") }
        assertEquals(listOf("first-token", "second-token"), written.map { tokenOf(it.second) })
    }

    @Test
    fun `a load writes no token for a port the app's listener does not hold`() {
        val service = mockk<NodeService>(relaxed = true)
        every { service.getConnectionToken() } returns "first-token"

        load(screen(service), onPort = port + 7)

        assertTrue(cookies.none { it.second.startsWith("vscode-tkn=") }, "written for a port nothing holds: $cookies")
    }

    @Test
    fun `a load while the server is not ready writes no token`() {
        val service = mockk<NodeService>(relaxed = true)
        every { service.getConnectionToken() } returns null

        load(screen(service))

        assertTrue(cookies.none { it.second.startsWith("vscode-tkn=") }, "written with no token: $cookies")
    }

    @Test
    fun `the token is in no log line whatever the path through the load`() {
        val service = mockk<NodeService>(relaxed = true)
        val token = "do-not-log-0f8e4c2a"
        every { service.getConnectionToken() } returns token
        every { manager.setCookie(any(), any()) } answers {
            if (secondArg<String>().startsWith("vscode-tkn=")) throw IllegalStateException("refused ${secondArg<String>()}")
        }

        load(screen(service))

        assertTrue(logged.isNotEmpty(), "nothing was logged, so a refusal is not what was measured")
        assertTrue(logged.none { token in it }, "the connection token reached the log: $logged")
        assertTrue(logged.any { "session cookie" in it }, "a refused write must be said, by class only: $logged")
        // And on no screen: a refused write is a line in the log naming the exception's class, and nothing
        // is announced, so no dialog or toast can quote what the platform's message says it was given.
        verify(exactly = 0) { AppNotices.showNotice(any(), any<CharSequence>(), any(), any(), any(), any()) }
        verify(exactly = 0) { AppNotices.showNotice(any(), any<Int>(), any(), any(), any()) }
    }

    @Test
    fun `the return from the background rewrites the cookie before it reloads the page`() {
        val service = mockk<NodeService>(relaxed = true)
        every { service.getConnectionToken() } returns "resume-token"
        every { service.isServerReady() } returns true
        val screen = screen(service)
        setField(screen, "serverPort", port)
        setField(screen, "backgroundedAt", 1_000L)
        mockkStatic(SystemClock::class)
        // A week away, the case the cookie's lifetime does not cover.
        every { SystemClock.elapsedRealtime() } returns 1_000L + 7L * 24 * 3600 * 1000
        val page = mockk<android.webkit.WebView>(relaxed = true)
        every { page.reload() } answers { order += "reload" }
        screen.webView = page
        every { screen["handleResumeFromBackground"]() } answers { callOriginal() }

        MainActivity::class.java.getDeclaredMethod("handleResumeFromBackground")
            .apply { isAccessible = true }.invoke(screen)

        assertEquals(listOf("cookie", "reload"), order, "the page was reloaded with the lapsed cookie")
        assertEquals("resume-token", tokenOf(cookies.single { it.first == ROOT && it.second.startsWith("vscode-tkn=") }.second))
    }

    private companion object {
        const val ROOT = "http://127.0.0.1/"
    }
}
