package com.vscodroid.storage

import android.os.FileObserver
import com.vscodroid.util.Logger
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.StandardOpenOption
import java.util.Base64
import java.util.TreeMap
import java.util.TreeSet
import com.vscodroid.storage.SafSyncEngine.ChangesDuringOpen
import com.vscodroid.storage.SafSyncEngine.Companion.DELETES_PENDING_FILE
import com.vscodroid.storage.SafSyncEngine.Companion.DELETE_JOURNAL_COMPACT_BYTES
import com.vscodroid.storage.SafSyncEngine.Companion.IN_ISDIR
import com.vscodroid.storage.SafSyncEngine.Companion.MAX_DELETE_TRIES
import com.vscodroid.storage.SafSyncEngine.Companion.PARTIAL_SUFFIX
import com.vscodroid.storage.SafSyncEngine.Companion.RECORD_HEADER
import com.vscodroid.storage.SafSyncEngine.Companion.SYNCED_RECORD_SUFFIX
import com.vscodroid.storage.SafSyncEngine.Companion.WATCH_MARK_DIR
import com.vscodroid.storage.SafSyncEngine.Companion.deleteJournalLock
import com.vscodroid.storage.SafSyncEngine.Companion.directoryKeyOf
import com.vscodroid.storage.SafSyncEngine.Companion.escapeRecordPath
import com.vscodroid.storage.SafSyncEngine.Companion.isLink
import com.vscodroid.storage.SafSyncEngine.Companion.nothingAt
import com.vscodroid.storage.SafSyncEngine.Companion.shouldWriteBack
import com.vscodroid.storage.SafSyncEngine.Companion.splitRecordLine
import com.vscodroid.storage.SafSyncEngine.Companion.unescapeRecordPath

// Pending-delete journal helpers for [SafSyncEngine]: the removals the person made in a mirror, kept on disk until
// the device folder has them. Until a removal reached the device it lived only in memory, in the write-back queue,
// a folder's departure window or an open's recording, and a process that died first, or a close that dropped it,
// left the next open nothing to tell it by: the open copied the device's document back into the editor.

/**
 * A removal of [path] seen at [seenAt] ([SafSyncEngine.wallClock]) that the device folder may not have, with the
 * identity of what was removed ([key]) and how many opens have offered it ([tries]). A directory's identity is its
 * file key as text; a file's is the copy the device held as this engine last read or wrote it ([deviceCopy]), or
 * null where the engine held no digest of it. [movedTo] is where a directory went by a rename whose two halves were
 * heard, or that an open found ([noteMoved]).
 */
internal data class PendingDelete(
    val path: String,
    val isDirectory: Boolean,
    val seenAt: Long,
    val tries: Int,
    val key: String?,
    val movedTo: String? = null,
)

internal fun SafSyncEngine.deleteJournal(): File = File(context.filesDir, DELETES_PENDING_FILE)

/**
 * The device's copy a file's removal carries in [PendingDelete.key] ([noteDeletePending]): its SHA-256 and length, or
 * null where the key holds none this build can read. A folder's key, a file key such as `(dev=fd00,ino=12)`, never
 * reads as one.
 */
internal fun PendingDelete.deviceCopy(): Pair<ByteArray, Long>? {
    val text = key ?: return null
    val digest = try {
        Base64.getDecoder().decode(text.substringBefore(':'))
    } catch (e: IllegalArgumentException) {
        return null
    }
    val length = text.substringAfter(':', "").toLongOrNull() ?: return null
    return if (digest.size == 32) digest to length else null
}

/** The append stream of the journal, for the path it was opened on, and the bytes in that file; guarded by [deleteJournalLock]. */
private var appender: FileOutputStream? = null
private var appenderPath: String? = null
private var journalBytes = 0L

/** The size past which a cleared removal rewrites the journal without its finished lines; guarded by [deleteJournalLock]. */
private var compactAbove = DELETE_JOURNAL_COMPACT_BYTES

/** Numbers the departures of directories from their paths ([leftPath]), and the last at each; guarded by [deleteJournalLock]. */
private var departures = 0L
private val lastDeparture = HashMap<String, Long>()

/**
 * Held by whatever replaces the journal ([rewriteDeleteJournal]) or reads all of it, for the whole of the read, and
 * by nothing that only adds a line. A rewrite read and wrote the journal under [deleteJournalLock], on the watcher's
 * thread too: a burst of removals made the journal long, each rewrite held that thread for longer (0.7 s for 1.7 MB on
 * an emulator), and the kernel's queue of events, which overflows in silence, filled behind it.
 */
private val deleteJournalRewriteLock = Any()

/**
 * Writes that the person removed [file] from its mirror, before anything is sent ([PendingDelete]). [key] is a
 * directory's identity ([SafSyncEngine.directoryKeyOf]), which tells a folder removed from one renamed when an open
 * reads the line ([feedPendingDeletes]). A file goes with the copy the device held as this engine last read or wrote
 * it ([SafSyncEngine.deviceSeen]), so an open after a death still has bytes to compare where the record has no row
 * for that copy, as for a file new in an open that died, or only an older one. One write to a stream kept open, and
 * never a rewrite of the journal, because the watcher's thread does this for every removal it hears and a slow one
 * lets the kernel's queue of events overflow. Answers, for a directory, the number of its departure ([leftPath]).
 */
