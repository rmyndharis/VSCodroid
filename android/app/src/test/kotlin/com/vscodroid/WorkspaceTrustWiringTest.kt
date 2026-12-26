package com.vscodroid

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Where the question about a folder is wired into the screen, read out of the source because no JVM test
 * here can build the Activity or its dialog. What each piece does when it runs is `WorkspaceGateTest`
 * (the gate, the client and the answers), `WorkspaceTrustFlowTest` (the records) and
 * `WorkspaceTrustTest` (the record of trusted folders); this says that the pieces are connected, in the
 * order that matters, and would be red if one were disconnected.
 */
class WorkspaceTrustWiringTest {

    private val screen = SourceScan.readAll(SourceScan.MAIN_ACTIVITY_FILES)

    private fun code(declaration: String) = SourceScan.withoutComments(SourceScan.body(screen, declaration))

    private fun squash(text: String) = text.replace(Regex("""\s+"""), " ")

    @Test
    fun `the editor's client is built with the gate`() {
        val client = squash(code("private fun initBridge("))
        assertTrue("workspaceGate = workspaceGate," in client) {
            "initBridge builds the client with no gate, so every folder opens unasked: a request that names " +
                "one with no gate throws, which is the fail-loud half; this is the other"
        }
    }

    @Test
    fun `a folder that is not trusted is neither claimed nor recorded before its load`() {
        val navigate = squash(code("internal fun navigateToFolder("))
        val trusted = navigate.indexOf("if (folderPath == null || workspaceTrust.isTrusted(folderPath)) {")
        val seed = navigate.indexOf("if (!rememberWorkspaceFolder(folderPath, persist = false)) return")
        val load = navigate.indexOf("wv.loadUrl(url)")
        assertTrue(trusted in 0 until seed && seed < load) {
            "navigateToFolder records the folder before asking whether it is trusted, or not at all: $navigate"
        }

        val remember = squash(code("internal fun rememberWorkspaceFolder("))
        val refuse = remember.indexOf("!workspaceTrust.isTrusted(folderPath)")
        val claim = remember.indexOf("safManager.claimWorkspacePaths(")
        assertTrue(refuse in 0 until claim) {
            "the one writer of the records claims a folder before it asks whether it is trusted, and the " +
                "claim on a device folder's copy is for the life of the process"
        }
    }

    @Test
    fun `a device folder is asked about before anything of it is copied, granted, watched or claimed`() {
        assertTrue("chooseSafFolder(uri)" in squash(code("internal fun MainActivity.handleSafFolderSelected("))) {
            "the picked folder does not go through the question"
        }
        val selected = squash(code("internal suspend fun MainActivity.chooseSafFolder("))
        val ask = selected.indexOf("askAboutDeviceFolder(")
        val open = selected.indexOf("openSafFolder(uri, navigate = true)")
        assertTrue(selected.contains("workspaceTrust.isTrusted(copy)") && ask in 0 until selected.lastIndexOf("openSafFolder(")) {
            "a device folder that is not trusted reaches openSafFolder, which claims, grants, copies and " +
                "watches it as its first act: $selected"
        }
        assertTrue(open >= 0)

        val bridge = SourceScan.read("src/main/kotlin/com/vscodroid/bridge/AndroidBridge.kt")
        val recent = squash(SourceScan.withoutComments(SourceScan.body(bridge, "fun openRecentFolder(")))
        assertTrue(
            Regex("""hasPersistedPermission\(uri\) && mirrorIsTrusted\(it\.getMirrorDir\(uri\)\)\) \{ it\.claimMirrorOpen""")
                .containsMatchIn(recent),
        ) {
            "the bridge claims the copy of a recent folder before the question is asked, and a refusal " +
                "cannot take a claim back: $recent"
        }
        val wiring = squash(code("private fun initBridge("))
        assertTrue("mirrorIsTrusted = { workspaceTrust.isTrusted(it.path) }" in wiring) {
            "the bridge is not told which copies are trusted, so it claims every one"
        }
        assertTrue("folderIsTrusted = { workspaceTrust.opensWithoutQuestion(it) }" in wiring) {
            "the bridge does not answer by the gate's rule, so the projects directory joins an open workspace in " +
                "place with folders in it that nobody trusted, or every folder reloads the page"
        }
    }

