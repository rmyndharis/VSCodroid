package com.vscodroid.storage

import android.os.FileObserver
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * The journal of pending deletes and what an open makes of it ([feedPendingDeletes]): a removal is offered to the
 * open only where what the open sees still says the person removed that document, and every other line is let go,
 * or left for an open that can read more.
 */
class SafPendingDeleteJournalTest {

    @TempDir
    lateinit var root: File

    private lateinit var filesDir: File
    private lateinit var mirror: File
    private lateinit var engine: SafSyncEngine
    private val now = 1_800_000_000_000L
    private val digest = ByteArray(32) { 7 }

    @BeforeEach
    fun setUp() {
        filesDir = File(root, "files").apply { mkdirs() }
        mirror = File(root, "0123456789ab").apply { mkdirs() }
        engine = SafVirtualDevice().install(filesDir)
        engine.wallClock = { now }
    }

    @AfterEach
    fun tearDown() {
        engine.shutdown()
        unmockkAll()
    }

    private val journal get() = File(filesDir, SafSyncEngine.DELETES_PENDING_FILE)

    private fun lines(): List<PendingDelete> = synchronized(SafSyncEngine.deleteJournalLock) { engine.readDeleteJournal() }

    /** The lines pending by path, for the tests that write one at each. */
    private fun pending(): Map<String, PendingDelete> = lines().associateBy { it.path }

    private fun inMirror(relative: String) = File(mirror, relative)

    private fun doc(relative: String, isDirectory: Boolean = false, lastModified: Long = now - 60_000) =
        DocumentInfo(mockk(), "doc:$relative", relative, isDirectory, 1, lastModified)

    /** The record an open read, as its two lazy readers give it: identity line to digest, and path to identity line. */
    private class Rows(val byIdentity: Map<String, ByteArray?>) {
        val lineFor = byIdentity.keys.associateBy { it.substringBefore('\t') }
    }

    private fun rows(vararg rows: Pair<String, ByteArray?>) =
        Rows(rows.associate { (relative, digest) -> "${SafSyncEngine.escapeRecordPath(relative)}\t1\t1" to digest })

    private fun feed(
        documents: List<DocumentInfo>,
        record: Rows? = rows(),
        listingComplete: Boolean = true,
        unlisted: List<String> = emptyList(),
        whileChecking: () -> Unit = {},
    ): SafSyncEngine.ChangesDuringOpen {
        val changes = SafSyncEngine.ChangesDuringOpen()
        engine.feedPendingDeletes(
            mirror, documents, listingComplete, unlisted,
            { whileChecking(); record?.byIdentity }, { record?.lineFor }, changes,
        )
        return changes
    }

    private fun note(relative: String, isDirectory: Boolean = false, key: Any? = null) =
        engine.noteDeletePending(inMirror(relative), isDirectory, key)

    @Test
    fun `a file removal that still stands is offered to the open and counts one try`() {
        note("a.txt")

        val changes = feed(listOf(doc("a.txt")), rows("a.txt" to digest))

        assertTrue(changes.removed(inMirror("a.txt")), "the open was not told of a removal that still stands")
        assertEquals(
            listOf(FileObserver.DELETE to inMirror("a.txt")), changes.recorded().map { it.event to it.file },
            "the replay was not handed the removal as a delete",
        )
        assertEquals(1, pending().getValue(inMirror("a.txt").absolutePath).tries)
    }

    /** A reboot can give the disk another number and the next one the first again, with lines written in between. */
    @Test
    fun `folders written down under the disk numbers of several boots are read under this one's`() {
        val key = SafSyncEngine.directoryKeyOf(mirror).toString()
        note("a", isDirectory = true, key = key)
        note("b", isDirectory = true, key = key.replace(Regex("dev=[0-9a-f]+"), "dev=abcdef0"))

        assertEquals(listOf<String?>(key, key), lines().map { it.key })
    }

    @Test
    fun `something standing at the path again lets the removal go`() {
        note("a.txt")
        note("d", isDirectory = true, key = "(dev=0,ino=0)")
        note("gone-link")
        inMirror("a.txt").writeText("made again")
        inMirror("d").mkdirs()
        Files.createSymbolicLink(inMirror("gone-link").toPath(), File(root, "nowhere").toPath())

        val changes = feed(listOf(doc("a.txt"), doc("d", isDirectory = true), doc("gone-link")), rows("a.txt" to digest, "gone-link" to digest))

        for (name in listOf("a.txt", "d", "gone-link")) {
            assertFalse(changes.removed(inMirror(name)), "$name was offered while something stands at its path")
        }
        assertTrue(pending().isEmpty(), "lines that no longer hold were kept: ${pending().keys}")
    }