internal fun SafSyncEngine.noteDeletePending(file: File, isDirectory: Boolean, key: Any?): Long? {
    val identity = if (isDirectory) key?.toString() else deviceSeen[file.absolutePath]?.let { seen ->
        seen.sha256?.let { deviceCopyKey(it, seen.length) }
    }
    // Numbered with the line, so that a rename landing meanwhile never clears it ([clearDeletePending]).
    return synchronized(deleteJournalLock) {
        appendDeleteLine(addLine(PendingDelete(file.absolutePath, isDirectory, wallClock(), 0, identity)))
        if (isDirectory) leftPath(file.absolutePath) else null
    }
}

/** Numbers a departure of a directory from [path], told of or taken to have happened. */
internal fun SafSyncEngine.leftPath(path: String): Long = synchronized(deleteJournalLock) {
    (++departures).also { lastDeparture[path] = it }
}

/** Whether a directory left [path] since the departure numbered [departure]. */
internal fun SafSyncEngine.leftSince(path: String, departure: Long): Boolean =
    synchronized(deleteJournalLock) { (lastDeparture[path] ?: 0L) > departure }

/**
 * Writes that the directory of identity [key] went from [from] to [to], a rename whose two halves were heard or that
 * the engine queued, so that an open that finds the directory still at [to] sends the rename, which no unchanged file
 * need then prove ([renamesPending]): without this, a folder renamed whose every file was then changed was kept on the
 * device under both names. One line appended, as [noteDeletePending] writes.
 */
internal fun SafSyncEngine.noteMoved(from: File, to: File, key: Any) {
    appendDeleteLine(movedLine(from.absolutePath, to.absolutePath, key.toString(), wallClock()))
}

/** [noteIfRemoval] for what an open or a switch recorded, and the rename it heard whole ([ChangesDuringOpen.Recorded.movedFrom]). */
internal fun SafSyncEngine.noteRecorded(recorded: ChangesDuringOpen.Recorded, mirrorRoot: File) {
    // Not a departure the open made itself.
    if (!recorded.own) recorded.departure = noteIfRemoval(recorded.event, recorded.file, mirrorRoot) { recorded.identity }
    val from = recorded.movedFrom ?: return
    if (shouldWriteBack(recorded.file.toRelativeString(mirrorRoot), isDirectory = true)) {
        noteMoved(from, recorded.file, checkNotNull(recorded.identity))
    }
}

/**
 * Where the folder of [line], one of [lines] in the order last written, went by the renames written down since
 * ([noteMoved]): its own, and then those of it or of a folder above it. Null where none was written, or where the
 * folder was removed from there since.
 */
internal fun heardDestination(line: PendingDelete, lines: List<PendingDelete>): String? {
    var at = line.movedTo ?: return null
    for (later in lines.subList(lines.indexOf(line) + 1, lines.size)) {
        if (!later.isDirectory) continue
        at = when {
            at == later.path -> later.movedTo?.takeIf { later.key == line.key } ?: return null
            at.startsWith(later.path + File.separator) -> later.movedTo?.let { it + at.removePrefix(later.path) } ?: return null
            else -> at
        }
    }
    return at
}

/** The key of a file's removal that carries the device's copy ([PendingDelete.deviceCopy]). */
private fun deviceCopyKey(sha256: ByteArray, length: Long): String = Base64.getEncoder().encodeToString(sha256) + ":" + length

/**
 * [noteDeletePending] for a removal the watcher or a recording heard, [event] on [file] under [mirrorRoot]: a delete
 * or a move away of what the write-back sends, and nothing else, for which it answers null.
 */
internal fun SafSyncEngine.noteIfRemoval(event: Int, file: File, mirrorRoot: File, key: () -> Any?): Long? {
    val type = event and FileObserver.ALL_EVENTS
    if (type != FileObserver.DELETE && type != FileObserver.MOVED_FROM) return null
    val isDirectory = (event and IN_ISDIR) != 0
    if (!shouldWriteBack(file.toRelativeString(mirrorRoot), isDirectory)) return null
    return noteDeletePending(file, isDirectory, if (isDirectory) key() else null)
}

/**
 * Writes down the removals [mirror] may have lost while events of it were dropped ([EventQueueProbe]): each file the
 * record names whose copy is gone from a folder still where the record names it, or from one gone from the mirror
 * altogether, and the highest of the folders the record names that are gone from their names. Which folder the record
 * names where is read from the folder's [mark] ([WatchMark.folders]), which an open makes once its record names what the
 * device holds ([markWatch]), less the paths the mark says the record names for another reason ([readMark]). Read
 * without them, a removal already sent, a copy the open took away itself and a row an incomplete listing carried were
 * all sent again, and a file another app had put back with the same bytes was deleted. A file's line carries no copy of
 * its own, so the next open weighs the device's document against the record's row, the copy the device last had from
 * this engine, and keeps a document changed since ([feedPendingDeletes]). A file in a folder that left its name is not
 * written down while the mirror holds that folder at another: it may have been renamed, and its files sent as deletes
 * would leave the device the folder's `.git`, which nothing writes back, without the files beside it. Such a folder is
 * written down as itself, which the next open sends as a rename where a file proves it ([renamesPending]). A path
 * already pending keeps its line, and a folder in [renaming], whose rename a rescan is sending, gets none.
 */
