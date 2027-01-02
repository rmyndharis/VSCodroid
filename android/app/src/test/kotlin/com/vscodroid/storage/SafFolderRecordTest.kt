package com.vscodroid.storage

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.file.Files

/**
 * The folders the sorted mark keeps for what the device held at the last complete listing: written with the tag of
 * the mirror's folder at each name, read back whole or not at all, and followed by what happens to them since.
 */
class SafFolderRecordTest : SafInitialSyncTestBase() {

    @Test
    fun `an open that lists folders records each of them, the ones under another folder too`() {
        deviceTree(
            mapOf(
                "root" to listOf(Child("src", isDirectory = true), Child("a.txt", contents = "A")),
                "doc:src" to listOf(Child("lib", isDirectory = true)),
                "doc:lib" to emptyList(),
            ),
        )

        val engine = sync()

        assertEquals(setOf("src", "src/lib"), engine.readDeviceFolders(record)?.tags?.keys)
    }

    @Test
    fun `the first open of a folder with nothing in it records a complete listing of no folders`() {
        deviceTree(mapOf("root" to emptyList()))

        val engine = sync()

        val read = engine.readDeviceFolders(record)
        assertNotNull(read?.tags, "the empty folder was not recorded as a complete listing")
        assertTrue(read?.tags?.isEmpty() == true)
    }

    @Test
    fun `an open over a mark of names an earlier build wrote replaces it with the folders it lists`() {
        deviceTree(mapOf("root" to listOf(Child("src", isDirectory = true), Child("a.txt", contents = "A")), "doc:src" to emptyList()))
        sync()
        sortedMark.writeText("src\n")

        val engine = sync()

        assertTrue(sortedMark.readText().startsWith(FOLDERS_HEADER + "\n"))
        assertEquals(setOf("src"), engine.readDeviceFolders(record)?.tags?.keys)
    }

    @Test
    fun `a mark an earlier build wrote reads as names with no tags`() {
        val read = checkNotNull(parseDeviceFolders("a\nb/c\n"))

        assertEquals(setOf("a", "b/c"), read.names)
        assertNull(read.tags)
    }

    @Test
    fun `a folder section cut short reads as nothing`() {
        assertNull(parseDeviceFolders("$FOLDERS_HEADER\na\tt\n"), "no end line")
        assertNull(parseDeviceFolders("$FOLDERS_HEADER\na\tt\n#end 2\n"), "an end line counting a row that is not there")
        assertNull(parseDeviceFolders("$FOLDERS_HEADER\na\tt\n#end 1"), "an end line still being written")
    }

    @Test
    fun `a name with a tab or a backslash in it is one field of its row`() {
        val name = "we\tird\\name"
        val read = checkNotNull(
            parseDeviceFolders("$FOLDERS_HEADER\n${SafSyncEngine.escapeRecordPath(name)}\tt\n#end 1\n"),
        )

        assertEquals(setOf(name), read.names)
        assertEquals("t", read.tags?.get(name))
    }

    @Test
    fun `lines after the section add, drop and move rows, and a line still being written is not read`() {
        val read = checkNotNull(
            parseDeviceFolders(
                "$FOLDERS_HEADER\na\tt1\na/b\tt2\nc\tt3\n#end 3\n" +
                    "+\td\tt4\n" +
                    "-\tc\n" +
                    ">\ta\te\n" +
                    "+\tf\tt5",
            ),
        )

        assertEquals(setOf("e", "e/b", "d"), read.names)
        assertEquals("t1", read.tags?.get("e"))
        assertEquals("t2", read.tags?.get("e/b"))
        assertEquals("t4", read.tags?.get("d"))
    }

    @Test
    fun `a folder moved onto a name takes the place of the rows already at it`() {
        val read = checkNotNull(
            parseDeviceFolders("$FOLDERS_HEADER\na\tt1\nb\tt2\nb/x\tt3\n#end 3\n>\ta\tb\n"),
        )

        assertEquals(setOf("b"), read.names)
        assertEquals("t1", read.tags?.get("b"))
    }

