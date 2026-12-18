package com.vscodroid.util

import android.content.ContentResolver
import android.net.Uri
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import com.vscodroid.webview.DocumentMeasure
import java.io.IOException

/**
 * Returns the effective filesystem fragment size from `statvfs`, falling back to [bsize] when
 * [frsize] is zero or negative (as reported by some virtual/FUSE filesystems).
 */
internal fun effectiveFragmentSize(frsize: Long, bsize: Long): Long = if (frsize > 0L) frsize else bsize

/**
 * Pure measurement projection from stat/statvfs fields, returning null fields when inputs are
 * non-regular, absent, negative, or overflow 64-bit signed integers.
 */
internal fun documentMeasure(
    regular: Boolean,
    size: Long,
    blocks: Long,
    fsBlocks: Long,
    fsAvailable: Long,
    fsFragment: Long,
): DocumentMeasure {
    if (!regular) return DocumentMeasure(length = null)
    val occupied = if (blocks >= 0L) {
        try {
            Math.multiplyExact(blocks, 512L)
        } catch (_: ArithmeticException) {
            null
        }
    } else {
        null
    }
    val free = if (fsBlocks > 0L && fsAvailable >= 0L && fsFragment > 0L) {
        try {
            Math.multiplyExact(fsAvailable, fsFragment)
        } catch (_: ArithmeticException) {
            null
        }
    } else {
        null
    }
    return DocumentMeasure(
        length = size.takeIf { it >= 0L },
        occupied = occupied,
        free = free,
    )
}

/**
 * Measures [uri] through a read-only descriptor before anything opens it for writing, or returns
 * null when the document cannot be opened or stated (including unmocked syscalls on JVM tests).
 */
internal fun measureDocument(resolver: ContentResolver, uri: Uri): DocumentMeasure? {
    return try {
        val pfd = resolver.openFileDescriptor(uri, "r") ?: return null
        pfd.use {
            val fd = it.fileDescriptor
            val stat = Os.fstat(fd)
            if (!OsConstants.S_ISREG(stat.st_mode)) return DocumentMeasure(length = null)
            val vfs = try {
                Os.fstatvfs(fd)
            } catch (_: ErrnoException) {
                null
            }
            documentMeasure(
                regular = true,
                size = stat.st_size,
                blocks = stat.st_blocks,
                fsBlocks = vfs?.f_blocks ?: 0L,
                fsAvailable = vfs?.f_bavail ?: 0L,
                fsFragment = vfs?.let { statvfs -> effectiveFragmentSize(statvfs.f_frsize, statvfs.f_bsize) } ?: 0L,
            )
        }
    } catch (_: IOException) {
        null
    } catch (_: ErrnoException) {
        null
    } catch (_: SecurityException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    } catch (_: UnsupportedOperationException) {
        null
    } catch (e: Exception) {
        if (e.message?.contains("not mocked") != true) {
            runCatching {
                Logger.w("DocumentRoom", "Unexpected failure measuring document: ${e.javaClass.simpleName}")
            }
        }
        null
    }
}

/**
 * Returns how many bytes [needed] exceeds the available room (filesystem free bytes plus the
 * document's reclaimable occupied blocks, capped at its length), or null when [needed] fits or
 * room cannot be measured.
 */
internal fun roomShortfall(measure: DocumentMeasure?, needed: Long): Long? {
    if (measure == null || measure.free == null || measure.free < 0L) return null
    val free = measure.free
    val credit = minOf(measure.occupied ?: 0L, measure.length ?: 0L).coerceAtLeast(0L)
    val room = if (credit > Long.MAX_VALUE - free) Long.MAX_VALUE else free + credit
    return if (needed > room) needed - room else null
}