internal fun SafSyncEngine.journalLostRemovals(mirror: File, mark: File?, renaming: Collection<String> = emptyList()) {
    if (mark == null || !writeLostRemovals(mirror, mark, renaming)) {
        Logger.w(tag, "Not writing down what ${mirror.name} may have lost: nothing marks its record as complete")
    }
}

/** [journalLostRemovals] from [mark]; false where it cannot be read. */
private fun SafSyncEngine.writeLostRemovals(mirror: File, mark: File, renaming: Collection<String>): Boolean {
    try {
        // Read before the mark: a removal or rename that lands meanwhile is marked done before its line is cleared, so
        // one of the two holds it.
        val pending = synchronized(deleteJournalRewriteLock) {
            readDeleteJournal(synchronized(deleteJournalLock) { deleteJournal().length() })
        }
        val read = readMark(mark) ?: return false
        // A copy gone or replaced whole says nothing of what the person removed: taken away from outside the editor, it
        // would take the device folder with it.
        if (read.folders[""] != directoryKeyOf(mirror)?.toString()) {
            Logger.w(tag, "Not writing down what ${mirror.name} may have lost: it is not the copy its mark names")
            return true
        }
        val excluded = read.excluded
        // The files the record names, and those the open that made the mark fetched or sent before its record took
        // them, each with the copy the mark carries of it ([markFetched]).
        val named = LinkedHashMap<String, String?>()
        val lines = readSyncedRecord(File(mirror.path + SYNCED_RECORD_SUFFIX))?.takeIf { it.firstOrNull() == RECORD_HEADER }
        lines?.drop(1)?.forEach { named[unescapeRecordPath(splitRecordLine(it).first.substringBefore('\t'))] = null }
        named.putAll(read.fetched)
        if (lines == null && read.fetched.isEmpty()) {
            Logger.w(tag, "Cannot tell what ${mirror.name} lost while its events were dropped: no readable record")
            return true
        }
        val inPlace = HashSet<String>()
        val departed = ArrayList<Pair<File, String>>()
        for ((relative, identity) in read.folders) {
            val dir = if (relative.isEmpty()) mirror else File(mirror, relative)
            if (directoryKeyOf(dir)?.toString() == identity) inPlace += dir.absolutePath else departed += dir to identity
        }
        // The folders pending as renamed, whose renames the device does not have.
        val renamed = pending.values.filter {
            it.isDirectory && it.key != null && it.path.startsWith(mirror.absolutePath + File.separator) &&
                directoryKeyOf(File(it.path))?.toString() != it.key
        }
        val identities = departed.mapTo(HashSet<Any>()) { it.second }.apply { renamed.forEach { add(checkNotNull(it.key)) } }
        val elsewhere = directoriesWith(mirror, identities) { it.toString() }.keys
        // Of those, the ones the mirror holds nowhere were removed, not renamed, and what the record names in them goes as
        // in a directory in place: left out, a folder removed and made again (`rm -r d; mkdir d`) was written down as the
        // folder alone, which the next open lets go where something stands, and its files came back from the device.
        val removed = departed.filter { it.second !in elsewhere }.mapTo(HashSet()) { it.first.absolutePath }
        // What is under a folder whose rename a rescan is sending is that rescan's to write down, under its new name; and
        // what is under a folder pending as renamed goes with that rename, whose old name the record still gives it: read
        // as removed where another folder stands there, it was deleted from the device ahead of the rename.
        fun under(path: String, folders: Collection<String>) = folders.any { path.startsWith(it + File.separator) }
        fun sending(path: String) = path in renaming || under(path, renaming)
        val renamedPending = renamed.filter { checkNotNull(it.key) in elsewhere }.map { it.path }
        var written = 0
        for ((relative, copy) in named) {
            val file = File(mirror, relative)
            val parent = file.parentFile?.absolutePath
            if (relative.isEmpty() || relative in excluded || (parent !in inPlace && parent !in removed) ||
                file.absolutePath in pending || !shouldWriteBack(relative, isDirectory = false) || !nothingAt(file) ||
                sending(file.absolutePath) || under(file.absolutePath, renamedPending)
            ) continue
            appendDeleteLine(addLine(PendingDelete(file.absolutePath, false, wallClock(), 0, copy)))
            written++
        }
        // A directory goes as the highest gone; what it held is written down above. Where something stands at its name
        // now, only as the rename it may be, being elsewhere: the next open lets a delete go there, and sends a rename
        // ([renamesPending]).
        for ((dir, identity) in departed) {
            val relative = dir.toRelativeString(mirror)
            if (relative.isEmpty() || relative.startsWith("..") || relative in excluded || dir.absolutePath in pending ||
                !nothingAt(dir) && identity !in elsewhere ||
                departed.any { (above, _) -> dir.path.startsWith(above.path + File.separator) && nothingAt(above) } ||
                sending(dir.absolutePath) || !shouldWriteBack(relative, isDirectory = true)
            ) continue
            appendDeleteLine(addLine(PendingDelete(dir.absolutePath, true, wallClock(), 0, identity)))
            written++
        }
        if (written > 0) Logger.i(tag, "Wrote down $written removals ${mirror.name} may have lost with its events")
    } catch (e: Exception) {
        Logger.w(tag, "Could not write down what ${mirror.name} may have lost: ${e.javaClass.simpleName}")
    }
    return true
}

