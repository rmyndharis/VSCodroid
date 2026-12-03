package com.vscodroid.storage

import android.os.FileObserver
import android.os.SystemClock
import android.provider.DocumentsContract
import io.mockk.every
import io.mockk.mockkStatic
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Which notice a file that did not reach the device folder is told of by, at each place that tells of it.
 *
 * Two different things were said in one sentence. A file the device folder refused at an open, or an entry a folder
 * made in the editor did not bring along, did not reach the device: it may be a folder, or a file whose folder never
 * got there, and saving it again does not send it. A file an open keeps inside the app because it cannot tell it from
 * a document deleted on the device is another case: the person may want it there or may have deleted it there on
 * purpose, and saving it again does send it, while nothing else does, not even the later try of its folder when the
 * open could not make that folder. Each has its own seam, and the second names a file. The phase 3 rows of
 * an earlier build's record are told of in [SafEarlierBuildRecordTest], and a file the watcher does not send after
 * an open in [SafQueuedWriteBackTest].
 */
class SafKeptInAppNoticeTest : SafInitialSyncTestBase() {

    @Test
    fun `a file the device folder refuses at an open is told of as not reached`() {
        deviceTree(mapOf("root" to listOf(Child("keep.txt", contents = "k"))))
        sync()
        mirrorFile("new.txt").writeText("made while the folder was closed")
        every { DocumentsContract.createDocument(any(), any(), any(), any()) } returns null

        sync()

        assertEquals(listOf(1), didNotReach)
        assertEquals(emptyList<Pair<Int, String>>(), keptInApp)
    }

    /** Over a folder the device lists as empty, files older than the record are kept and named, in path order. */
    @Test
    fun `files an open keeps inside the app are told of by count and the first of them`() {
        deviceTree(mapOf("root" to emptyList<Child>()))
        sync()
        listOf("b.txt", "a.txt").forEach { name ->
            mirrorFile(name).apply {
                writeText(name)
                setLastModified(record.lastModified() - 60_000)
            }
        }

        sync()

        assertEquals(listOf(2 to "a.txt"), keptInApp)
        assertEquals(emptyList<Int>(), didNotReach)
    }

    /**
     * The folder such an open could not make on the device is held and made later with what is in it, and that create
     * sent the file the open had just named as kept inside the app.
     */
    @Test
    fun `a folder create tried again after an open over an empty listing leaves out the file the open kept`() {
        var clock = 1_000_000L
        mockkStatic(SystemClock::class)
        every { SystemClock.elapsedRealtime() } answers { clock }
        deviceTree(mapOf("root" to emptyList<Child>()))
        sync()
        File(mirror, "dir").mkdirs()
        mirrorFile("dir/old.txt").apply {
            writeText("old")
            setLastModified(record.lastModified() - 60_000)
        }
        mirrorFile("dir/new.txt").apply {
            writeText("new")
            setLastModified(record.lastModified() + 30_000)
        }
        every { DocumentsContract.createDocument(any(), any(), any(), any()) } returns null

        val engine = sync()
        assertEquals(listOf(1 to "dir/old.txt"), keptInApp, "setup: the open did not say it keeps the older file inside the app")

        every { DocumentsContract.createDocument(any(), any(), any(), any()) } answers {
            created.add(thirdArg<String>() to arg<String>(3))
            named("doc-uri:doc:${arg<String>(3)}")
        }
        clock += SafSyncEngine.HELD_BACK_RETRY_FIRST_MS
        assertTrue(engine.retryHeldBack(WatchSession(mirror)), "setup: the held folder was not tried again")

        assertEquals(
            listOf("dir", "new.txt"), created.map { it.second },
            "the try of the folder sent the file the open kept inside the app",
        )
    }

    @Test
    fun `a folder made in the editor that arrives short of a file is told of as not reached`() {
        deviceTree(mapOf("root" to listOf(Child("keep.txt", contents = "k"))))
        val engine = sync()
        val made = File(mirror, "made").apply { mkdirs() }
        File(made, "a.txt").writeText("a")
        File(made, "b.txt").writeText("b")
        every { DocumentsContract.createDocument(any(), any(), any(), "b.txt") } returns null

        engine.handleMirrorEvent(FileObserver.CREATE or IN_ISDIR, made, mirror, named("tree"))
        engine.runWriteBackLoop { false }

        assertEquals(listOf(1), didNotReach)
        assertEquals(emptyList<Pair<Int, String>>(), keptInApp)
    }

    private companion object {
        /** inotify's flag for an event about a directory, which FileObserver passes through. */
        const val IN_ISDIR = 0x40000000
    }
}
