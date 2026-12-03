package com.vscodroid

import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import com.vscodroid.util.Logger
import com.vscodroid.webview.QuestionAction
import com.vscodroid.webview.WorkspaceQuestion
import com.vscodroid.webview.questionAction
import com.vscodroid.webview.questionFolderList
import com.vscodroid.webview.questionName
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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
 * What the question about [question] says: why opening it can run code, and the folders that open
 * with it that nobody has trusted yet (a workspace's members, or the folders in the projects
 * directory), named, since a yes covers them too. A workspace file that cannot be read says that
 * instead.
 */
private fun MainActivity.workspaceQuestionMessage(question: WorkspaceQuestion): String {
    if (!question.readable) return getString(R.string.workspace_trust_unreadable)
    val why = getString(R.string.workspace_trust_message)
    if (question.members.isEmpty()) return why
    val list = if (question.workspace) R.string.workspace_trust_members else R.string.workspace_trust_inside
    return why + "\n\n" + getString(list, questionFolderList(question.members))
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
    val dialog = showWithReachableButtons(
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.workspace_trust_title, questionName(name, name)))
            .setMessage(getString(R.string.workspace_trust_message))
            .setPositiveButton(R.string.workspace_trust_open) { _, _ ->
                // Recorded before the open, which the gate checks again, and off the main thread:
                // recording follows the copy's links, a read of the disk.
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) { workspaceTrust.trust(copy) }
                    open()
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
        showOwedWorkspaceQuestion()
    }
}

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
    shown.setOnCancelListener(null)
    // Not guarded on the screen: a dialog whose window has gone is a no-op to dismiss, and one whose
    // screen is only finishing still has its window and has to come down.
    if (shown.isShowing) shown.dismiss()
}
