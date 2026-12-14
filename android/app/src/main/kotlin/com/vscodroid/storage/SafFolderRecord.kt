package com.vscodroid.storage

import android.net.Uri
import com.vscodroid.util.Logger
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import com.vscodroid.storage.SafSyncEngine.Companion.MAX_UPLOAD_ENTRIES
import com.vscodroid.storage.SafSyncEngine.Companion.directoryKeyOf
import com.vscodroid.storage.SafSyncEngine.Companion.escapeRecordPath
import com.vscodroid.storage.SafSyncEngine.Companion.shouldWriteBack
import com.vscodroid.storage.SafSyncEngine.Companion.unescapeRecordPath
import com.vscodroid.storage.SafSyncEngine.Companion.uploadPlan

// The folders the device holds, as the sorted mark beside a mirror's record keeps them, for [SafSyncEngine].

/**
 * What the sorted mark says of the device's folders: their names, and, where this build wrote the mark and it is
 * whole, the tag ([FolderTags]) the mirror's folder at each name carried when the device held it, by name, empty where
 * it carried none. [tags] is null for a mark an earlier build wrote, which holds the names alone, so nothing newer than
 * the names is ever concluded from it.
 */
internal class DeviceFolders(val names: Set<String>, val tags: Map<String, String>?)

/** First line of a mark this build wrote; a mark that does not open with it is read as a list of names. */
internal const val FOLDERS_HEADER = "#vscodroid-saf-folders 1"

private const val FOLDERS_END = "#end "

/** Guards the mark's read, rewrite and appends, which the open and the write-back reach from different threads. */
private val folderRecordLock = Any()

/**
 * [text] as the mark holds it, or null where it is a mark of this build that was cut short.
 *
 * The first line is [FOLDERS_HEADER], then one row per folder, `path` and `tag` separated by a tab with the path spelled
 * as [escapeRecordPath] spells it, then `#end <rows>`. Lines after that are what happened since, each ending in a line
 * break: `+` a row made, `-` the rows at and under a path gone, `>` the rows at and under a path moved. A write that
 * stopped part way leaves no end line or a count that is not the rows read, and is not believed; the text after the last
 * line break is a line still being written and is not read.
 */
internal fun parseDeviceFolders(text: String): DeviceFolders? {
    if (!text.startsWith(FOLDERS_HEADER + "\n")) {
        return DeviceFolders(text.lineSequence().filter { it.isNotEmpty() }.mapTo(HashSet()) { unescapeRecordPath(it) }, null)
    }
    val tags = LinkedHashMap<String, String>()
    var whole = false
    for (line in text.split('\n').dropLast(1).drop(1)) {
        val fields = line.split('\t')
        if (!whole) {
            when {
                fields.size == 2 -> tags[unescapeRecordPath(fields[0])] = fields[1]
                line.startsWith(FOLDERS_END) -> {
                    if (line.removePrefix(FOLDERS_END).toIntOrNull() != tags.size) return null
                    whole = true
                }
            }
            continue
        }
        when {
            fields.size == 3 && fields[0] == "+" -> tags[unescapeRecordPath(fields[1])] = fields[2]
            fields.size == 2 && fields[0] == "-" -> dropFolderRows(tags, unescapeRecordPath(fields[1]))
            fields.size == 3 && fields[0] == ">" -> moveFolderRows(tags, unescapeRecordPath(fields[1]), unescapeRecordPath(fields[2]))
        }
    }
    return if (whole) DeviceFolders(tags.keys.toHashSet(), tags) else null
}

private fun isAtOrUnder(path: String, folder: String) = path == folder || path.startsWith("$folder/")

private fun dropFolderRows(tags: MutableMap<String, String>, path: String) {
    tags.keys.removeAll { isAtOrUnder(it, path) }
}

private fun moveFolderRows(tags: MutableMap<String, String>, from: String, to: String) {
    val moving = tags.filterKeys { isAtOrUnder(it, from) }
    if (moving.isEmpty() || from == to) return
    dropFolderRows(tags, from)
    dropFolderRows(tags, to)
    for ((path, tag) in moving) tags[to + path.removePrefix(from)] = tag
}

/**
 * What the mark beside [record] says of the device's folders, or null where there is no mark or it cannot be read whole.
 * With [upTo], as it stood when it was that many bytes long ([folderLogEnd]): without the notes made since.
 */
internal fun SafSyncEngine.readDeviceFolders(record: File, upTo: Long? = null): DeviceFolders? = synchronized(folderRecordLock) {
    val mark = sortedMark(record)
    if (!mark.isFile) return@synchronized null
    try {
        val bytes = mark.readBytes()
        parseDeviceFolders(String(bytes, 0, if (upTo == null) bytes.size else minOf(upTo, bytes.size.toLong()).toInt(), Charsets.UTF_8))
    } catch (e: IOException) {
        Logger.w(tag, "Could not read the folders ${mark.name.substringBefore('.')} had: ${e.javaClass.simpleName}")
        null
    }
}

