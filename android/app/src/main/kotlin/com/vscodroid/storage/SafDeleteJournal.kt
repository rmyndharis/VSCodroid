package com.vscodroid.storage

import android.os.FileObserver
import com.vscodroid.util.Logger
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import com.vscodroid.storage.SafSyncEngine.ChangesDuringOpen
import com.vscodroid.storage.SafSyncEngine.Companion.DELETES_PENDING_FILE
import com.vscodroid.storage.SafSyncEngine.Companion.DELETE_JOURNAL_COMPACT_BYTES
import com.vscodroid.storage.SafSyncEngine.Companion.IN_ISDIR
import com.vscodroid.storage.SafSyncEngine.Companion.MAX_DELETE_TRIES
import com.vscodroid.storage.SafSyncEngine.Companion.PARTIAL_SUFFIX
import com.vscodroid.storage.SafSyncEngine.Companion.deleteJournalLock
import com.vscodroid.storage.SafSyncEngine.Companion.escapeRecordPath
import com.vscodroid.storage.SafSyncEngine.Companion.shouldWriteBack
import com.vscodroid.storage.SafSyncEngine.Companion.unescapeRecordPath

// Pending-delete journal helpers for [SafSyncEngine]: the removals the person made in a mirror, kept on disk until
// the device folder has them. Until a removal reached the device it lived only in memory, in the write-back queue,
// a folder's departure window or an open's recording, and a process that died first, or a close that dropped it,
// left the next open nothing to tell it by: the open copied the device's document back into the editor.

/**
 * A removal of [path] seen at [seenAt] ([SafSyncEngine.wallClock]) that the device folder may not have, with the
 * identity of the directory removed ([key], its file key as text) and how many opens have offered it ([tries]).
 */
internal data class PendingDelete(
    val path: String,
    val isDirectory: Boolean,
    val seenAt: Long,
    val tries: Int,
    val key: String?,
)

internal fun SafSyncEngine.deleteJournal(): File = File(context.filesDir, DELETES_PENDING_FILE)

/** The append stream of the journal, for the path it was opened on; guarded by [deleteJournalLock]. */
private var appender: FileOutputStream? = null
private var appenderPath: String? = null

/** The size past which the next line written rewrites the journal without its finished lines; guarded by [deleteJournalLock]. */
private var compactAbove = DELETE_JOURNAL_COMPACT_BYTES

/**
 * Writes that the person removed [file] from its mirror, before anything is sent ([PendingDelete]). [key] is a
 * directory's identity ([SafSyncEngine.directoryKeyOf]), which tells a folder removed from one renamed when an open
 * reads the line ([feedPendingDeletes]). One write to a stream kept open, because the watcher's thread does this for
 * every removal it hears and a slow one lets the kernel's queue of events overflow.
 */
internal fun SafSyncEngine.noteDeletePending(file: File, isDirectory: Boolean, key: Any?) =
    appendDeleteLine(addLine(PendingDelete(file.absolutePath, isDirectory, wallClock(), 0, key?.toString())))

/**
 * [noteDeletePending] for a removal the watcher or a recording heard, [event] on [file] under [mirrorRoot]: a delete
 * or a move away of what the write-back sends, and nothing else.
 */
internal fun SafSyncEngine.noteIfRemoval(event: Int, file: File, mirrorRoot: File, key: () -> Any?) {
    val type = event and FileObserver.ALL_EVENTS
    if (type != FileObserver.DELETE && type != FileObserver.MOVED_FROM) return
    val isDirectory = (event and IN_ISDIR) != 0
    if (!shouldWriteBack(file.toRelativeString(mirrorRoot), isDirectory)) return
    noteDeletePending(file, isDirectory, if (isDirectory) key() else null)
}

/** Writes that the removal of [path] is done with: sent, declined, or no longer wanted. */
internal fun SafSyncEngine.clearDeletePending(path: String) = appendDeleteLine("R\t${escapeRecordPath(path)}\t.")

