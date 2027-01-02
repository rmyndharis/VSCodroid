package com.vscodroid.storage

import com.vscodroid.util.Logger
import java.io.File

/**
 * Moves an entry to another name in one step, only while that name is free, and tells whether anything has a
 * file open to write into it.
 *
 * A rename replaces whatever stands at the new name, and a look at the name before it leaves a moment in which an
 * entry made there is lost. The call that refuses a taken name instead, and the one that knows of every open file,
 * are not among those a Kotlin program has, so the app makes them through a library of its own,
 * `libmove-noreplace.so` (`scripts/move-noreplace.c`).
 */
internal object ExclusiveMove {
    private const val TAG = "ExclusiveMove"

    // How java.nio prints the identity of a file on Linux: the device in hexadecimal, the inode
    // in decimal. Read from the text because the type that holds the two numbers is not public.
    private val FILE_KEY = Regex("""\(dev=([0-9a-f]+),ino=(\d+)\)""")

    enum class Outcome {
        /** The entry now stands at the new name. */
        MOVED,

        /** The new name is taken, and nothing moved. */
        TAKEN,

        /** Nothing moved: the library is not in this build, or the kernel or the filesystem refused. */
        UNAVAILABLE,
    }

    /**
     * The entry [name] of a directory the caller holds open, whose file key is [key], with [directory] a path to it.
     * The library opens the path and does nothing in a directory with another identity, so a path swapped under the
     * caller cannot send it elsewhere.
     */
    class Entry(val directory: File, val key: Any, val name: String) {
        /** The device and the inode of the directory, or null where [key] does not give them. */
        internal val identity: Pair<Long, Long>?
            get() = FILE_KEY.matchEntire(key.toString())?.let {
                java.lang.Long.parseUnsignedLong(it.groupValues[1], 16) to java.lang.Long.parseUnsignedLong(it.groupValues[2])
            }

        internal val names: String get() = "${directory.path}\u0000$name\u0000"
    }

    private val loaded: Boolean by lazy {
        try {
            System.loadLibrary("move-noreplace")
            true
        } catch (_: UnsatisfiedLinkError) {
            Logger.w(TAG, "The library is not in this build")
            false
        }
    }

    /** Moves [from] to [to], which can be in another directory of the same filesystem, unless that name is taken. */
    fun move(from: Entry, to: Entry): Outcome {
        val source = from.identity
        val target = to.identity
        if (source == null || target == null || !loaded) return Outcome.UNAVAILABLE
        return when (val answer = moveNoReplace(
            (from.names + to.names).toByteArray(), source.first, source.second, target.first, target.second,
        )) {
            0 -> Outcome.MOVED
            1 -> Outcome.TAKEN
            else -> {
                Logger.w(TAG, "The move was refused with error ${-answer}")
                Outcome.UNAVAILABLE
            }
        }
    }

    /**
     * Whether anything has the file [entry] open for writing or mapped so, in this app or in a program it started;
     * null where that cannot be told. Anything can open the file by its name a moment later, so the answer lasts only
     * for one whose name nobody else knows.
     */
    fun openForWriting(entry: Entry): Boolean? {
        val directory = entry.identity
        if (directory == null || !loaded) return null
        return when (hasWriter(entry.names.toByteArray(), directory.first, directory.second)) {
            0 -> false
            1 -> true
            else -> null
        }
    }

    private external fun moveNoReplace(
        names: ByteArray, fromDevice: Long, fromInode: Long, toDevice: Long, toInode: Long,
    ): Int

    private external fun hasWriter(names: ByteArray, device: Long, inode: Long): Int
}
