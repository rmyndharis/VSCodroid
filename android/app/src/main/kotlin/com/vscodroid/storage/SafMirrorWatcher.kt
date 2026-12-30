package com.vscodroid.storage

import android.net.Uri
import android.os.FileObserver
import com.vscodroid.util.Logger
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.TreeMap
import kotlin.concurrent.thread
import com.vscodroid.storage.SafSyncEngine.ChangesDuringOpen
import com.vscodroid.storage.SafSyncEngine.DirectoryObserver
import com.vscodroid.storage.SafSyncEngine.Companion.SYNCED_RECORD_SUFFIX
import com.vscodroid.storage.SafSyncEngine.Companion.RECORD_HEADER
import com.vscodroid.storage.SafSyncEngine.Companion.splitRecordLine
import com.vscodroid.storage.SafSyncEngine.Companion.unescapeRecordPath
import com.vscodroid.storage.SafSyncEngine.Companion.IN_ISDIR
import com.vscodroid.storage.SafSyncEngine.Companion.IN_Q_OVERFLOW
import com.vscodroid.storage.SafSyncEngine.Companion.RENAME_PAIR_WINDOW_MS
import com.vscodroid.storage.SafSyncEngine.Companion.MAX_DELETE_TRIES
import com.vscodroid.storage.SafSyncEngine.Companion.renameSourceFor
import com.vscodroid.storage.SafSyncEngine.Companion.parentPathOf
import com.vscodroid.storage.SafSyncEngine.Companion.MAX_WATCHED_DIRECTORIES
import com.vscodroid.storage.SafSyncEngine.Companion.MAX_UPLOAD_ENTRIES
import com.vscodroid.storage.SafSyncEngine.Companion.SKIP_DIRECTORIES
import com.vscodroid.storage.SafSyncEngine.Companion.uploadPlan
import com.vscodroid.storage.SafSyncEngine.Companion.isLink
import com.vscodroid.storage.SafSyncEngine.Companion.nothingAt
import com.vscodroid.storage.SafSyncEngine.Companion.watchableDirectories
import com.vscodroid.storage.SafSyncEngine.Companion.directoryKeyOf
import com.vscodroid.storage.SafSyncEngine.Companion.shouldWriteBack

// Mirror filesystem watching, open-recording replay, overflow reconciliation, and event handling for [SafSyncEngine].

/**
 * Puts an observer on each of [watchableDirectories] for [dir], one per directory,
 * because a watch descriptor covers a directory and not a tree.
 *
 * Where [dir] has just [arrived], also on those that have one: found by an earlier walk and gone again before its watch
 * began, a folder was watched by nothing, and what was saved in it once it was back stayed in the app.
 */
internal fun SafSyncEngine.watchTreeImpl(
    dir: File, rootDir: File, safTreeUri: Uri, owner: WatchSession, arrived: Boolean = false,
) {
    // The walk calls listFiles() once per directory, so it stays outside the lock:
    // holding a monitor across a tree's worth of filesystem calls would block the
    // observer thread's own registrations behind them. Its result is a bound on how
    // much work follows, not a reservation; the cap is enforced again below, where
    // it can be exact.
    val room = synchronized(watchersLock) { MAX_WATCHED_DIRECTORIES - watchers.size }
    // One more than there is room for, so that a tree that fills the room exactly is told apart from one that
    // overflows it: the limit is reached only when a directory is left that cannot be watched.
    val targets = watchableDirectories(dir, room.coerceAtLeast(0) + 1)
    // Read outside the locks like the walk, one stat a directory: what its MOVED_FROM cannot read.
    val keys = targets.associateWith { directoryKeyOf(it) }
    // And those of the folders above the tree walked, which with them tell each watch what it was placed in.
    fun upward(from: File?) = generateSequence(from) { it.parentFile }.takeWhile { it.path.startsWith(rootDir.path + File.separator) }
    val aboveKeys = upward(dir.parentFile).associateWith { directoryKeyOf(it) }
    val inside = targets.groupBy { it.parentFile }
    val started = mutableListOf<DirectoryObserver>()
    var atLimit = false

    // Under [watchersLock] alone, as [unwatchTree] is. A stop holds [lifecycleLock] while it waits for the
    // write-back thread, and that thread adds watches while it replays what changed as the folder opened: a folder
    // arriving then waited for that lock and the stop waited out its whole grace. A stop sets [isWatching] false
    // before it takes this lock to end every watch, so a start here either comes first and is ended by it, or sees
    // the flag and adds nothing. [startWatching] calls this holding [lifecycleLock], and its call alone hands
    // over the recording it is taking: no observer it starts and no replay runs before that call has returned.
    synchronized(watchersLock) {
        if (shutDown || !isWatching || owner !== session) return
        for (target in targets) {
            val existing = watchers[target]
            // Only a directory that would need a watch of its own meets the cap: one already watched needs none, and
            // a rescan over a tree that fills the cap exactly asks again for the directories it has.
            if (existing == null && watchers.size >= MAX_WATCHED_DIRECTORIES) {
                atLimit = true
                break
            }
            // Also for a directory already watched: `mv x a` onto an empty `a` replaces it
            // with no event for the old one, and its key would otherwise go on naming it. Its
            // observer goes too, since it watches the directory that left: kept, nothing
            // watched the files directly inside the one that arrived.
            val key = keys[target]
            val replaced = key != null && watchedDirectoryKeys[target.absolutePath].let { it != null && it != key }
            if (replaced) {
                endWatches(listOf(target))
                target.parentFile?.let(watchers::get)?.inside?.put(target.name, key!!)
            }
            if (key != null && watchedDirectoryKeys.put(target.absolutePath, key) != key) owner.tagOf[key.toString()] = folderTags.read(target)
            if (existing != null && !replaced && !arrived) continue
            val observer = DirectoryObserver(
                target, rootDir, safTreeUri, owner, upward(target).map { keys[it] ?: aboveKeys[it] }.toList(),
            )
            if (existing != null && !replaced) observer.adopted += existing::stopWatching
            inside[target]?.forEach { child -> keys[child]?.let { observer.inside[child.name] = it } }
            watchers[target] = observer
            started += observer
        }
        // Teardown must see every observer that reaches the kernel, and so must
        // [unwatchTree], which takes only this lock: an observer started outside it
        // could be taken out of the map and stopped in between, then started, and
        // never be stopped again. An open's watch on the same directory is handed
        // over only once this one has started, and is not stopped there; see
        // [ChangesDuringOpen.handOver].
        val handing = if (Thread.holdsLock(lifecycleLock)) handingOver else null
        started.forEach {
            it.startWatching()
            handing?.handOver(it.identity)?.let { shared -> it.adopted += shared::stop }
            // By the identity read as the watch began, which is the one the kernel has a watch of.
            it.identity?.let(leavingWatches::remove)?.let { kept -> it.adopted += kept.second::stopWatching }
        }
    }
    // What a process that dies now leaves its next open to infer from ([settleLeftMarks]).
    appendMark(owner.mark, watchLines(rootDir, started.mapNotNull { o -> keys[o.dir]?.let { it to o.dir } }.toMap()))

    // A folder made or moved into one of them after the walk read it and before its watch began is told of by nothing:
    // unwatched, what is saved in it stays in the app until the folder is opened again. What an open recorded tells of
    // its own.
    if (!atLimit && !Thread.holdsLock(lifecycleLock)) for (observer in started) {
        for (child in observer.dir.listFiles().orEmpty()) {
            if (isLink(child) || !child.isDirectory || shouldSkip(child.name, isDir = true)) continue
            val key = directoryKeyOf(child) ?: continue
            if (keys[child] == key) continue
            observer.inside[child.name] = key
            watchTreeImpl(child, rootDir, safTreeUri, owner)
        }
    }

    if (atLimit) {
        Logger.w(
            tag,
            "Watch limit of $MAX_WATCHED_DIRECTORIES reached; directories below " +
                "${dir.name} are unwatched"
        )
        // Said as well as logged: a save in a directory nothing watches stays inside the app until the folder is
        // opened again, and nothing on screen said so. Once for the session, whatever the number of directories
        // that came after the cap.
        if (owner.watchLimitAnnounced.compareAndSet(false, true)) onWatchLimitReached(rootDir)
    }
}


/**
 * Releases the observer for [dir] and for anything below it that has gone, and forgets what was gone from there before it
 * could be watched. A no-op if unwatched.
 *
 * Under [watchersLock] alone. A stop holds [lifecycleLock] while it waits for the
 * write-back thread, and that thread removes watches while it replays what changed as
 * the folder opened, so a removal that reached that lock just after a stop took it waited
 * out the stop's whole grace. The session check still keeps a late event off the next
 * folder's watches: those are added under [watchersLock] only after that folder's
 * session is published, and started before it is released ([watchTree]).
 */
internal fun SafSyncEngine.unwatchTreeImpl(dir: File, owner: WatchSession, leavingWith: Any? = null) {
    owner.goneBefore.keys.removeAll { File(it).startsWith(dir) }
    synchronized(watchersLock) {
        if (owner !== session) return
        // Every deleted file reaches here, and only a deleted directory can be
        // holding watches. Without this the scan below would run once per entry of
        // a `git clean`, across the whole map, on the observer thread.
        if (!watchers.containsKey(dir)) return

        val prefix = dir.path + File.separator
        // One still there was made since the one that left, and found by an earlier event of the name: with its watch
        // ended here, what happened in it before its own event was handled went unheard.
        fun stands(folder: File) = directoryKeyOf(folder).let { it != null && it == watchedDirectoryKeys[folder.absolutePath] }
        endWatches(watchers.keys.filter { (it == dir || it.path.startsWith(prefix)) && !stands(it) }, leavingWith)
    }
}

/**
 * Ends the watches of [dirs], under [watchersLock]. A folder watched by the name it has by now too, found there before
 * its departure from the old one was handled, stays watched: the kernel has one watch for both observers, and stopped
 * with the old one's, nothing in the folder was heard from then on. The observer there stops it with its own. So for
 * one that leaves with the folder of identity [leavingWith], whose watch is kept ([SafSyncEngine.leavingWatches]).
 */
private fun SafSyncEngine.endWatches(dirs: List<File>, leavingWith: Any? = null) {
    val ended = dirs.mapNotNull { watchedDirectoryKeys.remove(it.absolutePath); watchers.remove(it) }
    val keys = ended.mapNotNullTo(HashSet()) { it.identity }
    val elsewhere = watchers.values.filter { it.identity in keys }.associateBy { it.identity }
    for (observer in ended) {
        val identity = observer.identity
        val shared = elsewhere[identity]
        when {
            shared != null -> shared.adopted += observer::stopWatching
            leavingWith != null && identity != null -> {
                observer.kept = true
                leavingWatches.put(identity, leavingWith to observer)?.let { observer.adopted += it.second::stopWatching }
            }
            else -> observer.stopWatching()
        }
    }
}

/** Ends the watches kept for what left with the folder of identity [key], once it is watched where it went or is gone. */
private fun SafSyncEngine.endLeavingWatches(key: Any, owner: WatchSession) = synchronized(watchersLock) {
    if (owner !== session) return@synchronized
    val left = leavingWatches.values.filter { it.first == key }
    leavingWatches.values.removeAll(left)
    left.forEach { it.second.stopWatching() }
}

/** Keeps which folders the watcher takes to be in the one of identity [key] as it leaves [dir], before its watches end. */
private fun SafSyncEngine.holdLeaving(dir: File, key: Any, owner: WatchSession) {
    val watched: Map<String, Any> = watchedDirectoryKeys
    val prefix = dir.absolutePath + File.separator
    val folders = TreeMap<String, Any>()
    // Gone from here before it was watched, it holds what it held as it left the name before.
    val before = owner.heldLeaving[key].takeIf { watched[dir.absolutePath] != key }
    before?.let { folders += it.folders }
    val (within, elsewhere) = (watched + owner.goneBefore).toList().partition { it.first.startsWith(prefix) }
    // One watched elsewhere too is yet to be told to leave there: it stands here since, in what took this one's place.
    // And with another folder watched here, what is watched below is in that one.
    val yetToLeave = elsewhere.mapTo(HashSet()) { it.second }
    val another = watched[dir.absolutePath].let { it != null && it != key }
    for ((path, inner) in within) {
        val name = path.removePrefix(prefix)
        // Except one whose watch was placed with it in this one: found where it went since, it was here as this one left.
        val watch = synchronized(watchersLock) { watchers[File(path)] }?.takeIf { it.identity == inner }
        val stood = watch?.placedAs?.getOrNull(name.count { it == File.separatorChar } + 1) == key
        if (stood || inner !in yetToLeave && !(another && watched[path] == inner)) folders[name] = inner
    }
    owner.leaves(key, folders, before?.handled ?: owner.handledLeft)
}

/**
 * Tells of each folder that was in the one now watched at [at] as that one left the name it had, is gone from it, and
 * was not heard to leave: a folder that is renamed, or moved out and back, has no watch from its departure until its
 * arrival is handled. Untold, what left it in between was still sent there, as by a rename into it queued before, or
 * went with its own rename, and was back at the next open. After the arrival's own job is queued, as a watch would have
 * told it.
 */
internal fun SafSyncEngine.tellUnheard(at: File, root: File, tree: Uri, owner: WatchSession, replayed: Boolean) {
    val key = watchedDirectoryKeys[at.absolutePath] ?: return
    val held = owner.heldLeaving[key] ?: return
    val gone = ArrayList<String>()
    for ((path, inner) in held.folders) {
        val folder = File(at, path)
        if (gone.any { path.startsWith(it) }) continue
        if (directoryKeyOf(folder) == inner) {
            // Gone from here with this one before it could be watched, it has not been asked what left it.
            tellUnheard(folder, root, tree, owner, replayed)
            continue
        }
        // Gone on itself before its watch began, it took along what it holds, which is told of where it arrives.
        if (directoryKeyOf(at) != key) return
        val prefix = path + File.separator
        gone += prefix
        // It may arrive elsewhere with less than it held here.
        val below = held.folders.filterKeys { it.startsWith(prefix) }.mapKeysTo(TreeMap()) { it.key.removePrefix(prefix) }
        owner.leaves(inner, below, held.handled)
        // Heard to leave since, it may have been another name, which it went to from here unheard.
        if ((owner.lastLeft[inner] ?: 0L) > held.handled && leftSince(folder.absolutePath, held.handled)) continue
        // Or this one, by whatever name that one had then.
        val within = held.folders[path.substringBeforeLast(File.separatorChar, "")] ?: key
        if ((owner.leftFrom[Triple(within, folder.name, inner)] ?: 0L) > held.handled) continue
        val event = FileObserver.MOVED_FROM or IN_ISDIR
        val number = noteIfRemoval(event, folder, root) { inner } ?: continue
        owner.lastLeft[inner] = number
        handleMirrorEvent(
            event, folder, root, tree, owner, departedKey = inner, replayed = replayed, observed = true, departure = number,
            lineKey = inner,
        )
    }
    // Only now: what it holds of what is gone is still to be told until then ([sendUnheardRemovals]).
    owner.heldLeaving.remove(key, held)
}

// -- Internal: Tree Walking --


/**
 * Drop matching departures, and answer them. A watched directory with a known identity can still
 * turn out to have moved after expiry. Keep its interrupted uploads until
 * [expireVanished] confirms a removal or [renameUploadsUnder] carries them on.
 *
 * The journal is touched outside [vanishedLock], because it has a lock of its own
 * and this is the only path that would otherwise hold both.
 */
internal fun SafSyncEngine.dropVanished(expired: Boolean = false, predicate: (VanishedDirectory) -> Boolean): List<VanishedDirectory> {
    val gone = synchronized(vanishedLock) {
        val taken = vanishedDirectories.filter(predicate)
        vanishedDirectories.removeAll(predicate)
        taken.forEach { droppedSaves.remove(it.localPath) }
        if (expired) unclaimedDepartures += taken
        taken
    }
    for (entry in gone) {
        if (!expired || entry.directoryKey == null || entry.owner?.root == null) {
            consumeStaleUploadsUnder(File(entry.localPath))
        }
    }
    return gone
}


/**
 * Sends as the delete it is each directory that left [session]'s mirror and that no rename claimed within
 * [RENAME_PAIR_WINDOW_MS], and answers whether it sent any, for the loop that has nothing else to do to ask again at
 * once.
 *
 * The workbench deletes a folder by renaming it into its temporary directory, so the Explorer's delete arrives as a
 * MOVED_FROM and nothing else, and [handleMirrorEvent] holds such a directory for the MOVED_TO a rename sends. When
 * none came the folder was deleted, or moved out of the folder, and either way it is gone from the mirror: left on the
 * device, it was copied back at the next open under a notice that said nothing, which is what a deletion
 * the person made looked like. It goes out through [handleMirrorEvent] as a DELETE of a directory, the path an
 * `rm -r` takes, so every guard of that path stands: a document the open never read, or a file another app changed,
 * keeps the folder and says so ([keepsDeviceDocument], [directoryDeleteIsSafe]), and a folder made again at the
 * name by the time the job runs is not deleted.
 *
 * The expired ones are taken from [vanishedDirectories] first, which the lazy prunes would otherwise have done
 * without sending anything. Only [session]'s own: one a closing folder left is not this folder's to delete.
 *
 * [all] takes every departure at [stopWatching]. An arrival still in the kernel can reach the journal after the
 * dispatcher closes, so leave a possible move within the mirror for the next open to resolve.
 */
internal fun SafSyncEngine.expireVanished(session: WatchSession, all: Boolean = false): Boolean {
    val root = session.root ?: return false
    val now = monotonicClock()
    // Nothing waits in either list on almost every turn of the loop, and each of these is one short lock.
    dropVanished(expired = true) { it.owner === session && (all || now - it.atMillis > RENAME_PAIR_WINDOW_MS) }
    // Each stays in the list while the mirror is read for it, and is taken only after, in the step that keeps it as
    // moved: the second half of its rename, handled meanwhile, still claims it ([departureNeverHeard]), and one it
    // claimed is not acted on here. Taken first, the folder was in no list while the mirror was read, and an arrival
    // then was made again from the mirror beside the device's own.
    val mine = synchronized(vanishedLock) { unclaimedDepartures.filter { it.owner === session } }
    // Those left for a later turn, which the loop does not ask about again at once: it has saves to send again meanwhile.
    var waiting = 0
    for (entry in mine) {
        val tree = entry.treeUri
        val folder = File(entry.localPath)
        val key = entry.directoryKey
        val moved = if (tree != null && key != null) departureCheck {
            whereMoved(root, entry, key, closing = all || !isWatching)
        } else null
        val taken = synchronized(vanishedLock) {
            unclaimedDepartures.removeAll { it === entry }.also { if (it && moved != null) movedDepartures += entry }
        }
        if (!taken || tree == null) continue
        when {
            // The window is judged when each half is handled, so a rename whose second half waited behind a backlog of
            // events, or behind a slow provider's lookups, looks unclaimed. Sent as a delete, the folder would go from
            // the device and be made again from the mirror, which is capped and holds none of what the open skipped,
            // so it is kept for the second half or a rescan to claim. An identity that cannot be read proves nothing
            // either way, so it is told of and left, as a refused delete is, where the device holds anything there but
            // what was made at the name since. One that left the name after it speaks for what the device holds there.
            // Where the watch heard no second half, none is coming: the folder went in before the watch there began.
            key == null -> if (!leftSince(entry.localPath, entry.departure) &&
                providerHoldsImpl(tree, entry.relativePath) != false &&
                !holdsWhatStands(tree, entry.relativePath, folder)
            ) {
                // By its tag it is found by the comparison to come, or by the next open.
                if (session.compares) session.leaveOpen(entry.localPath) else announceDeleteRefused(folder)
            }
            moved == null -> sendDeparted(entry, root, tree)
            else -> {
                // Asked and told in one turn with the watch's events: its arrival handled in the same moment took another
                // departure for it, and the rename queued last sent it from a name the device never had it under.
                val told = !all && isWatching && inHandlingTurn(session) { held ->
                    // Asked about again at a later turn of the loop, where this one went on without the watcher's.
                    if (!held) synchronized(vanishedLock) {
                        if (movedDepartures.removeAll { it === entry }) unclaimedDepartures += entry
                        waiting++
                    }
                    val unheard = held && !session.heardArrive(key, moved, entry.departure) &&
                        isOpenTo(key, moved, root, session)
                    if (unheard) sendMoved(entry, moved, root, tree)
                    unheard
                }
                if (!told) Logger.i(tag, "Deferring deletion of ${folder.name}: a matching directory is still in the mirror")
            }
        }
    }
    return mine.size > waiting
}