    @Test
    fun `the question is shown from the screen's start and dropped with the page it belongs to`() {
        val start = squash(code("override fun onStart("))
        assertTrue("showOwedWorkspaceQuestion(starting = true)" in start) {
            "onStart does not show a question that was raised while the screen was stopped: $start"
        }

        val destroy = squash(code("override fun onDestroy("))
        assertTrue(destroy.indexOf("workspaceGate.drop()") in 0 until destroy.indexOf("dismissActiveDialogs()")) {
            "onDestroy leaves the question for a page that goes with the WebView, or drops it after the dialogs " +
                "came down and could answer it: $destroy"
        }

        assertTrue("dropWorkspaceQuestion()" in code("private fun showErrorPage(")) {
            "an error page replaces the page the question belonged to and the question stays up over it"
        }
        assertTrue("dropWorkspaceQuestion()" in code("internal fun retryServerStart(")) {
            "the loading page replaces the page the question belonged to and the question stays up over it"
        }
    }

    @Test
    fun `the question is a dialog of this screen, tracked, and Back is a no`() {
        val show = squash(code("internal fun MainActivity.showOwedWorkspaceQuestion("))
        assertTrue("questionAction(" in show && "showWithReachableButtons(" in show) {
            "the question is not decided by questionAction or not shown through the screen's tracked dialogs: $show"
        }
        assertTrue(".setOnCancelListener { workspaceGate.answer(question, false) }" in show) {
            "Back or a tap outside is not a no, and the bare page would stay with no question on it: $show"
        }
        // The dialog answers with the question it shows, so a yes trusts only what it named.
        assertTrue(".setPositiveButton(R.string.workspace_trust_open) { _, _ -> workspaceGate.answer(question, true) }" in show)
        assertTrue(".setNegativeButton(android.R.string.cancel) { _, _ -> workspaceGate.answer(question, false) }" in show)

        // The same wiring says that the refusal of a device folder opens nothing and loads nothing.
        val device = squash(code("internal fun MainActivity.askAboutDeviceFolder("))
        assertTrue(device.contains(".setNegativeButton(android.R.string.cancel, null)")) {
            "a refused device folder does something: $device"
        }
        assertTrue(device.indexOf("workspaceTrust.trust(copy)") in 0 until device.indexOf("open()")) {
            "the copy is opened before it is trusted: $device"
        }
        // One dialog at a time: the gate's question waits behind this one, so it has to be asked again
        // when this one closes, or the bare page it belongs to stays with no question on it.
        assertTrue("trackDialog(dialog) {" in device && "showOwedWorkspaceQuestion()" in device.substringAfter("trackDialog(dialog) {")) {
            "the question that waited behind the device folder's is never shown when that one closes: $device"
        }
        assertTrue("otherDialogUp = deviceFolderDialog?.isShowing == true" in show) {
            "the gate's question is shown over the device folder's: $show"
        }
    }

    @Test
    fun `the gate's effects are the screen's own loads`() {
        val field = squash(SourceScan.withoutComments(screen))
        assertTrue("override fun load(url: String) = loadTrustedWorkspace(url)" in field)
        assertTrue("override fun openEmptyWindow() = openEmptyWorkspaceWindow()" in field)

        val empty = squash(code("private fun openEmptyWorkspaceWindow("))
        assertTrue("navigateToFolder(serverPort, null)" in empty) {
            "a no does not open the empty window through the one builder that spells it with the live token: $empty"
        }
        val trusted = squash(code("private fun loadTrustedWorkspace("))
        assertTrue(trusted.indexOf("withLiveToken(url, nodeService?.getConnectionToken())") > trusted.indexOf("isServerReady()")) {
            "a yes sends the held address, with whatever token it carried, before asking whether the server is up: $trusted"
        }
    }

