package com.vscodroid.storage

import android.os.FileObserver
import io.mockk.unmockkAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The person is told when the watch cap leaves directories unwatched.
 *
 * Past [SafSyncEngine.MAX_WATCHED_DIRECTORIES] the deeper directories go unwatched, and a save in one of them is not
 * seen: it stays inside the app until the folder is opened again. A log line was all there was, and the condition that
 * wrote it was also true of a tree that fills the cap exactly, with nothing left unwatched.
 */
class SafWatchLimitTest {

    @TempDir
    lateinit var root: File

    private lateinit var mirror: File
    private val device = SafVirtualDevice()
    private lateinit var engine: SafSyncEngine
    private val told = CopyOnWriteArrayList<String>()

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
        engine.onWatchLimitReached = { told += it.name }
    }

    @AfterEach
    fun tearDown() {
        engine.shutdown()
        unmockkAll()
    }

    /** [count] directories below the mirror, which with the mirror itself are [count] + 1 to watch. */
    private fun directories(count: Int) = (0 until count).forEach { File(mirror, "d%04d".format(it)).mkdirs() }

    private fun watched() = synchronized(engine.watchersLock) { engine.watchers.size }

    @Test
    fun `more directories than the cap is told of once, and the cap is kept`() {
        directories(SafSyncEngine.MAX_WATCHED_DIRECTORIES + 50)

        engine.startWatching(mirror, device.treeUri)

        assertEquals(SafSyncEngine.MAX_WATCHED_DIRECTORIES, watched())
        assertEquals(listOf(mirror.name), told, "directories went unwatched and the person was not told, or was told twice")
    }

    @Test
    fun `one directory over the cap is told of`() {
        // The mirror is the first watch, so this leaves exactly one directory without one.
        directories(SafSyncEngine.MAX_WATCHED_DIRECTORIES)

        engine.startWatching(mirror, device.treeUri)

        assertEquals(listOf(mirror.name), told)
    }

    @Test
    fun `a tree that fills the cap exactly leaves nothing unwatched and says nothing`() {
        directories(SafSyncEngine.MAX_WATCHED_DIRECTORIES - 1)

        engine.startWatching(mirror, device.treeUri)

        assertEquals(SafSyncEngine.MAX_WATCHED_DIRECTORIES, watched())
        assertTrue(told.isEmpty(), "a tree with every directory watched was announced as one that overflowed the cap: $told")
    }

    @Test
    fun `a rescan over a tree that fills the cap exactly says nothing`() {
        directories(SafSyncEngine.MAX_WATCHED_DIRECTORIES - 1)
        engine.startWatching(mirror, device.treeUri)
        assertEquals(SafSyncEngine.MAX_WATCHED_DIRECTORIES, watched(), "setup: the tree did not fill the cap")

        engine.reconcileAfterOverflow(mirror, device.treeUri, engine.session)

        assertTrue(told.isEmpty(), "asking again for the directories it already watched read as a tree over the cap: $told")
    }

    @Test
    fun `directories made after the cap was met do not tell again in the same session`() {
        directories(SafSyncEngine.MAX_WATCHED_DIRECTORIES + 5)
        engine.startWatching(mirror, device.treeUri)
        assertEquals(1, told.size, "setup: the cap was not told of at the start")

        repeat(3) { index ->
            val made = File(mirror, "later$index").apply { mkdirs() }
            engine.handleMirrorEvent(
                FileObserver.CREATE or SafSyncEngine.IN_ISDIR, made, mirror, device.treeUri,
            )
        }

        assertEquals(1, told.size, "the notice was repeated for each directory made past the cap")
    }

    @Test
    fun `a new session tells again`() {
        directories(SafSyncEngine.MAX_WATCHED_DIRECTORIES + 5)
        engine.startWatching(mirror, device.treeUri)

        engine.startWatching(mirror, device.treeUri)

        assertEquals(listOf(mirror.name, mirror.name), told, "a folder opened again over the cap was not told of")
    }
}