    /** A link is something at the name too, even one to the other kind: it is never sent or made on the device. */
    @Test
    fun `a link at the path lets the removal go, whatever it points at`() {
        note("a.txt")
        note("d", isDirectory = true, key = "(dev=0,ino=0)")
        inMirror("folder").mkdirs()
        inMirror("file.txt").writeText("made")
        Files.createSymbolicLink(inMirror("a.txt").toPath(), inMirror("folder").toPath())
        Files.createSymbolicLink(inMirror("d").toPath(), inMirror("file.txt").toPath())

        val changes = feed(listOf(doc("a.txt"), doc("d", isDirectory = true)), rows("a.txt" to digest))

        for (name in listOf("a.txt", "d")) {
            assertFalse(changes.removed(inMirror(name)), "$name was offered while a link stands at its path")
        }
        assertTrue(pending().isEmpty(), "lines that no longer hold were kept: ${pending().keys}")
    }

    /** A JDK up to 17 and Android cannot say that a path running through a file is absent (`ENOTDIR`); it holds nothing. */
    @Test
    fun `a path below a file holds nothing where the platform cannot say that it is absent`() {
        val file = inMirror("a.txt").apply { writeText("made") }
        val below = File(file, "b.txt")
        mockkStatic(Files::class)
        every { Files.notExists(below.toPath(), LinkOption.NOFOLLOW_LINKS) } returns false

        assertTrue(SafSyncEngine.nothingAt(below), "a path below a file was read as something")
        assertFalse(SafSyncEngine.nothingAt(file), "a file was read as nothing")
    }

    @Test
    fun `a removal the complete listing does not hold is let go`() {
        note("a.txt")

        val changes = feed(emptyList(), rows("a.txt" to digest))

        assertFalse(changes.removed(inMirror("a.txt")))
        assertTrue(pending().isEmpty())
    }

    @Test
    fun `a removal the listing did not reach is left for a later open`() {
        note("a.txt")
        note("d/x.txt")
        note("e", isDirectory = true, key = "(dev=0,ino=0)")
        val before = pending()

        val incomplete = feed(emptyList(), rows("a.txt" to digest), listingComplete = false)
        val underUnread = feed(
            listOf(doc("a.txt"), doc("d", isDirectory = true), doc("e", isDirectory = true)),
            rows("a.txt" to digest, "d/x.txt" to digest), unlisted = listOf("d", "e"),
        )

        assertTrue(incomplete.recorded().isEmpty(), "offered from a listing that may have missed it")
        assertTrue(underUnread.recorded().none { it.file == inMirror("d/x.txt") }, "offered from a folder whose listing failed")
        assertTrue(underUnread.recorded().none { it.file == inMirror("e") }, "a folder whose own listing failed was offered")
        // Left on the device unread meanwhile, so that the lines still stand at the open that reads them.
        assertTrue(incomplete.removed(inMirror("a.txt")))
        assertTrue(underUnread.removed(inMirror("d/x.txt")) && underUnread.removed(inMirror("e")))
        assertEquals(
            before.filterKeys { !it.endsWith("a.txt") }, pending().filterKeys { !it.endsWith("a.txt") },
            "a line the listing did not reach was changed",
        )
    }

    @Test
    fun `a document of the other kind lets the removal go`() {
        note("a")
        note("d", isDirectory = true, key = "(dev=0,ino=0)")

        val changes = feed(listOf(doc("a", isDirectory = true), doc("d")), rows("a" to digest, "d" to digest))

        assertFalse(changes.removed(inMirror("a")))
        assertFalse(changes.removed(inMirror("d")))
        assertTrue(pending().isEmpty())
    }

    @Test
    fun `no record lets every removal go`() {
        note("a.txt")
        note("d", isDirectory = true, key = "(dev=0,ino=0)")

        val changes = feed(listOf(doc("a.txt"), doc("d", isDirectory = true)), record = null)

        assertFalse(changes.removed(inMirror("a.txt")))
        assertFalse(changes.removed(inMirror("d")), "a folder was offered with no record to vouch for the mirror")
        assertTrue(pending().isEmpty())
    }

