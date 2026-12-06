package com.vscodroid.storage

import android.os.FileObserver
import io.mockk.unmockkAll
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * Folders renamed while watcher events were lost where one rename lies inside another: a folder moved into a folder
 * that is then renamed, out of one, inside one, into a folder made meanwhile, or onto the name another rename left.
 * The rescan sees only where each folder ended up, so the renames go to the device in an order it can carry out, each
 * from where the device holds the folder by then.
 */
open class SafNestedRenameTest {

    open val pathIds = false

    @TempDir
    lateinit var root: File

    private lateinit var mirror: File
    private val device = SafVirtualDevice(pathIds = pathIds)
    private lateinit var engine: SafSyncEngine
    private val kept = mutableListOf<String>()
    private val lost = mutableListOf<String>()
    private val incomplete = mutableListOf<String>()
    private val refused = mutableListOf<String>()

    @BeforeEach
    fun setUp() {
        mirror = File(root, "0123456789ab").apply { mkdirs() }
        engine = device.install(File(root, "files").apply { mkdirs() })
        engine.directoryWatchFactory = { _, _ ->
            object : OpenWatch {
                override fun start() = Unit
                override fun stop() = Unit
            }
        }
        engine.onKeptOnDevice = { file, _, _ -> kept += file.name }
        engine.onWriteBackFailed = { lost += it.name }
        engine.onRescanIncomplete = { incomplete += it.name }
        engine.onDeleteRefused = { refused += it.name }
    }

    @AfterEach
    fun tearDown() {
        engine.shutdown()
        File(mirror.path + SafSyncEngine.SYNCED_RECORD_SUFFIX).delete()
        File(mirror.path + SafSyncEngine.SORTED_RECORD_SUFFIX).delete()
        unmockkAll()
    }

    /** Opened and watched, with the watches a watched folder has, which are what tell where a folder went. */
    private fun open() {
        runBlocking { engine.initialSync(device.treeUri, mirror) { _, _ -> } }
        rescan()
        assertTrue(engine.session.queue.isEmpty(), "setup: a rescan of a folder nothing changed in sent something")
    }

    private fun rescan() {
        engine.isWatching = true
        engine.reconcileAfterOverflow(mirror, device.treeUri, engine.session)
    }

    private fun drain() = engine.runWriteBackLoop { false }

    private fun move(from: String, to: String) = assertTrue(File(mirror, from).renameTo(File(mirror, to)), "setup: mv $from $to")

    /**
     * Sends the first job queued the moment a listing finds a job for [name] queued, as the write-back thread takes it
     * while the rescan is still looking up what it sends next.
     */
    private fun sendEarly(name: String) {
        var sent = false
        device.onListed = {
            if (!sent && engine.session.pending().any { File(it.localPath).name == name }) {
                sent = true
                engine.session.take()?.let { job ->
                    try {
                        engine.processWriteBackImpl(engine.session, job)
                    } finally {
                        engine.session.finished()
                    }
                }
            }
        }
    }

    private fun assertNothingLostOrDeleted() {
        assertTrue(device.deleteCalls.isEmpty(), "the rescan deleted what had only been moved")
        assertTrue(
            kept.isEmpty() && lost.isEmpty() && incomplete.isEmpty() && refused.isEmpty(),
            "told of a kept, lost or refused file: $kept $lost $incomplete $refused",
        )
    }

    /** `mv r bb/r; mv bb cc`, set up. */
    private fun moveIntoAFolderThenRenameIt() {
        device.addFile("r/x.txt", "X")
        device.addFile("r/.git/config", "history")
        device.addFile("bb/y.txt", "Y")
        device.addFile("keep.txt", "K")
        open()
        move("r", "bb/r")
        move("bb", "cc")
    }

    private fun assertMovedIntoTheRenamedFolder() {
        assertEquals("history", device.text("cc/r/.git/config"), "the moved folder lost what the open never read")
        assertEquals("X", device.text("cc/r/x.txt"))
        assertEquals("Y", device.text("cc/y.txt"))
        assertEquals(1, device.count("cc/r"), "the device holds the moved folder twice")
        assertFalse(device.exists("r") || device.exists("bb"), "the device kept a folder where it was before")
        assertNothingLostOrDeleted()
    }

