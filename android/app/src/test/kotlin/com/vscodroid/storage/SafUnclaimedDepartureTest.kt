package com.vscodroid.storage

import android.os.FileObserver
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
import java.util.concurrent.atomic.AtomicLong

/**
 * A folder deleted in the Explorer is deleted on the device.
 *
 * The workbench removes a folder by renaming it into its temporary directory, so the delete arrives as a MOVED_FROM and
 * nothing else. The watcher holds such a directory for the MOVED_TO a rename would send; when the window closed with
 * none, nothing acted, the device kept the folder, and the next open copied it back into the editor.
 *
 * Driven end to end: a real watcher thread over an engine that opened the folder, with the engine's clock in the test's
 * hands, and the device read back afterwards. The loop is what wakes at the moment a window closes, so nothing here
 * calls the code that sends the delete.
 */
class SafUnclaimedDepartureTest {

    @TempDir
    lateinit var root: File

    private lateinit var mirror: File
    private lateinit var filesDir: File
    private val device = SafVirtualDevice()
    private lateinit var engine: SafSyncEngine
    private val clock = AtomicLong(10_000L)
    private val kept = mutableListOf<Pair<String, Boolean>>()
    private val refused = mutableListOf<String>()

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
        engine.monotonicClock = { clock.get() }
        engine.onKeptOnDevice = { file, isDirectory, _ -> kept += file.name to isDirectory }
        engine.onDeleteRefused = { refused += it.name }
    }

    @AfterEach
    fun tearDown() {
        engine.shutdown()
        File(mirror.path + SafSyncEngine.SYNCED_RECORD_SUFFIX).delete()
        File(mirror.path + SafSyncEngine.SORTED_RECORD_SUFFIX).delete()
        unmockkAll()
    }

    private fun watching() {
        runBlocking { engine.initialSync(device.treeUri, mirror) { _, _ -> } }
        engine.startWatching(mirror, device.treeUri)
    }

    private fun leavesTheMirror(name: String) {
        assertTrue(File(mirror, name).deleteRecursively())
        engine.handleMirrorEvent(
            FileObserver.MOVED_FROM or SafSyncEngine.IN_ISDIR, File(mirror, name), mirror, device.treeUri,
        )
    }

    private fun windowCloses() {
        clock.addAndGet(SafSyncEngine.RENAME_PAIR_WINDOW_MS + 1)
    }

    private fun awaitTrue(condition: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (System.nanoTime() < deadline) {
            if (condition()) return true
            Thread.sleep(10)
        }
        return condition()
    }

    @Test
    fun `a folder that left the mirror and that no rename claimed is deleted on the device`() {
        device.addFile("dir/a.txt", "A")
        device.addFile("dir/b.txt", "B")
        device.addFile("keep.txt", "K")
        watching()

        leavesTheMirror("dir")
        Thread.sleep(600)
        assertTrue(device.exists("dir"), "the folder was deleted inside the window a rename may still claim it in")

        windowCloses()

        assertTrue(
            awaitTrue { !device.exists("dir") },
            "the folder the person deleted in the Explorer was still on the device after nothing claimed it",
        )
        assertTrue(device.exists("keep.txt"), "the delete took more than the folder")
        assertTrue(kept.isEmpty())
    }

    @Test
    fun `a folder that was renamed is moved and not deleted when the window closes`() {
        device.addFile("old/a.txt", "A")
        watching()

        assertTrue(File(mirror, "old").renameTo(File(mirror, "new")))
        engine.handleMirrorEvent(
            FileObserver.MOVED_FROM or SafSyncEngine.IN_ISDIR, File(mirror, "old"), mirror, device.treeUri,
        )
        engine.handleMirrorEvent(
            FileObserver.MOVED_TO or SafSyncEngine.IN_ISDIR, File(mirror, "new"), mirror, device.treeUri,
        )
        assertTrue(awaitTrue { device.exists("new/a.txt") }, "setup: the rename did not reach the device")
        windowCloses()
        Thread.sleep(600)

        assertTrue(device.deleteCalls.isEmpty(), "a folder a rename had claimed was deleted when its window closed")
        assertFalse(device.exists("old"))
        assertEquals("A", device.text("new/a.txt"))
    }

    @Test
    fun `a folder whose rename came after the window closed is not deleted`() {
        device.addFile("old/a.txt", "A")
        watching()
        assertTrue(File(mirror, "old").renameTo(File(mirror, "new")))
        // The first half is handled and the second waits behind a backlog of events, past the window.
        engine.handleMirrorEvent(
            FileObserver.MOVED_FROM or SafSyncEngine.IN_ISDIR, File(mirror, "old"), mirror, device.treeUri,
        )
        windowCloses()
        Thread.sleep(600)

        assertTrue(device.deleteCalls.isEmpty(), "a folder that had only been renamed was deleted on the device")
        assertTrue(device.exists("old/a.txt"), "the device lost the folder before the second half of its rename was handled")
        assertTrue(refused.isEmpty() && kept.isEmpty(), "told of a delete nobody asked for")
    }

    @Test
    fun `a folder whose identity is unknown is left on the device and the person is told`() {
        device.addFile("ghost/a.txt", "A")
        watching()
        engine.watchedDirectoryKeys.remove(File(mirror, "ghost").absolutePath)

        leavesTheMirror("ghost")
        windowCloses()

        assertTrue(awaitTrue { refused.isNotEmpty() }, "a folder that could not be proved deleted was neither deleted nor told of")
        assertEquals(listOf("ghost"), refused)
        assertTrue(device.exists("ghost/a.txt") && device.deleteCalls.isEmpty())
    }

    @Test
    fun `a folder holding documents the open never read is kept, and said so`() {
        device.addFile("dir/a.txt", "A")
        device.addFile("dir/.git/config", "history")
        watching()

        leavesTheMirror("dir")
        windowCloses()

        assertTrue(awaitTrue { kept.isNotEmpty() }, "the folder was neither deleted nor kept with a notice")
        assertEquals(listOf("dir" to true), kept)
        assertTrue(device.exists("dir/.git/config"), "a folder holding what the open never read was deleted")
        assertTrue(device.deleteCalls.isEmpty())
    }

    @Test
    fun `a departure that expired while the loop was busy is still sent`() {
        device.addFile("dir/a.txt", "A")
        watching()
        leavesTheMirror("dir")

        // Another folder's arrival asks whether anything is claimable, a long time after: the lazy prune takes the
        // expired entry off the list, which is all it ever did.
        engine.hasVanishedCandidate(clock.get() + SafSyncEngine.RENAME_PAIR_WINDOW_MS + 1)

        assertTrue(
            awaitTrue { !device.exists("dir") },
            "a departure the lazy prune took off the list was forgotten, and the folder stayed on the device",
        )
    }

    @Test
    fun `a departure still waiting when the folder closes is not sent`() {
        device.addFile("dir/a.txt", "A")
        // No write-back thread, so nothing can send it before the stop: the folder is opened and events arrive.
        runBlocking { engine.initialSync(device.treeUri, mirror) { _, _ -> } }
        leavesTheMirror("dir")
        engine.hasVanishedCandidate(clock.get() + SafSyncEngine.RENAME_PAIR_WINDOW_MS + 1)
        assertEquals(1, synchronized(engine.vanishedLock) { engine.unclaimedDepartures.size }, "setup: nothing expired")

        engine.stopWatching()

        assertTrue(device.deleteCalls.isEmpty(), "a folder that left a closed folder was deleted on the device")
        assertTrue(synchronized(engine.vanishedLock) { engine.unclaimedDepartures.isEmpty() })
    }
}
