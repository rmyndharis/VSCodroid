package com.vscodroid.storage

import android.system.Os
import android.system.OsConstants
import java.io.File
import java.security.SecureRandom

/**
 * A mark a mirror folder carries in the filesystem itself, so that the folder can be told from another that was given
 * the same number. `/data` hands the number of a removed folder to the next one made, so a folder that only its number
 * names has no proof of being the one a name was recorded for. A tag is a random value and the number of the folder it
 * was written on: it stays with the folder through every rename, whichever folder holds it, and is on no folder made
 * after it, however the number is used again. A copy that keeps extended attributes carries the value to another number
 * and so reads as no tag.
 *
 * Every answer of "none" is safe: what was concluded without a tag is concluded without it.
 */
internal interface FolderTags {
    /** The tag of the folder [dir], or empty where it has none, is not a folder of its own (a link) or cannot be read. */
    fun read(dir: File): String

    /** The tag of the folder [dir], given one where it has none; empty where [dir] is not a folder of its own or the filesystem will not hold one. */
    fun ensure(dir: File): String
}

/**
 * The tags as a user extended attribute of the folder, which the app's own storage holds on every release the app runs
 * on (measured on Android 10 and 16) and a shared-storage mount may not: there a write fails and the folder has no tag.
 */
internal object ExtendedAttributeFolderTags : FolderTags {
    private const val ATTRIBUTE = "user.vscodroid.folder"
    private const val NONCE_BYTES = 16
    private val random = SecureRandom()
    private val lock = Any()

    override fun read(dir: File): String = try {
        val stat = Os.lstat(dir.path)
        if (OsConstants.S_ISDIR(stat.st_mode)) validated(String(Os.getxattr(dir.path, ATTRIBUTE), Charsets.US_ASCII), stat.st_ino) else ""
    } catch (_: Exception) {
        ""
    }

    override fun ensure(dir: File): String = synchronized(lock) {
        read(dir).ifEmpty {
            try {
                val stat = Os.lstat(dir.path)
                if (!OsConstants.S_ISDIR(stat.st_mode)) return ""
                val nonce = ByteArray(NONCE_BYTES).also(random::nextBytes).joinToString("") { "%02x".format(it) }
                "$nonce:${stat.st_ino}".also { Os.setxattr(dir.path, ATTRIBUTE, it.toByteArray(Charsets.US_ASCII), 0) }
            } catch (_: Exception) {
                ""
            }
        }
    }

    private val shape = Regex("[0-9a-f]{${NONCE_BYTES * 2}}:([0-9]+)")

    /** [value] where it is a nonce followed by [number], the number of the folder it is read from. */
    private fun validated(value: String, number: Long): String =
        if (shape.matchEntire(value)?.groupValues?.get(1) == number.toString()) value else ""
}