    /** `mkdir n; mv a/repo n/repo`, set up. */
    private fun moveIntoANewFolder() {
        device.addFile("a/repo/x.txt", "X")
        device.addFile("a/repo/.git/config", "history")
        device.addFile("a/keep.txt", "K")
        open()
        assertTrue(File(mirror, "n").mkdir())
        move("a/repo", "n/repo")
    }

    private fun assertMovedIntoTheNewFolder() {
        assertEquals("history", device.text("n/repo/.git/config"), "the moved folder lost what the open never read")
        assertEquals("X", device.text("n/repo/x.txt"))
        assertEquals(1, device.count("n/repo"), "the device holds the moved folder twice")
        assertFalse(device.exists("a/repo"), "the device kept the folder where it was before the move")
        assertEquals("K", device.text("a/keep.txt"))
        assertNothingLostOrDeleted()
    }

    @Test
    fun `a folder moved into a folder that was then renamed is moved on the device`() {
        device.addFile("a/repo/x.txt", "X")
        device.addFile("a/repo/.git/config", "history")
        device.addFile("a/keep.txt", "K")
        device.addFile("b/y.txt", "Y")
        open()
        move("a/repo", "b/repo")
        move("b", "c")

        rescan()
        drain()

        assertEquals("history", device.text("c/repo/.git/config"), "the moved folder lost what the open never read")
        assertEquals("X", device.text("c/repo/x.txt"))
        assertEquals("Y", device.text("c/y.txt"))
        assertFalse(device.exists("a/repo") || device.exists("b"), "the device kept a folder where it was before")
        assertEquals("K", device.text("a/keep.txt"))
        assertNothingLostOrDeleted()
    }

    @Test
    fun `a folder moved into a folder that was then renamed is moved there whichever name sorts first`() {
        moveIntoAFolderThenRenameIt()

        rescan()
        drain()

        assertMovedIntoTheRenamedFolder()
    }

    @Test
    fun `a folder moved into a renamed folder is not overtaken by that rename's job`() {
        moveIntoAFolderThenRenameIt()
        sendEarly("cc")

        rescan()
        drain()

        assertMovedIntoTheRenamedFolder()
    }

    @Test
    fun `a folder moved out of a folder that was then renamed is moved on the device`() {
        device.addFile("a/x/f.txt", "F")
        device.addFile("a/x/.git/config", "history")
        device.addFile("a/z.txt", "Z")
        open()
        move("a", "b")
        move("b/x", "y")

        rescan()
        drain()

        assertEquals("history", device.text("y/.git/config"), "the moved folder lost what the open never read")
        assertEquals("F", device.text("y/f.txt"))
        assertEquals("Z", device.text("b/z.txt"))
        assertFalse(device.exists("a") || device.exists("b/x"), "the device kept a folder where it was before")
        assertNothingLostOrDeleted()
    }

    @Test
    fun `a folder renamed inside a folder that was then renamed is renamed on the device`() {
        device.addFile("a/x/f.txt", "F")
        device.addFile("a/x/.git/config", "history")
        device.addFile("a/z.txt", "Z")
        open()
        move("a", "b")
        move("b/x", "b/y")

        rescan()
        drain()

        assertEquals("history", device.text("b/y/.git/config"), "the renamed folder lost what the open never read")
        assertEquals("F", device.text("b/y/f.txt"))
        assertEquals("Z", device.text("b/z.txt"))
        assertFalse(device.exists("a") || device.exists("b/x"), "the device kept a folder where it was before")
        assertNothingLostOrDeleted()
    }

