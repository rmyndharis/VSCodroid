package com.vscodroid.storage

import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.UserDefinedFileAttributeView
import java.util.concurrent.atomic.AtomicInteger

/**
 * [FolderTags] for a JVM test, which has no Android calls to make: an attribute on the folder itself, as on a device, so a
 * rename keeps it, and it goes with the folder. Kept beside the folder's number instead, it was taken for that of the next
 * folder made, to which Linux gives the same number at once. [forget] takes it off.
 */
internal class FakeFolderTags : FolderTags {
    private val made = AtomicInteger()

    /** The names of the folders that get no tag, as where the filesystem has no room left for the attribute. */
    val refused = HashSet<String>()

    override fun read(dir: File): String = attribute(dir, TAG).orEmpty()

    override fun ensure(dir: File): String = synchronized(made) {
        val attributes = attributesOf(dir) ?: return ""
        try {
            // Written down on the folder, so that one refused stays so under any name.
            if (dir.name in refused) attributes.write(REFUSED, ByteBuffer.wrap(byteArrayOf(1)))
            if (attribute(dir, REFUSED) != null) return ""
            read(dir).ifEmpty { "tag-${made.incrementAndGet()}".also { attributes.write(TAG, Charsets.UTF_8.encode(it)) } }
        } catch (_: IOException) {
            // The folder went meanwhile, which the app's own answers the same way.
            ""
        }
    }

    /** [dir] has no tag, whichever folder it is now. */
    fun forget(dir: File) {
        if (attribute(dir, TAG) != null) attributesOf(dir)?.delete(TAG)
    }

    private fun attributesOf(dir: File): UserDefinedFileAttributeView? =
        if (!Files.isDirectory(dir.toPath(), LinkOption.NOFOLLOW_LINKS)) null
        else Files.getFileAttributeView(dir.toPath(), UserDefinedFileAttributeView::class.java)

    private fun attribute(dir: File, name: String): String? = try {
        attributesOf(dir)?.takeIf { name in it.list() }?.let { attributes ->
            ByteBuffer.allocate(attributes.size(name)).also { attributes.read(name, it) }.array().toString(Charsets.UTF_8)
        }
    } catch (_: IOException) {
        // The folder went meanwhile.
        null
    }

    private companion object {
        const val TAG = "vscodroid.folder"
        const val REFUSED = "vscodroid.refused"
    }
}

/** [FolderTags] on a filesystem that holds none, as a shared-storage mount or an old kernel may not. */
internal object NoFolderTags : FolderTags {
    override fun read(dir: File): String = ""

    override fun ensure(dir: File): String = ""
}
