package com.vscodroid.storage

import android.net.Uri
import com.vscodroid.util.Logger
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.OpenOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import com.vscodroid.storage.SafSyncEngine.Companion.MAX_UPLOAD_ENTRIES
import com.vscodroid.storage.SafSyncEngine.Companion.directoryKeyOf
import com.vscodroid.storage.SafSyncEngine.Companion.escapeRecordPath
import com.vscodroid.storage.SafSyncEngine.Companion.isLink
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
private const val MAX_FOLDER_RECORD_BYTES = 8L * 1024 * 1024

/** Guards the mark's read, rewrite and appends, which the open and the write-back reach from different threads. */
internal val folderRecordLock = Any()

private fun writeAll(channel: SeekableByteChannel, bytes: ByteArray) {
    val buffer = ByteBuffer.wrap(bytes)
    while (buffer.hasRemaining()) {
        channel.write(buffer)
    }
}

private fun readRegularMarkBytes(mark: File, upTo: Long? = null, maxBytes: Long = MAX_FOLDER_RECORD_BYTES): ByteArray? {
    val path = mark.toPath()
    val attrs = try {
        Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
    } catch (_: NoSuchFileException) {
        return null
    }
    if (!attrs.isRegularFile) return null
    val cap = if (upTo == null) maxBytes else minOf(upTo.coerceAtLeast(0L), maxBytes)
    if (upTo == null && attrs.size() > maxBytes) {
        throw IOException("Folder mark exceeds size limit")
    }
    return Files.newByteChannel(
        path,
        setOf<OpenOption>(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS),
    ).use { ch ->
        if (upTo == null && ch.size() > maxBytes) {
            throw IOException("Folder mark exceeds size limit")
        }
        val out = ByteArrayOutputStream(minOf(ch.size(), cap, 64 * 1024L).toInt().coerceAtLeast(0))
        val buf = ByteBuffer.allocate(8192)
        var total = 0L
        while (total < cap) {
            buf.clear()
            val want = minOf(buf.capacity().toLong(), cap - total).toInt()
            buf.limit(want)
            val n = ch.read(buf)
            if (n < 0) break
            out.write(buf.array(), 0, n)
            total += n
        }
        if (upTo == null) {
            buf.clear()
            buf.limit(1)
            if (ch.read(buf) > 0) throw IOException("Folder mark exceeds size limit")
        }
        out.toByteArray()
    }
}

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

/** The text last read from a mark, and what it says: read again for each job, it is parsed once. Guarded by [folderRecordLock]. */
private var lastRead: Pair<String, DeviceFolders?>? = null

private fun foldersIn(text: String): DeviceFolders? {
    lastRead?.let { (read, said) -> if (read == text) return said }
    return parseDeviceFolders(text).also { lastRead = text to it }
}

private fun isAtOrUnder(path: String, folder: String) =
    path.startsWith(folder) && (path.length == folder.length || path[folder.length] == '/')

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
    try {
        val bytes = readRegularMarkBytes(mark, upTo) ?: return@synchronized null
        foldersIn(String(bytes, Charsets.UTF_8))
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
    val bytes = try {
        readRegularMarkBytes(sortedMark(record))
    } catch (_: IOException) {
        null
    } ?: return@synchronized null
    if (foldersIn(String(bytes, Charsets.UTF_8))?.tags == null) return@synchronized null
    (bytes.lastIndexOf('\n'.code.toByte()) + 1).toLong()
}

/**
 * The tag of the listed folder, or null if its name no longer identifies it. A move can still happen
 * between the copy and the record write. Tagging its replacement would tell [putMirrorOnlyFolders]
 * the device had already held it, even if the process ended before its create reached the provider.
 */
