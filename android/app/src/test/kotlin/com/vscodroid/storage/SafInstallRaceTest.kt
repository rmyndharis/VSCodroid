package com.vscodroid.storage

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes

/**
 * A device copy an open puts in place of the mirror's, or on a free name, meeting a save made there in the same
 * moment.
 *
 * The open looked at the name, judged what stood there, and renamed the fetched copy onto it. A rename replaces
 * whatever stands at its destination, so a save renamed over the file in between went with it, and so did a file made
 * at the name of a new document, with no copy of either anywhere. A save written into the old file was found once the
 * copy was in, and lost where it came after that look. Nothing is replaced now: the old copy is taken from its name
 * first, the fetched one goes in only while the name is free, and the old one is let go only when it is unchanged and
 * nothing has it open to write into it.
 */
class SafInstallRaceTest : SafInitialSyncTestBase() {

    private val keptNotices = mutableListOf<List<String>>()

    private fun deviceHolds(name: String, contents: String, modified: Long = DEVICE_TIME) {
        deviceTree(mapOf("root" to listOf(Child(name, contents = contents, modified = modified))))
    }

    /** The mirror holds the first version of `notes.md` as an open recorded it, and the device a newer one. */
    private fun newerOnTheDevice() {
        deviceHolds("notes.md", "first")
        sync()
        deviceHolds("notes.md", "newer on the device", modified = DEVICE_TIME + 60_000)
    }

    private fun open(prepare: SafSyncEngine.() -> Unit = {}) = runBlocking {
        SafSyncEngine(context).apply {
            onWriteBackFailed = { lost += it.name }
            onLocalCopiesPreserved = { files -> keptNotices += files.map { it.name } }
            onDocumentsNotCopied = { count, _ -> notCopied += count }
            prepare()
        }.initialSync(named("tree"), mirror) { _, _ -> }
    }

    /** What the app's library does for a move to `notes.md` out of the staging directory: [answer]; other moves as ever. */
    private fun SafSyncEngine.onPlacing(answer: (File) -> ExclusiveMove.Outcome) {
        exclusiveMove = { from, to ->
            if (from.directory != to.directory && to.name == "notes.md") answer(File(to.directory, to.name))
            else ExclusiveMove.Outcome.UNAVAILABLE
        }
    }

    private fun leftovers() = mirror.list()!!.filter { it.endsWith(SafSyncEngine.PARTIAL_SUFFIX) }

    private fun keptCopies() = mirror.list()!!.filter { it.startsWith("notes.md" + SafSyncEngine.LOCAL_COPY_SUFFIX) }

    /** The save is beside the file, told of once and sent, and the device's copy has the name. */
    private fun assertKeptBeside(save: String) {
        assertEquals("newer on the device", mirrorFile("notes.md").readText())
        assertEquals(1, keptCopies().size, "the save was not kept beside the file: ${mirror.list()!!.toList()}")
        assertEquals(save, mirrorFile(keptCopies().single()).readText())
        assertEquals(listOf(keptCopies()), keptNotices, "the kept save was not announced once")
        assertTrue(created.any { it.second == keptCopies().single() }, "the kept save did not go to the device folder")
        assertEquals(emptyList<String>(), leftovers())
    }

    /** An editor saves into the file itself. */
    @Test
    fun `a save written into the file as the newer device copy replaces it is kept beside it`() {
        newerOnTheDevice()

        open {
            takeOldCopy = { dest, take ->
                dest.writeText("saved while the folder opened")
                take()
            }
        }

        assertKeptBeside("saved while the folder opened")
    }

    /** Many tools save by writing a new file and renaming it over the name. */
    @Test
    fun `a save renamed over the file as the newer device copy replaces it is kept beside it`() {
        newerOnTheDevice()

        open {
            takeOldCopy = { dest, take ->
                File(dest.parentFile, "notes.md.tmp").apply { writeText("saved while the folder opened") }.renameTo(dest)
                take()
            }
        }

        assertKeptBeside("saved while the folder opened")
    }

    /**
     * The editor saves by cutting the file and writing it again, and had written part of the save when the device's
     * copy went in; the rest lands in the file the copy replaced.
     */
    @Test
    fun `a save still being written as the newer device copy replaces it is kept whole`() {
        newerOnTheDevice()
        lateinit var writer: FileOutputStream

        open {
            takeOldCopy = { dest, take ->
                writer = FileOutputStream(dest).apply { write("the first half of a save, ".toByteArray()) }
                take()
            }
        }
        writer.use { it.write("and then the second half of it".toByteArray()) }

        assertEquals("newer on the device", mirrorFile("notes.md").readText())
        assertEquals(
            "the first half of a save, and then the second half of it", mirrorFile(keptCopies().single()).readText(),
            "the kept save holds only what was written before it was looked at",
        )
    }

