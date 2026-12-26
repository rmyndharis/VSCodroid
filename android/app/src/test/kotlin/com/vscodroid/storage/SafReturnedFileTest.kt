package com.vscodroid.storage

import android.os.FileObserver
import io.mockk.unmockkAll
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * What is taken out of the folder and brought back as it was, as `mv docs ~` and later `mv ~/docs .` do.
 *
 * The move away deletes it on the device, and what comes back has the time, the length and the bytes the record still
 * named it by. An open that had to send it took it for a file another app had deleted on the device, and removed the
 * only copy there was.
 */
class SafReturnedFileTest {

    @TempDir
    lateinit var root: File

    private lateinit var mirror: File
    private lateinit var outside: File
    private lateinit var device: SafVirtualDevice
    private lateinit var engine: SafSyncEngine

    @BeforeEach
    fun setUp() {
        mirror = File(root, "0123456789ab").apply { mkdirs() }
        outside = File(root, "outside").apply { mkdirs() }
        device = SafVirtualDevice()
        device.addFile("notes.md", "NOTES")
        device.addFile("docs/guide.md", "GUIDE")
        device.addFile("other.md", "OTHER")
        open()
    }

    @AfterEach
    fun tearDown() = unmockkAll()

    /** Opens the folder in an engine of its own, as the app does when it starts. */
    private fun open() {
        engine = device.install(File(root, "files").apply { mkdirs() })
        engine.directoryWatchFactory = { _, _ ->
            object : OpenWatch {
                override fun start() = Unit
                override fun stop() = Unit
            }
        }
        runBlocking { engine.initialSync(device.treeUri, mirror) { _, _ -> } }
        engine.isWatching = true
    }

    private fun event(type: Int, path: String) {
        engine.handleMirrorEvent(type, File(mirror, path), mirror, device.treeUri)
        engine.runWriteBackLoop { false }
    }

    /** Takes [path] out of the folder, which the app hears and carries out on the device. */
    private fun takeOut(path: String) {
        val file = File(mirror, path)
        val folder = file.isDirectory
        assertTrue(file.renameTo(File(outside, file.name)))
        event(if (folder) FileObserver.DELETE or SafSyncEngine.IN_ISDIR else FileObserver.MOVED_FROM, path)
        assertFalse(device.exists(path), "setup: $path did not leave the device")
    }

    /** The paths the record names. */
    private fun rows() = engine.readSyncedRecord(File(mirror.path + SafSyncEngine.SYNCED_RECORD_SUFFIX))!!
        .drop(1).map { it.substringBefore('\t') }.sorted()

    private fun bringBack(path: String) = assertTrue(File(outside, File(path).name).renameTo(File(mirror, path)))

    @Test
    fun `a file brought back as the app ends is sent by the next open`() {
        takeOut("notes.md")
        bringBack("notes.md")

        open()

        assertEquals("NOTES", File(mirror, "notes.md").takeIf { it.exists() }?.readText(), "the only copy was removed")
        assertEquals("NOTES", device.text("notes.md"))
    }

    @Test
    fun `a file brought back that the device cannot take is kept until it can`() {
        takeOut("notes.md")
        bringBack("notes.md")
        device.refusedCreates = setOf("notes.md")
        event(FileObserver.MOVED_TO, "notes.md")

        open()

        assertEquals("NOTES", File(mirror, "notes.md").takeIf { it.exists() }?.readText(), "the only copy was removed")
        device.refusedCreates = emptySet()
        open()
        assertEquals("NOTES", device.text("notes.md"))
    }

    @Test
    fun `a file saved, taken out and brought back as the app ends is sent by the next open`() {
        File(mirror, "notes.md").writeText("SAVED")
        event(FileObserver.MODIFY, "notes.md")
        assertEquals("SAVED", device.text("notes.md"), "setup: the save did not reach the device")
        takeOut("notes.md")
        bringBack("notes.md")

        open()

        assertEquals("SAVED", File(mirror, "notes.md").takeIf { it.exists() }?.readText(), "the only copy was removed")
        assertEquals("SAVED", device.text("notes.md"))
    }

    @Test
    fun `a folder that left with a save still to be written down is sent by the next open`() {
        val journal = File(mirror.path + RECEIPTS_RECORD_SUFFIX)
        assertTrue(journal.delete() || !journal.exists())
        assertTrue(journal.mkdir(), "setup: the journal could not be blocked")
        File(mirror, "docs/guide.md").writeText("SAVED")
        event(FileObserver.MODIFY, "docs/guide.md")
        takeOut("docs")
        assertTrue(journal.delete())
        File(mirror, "other.md").writeText("WRITES DOWN WHAT WAITS")
        event(FileObserver.MODIFY, "other.md")
        bringBack("docs")

        open()

        assertEquals("SAVED", File(mirror, "docs/guide.md").takeIf { it.exists() }?.readText(), "the only copy was removed")
    }