private fun SafSyncEngine.watchMarks(): File = File(context.filesDir, WATCH_MARK_DIR)

/**
 * Leaves a mark on disk that [mirror] is watched, as an open of it begins ([markOpening]) and anew once its record names
 * what the device holds, and answers it, or null where it cannot be written. Named for this process
 * ([SafSyncEngine.processToken]), it goes from the open to the watcher, through a switch and back, and the end of the
 * last takes it away ([SafSyncEngine.EndedWatch]). One another process left says it died with events of the folder never
 * written down: still in the kernel's queue, lost from it, or in a probe that had not come back ([settleLeftMarks]).
 *
 * Its lines, in the order things happened: `A` a row whose copy was already gone ([absent]), `W` a directory watched by
 * identity ([watched], and each one watched since), `N` a file the open fetched or sent ([markFetched]), `D` a removal
 * the device has dealt with ([markDone]) or a move the open makes itself ([markOwnMove]), and `L` a path the record names
 * again ([markListed]). The `A` lines go first: a death while the mark is written leaves it naming no directory to infer
 * from, rather than a row it should have passed over.
 */
internal fun SafSyncEngine.markWatch(mirror: File, watched: Map<Any, File>, absent: List<String>): File? {
    var made: File? = null
    return try {
        File.createTempFile("${mirror.name}.$processToken.", "", watchMarks().apply { mkdirs() }).also { mark ->
            made = mark
            mark.writeText((absent.map { "A\t${escapeRecordPath(it)}" } + watchLines(mirror, watched)).joinToString("") { "$it\n" })
        }
    } catch (e: IOException) {
        made?.delete()
        Logger.w(tag, "Could not mark ${mirror.name} as watched: ${e.javaClass.simpleName}")
        null
    }
}

/**
 * Marks that an open of [mirrorDir] begins, recording [changes], for a process that ends before the open writes its
 * record and with it the mark that takes this one's place: what the record on disk names that the copy already lacks,
 * and the directories watched. What is gone from the copy at the next open was taken while this one ran, its events in
 * the kernel's queue or lost from it when the process ended; what the open fetches or sends it marks as it comes
 * ([markFetched]), and its own moves of copies the device holds ([markOwnMove]).
 */
internal fun SafSyncEngine.markOpening(changes: ChangesDuringOpen, mirrorDir: File) {
    val lines = readSyncedRecord(File(mirrorDir.path + SYNCED_RECORD_SUFFIX))?.takeIf { it.firstOrNull() == RECORD_HEADER }
    changes.adoptMark { markWatch(mirrorDir, changes.markedDirectories(), absentCopies(mirrorDir, lines?.drop(1).orEmpty())) }
}

/** Writes into the mark of [changes]' open that it fetched or sent [relativePath], with the copy the device then held. */
internal fun SafSyncEngine.markFetched(changes: ChangesDuringOpen, relativePath: String, sha256: ByteArray, length: Long) {
    appendMark(changes.mark, listOf("N\t${escapeRecordPath(relativePath)}\t${deviceCopyKey(sha256, length)}"))
}

/** Writes into the mark of [changes]' open that it is moving [file] from its name itself ([SafSyncEngine.asOwnMove]). */
internal fun SafSyncEngine.markOwnMove(changes: ChangesDuringOpen, file: File) {
    val root = changes.root ?: return
    markPath(root, file.absolutePath)?.takeIf { it.isNotEmpty() }?.let { appendMark(changes.mark, listOf("D\t$it")) }
}

/** The lines of a mark of [mirror] for the directories in [watched], by identity. */
internal fun watchLines(mirror: File, watched: Map<Any, File>): List<String> =
    watched.mapNotNull { (identity, dir) -> markPath(mirror, dir.absolutePath)?.let { "W\t$identity\t$it" } }

/** [path] as a mark of [mirror] spells it, empty for the mirror itself, or null for a path outside it. */
private fun markPath(mirror: File, path: String): String? {
    val root = mirror.absolutePath
    return when {
        path == root -> ""
        path.startsWith(root + File.separator) -> escapeRecordPath(path.removePrefix(root + File.separator))
        else -> null
    }
}