    @Test
    fun `a folder whose name only starts like another's is not under it`() {
        val dropped = checkNotNull(parseDeviceFolders("$FOLDERS_HEADER\na\tt1\nab\tt2\n#end 2\n-\ta\n"))
        assertEquals(setOf("ab"), dropped.names)

        val moved = checkNotNull(parseDeviceFolders("$FOLDERS_HEADER\na\tt1\nab\tt2\n#end 2\n>\ta\te\n"))
        assertEquals(setOf("e", "ab"), moved.names)
    }

    /** Notes that the device was given the folder that stands at [path] in the mirror. */
    private fun SafSyncEngine.noteMade(path: String) =
        File(mirror, path).let { noteDeviceFolder(mirror, it, folderTags.ensure(it)) }

    @Test
    fun `a change noted to a mark with no folder section of this build is not written`() {
        deviceTree(mapOf("root" to listOf(Child("a.txt", contents = "A"))))
        val engine = sync()
        sortedMark.writeText("src\n")

        engine.noteDeviceFolderGone(mirror, File(mirror, "src"))

        assertEquals("src\n", sortedMark.readText())
    }

    @Test
    fun `a folder made after a mark of names an earlier build wrote is not noted in it`() {
        deviceTree(mapOf("root" to listOf(Child("a.txt", contents = "A"))))
        val engine = sync()
        sortedMark.writeText("src\n")
        File(mirror, "fresh").mkdirs()

        engine.noteMade("fresh")

        assertEquals("src\n", sortedMark.readText())
    }

    @Test
    fun `a folder gone or moved that the mark does not hold is not noted`() {
        deviceTree(sourceTree)
        val engine = sync()
        val before = sortedMark.readText()

        engine.noteDeviceFolderGone(mirror, File(mirror, "elsewhere"))
        engine.noteDeviceFolderMoved(mirror, File(mirror, "elsewhere"), File(mirror, "else"))

        assertEquals(before, sortedMark.readText())
    }

    @Test
    fun `a note still being written when the mark is written anew is not carried into it`() {
        deviceTree(sourceTree)
        val engine = sync()
        val end = checkNotNull(engine.folderLogEnd(record))
        File(mirror, "fresh").mkdirs()
        engine.noteMade("fresh")
        sortedMark.appendText("+\ttorn")

        engine.writeDeviceFolders(record, mirror, emptyList(), end)

        File(mirror, "next").mkdirs()
        engine.noteMade("next")
        assertEquals(setOf("fresh", "next"), engine.readDeviceFolders(record)?.names, "the unfinished note spoiled the next one")
    }

    @Test
    fun `a folder made, moved and gone is followed in the mark after the open`() {
        deviceTree(mapOf("root" to listOf(Child("a.txt", contents = "A"))))
        val engine = sync()

        File(mirror, "one").mkdirs()
        engine.noteMade("one")
        File(mirror, "one/two").mkdirs()
        engine.noteMade("one/two")
        engine.noteDeviceFolderMoved(mirror, File(mirror, "one"), File(mirror, "uno"))

        assertEquals(setOf("uno", "uno/two"), engine.readDeviceFolders(record)?.names)

        engine.noteDeviceFolderGone(mirror, File(mirror, "uno"))

        assertEquals(emptySet<String>(), engine.readDeviceFolders(record)?.names)
    }

    @Test
    fun `a folder the device lost is removed from the mirror whichever format the mark is in`() {
        val tree = mapOf(
            "root" to listOf(Child("gone", isDirectory = true), Child("a.txt", contents = "A")),
            "doc:gone" to emptyList(),
        )
        deviceTree(tree)
        sync()
        assertTrue(File(mirror, "gone").isDirectory)
        deviceTree(mapOf("root" to listOf(Child("a.txt", contents = "A"))))

        sync()

        assertFalse(File(mirror, "gone").exists(), "a folder the new mark names was left")

        deviceTree(tree)
        sync()
        assertTrue(File(mirror, "gone").isDirectory)
        sortedMark.writeText("gone\n")
        deviceTree(mapOf("root" to listOf(Child("a.txt", contents = "A"))))

        sync()

        assertFalse(File(mirror, "gone").exists(), "a folder an earlier build's mark names was left")
    }

    private val sourceTree = mapOf(
        "root" to listOf(Child("src", isDirectory = true), Child("lib", isDirectory = true), Child("a.txt", contents = "A")),
        "doc:src" to emptyList(),
        "doc:lib" to emptyList(),
    )

