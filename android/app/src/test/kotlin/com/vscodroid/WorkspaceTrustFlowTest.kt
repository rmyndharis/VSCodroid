package com.vscodroid

import android.net.Uri
import android.os.SystemClock
import android.webkit.WebView
import androidx.lifecycle.LifecycleCoroutineScope
import androidx.lifecycle.lifecycleScope
import com.vscodroid.bridge.AuthTabWindow
import com.vscodroid.service.NodeService
import com.vscodroid.service.mockEditorGateway
import com.vscodroid.storage.SafStorageManager
import com.vscodroid.util.AppNotices
import com.vscodroid.util.Logger
import com.vscodroid.webview.DownloadCoordinator
import com.vscodroid.webview.InMemoryPreferences
import com.vscodroid.webview.WorkspaceTrust
import io.mockk.Runs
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
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * What the screen records of a folder, and what it does not, around the question about it.
 *
 * The screen is a relaxed mock running its own `navigateToFolder`, `rememberWorkspaceFolder` and
 * `loadTrustedWorkspace`, as `NavigationLifetimeTest` runs them; the record of trusted folders is the
 * real one over a temporary tree, and the preferences file is in memory so that what was written, and
 * what never was, can be read. The page and the dialog are the cases of `WorkspaceGateTest` and the
 * wiring cases of `WorkspaceTrustWiringTest`.
 *
 * The records a navigation seeds are four: the folder the screen thinks is open, the directory the
 * resource interceptor publishes for it, the claim on a device folder's copy that nothing ever takes
 * back, and the folder remembered for the next launch. A folder that is not trusted must reach none of
 * them, by any route, and so must the one that was refused.
 */
class WorkspaceTrustFlowTest {

    @TempDir
    lateinit var temp: File

    private lateinit var activity: MainActivity
    private lateinit var view: WebView
    private lateinit var storage: SafStorageManager
    private lateinit var prefs: InMemoryPreferences
    private lateinit var trust: WorkspaceTrust
    private lateinit var projects: File
    private lateinit var copies: File
    private lateinit var service: NodeService
    private lateinit var testScope: CoroutineScope
    private val loads = mutableListOf<String>()

    private fun field(name: String) = MainActivity::class.java.getDeclaredField(name).apply { isAccessible = true }
    private fun set(name: String, value: Any?) = field(name).set(activity, value)
    private fun openFolder() = field("openWorkspaceFolder").get(activity) as String?
    private fun openRoot() = field("openWorkspaceRoot").get(activity) as String?

    private fun callPrivate(name: String, vararg args: Any?): Any? {
        val method = MainActivity::class.java.declaredMethods.first { it.name == name && it.parameterCount == args.size }
        method.isAccessible = true
        return method.invoke(activity, *args)
    }