/**
 * Adds [lines] to [mark], which is never made here: a mark the end of its watch took away has nothing left to tell,
 * and made again it would outlive that watch. False where the write failed.
 */
internal fun SafSyncEngine.appendMark(mark: File?, lines: List<String>): Boolean {
    if (mark == null || lines.isEmpty()) return true
    return try {
        Files.newOutputStream(mark.toPath(), StandardOpenOption.APPEND).use { out ->
            out.write(lines.joinToString("") { "$it\n" }.toByteArray(Charsets.UTF_8))
        }
        true
    } catch (_: NoSuchFileException) {
        true
    } catch (e: IOException) {
        Logger.w(tag, "Could not add to the mark of a watched folder: ${e.javaClass.simpleName}")
        false
    }
}

/**
 * Writes into the mark of the folder [session] watches that the removals of [paths] are done with, sent or declined.
 * The record keeps a removed file's row until the next open, so without it a death before the mark went sent the
 * removal again, and deleted a file another app had put back with the same bytes. False where it could not be written,
 * and then the journal's line stays for the next open, which weighs it against the device as it stands then.
 */
internal fun SafSyncEngine.markDone(session: WatchSession, vararg paths: String): Boolean =
    session.root?.let { root -> appendMark(session.mark, paths.mapNotNull { path -> markPath(root, path)?.takeIf { it.isNotEmpty() }?.let { "D\t$it" } }) } ?: true

/** Writes into the mark of the watch of [mirrorRoot] that the record names [paths] again, and what is under each. */
internal fun SafSyncEngine.markListed(mirrorRoot: String, paths: Collection<String>) {
    val session = writeBackSession.get()?.takeIf { it.root?.absolutePath == mirrorRoot } ?: return
    val root = session.root ?: return
    appendMark(session.mark, paths.mapNotNull { path -> markPath(root, path)?.takeIf { it.isNotEmpty() }?.let { "L\t$it" } })
}

/**
 * Writes into the mark of the watch of [mirrorRoot] that the device holds the directory [dir] of the mirror, after a
 * create or a rename of it landed: a removal marked done there before ([markDone]) was of another time, and left
 * standing, the removal of the one there now went unread.
 */
internal fun SafSyncEngine.markHeld(mirrorRoot: File, dir: File) {
    val session = writeBackSession.get()?.takeIf { it.root?.absolutePath == mirrorRoot.absolutePath } ?: return
    val root = session.root ?: return
    if (isLink(dir) || !dir.isDirectory) return
    val identity = directoryKeyOf(dir) ?: return
    appendMark(session.mark, watchLines(root, mapOf(identity to dir)))
}

/**
 * What a mark of a watched folder says ([readMark]): the folder the record names at each path under the mirror, itself
 * the empty path, by identity as text ([folders]); the paths the record names for another reason than a copy the person
 * removed ([excluded]): a row whose copy was already gone, and a removal the device has dealt with, until the record
 * names the path again; of those, the removals the device has dealt with alone ([done]); and the files the open that
 * made it fetched or sent before its record took them, each with the copy the device then held ([fetched]).
 */
internal class WatchMark(
    val folders: Map<String, String>,
    val excluded: Set<String>,
    val done: Set<String>,
    val fetched: Map<String, String>,
)

/**
 * Reads [mark]; null where it cannot be read. A last line a death cut off is left out. The folder the record names at a
 * path is the first watched there, and not one a rename has brought since whose rows have not moved with it, until the
 * device has dealt with what was there, as with the departure a rename leaves once it lands; from then on it is the
 * folder watched there.
 */
internal fun readMark(mark: File): WatchMark? {
    val text = try {
        mark.readText()
    } catch (e: IOException) {
        return null
    }
    // Where each watched folder is, and which is at each path, as the watches last saw them.
    val where = HashMap<String, String>()
    val now = TreeMap<String, String>()
    val folders = TreeMap<String, String>()
    val excluded = TreeSet<String>()
    val done = TreeSet<String>()
    val fetched = LinkedHashMap<String, String>()
    for (line in text.split('\n').dropLast(1)) {
        val fields = line.split('\t')
        val path = unescapeRecordPath(fields.last())
        when {
            fields[0] == "N" && fields.size == 3 -> fetched[unescapeRecordPath(fields[1])] = fields[2]
            fields[0] == "W" && fields.size == 3 -> {
                where.remove(fields[1])?.let(now::remove)
                now.put(path, fields[1])?.let(where::remove)
                where[fields[1]] = path
                folders.putIfAbsent(path, fields[1])
                excluded.remove(path)
                done.remove(path)
            }
            fields[0] == "A" && fields.size == 2 -> excluded += path
            fields[0] == "D" && fields.size == 2 -> {
                excluded += path
                done += path
                // The record now names the folders watched there and under it.
                folders.remove(path)
                folders.subMap("$path/", "${path}0").clear()
                now[path]?.let { folders[path] = it }
                folders.putAll(now.subMap("$path/", "${path}0"))
            }
            fields[0] == "L" && fields.size == 2 -> {
                for (paths in listOf(excluded, done)) {
                    paths.remove(path)
                    paths.subSet("$path/", "${path}0").clear()
                }
            }
        }
    }
    return WatchMark(folders, excluded, done, fetched)
}

