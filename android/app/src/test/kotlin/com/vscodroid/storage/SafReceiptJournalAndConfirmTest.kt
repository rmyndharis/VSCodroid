package com.vscodroid.storage

import android.content.SharedPreferences
import android.net.Uri
import com.vscodroid.R
import com.vscodroid.forcedRemovalMessageRes
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest

class SafReceiptJournalAndConfirmTest : SafInitialSyncTestBase() {

    private val receiptsFile: File get() = File(mirror.path + RECEIPTS_RECORD_SUFFIX)

    @AfterEach
    fun cleanReceipts() {
        receiptsFile.delete()
    }

    private fun sha256(text: String): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray())

    @Test
    fun `recordDeliveredCopy appends to receipts without rewriting synced and compacts after initialSync`() {
        deviceTree(mapOf("root" to listOf(Child("keep.txt", contents = "keep"), Child("notes.txt", contents = "v1"))))
        val engine = sync()
        val syncedBefore = record.readBytes()

        val notes = mirrorFile("notes.txt").apply {
            writeText("v2")
            assertTrue(setLastModified(DEVICE_TIME + 120_000))
        }
        engine.recordDeliveredCopyImpl(notes, mirror, notes.lastModified(), notes.length(), sha256("v2"))

        assertTrue(syncedBefore.contentEquals(record.readBytes()), ".synced must stay untouched on delivery receipt")
        assertTrue(receiptsFile.isFile, "delivery receipt must be appended to .receipts")
        assertTrue(engine.holdsOnlyVouchedCopies(mirror), "holdsOnlyVouchedCopies must observe .receipts overlay")

        val overlaid = engine.readSyncedRecord(record)!!
        assertTrue(overlaid.any { it.startsWith("notes.txt\t${notes.lastModified()}\t${notes.length()}\t") })

        deviceTree(mapOf("root" to listOf(Child("keep.txt", contents = "keep"), Child("notes.txt", contents = "v2", modified = DEVICE_TIME + 120_000))))
        sync()

        assertFalse(receiptsFile.exists(), "initialSync must compact .receipts after replacing .synced")
        assertTrue(engine.holdsOnlyVouchedCopies(mirror))
    }

    @Test
    fun `receipt overlay deduplicates by escaped path and ignores incomplete trailing crash line`() {
        deviceTree(mapOf("root" to listOf(Child("notes.txt", contents = "v1"))))
        val engine = sync()

        val notes = mirrorFile("notes.txt").apply {
            writeText("v2")
            assertTrue(setLastModified(DEVICE_TIME + 60_000))
        }
        engine.recordDeliveredCopyImpl(notes, mirror, notes.lastModified(), notes.length(), sha256("v2"))

        notes.apply {
            writeText("v3")
            assertTrue(setLastModified(DEVICE_TIME + 90_000))
        }
        engine.recordDeliveredCopyImpl(notes, mirror, notes.lastModified(), notes.length(), sha256("v3"))

        // Simulate a mid-append crash leaving an unterminated partial line.
        receiptsFile.appendText("notes.txt\t999999\t2\ttruncated")

        val lines = engine.readSyncedRecord(record)!!
        val noteRows = lines.drop(1).filter { it.startsWith("notes.txt\t") }
        assertEquals(1, noteRows.size, "duplicate receipt rows for the same path must collapse to the latest")
        assertTrue(noteRows.single().startsWith("notes.txt\t${notes.lastModified()}\t${notes.length()}\t"))
        assertTrue(engine.holdsOnlyVouchedCopies(mirror))

        // Appending after an incomplete trailing line trims the crash tail rather than concatenating onto it.
        val added = mirrorFile("extra.txt").apply {
            writeText("extra")
            assertTrue(setLastModified(DEVICE_TIME + 100_000))
        }
        engine.recordDeliveredCopyImpl(added, mirror, added.lastModified(), added.length(), sha256("extra"))
        val afterAppend = engine.readSyncedRecord(record)!!
        assertTrue(afterAppend.any { it.startsWith("extra.txt\t") })
        assertTrue(engine.holdsOnlyVouchedCopies(mirror))
    }

    @Test
    fun `failed writeSyncedRecord retains receipts journal`() {
        val parent = File(filesDir, "records").apply { mkdirs() }
        val targetRecord = File(parent, "state.synced")
        targetRecord.writeText(SafSyncEngine.RECORD_HEADER + "\nold.txt\t1\t3")
        val targetReceipts = File(parent, "state$RECEIPTS_RECORD_SUFFIX").apply {
            writeText("old.txt\t2\t3\t${java.util.Base64.getEncoder().encodeToString(sha256("abc"))}\n")
        }
        val engine = SafSyncEngine(context)
        assertTrue(parent.setWritable(false, false))
        try {
            assumeFalse(parent.canWrite(), "This account bypasses directory write permissions")
            assertFalse(engine.writeSyncedRecordImpl(targetRecord, listOf("new.txt\t3\t3")))
            assertTrue(targetReceipts.isFile, ".receipts must remain intact when .synced rename fails")
        } finally {
            parent.setWritable(true, true)
            targetReceipts.delete()
        }
    }

    @Test
    fun `matchedPreviousRecord resolves via previousLineFor without scanning recorded map`() {
        deviceTree(mapOf("root" to listOf(Child("a\tb.txt", contents = "hello", modified = DEVICE_TIME))))
        val engine = sync()
        val file = mirrorFile("a\tb.txt")
        val identity = engine.identityLine("a\tb.txt", file)
        val digest = sha256("hello")
        val recorded = mapOf(identity to digest)
        val lineByPath = mapOf(SafSyncEngine.escapeRecordPath("a\tb.txt") to identity)
        val doc = DocumentInfo(
            named("doc-uri:doc:a\tb.txt"),
            "doc:a\tb.txt",
            "a\tb.txt",
            isDirectory = false,
            size = 5L,
            lastModified = DEVICE_TIME,
        )

        val matched = engine.matchedPreviousRecord(recorded, doc, lineByPath)
        assertNotNull(matched)
        assertTrue(matched!!.first.contentEquals(digest))
        assertEquals(5L, matched.second)
        assertFalse(engine.deviceChangedSinceRecord(recorded, doc, lineByPath))

        assertNull(engine.matchedPreviousRecord(recorded, doc, emptyMap()))
        assertTrue(engine.deviceChangedSinceRecord(recorded, doc, emptyMap()))
    }

    @Test
    fun `SafStorageManager holdsOnlyVouchedCopies and forcedRemovalMessageRes distinguish clean vs unvouched mirrors`() {
        val prefs = mockk<SharedPreferences>(relaxed = true)
        every { prefs.getString(any(), any()) } returns "[]"
        every { context.applicationContext } returns context
        every { context.getSharedPreferences(any(), any()) } returns prefs

        val manager = SafStorageManager(context)
        val tree = mockk<Uri>(relaxed = true)
        every { tree.toString() } returns "content://tree/primary%3AProject"
        val mirrorDir = manager.getMirrorDir(tree).apply { mkdirs() }
        val file = File(mirrorDir, "main.kt").apply { writeText("fun main() {}") }
        val mirrorRecord = File(mirrorDir.path + SafSyncEngine.SYNCED_RECORD_SUFFIX)
        mirrorRecord.writeText(SafSyncEngine.RECORD_HEADER + "\n")
        val receipts = File(mirrorDir.path + RECEIPTS_RECORD_SUFFIX)
        val identity = SafSyncEngine(context).identityLine("main.kt", file)
        val base = recordBaseToken(mirrorRecord)!!
        receipts.writeText("$RECEIPTS_BASE_PREFIX$base\n" + SafSyncEngine.recordLine(identity, sha256("fun main() {}")) + "\n")

        assertTrue(manager.holdsOnlyVouchedCopies(mirrorDir.name))
        assertEquals(R.string.saf_mirror_clean_copy, forcedRemovalMessageRes(manager.holdsOnlyVouchedCopies(mirrorDir.name)))

        File(mirrorDir, "unsent.txt").writeText("local only")
        assertFalse(manager.holdsOnlyVouchedCopies(mirrorDir.name))
        assertEquals(R.string.saf_mirror_not_a_copy, forcedRemovalMessageRes(manager.holdsOnlyVouchedCopies(mirrorDir.name)))
        assertFalse(manager.holdsOnlyVouchedCopies("not-a-hash"))
    }

    @Test
    fun `stale receipts surviving a crash after synced rename are ignored and replaced on next append`() {
        deviceTree(mapOf("root" to listOf(Child("notes.txt", contents = "v1"))))
        val engine = sync()

        val notes = mirrorFile("notes.txt").apply {
            writeText("v2")
            assertTrue(setLastModified(DEVICE_TIME + 60_000))
        }
        engine.recordDeliveredCopyImpl(notes, mirror, notes.lastModified(), notes.length(), sha256("v2"))
        val staleReceiptsBytes = receiptsFile.readBytes()
        assertTrue(String(staleReceiptsBytes).startsWith(RECEIPTS_BASE_PREFIX))

        // Simulate a full .synced rewrite followed by a process kill before .receipts could be deleted:
        // write a new .synced via writeSyncedRecordImpl, then put the pre-rewrite .receipts bytes back.
        val v3Time = DEVICE_TIME + 120_000
        notes.apply {
            writeText("v3-newer")
            assertTrue(setLastModified(v3Time))
        }
        val v3Row = SafSyncEngine.recordLine(engine.identityLine("notes.txt", notes), sha256("v3-newer"))
        assertTrue(engine.writeSyncedRecordImpl(record, listOf(v3Row)))
        receiptsFile.writeBytes(staleReceiptsBytes)

        // Reading must ignore the stale pre-rename .receipts rather than reverting notes.txt back to v2.
        val read = engine.readSyncedRecord(record)!!
        assertEquals(listOf(SafSyncEngine.RECORD_HEADER, v3Row), read)
        assertTrue(engine.holdsOnlyVouchedCopies(mirror))

        // Appending a new receipt must replace the stale journal cleanly under the new .synced base token.
        val extra = mirrorFile("extra.txt").apply {
            writeText("extra")
            assertTrue(setLastModified(DEVICE_TIME + 180_000))
        }
        engine.recordDeliveredCopyImpl(extra, mirror, extra.lastModified(), extra.length(), sha256("extra"))
        val afterAppend = engine.readSyncedRecord(record)!!
        assertTrue(afterAppend.contains(v3Row), "v3 row was lost after replacing stale receipts")
        assertTrue(afterAppend.any { it.startsWith("extra.txt\t") }, "new receipt was not written")
        assertTrue(engine.holdsOnlyVouchedCopies(mirror))
    }

    @Test
    fun `recordDeliveredCopy compacts receipts into synced once threshold is reached`() {
        deviceTree(mapOf("root" to listOf(Child("notes.txt", contents = "v1"))))
        val engine = sync()

        val notes = mirrorFile("notes.txt").apply {
            writeText("v2")
            assertTrue(setLastModified(DEVICE_TIME + 60_000))
        }
        engine.recordDeliveredCopyImpl(notes, mirror, notes.lastModified(), notes.length(), sha256("v2"), compactThresholdBytes = 1024L)
        assertTrue(receiptsFile.isFile, "small receipt should stay in .receipts")

        // Trigger compaction with a tight threshold below current .receipts length.
        notes.apply {
            writeText("v3")
            assertTrue(setLastModified(DEVICE_TIME + 90_000))
        }
        engine.recordDeliveredCopyImpl(notes, mirror, notes.lastModified(), notes.length(), sha256("v3"), compactThresholdBytes = 1L)

        assertFalse(receiptsFile.exists(), "receipts journal should compact and clear once threshold is exceeded")
        assertTrue(record.readText().contains("notes.txt\t${notes.lastModified()}\t${notes.length()}\t"))
        assertTrue(engine.holdsOnlyVouchedCopies(mirror))
    }

    @Test
    fun `symlinked receipts and partial sidecars are refused without touching symlink targets`() {
        deviceTree(mapOf("root" to listOf(Child("notes.txt", contents = "v1"))))
        val engine = sync()

        val outside = File(filesDir, "outside-secret.txt").apply { writeText("keep-me") }
        Files.createSymbolicLink(receiptsFile.toPath(), outside.toPath())
        val notes = mirrorFile("notes.txt").apply {
            writeText("v2")
            assertTrue(setLastModified(DEVICE_TIME + 60_000))
        }
        engine.recordDeliveredCopyImpl(notes, mirror, notes.lastModified(), notes.length(), sha256("v2"))
        assertEquals("keep-me", outside.readText(), "recordDeliveredCopy followed a symlinked .receipts")
        assertFalse(Files.isSymbolicLink(receiptsFile.toPath()), "symlinked .receipts should be replaced with a regular file")
        Files.deleteIfExists(receiptsFile.toPath())

        val partial = File(record.path + SafSyncEngine.PARTIAL_SUFFIX)
        Files.createSymbolicLink(partial.toPath(), outside.toPath())
        try {
            assertTrue(engine.writeSyncedRecordImpl(record, listOf("notes.txt\t1\t2")))
            assertEquals("keep-me", outside.readText(), "writeSyncedRecord followed a symlinked .synced partial")
            assertFalse(Files.exists(partial.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS))
        } finally {
            Files.deleteIfExists(partial.toPath())
        }
    }

    @Test
    fun `unterminated or crlf receipt headers and unreadable receipts behave safely`() {
        deviceTree(mapOf("root" to listOf(Child("notes.txt", contents = "v1"))))
        val engine = sync()
        val base = recordBaseToken(record)!!
        val baseline = listOf(SafSyncEngine.RECORD_HEADER) + record.readLines().drop(1)

        // Header without trailing newline is incomplete and ignored on read, and replaced cleanly on append.
        receiptsFile.writeText("$RECEIPTS_BASE_PREFIX$base")
        assertEquals(baseline, engine.readSyncedRecord(record))

        // CRLF header does not match strict LF header and is ignored on read.
        val notes = mirrorFile("notes.txt").apply {
            writeText("v2")
            assertTrue(setLastModified(DEVICE_TIME + 60_000))
        }
        val row = SafSyncEngine.recordLine(engine.identityLine("notes.txt", notes), sha256("v2"))
        receiptsFile.writeText("$RECEIPTS_BASE_PREFIX$base\r\n$row\r\n")
        assertEquals(baseline, engine.readSyncedRecord(record))

        // Appending over a malformed header replaces it cleanly with a valid LF header + row.
        engine.recordDeliveredCopyImpl(notes, mirror, notes.lastModified(), notes.length(), sha256("v2"))
        assertTrue(engine.readSyncedRecord(record)!!.contains(row))

        // Unreadable receipts file must not be overwritten; delivery parks in deliveredDuringSync.
        val existingBytes = receiptsFile.readBytes()
        assertTrue(receiptsFile.setReadable(false, false))
        try {
            assumeFalse(receiptsFile.canRead(), "This account bypasses file read permissions")
            val added = mirrorFile("extra.txt").apply {
                writeText("extra")
                assertTrue(setLastModified(DEVICE_TIME + 90_000))
            }
            engine.recordDeliveredCopyImpl(added, mirror, added.lastModified(), added.length(), sha256("extra"))
        } finally {
            receiptsFile.setReadable(true, true)
        }
        assertTrue(existingBytes.contentEquals(receiptsFile.readBytes()), "unreadable .receipts was overwritten")
    }

    @Test
    fun `recordBaseToken without fileKey distinguishes equal-length same-mtime rewrites`() {
        val sample = File(filesDir, "base-token.synced")
        sample.writeText("v1-aaaa")
        assertTrue(sample.setLastModified(DEVICE_TIME))
        val first = recordBaseToken(sample, allowFileKey = false)

        sample.writeText("v1-bbbb")
        assertTrue(sample.setLastModified(DEVICE_TIME))
        val second = recordBaseToken(sample, allowFileKey = false)

        assertNotNull(first)
        assertNotNull(second)
        assertTrue(first != second, "fallback base token must change when content changes at equal size and mtime")
    }
}