    @BeforeEach
    fun setUp() {
        loads.clear()
        AuthTabWindow.beginPage()
        mockEditorGateway().bind(13337)
        mockkObject(Logger)
        every { Logger.i(any(), any()) } just Runs
        every { Logger.d(any(), any()) } just Runs
        every { Logger.w(any(), any()) } just Runs
        every { Logger.w(any(), any(), any()) } just Runs
        every { Logger.e(any(), any()) } just Runs
        mockkStatic(SystemClock::class)
        every { SystemClock.elapsedRealtime() } returns 1_000L
        mockkStatic(Uri::class)
        every { Uri.encode(any()) } answers { firstArg<String>() }

        val base = temp.canonicalFile
        projects = File(base, "files/projects").also { check(it.mkdirs()) }
        copies = File(base, "files/saf-mirrors").also { check(it.mkdirs()) }
        prefs = InMemoryPreferences()
        trust = WorkspaceTrust(prefs, { projects.path }, { copies.path })

        activity = mockk(relaxed = true)
        view = mockk(relaxed = true)
        service = mockk(relaxed = true)
        storage = mockk(relaxed = true)
        every { storage.claimWorkspacePaths(any()) } returns true
        every { view.loadUrl(any()) } answers { loads += firstArg<String>() }
        every { service.getConnectionToken() } returns "LIVE"
        every { service.isServerReady() } returns true
        every { activity.workspaceTrust } returns trust
        every { activity.workspacePrefs } returns prefs
        every { activity.safManager } returns storage
        every { activity["initBridge"](any<Int>()) } returns Unit
        every { activity["markAppNavigation"]() } answers { callOriginal() }
        every { activity["rememberWorkspaceFolder"](any<String>(), any<Boolean>()) } answers { callOriginal() }
        every { activity["navigateToFolder"](any<Int>(), any<String>(), any<String>()) } answers { callOriginal() }
        every { activity["loadTrustedWorkspace"](any<String>()) } answers { callOriginal() }
        every { activity["openEmptyWorkspaceWindow"]() } answers { callOriginal() }
        every { activity["isWorkspacePrepared"](any<String>()) } answers { callOriginal() }
        every { activity["prepareWorkspaceOnIo"](or(isNull<String>(), any<String>())) } answers { callOriginal() }
        every { activity["validatedFolderFromUrl"](any<String>()) } answers { callOriginal() }
        every { activity["isPreparedWorkspaceFile"](any<String>()) } answers { callOriginal() }
        every { activity["preparedWorkspacesMap"]() } answers { callOriginal() }
        every { activity["clearPendingLiveReplacement"]() } answers { callOriginal() }
        set("tag", "MainActivity")
        set("webView", view)
        set("nodeService", service)
        set("safManager", storage)
        set("downloads", mockk<DownloadCoordinator>(relaxed = true))
        set("appNavigation", AppNavigationMark(10_000))
        set("serverPort", 13337)
        mockkStatic("androidx.lifecycle.LifecycleOwnerKt")
        testScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val lifecycleScope = mockk<LifecycleCoroutineScope>()
        every { lifecycleScope.coroutineContext } returns testScope.coroutineContext
        every { activity.lifecycleScope } returns lifecycleScope
    }

    @AfterEach
    fun tearDown() {
        testScope.cancel()
        AuthTabWindow.beginPage()
        unmockkAll()
    }

    private fun dir(parent: File, name: String) = File(parent, name).also { check(it.mkdirs()) }

    private fun drainLifecycle() = runBlocking {
        testScope.coroutineContext.job.children.toList().joinAll()
    }

    private fun navigate(path: String?) {
        MainActivity::class.java.getDeclaredMethod(
            "navigateToFolder", Int::class.javaPrimitiveType, String::class.java, String::class.java,
        ).apply { isAccessible = true }.invoke(activity, 13337, path, "LIVE")
        drainLifecycle()
    }

    private fun assertNothingRecordedOf(folder: File) {
        assertNull(openFolder(), "the screen thinks the folder is open")
        assertNull(openRoot(), "the interceptor publishes the folder")
        verify(exactly = 0) { storage.claimWorkspacePaths(any()) }
        assertFalse(
            prefs.getString("last_workspace_folder", null)?.contains(folder.name) == true,
            "the folder is the one the next launch reopens",
        )
    }

    @Test
    fun `a folder that is not trusted is loaded, for the gate to hold, and recorded nowhere`() {
        val site = dir(projects, "site")

        navigate(site.path)

        assertEquals(1, loads.size, "loading it is what raises the question")
        assertTrue(loads.single().contains("folder=${site.path}"))
        assertNothingRecordedOf(site)
        assertEquals(emptyList<String>(), prefs.writes)
    }

    @Test
    fun `a trusted folder is seeded and claimed as it always was`() {
        val site = dir(projects, "site")
        trust.trust(site.path)

        navigate(site.path)

        assertEquals(site.path, openFolder())
        assertEquals(site.path, openRoot())
        verify(exactly = 1) { storage.claimWorkspacePaths(listOf(site.path)) }
        assertEquals(1, loads.size)
        assertFalse("last_workspace_folder" in prefs.writes, "persisted from the finished page, not from the start of the load")
    }

