package com.vscodroid.storage

import android.os.FileObserver
import android.provider.DocumentsContract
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
 * A delete inside a folder whose rename is on its way to the device, as `mv a b && rm b/x` makes it: the delete's event
 * looks the file up while the device still holds it under the old name, and the rename lands before the event is
 * offered. Driven on the test's thread, so the order is the one the device listing hook sets.
 */
open class SafRenameThenDeleteTest {

    open val pathIds = false

    @TempDir
    lateinit var root: File

    private lateinit var mirror: File
    private val device = SafVirtualDevice(pathIds = pathIds)
    private lateinit var engine: SafSyncEngine
    private val refused = mutableListOf<String>()
    private val kept = mutableListOf<String>()

    @BeforeEach
    fun setUp() {
        mirror = File(root, "0123456789ab").apply { mkdirs() }
        engine = device.install(File(root, "files").apply { mkdirs() })
        engine.directoryWatchFactory = { _, _ ->
            object : OpenWatch {
                override fun start() = Unit
                override fun stop() = Unit
            }
        }
        engine.onDeleteRefused = { refused += it.name }
        engine.onKeptOnDevice = { file, _, _ -> kept += file.name }
    }

    @AfterEach
    fun tearDown() {
        engine.shutdown()
        File(mirror.path + SafSyncEngine.SYNCED_RECORD_SUFFIX).delete()
        File(mirror.path + SafSyncEngine.SORTED_RECORD_SUFFIX).delete()
        unmockkAll()
    }

    private fun drain() = engine.runWriteBackLoop { false }

    @Test
    fun `a file deleted in a folder whose rename lands during the delete's lookup is deleted on the device`() {
        device.addFile("a/x.txt", "X")
        device.addFile("a/y.txt", "Y")
        runBlocking { engine.initialSync(device.treeUri, mirror) { _, _ -> } }
        engine.isWatching = true
        assertTrue(File(mirror, "a").renameTo(File(mirror, "b")))
        engine.handleMirrorEvent(FileObserver.MOVED_FROM or SafSyncEngine.IN_ISDIR, File(mirror, "a"), mirror, device.treeUri)
        engine.handleMirrorEvent(FileObserver.MOVED_TO or SafSyncEngine.IN_ISDIR, File(mirror, "b"), mirror, device.treeUri)
        assertTrue(File(mirror, "b/x.txt").delete())
        // The rename is sent while the delete's lookup reads the device, which answers with what it read before.
        var landed = false
        device.onListed = {
            if (!landed) {
                landed = true
                drain()
            }
        }

        engine.handleMirrorEvent(FileObserver.DELETE, File(mirror, "b/x.txt"), mirror, device.treeUri)
        device.onListed = null
        assertTrue(landed, "setup: the delete did not read the device")
        assertTrue(device.exists("b/y.txt"), "setup: the rename did not land")
        drain()

        assertTrue(refused.isEmpty() && kept.isEmpty(), "the delete was refused or kept: $refused $kept")
        assertFalse(device.exists("b/x.txt"), "the file deleted in the renamed folder stayed on the device")
        assertTrue(device.exists("b/y.txt"), "the delete took more than the file")
    }

    @Test
    fun `an empty folder deleted in a folder whose rename is queued is deleted on the device`() {
        device.addFile("a/y.txt", "Y")
        device.addDir("a/x")
        runBlocking { engine.initialSync(device.treeUri, mirror) { _, _ -> } }
        engine.isWatching = true
        assertTrue(File(mirror, "a").renameTo(File(mirror, "b")))
        engine.handleMirrorEvent(FileObserver.MOVED_FROM or SafSyncEngine.IN_ISDIR, File(mirror, "a"), mirror, device.treeUri)
        engine.handleMirrorEvent(FileObserver.MOVED_TO or SafSyncEngine.IN_ISDIR, File(mirror, "b"), mirror, device.treeUri)
        assertTrue(File(mirror, "b/x").delete())
        engine.handleMirrorEvent(FileObserver.DELETE or SafSyncEngine.IN_ISDIR, File(mirror, "b/x"), mirror, device.treeUri)

        drain()

        assertTrue(refused.isEmpty() && kept.isEmpty(), "the delete was refused or kept: $refused $kept")
        assertFalse(device.exists("b/x"), "the empty folder deleted in the renamed folder stayed on the device")
        assertEquals("Y", device.text("b/y.txt"))
        assertFalse(device.exists("a"), "the device kept the folder under the name it had before the rename")
    }

    @Test
    fun `an empty folder another app put a file in, deleted in a folder whose rename is queued, is kept and said so`() {
        device.addFile("a/y.txt", "Y")
        device.addDir("a/x")
        runBlocking { engine.initialSync(device.treeUri, mirror) { _, _ -> } }
        engine.isWatching = true
        device.addFile("a/x/theirs.txt", "another app's file")
        assertTrue(File(mirror, "a").renameTo(File(mirror, "b")))
        engine.handleMirrorEvent(FileObserver.MOVED_FROM or SafSyncEngine.IN_ISDIR, File(mirror, "a"), mirror, device.treeUri)
        engine.handleMirrorEvent(FileObserver.MOVED_TO or SafSyncEngine.IN_ISDIR, File(mirror, "b"), mirror, device.treeUri)
        assertTrue(File(mirror, "b/x").delete())
        engine.handleMirrorEvent(FileObserver.DELETE or SafSyncEngine.IN_ISDIR, File(mirror, "b/x"), mirror, device.treeUri)

        drain()

        assertEquals("another app's file", device.text("b/x/theirs.txt"), "the delete took a file it never read")
        assertTrue("x" in kept, "the folder the device kept was not told of: $kept")
        assertEquals("Y", device.text("b/y.txt"))
    }

