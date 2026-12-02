package com.vscodroid.storage

import android.net.Uri
import io.mockk.every
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * What an open says of the device folder it could not bring into the editor, and what it does about a listing the
 * provider has not finished.
 *
 * A provider backed by a network answers a listing with the rows it has and the flag `EXTRA_LOADING`, and that is the
 * usual first answer of a cloud folder. The open used to take that first answer for the last: the directory was
 * recorded unread and never asked again, the editor showed it empty or out of date, and the only trace was a line
 * in a log. Documents over 50 MiB and names no path can carry were left out the same way. Now a loading directory is
 * asked again within a bound, and what is still left out is told once for the open, with counts.
 *
 * The machinery that keeps an incomplete listing from deleting or sending anything is not touched, and the cases
 * for it hold in both directions: a listing that finally answers whole is a whole listing, and one that never does is
 * not.
 */
class SafOpenLeftOutTest : SafInitialSyncTestBase() {

    /** The pauses the walk asked for between two asks for one listing, in order. */
    private val pauses = mutableListOf<Long>()

    /** One entry per notice an open raised: folders not read, files over the limit, items with unusable names. */
    private val leftOut = mutableListOf<List<Int>>()

    /** How many times the provider was asked for each directory's children. */
    private val asked = mutableMapOf<String, Int>()

    private fun root(vararg more: Child) = listOf(Child("sub", isDirectory = true), Child("top.txt", contents = "t")) + more

    private fun sub(vararg names: String) = names.map { Child(it, contents = it.substringBefore('.'), id = "doc:sub/$it") }

    private fun folder(vararg inSub: String) = mapOf("root" to root(), "doc:sub" to sub(*inSub))

    private fun newEngine(configure: SafSyncEngine.() -> Unit = {}) = SafSyncEngine(context).apply {
        onWriteBackFailed = { lost += it.name }
        onDocumentsNotCopied = { count, _ -> notCopied = count }
        onOpenLeftOut = { _, unread, large, names -> leftOut += listOf(unread, large, names) }
        listingPause = { pauses += it }
        configure()
    }

    private fun open(engine: SafSyncEngine = newEngine()): SafSyncEngine {
        pauses.clear()
        leftOut.clear()
        runBlocking { engine.initialSync(named("tree"), mirror) { _, _ -> } }
        return engine
    }

    /**
     * [tree] as the device holds it, where each parent in [loading] answers that many asks flagged as still loading, and
     * each in [failing] that many flagged as failed, with the rows in [meanwhile] (none by default) before it answers whole.
     */
    private fun answering(
        tree: Map<String, List<Child>?>,
        loading: Map<String, Int> = emptyMap(),
        failing: Map<String, Int> = emptyMap(),
        meanwhile: Map<String, List<Child>> = emptyMap(),
    ) {
        deviceTree(tree)
        asked.clear()
        every { resolver.query(any(), any(), any(), any(), any()) } answers {
            val parent = firstArg<Uri>().toString().removePrefix("children:")
            val count = asked.merge(parent, 1, Int::plus)!!
            val isLoading = count <= (loading[parent] ?: 0)
            val hasFailed = count <= (failing[parent] ?: 0)
            val rows = if (isLoading || hasFailed) meanwhile[parent] ?: emptyList() else tree[parent]
            rows?.let { cursorOver(it, isLoading, hasFailed) }
        }
    }

    private val forever = Int.MAX_VALUE

    @Test
    fun `a folder that answers loading first is asked again and opens whole`() {
        deviceTree(folder("a.txt", "b.txt"))
        open()
        assertTrue(mirrorFile("sub/b.txt").isFile, "setup: the first open did not copy the folder")

        // A file made here while the folder was closed, which only a whole listing may put on the device.
        mirrorFile("sub/new.txt").writeText("made here")

        // The device deleted b.txt, and the provider says "loading" twice, with nothing, before it says what is there.
        answering(folder("a.txt"), loading = mapOf("doc:sub" to 2))
        open()

        // Two pauses, so three asks by the walk, which is not told by counting asks: sending the file made here asks
        // for the directory once more.
        assertEquals(listOf(250L, 500L), pauses, "the directory was not asked until it answered whole")
        assertEquals("a", mirrorFile("sub/a.txt").readText())
        assertFalse(mirrorFile("sub/b.txt").exists(), "a listing that finally answered whole did not delete what the device deleted")
        assertEquals(listOf("application/octet-stream" to "new.txt"), created, "a listing that finally answered whole did not send the file made here")
        assertEquals(emptyList<List<Int>>(), leftOut, "an open that read everything said it had not")
    }

