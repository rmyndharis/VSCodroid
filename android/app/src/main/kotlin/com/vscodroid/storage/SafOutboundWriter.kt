package com.vscodroid.storage

import android.net.Uri
import android.os.FileObserver
import android.os.SystemClock
import android.provider.DocumentsContract
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import com.vscodroid.util.Logger
import com.vscodroid.util.roomShortfall
import java.io.File
import java.io.FileDescriptor
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.OutputStream
import java.io.PushbackInputStream
import java.nio.channels.Channels
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.OpenOption
import java.nio.file.Path
import java.nio.file.SecureDirectoryStream
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributeView
import java.nio.file.attribute.BasicFileAttributes
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.LockSupport
import kotlin.concurrent.thread
import com.vscodroid.storage.SafSyncEngine.Companion.COPY_BUFFER_SIZE
import com.vscodroid.storage.SafSyncEngine.Companion.RENAME_PAIR_WINDOW_MS
import com.vscodroid.storage.SafSyncEngine.Companion.WRITEBACK_POLL_MS
import com.vscodroid.storage.SafSyncEngine.Companion.HELD_BACK_RETRY_FIRST_MS
import com.vscodroid.storage.SafSyncEngine.Companion.HELD_BACK_RETRY_MAX_MS
import com.vscodroid.storage.SafSyncEngine.Companion.IN_ISDIR
import com.vscodroid.storage.SafSyncEngine.Companion.uploadJournalLock
import com.vscodroid.storage.SafSyncEngine.Companion.documentAccess
import com.vscodroid.storage.SafSyncEngine.Companion.claimProviderMutation
import com.vscodroid.storage.SafSyncEngine.Companion.claimProviderMutationWithin
import com.vscodroid.storage.SafSyncEngine.Companion.directoryKeyOf
import com.vscodroid.storage.SafSyncEngine.Companion.nothingAt
import com.vscodroid.storage.SafSyncEngine.Companion.ownsProviderMutation
import com.vscodroid.storage.SafSyncEngine.Companion.releaseProviderMutation
import com.vscodroid.storage.SafSyncEngine.Companion.shouldWriteBack
import com.vscodroid.storage.SafSyncEngine.Companion.documentWriteKey
import com.vscodroid.storage.SafSyncEngine.Companion.anotherMirrorWritesDocument
import com.vscodroid.storage.SafSyncEngine.Companion.withStableDocumentRead
import com.vscodroid.storage.SafSyncEngine.Companion.SYNCED_RECORD_SUFFIX
import com.vscodroid.storage.SafSyncEngine.Companion.RECORD_HEADER
import com.vscodroid.storage.SafSyncEngine.Companion.splitRecordLine
import com.vscodroid.storage.SafSyncEngine.Companion.unescapeRecordPath
import com.vscodroid.storage.SafSyncEngine.Companion.supersededByLaterJob
import com.vscodroid.storage.SafSyncEngine.Companion.parentPathOf
import com.vscodroid.storage.SafSyncEngine.Companion.MAX_WATCHED_DIRECTORIES
import com.vscodroid.storage.SafSyncEngine.Companion.MAX_FILE_SIZE
import com.vscodroid.storage.SafSyncEngine.Companion.UNANSWERED_SIZE
import com.vscodroid.storage.SafSyncEngine.Companion.MAX_UPLOAD_ENTRIES
import com.vscodroid.storage.SafSyncEngine.Companion.SKIP_DIRECTORIES
import com.vscodroid.storage.SafSyncEngine.Companion.isSafeSegment
import com.vscodroid.storage.SafSyncEngine.Companion.uploadPlan
import com.vscodroid.storage.SafSyncEngine.Companion.sha256
import com.vscodroid.storage.SafSyncEngine.Companion.readFully
import com.vscodroid.storage.SafSyncEngine.Companion.isLink
import com.vscodroid.storage.SafSyncEngine.Companion.watchableDirectories

// Outbound mirror-to-SAF write-back loop, validation, and held-back retry helpers for [SafSyncEngine].

/**
 * Preserves device bytes that do not match the last delivered or imported digest.
 * Missing, equal, and changed metadata all require byte proof before replacement.
 * An unavailable preservation copy holds the save for [retryHeldBack]; unknown
 * documents are preserved when [preserveUnknown] is requested.
 *
 * Comparison reads at most the baseline length and one buffer. Preservation follows
 * the ordinary copy policy: reported oversize documents are refused, unknown sizes
 * are copied whole, and unanswered metadata uses [MAX_FILE_SIZE]. A document changed
 * by another app after preservation but before the write remains a provider race.
 */
internal fun SafSyncEngine.keepsDeviceEdit(
    localFile: File,
    docUri: Uri,
    mirrorRoot: File,
    access: OutboundAccess? = null,
    preserveUnknown: Boolean = false,
): Boolean {
    if (withCurrentMemory(access) { true } != true) {
        announceLost(localFile)
        return true
    }
    // Settled again by whatever this answers: a save that goes ahead ends the hold, and
    // one held back once more waits longer before it is tried again.
    val held = withCurrentMemory(access) {
        val removed = heldBack.remove(localFile.absolutePath)?.takeUnless { it.sent }
        if (removed != null) {
            settledHeldWait[localFile.absolutePath] = removed.wait
        } else {
            settledHeldWait.remove(localFile.absolutePath)
        }
        removed
    }
    val kept = if (anotherMirrorWritesDocument(docUri, mirrorRoot)) {
        DeviceCopyOutcome.IN_FLIGHT
    } else {
        val now = deviceMovedPast(localFile, docUri, access) ?: if (
            preserveUnknown && !deviceSeen.containsKey(localFile.absolutePath)
        ) {
            deviceStamp(docUri) ?: (0L to UNANSWERED_SIZE)
        } else return false
        // A write of this app's own that was cut short left its journal line standing, and the device document holds the leading bytes of the mirror file and nothing
        // else. Nothing is kept by setting those aside: every byte of them is in the file about to be written. The line alone proves nothing about what touched the document
        // since, so the bytes are read, as the first open does it for the same line (deviceIsTruncatedMirror). A line whose writes never handed the provider a stream
        // stands for no bytes of this app's (partlyWrittenUploads), and a size that is 0 or unanswered rules nothing out.
        if (localFile.absolutePath in partlyWrittenUploads() && deviceIsTruncatedMirror(docUri, localFile, mirrorRoot, now.second)) return false
        setAsideDeviceCopy(
            DocumentInfo(docUri, "", localFile.name, false, now.second, now.first),
            localFile,
            mirrorRoot,
            access,
        )
    }
    if (kept == DeviceCopyOutcome.PRESERVED || kept == DeviceCopyOutcome.IDENTICAL) return false
    Logger.w(
        tag,
        if (kept == DeviceCopyOutcome.IN_FLIGHT) {
            "Not writing ${localFile.name} back: its device copy was involved in another write"
        } else {
            "Not writing ${localFile.name} back: its device copy changed since this app " +
                "last read or wrote it and could not be set aside"
        },
    )
    val wait =
        held?.let { minOf(it.wait * 2, HELD_BACK_RETRY_MAX_MS) } ?: HELD_BACK_RETRY_FIRST_MS
    withCurrentMemory(access) {
        settledHeldWait.remove(localFile.absolutePath)
        announceLost(localFile)
        heldBack[localFile.absolutePath] =
            HeldBackSave(docUri, SystemClock.elapsedRealtime() + wait, wait)
    }
    return true
}


/** Returns metadata for a version not proved equal to the last known device bytes. */
internal fun SafSyncEngine.deviceMovedPast(localFile: File, docUri: Uri, access: OutboundAccess? = null): Pair<Long, Long>? {
    val seen = deviceSeen[localFile.absolutePath] ?: return null
    // A missing or unchanged timestamp cannot distinguish another application's bytes.
    val now = deviceStamp(docUri) ?: (0L to UNANSWERED_SIZE)
    // Read at any length a set-aside could still keep, a missing size column's 0 and an
    // unanswered query's length included: a reported length can lag the bytes, as on a
    // provider that reports a write's new time before its new length, and skipping the
    // read there kept a copy of the previous save. Past [MAX_FILE_SIZE] only at the
    // digested length, because a document another app grew that far was read in full at
    // every save and each save was held back anyway.
    val held = if (now.second == seen.length || now.second <= MAX_FILE_SIZE) knownOnDevice(seen, docUri) else null
    if (held != null) {
        // What was sent before this and not confirmed can still arrive, so an earlier text found leaves the entry alone,
        // and so does a document made for this file and still empty, which [settleSent] tells from any other by it.
        if (held === seen && seen !== EMPTY_DOCUMENT) withCurrentMemory(access) {
            deviceSeen.replace(localFile.absolutePath, seen, DeviceState(now, seen.sha256, seen.length))
        }
        return null
    }
    // The device now holds what this engine has not read, and the stamp it compared
    // against no longer says anything: kept, it let a held-back save's try, the next
    // save, a delete, or a file made again after a declined delete go over that version
    // unread once a stamp query went unanswered, or once the provider reported the old
    // stamp again. So no stamp, as for a copy an open could not place, and only the
    // bytes answer from here. Only mark the snapshot read above: a reset or completed
    // write may have replaced it during provider I/O, and owns that newer state.
    withCurrentMemory(access) {
        deviceSeen.replace(localFile.absolutePath, seen, DeviceState(null, seen.sha256, seen.length, seen.before))
    }
    return now
}


/** A document with nothing in it, as a `"wt"` open leaves one whose write brought no bytes. */
internal val EMPTY_DOCUMENT = DeviceState(null, MessageDigest.getInstance("SHA-256").digest(), 0)

/**
 * Which text of this app's the document holds where its bytes hash to [sha256]: the last one read or written, or one
 * from before a write nobody confirmed ([DeviceState.before]), an emptied document included. Null for any other bytes.
 */
private fun DeviceState.textOf(sha256: ByteArray): DeviceState? =
    texts().firstOrNull { it.sha256.contentEquals(sha256) }

private fun DeviceState.texts(): Sequence<DeviceState> =
    (generateSequence(this) { it.before } + listOfNotNull(EMPTY_DOCUMENT.takeIf { before != null })).filter { it.sha256 != null }

/** [textOf] for the document at [docUri], which is null too where it cannot be read. */
private fun SafSyncEngine.knownOnDevice(seen: DeviceState, docUri: Uri): DeviceState? {
    val longest = seen.texts().maxOfOrNull { it.length } ?: return null
    return deviceSha256(docUri, longest)?.let { seen.textOf(it) }
}


/**
 * Declines the delete [job] would send to [docUri], and says so, where the device holds
 * there what this engine has not read: a document, or for a directory one under it, the
 * folder's last open could not read, or a file another app changed since this engine
 * last read or wrote it.
 *
 * [handleMirrorEvent] asks the first before it queues the delete, and a job can outlive
 * that answer: a reopen while the closing folder's drain is still inside a slow provider
 * call can find the document unreadable, and the delete queued before it then removed a
 * document nothing had read. The second is [keepsDeviceEdit]'s question, which no delete
 * asked, so an edit another app made while the folder was open went with the file. The
 * bytes decide it as they do for a save, so this app's own write settling late does not
 * hold a delete back, and a read that fails does. Declined rather than set aside as a
 * save's device copy is: the user deleted the file, and a copy beside it would bring it
 * back under another name. The device keeps the document, and the next open brings it
 * back into the editor.
 *
 * A directory also checks its current descendants through [directoryDeleteIsSafe],
 * because the provider's recursive delete includes children that raised no local
 * event. A declined delete is not retried; the next open brings its device copy back.
 */
internal fun SafSyncEngine.keepsDeviceDocument(
    job: SyncJob, docUri: Uri, access: OutboundAccess? = null, forgotten: Map<String, String> = emptyMap(),
): Boolean {
    val unread = holdsUnread(job.localPath, job.isDirectory)
    val held = (unread || job.isDirectory && holdsKept(job.localPath)) &&
        job.safTreeUri?.let { providerHoldsImpl(it, job.relativePath) } != false
    if (!held) {
        val seen = deviceSeen[job.localPath]
        val unchanged = if (job.isDirectory) directoryDeleteIsSafe(job, docUri, forgotten) else
            seen != null && knownOnDevice(seen, docUri) != null
        if (unchanged) {
            return false
        }
        // One another app deleted too: there is nothing to keep, and the person was told of a document kept.
        if (!job.isDirectory && job.safTreeUri?.let { providerHoldsImpl(it, job.relativePath) } == false) return false
        withCurrentMemory(access) {
            keptOnDevice.add(job.localPath)
            if (!job.isDirectory && seen != null) {
                deviceSeen.replace(job.localPath, seen, DeviceState(null, seen.sha256, seen.length, seen.before))
            }
        }
    }
    // Said as a change rather than as content the editor never had, for every file this
    // declines: the delete passed [handleMirrorEvent]'s guard, so the editor had the file,
    // and what the device keeps is a version that moved past what this engine read, or
    // one an open after the delete could not read. A directory is kept for what is unread
    // under it where there is any, and otherwise for such a file.
    keepUnread(
        File(job.localPath), job.relativePath, job.isDirectory,
        changed = !job.isDirectory || !unread,
    )
    return true
}


/**
 * A recursive provider delete may remove children the mirror never saw. Ask at the
 * drain, without updating the cache that identifies the documents already known.
 * Each file must still hold its recorded bytes, including where its stamp did not
 * move. Provider changes after this check remain outside the SAF delete contract.
 * [forgotten] is what a claimed rename of a folder above [job] took out of the cache, which that rename still queued
 * leaves on the device under the old name ([WatchSession.forgottenDocIds]).
 */
internal fun SafSyncEngine.directoryDeleteIsSafe(job: SyncJob, docUri: Uri, forgotten: Map<String, String> = emptyMap()): Boolean {
    val treeUri = job.safTreeUri ?: return false
    val knownIds = synchronized(docIdCache) {
        if (cacheTree != treeUri) return false
        forgotten + renamedDocIds + docIdCache
    }
    val root = File(job.localPath)
    val states = deviceSeen.toMap()
    try {
        val directoryId = DocumentsContract.getDocumentId(docUri)
        if (directoryId.isNullOrEmpty() || knownIds[job.relativePath] != directoryId) return false
        if (documentIsDirectory(docUri) != true) return false
        val pending = ArrayDeque<Pair<String, String>>()
        pending.add(directoryId to job.relativePath)
        val visited = mutableSetOf(directoryId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
        )
        while (pending.isNotEmpty()) {
            val (parentId, parentPath) = pending.removeFirst()
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentId)
            context.contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
                cursor.extras?.let { extras ->
                    if (extras.getBoolean(DocumentsContract.EXTRA_LOADING) ||
                        extras.containsKey(DocumentsContract.EXTRA_ERROR)
                    ) return false
                }
                val idIndex = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameIndex = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val mimeIndex = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_MIME_TYPE)
                while (cursor.moveToNext()) {
                    val id = cursor.getString(idIndex)
                    val name = cursor.getString(nameIndex)
                    val mime = cursor.getString(mimeIndex)
                    if (id.isNullOrEmpty() || !isSafeSegment(name) || mime.isNullOrEmpty()) return false
                    val path = "$parentPath/$name"
                    if (knownIds[path] != id || !visited.add(id)) return false
                    if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                        pending.add(id to path)
                    } else {
                        val local = File(root, path.removePrefix("${job.relativePath}/"))
                        val seen = states[local.absolutePath] ?: return false
                        val uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, id)
                        if (knownOnDevice(seen, uri) == null) return false
                    }
                }
            } ?: return false
        }
    } catch (e: Exception) {
        Logger.w(tag, "Could not verify directory contents before deletion: ${e.javaClass.simpleName}")
        return false
    }
    return true
}


/**
 * Tries again, as the save it was, one save [keepsDeviceEdit], [writeLocalToSaf], or an
 * open arm held back under [session]'s mirror whose wait is over, and answers whether it
 * found one.
 *
 * The write-back loop asks whenever its queue is empty, so a held-back save lands once
 * its device copy can be read, still by [keepsDeviceEdit]'s comparison of the bytes, and
 * the waits bound what a provider that stays unreadable costs: per held-back file, a
 * stamp query and the reads that fail, each as far as it gets, so a set-aside's fetch
 * that breaks off partway streams that far again at every try, even past [MAX_FILE_SIZE]
 * where the provider reports no size; or, while the provider does not answer that query
 * over a device copy past [MAX_FILE_SIZE], a read of the digested length and a buffer and
 * one of that limit, after [HELD_BACK_RETRY_FIRST_MS] and then at waits that double up to
 * [HELD_BACK_RETRY_MAX_MS]. One per call, because the loop polls its queue before it asks
 * again: tried all at once, a save made meanwhile waited behind every try that was due,
 * which on a server that takes long to refuse a read is long for a save that has nothing
 * to do with them. A file the mirror no longer holds is dropped rather than tried, which
 * would spin the loop on a save with nothing left to send, and so would a mirror this
 * session may no longer write to (a reset is running, or a newer open took it over): a
 * try there is refused without ending the hold, so it answers false and the loop parks.
 * The dropped one is noted for the rename of a directory it may have left with
 * ([rememberDroppedSave]), whose job then sends it at the new name. A try runs as a save
 * does, so one of a file the folder's last open could not read is refused like a save of it.
 *
 * A hold with no document is a create the provider did not take ([HeldBackSave.docUri]), of a file or of a
 * folder with what is in it. Its try is a save of a file the device does not hold, which becomes a create
 * ([processWriteBackJob]), and it is taken out first: the save's own try ends its hold, and nothing in a
 * create's job does, so a hold left standing would be due again at once and spin the loop. A create that
 * fails again holds the file again, at the doubled wait ([deferWriteBack]), which [settledHeldWait] keeps.
 */
