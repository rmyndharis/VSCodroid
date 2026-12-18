package com.vscodroid.storage

import android.os.FileObserver
import io.mockk.every
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.security.MessageDigest

/**
 * A device document that is replaced by a file dated before the mirror copy.
 *
 * A restore from a backup, an unzip and `rsync -t` all stamp what they put in place with the
 * time the file had where it came from, so the replacement is OLDER than the copy this app
 * made of the document it replaced. Modification time alone read that as an edit made in the
 * editor and not yet sent: the replacement was kept beside the file as `.device-<time>` and the
 * copy, which nobody had touched, was written over the replacement. Both survived and were
 * told of, but the person's own device content had been put back to an older version.
 *
 * Time only says which side moved last when both did. The record says what the device held
 * when the folder was last synced, and a mirror copy that is still exactly that holds no edit,
 * so whatever the device holds now is the only side that changed and it wins, whatever its time.
 * A copy that changed too is still decided by time: both are kept, the later one on top.
 */
class SafReplacedDocumentTest : SafInitialSyncTestBase() {

    private fun deviceHolds(contents: String, modified: Long, name: String = "notes.txt") =
        deviceTree(mapOf("root" to listOf(Child(name, contents = contents, modified = modified))))

    private fun digestOf(text: String) = MessageDigest.getInstance("SHA-256").digest(text.toByteArray())

    /** Everything in the mirror, by name, for the cases that say no copy is left behind. */
    private fun names() = mirror.list()!!.sorted()

    /** The first open: the copy of [contents], stamped with the device's own time and recorded with its digest. */
    private fun openedOnce(contents: String, modified: Long) {
        deviceHolds(contents, modified)
        sync()
        assertEquals(contents, mirrorFile("notes.txt").readText(), "setup: the first open did not copy the document")
    }

    @Test
    fun `an unedited copy follows a document replaced by an older file`() {
        openedOnce("the current version", DEVICE_TIME + 60_000)

        deviceHolds("restored from a backup", DEVICE_TIME)
        sync()

        assertEquals("restored from a backup", mirrorFile("notes.txt").readText(), "the device's content did not win")
        assertEquals(listOf("notes.txt"), names(), "a copy was kept beside a file nobody edited")
        assertTrue(written.isEmpty(), "the stale copy was written over the replacement: $written")
        assertEquals(emptyList<String>(), localCopies)
        assertEquals(DEVICE_TIME, mirrorFile("notes.txt").lastModified(), "the copy was not stamped with the device's time")
    }

    @Test
    fun `the same holds when the replacement has the same length`() {
        openedOnce("the current version", DEVICE_TIME + 60_000)

        // 19 characters, as "the current version" is: the length alone cannot tell the two apart.
        deviceHolds("restored backup now", DEVICE_TIME)
        sync()

        assertEquals("restored backup now", mirrorFile("notes.txt").readText())
        assertEquals(listOf("notes.txt"), names())
        assertTrue(written.isEmpty(), "the stale copy was written over the replacement: $written")
    }

    /** A provider that reports no sizes cannot compare lengths, so what the record names is read against the document's time. */
    @Test
    fun `the same holds on a provider that reports no sizes`() {
        openedOnce("the current version", DEVICE_TIME + 60_000)

        deviceTree(mapOf("root" to listOf(Child("notes.txt", contents = "restored from a backup", modified = DEVICE_TIME, size = 0))))
        sync()

        assertEquals("restored from a backup", mirrorFile("notes.txt").readText())
        assertEquals(listOf("notes.txt"), names())
        assertTrue(written.isEmpty(), "the stale copy was written over the replacement: $written")
    }

