package com.vscodroid.storage

import android.content.Context
import android.system.Os
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.file.Files
import java.util.UUID

/**
 * The tags of the mirror's folders as the app writes them, in the app's own storage. Only a device shows what its
 * filesystem does with a user extended attribute: that the app may write one, that a rename keeps it, and that a folder
 * made after another was removed starts with none, which is what the record of the device's folders relies on.
 */
@RunWith(AndroidJUnit4::class)
class FolderTagsOnDeviceTest {
    private lateinit var directory: File
    private val tags = ExtendedAttributeFolderTags

    @Before
    fun setup() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        directory = File(context.filesDir, "folder-tags-" + UUID.randomUUID().toString().take(12))
        check(directory.mkdir())
    }

    @After
    fun cleanup() {
        directory.deleteRecursively()
    }

    @Test
    fun aFolderIsGivenATagThatItKeepsThroughARename() {
        val folder = File(directory, "a").apply { check(mkdir()) }

        val tag = tags.ensure(folder)

        assertTrue("the filesystem kept no tag", tag.isNotEmpty())
        assertEquals(tag, tags.ensure(folder))
        assertTrue(folder.renameTo(File(directory, "b")))
        assertEquals(tag, tags.read(File(directory, "b")))
    }

    @Test
    fun twoFoldersHaveTagsOfTheirOwn() {
        val one = tags.ensure(File(directory, "one").apply { check(mkdir()) })
        val two = tags.ensure(File(directory, "two").apply { check(mkdir()) })

        assertTrue(one.isNotEmpty() && two.isNotEmpty())
        assertNotEquals(one, two)
    }

    @Test
    fun aFolderMadeAfterAnotherWasRemovedHasNoTag() {
        val removed = File(directory, "removed").apply { check(mkdir()) }
        assertTrue(tags.ensure(removed).isNotEmpty())
        assertTrue(removed.delete())

        // The numbers a removed folder gave up are handed to the next ones made, which start with no attribute.
        val made = (0 until 50).map { File(directory, "made$it").apply { check(mkdir()) } }

        assertEquals(emptyList<String>(), made.map(tags::read).filter { it.isNotEmpty() })
    }

    @Test
    fun aTagCopiedOntoAnotherFolderReadsAsNone() {
        val source = File(directory, "source").apply { check(mkdir()) }
        val copy = File(directory, "copy").apply { check(mkdir()) }
        val tag = tags.ensure(source)
        assertTrue(tag.isNotEmpty())

        // What a copy that keeps extended attributes does: the value lands on a folder of another number.
        Os.setxattr(copy.path, "user.vscodroid.folder", tag.toByteArray(Charsets.US_ASCII), 0)

        assertEquals("", tags.read(copy))
        assertEquals(tag, tags.read(source))
    }

    @Test
    fun aLinkToAFolderIsNotAFolderOfItsOwn() {
        val target = File(directory, "target").apply { check(mkdir()) }
        val link = File(directory, "link")
        Files.createSymbolicLink(link.toPath(), target.toPath())

        assertEquals("", tags.ensure(link))
        assertEquals("", tags.read(link))
        assertEquals("", tags.read(target))
    }

    @Test
    fun aPathThatIsNotThereHasNoTag() {
        assertEquals("", tags.read(File(directory, "none")))
        assertEquals("", tags.ensure(File(directory, "none")))
    }
}
