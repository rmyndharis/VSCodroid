package com.vscodroid.storage

import android.net.Uri
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.channels.Channels
import java.nio.channels.SeekableByteChannel
import java.nio.file.LinkOption
import java.nio.file.OpenOption
import java.nio.file.Path
import java.nio.file.SecureDirectoryStream
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributeView
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.util.Collections
import java.util.SortedMap
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.ConcurrentSkipListMap
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.LockSupport
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread

// -- Data Classes --

/**
 * Thrown by [SafSyncEngine.initialSync] when the mirror is taken: another sync of it, or a
 * save, delete or rename still being sent to the provider.
 *
 * Its own type because of when it is raised: before anything of the mirror was touched. A
 * caller can therefore put the folder's watcher back even when the folder that was
 * refused is the one being watched, which a sync that failed part-way through writing
 * must never allow.
 */
class FolderBusyException : IOException("The folder is still syncing; try opening it again")

/**
 * Thrown by [SafSyncEngine.initialSync] when removals still to be sent cannot be saved, those a process left behind
 * or those of a folder the device had renamed: the open stops before it copies anything, which would bring the removed
 * files back.
 *
 * Its own type so that the notice is a translated sentence; this message is English and is for the log.
 */
class PendingRemovalsUnsavedException : IOException("Pending removals could not be saved")

internal data class DocumentInfo(
    val uri: Uri,
    val docId: String,
    val relativePath: String,
    val isDirectory: Boolean,
    val size: Long,
    /** Provider's last-modified time, or 0 when it does not report one. */
    val lastModified: Long = 0
)

/**
 * What a walk of the device folder could not bring in, for the notice an open ends with
 * ([SafSyncEngine.onOpenLeftOut]).
 *
 * [unreadFolders] holds the folders whose OWN listing could not be completed, by relative path (`""` is the folder
 * itself): not their ancestors, which the walk also records as unread for the delete guard, and not the
 * directories it skips on purpose ([SafSyncEngine.SKIP_DIRECTORIES]). [unusableNames] counts the documents it left
 * out because their names cannot stand as one path segment or are listed twice in one folder. [waitedMs] is the
 * time already paused for listings the provider said were still loading, against one budget for the whole walk
 * ([SafSyncEngine.listingRetryBudgetMs]). [skippedFolders] holds the directories it skips on purpose, by relative path.
 */
internal class ListingGaps {
    val unreadFolders = LinkedHashSet<String>()
    val skippedFolders = ArrayList<String>()
    val unsafeNameFolders = LinkedHashSet<String>()
    var unusableNames = 0
    var waitedMs = 0L
}

internal data class SyncJob(
    val type: SyncType,
    val localPath: String,
    val safDocUri: Uri?,
    val safParentUri: Uri?,
    val safTreeUri: Uri?,
    val timestamp: Long,
    /**
     * For a RENAME, the parent the document sits under *now*, which is what
     * `moveDocument` needs alongside the destination and is not recoverable from
     * the other fields: [safDocUri] names the document and [safParentUri] names
     * where it is going. Null on every other job type, and on a rename that
     * stays inside one directory.
     */
    val safSourceParentUri: Uri? = null,
    /**
     * For a RENAME, the name the document currently carries on the device, so
     * the write-back can tell a move that keeps its name from one that does not
     * without reading a name out of a document ID. Null on every other type.
     */
    val previousName: String? = null,
    /**
     * The path of [localPath] relative to the mirror's root, which the write-back
     * thread has no other way to recover: it knows absolute paths and document
     * URIs, and neither names the cache entries or the destination parent a
     * rename needs. Empty only where a job was built by something other than
     * [SafSyncEngine.handleMirrorEvent], which fills it.
     */
    val relativePath: String = "",
    /**
     * Whether [localPath] was a directory, as its event said, which a DELETE has no other
     * way to know by the time it runs: the entry is already gone. Filled by
     * [SafSyncEngine.handleMirrorEvent].
     */
    val isDirectory: Boolean = false,
    /** The mirror and generation observed before resolving this event's provider IDs. */
    val mirrorRoot: File? = null,
    val generation: Any? = null,
    /** Writes and creates queued under the old directory name before this rename claimed it. */
    val renamedSaves: List<String> = emptyList(),
    /** The full previous mirror path whose provider state moves only after relocation. */
    val previousPath: String? = null,
    /** For a RENAME, the tag of the folder where it arrived, by which the record tells where the device has it; else empty. */
    val folderTag: String = "",
    /** For a RENAME, whether the folder that came is taken for the one that left by their times alone ([ClaimedDeparture]). */
    val guessed: Boolean = false,
    /** For a folder heard made or moved, the identity of the folder it came into, as the watch of that one told; else null. */
    val heardIn: String? = null,
    /**
     * For a RENAME, the number of the departure from [previousPath] it carries ([SafSyncEngine.leftPath]): once it
     * lands, the old name is done with only if nothing left it since.
     */
    val departure: Long = Long.MAX_VALUE,
    /**
     * For a directory's DELETE or RENAME, the identity the line of its departure carries ([PendingDelete.key]), by
     * which the job retires that line once it lands, or a DELETE once it gives way.
     */
    val lineKey: String? = null,
    /** For a folder heard made, which one it was: another can stand at the name by the time the device has made it. */
    val madeKey: String? = null,
    /**
     * For a directory's DELETE, whether it was removed outright, as a watch told, and not moved out, from where it can
     * come back: what stands at its name after that is another folder.
     */
    val outright: Boolean = false,
    /** For a RENAME, the paths the document cache held below the old name when its event came, relative to it. */
    val knownBelow: List<String> = emptyList(),
    /**
     * Whether the device documents this job names are looked up when it runs rather than when its event arrived: the
     * event came while a rename of its path, or of a folder above it, was still queued, so the device held them, if at
     * all, under another name, or while it did not hold a RENAME's source or what a DELETE names, which a job being sent
     * can be putting there. See [SafSyncEngine.resolvedAtRun].
     */
    val resolveAtRun: Boolean = false,
    /**
     * For a RENAME, that the device held something at the new name when it was claimed, or may by the time it runs, which
     * the folder takes the place of: what is under that name is looked up when it runs too.
     */
    val overHeld: Boolean = false,
    /** For a RENAME looked up when it runs, the folder the device holds at the new name, which gives way before it. */
    val replaces: Uri? = null,
    /**
     * Strictly increasing enqueue order within a [WatchSession], assigned when the job enters
     * [WatchSession.queue]. Used when checking whether a later job supersedes an earlier one,
     * avoiding same-millisecond timestamp ties.
     */
    val seq: Long = 0L,
)

