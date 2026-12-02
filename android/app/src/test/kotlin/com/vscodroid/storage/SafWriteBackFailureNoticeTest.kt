package com.vscodroid.storage

import android.content.Context
import com.vscodroid.util.Logger
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.io.File

/**
 * What the person is told when saves do not reach the device folder, and that none is dropped.
 *
 * A provider that refuses one save refuses them all, and Save All made five of them fail within moments.
 * The manager used to let the first through and drop the rest: one file named, four files silent, and
 * the engine had already marked all five as told. Now every failure waits in the manager until a notice
 * carries it, the notices are at most one per interval, and several files are one notice that names the
 * first and counts the others.
 *
 * The clock and the timer are the manager's own seams, so the pacing is decided here without waiting.
 */
class SafWriteBackFailureNoticeTest {

    private lateinit var manager: SafStorageManager

    /** The monotonic clock, three seconds after boot: inside one interval of zero. */
    private var now = 3_000L

    private val scheduled = mutableListOf<Pair<Long, () -> Unit>>()
    private val one = mutableListOf<String>()
    private val many = mutableListOf<Pair<String, Int>>()

    @BeforeEach
    fun setUp() {
        mockkObject(Logger)
        every { Logger.i(any(), any()) } just Runs
        manager = SafStorageManager(mockk<Context>(relaxed = true))
        manager.failureClock = { now }
        manager.failureScheduler = { delay, task -> scheduled += delay to task }
        manager.onWriteBackFailed { one += it.name }
        manager.onWriteBackFailures { first, others -> many += first.name to others }
    }

    @AfterEach
    fun tearDown() = unmockkAll()

    private fun fail(vararg names: String) = names.forEach { manager.noteFailure(File("/mirror/$it")) }

    /** Lets the timer's next task run, after the delay it asked for. */
    private fun runNext() {
        val (delay, task) = scheduled.removeAt(0)
        now += delay
        task()
    }

    @Test
    fun `files that fail together are told as one notice naming the first and counting the rest`() {
        fail("a.txt", "b.txt", "c.txt", "d.txt", "e.txt")

        assertTrue(one.isEmpty() && many.isEmpty(), "told before the burst had time to gather")
        assertEquals(
            listOf(SafStorageManager.FAILURE_COALESCE_MS), scheduled.map { it.first },
            "five failures asked the timer for more than one notice",
        )
        runNext()

        assertEquals(listOf("a.txt" to 4), many, "the notice did not name the first file and count the other four")
        assertTrue(one.isEmpty(), "the files were told one by one as well")
    }

    @Test
    fun `a failing file alone is told on its own, in the sentence that names it`() {
        fail("a.txt")
        runNext()

        assertEquals(listOf("a.txt"), one)
        assertTrue(many.isEmpty())
    }

    @Test
    fun `a failure inside the interval is told with the next notice and never dropped`() {
        fail("a.txt")
        runNext()
        now += 2_000
        fail("b.txt", "c.txt", "d.txt")

        assertEquals(
            listOf(SafStorageManager.FAILURE_NOTICE_INTERVAL_MS - 2_000), scheduled.map { it.first },
            "the failures inside the interval were not held until it ended",
        )
        assertEquals(listOf("a.txt"), one, "a second notice came inside the interval")
        runNext()

        assertEquals(
            listOf("b.txt" to 2), many,
            "three failures inside the interval were not folded into one later notice that counts them",
        )
    }

    @Test
    fun `one failure inside the interval is told on its own once the interval ends`() {
        fail("a.txt")
        runNext()
        now += 1
        fail("b.txt")
        runNext()

        assertEquals(listOf("a.txt", "b.txt"), one)
    }

    @Test
    fun `a file that fails twice before a notice is counted once`() {
        fail("a.txt", "a.txt", "b.txt", "a.txt")
        runNext()

        assertEquals(listOf("a.txt" to 1), many)
    }

    @Test
    fun `a failure after the interval is told as soon as its burst has gathered`() {
        fail("a.txt")
        runNext()
        now += SafStorageManager.FAILURE_NOTICE_INTERVAL_MS * 3
        fail("b.txt")

        assertEquals(listOf(SafStorageManager.FAILURE_COALESCE_MS), scheduled.map { it.first })
    }

    @Test
    fun `a clock that reads before the last notice waits one interval at most`() {
        fail("a.txt")
        runNext()
        now = 100
        fail("b.txt")

        assertTrue(
            scheduled.single().first <= SafStorageManager.FAILURE_NOTICE_INTERVAL_MS,
            "a reading that moved backwards held the failure for longer than an interval",
        )
    }

    @Test
    fun `a teardown tells what is still waiting`() {
        fail("a.txt", "b.txt")

        manager.shutdownFileWatcher()

        assertEquals(listOf("a.txt" to 1), many, "a screen that was going away stranded the failures it was told of")
    }

    @Test
    fun `a flush with nothing waiting says nothing and the next failure is scheduled again`() {
        manager.flushFailures()
        assertTrue(one.isEmpty() && many.isEmpty())

        fail("a.txt")
        assertEquals(1, scheduled.size, "a flush that found nothing left the manager believing one was still due")
    }

    @Test
    fun `with no notice for several wired each file is told on its own`() {
        val alone = SafStorageManager(mockk<Context>(relaxed = true))
        alone.failureClock = { now }
        val timer = mutableListOf<() -> Unit>()
        alone.failureScheduler = { _, task -> timer += task }
        val told = mutableListOf<String>()
        alone.onWriteBackFailed { told += it.name }

        alone.noteFailure(File("/mirror/a.txt"))
        alone.noteFailure(File("/mirror/b.txt"))
        timer.single()()

        assertEquals(listOf("a.txt", "b.txt"), told, "a caller that only knows the single notice lost a file")
    }

    @Test
    fun `the engine's failures reach the same queue`() {
        val engine = SafStorageManager::class.java.getDeclaredField("syncEngine")
            .apply { isAccessible = true }
            .get(manager) as SafSyncEngine

        engine.onWriteBackFailed(File("/mirror/a.txt"))
        engine.onWriteBackFailed(File("/mirror/b.txt"))
        runNext()

        assertEquals(listOf("a.txt" to 1), many, "the engine's callback does not feed the manager's queue")
    }
}