    @Test
    fun `a file whose row has no digest, or no row, is let go`() {
        note("a.txt")
        note("b.txt")

        val changes = feed(listOf(doc("a.txt"), doc("b.txt")), rows("a.txt" to null))

        assertFalse(changes.removed(inMirror("a.txt")), "offered with nothing to compare the device's bytes with")
        assertFalse(changes.removed(inMirror("b.txt")))
        assertTrue(pending().isEmpty())
    }

    @Test
    fun `a file removal carries the device's copy this engine last read, and a folder keeps its identity`() {
        engine.deviceSeen[inMirror("read.txt").absolutePath] = DeviceState(now to 1L, digest, 1)
        engine.deviceSeen[inMirror("stamped.txt").absolutePath] = DeviceState(now to 1L)
        note("read.txt")
        note("stamped.txt")
        note("never.txt")
        val folder = SafSyncEngine.directoryKeyOf(mirror)
        note("d", isDirectory = true, key = folder)
        val encoded = java.util.Base64.getEncoder().encodeToString(digest)
        for ((name, key) in listOf("short.txt" to "AAAA:1", "garbled.txt" to "not base64:1", "unsized.txt" to encoded)) {
            journal.appendText("\nA\t${inMirror(name).absolutePath}\tF\t$now\t0\t$key\t.")
        }

        for (name in listOf("short.txt", "garbled.txt", "unsized.txt")) {
            assertNull(pending().getValue(inMirror(name).absolutePath).deviceCopy(), "$name was read as a copy of the device's")
        }
        assertEquals(
            digest.toList() to 1L,
            pending().getValue(inMirror("read.txt").absolutePath).deviceCopy()?.let { it.first.toList() to it.second },
            "the device's copy was not written down with the removal",
        )
        assertNull(pending().getValue(inMirror("stamped.txt").absolutePath).deviceCopy(), "a copy with no digest was written down as one")
        assertNull(pending().getValue(inMirror("never.txt").absolutePath).deviceCopy())
        assertEquals(folder.toString(), pending().getValue(inMirror("d").absolutePath).key, "a folder's identity was replaced")
    }

    @Test
    fun `a file removal carrying the device's copy is offered with no row, hands the open that copy, and is dated like any`() {
        for (name in listOf("new.txt", "later.txt")) {
            engine.deviceSeen[inMirror(name).absolutePath] = DeviceState(now to 1L, digest, 1)
            note(name)
        }

        val changes = feed(listOf(doc("new.txt"), doc("later.txt", lastModified = now + 1)), rows())

        assertTrue(changes.removed(inMirror("new.txt")), "a removal carrying the device's copy was let go for want of a row")
        assertEquals(
            digest.toList() to 1L, changes.copyRemovedEarlier(inMirror("new.txt"))?.let { it.first.toList() to it.second },
            "the open was not handed the copy the removal carried",
        )
        assertFalse(changes.removed(inMirror("later.txt")), "a document written after the removal was offered")
        assertNull(pending()[inMirror("later.txt").absolutePath])
    }

    @Test
    fun `a document dated after the removal is let go, one dated then or undated is offered`() {
        note("later.txt")
        note("same.txt")
        note("undated.txt")

        val changes = feed(
            listOf(doc("later.txt", lastModified = now + 1), doc("same.txt", lastModified = now), doc("undated.txt", lastModified = 0)),
            rows("later.txt" to digest, "same.txt" to digest, "undated.txt" to digest),
        )

        assertFalse(changes.removed(inMirror("later.txt")), "a document written after the removal was offered")
        assertTrue(changes.removed(inMirror("same.txt")))
        assertTrue(changes.removed(inMirror("undated.txt")))
        assertNull(pending()[inMirror("later.txt").absolutePath])
    }

    @Test
    fun `a folder is offered only with an identity the mirror no longer holds`() {
        val renamed = inMirror("renamed").apply { mkdirs() }
        File(mirror, "node_modules/moved").mkdirs()
        note("unknown", isDirectory = true, key = null)
        note("moved-in-mirror", isDirectory = true, key = SafSyncEngine.directoryKeyOf(renamed))
        note("moved-to-skipped", isDirectory = true, key = SafSyncEngine.directoryKeyOf(File(mirror, "node_modules/moved")))
        note("gone", isDirectory = true, key = "(dev=0,ino=0)")

        // The device holds a file in each, which no line removes.
        val folders = listOf("unknown", "moved-in-mirror", "moved-to-skipped", "gone")
        val changes = feed(folders.flatMap { listOf(doc(it, isDirectory = true), doc("$it/other.txt")) })

        assertFalse(changes.removed(inMirror("unknown")), "a folder with no identity was offered")
        assertFalse(changes.removed(inMirror("moved-in-mirror")), "a folder renamed inside the mirror was offered as removed")
        assertTrue(changes.removed(inMirror("moved-to-skipped")), "a folder moved where the sync does not go has left it")
        assertTrue(changes.removed(inMirror("gone")))
        assertEquals(setOf("moved-to-skipped", "gone"), pending().keys.map { File(it).name }.toSet())
    }

