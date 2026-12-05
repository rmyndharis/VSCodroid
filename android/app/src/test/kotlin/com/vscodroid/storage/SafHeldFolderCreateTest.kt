package com.vscodroid.storage

import android.os.SystemClock
import android.provider.DocumentsContract
import io.mockk.every
import io.mockk.mockkStatic
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.io.File
import java.io.IOException

/**
 * A folder an open could not make on the device is held and made later with what is in it ([SafSyncEngine.retryHeldBack],
 * [createChildrenInSaf]). That later create has to leave out every copy the open kept inside the app, however the open
 * came to keep it, and make no folder that holds nothing else: each of those is a document the device deleted, and
 * sending it puts it back there with the bytes the device dropped. The cases where the open itself says so are in
 * [SafEarlierBuildRecordTest] and [SafKeptInAppNoticeTest].
 */
class SafHeldFolderCreateTest : SafInitialSyncTestBase() {

    private var clock = 1_000_000L

    private fun names() = created.map { it.second }

    @BeforeEach
    fun freezeClock() {
        mockkStatic(SystemClock::class)
        every { SystemClock.elapsedRealtime() } answers { clock }
    }

    /** The device refuses to make a folder named [name] until [acceptFolder]. */
    private fun refuseFolder(name: String) {
        every { DocumentsContract.createDocument(any(), any(), any(), name) } returns null
    }

    private fun acceptFolder(name: String) {
        every { DocumentsContract.createDocument(any(), any(), any(), name) } answers {
            created.add(thirdArg<String>() to arg<String>(3))
            named("doc-uri:doc:${arg<String>(3)}")
        }
    }

    /** Leaves [path]'s row without a digest, as an earlier build or an open that kept the copy wrote it. */
    private fun dropDigest(path: String) {
        record.writeText(record.readLines().joinToString("\n") {
            if (it.startsWith("$path\t")) it.split('\t').take(3).joinToString("\t") else it
        })
    }

    private fun retry(engine: SafSyncEngine) {
        created.clear()
        clock += SafSyncEngine.HELD_BACK_RETRY_FIRST_MS
        assertTrue(engine.retryHeldBack(WatchSession(mirror)), "setup: the held folder was not tried again")
    }

    @Test
    fun `a folder held to be made later waits for the next open after one that could not read its record at the end`() {
        deviceTree(mapOf(
            "root" to listOf(Child("keep.txt", contents = "k"), Child("dir", isDirectory = true)),
            "doc:dir" to listOf(Child("notes.txt", contents = "first draft")),
        ))
        sync()
        deviceTree(mapOf("root" to listOf(Child("keep.txt", contents = "k"))))
        mirrorFile("dir/new.txt").writeText("made while the folder was closed")
        afterReading("first draft") { throw IOException("the read failed") }
        var refused = false
        every { DocumentsContract.createDocument(any(), any(), any(), "dir") } answers {
            refused = true
            null
        }
        val engine = SafSyncEngine(context)
        // The record reads as the open begins and not as it writes it.
        engine.beforeOpenRecord = { assertTrue(record.setReadable(false)) }
        try {
            runBlocking { engine.initialSync(named("tree"), mirror) { _, _ -> } }
        } finally {
            record.setReadable(true)
        }
        assertTrue(refused, "setup: the folder was never refused")

        acceptFolder("dir")
        created.clear()
        clock += SafSyncEngine.HELD_BACK_RETRY_FIRST_MS

        assertFalse(engine.retryHeldBack(WatchSession(mirror)), "the folder held was made, putting back what the device deleted")
        assertEquals(emptyList<String>(), names())
    }

    @Test
    fun `a folder made later leaves out a copy the open could not read`() {
        deviceTree(mapOf(
            "root" to listOf(Child("keep.txt", contents = "k"), Child("dir", isDirectory = true)),
            "doc:dir" to listOf(Child("notes.txt", contents = "first draft")),
        ))
        sync()
        deviceTree(mapOf("root" to listOf(Child("keep.txt", contents = "k"))))
        mirrorFile("dir/new.txt").writeText("made while the folder was closed")
        var failing = true
        afterReading("first draft") { if (failing) throw IOException("the read failed") }
        refuseFolder("dir")

        val engine = sync()
        assertTrue(engine.heldBack.containsKey(mirrorFile("dir").absolutePath), "setup: the folder the device did not make was not held")
        assertEquals("first draft", mirrorFile("dir/notes.txt").readText(), "setup: a copy nothing had read was removed")

        failing = false
        acceptFolder("dir")
        retry(engine)

        assertEquals(listOf("dir", "new.txt"), names(), "the folder made later put back a document the device deleted")
    }

