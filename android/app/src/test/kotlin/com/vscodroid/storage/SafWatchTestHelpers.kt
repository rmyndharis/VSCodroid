package com.vscodroid.storage

import android.net.Uri
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertTrue
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.LockSupport

/**
 * Shared polling and watcher-settling helpers for SAF sync tests.
 *
 * Deadlines live here as single constants so adjusting for a loaded runner
 * changes one place instead of being bumped individually across test classes.
 */
internal object SafWatchTestTimeouts {
    const val AWAIT_CONDITION_MS: Long = 5_000L
    const val AWAIT_POLL_MS: Long = 10L
    const val DISPATCH_TIMEOUT_SECONDS: Long = 10L
}

/** Polls [condition] until it holds or [timeoutMs] elapses. */
internal fun awaitTrue(
    timeoutMs: Long = SafWatchTestTimeouts.AWAIT_CONDITION_MS,
    condition: () -> Boolean,
): Boolean {
    val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
    while (System.nanoTime() < deadline) {
        if (condition()) return true
        Thread.sleep(SafWatchTestTimeouts.AWAIT_POLL_MS)
    }
    return condition()
}

/**
 * The thread that sent what the open recorded is past it and in its loop. It asks
 * for the rescan after the replay and before the loop, so one that is in its loop
 * has asked for every rescan the open needs.
 */
internal fun SafSyncEngine.replayOver(): Boolean =
    !session.rescanWaitsForReplay &&
        session.worker?.stackTrace?.any { it.methodName.startsWith("runWriteBackLoop") } == true

/** Waits until the watcher's thread has handled what was told. */
internal fun SafSyncEngine.dispatched() {
    val handled = CountDownLatch(1)
    session.dispatchObserverEvent(observerQueueCapacity) { handled.countDown() }
    assertTrue(
        handled.await(SafWatchTestTimeouts.DISPATCH_TIMEOUT_SECONDS, TimeUnit.SECONDS),
        "precondition: what was told was never handled",
    )
}

/**
 * The process this engine stands for ends: what it was told is handled, a comparison it had begun is over, and none begins any
 * more. One that went on finished lines of the journal while the next process carried them to another name.
 */
internal fun SafSyncEngine.ends() {
    do {
        // As where a comparison is asked for already: the worker asks for none then. One on its way takes it back as it begins.
        session.overflowPending.set(true)
        dispatched()
    } while (!session.overflowPending.get())
}

/**
 * [engine] opens [mirror] as the next process does. The engine that stands for the process before can be at a last job still,
 * which a process that ended is not: an open refused for that, which has touched nothing, is tried again.
 */
internal fun opensNext(engine: SafSyncEngine, treeUri: Uri, mirror: File, recordChanges: Boolean = true) = assertTrue(
    awaitTrue {
        try {
            runBlocking { engine.initialSync(treeUri, mirror, recordChanges) { _, _ -> } }
            true
        } catch (_: FolderBusyException) {
            false
        }
    },
    "the folder was never free to open",
)

/**
 * Waits until [engine] has compared the mirror with the device for each name its jobs left open, and has sent what that
 * told: a rename the device was not ready for is sent by the comparison, once nothing else is on its way.
 */
internal fun compared(engine: SafSyncEngine) = repeat(2) {
    assertTrue(
        awaitTrue {
            // It begins as the worker finds nothing to send, and the worker looks again once it is woken.
            LockSupport.unpark(engine.session.worker)
            fun over() = engine.session.run { unsettled.isEmpty() && !comparing && !overflowPending.get() && underway().isEmpty() }
            over() && engine.session.worker?.state == Thread.State.TIMED_WAITING && over()
        },
        "what the jobs left open was never compared",
    )
    engine.dispatched()
}

/**
 * Waits until [engine], watching since its open, has sent what that open recorded
 * and what it asked a rescan for, and what either left to a comparison.
 */
internal fun settle(
    engine: SafSyncEngine,
    unsentMessage: String = "precondition: what the open recorded was never sent",
) {
    // The rescan the open asked for has begun, which the thread it runs on then ends, and only once that has queued
    // all it sends is nothing left underway: asked sooner, the folder the rescan sends last was not there yet.
    assertTrue(
        awaitTrue { engine.session.let { engine.replayOver() && it.owed == null && !it.overflowPending.get() } },
        "precondition: what the open found was never rescanned",
    )
    engine.dispatched()
    assertTrue(awaitTrue { engine.session.underway().isEmpty() }, unsentMessage)
    compared(engine)
}