internal fun SafSyncEngine.retryHeldBackImpl(session: WatchSession): Boolean {
    val root = session.root ?: return false
    val access = outboundAccess(root, session.generation)
    if (withCurrentMemory(access) { true } == null) return false
    val prefix = root.absolutePath + File.separator
    val now = SystemClock.elapsedRealtime()
    for ((path, held) in heldBack) {
        if (!path.startsWith(prefix) || held.dueAt > now) continue
        val file = File(path)
        val creates = held.docUri == null
        if (if (creates) held.tree == null || !(file.isFile || file.isDirectory) else !file.isFile) {
            heldBack.remove(path, held)
            rememberDroppedSave(session, path)
            continue
        }
        if (held.sent && !settleSent(file, held, root, access)) return true
        if (creates) {
            heldBack.remove(path, held)
            settledHeldWait[path] = held.wait
            // Told of when it first failed, in the notice of its own or its folder's. A try that fails again is not
            // told of again, and one that lands takes the mark off ([writeLocalToSafHoldingDocument]).
            refusalsAnnounced.add(path)
        }
        // Sent here rather than queued, and stamped older than any job an observer
        // queues, so the debounce drops the try where a job of the file has arrived
        // since the loop found its queue empty, which sends what the try would. Queued,
        // the try went behind such a job with a later time: a create of the file was
        // dropped for it, and where another app had deleted the document the hold
        // names, the try failed there and the file reached no document at all.
        val due = heldBack[path]
        processWriteBackImpl(
            session, SyncJob(
                SyncType.MODIFY, path, held.docUri, null, if (creates) held.tree else null, Long.MIN_VALUE,
                relativePath = if (creates) file.toRelativeString(root) else "",
                isDirectory = file.isDirectory,
                mirrorRoot = session.root,
                generation = access.generation,
                seq = Long.MIN_VALUE,
            ),
        )
        // A try that could not be made leaves the hold as it was, as one under a folder whose rename waits for the next
        // open does ([leaveUnsent]). Due still, it was made again at once for as long as the folder was open, and a hold
        // behind it never had its turn.
        if (due != null) {
            val wait = minOf(due.wait * 2, HELD_BACK_RETRY_MAX_MS)
            heldBack.replace(path, due, HeldBackSave(due.docUri, SystemClock.elapsedRealtime() + wait, wait, due.tree, due.sent))
        }
        return true
    }
    return false
}


/**
 * Reads back the document of a save the provider took without saying that it is stored ([HeldBackSave.sent]), and
 * answers whether the save has to go out again.
 *
 * A document that holds the save has it written down as delivered, as a save the provider vouched for is at once. So
 * has one this app had just made for it and that holds other bytes, which nobody but the provider put there: left out
 * of the record, the file and then each copy kept of it would be kept beside itself again at every open. A document
 * that holds an earlier text of this app's, nothing, or only the start of the save tells of an upload that was lost:
 * the person is told, and what is left behind is what a failed write leaves, a journal line and a hold for the try the
 * caller makes at once. One that cannot be read is asked again at the doubling waits, and so, once, is one that holds
 * the save where an earlier one was not confirmed either: landing over it later, that one would pass for another app's
 * edit. Any other bytes, more than a save can be among them, are another app's, and the next save or open keeps both.
 *
 * With [closing] the folder is going away: only a save that did arrive is settled, as the rest may still be under way.
 */
private fun SafSyncEngine.settleSent(
    file: File, held: HeldBackSave, root: File, access: OutboundAccess, closing: Boolean = false,
): Boolean {
    val path = file.absolutePath
    val seen = deviceSeen[path]
    val docUri = held.docUri
    if (docUri == null || seen?.sha256 == null) {
        heldBack.remove(path, held)
        return false
    }
    val size = deviceStamp(docUri)?.second ?: UNANSWERED_SIZE
    val longest = maxOf(seen.length, MAX_FILE_SIZE)
    val bytes = if (size > longest) null else deviceSha256(docUri, longest)
    val text = bytes?.let { seen.textOf(it) }
    val cutShort = bytes != null && text == null && deviceIsTruncatedMirror(docUri, file, root, size)
    val arrived = text === seen || bytes != null && text == null && !cutShort && seen.before === EMPTY_DOCUMENT
    val early = arrived && seen.before?.before != null && held.wait == HELD_BACK_RETRY_FIRST_MS
    if (arrived && !early) {
        heldBack.remove(path, held)
        refusalsAnnounced.remove(path)
        deviceSeen.replace(path, seen, DeviceState(seen.stamp, seen.sha256, seen.length))
        withCurrent(access) { recordSent(file, file, root, seen.sha256) }
    } else if (!closing) when {
        early || bytes == null && size <= longest -> {
            val wait = minOf(held.wait * 2, HELD_BACK_RETRY_MAX_MS)
            heldBack.replace(path, held, HeldBackSave(docUri, SystemClock.elapsedRealtime() + wait, wait, sent = true))
        }
        text != null || cutShort -> {
            markUploadInFlightImpl(path)?.let { releaseUploadClaimImpl(it) }
            announceLost(file)
            return heldBack.replace(path, held, HeldBackSave(docUri, held.dueAt, held.wait))
        }
        else -> heldBack.remove(path, held)
    }
    return false
}


/**
 * The same loop bound to one folder's [session], which is the form the watcher's own
 * thread runs: a drain that outlives [stopWatching] goes on polling the queue it was
 * started with, and the folder opened next has a different one.
 *
 * When the queue runs empty it sends unclaimed departures ([expireVanished]) once the first rescan
 * has settled any pending renames. It also tries a held-back save ([retryHeldBack]).
 */
internal fun SafSyncEngine.runWriteBackLoopImpl(session: WatchSession, isRunning: () -> Boolean) {
    var interrupted = false
    try {
        while (isRunning()) {
            if (Thread.interrupted()) {
                interrupted = true
                break
            }
            val job = session.take()
            if (job != null) {
                try { processWriteBackImpl(session, job) } finally { session.finished() }
            } else {
                // The arrival of a move into a renamed folder can still be waiting on the dispatcher.
                // A stop drains those events before expiring departures.
                if (session.owed == null && expireVanished(session)) continue
                if (compareUnsettled(session)) continue
                // Not while a scan reads what the device lacks: a folder tried again takes in one that the scan sends as a rename.
                if (session.owed == null && !session.overflowPending.get() && !session.scanning && retryHeldBack(session)) continue
                // Parked, not slept: a stop wakes it with unpark. An interrupt lands in whatever the
                // thread is doing, and in the middle of a save the next read of the local file fails
                // on it, leaving the device document cut short.
                LockSupport.parkNanos(WRITEBACK_POLL_MS * 1_000_000L)
            }
        }
    } catch (_: InterruptedException) {
        // An interrupt from outside, which wakes a sleeping thread and ends the loop
        // the way a stop does, is not a fault. Letting it escape reaches the thread's
        // uncaught handler, and Android's default handler ends the process: closing a
        // folder, which happens on every folder switch and on destroy, would close the app.
        interrupted = true
    }
    // Whichever way the loop ended, the queue can still hold writes the user is
    // expecting on the device, and they have to go out with the interrupt status
    // clear: the stream copies below throw InterruptedIOException on a thread still
    // carrying the flag, losing exactly what this drain exists to save.
    if (Thread.interrupted()) interrupted = true

    var remaining = session.take(draining = true)
    while (remaining != null) {
        try { processWriteBackImpl(session, remaining) } finally { session.finished() }
        remaining = session.take(draining = true)
    }
    // Closed before the comparison they were left to was over: the next open sends them. Not what the device has by then,
    // of which a folder can hold more: what is new in it was left at the name it had before that folder was moved.
    if (session !== this.session && session.left.isNotEmpty()) session.root?.let { root ->
        val folders = recordedFolders(root)
        val rows = readSyncedRecord(File(root.path + SYNCED_RECORD_SUFFIX)).orEmpty().drop(1).associateBy { splitRecordLine(it).first }
        fun sent(file: File): Boolean = file.toRelativeString(root).let {
            if (file.isDirectory) folderTagProves(folders, it, file) else isRecorded(rows, it, file, session.since)
        }
        session.left.map(::File).flatMap { left ->
            if (sent(left)) uploadPlan(left, MAX_UPLOAD_ENTRIES) { sent(it.parentFile) && !sent(it) }.entries else listOf(left)
        }.forEach(::announceLost)
    }
    // Said after the last poll rather than before it, so the flag is never set while
    // this thread could still deliver: an event that reads it answers "nothing will
    // take this now" only when that is already true.
    session.abandoned = true
    // Nothing asks after these once the folder is closed, and a save not written down is kept beside the file when it is
    // opened again after an edit made elsewhere.
    session.root?.let { root ->
        val access = outboundAccess(root, session.generation)
        for ((path, held) in heldBack) {
            if (!held.sent || !path.startsWith(root.absolutePath + File.separator)) continue
            if (withCurrentMemory(access) { true } == null) break
            settleSent(File(path), held, root, access, closing = true)
        }
    }
    if (interrupted) Thread.currentThread().interrupt()
}


/**
 * Whether the device document is exactly what this app's own interrupted
 * write-back leaves behind: a STRICT PREFIX of the mirror.
 *
 * The upload journal records that a write started and did not finish. It does
 * not record that nothing touched the document afterwards, and the two are
 * only the same thing if the app was the last writer. `"wt"` truncates at
 * open and the copy runs forward from zero, so a write cut short leaves the
 * document holding the mirror's leading bytes and nothing else. Any other
 * content, longer, shorter with different bytes, or the same length, was
 * written by something that is not that interrupted write, and the caller
 * must preserve it rather than overwrite it.
 *
 * Strict, because equal length is [deviceMatchesMirror]'s question and means
 * the write finished after all. Every case is decided from the two streams:
 *
 * | Device document | Answer |
 * |---|---|
 * | unreadable | false; the caller preserves it before replacing |
 * | empty, mirror is not | true, the empty prefix |
 * | empty, mirror is empty too | false, not strict |
 * | shorter, bytes agree | true |
 * | shorter, bytes differ | false |
 * | same length, or longer | false |
 * | the stream ends before a positive [reportedSize] | false |
 *
 * The last row is asked of the stream after it ended, never before it is read: a stream that
 * ends before the size the provider reports holds part of the document, and a part that agreed
 * with the mirror passed for this app's own cut-short write, so the write went over another
 * app's edit. A size of 0, which is also what a provider that omits it reports, or one that
 * was not answered, rules nothing out, for the reason below.
 *
 * ⚠️ A length pre-check must not come back. `COLUMN_SIZE` is optional, a NULL reads back
 * as 0 through the cursor, and `walkTree` does not test for it, so a provider
 * that omits it claims 0 for every document it returns. The pre-check this
 * replaced, `deviceSize <= 0L || deviceSize >= localFile.length()`, therefore
 * answered false for every file of such a provider, and for every genuinely
 * empty document as well: which is exactly what a `"wt"` open followed by an
 * immediate death leaves, the most likely shape of the write this exists to
 * recognise. A false here sends the EXPECTED case into [setAsideDeviceCopy],
 * which keeps a `.device-` copy of this app's own half-written bytes, and
 * phase 2b then puts that copy in the user's folder, where nothing removes
 * it. The relation is a property of two byte streams and both of them are
 * open here; a third party's claim about one of them is asked only to rule a
 * prefix out once the stream has ended short of it.
 *
 * The cost is one provider read of at most `min(document, mirror) + 1` bytes,
 * paid a second time by [setAsideDeviceCopy] wherever this answers false.
 * Affordable only because a journal line gates the branch, so it never runs
 * on a healthy folder. [deviceMatchesMirror] decides the other way and says
 * why: on a folder with no clock it runs at every open for each file the
 * record does not vouch for, and wherever the free-space floor holds a fetch
 * back.
 *
 * A read that fails answers false, the safe direction: the caller then
 * preserves the document before replacing it.
 */
internal fun SafSyncEngine.deviceIsTruncatedMirror(safDocUri: Uri, localFile: File, mirrorRoot: File, reportedSize: Long): Boolean {
    return try {
        openOutboundSource(localFile, mirrorRoot).use { selected ->
            val matched = withStableDocumentRead(safDocUri) {
                context.contentResolver.openInputStream(safDocUri)?.use { device ->
                    selected.input.use { mirror ->
                        val a = ByteArray(COPY_BUFFER_SIZE)
                        val b = ByteArray(COPY_BUFFER_SIZE)
                        var total = 0L
                        while (true) {
                            val read = readFully(device, a, a.size)
                            // The document ended while the two still agreed, so it is
                            // a prefix. Strict needs one more byte in the mirror, and
                            // it is asked of the stream rather than of
                            // `localFile.length()`: the mirror is a file an editor may
                            // be writing while this runs, and a second measurement of
                            // it can disagree with the bytes just read. Unless the
                            // stream ended short of the size the provider reports.
                            if (read == 0) return@use (reportedSize <= 0 || total >= reportedSize) && mirror.read() != -1
                            total += read
                            // The mirror ran out first, so the document holds more
                            // than any prefix of it: something else put it there.
                            if (readFully(mirror, b, read) != read) return@use false
                            if (!java.util.Arrays.equals(a, 0, read, b, 0, read)) return@use false
                        }
                        @Suppress("UNREACHABLE_CODE") false
                    }
                } ?: false
            }
            matched && sameInboundAttributes(selected.attributes, selected.path.attributes()) &&
                parentIsCurrent(selected.path, localFile, mirrorRoot)
        }
    } catch (e: Exception) {
        Logger.w(
            tag,
            "Could not compare ${localFile.name} with its device copy: " +
                e.javaClass.simpleName,
        )
        false
    }
}


/**
 * Whether the device document and the mirror hold the same bytes.
 *
 * The one question that can be answered without a clock, and the only one this
 * path needs. When the watcher has already carried an edit to the device, the two
 * agree in content while the record still describes what was there before, and
 * that mismatch is what froze the file: nothing else ever brings the bookkeeping
 * back into step. Phase 2 also asks it of a fetch the free-space floor held back,
 * where a read spends no disk and the fetch would have.
 *
 * Reads the device document, so lengths are compared first: unequal lengths cannot
 * hold equal bytes, and skipping the read there is what keeps this off the common
 * path.
 *
 * ⚠️ That length is the provider's claim, not a measurement, and `COLUMN_SIZE` is
 * optional in the same way `COLUMN_LAST_MODIFIED` is. A provider omitting it reports
 * every length as 0, which is why 0 rules nothing out and the bytes decide: answered
 * false for every non-empty file, a provider omitting both never had a file tracked
 * again, and a save delivered there would read as a device copy unlike the mirror's,
 * of which the next save keeps a spare copy. The read stops a buffer past the mirror's
 * length. With no clock phase 2 asks only about the files the record does not vouch
 * for, while each file it does vouch for is fetched in full on every open, and below
 * the free-space floor the read stands in for such a fetch. A reported length still
 * rules the read out. [deviceIsTruncatedMirror] takes the opposite decision, and says
 * why.
 *
 * A read that fails answers false. That is the safe direction: false leaves the
 * mirror kept and vouches for nothing new, while a true this could not justify would
 * vouch for bytes nobody compared. After a fetch the floor held back, a false still
 * lets phase 2 carry the line the previous record held for a copy nobody has touched
 * since, which says no more than it said before.
 */
