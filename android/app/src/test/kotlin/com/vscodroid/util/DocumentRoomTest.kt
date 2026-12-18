package com.vscodroid.util

import android.content.ContentResolver
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import android.system.StructStatVfs
import com.vscodroid.webview.DocumentMeasure
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import io.mockk.verify
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.io.FileDescriptor
import java.io.IOException

class DocumentRoomTest {

    @AfterEach
    fun tearDown() = unmockkAll()

    private fun structStat(mode: Int, size: Long, blocks: Long): StructStat =
        mockk<StructStat>(relaxed = true).apply {
            StructStat::class.java.getField("st_mode").apply { isAccessible = true }.setInt(this, mode)
            StructStat::class.java.getField("st_size").apply { isAccessible = true }.setLong(this, size)
            StructStat::class.java.getField("st_blocks").apply { isAccessible = true }.setLong(this, blocks)
        }

    private fun structStatVfs(blocks: Long, available: Long, frsize: Long, bsize: Long): StructStatVfs =
        mockk<StructStatVfs>(relaxed = true).apply {
            StructStatVfs::class.java.getField("f_blocks").apply { isAccessible = true }.setLong(this, blocks)
            StructStatVfs::class.java.getField("f_bavail").apply { isAccessible = true }.setLong(this, available)
            StructStatVfs::class.java.getField("f_frsize").apply { isAccessible = true }.setLong(this, frsize)
            StructStatVfs::class.java.getField("f_bsize").apply { isAccessible = true }.setLong(this, bsize)
        }

    @Test
    fun `a document that is not a regular file has no length`() {
        val measured = documentMeasure(
            regular = false,
            size = 123L,
            blocks = 8L,
            fsBlocks = 1000L,
            fsAvailable = 500L,
            fsFragment = 4096L,
        )

        assertNull(measured.length)
        assertNull(measured.occupied)
        assertNull(measured.free)
    }

    @Test
    fun `a regular file reports its length, its 512-byte blocks and the room an app may use`() {
        val measured = documentMeasure(
            regular = true,
            size = 1024L,
            blocks = 8L,
            fsBlocks = 1000L,
            fsAvailable = 250L,
            fsFragment = 4096L,
        )

        assertEquals(1024L, measured.length)
        assertEquals(8L * 512L, measured.occupied)
        assertEquals(250L * 4096L, measured.free)
    }

    @Test
    fun `a file system with no blocks says nothing about room`() {
        val measured = documentMeasure(
            regular = true,
            size = 1024L,
            blocks = 8L,
            fsBlocks = 0L,
            fsAvailable = 0L,
            fsFragment = 4096L,
        )

        assertEquals(1024L, measured.length)
        assertEquals(8L * 512L, measured.occupied)
        assertNull(measured.free)
    }

    @Test
    fun `room short by N bytes is reported as N`() {
        val measured = DocumentMeasure(length = 10_000L, occupied = 4096L, free = 1000L)

        // Room = free (1000) + min(occupied=4096, length=10000) = 5096. Needed 5500 -> short by 404.
        assertEquals(404L, roomShortfall(measured, needed = 5500L))
        assertNull(roomShortfall(measured, needed = 5096L))
    }

    @Test
    fun `a document that cannot be measured is never short`() {
        assertNull(roomShortfall(null, needed = 1_000_000L))
        assertNull(roomShortfall(DocumentMeasure(length = 10L, occupied = 512L, free = null), needed = 1_000_000L))
    }

    @Test
    fun `effectiveFragmentSize falls back to f_bsize when f_frsize is zero or negative`() {
        assertEquals(4096L, effectiveFragmentSize(0L, 4096L))
        assertEquals(4096L, effectiveFragmentSize(-1L, 4096L))
        assertEquals(512L, effectiveFragmentSize(512L, 4096L))
    }

