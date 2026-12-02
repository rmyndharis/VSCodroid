package com.jayvirbhai.pocode.storage

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import com.jayvirbhai.pocode.util.Logger
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.File
import java.io.OutputStream
import java.util.Collections
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Who may write into a device document, and how many of them there can be.
 *
 * `stopWatching()` waits DRAIN_GRACE_MS for the write-back thread and then, rather than
 * throw away queued saves, leaves it running. Everything the engine started afterwards
 * shared one queue object with that survivor: the thread the next folder started polled
 * it too, so two threads took jobs off one queue and opened one provider stream at once,
 * with `"wt"` truncating the document at open.
 *
 * The queue and the thread belong to a [WatchSession] now, so a drain that outlived its
 * stop keeps the queue it was started with and the folder opened next gets an empty one.
 */
class SafWatchSessionTest {

    @TempDir
    lateinit var mirror: File

    @TempDir
    lateinit var filesDir: File

    private lateinit var resolver: ContentResolver
    private lateinit var engine: SafSyncEngine
    private val workers = SafTestWorkers()

    /** Held closed until the test lets the provider finish accepting a write. */
    private val released = AtomicBoolean(false)

    /** Documents the engine opened for writing, in order, from any thread. */
    private val openedForWrite: MutableList<String> =
        Collections.synchronizedList(mutableListOf())

    private val documentNames = mutableMapOf<Uri, String>()

    @BeforeEach
    fun setUp() {
        mockkObject(Logger)
        every { Logger.i(any(), any()) } just Runs
        every { Logger.d(any(), any()) } just Runs
        every { Logger.w(any(), any()) } just Runs
        every { Logger.w(any(), any(), any()) } just Runs
        every { Logger.e(any(), any()) } just Runs
        every { Logger.e(any(), any(), any()) } just Runs

        mockkStatic(DocumentsContract::class)
        every { DocumentsContract.getDocumentId(any()) } answers {
            documentNames.getValue(firstArg())
        }
        resolver = mockk(relaxed = true)
        every { resolver.openInputStream(any()) } answers { ByteArrayInputStream(byteArrayOf()) }
        val context = mockk<Context>(relaxed = true)
        every { context.contentResolver } returns resolver
        every { context.filesDir } returns filesDir
        engine = SafSyncEngine(context)

        every { resolver.openOutputStream(any(), "wt") } answers {
            openedForWrite.add(documentNames[firstArg<Uri>()] ?: "unknown")
            blockingStream()
        }
    }

    @AfterEach
    fun tearDown() {
        try {
            released.set(true)
            workers.finish()
        } finally {
            unmockkAll()
        }
    }

    /**
     * A provider stream that accepts the bytes only once the test says so.
     *
     * Uninterruptible on purpose: a wait that gave up on an interrupt would end the very
     * write this has to keep in flight while the grace period expires.
     */
    private fun blockingStream(): OutputStream = object : OutputStream() {
        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

        override fun write(b: ByteArray, off: Int, len: Int) {
            while (!released.get()) {
                try {
                    Thread.sleep(10)
                } catch (_: InterruptedException) {
                    // Keep waiting: an interrupt is not the provider refusing the bytes.
                }
            }
        }
    }

    /** A save of [name] in the mirror, addressed to its own device document. */
    private fun saveOf(name: String): SyncJob {
        val local = File(mirror, name).apply { writeText("a save the provider is slow to accept") }
        val docUri = mockk<Uri>(relaxed = true)
        documentNames[docUri] = name
        return SyncJob(
            type = SyncType.MODIFY,
            localPath = local.absolutePath,
            safDocUri = docUri,
            safParentUri = null,
            safTreeUri = null,
            timestamp = 1_700_000_000_000,
            mirrorRoot = mirror,
        )
    }

    private fun waitUntil(what: String, condition: () -> Boolean) {
        val startedAt = System.nanoTime()
        while (System.nanoTime() - startedAt < TimeUnit.SECONDS.toNanos(5)) {
            if (condition()) return
            Thread.sleep(10)
        }
        throw AssertionError("timed out waiting until $what")
    }