/**
 * Before an open of [mirror] reads the journal: each mark another process left of it ([markWatch]) is a process that
 * died while the folder was watched, so whatever its events were, what the copy no longer holds is written down
 * ([journalLostRemovals]) and the mark goes. A mark of this process belongs to a watch still running or settling,
 * which takes it away itself.
 */
internal fun SafSyncEngine.settleLeftMarks(mirror: File) {
    for (mark in watchMarks().listFiles { file -> file.name.startsWith("${mirror.name}.") }.orEmpty()) {
        if (mark.name.removePrefix("${mirror.name}.").substringBefore('.') == processToken) continue
        Logger.w(tag, "${mirror.name} was watched when the app's process ended; writing down what its copy no longer holds")
        if (!writeLostRemovals(mirror, mark, emptyList())) Logger.w(tag, "Could not read a mark of ${mirror.name}")
        mark.delete()
    }
}

/** Drops the marks of a [mirror] that is going away, which a copy made at its path again never had ([markWatch]). */
internal fun SafSyncEngine.dropWatchMarks(mirror: File) {
    watchMarks().listFiles { file -> file.name.startsWith("${mirror.name}.") }?.forEach { it.delete() }
}

/**
 * Writes that the removal of [path] is done with: sent, declined, or no longer wanted, once [done] has said so too.
 * Neither where a directory left the path since the departure numbered [departure] ([leftPath]), whose line stands
 * there now. Past [compactAbove] the journal is then rewritten without its finished lines, on this thread, which is the
 * write-back's; the watcher's thread passes [rewrite] false and only appends.
 */
internal fun SafSyncEngine.clearDeletePending(
    path: String, rewrite: Boolean = true, departure: Long = Long.MAX_VALUE, done: () -> Boolean = { true },
) {
    // Under the lock departures are numbered under, so that one heard meanwhile is neither marked done nor cleared.
    val grown = synchronized(deleteJournalLock) {
        if (leftSince(path, departure) || !done()) return
        appendDeleteLine("R\t${escapeRecordPath(path)}\t.")
    }
    if (!grown || !rewrite) return
    try {
        rewriteDeleteJournal { it.values }
    } catch (e: Exception) {
        Logger.w(tag, "Could not rewrite the pending-delete journal: ${e.message}")
    }
}

/**
 * One line, each written after a line break of its own and ended with a field holding a dot, so a line a death cut
 * short is told by its missing end and never runs into the next.
 */
private fun addLine(entry: PendingDelete): String = listOf(
    "A", escapeRecordPath(entry.path), if (entry.isDirectory) "D" else "F", entry.seenAt.toString(),
    entry.tries.toString(), entry.key?.let(::escapeRecordPath) ?: "", ".",
).joinToString("\t")

/** A rename's line ([noteMoved]), read onto the removal of [from] it completes, or as one where none stands. */
private fun movedLine(from: String, to: String, key: String, at: Long): String = listOf(
    "M", escapeRecordPath(from), escapeRecordPath(to), escapeRecordPath(key), at.toString(), ".",
).joinToString("\t")

/** [entry]'s lines as a rewrite writes them. */
private fun linesOf(entry: PendingDelete): String {
    val moved = entry.movedTo ?: return addLine(entry)
    return addLine(entry) + "\n" + movedLine(entry.path, moved, checkNotNull(entry.key), entry.seenAt)
}

/** Adds [line] to the journal, and answers whether the journal has grown past [compactAbove]. */
private fun SafSyncEngine.appendDeleteLine(line: String): Boolean = synchronized(deleteJournalLock) {
    try {
        val journal = deleteJournal()
        val out = appender?.takeIf { appenderPath == journal.path && journal.isFile } ?: run {
            closeAppender()
            FileOutputStream(journal, true).also {
                appender = it
                appenderPath = journal.path
                journalBytes = journal.length()
            }
        }
        val bytes = "\n$line".toByteArray(Charsets.UTF_8)
        out.write(bytes)
        journalBytes += bytes.size
        journalBytes > compactAbove
    } catch (e: Exception) {
        closeAppender()
        Logger.w(tag, "Could not write the pending-delete journal: ${e.message}")
        false
    }
}

private fun closeAppender() {
    runCatching { appender?.close() }
    appender = null
    appenderPath = null
}

/**
 * The pending removals in the first [upTo] bytes of the journal, in the order last written, the last line for a path
 * deciding it. Caller holds [deleteJournalLock] or [deleteJournalRewriteLock].
 */
