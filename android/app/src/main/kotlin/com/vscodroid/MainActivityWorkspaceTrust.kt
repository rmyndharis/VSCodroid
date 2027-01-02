package com.vscodroid

import android.os.FileObserver
import android.os.SystemClock
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.withStarted
import com.vscodroid.util.AppNotices
import com.vscodroid.util.Environment
import com.vscodroid.util.Logger
import com.vscodroid.webview.MAX_QUESTION_FOLDERS
import com.vscodroid.webview.Opened
import com.vscodroid.webview.QuestionAction
import com.vscodroid.webview.WorkspaceGate
import com.vscodroid.webview.WorkspaceQuestion
import com.vscodroid.webview.questionAction
import com.vscodroid.webview.questionFolderList
import com.vscodroid.webview.questionName
import com.vscodroid.webview.questionPathList
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.net.URI
import kotlin.coroutines.resume

/**
 * Puts the question about the folder the gate is holding on screen, if there is one and the screen
 * can show it. Called when the gate raises one (on the main thread), from `onStart` for one that was
 * raised while the screen was stopped ([starting]: the lifecycle reaches STARTED only after `onStart`
 * returns), and from the close of the question about a device folder, which this one waits behind. It
 * answers the same whenever it is called: a question already on screen for this folder stands, one
 * that is gone takes its dialog with it, and one for a folder that is trusted meanwhile is answered yes.
 *
 * Another folder's question is taken down without an answer, and an answer from a dialog that is no
 * longer the question is ignored by the gate.
 *
 * Tracked like the other dialogs of this screen, so `onDestroy` takes it down. Cancelling it, with Back
 * or a tap outside, is a no; and what "no" does is the gate's.
 */