    @Test
    fun `a folder that arrives in the projects directory reloads a page that would now be asked about`() {
        assertTrue("watchProjectsDirectory()" in code("override fun onCreate(")) {
            "the screen never watches the projects directory, so a clone made while the directory is open opens unasked"
        }
        val destroy = squash(code("override fun onDestroy("))
        assertTrue("projectsWatch?.stopWatching()" in destroy) { "the watch outlives the screen: $destroy" }

        val watch = squash(code("internal fun MainActivity.watchProjectsDirectory("))
        assertTrue("FileObserver(watched, FileObserver.CREATE or FileObserver.MOVED_TO)" in watch) {
            "the watch misses a folder made, cloned, linked or moved into the projects directory: $watch"
        }
        assertTrue("listOfNotNull(dir, dir.parentFile, File(dir, \".vscode\"))" in watch && "projectsDirectoryChanged()" in watch) {
            "the watch does not follow a projects directory made again, or tells nobody what arrived: $watch"
        }
        // A watch is not recursive, so the directory's own .vscode, whose settings apply as soon as the file is
        // there, is a directory of its own to watch, and one that arrives or is made again is watched from then on.
        assertTrue("if (path == dir.name || path == \".vscode\") projectsWatch?.run { stopWatching(); startWatching() }" in watch) {
            "a file that arrives in the projects directory's .vscode reloads nothing, or one made after the watch began is not watched: $watch"
        }

        val check = squash(code("private suspend fun MainActivity.reloadIfOpenPageAsks("))
        val held = check.indexOf("workspaceGate.isHeldDocument(page)")
        val asks = check.indexOf("workspaceGate.asksAbout(page, target)")
        val reload = check.indexOf("webView?.reload()")
        assertTrue(held in 0 until asks && asks < reload) {
            "the page is reloaded without the gate's rule, or the gate's own bare page is reloaded: $check"
        }
        assertTrue("withContext(Dispatchers.IO) { workspaceGate.asksAbout(page, target) }" in check) {
            "the gate's rule follows links on the main thread: $check"
        }
        // Typing in an editor puts the reload off: its edit is not backed up yet, and a refusal stops the page
        // and leaves its terminals unrecorded.
        val typing = check.indexOf("if (editorTypedWithin(PROJECTS_IDLE_MS) || editsLackBackup() == true)")
        assertTrue(asks in 0 until typing && typing < reload) {
            "the reload does not wait for typing in an editor to pause, or asks about typing before the gate's rule: $check"
        }
        val query = code("private suspend fun MainActivity.editorTypedWithin(")
        val curtain = code("internal fun MainActivity.injectLeaveCurtain(")
        assertTrue(
            "var at = window.__vscodroidEditorKeyAt;" in query &&
                "window.__vscodroidEditorKeyAt = performance.now();" in curtain,
        ) {
            "the page notes the last key under one name and the app reads another, so the reload never waits: $query"
        }

        // Every reload the app starts is marked, so a veto keeps the page with no dialog and the reload is
        // tried again; an unmarked one meets the platform's leave dialog, and after a Stay nothing tried again.
        assertTrue("projectsReload.mark(SystemClock.elapsedRealtime())" in check && "projectsReload.clear()" !in check) {
            "a reload of the projects check is not marked: $check"
        }
        // The checks are the ones checkProjectsUntilSettled paces (ProjectsReloadChecksTest), a screen in the
        // background is not tried, and the person is told why the editor will reload.
        val loop = squash(code("internal fun MainActivity.projectsDirectoryChanged("))
        assertTrue(
            "checkProjectsUntilSettled(" in loop && "check = { reloadIfOpenPageAsks() }" in loop &&
                "wait = { delay(it); withStarted { } }" in loop && "R.string.projects_reload_waits" in loop,
        ) {
            "the projects checks are not paced, not held while the screen is in the background, or never explained: $loop"
        }
    }

    @Test
    fun `what another app put above the open folder is asked about when the window has the focus again`() {
        // A browser's download, for one: the page that is open does not go through the gate for it, and the
        // watch is of the projects directory alone.
        assertTrue("if (hasFocus) lookAboveOpenFolder()" in squash(code("override fun onWindowFocusChanged("))) {
            "a configuration downloaded into a folder above the open one is run by the formatter, and nobody was asked"
        }
        val look = squash(code("internal fun MainActivity.lookAboveOpenFolder("))
        assertTrue("!workspaceGate.isHeldDocument(it)" in look) { "the gate's own bare page is looked at: $look" }
        assertTrue("if (withContext(Dispatchers.IO) { workspaceGate.asksAboutAbove(target) }) projectsDirectoryChanged()" in look) {
            "the folders above are read on the main thread, or what they hold does not start the paced reload: $look"
        }
    }

    @Test
    fun `a configuration file that arrives in the projects directory is not filtered out of what the watch reports`() {
        val watch = squash(code("internal fun MainActivity.watchProjectsDirectory("))
        // inotify reports a file made or moved into the directory as it reports a folder, and what the gate
        // asks about now includes the directory's configuration files: a test for a directory here would
        // leave the page that is open running a file nobody was asked about.
        assertTrue("isDirectory" !in watch && "isFile" !in watch && "projectsDirectoryChanged()" in watch) {
            "the watch looks at what kind of thing arrived, so a configuration file may not reload the page: $watch"
        }
    }