/**
 * A folder the device holds at a name it left in the mirror ([WatchSession.leftStanding]): [key] is its identity as
 * text, empty where it cannot come back, and [renamePending] says the rename that takes it away is still to be sent,
 * at the next open, so that nothing else of the name is sent meanwhile: it would go into that folder and move with it.
 */
internal class LeftStanding(val key: String, val renamePending: Boolean)

internal enum class SyncType {
    MODIFY, CREATE, DELETE, RENAME
}

/**
 * What became of a device document that a newer mirror copy is about to replace.
 *
 * See [SafSyncEngine.setAsideDeviceCopy] for why the callers need four answers
 * rather than a Boolean.
 */
internal enum class DeviceCopyOutcome {
    /**
     * A `.device-<time>` file is beside the mirror copy, and phase 2b or the live watcher
     * may put it across.
     */
    PRESERVED,

    /**
     * Both sides held the same bytes, or the document held none, so the fetched copy was deleted again.
     *
     * The ordinary end of a delivered write-back rather than an exotic case: the record
     * never learns the time that write left on the device, and a provider with coarse
     * stamps reports one below the mirror's, so every reopen after a save arrives here.
     */
    IDENTICAL,

    /**
     * A writer is streaming into this device document, or began writing during
     * the read, so the copy cannot establish stable bytes. Callers defer the write
     * without marking the document unread, even if the other writer has finished.
     */
    IN_FLIGHT,

    /**
     * The device copy could not be brought over, so writing over it would lose it: the
     * document would not open, the copy failed, another sync is already fetching it, or
     * it is reported larger than [SafSyncEngine.MAX_FILE_SIZE], or holds more than that
     * where the provider did not answer for its size.
     */
    UNAVAILABLE,
}

/** One directory's watch while an open fills the mirror; see [SafSyncEngine.ChangesDuringOpen]. */
internal interface OpenWatch {
    fun start()
    fun stop()
}

/**
 * What [SafSyncEngine] last knew of one device document: the (COLUMN_LAST_MODIFIED,
 * COLUMN_SIZE) its provider reported, or a placeholder no report equals where a read matched
 * the bytes at a stamp query the provider did not answer, and the SHA-256 of what the open
 * fetched from it or this app's last write streamed into it, or of the mirror copy the open
 * kept, with the length of those bytes. That digest is null for a kept copy that no open has
 * digested yet and this open's budget, [SafSyncEngine.KEPT_COPY_DIGEST_BYTES], did not
 * reach, until a write of this app lands there, and after a write that does not land.
 */
internal class DeviceState(
    /**
     * Null where an open found the device holding bytes it could not place, or where a stamp
     * moved past the bytes this engine read and a read could not show them unchanged, so
     * that no stamp the provider reports, or fails to report, lets a save or a delete through
     * without the bytes being read. The digest is then the previous record's for the path,
     * or the one the entry carried when the stamp moved, or null where there is none.
     */
    val stamp: Pair<Long, Long>?,
    val sha256: ByteArray? = null,
    val length: Long = 0,
    /**
     * What the document held before the write that left this entry, which it may hold still: the write was cut short,
     * or the provider took it without saying that it is stored ([SafSyncEngine.syncDocument]). Null once the document
     * is known to hold the bytes of [sha256].
     */
    val before: DeviceState? = null,
)

/**
 * A save [SafSyncEngine] held back: the document it was going to, when it is next tried,
 * and how long it waited for that try.
 *
 * [docUri] is null for a file the device was never given a document for, a create the provider
 * refused or could not be asked about: [tree] then names where the retry makes it.
 *
 * [sent] marks a save the provider did take, without saying that it is stored: what falls due then is not the save but
 * the question whether the document holds it ([settleSent]).
 */
internal class HeldBackSave(
    val docUri: Uri?, val dueAt: Long, val wait: Long, val tree: Uri? = null, val sent: Boolean = false,
)

internal sealed interface DocumentCopyResult

/** The installed copy's filesystem time, and the number and SHA-256 of the bytes fetched. */
internal class LandedCopy(val lastModified: Long, val length: Long, val sha256: ByteArray) : DocumentCopyResult

internal enum class FailedCopy : DocumentCopyResult { IN_FLIGHT, UNAVAILABLE }

internal class DocumentAccess {
    var writer: String? = null
    var generation = 0L
    var readers = 0
}

internal class ProviderMutation(val key: String?) {
    /** A waiter has already given up on this holder, so the next one need not wait for it. */
    @Volatile var waitedOut = false
}

internal class DocumentWriteDuringReadException : IOException()

/**
 * What [SafSyncEngine.uploadPlan] found under a directory, and whether the cap stopped
 * the walk short of the tree.
 *
 * The flag is carried rather than derived because the two part company at exactly the
 * cap: [entries] is capped at the limit, so its size reads as "there was more" for a
 * directory that ends there naturally as readily as for one with a thousand more files
 * below.
 */