    @Test
    fun `a file that takes the name of a removed folder does not bring back the rows under it`() {
        takeOut("docs")
        File(mirror, "docs").writeText("A FILE")
        event(FileObserver.CREATE, "docs")
        assertEquals("A FILE", device.text("docs"), "setup: the file did not reach the device")

        assertEquals(listOf("docs", "notes.md", "other.md"), rows())
    }

    @Test
    fun `a folder brought back as the app ends is sent by the next open`() {
        takeOut("docs")
        bringBack("docs")

        open()

        assertEquals("GUIDE", File(mirror, "docs/guide.md").takeIf { it.exists() }?.readText(), "the only copy was removed")
        assertEquals("GUIDE", device.text("docs/guide.md"))
    }

    @Test
    fun `a folder brought back that was gone from the device before it left is sent by the next open`() {
        device.removeElsewhere("docs")
        takeOut("docs")
        bringBack("docs")

        open()

        assertEquals("GUIDE", device.text("docs/guide.md"))
    }

    @Test
    fun `a file renamed and renamed back as the app ends is sent by the next open`() {
        assertTrue(File(mirror, "notes.md").renameTo(File(mirror, "old.md")))
        event(FileObserver.MOVED_FROM, "notes.md")
        event(FileObserver.MOVED_TO, "old.md")
        assertEquals("NOTES", device.text("old.md"), "setup: the rename did not reach the device")
        assertTrue(File(mirror, "old.md").renameTo(File(mirror, "notes.md")))

        open()

        assertEquals("NOTES", File(mirror, "notes.md").takeIf { it.exists() }?.readText(), "the only copy was removed")
        assertEquals("NOTES", device.text("notes.md"))
    }

    @Test
    fun `what is made and saved where a removed folder was follows the device from then on`() {
        takeOut("docs")
        File(mirror, "docs").mkdir()
        event(FileObserver.CREATE or SafSyncEngine.IN_ISDIR, "docs")
        File(mirror, "docs/guide.md").writeText("REWRITTEN")
        event(FileObserver.CREATE, "docs/guide.md")
        assertEquals("REWRITTEN", device.text("docs/guide.md"), "setup: the new file did not reach the device")

        open()
        assertEquals("REWRITTEN", File(mirror, "docs/guide.md").readText())
        device.removeElsewhere("docs/guide.md")
        open()

        assertFalse(File(mirror, "docs/guide.md").exists(), "the save after the removal was not recorded")
    }

    @Test
    fun `copies delivered where a removed folder was keep their rows though both had to wait to be written`() {
        val journal = File(mirror.path + RECEIPTS_RECORD_SUFFIX)
        assertTrue(journal.delete() || !journal.exists())
        assertTrue(journal.mkdir(), "setup: the journal could not be blocked")
        takeOut("docs")
        File(mirror, "docs").mkdir()
        event(FileObserver.CREATE or SafSyncEngine.IN_ISDIR, "docs")
        val made = (1..12).map { "docs/$it.md" }
        for (path in made) {
            File(mirror, path).writeText(path)
            event(FileObserver.CREATE, path)
        }
        assertTrue(journal.delete())

        File(mirror, "other.md").writeText("SAVED")
        event(FileObserver.MODIFY, "other.md")

        assertEquals((made + listOf("notes.md", "other.md")).sorted(), rows())
    }

    @Test
    fun `a removal takes the rows at its path and under it, and no other`() {
        val rows = listOf("docs/a.md\t1\t1", "docs/in/b.md\t1\t1", "docs.md\t1\t1", "docs2/a.md\t1\t1", "a/docs/c.md\t1\t1")

        assertEquals(listOf("docs.md\t1\t1", "docs2/a.md\t1\t1", "a/docs/c.md\t1\t1"), engine.withReceipts(rows, listOf("docs\t-")))
        assertEquals(
            rows - "docs/a.md\t1\t1" + "docs/a.md\t2\t2",
            engine.withReceipts(rows, listOf("docs/a.md\t-", "docs/a.md\t2\t2")),
        )
    }

    @Test
    fun `a file another app deleted on the device still leaves the app`() {
        device.removeElsewhere("notes.md")

        open()

        assertFalse(File(mirror, "notes.md").exists())
        assertFalse(device.exists("notes.md"))
    }

    @Test
    fun `a file another app put back on the device is copied in again`() {
        takeOut("notes.md")
        device.addFile("notes.md", "NOTES")

        open()

        assertEquals("NOTES", File(mirror, "notes.md").takeIf { it.exists() }?.readText())
        assertTrue(device.exists("notes.md"), "the deletion of the earlier file was sent for the one put back")
    }
}
