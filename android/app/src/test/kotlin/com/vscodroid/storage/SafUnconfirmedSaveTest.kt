package com.vscodroid.storage

import android.os.FileObserver
import android.os.SystemClock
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
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.io.File
import java.io.IOException

/**
 * A save to a provider that cannot say whether it stored the bytes: it takes them through a pipe or a socket, uploads
 * them once the writer has closed, and tells nobody when that fails.
 *
 * Such a save was written down as delivered. When its upload was lost, the next open took the older text on the device
 * for a newer one and put it over the only copy of the edit, without a word.
 */
class SafUnconfirmedSaveTest {

    @TempDir
    lateinit var root: File

    private lateinit var mirror: File
    private lateinit var device: SafVirtualDevice
    private lateinit var engine: SafSyncEngine
    private var clock = 1_000_000L

    /** What the provider took and has not stored yet. */
    private val uploads = mutableListOf<() -> Unit>()

    private val lost = mutableListOf<String>()
    private val refused = mutableListOf<String>()

    @BeforeEach
    fun setUp() {
        mirror = File(root, "0123456789ab").apply { mkdirs() }
        device = SafVirtualDevice()
        device.onWritten = { node, bytes ->
            uploads += {
                node.bytes = bytes
                node.lastModified = System.currentTimeMillis()
            }
        }
    }

    @AfterEach
    fun tearDown() = unmockkAll()

    /** Opens the folder in an engine of its own, as the app does when it starts. */
    private fun open() {
        engine = device.install(File(root, "files").apply { mkdirs() })
        every { SystemClock.elapsedRealtime() } answers { clock }
        engine.syncDocument = { false }
        engine.directoryWatchFactory = { _, _ ->
            object : OpenWatch {
                override fun start() = Unit
                override fun stop() = Unit
            }
        }
        engine.onWriteBackFailed = { lost += it.name }
        engine.onDeleteRefused = { refused += it.name }
        engine.onKeptOnDevice = { file, _, _ -> refused += file.name }
        runBlocking { engine.initialSync(device.treeUri, mirror) { _, _ -> } }
        engine.isWatching = true
    }

    private fun event(type: Int, path: String) = engine.handleMirrorEvent(type, File(mirror, path), mirror, device.treeUri)

    private fun save(path: String, text: String) {
        val file = File(mirror, path)
        val made = !file.exists()
        file.writeText(text)
        if (made) event(FileObserver.CREATE, path)
        event(FileObserver.MODIFY, path)
        engine.runWriteBackLoop { false }
    }

    private fun arrive() {
        uploads.forEach { it() }
        uploads.clear()
    }

    /** Lets [ms] pass, gives the write-back loop its turns, and answers how often it wrote. */
    private fun wait(ms: Long): Int {
        val before = device.writeCalls.size
        clock += ms
        var turns = 0
        while (engine.retryHeldBack(WatchSession(mirror))) check(++turns < 50) { "the loop never comes to rest" }
        return device.writeCalls.size - before
    }

    private fun editElsewhere(path: String, text: String) {
        device.find(path)!!.let {
            it.bytes = text.toByteArray()
            it.lastModified = System.currentTimeMillis() + 5_000L
        }
    }

    private fun texts() = mirror.walk().filter { it.isFile }.associate { it.toRelativeString(mirror) to it.readText() }

    private val first = SafSyncEngine.HELD_BACK_RETRY_FIRST_MS

    @Test
    fun `an edit whose upload was lost is sent again when the folder is next opened`() {
        device.addFile("notes.md", "OLD")
        open()
        save("notes.md", "EDIT")
        uploads.clear()

        open()

        assertEquals(mapOf("notes.md" to "EDIT"), texts(), "the edit made way for the older text on the device")
        arrive()
        assertEquals("EDIT", device.text("notes.md"), "the edit was not sent again")
    }

    @Test
    fun `an edit whose upload was lost survives a provider that dates the document as written`() {
        device.addFile("notes.md", "OLD")
        open()
        save("notes.md", "EDIT")
        uploads.clear()
        device.find("notes.md")!!.lastModified = System.currentTimeMillis() + 5_000L

        open()

        assertTrue("EDIT" in texts().values, "the only copy of the edit is gone: ${texts()}")
    }

