package com.vscodroid.storage

import android.os.FileObserver
import com.vscodroid.util.Logger
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong

/**
 * Tells when the kernel may have dropped file events meant for this process.
 *
 * Every [FileObserver] of a process reads one inotify queue, which holds a fixed number of events: 16384 by the
 * kernel's default, a number an app cannot read (`/proc/sys/fs/inotify` answers Permission denied, measured on API
 * 29). Once the queue is full the kernel drops what comes next and queues a single overflow event, which names no
 * watch, so `FileObserver` hands it to no observer. A burst of changes in a device folder's copy lost some of its
 * events in silence: three programs renaming files 200,000 times in two seconds while another folder opened left three
 * of four deleted files on the device, and the next open copied them back.
 *
 * So the queue is measured instead. After every [PROBE_EVERY] events delivered, and whenever a [fence] is asked for, a
 * file is made in [dir], whose watch hears it behind every event queued before it. A probe that never arrives was
 * dropped by a full queue; one that arrives behind [SUSPECT_DEPTH] or more events was queued so deep that the queue may
 * have filled meanwhile. Either is taken as a loss: [epoch] moves and [onLoss] runs. When the queue drops an event it
 * holds every event queued before it, so the first probe written after the drop, within [PROBE_EVERY] deliveries,
 * arrives behind nearly a full queue or not at all: no loss goes unseen while the queue holds more than [SUSPECT_DEPTH]
 * plus [PROBE_EVERY] events. What this probe does not count, the projects folder's observer, which hears little, and an
 * engine of a screen that is closing, which hears only what was queued before its watches stopped, has the rest of
 * the queue.
 */
internal class EventQueueProbe(
    private val dir: File,
    private val watchFactory: (dir: File, deliver: (event: Int, name: String?) -> Unit) -> OpenWatch,
    private val onLoss: () -> Unit,
) {
    private class Probe(val name: String, val deliveredAtWrite: Long, val onArrive: (() -> Unit)?)

    private val lock = Any()

    /** Events delivered to a watch of this process, the probes' own included. Guarded by [lock]. */
    private var delivered = 0L

    /** The next probe's name, never given twice, so a probe left by an earlier watch is never taken for a later one. */
    private var next = 0L

    /** The probes written that have not arrived, in the order written, which is the order they arrive in. */
    private val outstanding = ArrayDeque<Probe>()
    private var watch: OpenWatch? = null
    private var stopped = false
    private val losses = AtomicLong()

    /** How many losses have been seen: what a recording compares with the number it began with. */
    val epoch: Long get() = losses.get()

    /** One event delivered to a watch of this process; called on the observer thread. */
    fun delivered() {
        if (synchronized(lock) { !stopped && ++delivered % PROBE_EVERY == 0L }) write(null)
    }

    /**
     * Runs [onArrive] once every event queued before this call has been delivered, or once the queue is known to have
     * dropped the probe that would have said so, with [epoch] already moved for every loss seen up to then. Runs on the
     * observer thread, or on this one where no probe can be written: what it does must not wait.
     */
    fun fence(onArrive: () -> Unit) = write(onArrive)

    /** Stops the watch for good. A fence still on its way runs at once, as one whose events may have been lost. */
    fun stop() {
        val ready = synchronized(lock) {
            stopped = true
            watch?.let { runCatching { it.stop() } }
            watch = null
            outstanding.mapNotNull { it.onArrive }.also {
                outstanding.clear()
                dir.deleteRecursively()
            }
        }
        if (ready.isNotEmpty()) loss()
        ready.forEach { it() }
    }

    private fun write(onArrive: (() -> Unit)?) {
        val ready = ArrayList<() -> Unit>()
        var lost = false
        synchronized(lock) {
            if (stopped) {
                onArrive?.let(ready::add)
            } else {
                // More on their way than a full queue holds: the watch no longer hears the folder, which was deleted.
                if (watch == null || outstanding.size >= MAX_OUTSTANDING) lost = start(ready)
                val probe = Probe("${next++}", delivered, onArrive)
                try {
                    if (!File(dir, probe.name).createNewFile()) throw IOException("${probe.name} is there already")
                    outstanding.addLast(probe)
                } catch (e: IOException) {
                    // Nothing can measure the queue until a write succeeds: taken as a loss, and started again then.
                    Logger.w(TAG, "Could not measure the queue of file events: ${e.message}")
                    lost = true
                    onArrive?.let(ready::add)
                    watch?.let { runCatching { it.stop() } }
                    watch = null
                }
            }
        }
        if (lost) loss()
        ready.forEach { it() }
    }

    /**
     * Starts the watch of [dir], with nothing in it; probes of an earlier watch go into [ready] as dropped. Answers
     * whether there was one, which a start after the first only replaces when it no longer hears. Under [lock].
     */
    private fun start(ready: MutableList<() -> Unit>): Boolean {
        val replaced = watch != null || outstanding.isNotEmpty()
        watch?.let { runCatching { it.stop() } }
        watch = null
        outstanding.forEach { probe -> probe.onArrive?.let(ready::add) }
        outstanding.clear()
        dir.deleteRecursively()
        dir.mkdirs()
        watch = watchFactory(dir) { event, name ->
            if ((event and FileObserver.CREATE) != 0 && name != null) arrived(name)
        }.also { it.start() }
        return replaced
    }

    private fun arrived(name: String) {
        val ready = ArrayList<() -> Unit>()
        var lost = false
        synchronized(lock) {
            val at = outstanding.indexOfFirst { it.name == name }
            if (at < 0) return
            File(dir, name).delete()
            // Written before it and not arrived: the queue was full when each was written.
            repeat(at) {
                outstanding.removeFirst().onArrive?.let(ready::add)
                lost = true
            }
            val probe = outstanding.removeFirst()
            if (delivered - probe.deliveredAtWrite >= SUSPECT_DEPTH) lost = true
            probe.onArrive?.let(ready::add)
        }
        if (lost) loss()
        ready.forEach { it() }
    }

    private fun loss() {
        losses.incrementAndGet()
        onLoss()
    }

    companion object {
        private const val TAG = "EventQueueProbe"

        /** Events delivered between two probes. */
        internal const val PROBE_EVERY = 256L

        /** Events ahead of a probe from which the queue may have filled: a quarter of the kernel's default 16384. */
        internal const val SUSPECT_DEPTH = 4096L

        /** Probes on their way past which the watch is taken as deaf: twice what the default queue can hold. */
        internal const val MAX_OUTSTANDING = 128
    }
}