internal fun MainActivity.showOwedWorkspaceQuestion(starting: Boolean = false) {
    val waiting = workspaceGate.question()
    val canShow = !(isFinishing || isDestroyed || destroyed) &&
        (starting || lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
    when (
        questionAction(
            question = waiting,
            // By the keys the gate worked out off the main thread: following the links again here is a
            // read of the disk on the thread that draws.
            trusted = waiting != null && workspaceGate.answeredMeanwhile(waiting),
            canShow = canShow,
            shownKey = workspaceDialogKey.takeIf { workspaceDialog?.isShowing == true },
            otherDialogUp = deviceFolderDialog?.isShowing == true,
            shownSignature = workspaceDialogSignature.takeIf { workspaceDialog?.isShowing == true },
        )
    ) {
        QuestionAction.NOTHING -> return
        QuestionAction.DROP -> return dropWorkspaceQuestion()
        QuestionAction.PROCEED -> {
            dismissWorkspaceDialog()
            waiting?.let { workspaceGate.answer(it, true) }
            return
        }
        QuestionAction.SHOW -> Unit
    }
    val question = waiting ?: return
    dismissWorkspaceDialog()
    val key = question.key
    workspaceDialogKey = key
    workspaceDialogSignature = question.dialogSignature()
    val builder = AlertDialog.Builder(this)
        .setTitle(
            getString(
                if (question.workspace) R.string.workspace_trust_title_workspace else R.string.workspace_trust_title,
                question.name,
            )
        )
        .setMessage(workspaceQuestionMessage(question))
        .setNegativeButton(android.R.string.cancel) { _, _ -> workspaceGate.answer(question, false) }
        .setOnCancelListener { workspaceGate.answer(question, false) }
    // A workspace whose file cannot be read cannot be checked, so it is not offered. A yes trusts what
    // this dialog names, even when the same folder was asked about again meanwhile.
    if (question.readable) {
        builder.setPositiveButton(R.string.workspace_trust_open) { _, _ -> workspaceGate.answer(question, true) }
    }
    workspaceDialog = showWithReachableButtons(builder)
}

/**
 * What the question about [question] says: why opening it can run code, and what opens with it that
 * nobody has trusted yet, named, since a yes covers it too: the folders (a workspace's members, or the
 * folders in the projects directory), the projects directory's configuration files, what is run from the
 * folders above, the links that lead out of the folder, and the folders whose links could not all be
 * checked. A workspace file that cannot be read says that instead.
 */
private fun MainActivity.workspaceQuestionMessage(question: WorkspaceQuestion): String {
    if (!question.readable) return getString(R.string.workspace_trust_unreadable)
    val parts = mutableListOf(getString(R.string.workspace_trust_message))
    if (question.members.isNotEmpty()) {
        val list = if (question.workspace) R.string.workspace_trust_members else R.string.workspace_trust_inside
        parts += getString(list, questionFolderList(question.members))
    }
    if (question.files.isNotEmpty()) parts += getString(R.string.workspace_trust_files, questionFolderList(question.files))
    if (question.above.isNotEmpty()) parts += getString(R.string.workspace_trust_above, questionPathList(question.above))
    if (question.links.isNotEmpty()) parts += getString(R.string.workspace_trust_links, questionPathList(question.links))
    if (question.unchecked.isNotEmpty()) parts += getString(R.string.workspace_trust_unchecked, questionFolderList(question.unchecked))
    return parts.joinToString("\n\n")
}

/**
 * Asks before anything of a device folder is copied, granted or watched: whether the folder whose
 * copy will live at [copy], which the person just picked as [name], may be opened. A yes records the
 * copy and runs [open]; a no does nothing at all, so a refusal leaves no copy, grant, watcher or claim
 * on the copy, and leaves the editor as it was: nothing was loaded for it to replace.
 *
 * One dialog at a time: this one takes down the question about a folder the editor is holding, which
 * stays owed and is shown when this one closes ([showOwedWorkspaceQuestion] waits behind it), and a
 * second pick replaces the first. Shown only to a screen that is started and not leaving. The pick of
 * a stopped screen is not asked about and not opened: asking again is a pick away, and a dialog for a
 * screen nobody sees would wait for ever.
 */
internal fun MainActivity.askAboutDeviceFolder(copy: String, name: String, open: () -> Unit) {
    if (isFinishing || isDestroyed || destroyed || !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
        Logger.w(tag, "A device folder was picked while the screen could not ask about it; not opening it")
        return
    }
    dismissWorkspaceDialog()
    deviceFolderDialog?.takeIf { it.isShowing }?.dismiss()
    var opening = false
    val dialog = showWithReachableButtons(
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.workspace_trust_title, questionName(name, name)))
            .setMessage(getString(R.string.workspace_trust_message))
            .setPositiveButton(R.string.workspace_trust_open) { _, _ ->
                opening = true
                // Recorded before the open, which the gate checks again, and off the main thread:
                // recording follows the copy's links, a read of the disk.
                lifecycleScope.launch {
                    try {
                        withContext(Dispatchers.IO) { workspaceTrust.trust(copy) }
                        open()
                    } catch (e: Exception) {
                        if (e is kotlinx.coroutines.CancellationException) throw e
                        Logger.w(tag, "Could not open trusted device folder: ${e.javaClass.simpleName}")
                        showOwedWorkspaceQuestion()
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
    )
    deviceFolderDialog = dialog
    // Tracked again, with what to do when it closes: the question that waited behind it is shown, or
    // taken back if the pick that was just opened has answered it. A screen going away takes the
    // listener off before it dismisses this one.
    trackDialog(dialog) {
        if (deviceFolderDialog === dialog) deviceFolderDialog = null
        if (!opening) showOwedWorkspaceQuestion()
    }
}

/**
 * Asks about the file at [path], which the page is about to open and which would bring what nobody trusted
 * ([com.vscodroid.webview.WorkspaceTrust.untrustedAbove]): the question names it, a yes trusts what it
 * named, and a no trusts nothing, so the page opens the file without the extensions. The page
 * waits until it is told that the question is over ([tellPageAboutFile]), which it is after every answer and
 * when there turns out to be nothing to ask about. A screen that is stopped asks once it starts again.
 */
internal fun MainActivity.askAboutFile(path: String) {
    lifecycleScope.launch {
        val asked = withContext(Dispatchers.IO) {
            runCatching { workspaceTrust.untrustedAbove(path, alone = noFolderIsOpen()) }.getOrDefault(emptyList())
        }.take(MAX_QUESTION_FOLDERS)
        withStarted { if (asked.isEmpty()) tellPageAboutFile() else showFileQuestion(path, asked) }
    }
}

/** Whether the page has no folder open, by the folders it published. Any thread. */
internal fun MainActivity.noFolderIsOpen(): Boolean = workspaceResources.roots().isNullOrEmpty()

/**
 * The dialog of [askAboutFile]. One at a time: the page asks about one file after the other, so one still on
 * screen is of a page that is gone, and goes without an answer. A yes looks again before the page is told,
 * for what did not fit in one question or changed under it.
 */
private fun MainActivity.showFileQuestion(path: String, asked: List<Opened>) {
    fileDialog?.setOnDismissListener(null)
    fileDialog?.dismiss()
    var trusted = false
    val dialog = showWithReachableButtons(
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.file_trust_title, questionName(File(path).name, path)))
            .setMessage(getString(R.string.file_trust_message, questionPathList(asked.map { it.name })))
            .setPositiveButton(R.string.workspace_trust_open) { _, _ -> trusted = true }
            .setNegativeButton(R.string.file_trust_without_extensions, null)
    )
    fileDialog = dialog
    trackDialog(dialog) {
        if (fileDialog === dialog) fileDialog = null
        lifecycleScope.launch {
            // Off the main thread: recording a folder follows its links, a read of the disk.
            if (trusted) withContext(Dispatchers.IO) { asked.forEach { workspaceTrust.trustKey(it.key) } }
            if (trusted) askAboutFile(path) else tellPageAboutFile()
        }
    }
}

