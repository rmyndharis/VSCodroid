package com.vscodroid

import android.net.Uri
import android.webkit.ValueCallback
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.lifecycle.LifecycleCoroutineScope
import androidx.lifecycle.lifecycleScope
import com.vscodroid.service.NodeService
import com.vscodroid.util.Logger
import com.vscodroid.webview.VSCodroidWebViewClient
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.system.measureTimeMillis

class MainActivityLifecycleStrictModeTest {

    @TempDir
    lateinit var temp: File

    private lateinit var activity: MainActivity
    private lateinit var webView: WebView
    private lateinit var scope: CoroutineScope

    private fun setField(name: String, value: Any?) {
        MainActivity::class.java.getDeclaredField(name).apply { isAccessible = true }.set(activity, value)
    }

    @BeforeEach
    fun setUp() {
        mockkObject(Logger)
        every { Logger.i(any(), any()) } just Runs
        every { Logger.w(any(), any()) } just Runs
        every { Logger.e(any(), any()) } just Runs

        activity = mockk(relaxed = true)
        webView = mockk(relaxed = true)
        setField("tag", "MainActivity")
        setField("webView", webView)
        setField("appNavigation", AppNavigationMark(10_000))

        mockkStatic("androidx.lifecycle.LifecycleOwnerKt")
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val lifecycleScope = mockk<LifecycleCoroutineScope>()
        every { lifecycleScope.coroutineContext } returns scope.coroutineContext
        every { activity.lifecycleScope } returns lifecycleScope
    }

    @AfterEach
    fun tearDown() {
        scope.cancel()
        unmockkAll()
    }

    /** What the patched editor calls the question. A page without that name answers nothing, which a load goes on after. */
    private val question = Regex("""defineProperty\(mainWindow, '(\w+)'""")
        .find(File("../../patches/0065-back-up-edits-when-the-app-asks.patch").readText())!!.groupValues[1]

    private var questions = 0

    /** The page answers whether an edit has no backup yet with each of [answers] in turn, then with the last, once it is free. */
    private fun pageAnswers(vararg answers: String, busyMs: Long = 0) {
        val left = ArrayDeque(answers.asList())
        val freeAt = System.nanoTime() + busyMs * 1_000_000
        questions = 0
        every { webView.evaluateJavascript(any(), any()) } answers {
            assertTrue(firstArg<String>().endsWith("window.$question()"), firstArg<String>())
            questions++
            val callback = secondArg<ValueCallback<String>>()
            val busyForMs = (freeAt - System.nanoTime()) / 1_000_000
            if (busyForMs > 0) {
                scope.launch(Dispatchers.IO) { delay(busyForMs); callback.onReceiveValue(left.first()) }
            } else {
                callback.onReceiveValue(if (left.size > 1) left.removeFirst() else left.first())
            }
        }
    }

    @Test
    fun `an edit is waited for until it has its backup, and one that never gets it for only so long`() = runBlocking {
        pageAnswers("true", "true", "false")
        activity.awaitEditBackups()
        assertEquals(3, questions)

        pageAnswers("true")
        val tookMs = measureTimeMillis { activity.awaitEditBackups(maxMs = 700L) }
        assertTrue(tookMs in 700L..5_000L, "an edit with no backup held the page for $tookMs ms")
    }

    /** The workbench still refuses to leave a page that holds one, but nothing refuses a stop. */
    @Test
    fun `a page that gives no answer holds up only a stop`() = runBlocking {
        setField("workbenchLoaded", true)
        pageAnswers("null", "null", "false")
        activity.awaitEditBackups()
        assertEquals(1, questions, "a page with nothing to say was waited for")

        activity.awaitEditBackups(atStop = true)
        assertEquals(3, questions, "a page that has not said that it is clean was taken for clean")

        setField("workbenchLoaded", false)
        pageAnswers("null")
        activity.awaitEditBackups(atStop = true)
        assertEquals(1, questions, "a page that is no editor was waited for")
    }

