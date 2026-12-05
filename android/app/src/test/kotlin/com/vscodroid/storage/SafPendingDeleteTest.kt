package com.vscodroid.storage

import android.os.FileObserver
import android.provider.DocumentsContract
import io.mockk.mockk
import io.mockk.unmockkAll
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * A removal the person made in a device folder's copy that had not reached the device when the process died, or when
 * the folder closed under it, is sent by the next open of the folder instead of being copied back from the device.
 *
 * The first engine opens the folder and hears each removal as its watcher would, and is then left as a dead process
 * leaves it: its queue is never drained. A second engine over the same app storage opens the folder as the next
 * process does, recording, and sends what the open recorded ([SafSyncEngine.replayChangesDuringOpen]).
 */
open class SafPendingDeleteTest {

    open val pathIds = false

    @TempDir
    lateinit var root: File

    private lateinit var mirror: File
    private lateinit var filesDir: File
    private val device = SafVirtualDevice(pathIds = pathIds)
    private lateinit var first: SafSyncEngine
    private val engines = mutableListOf<SafSyncEngine>()

    /** The delivery of each directory the first engine watches, as the kernel would call it. */
    private val deliveries = mutableMapOf<String, (Int, String?) -> Unit>()
    private val kept = mutableListOf<String>()
    private val refused = mutableListOf<String>()
    private val busy = mutableListOf<String>()

    @BeforeEach
    fun setUp() {
        mirror = File(root, "0123456789ab").apply { mkdirs() }
        filesDir = File(root, "files").apply { mkdirs() }
        first = prepare(device.install(filesDir))
        first.directoryWatchFactory = { dir, deliver ->
            deliveries[dir.absolutePath] = deliver
            object : OpenWatch {
                override fun start() = Unit
                override fun stop() = Unit
            }
        }
        // A folder's departure is never sent by the first engine: the window a rename may claim it in never closes.
        first.monotonicClock = { 10_000L }
    }

    @AfterEach
    fun tearDown() {
        engines.asReversed().forEach { it.shutdown() }
        File(mirror.path + SafSyncEngine.SYNCED_RECORD_SUFFIX).delete()
        File(mirror.path + SafSyncEngine.SORTED_RECORD_SUFFIX).delete()
        unmockkAll()
    }

    private fun prepare(engine: SafSyncEngine) = engine.apply {
        directoryWatchFactory = { _, _ ->
            object : OpenWatch {
                override fun start() = Unit
                override fun stop() = Unit
            }
        }
        onKeptOnDevice = { file, _, _ -> kept += file.name }
        onDeleteRefused = { refused += it.name }
        onDeleteBusy = { busy += it.name }
        // Each engine stands for a process of its own, whose marks the next one settles.
        processToken = "process-${engines.size}"
        engines += this
    }

    /** The first engine opens the folder as the editor does and watches it; [holding] keeps what it queues from being sent, as death does. */
    private fun watching(holding: Boolean = true) {
        runBlocking { first.initialSync(device.treeUri, mirror, recordChanges = true) { _, _ -> } }
        first.startWatching(mirror, device.treeUri)
        if (holding) first.session.holdLiveJobs()
    }

    private fun fire(event: Int, path: String) {
        val file = File(mirror, path)
        deliveries.getValue(file.parentFile.absolutePath)(event, file.name)
    }

    /** The person deletes the file at [path] and the first engine hears it and queues the delete, which never runs. */
    private fun deletedUnsent(path: String) {
        assertTrue(File(mirror, path).delete())
        fire(FileObserver.DELETE, path)
        assertTrue(
            awaitTrue { first.session.underway().any { it.type == SyncType.DELETE && it.localPath == File(mirror, path).path } },
            "precondition: the first engine never queued the delete of $path",
        )
    }

    private fun awaitTrue(condition: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (System.nanoTime() < deadline) {
            if (condition()) return true
            Thread.sleep(10)
        }
        return condition()
    }

    /** The next process opens the folder as the editor does, recording, and [sending] what the open recorded. */
    private fun nextOpen(sending: Boolean = true, beforeSending: (SafSyncEngine) -> Unit = {}): SafSyncEngine {
        val engine = prepare(SafSyncEngine(device.context))
        runBlocking { engine.initialSync(device.treeUri, mirror, recordChanges = true) { _, _ -> } }
        val changes = checkNotNull(engine.takeChangesDuringOpen(mirror)) { "the open kept no record of its changes" }
        if (sending) {
            beforeSending(engine)
            engine.replayChangesDuringOpen(changes, mirror, device.treeUri)
            engine.runWriteBackLoop { false }
        } else {
            changes.close()
        }
        return engine
    }

    private fun journal(): Map<String, PendingDelete> = synchronized(SafSyncEngine.deleteJournalLock) {
        first.readDeleteJournal().mapKeys { File(it.key).toRelativeString(mirror) }
    }

    private fun pending(): Set<String> = journal().keys

    private fun noNotices() = assertTrue(kept.isEmpty() && refused.isEmpty() && busy.isEmpty(), "told $kept $refused $busy")

    private val probeDir by lazy { File(root, "probe") }

    /** The first engine measures the kernel's queue of events with a probe whose watch the test drives. */
    private fun probing(): EventQueueProbe = first.newEventQueue(probeDir).also {
        first.eventQueue = it
        first.lostEventsWork = { work -> work() }
    }

    /** The probes on their way, oldest first. */
    private fun probes(): List<String> = probeDir.list().orEmpty().sortedBy { it.toLong() }

    private fun arrive(name: String) = deliveries.getValue(probeDir.absolutePath)(FileObserver.CREATE, name)

    /** The kernel's queue drops events: of the probes on their way and the two the next events write, only the last arrives. */
    private fun eventsLost() {
        val queue = checkNotNull(first.eventQueue)
        val before = queue.epoch
        repeat(2 * EventQueueProbe.PROBE_EVERY.toInt()) { queue.delivered() }
        arrive(probes().last())
        assertEquals(before + 1, queue.epoch, "precondition: the probe did not tell of the loss")
    }

    /** Every probe on its way arrives, in the order written: nothing was lost. */
    private fun probesArrive() = probes().forEach(::arrive)

    /** Another folder's watcher starts, which ends what a switch recorded of this one. */
    private fun otherFolderWatched() =
        first.startWatching(File(filesDir, "other-mirror").apply { mkdirs() }, mockk(relaxed = true))

    @Test
    fun `a file deleted in the editor whose delete never ran is deleted on the device at the next open`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        watching()

        deletedUnsent("b.txt")
        assertEquals(setOf("b.txt"), pending(), "the removal was not written down as it was heard")

        nextOpen()