internal fun SafSyncEngine.readDeleteJournal(upTo: Long = Long.MAX_VALUE): LinkedHashMap<String, PendingDelete> {
    val entries = LinkedHashMap<String, PendingDelete>()
    val journal = deleteJournal()
    if (!journal.isFile) return entries
    val text = RandomAccessFile(journal, "r").use { file ->
        ByteArray(minOf(upTo, file.length()).toInt()).also { file.readFully(it) }.toString(Charsets.UTF_8)
    }
    for (line in text.split('\n')) {
        val fields = line.split('\t')
        if (fields.last() != ".") continue
        if (fields[0] == "R" && fields.size == 3) {
            entries.remove(unescapeRecordPath(fields[1]))
        } else if (fields[0] == "M" && fields.size == 6) {
            val at = fields[4].toLongOrNull() ?: continue
            val path = unescapeRecordPath(fields[1])
            val key = unescapeRecordPath(fields[3])
            val removal = entries.remove(path)?.takeIf { it.isDirectory && it.key == key }
            entries[path] = PendingDelete(
                path, true, removal?.seenAt ?: at, removal?.tries ?: 0, key, unescapeRecordPath(fields[2]),
            )
        } else if (fields[0] == "A" && fields.size == 7 && (fields[2] == "F" || fields[2] == "D")) {
            val seenAt = fields[3].toLongOrNull() ?: continue
            val tries = fields[4].toIntOrNull() ?: continue
            val path = unescapeRecordPath(fields[1])
            entries.remove(path)
            entries[path] = PendingDelete(
                path, fields[2] == "D", seenAt, tries, fields[5].takeIf { it.isNotEmpty() }?.let(::unescapeRecordPath),
            )
        }
    }
    return entries
}

/**
 * Replaces the journal with what [change] keeps of the removals it held when the rewrite began, in one step, as
 * [SafSyncEngine.rewriteJournal] does for the upload journal, or leaves it as it is where [change] answers null.
 *
 * Read and written under [deleteJournalRewriteLock] alone, so a removal heard meanwhile is written down at once:
 * [deleteJournalLock] is taken to measure the journal first, and at the end to put what was written since after what
 * [change] kept, where a later line for a path decides it, and to swap the files.
 */
private fun SafSyncEngine.rewriteDeleteJournal(change: (LinkedHashMap<String, PendingDelete>) -> Collection<PendingDelete>?) {
    synchronized(deleteJournalRewriteLock) {
        val journal = deleteJournal()
        val start = synchronized(deleteJournalLock) { journal.length() }
        val kept = change(readDeleteJournal(start)) ?: return
        val tmp = File(journal.parentFile, journal.name + PARTIAL_SUFFIX)
        tmp.writeText(kept.joinToString("") { "\n" + linesOf(it) }, Charsets.UTF_8)
        synchronized(deleteJournalLock) {
            val end = journal.length()
            if (end > start) {
                val since = ByteArray((end - start).toInt())
                RandomAccessFile(journal, "r").use {
                    it.seek(start)
                    it.readFully(since)
                }
                FileOutputStream(tmp, true).use { it.write(since) }
            }
            closeAppender()
            if (tmp.length() == 0L) {
                tmp.delete()
                journal.delete()
            } else if (!tmp.renameTo(journal)) {
                tmp.delete()
                throw IOException("Could not replace the pending-delete journal")
            }
            // Twice what is still pending, so a journal of many removals not yet sent is not rewritten at every line.
            compactAbove = maxOf(DELETE_JOURNAL_COMPACT_BYTES, 2 * journal.length())
        }
    }
}

/**
 * Drops the pending removals under [mirrorRoot] that [which] picks. All of them when the mirror itself is going away:
 * the path is the one the same folder gets again when it is granted again, and a removal kept from before would be
 * offered to a copy that never had it ([SafSyncEngine.clearUploadsUnder] gives the whole of that reasoning).
 */
internal fun SafSyncEngine.clearDeletesUnder(mirrorRoot: File, which: (PendingDelete) -> Boolean = { true }) {
    val prefix = mirrorRoot.absolutePath + File.separator
    try {
        rewriteDeleteJournal { entries ->
            entries.values.filterNot { it.path.startsWith(prefix) && which(it) }.takeIf { it.size < entries.size }
        }
    } catch (e: Exception) {
        Logger.w(tag, "Could not clear the pending deletes under ${mirrorRoot.name}: ${e.message}")
    }
}

/**
 * Hands the open the removals pending under [mirrorDir] that still stand ([ChangesDuringOpen.removedEarlier]), so
 * phase 2 leaves each document on the device unread, as a removal recorded while the open runs, and the replay sends
 * its delete through the same checks of the device's bytes as any: against the copy a file's line carried, which is
 * at least as new as the one the record's row names, or else against the row's.
 *
 * What the journal says is checked against what the open now sees, and a line that no longer holds is let go:
 * - something stands at the path again, which the person put there or the open will;
 * - a complete listing of the device has no document there, which is a removal the device has, or a name the open's
 *   own work took from the mirror; one the listing did not reach is left as it is, for an open that reads it;
 * - the document there is of the other kind;
 * - no record could be read and its line carries no copy, so nothing vouches for any copy the removal took;
 * - a file for which neither its line nor the record's row holds a digest of the device's copy, which leaves nothing
 *   to show the device's copy is the one removed, or a document dated after the removal, written since by another app
 *   or by a save landing late;
 * - a folder with no identity, or whose identity is still in the mirror at another name: a rename that did not reach
 *   the device, which where it was heard or a file proves it ([renamesPending]) is not a removal at all and is sent as
 *   the rename it is ([ChangesDuringOpen.renamedEarlier]), and otherwise is kept as two folders, since deleting the
 *   device's one would lose what the mirror never held of it;
 * - [MAX_DELETE_TRIES] opens have offered it already.
 *
 * Each line offered, a rename's too, counts one try, written back before phase 2 begins; a line written or changed
 * meanwhile is left as it now is.
 */