/** Sends the folder of [entry], which is gone from the mirror, as the removal it is. */
private fun SafSyncEngine.sendDeparted(entry: VanishedDirectory, root: File, tree: Uri, replayed: Boolean = false) {
    val folder = File(entry.localPath)
    consumeStaleUploadsUnder(folder)
    handleMirrorEvent(
        FileObserver.DELETE or IN_ISDIR, folder, root, tree, entry.owner ?: return, departedKey = entry.directoryKey,
        replayed = replayed, lineKey = entry.lineKey, movedOut = true,
    )
}

/**
 * Sends what became of each folder [owner]'s watch heard leave [at], or a name under it, and that nothing has accounted
 * for yet, oldest first, before anything is sent of what is at [at] since: the rename where the folder is elsewhere in
 * the mirror, and otherwise its removal. The device holds the one that left at the name until then: what was made there
 * since went into it, had its removal dropped as one undone, or was taken along by its rename, and the files the person
 * had deleted, or moved elsewhere, came back. [key] is the identity of what is at [at], where that can be a folder back
 * there: a departure of that one is its arrival's to claim ([claimVanishedDirectory]). One in a folder the device does
 * not have yet, as the one that took its name can be, goes by a free name ([goAside]), and so does one that is back at
 * the name another had meanwhile, and one of several that took each other's names, as `mv a t/a; mv b a; mv t/a b`
 * leaves two: each of those waits for the name of the next.
 */
private fun SafSyncEngine.settleDepartures(at: File, key: Any?, root: File, owner: WatchSession, replayed: Boolean) {
    val path = at.absolutePath
    val left = departuresOf(owner).filter {
        it.directoryKey != key && (it.localPath == path || it.localPath.startsWith(path + File.separator))
    }
    for (entry in left) {
        val tree = entry.treeUri ?: continue
        val now = whereMoved(root, entry, entry.directoryKey ?: continue, closing = false)
        if (now != null) {
            if (entry.sending) {
                // With no free name nothing is sent of either, as each would go into the other: the comparison to come
                // renames both, or, where that is over, the next open.
                if (!goAside(entry, now, root, tree, owner, replayed) && takeDeparture(entry) &&
                    !leaveToComparison(owner, File(entry.localPath))
                ) owner.leaveStanding(entry.localPath, entry.lineKey, renamePending = true)
            } else if (now != at && isOpenTo(entry.directoryKey, now, root, owner) ||
                !goAside(entry, now, root, tree, owner, replayed)
            ) {
                sendMoved(entry, now, root, tree, replayed)
            }
            continue
        }
        dropVanished(expired = true) { it === entry }
        val taken = synchronized(vanishedLock) {
            unclaimedDepartures.removeAll { it === entry } || movedDepartures.removeAll { it === entry }
        }
        if (taken) sendDeparted(entry, root, tree, replayed)
    }
}

/** The departures [owner]'s watch heard of folders with an identity that nothing has accounted for yet, oldest first. */
private fun SafSyncEngine.departuresOf(owner: WatchSession): List<VanishedDirectory> = synchronized(vanishedLock) {
    (vanishedDirectories + unclaimedDepartures + movedDepartures).filter { it.owner === owner && it.directoryKey != null }
}.sortedBy { it.departure }

/**
 * The identity of the folder told to have come to [at], which the watch took for [heard], the last one heard to leave: the
 * one there where only that one has left a name nothing accounts for yet, the other having been found where it went.
 */
private fun SafSyncEngine.arrivedAs(at: File, heard: Any?, owner: WatchSession): Any? {
    val there = directoryKeyOf(at)
    if (heard == null || there == null || there == heard) return heard
    val left = departuresOf(owner).map { it.directoryKey }
    return if (there in left && heard !in left) there else heard
}

/** Takes [entry] from the departures nothing has accounted for, and answers whether it was one still. */
private fun SafSyncEngine.takeDeparture(entry: VanishedDirectory): Boolean = synchronized(vanishedLock) {
    listOf(vanishedDirectories, unclaimedDepartures, movedDepartures).count { list -> list.removeAll { it === entry } } > 0
}

/**
 * Whether the watch heard the folder of identity [key] renamed to [at] by the departure numbered [since] or a later one,
 * so that its arrival there is handled or still to be.
 */
private fun WatchSession.heardArrive(key: Any, at: File, since: Long): Boolean = synchronized(heardRenames) {
    heardRenames.any { it.key == key && it.to == at && (it.departure ?: Long.MAX_VALUE) >= since }
}

/** Whether the folder heard to arrive at [at] was read there to be the one of identity [key], and not taken for it as gone by then. */
private fun WatchSession.wasReadAt(at: File, key: Any?): Boolean = synchronized(heardRenames) {
    heardRenames.any { it.key == key && it.to == at && it.departure != null }
}

/** Whether the last rename the watch heard of the folder of identity [key] before the departure numbered [departure] took it to [at]. */
private fun WatchSession.heardStand(key: Any, at: File, departure: Long): Boolean = synchronized(heardRenames) {
    heardRenames.lastOrNull { it.key == key && (it.number ?: 0L) < departure }?.to == at
}

/**
 * Whether the folder of identity [key] can be renamed on the device to [at], where the mirror under [root] has it, by
 * what the watcher knows. Not while it has another folder there still, having yet to hear that it left, nor while the
 * device is to have one there that came along with the folder it is in. And the folder
 * [at] is in is one it has met at its name, so that the device holds it there or its own job is queued: a folder made or
 * moved there since is another, one still watched at the name it came from has yet to be heard to leave that, one
 * [owner]'s first rescan renames is not there before it has ([OwedRenames]), and one met with the folder it is in, new or
 * taken along, is not there before that is told of.
 */
private fun SafSyncEngine.isOpenTo(key: Any?, at: File, root: File, owner: WatchSession): Boolean {
    if (listOfNotNull(watchedDirectoryKeys[at.absolutePath], owner.goneBefore[at.absolutePath]).any { it != key }) return false
    val queued = owner.underway().filter { it.isDirectory }
    val there = nameBefore(queued, at.path)?.let { recordedFolders(root)?.get(File(it).toRelativeString(root)) }
    if (!there.isNullOrEmpty() && there != folderTags.read(at)) return false
    val folder = at.parentFile ?: return false
    if (folder == root) return true
    val met = watchedDirectoryKeys[folder.absolutePath] ?: return false
    if (met != directoryKeyOf(folder) || owner.owed?.covers(folder, root, met, ::identityOf) == true ||
        watchedDirectoryKeys.any { (path, it) -> it == met && path != folder.absolutePath }
    ) return false
    // Nothing more can be told on a filesystem without tags.
    if (folderTags.ensure(root).isEmpty()) return true
    deviceNameOf(folder, root, owner)?.let { return it == folder }
    // The device never had it: it, or a folder it is in, is queued to be made.
    return queued.withIndex().any { (index, job) ->
        job.type == SyncType.CREATE &&
            nameAfter(queued.drop(index + 1), job.localPath)?.let { folder.startsWith(File(it)) } == true
    }
}

/**
 * Where under [root] the device has the folder at [dir] once what [owner] has queued has run, by the record of the
 * device's folders, which has the tag it carries. Null where the two do not tell, or it is to be removed.
 */
private fun SafSyncEngine.deviceNameOf(dir: File, root: File, owner: WatchSession): File? {
    val tag = folderTags.read(dir).ifEmpty { return null }
    // Read ahead of the record, which has taken up by then what lands in between.
    val queued = owner.underway().filter { it.isDirectory }
    val name = namesTagged(recordedFolders(root), tag).firstOrNull() ?: return null
    return nameAfter(queued, File(root, name).path)?.let(::File)
}

/** The name that the renames among [jobs], of folders, leave the folder at [path]; null where one of [jobs] removes it. */
private fun nameAfter(jobs: List<SyncJob>, path: String): String? {
    var name = path
    for (job in jobs) {
        val from = job.previousPath ?: job.localPath
        if (job.type == SyncType.CREATE || name != from && !name.startsWith(from + File.separator)) continue
        if (job.type == SyncType.DELETE) return null
        name = job.localPath + name.removePrefix(from)
    }
    return name
}

/**
 * The name the device has by now the folder that [jobs], of folders, leave at [path]; null where one of them makes it, or
 * takes away what was there.
 */
private fun SafSyncEngine.nameBefore(jobs: List<SyncJob>, path: String): String? {
    var name = path
    for (job in jobs.asReversed()) {
        val to = job.localPath
        if (name == to || name.startsWith(to + File.separator)) {
            if (job.type != SyncType.RENAME) return null
            name = (job.previousPath ?: return null) + name.removePrefix(to)
        } else if (renamesAway(job, name)) return null
    }
    return name
}

/** The identity of the folder at [dir], by the watch of it where it has gone. */
private fun SafSyncEngine.identityOf(dir: File): Any? = directoryKeyOf(dir) ?: watchedDirectoryKeys[dir.absolutePath]

/** Sends the rename to [now], where it was found in the mirror, of the folder of [entry]: its arrival is not told of, or not yet. */
private fun SafSyncEngine.sendMoved(entry: VanishedDirectory, now: File, root: File, tree: Uri, replayed: Boolean = false) {
    val owner = entry.owner ?: return
    val sent = entry.copy(atMillis = monotonicClock(), recordedAt = null, sending = true)
    // The arrival claims it as it would one just heard.
    synchronized(vanishedLock) {
        if (!takeDeparture(entry)) return
        vanishedDirectories += sent
    }
    handleMirrorEvent(FileObserver.MOVED_TO or IN_ISDIR, now, root, tree, owner, replayed = replayed)
    // Refused there, it is the next open's to send: left to run out again, it was sent and refused once a second.
    synchronized(vanishedLock) { if (vanishedDirectories.removeAll { it === sent }) movedDepartures += entry }
}

/**
 * Sends the rename of each folder that left a name and is in [folder] by now, whose job has just been queued: one that
 * went in before the watch there began is told of by nothing else, and was made again from the mirror without its `.git`.
 * After what left [folder] unheard is told of ([tellUnheard]), whose name it can have.
 */
internal fun SafSyncEngine.sendMovedInto(folder: File, root: File, tree: Uri, owner: WatchSession, replayed: Boolean) {
    val left = departuresOf(owner).ifEmpty { return }
    val inside = directoriesWith(folder, left.mapNotNullTo(HashSet()) { it.directoryKey })
    for (entry in left) {
        val key = entry.directoryKey ?: continue
        val now = inside[key] ?: continue
        if (whereMoved(root, entry, key, closing = false) == now && isOpenTo(key, now, root, owner)) {
            sendMoved(entry, now, root, tree, replayed)
        }
    }
}

/**
 * Takes the folder of [entry] on the device to a free name, and its departure with it: it is at [now], in a folder of
 * the mirror that the device does not have yet, and what is made at the name it left would go into it. It goes on from
 * there once that folder is queued ([sendMovedInto]). False where the device has no free name to give.
 */
private fun SafSyncEngine.goAside(
    entry: VanishedDirectory, now: File, root: File, tree: Uri, owner: WatchSession, replayed: Boolean,
): Boolean {
    val key = entry.directoryKey ?: return false
    // At the top, where no rename or removal of a folder that held it takes it along.
    val aside = freeNameBeside(root, tree, File(entry.relativePath).name) ?: return false
    if (!takeDeparture(entry)) return true
    val step = LostRename(entry.relativePath, entry.relativePath, aside, key, aside = true)
    // Only the one the device gave it: tagged by this, one the device never had was not made there at the next open.
    val tag = folderTags.read(now)
    moveAside(step, root, tree, owner, entry.departure, live = !replayed, folderTag = tag)
    val at = File(root, aside)
    noteMoved(at, now, key)
    synchronized(vanishedLock) {
        vanishedDirectories += VanishedDirectory(
            aside, monotonicClock(), at.absolutePath, key, null, tree, owner, leftPath(at.absolutePath), key.toString(), tag,
        )
    }
    return true
}

/**
 * Where in the mirror the folder of [entry] went, by a rename the watch heard or one its tag or recorded files prove, or
 * null. A bare directory identity can belong to a new folder after an unlink. Only take that identity's word while the
 * closing watch can still complete this exact departure in the journal, which the next open will read.
 */
private fun SafSyncEngine.whereMoved(root: File, entry: VanishedDirectory, key: Any, closing: Boolean): File? {
    val old = entry.relativePath
    val arrival = directoriesWith(root, setOf(key))[key] ?: return null
    val owner = entry.owner ?: return null
    // Its identity alone where the filesystem holds no tag: it was asked where the folder stood.
    entry.aside?.let { tag -> return arrival.takeIf { tag.isEmpty() || folderTags.read(it) == tag } }
    if (closing && arrival.path != entry.localPath) {
        val leaving = owner.heardLeaving
        if (leaving != null && monotonicClock() - leaving.atMillis <= RENAME_PAIR_WINDOW_MS &&
            leaving.departures.any { it.number == entry.departure && it.key == key }
        ) return arrival
    }
    if (heardMove(owner, entry.localPath, arrival, key, entry.departure)) return arrival
    val names = owner.namesOf(entry.localPath, key, entry.departure, root)
    val folders = recordedFolders(root)
    // One the device has: at a name it had, or elsewhere than here, as the folder it was in can have had others since.
    if (namesTagged(folders, folderTags.read(arrival)).any { recorded ->
            val within = parentPathOf(recorded)
            recorded in names || File(root, recorded) != arrival ||
                within.isNotEmpty() && folders?.get(within).orEmpty() != folderTags.read(File(root, within))
        }
    ) return arrival
    // Tagged with another's, or with none: made since, with the number of the one that left.
    if (names.any { !folders?.get(it).isNullOrEmpty() }) return null
    val lines = readSyncedRecord(File(root.path + SYNCED_RECORD_SUFFIX))
    if (lines?.firstOrNull() != RECORD_HEADER) return null
    val rows = recordRows(lines.drop(1).map { splitRecordLine(it).first })
    return arrival.takeIf { names.any { name -> holdsRecordedFiles(name, it, rows) } }
}

/**
 * The name under [root] of [path], and those the folder of identity [key] that left it by the departure numbered
 * [departure] was heard to have before, renamed itself or in a folder that was: the record has it at one of these until
 * the renames still to be sent have run.
 */
private fun WatchSession.namesOf(path: String, key: Any, departure: Long, root: File): List<String> {
    val names = arrayListOf(path)
    synchronized(heardRenames) {
        for (rename in heardRenames.asReversed()) {
            val name = names.last()
            if ((rename.number ?: Long.MAX_VALUE) < departure &&
                (name == rename.to.path && key == rename.key || name.startsWith(rename.to.path + File.separator))
            ) names += rename.from.path + name.removePrefix(rename.to.path)
        }
    }
    return names.map { File(it).toRelativeString(root) }
}

/**
 * Both events can reach the watch in time even when the dispatcher falls behind or drops one. Trust only
 * a pair whose destination was checked on arrival and whose names have not been vacated again since.
 */
private fun SafSyncEngine.heardMove(owner: WatchSession, path: String, arrival: File, key: Any, number: Long? = null): Boolean {
    var move = synchronized(owner.heardRenames) { owner.heardRenames.lastOrNull { it.key == key } } ?: return false
    if (move.to != arrival || leftSince(arrival.path, move.departure ?: return false)) return false
    // Follow only consecutive pairs for this occupant. A create, removal or overflow breaks the chain.
    while (true) {
        val departure = move.departure ?: return false
        if (leftSince(move.from.path, departure)) return false
        if (move.from.path == path) return number == null || number == departure
        move = move.previous?.takeIf { it.to == move.from && it.key == key } ?: return false
    }
}

/**
 * The directory of the mirror under [root] that has each of the identities [keys]
 * ([java.nio.file.attribute.BasicFileAttributes.fileKey]), at whatever name, watched or not. Directories only, one stat
 * each, ended once every identity is found; the directories the sync skips are not walked, since a folder moved into
 * one has left the synced tree. [keyOf] turns an identity into the form [keys] holds, as the text a journal keeps.
 */