    /** What is decided for one file is decided from that file's own row and bytes. */
    @Test
    fun `each file is judged by its own row`() {
        fun device(a: String, b: String, modified: Long) = deviceTree(
            mapOf(
                "root" to listOf(
                    Child("a.txt", contents = a, modified = modified, id = "doc:a.txt"),
                    Child("b.txt", contents = b, modified = modified, id = "doc:b.txt"),
                ),
            ),
        )
        device("a, the current version", "b, the current version", DEVICE_TIME + 60_000)
        sync()
        mirrorFile("a.txt").apply {
            writeText("a, edited here")
            assertTrue(setLastModified(DEVICE_TIME + 120_000))
        }

        device("a, restored from a backup", "b, restored from a backup", DEVICE_TIME)
        sync()

        assertEquals("a, edited here", mirrorFile("a.txt").readText(), "the edited copy lost to the older replacement")
        assertEquals("a, edited here", written["doc-uri:doc:a.txt"]?.toString(Charsets.UTF_8))
        assertEquals("b, restored from a backup", mirrorFile("b.txt").readText(), "the unedited copy did not follow the replacement")
        assertFalse(written.containsKey("doc-uri:doc:b.txt"), "the unedited copy was written over the replacement")
        assertEquals(
            listOf("a.txt", "a.txt${SafSyncEngine.DEVICE_COPY_SUFFIX}$DEVICE_TIME", "b.txt"), names(),
            "the replaced version of the edited file was not kept, or a copy was kept of the unedited one",
        )
    }

    @Test
    fun `an open that follows the replacement leaves nothing for the next open to undo`() {
        openedOnce("the current version", DEVICE_TIME + 60_000)
        deviceHolds("restored from a backup", DEVICE_TIME)
        sync()

        sync()
        sync()

        assertEquals("restored from a backup", mirrorFile("notes.txt").readText())
        assertEquals(listOf("notes.txt"), names())
        assertTrue(written.isEmpty(), "a later open sent the copy: $written")
        assertTrue(created.isEmpty(), "a later open made a document: $created")
    }

    /** What an open has to leave alone: the person's own edit, whichever way the device document is dated. */
    @Test
    fun `an edited copy is kept beside an older replacement and still goes across`() {
        openedOnce("the current version", DEVICE_TIME + 60_000)
        mirrorFile("notes.txt").apply {
            writeText("the current version, edited here")
            assertTrue(setLastModified(DEVICE_TIME + 120_000))
        }

        deviceHolds("restored from a backup", DEVICE_TIME)
        sync()

        assertEquals("the current version, edited here", mirrorFile("notes.txt").readText())
        val kept = names().single { it != "notes.txt" }
        assertEquals("notes.txt${SafSyncEngine.DEVICE_COPY_SUFFIX}$DEVICE_TIME", kept)
        assertEquals("restored from a backup", mirrorFile(kept).readText())
        assertEquals(
            "the current version, edited here", written["doc-uri:doc:notes.txt"]?.toString(Charsets.UTF_8),
            "the edit never reached the device",
        )
    }

    @Test
    fun `an edited copy is kept beside a newer replacement`() {
        openedOnce("the current version", DEVICE_TIME)
        mirrorFile("notes.txt").apply {
            writeText("the current version, edited here")
            assertTrue(setLastModified(DEVICE_TIME + 60_000))
        }

        deviceHolds("changed on the device since", DEVICE_TIME + 120_000)
        sync()

        assertEquals("changed on the device since", mirrorFile("notes.txt").readText())
        val kept = names().single { it != "notes.txt" }
        assertEquals("notes.txt${SafSyncEngine.LOCAL_COPY_SUFFIX}${DEVICE_TIME + 60_000}", kept)
        assertEquals("the current version, edited here", mirrorFile(kept).readText())
    }

    @Test
    fun `an unedited copy follows a newer replacement as before`() {
        openedOnce("the current version", DEVICE_TIME)

        deviceHolds("changed on the device since", DEVICE_TIME + 120_000)
        sync()

        assertEquals("changed on the device since", mirrorFile("notes.txt").readText())
        assertEquals(listOf("notes.txt"), names())
        assertTrue(written.isEmpty())
    }

    @Test
    fun `a document nobody changed leaves the copy alone`() {
        openedOnce("the current version", DEVICE_TIME + 60_000)
        val before = mirrorFile("notes.txt").lastModified()

        deviceHolds("the current version", DEVICE_TIME + 60_000)
        sync()

        assertEquals("the current version", mirrorFile("notes.txt").readText())
        assertEquals(before, mirrorFile("notes.txt").lastModified())
        assertEquals(listOf("notes.txt"), names())
        assertTrue(written.isEmpty())
    }