    @Test
    fun `the first open of a cloud folder whose directories answer loading comes in whole`() {
        answering(folder("a.txt", "b.txt"), loading = mapOf("root" to 1, "doc:sub" to 1))

        val engine = open()

        assertEquals("a", mirrorFile("sub/a.txt").readText())
        assertEquals("b", mirrorFile("sub/b.txt").readText())
        assertEquals("t", mirrorFile("top.txt").readText())
        assertEquals(listOf(250L, 250L), pauses)
        assertEquals(emptyList<List<Int>>(), leftOut)
        assertTrue(engine.unfetched.isEmpty(), "a directory that answered whole is still guarded as unread: ${engine.unfetched}")
    }

    /** What a listing that is loading lists meanwhile is real but not whole, and does not outlive the answer that replaces it. */
    @Test
    fun `rows of an answer that said more was coming are dropped when the whole one arrives`() {
        answering(
            folder("a.txt"),
            loading = mapOf("doc:sub" to 1),
            meanwhile = mapOf("doc:sub" to sub("ghost.txt")),
        )

        open()

        assertEquals("a", mirrorFile("sub/a.txt").readText())
        assertFalse(mirrorFile("sub/ghost.txt").exists(), "a row of an answer that was not final was copied")
    }

    @Test
    fun `a folder that never finishes loading is left alone, told once and waited for only so long`() {
        deviceTree(folder("a.txt", "b.txt"))
        open()
        // What a whole listing would send: a file made here that the device has no document for.
        mirrorFile("sub/new.txt").writeText("made here")

        answering(folder("a.txt", "b.txt"), loading = mapOf("doc:sub" to forever), meanwhile = mapOf("doc:sub" to sub("a.txt")))
        val engine = open()

        assertEquals(6, asked["doc:sub"], "one ask and one for each pause")
        assertEquals(listOf(250L, 500L, 1_000L, 2_000L, 4_000L), pauses)
        assertEquals(listOf(listOf(1, 0, 0)), leftOut, "exactly one notice, naming one folder")
        assertTrue(mirrorFile("sub/b.txt").isFile, "a document the unfinished listing did not show was taken for deleted")
        assertEquals(emptyList<Pair<String, String>>(), created, "something was made on the device on the word of an unfinished listing")
        assertTrue(written.isEmpty(), "something was written on the device on the word of an unfinished listing: $written")
        assertTrue(File(mirror, "sub").absolutePath in engine.unfetched, "saves into the unread directory are not refused")
        assertEquals("made here", mirrorFile("sub/new.txt").readText())
    }

    /**
     * The folder itself, not one below it. An unfinished root listing shows no rows at all, which is what an emptied
     * folder shows too, so nothing may be taken for deleted or sent, and the folder is told as one that was not read.
     */
    @Test
    fun `a folder whose own listing never finishes loading is told as one unread folder and nothing in it is touched`() {
        deviceTree(folder("a.txt", "b.txt"))
        open()
        mirrorFile("only-here.txt").writeText("made here")

        answering(folder("a.txt", "b.txt"), loading = mapOf("root" to forever))
        val engine = open()

        assertEquals(listOf(listOf(1, 0, 0)), leftOut)
        assertEquals(listOf(250L, 500L, 1_000L, 2_000L, 4_000L), pauses)
        for (kept in listOf("top.txt", "sub/a.txt", "sub/b.txt", "only-here.txt")) {
            assertTrue(mirrorFile(kept).isFile, "$kept went with an unfinished listing of the folder")
        }
        assertEquals(emptyList<Pair<String, String>>(), created, "something was made on the device on the word of an unfinished listing")
        assertTrue(written.isEmpty(), "something was written on the device on the word of an unfinished listing: $written")
        assertTrue(mirror.absolutePath in engine.unfetched, "saves into the folder are not refused while its listing is unread")
    }

    /** A budget counts what the walk asked to wait, so it ends the same way whatever the clock does. */
    @Test
    fun `one budget serves every folder of the open`() {
        val tree = mapOf(
            "root" to listOf(
                Child("d1", isDirectory = true), Child("d2", isDirectory = true), Child("d3", isDirectory = true),
            ),
            "doc:d1" to emptyList(), "doc:d2" to emptyList(), "doc:d3" to emptyList(),
        )
        answering(tree, loading = mapOf("doc:d1" to forever, "doc:d2" to forever, "doc:d3" to forever))

        open(newEngine { listingRetryBudgetMs = 10_000 })

        assertEquals(10_000L, pauses.sum(), "the open waited for more or less than its budget: $pauses")
        assertEquals(listOf(250L, 500L, 1_000L, 2_000L, 4_000L, 250L, 500L, 1_000L, 500L), pauses)
        assertEquals(1, asked["doc:d3"], "the folder after the budget was spent was waited for")
        assertEquals(listOf(listOf(3, 0, 0)), leftOut)
    }