/**
 * One line, each written after a line break of its own and ended with a field holding a dot, so a line a death cut
 * short is told by its missing end and never runs into the next.
 */
private fun addLine(entry: PendingDelete): String = listOf(
    "A", escapeRecordPath(entry.path), if (entry.isDirectory) "D" else "F", entry.seenAt.toString(),
    entry.tries.toString(), entry.key?.let(::escapeRecordPath) ?: "", ".",
).joinToString("\t")

private fun SafSyncEngine.appendDeleteLine(line: String) = synchronized(deleteJournalLock) {
    try {
        val journal = deleteJournal()
        val out = appender?.takeIf { appenderPath == journal.path && journal.isFile } ?: run {
            closeAppender()
            FileOutputStream(journal, true).also {
                appender = it
                appenderPath = journal.path
            }
        }
        out.write("\n$line".toByteArray(Charsets.UTF_8))
        if (journal.length() > compactAbove) rewriteDeleteJournal(readDeleteJournal().values)
    } catch (e: Exception) {
        closeAppender()
        Logger.w(tag, "Could not write the pending-delete journal: ${e.message}")
    }
}

private fun closeAppender() {
    runCatching { appender?.close() }
    appender = null
    appenderPath = null
}

/**
 * The pending removals, in the order last written, the last line for a path deciding it. Caller holds
 * [deleteJournalLock].
 */