    @Test
    fun `a file deleted in a folder renamed inside a renamed folder is deleted on the device`() {
        device.addFile("a/x/f.txt", "F")
        device.addFile("a/x/g.txt", "G")
        device.addFile("a/x/.git/config", "history")
        device.addFile("a/z.txt", "Z")
        open()
        move("a", "b")
        move("b/x", "b/y")
        assertTrue(File(mirror, "b/y/f.txt").delete())

        rescan()
        drain()

        assertFalse(device.exists("b/y/f.txt"), "the file deleted while events were lost is still on the device")
        assertEquals("G", device.text("b/y/g.txt"))
        assertEquals("history", device.text("b/y/.git/config"), "the renamed folder lost what the open never read")
        assertFalse(device.exists("a") || device.exists("b/x"), "the device kept a folder where it was before")
        assertTrue(kept.isEmpty() && lost.isEmpty() && refused.isEmpty(), "told of a kept, lost or refused file: $kept $lost $refused")
    }

    @Test
    fun `a folder made at the old name of a folder renamed inside a renamed folder is made on the device`() {
        device.addFile("a/x/f.txt", "F")
        device.addFile("a/x/.git/config", "history")
        device.addFile("a/z.txt", "Z")
        open()
        move("a", "b")
        move("b/x", "b/y")
        assertTrue(File(mirror, "b/x").mkdir())
        File(mirror, "b/x/new.txt").writeText("N")

        rescan()
        drain()

        assertEquals("history", device.text("b/y/.git/config"), "the renamed folder lost what the open never read")
        assertEquals("F", device.text("b/y/f.txt"))
        assertEquals("N", device.text("b/x/new.txt"), "the folder made at the old name did not reach the device")
        assertFalse(device.exists("b/y/new.txt"), "what was made in the new folder went into the renamed one")
        assertFalse(device.exists("b/x/.git") || device.exists("b/x/f.txt"), "the new folder holds what the rename took away")
        assertFalse(device.exists("a"), "the device kept a folder where it was before")
        assertNothingLostOrDeleted()
    }

    /** Folders [names], each with its own file and history, opened. */
    private fun foldersWithHistory(vararg names: String) {
        for (name in names) {
            device.addFile("$name/${File(name).name}.txt", name.uppercase())
            device.addFile("$name/.git/config", "history of $name")
        }
        device.addFile("keep.txt", "K")
        open()
    }

    /** The folder that was [was] is at [now] on the device, whole and alone. */
    private fun assertFolderAt(now: String, was: String) {
        assertEquals("history of $was", device.text("$now/.git/config"), "the folder now at $now lost its own history")
        assertEquals(listOf(".git", "${File(was).name}.txt"), device.childNames(now), "$now holds another folder's files")
        assertEquals(was.uppercase(), device.text("$now/${File(was).name}.txt"))
    }

    @Test
    fun `two folders that swapped names while events were lost each keep their own history`() {
        foldersWithHistory("a", "b")
        move("a", "tmp")
        move("b", "a")
        move("tmp", "b")

        rescan()
        drain()

        assertFolderAt("a", was = "b")
        assertFolderAt("b", was = "a")
        assertEquals(listOf("a", "b", "keep.txt"), device.childNames(""), "the device kept a folder by another name")
        assertNothingLostOrDeleted()
    }

    @Test
    fun `the record of an unfinished write follows its folder through a swap of names`() {
        foldersWithHistory("a", "b")
        assertEquals(true, engine.recordUploadIntentIfAbsent(File(mirror, "a/a.txt").absolutePath))
        move("a", "tmp")
        move("b", "a")
        move("tmp", "b")

        rescan()

        assertEquals(setOf(File(mirror, "b/a.txt").absolutePath), engine.uploadsInFlight())
    }

    @Test
    fun `three folders that passed their names round while events were lost each keep their own history`() {
        foldersWithHistory("a", "b", "c")
        move("a", "t")
        move("b", "a")
        move("c", "b")
        move("t", "c")

        rescan()
        drain()

        assertFolderAt("a", was = "b")
        assertFolderAt("b", was = "c")
        assertFolderAt("c", was = "a")
        assertEquals(listOf("a", "b", "c", "keep.txt"), device.childNames(""), "the device kept a folder by another name")
        assertNothingLostOrDeleted()
    }

