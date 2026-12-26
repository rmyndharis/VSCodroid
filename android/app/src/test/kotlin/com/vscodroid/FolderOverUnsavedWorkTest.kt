package com.vscodroid

import android.net.Uri
import android.os.SystemClock
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.webkit.JsResult
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.LifecycleCoroutineScope
import androidx.lifecycle.lifecycleScope
import com.vscodroid.bridge.AuthTabWindow
import com.vscodroid.service.NodeService
import com.vscodroid.service.mockEditorGateway
import com.vscodroid.storage.SafFolderInfo
import com.vscodroid.storage.SafStorageManager
import com.vscodroid.util.AppNotices
import com.vscodroid.util.Logger
import com.vscodroid.webview.DownloadCoordinator
import com.vscodroid.webview.InMemoryPreferences
import com.vscodroid.webview.VSCodroidWebViewClient
import com.vscodroid.webview.WorkspaceTrust
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.sync.Mutex
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A device folder is chosen while the editor on screen still holds an edit it has no backup of.
 *
 * The workbench refuses to leave such a page, and that refusal is the only thing between the edit and its
 * loss: an app that answers "leave" for the person drops the edit and says nothing. The screen here is a
 * mock that runs its own open, load and recovery code with its own two WebView clients; the page is a stand-in
 * that refuses to leave as often as the case says and then goes, or asks the person.
 */
class FolderOverUnsavedWorkTest {

    @TempDir
    lateinit var temp: File

    private lateinit var activity: MainActivity
    private lateinit var view: WebView
    private lateinit var storage: SafStorageManager
    private lateinit var scope: CoroutineScope
    private lateinit var page: WebViewClient
    private lateinit var questions: WebChromeClient
    private lateinit var shown: File
    private lateinit var chosen: File
    private val shownUri = treeUri("shown")
    private val chosenUri = treeUri("chosen")
    private val prefs = InMemoryPreferences()

    /** What happened, in order: copy, watch, wait for the page, dialog down, load, and how a refusal was answered. */
    private val events = CopyOnWriteArrayList<String>()

    /** The address the page is on, how often it refuses to leave, and how long after the first question its last edit has a backup. */
    @Volatile private var address = ""
    @Volatile private var refusals = 0
    @Volatile private var backupMs = 0L
    @Volatile private var askedAt = 0L

    /** What the person does when asked, or null while the question is up; script the page still owes an answer. */
    private val owed = CopyOnWriteArrayList<ValueCallback<String>>()
    @Volatile private var asked = false

    private fun treeUri(name: String): Uri = mockk(relaxed = true) {
        every { lastPathSegment } returns "primary:$name"
    }

    private fun field(name: String) = MainActivity::class.java.getDeclaredField(name).apply { isAccessible = true }
    private fun set(name: String, value: Any?) = field(name).set(activity, value)