internal fun SafSyncEngine.deviceMatchesMirror(
    safDocUri: Uri,
    localFile: File,
    deviceSize: Long,
    selected: OutboundSource,
    digest: MessageDigest? = null,
): Boolean {
    if (deviceSize != 0L && deviceSize != selected.attributes.size()) return false
    return try {
        withStableDocumentRead(safDocUri) {
            context.contentResolver.openInputStream(safDocUri)?.use { device ->
                selected.input.use { mirror ->
                    val a = ByteArray(COPY_BUFFER_SIZE)
                    val b = ByteArray(COPY_BUFFER_SIZE)
                    while (true) {
                        val read = readFully(device, a, a.size)
                        val same = readFully(mirror, b, b.size)
                        if (read != same) return@use false
                        if (read == 0) return@use true
                        // Only the bytes this chunk filled. Comparing the whole buffer
                        // would drag in the previous, longer chunk's tail.
                        if (!java.util.Arrays.equals(a, 0, read, b, 0, read)) return@use false
                        digest?.update(b, 0, read)
                    }
                    @Suppress("UNREACHABLE_CODE") false
                }
            } ?: false
        }
    } catch (e: Exception) {
        Logger.w(
            tag,
            "Could not compare ${localFile.name} with its device copy: " +
                e.javaClass.simpleName,
        )
        false
    }
}


/**
 * [deviceMatchesMirror], answered true only for a mirror file nothing wrote while the
 * two were being read.
 *
 * Both streams are read to their ends, which on a large file or a slow provider takes
 * a while, and the watcher is stopped for the whole open: an editor's autosave, a
 * terminal or a build can write the file meanwhile, behind the point the read has
 * reached. The comparison then answers for bytes that are gone, and a caller that
 * settles on it records the file as held by the device and, where the device reports
 * a time, stamps it with that older time. The next open reads that as a save already
 * delivered, and the edit is never sent.
 *
 * The file's time and length are taken before the comparison, ahead of its own length
 * check, and again after it. A file that moved is not the one the comparison answered
 * for, and false is what every caller already makes of "the device copy is not known
 * to hold these bytes": the file stays as the editor wrote it and takes the deferral
 * or the failed copy it would have taken had the bytes differed.
 *
 * Ceilings, both inherent in checking a file's identity rather than holding it: a
 * rewrite of the same length inside one tick of the file system's clock shows no
 * change, and a write between the second reading and the caller's stamp is not seen.
 */
internal fun SafSyncEngine.deviceMatchesUnchangedMirror(
    safDocUri: Uri,
    localFile: File,
    deviceSize: Long,
    mirrorRoot: File,
    onMatched: (OutboundPath, BasicFileAttributes, ByteArray) -> Boolean = { _, _, _ -> true },
): Boolean {
    if (anotherMirrorWritesDocument(safDocUri, mirrorRoot)) return false
    return try {
        openOutboundSource(localFile, mirrorRoot).use { selected ->
            val compared = MessageDigest.getInstance("SHA-256")
            if (!deviceMatchesMirror(safDocUri, localFile, deviceSize, selected, compared)) return@use false
            val after = selected.path.attributes()
            if (!sameInboundAttributes(selected.attributes, after) ||
                !parentIsCurrent(selected.path, localFile, mirrorRoot)
            ) return@use false
            onMatched(selected.path, after, compared.digest())
        }
    } catch (_: Exception) {
        false
    }
}


/**
 * Writes a local file's contents back to its corresponding SAF document.
 *
 * Declines outright when another write already holds the document, so two streams
 * never interleave into one file: see [documentAccess]. Declines a symbolic
 * link outright too, for the reason spelled out at that test.
 *
 * The copy itself runs in [writeLocalToSafHoldingDocument], bracketed by the
 * in-flight journal, and the bracket is the whole point of that method's shape:
 * `"wt"` truncates the document at open, and the provider stamps a fresh
 * modification time on the shorter bytes, so a copy
 * that dies partway leaves the device holding a *newer* copy of a file whose
 * only complete version is the mirror's. That is indistinguishable, at the
 * next sync, from an edit made on the device, and the sync would copy the
 * truncation over the edit. The journal line is written before the stream
 * opens and removed only by a copy that ran to its end, so the next sync can
 * tell the two apart by the one fact it can know: whether this app was
 * mid-upload when the copy stopped.
 *
 * One retry, because a first attempt that fails has already paid the
 * truncation, and a second full write is cheaper than a session of a stale
 * device copy. Permission loss is not retried: nothing about a revoked grant
 * gets better within a second.
 */
internal fun SafSyncEngine.writeLocalToSafImpl(
    localFile: File, safDocUri: Uri, mirrorRoot: File, mutation: ProviderMutation,
): Boolean {
    if (!ownsProviderMutation(safDocUri, mutation)) {
        deferWriteBack(localFile, safDocUri)
        return false
    }
    // A symbolic link is never written out, which is the same refusal [uploadPlan]
    // and [watchableDirectories] make, in the same words and for the same reason: a
    // mirror is routinely a checked-out repository, so a link inside one is
    // attacker-supplied in the ordinary case. Every stream below reads *through* the
    // link, so without this a link named `notes.txt` puts its target's bytes into the
    // device document of that name, and the target can be anywhere this app can read,
    // its own private storage included.
    //
    // Here rather than at the four call sites, because this is the one point all four
    // pass through and two of them had no link test anywhere: a CREATE or MODIFY the
    // observer reports for a single entry never goes near [uploadPlan], which is the
    // only place the tree stated this policy. A DELETE does not come through here,
    // which is what it needs: by then the entry is gone, the link question has no
    // answer, and the device document still has to be removed.
    if (isLink(localFile)) {
        Logger.w(
            tag,
            "Not writing ${localFile.name} back: it is a symbolic link, and writing " +
                "it would copy its target's bytes into the device folder",
        )
        return false
    }
    val document = documentWriteKey(safDocUri)
    val claimed = synchronized(documentAccess) {
        val state = documentAccess.getOrPut(document) { DocumentAccess() }
        if (state.writer != null) false else {
            state.writer = mirrorRoot.absolutePath
            state.generation++
            true
        }
    }
    if (!claimed) {
        // Someone is streaming into this document now. Declining is what keeps the
        // two from interleaving, and holding the save lets the write-back loop try
        // again once that stream finishes.
        Logger.d(tag, "Another write holds ${localFile.name}; leaving it to that one")
        deferWriteBack(localFile, safDocUri)
        return false
    }
    val priorWait = settledHeldWait.remove(localFile.absolutePath)
    try {
        return writeLocalToSafHoldingDocument(localFile, safDocUri, mirrorRoot, priorWait)
    } finally {
        synchronized(documentAccess) {
            val state = documentAccess.getValue(document)
            state.writer = null
            if (state.readers == 0) documentAccess.remove(document)
        }
    }
}


/**
 * Holds [localFile] for [retryHeldBack] and says once that it exists only inside the app.
 *
 * For a save another write kept from the document, and, with no [docUri], for a create the
 * provider refused or could not be asked about, which [tree] says where to make again. A write
 * that failed after it was begun is held the same way, with [priorWait], the wait of the hold
 * that was settled when this try began, which [writeLocalToSafImpl] has taken out of
 * [settledHeldWait] by then: without it a file that keeps failing would be tried every
 * [HELD_BACK_RETRY_FIRST_MS] for good instead of at the doubling waits.
 *
 * [say] false holds without a word, for a create that a caller tells of in its own sentence: a directory's
 * children and the files an open puts across are one notice for the folder, not one per file. So does [sent], a save
 * that went out and is asked after when the wait is over ([settleSent]).
 */
internal fun SafSyncEngine.deferWriteBack(
    localFile: File, docUri: Uri?, tree: Uri? = null, priorWait: Long? = null, say: Boolean = true, sent: Boolean = false,
) {
    val settledWait = settledHeldWait.remove(localFile.absolutePath) ?: priorWait
    val wait = (heldBack[localFile.absolutePath]?.wait ?: settledWait)
        ?.let { minOf(it * 2, HELD_BACK_RETRY_MAX_MS) }
        ?: HELD_BACK_RETRY_FIRST_MS
    if (say) announceLost(localFile)
    // Read as the engine reads its other waits, which answers where there is no platform clock to ask: a write
    // that fails in a case that never held anything now holds, and that case may not have a clock to mock.
    heldBack[localFile.absolutePath] = HeldBackSave(
        docUri, defaultMonotonicMillis() + wait, wait, tree, sent,
    )
}


/** [deferWriteBack] for a save whose turn did not come, and only told of where the folder was opened anew meanwhile. */
private fun SafSyncEngine.deferUnlessReopened(localFile: File, docUri: Uri, access: OutboundAccess?) {
    withCurrentMemory(access) { deferWriteBack(localFile, docUri) } ?: announceLost(localFile)
}


/**
 * Whether the file system behind [fd] answers that the bytes written through it are stored. Throws when it answers
 * that they are not: EIO, ENOSPC or EDQUOT from `fsync`.
 *
 * A document on shared storage is a FUSE file whose writes the kernel caches. On a full disk the
 * cache takes them and the file system then refuses them, and only `fsync` and `close` are told;
 * `ParcelFileDescriptor.close` drops what it is told, so a write that lost part of its bytes was
 * reported as delivered. Any other answer leaves the write as unknown as it was: a pipe or socket
 * answers EINVAL, and so does a provider's proxy file whose callback has no `onFsync`.
 */
internal fun requireStored(fd: FileDescriptor): Boolean = try {
    Os.fsync(fd)
    true
} catch (e: ErrnoException) {
    if (e.errno == OsConstants.EIO || e.errno == OsConstants.ENOSPC || e.errno == OsConstants.EDQUOT) {
        throw IOException("the document did not reach storage", e)
    }
    false
}

/**
 * [requireStored] for the stream a write-back wrote through, with the document emptied when it
 * throws.
 *
 * Emptied because the kernel keeps the size of the write it lost: the provider went on reporting
 * the whole length while the document's stream ended where the bytes stopped, so every later try
 * read the document as an edit that could not be copied aside, and the save was held for good. An
 * empty document is what the next try takes as this app's own write cut short
 * ([deviceIsTruncatedMirror]). The open asked the provider to drop what the document held and this
 * write had replaced its start, so nothing that could still be read whole is lost; the save itself
 * is in the mirror.
 */
internal fun syncWrittenDocument(output: OutputStream): Boolean {
    val fd = (output as? FileOutputStream)?.fd ?: return true
    return try {
        requireStored(fd)
    } catch (failure: IOException) {
        try {
            Os.ftruncate(fd, 0)
        } catch (e: ErrnoException) {
            failure.addSuppressed(e)
        }
        throw failure
    }
}


/**
 * The copy itself, with the document already claimed by the caller.
 *
 * A write that fails for a reason that can pass (the journal cannot be written, the provider
 * refuses the stream twice, the bytes do not reach storage: [syncWrittenDocument]) is held for
 * [retryHeldBack] as well as announced, so that a file the person does not save again still
 * reaches the device once the provider works; the journal line stands meanwhile, as it always
 * did. A revoked grant is announced and not held: nothing
 * about it improves until the person grants the folder again, which opens it again.
 * [priorWait] is what [deferWriteBack] says it is.
 */
internal fun SafSyncEngine.writeLocalToSafHoldingDocument(
    localFile: File, safDocUri: Uri, mirrorRoot: File, priorWait: Long? = null,
): Boolean {
    val claim = markUploadInFlightImpl(localFile.absolutePath) ?: run {
        deferWriteBack(localFile, safDocUri, priorWait = priorWait)
        return false
    }
    // What a hold was waiting to send goes out now, as the file stands, so the hold ends
    // here whatever this write comes to: one that fails is reported and kept in the
    // journal like any other. Nearly every write comes after [keepsDeviceEdit], which
    // has settled the hold already, but a create writes a document it has just made
    // without asking it. A hold left standing there named the document before, which
    // another app may have deleted: its next try reported this save as lost, kept a
    // journal line that refuses the mirror's reclaim, and dropped what the new document
    // was read as, so the save after it went over another app's edit of that document
    // unguarded.
    heldBack.remove(localFile.absolutePath)
    // Released in a finally rather than at each exit, and this is not style.
    // The claim taken above was originally dropped at the one exit its author
    // had in mind, and the failure exits added later each returned without it,
    // so the count never came back to zero for the life of the process. From
    // then on [clearUploadInFlight] saw a writer that no longer existed and
    // kept the journal line after a write-back that had landed, and
    // [consumeStaleUploadRecord] refused to consume it, so every later
    // initialSync force-pushed the mirror over whatever the device held. A
    // device edit made in between was destroyed, silently, on every reopen.
    //
    // The distinction the two paths draw is what the journal means, and it is
    // the reason there are two calls rather than one. The line records an edit
    // that has not reached the device, so a landed write retires it and a
    // failed one leaves it standing for the next sync to retry. The one thing
    // that leaves nothing to retry is the mirror file going away while this
    // write ran, and the failing path retires the line for that alone; see
    // [releaseUploadClaim].
    var landed = false
    // Whether the provider vouched for the bytes it took. A pipe and a socket cannot, and an upload behind one can
    // still fail, so such a save is not written down as delivered until its document was read back ([settleSent]).
    var stored = false
    // Digested on the way out, so it is exactly what the provider was handed whatever
    // the mirror file holds by the time [keepsDeviceEdit] asks.
    var written: ByteArray? = null
    var writtenLength = 0L
    var providerAttempted = false
    // Whether any try was handed a provider stream: until one is, nothing of this write is on the device.
    var outputOpened = false
    try {
        var attempts = 0
        while (true) {
            try {
                val digest = MessageDigest.getInstance("SHA-256")
                val (copied, observed) = openOutboundSource(localFile, mirrorRoot).use { source ->
                    val room = documentRoom(safDocUri)
                    val shortfall = roomShortfall(room, maxOf(source.attributes.size(), source.channelSize()))
                    if (shortfall != null) {
                        Logger.w(
                            tag,
                            "Deferring write-back of ${localFile.name}: device folder is $shortfall bytes short of room",
                        )
                        deferWriteBack(localFile, safDocUri, priorWait = priorWait)
                        return false
                    }
                    // A refused or unreadable source must not truncate the document.
                    providerAttempted = true
                    val count = context.contentResolver.openOutputStream(safDocUri, "wt")
                        ?.use { output ->
                            outputOpened = true
                            DigestInputStream(source.input, digest).copyTo(output, COPY_BUFFER_SIZE)
                                .also { stored = syncDocument(output) }
                        }
                    count to source.attributes
                }
                if (copied != null) {
                    landed = true
                    written = digest.digest()
                    writtenLength = copied
                    if (stored) {
                        // Record under localFile (where safDocUri lives on the device) rather than delivered:
                        // if an ancestor directory was renamed in the mirror mid-stream, the queued RENAME
                        // job has not landed on the device yet and will carry this row via renameRecordRowsUnder.
                        val delivered = File(synchronized(uploadJournalLock) { claim.path })
                        recordSent(localFile, delivered, mirrorRoot, written, observed)
                    } else {
                        fetchedPaths.add(localFile.absolutePath)
                        unfetched.remove(localFile.absolutePath)
                        deferWriteBack(localFile, safDocUri, priorWait = priorWait, say = false, sent = true)
                    }
                    return true
                }
                attempts++
            } catch (e: SecurityException) {
                Logger.e(tag, "Permission revoked while writing back: ${localFile.name}")
                announceLost(localFile)
                return false
            } catch (e: Exception) {
                attempts++
            }
            if (attempts >= 2) {
                Logger.e(
                    tag,
                    "Write-back of ${localFile.name} did not finish; its device copy " +
                        "is recorded as not to be trusted"
                )
                deferWriteBack(localFile, safDocUri, priorWait = priorWait)
                return false
            }
        }
    } finally {
        // By the claim rather than by the path this opened with: a rename of the
        // directory above it moves both records while the stream runs.
        if (landed) clearUploadInFlight(claim)
        else releaseUploadClaimImpl(claim, wroteNothing = !outputOpened)
        // The version a declined delete kept there is replaced once these bytes land. So is a notice that the
        // file stayed inside the app: spent, a later failure of the same file would be told of to nobody.
        if (landed) {
            keptOnDevice.remove(localFile.absolutePath)
            if (stored) refusalsAnnounced.remove(localFile.absolutePath)
        }
        // An attempted output open may leave this app's bytes, whole or truncated.
        // A refused source leaves the previous device baseline in place instead.
        // A write cut short has no digest because its prefix is unknown.
        if (providerAttempted) {
            val stamp = deviceStamp(safDocUri)
            if (outputOpened) {
                val last = deviceSeen[localFile.absolutePath]
                val before = if (last?.sha256 != null) last else last?.before ?: EMPTY_DOCUMENT
                deviceSeen[localFile.absolutePath] =
                    DeviceState(stamp, written, writtenLength, before.takeUnless { landed && stored })
            } else {
                val seen = deviceSeen[localFile.absolutePath]
                val stampMoved = stamp != null && seen?.stamp != null && stamp != seen.stamp
                if (seen == null || stampMoved) {
                    deviceSeen[localFile.absolutePath] = DeviceState(stamp, null, 0L)
                } else if (stamp == null && seen.stamp != null) {
                    deviceSeen.replace(localFile.absolutePath, seen, DeviceState(null, seen.sha256, seen.length, seen.before))
                }
            }
        }
    }
}


