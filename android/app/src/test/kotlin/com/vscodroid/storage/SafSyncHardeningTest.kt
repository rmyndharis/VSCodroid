package com.vscodroid.storage

import android.database.Cursor
import android.net.Uri
import android.os.FileObserver
import android.provider.DocumentsContract
import com.vscodroid.util.Logger
import com.vscodroid.webview.DocumentMeasure
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.MessageDigest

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

    private fun sha256(text: String): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray())

    @Test
    fun `partly-written upload matching previousRecord skips set-aside, seeds deviceSeen, and keeps journal on deferral`() {
        addDeviceFile("notes.txt", "device v1")
        open()

        val localFile = File(mirror, "notes.txt").apply { writeText("local edit v2") }
        val journal = File(filesDir, SafSyncEngine.UPLOADS_IN_FLIGHT_FILE)
        journal.writeText(localFile.absolutePath)
        assertTrue(localFile.absolutePath in engine.partlyWrittenUploads())

        engine.documentRoom = { DocumentMeasure(length = 9L, occupied = 0L, free = 2L) }
        open()

        val sideCars = mirror.listFiles().orEmpty().filter { it.name.startsWith("notes.txt.device-") }
        assertTrue(sideCars.isEmpty(), "matching previousRecord under partly-written journal must not create .device- sidecar")
        assertTrue(localFile.absolutePath in engine.uploadsInFlight(), "deferred repair must retain journal entry")
        assertTrue(
            localFile.absolutePath in engine.partlyWrittenUploads(),
            "deferred repair must keep entry in partlyWrittenUploads",
        )
        assertArrayEquals(
            sha256("device v1"),
            engine.deviceSeen[localFile.absolutePath]?.sha256,
            "deviceSeen must be seeded with verified previousRecord digest",
        )
        assertEquals(9L, engine.deviceSeen[localFile.absolutePath]?.length)
        verify(atLeast = 1) {
            Logger.i(any(), match<String> { it.contains("still matches the previous sync") })
        }
        verify(exactly = 0) {
            Logger.i(any(), match<String> { it.contains("was an upload this app did not finish") })
        }

        engine.documentRoom = { null }
        open()
        assertEquals("local edit v2", device.text("notes.txt"))
        assertTrue(engine.uploadsInFlight().isEmpty())
    }

    @Test
    fun `unfinished upload on a symlink mirror entry retires stale journal record without uploading target`() {
        addDeviceFile("notes.txt", "device v1")
        open()

        val secret = File(filesDir, "secret.txt").apply { writeText("SECRET") }
        val localFile = File(mirror, "notes.txt")
        assertTrue(localFile.delete())
        Files.createSymbolicLink(localFile.toPath(), secret.toPath())

        val journal = File(filesDir, SafSyncEngine.UPLOADS_IN_FLIGHT_FILE)
        journal.writeText(localFile.absolutePath)

        open()

        assertEquals("device v1", device.text("notes.txt"))
        assertFalse(localFile.absolutePath in engine.uploadsInFlight())
    }

    @Test
    fun `write-back arm matching previousRecord seeds deviceSeen with device digest when upload defers`() {
        addDeviceFile("notes.txt", "device v1", modified = 1_700_000_000_000L)
        open()

        val localFile = File(mirror, "notes.txt").apply {
            writeText("local edit v2")
            setLastModified(2_000_000_000_000L)
        }
        engine.documentRoom = { DocumentMeasure(length = 9L, occupied = 0L, free = 2L) }
        open()

        assertArrayEquals(
            sha256("device v1"),
            engine.deviceSeen[localFile.absolutePath]?.sha256,
            "deferred write-back must keep verified device digest rather than local mirror digest",
        )
        assertEquals(9L, engine.deviceSeen[localFile.absolutePath]?.length)
    }

    @Test
    fun `writeLocalToSaf queries documentRoom first and checks shortfall against max of attributes and channelSize`() {
        addDeviceFile("notes.txt", "initial")
        open()

        val localFile = File(mirror, "notes.txt").apply { writeText("12345") }
        engine.documentRoom = {
            // Append after openOutboundSource captured attributes.size() == 5, so channelSize() == 15.
            localFile.appendText("6789012345")
            // Room = 7 + 4 = 11: enough for initial attributes (5), short of channelSize (15).
            DocumentMeasure(length = 7L, occupied = 0L, free = 4L)
        }

        localFile.let {
            engine.handleMirrorEvent(FileObserver.MODIFY, it, mirror, device.treeUri)
            engine.runWriteBackLoop { false }
        }

        assertTrue(device.writeCalls.isEmpty(), "shortfall against channelSize must defer before opening output stream")
        assertTrue(engine.heldBack.containsKey(localFile.absolutePath))
        assertEquals("initial", device.text("notes.txt"))
    }

    @Test
    fun `askForChildren and deviceStamp treat missing or null COLUMN_SIZE as zero`() {
        val docUri = DocumentsContract.buildDocumentUriUsingTree(device.treeUri, "doc:1")

        // Case 1: provider omits COLUMN_SIZE completely (getColumnIndex returns -1).
        val missingSizeCursor = mockk<Cursor>(relaxed = true)
        var row = -1
        every { missingSizeCursor.moveToFirst() } returns true
        every { missingSizeCursor.moveToNext() } answers { ++row == 0 }
        every { missingSizeCursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID) } returns 0
        every { missingSizeCursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME) } returns 1
        every { missingSizeCursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_MIME_TYPE) } returns 2
        every { missingSizeCursor.getColumnIndex(any()) } answers {
            when (firstArg<String>()) {
                DocumentsContract.Document.COLUMN_LAST_MODIFIED -> 3
                else -> -1
            }
        }
        every { missingSizeCursor.getString(0) } returns "doc:1"
        every { missingSizeCursor.getString(1) } returns "nosize.txt"
        every { missingSizeCursor.getString(2) } returns "text/plain"
        every { missingSizeCursor.getLong(3) } returns 1_700_000_000_000L
        every { device.resolver.query(any(), any(), any(), any(), any()) } answers {
            row = -1
            missingSizeCursor
        }

        val docs = mutableListOf<DocumentInfo>()
        val skipped = mutableListOf<String>()
        assertTrue(engine.walkTreeImpl(device.treeUri, device.rootId, "", docs, skipped))
        assertEquals(0L, docs.single().size)
        assertEquals(1_700_000_000_000L to 0L, engine.deviceStamp(docUri))

        // Case 2: COLUMN_SIZE is present but NULL on the row.
        val nullSizeCursor = mockk<Cursor>(relaxed = true)
        every { nullSizeCursor.moveToFirst() } returns true
        every { nullSizeCursor.moveToNext() } answers { ++row == 0 }
        every { nullSizeCursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID) } returns 0
        every { nullSizeCursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME) } returns 1
        every { nullSizeCursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_MIME_TYPE) } returns 2
        every { nullSizeCursor.getColumnIndex(any()) } answers {
            when (firstArg<String>()) {
                DocumentsContract.Document.COLUMN_SIZE -> 3
                DocumentsContract.Document.COLUMN_LAST_MODIFIED -> 4
                else -> -1
            }
        }
        every { nullSizeCursor.isNull(3) } returns true
        every { nullSizeCursor.isNull(4) } returns false
        every { nullSizeCursor.getString(0) } returns "doc:1"
        every { nullSizeCursor.getString(1) } returns "nullsize.txt"
        every { nullSizeCursor.getString(2) } returns "text/plain"
        every { nullSizeCursor.getLong(3) } returns 999L
        every { nullSizeCursor.getLong(4) } returns 1_700_000_000_000L
        every { device.resolver.query(any(), any(), any(), any(), any()) } answers {
            row = -1
            nullSizeCursor
        }

        docs.clear()
        assertTrue(engine.walkTreeImpl(device.treeUri, device.rootId, "", docs, skipped))
        assertEquals(0L, docs.single().size)
        assertEquals(1_700_000_000_000L to 0L, engine.deviceStamp(docUri))
    }

    @Test
    fun `askForChildren skips rows with null or empty COLUMN_DOCUMENT_ID`() {
        val ids = listOf(null, "", "doc:good")
        val names = listOf("null.txt", "empty.txt", "good.txt")
        var row = -1
        val cursor = mockk<Cursor>(relaxed = true)
        every { cursor.moveToNext() } answers { ++row < ids.size }
        every { cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID) } returns 0
        every { cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME) } returns 1
        every { cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_MIME_TYPE) } returns 2
        every { cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE) } returns 3
        every { cursor.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED) } returns -1
        every { cursor.getString(0) } answers { ids[row] }
        every { cursor.getString(1) } answers { names[row] }
        every { cursor.getString(2) } returns "text/plain"
        every { cursor.getLong(3) } returns 5L
        every { device.resolver.query(any(), any(), any(), any(), any()) } answers {
            row = -1
            cursor
        }

        val docs = mutableListOf<DocumentInfo>()
        val skipped = mutableListOf<String>()
        val gaps = ListingGaps()
        assertTrue(engine.walkTreeImpl(device.treeUri, device.rootId, "", docs, skipped, gaps = gaps))
        assertEquals(listOf("good.txt"), docs.map { it.relativePath })
        assertEquals(2, gaps.unusableNames)
        assertTrue("" in gaps.unsafeNameFolders)
    }

    @Test
    fun `readChildren and providerHolds fail closed on null or empty COLUMN_DOCUMENT_ID`() {
        for (badId in listOf<String?>(null, "")) {
            var row = -1
            val cursor = mockk<Cursor>(relaxed = true)
            every { cursor.moveToNext() } answers { ++row == 0 }
            every { cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID) } returns 0
            every { cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME) } returns 1
            every { cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_MIME_TYPE) } returns 2
            every { cursor.getString(0) } returns badId
            every { cursor.getString(1) } returns "notes.txt"
            every { cursor.getString(2) } returns "text/plain"
            every { device.resolver.query(any(), any(), any(), any(), any()) } answers {
                row = -1
                cursor
            }

            assertThrows(IOException::class.java) {
                engine.findChildDocument(device.treeUri, device.rootId, "notes.txt")
            }
            assertNull(
                engine.providerHoldsImpl(device.treeUri, "notes.txt"),
                "providerHoldsImpl must return null on matching row with empty/null docId",
            )
            assertTrue(
                engine.providerHoldsDocumentImpl(device.treeUri, "notes.txt"),
                "providerHoldsDocumentImpl must treat null providerHoldsImpl as held",
            )
        }
    }
}
