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
        engines += this
    }

    /** The first engine opens the folder and watches it; [holding] keeps what it queues from being sent, as death does. */
    private fun watching(holding: Boolean = true) {
        runBlocking { first.initialSync(device.treeUri, mirror) { _, _ -> } }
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
        runBlocking { first.initialSync(device.treeUri, mirror, recordChanges = true) { _, _ -> } }
        assertFalse(File(mirror, "x.txt").exists(), "precondition: the open removed the copy the device no longer lists")
        // The kernel reports the move that took the copy away, and the process died before the open wrote its record.
        fire(FileObserver.MOVED_FROM, "x.txt")
        before.forEach { (file, bytes) -> if (bytes == null) file.delete() else file.writeBytes(bytes) }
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
}

/** How a test ends an open where a death would, past every handler that would carry on. */
private class ProcessDeath : Error("the process is gone")

/** The same cases on a provider whose document ids are their paths, as external storage gives them. */
class SafPendingDeletePathIdTest : SafPendingDeleteTest() {
    override val pathIds get() = true
}