/**
 * Writes [localFile] down as delivered while the mirror still holds the [written] bytes at [delivered], and, where the
 * attributes they were read under are [observed], as the file nothing touched since.
 */
private fun SafSyncEngine.recordSent(
    localFile: File, delivered: File, mirrorRoot: File, written: ByteArray, observed: BasicFileAttributes? = null,
) {
    try {
        openOutboundPath(delivered, mirrorRoot).use { destination ->
            val after = inboundEntry(destination)
            if (after != null && (observed == null || sameInboundAttributes(observed, after.attributes)) &&
                written.contentEquals(after.digest)
            ) {
                requireCurrentParent(destination, delivered, mirrorRoot)
                recordDeliveredCopyImpl(
                    localFile, mirrorRoot, after.attributes.lastModifiedTime().toMillis(), after.attributes.size(), written,
                )
            }
        }
    } catch (_: Exception) {
        // A changed or unreadable mirror copy remains unvouched.
    }
}


/** Opens a descendant's parent relative to the captured mirror without following links. */
internal fun SafSyncEngine.openOutboundPathImpl(localFile: File, mirrorRoot: File): OutboundPath {
    val root = mirrorRoot.toPath().toAbsolutePath().normalize()
    val file = localFile.toPath().toAbsolutePath().normalize()
    if (file == root || !file.startsWith(root)) throw IOException("Source is outside its mirror")
    val parent = root.parent ?: throw IOException("Mirror has no parent")
    val relative = root.relativize(file)
    val directories = mutableListOf<SecureDirectoryStream<Path>>()
    try {
        // The app-owned mirror parent may itself be reached through Android's
        // filesDir alias. Every component below that anchor is opened without links.
        val opened = Files.newDirectoryStream(parent)
        val anchor = opened as? SecureDirectoryStream<Path>
        if (anchor == null) {
            opened.close()
            throw IOException("Filesystem cannot confine a mirror source")
        }
        directories.add(anchor)
        var directory = anchor.newDirectoryStream(root.fileName, LinkOption.NOFOLLOW_LINKS)
        directories.add(directory)
        val rootKey = directory.getFileAttributeView(BasicFileAttributeView::class.java)
            ?.readAttributes()?.fileKey() ?: throw IOException("The mirror has no identity")
        anchor.close()
        directories.removeAt(0)
        for (index in 0 until relative.nameCount - 1) {
            val previous = directory
            directory = previous.newDirectoryStream(relative.getName(index), LinkOption.NOFOLLOW_LINKS)
            directories.add(directory)
            previous.close()
            directories.removeAt(0)
        }
        return OutboundPath(directory, relative.fileName, directories, rootKey)
    } catch (failure: Exception) {
        try {
            closeOutboundResources(null, directories)
        } catch (closing: Exception) {
            failure.addSuppressed(closing)
        }
        throw failure
    }
}


/** Opens and tests a regular source before a provider can truncate its destination. */
internal fun SafSyncEngine.openOutboundSource(localFile: File, mirrorRoot: File): OutboundSource {
    val path = openOutboundPath(localFile, mirrorRoot)
    var input: InputStream? = null
    try {
        val attributes = path.attributes()
        if (!attributes.isRegularFile) throw IOException("Source is not a regular file")
        val channel = path.parent.newByteChannel(
            path.leaf, setOf<OpenOption>(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS),
        )
        val readable = PushbackInputStream(Channels.newInputStream(channel), 1)
        input = readable
        // A channel can open for an entry that cannot be read. Test that before wt.
        val first = readable.read()
        if (first >= 0) readable.unread(first)
        return OutboundSource(readable, attributes, path, channel)
    } catch (failure: Exception) {
        try {
            closeOutboundResources(input, path.directories)
        } catch (closing: Exception) {
            failure.addSuppressed(closing)
        }
        throw failure
    }
}


internal fun SafSyncEngine.validateOutboundDirectory(localFile: File, mirrorRoot: File) {
    openOutboundPath(localFile, mirrorRoot).use { path ->
        if (!path.attributes().isDirectory) throw IOException("Source is not a directory")
    }
}


/**
 * Whether the folder [job] removes, which was moved out of the mirror, is not back at its name, which alone undoes the
 * removal: nothing stands there, or another does. One removed outright is not back, and its name is written again in
 * place once what was in it has been removed by name, but where the record says that what stands there is another folder.
 */
private fun SafSyncEngine.leftForGood(job: SyncJob): Boolean {
    if (job.type != SyncType.DELETE || !job.isDirectory) return false
    val folder = File(job.localPath)
    if (job.outright) {
        if (!folder.isDirectory) return false
        val tag = job.mirrorRoot?.let { recordedFolders(it)?.get(job.relativePath) }.orEmpty()
        return tag.isNotEmpty() && folderTags.read(folder) != tag
    }
    val left = job.lineKey?.takeIf { sentTo(it).isEmpty() } ?: return false
    return isLink(folder) || !folder.isDirectory ||
        isAnotherFolder(folder, left) { job.mirrorRoot?.let { recordedFolders(it) }?.get(job.relativePath) }
}

internal fun SafSyncEngine.processWriteBackImpl(session: WatchSession, queued: SyncJob) {
    writeBackSession.set(session)
    try {
        processWriteBackJob(session, queued)
    } finally {
        writeBackSession.remove()
    }
}

/**
 * Whether [job] is left to the comparison to come ([compareUnsettled]), and marks it so: the record says the device has
 * another folder than the job counts on, at the name it takes a folder from, makes one at or removes one from, or a job
 * before it was left. The comparison sends the renames that are due, from what the device has, and what else differs.
 * Once it has begun a job does what it can, unless something heard since opens another.
 */
internal fun SafSyncEngine.leftToComparison(
    session: WatchSession,
    job: SyncJob,
    root: File?,
    atOdds: Boolean = !session.compared && (session.deferringSince != null || countsOnAnother(session, job, root)),
): Boolean {
    if (!atOdds || !session.defer(job.localPath, monotonicClock())) return false
    // Not taken from its name, the device has it there: known there again, or what is removed of it since is not found.
    if (job.type == SyncType.RENAME) knownAgain(job, session.takeForgotten(job))
    return true
}

/**
 * Whether [job] is of a file that no job left before it can bear on: its folder is the device's of that name, by [folders],
 * those of the record.
 */
internal fun SafSyncEngine.standsAlone(
    session: WatchSession, job: SyncJob, root: File?,
    folders: Lazy<Map<String, String>?> = lazy { root?.let(::recordedFolders) },
): Boolean {
    if (job.isDirectory || root == null || job.localPath in session.left) return false
    val folder = File(job.localPath).parentFile
    return folder == root || folderTagProves(folders.value, folder.toRelativeString(root), folder)
}

/** Whether [job] counts on another folder than the device has by the record of the mirror under [root]; see [leftToComparison]. */
private fun SafSyncEngine.countsOnAnother(session: WatchSession, job: SyncJob, root: File?): Boolean {
    if (root == null || session.root == null) return false
    val tags = (if (job.isDirectory) recordedFolders(root) else null) ?: return false
    val dir = File(job.localPath)
    if (job.type != SyncType.DELETE && dir.parentFile != root && isAtOdds(session, root, dir.parentFile, tags) &&
        // Unless it was heard in the folder the device has there, whatever the mirror has at the name by now.
        (job.heardIn == null || session.markedFolders()[parentPathOf(job.relativePath)] != job.heardIn)
    ) return true
    return when (job.type) {
        SyncType.CREATE, SyncType.MODIFY -> isAtOdds(session, root, dir, tags)
        SyncType.DELETE -> holdsOneKept(session, root, job.relativePath, tags)
        SyncType.RENAME -> {
            val from = job.previousPath?.let { File(it).toRelativeString(root) }.orEmpty()
            val there = tags[from].orEmpty()
            // The folder of the job, where it stands at its new name still: without a tag, the device never had it. One made
            // there since is another, though it can have the number of that one, once that is gone.
            val here = session.heardArrivals[job.localPath]?.made != true &&
                directoryKeyOf(dir)?.let { job.lineKey == null || it.toString() == job.lineKey } == true
            val own = job.folderTag.ifEmpty { if (here) folderTags.read(dir) else "" }
            val names = namesTagged(tags, own)
            val now by lazy { whereNow(root, mapOf(from to own.ifEmpty { there }))[from] }
            when {
                // It went on from a folder that neither side has any more.
                nothingAt(dir.parentFile) && tags[parentPathOf(job.relativePath)] == null && now != null -> true
                // One looked up as it runs is taken from any of them but a name its folder was left standing at.
                names.isNotEmpty() ->
                    from !in names && (!job.resolveAtRun || names.all { session.leftStanding.containsKey(File(root, it).path) })
                // Not its own by the tag, or by the identity of the folder the mirror has with the tag it has there.
                // Where the mirror has that one nowhere, one taken by its time alone can be any other that was removed,
                // unless the one taken for it has gone too: either is a removal of what the device has.
                else -> there.isNotEmpty() && (here || own.isNotEmpty() || now.let {
                    if (it == null) job.guessed && !goneSince(session, job) else directoryKeyOf(it)?.toString() != job.lineKey
                })
            }
        }
    }
}

/**
 * Waits until every event raised before now has been handled, for as long as one half of a rename waits for the other at the
 * most, and not while the folder closes.
 */
internal fun SafSyncEngine.awaitHandled(session: WatchSession) {
    val handled = CountDownLatch(1)
    val behind: () -> Unit = { session.dispatchObserverEvent(observerQueueCapacity) { handled.countDown() } }
    eventQueue.let { if (it == null) behind() else it.fence(behind) }
    val deadline = System.nanoTime() + RENAME_PAIR_WINDOW_MS * 1_000_000L
    try {
        while (isWatching && session === this.session && System.nanoTime() < deadline) {
            if (handled.await(10, TimeUnit.MILLISECONDS)) return
        }
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
    }
}

/**
 * Whether the folder the rename [job] is of was heard removed since, or heard to leave its new name, where no folder made
 * or moved in has come since: that can be the same one.
 */
private fun SafSyncEngine.goneSince(session: WatchSession, job: SyncJob): Boolean =
    runCatching { pendingRemovals() }.getOrDefault(emptyList()).any {
        it.isDirectory && it.key != null && it.key == job.lineKey && (it.unlinked ||
            it.path == job.localPath && it.movedTo == null && !it.kept &&
            session.underway().none { later -> later.seq > job.seq && later.type == SyncType.CREATE && later.isDirectory })
    }

/** Takes out of [WatchSession.forgottenDocIds] what the claim of the rename [job] put there. */
private fun WatchSession.takeForgotten(job: SyncJob): Map<String, String> {
    val old = File(job.previousPath ?: return emptyMap()).toRelativeString(job.mirrorRoot ?: return emptyMap())
    return forgottenDocIds.filterKeys { it == old || it.startsWith("$old/") }.onEach { (path, id) -> forgottenDocIds.remove(path, id) }
}

/** Puts back in the cache what the claim of the rename [job] took out of it, [forgotten]: not sent, it left the device as it was. */
private fun SafSyncEngine.knownAgain(job: SyncJob, forgotten: Map<String, String>) {
    val tree = job.safTreeUri ?: return
    for ((path, id) in forgotten) if (cachedDocId(tree, path) == null) cacheDocId(tree, path, id)
}

