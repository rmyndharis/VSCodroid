package com.vscodroid.storage

import android.content.ContentResolver
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.FileObserver
import android.os.SystemClock
import android.provider.DocumentsContract
import com.vscodroid.SourceScan
import com.vscodroid.util.Logger
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * A save while the folder is open, meeting an edit another app made to the same document
 * since this engine last read or wrote it.
 *
 * The device is read only when the folder is opened, and a save opens the document with
 * `"wt"`, which truncates at open. So an edit made on the device while the folder was open
 * was replaced by the next save of that file, with no copy of it anywhere. The engine now
 * remembers what the device reported for each document (time and size) and, when that has
 * moved, keeps the device copy beside the mirror file as `.device-<time>` before writing.
 *
 * The device here is one document, `notes.txt`, whose text, time and size the cases move
 * by hand, and for a case about the open's reads a second, `other.txt`, that nothing
 * changes. A write through `"wt"` lands like the platform provider's: it replaces the text
 * and advances the time before close() returns. [LateStamp] is the other kind of provider,
 * which reports a write's final time and size only after that.
 */
class SafLiveDeviceEditTest {

    @TempDir
    lateinit var root: File

    private lateinit var mirror: File
    private lateinit var context: Context
    private lateinit var resolver: ContentResolver
    private lateinit var engine: SafSyncEngine
    private lateinit var treeUri: Uri
    private val workers = SafTestWorkers()
    private val providerReleases = mutableListOf<CountDownLatch>()
    private val uris = mutableMapOf<String, Uri>()

    private var deviceText = "v1"
    private var deviceModified = OPENED_AT
    private var deviceSize = 2L
    private var deviceHasClock = true

    /**
     * False for a provider that reports no size: its column reads back as [unknownSize], 0
     * where it is null, or the -1 some providers give for a size they do not know.
     */
    private var deviceHasSize = true
    private var unknownSize = 0L
    private var writes = 0

    /** How many times the device document was opened for reading. */
    private var reads = 0

    /** How many bytes were read from the device document, over all opens. */
    private var bytesRead = 0L

    /** False for a provider that will not open the document for reading, as offline. */
    private var deviceReadable = true

    /** What the engine's held-back saves are timed by, `SystemClock.elapsedRealtime()`. */
    private var clock = 0L
    private val failed = mutableListOf<File>()
    private val preservedNotices = mutableListOf<List<File>>()

    /** What the engine said it kept in the device folder when a delete would have taken it. */
    private val kept = mutableListOf<File>()

    /**
     * For each of [kept], whether it was said to be kept because the device's version may have
     * changed since the editor read it, rather than because the editor never had it.
     */
    private val keptAsChanged = mutableListOf<Boolean>()

    /** What the engine said of a delete the device folder did not take, busy or refused. */
    private val deleteNotices = mutableListOf<String>()
    private val localPreservedNotices = mutableListOf<List<File>>()

    /** Whether the device holds `notes.txt` at all; the editor can delete and make it again. */
    private var deviceHasDocument = true

    /** The id the device gives `notes.txt` now. */
    private var docId = "doc:notes.txt"

    /**
     * Documents another app deleted, on a provider whose ids are not paths: a query finds no
     * row, nothing opens them, and the document a create makes next gets an id of its own.
     */
    private val gone = mutableSetOf<Uri>()

    /** Set to make the provider fail the first query after the next write lands. */
    private var failStampAfterNextWrite = false
    private var failNextQuery = false

    /** Set to make the provider fail the next query for one document, the stamp query. */
    private var failStampQuery = false

    /** How many of the next `"wt"` streams fail at their first byte, before anything lands. */
    private var failWriteStreams = 0

    /** How many of the next `"wt"` opens the provider answers with no stream at all, so nothing is written. */
    private var refusedWriteStreams = 0

    /** Where set, a read of the document ends after this many bytes, whatever size the provider reports. */
    private var readEndsAfter: Int? = null

    /**
     * How many of the next write streams truncate the document as `"wt"` does at open and then fail after [cutShortBytes]
     * bytes, leaving the document holding the leading bytes of what was being written.
     */
    private var cutShortStreams = 0
    private var cutShortBytes = 0

    /** How the provider reports a write; null for one whose stamp is final at close(). */
    private var lateStamp: LateStamp? = null

    /** What a [lateStamp] provider reports once it has finished the last write. */
    private var settled: Pair<Long, Long>? = null

    /** A second document, `other.txt`, listed after `notes.txt` when set, at [otherModified]. */
    private var otherText: String? = null
    private var otherModified = OPENED_AT

    /**
     * Providers that finish what they report for a write after its stream has closed. Each
     * entry says what is reported right after close() and once the provider is done; no
     * other app writes in between. A FAT card behind the FUSE cache rounds the time the
     * way [WHOLE_SECONDS] does, and Round Sync's cache moves the way [ROW] does.
     */
    enum class LateStamp {
        /** MTP: the row, time and size, is rewritten once the object reaches the device. */
        ROW,

        /** Nextcloud: the close stamps milliseconds, the finished upload whole seconds. */
        WHOLE_SECONDS,

        /** MTP to an Android phone, which keeps the old time: only the size moves, later. */
        SIZE,

        /** The time moves first and the length later, and the next save comes in between. */
        TIME_BEFORE_SIZE,
    }

    @BeforeEach
    fun setUp() {
        mockkObject(Logger)
        every { Logger.i(any(), any()) } just Runs
        every { Logger.d(any(), any()) } just Runs
        every { Logger.w(any(), any()) } just Runs
        every { Logger.w(any(), any(), any()) } just Runs
        every { Logger.e(any(), any()) } just Runs
        every { Logger.e(any(), any(), any()) } just Runs

        mockkStatic(SystemClock::class)
        every { SystemClock.elapsedRealtime() } answers { clock }

        mockkStatic(DocumentsContract::class)
        every { DocumentsContract.getTreeDocumentId(any()) } returns "root"
        every { DocumentsContract.buildChildDocumentsUriUsingTree(any(), any()) } returns
            mockk(relaxed = true)
        every { DocumentsContract.buildDocumentUriUsingTree(any(), any()) } answers {
            uris.getOrPut(secondArg()) { mockk(relaxed = true) }
        }
        every { DocumentsContract.getDocumentId(any()) } answers {
            uris.entries.first { it.value === firstArg<Uri>() }.key
        }
        every { DocumentsContract.deleteDocument(any(), any()) } answers {
            deviceHasDocument = false
            true
        }
        // A new document is empty and stamped with the time it was made.
        every { DocumentsContract.createDocument(any(), any(), any(), any()) } answers {
            deviceHasDocument = true
            deviceText = ""
            deviceSize = 0
            deviceModified = CREATED_AT
            if (uris[docId] in gone) docId += "+"
            uris.getOrPut(docId) { mockk(relaxed = true) }
        }

        resolver = mockk(relaxed = true)
        every { resolver.query(any(), any(), any(), any(), any()) } answers {
            if (firstArg<Uri>() in gone) return@answers mockk<Cursor>(relaxed = true)
            if (failNextQuery) {
                failNextQuery = false
                throw IllegalStateException("the provider did not answer")
            }
            val document = firstArg<Uri>() in uris.values
            if (document && failStampQuery) {
                failStampQuery = false
                throw IllegalStateException("the provider did not answer for the document")
            }
            deviceCursor(listing = !document)
        }
        // A real stream: a relaxed one answers 0 from `read`, and `copyTo` spins on it.
        every { resolver.openInputStream(any()) } answers {
            reads++
            if (firstArg<Uri>() in gone) throw FileNotFoundException("deleted by another app")
            if (!deviceReadable) throw IOException("offline")
            val text = if (firstArg<Uri>() === uris[OTHER_ID]) otherText!! else deviceText
            object : ByteArrayInputStream(text.toByteArray().let { bytes -> readEndsAfter?.let { bytes.copyOf(minOf(it, bytes.size)) } ?: bytes }) {
                override fun read(b: ByteArray, off: Int, len: Int) =
                    super.read(b, off, len).also { if (it > 0) bytesRead += it }

                override fun read() = super.read().also { if (it >= 0) bytesRead++ }
            }
        }
        every { resolver.openOutputStream(any(), "wt") } answers {
            if (firstArg<Uri>() in gone) throw FileNotFoundException("deleted by another app")
            if (refusedWriteStreams > 0) {
                refusedWriteStreams--
                return@answers null
            }
            if (cutShortStreams > 0) {
                cutShortStreams--
                land(ByteArray(0))
                object : OutputStream() {
                    private val written = ByteArrayOutputStream()

                    override fun write(b: Int) {
                        if (written.size() >= cutShortBytes) throw IOException("cut short")
                        written.write(b)
                        land(written.toByteArray())
                    }
                }
            } else if (failWriteStreams > 0) {
                failWriteStreams--
                object : OutputStream() {
                    override fun write(b: Int) = throw IOException("cut short")
                }
            } else {
                object : ByteArrayOutputStream() {
                    override fun close() = land(toByteArray())
                }
            }
        }

        context = mockk<Context>(relaxed = true)
        every { context.contentResolver } returns resolver
        every { context.filesDir } returns File(root, "files").apply { mkdirs() }
        engine = SafSyncEngine(context)
        engine.onWriteBackFailed = { failed += it }
        runCatching { engine.javaClass.getDeclaredField("onDeviceCopiesPreserved") }.getOrNull()?.let { listener ->
            listener.isAccessible = true
            listener.set(engine, { files: List<File> -> preservedNotices += files })
        }
        runCatching { engine.javaClass.getDeclaredField("onLocalCopiesPreserved") }.getOrNull()?.let { listener ->
            listener.isAccessible = true
            listener.set(engine, { files: List<File> -> localPreservedNotices += files })
        }
        engine.onKeptOnDevice = { file, _, changed ->
            kept += file
            keptAsChanged += changed
        }
        engine.onDeleteBusy = { deleteNotices += "busy: ${it.name}" }
        engine.onDeleteRefused = { deleteNotices += "refused: ${it.name}" }
        treeUri = mockk(relaxed = true)
        mirror = File(root, "mirror-a").apply { mkdirs() }
    }

    @AfterEach
    fun tearDown() {
        try {
            providerReleases.forEach { it.countDown() }
            workers.finish()
        } finally {
            unmockkAll()
        }
    }

    private fun providerRelease() = CountDownLatch(1).also { providerReleases.add(it) }

    /**
     * One row for `notes.txt`, answering both the enumeration and a single-document query,
     * and in a [listing] a second for [otherText] where it is set. With no clock the time
     * column is missing, as some providers leave it.
     */
    private fun deviceCursor(listing: Boolean): Cursor {
        val cursor = mockk<Cursor>(relaxed = true)
        var row = -1
        val other = listing && otherText != null
        val rows = (if (deviceHasDocument) 1 else 0) + (if (other) 1 else 0)
        val onOther = { other && row == rows - 1 }
        every { cursor.moveToNext() } answers { ++row < rows }
        every { cursor.moveToFirst() } answers { deviceHasDocument }
        every { cursor.getColumnIndexOrThrow(any()) } answers {
            when (firstArg<String>()) {
                DocumentsContract.Document.COLUMN_DOCUMENT_ID -> 0
                DocumentsContract.Document.COLUMN_DISPLAY_NAME -> 1
                DocumentsContract.Document.COLUMN_MIME_TYPE -> 2
                else -> 3
            }
        }
        every { cursor.getColumnIndex(any()) } answers {
            when (firstArg<String>()) {
                DocumentsContract.Document.COLUMN_SIZE -> 3
                DocumentsContract.Document.COLUMN_LAST_MODIFIED -> if (deviceHasClock) 4 else -1
                else -> -1
            }
        }
        every { cursor.isNull(any()) } returns false
        every { cursor.getString(0) } answers { if (onOther()) OTHER_ID else docId }
        every { cursor.getString(1) } answers { if (onOther()) "other.txt" else "notes.txt" }
        every { cursor.getString(2) } returns "text/plain"
        every { cursor.getLong(3) } answers {
            when {
                onOther() -> otherText!!.length.toLong()
                deviceHasSize -> deviceSize
                else -> unknownSize
            }
        }
        every { cursor.getLong(4) } answers { if (onOther()) otherModified else deviceModified }
        return cursor
    }