/**
 * How long [record]'s mark is as it stands, where it names the device's folders whole, or null where it does not: taken
 * once a listing of the device is in hand, what [readDeviceFolders] and [writeDeviceFolders] take as the mark of that
 * listing, with the notes after it being those of what the open does next.
 */
internal fun SafSyncEngine.folderLogEnd(record: File): Long? = synchronized(folderRecordLock) {
    if (readDeviceFolders(record)?.tags != null) sortedMark(record).length() else null
}

/**
 * The tag of the listed folder, or null if its name no longer identifies it. A move can still happen
 * between the copy and the record write. Tagging its replacement would tell [putMirrorOnlyFolders]
 * the device had already held it, even if the process ended before its create reached the provider.
 */
internal fun SafSyncEngine.tagListedFolder(dir: File): String? {
    val listed = recordingDuringSync.get()?.identityListed(dir)
    if (listed != null && directoryKeyOf(dir) != listed) return null
    return folderTags.ensure(dir)
}

/**
 * Writes the folders in [documents], a complete listing, with their mirror tags into [record]'s sorted mark.
 * A rename still to be sent takes the recorded tag with it, even if another folder already occupies its name.
 * With [notesFrom], from [folderLogEnd], the notes made to the mark since that listing
 * was taken go after the rows, since they are of what the device came to hold after it: a folder this open made there is
 * not in the listing, and left out of the mark, a removal by another app was taken for a folder never made.
 */
internal fun SafSyncEngine.writeDeviceFolders(
    record: File,
    mirrorDir: File,
    documents: List<DocumentInfo>,
    notesFrom: Long? = null,
) {
    val folders = documents.filter { it.isDirectory }
    val previous by lazy(LazyThreadSafetyMode.NONE) { readDeviceFolders(record, notesFrom)?.tags }
    val text = buildString {
        append(FOLDERS_HEADER).append('\n')
        for (folder in folders) {
            val dir = File(mirrorDir, folder.relativePath)
            val tag = tagListedFolder(dir) ?: previous?.get(folder.relativePath).orEmpty()
            append(escapeRecordPath(folder.relativePath)).append('\t').append(tag).append('\n')
        }
        append(FOLDERS_END).append(folders.size).append('\n')
    }
    synchronized(folderRecordLock) {
        try {
            val mark = sortedMark(record)
            val notes = notesFrom?.takeIf { mark.isFile }?.let { from ->
                val bytes = mark.readBytes()
                val since = if (from < bytes.size) String(bytes, from.toInt(), bytes.size - from.toInt(), Charsets.UTF_8) else ""
                since.substring(0, since.lastIndexOf('\n') + 1)
            }.orEmpty()
            mark.writeText(text + notes)
        } catch (e: IOException) {
            Logger.w(tag, "Could not record the folders of the synced set: ${e.javaClass.simpleName}")
        }
    }
}

/**
 * Adds to the mark the one line [line], a change to the folders it records since it was written, where [worthNoting]
 * (given the tags the mark holds, by path) says it changes any; with none given, always. Only to a mark this build wrote:
 * appended to one that is not, it would give a few folders the weight of a complete listing, and one cut short stays
 * unread.
 */
private fun SafSyncEngine.appendFolderLine(
    record: File,
    line: String,
    worthNoting: ((Map<String, String>) -> Boolean)? = null,
) = synchronized(folderRecordLock) {
    val mark = sortedMark(record)
    try {
        val text = if (mark.isFile) mark.readText() else ""
        if (text.startsWith(FOLDERS_HEADER + "\n") && (worthNoting == null || parseDeviceFolders(text)?.tags?.let(worthNoting) == true)) {
            mark.appendText(line + "\n")
        }
    } catch (e: IOException) {
        Logger.w(tag, "Could not note a change to the folders of the synced set: ${e.javaClass.simpleName}")
    }
}

/** The tag of each folder the device held when [mirrorDir]'s record was last written, by path; null where the record names none. */
internal fun SafSyncEngine.recordedFolders(mirrorDir: File): Map<String, String>? =
    readDeviceFolders(recordOf(mirrorDir))?.tags

/** The record beside the mirror at [mirrorRoot]. */
private fun recordOf(mirrorRoot: File) = File(mirrorRoot.path + SafSyncEngine.SYNCED_RECORD_SUFFIX)

/**
 * Whether the folder at [arrival] is the one that [tags], those of the device's folders as the record last held them,
 * name at [old]: it carries the tag recorded at [old]. No row, no tag on either side, or a tag that is another's, prove
 * nothing.
 */
internal fun SafSyncEngine.folderTagProves(tags: Map<String, String>?, old: String, arrival: File): Boolean {
    val tag = tags?.get(old).orEmpty()
    return tag.isNotEmpty() && folderTags.read(arrival) == tag
}