    /** The folders whose removal the open sends behind its rescan, by their path below the mirror. */
    private fun SafSyncEngine.ChangesDuringOpen.behind() =
        removalsBehindRenames().map { it.path.removePrefix(mirror.absolutePath + File.separator) }.toSet()

    @Test
    fun `an empty folder whose identity the mirror holds at another name is offered behind the rescan`() {
        note("moved", isDirectory = true, key = SafSyncEngine.directoryKeyOf(inMirror("renamed").apply { mkdirs() }))

        val changes = feed(listOf(doc("moved", isDirectory = true)))

        assertEquals(setOf("moved"), changes.behind(), "the empty folder was let go, which left it on the device beside its new name")
        assertEquals(setOf("moved"), pending().keys.map { File(it).name }.toSet())
    }

    @Test
    fun `a folder the device holds only what is removed with, renamed in the mirror, is offered behind the rescan`() {
        fun elsewhere(name: String) = SafSyncEngine.directoryKeyOf(inMirror(name).apply { mkdirs() })
        note("a/x.txt")
        note("a/sub/y.txt")
        note("a/sub", isDirectory = true, key = elsewhere("a-sub-now"))
        note("a", isDirectory = true, key = elsewhere("a-now"))
        note("b/x.txt")
        note("b", isDirectory = true, key = elsewhere("b-now"))

        val changes = feed(
            listOf(
                doc("a", isDirectory = true), doc("a/x.txt"), doc("a/sub", isDirectory = true), doc("a/sub/y.txt"),
                doc("b", isDirectory = true), doc("b/x.txt"), doc("b/other.txt"),
            ),
            rows("a/x.txt" to digest, "a/sub/y.txt" to digest, "b/x.txt" to digest),
        )

        assertEquals(setOf("a", "a/sub"), changes.behind(), "a folder holding only what goes with it was kept beside its new name")
        assertTrue(changes.removed(inMirror("a/x.txt")) && changes.removed(inMirror("b/x.txt")), "the files were not offered")
        assertFalse(changes.removed(inMirror("b")), "a folder that holds another file was offered")
        assertEquals(setOf("a", "a/sub", "a/x.txt", "a/sub/y.txt", "b/x.txt"), pending().keys.map { it.removePrefix("$mirror/") }.toSet())
    }

    @Test
    fun `a folder is not offered for its new name while the device holds what stays in it`() {
        fun elsewhere(name: String) = SafSyncEngine.directoryKeyOf(inMirror(name).apply { mkdirs() })
        note("changed/x.txt")
        note("changed", isDirectory = true, key = elsewhere("changed-now"))
        note("unread/x.txt")
        note("unread", isDirectory = true, key = elsewhere("unread-now"))
        note("nested/x.txt")
        note("nested/sub", isDirectory = true, key = elsewhere("nested-sub-now"))
        note("nested", isDirectory = true, key = elsewhere("nested-now"))

        val changes = feed(
            listOf(
                doc("changed", isDirectory = true), doc("changed/x.txt", lastModified = now + 1),
                doc("unread", isDirectory = true), doc("unread/x.txt"),
                doc("nested", isDirectory = true), doc("nested/x.txt"), doc("nested/sub", isDirectory = true),
                doc("nested/sub/z.txt"),
            ),
            rows("changed/x.txt" to digest, "unread/x.txt" to digest, "nested/x.txt" to digest),
            unlisted = listOf("unread/.git"),
        )

        assertEquals(emptySet<String>(), changes.behind(), "a folder that holds what stays was removed")
        assertEquals(
            setOf("unread/x.txt", "nested/x.txt"), pending().keys.map { it.removePrefix("$mirror/") }.toSet(),
            "a line that no longer holds was kept",
        )
    }

