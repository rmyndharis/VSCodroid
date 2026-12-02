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
 * `.venv` is left alone as `venv` is, and a copy an earlier build made of one is not taken apart.
 *
 * `python3 -m venv .venv` is the name the user guide gives, and uv and the Python extension use it. A virtual
 * environment is thousands of files in hundreds of directories: they spend the watch cap, and every `pip install` wrote them
 * to the device. But skipping the name turns every row an earlier build recorded under it into a document the
 * device "no longer lists", and the open removed the mirror copy of each one that was unchanged, which dismantled the
 * environment a person had built. Those rows are carried as they stand.
 */
class SafVenvSkipTest {

    @TempDir
    lateinit var root: File

    private lateinit var mirror: File
    private val device = SafVirtualDevice()
    private lateinit var engine: SafSyncEngine
    private val kept = mutableListOf<Pair<String, Boolean>>()

    private val record: File get() = File(mirror.path + SafSyncEngine.SYNCED_RECORD_SUFFIX)

    @BeforeEach
    fun setUp() {
        mirror = File(root, "0123456789ab").apply { mkdirs() }
        engine = device.install(File(root, "files").apply { mkdirs() })
        engine.onKeptOnDevice = { file, isDirectory, _ -> kept += file.name to isDirectory }
    }

    @AfterEach
    fun tearDown() {
        engine.shutdown()
        record.delete()
        File(mirror.path + SafSyncEngine.SORTED_RECORD_SUFFIX).delete()
        unmockkAll()
    }

    private fun open() = runBlocking { engine.initialSync(device.treeUri, mirror) { _, _ -> } }

    @Test
    fun `the name is skipped as a directory and a file of that name is not`() {
        assertTrue(SafSyncEngine.shouldSkip(".venv", isDir = true))
        assertFalse(SafSyncEngine.shouldSkip(".venv", isDir = false))
        assertFalse(SafSyncEngine.shouldWriteBack(".venv/lib/python3.14/site-packages/pip/__init__.py", isDirectory = false))
        assertTrue(SafSyncEngine.shouldWriteBack(".venv", isDirectory = false))
        assertTrue(SafSyncEngine.isUnderSkippedDirectory(".venv/pyvenv.cfg"))
        assertFalse(SafSyncEngine.isUnderSkippedDirectory("src/.venv"))
    }

    @Test
    fun `a device folder's virtual environment is not copied into the mirror`() {
        device.addFile(".venv/lib/site.py", "SITE")
        device.addFile(".venv/pyvenv.cfg", "home = /somewhere")
        device.addFile("main.py", "print()")

        open()

        assertEquals("print()", File(mirror, "main.py").readText())
        assertFalse(File(mirror, ".venv").exists(), "a virtual environment was read in from the device folder")
        assertFalse(record.readText().contains(".venv"), "the record names files under a directory that is skipped")
    }

    @Test
    fun `a virtual environment an earlier build copied in survives the open, with its rows`() {
        // What an earlier build leaves: the device's .venv copied into the mirror, and a row for each copy.
        device.addFile(".venv/lib/site.py", "SITE")
        device.addFile(".venv/pyvenv.cfg", "home = /somewhere")
        device.addFile("main.py", "print()")
        val digest = ByteArray(32) { 3 }
        val earlier = listOf(".venv/lib/site.py" to "SITE", ".venv/pyvenv.cfg" to "home = /somewhere", "main.py" to "print()")
        for ((path, text) in earlier) File(mirror, path).apply { parentFile.mkdirs() }.writeText(text)
        record.writeText(
            (listOf(SafSyncEngine.RECORD_HEADER) + earlier.map { (path, _) ->
                SafSyncEngine.recordLine(engine.identityLine(path, File(mirror, path)), digest)
            }).joinToString("\n"),
        )

        open()

        for ((path, text) in earlier) {
            assertEquals(text, File(mirror, path).takeIf { it.isFile }?.readText(), "the open removed or changed $path")
        }
        assertEquals(
            setOf(".venv/lib/site.py", ".venv/pyvenv.cfg"),
            record.readLines().drop(1).map { it.substringBefore('\t') }.filter { it.startsWith(".venv/") }.toSet(),
            "the rows of the copies under the skipped directory were dropped from the record",
        )
        assertTrue(device.deleteCalls.isEmpty() && device.createCalls.isEmpty(), "the open wrote to the device")
        assertEquals("SITE", device.text(".venv/lib/site.py"))
    }

    @Test
    fun `a folder holding a virtual environment is not deleted from the device`() {
        device.addFile("proj/.venv/lib/site.py", "SITE")
        device.addFile("proj/main.py", "print()")
        open()
        assertTrue(File(mirror, "proj").deleteRecursively())

        engine.handleMirrorEvent(
            FileObserver.DELETE or SafSyncEngine.IN_ISDIR, File(mirror, "proj"), mirror, device.treeUri,
        )
        engine.runWriteBackLoop { false }

        assertTrue(device.exists("proj/.venv/lib/site.py"), "a delete took the device's virtual environment, which was never read in")
        assertEquals(listOf("proj" to true), kept)
    }
}