internal fun SafSyncEngine.processWriteBackJob(session: WatchSession, queued: SyncJob) {
    val mirrorRoot = queued.mirrorRoot ?: session.root
    val access = mirrorRoot?.let {
        outboundAccess(it, queued.generation ?: session.generation)
    }
    if (session.deferringSince != null && !standsAlone(session, queued, mirrorRoot) && leftToComparison(session, queued, mirrorRoot)) return
    // What was raised by now can say why the device has another there: asked again once that has been handled.
    val atOdds = countsOnAnother(session, queued, mirrorRoot) && run {
        awaitHandled(session)
        !session.compared && countsOnAnother(session, queued, mirrorRoot)
    }
    // A rename's dropped saves leave the session before the debounce below can skip the job: one
    // that gives way to a later rename onto its name has nowhere to send them, and left behind
    // they were sent again by the next rename of the same old name.
    val claimedSaves = if (queued.type == SyncType.RENAME) {
        queued.previousPath?.let { takeClaimedDrops(session, it) }.orEmpty()
    } else emptyList()
    // Small debounce: skip a job that a more recent one for the same path makes
    // pointless, see [supersededByLaterJob]. Scoped to the session the job came off,
    // so it cannot see, or be blinded by, the jobs of a folder that is closing or one
    // that has just opened.
    //
    // Neither a rename nor a delete is given way when a rename queued between the two
    // takes what it names away from the name, as `mv old tmp; mv tmp final; mv other tmp`
    // and `rm d/f; mv d e; mkdir d; echo > d/f` inside one poll do: the two then never
    // meet on the device. Given way, the device kept `old`, and `final` was made again
    // from the copy without what the copy never held, and the removed `f` went on to `e`.
    // Nor is the delete of a folder, removed outright or moved out, where any rename queued after it
    // takes the name away, as `rm -r d; mkdir d; mv d e` and `mv d out; mkdir d; mv d e`: what stands
    // there is another folder, and merged with the device's, that one carried the removed files to `e`.
    // Nor, for the same reason, is the delete of a folder moved out, unless that folder is back at its name: whatever
    // was made there since, and removed again, is another.
    // Something made again at the name a rename gave way to stands there now, and a delete of the name after it is
    // of that, not of the folder the rename left; see [WatchSession.gaveWay].
    if (queued.type == SyncType.CREATE || queued.type == SyncType.MODIFY) session.gaveWay.remove(queued.localPath)
    // A folder removed gives up its identity, which the next one made can take.
    if (queued.type == SyncType.DELETE && queued.outright) queued.lineKey?.let { session.identityGone(it) }
    val pending = session.queued()
    // Nor is the create of a folder given way, or its rename, that a rename queued before the later job goes into, as
    // `mkdir t; mv d t/d; mkdir d; mv t d` leaves it: the rename found no folder to go into, and `d/d` was made again
    // from the mirror.
    fun goesInto(job: SyncJob) = queued.type != SyncType.DELETE && queued.isDirectory && job.type == SyncType.RENAME &&
        job.localPath.startsWith(queued.localPath + File.separator)
    // What stands at the name of a write came with another folder where a rename queued after it put one there: the
    // rename brings that too. Where one took the name away first, it sends what this write was told of
    // ([rememberDroppedSave]). A folder that another goes into before that is made still, without what is in it by now.
    var alone = false
    if (queued.type == SyncType.CREATE || queued.type == SyncType.MODIFY) {
        val next = pending.firstOrNull {
            it.seq > queued.seq && it.type == SyncType.RENAME &&
                (renamesAway(it, queued.localPath) || queued.localPath.startsWith(it.localPath + File.separator))
        }
        alone = next != null && pending.any { it.seq < next.seq && goesInto(it) }
        if (next != null && !alone) {
            if (renamesAway(next, queued.localPath)) rememberDroppedSave(session, queued.localPath)
            return
        }
    }
    val carriedOff = queued.type == SyncType.DELETE && queued.isDirectory &&
        (leftForGood(queued) || pending.any { it.seq > queued.seq && renamesAway(it, queued.localPath) })
    // Nor is a delete given way to a write with nothing left to make, as `rm -r d; mv c d; mv d c` leaves where it is
    // heard once all three are done: the device kept the folder removed, and the next open renamed `c` to its name.
    // Nor a write to a delete of a name where something stands, which removes nothing: told of late, it can be of what
    // went with a folder that had the name before, as `mv d t/d; mv c d; echo > d/f; rm -r t` tells of the first `d/f`.
    val stands = !nothingAt(File(queued.localPath))
    fun isMoot(later: SyncJob) =
        (queued.type == SyncType.DELETE) != (later.type == SyncType.DELETE) && (later.type == SyncType.DELETE) == stands
    fun givesWay(job: SyncJob) = pending.withIndex().any { (index, later) ->
        later.localPath == job.localPath &&
            (job.safTreeUri == null || later.safTreeUri == null || later.safTreeUri == job.safTreeUri) &&
            later.seq > job.seq &&
            supersededByLaterJob(job, later) &&
            !isMoot(later) &&
            // What a rename that gave way left at its old name, no removal after this one takes ([WatchSession.gaveWay]).
            !(job.type == SyncType.DELETE && session.gaveWay[job.localPath] != null) &&
            pending.subList(0, index).none(::goesInto) &&
            !((job.type == SyncType.RENAME || job.type == SyncType.DELETE) && pending.subList(0, index).any {
                renamesAway(it, job.localPath) || job.previousPath?.let { from -> renamesAway(it, from) } == true
            })
    }
    // Unless the device answers that it holds nothing at [path].
    fun mayHold(path: String): Boolean {
        val tree = queued.safTreeUri
        return tree == null || mirrorRoot == null || providerHoldsImpl(tree, File(path).toRelativeString(mirrorRoot)) != false
    }
    if (!carriedOff && givesWay(queued)) {
        // A delete queued between the two, as in `mv old tmp; rm -r tmp; mv other tmp`, removes what this one
        // would have brought to the name, which the device holds under the old one: it is looked up there
        // ([resolvedAtRun]). Looked up at the new name, it found nothing, and the device kept `old` for the next
        // open to bring back. Sending this rename instead would leave the folder at the name wherever a delete of
        // it is refused, and put the later rename beside it under a name the provider makes up. One made just before is
        // not on the device yet, and what stands at its old name by the time of the delete is another.
        if (queued.type == SyncType.RENAME) {
            if (queued.previousPath?.let(::mayHold) == true) session.gaveWay[queued.localPath] = queued
            knownAgain(queued, session.takeForgotten(queued))
        }
        // A removal given way to what stands at its name since, or to a later removal there with a line of its own, is
        // done with. A rename's line stays: what it replaced is on the device until a delete or an open takes it.
        if (queued.type == SyncType.DELETE) {
            if (queued.isDirectory) sendUnheardRemovals(session, queued)
            clearDeletePending(queued.localPath, queued.isDirectory, queued.lineKey)
        }
        return
    }
    // Said of what is not skipped for a later one.
    if (leftToComparison(session, queued, mirrorRoot, atOdds)) return
    if (queued.type == SyncType.RENAME) {
        // No removal is told of an empty folder this one took the place of, as rename(2) does: still at the name a rename
        // that gave way left it at, the device kept it.
        val replaced = session.gaveWay.remove(queued.localPath)
        replaced?.previousPath?.takeIf { nothingAt(File(it)) && session.leftStanding[it] == null }?.let {
            removeAt(session, queued, it, isDirectory = true, replaced.lineKey, access)
        }
        // A folder left standing at either name and renamed is that one, back there since, whatever the mirror shows
        // at the name by now.
        if (queued.isDirectory) {
            val renamed = queued.lineKey ?: directoryKeyOf(File(queued.localPath))?.toString()
            session.backAgain(queued.localPath, renamed)
            queued.previousPath?.let { session.backAgain(it, renamed) }
        }
    }
    // Moved there again from outside the mirror. By its tag too, where what it lost is to go from the device's: one made
    // since can have the number of a folder that is gone.
    val back = queued.type == SyncType.CREATE && queued.isDirectory && !queued.lineKey.isNullOrEmpty() &&
        session.leftStanding[queued.localPath]?.key == queued.lineKey && mirrorRoot != null &&
        folderTagProves(recordedFolders(mirrorRoot), queued.relativePath, File(queued.localPath))
    if (queued.type == SyncType.CREATE && queued.isDirectory) {
        val key = queued.lineKey.orEmpty()
        // One given the number of the folder kept there is not that one, which stays kept.
        if (!back && session.leftStanding[queued.localPath]?.key == key && mirrorRoot != null &&
            isAnotherFolder(File(queued.localPath), key) { recordedFolders(mirrorRoot)?.get(queued.relativePath) }
        ) session.identityGone(key) else session.backAgain(queued.localPath, key)
    }
    // Nothing made since at a folder still on the device under a name it left, while its rename is still to be sent.
    val into = session.standingAt(queued.localPath)
    if (into?.second?.renamePending == true) {
        leaveUnsent(session, queued, into.first, claimedSaves, mirrorRoot)
        return
    }
    // A rename of what was made at such a name is of another folder than the device holds there, and is made anew. Not
    // one out of a kept folder whose name holds nothing in the mirror: a folder made there since would be in it, so what
    // leaves is the kept folder's own, as `mv p/a q; rm -r p` leaves it where p's removal is declined for what else it holds.
    val left = if (queued.type == SyncType.RENAME) queued.previousPath?.let { previous ->
        session.leftStanding[previous]?.let { previous to it }
            ?: session.standingAt(previous)?.takeIf { (name, _) -> directoryKeyOf(File(name)) != null }
    } else null
    val sendable = if (left != null) {
        queued.copy(type = SyncType.CREATE, safDocUri = null, safSourceParentUri = null, resolveAtRun = false)
    } else queued
    val job = if (sendable.resolveAtRun) resolvedAtRun(sendable, access, session) else stillThere(sendable, access)
    // The deletes queued before a rename's claim have been sent by now, in queue order: what the claim took out of the
    // cache is of no use to them any more ([WatchSession.forgottenDocIds]).
    val forgotten = if (queued.type != SyncType.RENAME) emptyMap() else session.takeForgotten(queued) + session.takeForgotten(job)
    // Nothing the device holds takes the new name, and what stands there now a later job makes, or takes away.
    if (queued.type == SyncType.RENAME && job.type == SyncType.CREATE &&
        // Nor is it made anew while the device has it at another name than the rename could take it from.
        (givesWay(job) || leftToComparison(session, job, mirrorRoot))
    ) {
        knownAgain(queued, forgotten)
        return
    }
    // A removal looked up at another name is of what the device has there.
    if (job.type == SyncType.DELETE && job.localPath != queued.localPath && leftToComparison(session, job, mirrorRoot)) return

    Logger.d(tag, "Write-back: ${job.type} ${job.localPath}")

    // Whether what the job was queued for can be what stands at its name: where a folder has taken that of a file, its
    // own event sends it. Sent for the file, one that came from another name was made anew, beside the one the device has.
    fun holdsItsOwn(file: File) = file.exists() && (job.isDirectory || !file.isDirectory)

    when (job.type) {
        SyncType.MODIFY -> {
            val localFile = File(job.localPath)
            if (!holdsItsOwn(localFile)) {
                rememberDroppedSave(session, job.localPath)
                return
            }
            if (job.safDocUri != null) {
                // [handleMirrorEvent]'s unread-document guard again, where the write
                // happens, because a job can outlive the answer it was queued under. A
                // reopen while the closing drain is still inside a slow provider read
                // can find the device copy unreadable and leave the listed stamp as
                // what [keepsDeviceEdit] compares against, so a save queued before
                // the reopen, or the hold that read leaves once it fails, went over a
                // document nothing had read. A [retryHeldBack] job never passes that
                // guard at all. Asked as the delete's recheck asks it, through
                // [providerHolds], so only a device that answers "gone" lets the save
                // through: a stamp query asked instead read an unanswered query as no
                // document, and the save went over the one the reopen could not read. A
                // try carries no tree to walk, so one of such a file is refused. The
                // hold ends with the refusal, or the loop would try it again on every
                // idle turn. This and the delete's recheck in [keepsDeviceDocument] ask
                // this engine's own [unfetched]. Generation admission below also rejects
                // a drain whose mirror was reopened by a replacement engine.
                if (holdsUnread(job.localPath, isDirectory = false) &&
                    writeWouldReplaceUnreadDocument(
                        job.localPath,
                        job.safTreeUri?.let { providerHoldsImpl(it, job.relativePath) } != false,
                    )
                ) {
                    heldBack.remove(job.localPath)
                    settledHeldWait.remove(job.localPath)
                    refuseUnreadDocument(localFile, localFile.name)
                } else if (mirrorRoot == null) {
                    announceLost(localFile)
                } else if (withCurrent(access) { true } == null) {
                    // Wait for a previous mutation without holding admission over provider reads.
                    deferUnlessReopened(localFile, job.safDocUri, access)
                } else {
                    val mutation = claimProviderMutation(job.safDocUri)
                    if (mutation == null) {
                        deferWriteBack(localFile, job.safDocUri)
                    } else try {
                        if (!keepsDeviceEdit(localFile, job.safDocUri, mirrorRoot, access, preserveUnknown = true)) {
                            // The claim goes back before the turn does; see [withCurrent].
                            val written = withCurrent(access, { releaseProviderMutation(mutation) }) {
                                writeLocalToSafImpl(localFile, job.safDocUri, mirrorRoot, mutation)
                            }
                            if (written == null) deferUnlessReopened(localFile, job.safDocUri, access)
                        }
                    } finally {
                        releaseProviderMutation(mutation)
                    }
                }
            } else if (job.safTreeUri != null) {
                // FileObserver may report MODIFY instead of CREATE for new files
                // (e.g., `echo > file` on Android API 36). Fall through to CREATE.
                Logger.d(tag, "MODIFY on unknown file, treating as CREATE: ${localFile.name}")
                createInQueuedParent(job, localFile, access, mirrorRoot)
            }
        }
        SyncType.CREATE -> {
            val localFile = File(job.localPath)
            val made = if (holdsItsOwn(localFile)) createInQueuedParent(job, localFile, access, mirrorRoot, alone)
            else false.also { rememberDroppedSave(session, job.localPath) }
            // A rename made from the mirror instead has put the folder at its new name on the device.
            if (made && job.isDirectory) {
                // What it had sent into a folder the device keeps goes from there, now that it is made elsewhere.
                if (left?.second?.renamePending == false) removeSentThere(session, job, left.first, access)
                departureDone(session, queued, job)
                // Kept whole on the device while it was at no name here, it holds there what it lost meanwhile.
                if (back) sendUnheardRemovals(session, job) { directoryKeyOf(localFile)?.toString() == queued.lineKey }
            } else if (!made && queued.type == SyncType.RENAME && left == null) {
                // Neither renamed nor made, the folder stays on the device under the name it left, as where the rename is
                // refused ([leaveStanding]): made at that name since, a folder went into it. Not where the device holds
                // nothing there, as when an earlier rename of the name was refused: the name is free.
                val old = queued.previousPath?.takeIf(::mayHold)
                // Another's stands there, and nothing of this one, whose departure from the name is done with.
                val recorded = mirrorRoot?.let(::recordedFolders)
                if (old != null && mirrorRoot != null &&
                    holdsAnothers(session, recorded, mirrorRoot, File(old).toRelativeString(mirrorRoot), queued.lineKey)
                ) {
                    departureDone(session, queued, job)
                } else if (old != null) {
                    session.leaveStanding(old, job.lineKey ?: directoryKeyOf(localFile)?.toString(), renamePending = true)
                }
            }
        }
        SyncType.DELETE -> {
            // What was sent into a folder the device keeps leaves it only once each new place has it; held back, the
            // line stays in the journal for a later open.
            if (!sentTo(job.lineKey).all { canTakeOut(job, File(it), access) }) return
            // A null uri is NOT the same outcome as a refusal, though it used to
            // share the branch: [findChildDocId] folds a failed provider query into
            // the null it returns for genuine absence, so "could not be resolved"
            // and "is not there" arrive here as one answer. Only the first leaves
            // the device holding what the editor no longer shows; for the second
            // both clauses of the notice are false, and it tells the user to go and
            // delete a file that is not there.
            //
            // [providerHolds] is the three-valued form of the same question and is
            // what the DELETE guard above already uses. Announce unless the device
            // positively answers "gone": a provider that cannot answer is still
            // treated as holding, so a transient failure keeps the warning it used
            // to give. Nor where what stands at the name again is what the device holds
            // there, sent since by a write queued before this job.
            //
            // A rename queued ahead of this job is the other way a document that was
            // missing when the event arrived is there by now: after `mv a b && rm -r b`
            // in one poll the rename runs first, and the children of `b` exist on the
            // device under that name. So is a create that was being sent then. Such a job
            // is looked up again when it runs only where this engine made what is there, or
            // read what the rename carried there, so the delete goes
            // through [keepsDeviceDocument]'s comparison of the bytes ([resolvedAtRun]).
            // Anywhere else it is reported, not looked up by path and deleted: a deletion
            // cannot be undone, and a lookup at the drain finds whatever sits at the path
            // by then, which nothing here can tell from the document the event named.
            var replacedLocally = false
            var busyRefusal = false
            var reopened = false
            var declined = false
            var sentBefore = false
            val refused = when {
                job.safDocUri == null ->
                    job.safTreeUri != null &&
                        providerHoldsImpl(job.safTreeUri, job.relativePath) != false &&
                        !holdsWhatStands(job.safTreeUri, job.relativePath, File(job.localPath), access)
                            .also { replacedLocally = it }
                else -> {
                    // The claim before the turn and given back inside it, as a save and a
                    // rename take theirs; see [withCurrent]. Taken inside the turn, a delete
                    // held the mirror for the whole claim wait while a save of the same
                    // mirror held the claim and waited for that turn, which two drains of
                    // one mirror do after a busy reopen. A stale drain is let go first, so
                    // it does not wait for a claim it would never use.
                    val mutation = if (withCurrent(access) { true } == null) null
                        else claimProviderMutationWithin(job.safDocUri, providerClaimWaitMs)
                            .also { if (it == null) busyRefusal = true }
                    val handled = if (mutation == null) {
                        if (busyRefusal) false else null
                    } else try {
                        withCurrent(access, { releaseProviderMutation(mutation) }) {
                            val current = File(job.localPath)
                            val currentKind = when {
                                current.isDirectory -> true
                                current.isFile -> false
                                else -> null
                            }
                            // Not where a rename queued after takes the name away: what stands there now is not what
                            // the device holds at it, whether the folder was removed or moved out of the mirror.
                            // Nor where another folder than the one moved out stands there.
                            val left = leftForGood(job)
                            val vacated = session.queued().any { it.seq > job.seq && renamesAway(it, job.localPath) }
                            val carried = left || vacated
                            // Nor another folder than the device has here by the record: the one removed is there still.
                            val there = if (currentKind == true) mirrorRoot?.let { recordedFolders(it)?.get(job.relativePath) }.orEmpty() else ""
                            replacedLocally = !carried && !isLink(current) && currentKind != null &&
                                (currentKind == job.isDirectory ||
                                    documentIsDirectory(job.safDocUri) == currentKind) &&
                                (there.isEmpty() || folderTags.read(current) == there)
                            fun isGone() = job.safTreeUri != null && providerHoldsImpl(job.safTreeUri, job.relativePath) == false
                            val alreadyGone = !replacedLocally && job.isDirectory && isGone()
                            // Another folder has opened since, and the ids that tell what is in this one went with
                            // that. Read as documents the engine never knew, they kept the folder on the device.
                            reopened = !replacedLocally && !alreadyGone && job.isDirectory && job.safTreeUri != null &&
                                job.safTreeUri != cacheTree
                            val gone = alreadyGone || !replacedLocally && !reopened &&
                                !keepsDeviceDocument(job, job.safDocUri, access, session.forgottenDocIds).also { declined = it } &&
                                (deleteFromSafImpl(job.safDocUri) || isGone())
                            if (gone) mirrorRoot?.let { recordGone(current, it) }
                            sentBefore = gone && left && !vacated && currentKind == true && !isLink(current) &&
                                !renameQueuedOver(session, current) &&
                                session.queued().none { it.localPath == job.localPath && it.type != SyncType.DELETE }
                            replacedLocally || declined || gone || reopened
                        }
                    } finally {
                        releaseProviderMutation(mutation)
                    }
                    // Not run: the folder was opened again, and that open offers the removal again from the
                    // journal, or the mirror's turn did not come in time, which is told as a busy provider is.
                    // Said as a document the device kept because it changed, it sent the person to compare a
                    // file nobody had changed.
                    if (handled == null) {
                        if (withCurrentMemory(access) { true } == null) reopened = true else busyRefusal = true
                    }
                    handled == false
                }
            }
            // A folder the device did not give up stays there under its name.
            if (job.isDirectory && (declined || refused || busyRefusal)) {
                session.leaveStanding(job.localPath, queued.lineKey.takeUnless { queued.outright }, renamePending = false)
            }
            // The journal line goes once the removal is done with, sent or declined, and the folder's mark says so
            // ([markDone]). One the device could not take yet stays for the next open to offer again, and a folder's
            // declined removal stays as kept, where the device holds it ([keepDeletePending]), before the mark says it
            // is done: a process that ends between the two leaves the next open a line that tells the folder was
            // declined, where a mark without it left the removal to be offered, and said, again.
            if (!busyRefusal && !reopened && !refused) {
                val line = queued.localPath
                val keptFolder = declined && job.isDirectory
                // The device holds no folder there now, nor under it, which the record of its folders says.
                if (job.isDirectory && !keptFolder && !replacedLocally) {
                    withCurrentMemory(access) {
                        mirrorRoot?.let { noteDeviceFolderGone(it, File(job.localPath)) }
                    }
                }
                if (keptFolder) keepDeletePending(line, queued.lineKey, job.localPath)
                // Dealt with at another name ([resolvedAtRun]), it says nothing of a folder the device still has at its own.
                val elsewhere = job.localPath != queued.localPath && job.isDirectory &&
                    mirrorRoot?.let { recordedFolders(it) }?.containsKey(queued.relativePath) == true
                if (replacedLocally || markDone(session, *listOfNotNull(queued.localPath.takeUnless { elsewhere }, job.localPath).toTypedArray())) {
                    if (!keptFolder) clearDeletePending(line, queued.isDirectory, queued.lineKey)
                    if (job.localPath != queued.localPath) clearDeletePending(job.localPath, job.isDirectory, job.lineKey)
                }
            }
            if (reopened) {
                Logger.i(tag, "Not deleting ${job.relativePath} now: another open has begun, and the folder's next one sends it")
            }
            if (replacedLocally) return
            if (busyRefusal) {
                announceDeleteBusy(File(job.localPath))
            } else if (refused) {
                announceDeleteRefused(File(job.localPath))
            }
            // Both cleanups below run whatever the device folder decided.
            // The mirror entry is already unlinked, so what they remove is
            // stale either way, and skipping them on a refusal would leave
            // the reclaim reporting the copy for ever as holding work the
            // device does not have.
            //
            // The enqueue resolved that path to the document it was about to
            // remove, and the resolution is cached. Left behind, the entry
            // answers for a name the device no longer holds: the next event
            // on a recreated path writes into the dead document, and a rename
            // into that name is refused its pair. Nothing else removes these,
            // so the delete that strands them is the delete that clears them.
            withCurrentMemory(access) {
                if (!busyRefusal && job.relativePath.isNotEmpty() && job.safTreeUri != null) {
                    forgetCachedSubtree(job.safTreeUri, job.relativePath)
                }
                // And the upload record, for the same reason and with the same
                // reach. A journal line is keyed by the mirror path and is removed
                // only by a write of that path that lands, so a write-back that gave
                // up left one standing, deliberately, and nothing ever retired it
                // once the file it names went away. Since a file rename arrives here
                // as MOVED_FROM, one failed save followed by renaming the file in the
                // editor was enough to strand a journal line for a path that no
                // longer exists. A later initial sync reads that journal.
                // The claims are what keep this off a path somebody is streaming
                // into right now; see [consumeStaleUploadRecord]. The path the event named, also
                // for a delete looked up under the name a rename that gave way left ([resolvedAtRun]).
                if (!Files.isRegularFile(File(queued.localPath).toPath(), LinkOption.NOFOLLOW_LINKS)) {
                    consumeStaleUploadRecordImpl(queued.localPath)
                }
                // A save held back for this path has nothing left to send, and a file
                // made again under the name is a new document that its own create
                // writes, which ends a hold too. Left standing until then, the hold was
                // tried against the deleted document whenever the loop found its queue
                // empty before the create's event arrived, which on a provider whose
                // ids are not paths fails and reports the new file's save as lost.
                heldBack.remove(job.localPath)
                settledHeldWait.remove(job.localPath)
            }
            // What was sent before this of the folder made at the name since went into the one now gone.
            if (sentBefore) session.offer(job.copy(type = SyncType.CREATE, safDocUri = null, lineKey = null), live = true)
        }
        SyncType.RENAME -> {
            // safDocUri is the document under the *old* name here, and localPath the
            // new one. Falling back to a create when the provider will not rename is
            // not a nicety: without it a provider lacking FLAG_SUPPORTS_RENAME would
            // leave the new name absent from the device entirely, which is worse than
            // the duplicate this job exists to avoid.
            //
            // A rename that succeeds does not re-upload what the device already holds,
            // and it should not: the watcher has been writing every change in that
            // subtree back as it happened, so re-sending it would be a file-by-file
            // rewrite of a copy that is already correct, 1500 provider writes for a
            // renamed `src/`, with every save queued behind them. It sends what the
            // record does not vouch for under the new name instead ([notVouchedUnder]):
            // what was made or saved in the folder while no watch of it ran, between
            // the rename on disk and the start of the watch of its new name, and with
            // it a changed file whose directory fell past [MAX_WATCHED_DIRECTORIES],
            // which no observer reported.
            //
            // A move to a different directory is a second call and comes first: it is
            // the one a provider can lack, and refused after the rename it would leave
            // the folder in the old directory under the new name. Only where the
            // directory it goes into holds its old name is the rename first ([moveUnderNewName]).
            // Where the parents match, `safSourceParentUri` is null and nothing here changes.
            //
            // The destination parent is re-resolved when the event could not resolve
            // it, because "could not" is usually timing rather than absence:
            // `mkdir lib && mv util lib/` delivers the MOVED_TO while lib's own
            // create job is still ahead of this one in the queue, and the answer
            // from event time cannot see a document that lands a tick later.
            // Every save this thread took off the queue before it came to this job is noted by now, so the
            // ones it dropped for the old directory, taken above, are added to the ones queued when the job
            // was offered: their files moved with the directory, and the replay writes whatever the mirror
            // holds at the new path.
            val lateSaves = queued.previousPath?.let { previous ->
                claimedSaves.map { job.relativePath + "/" + it.removePrefix(previous + File.separator) }
            }.orEmpty()
            val renamedSaves = (job.renamedSaves + lateSaves).distinct()
            val localFile = File(job.localPath)
            // A folder the rename did not take stays on the device under its old name, until the next open sends it.
            fun stays() {
                if (job.isDirectory) job.previousPath?.let {
                    session.leaveStanding(it, job.lineKey ?: directoryKeyOf(localFile)?.toString(), renamePending = true)
                }
            }
            fun dropped(saves: List<String>) {
                announceDroppedRename(localFile, saves, mirrorRoot)
                stays()
            }
            if (withCurrent(access) { true } == null) {
                dropped(renamedSaves)
            } else {
                // Acquire the provider claim outside [mirror.lock] so a slow provider
                // claim wait cannot hold the mirror turn lock or invert lock order
                // against queued file saves.
                val mutation = job.safDocUri?.let { claimProviderMutationWithin(it, providerClaimWaitMs) }
                if (mutation == null) {
                    dropped(renamedSaves)
                } else try {
                    // Looked up once the claim is held rather than before its wait, for the reason
                    // above: a destination another write was making while the wait ran is there by
                    // now, and an answer taken before the wait dropped the move with a notice.
                    val targetParentUri = job.safParentUri
                        ?: if (job.safSourceParentUri != null && job.relativePath.isNotEmpty()) {
                            // Only while the cache still belongs to this job's tree. A
                            // drain can outlive its folder, and a cache refilled for the
                            // next one answers a relative path with the wrong folder's
                            // documents; declining costs the documented stale-copy
                            // fallback, which the pre-existing behaviour was anyway.
                            job.safTreeUri?.takeIf { it == cacheTree }?.let {
                                folderToGoInto(it, File(job.relativePath).parent ?: "", mirrorRoot, access)
                            }
                        } else {
                            null
                        }
                    // The claim goes back before the turn does; see [withCurrent].
                    if (withCurrent(access, { releaseProviderMutation(mutation) }) {
                        // The folder at the new name goes first, as renamed onto it the provider invents another name.
                        // Judged here, after the claim's wait, which is long enough for another app to change it.
                        val blocked = job.replaces != null && !removeGivingWay(job, job.replaces)
                        // Renaming is skipped when the name did not change, which is the common
                        // shape of a move: dragging `src/util` into `src/legacy/` keeps the name.
                        // Decided from the two paths rather than from the moved document's URI,
                        // because a document ID is not required to be a path and reading a name
                        // out of one is only right on the providers where it happens to be.
                        val nameUnchanged = job.previousName == localFile.name
                        val renamesFirst = !nameUnchanged && !blocked && job.safSourceParentUri != null &&
                            targetParentUri != null && job.previousName != null && job.safTreeUri?.let {
                                providerHoldsImpl(it, File(File(job.relativePath).parentFile, job.previousName).path)
                            } == true
                        val moved = when {
                            blocked -> null
                            job.safSourceParentUri != null && targetParentUri != null ->
                                if (renamesFirst) moveUnderNewName(job, job.safDocUri, job.safSourceParentUri, targetParentUri)
                                else moveInSaf(job.safDocUri, job.safSourceParentUri, targetParentUri)
                            // A rename inside one directory has nothing to move. This arm is
                            // only that case: [handleMirrorEvent] does not offer a RENAME at
                            // all when the pair crossed directories and the source parent
                            // could not be resolved, because renaming in the parent the
                            // document is already in is not the move that was asked for.
                            job.safSourceParentUri == null -> job.safDocUri
                            // A cross-directory move that could not be attempted has not
                            // happened, whatever an unchanged name implies; reporting it
                            // done is what left the device holding the old parent forever.
                            else -> null
                        }
                        val renamed = moved?.let {
                            if (nameUnchanged || renamesFirst) it else renameInSaf(it, localFile.name)
                        }
                        // Whether the document is now where the user put it, under whatever
                        // name. The second arm of the `when` above hands back the document that
                        // never moved, so a non-null [moved] on its own does not mean a move
                        // happened; only the first arm calls `moveDocument`, and it is the arm
                        // that requires a source parent.
                        val relocated = moved != null && job.safSourceParentUri != null
                        val storedUri = renamed ?: moved?.takeIf { relocated }
                        if (storedUri != null) {
                            val storedName = storedDocumentName(storedUri)?.takeIf { isSafeSegment(it) }
                            // The folder renamed, still at its new name, where the device may hold it alone. Before the
                            // lines under the old name move to this one.
                            val occupant = job.lineKey?.takeIf { job.isDirectory && it == directoryKeyOf(localFile)?.toString() }
                            if (occupant != null && storedName == localFile.name) {
                                dropDeparturesFrom(localFile.absolutePath, occupant) {
                                    job.safTreeUri?.let { holdsOnly(it, parentPathOf(job.relativePath), storedName, access) } == true
                                }
                            }
                            // Before the departure's line goes, which tells what was written before the rename. Where the
                            // lines cannot follow, as when the journal cannot be rewritten, the record's rows stay under
                            // the old name with them and so does the departure: the next open finishes the move from
                            // what they say, where a departure gone and rows moved left nothing to tell it by.
                            val carried = when {
                                !job.isDirectory -> true
                                storedName == null -> false
                                else -> job.previousPath?.let {
                                    carryUnder(session, job, it, File(localFile.parentFile, storedName).absolutePath)
                                } ?: true
                            }
                            // A save held for a document under the old name goes to the new one with the rest:
                            // the replay finds the document there by name and asks [keepsDeviceEdit] again, so
                            // the URI the hold captured, which a provider whose ids are paths hands to whatever
                            // is made at the old path next, is never written through.
                            val heldSaves = job.previousPath?.let { previous ->
                                val below = previous + File.separator
                                val held = heldBack.keys.filter { it == previous || it.startsWith(below) }
                                held.forEach { heldBack.remove(it) }
                                settledHeldWait.keys.removeAll { it == previous || it.startsWith(below) }
                                held.filter { it.startsWith(below) }.map { job.relativePath + "/" + it.removePrefix(below) }
                            }.orEmpty()
                            val replay = (renamedSaves + heldSaves).distinct()
                            if (storedName != null) {
                                val actualFile = File(localFile.parentFile, storedName)
                                val actualMirror = mirrorNamedAsStoredImpl(storedUri, localFile, storedName, mirrorRoot)
                                val rowsFollowed = job.previousPath?.let {
                                    renameDeviceMemoryUnder(File(it), actualFile, rows = carried, directory = job.isDirectory)
                                } ?: true
                                val followed = carried && rowsFollowed
                                // One made for this folder while another had its name is told by its tag from here.
                                val renamedTo = job.mirrorRoot?.let { actualFile.toRelativeString(it) }
                                if (followed && job.isDirectory && renamedTo != null && recordedFolders(job.mirrorRoot)?.get(renamedTo) == "") {
                                    val own = job.folderTag.ifEmpty { if (occupant != null) folderTags.ensure(localFile) else "" }
                                    if (own.isNotEmpty()) noteDeviceFolder(job.mirrorRoot, actualFile, own)
                                }
                                job.mirrorRoot?.let { markHeld(it, actualMirror) }
                                // Last of what the rename leaves written down: the departure's line tells a process that
                                // ended before here, from the rows and the lines under the old name, that the device took
                                // the rename. It stays where either could not follow, for the next open to finish.
                                if (followed) departureDone(session, queued, job)
                                if (job.safTreeUri != null && job.mirrorRoot != null) {
                                    val actualPath = actualFile.relativeTo(job.mirrorRoot).path
                                    forgetCachedSubtree(job.safTreeUri, job.relativePath)
                                    val storedId = DocumentsContract.getDocumentId(storedUri)
                                    cacheDocId(job.safTreeUri, actualPath, storedId)
                                    // With what was filed under the old name since the event and is stale now.
                                    val heldBelow = job.knownBelow + job.previousPath?.let {
                                        forgetCachedSubtree(job.safTreeUri, File(it).relativeTo(job.mirrorRoot).path)
                                    }.orEmpty()
                                    // And what was made in it since its rename, or that of a folder it is in, was claimed.
                                    val old = job.previousPath?.let { File(it).relativeTo(job.mirrorRoot).path + "/" }
                                    val madeSince = (forgotten.keys + session.forgottenDocIds.keys)
                                        .filter { old != null && it.startsWith(old) }.map { it.removePrefix(old.orEmpty()) }
                                    refileRenamedChildren(job.safTreeUri, actualPath, storedId, (heldBelow + madeSince).toSet())
                                    if (actualMirror == actualFile) {
                                        val following = if (actualMirror != localFile) {
                                            session.queued().filter {
                                                (it.type == SyncType.CREATE || it.type == SyncType.MODIFY) &&
                                                    it.localPath.startsWith(localFile.absolutePath + File.separator)
                                            }.map { it.relativePath }
                                        } else emptyList()
                                        // With the rows still under the old name none is vouched for here, and the next open,
                                        // which finishes the move, sends what it finds the device lacks.
                                        val unvouched = if (followed) notVouchedUnder(session, actualMirror, job) else emptyList()
                                        replayRenamedWrites(session, job, actualMirror, replay + following + unvouched, mutation)
                                    } else {
                                        // The device stored another name and the mirror could not take it too,
                                        // so these stay under the name the person gave, where nothing sends them.
                                        // Only the saves are named: the folder itself is on the device.
                                        announceUnsentSaves(replay, job.mirrorRoot)
                                    }
                                }
                            } else {
                                // The provider moved, but its new path cannot be verified yet.
                                if (carried) departureDone(session, queued, job)
                                unfetched.add(localFile.parentFile.absolutePath)
                                announceDroppedRename(localFile, replay, mirrorRoot)
                            }
                        }
                        if (renamed == null && !relocated) {
                            if ((targetParentUri == null || blocked) && leaveToComparison(session, localFile)) {
                                // The folder it goes into is still to come, or is elsewhere by now, or another is to leave
                                // the name first: made there from the mirror, what this one holds went into that one.
                                knownAgain(job, forgotten)
                            } else if (!localFile.exists()) {
                                stays()
                            } else if (targetParentUri == null || job.safTreeUri == null || mirrorRoot == null) {
                                dropped(renamedSaves)
                            } else if (createInSafImpl(
                                    localFile, targetParentUri, job.safTreeUri, mirrorRoot, mutation = mutation,
                                    insteadOf = job.previousPath, ofFile = !job.isDirectory,
                                )
                            ) {
                                // One that was removed and that the device keeps for what it holds unread, whose removal
                                // the comparison left to this job.
                                if (blocked && session.compares && !session.leftStanding.containsKey(localFile.path) &&
                                    holdsUnread(localFile.path, isDirectory = true)
                                ) {
                                    keepUnread(localFile, job.relativePath, isDirectory = true, changed = false)
                                }
                                // The new name is made from the mirror and the folder stays under the old one, which no
                                // open sends a rename of now.
                                if (job.isDirectory) job.previousPath?.let {
                                    session.leaveStanding(it, job.lineKey ?: directoryKeyOf(localFile)?.toString(), renamePending = false)
                                    departureDone(session, queued, job)
                                }
                            } else {
                                stays()
                            }
                        } else if (renamed == null) {
                            // The move landed and the rename did not, which a provider carrying
                            // FLAG_SUPPORTS_MOVE and not FLAG_SUPPORTS_RENAME produces. The
                            // create fallback is the wrong answer here and used to run anyway:
                            // the device would keep the whole moved subtree under its OLD name
                            // in the NEW parent and gain a second copy under the new name, built
                            // from the mirror, capped at [MAX_UPLOAD_ENTRIES] and missing
                            // everything [SKIP_DIRECTORIES] kept out. The fallback exists for
                            // the case where nothing moved at all, where the alternative is the
                            // new name being absent from the device entirely. That is not this
                            // case: the content is on the device, whole, in the right place, and
                            // wearing the old name.
                            Logger.w(
                                tag,
                                "Moved ${localFile.name} on the device but could not rename it; " +
                                    "it is in the right folder under its previous name",
                            )
                        }
                    } == null) dropped(renamedSaves)
                } finally {
                    releaseProviderMutation(mutation)
                }
                // Only while the folder renamed is still there: once it has moved on, all it holds is gone from this name.
                // Its watch knows which that is where the departure it was renamed by was heard without telling.
                if (!job.isDirectory) return
                val key = job.lineKey ?: watchedDirectoryKeys[job.localPath]?.toString() ?: return
                sendUnheardRemovals(session, job, key) { directoryKeyOf(localFile)?.toString() == key }
                sendMadeWhereLeft(session, job)
            }
        }
    }
}


