package com.vscodroid

import android.content.DialogInterface
import android.view.View
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.LinearLayoutCompat
import androidx.lifecycle.lifecycleScope
import com.vscodroid.storage.SafFolderInfo
import com.vscodroid.storage.SafStorageManager
import com.vscodroid.webview.ExactFile
import com.vscodroid.webview.ExactFolder
import com.vscodroid.webview.ProjectsConfigFiles
import com.vscodroid.webview.UncheckedFolder
import com.vscodroid.webview.questionFolderList
import com.vscodroid.webview.questionName
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Lists the folders the person trusted ([com.vscodroid.webview.WorkspaceTrust]) and forgets the ones
 * they check. Called from the bridge, which posts it, so it can run after this screen is gone.
 *
 * The rows are made off the main thread: naming a device folder's copy asks the system for the grants
 * and resolves paths. A folder that is open stays open, because the record is read when a folder is
 * opened; forgotten, it is asked about at its next open, a reload included.
 */
internal fun MainActivity.showTrustedFoldersDialog() {
    if (isFinishing || isDestroyed) return
    lifecycleScope.launch {
        val filesTitle = getString(R.string.trusted_folders_files)
        val rows = withContext(Dispatchers.IO) {
            val deviceFolders = safManager.getPersistedFolders()
            workspaceTrust.trustedKeys().map {
                it to trustedKeyLabel(it, deviceFolders, filesTitle) { name -> getString(R.string.trusted_folders_unchecked, name) }
            }
        }
        if (isFinishing || isDestroyed) return@launch
        val builder = AlertDialog.Builder(this@showTrustedFoldersDialog).setTitle(R.string.trusted_folders_title)
        if (rows.isEmpty()) {
            showWithReachableButtons(builder.setMessage(R.string.trusted_folders_none).setPositiveButton(R.string.dialog_ok, null))
            return@launch
        }
        // A list and a message cannot share a dialog (the message wins), so the sentence is a view under the list.
        val note = TextView(builder.context).apply {
            setText(R.string.trusted_folders_note)
            val pad = (24 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 3, pad, 0)
        }
        val checked = BooleanArray(rows.size)
        val dialog = showWithReachableButtons(
            builder
                .setMultiChoiceItems(rows.map { it.second }.toTypedArray(), checked) { shown, which, on ->
                    checked[which] = on
                    (shown as AlertDialog).getButton(DialogInterface.BUTTON_POSITIVE).isEnabled = checked.any { it }
                }
                .setView(note)
                .setPositiveButton(R.string.trusted_folders_forget) { _, _ ->
                    workspaceTrust.forget(rows.filterIndexed { i, _ -> checked[i] }.map { it.first })
                }
                .setNegativeButton(android.R.string.cancel, null)
        )
        dialog.getButton(DialogInterface.BUTTON_POSITIVE).isEnabled = false
        // The list scrolls and the note keeps its height: AlertController gives the note's panel no weight
        // beside a list, and showWithReachableButtons gives every body panel one.
        (dialog.findViewById<View>(androidx.appcompat.R.id.customPanel)?.layoutParams as? LinearLayoutCompat.LayoutParams)
            ?.weight = 0f
    }
}

/**
 * A row for any key the record lists. A folder's is [trustedFolderLabel]'s. The projects directory's
 * configuration files ([ProjectsConfigFiles]) read [filesTitle] over the names of the files the answer was
 * given for. A folder whose links could not all be checked ([UncheckedFolder]) reads like the folder's own
 * row, its name put through [uncheckedTitle]. A folder trusted as itself alone ([ExactFolder]: the place a
 * link was trusted to lead to) reads like that folder's own row, and so does a configuration file above a
 * folder that opened ([ExactFile]). Resolves paths: not for the main thread.
 */
internal fun trustedKeyLabel(
    key: String,
    deviceFolders: List<SafFolderInfo>,
    filesTitle: String,
    uncheckedTitle: (String) -> String,
): String = when {
    ProjectsConfigFiles.isKey(key) ->
        questionName(filesTitle, filesTitle) + "\n" + questionFolderList(ProjectsConfigFiles.namesIn(key))
    UncheckedFolder.isKey(key) -> {
        // A row is a name and a path on two lines, and neither holds a line break (questionName takes them out).
        val (name, path) = trustedFolderLabel(UncheckedFolder.folderOf(key), deviceFolders).split("\n", limit = 2)
        uncheckedTitle(name) + "\n" + path
    }
    ExactFolder.isKey(key) -> trustedFolderLabel(ExactFolder.pathOf(key), deviceFolders)
    ExactFile.isKey(key) -> trustedFolderLabel(ExactFile.pathOf(key), deviceFolders)
    else -> trustedFolderLabel(key, deviceFolders)
}

/**
 * A row of the list: the name the folder question gave the folder, and under it the path its trust is
 * kept under. A device folder's copy is named after a digest, so its row carries the device folder's own
 * name, from [deviceFolders], while the app still holds the folder's grant. Resolves paths: not for the
 * main thread.
 */
internal fun trustedFolderLabel(key: String, deviceFolders: List<SafFolderInfo>): String {
    val directory = File(key).name
    val device = if (SafStorageManager.isMirrorDirectoryName(directory)) {
        SafStorageManager.folderForOpenedPath(deviceFolders, key)
    } else {
        null
    }
    val folderName = device?.let { if (it.named) it.displayName else treeUriLabel(it.uri.lastPathSegment) } ?: directory
    return questionName(folderName, key) + "\n" + questionName(key, key)
}