        assertFalse(device.exists("b.txt"), "the file deleted before the process died was left on the device")
        assertFalse(File(mirror, "b.txt").exists(), "the next open copied the deleted file back")
        assertEquals("A", device.text("a.txt"))
        assertEquals(emptySet<String>(), pending(), "the removal sent was left in the journal")
        noNotices()
    }

    @Test
    fun `a folder deleted in the Explorer just before the process died is deleted on the device at the next open`() {
        device.addFile("dir/a.txt", "A")
        device.addFile("dir/b.txt", "B")
        device.addFile("keep.txt", "K")
        watching()

        // The Explorer deletes by moving the folder out of the tree, and its delete waits for a rename to claim it.
        assertTrue(File(mirror, "dir").deleteRecursively())
        fire(FileObserver.MOVED_FROM or SafSyncEngine.IN_ISDIR, "dir")
        assertTrue(
            awaitTrue { synchronized(first.vanishedLock) { first.vanishedDirectories.isNotEmpty() } },
            "precondition: the first engine never held the departure",
        )
        assertEquals(setOf("dir"), pending())

        nextOpen()

        assertFalse(device.exists("dir"), "the folder deleted before the process died was left on the device")
        assertFalse(File(mirror, "dir").exists(), "the next open copied the deleted folder back")
        assertEquals("K", device.text("keep.txt"))
        assertEquals(emptySet<String>(), pending())
        noNotices()
    }

    @Test
    fun `a folder removed with rm -r that died part way is gone from the device after the next open`() {
        device.addFile("dir/a.txt", "A")
        device.addFile("dir/b.txt", "B")
        device.addFile("keep.txt", "K")
        watching()

        // rm -r removes the files before the folder, and the first file's delete had reached the device.
        deletedUnsent("dir/a.txt")
        device.removeElsewhere("dir/a.txt")
        deletedUnsent("dir/b.txt")
        assertTrue(File(mirror, "dir").delete())
        fire(FileObserver.DELETE or SafSyncEngine.IN_ISDIR, "dir")
        assertEquals(setOf("dir/a.txt", "dir/b.txt", "dir"), pending())

        nextOpen()

        assertFalse(device.exists("dir"), "part of the folder removed before the process died was left on the device")
        assertFalse(File(mirror, "dir").exists(), "the next open copied part of the removed folder back")
        assertEquals("K", device.text("keep.txt"))
        assertEquals(emptySet<String>(), pending())
        noNotices()
    }

    @Test
    fun `a file deleted while a switch had left the folder is deleted on the device when the folder opens again`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        watching(holding = false)
        first.pauseWatching()

        assertTrue(File(mirror, "b.txt").delete())
        fire(FileObserver.DELETE, "b.txt")
        assertEquals(setOf("b.txt"), pending(), "the switch's recording did not write the removal down")

        // Opening the folder again ends what the switch recorded before the open's own watches start.
        runBlocking { first.initialSync(device.treeUri, mirror, recordChanges = true) { _, _ -> } }
        first.replayChangesDuringOpen(checkNotNull(first.takeChangesDuringOpen(mirror)), mirror, device.treeUri)
        first.runWriteBackLoop { false }

        assertFalse(device.exists("b.txt"), "the file deleted while the folder was switched away from was left on the device")
        assertFalse(File(mirror, "b.txt").exists(), "opening the folder again copied the deleted file back")
        assertEquals(emptySet<String>(), pending())
        noNotices()
    }

    @Test
    fun `a file deleted while a switch had left the folder is deleted on the device after another folder was watched`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        watching(holding = false)
        first.pauseWatching()
        assertTrue(File(mirror, "b.txt").delete())
        fire(FileObserver.DELETE, "b.txt")

        // Another folder's watcher ends the recording of the folder the switch left.
        first.startWatching(File(filesDir, "other-mirror").apply { mkdirs() }, mockk(relaxed = true))
        first.pauseWatching()
        nextOpen()

        assertFalse(device.exists("b.txt"), "the file deleted while the folder was switched away from was left on the device")
        assertFalse(File(mirror, "b.txt").exists(), "the next open copied the deleted file back")
        assertEquals(emptySet<String>(), pending())
        noNotices()
    }

    @Test
    fun `a file deleted after the open was done but before the watcher took over is deleted on the device at the next open`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        runBlocking { first.initialSync(device.treeUri, mirror, recordChanges = true) { _, _ -> } }

        // The open's own watches still record, and the process ends before the watcher takes over from them.
        assertTrue(File(mirror, "b.txt").delete())
        fire(FileObserver.DELETE, "b.txt")
        assertEquals(setOf("b.txt"), pending(), "the removal was not written down as it was heard")

        nextOpen()

        assertFalse(device.exists("b.txt"), "the file deleted before the process died was left on the device")
        assertFalse(File(mirror, "b.txt").exists(), "the next open copied the deleted file back")
        assertEquals("A", device.text("a.txt"))
        assertEquals(emptySet<String>(), pending())
        noNotices()
    }

    @Test
    fun `a file deleted after the open passed it is deleted on the device though the process died before the watcher took over`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        runBlocking { first.initialSync(device.treeUri, mirror) { _, _ -> } }

        // Deleted while the folder opens again, once that open has passed it; the process ends before the watcher starts.
        runBlocking {
            first.initialSync(device.treeUri, mirror, recordChanges = true) { done, _ ->
                if (done == 1 && File(mirror, "a.txt").delete()) fire(FileObserver.DELETE, "a.txt")
            }
        }
        assertEquals(setOf("a.txt"), pending(), "the open did not write down the removal it recorded")

        nextOpen()

        assertFalse(device.exists("a.txt"), "the file deleted while the folder opened was left on the device")
        assertFalse(File(mirror, "a.txt").exists(), "the next open copied the deleted file back")
        assertEquals("B", device.text("b.txt"))
        assertEquals(emptySet<String>(), pending())
        noNotices()
    }

    @Test
    fun `a file deleted while an open that then failed ran is deleted on the device at the next open`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        runBlocking { first.initialSync(device.treeUri, mirror) { _, _ -> } }

        // Deleted while the folder opens again, and that open then fails: no watcher takes over what it recorded.
        val failure = runCatching {
            runBlocking {
                first.initialSync(device.treeUri, mirror, recordChanges = true) { _, _ ->
                    if (File(mirror, "b.txt").delete()) {
                        fire(FileObserver.DELETE, "b.txt")
                        throw IllegalStateException("the provider went away")
                    }
                }
            }
        }.exceptionOrNull()
        assertEquals("the provider went away", failure?.message, "precondition: the open did not fail as arranged")
        assertEquals(setOf("b.txt"), pending(), "the failed open did not write down the removal it recorded")

        nextOpen()

        assertFalse(device.exists("b.txt"), "the file deleted while the failed open ran was left on the device")
        assertFalse(File(mirror, "b.txt").exists(), "the next open copied the deleted file back")
        assertEquals("A", device.text("a.txt"))
        assertEquals(emptySet<String>(), pending())
        noNotices()
    }

    @Test
    fun `a file deleted before the open reached it is deleted on the device though the process died during the open`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        device.addFile("c.txt", "C")
        runBlocking { first.initialSync(device.treeUri, mirror) { _, _ -> } }

        // The open goes through the device's documents in order: b.txt is deleted once it has passed a.txt, and the
        // process dies once it has passed b.txt, before it ends.
        val passedB = CountDownLatch(1)
        val death = CountDownLatch(1)
        val opening = thread {
            runCatching {
                runBlocking {
                    first.initialSync(device.treeUri, mirror, recordChanges = true) { done, _ ->
                        if (done == 1 && File(mirror, "b.txt").delete()) fire(FileObserver.DELETE, "b.txt")
                        if (done == 2) {
                            passedB.countDown()
                            death.await()
                            throw IllegalStateException("the process is gone")
                        }
                    }
                }
            }
        }
        val journalAtDeath = try {
            assertTrue(passedB.await(10, TimeUnit.SECONDS), "precondition: the open never passed b.txt")
            assertEquals(setOf("b.txt"), pending(), "the open did not write the removal down when it reached the path")
            first.deleteJournal().readBytes()
        } finally {
            death.countDown()
            opening.join(10_000)
        }
        // The rest of the open ran only to free the folder, which a dead process holds no more: what it wrote goes.
        first.deleteJournal().writeBytes(journalAtDeath)

        nextOpen()

        assertFalse(device.exists("b.txt"), "the file deleted while the folder opened was left on the device")
        assertFalse(File(mirror, "b.txt").exists(), "the next open copied the deleted file back")
        assertEquals("C", device.text("c.txt"))
        assertEquals(emptySet<String>(), pending())
        noNotices()
    }

    @Test
    fun `a file deleted after the open passed it is deleted on the device though the process died during the open`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        device.addFile("c.txt", "C")
        runBlocking { first.initialSync(device.treeUri, mirror) { _, _ -> } }

        // a.txt is deleted once the open has passed it and b.txt, and the process dies before the open ends.
        val deleted = CountDownLatch(1)
        val death = CountDownLatch(1)
        val opening = thread {
            runCatching {
                runBlocking {
                    first.initialSync(device.treeUri, mirror, recordChanges = true) { done, _ ->
                        if (done == 2) {
                            if (File(mirror, "a.txt").delete()) fire(FileObserver.DELETE, "a.txt")
                            deleted.countDown()
                            death.await()
                            throw IllegalStateException("the process is gone")
                        }
                    }
                }
            }
        }
        val journalAtDeath = try {
            assertTrue(deleted.await(10, TimeUnit.SECONDS), "precondition: the open never passed b.txt")
            assertEquals(setOf("a.txt"), pending(), "the removal was not written down as it was heard")
            first.deleteJournal().readBytes()
        } finally {
            death.countDown()
            opening.join(10_000)
        }
        // The rest of the open ran only to free the folder, which a dead process holds no more: what it wrote goes.
        first.deleteJournal().writeBytes(journalAtDeath)

        nextOpen()

        assertFalse(device.exists("a.txt"), "the file deleted while the folder opened was left on the device")
        assertFalse(File(mirror, "a.txt").exists(), "the next open copied the deleted file back")
        assertEquals("C", device.text("c.txt"))
        assertEquals(emptySet<String>(), pending())
        noNotices()
    }

    /**
     * The first engine opens the folder, recording; once the open has fetched the device's [text] into [path] the
     * person deletes the copy, and the process dies before the open ends. The journal is left as the death left it:
     * the rest of the open ran only to free the folder, which a dead process holds no more.
     */
    private fun deletedAfterFetchThenDied(path: String, text: String) {
        val deleted = CountDownLatch(1)
        val death = CountDownLatch(1)
        val opening = thread {
            runCatching {
                runBlocking {
                    first.initialSync(device.treeUri, mirror, recordChanges = true) { _, _ ->
                        val copy = File(mirror, path)
                        if (deleted.count > 0 && copy.isFile && copy.readText() == text && copy.delete()) {
                            fire(FileObserver.DELETE, path)
                            deleted.countDown()
                            death.await()
                            throw IllegalStateException("the process is gone")
                        }
                    }
                }
            }
        }
        val journalAtDeath = try {
            assertTrue(deleted.await(10, TimeUnit.SECONDS), "precondition: the open never fetched $path")
            assertEquals(setOf(path), pending(), "the removal was not written down as it was heard")
            first.deleteJournal().readBytes()
        } finally {
            death.countDown()
            opening.join(10_000)
        }
        first.deleteJournal().writeBytes(journalAtDeath)
    }

    @Test
    fun `a file new on the device, deleted after the open fetched it, is deleted on the device though the process died during the open`() {
        device.addFile("a.txt", "A")
        device.addFile("c.txt", "C")
        runBlocking { first.initialSync(device.treeUri, mirror) { _, _ -> } }
        // New since that open, so no row of the record vouches for it: the open that dies is the first to read it.
        device.addFile("b.txt", "B")

        deletedAfterFetchThenDied("b.txt", "B")
        nextOpen()

        assertFalse(device.exists("b.txt"), "the new file deleted while the folder opened was left on the device")
        assertFalse(File(mirror, "b.txt").exists(), "the next open copied the deleted file back")
        assertEquals("C", device.text("c.txt"))
        assertEquals(emptySet<String>(), pending())
        noNotices()
    }

    @Test
    fun `a file another app changed since the last open, deleted after the open fetched it, is deleted on the device though the process died during the open`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        device.addFile("c.txt", "C")
        runBlocking { first.initialSync(device.treeUri, mirror) { _, _ -> } }
        // The record's row holds the digest of the version before; the open that dies fetches this one.
        device.editElsewhere("b.txt", "B as another app wrote it")

        deletedAfterFetchThenDied("b.txt", "B as another app wrote it")
        nextOpen()

        assertFalse(device.exists("b.txt"), "the version the person deleted was left on the device")
        assertFalse(File(mirror, "b.txt").exists(), "the next open copied the deleted file back")
        assertEquals("C", device.text("c.txt"))
        assertEquals(emptySet<String>(), pending())
        noNotices()
    }

    @Test
    fun `an open that died as it set the editor's version of a file aside deletes nothing at the next open`() {
        device.addFile("a.txt", "A")
        device.addFile("x.txt", "X")
        watching(holding = false)
        first.pauseWatching()
        // Changed on both sides while the folder was closed, the device's later: the open moves the editor's aside.
        File(mirror, "x.txt").writeText("edited in the editor")
        assertTrue(File(mirror, "x.txt").setLastModified(1_600_000_000_000L))
        device.editElsewhere("x.txt", "edited elsewhere")
        var journalAtDeath: ByteArray? = null
        first.exclusiveMove = { directory, _, from, to ->
            Files.move(File(directory, from).toPath(), File(directory, to).toPath())
            // The kernel reports the move at once, and the process dies before the device's version is in place.
            fire(FileObserver.MOVED_FROM, File(directory, from).toRelativeString(mirror))
            fire(FileObserver.MOVED_TO, File(directory, to).toRelativeString(mirror))
            journalAtDeath = first.deleteJournal().takeIf { it.isFile }?.readBytes() ?: ByteArray(0)
            throw ProcessDeath()
        }
        val died = runCatching {
            runBlocking { first.initialSync(device.treeUri, mirror, recordChanges = true) { _, _ -> } }
        }
        assertTrue(died.exceptionOrNull() is ProcessDeath, "precondition: the open did not set the file aside: $died")
        first.deleteJournal().writeBytes(checkNotNull(journalAtDeath))
        assertFalse(File(mirror, "x.txt").exists(), "precondition: the death left the editor's version aside")

        nextOpen()

        assertTrue(device.deleteCalls.isEmpty(), "what the open moved aside for itself was taken for a removal")
        assertEquals("edited elsewhere", device.text("x.txt"))
        assertEquals("edited elsewhere", File(mirror, "x.txt").readText(), "the device's version was not fetched")
        assertEquals(emptySet<String>(), pending())
        noNotices()
    }

    @Test
    fun `a file the open itself removed is not deleted when it comes back on an undated device after the process died`() {
        device.addFile("a.txt", "A")
        device.addFile("x.txt", "X")
        watching(holding = false)
        first.pauseWatching()
        device.removeElsewhere("x.txt")
        val records = listOf(SafSyncEngine.SYNCED_RECORD_SUFFIX, SafSyncEngine.SORTED_RECORD_SUFFIX)
            .map { File(mirror.path + it) }
        val before = records.associateWith { it.takeIf(File::isFile)?.readBytes() }
        val marksBefore = marks()
        runBlocking { first.initialSync(device.treeUri, mirror, recordChanges = true) { _, _ -> } }
        assertFalse(File(mirror, "x.txt").exists(), "precondition: the open removed the copy the device no longer lists")
        // The kernel reports the move that took the copy away, and the process died before the open wrote its record,
        // and so before it marked the folder, which it does once the record is written.
        fire(FileObserver.MOVED_FROM, "x.txt")
        before.forEach { (file, bytes) -> if (bytes == null) file.delete() else file.writeBytes(bytes) }
        (marks() - marksBefore.toSet()).forEach { assertTrue(File(markDir, it).delete()) }
        // Another app puts the same file back, on a provider that dates nothing.
        device.addFile("x.txt", "X")
        checkNotNull(device.find("x.txt")).lastModified = 0L

        nextOpen()

        assertEquals("X", device.text("x.txt"), "a file the open had removed itself was deleted when it came back")
        assertEquals("X", File(mirror, "x.txt").readText(), "a file back on the device was not fetched")
        assertTrue(device.deleteCalls.isEmpty())
        assertEquals(emptySet<String>(), pending())
    }

    @Test
    fun `a file deleted while lost events were rescanned is deleted on the device at the next open`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        watching()

        // Deleted while the events were lost: the rescan is what finds it.
        assertTrue(File(mirror, "b.txt").delete())
        first.reconcileAfterOverflow(mirror, device.treeUri, first.session)
        assertEquals(setOf("b.txt"), pending(), "the rescan did not write down the removal it found")

        nextOpen()

        assertFalse(device.exists("b.txt"), "the file the rescan found deleted was left on the device")
        assertFalse(File(mirror, "b.txt").exists(), "the next open copied the deleted file back")
        assertEquals(emptySet<String>(), pending())
        noNotices()
    }

    @Test
    fun `a folder deleted while lost events were rescanned is deleted on the device at the next open`() {
        device.addFile("dir/a.txt", "A")
        device.addFile("dir/b.txt", "B")
        device.addFile("keep.txt", "K")
        watching()

        // Deleted while the events were lost: the rescan is what finds it, after its watch has been let go.
        assertTrue(File(mirror, "dir").deleteRecursively())
        first.reconcileAfterOverflow(mirror, device.treeUri, first.session)
        assertEquals(setOf("dir/a.txt", "dir/b.txt", "dir"), pending(), "the rescan did not write down the removals it found")

        nextOpen()

        assertFalse(device.exists("dir"), "the folder the rescan found deleted was left on the device")
        assertFalse(File(mirror, "dir").exists(), "the next open copied the deleted folder back")
        assertEquals("K", device.text("keep.txt"))
        assertEquals(emptySet<String>(), pending())
        noNotices()
    }

    @Test
    fun `a folder deleted inside one renamed while lost events were rescanned is deleted on the device by a later open`() {
        device.addFile("dir/sub/a.txt", "A")
        device.addFile("dir/keep.txt", "K")
        watching(holding = false)

        // Renamed, and a folder in it deleted, while the events were lost; the rename and the file's delete land, and
        // the folder's delete is refused, which keeps it for the next open.
        assertTrue(File(mirror, "dir").renameTo(File(mirror, "moved")))
        assertTrue(File(mirror, "moved/sub").deleteRecursively())
        device.refusedNames = setOf("sub")
        first.reconcileAfterOverflow(mirror, device.treeUri, first.session)
        assertTrue(awaitTrue { "sub" in refused }, "precondition: the delete of the folder was not refused: $refused $kept")
        assertEquals("K", device.text("moved/keep.txt"), "precondition: the rename did not reach the device")
        assertFalse(device.exists("moved/sub/a.txt"), "precondition: the file's delete did not reach the device")
        assertEquals(setOf("moved/sub"), pending(), "precondition: the refused delete was not kept for the next open")
        first.stopWatching()
        device.refusedNames = emptySet()

        nextOpen()

        assertFalse(device.exists("moved/sub"), "the folder deleted inside the renamed one was left on the device")
        assertFalse(File(mirror, "moved/sub").exists(), "the next open copied the deleted folder back")
        assertEquals("K", device.text("moved/keep.txt"))
        assertEquals(emptySet<String>(), pending())
    }

    @Test
    fun `a file deleted while lost events were rescanned is deleted on the device though the folder closed during the rescan`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        watching()

        // Deleted while the events were lost, beside a folder made then. A stop clears the watching flag before it waits
        // for the lock the rescan holds while it watches that folder, which is where this one closes.
        assertTrue(File(mirror, "b.txt").delete())
        File(mirror, "fresh").mkdirs()
        File(mirror, "fresh/x.txt").writeText("X")
        closeWhenWatched("fresh")
        first.reconcileAfterOverflow(mirror, device.treeUri, first.session)
        assertEquals(setOf("b.txt"), pending(), "the removal was not written down before the folder closed")

        nextOpen()

        assertFalse(device.exists("b.txt"), "the file deleted while events were lost was left on the device")
        assertFalse(File(mirror, "b.txt").exists(), "the next open copied the deleted file back")
        assertEquals("X", device.text("fresh/x.txt"), "the next open did not send what the rescan had not")
        assertEquals(emptySet<String>(), pending())
        noNotices()
    }

    @Test
    fun `a file deleted while a folder was renamed and events were lost is deleted on the device though the folder closed then`() {
        device.addFile("dir/a.txt", "A")
        device.addFile("b.txt", "B")
        watching()

        // The renamed folder is watched again at its new name before its rename is queued, and the folder closes there.
        assertTrue(File(mirror, "dir").renameTo(File(mirror, "moved")))
        assertTrue(File(mirror, "b.txt").delete())
        closeWhenWatched("moved")
        first.reconcileAfterOverflow(mirror, device.treeUri, first.session)
        assertEquals(setOf("b.txt"), pending(), "the removal was not written down before the folder closed")

        nextOpen()

        assertFalse(device.exists("b.txt"), "the file deleted while events were lost was left on the device")
        assertFalse(File(mirror, "b.txt").exists(), "the next open copied the deleted file back")
        assertEquals(emptySet<String>(), pending())
    }

    @Test
    fun `a removal of a file the device never had is let go by the rescan, and every other is kept`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        device.addFile("rowonly.txt", "R")
        watching(holding = false)
        // Nothing is sent while the rescan looks: what is on its way stays on its way.
        first.session.holdTaking()
        // Written down as the watcher writes a removal it hears, with the event that would have sent it dropped by the
        // full queue: files made and deleted while events were lost, as a build or a test run makes them by the thousand.
        fun heardAndDropped(path: String, isDirectory: Boolean = false) =
            first.noteDeletePending(File(mirror, path), isDirectory, if (isDirectory) "(dev=0,ino=0)" else null)
        fun queued(path: String, type: SyncType) = assertTrue(
            awaitTrue { first.session.underway().any { it.type == type && it.localPath == File(mirror, path).path } },
            "precondition: no $type of $path was queued",
        )
        // A file being sent as the rescan looks.
        File(mirror, "sending.txt").writeText("S")
        fire(FileObserver.CREATE, "sending.txt")
        queued("sending.txt", SyncType.CREATE)
        assertEquals(File(mirror, "sending.txt").path, first.session.take(draining = true)?.localPath)
        assertTrue(File(mirror, "sending.txt").delete())
        heardAndDropped("sending.txt")
        heardAndDropped("burst-1.txt")
        // One whose upload is still queued, which finds nothing to send when it runs.
        File(mirror, "burst-2.txt").writeText("2")
        fire(FileObserver.CREATE, "burst-2.txt")
        queued("burst-2.txt", SyncType.CREATE)
        assertTrue(File(mirror, "burst-2.txt").delete())
        heardAndDropped("burst-2.txt")
        // A file the device holds, by its row and by the document the open listed.
        assertTrue(File(mirror, "b.txt").delete())
        heardAndDropped("b.txt")
        // A file the device holds by its row alone, as one in a folder an open could not list.
        assertTrue(File(mirror, "rowonly.txt").delete())
        synchronized(first.docIdCache) { first.docIdCache.remove("rowonly.txt") }
        heardAndDropped("rowonly.txt")
        // A file the write-back has made on the device, whose row is not written yet.
        first.cacheDocId(device.treeUri, "made.txt", "doc:made")
        heardAndDropped("made.txt")
        // A file whose delivery waits for its row.
        first.deliveredDuringSync[File(mirror, "receipt.txt").absolutePath] = "receipt"
        heardAndDropped("receipt.txt")
        // A file whose delete is on its way.
        File(mirror, "queued.txt").writeText("Q")
        assertTrue(File(mirror, "queued.txt").delete())
        fire(FileObserver.DELETE, "queued.txt")
        queued("queued.txt", SyncType.DELETE)
        // A path that holds a file again.
        File(mirror, "again.txt").writeText("again")
        heardAndDropped("again.txt")
        // A folder, which an open whose listing was cut short may still find on the device.
        heardAndDropped("gone-dir", isDirectory = true)
        // Another folder's.
        val other = File(root, "ba9876543210/x.txt")
        first.noteDeletePending(other, false, null)

        first.reconcileAfterOverflow(mirror, device.treeUri, first.session)
        first.session.finished()

        assertEquals(
            setOf(
                "b.txt", "rowonly.txt", "made.txt", "receipt.txt", "sending.txt", "queued.txt", "again.txt", "gone-dir",
                other.toRelativeString(mirror),
            ),
            pending(),
        )
    }

    @Test
    fun `a removal the rescan finds under a folder renamed while events were lost stays written down`() {
        device.addFile("dir/sub/a.txt", "A")
        device.addFile("dir/keep.txt", "K")
        watching()

        // Its row and the document the open listed still name it under the old name until the rename runs.
        assertTrue(File(mirror, "dir").renameTo(File(mirror, "moved")))
        assertTrue(File(mirror, "moved/sub/a.txt").delete())
        first.reconcileAfterOverflow(mirror, device.treeUri, first.session)

        assertEquals(setOf("moved/sub/a.txt"), pending())
    }

    @Test
    fun `a rescan lets go of no removal while the cache speaks for another folder`() {
        device.addFile("a.txt", "A")
        watching()
        first.noteDeletePending(File(mirror, "burst.txt"), false, null)

        // As the open of another folder does before the watch of this one is stopped.
        first.resetCache(mockk())
        first.reconcileAfterOverflow(mirror, device.treeUri, first.session)

        assertEquals(setOf("burst.txt"), pending())
    }

    /** Ends the first engine's watching as a stop does first, at the moment a watch of the folder [name] starts. */
    private fun closeWhenWatched(name: String) {
        first.directoryWatchFactory = { dir, _ ->
            object : OpenWatch {
                override fun start() {
                    if (dir.name == name) first.isWatching = false
                }
                override fun stop() = Unit
            }
        }
    }

    @Test
    fun `a deleted file another app changed is kept on the device at the next open, said so, and let go`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        watching()
        deletedUnsent("b.txt")
        // Dated before the removal: what the bytes say is all that tells the edit.
        device.editElsewhere("b.txt", "another app's edit")

        nextOpen()

        assertEquals("another app's edit", device.text("b.txt"), "a document another app changed was deleted")
        assertEquals(listOf("b.txt"), kept, "the person was not told the device kept the file")
        assertEquals(emptySet<String>(), pending(), "a delete the device declined was kept for the next open")
    }

    @Test
    fun `a deleted file another app wrote after the removal is fetched again and not deleted`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        first.wallClock = { 1_800_000_000_000L }
        watching()
        deletedUnsent("b.txt")
        device.editElsewhere("b.txt", "written later")
        checkNotNull(device.find("b.txt")).lastModified = 1_800_000_060_000L

        nextOpen()

        assertEquals("written later", device.text("b.txt"), "a document written after the removal was deleted")
        assertEquals("written later", File(mirror, "b.txt").readText(), "the later version did not reach the editor")
        assertEquals(emptySet<String>(), pending())
        noNotices()
    }

    @Test
    fun `a file made again at the path before the next open is not deleted`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        watching()
        deletedUnsent("b.txt")
        File(mirror, "b.txt").writeText("made again")

        nextOpen()

        assertTrue(device.deleteCalls.isEmpty(), "the device was asked to delete a path the person made again")
        assertTrue(device.exists("b.txt"))
        assertEquals(emptySet<String>(), pending())
    }

    @Test
    fun `a folder renamed whose rename never ran is not deleted at the next open`() {
        device.addFile("dir/a.txt", "A")
        watching()

        assertTrue(File(mirror, "dir").renameTo(File(mirror, "moved")))
        fire(FileObserver.MOVED_FROM or SafSyncEngine.IN_ISDIR, "dir")
        fire(FileObserver.MOVED_TO or SafSyncEngine.IN_ISDIR, "moved")
        assertEquals(setOf("dir"), pending(), "precondition: the departure was written down")

        nextOpen()

        assertTrue(device.deleteCalls.isEmpty(), "a folder renamed before the process died was deleted on the device")
        assertEquals("A", device.text("dir/a.txt"))
        assertEquals("A", File(mirror, "moved/a.txt").readText())
        assertEquals(emptySet<String>(), pending())
    }

    @Test
    fun `a delete the device refused at the next open is sent by the open after it`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        watching()
        deletedUnsent("b.txt")

        device.refuseDeletes = true
        nextOpen()
        device.refuseDeletes = false
        assertTrue(device.exists("b.txt"))
        assertEquals(listOf("b.txt"), refused, "the person was not told the delete was refused")
        assertEquals(setOf("b.txt"), pending(), "a delete the device refused was not kept for the next open")
        assertFalse(File(mirror, "b.txt").exists(), "the open copied back a file whose delete it was sending")

        nextOpen()

        assertFalse(device.exists("b.txt"), "the open after a refusal did not send the delete again")
        assertFalse(File(mirror, "b.txt").exists())
        assertEquals(emptySet<String>(), pending())
    }

    @Test
    fun `a delete whose provider stayed busy at the next open is sent by the open after it`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        watching()
        deletedUnsent("b.txt")
        val docUri = DocumentsContract.buildDocumentUriUsingTree(device.treeUri, checkNotNull(device.find("b.txt")).id)

        val claim = checkNotNull(SafSyncEngine.claimProviderMutation(docUri)) { "precondition: the provider was free" }
        try {
            nextOpen { it.providerClaimWaitMs = 50L }
        } finally {
            SafSyncEngine.releaseProviderMutation(claim)
        }
        assertTrue(device.exists("b.txt"))
        assertEquals(listOf("b.txt"), busy, "the person was not told the provider was busy")
        assertEquals(setOf("b.txt"), pending(), "a delete the provider was too busy for was not kept for the next open")

        nextOpen()

        assertFalse(device.exists("b.txt"), "the open after a busy provider did not send the delete again")
        assertEquals(emptySet<String>(), pending())
    }

    @Test
    fun `a removal no open could send is offered at three opens and let go at the fourth`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        watching()
        deletedUnsent("b.txt")

        // Each open leaves the removal to a replay that never runs, and keeps the row that vouches for the device's copy.
        repeat(SafSyncEngine.MAX_DELETE_TRIES) { open ->
            nextOpen(sending = false)
            assertFalse(File(mirror, "b.txt").exists(), "open ${open + 1} copied back a removal it was to send")
            assertEquals(open + 1, journal().getValue("b.txt").tries)
        }
        nextOpen(sending = false)

        assertEquals("B", File(mirror, "b.txt").readText(), "a removal no open could send was kept for ever")
        assertTrue(device.exists("b.txt"))
        assertEquals(emptySet<String>(), pending())
    }

    @Test
    fun `a file the open itself removed is fetched again when it comes back on the device`() {
        device.addFile("a.txt", "A")
        device.addFile("x.txt", "X")
        watching(holding = false)
        // Another app removes it, and the next open of the folder removes its copy, hearing the removal it made.
        device.removeElsewhere("x.txt")
        first.pauseWatching()
        runBlocking { first.initialSync(device.treeUri, mirror, recordChanges = true) { _, _ -> } }
        assertFalse(File(mirror, "x.txt").exists(), "precondition: the open removed the copy the device no longer lists")
        fire(FileObserver.DELETE, "x.txt")
        // The process dies before the watcher starts, and the file comes back on the device with the same bytes.
        device.addFile("x.txt", "X")

        nextOpen()

        assertEquals("X", device.text("x.txt"), "a file the open had removed itself was deleted when it came back")
        assertEquals("X", File(mirror, "x.txt").readText(), "a file back on the device was not fetched")
        assertTrue(device.deleteCalls.isEmpty())
        assertEquals(emptySet<String>(), pending())
    }

    @Test
    fun `an open that died while it kept both versions of a file deletes nothing at the next open`() {
        device.addFile("a.txt", "A")
        device.addFile("x.txt", "X")
        watching(holding = false)
        first.pauseWatching()
        // Changed on both sides while the folder was closed: the open keeps one of them under another name.
        File(mirror, "x.txt").writeText("edited in the editor")
        device.editElsewhere("x.txt", "edited elsewhere")
        val died = runCatching {
            runBlocking {
                first.initialSync(device.treeUri, mirror, recordChanges = true) { done, total ->
                    if (done == total) throw IllegalStateException("the process died")
                }
            }
        }
        assertTrue(died.isFailure, "precondition: the open was cut short")

        nextOpen()

        assertTrue(device.deleteCalls.isEmpty(), "what the open moved for itself was taken for a removal")
        assertTrue(
            device.childNames("").any { device.text(it) == "edited elsewhere" },
            "the device's version was lost: ${device.childNames("")}",
        )
        assertEquals(emptySet<String>(), pending())
    }

    @Test
    fun `a folder rename that lands takes the departure's line with it`() {
        device.addFile("dir/a.txt", "A")
        first.monotonicClock = { 0L }
        watching(holding = false)

        assertTrue(File(mirror, "dir").renameTo(File(mirror, "moved")))
        fire(FileObserver.MOVED_FROM or SafSyncEngine.IN_ISDIR, "dir")
        fire(FileObserver.MOVED_TO or SafSyncEngine.IN_ISDIR, "moved")

        assertTrue(awaitTrue { device.exists("moved/a.txt") }, "precondition: the rename reached the device")
        assertTrue(awaitTrue { pending().isEmpty() }, "a departure a rename claimed was left in the journal: ${pending()}")
    }

    // The kernel's queue of file events drops what comes once it is full, and `FileObserver` never says so: three
    // programs renaming files in a folder a switch had left, while another folder opened, lost the events of three of
    // the four files deleted meanwhile, and the next open copied those three back. [EventQueueProbe] tells of the loss.

    @Test
    fun `a file deleted while a switch had left the folder and the kernel dropped its event is deleted on the device at the next open`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        probing()
        watching(holding = false)
        first.pauseWatching()

        assertTrue(File(mirror, "b.txt").delete())
        eventsLost()
        otherFolderWatched()
        assertEquals(emptySet<String>(), pending(), "the copy was read before the events queued for the folder had arrived")
        probesArrive()
        assertEquals(setOf("b.txt"), pending(), "the removal whose event was lost was not written down")
        first.pauseWatching()

        nextOpen()

        assertFalse(device.exists("b.txt"), "the file whose event the kernel dropped was left on the device")
        assertFalse(File(mirror, "b.txt").exists(), "the next open copied the deleted file back")
        assertEquals("A", device.text("a.txt"))
        assertEquals(emptySet<String>(), pending())
        noNotices()
    }

    @Test
    fun `a file missing from the folder a switch had left is copied back when no event of it was lost`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        probing()
        // Lost before this folder was watched, which is no loss of the switch's recording of it.
        eventsLost()
        watching(holding = false)
        first.pauseWatching()

        // Gone without an event while none was lost: nothing says the person removed it, as for a folder past the cap.
        assertTrue(File(mirror, "b.txt").delete())
        otherFolderWatched()
        probesArrive()
        first.pauseWatching()
        assertEquals(emptySet<String>(), pending(), "a removal was written down though no event was lost")

        nextOpen()

        assertEquals("B", device.text("b.txt"))
        assertEquals("B", File(mirror, "b.txt").readText(), "the next open did not copy the file back")
    }

    @Test
    fun `a folder deleted while a switch had left the folder and its events were lost is deleted on the device at the next open`() {
        device.addFile("dir/a.txt", "A")
        device.addFile("dir/sub/b.txt", "B")
        device.addFile("keep.txt", "K")
        probing()
        watching(holding = false)
        first.pauseWatching()

        assertTrue(File(mirror, "dir").deleteRecursively())
        eventsLost()
        otherFolderWatched()
        probesArrive()
        assertEquals(setOf("dir"), pending(), "the folder whose events were lost was not written down, alone")
        first.pauseWatching()

        nextOpen()

        assertFalse(device.exists("dir"), "the folder whose events the kernel dropped was left on the device")
        assertFalse(File(mirror, "dir").exists(), "the next open copied the deleted folder back")
        assertEquals("K", device.text("keep.txt"))
        assertEquals(emptySet<String>(), pending())
        noNotices()
    }

    @Test
    fun `a folder renamed while a switch had left the folder and its events were lost keeps its files on the device`() {
        device.addFile("dir/x.txt", "X")
        device.addFile("keep.txt", "K")
        probing()
        watching(holding = false)
        first.pauseWatching()

        // Its files sent as deletes would leave the device the folder's `.git`, which nothing writes back, alone.
        assertTrue(File(mirror, "dir").renameTo(File(mirror, "moved")))
        eventsLost()
        otherFolderWatched()
        probesArrive()
        assertFalse("dir/x.txt" in pending(), "a file of the folder renamed while events were lost was written down as removed")
        first.pauseWatching()

        nextOpen()

        assertEquals("X", device.text("dir/x.txt"), "the folder renamed while its events were lost lost its files on the device")
        assertTrue(device.deleteCalls.isEmpty(), "a delete was sent for the renamed folder: ${device.deleteCalls}")
        assertEquals("K", device.text("keep.txt"))
        assertEquals(emptySet<String>(), pending())
    }

    @Test
    fun `a file deleted while a switch had left the folder is deleted on the device when the folder opens before its events arrived`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        probing()
        first.fenceWaitMs = 50
        watching(holding = false)
        first.pauseWatching()

        // The events queued for the folder have not arrived when it opens again: none of them can be shown not lost.
        assertTrue(File(mirror, "b.txt").delete())
        runBlocking { first.initialSync(device.treeUri, mirror, recordChanges = true) { _, _ -> } }
        first.replayChangesDuringOpen(checkNotNull(first.takeChangesDuringOpen(mirror)), mirror, device.treeUri)
        first.runWriteBackLoop { false }

        assertFalse(device.exists("b.txt"), "the file deleted before the folder's events arrived was left on the device")
        assertFalse(File(mirror, "b.txt").exists(), "opening the folder again copied the deleted file back")
        assertEquals(emptySet<String>(), pending())
        noNotices()
    }

    @Test
    fun `a file deleted while the folder was watched and the kernel dropped its event is deleted on the device`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        probing()
        watching(holding = false)

        assertTrue(File(mirror, "b.txt").delete())
        eventsLost()

        assertTrue(awaitTrue { !device.exists("b.txt") }, "the file whose event the kernel dropped was left on the device")
        assertEquals("A", device.text("a.txt"))
        assertTrue(awaitTrue { pending().isEmpty() }, "the removal sent was left in the journal: ${pending()}")
        noNotices()
        first.stopWatching()
        probesArrive()
        first.shutdown()
        assertFalse(probeDir.exists(), "the probe outlived the engine's teardown")
    }

    @Test
    fun `a file deleted while the folder was watched, whose rescan a switch cut short, is deleted on the device at the next open`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        probing()
        watching(holding = false)

        // A rescan is already waiting when the loss shows, and the switch comes before it runs.
        assertTrue(File(mirror, "b.txt").delete())
        first.session.overflowPending.set(true)
        eventsLost()
        first.pauseWatching()
        otherFolderWatched()
        probesArrive()
        assertEquals(setOf("b.txt"), pending(), "the removal the cut rescan would have found was not written down")
        first.pauseWatching()

        nextOpen()

        assertFalse(device.exists("b.txt"), "the file whose event the kernel dropped was left on the device")
        assertFalse(File(mirror, "b.txt").exists(), "the next open copied the deleted file back")
        assertEquals(emptySet<String>(), pending())
        noNotices()
    }

    @Test
    fun `a file missing once the open was done is copied back when no event of it was lost`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        probing()
        // Lost before this folder opened, which is no loss of the open's recording.
        eventsLost()
        runBlocking { first.initialSync(device.treeUri, mirror, recordChanges = true) { _, _ -> } }

        assertTrue(File(mirror, "b.txt").delete())
        first.startWatching(mirror, device.treeUri)
        first.stopWatching()
        probesArrive()
        assertEquals(emptySet<String>(), pending(), "a removal was written down though no event was lost")

        nextOpen()

        assertEquals("B", device.text("b.txt"))
        assertEquals("B", File(mirror, "b.txt").readText(), "the next open did not copy the file back")
    }

    @Test
    fun `a file deleted while an open that then failed ran, its event lost, is copied back at the next open and nothing is deleted`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        probing()
        runBlocking { first.initialSync(device.treeUri, mirror) { _, _ -> } }

        val failure = runCatching {
            runBlocking {
                first.initialSync(device.treeUri, mirror, recordChanges = true) { _, _ ->
                    if (File(mirror, "b.txt").delete()) {
                        eventsLost()
                        throw IllegalStateException("the provider went away")
                    }
                }
            }
        }.exceptionOrNull()
        assertEquals("the provider went away", failure?.message, "precondition: the open did not fail as arranged")
        probesArrive()
        // The open failed before its record named what the device holds, so the record cannot tell this removal from
        // one the device was already sent, and nothing is inferred from it.
        assertEquals(emptySet<String>(), pending(), "a removal was inferred from a record no open had made complete")

        nextOpen()

        assertEquals("B", device.text("b.txt"))
        assertEquals("B", File(mirror, "b.txt").readText(), "the next open did not copy the file back")
        assertTrue(device.deleteCalls.isEmpty())
        noNotices()
    }

    @Test
    fun `a file deleted once the open was done, its event lost, is deleted on the device at the next open though no watcher took over`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        probing()
        runBlocking { first.initialSync(device.treeUri, mirror, recordChanges = true) { _, _ -> } }

        // A stop ends the open's recording before any watcher takes it over.
        assertTrue(File(mirror, "b.txt").delete())
        eventsLost()
        first.stopWatching()
        probesArrive()
        assertEquals(setOf("b.txt"), pending(), "the removal the open's recording lost was not written down")

        nextOpen()

        assertFalse(device.exists("b.txt"), "the file whose event the kernel dropped was left on the device")
        assertFalse(File(mirror, "b.txt").exists(), "the next open copied the deleted file back")
        assertEquals(emptySet<String>(), pending())
        noNotices()
    }

    @Test
    fun `a file deleted once the open was done, whose event the kernel dropped, is deleted on the device when the watcher takes over`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        probing()
        var unsent = 0
        first.onOpenChangesUnsent = { _, _ -> unsent++ }
        runBlocking { first.initialSync(device.treeUri, mirror, recordChanges = true) { _, _ -> } }

        assertTrue(File(mirror, "b.txt").delete())
        eventsLost()
        first.startWatching(mirror, device.treeUri)

        assertTrue(awaitTrue { !device.exists("b.txt") }, "the file whose event the open's recording lost was left on the device")
        assertTrue(awaitTrue { pending().isEmpty() }, "the removal sent was left in the journal: ${pending()}")
        assertEquals(0, unsent, "the lost events were told of as changes not sent, though the rescan sends them")
        noNotices()
    }

    @Test
    fun `a folder deleted while a switch that failed had left the folder, its events lost, is deleted on the device at the next open`() {
        device.addFile("dir/a.txt", "A")
        device.addFile("dir/b.txt", "B")
        device.addFile("keep.txt", "K")
        probing()
        watching(holding = false)
        first.pauseWatching()

        assertTrue(File(mirror, "dir").deleteRecursively())
        eventsLost()
        // The other folder did not open, which left the cache speaking for it, and this folder's watcher is put back.
        first.resetCache(mockk(relaxed = true))
        first.startWatching(mirror, device.treeUri)
        assertTrue(awaitTrue { "dir" in pending() }, "the folder whose events the switch's recording lost was not written down")
        first.stopWatching()

        nextOpen()

        assertFalse(device.exists("dir"), "the folder whose events the kernel dropped was left on the device")
        assertFalse(File(mirror, "dir").exists(), "the next open copied the deleted folder back")
        assertEquals("K", device.text("keep.txt"))
        assertEquals(emptySet<String>(), pending())
        noNotices()
    }

    @Test
    fun `a file deleted after a switch that failed put the watcher back, its event lost, is deleted on the device at the next open`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        probing()
        watching(holding = false)
        first.pauseWatching()
        first.resetCache(mockk(relaxed = true))
        first.startWatching(mirror, device.treeUri)

        // The cache the failed switch emptied does not know the document, so the rescan cannot send its delete now.
        assertTrue(File(mirror, "b.txt").delete())
        eventsLost()
        assertTrue(awaitTrue { "b.txt" in pending() }, "the removal the rescan cannot send was not written down")
        first.stopWatching()

        nextOpen()

        assertFalse(device.exists("b.txt"), "the file whose event the kernel dropped was left on the device")
        assertFalse(File(mirror, "b.txt").exists(), "the next open copied the deleted file back")
        assertEquals(emptySet<String>(), pending())
        noNotices()
    }

    @Test
    fun `a file deleted as the folder closed, whose event arrives after the watcher stopped, is deleted on the device at the next open`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        watching()

        // The kernel had queued the event before the stop, and hands it to the watch once the watcher has stopped.
        assertTrue(File(mirror, "b.txt").delete())
        first.shutdown()
        fire(FileObserver.DELETE, "b.txt")
        assertEquals(setOf("b.txt"), pending(), "the removal heard after the stop was not written down")

        nextOpen()

        assertFalse(device.exists("b.txt"), "the file deleted as the folder closed was left on the device")
        assertFalse(File(mirror, "b.txt").exists(), "the next open copied the deleted file back")
        assertEquals(emptySet<String>(), pending())
        noNotices()
    }

    @Test
    fun `a folder deleted as the folder closed, whose events arrive after the watcher stopped, is deleted on the device at the next open`() {
        device.addFile("dir/a.txt", "A")
        device.addFile("keep.txt", "K")
        watching()

        // Its identity goes with its line, which is what tells the next open it was not renamed.
        assertTrue(File(mirror, "dir").deleteRecursively())
        first.shutdown()
        fire(FileObserver.DELETE, "dir/a.txt")
        fire(FileObserver.DELETE or SafSyncEngine.IN_ISDIR, "dir")
        assertEquals(setOf("dir/a.txt", "dir"), pending(), "the removals heard after the stop were not written down")

        nextOpen()

        assertFalse(device.exists("dir"), "the folder deleted as the folder closed was left on the device")
        assertFalse(File(mirror, "dir").exists(), "the next open copied the deleted folder back")
        assertEquals("K", device.text("keep.txt"))
        assertEquals(emptySet<String>(), pending())
        noNotices()
    }

    @Test
    fun `a file deleted before the folder closed, whose event the kernel dropped, is deleted on the device at the next open`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        val queue = probing()
        watching()

        // The loss shows only once the folder has closed: the probe written before the close never arrives.
        assertTrue(File(mirror, "b.txt").delete())
        repeat(EventQueueProbe.PROBE_EVERY.toInt()) { queue.delivered() }
        first.shutdown()
        assertEquals(emptySet<String>(), pending(), "the copy was read before the events queued for the folder had arrived")
        arrive(probes().last())
        assertEquals(setOf("b.txt"), pending(), "the removal whose event was lost was not written down")
        assertFalse(probeDir.exists(), "the probe outlived the engine's teardown")

        nextOpen()

        assertFalse(device.exists("b.txt"), "the file whose event the kernel dropped was left on the device")
        assertFalse(File(mirror, "b.txt").exists(), "the next open copied the deleted file back")
        assertEquals(emptySet<String>(), pending())
        noNotices()
    }

    // A process that dies while a folder is watched takes the events still in the kernel's queue with it, and the
    // probe on its way: the folder's mark tells the next open, which writes down what the copy no longer holds.

    private val markDir by lazy { File(filesDir, SafSyncEngine.WATCH_MARK_DIR) }

    private fun marks(): List<String> = markDir.list().orEmpty().filter { it.startsWith("${mirror.name}.") }

    @Test
    fun `a file deleted while the folder was watched is deleted on the device at the next open after the process died`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        watching()
        val mark = marks().single()

        // Its event never reaches the watcher: the process dies with it in the kernel's queue.
        assertTrue(File(mirror, "b.txt").delete())
        nextOpen()

        assertFalse(device.exists("b.txt"), "the file deleted before the process died was left on the device")
        assertFalse(File(mirror, "b.txt").exists(), "the next open copied the deleted file back")
        assertEquals("A", device.text("a.txt"))
        assertEquals(emptySet<String>(), pending())
        assertFalse(mark in marks(), "the mark the dead process left outlived the open that read it")
        noNotices()
    }

    @Test
    fun `a file deleted during a switch is deleted on the device at the next open when the process died before its probe came back`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        probing()
        watching(holding = false)
        first.pauseWatching()

        assertTrue(File(mirror, "b.txt").delete())
        otherFolderWatched()
        // The process dies here, the probe after the folder's events still on its way.
        assertEquals(emptySet<String>(), pending(), "precondition: the removal was written down before its probe came back")
        nextOpen()

        assertFalse(device.exists("b.txt"), "the file deleted before the process died was left on the device")
        assertFalse(File(mirror, "b.txt").exists(), "the next open copied the deleted file back")
        assertEquals(emptySet<String>(), pending())
        noNotices()
    }

    @Test
    fun `a folder's mark goes from the open to the watcher, through a switch and back, and leaves with the watch's end`() {
        device.addFile("a.txt", "A")
        probing()
        runBlocking { first.initialSync(device.treeUri, mirror, recordChanges = true) { _, _ -> } }
        val mark = marks().single()
        first.startWatching(mirror, device.treeUri)
        assertEquals(listOf(mark), marks(), "the watcher did not take over the open's mark")

        first.pauseWatching()
        assertEquals(listOf(mark), marks(), "the switch did not carry the folder's mark")
        // The other folder did not open, and the watcher is put back.
        first.startWatching(mirror, device.treeUri)
        assertEquals(listOf(mark), marks(), "the watcher put back did not keep the folder's mark")

        first.stopWatching()
        assertEquals(listOf(mark), marks(), "the mark went before the events queued for the folder had arrived")
        probesArrive()
        assertEquals(emptyList<String>(), marks(), "the mark outlived the watch's end")
    }

    // The record keeps rows that name no copy for reasons of its own, and the mark says which, so a death leaves
    // nothing to be sent that the person did not remove.

    /** The length the record's row of [path] names, or null where it has none. */
    private fun recordedLength(path: String): Long? =
        File(mirror.path + SafSyncEngine.SYNCED_RECORD_SUFFIX).readLines()
            .firstOrNull { it.substringBefore('\t') == path }?.split('\t')?.getOrNull(2)?.toLongOrNull()

    private fun sentDelete(path: String) {
        assertTrue(File(mirror, path).delete())
        fire(FileObserver.DELETE, path)
        assertTrue(awaitTrue { !device.exists(path) && pending().isEmpty() }, "precondition: the delete of $path was not sent")
    }

    /** The file at [path] is made in the editor and the watcher sends it, row and all. */
    private fun madeAndSent(path: String, text: String) {
        File(mirror, path).writeText(text)
        fire(FileObserver.CREATE, path)
        assertTrue(
            awaitTrue { device.text(path) == text && first.session.underway().isEmpty() },
            "precondition: $path was not sent",
        )
    }

    @Test
    fun `a file whose delete was sent and that another app put back is kept at the next open after the process died`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        watching(holding = false)
        sentDelete("b.txt")

        // The record keeps the row until the next open. Another app puts the same file back, and the process dies.
        device.addFile("b.txt", "B")
        nextOpen()

        assertEquals("B", device.text("b.txt"), "a file put back after its delete was sent was deleted again")
        assertEquals("B", File(mirror, "b.txt").readText(), "the file put back was not fetched")
        assertEquals(1, device.deleteCalls.size)
        noNotices()
    }

    @Test
    fun `a file deleted and sent, made again and sent, then deleted before the process died is deleted on the device at the next open`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        watching(holding = false)
        sentDelete("b.txt")
        madeAndSent("b.txt", "B again")

        // Its event never reaches the watcher: the process dies with it in the kernel's queue.
        assertTrue(File(mirror, "b.txt").delete())
        nextOpen()

        assertFalse(device.exists("b.txt"), "the file deleted again before the process died was left on the device")
        assertFalse(File(mirror, "b.txt").exists(), "the next open copied the deleted file back")
        assertEquals(emptySet<String>(), pending())
        noNotices()
    }

    @Test
    fun `a file in a folder made after the open, deleted before the process died, is deleted on the device at the next open`() {
        device.addFile("a.txt", "A")
        watching(holding = false)
        assertTrue(File(mirror, "new").mkdir())
        fire(FileObserver.CREATE or SafSyncEngine.IN_ISDIR, "new")
        assertTrue(
            awaitTrue { device.exists("new") && deliveries.containsKey(File(mirror, "new").absolutePath) },
            "precondition: the folder made after the open was not made on the device and watched",
        )
        madeAndSent("new/n.txt", "N")

        assertTrue(File(mirror, "new/n.txt").delete())
        nextOpen()

        assertFalse(device.exists("new/n.txt"), "the file deleted before the process died was left on the device")
        assertFalse(File(mirror, "new/n.txt").exists(), "the next open copied the deleted file back")
        assertEquals(emptySet<String>(), pending())
        noNotices()
    }

    @Test
    fun `a file made in a folder empty at its first open, deleted before the process died, is deleted on the device at the next open`() {
        watching(holding = false)
        madeAndSent("n.txt", "N")

        assertTrue(File(mirror, "n.txt").delete())
        nextOpen()

        assertFalse(device.exists("n.txt"), "the file deleted before the process died was left on the device")
        assertFalse(File(mirror, "n.txt").exists(), "the next open copied the deleted file back")
        noNotices()
    }

    @Test
    fun `a file made in a folder still empty at its second open, deleted before the process died, is deleted on the device at the next open`() {
        watching(holding = false)
        first.stopWatching()
        // The device lists nothing, which proves nothing, and the record stays as it is.
        watching(holding = false)
        madeAndSent("n.txt", "N")

        assertTrue(File(mirror, "n.txt").delete())
        nextOpen()

        assertFalse(device.exists("n.txt"), "the file deleted before the process died was left on the device")
        assertFalse(File(mirror, "n.txt").exists(), "the next open copied the deleted file back")
        noNotices()
    }

    @Test
    fun `a row the open kept for a copy already gone is not taken for a removal at the next open after the process died`() {
        device.addFile("sub/a.txt", "A")
        device.addFile("sub/b.txt", "B")
        device.addFile("keep.txt", "K")
        watching(holding = false)
        first.stopWatching()
        // Gone from the copy while nothing watched it, and from the device. A removal's copy, of bytes a document the
        // device lists holds, appears beside it while the next open lists the folder, and the open keeps the row for
        // that copy to settle.
        assertTrue(File(mirror, "sub/a.txt").delete())
        device.removeElsewhere("sub/a.txt")
        var captured = false
        device.onListed = {
            if (!captured) File(mirror, "sub/" + SafSyncEngine.removalCaptureName()).writeText("B")
            captured = true
        }
        runBlocking { first.initialSync(device.treeUri, mirror, recordChanges = true) { _, _ -> } }
        device.onListed = null
        assertEquals(1L, recordedLength("sub/a.txt"), "precondition: the open did not keep the row of the copy already gone")

        // The process dies, and another app puts the same file back.
        device.addFile("sub/a.txt", "A")
        nextOpen()

        assertEquals("A", device.text("sub/a.txt"), "a row kept for a copy already gone was taken for a removal")
        assertTrue(device.deleteCalls.isEmpty())
    }

    @Test
    fun `a file whose delete was sent and that another app put back is kept after an open that could not list its folder died`() {
        device.addFile("sub/a.txt", "A")
        device.addFile("sub/b.txt", "B")
        device.addFile("keep.txt", "K")
        watching(holding = false)
        sentDelete("sub/a.txt")
        first.stopWatching()
        // The next open cannot list the folder, so the row the sent delete left is carried as it stands.
        val sub = checkNotNull(device.find("sub")).id
        device.onListed = { if (it == sub) throw IOException("offline") }
        runBlocking { first.initialSync(device.treeUri, mirror, recordChanges = true) { _, _ -> } }
        device.onListed = null
        assertEquals(1L, recordedLength("sub/a.txt"), "precondition: the open did not carry the row the sent delete left")

        // The process dies, and another app puts the same file back.
        device.addFile("sub/a.txt", "A")
        nextOpen()

        assertEquals("A", device.text("sub/a.txt"), "a file put back after its delete was sent was deleted again")
        assertEquals(1, device.deleteCalls.size)
    }

    @Test
    fun `a file deleted after an open that could not list a folder, its event lost, is deleted on the device at the next open after the process died`() {
        device.addFile("sub/a.txt", "A")
        device.addFile("keep.txt", "K")
        runBlocking { first.initialSync(device.treeUri, mirror) { _, _ -> } }
        val sub = checkNotNull(device.find("sub")).id
        device.onListed = { if (it == sub) throw IOException("offline") }
        runBlocking { first.initialSync(device.treeUri, mirror, recordChanges = true) { _, _ -> } }
        device.onListed = null

        assertTrue(File(mirror, "keep.txt").delete())
        nextOpen()

        assertFalse(device.exists("keep.txt"), "the file deleted before the process died was left on the device")
        assertFalse(File(mirror, "keep.txt").exists(), "the next open copied the deleted file back")
        assertEquals("A", device.text("sub/a.txt"))
        noNotices()
    }

    @Test
    fun `an open that could not write its record does not mark the folder`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        runBlocking { first.initialSync(device.treeUri, mirror) { _, _ -> } }
        device.removeElsewhere("b.txt")
        // Where the record is written before it takes its place.
        assertTrue(File(mirror.path + SafSyncEngine.SYNCED_RECORD_SUFFIX + SafSyncEngine.PARTIAL_SUFFIX).mkdir())

        runBlocking { first.initialSync(device.treeUri, mirror, recordChanges = true) { _, _ -> } }

        assertFalse(File(mirror, "b.txt").exists(), "precondition: the open did not remove the copy the device no longer lists")
        assertEquals(emptyList<String>(), marks(), "the folder was marked though its record still names what the open removed")
    }

    @Test
    fun `a rescan after lost events does not write down a file whose delete was sent and that another app put back`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        watching(holding = false)
        sentDelete("b.txt")
        device.addFile("b.txt", "B")

        first.reconcileAfterOverflow(mirror, device.treeUri, first.session)

        assertEquals(emptySet<String>(), pending(), "the rescan wrote down a removal the device had been sent")
    }

    @Test
    fun `a rescan after lost events writes a removal it finds down once, with the copy the device last had from the engine`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        watching()
        // Its event never reaches the watcher.
        assertTrue(File(mirror, "b.txt").delete())

        first.reconcileAfterOverflow(mirror, device.treeUri, first.session)

        val line = SafSyncEngine.escapeRecordPath(File(mirror, "b.txt").absolutePath)
        val written = first.deleteJournal().readLines().count { it.startsWith("A\t$line\t") }
        // Every line is read again by each open, about a second for 40,000 of them.
        assertEquals(1, written, "the rescan wrote the removal down more than once")
        assertTrue(journal()["b.txt"]?.deviceCopy() != null, "the removal lost the copy the device last had from the engine")
    }

    @Test
    fun `a removal sent while the folder's mark cannot be written to keeps its line for the next open`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        watching(holding = false)
        val mark = File(markDir, marks().single())
        assertTrue(mark.delete() && mark.mkdir())

        assertTrue(File(mirror, "b.txt").delete())
        fire(FileObserver.DELETE, "b.txt")

        assertTrue(awaitTrue { !device.exists("b.txt") && first.session.underway().isEmpty() }, "precondition: the delete was not sent")
        assertEquals(setOf("b.txt"), pending(), "the line went though the mark could not say the removal was done with")
    }

    @Test
    fun `a file deleted while the journal could not be written is deleted on the device at the next open after the process died`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        watching()
        // A full disk, as far as the journal's writer can tell.
        val journal = first.deleteJournal()
        assertTrue((!journal.exists() || journal.delete()) && journal.mkdir())

        deletedUnsent("b.txt")
        // The process dies with the delete still queued, and the next one finds room again.
        assertTrue(journal.delete(), "precondition: the journal's place was not given back")
        nextOpen()

        assertFalse(device.exists("b.txt"), "a file deleted while its removal could not be written down came back")
        assertFalse(File(mirror, "b.txt").exists(), "the next open copied the deleted file back")
        assertEquals("A", device.text("a.txt"))
        noNotices()
    }

    @Test
    fun `a rename that lands while the folder's mark cannot be written to keeps the departure's line for the next open`() {
        device.addFile("dir/a.txt", "A")
        first.monotonicClock = { 0L }
        watching(holding = false)
        val mark = File(markDir, marks().single())
        assertTrue(mark.delete() && mark.mkdir())

        assertTrue(File(mirror, "dir").renameTo(File(mirror, "moved")))
        fire(FileObserver.MOVED_FROM or SafSyncEngine.IN_ISDIR, "dir")
        fire(FileObserver.MOVED_TO or SafSyncEngine.IN_ISDIR, "moved")

        assertTrue(
            awaitTrue { device.exists("moved/a.txt") && first.session.underway().isEmpty() },
            "precondition: the rename did not reach the device",
        )
        assertEquals(setOf("dir"), pending(), "the line went though the mark could not say the departure was done with")
    }

    @Test
    fun `a file renamed to the name of one whose delete was sent, then deleted before the process died, is deleted on the device at the next open`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        device.addFile("c.txt", "C")
        watching(holding = false)
        sentDelete("c.txt")
        assertTrue(File(mirror, "b.txt").renameTo(File(mirror, "c.txt")))
        fire(FileObserver.MOVED_FROM, "b.txt")
        fire(FileObserver.MOVED_TO, "c.txt")
        assertTrue(
            awaitTrue { device.text("c.txt") == "B" && !device.exists("b.txt") && first.session.underway().isEmpty() },
            "precondition: the rename did not reach the device",
        )

        assertTrue(File(mirror, "c.txt").delete())
        nextOpen()

        assertFalse(device.exists("c.txt"), "the file deleted before the process died was left on the device")
        assertFalse(File(mirror, "c.txt").exists(), "the next open copied the deleted file back")
        noNotices()
    }

    @Test
    fun `a file in a folder renamed to the name of one whose delete was sent, deleted before the process died, is deleted on the device at the next open`() {
        device.addFile("c/x.txt", "old")
        device.addFile("b/x.txt", "new")
        device.addFile("keep.txt", "K")
        first.monotonicClock = { 0L }
        watching(holding = false)
        sentDelete("c/x.txt")
        assertTrue(File(mirror, "c").delete())
        fire(FileObserver.DELETE or SafSyncEngine.IN_ISDIR, "c")
        assertTrue(
            awaitTrue { !device.exists("c") && first.session.underway().isEmpty() },
            "precondition: the delete of the folder was not sent",
        )
        // A folder, unlike a file, is renamed on the device as the folder it is, so its rows move with it.
        assertTrue(File(mirror, "b").renameTo(File(mirror, "c")))
        fire(FileObserver.MOVED_FROM or SafSyncEngine.IN_ISDIR, "b")
        fire(FileObserver.MOVED_TO or SafSyncEngine.IN_ISDIR, "c")
        assertTrue(
            awaitTrue { device.text("c/x.txt") == "new" && !device.exists("b") && first.session.underway().isEmpty() },
            "precondition: the rename did not reach the device",
        )

        // Its event never reaches the watcher: the process dies with it in the kernel's queue.
        assertTrue(File(mirror, "c/x.txt").delete())
        nextOpen()

        assertFalse(device.exists("c/x.txt"), "the file deleted before the process died was left on the device")
        assertFalse(File(mirror, "c/x.txt").exists(), "the next open copied the deleted file back")
        assertEquals("K", device.text("keep.txt"))
        noNotices()
    }

    @Test
    fun `an open marks the folder only once it has written its record`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        runBlocking { first.initialSync(device.treeUri, mirror) { _, _ -> } }
        var duringOpen: List<String>? = null

        runBlocking {
            first.initialSync(device.treeUri, mirror, recordChanges = true) { done, _ -> if (done == 1) duringOpen = marks() }
        }

        assertEquals(emptyList<String>(), duringOpen, "the folder was marked before the open's record could say what it holds")
        assertEquals(1, marks().size, "the open did not mark the folder once its record was written")
    }

    @Test
    fun `an open whose recording a stop ended while it ran leaves no mark`() {
        device.addFile("a.txt", "A")
        runBlocking { first.initialSync(device.treeUri, mirror) { _, _ -> } }
        var stopped = false
        // What a stop arriving during the open does to its recording.
        device.onListed = {
            if (!stopped) first.dropChangesDuringOpen()
            stopped = true
        }

        runBlocking { first.initialSync(device.treeUri, mirror, recordChanges = true) { _, _ -> } }
        device.onListed = null

        assertTrue(stopped, "precondition: the open listed nothing")
        assertEquals(emptyList<String>(), marks(), "an open whose recording had ended marked the folder")
    }

    @Test
    fun `an open leaves the mark of a watch of the folder in its own process to that watch`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        watching()
        val mark = marks().single()
        assertTrue(File(mirror, "b.txt").delete())

        // Another engine of the same process, as a screen made again while the old one closes, opens the folder.
        val other = prepare(SafSyncEngine(device.context)).apply { processToken = first.processToken }
        runBlocking { other.initialSync(device.treeUri, mirror, recordChanges = true) { _, _ -> } }

        assertTrue(mark in marks(), "an open took the mark of a watch still running in its process")
        assertEquals(emptySet<String>(), pending(), "a removal was inferred from the mark of a watch still running")
    }

    @Test
    fun `a mark the end of its watch took away is not made again by a later line`() {
        val mark = File(markDir.apply { mkdirs() }, "${mirror.name}.gone.1")

        assertTrue(first.appendMark(mark, listOf("D\tb.txt")))

        assertFalse(mark.exists(), "a line written after its watch ended made the mark again")
    }

    @Test
    fun `the lines of a mark a death left decide what is written down`() {
        for (dir in listOf("d", "w", "moved", "gone")) File(mirror, dir).mkdirs()
        val rows = listOf("x.txt", "t.txt", "q.txt", "d/y.txt", "w/k.txt", "moved/m.txt", "gone/g.txt")
        File(mirror.path + SafSyncEngine.SYNCED_RECORD_SUFFIX)
            .writeText((listOf(SafSyncEngine.RECORD_HEADER) + rows.map { "$it\t1\t1" }).joinToString("\n"))
        fun key(path: String) = checkNotNull(SafSyncEngine.directoryKeyOf(File(mirror, path))).toString()
        val lines = listOf(
            // Already gone when the record was complete, and removals the device was sent.
            "A\tt.txt", "D\tx.txt", "D\td/y.txt", "D\tw/k.txt",
            "W\t${key("")}\t", "W\t${key("d")}\td", "W\t${key("w")}\tw",
            // A name is watched for the last folder there, and a folder renamed while watched is watched where it went.
            "W\t(dev=0,ino=3)\tgone", "W\t${key("moved")}\tgone", "W\t${key("moved")}\tmoved", "W\t${key("gone")}\tgone",
            // A folder watched and gone, whose delete was sent; one whose delete was sent, made again and gone again.
            "W\t(dev=0,ino=2)\tz", "D\tz", "D\tr", "W\t(dev=0,ino=1)\tr",
            // Named by the record again, with what is under it; a folder watched again names only itself.
            "L\td", "W\t${key("w")}\tw",
        )
        // A death cut the last line off before its end.
        File(markDir.apply { mkdirs() }, "${mirror.name}.dead.1").writeText(lines.joinToString("") { "$it\n" } + "D\tq.txt")

        first.settleLeftMarks(mirror)

        assertEquals(setOf("q.txt", "d/y.txt", "moved/m.txt", "gone/g.txt", "r"), pending())
        assertEquals(emptyList<String>(), marks(), "the mark outlived what it told")
    }
}

/** How a test ends an open where a death would, past every handler that would carry on. */
private class ProcessDeath : Error("the process is gone")

/** The same cases on a provider whose document ids are their paths, as external storage gives them. */
class SafPendingDeletePathIdTest : SafPendingDeleteTest() {
    override val pathIds get() = true
}