    @Test
    fun `a folder made later leaves out a kept copy that the open's walk did not reach`() {
        deviceTree(mapOf(
            "root" to listOf(Child("keep.txt", contents = "k"), Child("dir", isDirectory = true)),
            "doc:dir" to listOf(Child("sub", isDirectory = true)),
            "doc:sub" to listOf(Child("kept.txt", contents = "kept")),
        ))
        sync()
        dropDigest("dir/sub/kept.txt")
        deviceTree(mapOf("root" to listOf(Child("keep.txt", contents = "k"))))
        mirrorFile("dir/new.txt").writeText("made while the folder was closed")
        // Files only the app holds, enough to spend the open's walk before it reaches dir/sub.
        val dist = mirrorFile("dist").apply { mkdirs() }
        repeat(SafSyncEngine.MAX_UPLOAD_ENTRIES) { File(dist, "f%04d.txt".format(it)).writeText("$it") }
        refuseFolder("dir")

        val engine = sync()
        assertTrue(engine.heldBack.containsKey(mirrorFile("dir").absolutePath), "setup: the folder the device did not make was not held")

        acceptFolder("dir")
        retry(engine)

        assertEquals(listOf("dir", "new.txt"), names(), "the folder made later sent a copy the open kept inside the app")
        assertEquals("kept", mirrorFile("dir/sub/kept.txt").readText())
    }

    @Test
    fun `a folder made later does not make a folder that holds only kept copies`() {
        deviceTree(mapOf(
            "root" to listOf(Child("keep.txt", contents = "k"), Child("dir", isDirectory = true)),
            "doc:dir" to listOf(Child("sub", isDirectory = true)),
            "doc:sub" to listOf(Child("kept.txt", contents = "kept")),
        ))
        sync()
        dropDigest("dir/sub/kept.txt")
        deviceTree(mapOf("root" to listOf(Child("keep.txt", contents = "k"))))
        mirrorFile("dir/new.txt").writeText("made while the folder was closed")
        mirrorFile("dir/empty").mkdirs()
        refuseFolder("dir")

        val engine = sync()
        assertTrue(engine.heldBack.containsKey(mirrorFile("dir").absolutePath), "setup: the folder the device did not make was not held")

        acceptFolder("dir")
        retry(engine)

        assertFalse("sub" in names(), "a folder holding only a copy kept inside the app came back empty on the device")
        assertEquals(listOf("dir", "empty", "new.txt"), names().sorted(), "the folder made later sent the wrong entries")
    }

    @Test
    fun `a folder made later over an empty listing leaves out a file kept past the open's walk`() {
        deviceTree(mapOf("root" to emptyList<Child>()))
        sync()
        val bulk = mirrorFile("bulk").apply { mkdirs() }
        repeat(SafSyncEngine.MAX_UPLOAD_ENTRIES - 1) {
            File(bulk, "old%04d.txt".format(it)).apply {
                writeText("$it")
                setLastModified(record.lastModified() - 60_000)
            }
        }
        mirrorFile("dir/new.txt").apply {
            parentFile.mkdirs()
            writeText("new")
            setLastModified(record.lastModified() + 30_000)
        }
        mirrorFile("dir/zold.txt").apply {
            writeText("old")
            setLastModified(record.lastModified() - 60_000)
        }
        refuseFolder("dir")

        val engine = sync()
        assertTrue(engine.heldBack.containsKey(mirrorFile("dir").absolutePath), "setup: the folder the device did not make was not held")
        assertEquals(SafSyncEngine.MAX_UPLOAD_ENTRIES, keptInApp.single().first, "every file the open left out was not told of")

        acceptFolder("dir")
        retry(engine)

        assertEquals(listOf("dir", "new.txt"), names(), "the folder made later sent a file the open left out past its walk")
    }

    @Test
    fun `copies of documents the device deleted do not spend the open's walk`() {
        val many = (0 until SafSyncEngine.MAX_UPLOAD_ENTRIES).map { Child("g%04d.txt".format(it), contents = "$it", id = "doc:g$it") }
        deviceTree(mapOf(
            "root" to listOf(Child("keep.txt", contents = "k"), Child("gone", isDirectory = true)),
            "doc:gone" to many,
        ))
        sync()
        deviceTree(mapOf("root" to listOf(Child("keep.txt", contents = "k"))))
        // Beside the deleted folder's copies in the walk, after them.
        mirrorFile("zz/new.txt").apply {
            parentFile.mkdirs()
            writeText("made while the folder was closed")
        }

        sync()

        assertEquals(listOf("zz", "new.txt"), names(), "a file only the app holds waited behind copies of deleted documents")
        assertEquals(emptyList<Int>(), didNotReach, "the open said it stopped at its limit")
        assertFalse(mirrorFile("gone").listFiles().orEmpty().any { it.isFile }, "setup: the copies of deleted documents were not removed")
    }
}