    @Test
    fun `two folders that swapped names inside a folder renamed while events were lost each keep their own history`() {
        // A file of its own tells the outer folder's rename from a folder deleted and another made.
        device.addFile("p/p.txt", "P")
        foldersWithHistory("p/a", "p/b")
        move("p", "q")
        move("q/a", "q/tmp")
        move("q/b", "q/a")
        move("q/tmp", "q/b")

        rescan()
        drain()

        assertFolderAt("q/a", was = "p/b")
        assertFolderAt("q/b", was = "p/a")
        assertEquals(listOf("a", "b", "p.txt"), device.childNames("q"), "the device kept a folder by another name")
        assertFalse(device.exists("p"), "the device kept the renamed folder where it was")
        assertNothingLostOrDeleted()
    }

    @Test
    fun `a folder with history of its own whose folders swapped names while it was renamed takes the history along`() {
        device.addFile("p/.git/config", "history of p")
        foldersWithHistory("p/a", "p/b")
        move("p", "q")
        move("q/a", "q/tmp")
        move("q/b", "q/a")
        move("q/tmp", "q/b")

        rescan()
        drain()

        assertEquals("history of p", device.text("q/.git/config"), "the history stayed under the folder's old name")
        assertFolderAt("q/a", was = "p/b")
        assertFolderAt("q/b", was = "p/a")
        assertFalse(device.exists("p"), "the device kept the renamed folder where it was")
        assertNothingLostOrDeleted()
    }

    @Test
    fun `two folders that swapped names inside a folder renamed while events were lost leave nothing at its old name`() {
        // No file of its own: nothing proves the outer rename, and its folders' renames carry what it held.
        foldersWithHistory("p/a", "p/b")
        move("p", "q")
        move("q/a", "q/tmp")
        move("q/b", "q/a")
        move("q/tmp", "q/b")

        rescan()
        drain()

        assertFolderAt("q/a", was = "p/b")
        assertFolderAt("q/b", was = "p/a")
        assertFalse(device.exists("p"), "the device kept the renamed folder where it was")
        assertTrue(
            kept.isEmpty() && lost.isEmpty() && incomplete.isEmpty() && refused.isEmpty(),
            "told of a kept, lost or refused file: $kept $lost $incomplete $refused",
        )
    }

    @Test
    fun `a folder made in one of two folders that swapped names is sent once with the folder it is in`() {
        foldersWithHistory("a", "b")
        move("a", "tmp")
        move("b", "a")
        move("tmp", "b")
        assertTrue(File(mirror, "a/new").mkdir())
        File(mirror, "a/new/n.txt").writeText("N")

        rescan()
        drain()

        assertEquals("N", device.text("a/new/n.txt"))
        assertEquals(1, device.count("a/new"), "the device holds the new folder twice")
        assertEquals("history of b", device.text("a/.git/config"))
        assertFolderAt("b", was = "a")
        assertNothingLostOrDeleted()
    }

    @Test
    fun `a folder renamed while events were lost onto the name a queued rename leaves is renamed on the device`() {
        foldersWithHistory("dist", "next")
        move("dist", "dist.old")
        engine.handleMirrorEvent(FileObserver.MOVED_FROM or SafSyncEngine.IN_ISDIR, File(mirror, "dist"), mirror, device.treeUri)
        engine.handleMirrorEvent(FileObserver.MOVED_TO or SafSyncEngine.IN_ISDIR, File(mirror, "dist.old"), mirror, device.treeUri)
        move("next", "dist")

        rescan()
        drain()

        assertFolderAt("dist.old", was = "dist")
        assertFolderAt("dist", was = "next")
        assertEquals(listOf("dist", "dist.old", "keep.txt"), device.childNames(""), "the device kept a folder by another name")
        assertNothingLostOrDeleted()
    }

