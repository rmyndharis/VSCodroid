package com.vscodroid.storage

import android.os.FileObserver
import com.vscodroid.util.Logger
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.StandardOpenOption
import java.util.Base64
import java.util.Collections
import java.util.IdentityHashMap
import java.util.TreeMap
import java.util.TreeSet
import com.vscodroid.storage.SafSyncEngine.ChangesDuringOpen
import com.vscodroid.storage.SafSyncEngine.Companion.DELETES_PENDING_FILE
import com.vscodroid.storage.SafSyncEngine.Companion.DELETE_JOURNAL_COMPACT_BYTES
import com.vscodroid.storage.SafSyncEngine.Companion.IN_ISDIR
import com.vscodroid.storage.SafSyncEngine.Companion.MAX_DELETE_TRIES
import com.vscodroid.storage.SafSyncEngine.Companion.PARTIAL_SUFFIX
import com.vscodroid.storage.SafSyncEngine.Companion.RECORD_HEADER
import com.vscodroid.storage.SafSyncEngine.Companion.RENAME_PAIR_WINDOW_MS
import com.vscodroid.storage.SafSyncEngine.Companion.SYNCED_RECORD_SUFFIX
import com.vscodroid.storage.SafSyncEngine.Companion.WATCH_MARK_DIR
import com.vscodroid.storage.SafSyncEngine.Companion.deleteJournalLock
import com.vscodroid.storage.SafSyncEngine.Companion.directoryKeyOf
import com.vscodroid.storage.SafSyncEngine.Companion.escapeRecordPath
import com.vscodroid.storage.SafSyncEngine.Companion.isLink
import com.vscodroid.storage.SafSyncEngine.Companion.nothingAt
import com.vscodroid.storage.SafSyncEngine.Companion.otherKindAt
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
 * null where the engine held no digest of it; the removal of either from a folder the device keeps says instead where
 * it went ([sentTo]). [movedTo] is where a directory went by a rename whose two halves were
 * heard, or that an open found ([noteMoved]). [unlinked] marks a directory a watch heard removed outright, whose
 * identity the next directory made can take ([goneAfter]). [kept] marks a directory removal the device declined
 * ([keepDeletePending]): never offered again, it keeps a rename written later at its name from being sent of the folder
 * the device kept, until the next open that can list the name ([shadowedBy]). [of] is the identity of a folder heard
 * leaving the name [path] is under, and not yet where it went, whose own watch told this: it is that folder's own, which
 * its departure does not leave unjudged ([Shadow]).
 */
internal data class PendingDelete(
    val path: String,
    val isDirectory: Boolean,
    val seenAt: Long,
    val tries: Int,
    val key: String?,
    val movedTo: String? = null,
    val unlinked: Boolean = false,
    val kept: Boolean = false,
    val of: String? = null,
)

/**
 * The lines of [lines], in the order written, whose folder was removed outright as or after they were written: a
 * directory that now has such a line's identity took the number the removed one gave up, and says nothing of it.
 */
internal fun goneAfter(lines: List<PendingDelete>): Set<PendingDelete> {
    val gone = Collections.newSetFromMap(IdentityHashMap<PendingDelete, Boolean>())
    val removed = HashSet<String>()
    for (line in lines.asReversed()) {
        val key = line.key?.takeIf { line.isDirectory } ?: continue
        if (line.unlinked) removed += key
        if (key in removed) gone += line
    }
    return gone
}

internal fun SafSyncEngine.deleteJournal(): File = File(context.filesDir, DELETES_PENDING_FILE)

/** How a file key names the disk, `(dev=fd00,` of `(dev=fd00,ino=12)`: by a number that another boot may not give it. */
internal val DISK_NUMBER = Regex("""\(dev=[0-9a-f]+,(?=ino=[0-9]+\))""")

/**
 * [text], read from [notes], with the folders it names on the disk as this boot numbers it. Under the number of an
 * earlier boot they stood nowhere: a folder renamed before it was split between its two names on the device, and what
 * was removed came back.
 */
private fun onThisDisk(notes: File, text: String): String {
    val disk = directoryKeyOf(notes)?.let { DISK_NUMBER.find(it.toString())?.value }
    return if (disk == null) text else DISK_NUMBER.replace(text, disk)
}

/**
 * The device's copy a file's removal carries in [PendingDelete.key] ([noteDeletePending]): its SHA-256 and length, or
 * null where the key holds none this build can read. A folder's key, a file key such as `(dev=fd00,ino=12)`, never
 * reads as one.
 */
internal fun PendingDelete.deviceCopy(): Pair<ByteArray, Long>? = key?.let(::deviceCopyOf)