    @Test
    fun `a no leaves no record that names the folder, and a late callback for its page leaves none either`() {
        val site = dir(projects, "site")
        navigate(site.path)

        // What the gate does on a no: the empty window.
        navigate(null)
        assertEquals(2, loads.size)
        assertTrue(loads.last().contains("ew=true"), "the empty window, with the live token: ${loads.last()}")
        assertTrue(loads.last().contains("tkn=LIVE"))
        assertNothingRecordedOf(site)

        // The bare page's own finish, arriving after the answer: the single writer refuses it.
        val remembered = callPrivate("rememberWorkspaceFolder", site.path, true) as Boolean
        assertFalse(remembered)
        assertNothingRecordedOf(site)

        // The empty window finishing is the one thing that is recorded: no folder at all.
        assertTrue(callPrivate("rememberWorkspaceFolder", null, true) as Boolean)
        assertEquals("vscodroid:closed", prefs.getString("last_workspace_folder", null))
        assertNothingRecordedOf(site)
    }

    @Test
    fun `the single writer refuses a folder that is not trusted, and claims nothing for it`() {
        val copy = dir(copies, "0123456789ab")

        assertFalse(callPrivate("rememberWorkspaceFolder", copy.path, false) as Boolean)
        assertFalse(callPrivate("rememberWorkspaceFolder", File(copies, "by-name/0123456789ab/Work").path, true) as Boolean)

        verify(exactly = 0) { storage.claimWorkspacePaths(any()) }
        assertEquals(emptyList<String>(), prefs.writes)
        assertNull(openFolder())
    }

    @Test
    fun `a yes loads the held address with the live token and seeds the folder`() {
        val site = dir(projects, "site")
        trust.trust(site.path)
        val held = "http://127.0.0.1:13337/?folder=${site.path}&payload=%5B%5D&tkn=STALE"
        every { activity["folderFromUrl"](held) } returns site.path
        every { activity["validatedFolderFromUrl"](held) } returns site.path

        callPrivate("loadTrustedWorkspace", held)
        drainLifecycle()

        assertEquals(listOf("http://127.0.0.1:13337/?folder=${site.path}&payload=%5B%5D&tkn=LIVE"), loads)
        assertEquals(site.path, openFolder(), "seeded before the load, as the screen's own loads are")
        verify(exactly = 1) { storage.claimWorkspacePaths(listOf(site.path)) }
        assertFalse("last_workspace_folder" in prefs.writes)
    }

    @Test
    fun `a yes while the server is not serving remembers the folder and waits for the server`() {
        val site = dir(projects, "site")
        trust.trust(site.path)
        every { service.isServerReady() } returns false
        val held = "http://127.0.0.1:13337/?folder=${site.path}&tkn=STALE"
        every { activity["folderFromUrl"](held) } returns site.path
        every { activity["validatedFolderFromUrl"](held) } returns site.path

        callPrivate("loadTrustedWorkspace", held)
        drainLifecycle()

        assertEquals(emptyList<String>(), loads, "the token of a server that is gone was sent to the one that is coming up")
        assertEquals(site.path, prefs.getString("last_workspace_folder", null), "the folder the server loads once it is up")
        verify(exactly = 1) { activity.retryServerStart() }
    }

    @Test
    fun `a no opens the empty window with the live token`() {
        callPrivate("openEmptyWorkspaceWindow")

        assertEquals(1, loads.size)
        assertTrue(loads.single().contains("ew=true") && loads.single().contains("tkn=LIVE"), loads.single())
        verify(exactly = 0) { activity.retryServerStart() }
    }

    @Test
    fun `a no while the server is not serving records the closed window and waits for the server`() {
        every { service.isServerReady() } returns false

        callPrivate("openEmptyWorkspaceWindow")

        assertEquals(emptyList<String>(), loads)
        assertEquals("vscodroid:closed", prefs.getString("last_workspace_folder", null))
        verify(exactly = 1) { activity.retryServerStart() }
    }

    /** The page of [folder] is still up, and the server that comes back has the screen load the editor. */
    private fun serverComesBackUnder(folder: File) {
        every { view.url } returns "http://127.0.0.1:13337/?folder=${folder.path}"
        every { activity["folderFromUrl"](any<String>()) } returns folder.path
        every { activity["validateKnownWorkspace"](any<String>(), any<String>(), any<String>()) } returns folder.path
        every { activity["loadVSCode"](any<Int>(), any<String>(), any<String>()) } answers { callOriginal() }
        every { service.isServerReady() } returns true
        callPrivate("loadVSCode", 13337, null, null)
        drainLifecycle()
    }