internal data class UploadPlan(val entries: List<File>, val truncated: Boolean)

/**
 * A directory that left the mirror and has not been accounted for yet.
 *
 * [relativePath] is where it was, which is all a later MOVED_TO needs to find the
 * document still standing under that name on the device.
 */
internal data class VanishedDirectory(
    val relativePath: String,
    val atMillis: Long,
    /**
     * Where it was in the mirror, absolutely, which is the only spelling the upload
     * journal answers to: its lines are absolute paths because one engine serves every
     * folder in turn, while [relativePath] is what the device side needs. Carried on the
     * record rather than rebuilt from a mirror root, because the readers that retire
     * those lines ([SafSyncEngine.dropVanished]'s callers) run where no root is in hand.
     */
    val localPath: String,
    /**
     * Its identity ([java.nio.file.attribute.BasicFileAttributes.fileKey]), as recorded when its
     * watch was placed ([SafSyncEngine.watchedDirectoryKeys]); null for one that had no watch.
     * What [SafSyncEngine.renameSourceFor] compares with the arriving directory's.
     */
    val directoryKey: Any? = null,
    /**
     * When the open's watch saw it leave, for a departure the watcher replays from what an open recorded
     * ([SafSyncEngine.ChangesDuringOpen.Recorded.at]); null for one the watcher saw itself.
     */
    val recordedAt: Long? = null,
    /**
     * Where it was in the tree and which watch session saw it leave, for the delete a departure no rename claims
     * becomes ([SafSyncEngine.expireVanished]); null for one a test makes, which is then only dropped.
     */
    val treeUri: Uri? = null,
    val owner: WatchSession? = null,
    /** The number of this departure ([SafSyncEngine.leftPath]); 0 for one a test makes. */
    val departure: Long = 0L,
    /** The identity its journal line carries ([PendingDelete.key]); null where that is not told. */
    val lineKey: String? = null,
    /**
     * The tag of one the device holds at a free name it never had in the mirror ([SafSyncEngine.goAside]), empty where
     * the filesystem holds none; null for any other.
     */
    val aside: String? = null,
    /** Whether its rename is being sent ([SafSyncEngine.sendMoved]), which what is at the new name may have to wait for. */
    val sending: Boolean = false,
)

/**
 * The [folders] the watcher took to be in one as it left, by path under it and identity, each path behind those above
 * it, and the number of the last departure it had [handled] by then ([WatchSession.handledLeft]).
 */
internal class HeldLeaving(val folders: SortedMap<String, Any>, val handled: Long)

/**
 * The departure an arrival claimed ([SafSyncEngine.claimVanishedDirectory]): where it was, whether the arrival has its
 * identity, the number of the latest departure claimed with it ([SafSyncEngine.leftPath]), the identity the journal
 * line of what is claimed carries, and that of the folder.
 */
internal data class ClaimedDeparture(
    val relativePath: String, val sameIdentity: Boolean, val departure: Long, val lineKey: String?, val key: Any?,
)

/**
 * One write-back's claim on the mirror path it is streaming into, held from the moment
 * its journal line is written until that write ends.
 *
 * [path] is a var because the directory above it can be renamed in the editor while the
 * stream runs, and the claim and the line are two records of one write:
 * [SafSyncEngine.renameUploadsUnder] moves both together, so the writer's release names
 * the line as it is spelled then rather than as it was spelled when the stream opened.
 * Identity is what a writer releases, so this is deliberately not a data class: two
 * writers of one path hold two claims and each must retire only its own.
 *
 * Read and written only under the journal lock, which is what makes a plain var safe here.
 *
 * [nothingSentBefore] is whether no write under the journal line had been handed a provider
 * stream before this one ([SafSyncEngine.markUnwritten]).
 */
internal class UploadClaim(
    var path: String, val nothingSentBefore: Boolean, val moves: List<HeardRename>,
    val root: File?, val parentKey: Any?,
) {
    val firstMove = moves.size
}

internal data class InboundScratchKey(val parent: Any, val name: String)

internal class OutboundPath(
    val parent: SecureDirectoryStream<Path>,
    val leaf: Path,
    val directories: List<SecureDirectoryStream<Path>>,
    val rootKey: Any,
) : Closeable {
    fun attributes(name: Path = leaf): BasicFileAttributes = parent.getFileAttributeView(
        name, BasicFileAttributeView::class.java, LinkOption.NOFOLLOW_LINKS,
    )?.readAttributes() ?: throw IOException("Source attributes are unavailable")

    fun parentKey(): Any = parent.getFileAttributeView(BasicFileAttributeView::class.java)
        ?.readAttributes()?.fileKey() ?: throw IOException("The directory has no identity")

    fun sibling(name: String): Path = leaf.fileSystem.getPath(name).also {
        if (it.isAbsolute || it.nameCount != 1 || name == "." || name == "..") {
            throw IOException("The entry name is not a path segment")
        }
    }

    fun input(name: Path = leaf): InputStream = Channels.newInputStream(parent.newByteChannel(
        name, setOf<OpenOption>(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS),
    ))

    fun modified(time: Long) {
        val view = parent.getFileAttributeView(leaf, BasicFileAttributeView::class.java, LinkOption.NOFOLLOW_LINKS)
            ?: throw IOException("The entry attributes are unavailable")
        view.setTimes(FileTime.fromMillis(time), null, null)
    }

    override fun close() = closeOutboundResources(null, directories)
}

internal class OutboundSource(
    val input: InputStream,
    val attributes: BasicFileAttributes,
    val path: OutboundPath,
    private val channel: SeekableByteChannel,
) : Closeable {
    private val initialChannelSize: Long = channel.size()

    fun channelSize(): Long = runCatching { channel.size() }.getOrDefault(initialChannelSize)

    override fun close() = closeOutboundResources(input, path.directories)
}

