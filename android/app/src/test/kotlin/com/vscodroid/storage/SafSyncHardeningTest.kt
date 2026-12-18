package com.vscodroid.storage

import android.os.FileObserver
import android.provider.DocumentsContract
import com.vscodroid.util.Logger
import com.vscodroid.webview.DocumentMeasure
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class SafSyncHardeningTest {

    @TempDir
    lateinit var mirror: File

    @TempDir
    lateinit var filesDir: File

    private lateinit var device: SafVirtualDevice
    private lateinit var engine: SafSyncEngine

    @BeforeEach
    fun setUp() {
        device = SafVirtualDevice()
        engine = device.install(filesDir)
    }

    @AfterEach
    fun tearDown() {
        File(mirror.path + SafSyncEngine.SYNCED_RECORD_SUFFIX).delete()
        File(mirror.path + SafSyncEngine.SORTED_RECORD_SUFFIX).delete()
        unmockkAll()
    }

    private fun open() = runBlocking { engine.initialSync(device.treeUri, mirror) { _, _ -> } }

    private fun addDeviceFile(name: String, text: String, modified: Long = 1_700_000_000_000L): String {
        val docId = device.addFile(name, text)
        device.find(name)!!.lastModified = modified
        return docId
    }

    @Test
    fun `outbound room shortfall defers directly using source attributes size without retry or taint`() {
        addDeviceFile("notes.txt", "initial")
        open()

        val localFile = File(mirror, "notes.txt")
        val initialSeen = engine.deviceSeen[localFile.absolutePath]
        assertNotNull(initialSeen?.sha256, "initial sync must record baseline digest")

        val lost = mutableListOf<String>()
        engine.onWriteBackFailed = { lost += it.name }

        var roomQueries = 0
        engine.documentRoom = {
            roomQueries++
            DocumentMeasure(length = 7L, occupied = 0L, free = 2L)
        }

        localFile.writeText("1234567890")
        engine.handleMirrorEvent(FileObserver.MODIFY, localFile, mirror, device.treeUri)
        engine.runWriteBackLoop { false }

        assertEquals(1, roomQueries, "roomShortfall must defer directly without retrying the write loop")
        assertTrue(device.writeCalls.isEmpty(), "roomShortfall must never open the provider output stream")
        assertEquals(listOf("notes.txt"), lost, "deferred write-back must be announced once")
        assertTrue(engine.heldBack.containsKey(localFile.absolutePath), "deferred write-back must be scheduled in heldBack")
        assertArrayEquals(
            initialSeen!!.sha256,
            engine.deviceSeen[localFile.absolutePath]?.sha256,
            "roomShortfall before provider attempt must not taint deviceSeen digest",
        )
        assertTrue(localFile.absolutePath in engine.uploadsInFlight())
        assertFalse(localFile.absolutePath in engine.partlyWrittenUploads())
        assertEquals("initial", device.text("notes.txt"))
        verify(exactly = 0) {
            Logger.e(any(), match<String> { it.contains("is recorded as not to be trusted") })
        }
    }

    @Test
    fun `unwritten upload journal entry skips setAsideDeviceCopy when device document is unchanged`() {
        addDeviceFile("notes.txt", "device v1")
        open()

        val localFile = File(mirror, "notes.txt")
        engine.documentRoom = { DocumentMeasure(length = 9L, occupied = 0L, free = 2L) }
        localFile.writeText("local edit v2")
        engine.handleMirrorEvent(FileObserver.MODIFY, localFile, mirror, device.treeUri)
        engine.runWriteBackLoop { false }

        assertTrue(localFile.absolutePath in engine.uploadsInFlight())
        assertFalse(localFile.absolutePath in engine.partlyWrittenUploads())

        // Room recovers before reopen; device copy is still "device v1" as recorded.
        engine.documentRoom = { null }
        open()

        val sideCars = mirror.listFiles().orEmpty().filter { it.name.startsWith("notes.txt.device-") }
        assertTrue(sideCars.isEmpty(), "unchanged device copy under UNWRITTEN journal must not create .device- sidecar")
        assertEquals("local edit v2", device.text("notes.txt"))
        assertTrue(engine.uploadsInFlight().isEmpty())
    }

    @Test
    fun `zero lastModified does not trust zero local mtime without verifying device bytes`() {
        addDeviceFile("zero.txt", "device bytes", modified = 0L)
        val localFile = File(mirror, "zero.txt").apply {
            writeText("different local bytes")
            setLastModified(0L)
        }
        val differing = mutableListOf<Triple<File, Int, String>>()
        engine.onFilesLeftDiffering = { dir, count, first -> differing += Triple(dir, count, first) }

        open()

        assertEquals("different local bytes", localFile.readText(), "local copy must be kept when neither side has a timestamp")
        assertEquals(listOf(Triple(mirror, 1, "zero.txt")), differing)
        val synced = File(mirror.path + SafSyncEngine.SYNCED_RECORD_SUFFIX).readLines().drop(1)
        assertTrue(
            synced.none { SafSyncEngine.splitRecordLine(it).first.startsWith("zero.txt\t") },
            "differing zero-mtime copy must not be vouched for in .synced record",
        )
    }

    @Test
    fun `heldBefore entries are excluded from undecided onFilesLeftDiffering prompt`() {
        val heldId = addDeviceFile("held.txt", "device v1", modified = 0L)
        addDeviceFile("unheld.txt", "device v1", modified = 0L)
        open()

        val heldLocal = File(mirror, "held.txt").apply { writeText("local held edit") }
        File(mirror, "unheld.txt").apply { writeText("local unheld edit") }

        // Simulate device changing independently while provider lacks mtime, and held.txt having an active hold.
        device.find("held.txt")!!.apply {
            bytes = "device v2".toByteArray()
            lastModified = 0L
        }
        device.find("unheld.txt")!!.apply {
            bytes = "device v2".toByteArray()
            lastModified = 0L
        }
        val heldDocUri = DocumentsContract.buildDocumentUriUsingTree(device.treeUri, heldId)
        engine.deferWriteBack(heldLocal, heldDocUri, say = false)

        val differing = mutableListOf<Triple<File, Int, String>>()
        engine.onFilesLeftDiffering = { dir, count, first -> differing += Triple(dir, count, first) }

        open()

        assertTrue(engine.heldBack.containsKey(heldLocal.absolutePath), "heldBefore entry must stay in heldBack after open")
        assertEquals(
            listOf(Triple(mirror, 1, "unheld.txt")),
            differing,
            "heldBefore entry must not trigger onFilesLeftDiffering while unheld differing file still does",
        )
        assertEquals("device v2", device.text("unheld.txt"))
        assertEquals("device v2", device.text("held.txt"))
    }

    @Test
    fun `SafDocumentClient clamps negative COLUMN_LAST_MODIFIED to zero`() {
        val docId = addDeviceFile("neg.txt", "hello", modified = -1L)
        val docUri = DocumentsContract.buildDocumentUriUsingTree(device.treeUri, docId)

        val stamp = engine.deviceStamp(docUri)
        assertNotNull(stamp)
        assertEquals(0L, stamp!!.first, "deviceStamp must clamp negative COLUMN_LAST_MODIFIED to 0L")
        assertEquals(5L, stamp.second)

        val docs = mutableListOf<DocumentInfo>()
        val skipped = mutableListOf<String>()
        assertTrue(engine.walkTreeImpl(device.treeUri, device.rootId, "", docs, skipped))
        val doc = docs.single { it.relativePath == "neg.txt" }
        assertEquals(0L, doc.lastModified, "walkTree must clamp negative COLUMN_LAST_MODIFIED to 0L")
    }
}
