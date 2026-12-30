package com.vscodroid.storage

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * [FolderTags] for a JVM test, which has no extended attributes to write: a tag lives with the folder's number
 * ([SafSyncEngine.directoryKeyOf]) as an attribute does with its inode, so a rename keeps it. [forget] takes it off, as a
 * folder made with a number that a removed one gave up has none, which the host's filesystem never does by itself.
 */
internal class FakeFolderTags : FolderTags {
    private val tags = ConcurrentHashMap<String, String>()
    private val made = AtomicInteger()

    override fun read(dir: File): String = numberOf(dir)?.let(tags::get).orEmpty()

    /** The names of the folders that get no tag, as where the filesystem has no room left for the attribute. */
    val refused = HashSet<String>()

    /** Their numbers, so that one refused stays so under any name. */
    private val without = HashSet<String>()

    override fun ensure(dir: File): String {
        val number = numberOf(dir) ?: return ""
        if (dir.name in refused) without += number
        return if (number in without) "" else tags.computeIfAbsent(number) { "tag-${made.incrementAndGet()}" }
    }

    /** [dir] has no tag, whichever folder it is now. */
    fun forget(dir: File) {
        numberOf(dir)?.let(tags::remove)
    }

    private fun numberOf(dir: File): String? =
        if (Files.isDirectory(dir.toPath(), LinkOption.NOFOLLOW_LINKS)) SafSyncEngine.directoryKeyOf(dir)?.toString() else null
}

/** [FolderTags] on a filesystem that holds none, as a shared-storage mount or an old kernel may not. */
internal object NoFolderTags : FolderTags {
    override fun read(dir: File): String = ""

    override fun ensure(dir: File): String = ""
}