internal fun closeOutboundResources(input: InputStream?, directories: List<SecureDirectoryStream<Path>>) {
    var failure: Exception? = null
    val resources = listOfNotNull<Closeable>(input) + directories.asReversed()
    for (resource in resources) {
        try {
            resource.close()
        } catch (closing: Exception) {
            if (failure == null) failure = closing else failure.addSuppressed(closing)
        }
    }
    failure?.let { throw it }
}

/**
 * Reset and provider mutations share admission. A reset never waits for a provider; a write
 * waits for another write, for a bounded time, and for nothing else.
 */
internal class MirrorAccess {
    val lock = ReentrantLock()
    val stateLock = Any()
    @Volatile var syncing = false
    @Volatile var generation: Any = Any()
}

internal class OutboundAccess(
    private val mirror: MirrorAccess,
    val generation: Any,
    private val turnWaitMs: Long,
) {
    private fun current() = synchronized(mirror.stateLock) {
        !mirror.syncing && mirror.generation === generation
    }

    /**
     * Runs [action] with the mirror to itself, or answers null when it must not run.
     *
     * Null means stale, and it is said at once for a write admitted under an older
     * generation and for a mirror being reset: neither has anything left to tell the
     * device, and the generation is read before the lock so such a write never contends
     * with the current one. Another current write holding the mirror is a turn to wait
     * for, not staleness: a folder switch leaves the closing drain finishing its queue
     * while the restored watcher's drain starts, and both are entitled to write. The wait
     * is polled, so a reset that begins meanwhile ends it, and bounded by [turnWaitMs], so
     * a provider call that never returns costs the waiting save its place and a notice
     * rather than a thread for good.
     *
     * An interrupt does not cut the wait short: the job has been taken off its queue and a
     * thrown wait would lose it. It is set aside
     * for the action, which must not meet it (a stream copy fails on a thread carrying
     * one), and handed back after.
     *
     * [giveBack] runs last, with the turn still held, once [action] has run or has been refused
     * as stale. It does not run when the turn was never obtained; the caller that took what
     * [giveBack] gives back releases it anyway in that case.
     */
    fun <T> run(giveBack: (() -> Unit)? = null, action: () -> T): T? {
        if (!current()) return null
        var interrupted = false
        try {
            var held = mirror.lock.tryLock()
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(turnWaitMs)
            while (!held) {
                val left = deadline - System.nanoTime()
                if (left <= 0 || !current()) return null
                held = try {
                    mirror.lock.tryLock(minOf(left, TURN_POLL_NANOS), TimeUnit.NANOSECONDS)
                } catch (_: InterruptedException) {
                    interrupted = true
                    false
                }
            }
            try {
                if (Thread.interrupted()) interrupted = true
                return if (current()) action() else null
            } finally {
                // While the turn is still held: whoever waits for it is woken by the unlock.
                try { giveBack?.invoke() } finally { mirror.lock.unlock() }
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    fun <T> update(action: () -> T): T? = synchronized(mirror.stateLock) {
        if (!mirror.syncing && mirror.generation === generation) action() else null
    }

    private companion object {
        /** How often a waiting write looks again at whether a reset has overtaken it. */
        val TURN_POLL_NANOS = TimeUnit.MILLISECONDS.toNanos(200)
    }
}

/**
 * The folders a session's open found renamed whose renames the device does not have, which its first rescan sends
 * ([SafSyncEngine.reconcileAfterOverflow]). What the watcher hears of them until that rescan begins is left to it, as
 * it reads the mirror as it then is: sent as it came, it went ahead of the rename that carries its folder, so a file
 * deleted there was not found on the device and stayed, and a folder moved into one of them was made again from the
 * mirror, without its `.git`. Read and written on the thread the session's events are handled on.
 */
internal class OwedRenames(
    /** Where the record names each folder ([ChangesDuringOpen.openRenames]). */
    private val names: Set<String>,
    identities: Collection<Any>,
) {
    /** Their identities, those of the directories listed in them as the open began, and of what has left one since. */
    val folders = HashSet<Any>(identities)

    /** Where each directory heard leaving since the session began left from, by identity, with that departure's number. */
    val left = HashMap<Any, Pair<File, Long>>()

    /**
     * The directories heard leaving and arriving, one of these renames or inside one: the rescan sends them as renamed.
     * Each with where it was first heard to leave from.
     */
    val heard = HashMap<Any, File>()

    /** Whether [file], under [root] and a directory of [identity] where it is one, is one of these or inside one. */
    fun covers(file: File, root: File, identity: Any?, keyOf: (File) -> Any?): Boolean {
        if (identity != null && identity in folders) return true
        var entry: File? = file
        while (entry != null && entry != root) {
            if (entry.absolutePath in names || entry != file && keyOf(entry)?.let { it in folders } == true) return true
            entry = entry.parentFile
        }
        return false
    }
}

/**
 * One folder's write-back: the jobs its observers produced, and the thread sending them.
 *
 * Per folder rather than per engine, and that is what keeps two writers off one
 * document. [SafSyncEngine.stopWatching] leaves a drain that outran its grace period
 * holding this object and installs a fresh one, so the jobs of the folder opened next go
 * somewhere the departing thread cannot reach, and the thread started for that folder
 * polls a queue nothing else polls.
 */
internal class WatchSession(
    /**
     * The mirror this session's observers watch, whose held-back saves its loop tries
     * again; null for a session no watcher serves.
     */
    val root: File? = null,
    val generation: Any? = null,
    /** The device folder [root] mirrors, which a rescan after lost events asks ([SafSyncEngine.onEventsLost]). */
    val tree: Uri? = null,
) {
    /** When the record was last written before anything this session sends happened ([SafSyncEngine.isAnotherThanRecorded]). */
    @Volatile var since = root?.let(::recordTime) ?: 0L

    /** The watched directories' identities by path when the watcher stopped, for the events still on their way. */
    @Volatile var keysAtStop: Map<String, Any> = emptyMap()

    /**
     * The last departure an arrival can still complete. The watch writes it and the closing drain checks
     * it before sending a delete that could retire the pending rename.
     */
    @Volatile var heardLeaving: HeardLeaving? = null

    /** What the watch heard arrive at each path before the dispatcher caught up. Written on the watch's thread only. */
    val heardArrivals = ConcurrentSkipListMap<String, HeardArrival>()

    /** The folders heard leaving a name and not yet where they went, by identity, with that name. The watch's thread only. */
    val heardInTransit = HashMap<Any, File>()

    /** The directory renames the watch heard, in order, which a watch placed before one still names its directory by. */
    val heardRenames: MutableList<HeardRename> = Collections.synchronizedList(ArrayList())

    /** The number of the last departure told of each folder ([SafSyncEngine.leftPath]), by identity. */
    val lastLeft = ConcurrentHashMap<Any, Long>()

    /** The number of the last departure heard of a folder from another: by the identity of that one, the name in it, and its own. */
    val leftFrom = ConcurrentHashMap<Triple<Any, String, Any>, Long>()

    /** The number of the last departure the watch heard that the watcher's thread has come to. */
    @Volatile var handledLeft = 0L

    /**
     * The turn in which an event is handled ([SafSyncEngine.inHandlingTurn]), whichever thread tells of it: the
     * watcher's and the sending one at once each took a departure for the one folder.
     */
    val handling = ReentrantLock()

    /** The tag of each folder watched, by its identity as text, and the tags of those heard removed ([holdsOneKept]). */
    val tagOf = ConcurrentHashMap<String, String>()
    val goneTags: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** The folders told to arrive at a path and gone from it before they could be watched there, by absolute path. */
    val goneBefore = ConcurrentHashMap<String, Any>()

    /** The folders told to arrive in one that had moved on by then, and not sent there, by absolute path. */
    val unsentArrivals = ConcurrentHashMap<String, Any>()

    /**
     * The names, by absolute path, that folders left by a departure in no list any more whose job is not queued yet. The
     * device is asked in between, and a rename that landed then took such a folder for one removed unheard
     * ([SafSyncEngine.sendUnheardRemovals]).
     */
    val claiming: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /**
     * The names, by absolute path, at which the mirror and the device may hold different folders by what was heard, or by
     * what a job found: looked at once nothing is on its way ([SafSyncEngine.compareUnsettled]).
     */
    val unsettled: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** The folders only the device had as the session began, by path from the mirror's root: another app put them there. */
    @Volatile var onlyOnDevice: Set<String> = emptySet()

    /** Whether a comparison has begun since the last name was left open, after which a job does what it can. */
    @Volatile var compared = false
        get() = field || !compares

    /** Whether the mirror's folders carry tags, without which there is nothing to compare by. */
    @Volatile var compares = false

    /** Whether a comparison is under way. */
    @Volatile var comparing = false

    /**
     * When a job was first left to the comparison to come, on the watcher's clock, to which each one after it that can count
     * on that one is left too; null while none is.
     */
    @Volatile var deferringSince: Long? = null

    /** What was left to a comparison that has not queued what it found, by absolute path. */
    val left: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** Leaves [name] to the comparison to come, at [now], or answers that one has begun, which asks after no more. */
    fun defer(name: String, now: Long): Boolean = synchronized(queue) {
        if (compared) return false
        if (deferringSince == null) deferringSince = now
        left += name
        unsettled += name
        true
    }

    /** The number of the last job queued, for [beginComparing]. */
    fun lastQueued(): Long = nextSeq.get()

    /**
     * Begins the comparison that jobs were left to, or answers that one was queued since [looked], or that the job in hand is
     * only just being left to it: taken for one on its way, what it renames was sent by neither.
     */
    fun beginComparing(looked: Long): Boolean = synchronized(queue) {
        if (nextSeq.get() != looked || inFlight?.let { it.localPath in left } == true) return false
        begunWith = deferringSince to unsettled.toSet()
        comparing = true
        compared = true
        deferringSince = null
        unsettled.clear()
        // Nor does a rename that gave way say anything more: what the device holds is found.
        gaveWay.clear()
        true
    }

    /** Since when jobs were left, and the names left open, as the comparison under way began. */
    private var begunWith: Pair<Long?, Set<String>> = null to emptySet()

    /**
     * Ends the comparison under way. One [cut] short, by the folder's closing, has not begun: what was left to it still is,
     * and so is what comes after that, and the next open sends it.
     */
    fun endComparing(cut: Boolean) = synchronized(queue) {
        comparing = false
        if (cut) {
            compared = false
            deferringSince = begunWith.first
            unsettled += begunWith.second
        }
    }

    /** Leaves [name] open by what was heard of it. */
    fun leaveOpen(name: String) {
        if (!compares) return
        compared = false
        unsettled += name
    }

    /** Leaves [name] open by what a scan found. One made for a comparison does not begin another: it would find the same. */
    fun foundOpen(name: String) {
        if (comparing) unsettled += name else leaveOpen(name)
    }

    /** The folders each one that left held, by its identity ([SafSyncEngine.tellUnheard]). */
    val heldLeaving = ConcurrentHashMap<Any, HeldLeaving>()

    fun leaves(key: Any, folders: SortedMap<String, Any>, handled: Long) {
        if (folders.isEmpty()) heldLeaving.remove(key) else heldLeaving[key] = HeldLeaving(folders, handled)
    }

    /**
     * The identities of the directories this session's open watched, by where each was as the open began, which is
     * where the record names what each holds, for the first rescan ([SafSyncEngine.reconcileAfterOverflow]): the
     * watcher starts on the folders where they are once the open is done, so one renamed while it ran, whose events the
     * kernel dropped, is found by these alone. Set once what the open recorded has been sent.
     */
    @Volatile var keysAtOpen: Map<String, Any>? = null

    /**
     * The folders this session's open found renamed, before it or unheard while it ran, whose renames the device does not
     * have, by where the record names each, with its identity, for the first rescan, which sends them. Set with
     * [keysAtOpen], and not where events of the open were lost, which can hide a folder deleted since.
     */
    @Volatile var renamesAtOpen: Map<String, Any> = emptyMap()

    /**
     * The removals pending from before this session's open of folders that hold a folder its first rescan renames, which
     * that rescan sends behind those renames ([ChangesDuringOpen.removedBehindRenames]). Taken by the rescan.
     */
    @Volatile var removalsBehindRenames: List<PendingDelete> = emptyList()

    /** What the watcher leaves to the first rescan. The writer waits for it to finish before expiring departures. */
    @Volatile var owed: OwedRenames? = null

    /**
     * True from the start of a session with what its open recorded until that has been sent: a rescan waits, and the
     * write-back thread starts it then. Run before, it found the open's folder renames neither queued nor in the
     * record, and sent a folder renamed while the open ran as one deleted and one made.
     */
    @Volatile var rescanWaitsForReplay = false

    /**
     * The folder's mark that it is watched ([markWatch]), which the watches it adds and the removals it sends are written
     * into, and which its end hands on or takes away.
     */
    @Volatile var mark: File? = null

    /** What [mark] said as the session stopped, for the drain after that, by when it can be gone. */
    @Volatile var markAtStop: WatchMark? = null

    /** The folder the device has at each name, by identity as text, as [mark] tells. */
    fun markedFolders(): Map<String, String> = (markAtStop ?: mark?.let(::readMark))?.folders.orEmpty()

    val queue = ConcurrentLinkedQueue<SyncJob>()

    private val nextSeq = AtomicLong(0L)

    /**
     * The live watcher's jobs while what the open recorded is being replayed, which then go into [queue] behind the
     * replay's own; null while none is ([SafSyncEngine.replayChangesDuringOpen]). The watcher starts before the replay
     * has queued anything, and a save in a folder the replay makes or renames, queued ahead of that folder's job, found
     * no folder on the device: it was announced as kept in the app, and a rename did not carry it. Guarded by [queue].
     */
    private var heldForReplay: MutableList<SyncJob>? = null

    fun holdLiveJobs() = synchronized(queue) { if (heldForReplay == null) heldForReplay = ArrayList() }

    fun releaseLiveJobs() = synchronized(queue) {
        heldForReplay?.forEach { queue.offer(it.copy(seq = nextSeq.incrementAndGet())) }
        heldForReplay = null
    }

    /** Queues [job], or holds it while a replay runs when it is the [live] watcher's. */
    fun offer(job: SyncJob, live: Boolean) {
        synchronized(queue) {
            val held = heldForReplay
            if (live && held != null) held += job else queue.offer(job.copy(seq = nextSeq.incrementAndGet()))
        }
    }

    /** What is queued and what is held, in the order it will be sent. */
    fun pending(): List<SyncJob> = synchronized(queue) { queue.toList() + heldForReplay.orEmpty() }

    /** What is queued. */
    fun queued(): List<SyncJob> = synchronized(queue) { queue.toList() }

    /**
     * The job the write-back thread has taken off [queue] and not finished, set under the same lock as the poll, so a
     * job not yet finished is always in one of the two. Guarded by [queue].
     */
    private var inFlight: SyncJob? = null

    /**
     * While true the write-back thread takes nothing from [queue]: a rescan sets it while it queues the renames it
     * found, each of which can need the one before it to have run, or a later one to be queued, when it runs
     * ([SafSyncEngine.reconcileAfterOverflow]). The drain of a stopped session takes what is queued all the same.
     * Guarded by [queue].
     */
    private var takingHeld = false

    fun holdTaking() = synchronized(queue) { takingHeld = true }

    fun releaseTaking() {
        synchronized(queue) { takingHeld = false }
        LockSupport.unpark(worker)
    }

    fun take(draining: Boolean = false): SyncJob? = synchronized(queue) {
        if (takingHeld && !draining) null else queue.poll().also { inFlight = it }
    }

    fun finished() = synchronized(queue) { inFlight = null }

    /** [pending] and the job being sent, first; see [SafSyncEngine.renameQueuedOver]. */
    fun underway(): List<SyncJob> = synchronized(queue) { listOfNotNull(inFlight) + queue.toList() + heldForReplay.orEmpty() }

    /** The job being sent, if one is, and [pending], read together. */
    fun beingSentAndPending(): Pair<SyncJob?, List<SyncJob>> = synchronized(queue) { inFlight to pending() }

    /** One-shot inode checks for directory names already followed after provider creation or rename. */
    val normalizedDirectories = ConcurrentHashMap<String, Pair<String, Any>>()

    /**
     * Each rename that gave way to a later rename onto its new name, by that name's absolute path:
     * what a delete looked up when it runs finds at the new name is still at the old one on the device
     * ([SafSyncEngine.resolvedAtRun]). Only while a rename onto the name is still queued and nothing has been made
     * again there: a folder moved out of the mirror queues nothing, and a delete of what was made at its name since
     * is not one of the folder the rename left. Read and written by the write-back thread, and emptied as a comparison begins.
     */
    val gaveWay = ConcurrentHashMap<String, SyncJob>()

    /**
     * The documents the cache knew below a folder whose rename was claimed, by path under its old name with the id each
     * had then, until that rename has run: the claim drops them from the cache ([SafSyncEngine.forgetCachedSubtree])
     * while the device holds them under the old name, and a delete of a folder below, queued before the claim, is checked
     * against them ([SafSyncEngine.directoryDeleteIsSafe]). Left out, that delete was refused as one of documents the
     * engine never read, and the device kept the folder inside the one renamed. A rename of such a folder queued before
     * the claim files its documents by them ([SafSyncEngine.resolvedAtRun]).
     */
    val forgottenDocIds = ConcurrentHashMap<String, String>()

    /**
     * The folders made on the device as copies of one it has under another name, by absolute path with that folder's
     * tag and identity: the mirror showed it at the name as the name was made there, ahead of its own rename. A rename
     * away from such a name, of any other folder, is made from the mirror ([SafSyncEngine.resolvedAtRun]). Told as the
     * folder is made, where it is known which one stood there, and not from the record and the mirror afterwards: both
     * folders can have gone on by then.
     */
    val aheadCopies = ConcurrentHashMap<String, Pair<String, String>>()

    /**
     * The folders still on the device at a name they have left in the mirror, by absolute path: a removal the device
     * kept the folder at, or a rename that did not reach it. What stands at such a name in the mirror since is another
     * folder, unless the departed one is back, so a rename away from the name is made from the mirror
     * ([SafSyncEngine.standingAt]). Written by the write-back thread, and for a removal declined as it is heard by the
     * watcher's. One session's replaces another's of the same folder ([SafSyncEngine.ChangesDuringOpen.standing]).
     */
    var leftStanding = ConcurrentHashMap<String, LeftStanding>()

    /**
     * The saves and creates the write-back thread dropped for a file under a directory that a rename
     * has claimed, by the directory's old absolute path, until the rename's job takes them, which it
     * does first, whether it then runs or gives way to a later rename. Guarded by the engine's vanished
     * lock. Per session because the job that takes them runs on this session's thread, and what no job
     * takes goes with the session.
     */
    val claimedDrops = HashMap<String, MutableList<String>>()

    /**
     * Saves and creates the write-back thread dropped for a file that was not at its path while no
     * departed or claimed directory held it, each with when, by absolute path. Guarded by the engine's
     * vanished lock. A directory's move lands on disk before its MOVED_FROM is reported, so a save of
     * a file in it can be taken in between with nothing to be noted with yet: the MOVED_FROM takes the
     * ones under it ([SafSyncEngine.handleMirrorEvent]), and the rest expire after
     * [SafSyncEngine.RENAME_PAIR_WINDOW_MS], as a departure no rename claims does, so the save of a file
     * that was simply deleted is not sent with a move that comes later.
     */
    val recentDrops = ArrayList<Pair<String, Long>>()

    /** Cleared by [SafSyncEngine.stopWatching]; the loop's own termination condition. */
    @Volatile var running = true

    /**
     * Whether [queue] has stopped being polled, which no session ever comes back from:
     * a worker is started once, by the [SafSyncEngine.startWatching] that installed the
     * session, and never again.
     *
     * What it buys is a notice to the user and a sentence in a bug report. An event
     * observed while the folder was open can finish its provider round trips after the
     * drain has taken its last look, and the save it carries then reaches no device and
     * nothing retries it. The stop's own count cannot see that one: on an ordinary folder
     * switch the idle drain exits in microseconds, so the queue is counted and cleared
     * while the event is still inside the provider, and the offer that follows is what has
     * to say so.
     *
     * True from birth for the session [SafSyncEngine.stopWatching] installs, which is the
     * one no worker is ever started for. An event that read [SafSyncEngine.isWatching]
     * before that stop and the session after it is handed exactly that object, and its
     * save is as undelivered as the one above.
     */
    @Volatile var abandoned = false

    /** The thread draining [queue], or null before one is started and once it is joined. */
    @Volatile var worker: Thread? = null

    /** Whether an inotify queue overflow occurred during this watch session. */
    @Volatile var overflowed = false

    /** Whether events were lost that no rescan has begun to make up for yet. */
    @Volatile var rescanDue = false

    /** Whether a rescan or a comparison is reading the mirror. */
    @Volatile var scanning = false

    /**
     * Whether the person has been told this session that directories below the watch cap are unwatched, and
     * that a rescan after lost events could not be completed: once each, however often the cap is met or
     * the rescan runs.
     */
    val watchLimitAnnounced = AtomicBoolean(false)
    val rescanIncompleteAnnounced = AtomicBoolean(false)

    /** Ensures at most one asynchronous overflow reconciliation is queued or running per burst. */
    val overflowPending = AtomicBoolean(false)

    private val observerDispatchLock = Any()
    private var observerDispatcher: ThreadPoolExecutor? = null
    private var observerDispatchClosed = false
    private var queuedRescan: Runnable? = null

    private fun newObserverDispatcher(capacity: Int) = ThreadPoolExecutor(
        1,
        1,
        0L,
        TimeUnit.MILLISECONDS,
        // A full live queue must still accept one rescan and the closing callback.
        ArrayBlockingQueue(capacity.coerceIn(1, Int.MAX_VALUE - 2) + 2),
    ) { runnable ->
        Thread(runnable, "saf-observer-dispatch").apply { isDaemon = true }
    }

    // Called under observerDispatchLock so checking the spare slots and submitting are one operation.
    private fun observerExecutor(capacity: Int): ThreadPoolExecutor =
        observerDispatcher ?: newObserverDispatcher(capacity).also { observerDispatcher = it }

    /**
     * Submits a live observer callback onto this session's bounded single-thread executor.
     *
     * Returns true when accepted or when this session is already closing, and false only when
     * the bounded queue is full so the caller can trigger overflow reconciliation.
     */
    fun dispatchObserverEvent(capacity: Int, task: () -> Unit): Boolean =
        synchronized(observerDispatchLock) {
            if (observerDispatchClosed) return true
            val executor = observerExecutor(capacity)
            if (executor.queue.remainingCapacity() <= 2) return false
            executor.execute(task)
            true
        }

    /**
     * Put the rescan behind every callback accepted before this request. A departure that saw an
     * empty queue must not run a later rescan ahead of its arrival and split the rename in two.
     */
    fun scheduleObserverOverflow(capacity: Int, action: () -> Unit) {
        synchronized(observerDispatchLock) {
            if (observerDispatchClosed) return
            val executor = observerExecutor(capacity)
            queuedRescan?.let { executor.remove(it) }
            val rescan = object : Runnable {
                override fun run() {
                    synchronized(observerDispatchLock) {
                        // The worker may have taken this task just before a newer request or a stop.
                        if (queuedRescan !== this) return
                        queuedRescan = null
                    }
                    scanning = true
                    try { action() } finally { scanning = false }
                }
            }
            queuedRescan = rescan
            executor.execute(rescan)
        }
    }

    /**
     * Stops accepting new observer callbacks for this session and waits up to [graceMs] for
     * already queued callbacks to finish, and then [last], which runs on the same thread after them.
     * Forces shutdown and detaches if stalled past [graceMs].
     */
    fun drainObserverDispatcher(graceMs: Long, last: (() -> Unit)? = null) {
        val executor = synchronized(observerDispatchLock) {
            if (observerDispatchClosed) return
            observerDispatchClosed = true
            queuedRescan = null
            (observerDispatcher ?: last?.let { observerExecutor(1) })?.also {
                if (last != null) it.execute(last)
                it.shutdown()
            }
        } ?: return
        val drained = try {
            executor.awaitTermination(graceMs, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!drained) {
            executor.shutdownNow()
        }
        synchronized(observerDispatchLock) {
            if (observerDispatcher === executor) observerDispatcher = null
        }
    }
}

internal class InboundStage(
    directory: File,
    val parent: SecureDirectoryStream<Path>,
    val name: Path,
    private val key: InboundScratchKey,
    val output: OutputStream,
) : Closeable {
    var moved = false

    val entry = ExclusiveMove.Entry(directory, key.parent, name.toString())

    fun attributes(): BasicFileAttributes = parent.getFileAttributeView(
        name, BasicFileAttributeView::class.java, LinkOption.NOFOLLOW_LINKS,
    )?.readAttributes() ?: throw IOException("Staging attributes are unavailable")

    fun input(): InputStream = Channels.newInputStream(parent.newByteChannel(
        name, setOf<OpenOption>(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS),
    ))

    fun modified(time: Long) {
        parent.getFileAttributeView(name, BasicFileAttributeView::class.java, LinkOption.NOFOLLOW_LINKS)
            ?.setTimes(FileTime.fromMillis(time), null, null)
    }

    override fun close() {
        runCatching { output.close() }
        synchronized(SafSyncEngine.inboundScratchPaths) {
            try {
                if (!moved) runCatching { parent.deleteFile(name) }
            } finally {
                SafSyncEngine.inboundScratchPaths.remove(key)
                runCatching { parent.close() }
            }
        }
    }
}

internal data class InboundParent(val fileKey: Any)

internal class InboundEntry(val attributes: BasicFileAttributes, val digest: ByteArray?) {
    /** Whether this is a file of [length] bytes that hash to [sha256]. */
    fun holds(sha256: ByteArray, length: Long): Boolean =
        attributes.isRegularFile && attributes.size() == length && digest?.contentEquals(sha256) == true

    fun matches(other: InboundEntry): Boolean =
        sameInboundAttributes(attributes, other.attributes) &&
            if (digest == null) other.digest == null else
                other.digest != null && digest.contentEquals(other.digest)
}

/**
 * [forOneThatLeft] says that the folder at the name is not what the document was made for: another folder
 * ([madeForOneThatLeft]), or one that took the name of a file.
 */
internal class CreatedDocument(
    val uri: Uri, val localFile: File, val delivered: Boolean, val forOneThatLeft: Boolean = false,
)

/** A direct child of a device directory: its id, and whether it is a directory when known. */
internal class ChildDocument(val docId: String, val isDirectory: Boolean?)

/**
 * What one pass learned of the device's directories, so that making many entries in one folder lists that folder
 * once and not once per entry.
 *
 * [SafSyncEngine.createOneInSaf] asks the provider for the parent's children before it makes anything, to write into
 * a document that already carries the name and never fork it. A folder copied out with N files asked N times, each
 * answer a scan of a folder that had grown by one, and the whole of it ran behind a dialog nobody can cancel. A pass
 * holds one of these: the first ask for a folder reads it, the entries the pass makes there are added as it makes
 * them, and a later ask for the same folder is answered from that. What it cannot see is another app making the
 * same name inside the pass, which the provider then answers by storing the pass's file under another name.
 *
 * A listing that failed or was incomplete is not kept, so the next ask reads it again. A name the provider lists
 * twice is as ambiguous as it was.
 */
internal class ChildListings {
    private val byParent = HashMap<String, MutableMap<String, MutableList<ChildDocument?>>>()

    /** The child [name] of [parentDocId], from [list] the first time that folder is asked about. */
    fun find(parentDocId: String, name: String, list: () -> Map<String, List<ChildDocument?>>): ChildDocument? {
        val children = byParent[parentDocId] ?: list().mapValues { it.value.toMutableList() }.toMutableMap()
            .also { byParent[parentDocId] = it }
        val named = children[name] ?: return null
        if (named.size > 1) throw IOException("The device directory has ambiguous names")
        return named.single() ?: throw IOException("Document listing returned an empty document ID")
    }

    /** Records that the pass made [child] under [name] in a folder it has listed. */
    fun added(parentDocId: String, name: String, child: ChildDocument) {
        byParent[parentDocId]?.getOrPut(name) { ArrayList() }?.add(child)
    }
}