    @Test
    fun `a drain that outlives its stop never takes the next folder's jobs`() {
        val closing = engine.session
        closing.queue.offer(saveOf("slow.txt"))
        val worker = workers.start { engine.runWriteBackLoop(closing) { closing.running } }
        closing.worker = worker

        // The write has to be in flight before the folder closes: that is the case where
        // stopWatching() cannot end the thread and lets it finish on its own.
        waitUntil("the first write reaches the provider") { openedForWrite.isNotEmpty() }

        assertFalse(Thread.currentThread().isInterrupted, "the drain wait fixture started interrupted")
        val startedAt = System.nanoTime()
        engine.stopWatching()
        val waited = System.nanoTime() - startedAt

        assertTrue(
            waited >= TimeUnit.SECONDS.toNanos(2),
            "stopWatching returned without waiting for the drain (${TimeUnit.NANOSECONDS.toMillis(waited)}ms)",
        )
        assertTrue(worker.isAlive, "setup failed: the drain was meant to outlive the stop")

        val opened = engine.session
        assertNotSame(closing, opened, "the next folder was handed the closed folder's queue")

        // The next folder's first save, queued while the previous drain is still going.
        opened.queue.offer(saveOf("next.txt"))
        released.set(true)
        worker.join(5_000)

        // A drain still running could take the job after the checks below, which would then pass for nothing.
        assertFalse(worker.isAlive, "setup failed: the departing drain did not finish")
        assertEquals(
            listOf("slow.txt"), openedForWrite.toList(),
            "the departing drain opened a document of the folder opened after it",
        )
        assertEquals(1, opened.queue.size, "the departing drain took the next folder's job")
    }

    @Test
    fun `a stop that lands in the middle of a save does not cut the save short`() {
        val closing = engine.session
        val delivered = java.io.ByteArrayOutputStream()
        var failed = false
        engine.onWriteBackFailed = { failed = true }
        // A provider that is slow to take the first bytes and then takes the rest. It waits by
        // spinning, which leaves the interrupt flag of the thread it holds alone, as a stream
        // blocked in a native write does.
        every { resolver.openOutputStream(any(), "wt") } answers {
            openedForWrite.add(documentNames[firstArg<Uri>()] ?: "unknown")
            object : OutputStream() {
                private var waited = false
                override fun write(b: Int) = delivered.write(b)
                override fun write(b: ByteArray, off: Int, len: Int) {
                    if (!waited) {
                        waited = true
                        while (!released.get()) Thread.onSpinWait()
                    }
                    delivered.write(b, off, len)
                }
            }
        }
        val job = saveOf("big.txt")
        File(job.localPath).writeBytes(ByteArray(200_000) { (it % 251).toByte() })
        closing.queue.offer(job)
        val worker = workers.start { engine.runWriteBackLoop(closing) { closing.running } }
        closing.worker = worker
        waitUntil("the first write reaches the provider") { openedForWrite.isNotEmpty() }

        engine.stopWatching()
        released.set(true)
        worker.join(5_000)

        assertFalse(worker.isAlive, "setup failed: the drain did not finish")
        assertFalse(failed, "the save was reported lost")
        assertEquals(200_000, delivered.size(), "the stop cut the save short on the device")
    }

    @Test
    fun `the stop ends the drain rather than leaving it polling`() {
        val closing = engine.session
        val worker = workers.start { engine.runWriteBackLoop(closing) { closing.running } }
        closing.worker = worker

        engine.stopWatching()

        assertFalse(worker.isAlive, "the drain kept polling after its folder was closed")
    }

    @Test
    fun `a stop with no drain running leaves nothing behind for the next folder`() {
        val closing = engine.session
        closing.queue.offer(saveOf("slow.txt"))

        engine.stopWatching()

        assertTrue(closing.queue.isEmpty(), "a stop with nothing draining has to clear the queue")
        assertNotSame(closing, engine.session, "the next folder reuses the closed folder's session")
        assertTrue(engine.session.queue.isEmpty(), "the next folder starts holding old jobs")
    }

    /**
     * A stop with no drain left to send them clears the queued saves, and the file then stays inside the
     * app until the folder is opened again. Said only in the log, so the editor showed it as saved.
     */
    @Test
    fun `a save a stop clears from the queue is announced`() {
        val announced = mutableListOf<String>()
        engine.onWriteBackFailed = { announced += it.name }
        engine.session.queue.offer(saveOf("unsent.txt"))

        engine.stopWatching()

        assertEquals(listOf("unsent.txt"), announced)
    }
}