    /** Walked on this thread, since an open runs on another and the interrupt is this thread's to be handed back. */
    @Test
    fun `a pause that is interrupted ends the asking, leaves the folder unread and hands the interrupt back`() {
        answering(folder("a.txt"), loading = mapOf("doc:sub" to forever))
        val engine = newEngine { listingPause = { throw InterruptedException() } }
        val gaps = ListingGaps()
        try {
            val complete = engine.walkTreeImpl(named("tree"), "root", "", mutableListOf(), mutableListOf(), gaps = gaps)

            assertFalse(complete)
            assertEquals(1, asked["doc:sub"], "the directory was asked again after an interrupt")
            assertEquals(setOf("sub"), gaps.unreadFolders)
            assertTrue(Thread.currentThread().isInterrupted, "the interrupt was swallowed")
        } finally {
            Thread.interrupted()
        }
    }

    /** A listing that says its load failed is asked twice more, not for the whole budget. */
    @Test
    fun `a listing that carries an error is asked twice more and no longer`() {
        answering(folder("a.txt"), failing = mapOf("doc:sub" to forever))

        open()

        assertEquals(3, asked["doc:sub"])
        assertEquals(listOf(250L, 500L), pauses)
        assertEquals(listOf(listOf(1, 0, 0)), leftOut)
    }

    @Test
    fun `an error that clears at the next ask opens whole`() {
        answering(folder("a.txt"), failing = mapOf("doc:sub" to 1))

        open()

        assertEquals(2, asked["doc:sub"])
        assertEquals("a", mirrorFile("sub/a.txt").readText())
        assertEquals(emptyList<List<Int>>(), leftOut)
    }

    /** No answer and an exception are not the provider saying more is coming: nothing waits for them. */
    @Test
    fun `a directory the provider gives no cursor for is not asked again and is told`() {
        deviceTree(mapOf("root" to root(), "doc:sub" to null))

        open()

        assertEquals(emptyList<Long>(), pauses)
        assertEquals(listOf(listOf(1, 0, 0)), leftOut)
        assertEquals("t", mirrorFile("top.txt").readText(), "the rest of the folder was not copied")
    }

    @Test
    fun `a directory whose listing throws is not asked again and is told`() {
        deviceTree(folder("a.txt"))
        every { resolver.query(match { it.toString() == "children:doc:sub" }, any(), any(), any(), any()) } throws
            SecurityException("revoked")

        open()

        assertEquals(emptyList<Long>(), pauses)
        assertEquals(listOf(listOf(1, 0, 0)), leftOut)
    }

    @Test
    fun `a failure three levels down counts only the folder that failed, not its ancestors`() {
        // The ancestors are recorded as unread too, for the delete guard, but each of them was read: one folder is told.
        val tree = mapOf(
            "root" to listOf(Child("a", isDirectory = true)),
            "doc:a" to listOf(Child("b", isDirectory = true)),
            "doc:b" to listOf(Child("c", isDirectory = true)),
            "doc:c" to null,
        )
        deviceTree(tree)

        open()

        assertEquals(listOf(listOf(1, 0, 0)), leftOut)
    }

    @Test
    fun `a document over the size limit is told, once, until the count changes`() {
        val big = Child("dump.sql", size = SafSyncEngine.MAX_FILE_SIZE + 1)
        deviceTree(mapOf("root" to listOf(big, Child("readme.md", contents = "r"))))
        val engine = newEngine()

        open(engine)
        assertEquals(listOf(listOf(0, 1, 0)), leftOut, "a document over the limit was not told of")

        open(engine)
        assertEquals(emptyList<List<Int>>(), leftOut, "the same document was told of again at the next open")

        deviceTree(mapOf("root" to listOf(big, Child("more.sql", size = SafSyncEngine.MAX_FILE_SIZE + 5), Child("readme.md", contents = "r"))))
        open(engine)
        assertEquals(listOf(listOf(0, 2, 0)), leftOut, "a second document over the limit was not told of")

        deviceTree(mapOf("root" to listOf(Child("readme.md", contents = "r"))))
        open(engine)
        assertEquals(emptyList<List<Int>>(), leftOut)

        deviceTree(mapOf("root" to listOf(big, Child("readme.md", contents = "r"))))
        open(engine)
        assertEquals(listOf(listOf(0, 1, 0)), leftOut, "a document that came back after the folder was clean was not told of")
    }

