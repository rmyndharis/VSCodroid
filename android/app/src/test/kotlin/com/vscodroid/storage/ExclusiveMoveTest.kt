package com.vscodroid.storage

import com.vscodroid.util.Logger
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockkObject
import io.mockk.unmockkAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.lang.reflect.Modifier
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes

/**
 * What [ExclusiveMove] gives its library, and what it answers without it: the library itself makes Linux system calls
 * and is tried by `scripts/test-move-noreplace.py` and, as packaged, by `ExclusiveMoveOnDeviceTest`.
 */
class ExclusiveMoveTest {
    @TempDir lateinit var directory: File

    @BeforeEach
    fun quietLog() {
        mockkObject(Logger)
        every { Logger.w(any(), any(), any()) } just Runs
    }

    @AfterEach
    fun cleanup() = unmockkAll()

    private fun entry(name: String, key: Any = Files.readAttributes(
        directory.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS,
    ).fileKey()) = ExclusiveMove.Entry(directory, key, name)

    @Test
    fun `an entry is given by its directory's path, device and inode, and its name`() {
        val entry = entry("free name.txt")

        assertEquals("${directory.path}\u0000free name.txt\u0000", entry.names)
        val device = Files.getAttribute(directory.toPath(), "unix:dev") as Long
        val inode = Files.getAttribute(directory.toPath(), "unix:ino") as Long
        assertEquals(device to inode, entry.identity)
        assertNull(entry("free name.txt", key = "not a file key").identity)
    }

    @Test
    fun `without the library nothing moves and nothing is said of writers`() {
        File(directory, "copy").writeText("the copy")

        assertEquals(ExclusiveMove.Outcome.UNAVAILABLE, ExclusiveMove.move(entry("copy"), entry("free")))
        assertNull(ExclusiveMove.openForWriting(entry("copy")))

        assertEquals(listOf("copy"), directory.list()!!.toList())
    }

    /** A call the library does not have under this class's name ends the app at the first file an open copies in. */
    @Test
    fun `the library has every call made of it`() {
        val calls = ExclusiveMove::class.java.declaredMethods.filter { Modifier.isNative(it.modifiers) }.map { it.name }
        val source = File("../../scripts/move-noreplace.c").readText()

        assertEquals(listOf("hasWriter", "moveNoReplace"), calls.sorted())
        for (call in calls) {
            assertTrue("JNICALL Java_com_vscodroid_storage_ExclusiveMove_$call(" in source, "the library has no $call")
        }
    }
}