    @Test
    fun `a folder is not offered for its new name while the device holds a folder it kept under a rename still to be sent`() {
        fun elsewhere(name: String) = SafSyncEngine.directoryKeyOf(inMirror(name).apply { mkdirs() })
        val kept = inMirror("p/a/sub").absolutePath
        // The device declined the removal of p/a/sub. Then p/a went to q/b, no event of it heard, and p went to q.
        journal.writeText(
            "\nA\t$kept\tD\t$now\t0\t(dev=0,ino=1)\t." +
                "\nK\t$kept\t(dev=0,ino=1)\t$kept\t." +
                "\nA\t${inMirror("p/a").absolutePath}\tD\t$now\t0\t${elsewhere("q/b")}\t." +
                "\nA\t${inMirror("p").absolutePath}\tD\t$now\t0\t${elsewhere("q")}\t." +
                "\nM\t${inMirror("p").absolutePath}\t${inMirror("q").absolutePath}\t${elsewhere("q")}\t$now\t.",
        )

        val changes = feed(listOf(doc("p", isDirectory = true), doc("p/a", isDirectory = true), doc("p/a/sub", isDirectory = true)))

        assertEquals(emptySet<String>(), changes.behind(), "a folder holding one the device kept was offered for removal")
        assertEquals(
            setOf("p", "p/a/sub"), pending().keys.map { it.removePrefix("$mirror/") }.toSet(),
            "the line of the folder that holds what stays was kept",
        )
    }

    @Test
    fun `a folder is not offered behind the rename of a folder whose name only starts like its own`() {
        fun elsewhere(name: String) = SafSyncEngine.directoryKeyOf(inMirror(name).apply { mkdirs() })
        note("d", isDirectory = true, key = "(dev=0,ino=0)")
        // d2 went to e, which the journal heard, and the device lists both folders.
        journal.appendText(
            "\nA\t${inMirror("d2").absolutePath}\tD\t$now\t0\t${elsewhere("e")}\t." +
                "\nM\t${inMirror("d2").absolutePath}\t${inMirror("e").absolutePath}\t${elsewhere("e")}\t$now\t.",
        )

        val changes = feed(listOf(doc("d", isDirectory = true), doc("d2", isDirectory = true)))

        assertTrue(changes.renamedEarlierAny(), "precondition: the rename of d2 was not found")
        assertEquals(emptySet<String>(), changes.behind(), "a folder was left for after the rename of one beside it")
        assertTrue(changes.removed(inMirror("d")), "the removal of the folder was not sent ahead")
    }

    @Test
    fun `removals offered behind the rescan go deepest first, whatever order the journal holds them`() {
        fun elsewhere(name: String) = SafSyncEngine.directoryKeyOf(inMirror(name).apply { mkdirs() })
        note("x", isDirectory = true, key = elsewhere("x-now"))
        note("p/q/y", isDirectory = true, key = elsewhere("y-now"))

        val changes = feed(listOf(doc("x", isDirectory = true), doc("p/q/y", isDirectory = true)))

        assertEquals(
            listOf("p/q/y", "x"), changes.removalsBehindRenames().map { it.path.removePrefix("$mirror/") },
            "a folder was sent before one the journal wrote after it from deeper in the tree",
        )
    }

    @Test
    fun `what the device holds under a folder it kept is not left unread while the open cannot list its name`() {
        val kept = inMirror("p/d").absolutePath
        // The device declined the removal of p/d, a folder made at its name went to q, and p cannot be listed now.
        journal.writeText(
            "\nA\t$kept\tD\t$now\t0\t(dev=0,ino=1)\t." +
                "\nK\t$kept\t(dev=0,ino=1)\t$kept\t." +
                "\nA\t$kept\tD\t$now\t0\t${SafSyncEngine.directoryKeyOf(inMirror("q").apply { mkdirs() })}\t.",
        )

        val changes = feed(listOf(doc("p", isDirectory = true)), unlisted = listOf("p"))

        assertEquals(
            listOf(false, false), listOf("p/d", "p/d/x.txt").map { changes.removed(inMirror(it)) },
            "the device's documents under a folder it kept were left unread, though no removal of them is to be sent",
        )
    }