    /**
     * A program has the file open and has written nothing yet, so its bytes are those the open judged. What it
     * writes later went into a file nobody could find any more.
     */
    @Test
    fun `a file a program has open to write into is kept when the newer device copy replaces it`() {
        newerOnTheDevice()
        var writer: FileOutputStream? = null

        open {
            takeOldCopy = { dest, take ->
                writer = FileOutputStream(dest, true)
                take()
            }
            openForWriting = { writer != null }
        }
        checkNotNull(writer).use { it.write(", and a line added later".toByteArray()) }

        assertKeptBeside("first, and a line added later")
    }

    /**
     * Between the old copy leaving the name and the device's arriving, the name is free. What is made there then may
     * only add to what the file held, as an append does, so the old copy is kept beside it.
     */
    @Test
    fun `a save made under the name once the old copy has left it stays there and the old copy is kept`() {
        newerOnTheDevice()

        open {
            onPlacing { name ->
                name.writeText("saved while the folder opened")
                ExclusiveMove.Outcome.TAKEN
            }
        }

        assertEquals("saved while the folder opened", mirrorFile("notes.md").readText(), "the save was replaced")
        assertEquals(1, notCopied, "nothing said that the device's version was not copied in")
        assertEquals("first", mirrorFile(keptCopies().single()).readText(), "what the save may only add to is gone")
        assertEquals(emptyList<String>(), leftovers())
        open()
        assertEquals("saved while the folder opened", mirrorFile("notes.md").readText(), "the next open replaced the save")
        assertTrue(
            mirror.list()!!.any { it != "notes.md" && mirrorFile(it).readText() == "newer on the device" },
            "the next open left the device's version out: ${mirror.list()!!.toList()}",
        )
    }

    /** Whether a program has the old copy open is asked before it is read, so one that writes and closes between is read. */
    @Test
    fun `a save made into the old copy as it is looked at is kept`() {
        newerOnTheDevice()

        open {
            openForWriting = {
                File(it.directory, it.name).writeText("saved as it was looked at")
                false
            }
        }

        assertKeptBeside("saved as it was looked at")
    }

    @Test
    fun `nothing is taken from its name where the take cannot be written down`() {
        newerOnTheDevice()
        File(filesDir, SafSyncEngine.TAKEN_COPIES_DIR).writeText("")
        var taken = false

        open {
            takeOldCopy = { _, take ->
                taken = true
                take()
            }
        }

        assertFalse(taken, "the copy left its name with nothing to tell the next process")
        assertEquals("first", mirrorFile("notes.md").readText())
        assertEquals(1, notCopied)
    }

    /** The move is read as the open's own take, so nothing tells of it, and the file comes back with what the device holds. */
    @Test
    fun `the notes of what opens took are kept while they cannot be read`() {
        val notes = SafSyncEngine(context).takenCopies(mirror).apply {
            parentFile!!.mkdirs()
            writeText("removed\tnotes.md\t\n")
        }
        notes.setReadable(false)
        assertFalse(notes.canRead(), "precondition: the notes can be read")

        SafSyncEngine(context).settleTakenCopies(mirror)

        assertTrue(notes.exists(), "the notes were dropped unread")
    }

    @Test
    fun `a file a program moves away in the instant before it is taken comes back at the next open`() {
        newerOnTheDevice()

        open {
            takeOldCopy = { dest, take ->
                check(dest.renameTo(File(dest.parentFile, "moved.md")))
                take()
            }
        }

        assertEquals("first", mirrorFile("moved.md").readText(), "what the file held is gone")
        assertEquals(1, notCopied)
        open()
        assertEquals("newer on the device", mirrorFile("notes.md").readText(), "the file did not come back")
    }

    /** A program makes a file at the name of a document the folder is bringing in for the first time. */
    @Test
    fun `a file made at the name of a new document as its copy goes in is kept`() {
        deviceHolds("notes.md", "from the device")

        open {
            onPlacing { name ->
                name.writeText("made while the folder opened")
                ExclusiveMove.Outcome.TAKEN
            }
        }

        assertEquals("made while the folder opened", mirrorFile("notes.md").readText(), "the program's file was replaced")
        assertEquals(1, notCopied, "nothing said that the device's document was not copied in")
        assertEquals(emptyList<String>(), leftovers())
    }