    /**
     * The ordinary end of a delivered save on a provider whose clock is coarser than the mirror's: the
     * device holds the very bytes the record names, under a stamp below the copy's. That is no
     * replacement, so nothing is fetched or kept and the copy stays as it is.
     */
    @Test
    fun `a delivered save under a coarser clock is not a replacement`() {
        mirrorFile("notes.txt").apply {
            writeText("saved in the editor")
            assertTrue(setLastModified(DEVICE_TIME + 60_900))
        }
        val identity = SafSyncEngine(context).identityLine("notes.txt", mirrorFile("notes.txt"))
        record.writeText(SafSyncEngine.RECORD_HEADER + "\n" + SafSyncEngine.recordLine(identity, digestOf("saved in the editor")))
        deviceHolds("saved in the editor", DEVICE_TIME + 60_000)
        var reads = 0
        every { resolver.openInputStream(any()) } answers {
            reads++
            ByteArrayInputStream("saved in the editor".toByteArray())
        }

        sync()

        assertEquals("saved in the editor", mirrorFile("notes.txt").readText())
        assertEquals(listOf("notes.txt"), names(), "a copy was kept of bytes the device holds already")
        assertTrue(written.isEmpty(), "a delivered save under a coarser clock was rewritten to the device: $written")
        assertEquals(emptyList<String>(), localCopies)
        assertEquals(1, reads, "the document was read from the device more than once to find that nothing changed")
        assertEquals(DEVICE_TIME + 60_000, mirrorFile("notes.txt").lastModified(), "the mirror copy was not restamped to the provider time")
    }

    @Test
    fun `a genuine local edit after a delivered save under a coarser clock writes back without a device copy`() {
        mirrorFile("notes.txt").apply {
            writeText("saved in the editor")
            assertTrue(setLastModified(DEVICE_TIME + 60_900))
        }
        val identity = SafSyncEngine(context).identityLine("notes.txt", mirrorFile("notes.txt"))
        record.writeText(SafSyncEngine.RECORD_HEADER + "\n" + SafSyncEngine.recordLine(identity, digestOf("saved in the editor")))
        mirrorFile("notes.txt").apply {
            writeText("edited locally afterwards")
            assertTrue(setLastModified(DEVICE_TIME + 61_000))
        }
        deviceHolds("saved in the editor", DEVICE_TIME + 60_000)

        sync()

        assertEquals(
            "edited locally afterwards",
            written["doc-uri:doc:notes.txt"]?.toString(Charsets.UTF_8),
            "the genuine local edit was not written back to the device",
        )
        assertEquals(listOf("notes.txt"), names(), "a spare .device- copy was created for our own delivered save")
        assertEquals("edited locally afterwards", mirrorFile("notes.txt").readText())
    }

    /**
     * Metadata cannot see a document replaced by bytes of the same length under the same time: that is the one
     * replacement an open does not follow, since reading every document at every open is the price of telling.
     * Nothing is lost by it: the open leaves the copy as it is, and the first save of the file reads the device's
     * bytes against what the record names and keeps them beside the file before it writes.
     */
    @Test
    fun `a replacement with the same time and length is left by the open and kept by the first save`() {
        val tree = named("tree")
        fun open() = SafSyncEngine(context).also { engine ->
            engine.onWriteBackFailed = { lost += it.name }
            runBlocking { engine.initialSync(tree, mirror) { _, _ -> } }
        }
        deviceHolds("the current version", DEVICE_TIME)
        open()

        deviceHolds("the current VERSION", DEVICE_TIME)
        val engine = open()

        assertEquals("the current version", mirrorFile("notes.txt").readText())
        assertEquals(listOf("notes.txt"), names())
        assertTrue(written.isEmpty(), "the open wrote over a document it could not tell had changed: $written")

        val saved = mirrorFile("notes.txt").apply { writeText("edited in the editor, version two") }
        engine.handleMirrorEvent(FileObserver.MODIFY, saved, mirror, tree)
        engine.runWriteBackLoop { false }

        val kept = names().single { it.startsWith("notes.txt${SafSyncEngine.DEVICE_COPY_SUFFIX}") }
        assertEquals("the current VERSION", mirrorFile(kept).readText(), "the device's bytes were overwritten with no copy kept")
        assertEquals("edited in the editor, version two", written["doc-uri:doc:notes.txt"]?.toString(Charsets.UTF_8))
    }