internal fun SafSyncEngine.directoriesWith(root: File, keys: Set<Any>, keyOf: (Any) -> Any = { it }): Map<Any, File> {
    val found = HashMap<Any, File>()
    val pending = ArrayDeque<File>()
    if (keys.isNotEmpty()) pending.addLast(root)
    while (pending.isNotEmpty() && found.size < keys.size) {
        val children = pending.removeFirst().listFiles() ?: continue
        for (child in children) {
            val attributes = try {
                Files.readAttributes(child.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            } catch (_: Exception) {
                continue
            }
            if (!attributes.isDirectory || shouldSkip(child.name, isDir = true)) continue
            attributes.fileKey()?.let(keyOf)?.let { if (it in keys) found.putIfAbsent(it, child) }
            pending.addLast(child)
        }
    }
    return found
}


/**
 * Watches every directory of [mirrorDir] the watcher would, for the open about to run, and lists every one, those past
 * the watch cap too: what is gone from one of them is told by what it held then and by the open's mark.
 * Best effort: a directory that cannot be watched leaves the rest of the open as it was
 * before anything was recorded, which is what it was on every build before this one, and
 * so does one whose identity cannot be read, which has gone since the walk found it.
 */
internal fun SafSyncEngine.watchChangesDuringOpenImpl(mirrorDir: File): ChangesDuringOpen {
    val changes = ChangesDuringOpen(epochAtStart = eventQueue?.epoch ?: 0L, root = mirrorDir)
    try {
        val directories = watchableDirectories(mirrorDir, Int.MAX_VALUE).mapNotNull { dir -> directoryKeyOf(dir)?.let { dir to it } }
        // Every one before the first watch begins: a folder renamed before its own did was one the record did not know,
        // so the device kept it under its old name, beside a copy without what only the device held in it.
        for ((dir, identity) in directories) changes.listAtStart(dir, identity)
        changes.capped = directories.size > MAX_WATCHED_DIRECTORIES
        for ((dir, identity) in directories.take(MAX_WATCHED_DIRECTORIES)) {
            changes.begin(dir, identity, openWatch(changes, dir, identity, mirrorDir))
        }
    } catch (e: Exception) {
        Logger.w(tag, "Not recording changes to ${mirrorDir.name} while it opens: ${e.javaClass.simpleName}")
    }
    return changes
}

/**
 * Watches [dir], a folder the open of [mirrorDir] has just made for one the device holds, before anything is put in
 * it, as [watchChangesDuringOpenImpl] watches each folder there when the open begins. Unwatched, a file deleted in it
 * before the open was done went unseen, stayed on the device, and the next open fetched it back. Watched within the cap
 * the watcher keeps, whose notice tells of a folder past it once the watcher starts, and marked either way; best effort,
 * like the watches the open begins with.
 */
internal fun SafSyncEngine.watchMadeDuringOpen(changes: ChangesDuringOpen, dir: File, mirrorDir: File) {
    try {
        if (!Files.isDirectory(dir.toPath(), LinkOption.NOFOLLOW_LINKS) || hasSymlinkSegmentUnder(dir, mirrorDir)) return
        val identity = directoryKeyOf(dir) ?: return
        changes.watchMade(dir, identity, openWatch(changes, dir, identity, mirrorDir))
        appendMark(changes.mark, watchLines(mirrorDir, mapOf(identity to dir)))
    } catch (e: Exception) {
        Logger.w(tag, "Not recording changes in a folder ${mirrorDir.name} gained while it opens: ${e.javaClass.simpleName}")
    }
}

/** The open's watch of [dir], whose events [changes] records under the directory's [identity]. */
private fun SafSyncEngine.openWatch(changes: ChangesDuringOpen, dir: File, identity: Any, mirrorDir: File): OpenWatch =
    directoryWatchFactory(dir) { event, name ->
        if ((event and IN_Q_OVERFLOW) != 0) {
            changes.markOverflow()
            Logger.w(tag, "File watcher event queue overflowed while opening ${mirrorDir.name}")
            return@directoryWatchFactory
        }
        // Written down as it comes, for a process that ends before the open does or before the watcher takes over from
        // it, and a replay a close cuts short.
        if (name != null) changes.record(event, identity, name, openEventClock())?.let { noteRecorded(it, mirrorDir) }
    }


internal fun SafSyncEngine.dropChangesDuringOpen() {
    changesDuringOpen.keys.toList().forEach { path -> changesDuringOpen.remove(path)?.let { endRecording(File(path), it) } }
}


/**
 * What the person changed while [mirrorDir] opened, turned into the events this watcher
 * would have seen, in the order they happened, so a folder renamed and named again is
 * still one rename.
 *
 * The open's own work raises events too, and what is on disk once it has finished tells
 * them apart from the person's:
 * - a delete or a move away stands only where nothing is at the path now and the device
 *   held a document there, or will once a rename this pass queued has run, which the job
 *   then looks up ([SyncJob.resolveAtRun]); the open sets a copy aside and puts another in
 *   its place, and removes only what the device no longer holds. A folder moved away also
 *   stands where a folder made since stands at its name (`mv a b; mkdir a`), told apart by
 *   its identity, which goes with it to [handleMirrorEvent] so only its own arrival can
 *   claim it;
 * - a file made or saved stands only where its copy is not the one the open's record
 *   vouches for, which is every copy the open put in place, kept, or sent itself, nor
 *   one the open keeps inside the app with a row without a digest
 *   ([ChangesDuringOpen.keptByOpen]), and only its last event, as one save sends
 *   everything ([ChangesDuringOpen.record] keeps no other);
 * - a folder made stands only where the device holds none, which leaves out every folder
 *   the open made for the device's own.
 *
 * A folder that arrives with the identity of one that left, a rename, is followed by each
 * file under it whose copy no row of the record names under the folder's old name, with a
 * digest or, for a copy the open keeps inside the app, without one: the rename moves the
 * device's copies, and a save made there before the rename was recorded
 * under a name that is no longer there to send. The open writes no row for a folder renamed
 * before it reached it, so then every file in it is sent again. The two halves of a rename are
 * paired by when the open saw them ([ChangesDuringOpen.Recorded.at]), within the second the
 * watcher allows itself. A folder that left and was then removed under the name it arrived at
 * (`mv a b && rm -r b`), where nothing stands by the time this runs, is sent as the removal of
 * the name it left.
 *
 * A stop, a folder switch or a shutdown ends the pass where it is, and tells of nothing it did
 * not reach: that is left as a change made while the folder was closed, which the next open
 * reads as such for a file the mirror holds. A removal it did not reach is not sent now: the
 * open's recording wrote it to the journal of pending deletes as it came, and the next open
 * offers it again ([feedPendingDeletes]).
 *
 * A file is sent as a save whatever made it, so [keepsDeviceEdit] still asks about the
 * device's copy, and a delete goes through [keepsDeviceDocument] as any other.
 *
 * The watcher has started when this runs, and what it queues meanwhile waits behind what
 * this queues ([WatchSession.holdLiveJobs]): queued ahead, a save in a folder this makes or
 * renames found no folder on the device and was announced as kept in the app, and missed
 * the rename that would have carried it.
 *
 * The open leaves to this pass the files only the mirror held that the person placed while
 * it ran ([ChangesDuringOpen.leaveToReplay]): it neither keeps them nor tells of them, and
 * sends none that came with a folder renamed meanwhile ([ChangesDuringOpen.renamedIn]). One
 * this pass does not send is told of here, once for the pass.
 *
 * What a switch recorded ([ChangesDuringOpen.afterSwitch]) goes the same way, with the device
 * asked what it holds where an open's record would have answered from the cache it filled. A
 * removal the device could not be asked about is not sent, and the pass goes on.
 *
 * @return false when this pass held back such a removal, for the caller to tell of once, as
 *   of a pass that failed ([onOpenChangesUnsent]).
 */
internal fun SafSyncEngine.replayChangesDuringOpenImpl(
    changes: ChangesDuringOpen,
    mirrorDir: File,
    safUri: Uri,
    owner: WatchSession = session,
): Boolean {
    owner.holdLiveJobs()
    try {
        return replayRecorded(changes, mirrorDir, safUri, owner)
    } finally {
        owner.releaseLiveJobs()
        changes.forget()
    }
}


internal fun SafSyncEngine.replayRecorded(changes: ChangesDuringOpen, mirrorDir: File, safUri: Uri, owner: WatchSession): Boolean {
    changes.close()
    val events = changes.recorded()
    if (events.isEmpty()) return true
    // The rows with a digest, which every copy the open put in place, kept with its bytes
    // read, or sent itself carries; a row without one only names a file the open could
    // not place. Null where the record cannot be read: then nothing tells the open's own
    // copies from the person's saves, and sending them all would write every file back.
    val rows: List<Pair<String, ByteArray?>>? by lazy {
        readSyncedRecord(File(mirrorDir.path + SYNCED_RECORD_SUFFIX))?.let { lines ->
            if (lines.firstOrNull() != RECORD_HEADER) null else lines.drop(1).map { splitRecordLine(it) }
        }
    }
    val vouched: Set<String>? by lazy { rows?.filter { it.second != null }?.mapTo(HashSet()) { it.first } }
    // Every row, with a digest or not: a copy a row names unchanged under a renamed folder's old name is one the
    // device holds or one the open keeps inside the app, and neither is sent again.
    val named: Set<String>? by lazy { rows?.mapTo(HashSet()) { it.first } }
    val type = { event: Int -> event and FileObserver.ALL_EVENTS }
    val removal = { event: Int -> type(event) == FileObserver.DELETE || type(event) == FileObserver.MOVED_FROM }
    // What this pass sends, files and folders, for what the open left to it below.
    val sent = HashSet<String>()
    val sentDirectories = ArrayList<String>()
    // The folders this pass moved away, by identity, and the ones that arrived with one of those identities.
    val departures = HashSet<Any>()
    val renamedIn = ArrayList<Pair<File, File>>()
    // Of the folders moved away, where each was, until an arrival with its identity is sent: its departure is held
    // for that rename.
    val unclaimed = HashMap<Any, File>()
    // What the device answered for each path a switch recorded, asked once in the pass rather than once per event:
    // a file a program deleted a thousand times was asked about a thousand times, a lookup per path segment each,
    // while every save waited behind the pass. A lookup that failed is kept too, as no answer: asked again for
    // each event, a provider that had gone away was asked as often, and answered no better.
    val heldOnDevice = HashMap<String, Boolean?>()
    // Whether a removal was held back because the device could not be asked; see the removals below.
    var unasked = false
    // The names this pass takes a file or folder from where something else stands since: what is made there is new to
    // the device, though until that removal runs, or where it is not run, the cache and the device hold the old one.
    val replacedHere = HashSet<String>()
    // The names a folder was made or placed at in this recording: one removed from there again was never the device's
    // under it.
    val arrivedAt = HashSet<String>()
    for (recorded in events) {
        val (event, file, identity, at) = recorded
        if ((event and IN_ISDIR) != 0 && (type(event) == FileObserver.CREATE || type(event) == FileObserver.MOVED_TO)) {
            arrivedAt += file.absolutePath
        }
        // A stop, a folder switch or a shutdown ends the pass: the folder is closed, and what is left is as a change
        // made while it was closed, except a removal, which the journal of pending deletes keeps for the next open.
        // Going on, each change announced itself as kept in the app though nothing had tried to send it.
        if (owner !== session) return true
        // What came with a folder renamed before the open, and changed since, the rescan sends with that rename.
        if (changes.carriedByEarlierRename(file, identity) && !changes.isAheadOfRename(recorded.line)) continue
        // Asked here too, as what came to a name and has left it again is not sent on below.
        if (file.absolutePath in arrivedAt) {
            settleDepartures(file, identity.takeIf { type(event) == FileObserver.MOVED_TO }, mirrorDir, owner, replayed = true)
        }
        // A folder that left and then, under a name it no longer holds, was removed (`mv a b && rm -r b`): its
        // arrival was not sent, nothing being there, nor the deletes under the new name, which the device does not
        // have, so the device kept the folder under its old name and the next open brought it back. Sent as the
        // removal of the old name instead, through the same checks as any; left alone where something stands there
        // now, which the device's folder of that name then serves.
        if (type(event) == FileObserver.DELETE && identity != null) {
            val origin = unclaimed.remove(identity)
            if (origin != null) {
                if (!origin.exists() && !isLink(origin)) {
                    dropVanished { it.localPath == origin.absolutePath }
                    handleMirrorEvent(
                        FileObserver.DELETE or IN_ISDIR, origin, mirrorDir, safUri, owner,
                        replayed = true, recordedAt = at, lineKey = identity.toString(),
                    )
                }
                continue
            }
        }
        val relative = file.toRelativeString(mirrorDir)
        // The cache the open filled, or the device itself for what a switch recorded: no open filled the cache for
        // that, and every delete and rename read as a path the device does not hold and was dropped.
        val onDevice = {
            if (!changes.afterSwitch) cachedDocId(safUri, relative) != null
            else if (relative in heldOnDevice) heldOnDevice[relative]
            else providerHoldsImpl(safUri, relative).also { heldOnDevice[relative] = it }
        }
        // A folder that arrives with the identity of one this pass moved away is the other half of a rename, also
        // where the device holds a folder of its name: the watcher sends it into that folder, as it does live.
        val renamed = identity != null && identity in departures && type(event) == FileObserver.MOVED_TO
        var heldByDevice = false
        val replay = when {
            removal(event) -> when {
                isLink(file) -> null
                // A move of the open's own takes an entry from its name for the device's document, whichever kind
                // stands there since: it follows the device and is never sent to it.
                recorded.own -> null
                // Asked before the device: something of its kind stands at the path again, so nothing is removed
                // whatever the device holds there. A folder at a removed file's name is not that file back, nor a file
                // at a removed folder's, nor another folder at the name of one moved away.
                file.exists() && file.isDirectory == ((event and IN_ISDIR) != 0) &&
                    !(file.isDirectory && type(event) == FileObserver.MOVED_FROM && identity != null &&
                        directoryKeyOf(file) != identity) -> null.also {
                    // No job is queued for it, so the line it was written down with is finished here, as a job's would be.
                    // A folder moved away and back is no exception: left pending, its line would be the earliest one at
                    // the name, which the finish or keep of a removal there later takes for its own.
                    val isDirectory = (event and IN_ISDIR) != 0
                    val key = if (isDirectory) recorded.line?.key ?: identity?.toString() else null
                    clearDeletePending(file.absolutePath, isDirectory, key, rewrite = false)
                    // A folder made at the name of one removed is another, whatever the device still holds there: what
                    // it holds is new to the device, and its create sends it.
                    if (isDirectory && type(event) == FileObserver.DELETE) replacedHere += file.absolutePath
                }
                // Not on the device under this name may only mean that a rename this pass queued has not run.
                else -> when (if (renameQueuedOver(owner, file)) true else onDevice()) {
                    true -> if ((event and IN_ISDIR) != 0) event else FileObserver.DELETE
                    // A folder that came to the name in this recording and left it again was never the device's there: no
                    // job finishes the line of its departure, which a removal there later would take for its own.
                    false -> null.also {
                        if ((event and IN_ISDIR) != 0 && file.absolutePath in arrivedAt) {
                            clearDeletePending(file.absolutePath, true, recorded.line?.key ?: identity?.toString(), rewrite = false)
                        }
                    }
                    // The device could not be asked. Read as not holding it, the removal was dropped with nothing
                    // said and the file came back at the next open; it is held back and told of, as when the
                    // replay fails.
                    null -> null.also { unasked = true }
                }
            }
            (event and IN_ISDIR) != 0 -> event.takeIf {
                // Unanswered reads as not held: the folder is sent, and its create asks the device again.
                heldByDevice = file.absolutePath !in replacedHere && onDevice() == true
                type(it) != FileObserver.MODIFY && file.isDirectory && (!heldByDevice || renamed)
            }
            // A copy the open keeps inside the app with a row without a digest, as one set aside beside a
            // folder that replaced its file: the open's own move of it reaches this record too.
            file.isFile && !isLink(file) && !changes.isKeptByOpen(identityLine(relative, file)) &&
                vouched?.contains(identityLine(relative, file)) == false ->
                // A write looked up the document the cache names there, the folder the removal takes away.
                if (file.absolutePath in replacedHere) FileObserver.CREATE else FileObserver.MODIFY
            else -> null
        } ?: continue
        if (removal(replay) && file.exists()) replacedHere += file.absolutePath
        if (!removal(replay)) {
            if ((replay and IN_ISDIR) != 0) sentDirectories += file.absolutePath else sent += file.absolutePath
        }
        // A folder sent on is made whole on the device where its rename cannot be made, as where the device no
        // longer holds the folder it was renamed from, and that create sent the copies the open had kept inside
        // the app, which put a document the device deleted back there under a notice saying it stayed in the app.
        if (!removal(replay) && (replay and IN_ISDIR) != 0 && changes.keptAnyByOpen()) {
            for (copy in uploadPlan(file, Int.MAX_VALUE) { it.isFile }.entries) {
                val row = identityLine(copy.toRelativeString(mirrorDir), copy)
                if (changes.isKeptByOpen(row)) keptFromCreates += keptFromCreatesKey(mirrorDir, row)
            }
        }
        handleMirrorEvent(
            replay, file, mirrorDir, safUri, owner,
            departedKey = identity.takeIf { removal(replay) }, replayed = true, recordedAt = at,
            departure = recorded.departure,
            // A removal pending from before the open retires its own line, one written without an identity too.
            lineKey = recorded.line?.let { it.key.orEmpty() }, movedOut = recorded.line?.unlinked == false,
        )
        if (identity == null || (replay and IN_ISDIR) == 0) continue
        if (type(replay) == FileObserver.MOVED_FROM) {
            departures += identity
            unclaimed[identity] = file
        } else if (renamed) {
            unclaimed.remove(identity)
            // Sent whole where the device holds the name, the rename being refused there, and where the arrival was
            // not paired with the departure, as when it came more than the window after it: its create sends every
            // file in it, and following it with each file again wrote each a second time and looked each up twice.
            if (!heldByDevice && owner.pending().any { it.type == SyncType.RENAME && it.localPath == file.absolutePath }) {
                changes.origin(identity)?.let { renamedIn += file to it }
            }
        }
    }
    for ((dir, origin) in renamedIn) {
        if (owner !== session) return true
        for (file in uploadPlan(dir, Int.MAX_VALUE) { it.isFile }.entries) {
            if (owner !== session) return true
            val relative = file.toRelativeString(mirrorDir)
            val before = File(origin, file.toRelativeString(dir)).toRelativeString(mirrorDir)
            if (file.absolutePath in sent || changes.isKeptByOpen(identityLine(relative, file)) ||
                named?.contains(identityLine(before, file)) != false
            ) continue
            sent += file.absolutePath
            handleMirrorEvent(FileObserver.MODIFY, file, mirrorDir, safUri, owner, replayed = true)
        }
    }
    if (owner !== session) return true
    // The files only the mirror held that the open left to this pass rather than keep, and that it did not send:
    // the guards above refused them, as where the record cannot be read. They stay in the app, and the open said
    // nothing of them, so it is said here. One the device holds by now is not among them.
    val unsent = changes.leftToReplay().filter { path ->
        val file = File(path)
        path !in sent && sentDirectories.none { path.startsWith(it + File.separator) } &&
            file.isFile && !isLink(file) && cachedDocId(safUri, file.toRelativeString(mirrorDir)) == null
    }.map { File(it).toRelativeString(mirrorDir) }.distinct().sorted()
    if (unsent.isNotEmpty()) onFilesKeptInApp(mirrorDir, unsent.size, unsent.first())
    // What the recording lost is not this replay's: the watcher writes it down and rescans ([lostEvents]).
    return !unasked
}

// -- FileObserver --


/**
 * Compares [owner]'s mirror with the record, as after lost events ([reconcileAfterOverflow]), where jobs were left to that
 * ([leftToComparison]) or a name left open ([WatchSession.unsettled]) is not the same on both sides once nothing is on its
 * way, and answers whether it does. Once for what was heard: a folder the device still has after it, at a name the mirror
 * has nothing at, is told.
 */
internal fun SafSyncEngine.compareUnsettled(owner: WatchSession): Boolean {
    val root = owner.root ?: return false
    val tree = owner.tree ?: return false
    // Of what comes after a job was left, a file in a folder that both sides have there is sent, and a folder that leaves
    // is a removal by the time it is: waited for too, a program that goes on writing, or moving folders out, kept all of
    // it from the device. Any other job is left as well once it is taken. Queued as the comparison began, a rename was
    // taken for one that sends its folder, and then took another of that name.
    fun onItsWay(): Boolean {
        val since = owner.deferringSince
        val folders = lazy { recordedFolders(root) }
        return owner.underway().any { since == null || !standsAlone(owner, it, root, folders) } ||
            synchronized(vanishedLock) {
                (vanishedDirectories + unclaimedDepartures).any { it.owner === owner && (since == null || it.atMillis <= since) }
            }
    }
    if (owner.unsettled.isEmpty() || !isWatching || owner.owed != null || owner.rescanWaitsForReplay ||
        owner.overflowPending.get() || owner.scanning || onItsWay()
    ) return false
    var open = owner.deferringSince != null
    val folders = recordedFolders(root).orEmpty()
    val names = owner.unsettled.toList()
    // Those the device is known to hold something in that the mirror has nothing at: of a folder that had the name before.
    val holdMore by lazy {
        val known = synchronized(docIdCache) { if (cacheTree == tree) (docIdCache + renamedDocIds).keys else emptySet() }
        val asked = names.mapTo(HashSet()) { File(it).toRelativeString(root) }
        known.flatMapTo(HashSet()) { path ->
            val above = generateSequence(parentPathOf(path), ::parentPathOf).takeWhile { it.isNotEmpty() }.filter { it in asked }.toList()
            if (above.isEmpty() || !nothingAt(File(root, path))) emptyList() else above
        }
    }
    if (!open) for (name in names) {
        if (owner.underway().isNotEmpty()) return false
        val folder = File(name)
        val relative = folder.toRelativeString(root)
        val left = nothingAt(folder)
        // What a folder kept there holds stays, whatever stands at its name by now.
        val settled = if (owner.leftStanding.containsKey(name)) true else if (left) {
            // Gone with the folder it was in, it is that one's to tell.
            nothingAt(folder.parentFile) || providerHoldsImpl(tree, relative) == false
        } else {
            val tag = folderTags.read(folder)
            (if (tag.isEmpty()) holdsWhatStands(tree, relative, folder) else folders[relative] == tag) && relative !in holdMore
        }
        if (!settled && !owner.compared) open = true else {
            owner.unsettled -= name
            if (!settled && left) announceDeleteRefused(folder)
        }
    }
    if (!open) return false
    awaitHandled(owner)
    if (onItsWay() || !owner.overflowPending.compareAndSet(false, true)) return false
    Logger.i(tag, "Comparing ${root.name} with what the device holds: a folder's place was left open")
    owner.scheduleObserverOverflow(observerQueueCapacity) {
        // From here on, lost events have a rescan of their own behind this.
        owner.overflowPending.set(false)
        // Not where events were lost since, nor ahead of what was heard meanwhile: the write-back thread asks again once
        // the mirror was read again for those, and that is sent, or left as well.
        val looked = owner.lastQueued()
        if (owner.rescanDue) reconcileAfterOverflow(root, tree, owner)
        else if (!onItsWay() && owner.beginComparing(looked)) {
            try { reconcileAfterOverflow(root, tree, owner) } finally { owner.endComparing(cut = !isWatching || owner !== session) }
        }
    }
    return true
}

internal fun SafSyncEngine.handleOverflow(
    rootDir: File,
    safTreeUri: Uri,
    owner: WatchSession,
    reason: String = "inotify queue overflow",
) {
    owner.overflowed = true
    owner.rescanDue = true
    if (!owner.overflowPending.compareAndSet(false, true)) return
    Logger.w(tag, "File watcher event queue overflowed for ${rootDir.name} ($reason); rescanning watched directories")
    owner.scheduleObserverOverflow(observerQueueCapacity) {
        reconcileAfterOverflow(rootDir, safTreeUri, owner)
    }
}


/**
 * Ends every watch of [owner], for a rescan to begin them again: a folder made while events were lost in the place of one
 * removed, and with the number that one gave up, still had its observer, which the kernel tells nothing.
 */
internal fun SafSyncEngine.endEveryWatch(owner: WatchSession) =
    synchronized(watchersLock) {
        if (owner !== session) return@synchronized
        endWatches(watchers.keys.toList())
        leavingWatches.values.forEach { it.second.stopWatching() }
        leavingWatches.clear()
    }


/**
 * Makes up what the watcher missed after [handleOverflow], by comparing the mirror with the record of what the
 * device holds, and tells the person when it could not.
 *
 * Two triggers: the observer queue being full, and the kernel's queue having dropped events. `FileObserver` never
 * delivers the kernel's own overflow, which carries watch descriptor -1 and has no observer to go to, so that drop is
 * found by measuring the queue ([EventQueueProbe], [onEventsLost]). A rescan that was cut at [MAX_UPLOAD_ENTRIES] entries, and
 * that never looked for a deletion, left a mirror past that size with files never sent and a file deleted in the
 * editor on the device for good, brought back at the next open.
 *
 * Run on the observer dispatcher's thread, which is why it contains its own failure: an exception that ends that
 * thread ends the process. A walk ended by the folder closing or switching is not a failure: what it had not
 * reached is a change made while the folder was closed, which the next open reads. Its removals are found before the
 * walk, all of them even when the folder closes meanwhile, and each is written to the journal of pending deletes,
 * which the next open offers again ([feedPendingDeletes]).
 */
internal fun SafSyncEngine.reconcileAfterOverflow(rootDir: File, safTreeUri: Uri, owner: WatchSession) {
    owner.overflowPending.set(false)
    if (!owner.comparing) owner.rescanDue = false
    if (shutDown || !isWatching || owner !== session) return
    if (owner.rescanWaitsForReplay) {
        Logger.i(tag, "Rescanning ${rootDir.name} once what changed while it opened is sent")
        return
    }
    // As the rescan begins, on the thread the watcher's events are handled on: it reads the mirror after every one left
    // to it, and one heard from now on is handled as it comes.
    val heard = owner.owed?.heard.orEmpty()
    val hold = TakingHold(owner)
    // In a comparison to its end: what is heard while it reads is handled behind it, and a job at odds is to know of that.
    if (owner.comparing) hold.take()
    try {
        rescanMirror(rootDir, safTreeUri, owner, heard, hold)
        if (owner.comparing) owner.left.clear()
    } catch (_: RescanEnded) {
        Logger.i(tag, "Stopped rescanning ${rootDir.name}: the folder was closed")
    } catch (e: Exception) {
        Logger.w(tag, "Could not finish rescanning ${rootDir.name} after lost watcher events: ${e.javaClass.simpleName}")
        rescanIncomplete(rootDir, owner)
    } finally {
        // Until the scan has accounted for missing files, expiring their folder can queue a delete
        // of the folder first and leave the scan to send a second delete for each child.
        owner.owed = null
        hold.release()
    }
}

private class RescanEnded : RuntimeException()

/** The hold a rescan puts on its session's taking of jobs while it queues what it found, given back once, however the rescan ends. */
private class TakingHold(private val owner: WatchSession) {
    private var held = false

    fun take() {
        if (!held) owner.holdTaking()
        held = true
    }

    fun release() {
        if (held) owner.releaseTaking()
        held = false
    }
}

/**
 * Sends the removals the open found pending of folders that hold a folder this rescan has just renamed
 * ([ChangesDuringOpen.removedBehindRenames]), behind those renames, as a removal heard after them is, through the
 * delete's own guards. Not where something stands at the name again, which undoes the removal as it does in the replay,
 * nor of a folder the device does not hold: such a line stays pending for the open that can judge it.
 */
private fun SafSyncEngine.sendRemovalsBehindRenames(
    rootDir: File,
    safTreeUri: Uri,
    owner: WatchSession,
    ended: () -> Boolean,
): Set<File> {
    val lines = owner.removalsBehindRenames
    owner.removalsBehindRenames = emptyList()
    val replaced = HashSet<File>()
    for (line in lines) {
        if (ended()) return replaced
        val dir = File(line.path)
        val kindReplaced = SafSyncEngine.otherKindAt(dir, isDirectory = true)
        if (Files.exists(dir.toPath(), LinkOption.NOFOLLOW_LINKS) && !kindReplaced ||
            cachedDocId(safTreeUri, dir.toRelativeString(rootDir)) == null
        ) continue
        handleMirrorEvent(
            FileObserver.DELETE or IN_ISDIR, dir, rootDir, safTreeUri, owner, lineKey = line.key.orEmpty(),
            movedOut = !line.unlinked,
        )
        if (kindReplaced) {
            handleMirrorEvent(FileObserver.CREATE, dir, rootDir, safTreeUri, owner)
            replaced += dir
        }
    }
    return replaced
}

/** How many entries a rescan looks at between asking whether its folder is still the open one. */
private const val RESCAN_CHECK_EVERY = 256

private fun SafSyncEngine.rescanIncomplete(rootDir: File, owner: WatchSession) {
    if (owner === session && owner.rescanIncompleteAnnounced.compareAndSet(false, true)) onRescanIncomplete(rootDir)
}

private fun SafSyncEngine.rescanMirror(
    rootDir: File,
    safTreeUri: Uri,
    owner: WatchSession,
    heard: Map<Any, File>,
    hold: TakingHold,
) {
    val ended = { shutDown || !isWatching || owner !== session }
    // The folders queued renames take away on the device, taken before the record is read: one that runs in between
    // has moved its rows by the read, and one still queued has not, so either way what the mirror holds at its old
    // name now is new to the device.
    val leavingBefore = owner.underway().filter { it.type == SyncType.RENAME }.mapNotNull { it.previousPath }
    // Taken before the prune forgets the folders that have gone, which is the only place a folder's identity is kept
    // once it has left its path: a folder renamed while events were lost is found by it ([renamedWhileLost]).
    val keysBefore = HashMap(watchedDirectoryKeys)
    // And, at the first rescan, where the directories the open watched were as it began ([WatchSession.keysAtOpen]).
    owner.keysAtOpen?.let { keysBefore.putAll(it) }
    owner.keysAtOpen = null
    // But where the record says which folder the device has at a name, that one, by its tag: what was watched there can be
    // another by now. A copy made ahead of a rename is not the folder itself, which the device has at its old name.
    val marked = owner.markedFolders()
    val heardOf = runCatching { pendingRemovals() }.getOrDefault(emptyList()).mapTo(HashSet()) { it.key }
    val placed = whereNow(rootDir, recordedFolders(rootDir).orEmpty()).mapNotNull { (path, now) ->
        val at = File(rootDir, path)
        val folder = now?.takeUnless { it != at && owner.aheadCopies.containsKey(at.absolutePath) }
        // One the mirror has nowhere goes by the identity it was watched under, as text, which is no folder's that is
        // there: another can have its number by now. One heard to go has a line in the journal, and is not that line's.
        folder?.let(::directoryKeyOf).also { keysBefore[at.absolutePath] = it ?: marked[path]?.takeIf { key -> key !in heardOf } ?: path }
    }.toSet()
    val renamesAtOpen = owner.renamesAtOpen
    owner.renamesAtOpen = emptyMap()
    // What is gone from where is read whole from here on.
    owner.heldLeaving.clear()
    owner.goneBefore.clear()
    // What happens until they have begun again is read below too. They stand where no event was lost, for names left open.
    if (!owner.comparing) endEveryWatch(owner)
    watchTreeImpl(rootDir, rootDir, safTreeUri, owner)
    val lines = readSyncedRecord(File(rootDir.path + SYNCED_RECORD_SUFFIX))
    if (lines?.firstOrNull() != RECORD_HEADER) {
        // Without the record nothing says what the device holds, so neither what is new nor what was deleted.
        Logger.w(tag, "Cannot tell what changed in ${rootDir.name} while events were lost: its record is missing or unreadable")
        rescanIncomplete(rootDir, owner)
        return
    }
    val rows = lines.drop(1).associateBy { splitRecordLine(it).first }
    val known = rows.keys
    val held = recordedFolders(rootDir).orEmpty()
    // Another folder than the device's at one of these names was made or moved there unheard, and is found new below only
    // where that one is found to have left: on its way from name to name it can be found nowhere. Asked once all is sent.
    if (!owner.comparing) for ((path, tag) in held) {
        val folder = File(rootDir, path)
        if (tag.isNotEmpty() && folder.isDirectory && !isLink(folder) && folderTags.read(folder) != tag) owner.leaveOpen(folder.absolutePath)
    }
    val knownFolders = HashSet<String>()
    for (identity in known) {
        var folder = parentPathOf(unescapeRecordPath(identity.substringBefore('\t')))
        while (folder.isNotEmpty() && knownFolders.add(folder)) folder = parentPathOf(folder)
    }

    // A folder renamed while events were lost goes out as the rename it is, both halves as the watcher would have
    // seen them, ahead of everything below. Read as a folder made and a folder deleted, it was made again from the
    // mirror, which holds none of what the open skipped, while the delete of the old one was refused for what it
    // held: the device kept a repository under its old name with its history, beside a copy without it. A claim
    // that is refused leaves the folder on the device under its old name, as the watcher leaves it live
    // ([expireVanished]), and the create it falls back to sends the new name whole.
    //
    // A departure the watcher heard is a folder that left its path too, whose watch ended as it left: held for its
    // second half, waiting to be sent as a delete, or kept as moved ([expireVanished]). Not looked for, its rows were
    // deleted one by one once its window had closed, and the folder made again from the mirror without its `.git`.
    // Nor is one that the record has a name for looked for by the name it was heard to leave.
    val (byRecord, departures) = departuresOf(owner).partition { it.directoryKey in placed }
    // One that has gone aside goes on from there and from no name it had before ([goAside]).
    val aside = departures.filter { it.aside != null && whereMoved(rootDir, it, it.directoryKey!!, closing = false) != null }
        .associate { it.localPath to it.directoryKey!! }
    // Less a folder a queued rename already takes away, which is that rename's: found again, it was sent twice.
    val between = HashMap<String, Any>()
    val steps = renamedWhileLost(
        rootDir, safTreeUri, owner, between,
        (keysBefore.filterValues { it !in aside.values } + departures.associate { it.localPath to it.directoryKey!! })
            .filterKeys { path -> leavingBefore.none { path == it || path.startsWith(it + File.separator) } },
        known, renamesAtOpen + aside, heard,
    )
    // Sent below as the rename it is, so it is neither sent as a delete nor claimed again.
    val claimed = steps.mapTo(HashSet()) { File(rootDir, it.old).absolutePath }.apply {
        addAll(between.keys)
        byRecord.mapTo(this) { it.localPath }
    }
    synchronized(vanishedLock) {
        for (list in listOf(vanishedDirectories, unclaimedDepartures, movedDepartures)) {
            list.removeAll { it.owner === owner && it.localPath in claimed }
        }
    }
    val destinations = steps.mapTo(HashSet()) { File(rootDir, it.to).absolutePath }
    // Where a path the record names under a renamed folder is once the renames have run, and the reverse, step by
    // step: what the record names there is what the renames carry to the device's folder of the new name. The reverse
    // is null at a name a step takes the device's folder away from and no later step brings a folder back to.
    fun movedTo(relative: String): String? {
        var path = relative
        for (step in steps) if (path.startsWith(step.from + "/")) path = step.to + path.removePrefix(step.from)
        return path.takeIf { it != relative }
    }
    // Where they leave a folder the record names, one of those they take included.
    fun left(folder: String) = steps.fold(folder) { at, step ->
        if (at == step.from || at.startsWith(step.from + "/")) step.to + at.removePrefix(step.from) else at
    }
    fun traced(relative: String): String? {
        var path = relative
        for (step in steps.asReversed()) {
            if (path == step.to || path.startsWith(step.to + "/")) path = step.from + path.removePrefix(step.to)
            else if (path == step.from || path.startsWith(step.from + "/")) return null
        }
        return path
    }
    fun movedFrom(relative: String): String? = traced(relative)?.takeIf { it != relative }

    // A folder at a name a rename takes the device's folder away from, as `mv repo repo.bak; mkdir repo` leaves it,
    // is new whatever the record says of the name, unless one of these renames brings a folder there, as the second of
    // two folders that swapped names does. Read as new, a folder made in it went out from the plan below, behind the
    // job of the rename that brings it, which sent what that folder holds first, found no folder on the device to put
    // it in, and told of each file as lost.
    fun vacated(file: File): Boolean {
        val relative = file.toRelativeString(rootDir)
        val recorded = traced(relative) ?: return true
        return recorded == relative &&
            leavingBefore.any { file.absolutePath == it || file.absolutePath.startsWith(it + File.separator) }
    }
    // The files the record names whose names folders have taken, where the renames leave them, as `rm x; mkdir x`, a
    // switch of branches or `rm dist; mv dist.new dist` leaves them: their removals go ahead of everything below, and a
    // folder there is new to the device unless a rename brings it.
    val replaced = known.map { unescapeRecordPath(it.substringBefore('\t')) }.filterTo(HashSet()) { path ->
        File(rootDir, movedTo(path) ?: path).let { it.isDirectory && !isLink(it) }
    }
    val replacedAt = replaced.mapTo(HashSet()) { movedTo(it) ?: it }
    fun isNewFolder(dir: File) = vacated(dir) || dir.toRelativeString(rootDir).let {
        it in replacedAt || it !in knownFolders && cachedDocId(safTreeUri, it) == null
    }
    // A directory made while events were lost is sent whole by its own create, so what is under it is not sent again.
    val createdDirs = HashSet<String>()
    // The highest folder above where [step] puts its folder that the device does not hold, made while events were
    // lost: its create goes first, and leaves what the rename brings to it ([createChildrenInSaf]). One that a step
    // brings, or that is made under one, is the step's job's to make ([notVouchedUnder]).
    fun newFolderAbove(step: LostRename): File? {
        var top: File? = null
        var folder = File(rootDir, step.to).parentFile
        while (folder != null && folder.absolutePath != rootDir.absolutePath && isNewFolder(folder)) {
            val path = folder.absolutePath
            if (path in createdDirs) return null
            // Which it cannot where a step takes another away from the name behind it.
            if (traced(folder.toRelativeString(rootDir)) != null &&
                destinations.any { path == it || path.startsWith(it + File.separator) }
            ) return top
            top = folder
            folder = folder.parentFile
        }
        return top
    }
    // Nor a removal the device has dealt with in this watch ([markDone]): one it declined keeps its document, whose id
    // stays known, and found again it was declined, and told of, a second time.
    fun doneInWatch() = owner.mark?.let(::readMark)?.done.orEmpty()
    // Nor one on its way already.
    fun removing() = owner.underway().filter { it.type == SyncType.DELETE }.mapTo(HashSet()) { it.localPath }
    // The renames go out together, as the steps the device can carry out in order, and the write-back thread takes
    // none of them until the last is queued. A rename's job sends what the record does not vouch for under its new
    // name, and a create sends what is under its folder, each leaving to a queued rename the folder it brings
    // ([notVouchedUnder], [createChildrenInSaf]): taken before the rename of a folder moved into it was queued, the
    // job made that folder from the mirror, and the move then met a folder of its name and the device kept the moved
    // one, with its `.git`, where it had been.
    // Held until what was removed is written down below: a rename the device took first, and a process that ended before
    // the line was written, left the next open a row under the new name and no line for the file, and the file came back.
    if (steps.isNotEmpty() || replaced.isNotEmpty()) {
        hold.take()
        // What stood at a name a rename takes the place of and has left the mirror, as `rm -r dist; mv dist.new
        // dist` leaves dist's files, goes first, as live, so that it goes though the folder there stays for something
        // else it holds ([removeGivingWay]). So do the files whose names folders have taken ([replaced]).
        val done = doneInWatch()
        val going = removing()
        for (identity in known) {
            val path = unescapeRecordPath(identity.substringBefore('\t'))
            val leftBehind = movedTo(path) == null && steps.any { path.startsWith(it.to + "/") } &&
                nothingAt(File(rootDir, path))
            if (!leftBehind && path !in replaced || path in done || !shouldWriteBack(path, isDirectory = false) ||
                !knowsDocument(safTreeUri, path) || File(rootDir, path).absolutePath in going
            ) continue
            if (ended()) break
            noteDeletePending(File(rootDir, path), isDirectory = false, key = null)
            handleMirrorEvent(FileObserver.DELETE, File(rootDir, path), rootDir, safTreeUri, owner)
        }
        for (step in steps) {
            // What was deleted is still found and written down below before the scan ends.
            if (ended()) break
            if (step.aside) {
                moveAside(step, rootDir, safTreeUri, owner)
                continue
            }
            newFolderAbove(step)?.let { top ->
                createdDirs += top.absolutePath
                handleMirrorEvent(FileObserver.CREATE or IN_ISDIR, top, rootDir, safTreeUri, owner)
            }
            handleMirrorEvent(
                FileObserver.MOVED_FROM or IN_ISDIR, File(rootDir, step.from), rootDir, safTreeUri, owner,
                departedKey = step.key,
            )
            handleMirrorEvent(FileObserver.MOVED_TO or IN_ISDIR, File(rootDir, step.to), rootDir, safTreeUri, owner)
        }
        // The line at the name each has left on the device says by now where it is.
        if (!ended()) for ((path, key) in between) {
            clearDeletePending(path, isDirectory = true, key = key.toString(), rewrite = false)
        }
    }
    val replacedBehindRenames = sendRemovalsBehindRenames(rootDir, safTreeUri, owner, ended)

    // What was deleted while events were lost: a row whose copy has gone from the mirror, for a document the device
    // still holds as far as this engine knows (a delete already sent forgot it). Each goes out as the DELETE event
    // it stands for, which is the path of any delete, so the device's bytes are proved unchanged against what
    // this engine last read or wrote before anything is removed, and a file that is only between an unlink and a
    // create is not removed ([processWriteBackJob]). A mirror that is not there at all proves nothing.
    //
    // Found, and written to the journal of pending deletes, before the walk below, and found whole even when the
    // folder closes meanwhile, since this only reads: found after the walk, a removal only this scan can find left
    // the next open nothing to tell it by when the process ended, or the folder closed, before the scan got there,
    // and the document came back from the device. The deletes themselves still go out after what the walk sends.
    if (!rootDir.isDirectory) {
        Logger.w(tag, "The mirror ${rootDir.name} is not a directory; no deletion is made from what it lacks")
        rescanIncomplete(rootDir, owner)
        return
    }
    val sending = removing()
    // What is on its way is not this scan's to delete: a folder that has left and that nothing has claimed yet is the
    // first half of a rename, or a delete the loop sends when the window has closed ([expireVanished]); a rename
    // already queued has not yet moved the device's own folder. Their rows read as missing, and deleting them
    // ahead of the rename left the rename nothing to move and the folder to be made again from the mirror.
    val leaving = owner.underway().filter { it.type == SyncType.RENAME }.mapNotNull { it.previousPath } +
        synchronized(vanishedLock) { vanishedDirectories.map { it.localPath } + unclaimedDepartures.map { it.localPath } }
    fun movingAway(file: File) = leaving.any { file.absolutePath == it || file.absolutePath.startsWith(it + File.separator) }
    val gone = HashMap<String, Boolean>()
    fun absent(relative: String) =
        gone.getOrPut(relative) { nothingAt(File(rootDir, relative)) }
    // A folder whose name a file has taken, as `rm -r out; echo > out` leaves it, has left the mirror as a folder: it is
    // removed as any folder below, and the file is sent after it as the new file it is. Read as a save, the file was
    // written into the device's folder document.
    // So has one whose name another folder has taken since, where its removal was left to this comparison: the identity it
    // had is the one the folder's mark says the record names there.
    val folders = recordedFolders(rootDir)
    val taken = HashMap<String, String>()
    if (owner.comparing) {
        for ((path, now) in whereNow(rootDir, folders.orEmpty())) {
            val folder = File(rootDir, left(path))
            if (now == null && folder.isDirectory && !isLink(folder) && folder.absolutePath !in destinations &&
                listOf(owner.leftStanding, owner.aheadCopies).none { it.containsKey(folder.absolutePath) }
            ) taken[left(path)] = marked[path].orEmpty()
        }
    }
    fun folderGone(relative: String) = absent(relative) || relative in taken ||
        (folders == null || (traced(relative) ?: relative) in folders) && File(rootDir, relative).let { it.isFile && !isLink(it) }
    val missingFiles = ArrayList<String>()
    val missingTops = LinkedHashSet<String>()
    // A row under a renamed folder names a document the rename carries to the folder's new name, and one whose copy
    // is not there either is deleted there, by a job that finds it once the rename has run ([SyncJob.resolveAtRun]).
    // Neither the cache, which no longer knows the old name, nor the queued rename, which reads as the folder moving
    // away, says anything of such a row.
    fun underRename(relative: String) = steps.any { relative.startsWith(it.to + "/") }
    val dealtWith = doneInWatch()
    for (identity in known) {
        val recorded = unescapeRecordPath(identity.substringBefore('\t'))
        val moved = if (steps.isEmpty()) null else movedTo(recorded)
        val path = moved ?: recorded
        if (path.isEmpty() || recorded in dealtWith || !shouldWriteBack(path, isDirectory = false) || !absent(path) ||
            moved == null && (!knowsDocument(safTreeUri, path) || movingAway(File(rootDir, path))) ||
            // Nor what a folder moved out that the device kept there holds, which it can come back with.
            owner.standingAt(File(rootDir, path).absolutePath)?.second?.key.orEmpty().isNotEmpty()
        ) continue
        missingFiles += path
        // The highest folder above it that has left the mirror too: one delete of it covers what is below.
        var folder = ""
        for (part in path.split('/').dropLast(1)) {
            folder = if (folder.isEmpty()) part else "$folder/$part"
            if (folderGone(folder)) {
                missingTops += folder
                break
            }
        }
    }
    // A folder deleted while events were lost with no row left under it to tell of it, as an empty one has, or one
    // whose folders all went elsewhere: the folders watched before the events were lost, where the renames above leave
    // them. Rows alone found none of them, so the device kept each, and an empty folder renamed while events were lost
    // stood there under both names. Deleted the guarded way any folder is, so what the device holds there that this
    // engine never read keeps the folder, and says so.
    // And the folders the record says the device has: one whose removal was left to this scan is watched no more.
    for (watched in keysBefore.keys.mapNotNull { insideOf(rootDir, File(it)) } + (folders.orEmpty().keys - owner.onlyOnDevice)) {
        var folder = ""
        for (part in left(watched).split('/')) {
            folder = if (folder.isEmpty()) part else "$folder/$part"
            if (folderGone(folder)) {
                missingTops += folder
                break
            }
        }
    }
    // Looked for a second time: a folder that is elsewhere than the renames above leave it, or that they found and is
    // nowhere now, went on since with what it holds. That is heard, and what is gone from it found once it is handled.
    val within = missingFiles.mapTo(HashSet()) { parentPathOf(it) }
    val missing = held.filterKeys { path -> left(path).let { it in missingTops || it in within } }
    for ((path, now) in whereNow(rootDir, missing)) {
        val at = left(path)
        // Not where the device has it at the name it is at as well: here it holds a copy.
        val wentOn = if (now == null) steps.any { it.to == at }
            else now != File(rootDir, at) && held[now.toRelativeString(rootDir)] != held[path]
        if (!wentOn) continue
        missingTops -= at
        missingFiles.removeAll { parentPathOf(it) == at }
        owner.foundOpen(File(rootDir, at).absolutePath)
    }
    missingFiles.removeAll { !nothingAt(File(rootDir, it)) }
    val tookNames = missingTops.map { File(rootDir, it) }.filter { !isLink(it) && (it.isFile || it.isDirectory) }
    val deletedFiles = missingFiles.map { File(rootDir, it) }.filter { it.absolutePath !in sending }
    val deletedFolders = missingTops.filter { top ->
        val folder = File(rootDir, top)
        top !in dealtWith && folder.absolutePath !in sending &&
            (underRename(top) || knowsDocument(safTreeUri, top) && !movingAway(folder))
    }
    // Written down as the watcher writes the removals it hears. A folder goes with the identity it was watched under,
    // looked up where it was before the renames, which is what tells a folder deleted from one renamed when the next
    // open reads the line ([feedPendingDeletes]); the folder's own watch, and that record of it, went with the prune.
    // Not a removal the journal holds already, as one the watch heard and left to this scan ([leftToRescan]): the
    // delete sent below retires one line, and the second stayed pending.
    val written = runCatching { pendingRemovals() }.getOrDefault(emptyList())
        .filterNot { it.kept }.mapTo(HashSet()) { it.path to if (it.isDirectory) it.key.orEmpty() else null }
    for (file in deletedFiles) {
        if (file.absolutePath to null !in written) noteDeletePending(file, isDirectory = false, key = null)
    }
    val folderKeys = deletedFolders.associateWith { top -> taken[top] ?: traced(top)?.let { keysBefore[File(rootDir, it).absolutePath] } }
    // Sent whole behind the removal of what had the name.
    tookNames.filter { it.isDirectory }.mapTo(createdDirs) { it.absolutePath }
    for ((top, key) in folderKeys) {
        val folder = File(rootDir, top)
        if (folder.absolutePath to key?.toString().orEmpty() !in written) noteDeletePending(folder, isDirectory = true, key = key)
    }
    // And, before anything is sent, whatever the folder's closing cuts short below: a removal of a document the cache
    // does not know, as after a switch that failed emptied it, is one nothing above writes down, and the next open
    // checks it. What goes out as a rename is not a removal.
    journalLostRemovals(rootDir, owner.mark, renaming = claimed)
    if (!owner.comparing) hold.release()
    if (ended()) throw RescanEnded()

    // A removal of a file the device never had, written down as the watcher heard it, whose event the full queue then
    // dropped: what a build or a test run makes and deletes by the thousand while events are lost. No delete was
    // queued to clear its line, so the journal kept every one until the next open let them go. Let go here on what
    // that open would go by: no row, no document this engine made or found there, no delivery waiting for its row,
    // nothing at the path, and no job that can still change the device there. A queued upload of the path is not one,
    // as it finds nothing to send. A folder's line is kept: a folder in one an open could not list is in no cache.
    val recorded = known.mapTo(HashSet()) { unescapeRecordPath(it.substringBefore('\t')) }.apply { addAll(missingFiles) }
    val (beingSent, waiting) = owner.beingSentAndPending()
    val deleteAndRenameJobs = listOfNotNull(beingSent) + waiting.filter { it.type == SyncType.DELETE || it.type == SyncType.RENAME }
    val acting = deleteAndRenameJobs.flatMapTo(HashSet()) { listOfNotNull(it.localPath, it.previousPath) }
    val renamingRoots = deleteAndRenameJobs
        .filter { it.type == SyncType.RENAME }
        .flatMap { listOfNotNull(it.localPath, it.previousPath) }
    clearDeletesUnder(rootDir) { entry ->
        val relative = entry.path.removePrefix(rootDir.absolutePath + File.separator)
        !entry.isDirectory && relative !in recorded && entry.path !in acting &&
            renamingRoots.none { entry.path.startsWith(it + File.separator) } &&
            owner.forgottenDocIds[relative] == null &&
            deliveredDuringSync[entry.path] == null &&
            synchronized(docIdCache) {
                cacheTree == safTreeUri && docIdCache[relative] == null && renamedDocIds[relative] == null
            } && nothingAt(File(entry.path))
    }

    // What is new or changed: no cap, and no byte read. The walk keeps only the entries the record does not vouch
    // for, so what it holds is the changed set and not the folder.
    var looked = 0
    val plan = uploadPlan(rootDir, Int.MAX_VALUE) { entry ->
        if (++looked % RESCAN_CHECK_EVERY == 0 && ended()) throw RescanEnded()
        if (entry.isDirectory) isNewFolder(entry) else !isRecorded(rows, entry.toRelativeString(rootDir), entry, owner.since)
    }
    // A folder whose rename is queued, as an arrival claims one ([departureNeverHeard]), is carried by it, and what it
    // holds that the record does not vouch for goes with that rename's job ([notVouchedUnder]): sent from here as well,
    // it was all written again. Not one at a name a queued rename takes the device's folder away from, which that job
    // leaves alone: `mv a b; mv b/x b/y; mkdir b/x`.
    val renaming = owner.underway().filter { it.type == SyncType.RENAME }.map { it.localPath + File.separator }
    for (entry in plan.entries) {
        if (ended()) throw RescanEnded()
        if (!vacated(entry) && renaming.any { (entry.absolutePath + File.separator).startsWith(it) }) continue
        var parent = entry.parentFile
        var inside = entry.absolutePath in createdDirs
        while (parent != null && parent != rootDir && !inside) {
            inside = parent.absolutePath in createdDirs
            parent = parent.parentFile
        }
        if (inside || entry in tookNames || entry in replacedBehindRenames) continue
        // In a renamed folder, what the record names unchanged under the old name is carried by the rename and is
        // not sent again; the folder itself went with its rename above.
        val before = if (steps.isEmpty()) null else movedFrom(entry.toRelativeString(rootDir))
        if (before != null && (entry.absolutePath in destinations ||
                if (entry.isDirectory) before in knownFolders else isRecorded(rows, before, entry, owner.since))
        ) continue
        if (entry.isDirectory) {
            createdDirs += entry.absolutePath
            handleMirrorEvent(FileObserver.CREATE or IN_ISDIR, entry, rootDir, safTreeUri, owner)
        } else {
            handleMirrorEvent(FileObserver.MODIFY, entry, rootDir, safTreeUri, owner)
        }
    }

    // The deletes found above, each in the journal already.
    for (file in deletedFiles) {
        if (ended()) throw RescanEnded()
        handleMirrorEvent(FileObserver.DELETE, file, rootDir, safTreeUri, owner)
    }
    for ((top, key) in folderKeys) {
        if (ended()) throw RescanEnded()
        // Lost with the events, whether it was removed or moved out.
        handleMirrorEvent(
            FileObserver.DELETE or IN_ISDIR, File(rootDir, top), rootDir, safTreeUri, owner, lineKey = key?.toString(),
            movedOut = true,
        )
    }
    for (file in tookNames) {
        if (ended()) throw RescanEnded()
        if (file in replacedBehindRenames) continue
        handleMirrorEvent(FileObserver.CREATE or (if (file.isDirectory) IN_ISDIR else 0), file, rootDir, safTreeUri, owner)
    }
}

/** [path] relative to [rootDir], or null where it is [rootDir] itself or lies outside it. */
private fun insideOf(rootDir: File, path: File): String? =
    path.toRelativeString(rootDir).takeUnless { it.isEmpty() || it == ".." || it.startsWith("../") }

/**
 * A folder renamed while events were lost, by paths under the mirror: [old] where the record has it, [from] where the
 * device holds it once the renames sent before it have run, [to] where it is now; and its identity. [aside] marks the
 * first of the two steps of a folder that goes by a free name ([renamedWhileLost]), whose [to] the mirror never had.
 */
private class LostRename(val old: String, val from: String, val to: String, val key: Any, val aside: Boolean = false)

/**
 * Queues the first step of a folder that goes by a free name ([LostRename.aside]), a rename to a name the mirror never
 * had, which no event can stand for: the half that arrives is read from the mirror. Its upload records go with it, as a
 * claimed rename's do ([handleMirrorEvent]), and the second step, an ordinary one from that name, carries them on and
 * sends what the record does not vouch for ([notVouchedUnder]). The device's folder is looked up when the job runs,
 * behind the renames queued before it ([SyncJob.resolveAtRun]). [left] is the number of its departure, where one was told.
 */
private fun SafSyncEngine.moveAside(
    step: LostRename, rootDir: File, safTreeUri: Uri, owner: WatchSession, left: Long? = null, live: Boolean = true,
    folderTag: String = "",
) {
    val from = File(rootDir, step.from)
    val to = File(rootDir, step.to)
    // As a claimed rename's, so that the chain of renames to where the folder is stays written down ([noteMoved]).
    noteMoved(from, to, step.key)
    val departure = left ?: leftPath(from.absolutePath)
    val access = outboundAccess(rootDir, owner.generation.takeIf { owner.root == rootDir })
    withCurrentMemory(access) { renameUploadsUnder(from, to) }
    owner.offer(
        SyncJob(
            type = SyncType.RENAME,
            localPath = to.absolutePath,
            safDocUri = null,
            safParentUri = null,
            safTreeUri = safTreeUri,
            timestamp = monotonicClock(),
            previousName = from.name,
            relativePath = step.to,
            isDirectory = true,
            mirrorRoot = rootDir,
            generation = access.generation,
            previousPath = from.absolutePath,
            folderTag = folderTag,
            departure = departure,
            lineKey = step.key.toString(),
            resolveAtRun = true,
        ),
        live = live,
    )
}

/**
 * The folders renamed while events were lost, in the order they go to the device: a folder of [sources] (by absolute
 * path, with its identity) that has left its path, whether something took its name since or not ([leftItsPath]),
 * whose identity a directory of the mirror now has at another path, watched or not, and under which at least one file
 * the record names ([known]) still has its row's time and length, or which the open before this rescan already found
 * renamed ([proven]), or which the watcher heard move since, at a name the device holds a folder at ([heard]). The
 * identity alone does not tell a rename from a folder removed and another made whose inode took the same number, which
 * nothing but the files, the open's own look or both halves of the move can. A folder the watcher heard move that the
 * device holds nowhere, as one made since the open, is claimed from where it was first heard to leave: it is made from
 * the mirror then, unless what was moved into it has put it on the device ([resolvedAtRun]).
 *
 * One renamed more than once, as `mv a b; mv b c`, goes from the name the device has it at, or else the first it was
 * heard to leave. The names it had [between] are none of the device's: sent from one of them ahead of the other, it was
 * made from the mirror, and the rename that was to bring the device's folder there was taken for one done.
 *
 * A folder that moved with the folder above it, to the same place under it, goes with that rename. Every other one is
 * a rename of its own, however it lies in another: a rename goes after the one that brings the folder it goes into and
 * after the one that takes the device's folder away from its name, a folder that came out of another goes after it
 * where nothing else decides, and each starts from where the renames before it leave the device's folder. Sorted by
 * where the record has them instead, a folder moved into one renamed after it was sent first and found no folder to go
 * into, or was left out as if the rename above carried it, and the device kept it, with its `.git`, where it had been.
 * Renames that each wait for another, as two folders that swapped names do, go once one of the folders whose name
 * another takes has moved to a free name beside it ([freeNameBeside]), from which it goes on in its turn. Read as
 * folders made and deleted, each name kept its own history and was given the other folder's files. Where the device
 * has no free name to give, they are not sent and are read that way still. Nor is a folder moved into a folder the
 * sync skips found.
 */
private fun SafSyncEngine.renamedWhileLost(
    rootDir: File,
    safTreeUri: Uri,
    owner: WatchSession,
    between: MutableMap<String, Any>,
    sources: Map<String, Any>,
    known: Set<String>,
    proven: Map<String, Any>,
    heard: Map<Any, File>,
): List<LostRename> {
    val left = sources.filter { (path, key) -> leftItsPath(File(path), key) }
    val elsewhere = directoriesWith(rootDir, left.values.toSet())
    if (elsewhere.isEmpty()) return emptyList()
    // And one at its path still, or again, in a folder that went elsewhere, which takes the device's along.
    val stayed = sources.filter { (path, _) ->
        path !in left && generateSequence(File(path).parentFile) { it.parentFile }.any { left[it.path]?.let(elsewhere::containsKey) == true }
    }
    val gone = left + stayed
    val arrived = elsewhere + stayed.map { (path, key) -> key to File(path) }
    val rows = recordRows(known)
    val folders = recordedFolders(rootDir)
    val moved = movedFolders(rootDir, gone, arrived)
    val found = ArrayList<LostRename>()
    for ((oldPath, key) in gone) {
        val arrival = arrived[key] ?: continue
        val old = insideOf(rootDir, File(oldPath)) ?: continue
        val to = insideOf(rootDir, arrival) ?: continue
        if (proven[oldPath] == key || key in heard && cachedDocId(safTreeUri, old) != null ||
            provesRename(old, arrival, moved, rows, folders) || heardMove(owner, oldPath, arrival, key)
        ) found += LostRename(old, old, to, key)
    }
    for ((key, from) in heard) {
        if (found.any { it.key == key } || gone[from.absolutePath] != key) continue
        val old = insideOf(rootDir, from) ?: continue
        val to = arrived[key]?.let { insideOf(rootDir, it) } ?: continue
        found += LostRename(old, old, to, key)
    }
    fun nameOf(rename: LostRename) = File(rootDir, rename.old)
    for ((key, names) in found.groupBy { it.key }) {
        val held = names.firstOrNull { folderTagProves(folders, it.old, arrived.getValue(key)) }
            ?: names.firstOrNull { proven[nameOf(it).absolutePath] == key }
            ?: names.firstOrNull { cachedDocId(safTreeUri, it.old) != null }
            ?: names.firstOrNull { heard[key] == nameOf(it) }
            ?: names.first()
        for (other in names) if (other !== held) between[nameOf(other).absolutePath] = key
    }
    found.removeAll { nameOf(it).absolutePath in between }
    fun under(path: String, folder: String) = path == folder || path.startsWith("$folder/")
    // What the device holds at a new name does not keep a rename back: as a claimed one's, its job asks when it runs
    // ([resolvedAtRun]).
    val pending = found.filterNot { rename ->
        found.any {
            it !== rename && rename.old.startsWith(it.old + "/") && rename.to.startsWith(it.to + "/") &&
                rename.old.removePrefix(it.old) == rename.to.removePrefix(it.to)
        }
    }.toMutableList()
    val steps = ArrayList<LostRename>()
    fun placed(path: String): String {
        var placed = path
        for (step in steps) if (placed.startsWith(step.from + "/")) placed = step.to + placed.removePrefix(step.from)
        return placed
    }
    // Where the other folder is by now, which for one in a folder renamed before it is under that folder's new name.
    fun takesNameOf(rename: LostRename, other: LostRename) = under(rename.to, placed(other.old))
    fun waitsFor(rename: LostRename, other: LostRename) =
        rename.to.startsWith(other.to + "/") || takesNameOf(rename, other)
    val movedAside = HashSet<Any>()
    while (pending.isNotEmpty()) {
        val ready = pending.filter { rename -> pending.none { it !== rename && waitsFor(rename, it) } }
        if (ready.isEmpty()) {
            // Every one waits for another, so one whose name another takes moves aside first and then waits as the
            // others do. Each folder moves aside once at most, so this ends.
            val blocking = pending.sortedBy { it.old }.firstOrNull { rename ->
                rename.key !in movedAside && pending.any { it !== rename && takesNameOf(it, rename) }
            } ?: break
            val from = placed(blocking.old)
            val aside = freeNameBeside(rootDir, safTreeUri, from) ?: break
            movedAside += blocking.key
            steps += LostRename(blocking.old, from, aside, blocking.key, aside = true)
            pending[pending.indexOf(blocking)] = LostRename(aside, aside, blocking.to, blocking.key)
            continue
        }
        for (rename in ready.sortedBy { rename -> rename.old.count { it == '/' } }) {
            var step = LostRename(rename.old, placed(rename.old), rename.to, rename.key)
            // One going to a folder it was taken out of moves out of that one first, which gives way to it, and one going
            // into the folder that has taken its name moves away from the name first.
            val outer = if (step.from.startsWith(step.to + "/")) step.to else step.from.takeIf { step.to.startsWith("$it/") }
            if (outer != null) {
                val aside = freeNameBeside(rootDir, safTreeUri, outer) ?: continue
                steps += LostRename(step.old, step.from, aside, step.key, aside = true)
                step = LostRename(aside, aside, step.to, step.key)
            }
            steps += step
        }
        pending.removeAll(ready.toSet())
    }
    return steps
}

/**
 * Tells [changes] of each folder its open listed ([ChangesDuringOpen.listAtStart]) that has left its path and is in
 * [mirrorDir] under another name, found by its identity and proved by a file the [previous] record names under the old
 * name ([holdsRecordedFiles]), as a rescan finds one ([renamedWhileLost]); its events may have been dropped, or may not
 * have come yet. Read as new, its files went to the device under the new name, and the rename, finding that name taken
 * there, was not made: the device kept the folder under its old name, with its `.git`, beside a copy without it. Only
 * where the device still lists a folder at the old name ([deviceFolders], by path), which the rename can move.
 */
internal fun SafSyncEngine.findRenamedDuringOpen(
    changes: ChangesDuringOpen,
    mirrorDir: File,
    previous: Collection<String>,
    deviceFolders: Set<String>,
) {
    val gone = changes.listedDirectories().filter { (path, key) ->
        insideOf(mirrorDir, File(path)) in deviceFolders && leftItsPath(File(path), key)
    }
    if (gone.isEmpty()) return
    val arrived = directoriesWith(mirrorDir, gone.values.toSet())
    if (arrived.isEmpty()) return
    val rows = recordRows(previous)
    val folders = recordedFolders(mirrorDir)
    val moved = movedFolders(mirrorDir, gone, arrived)
    for ((path, key) in gone) {
        val arrival = arrived[key] ?: continue
        val old = insideOf(mirrorDir, File(path)) ?: continue
        if (provesRename(old, arrival, moved, rows, folders)) changes.foundRenamed(arrival, File(path), key)
    }
}

/**
 * The folders among the pending removals [written], in the order last written, that are renames which never reached the
 * device: renamed in the editor before the process ended or the folder closed, or in events the kernel dropped, and now
 * in [mirrorDir] under another name ([found], by identity as text). Each by where the record ([previous]) names it, with
 * its line and where it is now. Only a rename heard to where it is now ([heardDestination]) or that a file proves
 * ([provesRename]), of a folder the device lists there ([listed]), to a name the device holds no file at, or whose file
 * there was removed first ([madeWay]), or that another of these takes away, as in a swap. A folder renamed in one renamed before it is written down under that
 * one's new name, and the record names it under the old one. A folder heard removed since its line ([gone]) is not one,
 * nor one the device kept ([PendingDelete.kept]), nor a line a departure before it leaves unjudged ([unjudged]).
 */
internal fun SafSyncEngine.renamesPending(
    mirrorDir: File,
    written: List<PendingDelete>,
    gone: Set<PendingDelete>,
    found: Map<Any, File>,
    listed: Map<String, DocumentInfo>,
    previous: Collection<String>,
    unjudged: (PendingDelete) -> Boolean,
    madeWay: (PendingDelete, File) -> Boolean,
): Map<String, Pair<PendingDelete, File>> {
    val removals = written.filter {
        it.isDirectory && !it.kept && it.tries < MAX_DELETE_TRIES && it !in gone && !unjudged(it)
    }
    val rows = recordRows(previous)
    val folders = recordedFolders(mirrorDir)
    val moved = removals.mapNotNull { line ->
        line.key?.let { found[it] }?.let { now -> insideOf(mirrorDir, File(line.path))?.let { it to now } }
    }
    // What [line] names under the name it had before the renames written down ahead of it, undone latest first.
    fun beforeHeard(line: PendingDelete, named: String): String {
        var name = named
        for (earlier in written.subList(0, written.indexOfFirst { it === line }).asReversed()) {
            val to = earlier.movedTo?.let { insideOf(mirrorDir, File(it)) } ?: continue
            val from = insideOf(mirrorDir, File(earlier.path)) ?: continue
            if (name.startsWith("$to/")) name = from + name.removePrefix(to)
        }
        return name
    }
    val renames = LinkedHashMap<String, Pair<PendingDelete, File>>()
    for (line in removals) {
        val arrival = line.key?.let { found[it] } ?: continue
        // One folder is renamed once, from the first name written down that qualifies, where the device holds it.
        if (renames.values.any { it.second == arrival }) continue
        val named = insideOf(mirrorDir, File(line.path)) ?: continue
        val to = insideOf(mirrorDir, arrival) ?: continue
        var old = named
        for ((before, rename) in renames) {
            val renamedTo = insideOf(mirrorDir, rename.second) ?: continue
            if (named.startsWith("$renamedTo/")) old = before + named.removePrefix(renamedTo)
        }
        val heard = heardDestination(line, written) == arrival.absolutePath
        for (name in listOf(beforeHeard(line, named), old).distinct()) {
            // A folder back at the name the record gives it has nothing to be renamed from.
            if (name == to || listed[name]?.isDirectory != true) continue
            // A folder in it moved after it was renamed is written down under its new name, like one renamed.
            val inner = moved.map { (was, now) -> (if (was.startsWith("$to/")) name + was.removePrefix(to) else was) to now }
            if (heard || provesRename(name, arrival, inner, rows, folders)) {
                renames.putIfAbsent(name, line to arrival)
                break
            }
        }
    }
    // A file the device holds at a name keeps a rename from going there, unless its removal goes ahead of the rename
    // ([madeWay]) or another of these takes its folder away. A folder there gives way when the rename is sent, or stays
    // ([removeGivingWay]).
    while (renames.values.removeAll { (line, arrival) ->
            val name = insideOf(mirrorDir, arrival)
            name == null || listed[name]?.isDirectory == false && !madeWay(line, arrival) &&
                renames.keys.none { name == it || name.startsWith("$it/") }
        }
    ) Unit
    return renames
}

/**
 * A path beside [path], under [rootDir], that neither the mirror nor the device holds, for a folder that moves out of
 * the way of one that takes its name; null when the device holds that name or could not be asked. Named after the
 * folder, so that one left there by a process killed between the two steps says whose it is, and never as another is.
 */
internal fun SafSyncEngine.freeNameBeside(rootDir: File, safTreeUri: Uri, path: String): String? {
    val name = "${File(path).name}.moving-${asideNumber.updateAndGet { maxOf(it + 1, System.currentTimeMillis()) }}"
    val parent = parentPathOf(path)
    val candidate = if (parent.isEmpty()) name else "$parent/$name"
    return candidate.takeIf {
        Files.notExists(File(rootDir, it).toPath(), LinkOption.NOFOLLOW_LINKS) &&
            cachedDocId(safTreeUri, it) == null && providerHoldsImpl(safTreeUri, it) == false
    }
}

/**
 * Whether the directory that had the identity [key] at [dir] has left that path: nothing is there, or something else
 * is, as when its name was taken again (`mv repo repo.bak; mkdir repo`). A path that cannot be read says nothing.
 */
private fun leftItsPath(dir: File, key: Any): Boolean =
    nothingAt(dir) || directoryKeyOf(dir).let { it != null && it != key }

/** The record's [identities] as path and identity, sorted by path, so that the rows under a folder are found by search. */
private fun recordRows(identities: Iterable<String>): List<Pair<String, String>> =
    identities.map { unescapeRecordPath(it.substringBefore('\t')) to it }.sortedBy { it.first }

/**
 * Whether the folder now at [arrival] is the one the record names at [old]: a file the record names there is there
 * ([holdsRecordedFiles]), or it carries the tag the record's folder at [old] has ([folderTagProves] of [folders]), which
 * a folder holding no file the record can name has to show by, or the same holds of a folder of [moved], each by the name
 * the record gives it with where it is now, that went from under [old] to under [arrival], as where what a renamed
 * folder holds was moved about inside it too.
 */
private fun SafSyncEngine.provesRename(
    old: String,
    arrival: File,
    moved: Collection<Pair<String, File>>,
    rows: List<Pair<String, String>>,
    folders: Map<String, String>?,
): Boolean = holdsRecordedFiles(old, arrival, rows) || folderTagProves(folders, old, arrival) || moved.any { (inner, now) ->
    inner.startsWith("$old/") && now.path.startsWith(arrival.path + File.separator) &&
        (holdsRecordedFiles(inner, now, rows) || folderTagProves(folders, inner, now))
}

/** Each of the folders [gone], by where the record names it under [mirrorDir] with its identity, and where [arrived] finds it. */
private fun movedFolders(mirrorDir: File, gone: Map<String, Any>, arrived: Map<Any, File>): List<Pair<String, File>> =
    gone.mapNotNull { (path, key) -> arrived[key]?.let { now -> insideOf(mirrorDir, File(path))?.let { it to now } } }

/**
 * Whether a file the record names under [old] ([rows], from [recordRows]) still has its row's time and length under
 * [arrival]. Only the rows under [old] are read: a rescan asks this of every folder whose identity is now elsewhere,
 * and reading the whole record for each made a rescan with 300 such folders over 20,000 rows a second longer on a
 * desktop JVM (4.0 s against 3.1 s), on the thread every watcher event of the folder waits behind.
 */
private fun SafSyncEngine.holdsRecordedFiles(old: String, arrival: File, rows: List<Pair<String, String>>): Boolean {
    val prefix = "$old/"
    var at = rows.binarySearchBy(prefix) { it.first }.let { if (it < 0) -it - 1 else it }
    while (at < rows.size && rows[at].first.startsWith(prefix)) {
        val (path, identity) = rows[at++]
        if (File(arrival, path.removePrefix(prefix)).let { it.isFile && identityLine(path, it) == identity }) return true
    }
    return false
}

/**
 * The folder [arrival], heard to have identity [key], was before it arrived, where its departure never reached this
 * watcher, as when the queue was full as it came, which is what starts a rescan: a folder watched at a name it has
 * left ([leftItsPath]), with that identity. Its watches end here, before the arrival's start: they share the kernel's, and stopped by the
 * rescan's prune after the arrival's had started, they took that along, and nothing in the folder was heard again.
 * Or a departure that was heard and whose window closed before this half was handled, at any point of the loop's work
 * on it up to keeping it as moved ([movedDepartures]): read as a folder made, the arrival made the folder again from
 * the mirror beside the device's own. Answers its path under
 * [rootDir] only where the pair of events, recorded files or folder tag prove the rename,
 * since the kernel gives a removed folder's number to the next one made; where the folder has left [arrival] again, only
 * where the watch heard the pair together.
 */
private fun SafSyncEngine.departureNeverHeard(arrival: File, key: Any, rootDir: File, owner: WatchSession, now: Long): String? {
    // A heard departure whose window had closed by [now], wherever the loop has it: not yet taken up, waiting to be
    // sent as a delete or being read for whether it moved ([expireVanished]), or kept as moved. One still inside its
    // window is the ordinary claim's, judged at the same [now] ([claimVanishedDirectory]).
    val moved = synchronized(vanishedLock) {
        (vanishedDirectories.filter { now - it.atMillis > RENAME_PAIR_WINDOW_MS } + unclaimedDepartures + movedDepartures)
            .filter { it.owner === owner && it.directoryKey == key }
    }
    fun claiming(old: String): String {
        synchronized(vanishedLock) {
            owner.claiming += File(rootDir, old).absolutePath
            for (list in listOf(vanishedDirectories, unclaimedDepartures, movedDepartures)) {
                list.removeAll { it.owner === owner && it.relativePath == old }
            }
        }
        return old
    }
    fun heardTogether() = moved.firstOrNull { entry ->
        synchronized(owner.heardRenames) {
            owner.heardRenames.any { it.number == entry.departure && it.key == key && it.to == arrival }
        }
    }?.let { claiming(it.relativePath) }
    if (directoryKeyOf(arrival) != key) return heardTogether()
    val left = watchedDirectoryKeys.filter { (path, it) ->
        it == key && path != arrival.absolutePath && leftItsPath(File(path), key)
    }.keys
    left.forEach {
        holdLeaving(File(it), key, owner)
        unwatchTreeImpl(File(it), owner, leavingWith = key)
    }
    if (left.isEmpty() && moved.isEmpty()) {
        // Out of a folder that had no watch by then, it left with nothing told. What the first rescan is to find is its,
        // and what the device keeps at an old name is the next open's to rename.
        if (owner.owed != null || departuresOf(owner).any { it.directoryKey == key }) return null
        val name = deviceNameOf(arrival, rootDir, owner)?.takeIf { it != arrival } ?: return null
        if (owner.standingAt(name.path) != null) return null
        owner.claiming += name.path
        return name.toRelativeString(rootDir)
    }
    // With its first departure still waiting for the ordinary claim, it only went through the names it is watched at:
    // the device has it where it left from first.
    val first = departuresOf(owner).firstOrNull { it.directoryKey == key }
    if (first != null && first !in moved && whereMoved(rootDir, first, key, closing = false) == arrival) return null
    val lines = readSyncedRecord(File(rootDir.path + SYNCED_RECORD_SUFFIX))
    if (lines?.firstOrNull() != RECORD_HEADER) return null
    val rows = recordRows(lines.drop(1).map { splitRecordLine(it).first })
    val folders = recordedFolders(rootDir)
    val old = (moved.map { it.localPath to it.departure } + left.map { it to Long.MAX_VALUE })
        .map { (path, number) -> owner.namesOf(path, key, number, rootDir) }
        .firstOrNull { names ->
            names.any { holdsRecordedFiles(it, arrival, rows) || folderTagProves(folders, it, arrival) } ||
                heardMove(owner, File(rootDir, names.first()).path, arrival, key)
        }?.first()
        // It can have left [arrival] while this read what it holds and carries there.
        ?: return if (directoryKeyOf(arrival) != key) heardTogether() else null
    return claiming(old)
}

/** Whether a queued rename is still to take the folder of identity [key] from [path] on the device, and then ends its line. */
private fun WatchSession.takesFrom(path: String, key: Any): Boolean =
    underway().any { it.type == SyncType.RENAME && it.previousPath == path && it.lineKey == key.toString() }

/**
 * Whether the observed event on [localFile] concerns a folder [owner]'s first rescan renames, and so is that rescan's,
 * which has not begun ([OwedRenames]). A rename heard whole of one of them, or of a folder inside or into one, is
 * written down as any heard rename is ([noteMoved]) and handed to the rescan as heard: every file in it may have changed
 * by then, which is all the rescan would otherwise know it by.
 */
private fun SafSyncEngine.leftToRescan(
    owner: WatchSession,
    event: Int,
    localFile: File,
    rootDir: File,
    isDirectory: Boolean,
    key: Any?,
    departure: Long,
): Boolean {
    val owed = owner.owed ?: return false
    val type = event and FileObserver.ALL_EVENTS
    val identity = if (isDirectory) key ?: directoryKeyOf(localFile) else null
    if (identity != null && type == FileObserver.MOVED_FROM) owed.left[identity] = localFile to departure
    if (!owed.covers(localFile, rootDir, identity, ::identityOf)) return false
    if (identity != null) {
        owed.folders.add(identity)
        if (type == FileObserver.MOVED_TO) owed.left.remove(identity)?.let { (from, number) ->
            owed.heard.putIfAbsent(identity, from)
            // As for a claim: not once a folder has left that name since.
            if (!leftSince(from.absolutePath, number)) noteMoved(from, localFile, identity)
            // A departure from a folder the rescan does not rename was held as it came. It waits for the rescan too:
            // left to expire, it went as a delete, and the folder was made again from the mirror without its `.git`.
            synchronized(vanishedLock) {
                for (list in listOf(vanishedDirectories, unclaimedDepartures)) {
                    val held = list.filter { it.owner === owner && it.directoryKey == identity }
                    list.removeAll(held.toSet())
                    movedDepartures += held
                }
            }
        }
    }
    return true
}

/**
 * Turns one inotify event on [localFile] into the watch bookkeeping and the
 * write-back job it implies.
 *
 * On the engine rather than on [DirectoryObserver] so a test can drive it without
 * one: constructing a [FileObserver] runs a static initializer that reaches native
 * code a JVM test has no way to satisfy, and what happens to the device copy is
 * decided here.
 *
 * [departedKey] is the identity of a directory that left, for one this watcher never
 * watched and the open did ([replayChangesDuringOpen]); [replayed] marks an event of that
 * replay, whose job goes ahead of the live watcher's ([WatchSession.holdLiveJobs]), and
 * [recordedAt] is when the open's watch saw it ([ChangesDuringOpen.Recorded.at]), which is
 * what a rename's two halves are paired by in a replay ([renameSourceFor]). [observed] marks
 * an event a watch reported, which the session's first rescan may be left to send ([leftToRescan]).
 * [departure] is the number the departure of a directory was written down with ([leftPath]); null for one nothing wrote.
 * [lineKey] is the identity that line carries, where [departedKey] or the watcher's own does not say it: what the watch
 * heard ([noteHeardEvent]), for an arrival too, or the line pending from before the open that the replay sends.
 * [movedOut] is for a delete of a directory that may have been moved out and not removed, as one [expireVanished] sends.
 * [heardIn] is the identity of the folder whose watch told the event.
 */
internal fun SafSyncEngine.handleMirrorEventImpl(
    event: Int,
    localFile: File,
    rootDir: File,
    safTreeUri: Uri,
    sourceSession: WatchSession = session,
    departedKey: Any? = null,
    replayed: Boolean = false,
    recordedAt: Long? = null,
    observed: Boolean = false,
    departure: Long? = null,
    lineKey: Any? = null,
    movedOut: Boolean = false,
    of: String? = null,
    heardIn: Any? = null,
) {
    // The session this event belongs to, captured rather than read at the offer at the
    // end. Everything in between is provider round trips, a query per path segment
    // and several of them, and a stop can run to completion inside that window: it
    // installs a fresh session that nothing drains, since only [startWatching]
    // starts a worker and it opens with a stop that clears that queue again. A save
    // offered there went nowhere and said nothing. Read at entry, a late offer lands
    // in the queue the closing folder's drain is still emptying, which is what the
    // grace period exists for; if that drain has already finished, the offer below
    // says so, because the stop's own count cannot. That count is read and the queue
    // cleared in microseconds on an idle folder, while this event is still inside the
    // provider, so the one job it can see is one that was already queued.
    //
    // A capture rather than a liveness re-check, because the answer has to be the
    // same object for the whole event: two threads polling one queue is what the
    // session split exists to prevent, and this offers into a queue exactly one
    // worker was ever started for.
    //
    // The observer captures its owner when registered, so even a callback paused
    // before entering here cannot adopt a reopened folder's session or generation.
    val target = sourceSession
    val access = outboundAccess(rootDir, target.generation.takeIf { target.root == rootDir })
    // Nothing here touches the cache's label. An event whose tree the cache does not
    // speak for is one that was still inside its provider round trips when the
    // folder was switched, arriving after the next folder's sync has relabelled the
    // cache and is filling it; every resolution below then walks the provider and
    // caches nothing, which [cachedDocId] and [cacheDocId] decide per access. This
    // used to clear the cache and adopt it for the event's own tree, and the clear
    // and the sync's fill interleaved: the sync went on writing its entries under
    // the old folder's label, the event wrote the old folder's directories beside
    // them, and the new folder's phase 2b read one of those for a same-named path.
    // Where one granted folder sits inside another, that directory is writable, and
    // the write opens it with "wt", which truncates at open. A drain that outlived
    // its folder is unaffected either way: its one cache read is guarded by the same
    // label (see [processWriteBack]'s late-parent resolution).
    val relativePath = localFile.relativeTo(rootDir).path

    val type = when (event and FileObserver.ALL_EVENTS) {
        FileObserver.MODIFY -> SyncType.MODIFY
        FileObserver.CREATE, FileObserver.MOVED_TO -> SyncType.CREATE
        FileObserver.DELETE, FileObserver.MOVED_FROM -> SyncType.DELETE
        else -> return
    }
    // inotify reports this alongside the event type when the entry is a
    // directory, and for a removal it is the only way to know: nothing of it is
    // left to stat, and a folder may stand at a removed file's name by the time
    // it is heard, as in `rm dist; mv dist.new dist`.
    val isDirectory = (event and IN_ISDIR) != 0 || type != SyncType.DELETE && localFile.isDirectory
    if (target !== session) {
        if (type != SyncType.DELETE && shouldWriteBack(relativePath, isDirectory)) {
            onWriteBackFailed(localFile)
        }
        return
    }

    // Whatever the events told, the device's folder of a name they named is the mirror's in the end ([compareUnsettled]).
    if (isDirectory && (observed || replayed) && shouldWriteBack(relativePath, isDirectory = true)) target.leaveOpen(localFile.absolutePath)

    // The folder that left or arrived, by what the watch that told of it heard: what is watched or stands at its name by
    // now can be one it took the place of or one made there since, and a stop can have cleared the watches.
    val key = if (!isDirectory) null else when (event and FileObserver.ALL_EVENTS) {
        FileObserver.DELETE, FileObserver.MOVED_FROM ->
            departedKey ?: lineKey.takeIf { observed } ?: target.goneBefore[localFile.absolutePath].takeIf { observed }
                ?: watchedDirectoryKeys[localFile.absolutePath]
        FileObserver.MOVED_TO -> if (observed) arrivedAs(localFile, lineKey, target) else directoryKeyOf(localFile)
        // One heard made is none that left, whatever number it was given.
        else -> null
    }
    if (observed && (event and FileObserver.ALL_EVENTS) == FileObserver.DELETE) {
        lineKey?.let { target.tagOf.remove(it.toString()) }?.takeIf { it.isNotEmpty() }?.let { target.goneTags += it }
    }
    // The folder heard made or arriving, read before the device is asked about it below: another can stand at the name
    // once it has answered, and taken for this one, that one was sent as new with what it holds ([SyncJob.madeKey]).
    val madeAs = if (type == SyncType.CREATE && isDirectory) directoryKeyOf(localFile)?.toString() else null
    // Told ahead of this while it waited to be handled, by what found the folder gone from here ([tellUnheard]): that
    // telling has the folder's identity, which this was heard without. Settled as another's, it went as a removal.
    if (observed && isDirectory && key == null && departure != null &&
        (event and FileObserver.ALL_EVENTS) == FileObserver.MOVED_FROM &&
        departuresOf(target).any { it.localPath == localFile.absolutePath && it.departure > departure }
    ) {
        clearDeletePending(localFile.absolutePath, isDirectory = true, rewrite = false)
        return
    }
    // Gone from a folder that had left its name and was at none yet as this was heard, of identity [of]: before that
    // departure was handled, as the first files are that the Explorer unlinks of a folder it deletes. While the folder is
    // held for where it went, or kept on the device, nothing is sent of it: its removal takes it all, and the rename that
    // claims it sends what is gone from it ([sendUnheardRemovals]). Sent ahead, each was gone from a folder then kept on
    // the device for what it holds unread.
    if (of != null && goneFromFolder(event) && (
            departuresOf(target).any { it.directoryKey.toString() == of } ||
                target.leftStanding.keys.any { localFile.absolutePath.startsWith(it + File.separator) }
            )
    ) {
        clearDeletePending(localFile.absolutePath, isDirectory, (lineKey ?: key)?.toString(), rewrite = false)
        return
    }
    if (isDirectory || type != SyncType.DELETE) settleDepartures(localFile, key, rootDir, target, replayed)

    // Renamed onto an empty folder, a folder takes its place and nothing tells of the removal. While that one's own
    // rename to this name is still to be sent, the device has it at the name it left, and kept it there.
    if (isDirectory && key != null && (event and FileObserver.ALL_EVENTS) == FileObserver.MOVED_TO) {
        val path = localFile.absolutePath
        val replaced = listOfNotNull(watchedDirectoryKeys[path], target.goneBefore[path]).firstOrNull { it != key }
        if (replaced != null && replaced != directoryKeyOf(localFile) && target.underway().any {
                it.type == SyncType.RENAME && it.localPath == path && it.lineKey == replaced.toString()
            }
        ) {
            target.goneBefore.remove(path)
            handleMirrorEventImpl(
                FileObserver.DELETE or IN_ISDIR, localFile, rootDir, safTreeUri, target,
                departedKey = replaced, replayed = replayed,
            )
        }
    }

    // A path a queued rename takes the device's folder away from, as `mv repo repo.bak; mkdir repo` leaves the old
    // name. Until that rename runs the device holds the leaving folder there, so what a lookup finds at the path, and
    // what this sync never read or kept there, is that folder's and goes with it. Answered now, a file made in the
    // new folder went into the renamed one on a provider whose ids survive a rename, over a file of the same name
    // there, and a write in the new folder was refused, and a delete there kept, for what the renamed one held. The
    // job asks the device when it runs, behind that rename and the new folder's own create.
    // So too at a name a queued rename puts its folder in the place of what the device holds there ([SyncJob.overHeld]),
    // and at one whose folder was moved out of the mirror, until its delete has run.
    val underway = target.underway()
    val leaving = underway.filter { it.type == SyncType.RENAME }
    // A folder removed, outright or moved out, whose delete is still to be sent: until it is, the device holds that
    // one at the name, and a rename of a folder made there since is looked up when it runs, behind the delete.
    val removing = underway.filter { it.type == SyncType.DELETE && it.isDirectory }
    fun isRemoved(file: File, by: List<SyncJob> = removing) = by.any {
        file.absolutePath == it.localPath || file.absolutePath.startsWith(it.localPath + File.separator)
    }
    val movedOutBefore = removing.filterNot { it.outright }
    fun isVacated(file: File) = isRemoved(file, movedOutBefore) || leaving.any {
        renamesAway(it, file.absolutePath) || it.overHeld &&
            (file.absolutePath == it.localPath || file.absolutePath.startsWith(it.localPath + File.separator))
    }
    val vacated = isVacated(localFile)

    val expectedMove = if (isDirectory) target.normalizedDirectories.remove(localFile.absolutePath) else null
    val normalizedMove = expectedMove != null &&
        (event and FileObserver.ALL_EVENTS) == FileObserver.MOVED_TO &&
        runCatching {
            Files.readAttributes(localFile.toPath(), BasicFileAttributes::class.java,
                LinkOption.NOFOLLOW_LINKS).fileKey()
        }.getOrNull() == expectedMove.second

    // What the line of a departure says, which this thread, behind the one that wrote it, may no longer tell.
    val written = if (type == SyncType.DELETE) (lineKey ?: key)?.toString() else null

    // Removed at a name it was not known to have by then, a folder goes from the one the device has it at. Sent from
    // this one too, the removal took what is here since.
    if (observed && isDirectory && (event and FileObserver.ALL_EVENTS) == FileObserver.DELETE) {
        val left = departuresOf(target).lastOrNull { it.directoryKey == key && it.localPath != localFile.absolutePath }
        if (left != null) {
            settleDepartures(File(left.localPath), null, rootDir, target, replayed)
            clearDeletePending(localFile.absolutePath, isDirectory = true, key = written, rewrite = false)
            return
        }
    }

    // Heard come into a folder that was told of ahead of this as gone from its name, or whose name another has by now
    // with something of its own there, it went on, or along: its departure waits for what tells where. Sent to the name
    // that folder left, the device had one made there again, and what stands there was taken for the one that came. So
    // with one heard come to a name where another was found ahead of this, which came there after it. Not once the
    // watches have ended, which tell it: nothing then comes after this that could send it.
    val into = localFile.parentFile
    if (isWatching && observed && isDirectory && (event and FileObserver.ALL_EVENTS) == FileObserver.MOVED_TO && into != null) {
        val met = watchedDirectoryKeys[into.absolutePath]
        val found = watchedDirectoryKeys[localFile.absolutePath]
        // One gone from its name before it could be watched there takes what came into it along, by the jobs queued.
        val told = met == null && target.goneBefore[into.absolutePath] == null
        // One told to come to another name, and gone from it before it could be watched there, is yet to be told to leave it.
        val elsewhere = met != null && target.goneBefore.any { (path, gone) -> gone == met && path != into.absolutePath }
        if (into != rootDir && (told || elsewhere || met != null && met != directoryKeyOf(into) && !nothingAt(localFile)) ||
            key != null && found != null && found != key && found == directoryKeyOf(localFile)
        ) {
            if (key != null) target.unsentArrivals[localFile.absolutePath] = key
            // The one that stands here can have come with this, after its watch began, which then is of nothing.
            if (found != null && found == directoryKeyOf(localFile)) watchTreeImpl(localFile, rootDir, safTreeUri, target, arrived = true)
            return
        }
    }

    // Read once, before the claim below, so a departure is judged at one moment by both [departureNeverHeard] and the
    // ordinary claim: read between them, a window that closed in between left the folder to neither.
    val now = monotonicClock()

    // The departure this arrival claims, handled first where it never reached the watcher; see [departureNeverHeard].
    if (isDirectory && !replayed && expectedMove == null && (event and FileObserver.ALL_EVENTS) == FileObserver.MOVED_TO) {
        key?.let { departureNeverHeard(localFile, it, rootDir, target, now) }?.let { old ->
            val left = File(rootDir, old)
            // Told of now, it is not again where the folder it was in is found without it ([tellUnheard]).
            target.lastLeft[key] = leftPath(left.absolutePath)
            handleMirrorEventImpl(
                FileObserver.MOVED_FROM or IN_ISDIR, left, rootDir, safTreeUri, target,
                departedKey = key, observed = observed,
            )
            target.claiming.remove(left.absolutePath)
        }
    }

    // A directory arriving or leaving changes what has to be watched. A live departure
    // unwatches unconditionally, since that is a no-op for anything never watched. A
    // file's removal changes nothing: what is watched at its name is a folder made there since.
    //
    // A replayed departure stops only the watch of the folder that left: the watcher has started by then, and a
    // folder made since at the same name, which it watches, went unheard for the rest of the session. A replayed
    // arrival the watcher already watches under its identity, which its start walked, adds nothing, and is not
    // made to wait for the lock a stop holds while it waits for this thread.
    when (type) {
        SyncType.CREATE ->
            if (isDirectory && !shouldSkip(localFile.name, isDir = true) &&
                !(replayed && watchedDirectoryKeys[localFile.absolutePath].let { it != null && it == directoryKeyOf(localFile) })
            ) {
                watchTreeImpl(localFile, rootDir, safTreeUri, target, arrived = true)
                if (key != null && watchedDirectoryKeys[localFile.absolutePath] != key) target.goneBefore[localFile.absolutePath] = key
                // Watched where it went, what is still kept of the watches it left with is of nothing in it by now.
                else if (key != null) endLeavingWatches(key, target)
            }
        SyncType.DELETE -> {
            val moved = key != null && (event and FileObserver.ALL_EVENTS) == FileObserver.MOVED_FROM
            if (isDirectory && key != null && !moved) endLeavingWatches(key, target)
            if (isDirectory && (departedKey == null || watchedDirectoryKeys[localFile.absolutePath] == departedKey)) {
                if (moved) holdLeaving(localFile, key!!, target)
                unwatchTreeImpl(localFile, target, leavingWith = key.takeIf { moved })
            } else if (isDirectory && key != null) {
                // Told to leave the name by this, it is no longer one yet to be: left as one, what came into it at the
                // name it has since was held back for good.
                target.goneBefore.remove(localFile.absolutePath, key)
            }
        }
        else -> Unit
    }

    if (normalizedMove) {
        synchronized(vanishedLock) {
            vanishedDirectories.removeAll { it.localPath == expectedMove!!.first }
            droppedSaves.remove(expectedMove!!.first)
        }
        return
    }

    if (!shouldWriteBack(relativePath, isDirectory)) return

    if (observed && leftToRescan(target, event, localFile, rootDir, isDirectory, key, departure ?: Long.MAX_VALUE)) return

    // One a queued rename already brings here, found ahead of the events that tell of it or queued by the departure
    // handled above, came from nowhere else: the names it was heard to go by meanwhile are none the device has it under,
    // and their lines are done with. Not where a later one, its folder past asking, takes it from this name again, nor
    // where what stands here only has the number of the folder that one brings, which went on and gave it up.
    if (type == SyncType.CREATE && key != null &&
        target.underway().lastOrNull {
            it.type == SyncType.RENAME &&
                (it.lineKey == key.toString() || it.lineKey == null && it.previousPath == localFile.absolutePath)
        }?.takeIf { it.folderTag.isEmpty() || directoryKeyOf(localFile) != key || folderTags.read(localFile) == it.folderTag }
            ?.localPath == localFile.absolutePath && deviceNameOf(localFile, rootDir, target).let { it == null || it == localFile }
    ) {
        dropVanished { it.owner === target && it.directoryKey == key }.forEach {
            if (!target.takesFrom(it.localPath, key)) clearDeletePending(it.localPath, isDirectory = true, key = it.lineKey, rewrite = false)
        }
        return
    }

    if (type == SyncType.DELETE) {
        clearRefusalNotice(localFile, isDirectory)
    }

    // Placed here rather than in the write-back branches: this covers CREATE,
    // MODIFY and the arriving half of a move in one statement, and stops the job
    // being queued at all.
    //
    // A delete is excluded and handled below instead, and the exclusion is the
    // whole of why the type is read here at all. Both refusals are correct and
    // they are correct for opposite reasons: a refused write leaves the edit
    // inside the app, a refused delete leaves the document on the device and
    // nowhere else. Answering for a delete here said the first sentence about
    // the second situation, sending the user into the app after a file the app
    // had never held, and spent that path's one refusal notice on it, so the
    // save that came afterwards, the one that really did stay inside the app,
    // was silent for the rest of the session.
    //
    // The provider is asked rather than trusted from the set alone, because
    // the set is a memory of what this sync could not read and the document
    // may have been deleted on the device since. When it has, the local file
    // is an ordinary new file and uploads normally. The binder walk costs
    // something only for paths in the set, which is normally empty.
    //
    // The set is therefore tested twice, here and inside the predicate, and the
    // outer one is not a duplicate: it is what keeps [providerHoldsDocument] off
    // the common path. [createOneInSaf] needs no such guard, because there the
    // provider's answer is already in hand.
    if (type != SyncType.DELETE && !vacated &&
        holdsUnread(localFile.absolutePath, isDirectory) &&
        writeWouldReplaceUnreadDocument(
            localFile.absolutePath,
            providerHoldsDocumentImpl(safTreeUri, relativePath),
        )
    ) {
        refuseUnreadDocument(localFile, relativePath)
        return
    }

    // A directory that moved away is one half of a rename, and the device holds the
    // only complete copy of it. Android does not expose inotify's cookie, so the
    // MOVED_FROM and the MOVED_TO cannot be paired by the kernel's own identifier and
    // this half arrives as a plain delete, which on a directory document is
    // `deleteDocument` taking everything beneath it on the device. What the other half
    // gives back is the mirror's copy, and the mirror is not all of it:
    // [createChildrenInSaf] stops at [MAX_UPLOAD_ENTRIES], and the mirror never held
    // the `.git` or `node_modules` that [SKIP_DIRECTORIES] kept out of it, so those go
    // and never return. Renaming a folder of 3000 files therefore left 1000 of them
    // nowhere but the mirror, which is reclaimed as soon as the folder's permission
    // lapses.
    //
    // So the delete is never propagated, it is held instead, for the MOVED_TO that a
    // rename sends a moment later. That one renames the device's *own* document into
    // the new name, which carries the subtree the mirror could not because the
    // provider moves it in place, and leaves nothing under the old name.
    //
    // When nothing claims it within the window it was not half of a rename: it is the
    // delete it looks like, and [expireVanished] sends it as one, as an outright DELETE
    // of the directory, through the guards below and those of the drain. Left on the
    // device, the copy was durable, not merely untidy: reopening the folder copied it
    // back down, so the old name reappeared in the editor, and the Explorer's own
    // Delete is exactly this case: measured on an API 37 emulator, the workbench
    // deletes a folder by renaming it into its temporary directory first, so what
    // arrives here is this MOVED_FROM and the pair never comes. An outright DELETE
    // for a directory comes from a real unlink, `rm -r` in the terminal, `git clean`,
    // a build script, and is acted on below unless the directory holds documents
    // this sync never read.
    if (isDirectory && (event and FileObserver.ALL_EVENTS) == FileObserver.MOVED_FROM) {
        // A name it only went through, where it was found at another ahead of this, and the device has it there, or will
        // by what is queued. It can have gone on from there since, which is told of behind this.
        val at = if (observed && key != null) {
            watchedDirectoryKeys.keys.map(::File).firstOrNull { it != localFile && watchedDirectoryKeys[it.path] == key }
        } else null
        val folder = at?.takeIf { directoryKeyOf(it) == key } ?: at?.let { directoriesWith(rootDir, setOf(key!!))[key] }
        if (folder != null && deviceNameOf(folder, rootDir, target) == at) {
            if (!target.takesFrom(localFile.absolutePath, checkNotNull(key))) {
                clearDeletePending(localFile.absolutePath, isDirectory = true, key = written, rewrite = false)
            }
            return
        }
        // A name it only went through, whose arrival there no watch heard, or was not sent: the device has it at the one
        // it left before, which the arrival that follows is to claim. Claimed from this one, the folder was made again
        // from the mirror. Not asked of a departure told again for its arrival ([departureNeverHeard]), which has no
        // number yet.
        val unsent = observed && key != null && target.unsentArrivals.remove(localFile.absolutePath, key)
        val before = if (observed && departure != null && key != null && !target.heardStand(key, localFile, departure)) {
            departuresOf(target).lastOrNull { it.directoryKey == key }
        } else null
        if (unsent || before != null && whereMoved(rootDir, before, checkNotNull(key), closing = false) != null) {
            clearDeletePending(localFile.absolutePath, isDirectory = true, key = written, rewrite = false)
            return
        }
        dropVanished(expired = true) { now - it.atMillis > RENAME_PAIR_WINDOW_MS }
        // It leaves a name once: one it is said to have left there by before was another's, whose place it had taken.
        if (key != null) dropVanished { it.owner === target && it.directoryKey == key && it.localPath == localFile.absolutePath }.forEach {
            clearDeletePending(it.localPath, isDirectory = true, key = it.lineKey, rewrite = false)
        }
        // One no watch told of, as a rescan's, is numbered now.
        val number = departure ?: leftPath(localFile.absolutePath)
        synchronized(vanishedLock) {
            vanishedDirectories.add(
                VanishedDirectory(
                    relativePath, now, localFile.absolutePath, key, recordedAt, safTreeUri, target, number, written,
                )
            )
            // The move landed on disk before this event, and the write-back thread may have dropped
            // a save of a file inside the directory in between, with nothing yet to note it with.
            val prefix = localFile.absolutePath + File.separator
            val early = target.recentDrops.filter { it.first.startsWith(prefix) }
            target.recentDrops.removeAll(early.toSet())
            val recent = early.filter { now - it.second <= RENAME_PAIR_WINDOW_MS }.map { it.first }
            if (recent.isNotEmpty()) droppedSaves.getOrPut(localFile.absolutePath) { ArrayList() } += recent
        }
        Logger.i(
            tag,
            "Directory moved away; keeping the device copy of $relativePath until a " +
                "rename claims it"
        )
        // It went into a folder whose watch began with it there already, so nothing else tells where it is. Back at this
        // name, it waits: what others did here meanwhile is still to be handled.
        if (observed && key != null && watchedDirectoryKeys.any { (path, it) -> it == key && path != localFile.absolutePath }) {
            val entry = departuresOf(target).lastOrNull { it.directoryKey == key } ?: return
            val arrival = whereMoved(rootDir, entry, key, closing = false)?.takeIf { it != localFile } ?: return
            if (!target.heardArrive(key, arrival, entry.departure) && isOpenTo(key, arrival, rootDir, target)) {
                sendMoved(entry, arrival, rootDir, safTreeUri)
            }
        }
        return
    }

    // A folder removed is not the one the device has at the name, by the record, where that one stands here now...
    if (type == SyncType.DELETE && isDirectory && localFile.isDirectory &&
        folderTagProves(recordedFolders(rootDir), relativePath, localFile)
    ) {
        clearDeletePending(localFile.absolutePath, isDirectory = true, key = written, rewrite = false)
        return
    }
    // ... nor where the mirror still has it at another: that one is renamed, not removed.
    if (type == SyncType.DELETE && isDirectory && !vacated &&
        holdsOneKept(target, rootDir, relativePath, recordedFolders(rootDir).orEmpty())
    ) {
        target.foundOpen(localFile.absolutePath)
        return
    }

    // A delete the device holds the only copy of, at either level.
    //
    // On a directory document `deleteDocument` takes everything beneath it on the
    // device, and the mirror is not all of it: a child skipped for size, or one
    // whose copy failed, was never in the mirror, so the editor showed the
    // directory without it, the user deleted what they could see, and the device
    // lost a 60 MB archive nothing on screen had mentioned. A file arrives here for
    // the same reason one step down: what the user deleted in the editor was a
    // mirror entry that was never the document, and the document on the device is
    // the only copy of itself.
    //
    // Matched by prefix and by its own path for a directory, since a directory
    // holds what is under it and [unfetched] carries a file for each document this
    // sync did not read plus the directory itself where it read none of them, and
    // by its own path or an unread ancestor for a file. The separator keeps
    // `docs` from matching `docs2` and `notes.md.bak` from matching `notes.md`.
    //
    // Below the MOVED_FROM hold rather than above it, deliberately. A directory
    // with unread children is renamed by the same event pair as any other, and
    // the hold is what turns the pair into one provider move, which is the one
    // path that carries those children to the new name. Refusing the MOVED_FROM
    // would have left the pair unclaimed: the new name created from the mirror
    // without them, the old one standing on the device with them. Only an
    // outright DELETE therefore reaches here as a directory. A file has no pair to
    // protect, so both halves of its delete, the unlink and the move away, reach
    // this and are kept the same way.
    //
    // The provider is asked for the reason the write guard asks it: the set is a
    // memory, and the document may have been deleted on the device since, in
    // which case there is nothing left to keep. Only a provider that positively
    // answers "gone" lets the delete through. An unavailable or partial listing
    // therefore keeps the document, as the write guard keeps an unread document. One scan of a set that is normally
    // empty, on the observer thread; the binder walk is paid only on a match.
    if (type == SyncType.DELETE && !vacated) {
        // What a queued rename carries out of the folder is not the folder's to keep, as `mv p/a q; rm -r p` leaves it:
        // counted, the delete was refused for a `.git` already on its way to `q`, and the device kept `p`. The drain asks
        // again once the rename has run ([keepsDeviceDocument]), so a rename the device refuses still keeps the folder.
        val stays = { path: String -> !isVacated(File(path)) }
        val unread = holdsUnread(localFile.absolutePath, isDirectory, stays)
        if ((unread || isDirectory && holdsKept(localFile.absolutePath, stays)) &&
            providerHoldsImpl(safTreeUri, relativePath) != false
        ) {
            keepUnread(localFile, relativePath, isDirectory, changed = !unread)
            if (isDirectory) {
                val outright = !movedOut && (event and FileObserver.ALL_EVENTS) == FileObserver.DELETE
                target.leaveStanding(localFile.absolutePath, written.takeUnless { outright }, renamePending = false)
            }
            // Declined on purpose, as the drain declines ([keepsDeviceDocument]), so done with: left in the journal, every
            // later open offered it again and said so again. A folder's line stays as kept ([keepDeletePending]), before
            // the mark says it is done, as the drain does. Appended only, as everything on the watcher's thread.
            if (isDirectory) keepDeletePending(localFile.absolutePath, written)
            if (markDone(target, localFile.absolutePath) && !isDirectory) {
                clearDeletePending(localFile.absolutePath, isDirectory, written, rewrite = false)
            }
            return
        }
    }

    // Resolve the SAF URI for this file via its relative path, except where
    // nothing reads it. A file arriving as CREATE (which is also where a file's
    // MOVED_TO lands) is the one shape with no reader: the claim gate below is
    // reached only by a directory, and [processWriteBack]'s CREATE arm takes the
    // parent and the tree and never the document. Resolving anyway is not free and
    // is paid on the worst thread for it: a name the mirror has just gained misses
    // [docIdCache] by construction, so every one of them walked the provider a
    // query per path segment, each query a full linear scan of that directory's
    // cursor, inline on FileObserver's single process-wide ObserverThread, which is
    // also the thread that has to keep up with every inotify event for the whole
    // mirror. A `git checkout` adding two thousand files paid it two thousand
    // times for an answer nothing looked at, while the events behind it queued.
    // [createOneInSaf] asks the provider for the same child again on the path that
    // does need the answer, so nothing here is lost by not asking early.
    //
    // Nor for a replayed path under a folder whose rename the replay has queued: the device holds it, if at all,
    // under the old name until that rename runs, so the lookup is not answered, and a miss is not remembered. Each
    // file of a folder renamed while the open ran cost two provider walks, on the write-back thread, while every
    // live save waited behind the replay. The job looks its folder up when it runs ([createInQueuedParent],
    // [resolvedAtRun]). Asked only on a miss for the folder, so a path whose folder the device holds pays nothing.
    val parentPath = File(relativePath).parent ?: ""
    val underQueuedRename = replayed && cachedDocId(safTreeUri, parentPath) == null &&
        renameQueuedOver(target, localFile)
    val safDocUri =
        if (type == SyncType.CREATE && !isDirectory || underQueuedRename || vacated) null
        else resolveDocumentUriImpl(safTreeUri, relativePath, access)
    val safParentUri =
        if (underQueuedRename || vacated && isVacated(localFile.parentFile)) null
        else resolveDocumentUriImpl(safTreeUri, parentPath, access)

    // The other half. What the device holds under the new name, as far as a lookup
    // says, does not refuse the claim: the rename's job asks again when it runs,
    // behind whatever removes or renames it away ([resolvedAtRun]). By then a
    // removed file is gone, as in `rm dist; mv dist.new dist`; a folder there takes
    // the rename where it gives way ([removeGivingWay]), as the mirror's folder
    // there, which rename(2) replaces only where it is empty, is gone; and anything
    // else leaves the name to be made from the mirror, since `renameDocument` handed
    // a held name invents "util (1)". A swap, `mv dist dist.old; mv dist.new dist`,
    // arrives while the first rename is still queued and the device still answers
    // for `dist` with the folder that rename takes away, so the name is not looked
    // up at all ([vacated]). Refused here, the folder was made again from the mirror
    // without what it held unread. A name the device holds, which the cache alone
    // may answer for after the document went, is claimed by identity only.
    var overHeld = false
    val claim =
        if (isDirectory && (event and FileObserver.ALL_EVENTS) == FileObserver.MOVED_TO && hasVanishedCandidate(now)) {
            val held = safDocUri != null && providerHoldsDocumentImpl(safTreeUri, relativePath)
            // Or will, where the job of a folder that had this name, or of one above it, is being sent: that one makes
            // what it finds in the mirror, which has this folder by now. The rename went to a name already taken.
            overHeld = held || underway.any {
                it.type != SyncType.DELETE && it.isDirectory &&
                    (localFile.absolutePath + File.separator).startsWith(it.localPath + File.separator)
            }
            claimVanishedDirectory(relativePath, now, target, key, recordedAt, byIdentity = held)
        } else null
    val renamedFrom = claim?.relativePath
    // Gone from here before it could be asked, the folder that came is the one it was taken for.
    if (key == null && claim?.key != null) {
        target.goneBefore[localFile.absolutePath] = claim.key
    }
    // A rename heard whole, the folder that arrived the one that left: written down for an open that finds it unsent.
    // Not once a folder has left that name since, whose line stands there now: said of that one, it sent it here.
    if (claim?.sameIdentity == true && !leftSince(File(rootDir, claim.relativePath).absolutePath, claim.departure)) {
        noteMoved(File(rootDir, claim.relativePath), localFile, checkNotNull(key))
    }
    // The upload records follow the directory, and the claim is the only point that
    // can move them: it is the one place holding both names. The job carries only
    // the old base name, and a RENAME job can be superseded by a newer one, cleared
    // by a stop, or never run at all, while this has to be true from the instant the
    // disk changed.
    //
    // Nothing here is conditioned on what the device does. A line records that the
    // MIRROR holds an edit the device never received, so a provider that refuses the
    // rename, or an old name that resolves to no document, changes nothing about
    // where those files now are. Left behind, the line names a path that no longer
    // exists: the next sync cannot consume it (its repair branch needs the file to
    // be there), so it copies the device's own truncated upload over the mirror's
    // only complete copy, and until then it refuses the removal the user asked for.
    //
    // Only a claimed pair, because only a claimed pair re-uploads nothing. An
    // unclaimed one falls back to createInSaf, which writes every child out again
    // and brackets each write with the journal itself.
    //
    // This is also one of the two places where a wrong claim can cost bytes rather
    // than placement, because these lines land under the ARRIVING directory's paths
    // and the next sync's repair acts on whatever real file it finds there. What
    // keeps a claim from being wrong, and where it still can be, is in [renameSourceFor].
    //
    // This runs on the observer thread while write-backs run on their own, so a save
    // can be streaming out of the directory that is moving. Its claim travels with
    // the lines, which is why [UploadClaim] carries a path rather than being found by
    // one: a writer that released the name it opened with would leave the moved line
    // standing for a write that landed.
    if (renamedFrom != null) {
        withCurrentMemory(access) {
            renameUploadsUnder(File(rootDir, renamedFrom), localFile)
        }
    }
    // Resolved after the claim rather than when the directory vanished, so that the
    // provider is only asked on the events that turn out to be renames. A source
    // at a name a queued rename takes the device's folder away from is a folder made there
    // since, which the device holds only once its own create has run: looked up, the
    // rename carried the leaving folder on to the new name.
    // Nor at a name a removal still to be sent takes its folder from: looked up, the rename carried that one on, and
    // took the ids the delete needs for what is under it.
    // Nor at a name where the device was given another's folder, from the mirror, once this one had left it: looked
    // up, the rename carried that one on, with the ids its own rename needs to take it out of the way ([holdsAnothers]).
    val renamedFromUri = renamedFrom?.takeUnless {
        isVacated(File(rootDir, it)) || isRemoved(File(rootDir, it)) ||
            target.aheadCopies.containsKey(File(rootDir, it).absolutePath) &&
            holdsAnothers(target, recordedFolders(rootDir), rootDir, it, claim?.lineKey)
    }?.let { resolveDocumentUriImpl(safTreeUri, it, access) }
    val knownBelow = if (renamedFrom != null && renamedFromUri != null) {
        withCurrentMemory(access) { forgetCachedSubtree(safTreeUri, renamedFrom, target) }.orEmpty()
    } else emptyList()

    // Only for a pair that crosses directories, and resolved from where the document
    // actually is rather than from the destination: `moveDocument` refuses a source
    // parent the document is not in. Resolving it unconditionally would ask the
    // provider on every ordinary rename for a value nothing would read.
    val crossesDirectories = renamedFrom != null && renamedFromUri != null &&
        parentPathOf(renamedFrom) != parentPathOf(relativePath)
    val sourceParentUri =
        if (crossesDirectories) {
            resolveDocumentUriImpl(safTreeUri, parentPathOf(renamedFrom!!), access)
        } else {
            null
        }

    // Where the device does not hold the source, or did not answer for the folder it is in, the job looks both up again
    // when it runs, and makes the folder from the mirror where there is still nothing to rename ([resolvedAtRun]). What is
    // on its way to the device by now can put the source there first: a rename of it or of a folder above it, as in
    // `mv a b; mv b c`, its own create, or a folder that goes into it, which makes it ([folderToGoInto]), as in
    // `mkdir sub; mv old sub/mid; mv sub sub2`. Decided here, the new name was made from the mirror, without what the
    // mirror never held, beside the folder the device was given under the old one.
    val lookedUpAtRun = renamedFrom != null && (renamedFromUri == null || crossesDirectories && sourceParentUri == null)

    // Asked before the offer, never after. A session that has stopped being polled
    // never starts again, so an answer taken here cannot go stale in the two
    // instructions that follow, while the other order would report a job the drain
    // had already taken as lost. Still offered: the queue is the honest record of
    // what was asked for, and the mirror keeps the file either way. What is missing
    // is the user knowing, and that is what this says, in the log and in a notice.
    if (target.abandoned) {
        Logger.w(
            tag,
            "Write-back of $relativePath arrived after the drain ended; the save is " +
                "in the mirror only until the folder is opened again",
        )
        // Told as the stop tells of what it clears: the editor shows the file as saved. Not for
        // a delete, which leaves the device holding the document rather than the app.
        if (type != SyncType.DELETE) announceLost(localFile)
    }

    // The saves the write-back thread dropped for this directory are added by the rename's job when it
    // runs, because that thread can still take one between here and there.
    val renamedSaves = if (renamedFrom != null) {
        val prefix = File(rootDir, renamedFrom).absolutePath + File.separator
        target.pending().filter {
            (it.type == SyncType.MODIFY || it.type == SyncType.CREATE) && it.localPath.startsWith(prefix)
        }.map { relativePath + "/" + it.localPath.removePrefix(prefix) }.distinct()
    } else emptyList()
    target.offer(
        SyncJob(
            type = if (renamedFrom != null) SyncType.RENAME else type,
            localPath = localFile.absolutePath,
            safDocUri = if (renamedFrom != null) renamedFromUri else safDocUri,
            safParentUri = safParentUri,
            safTreeUri = safTreeUri,
            timestamp = now,
            safSourceParentUri = sourceParentUri,
            previousName = renamedFrom?.let { File(it).name },
            relativePath = relativePath,
            isDirectory = isDirectory,
            mirrorRoot = rootDir,
            generation = access.generation,
            renamedSaves = renamedSaves,
            previousPath = renamedFrom?.let { File(rootDir, it).absolutePath },
            folderTag = if (renamedFrom != null && directoryKeyOf(localFile) == key) folderTags.read(localFile) else "",
            guessed = claim != null && (!claim.sameIdentity || directoryKeyOf(localFile) != key && !target.wasReadAt(localFile, key)),
            heardIn = heardIn?.toString(),
            departure = claim?.departure ?: Long.MAX_VALUE,
            // For one moved here from elsewhere, which it is: a folder left standing at the name can be back.
            lineKey = if (claim != null) claim.lineKey else written ?: key?.toString(),
            madeKey = madeAs.takeIf { renamedFrom == null },
            outright = type == SyncType.DELETE && isDirectory && !movedOut &&
                (event and FileObserver.ALL_EVENTS) == FileObserver.DELETE,
            knownBelow = knownBelow,
            // A delete that named nothing: the device can have it by the time this runs, under this name once a queued
            // rename has run, or one that goes into it ([folderToGoInto]), or made by the job being sent, as `f.tmp` in
            // `echo > f.tmp; mv f.tmp f`, which was left there empty. And a rename whose source the device did not have,
            // or onto a name a queued rename takes the device's folder away from, or that the device holds.
            resolveAtRun = lookedUpAtRun || renamedFrom != null && (vacated || overHeld) ||
                type == SyncType.DELETE && safDocUri == null,
            overHeld = renamedFrom != null && overHeld,
        ),
        live = !replayed,
    )
    if (renamedFrom != null) target.claiming.remove(File(rootDir, renamedFrom).absolutePath)
}


/**
 * Whether a rename of [file], or of a folder above it, is queued or being sent and has not landed, so the device
 * holds what [file] names, if anything, under another name until it has; see [SyncJob.resolveAtRun]. The one being
 * sent counts: seen while it is on its way to the device, the next rename found no source there and made the
 * folder again under its new name.
 */
internal fun SafSyncEngine.renameQueuedOver(session: WatchSession, file: File): Boolean {
    val path = file.absolutePath
    return session.underway().any {
        it.type == SyncType.RENAME && (path == it.localPath || path.startsWith(it.localPath + File.separator))
    }
}


/** Whether [job] renames [path], or a folder above it, away to another name. */
internal fun SafSyncEngine.renamesAway(job: SyncJob, path: String): Boolean {
    val from = job.previousPath ?: return false
    return job.type == SyncType.RENAME && (path == from || path.startsWith(from + File.separator))
}


/**
 * Whether [path] is a document this sync never read or, for a directory, holds one at
 * any depth: what [handleMirrorEvent]'s delete guard asks, and [keepsDeviceDocument]
 * again where the delete happens.
 *
 * A directory is matched by its own path as well as by prefix. It is recorded by its
 * own mirror path when this sync did not read what is under it, either because the name
 * is skipped or because enumerating it failed. Files under unread directories are held
 * too. The prefix test for descendants alone cannot match
 * that entry: `below` carries a trailing separator the entry does not have. Deleting the
 * directory itself is exactly the case those entries exist to refuse. Both guards ask
 * [holdsKept] of a directory too. What is under the directory counts only where [stays].
 */
internal fun SafSyncEngine.holdsUnread(path: String, isDirectory: Boolean, stays: (String) -> Boolean = { true }): Boolean {
    if (writeWouldReplaceUnreadDocument(path, true)) return true
    if (!isDirectory) return false
    val below = path + File.separator
    return unfetched.any { it.startsWith(below) && stays(it) }
}


/**
 * Whether the directory [path] holds a file whose delete [keepsDeviceDocument] declined
 * ([keptOnDevice]), which deleting the directory would take with it, where [stays]. Its own
 * question rather than part of [holdsUnread], because the notice says a different thing for it.
 */
internal fun SafSyncEngine.holdsKept(path: String, stays: (String) -> Boolean = { true }): Boolean {
    val below = path + File.separator
    return keptOnDevice.any { it.startsWith(below) && stays(it) }
}


/**
 * Notes a save, a create or a held save dropped for a file that is not at its path, if a directory
 * that left the mirror held it, or a rename has claimed that directory and its job has not run yet,
 * and otherwise for a moment in [WatchSession.recentDrops], for the MOVED_FROM of a directory whose
 * move has landed and has not been reported yet.
 */
internal fun SafSyncEngine.rememberDroppedSave(session: WatchSession, absolutePath: String) {
    val now = monotonicClock()
    synchronized(vanishedLock) {
        var noted = false
        for (entry in vanishedDirectories) {
            if (absolutePath.startsWith(entry.localPath + File.separator)) {
                droppedSaves.getOrPut(entry.localPath) { ArrayList() } += absolutePath
                noted = true
            }
        }
        for ((directory, saves) in session.claimedDrops) {
            if (absolutePath.startsWith(directory + File.separator)) {
                saves += absolutePath
                noted = true
            }
        }
        session.recentDrops.removeAll { now - it.second > RENAME_PAIR_WINDOW_MS }
        if (!noted) session.recentDrops += absolutePath to now
    }
}


/** The saves dropped for files under the claimed [directory], which leave the session. */
internal fun SafSyncEngine.takeClaimedDrops(session: WatchSession, directory: String): List<String> =
    synchronized(vanishedLock) { session.claimedDrops.remove(directory).orEmpty() }


/**
 * Takes the vanished directory a MOVED_TO on [newRelativePath] may be the other half
 * of, or null when none of them can be claimed, and answers it with whether the arrival has its identity. A claimed
 * entry is consumed, and the saves noted for it pass to [session] in the same step, so a save the write-back thread
 * drops at any later moment is noted too.
 */
internal fun SafSyncEngine.claimVanishedDirectory(
    newRelativePath: String, now: Long, session: WatchSession, arrivingKey: Any?, arrivingAt: Long? = null,
    byIdentity: Boolean = false,
): ClaimedDeparture? =
    synchronized(vanishedLock) {
        val claimable = claimableAt(now)
        val source = renameSourceFor(claimable, newRelativePath, now, arrivingKey, arrivingAt) ?: return@synchronized null
        val claimed = claimable.filter { it.relativePath == source }
        if (byIdentity && (arrivingKey == null || claimed.none { it.directoryKey == arrivingKey })) return@synchronized null
        for (entry in claimed) {
            session.claimedDrops.getOrPut(entry.localPath) { ArrayList() } += droppedSaves.remove(entry.localPath).orEmpty()
        }
        claimed.mapTo(session.claiming) { it.localPath }
        claimed.forEach(::takeDeparture)
        val same = arrivingKey != null && claimed.any { it.directoryKey == arrivingKey }
        val latest = claimed.maxBy { it.departure }
        // The line [noteMoved] writes the rename on carries the arrival's identity.
        val lineKey = if (same) arrivingKey.toString() else latest.lineKey ?: latest.directoryKey?.toString()
        ClaimedDeparture(source, same, latest.departure, lineKey, latest.directoryKey)
    }