    @Test
    fun `an edit whose upload is lost at every open leaves no copies of the older text`() {
        device.addFile("notes.md", "OLD")
        open()
        save("notes.md", "EDIT")
        uploads.clear()

        repeat(3) {
            open()
            uploads.clear()
        }

        assertEquals(mapOf("notes.md" to "EDIT"), texts())
    }

    @Test
    fun `a document with nothing in it is not kept as a copy`() {
        open()
        save("new.md", "TEXT")

        open()

        assertEquals(mapOf("new.md" to "TEXT"), texts(), "the empty document the save had made was kept beside it")
        arrive()
        assertEquals("TEXT", device.text("new.md"))
        assertEquals(listOf("new.md"), device.childNames(""))
    }

    @Test
    fun `an edit an open sent again is looked for too`() {
        device.addFile("notes.md", "OLD")
        open()
        save("notes.md", "EDIT")
        uploads.clear()
        open()
        uploads.clear()

        assertEquals(1, wait(first), "nobody looked whether the open's own upload arrived")
        assertEquals(listOf("notes.md"), lost)
        arrive()

        assertEquals("EDIT", device.text("notes.md"))
    }

    @Test
    fun `a new file whose upload was lost keeps its text`() {
        open()
        save("new.md", "NEW")
        uploads.clear()
        device.find("new.md")!!.lastModified = System.currentTimeMillis() + 5_000L

        open()

        assertTrue("NEW" in texts().values, "the only copy of the new file is gone: ${texts()}")
    }

    @Test
    fun `a save found on the device is written down, so a later edit made elsewhere replaces the copy`() {
        device.addFile("notes.md", "OLD")
        open()
        save("notes.md", "EDIT")
        arrive()
        assertEquals(0, wait(first), "a save that arrived was sent again")
        editElsewhere("notes.md", "LATER")

        open()

        assertEquals(mapOf("notes.md" to "LATER"), texts())
        assertTrue(lost.isEmpty(), "$lost")
    }

    @Test
    fun `a save that arrived before the folder closed is written down then`() {
        device.addFile("notes.md", "OLD")
        open()
        save("notes.md", "EDIT")
        arrive()
        engine.runWriteBackLoop(WatchSession(mirror)) { false }
        editElsewhere("notes.md", "LATER")

        open()

        assertEquals(mapOf("notes.md" to "LATER"), texts())
    }

    @Test
    fun `a save the provider lost is told of once and sent again until it arrives`() {
        device.addFile("notes.md", "OLD")
        open()
        save("notes.md", "EDIT")
        uploads.clear()
        assertEquals(0, wait(first - 1), "the provider was not given its time to store the save")

        assertEquals(1, wait(1), "a lost save was not sent again")
        assertEquals(listOf("notes.md"), lost, "nobody was told that the save did not arrive")
        uploads.clear()
        assertEquals(0, wait(first), "the wait did not double")
        assertEquals(1, wait(first), "a save lost twice was not sent again")
        arrive()
        assertEquals(0, wait(4 * first), "a save that arrived was sent again")

        assertEquals("EDIT", device.text("notes.md"))
        assertEquals(mapOf("notes.md" to "EDIT"), texts(), "the older text was kept as another app's edit")
        assertEquals(listOf("notes.md"), lost)
    }

    @Test
    fun `saves a provider keeps losing leave no copies of the text it still has`() {
        device.addFile("notes.md", "OLD")
        open()
        for (text in listOf("ONE", "TWO", "THREE")) {
            save("notes.md", text)
            uploads.clear()
        }

        assertEquals(mapOf("notes.md" to "THREE"), texts())
    }

    @Test
    fun `an earlier save that arrives late is not taken for another app's edit`() {
        device.addFile("notes.md", "OLD")
        open()
        save("notes.md", "ONE")
        save("notes.md", "TWO")
        uploads.removeAt(0)()

        save("notes.md", "THREE")

        assertEquals(mapOf("notes.md" to "THREE"), texts())
    }

