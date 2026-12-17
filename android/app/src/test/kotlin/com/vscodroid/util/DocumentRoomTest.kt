package com.vscodroid.util

import com.vscodroid.webview.DocumentMeasure
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class DocumentRoomTest {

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
}