    /** A write reaching the device, reported the way [lateStamp] says. */
    private fun land(bytes: ByteArray) {
        deviceText = String(bytes)
        writes++
        val size = bytes.size.toLong()
        when (lateStamp) {
            null -> {
                deviceSize = size
                deviceModified += 1_000
            }
            LateStamp.ROW -> settled = deviceModified + 1_000 to size
            LateStamp.WHOLE_SECONDS -> {
                deviceSize = size
                deviceModified += 1_234
                settled = deviceModified / 1_000 * 1_000 to size
            }
            LateStamp.SIZE -> settled = deviceModified to size
            LateStamp.TIME_BEFORE_SIZE -> settled = deviceModified + 1_000 to deviceSize
        }
        if (failStampAfterNextWrite) {
            failStampAfterNextWrite = false
            failNextQuery = true
        }
    }

    /** The provider finishes the last write; nothing else touches the document. */
    private fun settle() {
        settled?.let { (time, size) ->
            deviceModified = time
            deviceSize = size
        }
        settled = null
    }

    private fun open(
        mirrorDir: File = mirror,
        tree: Uri = treeUri,
        onProgress: (Int, Int) -> Unit = { _, _ -> },
    ) = runBlocking { engine.initialSync(tree, mirrorDir, onProgress) }

    /** An editor save: the mirror file is written in place, and the watcher's job runs. */
    private fun save(text: String, mirrorDir: File = mirror, tree: Uri = treeUri) {
        val file = File(mirrorDir, "notes.txt").apply { writeText(text) }
        engine.handleMirrorEvent(FileObserver.MODIFY, file, mirrorDir, tree)
        engine.runWriteBackLoop { false }
    }

    /**
     * The person deletes `notes.txt` in the editor, heard as the watcher hears it: written to the journal of pending
     * deletes at [at] on the wall clock, after the device's last change by default, then queued.
     */
    private fun deleteInEditor(at: Long = deviceModified + 60_000): File {
        engine.wallClock = { at }
        val file = File(mirror, "notes.txt").apply { delete() }
        engine.noteIfRemoval(FileObserver.DELETE, file, mirror) { null }
        engine.handleMirrorEvent(FileObserver.DELETE, file, mirror, treeUri)
        return file
    }

    /** An open as the editor opens a folder, recording what changes in the mirror meanwhile. */
    private fun openRecording(): SafSyncEngine.ChangesDuringOpen {
        engine.directoryWatchFactory = { _, _ ->
            object : OpenWatch {
                override fun start() = Unit
                override fun stop() = Unit
            }
        }
        runBlocking { engine.initialSync(treeUri, mirror, recordChanges = true) { _, _ -> } }
        return checkNotNull(engine.takeChangesDuringOpen(mirror)) { "the open kept no record of its changes" }
    }

    /** What the watcher sends first after [openRecording]: what the open recorded, the removals it offered again included. */
    private fun replay(changes: SafSyncEngine.ChangesDuringOpen) {
        engine.replayChangesDuringOpen(changes, mirror, treeUri)
        engine.runWriteBackLoop { false }
    }

    private fun deletePending(file: File) =
        synchronized(SafSyncEngine.deleteJournalLock) { engine.readDeleteJournal().any { it.path == file.absolutePath } }

    /** One turn of the write-back loop of a watcher on [mirrorDir], then its drain. */
    private fun retryWhileWatching(mirrorDir: File = mirror) {
        var turns = 0
        engine.runWriteBackLoop(WatchSession(mirrorDir)) { turns++ == 0 }
    }

    private fun editOnDevice(text: String, size: Long = text.length.toLong()) {
        deviceText = text
        deviceSize = size
        deviceModified += 60_000
    }

    /** The `.device-` copies in [mirrorDir], by name, with what each holds. */
    private fun deviceCopies(mirrorDir: File = mirror): Map<String, String> =
        mirrorDir.listFiles()!!
            .filter { it.name.startsWith("notes.txt" + SafSyncEngine.DEVICE_COPY_SUFFIX) }
            .associate { it.name to it.readText() }