/**
 * The folder at [path] of the device for a rename to go into, made where the device holds none and the mirror under
 * [root] has none any more. One that a folder was put into and that was removed or renamed right after, as
 * `mkdir t; mv d t/d; rm -r t`, is gone from the mirror when its own create runs, which makes nothing then. The device
 * kept `d` under the name it had left, in the way of what was put there since, and the next open brought its files
 * back. Made, the jobs behind this one take the folder on from there, or remove it. Filed as a renamed folder is
 * ([refileRenamedChildren]), which its own removal is told by. For a caller that has claimed the provider.
 */
private fun SafSyncEngine.folderToGoInto(tree: Uri, path: String, root: File?, access: OutboundAccess?): Uri? {
    resolveDocumentUriImpl(tree, path, access)?.let { return it }
    if (root == null || File(root, path).isDirectory || providerHoldsImpl(tree, path) != false) return null
    val parent = folderToGoInto(tree, parentPathOf(path), root, access) ?: return null
    val name = File(path).name
    return withCurrent(access) {
        val made = try {
            DocumentsContract.createDocument(
                context.contentResolver, parent, DocumentsContract.Document.MIME_TYPE_DIR, name,
            )
        } catch (e: Exception) {
            Logger.w(tag, "Could not make the folder a rename goes into: ${e.javaClass.simpleName}")
            null
        }
        // Under another name, or one the provider does not give, nothing behind this job finds it.
        if (made != null && storedDocumentName(made) != name) {
            deleteFromSafImpl(made)
            null
        } else made?.also {
            synchronized(docIdCache) { if (cacheTree == tree) renamedDocIds[path] = DocumentsContract.getDocumentId(it) }
            // For a comparison that takes the place of the jobs behind this one, which else leaves it there.
            noteDeviceFolder(root, File(root, path), "")
        }
    }
}