    @Test
    fun `a save that arrived over by an earlier one is sent again`() {
        device.addFile("notes.md", "OLD")
        open()
        save("notes.md", "ONE")
        save("notes.md", "TWO")
        uploads.reversed().forEach { it() }
        uploads.clear()

        assertEquals(1, wait(first), "the device was left with the earlier save")
        arrive()

        assertEquals("TWO", device.text("notes.md"))
        assertEquals(mapOf("notes.md" to "TWO"), texts())
    }

    @Test
    fun `an earlier save that arrives after the later one was found is not taken for another app's edit`() {
        device.addFile("notes.md", "OLD")
        open()
        save("notes.md", "ONE")
        save("notes.md", "TWO")
        uploads.removeAt(1)()
        assertEquals(0, wait(first))
        arrive()

        assertEquals(1, wait(2 * first), "the later save was written down while the earlier one could still land over it")
        arrive()

        assertEquals("TWO", device.text("notes.md"))
        assertEquals(mapOf("notes.md" to "TWO"), texts())
    }

    @Test
    fun `a save found on the device twice is not looked for again`() {
        device.addFile("notes.md", "OLD")
        open()
        save("notes.md", "ONE")
        save("notes.md", "TWO")
        arrive()
        wait(first)
        wait(2 * first)
        var reads = 0
        device.onRead = { reads++ }

        repeat(3) { wait(SafSyncEngine.HELD_BACK_RETRY_MAX_MS) }

        assertEquals(0, reads, "the document is read again and again for a save that is there")
    }

    @Test
    fun `an earlier save that arrives once the folder is closed does not replace the later one`() {
        device.addFile("notes.md", "OLD")
        open()
        save("notes.md", "ONE")
        save("notes.md", "TWO")
        uploads.removeAt(1)()
        engine.runWriteBackLoop(WatchSession(mirror)) { false }
        arrive()

        open()

        assertTrue("TWO" in texts().values, "the later save is gone: ${texts()}")
    }

    @Test
    fun `a document that holds only the start of a save is sent whole`() {
        device.addFile("notes.md", "OLD")
        open()
        save("notes.md", "EDIT, long enough to be cut")
        editElsewhere("notes.md", "EDIT, long")
        uploads.clear()

        assertEquals(1, wait(first), "the cut document was left as it is")
        arrive()

        assertEquals("EDIT, long enough to be cut", device.text("notes.md"))
        assertEquals(listOf("notes.md"), lost)
        assertEquals(setOf("notes.md"), texts().keys, "the start of the app's own save was kept as another app's edit")
    }

    @Test
    fun `another app's text found in place of a save is left alone and both are kept`() {
        device.addFile("notes.md", "OLD")
        open()
        save("notes.md", "EDIT")
        uploads.clear()
        editElsewhere("notes.md", "THEIRS")
        assertEquals(0, wait(first), "the save went over another app's edit")
        var reads = 0
        device.onRead = { reads++ }
        assertEquals(0, wait(SafSyncEngine.HELD_BACK_RETRY_MAX_MS))
        assertEquals(0, reads, "the document is read again and again for an answer that will not change")
        device.onRead = null

        open()

        assertEquals("THEIRS", texts()["notes.md"])
        assertTrue("EDIT" in texts().values, "the save is gone: ${texts()}")
    }

    @Test
    fun `a document another app made far larger than the save is not read for it`() {
        device.addFile("notes.md", "OLD")
        open()
        save("notes.md", "EDIT")
        uploads.clear()
        device.find("notes.md")!!.bytes = ByteArray(SafSyncEngine.MAX_FILE_SIZE.toInt() + 1)
        var reads = 0
        device.onRead = { reads++ }

        repeat(3) { wait(SafSyncEngine.HELD_BACK_RETRY_MAX_MS) }

        assertEquals(0, reads, "the document is fetched again and again for an answer its size gives")
        assertTrue(lost.isEmpty(), "$lost")
    }