    /** A device document of [length] zero bytes, streamed without holding them. */
    private fun zeros(length: Long) = object : InputStream() {
        private var left = length

        override fun read() = if (left > 0) 0.also { left-- } else -1

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (left <= 0) return -1
            val n = minOf(len.toLong(), left).toInt()
            b.fill(0, off, off + n)
            left -= n
            return n
        }
    }

    private val record: File get() = File(mirror.path + SafSyncEngine.SYNCED_RECORD_SUFFIX)

    /**
     * The record as a build before the digests wrote it, the one an update finds: the same
     * lines without the digest after each, so the next open has a kept copy to read.
     */
    private fun recordWithoutDigests() {
        record.writeText(record.readLines().joinToString("\n") { SafSyncEngine.splitRecordLine(it).first })
    }

    /** The digest the record's line for `notes.txt` carries, or null where it carries none. */
    private fun recordedDigest(): ByteArray? =
        SafSyncEngine.splitRecordLine(record.readLines().single { it.startsWith("notes.txt\t") }).second

    /**
     * Runs [onUpdate] with the length of every chunk the engine's SHA-256s are handed from
     * now on, and [onDigest] as each of them finishes, inside the engine's own call: the one
     * step a test can stand in, between the reads that feed a digest and what is done with it.
     */
    private fun duringDigests(onUpdate: (Int) -> Unit = {}, onDigest: () -> Unit = {}) {
        mockkStatic(MessageDigest::class)
        every { MessageDigest.getInstance("SHA-256") } answers {
            val real = callOriginal()
            object : MessageDigest("SHA-256") {
                override fun engineUpdate(input: Byte) {
                    onUpdate(1)
                    real.update(input)
                }

                override fun engineUpdate(input: ByteArray, offset: Int, len: Int) {
                    onUpdate(len)
                    real.update(input, offset, len)
                }

                override fun engineReset() = real.reset()
                override fun engineDigest(): ByteArray {
                    onDigest()
                    return real.digest()
                }
            }
        }
    }

    @ParameterizedTest(name = "queued event: {0}")
    @ValueSource(ints = [FileObserver.MODIFY, FileObserver.DELETE])
    fun `a queued change stays protected while a reopen is still listing`(event: Int) {
        open()
        val file = File(mirror, "notes.txt")
        if (event == FileObserver.DELETE) file.delete() else file.writeText("QUEUED LOCAL EDIT")
        engine.handleMirrorEvent(event, file, mirror, treeUri)
        editOnDevice("UNREAD DEVICE EDIT")
        val entered = CountDownLatch(1)
        val release = providerRelease()
        val firstListing = AtomicBoolean(true)
        every { resolver.query(any(), any(), any(), any(), any()) } answers {
            if (firstArg<Uri>() !in uris.values && firstListing.compareAndSet(true, false)) {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                throw IllegalStateException("the folder listing failed")
            }
            deviceCursor(listing = firstArg<Uri>() !in uris.values)
        }
        val opening = workers.prepare { open() }
        opening.start()
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            engine.runWriteBackLoop { false }
            assertTrue(deviceHasDocument, "a queued delete removed an unread device document")
            assertEquals("UNREAD DEVICE EDIT", deviceText, "a queued save replaced an unread device edit")
        } finally {
            release.countDown()
            opening.join(5_000)
        }
        assertEquals(false, opening.isAlive)
    }

    @Test
    fun `a completed stable save records the mirror identity delivered to the device`() {
        open()
        save("delivered edit")
        assertEquals("delivered edit", deviceText)
        assertTrue(engine.holdsOnlyVouchedCopies(mirror), "the delivered edit still looks undelivered")
    }

    @Test
    fun `an edit made while an upload closes is never recorded as delivered`() {
        open()
        val before = record.readText()
        every { resolver.openOutputStream(any(), "wt") } answers {
            object : ByteArrayOutputStream() {
                override fun close() {
                    land(toByteArray())
                    File(mirror, "notes.txt").writeText("a later undelivered edit")
                }
            }
        }
        save("delivered edit")
        assertEquals("delivered edit", deviceText)
        assertEquals("a later undelivered edit", File(mirror, "notes.txt").readText())
        assertEquals(before, record.readText())
    }

    @Test
    fun `a pending interrupt does not stop preserving a foreign edit before a save`() {
        open()
        editOnDevice("foreign device edit")
        val file = File(mirror, "notes.txt").apply { writeText("local edit") }
        engine.handleMirrorEvent(FileObserver.MODIFY, file, mirror, treeUri)
        var turns = 0
        try {
            engine.runWriteBackLoop {
                if (turns++ == 0) {
                    Thread.currentThread().interrupt()
                    true
                } else false
            }
            assertTrue(Thread.currentThread().isInterrupted, "the drain lost the pending interrupt")
        } finally {
            Thread.interrupted()
        }
        assertEquals("local edit", deviceText)
        assertEquals(listOf("foreign device edit"), deviceCopies().values.toList())
        assertTrue(failed.isEmpty())
    }

    @Test
    fun `a save after a failed root listing cannot overwrite an unread device edit`() {
        open()
        editOnDevice("UNREAD DEVICE EDIT")
        failNextQuery = true
        open()

        save("NEW LOCAL EDIT")

        assertEquals("UNREAD DEVICE EDIT", deviceText)
        assertEquals(0, writes)
        assertEquals(listOf("notes.txt"), failed.map { it.name })
    }

    @Test
    fun `a queued save remains blocked after a failed root listing`() {
        open()
        val file = File(mirror, "notes.txt").apply { writeText("QUEUED LOCAL EDIT") }
        engine.handleMirrorEvent(FileObserver.MODIFY, file, mirror, treeUri)
        editOnDevice("UNREAD DEVICE EDIT")
        failNextQuery = true
        open()

        engine.runWriteBackLoop { false }

        assertEquals("UNREAD DEVICE EDIT", deviceText)
        assertEquals(0, writes)
    }

    /**
     * Another app changed `notes.txt` while the folder was open, the person then deleted it in the editor, and the
     * folder was opened again before the delete was sent, by an open whose listing of the device failed. The drain the
     * reopen overtook lets the delete go and says nothing: the removal waits in the journal of pending deletes for an
     * open that reads the device, and that open's replay compares the device's bytes and keeps the edit.
     */
    @Test
    fun `a queued delete remains blocked after a failed root listing`() {
        open()
        editOnDevice("UNREAD DEVICE EDIT")
        val file = deleteInEditor()
        failNextQuery = true
        val failedReopen = openRecording()

        engine.runWriteBackLoop { false }
        replay(failedReopen)

        assertTrue(deviceHasDocument)
        assertEquals("UNREAD DEVICE EDIT", deviceText)
        assertEquals(emptyList<File>(), kept, "the drain the reopen overtook told of a delete a later open sends")
        assertEquals(emptyList<String>(), deleteNotices, "the drain the reopen overtook told of a delete a later open sends")
        assertTrue(deletePending(file), "the removal the failed listing could not check was not kept for the next open")

        replay(openRecording())

        assertTrue(deviceHasDocument)
        assertEquals("UNREAD DEVICE EDIT", deviceText)
        assertEquals(listOf("notes.txt"), kept.map { it.name })
        assertEquals(listOf(true), keptAsChanged)
        assertFalse(deletePending(file), "a delete the device declined was kept for the next open")
    }

    @Test
    fun `a successful reopen releases protection from a failed root listing`() {
        open()
        editOnDevice("DEVICE EDIT")
        failNextQuery = true
        open()
        open()

        save("SAVE AFTER READING")

        assertEquals("SAVE AFTER READING", deviceText)
        assertEquals(1, writes)
        assertTrue(failed.isEmpty())
    }

    @Test
    fun `a device edit made while the folder is open is set aside before a save replaces it`() {
        open()
        editOnDevice("changed by another app")
        val editedAt = deviceModified

        save("typed in the editor")

        assertEquals(
            mapOf("notes.txt" + SafSyncEngine.DEVICE_COPY_SUFFIX + editedAt to "changed by another app"),
            deviceCopies(),
            "the save replaced another app's edit with no copy of it anywhere",
        )
        assertEquals("typed in the editor", deviceText, "the save did not reach the device")
        assertEquals(listOf(listOf("notes.txt.device-$editedAt")), preservedNotices.map { batch -> batch.map { it.name } })
    }

    /**
     * A save the watcher delivered is recorded with the mirror copy's time, and the provider
     * stamps the write with a time of its own, so after a delivered save the two never agree. The
     * next open read that disagreement as another app's edit: an edit made since and not yet sent
     * had the device copy, which is this app's own earlier save, kept beside the file as a
     * `.device-` copy and announced as a device edit. The record carries the delivered bytes'
     * digest, and those are what decide.
     */
    @Test
    fun `a reopen after a delivered save keeps no copy of that save when the mirror was edited since`() {
        open()
        save("delivered save")
        File(mirror, "notes.txt").writeText("edited since, never sent")

        open()

        assertEquals(emptyMap<String, String>(), deviceCopies(), "this app's own delivered save was kept as a device edit")
        assertTrue(preservedNotices.isEmpty(), "a device edit was announced that nobody made")
        assertEquals("edited since, never sent", deviceText)
    }

    /** The same reopen after another app rewrote the delivered save at the same length: its bytes are kept. */
    @Test
    fun `a reopen still keeps another app's edit of a delivered save that has the same length`() {
        open()
        save("delivered save")
        editOnDevice("DELIVERED SAVE")
        File(mirror, "notes.txt").writeText("edited since, never sent")

        open()

        assertEquals(listOf("DELIVERED SAVE"), deviceCopies().values.toList(), "another app's edit was taken for this app's save")
    }

    @Test
    fun `a sync that preserves two device edits reports one batch with both names`() {
        otherText = "original other"
        open()
        editOnDevice("changed notes")
        otherText = "changed other"
        otherModified += 60_000
        val notesStamp = deviceModified
        val otherStamp = otherModified
        File(mirror, "notes.txt").apply { writeText("local notes"); setLastModified(deviceModified + 60_000) }
        File(mirror, "other.txt").apply { writeText("local other"); setLastModified(otherModified + 60_000) }

        open()

        assertEquals(1, preservedNotices.size)
        assertEquals(
            setOf("notes.txt.device-$notesStamp", "other.txt.device-$otherStamp"),
            preservedNotices.single().map { it.name }.toSet(),
        )
    }

    @Test
    fun `saves with no device edit in between leave no device copy`() {
        open()

        save("first save")
        save("second save")

        assertEquals(
            emptyMap<String, String>(), deviceCopies(),
            "this app's own earlier save was kept as if another app had written it",
        )
        assertEquals("second save", deviceText)
        assertTrue(preservedNotices.isEmpty(), "identical device bytes were announced as a preserved edit")
    }

    /**
     * The same saves on a provider that finishes a write after its stream has closed, so
     * the time and size read right after this app's write are not the ones the next save
     * sees. The movement is this app's own write settling, and a copy of it is a duplicate
     * of the previous save, put into the user's folder on every save.
     */
    @ParameterizedTest(name = "own saves leave no copy: {0}")
    @EnumSource(LateStamp::class)
    fun `saves to a provider that settles its stamp late leave no device copy`(shape: LateStamp) {
        lateStamp = shape
        open()

        save("first save")
        settle()
        save("second save, longer")
        settle()
        save("third")
        settle()

        assertEquals(
            emptyMap<String, String>(), deviceCopies(),
            "this app's own earlier saves were kept as if another app had written them",
        )
        assertEquals("third", deviceText)
        assertEquals(3, writes)
    }

    /**
     * The first save after an open that fetched a write the provider had not finished: this
     * app's save from an earlier session, or a file another app has just put there. The
     * stamp then settles over the very copy the editor shows, and nothing but the open
     * read it, so the bytes the open fetched have to vouch for it as a write's do.
     */
    @ParameterizedTest(name = "first save after an open leaves no copy: {0}")
    @EnumSource(LateStamp::class)
    fun `the first save after an open that fetched a settling write leaves no device copy`(shape: LateStamp) {
        lateStamp = shape
        land("written just before the folder was opened".toByteArray())
        open()
        settle()

        save("first save after the open")

        assertEquals(
            emptyMap<String, String>(), deviceCopies(),
            "the copy the open fetched was kept as if another app had written it",
        )
        assertEquals("first save after the open", deviceText)
    }

    /**
     * The same saves with free space below the floor, where no device copy can be fetched
     * into the app's storage. Telling this app's own write apart must not need one, or on
     * such a provider every save after the first stays inside the app for the session.
     */
    @Test
    fun `saves to a provider that settles its stamp late still land below the space floor`() {
        lateStamp = LateStamp.ROW
        open()
        engine.usableSpaceOf = { SafSyncEngine.OPEN_SPACE_FLOOR_BYTES - 1 }

        save("first save")
        settle()
        save("second save, longer")
        settle()
        save("third")

        assertEquals(3, writes, "a save of this app's own settling write was held back")
        assertEquals("third", deviceText)
        assertEquals(emptyList<File>(), failed)
    }

    /**
     * A provider whose size column is null reports every length as 0, which is never the
     * length this app digested, so a stamp it settles late has to be read at that length
     * too, or each save after the first keeps a copy of the one before.
     */
    @Test
    fun `saves to a provider with no size column that settles late leave no device copy`() {
        deviceHasSize = false
        lateStamp = LateStamp.WHOLE_SECONDS
        open()

        save("first save")
        settle()
        save("second save, longer")
        settle()
        save("third")

        assertEquals(
            emptyMap<String, String>(), deviceCopies(),
            "this app's own earlier saves were kept as if another app had written them",
        )
        assertEquals(3, writes)
    }

    /**
     * The stamp a moved document was matched to this app's bytes at is what the next save
     * compares, whether or not a write followed the match. None follows where the mirror
     * file is a link, which is never written out, and without the match being kept each
     * later save read the document again to match the same bytes.
     */
    @Test
    fun `unchanged device bytes are compared again without preserving another copy`() {
        lateStamp = LateStamp.WHOLE_SECONDS
        open()
        save("first save")
        settle()
        val file = File(mirror, "notes.txt").apply { delete() }
        Files.createSymbolicLink(
            file.toPath(),
            File(root, "elsewhere.txt").apply { writeText("outside the folder") }.toPath(),
        )
        engine.handleMirrorEvent(FileObserver.MODIFY, file, mirror, treeUri)
        engine.runWriteBackLoop { false }
        val readsAfterMatch = reads
        file.delete()

        save("second save")

        assertEquals(readsAfterMatch + 1, reads, "equal metadata must still be checked against the delivered bytes")
        assertEquals("second save", deviceText)
        assertEquals(emptyMap<String, String>(), deviceCopies())
    }

    /**
     * What the open records for a fetched copy is the copy as it landed. Read off the mirror
     * file a moment later, it was whatever an editor saved into the file in that instant:
     * the record then vouched for an edit the device never received, as if the mirror could
     * be reclaimed, and the read at the next save stopped at the edit's shorter length, so
     * it missed the copy the open had fetched and kept a duplicate of it. The editor's save
     * is simulated right behind the move that puts the fetched copy at its name.
     */
    @Test
    fun `a fetched copy is recorded as it landed when an editor saves at once`() {
        val file = File(mirror, "notes.txt")
        var editorSaved = false
        engine.exclusiveMove = { from, to ->
            if (!editorSaved && to.name == file.name) {
                editorSaved = true
                Files.move(File(from.directory, from.name).toPath(), File(to.directory, to.name).toPath())
                file.writeText("x")
                ExclusiveMove.Outcome.MOVED
            } else {
                ExclusiveMove.Outcome.UNAVAILABLE
            }
        }
        open()
        assertEquals(true, editorSaved, "the simulated save never ran")
        assertEquals(
            false, engine.holdsOnlyVouchedCopies(mirror),
            "the record vouched for an edit the device never received",
        )
        // The same bytes at another time, as a FAT card reports once its cached inode goes.
        deviceModified -= 337

        save("typed in the editor")

        assertEquals(
            emptyMap<String, String>(), deviceCopies(),
            "the copy the open fetched was kept as if another app had written it",
        )
        assertEquals("typed in the editor", deviceText)
    }

    /**
     * A copy a reopen kept rather than fetched, under a stamp the provider moves afterwards
     * with the bytes unchanged, as a FAT card behind the FUSE cache does once its cached
     * inode is evicted. The document is the one the editor shows, so the first save must not
     * keep a copy of it, and nothing but that reopen read it.
     */
    @Test
    fun `a stamp moved after a reopen over a kept copy leaves no device copy`() {
        open()
        val readsBeforeReopen = reads
        open()
        assertEquals(readsBeforeReopen, reads, "the reopen fetched the document instead of keeping it")
        deviceModified -= 337

        save("typed in the editor")

        assertEquals(
            emptyMap<String, String>(), deviceCopies(),
            "the copy the reopen kept was taken for another app's edit",
        )
        assertEquals("typed in the editor", deviceText)
    }

    /**
     * What bounds the reads an open spends on the kept copies the record holds no digest for,
     * as after an update from a build that recorded none: one larger than the budget is not
     * read, so a stamp moved over it still keeps one spare copy of the unchanged document.
     */
    @Test
    fun `a kept copy the record holds no digest for is not read past the open's budget`() {
        open()
        recordWithoutDigests()
        engine.keptCopyDigestBytes = 1
        open()
        deviceModified -= 337

        save("typed in the editor")

        assertEquals(listOf("v1"), deviceCopies().values.toList(), "a kept copy past the budget was read")
    }

    /**
     * The budget is the whole open's: a kept copy that would fit in it alone is not read once
     * the copies read before it have spent it, or such an open read the whole folder. The
     * newer copy goes first, because a provider moves a stamp after a write and the recent
     * copies are the ones it moves.
     */
    @Test
    fun `kept copies the record holds no digest for share one budget, newest first`() {
        deviceText = "x".repeat(1_000)
        deviceSize = 1_000
        otherText = "y".repeat(1_200)
        otherModified = OPENED_AT + 60_000
        open()
        recordWithoutDigests()
        engine.keptCopyDigestBytes = 1_500
        var hashed = 0L
        duringDigests(onUpdate = { hashed += it })

        open()

        assertEquals(
            2_400L, hashed,
            "only the newer local copy and its matching provider bytes should be hashed",
        )
    }

    /**
     * The budget is the figure the user guide and the changelog give for it, in the decimal
     * megabytes every size a user reads is written in (`StorageManager.formatSize`). It was
     * 64 MiB under a "64 MB", which no reader of either could tell.
     */
    @Test
    fun `the kept-copy budget is the figure the guide and the changelog give`() {
        for (path in listOf("../../docs/USER_GUIDE.md", "../../CHANGELOG.md")) {
            val text = SourceScan.read(path).replace(Regex("""\s+"""), " ")
            val megabytes = Regex("""(\d+) MB per opening""").find(text)?.groupValues?.get(1)?.toLong()
            assertEquals(
                SafSyncEngine.KEPT_COPY_DIGEST_BYTES, megabytes?.times(1_000_000),
                "$path gives another figure, or none, for what an open reads of the kept copies",
            )
        }
    }

    /**
     * The digest a fetch takes goes onto the copy's line in the record, and stays there
     * while later opens keep the copy, so they take it rather than read the copy again. With
     * no budget left to read anything, a stamp moved two opens later still leaves no spare
     * copy. Every open used to read every kept copy again, which for a source tree is the
     * whole folder.
     */
    @Test
    fun `a digest the record holds serves every open that keeps its copy`() {
        open()
        engine.keptCopyDigestBytes = 0
        open()
        open()
        deviceModified -= 337

        save("typed in the editor")

        assertEquals(
            emptyMap<String, String>(), deviceCopies(),
            "the reopen had no digest for the copy an earlier open fetched",
        )
        assertEquals("typed in the editor", deviceText)
    }

    /**
     * After an update from a build that recorded no digests, the first open reads a kept copy
     * within its budget and records what it read, so the next open does not read it again.
     */
    @Test
    fun `a kept copy read by one open is not read by the next`() {
        open()
        recordWithoutDigests()
        open()
        engine.keptCopyDigestBytes = 0
        open()
        deviceModified -= 337

        save("typed in the editor")

        assertEquals(
            emptyMap<String, String>(), deviceCopies(),
            "the digest an open read was not there for the open after it",
        )
    }

    /**
     * A kept copy an editor shortens while the open reads it: what the read hashed is part of
     * the copy the record line names, and as that copy's digest it would be wrong for as long
     * as the line stands.
     */
    @Test
    fun `a kept copy that shrinks while the open reads it leaves no digest on its line`() {
        deviceText = "x".repeat(20_000)
        deviceSize = 20_000
        open()
        recordWithoutDigests()
        val file = File(mirror, "notes.txt")
        var shortened = false
        duringDigests(onUpdate = {
            if (!shortened) {
                shortened = true
                RandomAccessFile(file, "rw").use { it.setLength(100) }
            }
        })

        open()

        assertTrue(shortened, "the open did not read the kept copy")
        assertNull(recordedDigest(), "a digest of part of the copy was recorded as the copy's")
    }

    /**
     * The same copy lengthened while the open reads it, as a log being written is. The read
     * stops a buffer past the length the line names, which is what the open's budget was
     * charged for it, rather than following the file for as long as it grows.
     */
    @Test
    fun `a kept copy that grows while the open reads it is hashed no further than its length`() {
        deviceText = "x".repeat(20_000)
        deviceSize = 20_000
        open()
        recordWithoutDigests()
        val file = File(mirror, "notes.txt")
        var hashed = 0L
        duringDigests(onUpdate = { length ->
            if (hashed == 0L) file.appendText("y".repeat(100_000))
            hashed += length
        })

        open()

        assertTrue(hashed > 0, "the open did not read the kept copy")
        assertTrue(hashed <= 20_000, "the open hashed $hashed bytes of a copy recorded at 20000")
        assertNull(recordedDigest(), "a digest of more than the copy was recorded as the copy's")
    }

    /** A completed internal write retains its baseline if a kept-copy digest finishes later. */
    @Test
    fun `a write landing while the open digests a kept copy keeps the entry it left`() {
        open()
        recordWithoutDigests()
        var landed = false
        duringDigests(onDigest = {
            if (!landed) {
                landed = true
                val local = File(mirror, "notes.txt").apply { writeText("saved as the folder opened") }
                writeSafFile(engine, local, uris.getValue(docId), mirror)
            }
        })
        open()
        assertTrue(landed, "the open did not read the kept copy")
        assertEquals(1, writes, "the internal write must deliver the new baseline")
        assertEquals("saved as the folder opened", deviceText)

        save("typed in the editor")

        assertEquals(
            emptyMap<String, String>(), deviceCopies(),
            "the open's digest of the kept copy replaced what the write left",
        )
        assertEquals("typed in the editor", deviceText)
    }

    /**
     * A copy the reopen vouched for that another sync over the same mirror replaces before
     * it is digested, the two syncs an activity recreated mid-open leaves. The newer device
     * copy that sync fetched is not the kept one, and its digest taken for the kept copy's
     * let the next save replace another app's edit without keeping it.
     */
    @Test
    fun `a newer copy another sync renames in during a reopen is not taken for the kept one`() {
        open()
        var replaced = false
        open { _, _ ->
            if (replaced) return@open
            replaced = true
            editOnDevice("changed by another app")
            File(mirror, "notes.txt").apply {
                writeText(deviceText)
                setLastModified(deviceModified)
            }
        }

        save("typed in the editor")

        assertEquals(
            listOf("changed by another app"), deviceCopies().values.toList(),
            "another app's edit was taken for the copy the reopen kept and replaced",
        )
        assertEquals("typed in the editor", deviceText)
    }

    /** What the guard is for still holds on such a provider: another app's edit is kept. */
    @ParameterizedTest(name = "a device edit is kept: {0}")
    @EnumSource(LateStamp::class)
    fun `a device edit is still set aside on a provider that settles its stamp late`(shape: LateStamp) {
        lateStamp = shape
        open()
        save("first save")
        settle()
        editOnDevice("changed by another app")

        save("typed in the editor")

        assertEquals(
            listOf("changed by another app"), deviceCopies().values.toList(),
            "another app's edit was taken for this app's own write and replaced",
        )
        assertEquals("typed in the editor", deviceText)
    }

    /**
     * Without the device copy in hand a moved stamp cannot be told from another app's edit,
     * so the save is held back even where the movement may be this app's own write still
     * settling. Nextcloud offline is the case: a read asks its server first.
     */
    @Test
    fun `a moved stamp whose device copy cannot be read holds the save back`() {
        lateStamp = LateStamp.WHOLE_SECONDS
        open()
        save("first save")
        settle()
        every { resolver.openInputStream(any()) } throws IOException("offline")

        save("second save")

        assertEquals(1, writes, "a save went over a device copy nothing could read")
        assertEquals("first save", deviceText)
        assertEquals(listOf(File(mirror, "notes.txt").absolutePath), failed.map { it.absolutePath })
        assertTrue(preservedNotices.isEmpty(), "a failed preservation was announced as kept")
    }

    /**
     * A save held back because its device copy could not be read is tried again by itself,
     * and lands once the copy can be read. It waited for the next save of that file or the
     * next open of the folder, so on Nextcloud the save stayed in the app after the network
     * came back for as long as the user did neither.
     */
    @Test
    fun `a held-back save lands once its device copy can be read again`() {
        lateStamp = LateStamp.WHOLE_SECONDS
        open()
        save("first save")
        settle()
        deviceReadable = false
        save("second save")
        assertEquals(1, writes, "a save went over a device copy nothing could read")
        deviceReadable = true
        clock += SafSyncEngine.HELD_BACK_RETRY_FIRST_MS

        retryWhileWatching()

        assertEquals(2, writes, "the held-back save did not land once its device copy could be read")
        assertEquals("second save", deviceText)
        assertEquals(emptyMap<String, String>(), deviceCopies())
    }

    /** The try is the guard's own question, so another app's edit made meanwhile is kept. */
    @Test
    fun `a held-back save that lands over another app's edit keeps that edit`() {
        lateStamp = LateStamp.WHOLE_SECONDS
        open()
        save("first save")
        settle()
        deviceReadable = false
        save("second save")
        editOnDevice("changed by another app")
        deviceReadable = true
        clock += SafSyncEngine.HELD_BACK_RETRY_FIRST_MS

        retryWhileWatching()

        assertEquals(listOf("changed by another app"), deviceCopies().values.toList())
        assertEquals("second save", deviceText)
    }

    /**
     * A held-back save meeting a stamp query the provider does not answer, at a try or at the
     * next save of the file. The guard had seen the device move past what it read, and the
     * unanswered query let the save go over that version unread, another app's edit with no
     * copy of it anywhere, for a try with nobody saving too. The bytes decide it as they
     * decide any held-back save, so it waits on and lands once they can be read.
     */
    @ParameterizedTest(name = "clock: {0}, the next save rather than a try: {1}")
    @CsvSource("true, false", "true, true", "false, false", "false, true")
    fun `a held-back save goes over no unread device copy when its stamp goes unanswered`(
        hasClock: Boolean,
        bySave: Boolean,
    ) {
        deviceHasClock = hasClock
        open()
        save("first save")
        editOnDevice("changed by another app")
        deviceReadable = false
        save("second save")
        assertEquals(1, writes, "precondition: the second save was held back")
        failStampQuery = true

        if (bySave) {
            save("third save")
        } else {
            clock += SafSyncEngine.HELD_BACK_RETRY_FIRST_MS
            retryWhileWatching()
        }

        assertEquals(false, failStampQuery, "precondition: the provider was asked for the stamp")
        assertEquals(
            "changed by another app", deviceText,
            "a held-back save went over a device copy nothing had read",
        )
        assertEquals(1, writes)
        deviceReadable = true
        clock += SafSyncEngine.HELD_BACK_RETRY_MAX_MS
        retryWhileWatching()
        assertEquals(if (bySave) "third save" else "second save", deviceText)
        assertEquals(listOf("changed by another app"), deviceCopies().values.toList())
    }

    /**
     * The same hold, and the device reporting again the stamp this engine last read, over
     * other bytes of the same length: a provider that keeps a document's old time, as MTP to
     * an Android phone does. The guard had seen the stamp move, and its coming back let the
     * try replace that edit unread.
     */
    @Test
    fun `a held-back save is not sent over another app's edit when the old stamp comes back`() {
        open()
        save("first save")
        val written = deviceModified to deviceSize
        editOnDevice("changed by another app")
        deviceReadable = false
        save("second save")
        deviceText = "first EDIT"
        deviceModified = written.first
        deviceSize = written.second
        deviceReadable = true
        clock += SafSyncEngine.HELD_BACK_RETRY_FIRST_MS

        retryWhileWatching()

        assertEquals(
            listOf("first EDIT"), deviceCopies().values.toList(),
            "another app's edit was replaced with no copy of it anywhere",
        )
        assertEquals("second save", deviceText)
    }

    /**
     * What a provider that stays unreadable costs: one try per held-back save per wait, the
     * wait doubling from the first to the longest and staying there.
     */
    @Test
    fun `a held-back save is tried only once its wait is over, and waits longer each time`() {
        lateStamp = LateStamp.WHOLE_SECONDS
        open()
        save("first save")
        settle()
        deviceReadable = false
        save("second save")

        var wait = SafSyncEngine.HELD_BACK_RETRY_FIRST_MS
        repeat(6) {
            clock += wait - 1
            val before = reads
            retryWhileWatching()
            assertEquals(before, reads, "tried before its wait of $wait ms was over")
            clock += 1
            retryWhileWatching()
            assertEquals(before + 2, reads, "not hashed and fetched once its wait of $wait ms was over")
            wait = minOf(wait * 2, SafSyncEngine.HELD_BACK_RETRY_MAX_MS)
        }
        assertEquals(1, writes)
    }

    /**
     * Held-back saves that are due are tried one per idle turn of the loop, which polls its
     * queue before it asks again. Tried all at once, a save made meanwhile waited behind
     * every try that was due, each a stamp query and the reads that fail. Here a second
     * file, made in the editor, goes to the same device document.
     */
    @Test
    fun `held-back saves that are due are tried one per idle turn`() {
        open()
        val other = File(mirror, "other.txt").apply { writeText("other") }
        engine.handleMirrorEvent(FileObserver.CREATE, other, mirror, treeUri)
        engine.runWriteBackLoop { false }
        deviceReadable = false
        editOnDevice("changed by another app")
        save("typed in the editor")
        other.writeText("other, typed in the editor")
        engine.handleMirrorEvent(FileObserver.MODIFY, other, mirror, treeUri)
        engine.runWriteBackLoop { false }
        assertEquals(1, writes, "a save went over a device copy nothing could read")
        clock += SafSyncEngine.HELD_BACK_RETRY_FIRST_MS
        val before = reads

        retryWhileWatching()
        assertEquals(before + 2, reads, "more than one held-back save was tried in one turn")
        retryWhileWatching()
        assertEquals(before + 4, reads, "the other held-back save was not tried at the next turn")
    }

    /** Only the loop watching the save's own folder tries it, so a closed folder is not written. */
    @Test
    fun `a held-back save is not tried by a watcher on another folder`() {
        lateStamp = LateStamp.WHOLE_SECONDS
        open()
        save("first save")
        settle()
        deviceReadable = false
        save("second save")
        deviceReadable = true
        clock += SafSyncEngine.HELD_BACK_RETRY_FIRST_MS

        retryWhileWatching(File(root, "mirror-b").apply { mkdirs() })

        assertEquals(1, writes, "a save was written into a folder no watcher is on")
    }

    /**
     * A file deleted in the editor and made again is a new document, which its own create
     * writes. The save held back for the deleted one has nothing left to send, and a try of
     * it, which the watcher's loop makes whenever its queue is empty and so can make before
     * the create's event arrives, went to the deleted document: here that is the same one,
     * so it only writes again, while a provider whose ids are not paths fails the write and
     * reports a save as lost.
     */
    @Test
    fun `a held-back save of a file deleted and made again is not tried`() {
        lateStamp = LateStamp.WHOLE_SECONDS
        open()
        save("first save")
        settle()
        deviceReadable = false
        save("second save")
        // Readable again for the delete, which a moved stamp over bytes it cannot read holds
        // back, so the file made again is a new document.
        deviceReadable = true
        val file = File(mirror, "notes.txt").apply { delete() }
        engine.handleMirrorEvent(FileObserver.DELETE, file, mirror, treeUri)
        engine.runWriteBackLoop { false }
        file.writeText("brand new")
        val writesBefore = writes
        clock += SafSyncEngine.HELD_BACK_RETRY_FIRST_MS

        retryWhileWatching()

        assertEquals(writesBefore, writes, "the deleted file's held-back save was tried")
        engine.handleMirrorEvent(FileObserver.CREATE, file, mirror, treeUri)
        engine.runWriteBackLoop { false }
        assertEquals("brand new", deviceText)
    }

    /**
     * A reopen of the folder while its closing drain is inside a read the provider takes
     * longer than the stop waits to refuse, as a server slow to fail does offline: the fetch
     * that would set the device copy aside, the read of its bytes before it having failed at
     * once. The reopen can neither read nor keep the device copy either, so it refuses the
     * file's saves until an open can, and it places the copy at the device's listed stamp,
     * over the entry the drain had found moved. The drain went on from there: the hold it
     * recorded after the reopen had cleared the holds was tried, and a save queued behind the
     * read ran, each finding that stamp unchanged and writing over a device copy nothing had
     * read. The check before the write asked the provider for the document's stamp, and a
     * query it did not answer read as no document, so either one still went over that copy.
     * It walks the provider now, as a delete's check does, and a try, which carries no tree
     * to walk, is refused.
     */
    @ParameterizedTest(name = "another save queued behind the read: {0}, the check unanswered: {1}")
    @CsvSource("false, false", "true, false", "false, true", "true, true")
    fun `a reopen during a slow failing read leaves no save to go over what it could not read`(
        queuedBehind: Boolean,
        checkUnanswered: Boolean,
    ) {
        open()
        save("first save")
        editOnDevice("changed by another app")
        val file = File(mirror, "notes.txt").apply { writeText("second save") }
        engine.handleMirrorEvent(FileObserver.MODIFY, file, mirror, treeUri)
        val closing = engine.session
        val inFetch = CountDownLatch(1)
        val release = providerRelease()
        val drain = workers.prepare { engine.runWriteBackLoop(closing) { false } }
        var drainReads = 0
        every { resolver.openInputStream(any()) } answers {
            reads++
            // The drain's second read, the set-aside's fetch, is the one that outlasts the stop.
            if (Thread.currentThread() === drain && ++drainReads == 2 && inFetch.count > 0) {
                inFetch.countDown()
                check(release.await(5, TimeUnit.SECONDS)) { "the device read was not released" }
            }
            throw IOException("offline")
        }
        drain.start()
        assertTrue(inFetch.await(5, TimeUnit.SECONDS), "the drain never reached the set-aside's fetch")
        if (queuedBehind) {
            file.writeText("third save")
            engine.handleMirrorEvent(FileObserver.MODIFY, file, mirror, treeUri)
        }
        open { _, _ ->
            // The query the drain makes next, once its fetch fails: the check of the queued save.
            if (checkUnanswered && queuedBehind) failNextQuery = true
            release.countDown()
            drain.join(5_000)
        }
        clock += SafSyncEngine.HELD_BACK_RETRY_FIRST_MS
        if (checkUnanswered && !queuedBehind) failNextQuery = true

        retryWhileWatching()

        assertEquals(
            "changed by another app", deviceText,
            "a save went over a device copy the reopen could neither read nor keep",
        )
        assertEquals(1, writes)
        assertEquals(false, engine.retryHeldBack(WatchSession(mirror)), "a refused save was left to be tried again")
    }

    @Test
    fun `a successful old device fetch cannot publish a preserved copy after a reopen`() {
        open()
        save("first save")
        editOnDevice("older device edit")
        val file = File(mirror, "notes.txt").apply { writeText("second save") }
        engine.handleMirrorEvent(FileObserver.MODIFY, file, mirror, treeUri)
        val closing = engine.session
        val inFetch = CountDownLatch(1)
        val release = providerRelease()
        val oldFetchClosed = AtomicBoolean(false)
        var drainReads = 0
        val drain = workers.prepare { engine.runWriteBackLoop(closing) { false } }
        every { resolver.openInputStream(any()) } answers {
            reads++
            val snapshot = deviceText
            if (Thread.currentThread() === drain && ++drainReads == 2) {
                // Keep the old provider snapshot alive while the reopen protects a newer copy.
                inFetch.countDown()
                check(release.await(10, TimeUnit.SECONDS)) { "the old fetch was not released" }
                object : ByteArrayInputStream(snapshot.toByteArray()) {
                    override fun close() {
                        oldFetchClosed.set(true)
                        super.close()
                    }
                }
            } else {
                if (!deviceReadable) {
                    throw IOException("offline")
                }
                ByteArrayInputStream(snapshot.toByteArray())
            }
        }
        drain.start()
        try {
            assertTrue(inFetch.await(5, TimeUnit.SECONDS), "the drain never reached its preservation fetch")
            editOnDevice("newer device edit")
            deviceReadable = false

            open()

            assertTrue(failed.any { it == file }, "the reopen did not report its retained local save")
            assertEquals("newer device edit", deviceText)
            assertEquals(emptyMap<String, String>(), deviceCopies(), "the reopen unexpectedly installed a device copy")
        } finally {
            release.countDown()
            drain.join(5_000)
        }
        assertEquals(false, drain.isAlive, "the old fetch did not finish after being released")
        assertTrue(oldFetchClosed.get(), "the old preservation fetch did not finish successfully")
        clock += SafSyncEngine.HELD_BACK_RETRY_FIRST_MS
        retryWhileWatching()
        assertEquals("second save", file.readText(), "the reopen lost the pending local save")
        assertEquals("newer device edit", deviceText, "the old save replaced the protected device copy")
        assertEquals(1, writes, "the old save wrote after the reopen")
        assertEquals(emptyMap<String, String>(), deviceCopies(), "the old fetch installed a stale preserved copy")
    }

    /**
     * A reopen of a folder that keeps no times, finding the two copies of a file different,
     * leaves both as they are, so it settles nothing for a save held back before it. The
     * reopen dropped that hold with the others, and the save waited, with no notice after
     * the reopen, for the next save of the file. The hold now stands, and the open leaves
     * no stamp for what it could not place, so the try reads the device copy and keeps
     * another app's edit beside the save, where a try against the size the reopen listed
     * matched it and wrote over that edit.
     */
    @Test
    fun `a held-back save outlives a reopen that leaves both copies with no clock`() {
        deviceHasClock = false
        open()
        save("first save")
        editOnDevice("changed by another app")
        deviceReadable = false
        save("second save")
        assertEquals(1, writes, "precondition: the second save was held back")
        deviceReadable = true
        open()
        clock += SafSyncEngine.HELD_BACK_RETRY_FIRST_MS

        retryWhileWatching()

        assertEquals("second save", deviceText, "the save held back before the reopen was not sent")
        assertEquals(listOf("changed by another app"), deviceCopies().values.toList())
    }

    @Test
    fun `a new process over a clockless provider announces a save the device never got`() {
        deviceHasClock = false
        open()
        deviceReadable = false
        save("unsent save")
        assertEquals(0, writes, "precondition: the save was held back")
        deviceReadable = true

        val differing = mutableListOf<Triple<File, Int, String>>()
        val fresh = SafSyncEngine(context)
        fresh.onFilesLeftDiffering = { dir, count, first -> differing += Triple(dir, count, first) }
        runBlocking { fresh.initialSync(treeUri, mirror) { _, _ -> } }

        assertEquals(listOf(Triple(mirror, 1, "notes.txt")), differing)
        assertEquals("v1", deviceText)
        assertEquals("unsent save", File(mirror, "notes.txt").readText())
    }

    @Test
    fun `a clockless provider whose copy agrees announces nothing`() {
        deviceHasClock = false
        open()
        val file = File(mirror, "notes.txt")
        file.writeText("v1")
        file.setLastModified(file.lastModified() + 5_000)

        val differing = mutableListOf<Triple<File, Int, String>>()
        val fresh = SafSyncEngine(context)
        fresh.onFilesLeftDiffering = { dir, count, first -> differing += Triple(dir, count, first) }
        runBlocking { fresh.initialSync(treeUri, mirror) { _, _ -> } }

        assertTrue(differing.isEmpty(), "an agreeing clockless copy was announced as differing: $differing")
    }

    /**
     * The hold that outlives such a reopen goes to the document that open listed. Another
     * app that replaced the document while the folder was closed, as a sync client writing
     * a new file over the old one does, left the id it was held for pointing at nothing,
     * and a try sent there failed and reported the save as lost.
     */
    @Test
    fun `a held-back save kept across a reopen goes to the document that open listed`() {
        deviceHasClock = false
        open()
        save("first save")
        editOnDevice("changed by another app")
        deviceReadable = false
        save("second save")
        deviceReadable = true
        gone += uris.getValue(docId)
        docId += "+"
        open()
        val lost = failed.size
        clock += SafSyncEngine.HELD_BACK_RETRY_FIRST_MS

        retryWhileWatching()

        assertEquals(lost, failed.size, "the try was sent to the document another app replaced")
        assertEquals("second save", deviceText)
        assertEquals(listOf("changed by another app"), deviceCopies().values.toList())
    }

    /**
     * A reopen that reads times settles a save held back before it, and one that no longer
     * finds the document has nothing to settle it against: another app deleted it while the
     * folder was closed, and what becomes of the file is for phase 2b of a later open to
     * decide. A hold kept there was tried at the deleted document, which failed and reported
     * the save as lost.
     */
    @Test
    fun `a reopen that no longer finds a held-back save's document does not try it`() {
        lateStamp = LateStamp.WHOLE_SECONDS
        open()
        save("first save")
        settle()
        deviceReadable = false
        save("second save")
        gone += uris.getValue(docId)
        deviceHasDocument = false
        open()
        val lost = failed.size
        clock += SafSyncEngine.HELD_BACK_RETRY_FIRST_MS

        assertEquals(false, engine.retryHeldBack(WatchSession(mirror)), "a hold the reopen did not keep was tried")
        assertEquals(lost, failed.size)
    }

    /** A save whose file has left the mirror has nothing to send, and queuing it spun the loop. */
    @Test
    fun `a held-back save whose file is gone is dropped rather than tried`() {
        lateStamp = LateStamp.WHOLE_SECONDS
        open()
        save("first save")
        settle()
        deviceReadable = false
        save("second save")
        File(mirror, "notes.txt").delete()
        clock += SafSyncEngine.HELD_BACK_RETRY_FIRST_MS

        assertEquals(false, engine.retryHeldBack(WatchSession(mirror)), "a save with no file was tried")
        File(mirror, "notes.txt").writeText("made again")
        assertEquals(false, engine.retryHeldBack(WatchSession(mirror)), "a dropped save came back")
    }

    /**
     * A drain whose mirror a newer open has taken over can send nothing. Its try of a due
     * hold was refused without ending the hold and still answered that it had tried, so the
     * loop took the same hold again with no pause for as long as the drain ran.
     */
    @Test
    fun `a held-back save of a mirror a newer open took over is not tried and the hold stays`() {
        lateStamp = LateStamp.WHOLE_SECONDS
        open()
        save("first save")
        settle()
        deviceReadable = false
        save("second save")
        clock += SafSyncEngine.HELD_BACK_RETRY_FIRST_MS

        val outrun = WatchSession(mirror, generation = Any())
        assertEquals(false, engine.retryHeldBack(outrun), "a session the mirror had moved past tried its hold")
        assertEquals(false, engine.retryHeldBack(outrun), "a second turn of that session tried it again")

        deviceReadable = true
        assertEquals(true, engine.retryHeldBack(WatchSession(mirror)), "the refused turns ended the hold")
        assertEquals("second save", deviceText, "the held-back save never reached the device")
    }

    /**
     * A save held back over a document another app then deletes, a delete on the server
     * that Nextcloud syncs down among them, before the editor's file is replaced by a
     * rename, as git checkout, git stash and mv do. The create writes the file into a new
     * document, and that write is the save, whether it lands or is reported as failed. A
     * hold left standing was tried against the deleted document: it reported the save as
     * lost again, kept a journal line that refuses the mirror's reclaim, and dropped what
     * the new document was read as, so the next save replaced another app's edit of it
     * with no copy kept.
     */
    @ParameterizedTest(name = "the create lands: {0}")
    @ValueSource(booleans = [true, false])
    fun `a held-back save ends when its file is written into a new document`(createLands: Boolean) {
        lateStamp = LateStamp.WHOLE_SECONDS
        open()
        save("first save")
        settle()
        deviceReadable = false
        save("second save")
        assertEquals(1, writes, "a save went over a device copy nothing could read")
        gone += uris.getValue(docId)
        deviceHasDocument = false
        deviceReadable = true
        val file = File(mirror, "notes.txt")
        File(mirror, "notes.txt.tmp").apply { writeText("third") }.renameTo(file)
        if (!createLands) failWriteStreams = 2
        engine.handleMirrorEvent(FileObserver.MOVED_TO, file, mirror, treeUri)
        engine.runWriteBackLoop { false }
        val lost = failed.size
        clock += SafSyncEngine.HELD_BACK_RETRY_FIRST_MS

        retryWhileWatching()

        assertEquals(lost, failed.size, "the hold was tried against the deleted document")
        if (createLands) {
            assertEquals(emptySet<String>(), engine.uploadsInFlight(), "a delivered save is on record as not")
        }
        editOnDevice("changed by another app")
        save("fourth")
        assertEquals(
            listOf("changed by another app"), deviceCopies().values.toList(),
            "another app's edit of the new document was replaced with no copy kept",
        )
        assertEquals("fourth", deviceText)
    }

    /**
     * The same create, arriving between the loop finding its queue empty and its try of the
     * hold. The try was queued behind the create with a later time, so the debounce dropped
     * the create, and the try failed against the document another app deleted: the file
     * reached no document, and every later save went to the deleted one.
     */
    @Test
    fun `a held-back save tried as a create of its file arrives does not drop the create`() {
        lateStamp = LateStamp.WHOLE_SECONDS
        open()
        save("first save")
        settle()
        deviceReadable = false
        save("second save")
        gone += uris.getValue(docId)
        deviceHasDocument = false
        deviceReadable = true
        val file = File(mirror, "notes.txt")
        File(mirror, "notes.txt.tmp").apply { writeText("third") }.renameTo(file)
        // The create's job waits in the queue of the watcher whose loop makes the try.
        val watching = WatchSession(mirror)
        engine.handleMirrorEvent(FileObserver.MOVED_TO, file, mirror, treeUri)
        watching.queue.addAll(engine.session.queue)
        engine.session.queue.clear()
        // The try comes a moment after the create was stamped, as it does in the loop.
        val createdAt = System.currentTimeMillis()
        while (System.currentTimeMillis() == createdAt) Thread.onSpinWait()
        clock += SafSyncEngine.HELD_BACK_RETRY_FIRST_MS
        val lost = failed.size

        assertTrue(engine.retryHeldBack(watching), "the held-back save was not tried")
        engine.runWriteBackLoop(watching) { false }

        assertEquals("third", deviceText, "the create of the file was dropped for the try")
        assertEquals(lost, failed.size, "the try was sent to the deleted document")
        editOnDevice("changed by another app")
        save("fourth")
        assertEquals(listOf("changed by another app"), deviceCopies().values.toList())
    }

    @Test
    fun `a device edit that cannot be set aside holds the save back`() {
        open()
        editOnDevice("too large to copy", size = SafSyncEngine.MAX_FILE_SIZE + 1)

        save("typed in the editor")

        assertEquals(0, writes, "the save overwrote a device edit it could not keep")
        assertEquals("too large to copy", deviceText)
        assertEquals(
            listOf(File(mirror, "notes.txt").absolutePath), failed.map { it.absolutePath },
            "the save stayed inside the app and nothing said so",
        )
        assertEquals("typed in the editor", File(mirror, "notes.txt").readText())
    }

    /**
     * Past the copy limit, a length other than the one this app last wrote or fetched is not
     * read to find out what it holds: no set-aside could keep the document, so the save is
     * held back whatever its bytes hash to. A document grown that far is held back at every
     * save, and was read in full at each one.
     */
    @Test
    fun `a device edit grown past the copy limit is not read at each save`() {
        open()
        editOnDevice("too large to copy", size = SafSyncEngine.MAX_FILE_SIZE + 1)
        val readsBefore = reads

        save("typed in the editor")
        save("typed in the editor, and more")

        assertEquals(readsBefore, reads, "a device copy of another length was read to hash it")
        assertEquals(0, writes, "the save overwrote a device edit it could not keep")
        assertEquals(listOf(File(mirror, "notes.txt").absolutePath), failed.map { it.absolutePath })
    }

    /**
     * A set-aside keeps the device copy in this app's own storage, so it is refused for a
     * document reported past the copy limit, and at a stamp query unanswered over a copy whose
     * stamp had moved, nothing reports a size at all: the refusal let such a document through
     * whatever it held, and another app's edit grown far past the limit was fetched in full, the
     * free-space floor asked only before the copy began. The fetch stops once it passes the
     * limit, and the save is held back as for a document reported that large; one of exactly
     * the limit is kept, as one reported at it is.
     */
    @ParameterizedTest(name = "the device copy holds {0} bytes")
    @ValueSource(longs = [SafSyncEngine.MAX_FILE_SIZE, 3 * SafSyncEngine.MAX_FILE_SIZE])
    fun `a set-aside after an unanswered stamp query stops at the copy limit`(length: Long) {
        open()
        save("first save")
        editOnDevice("changed by another app")
        deviceReadable = false
        save("second save")
        deviceReadable = true
        failStampQuery = true
        var streamed = 0L
        every { resolver.openInputStream(any()) } answers {
            reads++
            val device = zeros(length)
            object : InputStream() {
                override fun read() = device.read().also { if (it >= 0) streamed++ }

                override fun read(b: ByteArray, off: Int, len: Int) =
                    device.read(b, off, len).also { if (it > 0) streamed += it }
            }
        }

        save("typed in the editor")

        assertEquals(false, failStampQuery, "precondition: the save asked the provider for the stamp")
        val keepable = length <= SafSyncEngine.MAX_FILE_SIZE
        assertTrue(
            streamed < 2 * SafSyncEngine.MAX_FILE_SIZE,
            "a device copy of $length bytes was streamed $streamed bytes into this app's storage",
        )
        assertEquals(
            if (keepable) listOf(length) else emptyList(),
            mirror.listFiles()!!.filter { it.name != "notes.txt" }.map { it.length() },
            "the device copy was not kept as far as the copy limit allows",
        )
        assertEquals(
            if (keepable) 2 else 1, writes,
            if (keepable) "the save was held back over a device copy it could keep"
            else "the save went ahead with nothing of the device's version kept",
        )
        assertEquals(listOf(File(mirror, "notes.txt").absolutePath), failed.map { it.absolutePath })
    }

    /**
     * A provider with no size column, whose documents an open fetches whole whatever they hold,
     * and another app's edit grown past the copy limit while the folder is open. A set-aside
     * that stopped at the limit there refused the copy of a file the open itself copies in, so
     * the save was held back for as long as the folder stayed open, each try streaming the
     * limit's worth of the document again. It is kept whole, as the open keeps it, also where
     * the provider gives -1 for the size it does not know, which was taken for a stamp query
     * that went unanswered.
     */
    @ParameterizedTest(name = "an unknown size reads {0}")
    @ValueSource(longs = [0, -1])
    fun `a set-aside on a provider with no size column keeps a copy past the copy limit`(unknown: Long) {
        deviceHasSize = false
        unknownSize = unknown
        open()
        save("first save")
        editOnDevice("changed by another app")
        every { resolver.openInputStream(any()) } answers {
            reads++
            zeros(SafSyncEngine.MAX_FILE_SIZE + 1)
        }

        save("typed in the editor")

        assertEquals(2, writes, "the save was held back over a device copy the open itself would fetch")
        assertEquals(
            listOf(SafSyncEngine.MAX_FILE_SIZE + 1),
            mirror.listFiles()!!.filter { it.name != "notes.txt" }.map { it.length() },
        )
        assertEquals(emptyList<File>(), failed)
    }

    /**
     * The reopen of a folder that reports times and no sizes, holding a file past the copy
     * limit that the open fetched whole, after a save the watcher delivered whose write-back
     * time the device put before the mirror's, as a coarse clock does. The open finds the mirror
     * newer and the device moved since the record, and sets the device copy aside to tell the
     * two apart: stopped at the limit there, the copy was refused, and the open said the file
     * was not reaching the device and refused every save of it until the next open. A listing
     * that gives -1 for the size it does not know is the same folder.
     */
    @ParameterizedTest(name = "an unknown size reads {0}")
    @ValueSource(longs = [0, -1])
    fun `a reopen of a folder with no size column refuses no save of a file past the copy limit`(unknown: Long) {
        deviceHasSize = false
        unknownSize = unknown
        every { resolver.openInputStream(any()) } answers {
            reads++
            zeros(SafSyncEngine.MAX_FILE_SIZE + 2)
        }
        // Counted rather than kept, so the device goes on holding the mirror's bytes.
        every { resolver.openOutputStream(any(), "wt") } answers {
            object : OutputStream() {
                override fun write(b: Int) = Unit

                override fun write(b: ByteArray, off: Int, len: Int) = Unit

                override fun close() {
                    writes++
                    deviceModified += 1_000
                }
            }
        }
        open()
        File(mirror, "notes.txt").setLastModified(deviceModified + 3_000)
        deviceModified += 2_000

        open()

        assertEquals(emptyList<File>(), failed, "the reopen said a file both sides hold alike was not sent")
        assertEquals(listOf("notes.txt"), mirror.list()!!.sorted())
        save("typed after the reopen")
        assertEquals(emptyList<File>(), failed, "the save of a file both sides held alike was refused")
        assertEquals(2, writes)
    }

    /**
     * A moved document is hashed only as far as the bytes this app last wrote and a buffer
     * more, since a longer one cannot be that write. Another app's edit that grew it is then
     * read in full once, by the set-aside that keeps it, rather than twice.
     */
    @Test
    fun `a device edit that grew the document is read no further than this app's own bytes`() {
        open()
        save("first save")
        val grown = "x".repeat(100_000)
        editOnDevice(grown)
        bytesRead = 0

        save("typed in the editor")

        assertEquals(listOf(grown), deviceCopies().values.toList())
        assertTrue(bytesRead < 2L * grown.length, "the grown document was read twice in full: $bytesRead bytes")
    }

    /** `mv` over the name arrives as MOVED_TO, which writes into the existing document. */
    @Test
    fun `a file replaced by rename keeps a device edit`() {
        open()
        editOnDevice("changed by another app")
        val file = File(mirror, "notes.txt").apply { writeText("moved over it") }

        engine.handleMirrorEvent(FileObserver.MOVED_TO, file, mirror, treeUri)
        engine.runWriteBackLoop { false }

        assertEquals(listOf("changed by another app"), deviceCopies().values.toList())
        assertEquals("moved over it", deviceText)
    }

    /**
     * A file deleted in the editor and then made again gets a new, empty document, while
     * the entry the deleted one left still stands. Asked about the new document, the guard
     * would read its emptiness as a device edit and set it aside, which is why a document
     * the write itself has just created is not asked about at all.
     */
    @Test
    fun `a file deleted and made again in the editor leaves no device copy`() {
        open()
        val file = File(mirror, "notes.txt")
        file.delete()
        engine.handleMirrorEvent(FileObserver.DELETE, file, mirror, treeUri)
        engine.runWriteBackLoop { false }

        file.writeText("brand new")
        engine.handleMirrorEvent(FileObserver.CREATE, file, mirror, treeUri)
        engine.runWriteBackLoop { false }

        assertEquals(
            emptyMap<String, String>(), deviceCopies(),
            "the empty document the save itself created was kept as another app's edit",
        )
        assertEquals("brand new", deviceText)
    }

    /**
     * A file deleted in the editor after another app changed its device document while the
     * folder was open. A save in its place keeps that edit; the delete asked nothing, so the
     * edit went with the file.
     */
    @Test
    fun `a delete of a document another app changed since it was read is declined`() {
        open()
        editOnDevice("changed by another app")
        val file = File(mirror, "notes.txt").apply { delete() }

        engine.handleMirrorEvent(FileObserver.DELETE, file, mirror, treeUri)
        engine.runWriteBackLoop { false }

        assertTrue(deviceHasDocument, "the delete took another app's edit with the file")
        assertEquals("changed by another app", deviceText)
        assertEquals(listOf(file.absolutePath), kept.map { it.absolutePath }, "nothing said it was kept")
        assertEquals(
            listOf(true), keptAsChanged,
            "the notice told the user the editor never had the file they had just deleted in it",
        )
    }

    /**
     * A file deleted in the editor that another app deleted too, before the delete read the document or right after.
     * There is nothing left to keep, and no document that refused to go, and the notice said one of the two.
     */
    @ParameterizedTest(name = "before the delete read it: {0}")
    @ValueSource(booleans = [true, false])
    fun `a delete of a document another app deleted too says nothing`(beforeTheRead: Boolean) {
        open()
        fun deletedElsewhere() {
            deviceHasDocument = false
            gone += uris.getValue(docId)
        }
        every { DocumentsContract.deleteDocument(any(), any()) } answers { deletedElsewhere(); false }
        if (beforeTheRead) deletedElsewhere()
        val file = File(mirror, "notes.txt").apply { delete() }

        engine.handleMirrorEvent(FileObserver.DELETE, file, mirror, treeUri)
        engine.runWriteBackLoop { false }

        assertEquals(emptyList<File>(), kept, "the person was told the device kept a document it does not have")
        assertEquals(emptyList<String>(), deleteNotices, "the person was told the device would not delete it")
    }

    /**
     * A delete must read the device bytes even when metadata cannot answer. The failed read
     * keeps a held save's foreign version, including after the idle turn dropped its hold.
     */
    @ParameterizedTest(name = "the idle turn dropped the hold first: {0}")
    @ValueSource(booleans = [false, true])
    fun `a delete of a file whose save is held back reads bytes before it is declined`(
        holdDropped: Boolean,
    ) {
        open()
        save("first save")
        editOnDevice("changed by another app")
        deviceReadable = false
        save("second save")
        val file = File(mirror, "notes.txt").apply { delete() }
        if (holdDropped) {
            clock += SafSyncEngine.HELD_BACK_RETRY_FIRST_MS
            retryWhileWatching()
        }
        engine.handleMirrorEvent(FileObserver.DELETE, file, mirror, treeUri)
        failStampQuery = true
        val readsBeforeDelete = reads

        engine.runWriteBackLoop { false }

        assertEquals(readsBeforeDelete + 1, reads, "the delete did not try to read the device bytes")
        assertTrue(failStampQuery, "the delete queried metadata instead of relying on fresh bytes")
        assertTrue(deviceHasDocument, "the delete took another app's edit with the file")
        assertEquals("changed by another app", deviceText)
        assertEquals(listOf(file.absolutePath), kept.map { it.absolutePath }, "nothing said it was kept")
        assertEquals(listOf(true), keptAsChanged)
    }

    /**
     * A file made again in the editor after its delete was declined over another app's edit.
     * Its save writes into the document the device kept, whose stamp the guard had seen move
     * past what it read, and a stamp query the provider did not answer let the save replace
     * the version the delete had kept, with no copy of it anywhere.
     */
    @ParameterizedTest(name = "arrives as a create: {0}")
    @ValueSource(booleans = [true, false])
    fun `a file made again after a declined delete keeps the device's version when its stamp goes unanswered`(
        asCreate: Boolean,
    ) {
        open()
        save("first save")
        editOnDevice("changed by another app")
        val file = File(mirror, "notes.txt").apply { delete() }
        engine.handleMirrorEvent(FileObserver.DELETE, file, mirror, treeUri)
        engine.runWriteBackLoop { false }
        assertTrue(deviceHasDocument, "precondition: the delete was declined")
        file.writeText("made again")
        failStampQuery = true

        engine.handleMirrorEvent(
            if (asCreate) FileObserver.CREATE else FileObserver.MODIFY, file, mirror, treeUri,
        )
        engine.runWriteBackLoop { false }

        assertEquals(false, failStampQuery, "precondition: the save asked the provider for the stamp")
        assertEquals(
            listOf("changed by another app"), deviceCopies().values.toList(),
            "the version the delete kept was replaced with no copy of it anywhere",
        )
        assertEquals("made again", deviceText)
    }

    /**
     * The bytes decide a delete as they decide a save, so this app's own write settling after
     * its stream closed does not hold the delete of that file back.
     */
    @ParameterizedTest(name = "a delete after a settling write goes through: {0}")
    @EnumSource(LateStamp::class)
    fun `a delete after this app's own write settles goes through`(shape: LateStamp) {
        lateStamp = shape
        open()
        save("first save")
        settle()
        val file = File(mirror, "notes.txt").apply { delete() }

        engine.handleMirrorEvent(FileObserver.DELETE, file, mirror, treeUri)
        engine.runWriteBackLoop { false }

        assertEquals(false, deviceHasDocument, "a delete of this app's own settled write was held back")
        assertEquals(emptyList<File>(), kept)
    }

    /**
     * Another app changed the document while the folder was open, the person then deleted it in the editor, and the
     * folder was opened again before the delete was sent, the closing folder's queue having outlived the stop behind a
     * slow provider. The drain the reopen overtook lets the delete go, and the reopen offers it again from the journal
     * of pending deletes: phase 2 leaves the document unread, and the replay's delete reaches the comparison of the
     * device's bytes, which this provider will not give, so the delete is declined as for a version that moved past
     * what the editor had.
     */
    @Test
    fun `a delete sent after a reopen that could not read the document is declined`() {
        open()
        editOnDevice("changed by another app")
        val file = deleteInEditor()
        deviceReadable = false
        val changes = openRecording()

        engine.runWriteBackLoop { false }
        assertEquals(emptyList<File>(), kept, "the drain the reopen overtook told of a delete the reopen sends")
        assertEquals(emptyList<String>(), deleteNotices, "the drain the reopen overtook told of a delete the reopen sends")
        replay(changes)

        assertTrue(deviceHasDocument, "the delete removed a device document the reopen could not read")
        assertEquals("changed by another app", deviceText)
        assertEquals(listOf(file.absolutePath), kept.map { it.absolutePath }, "nothing said it was kept")
        assertEquals(
            listOf(true), keptAsChanged,
            "the notice told the user the editor never had the file they had just deleted in it",
        )
    }

    /**
     * A save the drain sends after the same reopen. The check before the write asked the
     * provider for the document's stamp, and a query it did not answer read as no document,
     * so the save went over the copy the reopen could not read, another app's edit with it.
     */
    @ParameterizedTest(name = "the check unanswered: {0}")
    @ValueSource(booleans = [false, true])
    fun `a save sent after a reopen that could not read the document is refused`(checkUnanswered: Boolean) {
        open()
        save("first save")
        val file = File(mirror, "notes.txt").apply { writeText("second save") }
        engine.handleMirrorEvent(FileObserver.MODIFY, file, mirror, treeUri)
        editOnDevice("changed by another app")
        deviceReadable = false
        open()
        failNextQuery = checkUnanswered

        engine.runWriteBackLoop { false }

        assertEquals(false, failNextQuery, "precondition: the check asked the provider")
        assertEquals(
            "changed by another app", deviceText,
            "the save went over a device copy the reopen could not read",
        )
        assertEquals(1, writes)
    }

    /**
     * A write whose stamp cannot be read back leaves no entry, so the next save fails open.
     * Keeping the entry from before the write instead reads this app's own write as a device
     * edit at the next save, and keeps a copy of it.
     */
    @Test
    fun `a save after a write whose stamp could not be read leaves no device copy`() {
        open()
        failStampAfterNextWrite = true
        save("first save")

        save("second save")

        assertEquals(
            emptyMap<String, String>(), deviceCopies(),
            "this app's own earlier save was kept as if another app had written it",
        )
        assertEquals("second save", deviceText)
    }

    /**
     * A write that lands on its second attempt is vouched for by what that attempt
     * streamed. The failed first attempt had already read the mirror file, so a digest
     * carried over from it holds the bytes twice, matches nothing the device can hold, and
     * the next save after the stamp settles keeps a copy of this app's own write.
     */
    @Test
    fun `a write that lands on its second attempt leaves no device copy`() {
        lateStamp = LateStamp.ROW
        open()
        failWriteStreams = 1
        save("first save")
        settle()

        save("second save")

        assertEquals(
            emptyMap<String, String>(), deviceCopies(),
            "this app's own retried save was kept as if another app had written it",
        )
        assertEquals("second save", deviceText)
        assertEquals(2, writes)
    }

    /**
     * A write cut short by the provider leaves the leading bytes of the mirror file on the
     * device, and the journal line of the write stands. The next save of the file meets a
     * document that changed since this engine wrote it, and those bytes are this app's own:
     * keeping them as a `.device-` copy put a half-written file in the person's folder and
     * told them another app had edited it.
     */
    @Test
    fun `a save after this app's own write was cut short keeps no device copy`() {
        open()
        cutShortBytes = 4
        cutShortStreams = 2
        save("first save, long enough to be cut")
        assertEquals("firs", deviceText)

        save("first save, long enough to be cut, and more")

        assertEquals(
            emptyMap<String, String>(), deviceCopies(),
            "this app's own cut-short bytes were kept as if another app had written them",
        )
        assertEquals("first save, long enough to be cut, and more", deviceText)
        assertEquals(emptyList<List<File>>(), preservedNotices, "the person was told another app had edited the file")
    }

    /**
     * The journal line is what makes the leading bytes this app's own. Without one, a document
     * that is a prefix of the mirror file is what another app leaves when it deletes the end of
     * the text, and it is kept.
     */
    @Test
    fun `a prefix of the mirror file that another app left is still kept`() {
        open()
        save("first save, long enough")
        editOnDevice("first save")

        save("first save, long enough, and more")

        assertEquals(setOf("first save"), deviceCopies().values.toSet(), "another app's edit was not kept")
        assertEquals("first save, long enough, and more", deviceText)
    }

    /**
     * A save the provider refused before it wrote anything leaves the journal line of the write, and nothing of
     * this app's on the device. A document that is then a prefix of the mirror file is what another app left,
     * here by deleting the end of the text: the line made it read as this app's own cut-short write, and the
     * next save went over it with nothing kept and nothing said.
     */
    @Test
    fun `a save after one the provider refused before writing keeps what another app cut`() {
        open()
        refusedWriteStreams = 2
        save("v1 and the rest")
        assertEquals("v1", deviceText, "the fixture's refused save reached the device")
        editOnDevice("v")

        save("v1 and the rest, again")

        assertEquals(setOf("v"), deviceCopies().values.toSet(), "another app's edit was not kept")
        assertEquals("v1 and the rest, again", deviceText)
        assertEquals(1, preservedNotices.size, "the person was not told another app's edit was kept")
    }

    /** The same line met by the next open of the folder rather than the next save. */
    @Test
    fun `an open after a save the provider refused before writing keeps what another app cut`() {
        open()
        refusedWriteStreams = 2
        save("v1 and the rest")
        editOnDevice("v")

        open()

        assertEquals(setOf("v"), deviceCopies().values.toSet(), "another app's edit was not kept")
        assertEquals(1, preservedNotices.size, "the person was not told another app's edit was kept")
    }

    /**
     * A provider stream that ends before the size the provider reports holds only part of the document. Read to
     * its end, the part was a prefix of the mirror file, which with this app's own cut-short write in the journal
     * passed for that write, and the save went over another app's edit.
     */
    @Test
    fun `a device stream that ends before its reported size is not taken for this app's cut-short write`() {
        open()
        cutShortBytes = 4
        cutShortStreams = 2
        save("first save, long enough to be cut")
        assertEquals("firs", deviceText)
        editOnDevice("first edit by another app")
        readEndsAfter = 4

        save("first save, long enough to be cut, and more")

        assertEquals("first edit by another app", deviceText, "another app's edit was written over")
    }

    /**
     * Without a clock every copy is named `.device-0`, and a set-aside replaces its
     * destination, so the second one of a session used to destroy the first.
     */
    @Test
    fun `a provider with no clock keeps both foreign edits of one session`() {
        deviceHasClock = false
        open()
        editOnDevice("first foreign edit")
        save("editor one")
        editOnDevice("second foreign edit, longer")
        save("editor two")

        assertEquals(
            setOf("first foreign edit", "second foreign edit, longer"),
            deviceCopies().values.toSet(),
            "one device edit was lost: ${deviceCopies()}",
        )
        assertEquals("editor two", deviceText)
    }

    /**
     * A stable delivered save leaves a receipt, so a no-clock reopen can fetch a later
     * device edit before any user action. An undelivered local edit stays in the mirror,
     * protected against the older device copy vouched for by its previous record.
     */
    @ParameterizedTest(name = "another app changed the file: {0}")
    @ValueSource(booleans = [true, false])
    fun `a save after a no-clock reopen replaces only a read or vouched device copy`(anotherApp: Boolean) {
        deviceHasClock = false
        open()
        if (anotherApp) {
            save("first save")
            editOnDevice("changed by another app")
        } else {
            File(mirror, "notes.txt").writeText("saved, never delivered")
        }
        open()
        assertEquals(
            if (anotherApp) "changed by another app" else "saved, never delivered",
            File(mirror, "notes.txt").readText(),
            "the reopen must show an external edit after the preceding save was delivered",
        )

        save("typed after the reopen")

        assertEquals(
            emptyList<String>(), deviceCopies().values.toList(),
            "the save kept a spare copy of bytes the reopen already read or vouched for",
        )
        assertEquals("typed after the reopen", deviceText)
    }

    /** The same two states meeting a delete, which the bytes decide as they decide a save. */
    @ParameterizedTest(name = "another app changed the file: {0}")
    @ValueSource(booleans = [true, false])
    fun `a delete after a no-clock reopen removes the read or vouched device copy`(anotherApp: Boolean) {
        deviceHasClock = false
        open()
        if (anotherApp) {
            save("first save")
            editOnDevice("changed by another app")
        } else {
            File(mirror, "notes.txt").writeText("saved, never delivered")
        }
        open()
        assertEquals(
            if (anotherApp) "changed by another app" else "saved, never delivered",
            File(mirror, "notes.txt").readText(),
        )
        val file = File(mirror, "notes.txt").apply { delete() }

        engine.handleMirrorEvent(FileObserver.DELETE, file, mirror, treeUri)
        engine.runWriteBackLoop { false }

        assertEquals(
            false, deviceHasDocument,
            "the delete was declined over bytes the reopen already read or vouched for",
        )
        assertTrue(kept.isEmpty())
        assertTrue(keptAsChanged.isEmpty())
    }

    /**
     * The same reopen, and a save whose stamp query the provider does not answer. The open
     * left no stamp so that only the device's bytes could let a save through, and a stamp
     * that never came let it through unread, a held-back save's try too, with nobody saving.
     */
    @ParameterizedTest(name = "another app changed the file: {0}")
    @ValueSource(booleans = [true, false])
    fun `a save after a reopen with no clock reads the device copy when its stamp goes unanswered`(
        anotherApp: Boolean,
    ) {
        deviceHasClock = false
        open()
        if (anotherApp) {
            save("first save")
            editOnDevice("changed by another app")
        } else {
            File(mirror, "notes.txt").writeText("saved, never delivered")
        }
        open()
        assertEquals(
            if (anotherApp) "changed by another app" else "saved, never delivered",
            File(mirror, "notes.txt").readText(),
        )
        failNextQuery = true

        save("typed after the reopen")

        assertEquals(false, failNextQuery, "precondition: the save asked the provider for the stamp")
        assertEquals(
            emptyList<String>(), deviceCopies().values.toList(),
            "the save kept a spare copy of bytes the reopen already read or vouched for",
        )
        assertEquals("typed after the reopen", deviceText)
    }

    /** A delete reads the vouched bytes directly, without depending on a metadata answer. */
    @ParameterizedTest(name = "another app changed the file: {0}")
    @ValueSource(booleans = [true, false])
    fun `a delete after a reopen with no clock reads bytes without a metadata query`(
        anotherApp: Boolean,
    ) {
        deviceHasClock = false
        open()
        if (anotherApp) {
            save("first save")
            editOnDevice("changed by another app")
        } else {
            File(mirror, "notes.txt").writeText("saved, never delivered")
        }
        open()
        assertEquals(
            if (anotherApp) "changed by another app" else "saved, never delivered",
            File(mirror, "notes.txt").readText(),
        )
        val file = File(mirror, "notes.txt").apply { delete() }
        failNextQuery = true
        val readsBeforeDelete = reads

        engine.handleMirrorEvent(FileObserver.DELETE, file, mirror, treeUri)
        engine.runWriteBackLoop { false }

        assertEquals(
            false, deviceHasDocument,
            "the delete was declined over bytes the reopen already read or vouched for",
        )
        assertEquals(readsBeforeDelete + 1, reads, "the delete did not read the device bytes")
        assertTrue(failNextQuery, "the delete depended on a metadata query")
        assertTrue(kept.isEmpty())
        assertTrue(keptAsChanged.isEmpty())
    }

    /**
     * The reopen on a provider that reports no size either, every length 0. A save the
     * watcher delivered leaves the device holding the mirror's bytes, and no length can say
     * so, so the open reads them; taken as a difference, the next save kept a copy of this
     * app's own earlier save.
     */
    @Test
    fun `a save after a reopen with neither column keeps no copy of a delivered save`() {
        deviceHasClock = false
        deviceHasSize = false
        open()
        save("first save")
        open()

        save("typed after the reopen")

        assertEquals(
            emptyMap<String, String>(), deviceCopies(),
            "this app's own delivered save was kept as if another app had written it",
        )
        assertEquals("typed after the reopen", deviceText)
    }

    /**
     * A folder switch that fails partway restores the previous folder's watcher on the
     * same engine, so opening another folder must not drop the first one's memory.
     */
    @Test
    fun `opening a second folder keeps the first folder's guard`() {
        open()
        open(File(root, "mirror-b").apply { mkdirs() }, mockk(relaxed = true))
        editOnDevice("changed by another app")

        save("typed in the editor")

        assertEquals(listOf("changed by another app"), deviceCopies().values.toList())
    }

    @ParameterizedTest
    @CsvSource(
        "no-clock,true", "no-clock,false", "no-columns,true", "no-columns,false",
        "unchanged,true", "unchanged,false", "query,true", "query,false",
        "postwrite,true", "postwrite,false",
    )
    fun `a save retains external bytes when metadata cannot distinguish them`(shape: String, readable: Boolean) {
        deviceHasClock = shape != "no-clock" && shape != "no-columns"
        deviceHasSize = shape != "no-columns"
        open()
        if (shape == "postwrite") {
            failStampAfterNextWrite = true
            save("first save")
        }
        val previousTime = deviceModified
        val foreign = "v2"
        editOnDevice(foreign)
        if (shape == "unchanged") deviceModified = previousTime
        failStampQuery = shape == "query"
        deviceReadable = readable

        save("editor save")

        assertEquals(if (readable) "editor save" else foreign, deviceText)
        assertEquals("editor save", File(mirror, "notes.txt").readText())
        assertEquals(if (readable) listOf(foreign) else emptyList<String>(), deviceCopies().values.toList())
        assertEquals(if (readable) 0 else 1, failed.size)
    }

    @Test
    fun `an incomplete provider read cannot authorize a same metadata replacement`() {
        open()
        val previousTime = deviceModified
        editOnDevice("v2")
        deviceModified = previousTime
        every { resolver.openInputStream(any()) } answers { ByteArrayInputStream(byteArrayOf('v'.code.toByte())) }

        save("editor save")

        assertEquals("v2", deviceText)
        assertEquals("editor save", File(mirror, "notes.txt").readText())
        assertTrue(deviceCopies().isEmpty())
        assertEquals(1, failed.size)
    }

    @Test
    fun `a sync that sets aside one diverged mirror copy as local announces its name and an identical copy is silent`() {
        open()
        editOnDevice("newer on device")
        File(mirror, "notes.txt").apply {
            writeText("older local edit")
            setLastModified(deviceModified - 1_000)
        }

        open()

        assertEquals(1, localPreservedNotices.size, "one local copy notice was expected")
        val noticed = localPreservedNotices.single().single()
        assertTrue(noticed.name.startsWith("notes.txt" + SafSyncEngine.LOCAL_COPY_SUFFIX))
        assertEquals("older local edit", noticed.readText())
        assertEquals("newer on device", File(mirror, "notes.txt").readText())

        localPreservedNotices.clear()
        editOnDevice("same bytes")
        File(mirror, "notes.txt").apply {
            writeText("same bytes")
            setLastModified(deviceModified - 1_000)
        }

        open()

        assertTrue(localPreservedNotices.isEmpty(), "identical mirror bytes were announced as a preserved local copy")
    }

    @Test
    fun `a sync that sets aside multiple diverged mirror copies as local reports one batch`() {
        otherText = "initial other"
        open()
        editOnDevice("device notes")
        otherText = "device other"
        otherModified = deviceModified
        File(mirror, "notes.txt").apply {
            writeText("local notes")
            setLastModified(deviceModified - 1_000)
        }
        val conflictDir = File(mirror, "other.txt")
        assertTrue(conflictDir.delete())
        assertTrue(conflictDir.mkdirs())
        File(conflictDir, "child.txt").writeText("local dir child")

        open()

        assertEquals(1, localPreservedNotices.size, "one batched notice was expected for one initial sync")
        val batchNames = localPreservedNotices.single().map { it.name }
        assertEquals(2, batchNames.size)
        assertTrue(batchNames.any { it.startsWith("notes.txt" + SafSyncEngine.LOCAL_COPY_SUFFIX) })
        assertTrue(batchNames.any { it.startsWith("other.txt" + SafSyncEngine.LOCAL_COPY_SUFFIX) })
    }

    private companion object {
        const val OPENED_AT = 1_700_000_000_000L
        const val CREATED_AT = 1_800_000_000_000L
        const val OTHER_ID = "doc:other.txt"
    }
}
