package com.vscodroid.setup

import com.vscodroid.util.Logger
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.OpenOption
import java.nio.file.Path

/**
 * What `writeAtomically(durable = true)` does that the plain call does not, and what it still does not.
 *
 * A rename is atomic against a kill and nothing else. After a power cut the rename can have reached the disk
 * while the bytes of the file it moved did not, and on f2fs the file then comes back with its length and NUL
 * bytes where its text was: the shape [isLeftBlank] knows. The cure is the old one, and the order is the whole
 * of it: force the temporary file, then rename, then force the directory that holds the new name. What cannot
 * be measured on a JVM is the power cut itself, so what is pinned here is the order the forces happen in, seen
 * from outside as the opens of the files they are made through, and what a failed force does to the write.
 */
class WriteAtomicallyDurabilityTest {

    @TempDir
    lateinit var dir: File

    /** What each force saw when it was made: the file kind, and what [dest] and the temporary file held. */
    private val forces = mutableListOf<String>()

    private lateinit var dest: File

    @BeforeEach
    fun setUp() {
        mockkObject(Logger)
        every { Logger.d(any(), any()) } just Runs
        every { Logger.i(any(), any()) } just Runs
        every { Logger.w(any(), any()) } just Runs
        every { Logger.w(any(), any(), any()) } just Runs
        every { Logger.e(any(), any(), any()) } just Runs
        dest = File(dir, "record.json").apply { writeText("old") }
    }

    @AfterEach
    fun tearDown() = unmockkAll()

    private fun isTemporary(path: Path) = path.fileName.toString().let { it.startsWith(".vscodroid-") && it.endsWith(".tmp~") }

    /** Watches every force and lets it happen. */
    private fun watchForces() {
        mockkStatic(FileChannel::class)
        every { FileChannel.open(any<Path>(), *anyVararg<OpenOption>()) } answers {
            val path = firstArg<Path>()
            forces += if (Files.isDirectory(path)) {
                "directory(dest=${dest.readText()})"
            } else {
                "file(dest=${dest.readText()}, written=${path.toFile().readText()})"
            }
            callOriginal()
        }
    }

    private fun leftovers() = dir.listFiles().orEmpty().filter { it.name.endsWith(".tmp~") }

    @Test
    fun `the file is forced before the rename and the directory after it`() {
        watchForces()

        assertTrue(writeAtomically(dest, durable = true) { it.write("new".toByteArray()) })

        assertEquals(
            listOf("file(dest=old, written=new)", "directory(dest=new)"), forces,
            "the bytes must be on the medium before the rename, and the rename before the directory is forced",
        )
        assertEquals("new", dest.readText())
        assertTrue(leftovers().isEmpty())
    }

    /** The extraction makes some 23,000 writes: none of them is made to wait for the medium. */
    @Test
    fun `a plain write forces nothing`() {
        watchForces()

        assertTrue(writeAtomically(dest) { it.write("new".toByteArray()) })

        assertEquals(emptyList<String>(), forces)
    }

    /** What a person owns is written through the link they may keep it behind, and nothing here could make it again. */
    @Test
    fun `a file a person owns is forced without being asked`() {
        watchForces()

        assertTrue(writeAtomically(dest, throughLink = true) { it.write("new".toByteArray()) })

        assertEquals(listOf("file(dest=old, written=new)", "directory(dest=new)"), forces)
    }

    /**
     * A file that could not be forced must not be put in the place of a good one: the write fails as any
     * failed write does, and the destination keeps what it held.
     */
    @Test
    fun `a file that cannot be forced fails the write and leaves the destination alone`() {
        mockkStatic(FileChannel::class)
        every { FileChannel.open(match<Path> { isTemporary(it) }, *anyVararg<OpenOption>()) } throws IOException("Input/output error")
        var why: String? = null

        assertFalse(writeAtomically(dest, { why = it }, durable = true) { it.write("new".toByteArray()) })

        assertEquals("old", dest.readText(), "an unflushed file replaced a good one")
        assertEquals("Input/output error", why)
        assertTrue(leftovers().isEmpty(), "the temporary file was left behind")
    }

    /** The same, when the platform refuses the open itself instead of failing it: still a failed write, never a throw. */
    @Test
    fun `a platform that refuses the force fails the write the way a failed force does`() {
        mockkStatic(FileChannel::class)
        every { FileChannel.open(match<Path> { isTemporary(it) }, *anyVararg<OpenOption>()) } throws UnsupportedOperationException("not here")

        assertFalse(writeAtomically(dest, durable = true) { it.write("new".toByteArray()) })

        assertEquals("old", dest.readText())
        assertTrue(leftovers().isEmpty())
    }

    /** The data is in place by then; losing the durability of the rename is not worth losing the write. */
    @Test
    fun `a directory that cannot be forced does not fail the write`() {
        mockkStatic(FileChannel::class)
        every { FileChannel.open(match<Path> { !isTemporary(it) }, *anyVararg<OpenOption>()) } throws IOException("Invalid argument")

        assertTrue(writeAtomically(dest, durable = true) { it.write("new".toByteArray()) })

        assertEquals("new", dest.readText())
    }

    /** Through a link, the file it names is the one forced and renamed, and the link is still a link. */
    @Test
    fun `through a link the file it names is the one forced`() {
        val real = File(dir, "dotfiles/record.json").apply { parentFile.mkdirs(); writeText("old") }
        val link = File(dir, "link.json")
        Files.createSymbolicLink(link.toPath(), real.toPath())
        dest = real
        watchForces()

        assertTrue(writeAtomically(link, throughLink = true, durable = true) { it.write("new".toByteArray()) })

        assertEquals(listOf("file(dest=old, written=new)", "directory(dest=new)"), forces)
        assertTrue(Files.isSymbolicLink(link.toPath()))
        assertEquals("new", real.readText())
    }

    /** Without the mock: the real forces run on this host's filesystem and meet no trouble. */
    @Test
    fun `the real forces work on a file and on a directory`() {
        forceToMedia(dest)
        forceDirectoryToMedia(dir)
        forceDirectoryToMedia(File(dir, "not-there"))
        forceDirectoryToMedia(null)

        assertThrows(IOException::class.java) { forceToMedia(File(dir, "not-there")) }
        assertTrue(writeAtomically(dest, durable = true) { it.write("new".toByteArray()) })
        assertEquals("new", dest.readText())
    }
}