/** The mirror, of those this engine has open, that holds [path]; null for a path outside them. */
private fun SafSyncEngine.mirrorRootOf(path: String): File? =
    mirrorGenerations.keys.firstOrNull { path.startsWith(it + File.separator) }?.let(::File)

/**
 * Takes what the record holds under [from], its rows and those of the folders the device holds, to [to], where the
 * rename of that folder has landed on the device. False where the rows could not be rewritten: they stay under [from],
 * and the folders with them.
 */
internal fun SafSyncEngine.moveRecordedUnder(from: File, to: File): Boolean {
    if (!renameRecordRowsUnder(from.absolutePath, to.absolutePath)) return false
    if (Files.isDirectory(to.toPath(), LinkOption.NOFOLLOW_LINKS)) mirrorRootOf(from.absolutePath)?.let { noteDeviceFolderMoved(it, from, to) }
    return true
}

/**
 * Makes on the device each folder only the mirror holds that it never had: made in the editor while nothing could tell
 * the device, as when the process ended before the create was sent. [uploadMirrorOnlyDocuments] makes a folder only for
 * a file that goes into it, so one with nothing in it reached the device only when a file was put there.
 *
 * Only over a mark of the device's folders that this build wrote whole, as the listing left it ([notesFrom], from
 * [folderLogEnd]), and only a folder that mark does not name, that the listing does not hold ([onDevice]) and that carries
 * no tag: every folder the device ever held was tagged ([FolderTags]), so one another app removed is not made again, and
 * neither is one whose removal or rename the open decides ([ChangesDuringOpen.inFlux]). Where the filesystem keeps no tag
 * nothing tells a folder made since from one the device removed, and none is made.
 */
internal fun SafSyncEngine.putMirrorOnlyFolders(safUri: Uri, mirrorDir: File, onDevice: Set<String>, notesFrom: Long?): Int {
    val end = notesFrom ?: return 0
    val had = readDeviceFolders(recordOf(mirrorDir), end)?.takeIf { it.tags != null }?.names ?: return 0
    if (folderTags.ensure(mirrorDir).isEmpty()) return 0
    val changes = recordingDuringSync.get()
    val plan = uploadPlan(mirrorDir, MAX_UPLOAD_ENTRIES) { dir ->
        dir.isDirectory && dir.toRelativeString(mirrorDir).let { path ->
            path !in onDevice && path !in had && shouldWriteBack(path, isDirectory = true) &&
                folderTags.read(dir).isEmpty() && changes?.inFlux(dir, mirrorDir) != true
        }
    }
    if (plan.entries.isEmpty()) return 0
    val directories = mutableMapOf<String, Uri?>("" to resolveDocumentUriImpl(safUri, ""))
    val movedDirectories = mutableMapOf<String, String>()
    val listings = ChildListings()
    var made = 0
    for (dir in plan.entries) {
        val path = dir.toRelativeString(mirrorDir)
        if (deviceDirectoryFor(safUri, mirrorDir, path, onDevice, directories, movedDirectories, listings) != null) made++
    }
    Logger.i(tag, "Put $made of ${plan.entries.size} folder(s) only ${mirrorDir.name} had onto the device folder")
    return made
}

/** Notes that the device holds the folder [dir], in the mirror at [mirrorRoot], as it has just been made there. */
internal fun SafSyncEngine.noteDeviceFolder(mirrorRoot: File, dir: File) {
    val path = dir.relativeToOrNull(mirrorRoot)?.path?.takeIf { it.isNotEmpty() && !it.startsWith("..") } ?: return
    appendFolderLine(recordOf(mirrorRoot), "+\t${escapeRecordPath(path)}\t${folderTags.ensure(dir)}")
}

/** Notes that the device no longer holds the folder at [dir], in the mirror at [mirrorRoot], or any under it. */
internal fun SafSyncEngine.noteDeviceFolderGone(mirrorRoot: File, dir: File) {
    val path = dir.relativeToOrNull(mirrorRoot)?.path?.takeIf { it.isNotEmpty() && !it.startsWith("..") } ?: return
    appendFolderLine(recordOf(mirrorRoot), "-\t${escapeRecordPath(path)}") { tags -> tags.keys.any { isAtOrUnder(it, path) } }
}

/** Notes that the device moved the folder at [from], in the mirror at [mirrorRoot], with what is under it, to [to]. */
internal fun SafSyncEngine.noteDeviceFolderMoved(mirrorRoot: File, from: File, to: File) {
    val old = from.relativeToOrNull(mirrorRoot)?.path?.takeIf { it.isNotEmpty() && !it.startsWith("..") } ?: return
    val new = to.relativeToOrNull(mirrorRoot)?.path?.takeIf { it.isNotEmpty() && !it.startsWith("..") } ?: return
    appendFolderLine(recordOf(mirrorRoot), ">\t${escapeRecordPath(old)}\t${escapeRecordPath(new)}") { tags ->
        tags.keys.any { isAtOrUnder(it, old) }
    }
}
