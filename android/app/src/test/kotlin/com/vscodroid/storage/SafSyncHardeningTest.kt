package com.vscodroid.storage

import android.database.Cursor
import android.net.Uri
import android.os.FileObserver
import android.os.SystemClock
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
    fun `partly-written upload matching previousRecord skips set-aside, downgrades to unwritten, and seeds deviceSeen`() {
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
        assertFalse(
            localFile.absolutePath in engine.partlyWrittenUploads(),
            "previousRecord-matched deferral before opening wt must downgrade entry to unwritten",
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
    fun `genuine truncated upload deferral stays in partlyWrittenUploads`() {
        addDeviceFile("notes.txt", "device v1")
        open()

        val localFile = File(mirror, "notes.txt").apply { writeText("local edit v2") }
        device.find("notes.txt")!!.apply {
            bytes = "local".toByteArray()
            lastModified += 1_000L
        }
        val journal = File(filesDir, SafSyncEngine.UPLOADS_IN_FLIGHT_FILE)
        journal.writeText(localFile.absolutePath)
        assertTrue(localFile.absolutePath in engine.partlyWrittenUploads())

        engine.documentRoom = { DocumentMeasure(length = 5L, occupied = 0L, free = 2L) }
        open()

        val sideCars = mirror.listFiles().orEmpty().filter { it.name.startsWith("notes.txt.device-") }
        assertTrue(sideCars.isEmpty(), "truncated upload must not create .device- sidecar")
        assertTrue(localFile.absolutePath in engine.uploadsInFlight())
        assertTrue(
            localFile.absolutePath in engine.partlyWrittenUploads(),
            "genuine truncated-upload deferral must remain in partlyWrittenUploads",
        )
        verify(atLeast = 1) {
            Logger.i(any(), match<String> { it.contains("was an upload this app did not finish") })
        }

        engine.documentRoom = { null }
        open()
        assertEquals("local edit v2", device.text("notes.txt"))
        assertTrue(engine.uploadsInFlight().isEmpty())
    }

    @Test
    fun `append-edit repair checks previousRecord before truncated-mirror prefix and seeds deviceSeen`() {
        addDeviceFile("notes.txt", "hello")
        open()

        val localFile = File(mirror, "notes.txt").apply { writeText("hello world") }
        val journal = File(filesDir, SafSyncEngine.UPLOADS_IN_FLIGHT_FILE)
        journal.writeText(localFile.absolutePath)

        engine.documentRoom = { DocumentMeasure(length = 5L, occupied = 0L, free = 2L) }
        open()

        assertArrayEquals(
            sha256("hello"),
            engine.deviceSeen[localFile.absolutePath]?.sha256,
            "append-edit matching previousRecord must seed deviceSeen instead of taking truncated-mirror arm",
        )
        assertEquals(5L, engine.deviceSeen[localFile.absolutePath]?.length)
        assertTrue(localFile.absolutePath in engine.uploadsInFlight())
        assertFalse(localFile.absolutePath in engine.partlyWrittenUploads())
        verify(atLeast = 1) {
            Logger.i(any(), match<String> { it.contains("still matches the previous sync") })
        }
        verify(exactly = 0) {
            Logger.i(any(), match<String> { it.contains("was an upload this app did not finish") })
        }
    }

    @Test
    fun `unfinished upload on a leaf symlink retires stale journal cleanly and replaces link with device copy`() {
        addDeviceFile("notes.txt", "device v1", modified = 1_700_000_000_000L)
        open()

        device.find("notes.txt")!!.apply {
            bytes = "device v2".toByteArray()
            lastModified = 1_700_000_010_000L
        }
        val secret = File(filesDir, "secret.txt").apply {
            writeText("SECRET")
            setLastModified(2_000_000_000_000L)
        }
        val localFile = File(mirror, "notes.txt")
        assertTrue(localFile.delete())
        Files.createSymbolicLink(localFile.toPath(), secret.toPath())

        val journal = File(filesDir, SafSyncEngine.UPLOADS_IN_FLIGHT_FILE)
        journal.writeText(localFile.absolutePath)

        open()

        assertEquals("device v2", device.text("notes.txt"))
        assertEquals("SECRET", secret.readText())
        assertFalse(Files.isSymbolicLink(localFile.toPath()), "leaf symlink must be replaced by device copy")
        assertEquals("device v2", localFile.readText())
        assertFalse(localFile.absolutePath in engine.uploadsInFlight())
        assertTrue(engine.heldBack.isEmpty(), "retired symlink upload must not enter heldBack")
        assertTrue(
            mirror.listFiles().orEmpty().none { it.name.startsWith("notes.txt.device-") },
            "retired symlink upload must not create .device- sidecar even when device changed",
        )
    }

    @Test
    fun `absent file and dangling symlink in unfinishedUploads retire stale partlyWritten journal`() {
        addDeviceFile("absent.txt", "device v1", modified = 1_700_000_000_000L)
        addDeviceFile("dangling.txt", "device v1", modified = 1_700_000_000_000L)
        open()

        val absentFile = File(mirror, "absent.txt")
        val danglingFile = File(mirror, "dangling.txt")
        assertTrue(absentFile.delete())
        assertTrue(danglingFile.delete())
        Files.createSymbolicLink(danglingFile.toPath(), File(filesDir, "nonexistent-target.txt").toPath())

        val journal = File(filesDir, SafSyncEngine.UPLOADS_IN_FLIGHT_FILE)
        journal.writeText("${absentFile.absolutePath}\n${danglingFile.absolutePath}")
        assertTrue(absentFile.absolutePath in engine.partlyWrittenUploads())
        assertTrue(danglingFile.absolutePath in engine.partlyWrittenUploads())

        open()

        assertFalse(absentFile.absolutePath in engine.uploadsInFlight())
        assertFalse(danglingFile.absolutePath in engine.uploadsInFlight())
        assertFalse(absentFile.absolutePath in engine.partlyWrittenUploads())
        assertFalse(danglingFile.absolutePath in engine.partlyWrittenUploads())
        assertEquals("device v1", absentFile.readText())
        assertFalse(Files.isSymbolicLink(danglingFile.toPath()))
        assertEquals("device v1", danglingFile.readText())

        // A later external prefix edit must be preserved rather than treated as our truncated upload.
        absentFile.writeText("device v1 extended")
        absentFile.setLastModified(2_000_000_000_000L)
        device.find("absent.txt")!!.apply {
            bytes = "device".toByteArray()
            lastModified = 1_700_000_005_000L
        }

        open()

        val sideCars = mirror.listFiles().orEmpty().filter { it.name.startsWith("absent.txt.device-") }
        assertEquals(1, sideCars.size, "external prefix edit after stale journal retirement must be preserved")
        assertEquals("device", sideCars.single().readText())
    }

    @Test
    fun `normal Phase 2 replaces a leaf symlink even when target mtime is newer than device`() {
        addDeviceFile("notes.txt", "device bytes", modified = 1_700_000_000_000L)
        val secret = File(filesDir, "secret.txt").apply {
            writeText("SECRET")
            setLastModified(2_000_000_000_000L)
        }
        val localFile = File(mirror, "notes.txt")
        Files.createSymbolicLink(localFile.toPath(), secret.toPath())

        open()

        assertEquals("device bytes", device.text("notes.txt"))
        assertTrue(device.writeCalls.isEmpty(), "leaf symlink must never trigger outbound write-back")
        assertEquals("SECRET", secret.readText())
        assertFalse(Files.isSymbolicLink(localFile.toPath()))
        assertEquals("device bytes", localFile.readText())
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

    private fun listingCursor(rows: List<Triple<String?, String?, String>>): Cursor {
        var row = -1
        return mockk<Cursor>(relaxed = true) {
            every { extras } returns null
            every { moveToNext() } answers { ++row < rows.size }
            every { getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID) } returns 0
            every { getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME) } returns 1
            every { getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_MIME_TYPE) } returns 2
            every { getColumnIndex(DocumentsContract.Document.COLUMN_SIZE) } returns 3
            every { getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED) } returns 4
            every { isNull(any<Int>()) } returns false
            every { getString(0) } answers { rows[row].first }
            every { getString(1) } answers { rows[row].second }
            every { getString(2) } answers { rows[row].third }
            every { getLong(3) } returns 5L
            every { getLong(4) } returns 1_700_000_000_000L
        }
    }

    @Test
    fun `askForChildren marks missing COLUMN_DOCUMENT_ID incomplete and skips affected paths`() {
        val rows = listOf(
            Triple(null, "null.txt", "text/plain"),
            Triple("", "empty.txt", "text/plain"),
            Triple("doc:good", "good.txt", "text/plain"),
        )
        every { device.resolver.query(any(), any(), any(), any(), any()) } answers { listingCursor(rows) }

        val docs = mutableListOf<DocumentInfo>()
        val skipped = mutableListOf<String>()
        val gaps = ListingGaps()
        assertFalse(engine.walkTreeImpl(device.treeUri, device.rootId, "", docs, skipped, gaps = gaps))
        assertEquals(listOf("good.txt"), docs.map { it.relativePath })
        assertTrue("null.txt" in skipped, "missing-ID path null.txt must be in skipped")
        assertTrue("empty.txt" in skipped, "missing-ID path empty.txt must be in skipped")
        assertEquals(2, gaps.unusableNames)
        assertTrue(gaps.unsafeNameFolders.isEmpty(), "missing-ID rows with safe names must not be lumped into unsafeNameFolders")

        // A missing-ID row with an unsafe display name marks the parent folder unread.
        val unknownRows = listOf(
            Triple("", "../bad", "text/plain"),
            Triple("doc:good", "good.txt", "text/plain"),
        )
        every { device.resolver.query(any(), any(), any(), any(), any()) } answers { listingCursor(unknownRows) }
        val unknownDocs = mutableListOf<DocumentInfo>()
        val unknownSkipped = mutableListOf<String>()
        val unknownGaps = ListingGaps()
        assertFalse(engine.walkTreeImpl(device.treeUri, device.rootId, "", unknownDocs, unknownSkipped, gaps = unknownGaps))
        assertTrue("" in unknownSkipped)
        assertTrue("" in unknownGaps.unreadFolders)
        assertEquals(1, unknownGaps.unusableNames)
    }

    @Test
    fun `reconcileDeletions does not delete previously synced files or subtrees on null or empty docId`() {
        val keepId = addDeviceFile("keep.txt", "keep")
        addDeviceFile("missing-id.txt", "missing-id")
        addDeviceFile("sub/child.txt", "child")
        open()

        assertTrue(File(mirror, "keep.txt").isFile)
        assertTrue(File(mirror, "missing-id.txt").isFile)
        assertTrue(File(mirror, "sub/child.txt").isFile)

        val degradedRoot = listOf(
            Triple(keepId, "keep.txt", "text/plain"),
            Triple("", "missing-id.txt", "text/plain"),
            Triple(null, "sub", DocumentsContract.Document.MIME_TYPE_DIR),
        )
        every { device.resolver.query(any(), any(), any(), any(), any()) } answers {
            var row = -1
            mockk<Cursor>(relaxed = true) {
                every { extras } returns null
                every { moveToNext() } answers { ++row < degradedRoot.size }
                every { getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID) } returns 0
                every { getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME) } returns 1
                every { getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_MIME_TYPE) } returns 2
                every { getColumnIndex(DocumentsContract.Document.COLUMN_SIZE) } returns 3
                every { getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED) } returns 4
                every { isNull(any<Int>()) } returns false
                every { getString(0) } answers { degradedRoot[row].first }
                every { getString(1) } answers { degradedRoot[row].second }
                every { getString(2) } answers { degradedRoot[row].third }
                every { getLong(3) } answers { if (row == 0) 4L else 0L }
                every { getLong(4) } returns 1_700_000_000_000L
            }
        }

        open()

        assertEquals("keep", File(mirror, "keep.txt").readText())
        assertEquals("missing-id", File(mirror, "missing-id.txt").readText())
        assertEquals("child", File(mirror, "sub/child.txt").readText())
        assertTrue(File(mirror, "missing-id.txt").absolutePath in engine.unfetched)
        assertTrue(File(mirror, "sub").absolutePath in engine.unfetched)
    }

    @Test
    fun `askForChildren rejects duplicate sibling when one row has empty docId`() {
        val orderings = listOf(
            listOf(
                Triple("", "notes.txt", "text/plain"),
                Triple("doc:2", "notes.txt", "text/plain"),
                Triple("doc:ok", "ok.txt", "text/plain"),
            ),
            listOf(
                Triple("doc:2", "notes.txt", "text/plain"),
                Triple("", "notes.txt", "text/plain"),
                Triple("doc:ok", "ok.txt", "text/plain"),
            ),
        )
        for (rows in orderings) {
            every { device.resolver.query(any(), any(), any(), any(), any()) } answers { listingCursor(rows) }
            val docs = mutableListOf<DocumentInfo>()
            val skipped = mutableListOf<String>()
            val gaps = ListingGaps()

            assertFalse(engine.walkTreeImpl(device.treeUri, device.rootId, "", docs, skipped, gaps = gaps))
            assertEquals(listOf("ok.txt"), docs.map { it.relativePath }, "duplicate sibling doc:2 must not be synced")
            assertEquals(listOf("notes.txt"), skipped)
            assertEquals(2, gaps.unusableNames, "missing-ID duplicate pair must not be double-counted")
        }
    }

    @Test
    fun `readChildren and providerHolds fail closed on null or empty COLUMN_DOCUMENT_ID`() {
        for (badId in listOf<String?>(null, "")) {
            val rows = listOf(Triple(badId, "notes.txt", "text/plain"))
            every { device.resolver.query(any(), any(), any(), any(), any()) } answers { listingCursor(rows) }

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

    @Test
    fun `ChildListings, refileRenamedChildren, and holdsOnly fail closed on empty docId without breaking unrelated siblings`() {
        val rows = listOf(
            Triple("", "broken.txt", "text/plain"),
            Triple("doc:good", "good.txt", "text/plain"),
            Triple("doc:dup1", "dup.txt", "text/plain"),
            Triple("", "dup.txt", "text/plain"),
        )
        every { device.resolver.query(any(), any(), any(), any(), any()) } answers { listingCursor(rows) }

        val listings = ChildListings()
        assertEquals("doc:good", engine.findChildDocument(device.treeUri, device.rootId, "good.txt", listings)?.docId)
        assertThrows(IOException::class.java) {
            engine.findChildDocument(device.treeUri, device.rootId, "broken.txt", listings)
        }
        assertThrows(IOException::class.java) {
            engine.findChildDocument(device.treeUri, device.rootId, "dup.txt", listings)
        }
        assertNull(engine.findChildDocument(device.treeUri, device.rootId, "absent.txt", listings))

        engine.resetCache(device.treeUri)
        engine.refileRenamedChildren(device.treeUri, "renamed", device.rootId, setOf("good.txt", "broken.txt", "dup.txt"))
        assertEquals("doc:good", engine.renamedDocIds["renamed/good.txt"])
        assertNull(engine.renamedDocIds["renamed/broken.txt"])
        assertNull(engine.renamedDocIds["renamed/dup.txt"])

        engine.resetCache(device.treeUri)
        engine.cacheDocId(device.treeUri, "", device.rootId)
        assertTrue(engine.holdsOnly(device.treeUri, "", "good.txt", null))
        assertFalse(engine.holdsOnly(device.treeUri, "", "broken.txt", null))
        assertFalse(engine.holdsOnly(device.treeUri, "", "dup.txt", null))
        assertFalse(engine.holdsOnly(device.treeUri, "", "absent.txt", null))
    }

    @Test
    fun `providerHoldsImpl fails closed on empty path and duplicate names, and freeNameBeside fails closed on unknown state`() {
        assertNull(engine.providerHoldsImpl(device.treeUri, ""), "empty relativePath must return null")

        val dupLeafRows = listOf(
            Triple("doc:1", "notes.txt", "text/plain"),
            Triple("doc:2", "notes.txt", "text/plain"),
            Triple("doc:ok", "ok.txt", "text/plain"),
        )
        every { device.resolver.query(any(), any(), any(), any(), any()) } answers { listingCursor(dupLeafRows) }
        assertNull(engine.providerHoldsImpl(device.treeUri, "notes.txt"))
        assertTrue(engine.providerHoldsDocumentImpl(device.treeUri, "notes.txt"))
        assertEquals(true, engine.providerHoldsImpl(device.treeUri, "ok.txt"))
        assertEquals(false, engine.providerHoldsImpl(device.treeUri, "missing.txt"))

        val dupDirRows = listOf(
            Triple("dir:1", "sub", DocumentsContract.Document.MIME_TYPE_DIR),
            Triple("dir:2", "sub", DocumentsContract.Document.MIME_TYPE_DIR),
        )
        every { device.resolver.query(any(), any(), any(), any(), any()) } answers { listingCursor(dupDirRows) }
        assertNull(engine.providerHoldsImpl(device.treeUri, "sub/notes.txt"))

        // freeNameBeside returns null when providerHoldsImpl returns null, and a candidate only when false.
        every { device.resolver.query(any(), any(), any(), any(), any()) } returns null
        assertNull(engine.freeNameBeside(mirror, device.treeUri, "folder"))

        every { device.resolver.query(any(), any(), any(), any(), any()) } answers { listingCursor(emptyList()) }
        assertNotNull(engine.freeNameBeside(mirror, device.treeUri, "folder"))
    }

    @Test
    fun `removeEmptiedFolders does not delete an empty directory through an ancestor symlink`() {
        addDeviceFile("sub/nested/a.txt", "hello")
        addDeviceFile("real/empty/b.txt", "world")
        addDeviceFile("keep.txt", "stay")
        open()

        val outside = File(filesDir, "outside-empty").apply { mkdirs() }
        val outsideNested = File(outside, "nested").apply { mkdirs() }

        assertTrue(File(mirror, "sub").deleteRecursively())
        Files.createSymbolicLink(File(mirror, "sub").toPath(), outside.toPath())

        device.removeElsewhere("sub")
        device.removeElsewhere("real")
        open()

        assertTrue(outsideNested.isDirectory, "empty directory outside mirror must not be deleted through ancestor symlink")
        assertTrue(Files.isSymbolicLink(File(mirror, "sub").toPath()))
        assertFalse(File(mirror, "real/empty").exists(), "control: real emptied mirror folder must be removed")
        assertFalse(File(mirror, "real").exists(), "control: real emptied parent folder must be removed")
    }

    @Test
    fun `initialSync and watchMadeDuringOpen do not follow external or intra-mirror directory symlinks`() {
        val outside = File(filesDir, "outside-dir").apply { mkdirs() }
        val outsideExistingSub = File(outside, "existing").apply { mkdirs() }
        val realDir = File(mirror, "real").apply { mkdirs() }
        val extLink = File(mirror, "ext")
        val aliasLink = File(mirror, "alias")
        Files.createSymbolicLink(extLink.toPath(), outside.toPath())
        Files.createSymbolicLink(aliasLink.toPath(), realDir.toPath())

        addDeviceFile("ext/child/a.txt", "ext-data")
        addDeviceFile("alias/child/b.txt", "alias-data")
        addDeviceFile("real/ok.txt", "ok-data")

        val watchedDirs = mutableListOf<File>()
        engine.directoryWatchFactory = { dir, _ ->
            watchedDirs += dir
            mockk(relaxed = true)
        }

        open()

        assertFalse(File(outside, "child").exists(), "mkdirs must not follow external directory symlink")
        assertFalse(File(realDir, "child").exists(), "mkdirs must not follow intra-mirror directory symlink")
        assertEquals("ok-data", File(realDir, "ok.txt").readText())
        assertTrue(extLink.absolutePath in engine.unfetched)
        assertTrue(aliasLink.absolutePath in engine.unfetched)
        assertTrue(File(extLink, "child").absolutePath in engine.unfetched)
        assertTrue(File(aliasLink, "child").absolutePath in engine.unfetched)
        assertFalse(watchedDirs.any { it == extLink || it == aliasLink || it == outside })

        // Direct watchMadeDuringOpen must refuse leaf and ancestor symlinks.
        val directWatched = mutableListOf<File>()
        engine.directoryWatchFactory = { dir, _ ->
            directWatched += dir
            mockk(relaxed = true)
        }
        val changes = SafSyncEngine.ChangesDuringOpen(root = mirror)
        engine.watchMadeDuringOpen(changes, extLink, mirror)
        engine.watchMadeDuringOpen(changes, aliasLink, mirror)
        engine.watchMadeDuringOpen(changes, File(extLink, outsideExistingSub.name), mirror)
        assertTrue(directWatched.isEmpty(), "watchMadeDuringOpen must never watch a symlink or descendant of one")
    }

    @Test
    fun `a rescan ends the watch of a directory a symlink has taken the place of, or of one above it`() {
        val outside = File(filesDir, "outside-watch").apply { mkdirs() }
        File(outside, "nested").mkdirs()
        val watchedLeaf = File(mirror, "watched").apply { mkdirs() }
        val watchedParent = File(mirror, "parent").apply { mkdirs() }
        val watchedNested = File(watchedParent, "nested").apply { mkdirs() }

        val owner = WatchSession(mirror)
        SafSyncEngine::class.java.getDeclaredField("session").apply {
            isAccessible = true
            set(engine, owner)
        }
        val leafObserver = mockk<SafSyncEngine.DirectoryObserver>(relaxed = true)
        val nestedObserver = mockk<SafSyncEngine.DirectoryObserver>(relaxed = true)
        engine.watchers[watchedLeaf] = leafObserver
        engine.watchers[watchedNested] = nestedObserver
        engine.watchedDirectoryKeys[watchedLeaf.absolutePath] = "leaf-key"
        engine.watchedDirectoryKeys[watchedNested.absolutePath] = "nested-key"

        assertTrue(watchedLeaf.delete())
        Files.createSymbolicLink(watchedLeaf.toPath(), outside.toPath())
        assertTrue(watchedParent.deleteRecursively())
        Files.createSymbolicLink(watchedParent.toPath(), outside.toPath())

        engine.endEveryWatch(owner)

        verify(exactly = 1) { leafObserver.stopWatching() }
        verify(exactly = 1) { nestedObserver.stopWatching() }
        assertFalse(watchedLeaf in engine.watchers)
        assertFalse(watchedNested in engine.watchers)
        assertFalse(engine.watchedDirectoryKeys.containsKey(watchedLeaf.absolutePath))
        assertFalse(engine.watchedDirectoryKeys.containsKey(watchedNested.absolutePath))
    }

    @Test
    fun `deferred Phase 2 write-back after setAsideDeviceCopy skips uploadsDone increment and avoids duplicate sidecars`() {
        var clockMs = 1_000_000L
        every { SystemClock.elapsedRealtime() } answers { clockMs }

        val notesDocId = addDeviceFile("notes.txt", "device v1", modified = 1_700_000_000_000L)
        open()

        device.find("notes.txt")!!.apply {
            bytes = "device v2".toByteArray()
            lastModified = 1_700_000_005_000L
        }
        val localFile = File(mirror, "notes.txt").apply {
            writeText("local edit v3")
            setLastModified(2_000_000_000_000L)
        }
        engine.documentRoom = { DocumentMeasure(length = 9L, occupied = 0L, free = 2L) }

        open()

        val sideCarsAfterOpen = mirror.listFiles().orEmpty().filter { it.name.startsWith("notes.txt.device-") }
        assertEquals(1, sideCarsAfterOpen.size)
        assertEquals("device v2", sideCarsAfterOpen.single().readText())
        assertFalse(notesDocId in device.writeCalls, "deferred write-back must not open output stream for notes.txt")
        assertEquals("device v2", device.text("notes.txt"))
        assertArrayEquals(sha256("device v2"), engine.deviceSeen[localFile.absolutePath]?.sha256)
        assertEquals(9L, engine.deviceSeen[localFile.absolutePath]?.length)
        assertTrue(engine.heldBack.containsKey(localFile.absolutePath))
        verify(atLeast = 2) {
            Logger.i(any(), match<String> { it.contains("0 written back") })
        }
        verify(exactly = 0) {
            Logger.i(any(), match<String> { it.contains("1 written back") })
        }

        // Retry while room is still short: seeded deviceSeen avoids creating a duplicate sidecar.
        clockMs += SafSyncEngine.HELD_BACK_RETRY_FIRST_MS
        var deferredRetries = 0
        while (engine.retryHeldBack(WatchSession(mirror))) {
            deferredRetries++
        }
        assertTrue(deferredRetries >= 1, "at least one held-back save must retry when due")
        val sideCarsAfterDeferredRetry = mirror.listFiles().orEmpty().filter { it.name.startsWith("notes.txt.device-") }
        assertEquals(1, sideCarsAfterDeferredRetry.size, "deferred retry must not create duplicate .device- sidecar")

        // Once room recovers, retry uploads the mirror copy without creating another sidecar.
        engine.documentRoom = { null }
        clockMs += SafSyncEngine.HELD_BACK_RETRY_FIRST_MS * 2
        var recoveredRetries = 0
        while (engine.retryHeldBack(WatchSession(mirror))) {
            recoveredRetries++
        }
        assertTrue(recoveredRetries >= 1, "held-back saves must drain once room recovers")
        assertEquals("local edit v3", device.text("notes.txt"))
        val sideCarsAfterSuccess = mirror.listFiles().orEmpty().filter { it.name.startsWith("notes.txt.device-") }
        assertEquals(1, sideCarsAfterSuccess.size)
    }

    @Test
    fun `isSafeSegment rejects NUL and canTakeOut uses holdsNothing and confined openOutboundSource`() {
        assertFalse(SafSyncEngine.isSafeSegment("a\u0000b"))
        assertFalse(SafSyncEngine.isSafeSegment("\u0000"))

        // Directory with a single broken empty-docId row must not be treated as empty by canTakeOut.
        every { device.resolver.query(any(), any(), any(), any(), any()) } answers {
            listingCursor(listOf(Triple("", "broken.txt", "text/plain")))
        }
        val dirJob = SyncJob(
            type = SyncType.DELETE,
            localPath = File(mirror, "dir").absolutePath,
            safDocUri = device.treeUri,
            safParentUri = null,
            safTreeUri = device.treeUri,
            timestamp = 0L,
            relativePath = "dir",
            isDirectory = true,
            mirrorRoot = mirror,
        )
        assertFalse(engine.canTakeOut(dirJob, File(mirror, "dir"), null))

        // File reachable only through an ancestor symlink must be refused by canTakeOut.
        val freshDevice = SafVirtualDevice()
        val freshEngine = freshDevice.install(filesDir)
        freshDevice.addFile("link/a.txt", "same")
        freshDevice.addFile("real/a.txt", "same")
        val outside = File(filesDir, "outside-takeout").apply { mkdirs() }
        File(outside, "a.txt").writeText("same")
        Files.createSymbolicLink(File(mirror, "link").toPath(), outside.toPath())
        File(mirror, "real").mkdirs()
        File(mirror, "real/a.txt").writeText("same")

        val fileJob = SyncJob(
            type = SyncType.DELETE,
            localPath = File(mirror, "old/a.txt").absolutePath,
            safDocUri = null,
            safParentUri = null,
            safTreeUri = freshDevice.treeUri,
            timestamp = 0L,
            relativePath = "old/a.txt",
            isDirectory = false,
            mirrorRoot = mirror,
        )
        assertFalse(freshEngine.canTakeOut(fileJob, File(mirror, "link/a.txt"), null))
        assertTrue(freshEngine.canTakeOut(fileJob, File(mirror, "real/a.txt"), null))
    }

    @Test
    fun `readSyncedRecord decodes malformed UTF-8 leniently and renameRecordRowsUnder fails closed on unreadable record`() {
        addDeviceFile("ok.txt", "hello")
        open()

        val record = File(mirror.path + SafSyncEngine.SYNCED_RECORD_SUFFIX)
        // Corrupt a byte in a filename row with invalid UTF-8 (0xFF); lenient decoder must still read the header and rows.
        val validBytes = record.readBytes()
        val withBadUtf8 = validBytes + byteArrayOf('\n'.code.toByte(), 0xFF.toByte(), '\t'.code.toByte(), '1'.code.toByte(), '\t'.code.toByte(), '1'.code.toByte())
        record.writeBytes(withBadUtf8)
        val decoded = engine.readSyncedRecord(record)
        assertNotNull(decoded, "malformed UTF-8 byte in .synced must not brick readSyncedRecord")
        assertEquals(SafSyncEngine.RECORD_HEADER, decoded!!.firstOrNull())

        // Replace .synced with a symlink so readSyncedRecord returns null -> renameRecordRowsUnder must return false.
        val target = File(filesDir, "outside-record").apply { writeText("x") }
        assertTrue(record.delete())
        Files.createSymbolicLink(record.toPath(), target.toPath())
        assertFalse(
            engine.renameRecordRowsUnder(File(mirror, "a").absolutePath, File(mirror, "b").absolutePath),
            "unreadable synced record must return false from renameRecordRowsUnder",
        )
        assertTrue(record.delete())
    }

    @Test
    fun `folder record trims incomplete trailing line on append and MIRROR_RECORD_PARTIAL matches sorted partial`() {
        val record = File(mirror.path + SafSyncEngine.SYNCED_RECORD_SUFFIX)
        val mark = File(mirror.path + SafSyncEngine.SORTED_RECORD_SUFFIX)
        val sub = File(mirror, "sub").apply { mkdirs() }
        val doc = DocumentInfo(
            uri = device.treeUri,
            docId = "doc-sub",
            relativePath = "sub",
            isDirectory = true,
            size = 0L,
            lastModified = 1000L,
        )
        engine.writeDeviceFolders(record, mirror, listOf(doc))
        assertFalse(File(mark.parentFile, mark.name + SafSyncEngine.PARTIAL_SUFFIX).exists())

        // Simulate a torn trailing append without a trailing newline.
        mark.appendText("+\tpartial-without-newline")
        val endBefore = engine.folderLogEnd(record)
        assertNotNull(endBefore)
        assertTrue(endBefore!! < mark.length(), "folderLogEnd must stop at the last complete newline")

        val added = File(mirror, "added").apply { mkdirs() }
        engine.noteDeviceFolder(mirror, added, engine.folderTags.ensure(added))
        val parsed = engine.recordedFolders(mirror)
        assertNotNull(parsed)
        assertTrue("sub" in parsed!! && "added" in parsed, "trimmed append must preserve complete rows and add new folder: $parsed")
        assertFalse("partial-without-newline" in parsed, "torn trailing line must not survive append")

        assertTrue(
            SafStorageManager.MIRROR_RECORD_PARTIAL.matches("0123456789ab.sorted.vscodroid-partial"),
            "MIRROR_RECORD_PARTIAL must match staged .sorted partial sidecar",
        )
        assertTrue(
            SafStorageManager.MIRROR_RECORD_PARTIAL.matches("0123456789ab.synced.vscodroid-partial"),
            "MIRROR_RECORD_PARTIAL must still match staged .synced partial sidecar",
        )
    }

    @Test
    fun `restampUnchangedMirror advances mtime past before plus one second when a concurrent edit lands`() {
        addDeviceFile("race.txt", "before")
        open()

        val local = File(mirror, "race.txt")
        val futureMtime = System.currentTimeMillis() + 60_000L
        assertTrue(local.setLastModified(futureMtime))
        val targetModified = futureMtime - 30_000L

        engine.openOutboundPath(local, mirror).use { dest ->
            val before = dest.attributes()
            // Overwrite with different bytes so digest check fails and triggers restoration.
            local.writeText("edited-during-restamp")
            val wrongDigest = MessageDigest.getInstance("SHA-256").digest("before".toByteArray())
            val res = engine.restampUnchangedMirror(dest, local, mirror, before, wrongDigest, targetModified)
            assertNull(res)
            assertTrue(
                local.lastModified() >= before.lastModifiedTime().toMillis() + 1000L,
                "concurrent edit restoration must advance mtime strictly past before (${before.lastModifiedTime().toMillis()}), got ${local.lastModified()}",
            )
        }
    }
}