    @Test
    fun `what a second folder sent into a kept one is removed waits for the first folder's new place too`() {
        val kept = inMirror("d").absolutePath
        inMirror("e").mkdirs()
        inMirror("e/n.txt").writeText("first")
        val second = SafSyncEngine.directoryKeyOf(inMirror("f").apply { mkdirs() })
        inMirror("f/n.txt").writeText("second")
        // An earlier open sent the first folder's n.txt, which waits for e; the second folder then went to f.
        journal.writeText(
            "\nA\t$kept\tD\t$now\t0\t(dev=0,ino=1)\t." +
                "\nK\t$kept\t(dev=0,ino=1)\t$kept\t." +
                "\nA\t${inMirror("d/n.txt").absolutePath}\tF\t$now\t1\t-${inMirror("e/n.txt").absolutePath}\t." +
                "\nA\t$kept\tD\t$now\t0\t$second\t.",
        )

        feed(listOf(doc("d", isDirectory = true), doc("d/n.txt")), rows("d/n.txt" to digest))

        assertEquals(
            listOf(inMirror("e/n.txt").absolutePath, inMirror("f/n.txt").absolutePath),
            sentTo(pending().getValue(inMirror("d/n.txt").absolutePath).key),
            "the file went once the second folder's new place held it, whether or not the first folder's did",
        )
    }

    @Test
    fun `the third try is the last`() {
        journal.writeText(
            "\nA\t${inMirror("spent.txt").absolutePath}\tF\t$now\t3\t\t." +
                "\nA\t${inMirror("last.txt").absolutePath}\tF\t$now\t2\t\t.",
        )

        val changes = feed(listOf(doc("spent.txt"), doc("last.txt")), rows("spent.txt" to digest, "last.txt" to digest))

        assertFalse(changes.removed(inMirror("spent.txt")), "a removal was offered past its last try")
        assertTrue(changes.removed(inMirror("last.txt")))
        assertEquals(mapOf("last.txt" to 3), pending().entries.associate { File(it.key).name to it.value.tries })
    }

    @Test
    fun `a removal written again while the open checked it stays as written`() {
        note("a.txt")
        engine.wallClock = { now + 5 }

        feed(listOf(doc("a.txt")), rows("a.txt" to digest), whileChecking = { note("a.txt") })

        val entry = pending().getValue(inMirror("a.txt").absolutePath)
        assertEquals(0, entry.tries, "the open's count overwrote a removal written after it read the journal")
        assertEquals(now + 5, entry.seenAt)
    }

    @Test
    fun `another mirror's removals are left alone`() {
        val other = File(root, "ba9876543210/a.txt")
        engine.noteDeletePending(other, false, null)

        feed(emptyList())

        assertEquals(0, pending().getValue(other.absolutePath).tries)
    }

    @Test
    fun `the journal keeps a line for each removal, skips a line a death cut short and forgets a finished one`() {
        val tabbed = inMirror("odd\tname.txt").absolutePath
        journal.writeText(
            "\nA\t/m/a\tF\t5\t0\t\t." +
                "\nA\t/m/b\tF\t5\t0\t\t." +
                "\nR\t/m/a\t." +
                "\nA\t/m/c\tF\t5\t1\t(k)\t." +
                "\nA\t/m/c\tD\t6\t2\t(k2)\t." +
                "\nA\t${SafSyncEngine.escapeRecordPath(tabbed)}\tF\t7\t0\t\t." +
                "\nA\t/m/torn\tF\t5\t0",
        )

        assertEquals(
            listOf(
                PendingDelete("/m/b", false, 5, 0, null),
                PendingDelete("/m/c", false, 5, 1, "(k)"),
                PendingDelete("/m/c", true, 6, 2, "(k2)"),
                PendingDelete(tabbed, false, 7, 0, null),
            ),
            lines(),
        )
    }

    @Test
    fun `a line naming the folder whose watch told it keeps that through a rewrite of the journal`() {
        val file = inMirror("a/f.txt").absolutePath
        val other = File(root, "ba9876543210")
        journal.writeText(
            "\nA\t$file\tF\t5\t0\t(copy)\t(k)\t." +
                "\nA\t${File(other, "x.txt").absolutePath}\tF\t5\t0\t\t." +
                "\nA\t/m/torn\tF\t5\t0\t\t(k)",
        )
        val told = PendingDelete(file, false, 5, 0, "(copy)", of = "(k)")
        assertEquals(told, lines().first())

        engine.clearDeletesUnder(other)

        assertEquals(listOf(told), lines())
    }

