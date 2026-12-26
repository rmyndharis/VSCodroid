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
import java.io.RandomAccessFile

/**
 * A device folder whose notes came back damaged, as a phone that lost power can leave a file it had not written out yet:
 * with its length and NUL bytes where its text was.
 *
 * A name holding a NUL is one no path can be made of. Met in one of these notes it ended the open, and every later one
 * the same way, since the notes are written again only by an open that gets that far.
 */
class SafDamagedNotesTest {

    @TempDir
    lateinit var root: File

    private lateinit var mirror: File
    private lateinit var device: SafVirtualDevice
    private lateinit var engine: SafSyncEngine

    @BeforeEach
    fun setUp() {
        mirror = File(root, "0123456789ab").apply { mkdirs() }
        device = SafVirtualDevice()
        device.addFile("notes.md", "NOTES")
        device.addFile("docs/guide.md", "GUIDE")
        device.addFile("docs/deep/more.md", "MORE")
        open()
    }

    @AfterEach
    fun tearDown() = unmockkAll()

    private val files get() = File(root, "files").apply { mkdirs() }

    /** Opens the folder in an engine of its own, as the app does when it starts, and sends what the open found. */
    private fun open() {
        engine = device.install(files)
        engine.directoryWatchFactory = { _, _ ->
            object : OpenWatch {
                override fun start() = Unit
                override fun stop() = Unit
            }
        }
        runBlocking { engine.initialSync(device.treeUri, mirror, recordChanges = true) { _, _ -> } }
        engine.isWatching = true
        engine.replayChangesDuringOpen(checkNotNull(engine.takeChangesDuringOpen(mirror)), mirror, device.treeUri)
        engine.runWriteBackLoop { false }
    }

    /** Fills [length] bytes of [file] from [from] with NULs, in place, so its size and what vouches for it stay. */
    private fun zero(file: File, from: Int = 0, length: Int = file.length().toInt() - from) {
        assertTrue(file.length() >= from + length && length > 0, "setup: ${file.name} holds ${file.length()} bytes")
        val time = file.lastModified()
        RandomAccessFile(file, "rw").use { it.seek(from.toLong()); it.write(ByteArray(length)) }
        file.setLastModified(time)
    }

    /** One byte inside [name] as [file] spells it. */
    private fun zeroIn(file: File, name: String) {
        val at = file.readText().indexOf(name)
        assertTrue(at >= 0, "setup: ${file.name} does not name $name")
        zero(file, at + 1, 1)
    }

    /** The next two opens work, an edit made meanwhile reaches the device, and nothing the device holds is lost. */
    private fun opensAsBefore(gone: Set<String> = emptySet()) {
        File(mirror, "notes.md").apply { writeText("NOTES, edited"); setLastModified(System.currentTimeMillis() + 60_000) }
        open()
        assertEquals("NOTES, edited", device.text("notes.md"), "the edit did not reach the device")
        device.addFile("docs/new.md", "NEW")
        open()
        assertEquals("NEW", File(mirror, "docs/new.md").readText(), "what the device got since is not in the folder")
        for ((path, text) in mapOf("docs/guide.md" to "GUIDE", "docs/deep/more.md" to "MORE")) {
            if (path in gone) continue
            assertEquals(text, device.text(path), "$path left the device")
            assertEquals(text, File(mirror, path).readText(), "$path left the app")
        }
    }

    @Test
    fun `a list of the device's folders that came back as NULs`() {
        zero(File(mirror.path + SafSyncEngine.SORTED_RECORD_SUFFIX))
        opensAsBefore()
    }

    @Test
    fun `a list of the device's folders whose first bytes came back as NULs`() {
        zero(File(mirror.path + SafSyncEngine.SORTED_RECORD_SUFFIX), length = 4)
        opensAsBefore()
    }

    @Test
    fun `a record that names a folder with a NUL in its name`() {
        zeroIn(File(mirror.path + SafSyncEngine.SYNCED_RECORD_SUFFIX), "docs/guide.md")
        opensAsBefore()
    }

    @Test
    fun `a receipt that names a folder with a NUL in its name`() {
        val saved = File(mirror, "docs/guide.md").apply { writeText("GUIDE 2"); setLastModified(System.currentTimeMillis() + 5_000) }
        engine.handleMirrorEvent(FileObserver.MODIFY, saved, mirror, device.treeUri)
        engine.runWriteBackLoop { false }
        assertEquals("GUIDE 2", device.text("docs/guide.md"), "setup: the save did not reach the device")
        zeroIn(File(mirror.path + RECEIPTS_RECORD_SUFFIX), "docs/guide.md")
        opensAsBefore(gone = setOf("docs/guide.md"))
        assertEquals("GUIDE 2", device.text("docs/guide.md"))
    }

    @Test
    fun `a removal still to be sent whose name holds a NUL`() {
        val gone = File(mirror, "docs/guide.md")
        assertTrue(gone.delete())
        engine.noteDeletePending(gone, false, null)
        zeroIn(File(files, SafSyncEngine.DELETES_PENDING_FILE), "guide.md")
        opensAsBefore()
        assertFalse(File(files, SafSyncEngine.DELETES_PENDING_FILE).exists(), "the removal of a name no file can have is kept")
    }
}