/**
 * Sends the removal of what the device holds under [job]'s folder, by the documents this engine knows there, and the
 * mirror does not, where nothing else deals with it: a folder is not watched between the rename on disk and the start of
 * the watch of its new name, so what a program removes from it meanwhile raises no event, as what it makes there does not
 * ([notVouchedUnder]). Left on the device, it was back at the next open. Only what the mirror held: a file whose bytes
 * this engine knows, a folder with a tag, never one another app has put there. One removal of the highest folder gone
 * covers what is below it. [key] is that folder's identity. Nothing unless [stillThere], asked once the mirror has been
 * read.
 */
private fun SafSyncEngine.sendUnheardRemovals(
    session: WatchSession, job: SyncJob, key: String? = job.lineKey, stillThere: () -> Boolean = { true },
) {
    val root = job.mirrorRoot ?: return
    val tree = job.safTreeUri ?: return
    val prefix = job.relativePath + "/"
    val known = synchronized(docIdCache) {
        if (cacheTree != tree) return
        (docIdCache + renamedDocIds).filterKeys { it.startsWith(prefix) }.toSortedMap()
    }
    // In the order a departure goes through them, so that none on its way is missed: first what the watcher tells of once
    // it finds it gone from the folder that is there ([tellUnheard]).
    val held = directoryKeyOf(File(job.localPath))?.takeIf { it.toString() == key }
        ?.let { session.heldLeaving[it] }?.folders?.keys.orEmpty().map { File(job.localPath, it).path }
    val folders = recordedFolders(root)
    val leaving = synchronized(vanishedLock) {
        (vanishedDirectories + unclaimedDepartures + movedDepartures).map { it.localPath } + session.claiming
    } + session.underway().filter { it.seq != job.seq }.flatMap { other ->
        // A rename takes its folder from where the device has it, which this one has just moved ([resolvedAtRun]).
        listOfNotNull(if (other.type == SyncType.DELETE) other.localPath else other.previousPath) +
            namesTagged(folders, other.folderTag).map { File(root, it).path }
    }
    val gone = ArrayList<File>()
    val told = ArrayList<String>()
    for (path in known.keys) {
        val file = File(root, path)
        fun under(folder: String) = file.path == folder || file.path.startsWith(folder + File.separator)
        if (!nothingAt(file) || gone.any { under(it.path) } || leaving.any(::under) || told.any(::under) ||
            held.any { under(it) && nothingAt(File(it)) }
        ) continue
        // A folder the watch found there is one it tells of, which it may not have heard leave yet: taken for removed, one
        // renamed into another place was refused for what only the device holds in it, or lost its files there first.
        if (watchedDirectoryKeys.containsKey(file.path) || leftSince(file.path, job.departure)) told += file.path
        else if (file.path !in unfetched && file.path !in keptOnDevice &&
            (deviceSeen[file.path]?.sha256 != null || !folders?.get(path).isNullOrEmpty())
        ) gone += file
    }
    if (gone.isEmpty() || !stillThere()) return
    for (file in gone) {
        val path = file.toRelativeString(root)
        val isDirectory = documentIsDirectory(DocumentsContract.buildDocumentUriUsingTree(tree, known.getValue(path))) ?: continue
        if (!shouldWriteBack(path, isDirectory)) continue
        noteDeletePending(file, isDirectory, key = null)
        val flag = if (isDirectory) IN_ISDIR else 0
        handleMirrorEvent(FileObserver.DELETE or flag, file, root, tree, session, movedOut = isDirectory)
    }
}


/**
 * Sends what stands in [job]'s folder at a name that a rename queued behind it takes the device's folder from, behind that
 * rename: made before the watch of [job]'s folder began, it is told of by nothing, and [notVouchedUnder] left it out. Not
 * a folder the device has, back there or on its way.
 */
private fun SafSyncEngine.sendMadeWhereLeft(session: WatchSession, job: SyncJob) {
    val root = job.mirrorRoot ?: return
    val tree = job.safTreeUri ?: return
    val queued = session.queued()
    val left = queued.filter { it.type == SyncType.RENAME }.mapNotNullTo(LinkedHashSet()) { it.previousPath }
    for (path in left) {
        val file = File(path)
        if (!path.startsWith(job.localPath + File.separator) || nothingAt(file) ||
            queued.any { it.type != SyncType.DELETE && it.localPath == path } ||
            namesTagged(recordedFolders(root), folderTags.read(file)).isNotEmpty()
        ) continue
        handleMirrorEvent(FileObserver.CREATE or if (file.isDirectory) IN_ISDIR else 0, file, root, tree, session)
    }
}


/**
 * What [dir], a folder a rename has just carried to its new name on the device, holds that the record does not
 * vouch for under that name, as paths for [replayRenamedWrites]: a file whose copy no row names, and a folder no
 * row lies under, which goes whole. The watcher stops the watch of a folder at its departure and starts the watch
 * of its new name at its arrival, so what a program makes or saves in it between the rename on disk and that start
 * raises no event, and the rename carries only what the device already held. Read once the rows have moved with
 * the rename ([renameDeviceMemoryUnder]), and nothing where the record cannot be read, since then nothing tells a
 * copy the device holds from one it lacks. A path a queued job sends, and what is in a folder one queued behind this one
 * makes or moves, is left to that job.
 */
internal fun SafSyncEngine.notVouchedUnder(session: WatchSession, dir: File, job: SyncJob): List<String> {
    val root = job.mirrorRoot ?: return emptyList()
    val lines = readSyncedRecord(File(root.path + SYNCED_RECORD_SUFFIX))
    if (lines?.firstOrNull() != RECORD_HEADER) return emptyList()
    val rows = lines.drop(1).associateBy { splitRecordLine(it).first }
    val folders = HashSet<String>()
    // A row whose file is gone vouches for no folder: the device lost that folder with the file when the one it was in
    // was removed or moved out, and the folder made at its name since is another.
    val under = dir.toRelativeString(root) + "/"
    for (row in rows.keys) {
        val path = unescapeRecordPath(row.substringBefore('\t'))
        if (!path.startsWith(under) || nothingAt(File(root, path))) continue
        var folder = parentPathOf(path)
        while (folder.isNotEmpty() && folders.add(folder)) folder = parentPathOf(folder)
    }
    val queued = session.queued()
    val queuedPaths = queued.filter { it.type != SyncType.DELETE }.mapTo(HashSet()) { it.localPath }
    val entries = uploadPlan(dir, MAX_UPLOAD_ENTRIES).entries
    // Asked once it is listed: what is in another folder, which took the name since, is for that one's own job to send.
    val here = directoryKeyOf(dir)?.toString() == job.lineKey
    if (!here && !job.lineKey.isNullOrEmpty()) return emptyList()
    // Not a create of the folder renamed here, which the device has: it sends nothing of what is in it.
    val whole = queued.filter {
        it.type == SyncType.RENAME || it.type == SyncType.CREATE && it.isDirectory && !(here && it.localPath == dir.path)
    }.mapTo(ArrayList()) { it.localPath + File.separator }
    // A path a queued rename takes the device's folder away from holds, until that rename has run, that folder: sent
    // now, what was made at the name went into it, and the rename carried it on.
    val leaving = queued.filter { it.type == SyncType.RENAME }.mapNotNull { it.previousPath }
    val found = ArrayList<String>()
    for (entry in entries) {
        val path = entry.absolutePath
        if (path in queuedPaths || whole.any { path.startsWith(it) } ||
            leaving.any { path == it || path.startsWith(it + File.separator) }
        ) continue
        val relative = entry.toRelativeString(root)
        if (if (entry.isDirectory) relative in folders else isRecorded(rows, relative, entry, session.since)) continue
        if (entry.isDirectory) whole += path + File.separator
        found += job.relativePath + "/" + entry.toRelativeString(dir)
    }
    return found
}


/**
 * Moves [doc], the folder [job] renames, from [from] into [target] with its new name given first: a move keeps the name,
 * and the platform's provider refuses it where [target] holds that one, as in `mv a/src old` beside another `src`. Where
 * [from] holds the new name too, the provider gives the folder one of its own there, which it loses once it is moved. Not
 * moved, it gets its old name back.
 */
private fun SafSyncEngine.moveUnderNewName(job: SyncJob, doc: Uri, from: Uri, target: Uri): Uri? {
    val name = File(job.localPath).name
    val renamed = renameInSaf(doc, name) ?: return null
    val moved = moveInSaf(renamed, from, target)
    if (moved == null) {
        job.previousName?.let { renameInSaf(renamed, it) }
        return null
    }
    val given = storedDocumentName(moved)
    return if (given == null || given == name) moved else renameInSaf(moved, name) ?: moved
}


/**
 * Removes [folder], which the device holds at [job]'s new name, and forgets its documents, where it may give way to
 * the folder renamed onto it: it holds nothing, or only what this engine knows and the device still holds as it read
 * it, as its delete would require ([directoryDeleteIsSafe]). The mirror's folder at that name can hold the same files,
 * where the folder renamed here is one that went through the name: the record lets go of them before the device does
 * ([dropRecordRowsUnder]), and the rename sends them again ([notVouchedUnder]).
 */
private fun SafSyncEngine.removeGivingWay(job: SyncJob, folder: Uri): Boolean {
    val tree = job.safTreeUri ?: return false
    if (!holdsNothing(tree, DocumentsContract.getDocumentId(folder)) && !directoryDeleteIsSafe(job, folder)) return false
    if (job.mirrorRoot?.let { dropRecordRowsUnder(it, File(job.localPath)) } == false) return false
    if (!deleteFromSafImpl(folder)) return false
    forgetCachedSubtree(tree, job.relativePath)
    return true
}


/**
 * Takes out of [kept], a folder the device keeps, what had been sent there under the name [job], made from the copy in
 * place of a rename, left: written down first, so that a death leaves them to the next open, then sent as removals are.
 */
private fun SafSyncEngine.removeSentThere(session: WatchSession, job: SyncJob, kept: String, access: OutboundAccess?) {
    val root = job.mirrorRoot ?: return
    val removals = sentUnder(File(job.previousPath ?: return), File(job.localPath), root, kept, wallClock())
        .filter { it.isDirectory || deviceSeen[it.path]?.sha256 != null }
    writeDeletesPending(removals)
    for (removal in removals) removeAt(session, job, removal.path, removal.isDirectory, removal.key, access)
}

/** Removes what the device holds at [path], as a removal queued where [job] is does. */
private fun SafSyncEngine.removeAt(
    session: WatchSession, job: SyncJob, path: String, isDirectory: Boolean, key: String?, access: OutboundAccess?,
) {
    val root = job.mirrorRoot ?: return
    val tree = job.safTreeUri ?: return
    val relative = File(path).toRelativeString(root)
    processWriteBackJob(
        session,
        SyncJob(
            SyncType.DELETE, path, resolveDocumentUriImpl(tree, relative, access), null, tree, job.timestamp,
            relativePath = relative, isDirectory = isDirectory, mirrorRoot = root,
            generation = job.generation, lineKey = key, seq = job.seq,
        ),
    )
}

/**
 * Whether what [job] takes out of a folder the device keeps, now at [now] in the mirror, can go: a file once the device
 * holds at its new place what the mirror has there, if it still has anything; a folder once nothing is left in it.
 */
internal fun SafSyncEngine.canTakeOut(job: SyncJob, now: File, access: OutboundAccess?): Boolean {
    val tree = job.safTreeUri ?: return false
    if (job.isDirectory) {
        // Gone already, or unasked: what follows tells the two apart.
        val uri = job.safDocUri ?: return true
        return holdsNothing(tree, DocumentsContract.getDocumentId(uri))
    }
    val mirrorRoot = job.mirrorRoot ?: return false
    if (!Files.isRegularFile(now.toPath(), LinkOption.NOFOLLOW_LINKS)) return true
    val relative = now.toRelativeString(mirrorRoot)
    val uri = resolveDocumentUriImpl(tree, relative, access) ?: return false
    val (held, length) = runCatching {
        openOutboundSource(now, mirrorRoot).use { source ->
            sha256(source.input, Long.MAX_VALUE)
        }
    }.getOrNull() ?: return false
    return held.contentEquals(deviceSha256(uri, length))
}

/** Whether the device holds one document named [name] in the folder at [parent] of [tree], and said so. */
internal fun SafSyncEngine.holdsOnly(tree: Uri, parent: String, name: String, access: OutboundAccess?): Boolean {
    // A drain can outlive its folder, and the cache then answers a path with the next folder's documents.
    if (tree != cacheTree) return false
    val uri = resolveDocumentUriImpl(tree, parent, access) ?: return false
    return runCatching {
        listChildDocuments(tree, DocumentsContract.getDocumentId(uri))[name]?.singleOrNull() != null
    }.getOrDefault(false)
}

/**
 * The departure [job], a rename or what is sent instead of one, answers is done with, so the line the watcher wrote
 * down for it goes. The folder's mark says the old name is done with, and may be given to another folder there, only
 * where no folder has left it since and no later rename of it is still to be sent, which may be numbered before this
 * one. Nothing for a job that renames nothing.
 */
private fun SafSyncEngine.departureDone(session: WatchSession, queued: SyncJob, job: SyncJob) {
    if (job.previousPath == null) return
    for (old in setOfNotNull(job.previousPath, queued.previousPath)) {
        val again = session.underway().any { it !== queued && it.type == SyncType.RENAME && it.previousPath == old }
        clearDeletePending(old, isDirectory = true, key = job.lineKey) {
            again || leftSince(old, job.departure) || markDone(session, old)
        }
    }
    job.lineKey?.let { finishOfferedRenames(it, job.localPath) }
}

/**
 * Records that the folder of identity [key] stays on the device at [path], which it left in the mirror
 * ([LeftStanding]). A removal declined at a name whose folder is still to be renamed is of one made there since, and
 * leaves the name to that rename.
 */
internal fun WatchSession.leaveStanding(path: String, key: String?, renamePending: Boolean) {
    leftStanding.compute(path) { _, left ->
        if (left?.renamePending == true && !renamePending) left else LeftStanding(key.orEmpty(), renamePending)
    }
}

/** Forgets the folder left standing at [path] where it is the one of identity [key], back there since. */
private fun WatchSession.backAgain(path: String, key: String?) {
    if (!key.isNullOrEmpty()) leftStanding.computeIfPresent(path) { _, left -> left.takeUnless { it.key == key } }
}