    @Test
    fun `a folder deleted right after a folder in it was moved out is deleted on the device`() {
        device.addFile("p/x.txt", "X")
        device.addFile("p/a/a.txt", "A")
        device.addFile("p/a/.git/config", "history")
        runBlocking { engine.initialSync(device.treeUri, mirror) { _, _ -> } }
        engine.isWatching = true
        assertTrue(File(mirror, "p/a").renameTo(File(mirror, "q")))
        engine.handleMirrorEvent(FileObserver.MOVED_FROM or SafSyncEngine.IN_ISDIR, File(mirror, "p/a"), mirror, device.treeUri)
        engine.handleMirrorEvent(FileObserver.MOVED_TO or SafSyncEngine.IN_ISDIR, File(mirror, "q"), mirror, device.treeUri)
        assertTrue(File(mirror, "p").deleteRecursively())
        engine.handleMirrorEvent(FileObserver.DELETE, File(mirror, "p/x.txt"), mirror, device.treeUri)
        engine.handleMirrorEvent(FileObserver.DELETE or SafSyncEngine.IN_ISDIR, File(mirror, "p"), mirror, device.treeUri)

        drain()

        assertTrue(refused.isEmpty() && kept.isEmpty(), "the delete was refused or kept: $refused $kept")
        assertFalse(device.exists("p"), "the deleted folder stayed on the device")
        assertTrue(device.exists("q/.git/config"), "the moved folder lost what the open never read")
        assertTrue(device.exists("q/a.txt"))
    }

    @Test
    fun `a folder deleted right after a folder in it was moved out keeps what the open never read when the move is refused`() {
        device.addFile("p/x.txt", "X")
        device.addFile("p/a/a.txt", "A")
        device.addFile("p/a/.git/config", "history")
        runBlocking { engine.initialSync(device.treeUri, mirror) { _, _ -> } }
        engine.isWatching = true
        every { DocumentsContract.renameDocument(any(), any(), any()) } returns null
        every { DocumentsContract.moveDocument(any(), any(), any(), any()) } returns null
        assertTrue(File(mirror, "p/a").renameTo(File(mirror, "q")))
        engine.handleMirrorEvent(FileObserver.MOVED_FROM or SafSyncEngine.IN_ISDIR, File(mirror, "p/a"), mirror, device.treeUri)
        engine.handleMirrorEvent(FileObserver.MOVED_TO or SafSyncEngine.IN_ISDIR, File(mirror, "q"), mirror, device.treeUri)
        assertTrue(File(mirror, "p").deleteRecursively())
        engine.handleMirrorEvent(FileObserver.DELETE, File(mirror, "p/x.txt"), mirror, device.treeUri)
        engine.handleMirrorEvent(FileObserver.DELETE or SafSyncEngine.IN_ISDIR, File(mirror, "p"), mirror, device.treeUri)

        drain()

        assertEquals("history", device.text("p/a/.git/config"), "the delete took what the open never read")
        assertTrue("p" in kept, "the folder the device kept was not told of: $kept")
    }

    @Test
    fun `a folder deleted right after a folder in it holding a file the device kept was moved out is deleted on the device`() {
        device.addFile("p/x.txt", "X")
        device.addFile("p/a/a.txt", "A")
        device.addFile("p/a/b.txt", "B")
        runBlocking { engine.initialSync(device.treeUri, mirror) { _, _ -> } }
        engine.isWatching = true
        // Another app changed the file the person then deleted, so the device kept it.
        device.editElsewhere("p/a/b.txt", "changed")
        assertTrue(File(mirror, "p/a/b.txt").delete())
        engine.handleMirrorEvent(FileObserver.DELETE, File(mirror, "p/a/b.txt"), mirror, device.treeUri)
        drain()
        assertTrue(kept.isNotEmpty() && device.exists("p/a/b.txt"), "setup: the changed file was not kept on the device")
        kept.clear()
        assertTrue(File(mirror, "p/a").renameTo(File(mirror, "q")))
        engine.handleMirrorEvent(FileObserver.MOVED_FROM or SafSyncEngine.IN_ISDIR, File(mirror, "p/a"), mirror, device.treeUri)
        engine.handleMirrorEvent(FileObserver.MOVED_TO or SafSyncEngine.IN_ISDIR, File(mirror, "q"), mirror, device.treeUri)
        assertTrue(File(mirror, "p").deleteRecursively())
        engine.handleMirrorEvent(FileObserver.DELETE, File(mirror, "p/x.txt"), mirror, device.treeUri)
        engine.handleMirrorEvent(FileObserver.DELETE or SafSyncEngine.IN_ISDIR, File(mirror, "p"), mirror, device.treeUri)

        drain()

        assertTrue(refused.isEmpty() && kept.isEmpty(), "the delete was refused or kept: $refused $kept")
        assertFalse(device.exists("p"), "the deleted folder stayed on the device")
        assertEquals("changed", device.text("q/b.txt"), "the moved folder lost the file the device kept")
        assertEquals("A", device.text("q/a.txt"))
    }
}

/** The same cases on a provider whose document ids are paths, as external storage's are. */
class SafRenameThenDeletePathIdTest : SafRenameThenDeleteTest() {
    // A getter: the base class builds its device before a subclass's own fields are set.
    override val pathIds get() = true
}