    private fun stopServer(): Pair<Long, Boolean> {
        every { activity["finishAfterServerStopped"]() } answers { callOriginal() }
        val finished = CountDownLatch(1)
        every { activity.finishAndRemoveTask() } answers { finished.countDown() }
        val startedNs = System.nanoTime()
        MainActivity::class.java.getDeclaredMethod("finishAfterServerStopped").apply { isAccessible = true }.invoke(activity)
        val closed = finished.await(5, TimeUnit.SECONDS)
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNs) to closed
    }

    @Test
    fun `a stop closes the app at once when there is no editor, or no edit without its backup`() {
        for ((loaded, answer) in listOf(false to "null", true to "false")) {
            setField("workbenchLoaded", loaded)
            pageAnswers(answer)
            val (tookMs, closed) = stopServer()
            assertTrue(closed)
            assertTrue(tookMs < 500L, "a page with no edit to lose held the stop for $tookMs ms")
        }
    }

    @Test
    fun `a stop closes the app only once the last edit has its backup, also when the page is busy at first`() {
        setField("workbenchLoaded", true)
        pageAnswers("true", "true", "false")
        assertTrue(stopServer().second, "activity did not finish after the edit's backup")
        assertEquals(3, questions, "the app closed before the edit had its backup")

        pageAnswers("true", "false", busyMs = 1_200)
        val (tookMs, closed) = stopServer()
        assertTrue(closed)
        assertTrue(tookMs >= 1_200L, "the app closed after $tookMs ms, before the busy page had said what it still holds")
    }

    /** What the screen gives the service to wait for before it ends the server. */
    private fun awaitsBackups(): suspend () -> Unit {
        val service = mockk<NodeService>(relaxed = true)
        every { service.lastStartupNotice() } returns null
        every { service.isServerReady() } returns false
        var given: (suspend () -> Unit)? = null
        every { service.awaitEditBackups = any() } answers { given = firstArg() }
        setField("nodeService", service)
        every { activity["setupServiceCallbacks"]() } answers { callOriginal() }
        MainActivity::class.java.getDeclaredMethod("setupServiceCallbacks").apply { isAccessible = true }.invoke(activity)
        return given!!
    }

    @Test
    fun `a server that is to end waits for the last edit's backup, also of a page that cannot say yet`() = runBlocking {
        setField("workbenchLoaded", true)
        pageAnswers("null", "true", "false")
        awaitsBackups()()
        assertEquals(3, questions, "the server ends before the edit has its backup")
    }

    @Test
    fun `a screen destroyed during that wait holds the server up no longer`() = runBlocking {
        pageAnswers("true")
        val awaitBackups = awaitsBackups()
        val waiting = launch(Dispatchers.IO) { awaitBackups() }
        delay(200)
        assertTrue(waiting.isActive)
        scope.cancel()
        assertNotNull(withTimeoutOrNull(2_000L) { waiting.join() }, "the server waits for a page that has gone")
    }

    /** Read from the source, since the framework's own part of it does not run here. */
    @Test
    fun `a screen that is left has the page back up its edits, as closing the app from the recent apps asks nothing`() {
        val left = SourceScan.withoutComments(
            SourceScan.body(SourceScan.readAll(SourceScan.MAIN_ACTIVITY_FILES), "override fun onPause()"),
        )
        assertTrue("lifecycleScope.launch { awaitEditBackups() }" in left, left)
    }

    @Test
    fun `folderFromUrl parses candidates without disk validation while validatedFolderFromUrl checks filesystem`() {
        mockkStatic(Uri::class)
        every { Uri.parse(any()) } answers {
            val raw = firstArg<String>()
            val query = raw.substringAfter('?', "")
            mockk<Uri>(relaxed = true) {
                every { isHierarchical } returns !raw.startsWith("data:")
                every { encodedQuery } returns query.ifEmpty { null }
            }
        }
        every { activity["workspaceQueryFromUrl"](any<String>()) } answers { callOriginal() }
        every { activity["folderFromUrl"](any<String>()) } answers { callOriginal() }
        every { activity["validatedFolderFromUrl"](any<String>()) } answers { callOriginal() }

        val folderFromUrl = MainActivity::class.java.getDeclaredMethod("folderFromUrl", String::class.java)
            .apply { isAccessible = true }
        val validatedFolderFromUrl = MainActivity::class.java.getDeclaredMethod("validatedFolderFromUrl", String::class.java)
            .apply { isAccessible = true }

        val missingDir = File(temp, "missing-dir")
        val existingDir = File(temp, "existing-dir").apply { check(mkdirs()) }
        val fakeWorkspaceDir = File(temp, "not-a-file.code-workspace").apply { check(mkdirs()) }
        val realWorkspaceFile = File(temp, "real.code-workspace").apply { writeText("{}") }

        assertEquals(missingDir.path, folderFromUrl.invoke(activity, "http://127.0.0.1:13337/?folder=${missingDir.path}"))
        assertNull(validatedFolderFromUrl.invoke(activity, "http://127.0.0.1:13337/?folder=${missingDir.path}"))
        assertEquals(existingDir.path, validatedFolderFromUrl.invoke(activity, "http://127.0.0.1:13337/?folder=${existingDir.path}"))
        assertNull(validatedFolderFromUrl.invoke(activity, "http://127.0.0.1:13337/?workspace=${fakeWorkspaceDir.path}"))
        assertEquals(realWorkspaceFile.path, validatedFolderFromUrl.invoke(activity, "http://127.0.0.1:13337/?workspace=${realWorkspaceFile.path}"))
        assertNull(folderFromUrl.invoke(activity, "data:text/html,Starting"))
    }

    @Test
    fun `MainActivity folder paths hop to Dispatchers_IO before disk validation or trust checks and MainThreadWatch matches`() {
        val mainSource = SourceScan.withoutComments(SourceScan.read("src/main/kotlin/com/vscodroid/MainActivity.kt"))
        val folderFromUrlBody = SourceScan.body(mainSource, "private fun folderFromUrl(")
        assertFalse(folderFromUrlBody.contains("File("), "folderFromUrl must not touch File on the main thread")

        for (declaration in listOf(
            "private fun loadVSCode(",
            "internal fun navigateToFolder(",
            "private fun loadTrustedWorkspace(",
        )) {
            val body = SourceScan.body(mainSource, declaration)
            assertTrue(
                body.contains("withContext(Dispatchers.IO)") && body.contains("prepareWorkspaceOnIo("),
                "$declaration must validate/prepare workspace state on Dispatchers.IO",
            )
        }

        val followPage = SourceScan.body(mainSource, "private fun followPage(")
        assertTrue(
            followPage.contains("withContext(Dispatchers.IO)") &&
                followPage.contains("validatedFolderFromUrl(url)") &&
                followPage.contains("prepareWorkspaceOnIo("),
            "followPage must validate and prepare folder targets on Dispatchers.IO",
        )

        val watchText = SourceScan.read("src/main/kotlin/com/vscodroid/util/MainThreadWatch.kt")
        assertFalse(
            watchText.contains("The thirteenth is `MainActivity.folderFromUrl`"),
            "MainThreadWatch inventory still documents MainActivity.folderFromUrl as a main-thread violation",
        )
        assertTrue(watchText.contains("prepareWorkspaceOnIo"))
        assertTrue(mainSource.contains("internal fun prepareWorkspaceOnIo("))
    }

    @Test
    fun `onBeforeUnloadPrompt restores state while preserving commit for replacement navigation and clearing on non-replacement`() {
        mockkObject(VSCodroidWebViewClient.Companion)
        every {
            VSCodroidWebViewClient.setupServiceWorkerInterception(any(), any(), any(), any(), any(), any(), any())
        } just Runs
        every { Logger.d(any(), any()) } just Runs
        mockkStatic(Uri::class)
        every { Uri.parse(any()) } answers {
            val raw = firstArg<String>()
            mockk<Uri>(relaxed = true) {
                every { scheme } returns raw.substringBefore(':', "")
                every { host } returns if (raw.startsWith("http://127.0.0.1")) "127.0.0.1" else ""
                every { port } returns if (raw.contains(":13337")) 13337 else -1
                every { isHierarchical } returns !raw.startsWith("data:")
            }
        }
        lateinit var client: WebViewClient
        every { webView.webViewClient = any() } answers { client = firstArg() }
        every { activity["initBridge"](any<Int>()) } answers { callOriginal() }
        every { activity["onBeforeUnloadPrompt"]() } answers { callOriginal() }
        every { activity["clearPendingLiveReplacement"]() } answers { callOriginal() }
        MainActivity::class.java.getDeclaredMethod("initBridge", Int::class.javaPrimitiveType)
            .apply { isAccessible = true }
            .invoke(activity, 13337)
        val onPrompt = MainActivity::class.java.getDeclaredMethod("onBeforeUnloadPrompt")
            .apply { isAccessible = true }
        val restoreField = MainActivity::class.java.getDeclaredField("pendingLiveReplacementRestore").apply { isAccessible = true }
        val commitField = MainActivity::class.java.getDeclaredField("pendingLiveReplacementCommit").apply { isAccessible = true }

        var restored = 0
        var committed = 0
        setField("workbenchLoaded", false)
        setField("pendingLiveReplacementRestore", { setField("workbenchLoaded", true); restored++ })
        setField("pendingLiveReplacementCommit", { committed++ })

        onPrompt.invoke(activity)
        assertEquals(1, restored)
        assertEquals(0, committed)
        assertTrue(
            MainActivity::class.java.getDeclaredField("workbenchLoaded").apply { isAccessible = true }.getBoolean(activity),
            "onBeforeUnloadPrompt must restore workbenchLoaded",
        )
        assertNull(restoreField.get(activity), "onBeforeUnloadPrompt must clear pendingLiveReplacementRestore")
        assertTrue(commitField.get(activity) != null, "onBeforeUnloadPrompt must preserve pendingLiveReplacementCommit for Leave")

        client.onPageStarted(webView, "data:text/html,Loading", null)
        assertEquals(1, committed, "replacement navigation (Leave) must invoke pendingLiveReplacementCommit")
        assertNull(commitField.get(activity))

        // If the user chose Stay on a retryServerStart prompt and an unrelated about:blank load starts later,
        // the mismatched prefix must not invoke the stale retryServerStart commit.
        setField("pendingLiveReplacementRestore", { restored++ })
        setField("pendingLiveReplacementCommit", { committed++ })
        setField("pendingLiveReplacementUrlPrefix", "data:text/html")
        onPrompt.invoke(activity)
        client.onPageStarted(webView, "about:blank", null)
        assertEquals(1, committed, "mismatched about:blank load must not invoke a data:text/html replacement commit")
        assertNull(commitField.get(activity))
        assertNull(restoreField.get(activity))

        // If the user chose Stay and later navigated elsewhere, the stale commit must clear without running.
        setField("pendingLiveReplacementRestore", { restored++ })
        setField("pendingLiveReplacementCommit", { committed++ })
        setField("pendingLiveReplacementUrlPrefix", "about:blank")
        onPrompt.invoke(activity)
        client.onPageStarted(webView, "http://127.0.0.1:13337/?folder=/tmp/other", null)
        assertEquals(1, committed, "non-replacement navigation must not invoke stale pendingLiveReplacementCommit")
        assertNull(commitField.get(activity))
        assertNull(restoreField.get(activity))
    }

    @Test
    fun `attemptRecoveryLoad timeout bumps recoveryPageEpoch so stale async loads cannot commit late`() = runBlocking {
        mockkStatic(android.os.SystemClock::class)
        every { android.os.SystemClock.elapsedRealtime() } returns 1_000L
        every { activity["attemptRecoveryLoad"](any<Boolean>(), any<() -> Unit>()) } answers { callOriginal() }
        every { activity["recoveryReloadMark"]() } answers { callOriginal() }
        every { activity["clearPendingLiveReplacement"]() } answers { callOriginal() }

        val epochField = MainActivity::class.java.getDeclaredField("recoveryPageEpoch").apply { isAccessible = true }
        val beforeEpoch = epochField.getLong(activity)
        val attemptMethod = MainActivity::class.java.getDeclaredMethod(
            "attemptRecoveryLoad",
            Boolean::class.javaPrimitiveType,
            Function0::class.java,
            kotlin.coroutines.Continuation::class.java,
        ).apply { isAccessible = true }

        val outcome = kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<Any?> { cont ->
            attemptMethod.invoke(activity, true, {}, cont)
        }
        val afterEpoch = epochField.getLong(activity)

        assertEquals("DEFERRED", outcome?.toString())
        assertTrue(
            afterEpoch > beforeEpoch,
            "timed-out attemptRecoveryLoad must bump recoveryPageEpoch (before=$beforeEpoch, after=$afterEpoch)",
        )
    }

    @Test
    fun `navigateToFolder prepares at most once per navigation even if cache stays unprepared`() = runBlocking {
        mockkStatic(Uri::class)
        every { Uri.encode(any()) } answers { firstArg<String>() }
        every { activity["navigateToFolder"](any<Int>(), any<String>(), any<String>()) } answers { callOriginal() }
        every { activity["isWorkspacePrepared"](any<String>()) } returns false
        var prepareCalls = 0
        every { activity.prepareWorkspaceOnIo(any()) } answers { prepareCalls++ }
        every { activity["isPreparedWorkspaceFile"](any<String>()) } answers { callOriginal() }
        every { activity["rememberWorkspaceFolder"](any<String>(), any<Boolean>()) } returns true

        val dir = File(temp, "one-shot").apply { check(mkdirs()) }
        MainActivity::class.java.getDeclaredMethod(
            "navigateToFolder", Int::class.javaPrimitiveType, String::class.java, String::class.java,
        ).apply { isAccessible = true }.invoke(activity, 13337, dir.path, "LIVE")
        scope.coroutineContext.job.children.toList().joinAll()

        assertEquals(1, prepareCalls, "navigateToFolder must never enter an unbounded prepare loop")
        verify(exactly = 1) { webView.loadUrl(any()) }
    }

    @Test
    fun `workbench URL helpers tolerate WHATWG query chars and reject userinfo`() {
        assertTrue(isWorkbenchUrl("http://127.0.0.1:13337/?folder=/tmp/a[1]%20b#frag[0]", 13337))
        assertEquals(13337, workbenchUrlPort("http://127.0.0.1:13337/?folder=/tmp/a[1]#frag"))
        assertFalse(isWorkbenchUrl("http://user@127.0.0.1:13337/", 13337))
        assertEquals(0, workbenchUrlPort("http://user@127.0.0.1:13337/"))
    }

    @Test
    fun `WorkspaceQuestion dialogSignature differentiates name and untrusted entries`() {
        val q1 = com.vscodroid.webview.WorkspaceQuestion(
            key = "/projects/a",
            path = "/projects/a",
            name = "alpha",
            url = "http://127.0.0.1:13337/",
            untrusted = listOf("/projects/a/sub1"),
        )
        val q2 = com.vscodroid.webview.WorkspaceQuestion(
            key = "/projects/a",
            path = "/projects/a",
            name = "beta",
            url = "http://127.0.0.1:13337/",
            untrusted = listOf("/projects/a/sub1"),
        )
        val q3 = com.vscodroid.webview.WorkspaceQuestion(
            key = "/projects/a",
            path = "/projects/a",
            name = "alpha",
            url = "http://127.0.0.1:13337/",
            untrusted = listOf("/projects/a/sub2"),
        )
        assertTrue(q1.dialogSignature() != q2.dialogSignature())
        assertTrue(q1.dialogSignature() != q3.dialogSignature())
    }
}