/** The folders left standing whose identity [key] is of a folder removed since, which no folder at their name is. */
private fun WatchSession.identityGone(key: String) {
    leftStanding.replaceAll { _, left -> if (left.key == key) LeftStanding("", left.renamePending) else left }
}

/**
 * Takes what is known under [from] to [to], where the rename [job] carries has put it on the device: the folders left
 * standing there, and the journal's lines written before the departure ([carryDeletesUnder]). True where those lines
 * are under [to] now.
 */
private fun SafSyncEngine.carryUnder(session: WatchSession, job: SyncJob, from: String, to: String): Boolean {
    val below = from + File.separator
    for (name in session.leftStanding.keys.filter { it.startsWith(below) }) {
        session.leftStanding.remove(name)?.let { session.leftStanding[to + File.separator + name.removePrefix(below)] = it }
    }
    return carryDeletesUnder(from, job.lineKey, from, to)
}

/**
 * The nearest folder the device holds at [path] or above it under a name it left in the mirror, with that name, or
 * null. Not one whose folder is back there in the mirror by now.
 */
internal fun WatchSession.standingAt(path: String): Pair<String, LeftStanding>? {
    if (leftStanding.isEmpty()) return null
    var name: String? = path
    while (name != null) {
        val left = leftStanding[name]
        if (left != null && directoryKeyOf(File(name))?.toString() != left.key) return name to left
        name = File(name).parent
    }
    return null
}

/**
 * Leaves [job] unsent, under [name], where the folder still to be renamed on the device stands: sent, it went into
 * that folder, over what it holds, and the next open's rename carried it on. The next open sends it after the rename,
 * from the mirror, and a removal's line waits for that open in the journal.
 */
private fun SafSyncEngine.leaveUnsent(
    session: WatchSession, job: SyncJob, name: String, claimedSaves: List<String>, mirrorRoot: File?,
) {
    when (job.type) {
        SyncType.DELETE -> Unit
        SyncType.RENAME -> {
            announceDroppedRename(File(job.localPath), job.renamedSaves + claimedSaves, mirrorRoot)
            if (job.isDirectory) job.previousPath?.let { session.leaveStanding(it, job.lineKey, renamePending = true) }
        }
        // Once for all that is made there, by the name that stands.
        SyncType.CREATE, SyncType.MODIFY -> File(name).takeIf { it.exists() }?.let(::announceLost)
    }
}

/**
 * [job] without the document it names where that has gone to another name since its event, along with a folder renamed on
 * the device: by an id that does not change with the name, the save or the delete reached the document at its new one.
 */
private fun SafSyncEngine.stillThere(queued: SyncJob, access: OutboundAccess?): SyncJob {
    val tree = queued.safTreeUri ?: return queued
    // Nor the folder it goes in where that one has gone, and another has the name.
    val job = queued.copy(safParentUri = queued.safParentUri?.let { resolveDocumentUriImpl(tree, parentPathOf(queued.relativePath), access) })
    val id = job.safDocUri?.takeIf { job.type == SyncType.DELETE || job.type == SyncType.MODIFY }?.let(DocumentsContract::getDocumentId) ?: return job
    val now = cachedDocId(tree, job.relativePath) ?: resolveDocumentUriImpl(tree, job.relativePath, access)?.let(DocumentsContract::getDocumentId)
    return if (now == null || now == id) job.copy(safDocUri = job.safDocUri.takeIf { now != null }) else job.copy(safDocUri = null)
}

/**
 * [job] with the device documents it names looked up now, for a job whose event came while what puts them there was
 * still queued or being sent, as a rename of its path or of a folder above it, or its create ([SyncJob.resolveAtRun]);
 * that has run by now, in queue order.
 *
 * A delete names its document only where this engine has made what stands at the path, or read it under the name that
 * rename carried it to: a file's bytes, what is under a folder, or, for a folder with nothing under it that this engine read,
 * as an empty one, the folder itself, which the rename filed there from what this engine had listed
 * ([refileRenamedChildren]), or which that rename's claim took out of the cache, or which had the name before a rename
 * that brought nothing there, the folder it was of being none the device had; without the last two, the delete of an
 * empty folder was refused and the device kept the folder. [keepsDeviceDocument] then
 * checks the device's copy against them, as for any delete. Elsewhere a lookup by path finds whatever stands there by
 * now, so the delete is left as one that could not name its document. Where that rename gave way to a later one onto
 * the same name ([WatchSession.gaveWay]), the delete is of what the device still holds under the name the rename left,
 * and is looked up, and told of, under that name.
 *
 * A rename names its source and, for a move, the folder the source is in. Where the device holds no source, or
 * already holds the new name, the folder is made from the mirror, as a pair that was not claimed is. The line of its
 * departure stays then where the rename to the name it left is still pending, as one the device refused: it says where
 * that one goes on to, and without it the next open took the folder for one renamed to the name between.
 */
internal fun SafSyncEngine.resolvedAtRun(queued: SyncJob, access: OutboundAccess?, session: WatchSession): SyncJob {
    val tree = queued.safTreeUri ?: return queued
    val root = queued.mirrorRoot ?: return queued
    if (queued.type == SyncType.DELETE) {
        val left = session.gaveWay.entries.firstOrNull { (to, _) ->
            (queued.localPath == to || queued.localPath.startsWith(to + File.separator)) &&
                session.pending().any { it.type == SyncType.RENAME && it.localPath == to }
        }
        val job = if (left == null) queued else {
            val source = File(left.value.previousPath + queued.localPath.removePrefix(left.key))
            queued.copy(localPath = source.absolutePath, relativePath = source.relativeTo(root).path, safParentUri = null)
        }
        val read = if (job.isDirectory) deviceSeen.keys.any { it.startsWith(job.localPath + File.separator) } ||
                left != null && session.forgottenDocIds[job.relativePath] != null ||
                cachedDocId(tree, job.relativePath) != null ||
                synchronized(docIdCache) { cacheTree == tree && job.relativePath in renamedDocIds }
            else deviceSeen[job.localPath]?.sha256 != null
        return if (read) job.copy(safDocUri = resolveDocumentUriImpl(tree, job.relativePath, access)) else job
    }
    if (queued.type != SyncType.RENAME) return queued
    val heard = File(queued.previousPath ?: return queued).relativeTo(root).path
    // Another name where a folder it was in has been renamed on the device since, or is still to be.
    val folders = recordedFolders(root)
    val from = namesTagged(folders, queued.folderTag).filter { session.leftStanding[File(root, it).path] == null }
        .run { firstOrNull { it == heard } ?: firstOrNull { it != queued.relativePath } } ?: heard
    val job = queued.copy(previousPath = File(root, from).path, previousName = File(from).name)
    val target = resolveDocumentUriImpl(tree, parentPathOf(job.relativePath), access)
    // Free, or taken by a folder, which gives way when the job renames or stays, the new name then made from the mirror
    // ([removeGivingWay]). Never a folder the source is in, nor the source itself, back at its own name: there is
    // nothing to send then, and given way to itself an empty one was deleted and any other written again file by file.
    val held = from != job.relativePath && providerHoldsImpl(tree, job.relativePath) != false
    val folder = if (held && target != null && !from.startsWith(job.relativePath + "/")) {
        folderAt(tree, target, File(job.relativePath).name)
    } else null
    // Renamed for this one, another's went where this one is, with the other's files. By the tag this one has by now,
    // where it had none as its rename was heard: the device was given it since, at the new name.
    val own = queued.folderTag.ifEmpty {
        File(queued.localPath).takeIf { queued.lineKey != null && directoryKeyOf(it)?.toString() == queued.lineKey }
            ?.let { folderTags.read(it) }.orEmpty()
    }
    val anothers = holdsAnothers(session, folders, root, from, queued.lineKey, own, queued.relativePath)
    // Nor a document of the other kind, made at the name since: renamed for this one, a file went where the folder is.
    val source = if (!anothers && (!held || folder != null)) {
        resolveDocumentUriImpl(tree, from, access)?.takeUnless { documentIsDirectory(it) == !queued.isDirectory }
    } else null
    val crosses = parentPathOf(from) != parentPathOf(job.relativePath)
    val sourceParent = if (source != null && crosses) resolveDocumentUriImpl(tree, parentPathOf(from), access) else null
    if (source == null || crosses && sourceParent == null) {
        val pending = if (job.lineKey == null) emptyList() else runCatching { pendingRemovals() }.getOrDefault(emptyList())
        // Nor done with where the device has taken the rename and the rows still name the old one, as they could not be
        // saved: the next open moves them by its line.
        val goesOn = pending.any { it.key == job.lineKey && it.movedTo == job.previousPath } ||
            folder != null && own.isNotEmpty() && folders?.get(from) == own && providerHoldsImpl(tree, from) == false
        return job.copy(
            type = SyncType.CREATE, safParentUri = target, overHeld = false,
            previousPath = job.previousPath.takeUnless { goesOn },
        )
    }
    // With what the claim of a later rename, of a folder that held this one, took out of the cache.
    val knownBelow = withCurrentMemory(access) { forgetCachedSubtree(tree, from, session) }.orEmpty() +
        session.forgottenDocIds.keys.filter { it.startsWith("$from/") }.map { it.removePrefix("$from/") }
    return job.copy(
        safDocUri = source, safParentUri = target, safSourceParentUri = sourceParent, knownBelow = job.knownBelow + knownBelow,
        replaces = folder,
    )
}


/**
 * Whether the folder the device has at [from], by the tag that [folders], the record's, hold there, is another than the
 * one of identity [lineKey] that a rename takes from the name: the device was given that one at the name, from the
 * mirror, once this one had left it ([WatchSession.aheadCopies]), and never had this one. Or it has this one, by its
 * tag [own], at the new name [to] already, and at [from] one that stands there, or that a rename still to be sent
 * takes from there: both were found at the names they have now as the folder they are in was made there, and renamed,
 * the other's took this one's place. One that neither stands at [from] nor is to be taken from it is in the mirror no
 * more, and gives way to the folder renamed onto it.
 */
internal fun SafSyncEngine.holdsAnothers(
    session: WatchSession, folders: Map<String, String>?, root: File, from: String, lineKey: String?,
    own: String = "", to: String = "",
): Boolean {
    val there = folders?.get(from).orEmpty()
    if (own.isNotEmpty() && there.isNotEmpty() && there != own && folders?.get(to) == own &&
        (folderTags.read(File(root, from)) == there || session.queued().any { it.folderTag == there })
    ) {
        return true
    }
    val (tag, copied) = session.aheadCopies[File(root, from).absolutePath] ?: return false
    return lineKey != null && lineKey != copied && folders?.get(from) == tag
}

/**
 * Says that [file] did not reach the device because the folder it goes in was not found, and holds it for a later
 * try unless the provider answers that [folder] is not there.
 *
 * A folder the provider could not be asked about is not one it lacks: [resolveDocumentUriImpl] answers null for both. A
 * folder that is positively gone, as when the rename that would have carried it was dropped, is not helped by a try
 * every few minutes, and the folder's own create or the next open puts it there.
 */
internal fun SafSyncEngine.holdUnlessFolderIsGone(file: File, treeUri: Uri, folder: String) {
    if (providerHoldsImpl(treeUri, folder) != false) deferWriteBack(file, null, treeUri)
    else if (!leaveToComparison(writeBackSession.get(), file)) announceLost(file)
}

/**
 * Leaves [file], and what each job after this one is of, to the comparison to come ([compareUnsettled]): it sends what is
 * due from what the device has by then. False once that has begun, unless something heard since opens another: the job
 * does what it can.
 */
internal fun SafSyncEngine.leaveToComparison(session: WatchSession?, file: File): Boolean {
    if (session?.root == null || !session.compares) return false
    // Not on the thread that handles what is heard, which would wait for itself.
    if (session.compared && writeBackSession.get() === session) awaitHandled(session)
    return session.defer(file.absolutePath, monotonicClock())
}

/** Whether something stands at [file] and the device holds a document of its kind at [relativePath]. */
internal fun SafSyncEngine.holdsWhatStands(tree: Uri, relativePath: String, file: File, access: OutboundAccess? = null): Boolean =
    !nothingAt(file) && !isLink(file) &&
        resolveDocumentUriImpl(tree, relativePath, access)?.let(::documentIsDirectory) == file.isDirectory


/**
 * Replays queued writes without repeating a file whose upload already completed. A file no longer
 * there has moved on with a later rename of the directory, and is noted for that rename's job. One in a
 * folder that a rename queued since puts under this one goes with that rename's job ([notVouchedUnder]).
 */
internal fun SafSyncEngine.replayRenamedWrites(
    session: WatchSession, job: SyncJob, directory: File, paths: List<String>, mutation: ProviderMutation,
) {
    val treeUri = job.safTreeUri ?: return
    val root = job.mirrorRoot ?: return
    val delivered = mutableSetOf<String>()
    val listings = ChildListings()
    val movedHere = queuedRenames(session)
    val folders = if (paths.isEmpty()) emptyMap() else recordedFolders(root).orEmpty()
    for (path in paths.distinct().sortedBy { it.count { character -> character == '/' } }) {
        val suffix = path.removePrefix(job.relativePath + "/")
        val file = File(directory, suffix)
        if (file.absolutePath in delivered) continue
        if (movedHere.any { file.path == it || file.path.startsWith(it + File.separator) }) continue
        if (isLink(file)) continue
        if (!file.exists()) {
            rememberDroppedSave(session, file.absolutePath)
            continue
        }
        // One that the device has at another name, or has another at the name of, is the comparison's to send.
        if (file.isDirectory && isAtOdds(session, root, file, folders) && leaveToComparison(session, file)) continue
        val parentPath = file.parentFile.relativeTo(root).path
        val parentUri = resolveDocumentUriImpl(treeUri, parentPath)
        if (parentUri == null) {
            holdUnlessFolderIsGone(file, treeUri, parentPath)
            continue
        }
        val created = createOneInSaf(file, parentUri, treeUri, root, mutation = mutation, listings = listings)
        if (created == null) announceLost(file)
        else if (created.localFile.isDirectory && !created.forOneThatLeft) {
            createChildrenInSaf(
                created.localFile, created.uri, treeUri, root, delivered = delivered, mutation = mutation,
                movedHere = movedHere,
            )
        }
    }
}


/**
 * Creates [localFile] in its folder on the device for a job whose event could not
 * name that folder.
 *
 * The event resolved the folder when it arrived, and the job that makes or renames
 * that folder was still ahead of it in the queue, so a folder the device holds by
 * now was not there yet. Dropped on that, a save inside a folder renamed a moment
 * earlier never reached it, and nothing said so.
 *
 * Asking again is not enough on its own, because dropping was also what kept a burst
 * of files in a new folder (a clone, an install) from being sent twice: the folder's
 * own create uploads whatever the mirror holds when it runs and remembers each
 * document it makes, so a path already remembered was carried and has nothing left
 * to do. A renamed folder's children are not remembered, [forgetCachedSubtree]
 * dropped them and the rename does not refill them, so they go through. A folder
 * that is still not on the device leaves the file in the mirror only, and the user
 * is told, while the cache still speaks for the job's tree: a drain can outlive its
 * folder, and then the file may well have been carried by its folder's create, so no
 * notice is given for it. A link is never uploaded, so one queued here has nothing
 * to report. For [alone], see [createInSafImpl].
 */
internal fun SafSyncEngine.createInQueuedParent(
    job: SyncJob, localFile: File, access: OutboundAccess?, mirrorRoot: File?, alone: Boolean = false,
): Boolean {
    val treeUri = job.safTreeUri ?: return false
    if (mirrorRoot == null) {
        announceLost(localFile)
        return false
    }
    var parentUri = job.safParentUri
    if (parentUri == null) {
        // Built by something other than [handleMirrorEvent]: nothing to ask about.
        if (job.relativePath.isEmpty()) return false
        if (treeUri != cacheTree) return false
        if (cachedDocId(treeUri, job.relativePath) != null) return false
        if (isLink(localFile)) return false
        parentUri = resolveDocumentUriImpl(treeUri, File(job.relativePath).parent ?: "", access)
        if (parentUri == null) {
            // Held as well as said, for the reason [replayRenamedWrites] gives.
            holdUnlessFolderIsGone(localFile, treeUri, File(job.relativePath).parent ?: "")
            return false
        }
    }
    return createInSafImpl(
        localFile, parentUri, treeUri, mirrorRoot, access, alone = alone, insteadOf = job.previousPath, ofFile = !job.isDirectory,
    )
}


/** Where the renames queued in [session] put a folder the device already holds; see [createChildrenInSaf]. */
internal fun SafSyncEngine.queuedRenames(session: WatchSession): List<String> =
    session.pending().filter { it.type == SyncType.RENAME }.map { it.localPath }

// -- Changes during an open --