    @BeforeEach
    fun setUp() {
        AuthTabWindow.beginPage()
        mockEditorGateway().bind(13337)
        mockkObject(Logger)
        every { Logger.i(any(), any()) } just Runs
        every { Logger.d(any(), any()) } just Runs
        every { Logger.w(any(), any()) } just Runs
        every { Logger.w(any(), any(), any()) } just Runs
        every { Logger.e(any(), any()) } just Runs
        every { Logger.e(any(), any(), any()) } just Runs
        mockkStatic(SystemClock::class)
        every { SystemClock.elapsedRealtime() } returns 1_000L
        mockkStatic(Uri::class)
        every { Uri.encode(any()) } answers { firstArg<String>() }
        every { Uri.parse(any()) } answers {
            val raw = firstArg<String>()
            mockk<Uri>(relaxed = true) {
                every { scheme } returns "http"
                every { host } returns "127.0.0.1"
                every { port } returns 13337
                every { isHierarchical } returns true
                every { encodedQuery } returns raw.substringAfter('?', "").ifEmpty { null }
            }
        }
        mockkObject(AppNotices)
        every { AppNotices.showNotice(any(), any<Int>(), any()) } just Runs
        mockkObject(VSCodroidWebViewClient.Companion)
        every {
            VSCodroidWebViewClient.setupServiceWorkerInterception(any(), any(), any(), any(), any(), any(), any())
        } just Runs

        val dialog = mockk<AlertDialog>(relaxed = true)
        every { dialog.dismiss() } answers { events += "dialog down" }
        mockkConstructor(ContextThemeWrapper::class)
        every { anyConstructed<ContextThemeWrapper>().getSystemService(any()) } returns mockk<LayoutInflater>()
        mockkConstructor(AlertDialog.Builder::class)
        every { anyConstructed<AlertDialog.Builder>().setTitle(any<CharSequence>()) } answers { self as AlertDialog.Builder }
        every { anyConstructed<AlertDialog.Builder>().setMessage(any<CharSequence>()) } answers { self as AlertDialog.Builder }
        every { anyConstructed<AlertDialog.Builder>().setCancelable(any()) } answers { self as AlertDialog.Builder }
        every { anyConstructed<AlertDialog.Builder>().create() } returns dialog

        val files = File(temp.canonicalFile, "files")
        val mirrors = File(files, "saf-mirrors")
        shown = File(mirrors, "aaaaaaaaaaaa").also { check(it.mkdirs()) }
        chosen = File(mirrors, "bbbbbbbbbbbb").also { check(it.mkdirs()) }
        val trust = WorkspaceTrust(prefs, { File(files, "projects").path }, { mirrors.path })
        listOf(shown, chosen).forEach { trust.trust(it.path) }

        storage = mockk(relaxed = true)
        every { storage.claimMirrorOpen(any()) } returns true
        every { storage.claimWorkspacePaths(any()) } returns true
        every { storage.getMirrorDir(shownUri) } returns shown
        every { storage.getMirrorDir(chosenUri) } returns chosen
        every { storage.queryDisplayName(any()) } returns null
        every { storage.existingNamedPath(any()) } returns null
        every { storage.wasShownByName(any()) } returns false
        every { storage.folderForOpenedPath(shown.path) } returns SafFolderInfo(shownUri, "shown", 0L, shown.path)
        every { storage.folderForOpenedPath(chosen.path) } returns SafFolderInfo(chosenUri, "chosen", 0L, chosen.path)
        coEvery { storage.syncToLocal(any(), any()) } coAnswers { storage.getMirrorDir(firstArg()) }
        every { storage.startFileWatcher(any(), any()) } answers { events += "watch ${firstArg<File>().name}" }

        view = mockk(relaxed = true)
        every { view.url } answers { address }
        every { view.webViewClient = any() } answers { page = firstArg() }
        every { view.webChromeClient = any() } answers { questions = firstArg() }
        every { view.loadUrl(any()) } answers { leaveFor(firstArg()) }
        every { view.evaluateJavascript(any(), any()) } answers {
            val answer = secondArg<ValueCallback<String>?>()
            when {
                answer == null -> Unit
                // The page's script stands still while its leave question is up.
                asked -> owed += answer
                "BackUpEdits" in firstArg<String>() -> {
                    events += "asked the page"
                    if (askedAt == 0L) askedAt = System.nanoTime()
                    answer.onReceiveValue((System.nanoTime() - askedAt < backupMs * 1_000_000).toString())
                }
                else -> answer.onReceiveValue("null")
            }
        }

        val service = mockk<NodeService>(relaxed = true)
        every { service.isServerReady() } returns true
        every { service.getConnectionToken() } returns "LIVE"

        activity = mockk(relaxed = true)
        every { activity.filesDir } returns files
        every { activity.applicationContext } returns activity
        every { activity.workspaceTrust } returns trust
        every { activity.workspacePrefs } returns prefs
        every { activity.safManager } returns storage
        for (name in listOf(
            "clearPendingLiveReplacement", "consumeRecoveryUnmarkedLoad", "markAppNavigation", "navigationIsOurs",
            "onBeforeUnloadPrompt", "preparedWorkspacesMap", "recoveryReloadMark", "reloadWaits",
        )) every { activity[name]() } answers { callOriginal() }
        for (name in listOf(
            "folderFromUrl", "followPage", "isPreparedWorkspaceFile", "isWorkspacePrepared", "prepareWorkspaceOnIo",
            "validatedFolderFromUrl", "workspaceQueryFromUrl",
        )) every { activity[name](any<String>()) } answers { callOriginal() }
        for (name in listOf("initBridge", "isLiveWorkbench")) {
            every { activity[name](any<Int>()) } answers { callOriginal() }
        }
        for (name in listOf("canContinueLiveRecovery", "recoverLiveWorkbench")) {
            every { activity[name](any<Int>(), any<Int>()) } answers { callOriginal() }
        }
        for (name in listOf("loadVSCode", "navigateToFolder")) {
            every { activity[name](any<Int>(), any<String>(), any<String>()) } answers { callOriginal() }
        }
        every { activity["attemptRecoveryLoad"](any<Boolean>(), any<() -> Unit>()) } answers { callOriginal() }
        every { activity["canCommitLoadedPage"](any<WebView>(), any<String>(), any<Long>()) } answers { callOriginal() }
        every { activity["cancelLiveRecovery"](any<Boolean>()) } answers { callOriginal() }
        every { activity["followPageThatStays"](any<String>()) } answers { callOriginal() }
        every { activity["rememberWorkspaceFolder"](any<String>(), any<Boolean>()) } answers { callOriginal() }
        set("tag", "MainActivity")
        set("webView", view)
        set("nodeService", service)
        set("safManager", storage)
        set("downloads", mockk<DownloadCoordinator>(relaxed = true))
        set("appNavigation", AppNavigationMark(10_000))
        set("projectsReload", AppNavigationMark(10_000))
        set("deviceFolderOpens", Mutex())
        set("serverPort", 13337)
        mockkStatic("androidx.lifecycle.LifecycleOwnerKt")
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val lifecycleScope = mockk<LifecycleCoroutineScope>()
        every { lifecycleScope.coroutineContext } returns scope.coroutineContext
        every { activity.lifecycleScope } returns lifecycleScope

        // The editor is up on the folder of before, which is watched.
        MainActivity::class.java.getDeclaredMethod("initBridge", Int::class.javaPrimitiveType)
            .apply { isAccessible = true }.invoke(activity, 13337)
        address = "http://127.0.0.1:13337/?folder=${shown.path}"
        set("workbenchLoaded", true)
        set("openWorkspaceFolder", shown.path)
        activity.watchedSafFolder = shown to shownUri
        prefs.edit().putString("last_workspace_folder", shown.path).apply()
    }