/** Tells the page that the question about a file is over: it looks for itself what the answer was. */
private fun MainActivity.tellPageAboutFile() {
    webView?.evaluateJavascript("window.dispatchEvent(new Event('vscodroid-file-answered'))", null)
}

/**
 * Watches the projects directory for what arrives in it while this screen lives: a folder made or moved
 * there, a link put there, or a configuration file (the files `ProjectsConfigFiles` names), such as a
 * repository cloned in the terminal or a folder made in the Explorer. The page that is open does not go
 * through the gate again for it, yet when that page opens the directory (the directory itself, the home
 * directory that links to it, or a workspace that lists either) the editor opens the newcomer with it:
 * Tailwind runs every configuration in the root's tree at the first file opened, and the linter runs a
 * folder's own when one of its files opens, the directory's own configuration included. So every arrival
 * asks the gate whether the open page would be asked about now ([projectsDirectoryChanged]). The watch
 * is of the directory and its own `.vscode`, not of what is below them, and of arrivals: a file already
 * there that is edited in place is asked about at the next load, since a reload for every save of a
 * configuration open in the editor would be worse.
 *
 * The directory's parent is watched too, so that a projects directory deleted and made again is watched
 * again: an observer follows the directory it found, not the name. A watch is not recursive, so the
 * `.vscode` in the directory, whose settings take effect as soon as the file is there, is watched as a
 * directory of its own, and one that arrives or is made again is watched from then on. The directory is
 * found off the main thread (it stats the app's files directory); the observer's thread only posts to the
 * main thread, and `onDestroy` stops it.
 */
internal fun MainActivity.watchProjectsDirectory() {
    lifecycleScope.launch {
        val dir = withContext(Dispatchers.IO) { File(Environment.getProjectsDir(applicationContext)) }
        val watched = listOfNotNull(dir, dir.parentFile, File(dir, ".vscode"))
        projectsWatch = object : FileObserver(watched, FileObserver.CREATE or FileObserver.MOVED_TO) {
            override fun onEvent(event: Int, path: String?) {
                runOnUiThread {
                    // A directory of that name arrived: the projects directory made again, a folder in it, or its .vscode.
                    if (path == dir.name) {
                        lifecycleScope.launch(Dispatchers.IO) { workspaceTrust.refreshRootCachesOnIo() }
                    }
                    if (path == dir.name || path == ".vscode") projectsWatch?.run { stopWatching(); startWatching() }
                    projectsDirectoryChanged()
                }
            }
        }.also { it.startWatching() }
    }
}

/**
 * Something arrived in the projects directory, or above the open folder. Once arrivals settle ([PROJECTS_SETTLE_MS]: a clone or
 * `mkdir -p` makes several), the open page is reloaded if the gate would ask about it now
 * ([reloadIfOpenPageAsks]); an arrival while that check runs is checked after it.
 *
 * A reload can be refused: the editor vetoes leaving while it holds work it cannot yet recover, an edit
 * whose backup is not written yet or a save in flight. So the reload waits while a key was pressed in an
 * editor within [PROJECTS_IDLE_MS] or an edit has no backup yet ([editsLackBackup]), and one refused all the
 * same is marked so that the veto keeps the page with no dialog ([MainActivity.projectsReload]). While the
 * page would still ask it is checked again ([checkProjectsUntilSettled]), for as long as it would: a veto
 * that lasts, unsaved changes with hot exit off or `window.confirmBeforeClose` set to always, is the
 * person's to lift, and the platform's leave dialog would only offer to throw the work away. A minute of
 * tries that has not moved the page tells the person why the editor will reload. A screen in the
 * background is not reloaded: its checks wait for it to start again. A loaded page or the gate's bare page
 * no longer asks, which ends the checks. Main thread.
 */