/** The digest and length [deviceCopyKey] wrote as [text], or null where it holds none this build can read. */
internal fun deviceCopyOf(text: String): Pair<ByteArray, Long>? {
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
 * [unlinked] is for a directory a watch heard removed outright ([PendingDelete.unlinked]), and [of] names the folder
 * whose own watch told it from a name that folder had left ([PendingDelete.of]).
 */
internal fun SafSyncEngine.noteDeletePending(
    file: File, isDirectory: Boolean, key: Any?, unlinked: Boolean = false, of: String? = null,
): Long? {
    val identity = if (isDirectory) key?.toString() else deviceSeen[file.absolutePath]?.let { seen ->
        seen.sha256?.let { deviceCopyKey(it, seen.length) }
    }
    // Numbered with the line, so that a rename landing meanwhile never clears it ([clearDeletePending]).
    return synchronized(deleteJournalLock) {
        val line = PendingDelete(file.absolutePath, isDirectory, wallClock(), 0, identity, unlinked = unlinked, of = of)
        appendDeleteLine(addLine(line))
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

/**
 * A departure a watch heard: the name left, the identity that left it, and the name its line was written at, which is
 * another where a folder holding it was renamed before it came out where it went.
 */
internal class Departed(
    val from: File, val key: Any, val number: Long?, val previous: HeardRename?, val written: File = from,
)

/** The departures the directory a watch last told of leaving may be the end of, and when: its own, and what it brought there. */
internal class HeardLeaving(val departures: List<Departed>, val atMillis: Long)

/**
 * What a watch heard arrive at a path: its identity, null where it had left again before it could be asked, the
 * departures it was not found to be, which it may have brought there on their way elsewhere, and whether it was [made] there.
 */
internal class HeardArrival(
    val key: Any?, val brought: List<Departed> = emptyList(), val move: HeardRename? = null, val made: Boolean = false,
)

/**
 * What the watcher's thread is told with an event [noteHeardEvent] heard: for a directory's departure its number
 * ([leftPath]) and the identity its line was written with, for its arrival the identity that arrived, and the renames
 * under a folder moved that came out only as that folder arrived, which that thread has not heard under their names
 * ([FoundRename]).
 */
internal class Heard(val departure: Long?, val key: Any?, val found: List<FoundRename>)

/**
 * A rename the watch heard, by the departure numbered [number]. Only a destination [verified] by identity can prove a
 * delayed [departure].
 */
internal class HeardRename(
    val from: File, val to: File, val key: Any, val number: Long?, verified: Boolean, val previous: HeardRename?,
) {
    val departure = number.takeIf { verified }
}

/** A directory heard renamed from [from] to [to] under a folder moved meanwhile, with the number of its departure. */
internal class FoundRename(val from: File, val to: File, val key: Any, val departure: Long?)

/**
 * What [event] on [file] is taken to mean. A folder gone before it could be asked as it arrived is taken to be the one
 * that had just left ([completeHeardRename]). With another on its way too, what is removed there can be that other. So
 * the one it was taken for is taken to have left again, and is removed on the device only if it arrives nowhere.
 */
internal fun WatchSession.takenAs(event: Int, file: File): Int {
    if (event != (FileObserver.DELETE or IN_ISDIR) || heardInTransit.isEmpty()) return event
    val verified = heardArrivals[file.path]?.move?.let { it.departure == it.number } ?: true
    return if (verified) event else FileObserver.MOVED_FROM or IN_ISDIR
}

/**
 * [noteIfRemoval] for what [watch] hears, and for a directory's arrival the rename it completes ([noteMoved]), both on
 * the thread that hears the events, in their order. Left to the watcher's thread alone, a rename was lost with the
 * process while that thread was behind, and a removal heard after it was written ahead of it and read as before.
 * [placed] is [file] as the watch that heard it names it, where renames heard since left that watch behind, [known]
 * the identity of the folder that stood there as that watch was placed, and [within] that of the folder it is of. Answers
 * what the watcher's thread, behind this one, may not know ([Heard]).
 */
internal fun SafSyncEngine.noteHeardEvent(
    watch: WatchSession, event: Int, file: File, mirrorRoot: File, placed: File = file, of: String? = null,
    known: Any? = null, within: Any? = null,
): Heard {
    val path = file.absolutePath
    val arrived = watch.heardArrivals[path]
    val leaving = watch.heardLeaving?.takeIf { monotonicClock() - it.atMillis <= RENAME_PAIR_WINDOW_MS }
    fun watched(at: String) = watchedDirectoryKeys[at] ?: watch.keysAtStop[at]
    var folder: Any? = null
    val departure = noteIfRemoval(event, file, mirrorRoot, of) {
        val identity = when {
            // One that came in before the watch there began is taken to be the folder that had just left for a place
            // unheard of: with none, its departure stood for good beside that folder's own.
            arrived == null -> known ?: watched(placed.absolutePath) ?: watched(path) ?: leaving?.takeIf {
                event and FileObserver.ALL_EVENTS == FileObserver.MOVED_FROM
            }?.departures?.singleOrNull()?.key
            // Removed before it could be asked, the directory is taken to be what was last brought there, so that a
            // folder made since with its number is not read as it. So is one asked only once another stood at the name:
            // what stands there still was not removed, nor did it leave.
            else -> arrived.brought.lastOrNull()?.key?.takeIf {
                if (arrived.key == null) event and FileObserver.ALL_EVENTS == FileObserver.DELETE
                else arrived.key == directoryKeyOf(file)
            } ?: arrived.key
        }
        identity.also { folder = it }
    }
    folder?.let {
        if (departure == null) return@let
        watch.lastLeft[it] = departure
        if (within != null) watch.leftFrom[Triple(within, file.name, it)] = departure
    }
    val found = ArrayList<FoundRename>()
    if (event and IN_ISDIR != 0) when (event and FileObserver.ALL_EVENTS) {
        FileObserver.DELETE -> watch.heardArrivals.remove(path)
        FileObserver.MOVED_FROM -> {
            watch.heardArrivals.remove(path)
            // One brought there that goes on left the name it came from.
            val brought = arrived?.brought.orEmpty()
            val departures = brought + listOfNotNull(folder?.takeIf { key -> brought.none { it.key == key } }?.let {
                Departed(file, it, departure, arrived?.move)
            })
            departures.forEach { watch.heardInTransit[it.key] = it.from }
            watch.heardLeaving = HeardLeaving(departures, monotonicClock())
        }
        FileObserver.CREATE -> {
            watch.heardBelow(path).clear()
            val created = arrivedAt(watch, file, mirrorRoot, made = true)
            // A new directory can inherit a removed one's inode. It cannot complete that move.
            if (watch.heardLeaving?.departures?.any { it.key == created } == true) watch.heardLeaving = null
            watch.heardArrivals[path] = HeardArrival(created, made = true)
            created?.let { watch.heardInTransit.remove(it, file) }
        }
        FileObserver.MOVED_TO -> {
            watch.heardBelow(path).clear()
            if (leaving != null && completeHeardRename(watch, file, mirrorRoot, leaving.departures, found)) {
                watch.heardLeaving = null
            } else {
                val departures = leaving?.departures.orEmpty()
                watch.heardArrivals[path] = HeardArrival(arrivedAt(watch, file, mirrorRoot, departures), departures)
            }
            folder = watch.heardArrivals[path]?.key
            // At the name it left again, it is on its way nowhere: taken to be still, what its watch told next was
            // told as done to a folder that had left.
            folder?.let { watch.heardInTransit.remove(it, file) }
        }
    }
    return Heard(departure, folder, found)
}

/**
 * The identity of the directory the watch hears arrive at [file], or be [made] there: that of the one there now, unless
 * that one came here by what is yet to be told. Null then, as where none is there any more. [departures] is what left
 * just before.
 */
private fun SafSyncEngine.arrivedAt(
    watch: WatchSession, file: File, mirrorRoot: File, departures: List<Departed> = emptyList(), made: Boolean = false,
): Any? {
    val key = directoryKeyOf(file) ?: return null
    // One just made has no tag, nor has one that was never in the mirror.
    if (departures.any { it.key == key } || key in watch.heardInTransit || folderTags.read(file).isEmpty()) return key
    val left = watch.lastLeft[key] != null
    // What had just left is what came, where the one there now was somewhere in the mirror by all that was heard.
    if (departures.isNotEmpty()) return key.takeUnless {
        left || watchedDirectoryKeys.containsValue(key) || watch.heldLeaving.values.any { it.folders.containsValue(key) }
    }
    val at = if (left) {
        synchronized(watch.heardRenames) { watch.heardRenames.lastOrNull { it.key == key } }
            ?.to?.path?.takeIf { it != file.path }
    } else watchedDirectoryKeys.entries.firstOrNull { it.value == key && it.key != file.path }?.key
    if (made) return key.takeUnless { left || at != null }
    // Only the watch of the folder it is in tells that it left, and there is none from when that folder, or one above it,
    // leaves a name until its arrival is handled.
    val stays = at != null && generateSequence(File(at).parentFile) { it.parentFile }.takeWhile { it != mirrorRoot }
        .all { folder -> watchedDirectoryKeys[folder.path]?.let { watch.lastLeft[it] == null } == true }
    return key.takeUnless { stays }
}

/** What the watch heard arrive under [path], by path. */
private fun WatchSession.heardBelow(path: String) = heardArrivals.subMap("$path/", "${path}0")

/**
 * Writes the rename that brought the directory at [file] there ([noteMoved]) where it is one of [departures], by
 * identity, and answers whether it was. What the watch heard under the name it left is under [file] now, as are the
 * watches placed there before; and what arrived under it and was gone before it could be asked is looked for there.
 * One found so under [parent], a folder that moved, that left a name under it has its departure written from that name,
 * in place of the line written under the name the parent had, and is added to [found].
 */
private fun SafSyncEngine.completeHeardRename(
    watch: WatchSession, file: File, mirrorRoot: File, departures: List<Departed>,
    found: MutableList<FoundRename>, parent: File? = null,
): Boolean {
    val arrived = arrivedAt(watch, file, mirrorRoot, departures)
    // Gone again before it could be asked, it is taken to be the one thing that had just left, as the watcher's thread
    // takes it, so that what that folder's watch tells next is named where it went.
    val departed = (if (arrived == null) departures.singleOrNull() else departures.firstOrNull { it.key == arrived })
        ?: return false
    val key = departed.key
    val from = departed.from
    if (!shouldWriteBack(file.toRelativeString(mirrorRoot), isDirectory = true)) return false
    var number = departed.number
    if (parent != null && from.path.startsWith(parent.path + File.separator)) {
        if (departed.written != from) {
            clearDeletePending(departed.written.path, isDirectory = true, key = key.toString(), rewrite = false)
        }
        number = noteDeletePending(from, isDirectory = true, key = key)?.also { watch.lastLeft[key] = it }
        found += FoundRename(from, file, key, number)
    }
    noteMoved(from, file, key)
    val move = HeardRename(from, file, key, number, verified = arrived != null, departed.previous)
    watch.heardRenames.add(move)
    watch.heardInTransit.remove(key)
    // A departure from under the name left is from under [file] now, where the next open looks for it.
    fun now(path: String) = if (path.startsWith(from.path + File.separator)) file.path + path.removePrefix(from.path) else path
    val below = watch.heardBelow(from.path)
    val moved = below.entries.map { (at, was) ->
        now(at) to HeardArrival(was.key, was.brought.map {
            Departed(File(now(it.from.path)), it.key, it.number, it.previous, it.written)
        }, was.move, was.made)
    }
    below.clear()
    watch.heardArrivals.putAll(moved)
    watch.heardArrivals[file.path] = HeardArrival(key, move = move)
    for ((path, arrival) in watch.heardBelow(file.path).filterValues { it.key == null }.toList()) {
        completeHeardRename(watch, File(path), mirrorRoot, arrival.brought, found, parent = file)
    }
    return true
}

/** [noteIfRemoval] for what an open or a switch recorded, and the rename it heard whole ([ChangesDuringOpen.Recorded.movedFrom]). */
internal fun SafSyncEngine.noteRecorded(recorded: ChangesDuringOpen.Recorded, mirrorRoot: File) {
    // Not a departure the open made itself, nor one it wrote down already.
    if (!recorded.own && !recorded.journaled) {
        recorded.departure = noteIfRemoval(recorded.event, recorded.file, mirrorRoot) { recorded.identity }
    }
    val from = recorded.movedFrom ?: return
    if (shouldWriteBack(recorded.file.toRelativeString(mirrorRoot), isDirectory = true)) {
        noteMoved(from, recorded.file, checkNotNull(recorded.identity))
    }
}

/**
 * Where the folder of [line], one of [lines] in the order written, went by the renames written down since
 * ([noteMoved]): its own, and then those of it or of a folder above it. Null where none was written, or where the
 * folder was removed from there since.
 */
internal fun heardDestination(line: PendingDelete, lines: List<PendingDelete>): String? = heardNames(line, lines)?.last()

/**
 * Every name the folder of [line] was heard to take, in order, from the one the departure went to to the one it is at
 * now ([heardDestination]); null where [heardDestination] is.
 */
internal fun heardNames(line: PendingDelete, lines: List<PendingDelete>): List<String>? =
    heardHops(line, lines)?.map { it.to }

private data class HeardHop(val from: String, val to: String, val causePath: String, val causeKey: String?)

private fun heardHops(line: PendingDelete, lines: List<PendingDelete>): List<HeardHop>? {
    var at = line.movedTo ?: return null
    val hops = arrayListOf(HeardHop(line.path, at, line.path, line.key))
    for (later in lines.subList(lines.indexOfFirst { it === line } + 1, lines.size)) {
        val now = whereAfter(at, line.key, later) ?: return null
        if (now != at) hops += HeardHop(at, now, later.path, later.key)
        at = now
    }
    return hops
}

/** Where the folder of identity [key], at [at] until the departure [line] was written, is after it; null where that is not told. */
private fun whereAfter(at: String, key: String?, line: PendingDelete): String? = when {
    !line.isDirectory -> at
    at == line.path -> line.movedTo?.takeIf { line.key == key }
    at.startsWith(line.path + File.separator) -> line.movedTo?.let { it + at.removePrefix(line.path) }
    else -> at
}

private fun isWithin(path: String, folder: String): Boolean = path == folder || path.startsWith(folder + File.separator)

/**
 * What a [Shadow] leaves unjudged of what is written later at its name or under it: everything where the departed folder
 * is in the mirror under another name; folders, removed or renamed, where it is nowhere in the mirror, so that the
 * removal of a file there takes nothing the person still has; renames alone where it is back at the name, or the device
 * kept it, as a removal there is then of what was sent into it since, and is checked against the device as any is.
 */
internal enum class ShadowMode { ALL, FOLDERS, RENAMES }

/**
 * A folder's departure ([head]) from a name the device may still hold it under, which keeps what is written later at
 * that name or under it from being judged ([shadowedBy]): that is of other folders, and read against the device's one,
 * its removals and renames fell on what the departed folder holds.
 */
internal class Shadow(val head: PendingDelete, private val mode: ShadowMode, private val name: String = head.path) {
    /** Where the departed folder is by the renames written since; what is written there is its own. */
    private var at: String? = head.movedTo

    /** Where folders brought under the name by renames written since are, each with its identity. */
    private var brought = emptyList<Pair<String, String?>>()

    /** Whether [line], at the departed name or under it, is left unjudged; [claimable] says an open can rename its folder. */
    fun covers(line: PendingDelete, claimable: Boolean): Boolean = (line.of == null || line.of != head.key) &&
        at?.let { isWithin(line.path, it) } != true && when {
            // A file in a folder brought here is the rescan's, which finds it gone by the record's row under the old name.
            !line.isDirectory -> mode == ShadowMode.ALL
            claimable -> brought.none { isWithin(line.path, it.first) }
            else -> mode != ShadowMode.RENAMES
        }

    fun follow(line: PendingDelete) {
        at = at?.let { whereAfter(it, head.key, line) }
        if (brought.isNotEmpty()) brought = brought.mapNotNull { (path, key) -> whereAfter(path, key, line)?.let { it to key } }
    }

    fun bring(line: PendingDelete) {
        val to = line.movedTo ?: return
        if (isWithin(to, name) || isWithin(name, to)) brought = brought + (to to line.key)
    }

    /** The same departure at [name], where a rename of a folder holding the departed one takes that one. */
    fun under(name: String) = Shadow(head, mode, name).also {
        it.at = at
        it.brought = brought
    }
}

/**
 * The lines of [lines], those under [root] in the order written, that a departure before them leaves unjudged, each with
 * that departure. [shadowFrom] answers the shadow a folder's line casts, or null for none; [claimable] whether an open
 * can rename the folder of a line.
 */
internal fun shadowedBy(
    lines: List<PendingDelete>, root: String, claimable: (PendingDelete) -> Boolean, shadowFrom: (PendingDelete) -> Shadow?,
): IdentityHashMap<PendingDelete, PendingDelete> {
    val shadowed = IdentityHashMap<PendingDelete, PendingDelete>()
    val shadows = HashMap<String, Shadow>()
    for (line in lines) {
        var name: String? = line.path
        var by: Shadow? = null
        while (by == null && name != null && name.length > root.length) {
            by = shadows[name]?.takeIf { it.covers(line, claimable(line)) }
            name = File(name).parent
        }
        if (by != null) shadowed[line] = by.head
        if (!line.isDirectory) continue
        shadows.values.forEach { it.follow(line) }
        if (by != null) continue
        shadows.values.forEach { it.bring(line) }
        line.movedTo?.let { to ->
            // At the old name too, as a rename the device refuses leaves the departed folder there.
            shadows.filterKeys { it.startsWith(line.path + File.separator) }.forEach { (name, shadow) ->
                val taken = to + name.removePrefix(line.path)
                shadows[taken] = shadow.under(taken)
            }
        }
        shadowFrom(line)?.let { shadows[line.path] = it }
    }
    return shadowed
}

/**
 * What begins the key of a removal that takes out of a folder the device keeps what was sent there ([sentUnder]); where
 * it went follows ([sentTo]). Neither a digest nor a folder's identity ever begins so.
 */
private const val SENT_THERE = "-"

/** What parts the places in such a key, which no path holds. */
private const val AND_THERE = '\u0000'

private fun sentThereKey(places: List<String>) = SENT_THERE + places.joinToString(AND_THERE.toString())

/**
 * Where what the removal of key [key] takes out of a folder the device keeps went, every place that must hold it first;
 * none for any other removal.
 */
internal fun sentTo(key: String?): List<String> =
    key?.takeIf { it.startsWith(SENT_THERE) }?.removePrefix(SENT_THERE)?.split(AND_THERE).orEmpty()

/**
 * The removals of what a folder made at [from], at the name of a folder the device keeps ([kept]) or under it, and
 * renamed to [to] since, may have sent there, written at [seenAt]: of each file and folder the mirror has under [to], by
 * the name it had under [from], deepest first; of [from] itself too unless it is [kept].
 */
internal fun sentUnder(from: File, to: File, mirrorRoot: File, kept: String, seenAt: Long): List<PendingDelete> =
    to.walkBottomUp().onEnter { !isLink(it) }.filterNot { isLink(it) }.mapNotNull { now ->
        val old = if (now == to) from else File(from, now.toRelativeString(to))
        val isDirectory = now.isDirectory
        PendingDelete(old.path, isDirectory, seenAt, 0, sentThereKey(listOf(now.path)))
            .takeIf { old.path != kept && shouldWriteBack(old.toRelativeString(mirrorRoot), isDirectory) }
    }.toList()

/** Writes [removals] down, as any removal is, so that a death before they are sent leaves them to the next open. */
internal fun SafSyncEngine.writeDeletesPending(removals: List<PendingDelete>) {
    synchronized(deleteJournalLock) { removals.forEach { appendDeleteLine(addLine(it)) } }
}

/** The key of a file's removal that carries the device's copy ([PendingDelete.deviceCopy]). */
internal fun deviceCopyKey(sha256: ByteArray, length: Long): String = Base64.getEncoder().encodeToString(sha256) + ":" + length

/**
 * [noteDeletePending] for a removal the watcher or a recording heard, [event] on [file] under [mirrorRoot]: a delete
 * or a move away of what the write-back sends, and nothing else, for which it answers null.
 */
internal fun SafSyncEngine.noteIfRemoval(
    event: Int, file: File, mirrorRoot: File, of: String? = null, key: () -> Any?,
): Long? {
    val type = event and FileObserver.ALL_EVENTS
    if (type != FileObserver.DELETE && type != FileObserver.MOVED_FROM) return null
    val isDirectory = (event and IN_ISDIR) != 0
    if (!shouldWriteBack(file.toRelativeString(mirrorRoot), isDirectory)) return null
    return noteDeletePending(
        file, isDirectory, if (isDirectory) key() else null, unlinked = isDirectory && type == FileObserver.DELETE, of = of,
    )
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
 *
 * False where a removal found could not be saved, so that [mark] is to be kept for another try.
 */
internal fun SafSyncEngine.journalLostRemovals(mirror: File, mark: File?, renaming: Collection<String> = emptyList()): Boolean {
    try {
        if (mark == null || !writeLostRemovals(mirror, mark, renaming)) {
            Logger.w(tag, "Not writing down what ${mirror.name} may have lost: nothing marks its record as complete")
        }
    } catch (e: PendingRemovalsUnsavedException) {
        Logger.w(tag, "Could not save what ${mirror.name} may have lost")
        return false
    }
    return true
}

/**
 * [journalLostRemovals] from [mark]; false where it cannot be read. Throws [PendingRemovalsUnsavedException] where a
 * removal it finds cannot be saved.
 */
private fun SafSyncEngine.writeLostRemovals(mirror: File, mark: File, renaming: Collection<String>): Boolean {
    var unsaved = false
    try {
        // Read before the mark: a removal or rename that lands meanwhile is marked done before its line is cleared, so
        // one of the two holds it.
        val pending = pendingRemovals()
        // A removal the device declined is not one still pending ([PendingDelete.kept]), and is not one a mark that
        // does not tell of it is to write down again, the folder being the one the line names.
        val pendingNames = pending.filterNot { it.kept }.mapTo(HashSet()) { it.path }
        // Of a folder by its identity: one of another, which stood at the name since, tells nothing of it.
        val pendingFolders = pending.filter { it.isDirectory && !it.kept }.mapTo(HashSet()) { it.path to it.key }
        val declinedFolders = pending.filter { it.kept }.mapTo(HashSet()) { it.path to it.key }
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
        val gone = goneAfter(pending)
        // The folders pending as renamed, whose renames the device does not have.
        val renamed = pending.filter {
            it.isDirectory && !it.kept && it.key != null && it !in gone &&
                it.path.startsWith(mirror.absolutePath + File.separator) &&
                directoryKeyOf(File(it.path))?.toString() != it.key
        }
        val identities = departed.mapTo(HashSet<Any>()) { it.second }.apply { renamed.forEach { add(checkNotNull(it.key)) } }
        val placed = directoriesWith(mirror, identities) { it.toString() }
        val elsewhere = placed.keys
        // Of those, the ones the mirror holds nowhere were removed, not renamed, and so were those the journal heard
        // removed. What the record names in them goes as in a directory in place: left out, a folder removed and made
        // again (`rm -r d; mkdir d`) was written down as the folder alone, which the next open lets go where something
        // stands, and its files came back from the device.
        val heardRemoved = gone.mapTo(HashSet()) { it.path to it.key }
        val removed = departed.filter { it.second !in elsewhere || (it.first.absolutePath to it.second) in heardRemoved }
            .mapTo(HashSet()) { it.first.absolutePath }
        // What is under a folder whose rename a rescan is sending is that rescan's to write down, under its new name; and
        // what is under a folder pending as renamed goes with that rename, whose old name the record still gives it: read
        // as removed where another folder stands there, it was deleted from the device ahead of the rename.
        fun under(path: String, folders: Collection<String>) = folders.any { path.startsWith(it + File.separator) }
        fun sending(path: String) = path in renaming || under(path, renaming)
        val renamedPending = renamed.filter { checkNotNull(it.key) in elsewhere }.map { it.path }
        // Nor what is in a folder moved out that the device kept, which stays there whole.
        val declined = pending.filter { it.kept && !it.unlinked && directoryKeyOf(File(it.path))?.toString() != it.key }.map { it.path }
        var written = 0
        for ((relative, copy) in named) {
            val file = File(mirror, relative)
            val parent = file.parentFile?.absolutePath
            if (relative.isEmpty() || relative in excluded || (parent !in inPlace && parent !in removed) ||
                file.absolutePath in pendingNames || !shouldWriteBack(relative, isDirectory = false) || !nothingAt(file) ||
                sending(file.absolutePath) || under(file.absolutePath, renamedPending) || under(file.absolutePath, declined)
            ) continue
            if (appendDeleteLine(addLine(PendingDelete(file.absolutePath, false, wallClock(), 0, copy))) == null) unsaved = true
            written++
        }
        // A directory goes as the highest gone that takes it with it; what it held is written down above. Where something
        // stands at its name now, only as the rename it may be, being elsewhere: the next open lets a delete go there, and
        // sends a rename ([renamesPending]).
        // [above], gone from its name, takes [dir] with it as it goes where both were removed, or where [above] was renamed
        // and [dir] is at the same place under its new name. One that left it for another name, or that was removed from
        // a folder renamed, is its own: left out, a folder moved out of one then removed was made again on the device
        // without what the open never read, which stayed under its old name.
        fun takenWith(above: File, aboveIdentity: String, dir: File, identity: String): Boolean {
            if (!dir.path.startsWith(above.path + File.separator) || !nothingAt(above)) return false
            val aboveNow = placed[aboveIdentity]?.takeIf { above.absolutePath !in removed }
            val now = placed[identity]?.takeIf { dir.absolutePath !in removed }
            return if (aboveNow == null) now == null else now == File(aboveNow, dir.toRelativeString(above))
        }
        // The deepest go first, as they left: a line written after the departure of a folder that moved is read as of
        // something made at that name since, and let go ([shadowedBy]), so a folder written after the one it was inside
        // lost its rename, and the history the device holds of it went with the one removed.
        for ((dir, identity) in departed.sortedByDescending { (dir, _) -> dir.path.count { it == File.separatorChar } }) {
            val relative = dir.toRelativeString(mirror)
            if (relative.isEmpty() || relative.startsWith("..") || relative in excluded ||
                (dir.absolutePath to identity) in pendingFolders || (dir.absolutePath to null) in pendingFolders ||
                (dir.absolutePath to identity) in declinedFolders || !nothingAt(dir) && identity !in elsewhere ||
                departed.any { (above, aboveIdentity) -> takenWith(above, aboveIdentity, dir, identity) } ||
                sending(dir.absolutePath) || under(dir.absolutePath, declined) || !shouldWriteBack(relative, isDirectory = true)
            ) continue
            if (appendDeleteLine(addLine(PendingDelete(dir.absolutePath, true, wallClock(), 0, identity))) == null) unsaved = true
            written++
        }
        if (written > 0 && !unsaved) Logger.i(tag, "Wrote down $written removals ${mirror.name} may have lost with its events")
    } catch (e: Exception) {
        Logger.w(tag, "Could not write down what ${mirror.name} may have lost: ${e.javaClass.simpleName}")
    }
    if (unsaved) throw PendingRemovalsUnsavedException()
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
 * The record keeps the row of a declined one until the next open, and of a sent one where [recordGone] could not write,
 * so without it a death before the mark went sent the removal again, and deleted a file another app had put back with
 * the same bytes. False where it could not be written, and then the journal's line stays for the next open, which
 * weighs it against the device as it stands then.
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
 * standing, the removal of the one there now went unread. So also where that one has gone on in the mirror by now.
 */
internal fun SafSyncEngine.markHeld(mirrorRoot: File, dir: File) {
    val session = writeBackSession.get()?.takeIf { it.root?.absolutePath == mirrorRoot.absolutePath } ?: return
    val root = session.root ?: return
    val identity = if (isLink(dir) || !dir.isDirectory) null else directoryKeyOf(dir)
    if (identity == null) return markListed(mirrorRoot.path, listOf(dir.path))
    appendMark(session.mark, watchLines(root, mapOf(identity to dir)))
}

/**
 * What a mark of a watched folder says ([readMark]): the folder the record names at each path under the mirror, itself
 * the empty path, by identity as text ([folders]); the paths the record names for another reason than a copy the person
 * removed ([excluded]): a row whose copy was already gone, and a removal the device has dealt with, until the record
 * names the path again or the open puts a copy there; of those, the removals the device has dealt with alone
 * ([done]); and the files the open that made it fetched or sent before its record took them, each with the copy the
 * device then held ([fetched]).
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
        onThisDisk(mark, mark.readText())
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
            fields[0] == "N" && fields.size == 3 -> unescapeRecordPath(fields[1]).let { name ->
                fetched[name] = fields[2]
                // The name holds a copy again, whatever took the one before it: gone after this, the person removed it.
                excluded.remove(name)
                done.remove(name)
            }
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
 * which takes it away itself, or keeps it as a mark left where it could not save the removals ([leaveMark]).
 *
 * Throws [PendingRemovalsUnsavedException] where a removal cannot be saved, with the mark kept: the open must not go
 * on to copy the removed file back.
 */
internal fun SafSyncEngine.settleLeftMarks(mirror: File) {
    for (mark in watchMarks().listFiles { file -> file.name.startsWith("${mirror.name}.") }.orEmpty()) {
        if (mark.name.removePrefix("${mirror.name}.").substringBefore('.') == processToken) continue
        Logger.w(tag, "${mirror.name} was watched when the app's process ended or a save failed; writing down what its copy no longer holds")
        if (!writeLostRemovals(mirror, mark, emptyList())) Logger.w(tag, "Could not read a mark of ${mirror.name}")
        mark.delete()
    }
}

/** Keeps [mark], whose removals could not be saved, as a mark left, which the next open of its folder settles. */
internal fun SafSyncEngine.leaveMark(mark: File) {
    if (!mark.renameTo(File(mark.parentFile, mark.name.replace(".$processToken.", ".unsaved.")))) {
        Logger.w(tag, "Could not keep a mark of a watch that ended")
    }
}

/**
 * Drops the marks of a [mirror] that is going away, which a copy made at its path again never had ([markWatch]), and
 * the notes of what its opens took from their names ([noteTaken]).
 */
internal fun SafSyncEngine.dropWatchMarks(mirror: File) {
    watchMarks().listFiles { file -> file.name.startsWith("${mirror.name}.") }?.forEach { it.delete() }
    takenCopies(mirror).delete()
}

/**
 * Writes that a removal of [path] is done with: sent, declined, given way to what stands there since, or no longer
 * wanted, once [done] has said so too. It takes the earliest line pending for it: for a directory one of identity [key],
 * or else one written where the identity was not known. Past [compactAbove] the journal is then rewritten without its
 * finished lines, on this thread, which is the write-back's; the watcher's thread passes [rewrite] false and only
 * appends.
 */
internal fun SafSyncEngine.clearDeletePending(
    path: String, isDirectory: Boolean = false, key: String? = null,
    rewrite: Boolean = true, done: () -> Boolean = { true },
) {
    // Under the lock departures are numbered under, so that one heard meanwhile is neither marked done nor cleared.
    val grown = synchronized(deleteJournalLock) {
        if (!done()) return
        val directory = if (isDirectory) "D\t${key?.let(::escapeRecordPath).orEmpty()}\t" else ""
        appendDeleteLine("R\t${escapeRecordPath(path)}\t$directory.")
    }
    if (grown != true || !rewrite) return
    try {
        rewriteDeleteJournal { it }
    } catch (e: Exception) {
        Logger.w(tag, "Could not rewrite the pending-delete journal: ${e.message}")
    }
}

/**
 * Finishes the lines an open offered as the rename of the folder of identity [key] to [at], where the device now has
 * it, that name one it had between: `mv a b; mv b/x b/y; mv b c` leaves one at b/x, and the job of that rename, made
 * from the name the record gives, clears only the line at the name it renames from.
 */
internal fun SafSyncEngine.finishOfferedRenames(key: String, at: String) {
    val lines = runCatching { pendingRemovals() }.getOrDefault(emptyList())
    for (line in lines.filter { it.isDirectory && !it.kept && it.tries > 0 && it.key == key && it.movedTo == at }) {
        clearDeletePending(line.path, isDirectory = true, key = key)
    }
}

/**
 * Writes that the device declined the removal of a folder whose line is at [line], of identity [key]: the folder stays
 * there at [at]. The line is kept where it was written, as [PendingDelete.kept], rather than finished, so that what is
 * written after it at the name, such as the rename of a folder made there since, is not read against the kept one by an
 * open after a death. Appended only, as the watcher's thread writes it too.
 */
internal fun SafSyncEngine.keepDeletePending(line: String, key: String?, at: String = line) {
    appendDeleteLine("K\t${escapeRecordPath(line)}\t${key?.let(::escapeRecordPath).orEmpty()}\t${escapeRecordPath(at)}\t.")
}

/**
 * One line, each written after a line break of its own and ended with a field holding a dot, so a line a death cut
 * short is told by its missing end and never runs into the next.
 */
private fun addLine(entry: PendingDelete): String = listOfNotNull(
    "A", escapeRecordPath(entry.path),
    if (!entry.isDirectory) "F" else (if (entry.kept) "K" else "") + (if (entry.unlinked) "U" else "D"),
    entry.seenAt.toString(), entry.tries.toString(), entry.key?.let(::escapeRecordPath) ?: "",
    entry.of?.let(::escapeRecordPath), ".",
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

/**
 * Adds [line] to the journal, and answers whether the journal has grown past [compactAbove], or null where the line
 * could not be written.
 */
private fun SafSyncEngine.appendDeleteLine(line: String): Boolean? = synchronized(deleteJournalLock) {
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
        null
    }
}

private fun closeAppender() {
    runCatching { appender?.close() }
    appender = null
    appenderPath = null
}

/** The removals the journal leaves pending, read while nothing rewrites it. */
internal fun SafSyncEngine.pendingRemovals(): List<PendingDelete> = synchronized(deleteJournalRewriteLock) {
    readDeleteJournal(synchronized(deleteJournalLock) { deleteJournal().length() })
}

/**
 * The removals the first [upTo] bytes of the journal leave pending, one for each departure, in the order written
 * ([PendingLines]). Caller holds [deleteJournalLock] or [deleteJournalRewriteLock].
 */
internal fun SafSyncEngine.readDeleteJournal(upTo: Long = Long.MAX_VALUE): List<PendingDelete> {
    val journal = deleteJournal()
    if (!journal.isFile) return emptyList()
    val text = RandomAccessFile(journal, "r").use { file ->
        ByteArray(minOf(upTo, file.length()).toInt()).also { file.readFully(it) }.toString(Charsets.UTF_8)
    }
    val pending = PendingLines()
    for (line in onThisDisk(journal, text).split('\n')) {
        val fields = line.split('\t')
        if (fields.last() != ".") continue
        if (fields[0] == "R" && fields.size == 3) {
            pending.finish(unescapeRecordPath(fields[1]), key = null)
        } else if (fields[0] == "R" && fields.size == 5 && fields[2] == "D") {
            pending.finish(unescapeRecordPath(fields[1]), unescapeRecordPath(fields[3]))
        } else if (fields[0] == "M" && fields.size == 6) {
            val at = fields[4].toLongOrNull() ?: continue
            pending.moved(unescapeRecordPath(fields[1]), unescapeRecordPath(fields[2]), unescapeRecordPath(fields[3]), at)
        } else if (fields[0] == "K" && fields.size == 5) {
            pending.keep(unescapeRecordPath(fields[1]), unescapeRecordPath(fields[2]), unescapeRecordPath(fields[3]))
        } else if (fields[0] == "A" && fields.size in 7..8 && fields[2] in listOf("F", "D", "U", "KD", "KU")) {
            val seenAt = fields[3].toLongOrNull() ?: continue
            val tries = fields[4].toIntOrNull() ?: continue
            pending.removed(
                PendingDelete(
                    unescapeRecordPath(fields[1]), fields[2] != "F", seenAt, tries,
                    fields[5].takeIf { it.isNotEmpty() }?.let(::unescapeRecordPath), unlinked = fields[2].endsWith("U"),
                    kept = fields[2].startsWith("K"), of = if (fields.size == 8) unescapeRecordPath(fields[6]) else null,
                ),
            )
        }
    }
    return pending.all()
}

/** What the journal's lines read so far leave pending, one removal for each departure, in the order written. */
private class PendingLines {
    private val lines = LinkedHashMap<Int, PendingDelete>()

    /** The numbers of the lines pending at each name, in order: of files by path, of directories by path and identity. */
    private val named = HashMap<Pair<String, String?>, ArrayList<Int>>()
    private var next = 0

    fun all(): List<PendingDelete> = ArrayList(lines.values)

    fun removed(entry: PendingDelete) {
        val number = next++
        lines[number] = entry
        // A kept line is never finished or renamed: it is only left out by the open that reads it.
        if (!entry.kept) named.getOrPut(name(entry)) { ArrayList() }.add(number)
    }

    /** A declined removal's line ([keepDeletePending]): the earliest pending at [line] is kept, at [at], from now on. */
    fun keep(line: String, key: String, at: String) {
        val number = named[line to key]?.firstOrNull() ?: named[line to ""]?.firstOrNull() ?: return
        val entry = lines.getValue(number)
        named.getValue(name(entry)).remove(number)
        lines[number] = entry.copy(path = at, movedTo = null, kept = true)
    }

    /**
     * A rename's line ([noteMoved]): it says where the latest departure of its directory from [path] goes, or the latest
     * written from there without an identity, whatever it said before, as a rescan sends a rename in steps of its own;
     * and is a departure of its own where no line stands there, or the latest was heard removed. Not where an open
     * offered the rename already, under another name of the folder, which the renames before it in that rescan carry
     * to [path] once they have run: a second departure of one folder was left pending when the first was finished.
     */
    fun moved(path: String, to: String, key: String, at: Long) {
        val number = listOfNotNull(named[path to key]?.lastOrNull(), named[path to ""]?.lastOrNull()).maxOrNull()
            ?.takeUnless { lines.getValue(it).unlinked }
        if (number == null) {
            val offered = lines.values.any { it.isDirectory && it.tries > 0 && it.key == key && it.movedTo == to }
            if (!offered) removed(PendingDelete(path, true, at, 0, key, to))
            return
        }
        val departure = lines.getValue(number)
        if (departure.key == null) {
            named.getValue(path to "").remove(number)
            named.getOrPut(path to key) { ArrayList() }.apply { add(number); sort() }
        }
        lines[number] = departure.copy(key = key, movedTo = to)
    }

    /**
     * A finished removal's line ([clearDeletePending]), of a file where [key] is null: it takes the earliest line pending
     * at its name, for a directory one of identity [key] or else one without.
     */
    fun finish(path: String, key: String?) {
        val number = (if (key == null) named[path to null]?.firstOrNull()
            else named[path to key]?.firstOrNull() ?: named[path to ""]?.firstOrNull()) ?: return
        val entry = lines.remove(number) ?: return
        named.getValue(name(entry)).remove(number)
    }

    private fun name(entry: PendingDelete): Pair<String, String?> = entry.path to if (entry.isDirectory) entry.key.orEmpty() else null
}

/**
 * Replaces the journal with what [change] keeps of the removals it held when the rewrite began, in one step, as
 * [SafSyncEngine.rewriteJournal] does for the upload journal, or leaves it as it is where [change] answers null.
 *
 * Read and written under [deleteJournalRewriteLock] alone, so a removal heard meanwhile is written down at once:
 * [deleteJournalLock] is taken to measure the journal first, and at the end to put what was written since after what
 * [change] kept, where it is read as it was written, and to swap the files.
 */
private fun SafSyncEngine.rewriteDeleteJournal(change: (List<PendingDelete>) -> List<PendingDelete>?) {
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
            entries.filterNot { it.path.startsWith(prefix) && which(it) }.takeIf { it.size < entries.size }
        }
    } catch (e: Exception) {
        Logger.w(tag, "Could not clear the pending deletes under ${mirrorRoot.name}: ${e.message}")
    }
}

/**
 * Moves under [to] what the lines written under [from] before the departure from it, whose line is at [line] with the
 * identity [key], are of, where the rename that departure is has put them under [to] on the device. Left under [from],
 * a folder the device keeps there, or has still to rename, was no longer told apart. True where the lines are under [to]
 * now, or there were none to move; false where the journal could not be rewritten, so they are still under [from].
 */
internal fun SafSyncEngine.carryDeletesUnder(line: String, key: String?, from: String, to: String): Boolean {
    val below = from + File.separator
    fun moved(path: String) = if (path.startsWith(below)) to + File.separator + path.removePrefix(below) else path
    // Where what a kept folder was sent went moves too ([sentTo]).
    fun movedKey(key: String?) = sentTo(key).takeIf { it.isNotEmpty() }?.let { sentThereKey(it.map(::moved)) } ?: key
    return try {
        rewriteDeleteJournal { entries ->
            fun departure(identity: String?) =
                entries.indexOfFirst { it.isDirectory && !it.kept && it.path == line && it.key == identity }
            // The line a finish of the departure takes ([clearDeletePending]).
            val at = departure(key).takeIf { it >= 0 } ?: departure(null)
            if (at < 0) return@rewriteDeleteJournal null
            entries.mapIndexed { index, entry ->
                if (index > at) entry
                else entry.copy(path = moved(entry.path), movedTo = entry.movedTo?.let(::moved), key = movedKey(entry.key))
            }.takeIf { it != entries }
        }
        true
    } catch (e: Exception) {
        Logger.w(tag, "Could not rewrite the pending-delete journal: ${e.message}")
        false
    }
}

/**
 * Finishes, for each folder whose rename the listing shows landed on the device, what the job that sent the rename does
 * once the device has renamed: the journal's lines under the old name move under the new one ([carryDeletesUnder]), and
 * so do the record's rows and the folders it holds ([moveRecordedUnder]). A process that ended between the device's
 * rename and the end of that job left them under a name the device no longer holds, where an open found no document, let
 * the lines go, and the file the person had removed came back from under the new name; a line with no copy of its own
 * is weighed against the record's row at its name, so rows left behind had the same effect. Nothing is done twice: what
 * has moved is not moved again.
 *
 * Landed means that nothing is held at the old name, that the device holds a folder at the name the departure went to,
 * or at the first of the names a folder renamed again passes through that it holds, that the folder of the departure's
 * identity is in the mirror where the renames written down leave it, or was removed there, and that the device held a
 * folder at the old name, which a file the record names under it shows, or the tag the record keeps for it
 * ([FolderTags]): a name the device never held, as one a folder renamed away and back passes through, has neither. A
 * folder holding no file has only the tag to show it. One the device has between the two steps of a move under a new
 * name ([halfway]) has landed there: it is found in the mirror by its identity where a folder above it was renamed
 * after the line was written, and where the app made a folder at the old name for one that had left it, which has no
 * tag, the record's mention of that name shows the device held it. True where a carry was tried, so the journal is to
 * be read again. This reads the record itself and leaves what the open reads of it to be read after, so that it finds
 * the rows where the device holds the files.
 *
 * Throws [PendingRemovalsUnsavedException] where the lines or the rows cannot be saved under the new name. The open
 * must not go on then: it would copy back, from under the new name, what the person had removed, and write a record
 * that no longer tells the next open the folder was renamed.
 */
private fun SafSyncEngine.carryToLandedRenames(
    mirrorDir: File, lines: List<PendingDelete>, listed: Map<String, DocumentInfo>, known: (String) -> Boolean,
): Boolean {
    val prefix = mirrorDir.absolutePath + File.separator
    val record = File(mirrorDir.path + SYNCED_RECORD_SUFFIX)
    var current = lines
    var tried = false
    val carried = HashSet<Pair<String, String?>>()
    // Where the mirror has each folder the lines are of, by its identity.
    val inMirror by lazy { directoriesWith(mirrorDir, lines.mapNotNullTo(HashSet()) { it.key }) { it.toString() } }
    data class LandedCandidate(
        val line: PendingDelete,
        val passed: List<HeardHop>,
        val finalDest: String,
        /** The mirror's folder that the one between two steps was made for, where the record has no tag for it. */
        val madeFor: File?,
    )
    repeat(lines.size) {
        // The device's folders as the record has them. A folder on its way is not recorded at a name it can have
        // between two steps, so one recorded there is another.
        val recorded = readDeviceFolders(record)?.tags.orEmpty()
        val candidates = ArrayList<LandedCandidate>()
        for (line in current) {
            if (!line.isDirectory || line.kept || !line.path.startsWith(prefix)) continue
            if (line.path to line.key in carried) continue
            // By itself where another folder's departure stands between. Only of one the mirror has at its destination, or
            // that was removed there.
            val hops = (heardHops(line, current) ?: line.movedTo?.let { listOf(HeardHop(line.path, it, line.path, line.key)) })
                ?.takeIf { list -> list.all { it.from.startsWith(prefix) && it.to.startsWith(prefix) } }
                ?: continue
            val old = line.path.removePrefix(prefix)
            // The folder is in the mirror where the renames written down leave it, which is the last of its names. One a
            // folder above it took elsewhere since is found by its identity, and only between the two steps of a move.
            val named = File(hops.last().to)
            val elsewhere = directoryKeyOf(named)?.toString() != line.key &&
                current.none { it.path == hops.last().to && it.key == line.key && it.movedTo == null }
            // The hops up to the first the device holds a folder at: it took those renames and not the ones after.
            val passed = ArrayList<HeardHop>()
            for (hop in hops) {
                val fromName = hop.from.removePrefix(prefix)
                if (!known(fromName) || fromName in listed) break
                val between = halfway(File(line.path), File(hop.to))
                    .filter { nothingAt(File(it)) && it.removePrefix(prefix) !in recorded }
                val at = (listOf(hop.to) + between).firstOrNull { listed[it.removePrefix(prefix)]?.isDirectory == true }
                passed += hop.copy(to = at ?: hop.to)
                if (at != null) break
            }
            val finalDest = passed.lastOrNull()?.to?.removePrefix(prefix) ?: continue
            if (listed[finalDest]?.isDirectory != true) continue
            val betweenSteps = passed.last().to != hops[passed.size - 1].to
            val arrival = named.takeUnless { elsewhere }
                ?: line.key?.takeIf { betweenSteps }?.let { inMirror[it] }
                ?: continue
            if (!heldFolderAt(record, old, arrival, betweenSteps)) continue
            val untagged = betweenSteps && recorded[old] == "" &&
                directoryKeyOf(arrival)?.toString() == line.key
            candidates += LandedCandidate(line, passed, finalDest, arrival.takeIf { untagged })
        }
        if (candidates.isEmpty()) return tried
        // Carry an enclosing landed rename before any rename whose destination or hop target lies inside it,
        // otherwise the enclosing rename's moveRecordedUnder drops rows already carried into its subtree.
        fun enclosesDest(outer: LandedCandidate, inner: LandedCandidate): Boolean {
            val outerTargets = outer.passed.map { it.to.removePrefix(prefix) }
            return inner.passed.any { hop ->
                val target = hop.to.removePrefix(prefix)
                outerTargets.any { root -> target.startsWith("$root/") }
            }
        }
        val chosen = candidates.firstOrNull { candidate ->
            candidates.none { other -> other !== candidate && enclosesDest(other, candidate) }
        } ?: candidates.minBy { it.finalDest.count { ch -> ch == '/' } }
        carried += chosen.line.path to chosen.line.key
        for (hop in chosen.passed) {
            if (!carryDeletesUnder(hop.causePath, hop.causeKey, hop.from, hop.to) ||
                !moveRecordedUnder(File(hop.from), File(hop.to), directory = true)
            ) {
                throw PendingRemovalsUnsavedException()
            }
            tried = true
        }
        // Noted as that folder's, the open takes it on to where that one is.
        chosen.madeFor?.let { noteDeviceFolder(mirrorDir, File(chosen.passed.last().to), folderTags.ensure(it)) }
        current = pendingRemovals()
    }
    return tried
}

/** The names the device has a folder by between the two steps that take it from [from] to [to], in another folder and by another name. */
private fun halfway(from: File, to: File): List<String> =
    if (from.parent == to.parent || from.name == to.name) emptyList()
    else listOf(File(to.parent, from.name).path, File(from.parent, to.name).path)

/**
 * Whether the device held a folder at [old] when the record was last written, as it names a file under it or has the tag
 * of [arrival] for the folder at [old]: the one now at [arrival]. Found between the two steps of a move ([betweenSteps]),
 * the record's mention of [old] is enough: one the app made there for a folder that had left its name has no tag.
 */
private fun SafSyncEngine.heldFolderAt(record: File, old: String, arrival: File, betweenSteps: Boolean): Boolean {
    val rows = readSyncedRecord(record)?.takeIf { it.firstOrNull() == RECORD_HEADER }
    if (rows?.drop(1)?.any { unescapeRecordPath(splitRecordLine(it).first.substringBefore('\t')).startsWith("$old/") } == true) return true
    val tags = readDeviceFolders(record)?.tags.orEmpty()
    return betweenSteps && tags[old] == "" || folderTagProves(tags, old, arrival)
}

/**
 * Drops the departures of other folders the journal still holds from [name], once the device has taken the folder of
 * identity [occupant] there, in a document made for it or by a rename, and [alone] says it holds nothing else of that
 * name: what left the name before is not there, and its line would keep a rename written since under the name from
 * being sent ([Shadow]). What a folder kept there was to be sent ([sentTo]) goes with it.
 */
internal fun SafSyncEngine.dropDeparturesFrom(name: String, occupant: String, alone: () -> Boolean = { true }) {
    val under = name + File.separator
    fun stale(entry: PendingDelete) = entry.isDirectory && entry.path == name && entry.key != occupant ||
        entry.path.startsWith(under) && sentTo(entry.key).isNotEmpty()
    try {
        if (pendingRemovals().none(::stale) || !alone()) return
        rewriteDeleteJournal { entries -> entries.filterNot(::stale).takeIf { it.size < entries.size } }
    } catch (e: Exception) {
        Logger.w(tag, "Could not rewrite the pending-delete journal: ${e.message}")
    }
}

/**
 * [lines] with each departure of a folder from a name at which the device has a tagged folder, by the record, read as that
 * folder's: a line written without an identity takes that one's, or its tag where the mirror has it nowhere, and a line of
 * another folder, which the device never had there, is left out where one tells of the device's, as two can leave one name
 * before the device has heard of either. Added is a line for each folder that the mirror has at another name than the device
 * and of which none tells, as where the folder closed or the process ended with only a part of its moves handled.
 */
private fun SafSyncEngine.ofRecordedFolders(mirrorDir: File, lines: List<PendingDelete>): List<PendingDelete> {
    val prefix = mirrorDir.absolutePath + File.separator
    val tags = recordedFolders(mirrorDir).orEmpty().filterValues { it.isNotEmpty() }
    if (tags.isEmpty()) return lines
    fun tagOf(line: PendingDelete) =
        if (line.isDirectory && !line.kept) tags[line.path.removePrefix(prefix)].orEmpty() else ""
    val now = whereNow(mirrorDir, tags)
    fun folderOf(line: PendingDelete) = now[line.path.removePrefix(prefix)]
    val gone = goneAfter(lines)
    val keys = lines.filter { tagOf(it).isNotEmpty() }.mapNotNullTo(HashSet<Any>()) { it.key }
    val inMirror = directoriesWith(mirrorDir, keys) { it.toString() }.keys
    val own = lines.filterNot { line ->
        val key = folderOf(line)?.let(::directoryKeyOf)?.toString()
        when {
            tagOf(line).isEmpty() -> false
            line.key == null -> folderOf(line)?.path == line.path
            key != null -> line.key != key || line in gone
            else -> line !in gone && line.key in inMirror &&
                lines.any { it.path == line.path && (it in gone || it.key.orEmpty() !in inMirror) }
        }
    }.map { line ->
        if (tagOf(line).isEmpty() || line.key != null) line
        else line.copy(key = folderOf(line)?.let(::directoryKeyOf)?.toString() ?: tagOf(line))
    }
    // Ahead of the others, the deepest first, as what the device has is from before all they tell of.
    val told = own.mapTo(HashSet()) { it.path }
    val untold = now.mapNotNull { (path, folder) ->
        val key = folder?.takeIf { it.path != prefix + path && prefix + path !in told }?.let(::directoryKeyOf)
        // Not one that went with the folder it is in, nor one the device was given a copy of.
        val wentAlong = now[path.substringBeforeLast('/', "")]?.let { File(it, File(path).name) } == folder
        if (key == null || wentAlong || namesTagged(tags, tags.getValue(path)).size > 1) null
        else PendingDelete(prefix + path, isDirectory = true, wallClock(), 0, key.toString(), movedTo = folder.path)
    }.sortedByDescending { line -> line.path.count { it == File.separatorChar } }
    return untold + own
}

/**
 * Hands the open the removals pending under [mirrorDir] that still stand ([ChangesDuringOpen.removedEarlier]), so
 * phase 2 leaves each document on the device unread, as a removal recorded while the open runs, and the replay sends
 * its delete through the same checks of the device's bytes as any: against the copy a file's line carried, which is
 * at least as new as the one the record's row names, or else against the row's.
 *
 * Each departure is read as of the folder the record says the device has at the name ([ofRecordedFolders]). What the
 * journal says is checked against what the open now sees, and a line that no longer holds is let go:
 * - it was written after a folder left a name the device may still hold it under, at that name or under it, so it is
 *   of other folders ([Shadow]);
 * - it is of a folder removal the device declined, which is there to cast such a shadow and nothing else
 *   ([PendingDelete.kept]);
 * - something stands at the path again, which the person put there or the open will;
 * - a complete listing of the device has no document there, which is a removal the device has, or a name the open's
 *   own work took from the mirror; one the listing did not reach, or of a folder it did not read whole, is left for an
 *   open that reads it, and what it covers on the device unread meanwhile;
 * - the document there is of the other kind;
 * - no record could be read and its line carries no copy, so nothing vouches for any copy the removal took;
 * - a file for which neither its line nor the record's row holds a digest of the device's copy, which leaves nothing
 *   to show the device's copy is the one removed, or a document dated after the removal, written since by another app
 *   or by a save landing late;
 * - a folder with no identity, or whose identity is still in the mirror at another name and was not heard removed
 *   ([goneAfter]): a rename that did not reach the device, which where it was heard or a file proves it
 *   ([renamesPending]) is not a removal at all and is sent as the rename it is ([ChangesDuringOpen.renamedEarlier]),
 *   and otherwise is kept as two folders, since deleting the device's one would lose what the mirror never held of it,
 *   unless a complete listing shows the device's folder empty, or holding only what is removed with it, which is
 *   removed behind the rescan that makes the new name;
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
    unsafeNameFolders: Collection<String> = emptyList(),
) {
    val prefix = mirrorDir.absolutePath + File.separator
    val listed = documents.associateBy { it.relativePath }
    // Whether the listing says what the device holds at [relative].
    fun known(relative: String) = unlisted.none { it.isEmpty() || relative == it || relative.startsWith("$it/") } &&
        (listingComplete || relative in listed)
    fun readByRecord(): List<PendingDelete> {
        rewriteDeleteJournal { lines -> ofRecordedFolders(mirrorDir, lines).takeIf { it != lines } }
        return pendingRemovals()
    }
    val written = try {
        readByRecord()
    } catch (e: Exception) {
        Logger.w(tag, "Could not read the pending-delete journal: ${e.message}")
        return
    }
    // Outside the catch: where a rename's lines cannot follow it, the open fails rather than go on without them.
    val journal = if (carryToLandedRenames(mirrorDir, written, listed, ::known)) readByRecord() else written
    val read = journal.filter { it.path.startsWith(prefix) }
    if (read.isEmpty()) return
    val gone = goneAfter(journal)
    val keys: Set<Any> = read.mapNotNullTo(HashSet()) { entry -> entry.key.takeIf { entry.isDirectory } }
    val keysInMirror by lazy { directoriesWith(mirrorDir, keys) { it.toString() } }
    fun claimable(line: PendingDelete) = line.isDirectory && !line.kept && line.tries < MAX_DELETE_TRIES &&
        line !in gone && line.key?.let { it in keysInMirror } == true
    // What the device lists directly in each folder, and the lines by the name they are of.
    val under by lazy { listed.keys.groupBy { it.substringBeforeLast('/', "") } }
    val linesAt by lazy { read.groupBy { it.path.removePrefix(prefix) } }
    val emptied = HashMap<String, Boolean>()
    // What a folder's departure leaves unjudged of what was written after it ([Shadow]), where the device may hold the
    // departed folder still.
    val shadowed = shadowedBy(read, mirrorDir.absolutePath, ::claimable) { head ->
        val relative = head.path.removePrefix(prefix)
        val now = head.key?.takeIf { head !in gone }?.let { keysInMirror[it] }
        when {
            known(relative) && listed[relative]?.isDirectory != true -> null
            head.kept -> Shadow(head, ShadowMode.RENAMES)
            now == null -> Shadow(head, ShadowMode.FOLDERS)
            else -> Shadow(head, if (now.path != head.path) ShadowMode.ALL else ShadowMode.RENAMES)
        }
    }
    // Whether the device still holds at [doc] the copy of the file [entry] removed: nothing dated it since, and a digest
    // of it is on the line or the record's row.
    fun unchanged(entry: PendingDelete, doc: DocumentInfo) = (entry.deviceCopy() != null ||
        lineFor()?.get(escapeRecordPath(entry.path.removePrefix(prefix)))?.let { record()?.get(it) } != null) &&
        (doc.lastModified == 0L || doc.lastModified <= entry.seenAt)
    // Where in the journal the folder of [line] went to [arrival]: a removal at or under that name written before then is
    // of what stood there.
    fun wentThere(line: PendingDelete, arrival: File) =
        read.indexOfLast { it.movedTo == arrival.absolutePath }.takeIf { it >= 0 } ?: read.indexOf(line)
    // Whether the removal of a file whose name the folder of [line] then took, as `rm dist; mv dist.new dist` leaves
    // it, goes ahead of that rename.
    fun madeWay(line: PendingDelete, arrival: File): Boolean {
        val doc = listed[arrival.absolutePath.removePrefix(prefix)]?.takeIf { !it.isDirectory } ?: return false
        return read.subList(0, wentThere(line, arrival)).any {
            it.path == arrival.absolutePath && !it.isDirectory && !it.kept && it.tries < MAX_DELETE_TRIES &&
                it !in shadowed && unchanged(it, doc)
        }
    }
    // Renames that never reached the device, which the rescan after this open sends: neither offered as removals nor
    // let go, each line stays until its rename lands.
    val renames = record()?.takeIf { listingComplete && keys.isNotEmpty() }?.let { rows ->
        renamesPending(mirrorDir, read, gone, keysInMirror, listed, rows.keys, { it in shadowed }, ::madeWay)
    }.orEmpty()
    val renaming: MutableSet<PendingDelete> = Collections.newSetFromMap(IdentityHashMap<PendingDelete, Boolean>())
    // Where each goes, written on its line too, so that a death before it lands finds it though its files change.
    val destinations = IdentityHashMap<PendingDelete, String>()
    for ((line, arrival) in renames.values) {
        renaming += line
        destinations[line] = arrival.absolutePath
    }
    // Whether [relative] and its entire subtree were listed completely without skipped,
    // repeated, unreadable, or unsafe-named entries.
    fun subtreeListedCompletely(relative: String) =
        (listingComplete || unlisted.isNotEmpty()) &&
            unlisted.none { it.isEmpty() || it == relative || it.startsWith("$relative/") || relative.startsWith("$it/") } &&
            unsafeNameFolders.none { it == relative || it.startsWith("$relative/") }
    // Whether the device folder [relative] holds nothing that stays after this open's removals:
    // requires a complete tree listing (no unseen folder may hold this identity's rename), no
    // skipped/unlisted/unsafe-named entries under [relative], and every listed child removed or renamed.
    fun folderEmptied(relative: String, stands: (PendingDelete) -> Boolean?): Boolean =
        emptied.getOrPut(relative) {
            listingComplete &&
                subtreeListedCompletely(relative) &&
                under[relative].orEmpty().all { name ->
                    val child = listed.getValue(name)
                    if (child.isDirectory && name in renames) {
                        true
                    } else {
                        linesAt[name].orEmpty().any {
                            it.isDirectory == child.isDirectory && stands(it) == true
                        } && (!child.isDirectory || folderEmptied(name, stands))
                    }
                }
        }
    // Whether a device folder at [relative] whose name a local file now occupies will actually be
    // deleted by replay rather than refused by [directoryDeleteIsSafe]. Covers both explicit
    // per-child deletes (`rm -r`), moved-out folders (`MOVED_FROM` where only the folder line was
    // journaled and each listed file must match the previous record and predate the removal), and
    // child folders whose pending rename runs ahead of this folder's delete.
    fun folderClearForReplacement(
        relative: String,
        seenAt: Long,
        movedOut: Boolean,
        stands: (PendingDelete) -> Boolean?,
    ): Boolean {
        if (!subtreeListedCompletely(relative)) return false
        return under[relative].orEmpty().all { name ->
            val child = listed.getValue(name)
            if (child.isDirectory) {
                if (name in renames) {
                    true
                } else {
                    val dirLines = linesAt[name].orEmpty().filter { it.isDirectory }
                    val standingMovedOut = dirLines.firstOrNull { !it.unlinked && stands(it) == true }
                    val childMovedOut = movedOut || standingMovedOut != null
                    val childSeenAt = if (!movedOut && standingMovedOut != null) standingMovedOut.seenAt else seenAt
                    (movedOut || dirLines.any { stands(it) == true }) &&
                        folderClearForReplacement(name, childSeenAt, childMovedOut, stands)
                }
            } else {
                val fileLines = linesAt[name].orEmpty().filter { !it.isDirectory }
                if (fileLines.isNotEmpty()) {
                    fileLines.any { stands(it) == true }
                } else {
                    movedOut &&
                        lineFor()?.get(escapeRecordPath(name))?.let { record()?.get(it) } != null &&
                        (child.lastModified == 0L || child.lastModified <= seenAt)
                }
            }
        }
    }
    // Whether [entry] is offered as a removal (true), let go (false) or left for a later open (null).
    fun stands(entry: PendingDelete): Boolean? {
        val relative = entry.path.removePrefix(prefix)
        val doc = listed[relative]
        val by = shadowed[entry]
        return when {
            // Let go once the name it is shadowed from is listed.
            by != null -> if (known(by.path.removePrefix(prefix))) false else null
            // Held while the rename of a folder above it is still to be sent, which this open leaves out of the mirror.
            entry.kept -> if (known(relative) && renames.keys.none { relative.startsWith("$it/") }) false else null
            entry.tries >= MAX_DELETE_TRIES -> false
            // Something of its kind at the name undoes the removal. A folder made at a removed file's name is not that
            // file back, nor a file at a removed folder's: the removal goes first ([ChangesDuringOpen.replaces]).
            // A name no path can be made of, as a damaged journal's, is not one to remove either.
            !nothingAt(File(entry.path)) && !otherKindAt(File(entry.path), entry.isDirectory) -> false
            // A file listed is what the device holds there, whatever else could not be listed; a folder may hold more.
            // If a local file already stands at a listed device folder whose subtree is unlisted, let the removal go
            // rather than holding it in [removedDirectories], so phase 2 sets the file aside immediately instead of
            // trapping it unpreserved across opens.
            (doc == null || entry.isDirectory) &&
                unlisted.any { it.isEmpty() || relative == it || relative.startsWith("$it/") } ->
                if (doc != null && entry.isDirectory && doc.isDirectory && otherKindAt(File(entry.path), isDirectory = true)) {
                    false
                } else {
                    null
                }
            doc == null -> if (listingComplete) false else null
            doc.isDirectory != entry.isDirectory -> false
            record() == null && (entry.isDirectory || entry.deviceCopy() == null) -> false
            !entry.isDirectory -> unchanged(entry, doc)
            // A folder the device holds nothing in that stays has nothing to lose whichever way its identity came to be
            // elsewhere: renamed, or taken by the next folder made after it was removed, as `/data` does. What stays is
            // what the journal does not remove, each name with a line that stands, as the open judges it here.
            // When a file now stands at the folder's name, offering a delete that the device will refuse leaves phase 2
            // skipping [clearKindConflict] for a removal that never runs; offer it only when replay can clear the tree.
            // One removed outright before it could be asked for its identity is as gone as any.
            else -> (entry.key != null || entry.unlinked) &&
                (entry in gone || entry.key?.let { it in keysInMirror } != true || folderEmptied(relative, ::stands)) &&
                (!otherKindAt(File(entry.path), isDirectory = true) ||
                    folderClearForReplacement(relative, entry.seenAt, movedOut = !entry.unlinked, ::stands))
        }
    }
    // Such removals an earlier open or process still has pending.
    val waiting = read.filter { sentTo(it.key).isNotEmpty() }.groupBy { it.path }
    // A folder made at the name of one the device keeps, sent into it and renamed as the process ended, is not renamed
    // there, which took the kept folder along: what it sent is removed instead, each once its new place has it.
    val sentThere = read.flatMap { line ->
        val head = shadowed[line]?.takeIf { it.kept && isWithin(line.path, it.path) }
        val now = line.key?.let { keysInMirror[it] }
        if (head == null || now == null) emptyList()
        else sentUnder(File(line.path), now, mirrorDir, head.path, line.seenAt)
    // Two folders can have left one name, one before an earlier open: what was sent from it goes once each new place
    // holds it.
    }.groupBy { it.path }.mapNotNull { (path, claims) ->
        val earlier = waiting[path].orEmpty()
        val places = (earlier + claims).flatMap { sentTo(it.key) }.distinct()
        // Written whatever the open cannot judge yet, as the rename it comes from is let go before then.
        claims.last().copy(key = sentThereKey(places))
            .takeIf { new -> earlier.none { sentTo(it.key) == places } && stands(new) != false }
    }
    writeDeletesPending(sentThere)
    // Another folder made at the name of one moved out undoes the removal of the folder itself. What the device holds in
    // it still, and the mirror nowhere, goes each on its own, by a key no folder of the mirror has. Not what another app
    // has put there: a folder the mirror held has a tag, and of a file [stands] asks the record.
    val tags by lazy { recordedFolders(mirrorDir) }
    val leftUnder = read.filter { line ->
        line.isDirectory && !line.kept && line !in shadowed && line !in renaming && line.key != null &&
            (line in gone || keysInMirror[line.key].let { it == null || it.path == line.path }) &&
            isAnotherFolder(File(line.path), line.key) { tags?.get(line.path.removePrefix(prefix)) }
    }.flatMap { line ->
        val folder = line.path.removePrefix(prefix) + "/"
        listed.values.filter {
            it.relativePath.startsWith(folder) && !(it.isDirectory && tags?.get(it.relativePath).isNullOrEmpty())
        }.mapNotNull { doc ->
            val file = File(mirrorDir, doc.relativePath)
            val key = if (doc.isDirectory) line.key + "/" + doc.relativePath.removePrefix(folder) else null
            PendingDelete(file.path, doc.isDirectory, line.seenAt, 0, key, of = line.key).takeIf { new ->
                linesAt[doc.relativePath].orEmpty().all { it in shadowed } && stands(new) != false
            }
        }
    }
    writeDeletesPending(leftUnder)
    // Each takes the place of what waited at its name.
    val replaced = sentThere.flatMap { waiting[it.path].orEmpty() }
    val offered = ArrayList<PendingDelete>()
    // Left for an open that can judge them, with what they cover on the device meanwhile.
    val held = ArrayList<PendingDelete>()
    val dropped = ArrayList(replaced)
    for (entry in sentThere + leftUnder + read) {
        if (entry in renaming || entry in replaced) continue
        when (stands(entry)) {
            true -> offered += entry
            false -> {
                dropped += entry
                // It comes back, as nothing tells which folder left the name.
                val name = entry.path.removePrefix(prefix)
                if (entry.isDirectory && entry.key == null && entry !in shadowed && linesAt[name].orEmpty().none { it.kept } &&
                    nothingAt(File(entry.path)) && listed[name]?.isDirectory == true
                ) announceDeleteRefused(File(entry.path))
            }
            // Neither a line of other folders ([Shadow]) nor one kept for that is a removal still to be sent.
            null -> if (!entry.kept && entry !in shadowed) held += entry
        }
    }
    // A folder's removal goes behind the rename of a folder inside it, as heard, the rename first: sent ahead of it, the
    // device refused the delete for what the folder holds unread there, which the rename carries out, and the folder
    // stayed, and then the rename of its inner folder was made anew from the mirror without its history.
    // The same for a folder whose identity the mirror holds at another name and that the device holds nothing in that
    // stays: the rescan makes that name on the device where it is not held, which nothing else here does for an empty
    // folder.
    val behind = offered.filter { entry ->
        entry.isDirectory && (entry.path.removePrefix(prefix).let { folder -> renames.keys.any { it.startsWith("$folder/") } } ||
            entry.key?.let { it in keysInMirror } == true && entry !in gone)
    }
    // Deepest first, as the kernel tells of a removal: a folder's delete sent ahead of what is under it took that
    // along, and each file's own delete then read no bytes there and was told of as kept on the device.
    fun deepestFirst(lines: List<PendingDelete>) = lines.sortedByDescending { entry -> entry.path.count { it == File.separatorChar } }
    changes.removedEarlier(deepestFirst(offered.filterNot(behind::contains)), openEventClock())
    changes.removedBehindRenames(deepestFirst(behind))
    changes.leftOnDevice(held)
    changes.keptEarlier = read.filter { line ->
        line.kept && line.path.removePrefix(prefix).let { !known(it) || listed[it]?.isDirectory == true }
    }
    renames.forEach { (old, rename) ->
        directoryKeyOf(rename.second)?.let { changes.renamedEarlier(File(mirrorDir, old), rename.second, it) }
        // A removal written below the new name, or of a file at it, before the folder went there is of what stood at it,
        // and goes first.
        val (line, arrival) = rename
        changes.removedAheadOfRename(
            read.subList(0, wentThere(line, arrival)).filter {
                it.path == arrival.absolutePath && !it.isDirectory || it.path.startsWith(arrival.absolutePath + File.separator)
            },
        )
    }
    if (offered.isNotEmpty() || dropped.isNotEmpty() || renaming.isNotEmpty()) {
        Logger.i(
            tag,
            "Pending deletes in ${mirrorDir.name}: ${offered.size} sent again, ${dropped.size} let go, " +
                "${renaming.size} sent as renames",
        )
    }
    try {
        rewriteDeleteJournal { now ->
            // Found by value: lines that compare equal stand for each other.
            val at = HashMap<PendingDelete, ArrayDeque<Int>>()
            now.forEachIndexed { index, entry -> at.getOrPut(entry) { ArrayDeque() }.add(index) }
            val kept = ArrayList<PendingDelete?>(now)
            var changed = false
            fun replace(entry: PendingDelete, with: PendingDelete?) {
                val index = at[entry]?.removeFirstOrNull() ?: return
                kept[index] = with
                changed = true
            }
            for (entry in offered + renaming) {
                replace(entry, entry.copy(tries = entry.tries + 1, movedTo = destinations[entry] ?: entry.movedTo))
            }
            for (entry in dropped) replace(entry, null)
            kept.filterNotNull().takeIf { changed }
        }
    } catch (e: Exception) {
        Logger.w(tag, "Could not write the pending-delete journal back: ${e.message}")
    }
}