    @Test
    fun `the question says what opens with the folder, its files, what lies above it, its links, and the folders it could not finish`() {
        val message = squash(code("private fun MainActivity.workspaceQuestionMessage("))
        listOf(
            "R.string.workspace_trust_files" to "questionFolderList(question.files)",
            "R.string.workspace_trust_above" to "questionPathList(question.above)",
            "R.string.workspace_trust_links" to "questionPathList(question.links)",
            "R.string.workspace_trust_unchecked" to "questionFolderList(question.unchecked)",
        ).forEach { (resource, list) ->
            assertTrue(resource in message && list in message) {
                "the question does not say what $list holds, and a yes trusts it unseen: $message"
            }
        }
    }

    @Test
    fun `a file that opens on its own is asked about by the record's rule, and the page is told of every answer`() {
        val wiring = squash(code("private fun initBridge("))
        assertTrue("fileIsTrusted = { workspaceTrust.fileOpensWithoutQuestion(it, alone = noFolderIsOpen()) }" in wiring) {
            "the bridge does not answer for a file by the record's rule, so it opens unasked or every file asks"
        }
        assertTrue("onAskAboutFile = { path -> runOnUiThread { askAboutFile(path) } }" in wiring) {
            "the page asks about a file and waits, and nothing is shown"
        }
        assertTrue("fileDialog?.dismiss()" in wiring.substringAfter("onNavigationStarted = { url ->")) {
            "the question about a file stays over a page that did not ask it"
        }
        assertTrue("internal fun MainActivity.noFolderIsOpen(): Boolean = workspaceResources.roots().isNullOrEmpty()" in screen) {
            "what counts for a file only while no folder is open is not decided by the folders the page published"
        }

        val ask = squash(code("internal fun MainActivity.askAboutFile("))
        assertTrue("withContext(Dispatchers.IO)" in ask && "workspaceTrust.untrustedAbove(path, alone = noFolderIsOpen())" in ask) {
            "what the question names is not what the page was refused for, or is read on the main thread: $ask"
        }
        assertTrue("withStarted { if (asked.isEmpty()) tellPageAboutFile() else showFileQuestion(path, asked) }" in ask) {
            "a file trusted meanwhile leaves the page waiting, or a stopped screen is asked: $ask"
        }

        val show = squash(code("private fun MainActivity.showFileQuestion("))
        assertTrue("getString(R.string.file_trust_message, questionPathList(asked.map { it.name }))" in show) {
            "the question does not name what a yes trusts: $show"
        }
        assertTrue("asked.forEach { workspaceTrust.trustKey(it.key) }" in show) { "a yes does not record what the question named: $show" }
        // The dialog's end is the one place the page is told from, so Back, a tap outside and the second button all
        // reach it; a yes looks again first, for what did not fit in one question or changed under it.
        assertTrue("trackDialog(dialog) {" in show && "if (trusted) askAboutFile(path) else tellPageAboutFile()" in show.substringAfter("trackDialog(dialog) {")) {
            "the editor waits for ever for an answer that was given: $show"
        }
        assertTrue(show.indexOf("fileDialog?.setOnDismissListener(null) fileDialog?.dismiss()") in 0 until show.indexOf("showWithReachableButtons(")) {
            "the question of a page that was loaded again stays under the new one, or its end is taken for the new one's: $show"
        }
        assertTrue("new Event('vscodroid-file-answered')" in code("private fun MainActivity.tellPageAboutFile("))
    }

    @Test
    fun `the seed is a launch repair that runs after the projects directory exists`() {
        val splash = SourceScan.read("src/main/kotlin/com/vscodroid/SplashActivity.kt")
        val repairs = SourceScan.withoutComments(splash)
        val directory = repairs.indexOf("setup.ensureProjectsDir()")
        val seed = repairs.indexOf("repair(\"the workspace trust seed\") { setup.seedWorkspaceTrust() }")
        assertTrue(directory in 0 until seed) {
            "the trust seed does not run after the projects directory is made, so a fresh install seeds against a directory that is not there"
        }
    }

    @Test
    fun `the editor server still starts without VS Code's own workspace trust`() {
        val server = File("src/main/assets/server.js").readText()
        assertEquals(1, Regex("""'--disable-workspace-trust',""").findAll(server).count()) {
            "the flag is what lets ESLint and Python activate in any folder; the app asks on its own side"
        }
    }
}