internal fun SafSyncEngine.readDeleteJournal(): LinkedHashMap<String, PendingDelete> {
    val entries = LinkedHashMap<String, PendingDelete>()
    val journal = deleteJournal()
    if (!journal.isFile) return entries
    journal.forEachLine(Charsets.UTF_8) { line ->
        val fields = line.split('\t')
        if (fields.last() != ".") return@forEachLine
        if (fields[0] == "R" && fields.size == 3) {
            entries.remove(unescapeRecordPath(fields[1]))
        } else if (fields[0] == "A" && fields.size == 7 && (fields[2] == "F" || fields[2] == "D")) {
            val seenAt = fields[3].toLongOrNull() ?: return@forEachLine
            val tries = fields[4].toIntOrNull() ?: return@forEachLine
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
 * Replaces the journal with [entries] in one step, or leaves it as it was, as [SafSyncEngine.rewriteJournal] does
 * for the upload journal. Caller holds [deleteJournalLock].
 */
private fun SafSyncEngine.rewriteDeleteJournal(entries: Collection<PendingDelete>) {
    closeAppender()
    val journal = deleteJournal()
    if (entries.isEmpty()) {
        journal.delete()
        compactAbove = DELETE_JOURNAL_COMPACT_BYTES
        return
    }
    val tmp = File(journal.parentFile, journal.name + PARTIAL_SUFFIX)
    tmp.writeText(entries.joinToString("") { "\n" + addLine(it) }, Charsets.UTF_8)
    if (!tmp.renameTo(journal)) {
        tmp.delete()
        throw IOException("Could not replace the pending-delete journal")
    }
    // Twice what is still pending, so a journal of many removals not yet sent is not rewritten at every line.
    compactAbove = maxOf(DELETE_JOURNAL_COMPACT_BYTES, 2 * journal.length())
}

/**
 * Drops every pending removal under [mirrorRoot], for when the mirror itself is going away: the path is the one the
 * same folder gets again when it is granted again, and a removal kept from before would be offered to a copy that
 * never had it ([SafSyncEngine.clearUploadsUnder] gives the whole of that reasoning).
 */
internal fun SafSyncEngine.clearDeletesUnder(mirrorRoot: File) = synchronized(deleteJournalLock) {
    try {
        val prefix = mirrorRoot.absolutePath + File.separator
        val entries = readDeleteJournal()
        if (entries.keys.any { it.startsWith(prefix) }) {
            rewriteDeleteJournal(entries.values.filterNot { it.path.startsWith(prefix) })
        }
    } catch (e: Exception) {
        Logger.w(tag, "Could not clear the pending deletes under ${mirrorRoot.name}: ${e.message}")
    }
}

/**
 * Hands the open the removals pending under [mirrorDir] that still stand ([ChangesDuringOpen.removedEarlier]), so
 * phase 2 leaves each document on the device unread, as a removal recorded while the open runs, and the replay sends
 * its delete through the same checks of the device's bytes as any.
 *
 * What the journal says is checked against what the open now sees, and a line that no longer holds is let go:
 * - something stands at the path again, which the person put there or the open will;
 * - a complete listing of the device has no document there, which is a removal the device has, or a name the open's
 *   own work took from the mirror; one the listing did not reach is left as it is, for an open that reads it;
 * - the document there is of the other kind;
 * - no record could be read, so nothing vouches for any copy the removal took;
 * - a file whose record row has no digest, which leaves nothing to show the device's copy is the one removed, or a
 *   document dated after the removal, written since by another app or by a save landing late;
 * - a folder with no identity, or whose identity is still in the mirror at another name, which is a rename that did
 *   not reach the device (kept as two folders, as before: deleting the device's one would lose what the mirror never
 *   held of it);
 * - [MAX_DELETE_TRIES] opens have offered it already.
 *
 * Each line offered counts one try, written back before phase 2 begins; a line written or changed meanwhile is left
 * as it now is.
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
    val read = synchronized(deleteJournalLock) {
        try {
            readDeleteJournal().values.filter { it.path.startsWith(prefix) }
        } catch (e: Exception) {
            Logger.w(tag, "Could not read the pending-delete journal: ${e.message}")
            return
        }
    }
    if (read.isEmpty()) return
    val listed = documents.associateBy { it.relativePath }
    val keys: Set<Any> = read.mapNotNullTo(HashSet()) { entry -> entry.key.takeIf { entry.isDirectory } }
    val keysInMirror by lazy { directoriesWith(mirrorDir, keys) { it.toString() }.keys }
    val offered = ArrayList<PendingDelete>()
    val dropped = ArrayList<PendingDelete>()
    for (entry in read) {
        val relative = entry.path.removePrefix(prefix)
        val doc = listed[relative]
        val stands: Boolean? = when {
            entry.tries >= MAX_DELETE_TRIES -> false
            Files.exists(File(entry.path).toPath(), LinkOption.NOFOLLOW_LINKS) -> false
            unlisted.any { it.isEmpty() || relative == it || relative.startsWith("$it/") } -> null
            doc == null -> if (listingComplete) false else null
            doc.isDirectory != entry.isDirectory -> false
            record() == null -> false
            !entry.isDirectory -> lineFor()?.get(escapeRecordPath(relative))?.let { record()?.get(it) } != null &&
                (doc.lastModified == 0L || doc.lastModified <= entry.seenAt)
            else -> entry.key != null && entry.key !in keysInMirror
        }
        when (stands) {
            true -> offered += entry
            false -> dropped += entry
            null -> Unit
        }
    }
    changes.removedEarlier(offered.map { File(it.path) to it.isDirectory }, openEventClock())
    if (offered.isNotEmpty() || dropped.isNotEmpty()) {
        Logger.i(tag, "Pending deletes in ${mirrorDir.name}: ${offered.size} sent again, ${dropped.size} let go")
    }
    synchronized(deleteJournalLock) {
        try {
            val now = readDeleteJournal()
            var changed = false
            for (entry in offered) if (now[entry.path] == entry) {
                now[entry.path] = entry.copy(tries = entry.tries + 1)
                changed = true
            }
            for (entry in dropped) if (now[entry.path] == entry) {
                now.remove(entry.path)
                changed = true
            }
            if (changed) rewriteDeleteJournal(now.values)
        } catch (e: Exception) {
            Logger.w(tag, "Could not write the pending-delete journal back: ${e.message}")
        }
    }
}