    @Test
    fun `an open tags each folder it lists and the mark carries the tag`() {
        val tags = FakeFolderTags()
        folderTags = tags
        deviceTree(sourceTree)

        val engine = sync()

        val recorded = checkNotNull(engine.readDeviceFolders(record)?.tags)
        assertEquals(tags.read(File(mirror, "src")), recorded.getValue("src"))
        assertEquals(tags.read(File(mirror, "lib")), recorded.getValue("lib"))
        assertTrue(recorded.getValue("src").isNotEmpty() && recorded.getValue("src") != recorded.getValue("lib"))
    }

    @Test
    fun `a mark written where the filesystem keeps no tag carries none`() {
        folderTags = NoFolderTags
        deviceTree(sourceTree)

        val engine = sync()

        assertEquals(listOf("", ""), engine.readDeviceFolders(record)?.tags?.values?.toList())
    }

    @Test
    fun `a folder carries its tag through a rename and a folder made after the mark has none, whichever number it is given`() {
        val tags = FakeFolderTags()
        folderTags = tags
        deviceTree(sourceTree)
        val engine = sync()
        val recorded = checkNotNull(engine.readDeviceFolders(record)?.tags)

        assertTrue(File(mirror, "src").renameTo(File(mirror, "source")))
        assertTrue(engine.folderTagProves(recorded, "src", File(mirror, "source")), "the renamed folder did not prove to be the one named")
        assertFalse(engine.folderTagProves(recorded, "src", File(mirror, "lib")), "another folder proved to be the one named")

        // `rm -r lib; mkdir fresh`, where the number `lib` gave up is given to `fresh`.
        assertTrue(File(mirror, "lib").renameTo(File(mirror, "fresh")))
        tags.forget(File(mirror, "fresh"))
        assertFalse(engine.folderTagProves(recorded, "lib", File(mirror, "fresh")), "a folder with no tag proved to be the one named")
        assertFalse(engine.folderTagProves(null, "src", File(mirror, "source")), "a mark with no tags proved a rename")
    }

    @Test
    fun `what is noted of the folders after the listing is not read as part of it and is kept when the mark is written anew`() {
        deviceTree(mapOf("root" to listOf(Child("été", isDirectory = true), Child("a.txt", contents = "A")), "doc:été" to emptyList()))
        val engine = sync()
        val end = checkNotNull(engine.folderLogEnd(record))

        File(mirror, "fresh").mkdirs()
        engine.noteMade("fresh")

        assertEquals(setOf("été"), engine.readDeviceFolders(record, end)?.names, "the note was read as part of the listing")
        assertEquals(setOf("été", "fresh"), engine.readDeviceFolders(record)?.names)

        engine.writeDeviceFolders(record, mirror, emptyList(), end)

        assertEquals(setOf("fresh"), engine.readDeviceFolders(record)?.names, "the note was lost when the mark was written anew")
    }

    @Test
    fun `no end is given for a mark that names the folders only by name`() {
        deviceTree(sourceTree)
        val engine = sync()
        sortedMark.writeText("src\n")

        assertNull(engine.folderLogEnd(record))
    }

    @Test
    fun `symlinked sorted mark is refused without reading or overwriting its target`() {
        deviceTree(sourceTree)
        val engine = sync()
        val outside = File(filesDir, "outside-sorted.txt").apply { writeText("sentinel\n") }
        sortedMark.delete()
        Files.createSymbolicLink(sortedMark.toPath(), outside.toPath())
        try {
            assertNull(engine.readDeviceFolders(record))
            assertNull(engine.folderLogEnd(record))
            File(mirror, "fresh").mkdirs()
            engine.noteMade("fresh")
            assertTrue(Files.isSymbolicLink(sortedMark.toPath()), "read or append must leave symlink untouched")
            assertEquals("sentinel\n", outside.readText(), "folder record followed a symlinked .sorted mark")

            engine.writeDeviceFolders(record, mirror, emptyList())
            assertEquals("sentinel\n", outside.readText(), "writeDeviceFolders wrote through symlinked .sorted mark")
            assertFalse(Files.isSymbolicLink(sortedMark.toPath()), "writeDeviceFolders should replace symlink with regular file")
        } finally {
            Files.deleteIfExists(sortedMark.toPath())
        }
    }
}