internal fun SafSyncEngine.tagListedFolder(dir: File): String? {
    val changes = recordingDuringSync.get()
    // Nor does it where a folder above it is another by now.
    if (changes != null && generateSequence(dir) { it.parentFile }.takeWhile { it != changes.root }.any { above ->
            changes.identityListed(above)?.let { directoryKeyOf(above) != it } == true
        }
    ) return null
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
            val tag = tagListedFolder(dir)?.ifEmpty { null } ?: previous?.get(folder.relativePath).orEmpty()
            append(escapeRecordPath(folder.relativePath)).append('\t').append(tag).append('\n')
        }
        append(FOLDERS_END).append(folders.size).append('\n')
    }
    synchronized(folderRecordLock) {
        val mark = sortedMark(record)
        val markPath = mark.toPath()
        val tmp = File(mark.parentFile, mark.name + SafSyncEngine.PARTIAL_SUFFIX)
        val tmpPath = tmp.toPath()
        try {
            if (Files.isDirectory(markPath, LinkOption.NOFOLLOW_LINKS)) {
                throw IOException("Folder mark path is a directory")
            }
            val notes = notesFrom?.let { from ->
                val bytes = readRegularMarkBytes(mark) ?: return@let ""
                val since = if (from < bytes.size) String(bytes, from.toInt(), bytes.size - from.toInt(), Charsets.UTF_8) else ""
                since.substring(0, since.lastIndexOf('\n') + 1)
            }.orEmpty()
            if (Files.isDirectory(tmpPath, LinkOption.NOFOLLOW_LINKS)) {
                throw IOException("Temporary folder mark path is a directory")
            }
            Files.deleteIfExists(tmpPath)
            Files.newByteChannel(
                tmpPath,
                setOf<OpenOption>(
                    StandardOpenOption.CREATE_NEW,
                    StandardOpenOption.WRITE,
                    LinkOption.NOFOLLOW_LINKS,
                ),
            ).use { ch ->
                writeAll(ch, (text + notes).toByteArray(Charsets.UTF_8))
            }
            if (!tmp.renameTo(mark)) {
                throw IOException("Could not replace the folder mark")
            }
        } catch (e: IOException) {
            if (!Files.isDirectory(tmpPath, LinkOption.NOFOLLOW_LINKS)) {
                runCatching { Files.deleteIfExists(tmpPath) }
            }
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
        val bytes = readRegularMarkBytes(mark) ?: return@synchronized
        val trimmedEnd = (bytes.lastIndexOf('\n'.code.toByte()) + 1).toLong()
        if (trimmedEnd <= 0L) return@synchronized
        val text = String(bytes, 0, trimmedEnd.toInt(), Charsets.UTF_8)
        val parsed = foldersIn(text)?.tags ?: return@synchronized
        val payload = (line + "\n").toByteArray(Charsets.UTF_8)
        if (trimmedEnd + payload.size > MAX_FOLDER_RECORD_BYTES) return@synchronized
        if (text.startsWith(FOLDERS_HEADER + "\n") && (worthNoting == null || worthNoting(parsed))) {
            Files.newByteChannel(
                mark.toPath(),
                setOf<OpenOption>(
                    StandardOpenOption.WRITE,
                    LinkOption.NOFOLLOW_LINKS,
                ),
            ).use { ch ->
                if (ch.size() > trimmedEnd) ch.truncate(trimmedEnd)
                ch.position(trimmedEnd)
                writeAll(ch, payload)
            }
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

/**
 * The names at which [tags], those of the device's folders as the record last held them, have the folder tagged [tag]: two
 * where the device was given a copy of it from the mirror ahead of its rename.
 */
internal fun namesTagged(tags: Map<String, String>?, tag: String): Set<String> =
    if (tag.isEmpty()) emptySet() else tags?.filterValues { it == tag }?.keys.orEmpty()

/**
 * Where the mirror under [root] has each folder that [tags] names, those of the device's folders as the record has them:
 * found by its tag, whatever was heard of it, and null where the mirror has it nowhere.
 */
internal fun SafSyncEngine.whereNow(root: File, tags: Map<String, String>): Map<String, File?> {
    val (there, away) = tags.filterValues { it.isNotEmpty() }.map { it.key to it.value }
        .partition { (path, tag) -> folderTags.read(File(root, path)) == tag }
    val now = HashMap<String, File>()
    val pending = ArrayDeque(if (away.isEmpty()) emptyList() else listOf(root))
    while (pending.isNotEmpty()) for (child in pending.removeFirst().listFiles().orEmpty()) {
        if (!child.isDirectory || isLink(child) || shouldSkip(child.name, isDir = true)) continue
        folderTags.read(child).takeIf { it.isNotEmpty() }?.let { now.putIfAbsent(it, child) }
        pending += child
    }
    return there.associate { (path, _) -> path to File(root, path) } + away.associate { (path, tag) -> path to now[tag] }
}

/**
 * Whether the device's folder at [path], by [tags], is one the mirror under [root] still has, at that name or another. Not
 * looked for where it was heard removed: the whole mirror was read for each folder of a large one deleted.
 */
internal fun SafSyncEngine.holdsOneKept(session: WatchSession, root: File, path: String, tags: Map<String, String>): Boolean =
    tags[path]?.takeUnless { it in session.goneTags }?.let { whereNow(root, mapOf(path to it))[path] } != null

/**
 * Whether the device's folder at [path], by [tags], those of the folders it has, is one the mirror under [root] has at
 * another name by now. Not where the device was given a copy of it ahead of its rename.
 */
internal fun SafSyncEngine.holdsOneFromElsewhere(session: WatchSession, root: File, path: String, tags: Map<String, String>): Boolean =
    !session.aheadCopies.containsKey(File(root, path).absolutePath) &&
        tags[path]?.let { whereNow(root, mapOf(path to it))[path] }.let { it != null && it != File(root, path) }

/**
 * Whether a folder is not to be made on the device for the one at [dir], under the mirror [root], by [tags]: the device has
 * that one at another name, or has one there that the mirror has at another, or has no more, whose removal is still to be
 * dealt with.
 */
internal fun SafSyncEngine.isAtOdds(session: WatchSession, root: File, dir: File, tags: Map<String, String>): Boolean {
    val path = dir.toRelativeString(root)
    val names = namesTagged(tags, folderTags.read(dir))
    if (names.isNotEmpty()) return path !in names
    return holdsOneFromElsewhere(session, root, path, tags) ||
        !tags[path].isNullOrEmpty() && listOf(session.leftStanding, session.aheadCopies).none { it.containsKey(dir.path) }
}

/**
 * Whether what stands at [folder] is a folder, and another than the one of identity [left] that left the name, whose
 * [tag] the record holds: the number of a folder that is gone goes to the next one made, which does not carry it.
 */
internal fun SafSyncEngine.isAnotherFolder(folder: File, left: String, tag: () -> String?): Boolean {
    if (isLink(folder) || !folder.isDirectory) return false
    val here = directoryKeyOf(folder)?.toString() ?: return false
    return here != left || tag()?.takeIf { it.isNotEmpty() }?.let { folderTags.read(folder) != it } == true
}

/** The mirror, of those this engine has open, that holds [path]; null for a path outside them. */
private fun SafSyncEngine.mirrorRootOf(path: String): File? =
    mirrorGenerations.keys.firstOrNull { path.startsWith(it + File.separator) }?.let(::File)

/**
 * Takes what the record holds under [from], its rows and those of the folders the device holds, to [to], where the
 * rename of that folder has landed on the device. False where the rows could not be rewritten: they stay under [from],
 * and the folders with them.
 */
internal fun SafSyncEngine.moveRecordedUnder(
    from: File,
    to: File,
    directory: Boolean = Files.isDirectory(to.toPath(), LinkOption.NOFOLLOW_LINKS),
): Boolean {
    if (!renameRecordRowsUnder(from.absolutePath, to.absolutePath)) return false
    if (directory) mirrorRootOf(from.absolutePath)?.let { noteDeviceFolderMoved(it, from, to) }
    return true
}

/**
 * Makes on the device each folder only the mirror holds that it never had: made in the editor while nothing could tell
 * the device, as when the process ended before the create was sent. [uploadMirrorOnlyDocuments] makes a folder only for
 * a file that goes into it, so one with nothing in it reached the device only when a file was put there.
 *
 * Only over a mark of the device's folders that this build wrote whole, as the listing left it ([notesFrom], from
 * [folderLogEnd]), and only a folder that the listing does not hold ([onDevice]) and that carries no tag: every folder the
 * device ever held was tagged ([FolderTags]), so one another app removed is not made again, and neither is one whose removal
 * or rename the open decides ([ChangesDuringOpen.inFlux]). Where the filesystem keeps no tag, for any folder or for one
 * that the mark names without, nothing tells a folder made since from one the device removed, and none is made.
 */
internal fun SafSyncEngine.putMirrorOnlyFolders(safUri: Uri, mirrorDir: File, onDevice: Set<String>, notesFrom: Long?): Int {
    val end = notesFrom ?: return 0
    val had = readDeviceFolders(recordOf(mirrorDir), end)?.tags ?: return 0
    if (folderTags.ensure(mirrorDir).isEmpty()) return 0
    val changes = recordingDuringSync.get()
    val plan = uploadPlan(mirrorDir, MAX_UPLOAD_ENTRIES) { dir ->
        dir.isDirectory && dir.toRelativeString(mirrorDir).let { path ->
            path !in onDevice && shouldWriteBack(path, isDirectory = true) &&
                folderTags.read(dir).isEmpty() && changes?.inFlux(dir, mirrorDir) != true &&
                (had[path] != "" || folderTags.ensure(dir).isNotEmpty())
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

/**
 * Notes that the device holds the folder [dir], in the mirror at [mirrorRoot], as it has just been made there, by its
 * [tag]: empty where the one standing in the mirror is another than the device's was made for.
 */
internal fun SafSyncEngine.noteDeviceFolder(mirrorRoot: File, dir: File, tag: String) {
    val path = dir.relativeToOrNull(mirrorRoot)?.path?.takeIf { it.isNotEmpty() && !it.startsWith("..") } ?: return
    val copied = directoryKeyOf(dir)?.toString()
    if (copied != null && folderTags.read(dir) == tag) writeBackSession.get()?.tagOf?.put(copied, tag)
    appendFolderLine(recordOf(mirrorRoot), "+\t${escapeRecordPath(path)}\t$tag") { tags ->
        // Its tag stands at another name already: the device has the folder there, and a copy of it here from now.
        if (tag.isNotEmpty() && copied != null && tags.any { it.value == tag && it.key != path }) {
            writeBackSession.get()?.aheadCopies?.put(dir.absolutePath, tag to copied)
        }
        true
    }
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
