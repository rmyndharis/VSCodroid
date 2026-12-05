package com.vscodroid.storage

import android.os.FileObserver
import com.vscodroid.util.Logger
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockkObject
import io.mockk.unmockkAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * The kernel's queue of file events drops what comes once it is full and says so with an event `FileObserver` hands to
 * no observer, so [EventQueueProbe] measures the queue with files it makes in a folder of its own and hears behind
 * every event queued before them. Here the folder's watch is driven by hand, as the observer thread would call it.
 */
class EventQueueProbeTest {

    @TempDir
    lateinit var root: File

    private lateinit var dir: File
    private val delivers = mutableListOf<(Int, String?) -> Unit>()
    private var losses = 0
    private lateinit var probe: EventQueueProbe

    @BeforeEach
    fun setUp() {
        mockkObject(Logger)
        every { Logger.w(any(), any()) } just Runs
        dir = File(root, "probe")
        probe = EventQueueProbe(
            dir,
            { _, deliver ->
                delivers += deliver
                object : OpenWatch {
                    override fun start() = Unit
                    override fun stop() = Unit
                }
            },
        ) { losses++ }
    }

    @AfterEach
    fun tearDown() {
        unmockkAll()
    }

    /** The probes waiting in the folder, oldest first. */
    private fun waiting(): List<String> = dir.list().orEmpty().sortedBy { it.toLong() }

    private fun deliver(count: Long) = repeat(count.toInt()) { probe.delivered() }

    /** The kernel delivers the probe [name] to the current watch of the folder. */
    private fun arrive(name: String) = delivers.last()(FileObserver.CREATE, name)

    @Test
    fun `a probe that arrives behind few events is no loss`() {
        deliver(EventQueueProbe.PROBE_EVERY)
        val written = waiting().single()
        deliver(10)

        arrive(written)

        assertEquals(0L, probe.epoch)
        assertEquals(0, losses)
        assertTrue(waiting().isEmpty(), "the probe that arrived was left in the folder: ${waiting()}")
    }

    @Test
    fun `a probe that arrives behind a queue deep enough to have filled is a loss`() {
        deliver(EventQueueProbe.PROBE_EVERY)
        val first = waiting().first()

        deliver(EventQueueProbe.SUSPECT_DEPTH)
        arrive(first)

        assertEquals(1L, probe.epoch)
        assertEquals(1, losses)
    }

    @Test
    fun `a probe the full queue dropped is a loss once the next one arrives`() {
        deliver(2 * EventQueueProbe.PROBE_EVERY)
        val (dropped, second) = waiting()

        arrive(second)

        assertEquals(1L, probe.epoch, "the probe $dropped that never arrived was not taken as a loss")
        // One that arrives late after all, as a watch of an earlier start does, counts for nothing.
        arrive(dropped)
        assertEquals(1L, probe.epoch)
    }

    @Test
    fun `a fence runs once its probe arrives and sees the loss that arrival reveals`() {
        val seen = mutableListOf<Long>()
        probe.fence { seen += probe.epoch }
        arrive(waiting().single())
        assertEquals(listOf(0L), seen, "a fence whose probe arrived in time did not run, or ran as a loss")

        deliver(EventQueueProbe.PROBE_EVERY)
        probe.fence { seen += probe.epoch }
        assertEquals(listOf(0L), seen, "the fence ran before its probe arrived")
        arrive(waiting().last())

        assertEquals(listOf(0L, 1L), seen, "the fence ran before the loss its arrival showed was counted")
    }

    @Test
    fun `a fence the full queue dropped runs as a loss when a later probe arrives`() {
        var ran = 0L
        probe.fence { ran = 1 + probe.epoch }
        deliver(EventQueueProbe.PROBE_EVERY)

        arrive(waiting().last())

        assertEquals(2L, ran, "the dropped fence did not run, or ran before the loss was counted")
    }

    @Test
    fun `a probe that cannot be written is a loss, its fence still runs, and the next write starts the watch again`() {
        probe.fence {}
        arrive(waiting().single())
        assertTrue(dir.deleteRecursively())

        var ran = false
        probe.fence { ran = true }

        assertTrue(ran, "the fence whose probe could not be written never ran")
        assertEquals(1L, probe.epoch)
        probe.fence {}
        assertEquals(2, delivers.size, "the watch was not started again after a write failed")
        assertEquals(1, waiting().size)
        assertEquals(1L, probe.epoch, "starting the watch again after the failure counted the loss twice")
    }

    @Test
    fun `a watch that no longer hears its folder is replaced once more probes are on their way than a full queue holds`() {
        var ran = 0
        repeat(EventQueueProbe.MAX_OUTSTANDING) { probe.fence { ran++ } }
        assertEquals(0, ran)
        assertEquals(0L, probe.epoch)

        probe.fence {}

        assertEquals(EventQueueProbe.MAX_OUTSTANDING, ran, "the fences of the deaf watch did not all run")
        assertEquals(1L, probe.epoch)
        assertEquals(2, delivers.size, "the deaf watch was not replaced")
        assertEquals(1, waiting().size, "the probes of the deaf watch were left in the folder")
    }

    @Test
    fun `a stopped probe runs a fence at once and writes nothing`() {
        var waited = false
        probe.fence { waited = true }
        probe.stop()
        assertTrue(waited, "a fence on its way when the probe stopped never ran")
        assertEquals(1L, probe.epoch, "a fence the stop cut short was not taken as a loss")

        var ran = false
        probe.fence { ran = true }
        deliver(EventQueueProbe.PROBE_EVERY)

        assertTrue(ran)
        assertTrue(!dir.exists(), "a stopped probe left or made its folder")
        assertEquals(1, delivers.size, "a stopped probe started a watch again")
    }
}