internal fun MainActivity.projectsDirectoryChanged() {
    projectsChanged = true
    if (projectsCheck?.isActive == true || destroyed || isDestroyed) return
    projectsCheck = lifecycleScope.launch {
        checkProjectsUntilSettled(
            arrived = { projectsChanged.also { projectsChanged = false } },
            wait = { delay(it); withStarted { } },
            check = { reloadIfOpenPageAsks() },
            tell = { AppNotices.showNotice(this@projectsDirectoryChanged, R.string.projects_reload_waits) },
        )
    }
}

/**
 * The checks that follow an arrival in the projects directory, for as long as the page would still be
 * asked about. [arrived] takes the news of an arrival, which starts the count again after
 * [PROJECTS_SETTLE_MS]; [wait] waits before each check; [check] answers whether the page still has to go.
 * After the first check come [PROJECTS_RETRIES] more every [PROJECTS_RETRY_MS], a minute of them, then
 * one every [PROJECTS_SLOW_RETRY_MS] with no end. [tell] says why the editor will reload, once, when the
 * minute has not moved the page.
 */
internal suspend fun checkProjectsUntilSettled(
    arrived: () -> Boolean,
    wait: suspend (Long) -> Unit,
    check: suspend () -> Boolean,
    tell: () -> Unit,
) {
    var checks = 0
    var pending = false
    var told = false
    while (true) {
        if (arrived()) checks = 0 else if (!pending) return
        wait(
            when {
                checks == 0 -> PROJECTS_SETTLE_MS
                checks <= PROJECTS_RETRIES -> PROJECTS_RETRY_MS
                else -> PROJECTS_SLOW_RETRY_MS
            },
        )
        pending = check()
        checks++
        if (pending && checks > PROJECTS_RETRIES && !told) {
            told = true
            tell()
        }
    }
}

/**
 * Reloads the page if it is the editor, not the gate's bare page, and the gate would ask about it now
 * ([WorkspaceGate.asksAbout], worked out off the main thread). `reload()`, as the return from a long
 * absence does: the gate sees that load as it sees every load. The reload is put off while a key was
 * pressed in an editor within [PROJECTS_IDLE_MS] ([editorTypedWithin]) or an edit has no backup yet
 * ([editsLackBackup]), and keeps the page, with no
 * dialog, when the editor vetoes leaving all the same. Answers whether the page still has to go: it was
 * reloaded, or it waits for the typing to pause.
 */
private suspend fun MainActivity.reloadIfOpenPageAsks(): Boolean {
    val page = webView?.url ?: return false
    if (!isWorkbenchUrl(page, serverPort) || workspaceGate.isHeldDocument(page)) return false
    val rawQuery = page.substringBefore('#').substringAfter('?', "").ifEmpty { null }
    val target = WorkspaceGate.targetOf(rawQuery) ?: return false
    if (!withContext(Dispatchers.IO) { workspaceGate.asksAbout(page, target) } || webView?.url != page) return false
    if (editorTypedWithin(PROJECTS_IDLE_MS) || editsLackBackup() == true) {
        Logger.i(tag, "Something that is not trusted would open with the page now; the reload waits for typing in an editor to pause")
        return webView?.url == page
    }
    if (webView?.url != page || !isWorkbenchUrl(page, serverPort)) return false
    Logger.i(tag, "Something that is not trusted would open with the page now; reloading, which asks")
    if (serverPort > 0) applyConnectionToken(serverPort)
    projectsReload.mark(SystemClock.elapsedRealtime())
    webView?.reload()
    return true
}

/**
 * Another app can put a configuration file in a folder above the open one, a browser's download for one,
 * and the page that is open does not go through the gate again for it. The system does not report every
 * such file to a watch of shared storage, so the folders above are looked at each time this window has the
 * focus again, and what they hold that nobody trusted is asked about like an arrival in the projects
 * directory ([projectsDirectoryChanged]). A download that ends while the editor has the focus waits for the
 * next time.
 */
internal fun MainActivity.lookAboveOpenFolder() {
    val page = webView?.url?.takeIf { isWorkbenchUrl(it, serverPort) && !workspaceGate.isHeldDocument(it) } ?: return
    val target = WorkspaceGate.targetOf(page.substringBefore('#').substringAfter('?', "").ifEmpty { null }) ?: return
    lifecycleScope.launch {
        if (withContext(Dispatchers.IO) { workspaceGate.asksAboutAbove(target) }) projectsDirectoryChanged()
    }
}

