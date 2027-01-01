package com.vscodroid.storage

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.UUID

/**
 * The packaged library, called as the app calls it. Only a device can show what the calls rest on: that the app can
 * load it and find its functions, that the kernel lets an app make them, and that the directory identity java.nio
 * prints is the one the library reads back.
 */
@RunWith(AndroidJUnit4::class)
class ExclusiveMoveOnDeviceTest {
    private lateinit var directory: File

    @Before
    fun setup() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        directory = File(context.cacheDir, "move-" + UUID.randomUUID().toString().take(12))
        check(directory.mkdir())
    }

    @After
    fun cleanup() {
        directory.deleteRecursively()
    }

    private fun entry(name: String, within: File = directory, identityOf: File = within) = ExclusiveMove.Entry(
        within, Files.readAttributes(identityOf.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS).fileKey(), name,
    )

    @Test
    fun aTakenNameIsRefusedAndNothingIsReplaced() {
        File(directory, "copy").writeText("the copy")
        File(directory, "taken").writeText("made meanwhile")

        assertEquals(ExclusiveMove.Outcome.TAKEN, ExclusiveMove.move(entry("copy"), entry("taken")))

        assertEquals("the copy", File(directory, "copy").readText())
        assertEquals("made meanwhile", File(directory, "taken").readText())
    }

    /** The name is one a string in the encoding the virtual machine uses for its own would spell in other bytes. */
    @Test
    fun aFreeNameInAnotherDirectoryTakesTheEntry() {
        File(directory, "copy \uD83D\uDE00.txt").writeText("the copy")
        val other = File(directory, "catatan \uD83D\uDCC1").apply { check(mkdir()) }

        assertEquals(
            ExclusiveMove.Outcome.MOVED,
            ExclusiveMove.move(entry("copy \uD83D\uDE00.txt"), entry("free \uD83D\uDE00.txt", within = other)),
        )

        assertEquals(listOf(other.name), directory.list()!!.toList())
        assertEquals("the copy", File(other, "free \uD83D\uDE00.txt").readText())
    }

    @Test
    fun aDirectoryIsMovedAndRefusedTheSameWay() {
        File(directory, "folder").mkdir()
        File(directory, "folder/inside").writeText("kept")
        File(directory, "other").mkdir()

        assertEquals(ExclusiveMove.Outcome.TAKEN, ExclusiveMove.move(entry("folder"), entry("other")))
        assertEquals(ExclusiveMove.Outcome.MOVED, ExclusiveMove.move(entry("folder"), entry("moved")))

        assertEquals("kept", File(directory, "moved/inside").readText())
    }

    @Test
    fun aPathThatLeadsToAnotherDirectoryMovesNothing() {
        File(directory, "copy").writeText("the copy")
        val other = File(directory, "elsewhere").apply { mkdir() }

        assertEquals(ExclusiveMove.Outcome.UNAVAILABLE, ExclusiveMove.move(entry("copy", identityOf = other), entry("free")))
        assertEquals(ExclusiveMove.Outcome.UNAVAILABLE, ExclusiveMove.move(entry("copy"), entry("free", identityOf = other)))

        assertEquals("the copy", File(directory, "copy").readText())
        assertFalse(File(directory, "free").exists())
    }

    @Test
    fun aMissingEntryIsNotReportedAsATakenName() {
        File(directory, "taken").writeText("made meanwhile")

        assertEquals(ExclusiveMove.Outcome.UNAVAILABLE, ExclusiveMove.move(entry("gone"), entry("taken")))
        assertEquals(ExclusiveMove.Outcome.UNAVAILABLE, ExclusiveMove.move(entry("gone"), entry("free")))

        assertEquals("made meanwhile", File(directory, "taken").readText())
    }

    @Test
    fun aFileOpenForWritingIsToldFromOneThatIsNot() {
        val file = File(directory, "file").apply { writeText("text") }
        assertEquals(false, ExclusiveMove.openForWriting(entry("file")))
        FileInputStream(file).use { assertEquals("a reader counted", false, ExclusiveMove.openForWriting(entry("file"))) }
        FileOutputStream(file, true).use {
            assertTrue(file.renameTo(File(directory, "renamed")))
            assertEquals("a rename hid the writer", true, ExclusiveMove.openForWriting(entry("renamed")))
        }
        assertEquals(false, ExclusiveMove.openForWriting(entry("renamed")))
        assertNull(ExclusiveMove.openForWriting(entry("gone")))
    }

    /** A program of the app's own, such as one a terminal runs, and a file it has mapped rather than open. */
    @Test
    fun aWriterInAnotherProcessAndAMappedFileCount() {
        val file = File(directory, "file").apply { writeText("text") }
        val writer = ProcessBuilder("/system/bin/sh", "-c", "exec 3>>file; echo open; read line").directory(directory).start()
        try {
            assertEquals("open", writer.inputStream.bufferedReader().readLine())
            assertEquals(true, ExclusiveMove.openForWriting(entry("file")))
        } finally {
            writer.outputStream.close()
            writer.waitFor()
        }
        assertEquals(false, ExclusiveMove.openForWriting(entry("file")))

        val mapped = RandomAccessFile(file, "rw").use { it.channel.map(FileChannel.MapMode.READ_WRITE, 0, 4) }
        assertEquals(true, ExclusiveMove.openForWriting(entry("file")))
        assertEquals('t'.code.toByte(), mapped.get(0))
    }

    /**
     * What an open asks for each file it puts in place. As a program started for each, at about 65 ms, a reopen with
     * 200 changed files took 30 s.
     */
    @Test
    fun aThousandFilesCostNoTimeAnyoneNotices() {
        File(directory, "a").writeText("the copy")

        val started = System.nanoTime()
        repeat(500) {
            assertEquals(ExclusiveMove.Outcome.MOVED, ExclusiveMove.move(entry("a"), entry("b")))
            assertEquals(false, ExclusiveMove.openForWriting(entry("b")))
            assertEquals(ExclusiveMove.Outcome.MOVED, ExclusiveMove.move(entry("b"), entry("a")))
            assertEquals(false, ExclusiveMove.openForWriting(entry("a")))
        }
        val elapsed = (System.nanoTime() - started) / 1_000_000

        assertTrue("a thousand moves and looks took $elapsed ms", elapsed < 2_000)
    }
}