    @Test
    fun `a new engine tells of a document over the limit again`() {
        deviceTree(mapOf("root" to listOf(Child("dump.sql", size = SafSyncEngine.MAX_FILE_SIZE + 1))))
        open()
        assertEquals(listOf(listOf(0, 1, 0)), leftOut)

        open()

        assertEquals(listOf(listOf(0, 1, 0)), leftOut, "a screen made again was never told")
    }

    /**
     * The limit is a size a document may have, so one that has it is tried and not told of as left out. The fixture's
     * stream is shorter than the size it reports, so the copy fails, and that it failed is what shows it was tried:
     * a document skipped for its size is never counted among the copies that did not work.
     */
    @Test
    fun `a document exactly at the size limit is tried and not told of as over it`() {
        deviceTree(mapOf("root" to listOf(Child("exact.bin", contents = "x", size = SafSyncEngine.MAX_FILE_SIZE))))

        open()

        assertEquals(emptyList<List<Int>>(), leftOut, "a document exactly at the limit was said to be over it")
        assertEquals(1, notCopied, "a document exactly at the limit was skipped for its size")
    }

    @Test
    fun `names no path can carry, and a name the folder lists twice, are told as items left out`() {
        deviceTree(
            mapOf(
                "root" to listOf(
                    Child("a/b.txt", contents = "x", id = "doc:slash"),
                    Child("c\\d.txt", contents = "x", id = "doc:backslash"),
                    Child("x.txt", contents = "older", id = "doc:x1"),
                    Child("ok.txt", contents = "fine", id = "doc:ok"),
                    Child("x.txt", contents = "newer", id = "doc:x2"),
                    Child("x.txt", contents = "third", id = "doc:x3"),
                ),
            ),
        )

        open()

        // Two unsafe names, and the three documents sharing one name, none of which is shown.
        assertEquals(listOf(listOf(0, 0, 5)), leftOut)
        assertEquals(listOf("ok.txt"), mirror.list()!!.toList())
    }

    /** A name the editor cannot use is permanent, so it is told while it is news, like a file over the limit. */
    @Test
    fun `an unusable name is told once until the count changes`() {
        deviceTree(mapOf("root" to listOf(Child("a/b.txt", contents = "x", id = "doc:slash"))))
        val engine = newEngine()

        open(engine)
        assertEquals(listOf(listOf(0, 0, 1)), leftOut)

        open(engine)
        assertEquals(emptyList<List<Int>>(), leftOut)
    }

    @Test
    fun `everything that was left out is one notice`() {
        val tree = mapOf(
            "root" to root(Child("dump.sql", size = SafSyncEngine.MAX_FILE_SIZE + 1), Child("a/b.txt", id = "doc:slash")),
            "doc:sub" to null,
        )
        deviceTree(tree)

        open()

        assertEquals(listOf(listOf(1, 1, 1)), leftOut)
    }

    /** What is told of at every open, because an open can retry it, is not held back by what was told of before. */
    @Test
    fun `an unread folder is told at every open while a document over the limit is told once`() {
        val tree = mapOf(
            "root" to root(Child("dump.sql", size = SafSyncEngine.MAX_FILE_SIZE + 1)),
            "doc:sub" to null,
        )
        deviceTree(tree)
        val engine = newEngine()

        open(engine)
        assertEquals(listOf(listOf(1, 1, 0)), leftOut)

        open(engine)
        assertEquals(listOf(listOf(1, 0, 0)), leftOut, "the unread folder was not told again, or the big document was")
    }

    /** Directories skipped on purpose are the guard's, never a folder that could not be read. */
    @Test
    fun `a directory skipped on purpose is not a folder that could not be read`() {
        deviceTree(
            mapOf(
                "root" to listOf(Child("node_modules", isDirectory = true), Child(".git", isDirectory = true), Child("src", isDirectory = true)),
                "doc:src" to listOf(Child("main.kt", contents = "m", id = "doc:src/main.kt")),
            ),
        )

        open()

        assertEquals(emptyList<List<Int>>(), leftOut)
        assertEquals("m", mirrorFile("src/main.kt").readText())
    }

    @Test
    fun `a folder that opens whole says nothing`() {
        deviceTree(folder("a.txt"))

        open()

        assertEquals(emptyList<List<Int>>(), leftOut)
        assertEquals(emptyList<Long>(), pauses, "a whole answer was waited for")
    }
}
