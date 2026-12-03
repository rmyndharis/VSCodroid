package com.vscodroid.storage

import android.os.FileObserver
import io.mockk.unmockkAll
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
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
}

/** The same cases on a provider whose document ids are paths, as external storage's are. */
class SafRenameThenDeletePathIdTest : SafRenameThenDeleteTest() {
    // A getter: the base class builds its device before a subclass's own fields are set.
    override val pathIds get() = true
}