/** What [script] is in the page, or null where there is none or it gives no answer within [PAGE_ANSWER_TIMEOUT_MS]. */
private suspend fun MainActivity.askPage(script: String): String? =
    withTimeoutOrNull(PAGE_ANSWER_TIMEOUT_MS) {
        suspendCancellableCoroutine { asked ->
            val wv = webView ?: return@suspendCancellableCoroutine asked.resume(null)
            wv.evaluateJavascript(script) { answer -> if (asked.isActive) asked.resume(answer) }
        }
    }

/**
 * Whether a key was pressed in one of the page's editors within [ms], as the leave curtain notes it
 * (`window.__vscodroidEditorKeyAt`, [injectLeaveCurtain]). A page that noted none or gives no answer
 * reads as not typing, and a veto still keeps it.
 */
private suspend fun MainActivity.editorTypedWithin(ms: Long): Boolean {
    val since = askPage(
        "(function() { var at = window.__vscodroidEditorKeyAt; " +
            "return typeof at === 'number' ? performance.now() - at : -1; })()",
    )?.toDoubleOrNull()
    return since != null && since >= 0 && since < ms
}

/**
 * Whether an edit on the page has no backup of its present content, which the workbench then makes at once
 * (`__vscodroidBackUpEdits`, patch 0065) and not seconds after the last change, ten of them for a notebook. Null
 * where the page gives no answer or has no workbench.
 */
private suspend fun MainActivity.editsLackBackup(): Boolean? =
    askPage("window.__vscodroidBackUpEdits && window.__vscodroidBackUpEdits()")?.toBooleanStrictOrNull()

/**
 * Returns once every edit on the page has its backup, or after [maxMs]. A page that gives no answer is not waited
 * for: the workbench refuses to leave one that holds an edit with no backup. [atStop] nothing refuses, so an editor
 * that gives no answer is asked again: the app closes, and the server, which writes a notebook's backup, ends.
 */
internal suspend fun MainActivity.awaitEditBackups(atStop: Boolean = false, maxMs: Long = EDIT_BACKUP_MAX_MS) {
    withTimeoutOrNull(maxMs) {
        while (editsLackBackup() ?: (atStop && workbenchLoaded)) delay(EDIT_BACKUP_POLL_MS)
    }
}

/** The longest an edit's backup is waited for: by then the workbench has made a notebook's without being asked. */
internal const val EDIT_BACKUP_MAX_MS = 10_500L

/** How long the page is left alone between two questions about a backup that is being made. */
private const val EDIT_BACKUP_POLL_MS = 200L

/** Bounds a question to the page so a frozen or wedged renderer cannot stall reloads or recovery. */
private const val PAGE_ANSWER_TIMEOUT_MS = 500L

/** How long arrivals in the projects directory settle before the open page is checked. */
internal const val PROJECTS_SETTLE_MS = 300L

/** How long the reload waits after the last key pressed in an editor. */
private const val PROJECTS_IDLE_MS = 2_000L

/** How long the page waits to be checked again, after a refused reload or while typing goes on. */
internal const val PROJECTS_RETRY_MS = 2_500L

/** How many times the page is checked again at [PROJECTS_RETRY_MS], a minute of them. */
internal const val PROJECTS_RETRIES = 24

/**
 * How long the page waits to be checked again once that minute has not moved it: what holds it now lasts
 * until the person acts, and a quicker try would only stop the page to be refused again.
 */
internal const val PROJECTS_SLOW_RETRY_MS = 10_000L

/** The question and the dialog for it are no longer this screen's: an error page replaced the page they were for. */
internal fun MainActivity.dropWorkspaceQuestion() {
    workspaceGate.drop()
    dismissWorkspaceDialog()
}

/** Takes the question's dialog down with no answer, leaving the gate's question where it is. */
private fun MainActivity.dismissWorkspaceDialog() {
    val shown = workspaceDialog ?: return
    workspaceDialog = null
    workspaceDialogKey = null
    workspaceDialogSignature = null
    shown.setOnCancelListener(null)
    // Not guarded on the screen: a dialog whose window has gone is a no-op to dismiss, and one whose
    // screen is only finishing still has its window and has to come down.
    if (shown.isShowing) shown.dismiss()
}