    @Test
    fun `a save is looked for until its document can be read`() {
        device.addFile("notes.md", "OLD")
        open()
        save("notes.md", "EDIT")
        uploads.clear()
        device.offline = true
        wait(first)
        wait(2 * first)
        assertTrue(lost.isEmpty(), "a document nobody could read was taken for a lost save")
        device.offline = false

        assertEquals(0, wait(2 * first), "the wait did not double")
        assertEquals(1, wait(2 * first), "the lost save was not sent again once the provider answered")
        arrive()

        assertEquals("EDIT", device.text("notes.md"))
    }

    @Test
    fun `the text a document had before a lost save is still known after it could not be read for a while`() {
        device.addFile("notes.md", "OLD")
        open()
        save("notes.md", "ONE")
        uploads.clear()
        device.offline = true
        save("notes.md", "TWO")
        assertTrue(uploads.isEmpty(), "setup: the save went over a document nobody could read")
        device.offline = false

        wait(first)
        arrive()

        assertEquals("TWO", device.text("notes.md"))
        assertEquals(mapOf("notes.md" to "TWO"), texts(), "the app's own older text was kept as another app's")
    }

    @Test
    fun `the text a document had before a lost save is still known after its delete was declined`() {
        device.addFile("notes.md", "OLD")
        open()
        save("notes.md", "EDIT")
        uploads.clear()
        device.offline = true
        assertTrue(File(mirror, "notes.md").delete())
        event(FileObserver.DELETE, "notes.md")
        engine.runWriteBackLoop { false }
        assertEquals(listOf("notes.md"), refused, "setup: the delete was not declined")
        device.offline = false

        save("notes.md", "AGAIN")
        arrive()

        assertEquals("AGAIN", device.text("notes.md"))
        assertEquals(mapOf("notes.md" to "AGAIN"), texts(), "the app's own older text was kept as another app's")
    }

    @Test
    fun `saves one after another to a new file in a folder the open could not list are not refused`() {
        device.addFile("docs/old.md", "OLD")
        var listed = 0
        device.onListed = { if (it == device.find("docs")!!.id && listed++ == 0) throw IOException("the folder could not be listed") }
        open()
        device.onListed = null
        File(mirror, "docs").mkdirs()

        save("docs/new.md", "ONE")
        arrive()
        save("docs/new.md", "TWO")
        arrive()

        assertEquals("TWO", device.text("docs/new.md"), "the second save was refused: $lost")
    }

    @Test
    fun `saves one after another do not make the answer wait longer`() {
        device.addFile("notes.md", "OLD")
        open()
        for (text in listOf("ONE", "TWO", "THREE")) save("notes.md", text)
        uploads.clear()

        assertEquals(1, wait(first), "the wait grew with every save")
    }

    @Test
    fun `a save whose folder is renamed before it arrived is sent under the new name`() {
        device.addFile("docs/notes.md", "OLD")
        open()
        save("docs/notes.md", "EDIT")
        uploads.clear()

        assertTrue(File(mirror, "docs").renameTo(File(mirror, "guide")))
        event(FileObserver.MOVED_FROM or SafSyncEngine.IN_ISDIR, "docs")
        event(FileObserver.MOVED_TO or SafSyncEngine.IN_ISDIR, "guide")
        engine.runWriteBackLoop { false }
        uploads.clear()
        wait(first)
        arrive()

        assertFalse(device.exists("docs"), "the folder was made again beside the one renamed")
        assertEquals("EDIT", device.text("guide/notes.md"))
        assertEquals(mapOf("guide/notes.md" to "EDIT"), texts())
    }

    @Test
    fun `a file renamed before its save arrived is sent under the new name and leaves the old one`() {
        device.addFile("notes.md", "OLD")
        open()
        save("notes.md", "EDIT")
        uploads.clear()

        assertTrue(File(mirror, "notes.md").renameTo(File(mirror, "guide.md")))
        event(FileObserver.MOVED_FROM, "notes.md")
        event(FileObserver.MOVED_TO, "guide.md")
        engine.runWriteBackLoop { false }
        arrive()

        assertEquals("EDIT", device.text("guide.md"))
        assertFalse(device.exists("notes.md"), "the device kept the name the file left")
        assertEquals(mapOf("guide.md" to "EDIT"), texts())
    }