    @Test
    fun `a folder deleted while events were lost after a folder in it was moved out is deleted on the device`() {
        device.addFile("p/x.txt", "X")
        device.addFile("p/a/a.txt", "A")
        device.addFile("p/a/.git/config", "history")
        device.addFile("keep.txt", "K")
        open()
        move("p/a", "q")
        assertTrue(File(mirror, "p").deleteRecursively())

        rescan()
        drain()

        assertFalse(device.exists("p"), "the folder deleted while events were lost is still on the device")
        assertEquals("history", device.text("q/.git/config"), "the moved folder lost what the open never read")
        assertEquals("A", device.text("q/a.txt"))
        assertEquals("K", device.text("keep.txt"))
        assertTrue(
            kept.isEmpty() && lost.isEmpty() && incomplete.isEmpty() && refused.isEmpty(),
            "told of a kept, lost or refused file: $kept $lost $incomplete $refused",
        )
    }

    @Test
    fun `a folder moved into a folder made while events were lost is moved on the device`() {
        moveIntoANewFolder()

        rescan()
        drain()

        assertMovedIntoTheNewFolder()
    }

    @Test
    fun `a folder moved into a new folder is not overtaken by that folder's create`() {
        moveIntoANewFolder()
        sendEarly("n")

        rescan()
        drain()

        assertMovedIntoTheNewFolder()
    }

    @Test
    fun `a folder moved into a folder made inside a renamed folder is moved on the device`() {
        device.addFile("r/x.txt", "X")
        device.addFile("r/.git/config", "history")
        device.addFile("bb/y.txt", "Y")
        open()
        move("bb", "cc")
        assertTrue(File(mirror, "cc/sub").mkdir())
        move("r", "cc/sub/r")

        rescan()
        drain()

        assertEquals("history", device.text("cc/sub/r/.git/config"), "the moved folder lost what the open never read")
        assertEquals("X", device.text("cc/sub/r/x.txt"))
        assertEquals("Y", device.text("cc/y.txt"))
        assertEquals(1, device.count("cc/sub/r"), "the device holds the moved folder twice")
        assertFalse(device.exists("r") || device.exists("bb"), "the device kept a folder where it was before")
        assertNothingLostOrDeleted()
    }

    @Test
    fun `a folder renamed onto the name another renamed folder left is renamed on the device`() {
        device.addFile("dist/a.txt", "A")
        device.addFile("dist/.git/config", "old history")
        device.addFile("next/b.txt", "B")
        device.addFile("next/.git/config", "new history")
        open()
        move("dist", "dist.old")
        move("next", "dist")

        rescan()
        drain()

        assertEquals("old history", device.text("dist.old/.git/config"))
        assertEquals("A", device.text("dist.old/a.txt"))
        assertEquals("new history", device.text("dist/.git/config"), "the folder renamed onto the name lost what the open never read")
        assertEquals("B", device.text("dist/b.txt"))
        assertFalse(device.exists("next") || device.exists("dist (1)"), "the device kept or made up a name")
        assertNothingLostOrDeleted()
    }

    @Test
    fun `a folder moved into a folder made at a renamed folder's old name is moved on the device`() {
        device.addFile("repo/a.txt", "A")
        device.addFile("repo/.git/config", "old history")
        device.addFile("x/b.txt", "B")
        device.addFile("x/.git/config", "new history")
        open()
        move("repo", "repo.bak")
        assertTrue(File(mirror, "repo").mkdir())
        move("x", "repo/x")

        rescan()
        drain()

        assertEquals("old history", device.text("repo.bak/.git/config"))
        assertEquals("A", device.text("repo.bak/a.txt"))
        assertEquals("new history", device.text("repo/x/.git/config"), "the moved folder lost what the open never read")
        assertEquals("B", device.text("repo/x/b.txt"))
        assertFalse(device.exists("repo/.git") || device.exists("repo/a.txt"), "the new folder holds what the rename took away")
        assertFalse(device.exists("x") || device.exists("repo.bak/x"), "the moved folder is not where it was moved to")
        assertNothingLostOrDeleted()
    }
}

/** The same cases on a provider whose document ids are paths, as external storage's are. */
class SafNestedRenamePathIdTest : SafNestedRenameTest() {
    // A getter: the base class builds its device before a subclass's own fields are set.
    override val pathIds get() = true
}