    @AfterEach
    fun tearDown() {
        scope.cancel()
        AuthTabWindow.beginPage()
        unmockkAll()
    }

    /** The page is told to leave for [url]: it refuses while it holds work, as the workbench does, or goes. */
    private fun leaveFor(url: String) {
        events += "load ${url.substringAfter("folder=").substringBefore('&').substringAfterLast('/')}"
        if (refusals <= 0) return arriveAt(url)
        refusals--
        val result = mockk<JsResult>(relaxed = true)
        every { result.cancel() } answers { events += "stays" }
        every { result.confirm() } answers { events += "left without asking" }
        asked = true
        if (questions.onJsBeforeUnload(view, address, "", result)) asked = false else events += "the person is asked"
    }

    private fun arriveAt(url: String) {
        address = url.substringBefore("&tkn")
        page.onPageStarted(view, address, null)
        events += "arrived"
    }

    /** The person answers the question, and the page's script runs again. */
    private fun personAnswers(leaveFor: String?) {
        asked = false
        if (leaveFor != null) arriveAt(leaveFor)
        owed.toList().also { owed.clear() }.forEach { it.onReceiveValue("null") }
    }

    private fun awaitEvent(event: String, seconds: Int = 10) {
        val end = System.nanoTime() + seconds * 1_000_000_000L
        while (event !in events) {
            check(System.nanoTime() < end) { "waited $seconds s for `$event`; so far: $events" }
            Thread.sleep(10)
        }
    }

    @Test
    fun `the folder opens once the edit has its backup, and the app never leaves for the person`() {
        refusals = 1

        activity.openSafFolder(chosenUri, navigate = true)
        awaitEvent("arrived")

        assertEquals(
            listOf("load bbbbbbbbbbbb", "stays", "load bbbbbbbbbbbb", "arrived"),
            events.dropWhile { !it.startsWith("load") },
        )
    }

    @Test
    fun `the edit gets its time while nobody can type on, ahead of the first try`() {
        backupMs = 400L
        val startedAt = System.nanoTime()

        activity.openSafFolder(chosenUri, navigate = true)
        awaitEvent("dialog down")
        val tookMs = (System.nanoTime() - startedAt) / 1_000_000
        awaitEvent("arrived")

        assertTrue(tookMs >= 400, "the copy's dialog went after $tookMs ms, with the edit's backup still to come")
        assertTrue(events.indexOf("asked the page") in 0 until events.indexOf("dialog down"), "$events")
        assertTrue(events.indexOf("dialog down") < events.indexOf("load bbbbbbbbbbbb"), "$events")
    }

    @Test
    fun `whoever stays on the page keeps its folder and the way its saves reach the device`() {
        refusals = Int.MAX_VALUE

        activity.openSafFolder(chosenUri, navigate = true)
        awaitEvent("the person is asked")
        assertEquals(2, events.count { it == "stays" }, "$events")
        assertTrue("left without asking" !in events, "$events")
        assertEquals(1, events.count { it.startsWith("watch") }, "the page's folder is not decided before the answer: $events")

        personAnswers(leaveFor = null)
        awaitEvent("watch aaaaaaaaaaaa")

        assertEquals(shown.path, activity.openWorkspaceFolder)
        assertEquals(shown.path, prefs.getString("last_workspace_folder", null))
        assertNull(field("chosenWorkspace").get(activity), "the folder that was let go would open at the next server start")
    }

    @Test
    fun `whoever leaves when asked is on the chosen folder, which stays the watched one`() {
        refusals = Int.MAX_VALUE

        activity.openSafFolder(chosenUri, navigate = true)
        awaitEvent("the person is asked")
        personAnswers(leaveFor = "http://127.0.0.1:13337/?folder=${chosen.path}")
        Thread.sleep(300)

        assertEquals(listOf("watch bbbbbbbbbbbb"), events.filter { it.startsWith("watch") })
        assertEquals(chosen.path, activity.openWorkspaceFolder)
    }
}
