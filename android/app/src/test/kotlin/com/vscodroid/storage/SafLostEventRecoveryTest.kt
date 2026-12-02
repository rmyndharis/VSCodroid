package com.vscodroid.storage

import android.os.FileObserver
import io.mockk.every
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

/**
 * What the rescan after lost watcher events puts right.
 *
 * `FileObserver` never delivers the kernel's own overflow (its event carries watch descriptor -1, and the observer
 * registry holds no entry for that), so the one live trigger is this engine's own queue of observed events being
 * full. The rescan that followed compared the first 2000 entries of the mirror with the record and never looked for
 * a deletion: on a mirror past that size files were never sent, and a file deleted in the editor stayed on the
 * device and came back at the next open.
 *
 * Driven through [SafSyncEngine.reconcileAfterOverflow] on an engine that opened the folder for real, so the record,
 * the document cache and the digests are what an open leaves.
 */
class SafLostEventRecoveryTest {

    @TempDir
    lateinit var root: File

    private lateinit var mirror: File
    private lateinit var filesDir: File
    private val device = SafVirtualDevice()
    private lateinit var engine: SafSyncEngine

    /** What the engine kept on the device instead of deleting, by name and whether it was a folder. */
    private val kept = mutableListOf<Pair<String, Boolean>>()
    private val incomplete = mutableListOf<String>()

    @BeforeEach
    fun setUp() {
        mirror = File(root, "0123456789ab").apply { mkdirs() }
        filesDir = File(root, "files").apply { mkdirs() }
        engine = device.install(filesDir)
        engine.directoryWatchFactory = { _, _ ->
            object : OpenWatch {
                override fun start() = Unit
                override fun stop() = Unit
            }
        }
        engine.onKeptOnDevice = { file, isDirectory, _ -> kept += file.name to isDirectory }
        engine.onRescanIncomplete = { incomplete += it.name }
    }

    @AfterEach
    fun tearDown() {
        engine.shutdown()
        File(mirror.path + SafSyncEngine.SYNCED_RECORD_SUFFIX).delete()
        File(mirror.path + SafSyncEngine.SORTED_RECORD_SUFFIX).delete()
        unmockkAll()
    }

    private fun open() = runBlocking { engine.initialSync(device.treeUri, mirror) { _, _ -> } }

    /** The folder is being watched, as it is once an open has finished. */
    private fun rescan() {
        engine.isWatching = true
        engine.reconcileAfterOverflow(mirror, device.treeUri, engine.session)
    }

    private fun drain() = engine.runWriteBackLoop { false }

    private fun queued() = engine.session.queue.map { it.type to File(it.localPath).name }

    @Test
    fun `a file past the two thousandth entry is sent after lost events`() {
        // Sorted by name inside one directory, so the three that differ come after the first 2000 entries.
        val digest = ByteArray(32) { 1 }
        val names = (0 until 2105).map { "f%04d".format(it) }
        names.forEach { File(mirror, it).writeText("v$it") }
        File(mirror.path + SafSyncEngine.SYNCED_RECORD_SUFFIX).writeText(
            (listOf(SafSyncEngine.RECORD_HEADER) + names.take(2103).map {
                SafSyncEngine.recordLine(engine.identityLine(it, File(mirror, it)), digest)
            }).joinToString("\n"),
        )
        File(mirror, "f2102").writeText("edited while events were lost")
        engine.resetCache(device.treeUri)

        rescan()

        assertEquals(
            setOf("f2102", "f2103", "f2104"), queued().map { it.second }.toSet(),
            "files past the first 2000 entries of the mirror were never compared with the record, so a save " +
                "or a new file there was never sent after the events were lost",
        )
        assertTrue(incomplete.isEmpty(), "told of an incomplete rescan that completed")
    }

    @Test
    fun `a file deleted while events were lost is deleted on the device`() {
        device.addFile("a.txt", "A")
        val b = device.addFile("b.txt", "B")
        device.addFile("keep.txt", "K")
        open()
        assertTrue(File(mirror, "b.txt").delete())

        rescan()
        assertEquals(listOf(SyncType.DELETE to "b.txt"), queued())
        drain()

        assertEquals(listOf(b), device.deleteCalls, "the deletion made while events were lost never reached the device")
        assertFalse(device.exists("b.txt"))
        assertTrue(device.exists("a.txt") && device.exists("keep.txt"), "the rescan deleted a file nobody deleted")
        assertTrue(kept.isEmpty() && incomplete.isEmpty())
    }

    @Test
    fun `a deleted file another app changed is kept on the device and said so`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        open()
        device.editElsewhere("b.txt", "another app's edit")
        assertTrue(File(mirror, "b.txt").delete())

        rescan()
        drain()