    @Test
    fun `a rename or a finished removal of a folder takes only the line of its own departure`() {
        journal.writeText(
            "\nA\t/m/d\tD\t5\t0\t(k)\t." +
                "\nA\t/m/d\tD\t6\t0\t(k)\t." +
                "\nA\t/m/d\tD\t7\t0\t\t." +
                "\nR\t/m/d\tD\t(k)\t." +
                // The latest departure, whose identity was not known, is the one that went to e.
                "\nM\t/m/d\t/m/e\t(k)\t8\t." +
                // Sent in steps of its own, as a rescan does: the same departure, going to f.
                "\nM\t/m/d\t/m/f\t(k)\t9\t." +
                // A folder removed takes no rename's line with it.
                "\nA\t/m/g\tU\t10\t0\t(k)\t." +
                "\nM\t/m/g\t/m/h\t(k)\t11\t.",
        )

        assertEquals(
            listOf(
                PendingDelete("/m/d", true, 6, 0, "(k)"),
                PendingDelete("/m/d", true, 7, 0, "(k)", movedTo = "/m/f"),
                PendingDelete("/m/g", true, 10, 0, "(k)", unlinked = true),
                PendingDelete("/m/g", true, 11, 0, "(k)", movedTo = "/m/h"),
            ),
            lines(),
        )
    }

    @Test
    fun `a rename line for a folder an open already offered under another name adds no second removal`() {
        // The open offered the departure from x/y, going to z; the rescan then claims that rename from the name the
        // folder holds by then, w/y, which an earlier step of the same rescan gave it.
        journal.writeText(
            "\nA\t/m/x/y\tD\t5\t1\t(ky)\t." +
                "\nM\t/m/x/y\t/m/z\t(ky)\t5\t." +
                "\nM\t/m/w/y\t/m/z\t(ky)\t6\t.",
        )

        assertEquals(listOf(PendingDelete("/m/x/y", true, 5, 1, "(ky)", movedTo = "/m/z")), lines())
    }

    @Test
    fun `a rename line under another name of a folder no open offered stays a removal of its own`() {
        journal.writeText(
            // Not offered by any open: the same folder under another name is a departure of its own.
            "\nA\t/m/x/y\tD\t5\t0\t(ky)\t." +
                "\nM\t/m/w/y\t/m/z\t(ky)\t6\t." +
                // Offered, but going to another place, or being another folder.
                "\nA\t/m/p\tD\t7\t1\t(kp)\t." +
                "\nM\t/m/p\t/m/q\t(kp)\t7\t." +
                "\nM\t/m/r\t/m/other\t(kp)\t8\t." +
                "\nM\t/m/s\t/m/q\t(kr)\t9\t.",
        )

        assertEquals(
            listOf(
                PendingDelete("/m/x/y", true, 5, 0, "(ky)"),
                PendingDelete("/m/w/y", true, 6, 0, "(ky)", movedTo = "/m/z"),
                PendingDelete("/m/p", true, 7, 1, "(kp)", movedTo = "/m/q"),
                PendingDelete("/m/r", true, 8, 0, "(kp)", movedTo = "/m/other"),
                PendingDelete("/m/s", true, 9, 0, "(kr)", movedTo = "/m/q"),
            ),
            lines(),
        )
    }

    @Test
    fun `folders renamed one after the other, and back, keep a removal for each name they left`() {
        journal.writeText(
            "\nA\t/m/a\tD\t5\t0\t(k)\t." +
                "\nM\t/m/a\t/m/b\t(k)\t5\t." +
                "\nA\t/m/b\tD\t6\t0\t(k)\t." +
                "\nM\t/m/b\t/m/c\t(k)\t6\t." +
                "\nA\t/m/c\tD\t7\t0\t(k)\t." +
                "\nM\t/m/c\t/m/b\t(k)\t7\t.",
        )

        assertEquals(
            listOf(
                PendingDelete("/m/a", true, 5, 0, "(k)", movedTo = "/m/b"),
                PendingDelete("/m/b", true, 6, 0, "(k)", movedTo = "/m/c"),
                PendingDelete("/m/c", true, 7, 0, "(k)", movedTo = "/m/b"),
            ),
            lines(),
        )
    }

    @Test
    fun `a line appended after a cut-short one is read`() {
        journal.writeText("\nA\t/m/torn\tF\t5")
        note("a.txt")

        assertEquals(setOf(inMirror("a.txt").absolutePath), pending().keys)
    }