    @Test
    fun `the folder a yes was given for while the server was down is opened over the page of another`() {
        val before = dir(projects, "before")
        val site = dir(projects, "site")
        for (folder in listOf(before, site)) trust.trust(folder.path)
        every { service.isServerReady() } returns false
        val held = "http://127.0.0.1:13337/?folder=${site.path}&tkn=STALE"
        every { activity["validatedFolderFromUrl"](held) } returns site.path
        every { activity["folderFromUrl"](held) } returns site.path
        callPrivate("loadTrustedWorkspace", held)
        drainLifecycle()

        serverComesBackUnder(before)

        assertEquals(listOf("http://127.0.0.1:13337/?folder=${site.path}&tkn=LIVE"), loads)
        assertEquals(site.path, openFolder())
    }

    @Test
    fun `the empty window a no asked for while the server was down is opened over the page of a folder`() {
        val before = dir(projects, "before")
        trust.trust(before.path)
        every { service.isServerReady() } returns false
        callPrivate("openEmptyWorkspaceWindow")

        serverComesBackUnder(before)

        assertEquals(1, loads.size)
        assertTrue(loads.single().contains("ew=true") && loads.single().contains("tkn=LIVE"), loads.single())
    }

    @Test
    fun `a folder chosen over the page of another is opened by whichever load comes next`() {
        val before = dir(projects, "before")
        val site = dir(projects, "site")
        for (folder in listOf(before, site)) trust.trust(folder.path)
        set("chosenWorkspace", site.path)

        serverComesBackUnder(before)

        assertEquals(listOf("http://127.0.0.1:13337/?folder=${site.path}&tkn=LIVE"), loads)
    }

    @Test
    fun `a chosen folder that cannot be opened, or that was let go for the page, is not opened later`() {
        val before = dir(projects, "before")
        val site = dir(projects, "site")
        for (folder in listOf(before, site)) trust.trust(folder.path)
        every { storage.claimWorkspacePaths(listOf(site.path)) } returns false
        mockkObject(AppNotices)
        every { AppNotices.showNotice(any(), any<Int>(), any()) } just Runs
        set("chosenWorkspace", site.path)
        navigate(site.path)
        assertEquals(emptyList<String>(), loads)
        assertNull(field("chosenWorkspace").get(activity), "it would be tried again in the place of the open folder")

        every { activity["onBeforeUnloadPrompt"]() } answers { callOriginal() }
        set("chosenWorkspace", site.path)
        callPrivate("onBeforeUnloadPrompt")
        assertEquals(site.path, field("chosenWorkspace").get(activity), "the question was about another page than the chosen one")
        set("pendingRecoveryExpectsWorkbench", true)
        callPrivate("onBeforeUnloadPrompt")

        serverComesBackUnder(before)

        assertEquals(listOf("http://127.0.0.1:13337/?folder=${before.path}&tkn=LIVE"), loads)
    }

    @Test
    fun `a server that comes back with nothing chosen opens the folder of the page`() {
        val before = dir(projects, "before")
        trust.trust(before.path)

        serverComesBackUnder(before)

        assertEquals(listOf("http://127.0.0.1:13337/?folder=${before.path}&tkn=LIVE"), loads)
    }

    @Test
    fun `an update asks about nothing the earlier release had in use`() {
        val app = dir(projects, "app")
        val copy = dir(copies, "0123456789ab")
        val remembered = dir(temp.canonicalFile, "sdcard/Download/site")
        prefs.edit().putString("last_workspace_folder", remembered.path).apply()
        assertTrue(trust.seedOnce())

        for (folder in listOf(projects, app, File(app, "packages/x"), copy, File(copies, "by-name/0123456789ab/Work"), remembered)) {
            assertTrue(trust.isTrusted(folder.path), "${folder.path} was in use before the update")
            navigate(folder.path)
        }
        verify(exactly = 6) { storage.claimWorkspacePaths(any()) }
    }
}