    /**
     * A delivered save is fetched again at the next open, the same bytes under a newer time. Replaced, the file a
     * program held open was kept as a copy of what the name already held, and the program wrote on into that one.
     */
    @Test
    fun `a file a program holds open is left where it is when the device's copy holds the same bytes`() {
        deviceHolds("notes.md", "same")
        sync()
        deviceHolds("notes.md", "same", modified = DEVICE_TIME + 60_000)
        val before = identityOf("notes.md")

        open { openForWriting = { true } }

        assertEquals(before, identityOf("notes.md"), "the file was replaced by one with the same bytes")
        assertEquals(DEVICE_TIME + 60_000, mirrorFile("notes.md").lastModified(), "the next open would fetch it again")
        assertEquals(emptyList<String>(), keptCopies())
        assertTrue(keptNotices.isEmpty())
        assertEquals(0, notCopied)
    }

    /** A link at the name is replaced as a file is, and a program can rename a finished file over it in that moment. */
    @Test
    fun `a save renamed over a link as the device copy takes its place is kept`() {
        deviceHolds("notes.md", "from the device")
        sync()
        assertTrue(mirrorFile("notes.md").delete())
        Files.createSymbolicLink(mirrorFile("notes.md").toPath(), File("nowhere").toPath())

        open {
            takeOldCopy = { dest, take ->
                File(dest.parentFile, "notes.md.tmp").apply { writeText("saved meanwhile") }.renameTo(dest)
                take()
            }
        }

        assertEquals("from the device", mirrorFile("notes.md").readText())
        assertEquals(1, keptCopies().size, "the save renamed over the link is in no file: ${mirror.list()!!.toList()}")
        assertEquals("saved meanwhile", mirrorFile(keptCopies().single()).readText())
    }

    private fun identityOf(name: String) =
        Files.readAttributes(mirrorFile(name).toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS).fileKey()

    @Test
    fun `a file nobody saved into is replaced with nothing kept beside it`() {
        newerOnTheDevice()

        open()

        assertEquals("newer on the device", mirrorFile("notes.md").readText())
        assertEquals(emptyList<String>(), keptCopies())
        assertTrue(keptNotices.isEmpty())
        assertEquals(emptyList<String>(), leftovers())
    }

    /** The old copy is back under its name, still as its row in the record names it, so the next open replaces it. */
    @Test
    fun `a device copy that cannot be put in place leaves the old one where it was`() {
        newerOnTheDevice()

        open { onPlacing { throw IOException("the move failed") } }

        assertEquals("first", mirrorFile("notes.md").readText())
        assertEquals(1, notCopied)
        assertEquals(emptyList<String>(), leftovers())
        open()
        assertEquals("newer on the device", mirrorFile("notes.md").readText())
        assertEquals(emptyList<String>(), keptCopies(), "the old copy was taken for the person's work")
        assertTrue(keptNotices.isEmpty())
    }

    /** What cannot be looked at shows no save, and no absence of one. */
    @Test
    fun `an old copy that cannot be looked at once the device's is in place is kept`() {
        newerOnTheDevice()

        open { openForWriting = { throw IOException("the look failed") } }

        assertKeptBeside("first")
    }

    /**
     * What a replaced copy costs in reads of the old one. Each read of a copy before it is replaced is a read of the
     * whole file on the device's storage, and a checkout on the device that changes many files pays it per file.
     *
     * Exactly, not at most: every read is one of the looks [EXPECTED_OLD_COPY_READS] names, so a count that drops is a
     * check that went. A change that needs fewer reads lowers the number and says which look it removed.
     */
    @Test
    fun `replacing a copy reads the old one in full exactly as often as its checks need`() {
        newerOnTheDevice()
        var reads = 0
        afterReading("first") { reads++ }

        open()

        assertEquals("newer on the device", mirrorFile("notes.md").readText())
        assertEquals(
            EXPECTED_OLD_COPY_READS, reads,
            "the old copy was read in full $reads times: more costs a read of the whole file per replaced copy, " +
                "fewer means one of the looks the count names was dropped",
        )
    }

    private companion object {
        /**
         * The look before the fetch, the look once it has landed, two by the check of the old copy against its row
         * ([SafSyncEngine] `setAsideDivergedMirror`), the look after that check, and the look at the old copy once the
         * fetched one is in place.
         */
        const val EXPECTED_OLD_COPY_READS = 6
    }
}