        assertTrue(device.deleteCalls.isEmpty(), "a rescan deleted a document whose bytes it had not proved unchanged")
        assertEquals("another app's edit", device.text("b.txt"))
        assertEquals(listOf("b.txt" to false), kept)
    }

    @Test
    fun `a deletion the editor already sent is not sent again`() {
        device.addFile("a.txt", "A")
        val b = device.addFile("b.txt", "B")
        open()
        assertTrue(File(mirror, "b.txt").delete())
        engine.handleMirrorEvent(FileObserver.DELETE, File(mirror, "b.txt"), mirror, device.treeUri)
        drain()
        assertEquals(listOf(b), device.deleteCalls, "setup: the event's own delete did not reach the device")

        rescan()
        drain()

        assertEquals(listOf(b), device.deleteCalls, "a delete the engine had already sent was sent a second time")
        assertTrue(kept.isEmpty(), "the second delete found the document gone and told of a kept file")
    }

    @Test
    fun `a folder deleted while events were lost is deleted as a folder after its files`() {
        device.addFile("dir/a.txt", "A")
        device.addFile("dir/b.txt", "B")
        device.addFile("keep.txt", "K")
        open()
        assertTrue(File(mirror, "dir").deleteRecursively())

        rescan()
        val sent = queued()

        assertEquals(
            setOf(SyncType.DELETE to "a.txt", SyncType.DELETE to "b.txt", SyncType.DELETE to "dir"), sent.toSet(),
        )
        assertEquals("dir", sent.last().second, "the folder was deleted before the files in it were")
        drain()

        assertFalse(device.exists("dir"), "the folder deleted while events were lost is still on the device")
        assertTrue(device.exists("keep.txt"))
        assertTrue(kept.isEmpty() && incomplete.isEmpty())
    }

    @Test
    fun `a folder holding a file another app changed is kept, with that file`() {
        device.addFile("dir/a.txt", "A")
        device.addFile("dir/b.txt", "B")
        open()
        device.editElsewhere("dir/b.txt", "another app's edit")
        assertTrue(File(mirror, "dir").deleteRecursively())

        rescan()
        drain()

        assertFalse(device.exists("dir/a.txt"), "the unchanged file was kept as well")
        assertEquals("another app's edit", device.text("dir/b.txt"), "a rescan deleted a file another app had changed")
        assertTrue(device.exists("dir"), "the folder went with a file that was kept")
        assertEquals(setOf("b.txt" to false, "dir" to true), kept.toSet())
    }

    @Test
    fun `a file that is only between an unlink and a create is not deleted`() {
        device.addFile("b.txt", "B")
        open()
        assertTrue(File(mirror, "b.txt").delete())

        rescan()
        // The tool that unlinked it writes it again before the write-back thread reaches the job.
        File(mirror, "b.txt").writeText("B again")
        drain()

        assertTrue(device.deleteCalls.isEmpty(), "a file that was back in the mirror when its delete ran was deleted")
    }

    @Test
    fun `a folder that has left and awaits its rename is not deleted by the rescan`() {
        device.addFile("old/a.txt", "A")
        open()
        assertTrue(File(mirror, "old").renameTo(File(mirror, "new")))
        // The first half of a rename was seen, and the second was lost or has not been handled yet.
        engine.handleMirrorEvent(
            FileObserver.MOVED_FROM or SafSyncEngine.IN_ISDIR, File(mirror, "old"), mirror, device.treeUri,
        )

        rescan()
        drain()

        assertTrue(
            device.deleteCalls.isEmpty(),
            "the rescan deleted the files of a folder that was being renamed, ahead of the rename that would move them",
        )
        assertTrue(device.exists("old/a.txt"), "the device lost the folder before its rename was settled")
        assertEquals("A", device.text("new/a.txt"), "the folder at its new name was not sent")
    }

    @Test
    fun `a record that cannot be read ends the rescan with a notice and no deletion`() {
        device.addFile("a.txt", "A")
        open()
        File(mirror.path + SafSyncEngine.SYNCED_RECORD_SUFFIX).writeText("not a record this build wrote")
        assertTrue(File(mirror, "a.txt").delete())

        rescan()
        rescan()

        assertEquals(listOf(mirror.name), incomplete, "a rescan that could not tell what changed said nothing, or said it twice")
        assertTrue(queued().isEmpty())
    }

    @Test
    fun `a mirror that is not there proves nothing and deletes nothing`() {
        device.addFile("a.txt", "A")
        open()
        assertTrue(mirror.deleteRecursively())
        File(mirror.path + SafSyncEngine.SYNCED_RECORD_SUFFIX).let { assertTrue(it.isFile) }

        rescan()
        drain()

        assertTrue(device.deleteCalls.isEmpty(), "a mirror that had vanished emptied the device folder")
        assertEquals(listOf(mirror.name), incomplete)
    }

    @Test
    fun `a failure inside the rescan is told of and does not escape the observer thread`() {
        device.addFile("a.txt", "A")
        open()
        File(mirror, "new.txt").writeText("made while events were lost")
        every { android.provider.DocumentsContract.getTreeDocumentId(any()) } throws IllegalStateException("boom")

        rescan()

        assertEquals(listOf(mirror.name), incomplete, "a rescan that failed said nothing")
    }

    @Test
    fun `a rescan that ends because the folder was closed says nothing`() {
        device.addFile("a.txt", "A")
        open()
        assertTrue(File(mirror, "a.txt").delete())
        engine.isWatching = true
        val owner = engine.session
        engine.isWatching = false

        engine.reconcileAfterOverflow(mirror, device.treeUri, owner)

        assertTrue(incomplete.isEmpty() && queued().isEmpty())
    }
}