    @Test
    fun `clearing one mirror's removals keeps the others'`() {
        note("a.txt")
        val other = File(root, "ba9876543210/a.txt")
        engine.noteDeletePending(other, false, null)

        engine.clearDeletesUnder(mirror)

        assertEquals(setOf(other.absolutePath), pending().keys)
        engine.clearDeletesUnder(other.parentFile)
        assertFalse(journal.exists(), "an empty journal was left on disk")
    }

    @Test
    fun `finished lines are rewritten away once the journal grows`() {
        note("kept.txt")
        repeat(3000) {
            note("churn/$it.txt")
            engine.clearDeletePending(inMirror("churn/$it.txt").absolutePath)
        }

        assertTrue(
            journal.length() < SafSyncEngine.DELETE_JOURNAL_COMPACT_BYTES,
            "the journal grew to ${journal.length()} bytes with one removal pending",
        )
        assertEquals(setOf(inMirror("kept.txt").absolutePath), pending().keys)
    }

    @Test
    fun `a removal is written down without rewriting the journal, however long it has grown`() {
        // Finished lines well past the size at which the journal is rewritten without them.
        journal.writeText(buildString { repeat(20_000) { append("\nA\t/m/churn/$it.txt\tF\t5\t0\t\t.\nR\t/m/churn/$it.txt\t.") } })
        val before = journal.length()

        note("a.txt")

        assertTrue(journal.length() > before, "noting a removal rewrote the journal (${journal.length()} of $before bytes)")
        assertEquals(setOf(inMirror("a.txt").absolutePath), pending().keys)
    }

    @Test
    fun `a removal is written down at once while the journal is rewritten, and the rewrite keeps it`() {
        note("kept.txt")
        val other = File(root, "ba9876543210/x.txt")
        engine.noteDeletePending(other, false, null)
        val reading = CountDownLatch(1)
        val release = CountDownLatch(1)
        val rewrite = thread {
            engine.clearDeletesUnder(other.parentFile) {
                reading.countDown()
                release.await(10, TimeUnit.SECONDS)
                true
            }
        }
        assertTrue(reading.await(5, TimeUnit.SECONDS), "precondition: the rewrite never read the journal")

        val noting = thread { note("during.txt") }
        noting.join(2_000)
        val waited = noting.isAlive
        release.countDown()
        rewrite.join(5_000)
        noting.join(5_000)

        assertFalse(waited, "a removal waited for the journal to be rewritten")
        assertEquals(setOf("kept.txt", "during.txt").map { inMirror(it).absolutePath }.toSet(), pending().keys)
    }

    @Test
    fun `two rewrites of the journal at once keep what each of them did`() {
        note("a.txt")
        val other = File(root, "ba9876543210/x.txt")
        engine.noteDeletePending(other, false, null)
        val reading = CountDownLatch(1)
        val release = CountDownLatch(1)
        val first = thread {
            engine.clearDeletesUnder(mirror) {
                reading.countDown()
                release.await(10, TimeUnit.SECONDS)
                true
            }
        }
        assertTrue(reading.await(5, TimeUnit.SECONDS), "precondition: the first rewrite never read the journal")
        val second = thread { engine.clearDeletesUnder(other.parentFile) }
        second.join(500)
        release.countDown()
        first.join(5_000)
        second.join(5_000)

        assertTrue(pending().isEmpty(), "one rewrite undid the other: ${pending().keys}")
    }

    @Test
    fun `only removals of what the write-back sends are written down`() {
        val key = SafSyncEngine.directoryKeyOf(mirror).toString()
        engine.noteIfRemoval(FileObserver.DELETE, inMirror("a.txt"), mirror) { error("a file has no identity") }
        engine.noteIfRemoval(FileObserver.MOVED_FROM or SafSyncEngine.IN_ISDIR, inMirror("d"), mirror) { key }
        engine.noteIfRemoval(FileObserver.MODIFY, inMirror("saved.txt"), mirror) { null }
        engine.noteIfRemoval(FileObserver.MOVED_TO, inMirror("arrived.txt"), mirror) { null }
        engine.noteIfRemoval(FileObserver.DELETE, inMirror("x.txt" + SafSyncEngine.PARTIAL_SUFFIX), mirror) { null }
        engine.noteIfRemoval(FileObserver.DELETE, inMirror("node_modules/p.js"), mirror) { null }

        assertEquals(
            mapOf("a.txt" to null, "d" to key),
            pending().entries.associate { File(it.key).name to it.value.key },
        )
        assertTrue(pending().getValue(inMirror("d").absolutePath).isDirectory)
    }
}