    /**
     * A document another folder grant is writing right now is not a stable thing to compare or to replace a copy
     * with. The fetch refuses it and the open says the file could not be copied; the copy stays as it is, nothing is
     * written over the document, and the open after the other write finished settles the direction.
     */
    @Test
    fun `a document another folder grant is writing is neither fetched over the copy nor written over`() {
        openedOnce("the current version", DEVICE_TIME + 60_000)
        deviceHolds("restored from a backup", DEVICE_TIME)
        val key = SafSyncEngine.documentWriteKey(named("doc-uri:doc:notes.txt"))
        synchronized(SafSyncEngine.documentAccess) {
            SafSyncEngine.documentAccess[key] = DocumentAccess().apply { writer = "/another/mirror" }
        }
        try {
            sync()
        } finally {
            synchronized(SafSyncEngine.documentAccess) { SafSyncEngine.documentAccess.remove(key) }
        }

        assertEquals("the current version", mirrorFile("notes.txt").readText(), "the copy was replaced from a document being written")
        assertEquals(listOf("notes.txt"), names())
        assertTrue(written.isEmpty(), "the copy was written over a document another grant was writing: $written")
        assertEquals(1, notCopied, "the file that could not be copied was not told of")

        sync()

        assertEquals("restored from a backup", mirrorFile("notes.txt").readText(), "the next open did not follow the replacement")
        assertEquals(listOf("notes.txt"), names())
        assertTrue(written.isEmpty())
    }

    /** The copy's bytes are what decide, not its time and length: a row that the copy only matches by metadata is not proof. */
    @Test
    fun `a copy that only matches its row by time and length is treated as edited`() {
        openedOnce("the current version", DEVICE_TIME + 60_000)
        // Different bytes, the same length, and the time put back: the digest in the row no longer fits.
        mirrorFile("notes.txt").apply {
            writeText("the current VERSION")
            assertTrue(setLastModified(DEVICE_TIME + 60_000))
        }

        deviceHolds("restored from a backup", DEVICE_TIME)
        sync()

        assertEquals("the current VERSION", mirrorFile("notes.txt").readText(), "the unproven copy was replaced")
        assertTrue(names().any { it.startsWith("notes.txt${SafSyncEngine.DEVICE_COPY_SUFFIX}") }, "the device's version was not kept: ${names()}")
    }

    /** No row for the file: nothing says the copy is unedited, so the time decides as it always has. */
    @Test
    fun `a copy with no row is kept beside an older replacement`() {
        mirrorFile("notes.txt").apply {
            writeText("only copy")
            assertTrue(setLastModified(DEVICE_TIME + 60_000))
        }
        record.writeText(SafSyncEngine.RECORD_HEADER)

        deviceHolds("restored from a backup", DEVICE_TIME)
        sync()

        assertEquals("only copy", mirrorFile("notes.txt").readText())
        assertTrue(names().any { it.startsWith("notes.txt${SafSyncEngine.DEVICE_COPY_SUFFIX}") }, "the device's version was not kept: ${names()}")
        assertEquals("only copy", written["doc-uri:doc:notes.txt"]?.toString(Charsets.UTF_8))
    }

    @Test
    fun `a record this build cannot read does not say the copy is unedited`() {
        mirrorFile("notes.txt").apply {
            writeText("only copy")
            assertTrue(setLastModified(DEVICE_TIME + 60_000))
        }
        record.writeText("#vscodroid-saf-sync 99\nnotes.txt\t${DEVICE_TIME + 60_000}\t9")

        deviceHolds("restored from a backup", DEVICE_TIME)
        sync()

        assertEquals("only copy", mirrorFile("notes.txt").readText())
        assertTrue(names().any { it.startsWith("notes.txt${SafSyncEngine.DEVICE_COPY_SUFFIX}") }, "the device's version was not kept: ${names()}")
    }

    /**
     * A row written by 1.11.0, or by the open before this one, as it stands on disk: the header, the
     * identity and a fourth field holding the digest, with the sorted mark beside it.
     */
    @Test
    fun `a record written by the last release is read the same way`() {
        mirrorFile("notes.txt").apply {
            writeText("the current version")
            assertTrue(setLastModified(DEVICE_TIME + 60_000))
        }
        val digest = java.util.Base64.getEncoder().encodeToString(digestOf("the current version"))
        record.writeText("${SafSyncEngine.RECORD_HEADER}\nnotes.txt\t${DEVICE_TIME + 60_000}\t19\t$digest")
        sortedMark.createNewFile()

        deviceHolds("restored from a backup", DEVICE_TIME)
        sync()

        assertEquals("restored from a backup", mirrorFile("notes.txt").readText())
        assertEquals(listOf("notes.txt"), names())
        assertTrue(written.isEmpty(), "the stale copy was written over the replacement: $written")
    }