internal fun SafSyncEngine.feedPendingDeletes(
    mirrorDir: File,
    documents: List<DocumentInfo>,
    listingComplete: Boolean,
    unlisted: List<String>,
    record: () -> Map<String, ByteArray?>?,
    lineFor: () -> Map<String, String>?,
    changes: ChangesDuringOpen,
) {
    val prefix = mirrorDir.absolutePath + File.separator
    val read = try {
        synchronized(deleteJournalRewriteLock) {
            readDeleteJournal(synchronized(deleteJournalLock) { deleteJournal().length() })
        }.values.filter { it.path.startsWith(prefix) }
    } catch (e: Exception) {
        Logger.w(tag, "Could not read the pending-delete journal: ${e.message}")
        return
    }
    if (read.isEmpty()) return
    val listed = documents.associateBy { it.relativePath }
    val keys: Set<Any> = read.mapNotNullTo(HashSet()) { entry -> entry.key.takeIf { entry.isDirectory } }
    val keysInMirror by lazy { directoriesWith(mirrorDir, keys) { it.toString() } }
    // Renames that never reached the device, which the rescan after this open sends: neither offered as removals nor
    // let go, each line stays until its rename lands.
    val renames = record()?.takeIf { listingComplete && keys.isNotEmpty() }?.let { rows ->
        renamesPending(mirrorDir, read, keysInMirror, listed, rows.keys)
    }.orEmpty()
    val renaming = renames.values.mapTo(HashSet()) { it.first }
    // Where each goes, written on its line too, so that a death before it lands finds it though its files change.
    val destinations = renames.values.associate { (line, arrival) -> line.path to arrival.absolutePath }
    val offered = ArrayList<PendingDelete>()
    val dropped = ArrayList<PendingDelete>()
    for (entry in read) {
        if (entry in renaming) continue
        val relative = entry.path.removePrefix(prefix)
        val doc = listed[relative]
        val stands: Boolean? = when {
            entry.tries >= MAX_DELETE_TRIES -> false
            Files.exists(File(entry.path).toPath(), LinkOption.NOFOLLOW_LINKS) -> false
            unlisted.any { it.isEmpty() || relative == it || relative.startsWith("$it/") } -> null
            doc == null -> if (listingComplete) false else null
            doc.isDirectory != entry.isDirectory -> false
            record() == null && (entry.isDirectory || entry.deviceCopy() == null) -> false
            !entry.isDirectory -> (entry.deviceCopy() != null ||
                lineFor()?.get(escapeRecordPath(relative))?.let { record()?.get(it) } != null) &&
                (doc.lastModified == 0L || doc.lastModified <= entry.seenAt)
            else -> entry.key != null && entry.key !in keysInMirror
        }
        when (stands) {
            true -> offered += entry
            false -> dropped += entry
            null -> Unit
        }
    }
    changes.removedEarlier(
        // Deepest first, as the kernel tells of a removal: a folder's delete sent ahead of what is under it took that
        // along, and each file's own delete then read no bytes there and was told of as kept on the device.
        offered.sortedByDescending { entry -> entry.path.count { it == File.separatorChar } }.map { File(it.path) to it.isDirectory },
        openEventClock(),
        offered.mapNotNull { entry -> entry.deviceCopy()?.let { entry.path to it } }.toMap(),
    )
    renames.forEach { (old, rename) -> directoryKeyOf(rename.second)?.let { changes.renamedEarlier(File(mirrorDir, old), it) } }
    if (offered.isNotEmpty() || dropped.isNotEmpty() || renaming.isNotEmpty()) {
        Logger.i(
            tag,
            "Pending deletes in ${mirrorDir.name}: ${offered.size} sent again, ${dropped.size} let go, " +
                "${renaming.size} sent as renames",
        )
    }
    try {
        rewriteDeleteJournal { now ->
            var changed = false
            for (entry in offered + renaming) if (now[entry.path] == entry) {
                now[entry.path] = entry.copy(tries = entry.tries + 1, movedTo = destinations[entry.path] ?: entry.movedTo)
                changed = true
            }
            for (entry in dropped) if (now[entry.path] == entry) {
                now.remove(entry.path)
                changed = true
            }
            now.values.takeIf { changed }
        }
    } catch (e: Exception) {
        Logger.w(tag, "Could not write the pending-delete journal back: ${e.message}")
    }
}