    @Test
    fun `a file whose save was lost can be deleted`() {
        device.addFile("notes.md", "OLD")
        open()
        save("notes.md", "EDIT")
        uploads.clear()

        assertTrue(File(mirror, "notes.md").delete())
        event(FileObserver.DELETE, "notes.md")
        engine.runWriteBackLoop { false }

        assertFalse(device.exists("notes.md"), "the delete was declined for the app's own older text")
        assertTrue(refused.isEmpty(), "$refused")
    }

    @Test
    fun `a file whose lost save left its document empty can be deleted`() {
        device.onWritten = { node, _ -> node.bytes = ByteArray(0) }
        device.addFile("notes.md", "OLD")
        open()
        save("notes.md", "EDIT")

        assertTrue(File(mirror, "notes.md").delete())
        event(FileObserver.DELETE, "notes.md")
        engine.runWriteBackLoop { false }

        assertFalse(device.exists("notes.md"), "the delete was declined for a document this app emptied")
        assertTrue(refused.isEmpty(), "$refused")
    }

    @Test
    fun `a folder that holds a file whose save was lost can be deleted`() {
        device.addFile("docs/notes.md", "OLD")
        open()
        save("docs/notes.md", "EDIT")
        uploads.clear()

        assertTrue(File(mirror, "docs").deleteRecursively())
        event(FileObserver.DELETE or SafSyncEngine.IN_ISDIR, "docs")
        engine.runWriteBackLoop { false }

        assertFalse(device.exists("docs"), "the delete was declined for the app's own older text")
        assertTrue(refused.isEmpty(), "$refused")
    }

    @Test
    fun `a new file a full device could not take can be deleted`() {
        open()
        engine.syncDocument = { throw IOException("the document did not reach storage") }
        save("new.md", "NEW")
        uploads.clear()
        assertEquals("", device.text("new.md"), "setup: the document was not left empty")

        assertTrue(File(mirror, "new.md").delete())
        event(FileObserver.DELETE, "new.md")
        engine.runWriteBackLoop { false }

        assertFalse(device.exists("new.md"), "the empty document this app made was kept as another app's")
        assertTrue(refused.isEmpty(), "$refused")
    }

    @Test
    fun `a file deleted while the device refuses it is not told of as kept in the app`() {
        open()
        engine.syncDocument = {
            File(mirror, "new.md").delete()
            throw IOException("the document did not reach storage")
        }
        save("new.md", "NEW")
        event(FileObserver.DELETE, "new.md")
        engine.runWriteBackLoop { false }

        assertFalse(device.exists("new.md"))
        assertEquals(emptyList<String>(), lost)
    }

    /** From now on the provider ends every text it is sent with a line of its own. */
    private fun storeOtherBytes() {
        device.onWritten = { node, bytes ->
            node.bytes = bytes + "\n".toByteArray()
            node.lastModified = System.currentTimeMillis() + 5_000L
        }
    }

    private fun assertOpensLeaveNoMoreCopies() {
        open()
        repeat(4) { wait(first) }
        val settled = texts().keys

        repeat(3) {
            open()
            repeat(4) { wait(first) }
        }

        assertEquals(settled, texts().keys, "every open left more copies")
    }

    @Test
    fun `a provider that stores other bytes than it was sent is not filled with copies`() {
        storeOtherBytes()
        device.addFile("notes.md", "OLD")
        open()
        save("notes.md", "EDIT")
        wait(first)

        assertOpensLeaveNoMoreCopies()
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `a provider that stores other bytes than it was sent is not filled with copies of a new file it first did not take`(
        noRoom: Boolean,
    ) {
        open()
        if (noRoom) engine.syncDocument = { throw IOException("the document did not reach storage") }
        else device.refusedWrites = setOf("new.md")
        save("new.md", "NEW")
        assertEquals("", device.text("new.md"), "setup: the document was not left empty")
        uploads.clear()
        storeOtherBytes()
        engine.syncDocument = { false }
        device.refusedWrites = emptySet()
        repeat(4) { wait(first) }

        assertEquals(setOf("new.md"), texts().keys)
        assertOpensLeaveNoMoreCopies()
        assertEquals(setOf("new.md"), texts().keys, "the provider's own bytes were kept as another app's")
    }
}