    @Test
    fun `a file system with zero fragment size reports no room rather than zero bytes free`() {
        val measured = documentMeasure(
            regular = true,
            size = 1024L,
            blocks = 8L,
            fsBlocks = 1000L,
            fsAvailable = 250L,
            fsFragment = 0L,
        )

        assertEquals(1024L, measured.length)
        assertEquals(8L * 512L, measured.occupied)
        assertNull(measured.free)
    }

    @Test
    fun `measureDocument falls back to f_bsize when f_frsize is zero and short-circuits non-regular files`() {
        val resolver = mockk<ContentResolver>()
        val uri = mockk<Uri>()
        val fd = FileDescriptor()
        val pfd = mockk<ParcelFileDescriptor>(relaxed = true) {
            every { fileDescriptor } returns fd
        }
        every { resolver.openFileDescriptor(uri, "r") } returns pfd

        mockkStatic(Os::class)
        mockkStatic(OsConstants::class)
        every { OsConstants.S_ISREG(1) } returns true
        every { OsConstants.S_ISREG(2) } returns false
        every { Os.fstat(fd) } returns structStat(mode = 1, size = 1024L, blocks = 8L)
        every { Os.fstatvfs(fd) } returns structStatVfs(
            blocks = 1000L,
            available = 250L,
            frsize = 0L,
            bsize = 4096L,
        )

        val measured = measureDocument(resolver, uri)
        assertNotNull(measured)
        assertEquals(1024L, measured!!.length)
        assertEquals(8L * 512L, measured.occupied)
        assertEquals(250L * 4096L, measured.free)

        every { Os.fstat(fd) } returns structStat(mode = 2, size = 123L, blocks = 8L)
        val nonRegular = measureDocument(resolver, uri)
        assertNotNull(nonRegular)
        assertNull(nonRegular!!.length)
        assertNull(nonRegular.occupied)
        assertNull(nonRegular.free)
        verify(exactly = 1) { Os.fstatvfs(fd) }
    }

    @Test
    fun `measureDocument returns null without throwing on unexpected exceptions when Log is unmocked`() {
        val resolver = mockk<ContentResolver>()
        val uri = mockk<Uri>()
        every { resolver.openFileDescriptor(uri, "r") } throws IllegalStateException("provider bug")

        assertNull(measureDocument(resolver, uri))
    }

    @Test
    fun `measureDocument returns null on expected provider and syscall exceptions`() {
        val resolver = mockk<ContentResolver>()
        val uri = mockk<Uri>()

        every { resolver.openFileDescriptor(uri, "r") } throws IOException("closed")
        assertNull(measureDocument(resolver, uri))

        every { resolver.openFileDescriptor(uri, "r") } throws SecurityException("revoked")
        assertNull(measureDocument(resolver, uri))

        every { resolver.openFileDescriptor(uri, "r") } throws ErrnoException("open", 13)
        assertNull(measureDocument(resolver, uri))
    }

    @Test
    fun `documentMeasure and effectiveFragmentSize handle zero block sizes and multiplication overflow`() {
        assertEquals(0L, effectiveFragmentSize(0L, 0L))
        assertEquals(0L, effectiveFragmentSize(-4L, 0L))

        val zeroBsize = documentMeasure(
            regular = true,
            size = 1024L,
            blocks = 8L,
            fsBlocks = 1000L,
            fsAvailable = 250L,
            fsFragment = effectiveFragmentSize(0L, 0L),
        )
        assertNull(zeroBsize.free)

        val zeroBlocks = documentMeasure(
            regular = true,
            size = 1024L,
            blocks = 8L,
            fsBlocks = 0L,
            fsAvailable = 250L,
            fsFragment = 4096L,
        )
        assertNull(zeroBlocks.free)

        val overflow = documentMeasure(
            regular = true,
            size = 1024L,
            blocks = Long.MAX_VALUE,
            fsBlocks = 1000L,
            fsAvailable = Long.MAX_VALUE,
            fsFragment = 4096L,
        )
        assertEquals(1024L, overflow.length)
        assertNull(overflow.occupied)
        assertNull(overflow.free)
    }
}