    /**
     * A row with no digest cannot show the copy is the device's old bytes, only that it has not changed since
     * the row was written. The device's document wins, as it does when it is newer, and the copy is kept as a
     * `.local-` file, which goes across beside it: nothing is lost, and nothing is called an edit that was not
     * shown to be one.
     */
    @Test
    fun `a copy a row without a digest names follows the replacement and is kept beside it`() {
        mirrorFile("notes.txt").apply {
            writeText("the current version")
            assertTrue(setLastModified(DEVICE_TIME + 60_000))
        }
        record.writeText("${SafSyncEngine.RECORD_HEADER}\nnotes.txt\t${DEVICE_TIME + 60_000}\t19")

        deviceHolds("restored from a backup", DEVICE_TIME)
        sync()

        assertEquals("restored from a backup", mirrorFile("notes.txt").readText())
        val kept = names().single { it != "notes.txt" }
        assertEquals("notes.txt${SafSyncEngine.LOCAL_COPY_SUFFIX}${DEVICE_TIME + 60_000}", kept)
        assertEquals("the current version", mirrorFile(kept).readText())
        assertEquals(
            "the current version", written["doc-uri:doc:$kept"]?.toString(Charsets.UTF_8),
            "the kept copy was not sent to the device beside the replacement",
        )
        assertFalse(written.containsKey("doc-uri:doc:notes.txt"), "the replacement was written over")
    }

    /**
     * An upload this app started and did not finish is repaired first, from the mirror: that line says the
     * copy holds a save the device never got, whatever the record says of it.
     */
    @Test
    fun `an interrupted upload still sends the copy`() {
        openedOnce("the current version", DEVICE_TIME + 60_000)
        File(filesDir, SafSyncEngine.UPLOADS_IN_FLIGHT_FILE).writeText(mirrorFile("notes.txt").absolutePath)

        deviceHolds("restored from a backup", DEVICE_TIME)
        sync()

        assertEquals("the current version", mirrorFile("notes.txt").readText())
        assertEquals("the current version", written["doc-uri:doc:notes.txt"]?.toString(Charsets.UTF_8))
        assertTrue(names().any { it.startsWith("notes.txt${SafSyncEngine.DEVICE_COPY_SUFFIX}") }, "the device's version was not kept: ${names()}")
    }

    /** A replacement that cannot be fetched changes nothing on either side, and is said to be unread. */
    @Test
    fun `a replacement that cannot be read leaves both sides as they are`() {
        openedOnce("the current version", DEVICE_TIME + 60_000)
        deviceHolds("restored from a backup", DEVICE_TIME)
        every { resolver.openInputStream(any()) } answers { throw java.io.IOException("the provider refused the read") }

        sync()

        assertEquals("the current version", mirrorFile("notes.txt").readText())
        assertEquals(listOf("notes.txt"), names())
        assertTrue(written.isEmpty(), "the stale copy was written over a document that could not be read: $written")
        assertEquals(1, notCopied)
    }

    /** A save made into the copy while the replacement is fetched is kept beside it, whatever decided the direction. */
    @Test
    fun `a save made while the replacement is fetched is kept`() {
        openedOnce("the current version", DEVICE_TIME + 60_000)
        deviceHolds("restored from a backup", DEVICE_TIME)
        every { resolver.openInputStream(any()) } answers {
            object : ByteArrayInputStream("restored from a backup".toByteArray()) {
                override fun close() {
                    super.close()
                    mirrorFile("notes.txt").apply {
                        writeText("typed while the open ran")
                        setLastModified(DEVICE_TIME + 180_000)
                    }
                }
            }
        }

        sync()

        assertEquals("restored from a backup", mirrorFile("notes.txt").readText())
        val kept = names().single { it != "notes.txt" }
        assertTrue(kept.startsWith("notes.txt${SafSyncEngine.LOCAL_COPY_SUFFIX}"), kept)
        assertEquals("typed while the open ran", mirrorFile(kept).readText())
    }
}
