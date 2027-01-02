package com.vscodroid.storage

import android.os.FileObserver
import io.mockk.every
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
import java.security.MessageDigest

/**
 * What the rescan after lost watcher events puts right.
 *
 * `FileObserver` never delivers the kernel's own overflow (its event carries watch descriptor -1, and the observer
 * registry holds no entry for that), so the one live trigger is this engine's own queue of observed events being
 * full. The rescan that followed compared the first 2000 entries of the mirror with the record and never looked for
 * a deletion: on a mirror past that size files were never sent, and a file deleted in the editor stayed on the
 * device and came back at the next open.
 *
 * Driven through [SafSyncEngine.reconcileAfterOverflow] on an engine that opened the folder for real, so the record,
 * the document cache and the digests are what an open leaves.
 */
open class SafLostEventRecoveryTest {

    open val pathIds = false

    @TempDir
    lateinit var root: File

    private lateinit var mirror: File
    private lateinit var filesDir: File
    private val device = SafVirtualDevice(pathIds = pathIds)
    private lateinit var engine: SafSyncEngine

    /** What the engine kept on the device instead of deleting, by name and whether it was a folder. */
    private val kept = mutableListOf<Pair<String, Boolean>>()
    private val incomplete = mutableListOf<String>()

    @BeforeEach
    fun setUp() {
        mirror = File(root, "0123456789ab").apply { mkdirs() }
        filesDir = File(root, "files").apply { mkdirs() }
        engine = device.install(filesDir)
        engine.directoryWatchFactory = { _, _ ->
            object : OpenWatch {
                override fun start() = Unit
                override fun stop() = Unit
            }
        }
        engine.onKeptOnDevice = { file, isDirectory, _ -> kept += file.name to isDirectory }
        engine.onRescanIncomplete = { incomplete += it.name }
    }

    @AfterEach
    fun tearDown() {
        engine.shutdown()
        File(mirror.path + SafSyncEngine.SYNCED_RECORD_SUFFIX).delete()
        File(mirror.path + SafSyncEngine.SORTED_RECORD_SUFFIX).delete()
        unmockkAll()
    }

    private fun open() = runBlocking { engine.initialSync(device.treeUri, mirror) { _, _ -> } }

    /** The folder is being watched, as it is once an open has finished. */
    private fun rescan() {
        engine.isWatching = true
        engine.reconcileAfterOverflow(mirror, device.treeUri, engine.session)
    }

    private fun drain() = engine.runWriteBackLoop { false }

    private fun queued() = engine.session.queue.map { it.type to File(it.localPath).name }

    @Test
    fun `a file past the two thousandth entry is sent after lost events`() {
        // Sorted by name inside one directory, so the three that differ come after the first 2000 entries.
        val names = (0 until 2105).map { "f%04d".format(it) }
        names.forEach { File(mirror, it).writeText("v$it") }
        File(mirror.path + SafSyncEngine.SYNCED_RECORD_SUFFIX).writeText(
            (listOf(SafSyncEngine.RECORD_HEADER) + names.take(2103).map {
                val digest = MessageDigest.getInstance("SHA-256").digest("v$it".toByteArray())
                SafSyncEngine.recordLine(engine.identityLine(it, File(mirror, it)), digest)
            }).joinToString("\n"),
        )
        File(mirror, "f2102").writeText("edited while events were lost")
        engine.resetCache(device.treeUri)

        rescan()

        assertEquals(
            setOf("f2102", "f2103", "f2104"), queued().map { it.second }.toSet(),
            "files past the first 2000 entries of the mirror were never compared with the record, so a save " +
                "or a new file there was never sent after the events were lost",
        )
        assertTrue(incomplete.isEmpty(), "told of an incomplete rescan that completed")
    }

    @Test
    fun `a file deleted while events were lost is deleted on the device`() {
        device.addFile("a.txt", "A")
        val b = device.addFile("b.txt", "B")
        device.addFile("keep.txt", "K")
        open()
        assertTrue(File(mirror, "b.txt").delete())

        rescan()
        assertEquals(listOf(SyncType.DELETE to "b.txt"), queued())
        drain()

        assertEquals(listOf(b), device.deleteCalls, "the deletion made while events were lost never reached the device")
        assertFalse(device.exists("b.txt"))
        assertTrue(device.exists("a.txt") && device.exists("keep.txt"), "the rescan deleted a file nobody deleted")
        assertTrue(kept.isEmpty() && incomplete.isEmpty())
    }

    @Test
    fun `a deleted file another app changed is kept on the device and said so`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        open()
        device.editElsewhere("b.txt", "another app's edit")
        assertTrue(File(mirror, "b.txt").delete())

        rescan()
        drain()

        assertTrue(device.deleteCalls.isEmpty(), "a rescan deleted a document whose bytes it had not proved unchanged")
        assertEquals("another app's edit", device.text("b.txt"))
        assertEquals(listOf("b.txt" to false), kept)
    }

    @Test
    fun `a deletion the editor already sent is not sent again`() {
        device.addFile("a.txt", "A")
        val b = device.addFile("b.txt", "B")
        open()
        assertTrue(File(mirror, "b.txt").delete())
        engine.handleMirrorEvent(FileObserver.DELETE, File(mirror, "b.txt"), mirror, device.treeUri)
        drain()
        assertEquals(listOf(b), device.deleteCalls, "setup: the event's own delete did not reach the device")

        rescan()
        drain()

        assertEquals(listOf(b), device.deleteCalls, "a delete the engine had already sent was sent a second time")
        assertTrue(kept.isEmpty(), "the second delete found the document gone and told of a kept file")
    }

    @Test
    fun `a folder deleted while events were lost is deleted as a folder after its files`() {
        device.addFile("dir/a.txt", "A")
        device.addFile("dir/b.txt", "B")
        device.addFile("keep.txt", "K")
        open()
        assertTrue(File(mirror, "dir").deleteRecursively())

        rescan()
        val sent = queued()

        assertEquals(
            setOf(SyncType.DELETE to "a.txt", SyncType.DELETE to "b.txt", SyncType.DELETE to "dir"), sent.toSet(),
        )
        assertEquals("dir", sent.last().second, "the folder was deleted before the files in it were")
        drain()

        assertFalse(device.exists("dir"), "the folder deleted while events were lost is still on the device")
        assertTrue(device.exists("keep.txt"))
        assertTrue(kept.isEmpty() && incomplete.isEmpty())
    }

    @Test
    fun `a folder holding a file another app changed is kept, with that file`() {
        device.addFile("dir/a.txt", "A")
        device.addFile("dir/b.txt", "B")
        open()
        device.editElsewhere("dir/b.txt", "another app's edit")
        assertTrue(File(mirror, "dir").deleteRecursively())

        rescan()
        drain()

        assertFalse(device.exists("dir/a.txt"), "the unchanged file was kept as well")
        assertEquals("another app's edit", device.text("dir/b.txt"), "a rescan deleted a file another app had changed")
        assertTrue(device.exists("dir"), "the folder went with a file that was kept")
        assertEquals(setOf("b.txt" to false, "dir" to true), kept.toSet())
    }

    @Test
    fun `an empty folder deleted while events were lost is deleted on the device`() {
        val empty = device.addDir("empty")
        device.addFile("keep.txt", "K")
        open()
        rescan()
        assertTrue(File(mirror, "empty").delete())

        rescan()
        drain()

        assertEquals(listOf(empty), device.deleteCalls, "the empty folder deleted while events were lost stayed on the device")
        assertEquals("K", device.text("keep.txt"))
        assertTrue(kept.isEmpty() && incomplete.isEmpty())
    }

    @Test
    fun `empty folders inside one another deleted while events were lost go with one delete`() {
        device.addDir("e/f/g")
        val outer = checkNotNull(device.find("e")).id
        device.addFile("keep.txt", "K")
        open()
        rescan()
        assertTrue(File(mirror, "e").deleteRecursively())

        rescan()
        drain()

        assertEquals(listOf(outer), device.deleteCalls, "the folders were not deleted by one delete of the outermost")
        assertFalse(device.exists("e"))
        assertTrue(kept.isEmpty() && incomplete.isEmpty())
    }

    @Test
    fun `folders inside one another deleted while events were lost, kept for what the open never read, are told of once`() {
        device.addFile("e/f/g/.git/config", "history")
        device.addFile("keep.txt", "K")
        open()
        rescan()
        assertTrue(File(mirror, "e").deleteRecursively())

        rescan()
        drain()

        assertEquals("history", device.text("e/f/g/.git/config"), "what the open never read was deleted")
        assertEquals(listOf("e" to true), kept, "each folder of the one deleted was told of on its own")
    }

    @Test
    fun `an empty folder renamed while events were lost ends at its new name alone`() {
        device.addDir("tmp")
        device.addFile("keep.txt", "K")
        open()
        rescan()
        assertTrue(File(mirror, "tmp").renameTo(File(mirror, "tmp2")))

        rescan()
        drain()

        assertFalse(device.exists("tmp"), "the device kept the empty folder under the name it had before")
        assertEquals(true, device.find("tmp2")?.isDirectory, "the folder at its new name did not reach the device")
        assertTrue(kept.isEmpty() && incomplete.isEmpty())
    }

    @Test
    fun `a folder renamed over an empty one while events were lost takes its place on the device`() {
        val unsent = ArrayList<String>()
        engine.onDeleteRefused = { unsent += it.name }
        engine.onWriteBackFailed = { unsent += it.name }
        device.addFile("repo/a.txt", "A")
        device.addFile("repo/.git/config", "history")
        device.addDir("empty")
        device.addFile("keep.txt", "K")
        open()
        rescan()
        assertTrue(File(mirror, "repo").renameTo(File(mirror, "empty")))

        rescan()
        drain()

        assertFalse(device.exists("repo"), "the device kept the folder under the name it had before the rename")
        assertEquals("history", device.text("empty/.git/config"), "the folder at its new name lost what the open never read")
        assertEquals("A", device.text("empty/a.txt"))
        assertEquals(1, device.count("empty"), "the device holds two folders of that name")
        assertFalse(device.exists("empty (1)"), "the device made up a name")
        assertTrue(kept.isEmpty() && incomplete.isEmpty() && unsent.isEmpty(), "told of a kept or unsent folder: $kept $incomplete $unsent")
        assertEquals(emptyList<PendingDelete>(), engine.pendingRemovals(), "a line was left for the folder replaced")
    }

    /** `rm -r dist; mv dist.new dist` while events were lost, where dist held [file] and keep.txt stands. */
    private fun removedAndRenamedOverWhileLost(file: String) {
        val unsent = ArrayList<String>()
        engine.onDeleteRefused = { unsent += it.name }
        engine.onWriteBackFailed = { unsent += it.name }
        device.addFile("dist/$file", "old")
        device.addFile("dist.new/a.txt", "new")
        // Unchanged, so the record's row for it proves the rename.
        device.addFile("dist.new/b.txt", "B")
        device.addFile("dist.new/.git/config", "history")
        device.addFile("keep.txt", "K")
        open()
        rescan()
        assertTrue(File(mirror, "dist").deleteRecursively())
        assertTrue(File(mirror, "dist.new").renameTo(File(mirror, "dist")))

        rescan()
        drain()

        assertFalse(device.exists("dist.new"), "the device kept the folder under the name it had before the rename")
        assertEquals("history", device.text("dist/.git/config"), "the folder at its new name lost what the open never read")
        assertEquals("new", device.text("dist/a.txt"))
        assertEquals("B", device.text("dist/b.txt"))
        assertEquals(1, device.count("dist"), "the device holds two folders of that name")
        assertTrue(kept.isEmpty() && incomplete.isEmpty() && unsent.isEmpty(), "told of a kept or unsent folder: $kept $incomplete $unsent")
        assertEquals(emptyList<PendingDelete>(), engine.pendingRemovals(), "a line was left for what was replaced")
    }

    @Test
    fun `a folder renamed onto one removed while events were lost takes its place on the device`() {
        removedAndRenamedOverWhileLost("old.txt")

        assertEquals(listOf(".git", "a.txt", "b.txt"), device.childNames("dist"))
    }

    @Test
    fun `a folder renamed onto one removed while events were lost, that held a file of the same name, takes its place`() {
        removedAndRenamedOverWhileLost("a.txt")
    }

    /** The folder removed stays where it holds another app's file, and the removed one goes from it all the same. */
    @Test
    fun `a folder renamed onto one removed while events were lost, that another app filled, keeps what it added`() {
        val unsent = ArrayList<String>()
        engine.onDeleteRefused = { unsent += it.name }
        engine.onWriteBackFailed = { unsent += it.name }
        val old = device.addFile("dist/old.txt", "old")
        device.addFile("dist.new/a.txt", "new")
        device.addFile("dist.new/b.txt", "B")
        device.addFile("keep.txt", "K")
        open()
        rescan()
        assertTrue(File(mirror, "dist").deleteRecursively())
        assertTrue(File(mirror, "dist.new").renameTo(File(mirror, "dist")))
        device.addFile("dist/theirs.txt", "another app's")

        rescan()
        drain()

        assertEquals("another app's", device.text("dist/theirs.txt"), "the file another app put there was removed")
        assertEquals("new", device.text("dist/a.txt"), "the folder renamed there did not reach the device")
        assertFalse(device.exists("dist/old.txt"), "the file removed is still on the device")
        assertEquals(listOf(old), device.deleteCalls, "the file removed was not removed by one delete")
        assertTrue(kept.isEmpty() && incomplete.isEmpty() && unsent.isEmpty(), "told $kept $incomplete $unsent")
        assertEquals(emptyList<PendingDelete>(), engine.pendingRemovals(), "a line was left for what was replaced")
    }

    /** `rm dist; mv dist.new dist` where `dist` was a file, while events were lost. */
    @Test
    fun `a folder renamed onto a file removed while events were lost takes its place on the device`() {
        val unsent = ArrayList<String>()
        engine.onDeleteRefused = { unsent += it.name }
        engine.onWriteBackFailed = { unsent += it.name }
        device.addFile("dist", "built")
        device.addFile("dist.new/a.txt", "new")
        device.addFile("dist.new/.git/config", "history")
        device.addFile("keep.txt", "K")
        open()
        rescan()
        assertTrue(File(mirror, "dist").delete())
        assertTrue(File(mirror, "dist.new").renameTo(File(mirror, "dist")))

        rescan()
        drain()

        assertFalse(device.exists("dist.new"), "the device kept the folder under the name it had before the rename")
        assertEquals(listOf(".git", "a.txt"), device.childNames("dist"), "the folder renamed there did not take the name")
        assertEquals("history", device.text("dist/.git/config"))
        assertTrue(kept.isEmpty() && incomplete.isEmpty() && unsent.isEmpty(), "told $kept $incomplete $unsent")
        assertEquals(emptyList<PendingDelete>(), engine.pendingRemovals(), "a line was left for what was replaced")
    }

    /** What another app put at the new name, which nothing here removed, keeps the folder from going there. */
    @Test
    fun `a folder renamed onto a file another app put there while events were lost leaves the file`() {
        val unsent = ArrayList<String>()
        engine.onDeleteRefused = { unsent += it.name }
        engine.onWriteBackFailed = { unsent += it.name }
        device.addFile("repo/a.txt", "A")
        device.addFile("repo/.git/config", "history")
        device.addFile("keep.txt", "K")
        open()
        rescan()
        device.addFile("x", "another app's")
        assertTrue(File(mirror, "repo").renameTo(File(mirror, "x")))

        rescan()
        drain()

        assertEquals("another app's", device.text("x"), "the file another app put there was lost")
        assertEquals("history", device.text("repo/.git/config"), "the history was lost")
        assertEquals("A", device.text("repo/a.txt"))
        assertFalse(kept.isEmpty() && unsent.isEmpty(), "the person was told nothing")
        assertEquals(
            emptyList<PendingDelete>(), engine.pendingRemovals().filter { it.movedTo == null },
            "a removal was left for a later open to send",
        )
    }

    /** `rm out; mkdir out` and a file in it, where `out` was a file, while events were lost. */
    @Test
    fun `a file replaced by a folder while events were lost is replaced on the device`() {
        replacedWhileLost("out") {
            assertTrue(File(mirror, "out").delete())
            assertTrue(File(mirror, "out").mkdir())
            File(mirror, "out/n.txt").writeText("N")
        }

        assertEquals("N", device.text("out/n.txt"))
    }

    /** `rm -r out; echo > out`, where `out` was a folder, while events were lost. */
    @Test
    fun `a folder replaced by a file while events were lost is replaced on the device`() {
        replacedWhileLost("out/a.txt") {
            assertTrue(File(mirror, "out").deleteRecursively())
            File(mirror, "out").writeText("F")
        }

        assertEquals(false, device.find("out")?.isDirectory, "the device still holds the folder")
        assertEquals("F", device.text("out"))
    }

    private fun replacedWhileLost(file: String, replace: () -> Unit) {
        val unsent = ArrayList<String>()
        engine.onDeleteRefused = { unsent += it.name }
        engine.onWriteBackFailed = { unsent += it.name }
        device.addFile(file, "A")
        device.addFile("keep.txt", "K")
        open()
        rescan()
        replace()

        rescan()
        drain()

        assertEquals(1, device.count("out"), "the device holds two documents of that name")
        assertTrue(kept.isEmpty() && incomplete.isEmpty() && unsent.isEmpty(), "told $kept $incomplete $unsent")
        assertEquals(emptyList<PendingDelete>(), engine.pendingRemovals(), "a line was left for what was replaced")
    }

    @Test
    fun `a removal the device declined is not told of again when a folder is renamed over where it was`() {
        device.addFile("dist/x.txt", "x")
        device.addFile("dist.new/a.txt", "new")
        device.addFile("keep.txt", "K")
        open()
        rescan()
        device.editElsewhere("dist/x.txt", "changed elsewhere")
        assertTrue(File(mirror, "dist/x.txt").delete())
        rescan()
        drain()
        assertEquals(listOf("x.txt" to false), kept, "precondition: the removal was not declined")
        assertTrue(File(mirror, "dist").delete())
        assertTrue(File(mirror, "dist.new").renameTo(File(mirror, "dist")))

        rescan()
        drain()

        assertEquals(listOf("x.txt" to false), kept, "the removal declined was told of again")
        assertEquals("changed elsewhere", device.text("dist/x.txt"))
        assertEquals("new", device.text("dist/a.txt"))
    }

    @Test
    fun `a removal still to be sent is not queued again when a folder is renamed over where it was`() {
        device.addFile("dist/x.txt", "x")
        device.addFile("dist.new/a.txt", "new")
        device.addFile("keep.txt", "K")
        open()
        rescan()
        val x = File(mirror, "dist/x.txt")
        assertTrue(x.delete())
        // Heard before the events were lost, and not yet sent.
        engine.handleMirrorEvent(FileObserver.DELETE, x, mirror, device.treeUri)
        assertTrue(File(mirror, "dist").delete())
        assertTrue(File(mirror, "dist.new").renameTo(File(mirror, "dist")))

        rescan()

        assertEquals(1, queued().count { it == SyncType.DELETE to "x.txt" }, "the removal was queued twice: ${queued()}")
        drain()
        assertEquals(listOf("a.txt"), device.childNames("dist"))
        assertTrue(kept.isEmpty() && incomplete.isEmpty(), "told $kept $incomplete")
    }

    /** `mv dist dist.old; mv next dist` while events were lost: what went with the first stays on the device. */
    @Test
    fun `a folder put at a name another was swapped out of while events were lost leaves that folder's files`() {
        val unsent = ArrayList<String>()
        engine.onDeleteRefused = { unsent += it.name }
        engine.onWriteBackFailed = { unsent += it.name }
        device.addFile("dist/LICENSE", "L")
        device.addFile("dist/a.txt", "A")
        device.addFile("next/b.txt", "B")
        device.addFile("keep.txt", "K")
        open()
        rescan()
        assertTrue(File(mirror, "dist").renameTo(File(mirror, "dist.old")))
        assertTrue(File(mirror, "next").renameTo(File(mirror, "dist")))

        rescan()
        drain()

        assertEquals("L", device.text("dist.old/LICENSE"), "a file that went with the folder renamed away was removed")
        assertEquals("A", device.text("dist.old/a.txt"))
        assertEquals("B", device.text("dist/b.txt"))
        assertEquals(listOf("b.txt"), device.childNames("dist"))
        assertTrue(device.deleteCalls.isEmpty(), "something was deleted: ${device.deleteCalls}")
        assertTrue(kept.isEmpty() && incomplete.isEmpty() && unsent.isEmpty(), "told $kept $incomplete $unsent")
        assertEquals(emptyList<PendingDelete>(), engine.pendingRemovals(), "a line was left for what was renamed")
    }

    @Test
    fun `a folder renamed over the folder it was taken out of while events were lost takes its place on the device`() {
        device.addFile("pkg/inner/a.txt", "A")
        device.addFile("pkg/inner/.git/config", "history")
        device.addFile("keep.txt", "K")
        open()
        rescan()
        assertTrue(File(mirror, "pkg/inner").renameTo(File(mirror, "tmp")))
        assertTrue(File(mirror, "tmp").renameTo(File(mirror, "pkg")))

        rescan()
        drain()

        assertEquals("history", device.text("pkg/.git/config"), "the folder at its new name lost what the open never read")
        assertEquals("A", device.text("pkg/a.txt"))
        assertEquals(listOf("keep.txt", "pkg"), device.childNames(""))
        assertEquals(listOf(".git", "a.txt"), device.childNames("pkg"))
        assertTrue(kept.isEmpty() && incomplete.isEmpty(), "told of a kept folder or an incomplete rescan: $kept $incomplete")
        assertEquals(emptyList<PendingDelete>(), engine.pendingRemovals(), "a line was left for what was moved out")
    }

    @Test
    fun `a folder holding only what the open never read, renamed while events were lost, is kept and said so where the folders carry no tag`() {
        device.addFile("repo/.git/config", "history")
        device.addFile("keep.txt", "K")
        open()
        rescan()
        // Nothing the record names is under it, so nothing tells the rename from a folder removed and another made.
        assertTrue(File(mirror, "repo").renameTo(File(mirror, "repo2")))

        rescan()
        drain()

        assertEquals("history", device.text("repo/.git/config"), "what the open never read was deleted")
        assertEquals(true, device.find("repo2")?.isDirectory, "the folder at its new name did not reach the device")
        assertEquals(listOf("repo" to true), kept, "the folder kept for what the open never read was not told of")
    }

    @Test
    fun `an empty folder another app put a file in, deleted while events were lost, is kept and said so`() {
        device.addDir("empty")
        open()
        rescan()
        device.addFile("empty/theirs.txt", "another app's file")
        assertTrue(File(mirror, "empty").delete())

        rescan()
        drain()

        assertEquals("another app's file", device.text("empty/theirs.txt"), "a rescan deleted a file it never read")
        assertEquals(listOf("empty" to true), kept)
    }

    @Test
    fun `an empty folder deleted in a folder renamed while events were lost is deleted at the new name`() {
        device.addFile("repo/a.txt", "A")
        device.addFile("repo/.git/config", "history")
        device.addDir("repo/empty")
        open()
        rescan()
        assertTrue(File(mirror, "repo").renameTo(File(mirror, "repo2")))
        assertTrue(File(mirror, "repo2/empty").delete())

        rescan()
        drain()

        assertFalse(device.exists("repo2/empty"), "the empty folder deleted while events were lost stayed on the device")
        assertFalse(device.exists("repo"), "the device kept the folder under the name it had before the rename")
        assertEquals("history", device.text("repo2/.git/config"))
        assertEquals("A", device.text("repo2/a.txt"))
        assertTrue(kept.isEmpty() && incomplete.isEmpty())
    }

    @Test
    fun `a folder whose only folder was moved out while events were lost is deleted on the device`() {
        device.addFile("p/a/a.txt", "A")
        device.addFile("p/a/.git/config", "history")
        device.addFile("keep.txt", "K")
        open()
        rescan()
        assertTrue(File(mirror, "p/a").renameTo(File(mirror, "r")))
        assertTrue(File(mirror, "p").delete())

        rescan()
        drain()

        assertFalse(device.exists("p"), "the folder deleted while events were lost stayed on the device")
        assertEquals("history", device.text("r/.git/config"), "the moved folder lost what the open never read")
        assertEquals("A", device.text("r/a.txt"))
        assertTrue(kept.isEmpty() && incomplete.isEmpty())
    }

    @Test
    fun `a file that is only between an unlink and a create is not deleted`() {
        device.addFile("b.txt", "B")
        open()
        assertTrue(File(mirror, "b.txt").delete())

        rescan()
        // The tool that unlinked it writes it again before the write-back thread reaches the job.
        File(mirror, "b.txt").writeText("B again")
        drain()

        assertTrue(device.deleteCalls.isEmpty(), "a file that was back in the mirror when its delete ran was deleted")
    }

    @Test
    fun `a folder that has left and awaits its rename is not deleted by the rescan`() {
        device.addFile("old/a.txt", "A")
        open()
        assertTrue(File(mirror, "old").renameTo(File(mirror, "new")))
        // The first half of a rename was seen, and the second was lost or has not been handled yet.
        engine.handleMirrorEvent(
            FileObserver.MOVED_FROM or SafSyncEngine.IN_ISDIR, File(mirror, "old"), mirror, device.treeUri,
        )

        rescan()
        drain()

        assertTrue(
            device.deleteCalls.isEmpty(),
            "the rescan deleted the files of a folder that was being renamed, ahead of the rename that would move them",
        )
        assertTrue(device.exists("old/a.txt"), "the device lost the folder before its rename was settled")
        assertEquals("A", device.text("new/a.txt"), "the folder at its new name was not sent")
    }

    @Test
    fun `a folder renamed while events were lost is renamed on the device, with what the open never read`() {
        device.addFile("repo/a.txt", "A")
        device.addFile("repo/src/b.txt", "B")
        device.addFile("repo/.git/config", "history")
        device.addFile("keep.txt", "K")
        open()
        // The watches the folder has while it is watched, which are what tell where a folder went.
        rescan()
        assertTrue(queued().isEmpty(), "setup: a rescan of a folder nothing changed in sent something")
        val createsBefore = device.createCalls.size
        assertTrue(File(mirror, "repo").renameTo(File(mirror, "repo2")))

        rescan()
        drain()

        assertFalse(device.exists("repo"), "the device kept the folder under the name it had before the rename")
        assertEquals("history", device.text("repo2/.git/config"), "the folder at its new name lost what the open never read")
        assertEquals("A", device.text("repo2/a.txt"))
        assertEquals("B", device.text("repo2/src/b.txt"))
        assertTrue(device.deleteCalls.isEmpty(), "the rescan deleted what had only been renamed")
        assertEquals(createsBefore, device.createCalls.size, "the renamed folder was made again on the device from the mirror")
        assertTrue(kept.isEmpty() && incomplete.isEmpty())
    }

    /** A folder `..data` beside `keep.txt`, with what the open never read, opened and watched. */
    private fun openFolderNamedWithTwoDots() {
        device.addFile("..data/a.txt", "A")
        device.addFile("..data/.git/config", "history")
        device.addFile("keep.txt", "K")
        open()
        rescan()
    }

    @Test
    fun `a folder whose name starts with two dots, renamed while events were lost, is renamed on the device`() {
        openFolderNamedWithTwoDots()
        assertTrue(File(mirror, "..data").renameTo(File(mirror, "data")))

        rescan()
        drain()

        assertFalse(device.exists("..data"), "the device kept the folder under the name it had before the rename")
        assertEquals("history", device.text("data/.git/config"), "the folder at its new name lost what the open never read")
        assertEquals("A", device.text("data/a.txt"))
        assertTrue(kept.isEmpty() && incomplete.isEmpty(), "told of a kept folder or an incomplete rescan: $kept $incomplete")
    }

    @Test
    fun `a folder renamed while events were lost to a name that starts with two dots is renamed on the device`() {
        device.addFile("data/a.txt", "A")
        device.addFile("data/.git/config", "history")
        device.addFile("keep.txt", "K")
        open()
        rescan()
        assertTrue(File(mirror, "data").renameTo(File(mirror, "..data")))

        rescan()
        drain()

        assertFalse(device.exists("data"), "the device kept the folder under the name it had before the rename")
        assertEquals("history", device.text("..data/.git/config"), "the folder at its new name lost what the open never read")
        assertEquals("A", device.text("..data/a.txt"))
        assertTrue(kept.isEmpty() && incomplete.isEmpty(), "told of a kept folder or an incomplete rescan: $kept $incomplete")
    }

    @Test
    fun `a folder whose name starts with two dots, whose departure was lost and arrival seen, is renamed on the device`() {
        openFolderNamedWithTwoDots()
        assertTrue(File(mirror, "..data").renameTo(File(mirror, "data")))
        engine.handleMirrorEvent(FileObserver.MOVED_TO or SafSyncEngine.IN_ISDIR, File(mirror, "data"), mirror, device.treeUri)

        rescan()
        drain()

        assertFalse(device.exists("..data"), "the device kept the folder under the name it had before the rename")
        assertEquals("history", device.text("data/.git/config"), "the folder was made again without what the open never read")
        assertEquals("A", device.text("data/a.txt"))
        assertTrue(kept.isEmpty() && incomplete.isEmpty(), "told of a kept folder or an incomplete rescan: $kept $incomplete")
    }

    @Test
    fun `what changed in a folder renamed while events were lost is sent at its new name`() {
        device.addFile("repo/a.txt", "A")
        device.addFile("repo/b.txt", "B")
        device.addFile("repo/c.txt", "C")
        device.addFile("repo/.git/config", "history")
        open()
        rescan()
        assertTrue(File(mirror, "repo").renameTo(File(mirror, "repo2")))
        assertTrue(File(mirror, "repo2/b.txt").delete())
        File(mirror, "repo2/c.txt").writeText("C edited")
        File(mirror, "repo2/d.txt").writeText("D")

        rescan()
        drain()

        assertFalse(device.exists("repo"), "the device kept the folder under the name it had before the rename")
        assertEquals("history", device.text("repo2/.git/config"))
        assertEquals("A", device.text("repo2/a.txt"))
        assertFalse(device.exists("repo2/b.txt"), "a file deleted in the renamed folder stayed on the device")
        assertEquals("C edited", device.text("repo2/c.txt"), "an edit made in the renamed folder did not reach the device")
        assertEquals("D", device.text("repo2/d.txt"), "a file made in the renamed folder did not reach the device")
        assertTrue(kept.isEmpty() && incomplete.isEmpty())
    }

    @Test
    fun `a folder moved into another folder while events were lost is moved on the device`() {
        device.addFile("a/repo/x.txt", "X")
        device.addFile("a/repo/.git/config", "history")
        device.addFile("b/keep.txt", "K")
        open()
        rescan()
        val createsBefore = device.createCalls.size
        assertTrue(File(mirror, "a/repo").renameTo(File(mirror, "b/repo")))

        rescan()
        drain()

        assertFalse(device.exists("a/repo"), "the device kept the folder where it was before the move")
        assertEquals("history", device.text("b/repo/.git/config"), "the folder in its new place lost what the open never read")
        assertEquals("X", device.text("b/repo/x.txt"))
        assertTrue(device.deleteCalls.isEmpty(), "the rescan deleted what had only been moved")
        assertEquals(createsBefore, device.createCalls.size, "the moved folder was made again on the device from the mirror")
        assertTrue(kept.isEmpty() && incomplete.isEmpty())
    }

    @Test
    fun `a folder renamed while events were lost to where no watch is left is renamed on the device`() {
        device.addFile("repo/a.txt", "A")
        device.addFile("repo/.git/config", "history")
        device.addFile("keep.txt", "K")
        open()
        rescan()
        val createsBefore = device.createCalls.size
        // Every watch the cap allows is taken once the rescan watches the root again, so the folder at its new name is not
        // watched after it either.
        val watch = engine.directoryWatchFactory
        engine.directoryWatchFactory = { dir, deliver ->
            var next = 0
            while (dir == mirror && engine.watchers.size < SafSyncEngine.MAX_WATCHED_DIRECTORIES + 8) {
                val taken = File(root, "taken/${next++}").apply { mkdirs() }
                engine.watchers[taken] = engine.DirectoryObserver(taken, mirror, device.treeUri, engine.session)
            }
            watch(dir, deliver)
        }
        assertTrue(File(mirror, "repo").renameTo(File(mirror, "repo2")))

        rescan()
        drain()

        assertFalse(engine.watchedDirectoryKeys.containsKey(File(mirror, "repo2").absolutePath), "setup: the folder at its new name was watched")
        assertFalse(device.exists("repo"), "the device kept the folder under the name it had before the rename")
        assertEquals("history", device.text("repo2/.git/config"), "the folder at its new name lost what the open never read")
        assertEquals("A", device.text("repo2/a.txt"))
        assertTrue(device.deleteCalls.isEmpty(), "the rescan deleted what had only been renamed")
        assertEquals(createsBefore, device.createCalls.size, "the renamed folder was made again on the device from the mirror")
        assertTrue(kept.isEmpty() && incomplete.isEmpty())
    }

    @Test
    fun `a folder removed and made again under another name while events were lost is not taken for a rename`() {
        val old = device.addDir("old")
        device.addFile("old/a.txt", "A")
        open()
        rescan()
        // The same identity at another name, as a folder made where the kernel gave it the number of one removed has,
        // and nothing under it that the record names under the old one.
        assertTrue(File(mirror, "old").renameTo(File(mirror, "new")))
        File(mirror, "new/a.txt").writeText("something else")

        rescan()
        drain()

        assertTrue(old in device.deleteCalls, "the folder removed while events were lost was renamed instead of deleted")
        assertTrue(device.createCalls.any { it.second == "new" }, "the folder made while events were lost was not made")
        assertFalse(device.exists("old"))
        assertEquals("something else", device.text("new/a.txt"))
    }

    @Test
    fun `a folder renamed with every file edited while events were lost keeps what the open never read, and says so, where the folders carry no tag`() {
        device.addFile("repo/a.txt", "A")
        device.addFile("repo/b.txt", "B")
        device.addFile("repo/.git/config", "history")
        device.addFile("keep.txt", "K")
        open()
        rescan()
        // Nothing under the new name still has its row's time and length, so nothing proves the rename, and it goes
        // out as the folder made and the folder deleted that it cannot be told from.
        assertTrue(File(mirror, "repo").renameTo(File(mirror, "repo2")))
        File(mirror, "repo2/a.txt").writeText("A edited")
        File(mirror, "repo2/b.txt").writeText("B edited")

        rescan()
        drain()

        assertEquals("history", device.text("repo/.git/config"), "what the open never read went with the old name")
        assertEquals("A edited", device.text("repo2/a.txt"))
        assertEquals("B edited", device.text("repo2/b.txt"))
        assertFalse(device.exists("repo/a.txt") || device.exists("repo/b.txt"), "a file the record vouched for stayed")
        assertEquals(listOf("repo" to true), kept, "the folder kept for what the open never read was not told of")
        assertTrue(incomplete.isEmpty())
    }

    @Test
    fun `a folder renamed with every file edited while events were lost is renamed on the device with what the open never read where the folders carry a tag`() {
        engine.folderTags = FakeFolderTags()
        device.addFile("repo/a.txt", "A")
        device.addFile("repo/b.txt", "B")
        device.addFile("repo/.git/config", "history")
        device.addFile("keep.txt", "K")
        open()
        rescan()
        // The folder's tag proves the rename where no file under the new name has its row's time and length.
        assertTrue(File(mirror, "repo").renameTo(File(mirror, "repo2")))
        File(mirror, "repo2/a.txt").writeText("A edited")
        File(mirror, "repo2/b.txt").writeText("B edited")

        rescan()
        drain()

        assertEquals("history", device.text("repo2/.git/config"), "what the open never read stayed with the old name")
        assertEquals("A edited", device.text("repo2/a.txt"))
        assertEquals("B edited", device.text("repo2/b.txt"))
        assertFalse(device.exists("repo"), "the old name stayed on the device")
        assertTrue(kept.isEmpty() && incomplete.isEmpty(), "told of a kept folder or an incomplete rescan: $kept $incomplete")
    }

    @Test
    fun `a folder holding only what the open never read, renamed while events were lost, is renamed on the device where the folders carry a tag`() {
        engine.folderTags = FakeFolderTags()
        device.addFile("repo/.git/config", "history")
        device.addFile("keep.txt", "K")
        open()
        rescan()
        assertTrue(File(mirror, "repo").renameTo(File(mirror, "repo2")))

        rescan()
        drain()

        assertEquals("history", device.text("repo2/.git/config"), "what the open never read stayed with the old name")
        assertFalse(device.exists("repo"), "the old name stayed on the device")
        assertTrue(kept.isEmpty() && incomplete.isEmpty(), "told of a kept folder or an incomplete rescan: $kept $incomplete")
    }

    /**
     * FileObserver as Android has it, for the cases about which directory is still heard: two observers of one
     * directory share one inotify watch, which belongs to the directory and follows it through a rename; the one started
     * last gets its events, and stopping either removes the watch for both.
     */
    private inner class KernelWatches {
        private val descriptors = HashMap<Any, Int>()
        private var next = 1

        fun install() {
            engine.directoryWatchFactory = { dir, _ ->
                var watched: Pair<Any, Int>? = null
                object : OpenWatch {
                    override fun start() = synchronized(this@KernelWatches) {
                        val key = SafSyncEngine.directoryKeyOf(dir) ?: return@synchronized
                        watched = key to descriptors.getOrPut(key) { next++ }
                    }

                    override fun stop() = synchronized(this@KernelWatches) {
                        val (key, descriptor) = watched ?: return@synchronized
                        if (descriptors[key] == descriptor) descriptors.remove(key)
                    }
                }
            }
        }

        fun watched(dir: String) = synchronized(this) { SafSyncEngine.directoryKeyOf(File(mirror, dir)) in descriptors }
    }

    @Test
    fun `a folder whose departure was lost and whose arrival was seen is renamed on the device and stays watched`() {
        val kernel = KernelWatches().also { it.install() }
        device.addFile("old/a.txt", "A")
        device.addFile("old/sub/b.txt", "B")
        device.addFile("old/.git/config", "history")
        device.addFile("keep.txt", "K")
        open()
        rescan()
        assertTrue(kernel.watched("old/sub"), "setup: the folder was not watched")
        assertTrue(File(mirror, "old").renameTo(File(mirror, "new")))
        // The departure was lost to a full queue, which is what starts the rescan; the arrival was seen.
        engine.handleMirrorEvent(FileObserver.MOVED_TO or SafSyncEngine.IN_ISDIR, File(mirror, "new"), mirror, device.treeUri)

        rescan()
        drain()

        assertTrue(kernel.watched("new") && kernel.watched("new/sub"), "the renamed folder was left unwatched")
        assertFalse(device.exists("old"), "the device kept the folder under the name it had before the rename")
        assertEquals("history", device.text("new/.git/config"), "the folder was made again without what the open never read")
        assertEquals("A", device.text("new/a.txt"))
        assertEquals("B", device.text("new/sub/b.txt"))
        assertTrue(device.writeCalls.isEmpty(), "what the rename carried was sent again: ${device.writeCalls}")
        assertTrue(kept.isEmpty() && incomplete.isEmpty(), "told of a kept folder or an incomplete rescan: $kept $incomplete")
    }

    @Test
    fun `a folder that arrived with the identity of one removed while events were lost is not taken for a rename`() {
        val kernel = KernelWatches().also { it.install() }
        val old = device.addDir("old")
        device.addFile("old/a.txt", "A")
        open()
        rescan()
        // The same identity at another name, as a folder made where the kernel gave it the number of one removed has,
        // and nothing under it that the record names under the old one. Only its arrival was seen.
        assertTrue(File(mirror, "old").renameTo(File(mirror, "new")))
        File(mirror, "new/a.txt").writeText("something else")
        engine.handleMirrorEvent(FileObserver.MOVED_TO or SafSyncEngine.IN_ISDIR, File(mirror, "new"), mirror, device.treeUri)

        rescan()
        drain()

        assertTrue(kernel.watched("new"), "the folder that arrived was left unwatched")
        assertTrue(old in device.deleteCalls, "the folder removed while events were lost was renamed instead of deleted")
        assertFalse(device.exists("old"))
        assertEquals("something else", device.text("new/a.txt"))
    }

    @Test
    fun `a folder renamed while events were lost, and its old name taken by a new folder, is renamed on the device`() {
        val kernel = KernelWatches().also { it.install() }
        device.addFile("repo/a.txt", "A")
        device.addFile("repo/.git/config", "history")
        device.addFile("keep.txt", "K")
        open()
        rescan()
        assertTrue(File(mirror, "repo").renameTo(File(mirror, "repo.bak")))
        assertTrue(File(mirror, "repo").mkdir())
        File(mirror, "repo/new.txt").writeText("N")

        rescan()
        drain()

        assertEquals("history", device.text("repo.bak/.git/config"), "the folder at its new name lost what the open never read")
        assertEquals("A", device.text("repo.bak/a.txt"))
        assertEquals("N", device.text("repo/new.txt"), "the folder made at the old name did not reach the device")
        assertFalse(device.exists("repo/.git") || device.exists("repo/a.txt"), "the new folder kept what the rename took away")
        assertFalse(device.exists("repo.bak/new.txt"), "what was made in the new folder went into the renamed one")
        assertTrue(device.deleteCalls.isEmpty(), "the rescan deleted what had only been renamed")
        assertTrue(kernel.watched("repo") && kernel.watched("repo.bak"), "a folder was left unwatched")
        assertTrue(kept.isEmpty() && incomplete.isEmpty(), "told of a kept folder or an incomplete rescan: $kept $incomplete")
    }

    @Test
    fun `a folder whose departure was lost, renamed away from a name a new folder then took, is renamed on the device`() {
        val kernel = KernelWatches().also { it.install() }
        device.addFile("repo/a.txt", "A")
        device.addFile("repo/.git/config", "history")
        device.addFile("keep.txt", "K")
        open()
        rescan()
        assertTrue(File(mirror, "repo").renameTo(File(mirror, "repo.bak")))
        assertTrue(File(mirror, "repo").mkdir())
        File(mirror, "repo/new.txt").writeText("N")
        // The departure was lost to a full queue, which is what starts the rescan; the arrival and the new folder
        // were seen, by then both on disk.
        engine.handleMirrorEvent(FileObserver.MOVED_TO or SafSyncEngine.IN_ISDIR, File(mirror, "repo.bak"), mirror, device.treeUri)
        engine.handleMirrorEvent(FileObserver.CREATE or SafSyncEngine.IN_ISDIR, File(mirror, "repo"), mirror, device.treeUri)

        rescan()
        drain()

        assertEquals("history", device.text("repo.bak/.git/config"), "the folder at its new name lost what the open never read")
        assertEquals("A", device.text("repo.bak/a.txt"))
        assertEquals("N", device.text("repo/new.txt"), "the folder made at the old name did not reach the device")
        assertFalse(device.exists("repo/.git") || device.exists("repo/a.txt"), "the new folder kept what the rename took away")
        assertFalse(device.exists("repo.bak/new.txt"), "what was made in the new folder went into the renamed one")
        assertTrue(device.deleteCalls.isEmpty(), "what had only been renamed was deleted")
        assertTrue(kernel.watched("repo") && kernel.watched("repo.bak"), "a folder was left unwatched")
        assertTrue(kept.isEmpty() && incomplete.isEmpty(), "told of a kept folder or an incomplete rescan: $kept $incomplete")
    }

    @Test
    fun `a folder made at a name whose rename is still queued, with its event lost, is made on the device`() {
        device.addFile("repo/a.txt", "A")
        device.addFile("repo/.git/config", "history")
        device.addFile("keep.txt", "K")
        open()
        rescan()
        assertTrue(File(mirror, "repo").renameTo(File(mirror, "repo.bak")))
        engine.handleMirrorEvent(FileObserver.MOVED_FROM or SafSyncEngine.IN_ISDIR, File(mirror, "repo"), mirror, device.treeUri)
        engine.handleMirrorEvent(FileObserver.MOVED_TO or SafSyncEngine.IN_ISDIR, File(mirror, "repo.bak"), mirror, device.treeUri)
        // The folder made at the old name was lost to a full queue, with the rename still waiting to be sent.
        assertTrue(File(mirror, "repo").mkdir())
        File(mirror, "repo/new.txt").writeText("N")

        rescan()
        drain()

        assertEquals("history", device.text("repo.bak/.git/config"), "the folder at its new name lost what the open never read")
        assertEquals("N", device.text("repo/new.txt"), "the folder made at the old name did not reach the device")
        assertFalse(device.exists("repo/.git") || device.exists("repo/a.txt"), "the new folder kept what the rename took away")
        assertTrue(device.deleteCalls.isEmpty(), "what had only been renamed was deleted")
        assertTrue(kept.isEmpty() && incomplete.isEmpty(), "told of a kept folder or an incomplete rescan: $kept $incomplete")
    }

    @Test
    fun `a record that cannot be read ends the rescan with a notice and no deletion`() {
        device.addFile("a.txt", "A")
        open()
        File(mirror.path + SafSyncEngine.SYNCED_RECORD_SUFFIX).writeText("not a record this build wrote")
        assertTrue(File(mirror, "a.txt").delete())

        rescan()
        rescan()

        assertEquals(listOf(mirror.name), incomplete, "a rescan that could not tell what changed said nothing, or said it twice")
        assertTrue(queued().isEmpty())
    }

    @Test
    fun `a mirror that is not there proves nothing and deletes nothing`() {
        device.addFile("a.txt", "A")
        open()
        assertTrue(mirror.deleteRecursively())
        File(mirror.path + SafSyncEngine.SYNCED_RECORD_SUFFIX).let { assertTrue(it.isFile) }

        rescan()
        drain()

        assertTrue(device.deleteCalls.isEmpty(), "a mirror that had vanished emptied the device folder")
        assertEquals(listOf(mirror.name), incomplete)
    }

    @Test
    fun `a failure inside the rescan is told of and does not escape the observer thread`() {
        device.addFile("a.txt", "A")
        open()
        File(mirror, "new.txt").writeText("made while events were lost")
        every { android.provider.DocumentsContract.getTreeDocumentId(any()) } throws IllegalStateException("boom")

        rescan()

        assertEquals(listOf(mirror.name), incomplete, "a rescan that failed said nothing")
    }

    @Test
    fun `a rescan that ends because the folder was closed says nothing`() {
        device.addFile("a.txt", "A")
        open()
        assertTrue(File(mirror, "a.txt").delete())
        engine.isWatching = true
        val owner = engine.session
        engine.isWatching = false

        engine.reconcileAfterOverflow(mirror, device.treeUri, owner)

        assertTrue(incomplete.isEmpty() && queued().isEmpty())
    }

    @Test
    fun `a row no path can be made of does not keep a rescan from finding a removal`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        open()
        val record = File(mirror.path + SafSyncEngine.SYNCED_RECORD_SUFFIX)
        val lines = record.readLines()
        val bad = SafSyncEngine.recordLine("${SafSyncEngine.escapeRecordPath("a\u0000.txt")}\t1\t5", ByteArray(32))
        record.writeText((listOf(lines.first(), bad) + lines.drop(1)).joinToString("\n"))
        assertTrue(File(mirror, "b.txt").delete())

        rescan()

        assertEquals(listOf(SyncType.DELETE to "b.txt"), queued(), "a row no path can be made of ended the rescan (NUL)")
        assertTrue(incomplete.isEmpty(), "told of an incomplete rescan")
    }

    @Test
    fun `a rescan asked for before what the open recorded is sent waits for it`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        open()
        rescan()
        assertTrue(File(mirror, "b.txt").delete())

        engine.session.rescanWaitsForReplay = true
        rescan()
        assertEquals(emptyList<Pair<SyncType, String>>(), queued(), "the rescan ran before what the open recorded was sent")

        engine.session.rescanWaitsForReplay = false
        rescan()
        assertEquals(listOf(SyncType.DELETE to "b.txt"), queued())
    }

    @Test
    fun `a folder renamed while the folder opened is renamed on the device by the rescan that knows where the open found it`() {
        device.addFile("dir/x.txt", "X")
        device.addFile("dir/.git/config", "history")
        device.addFile("keep.txt", "K")
        open()
        val key = checkNotNull(SafSyncEngine.directoryKeyOf(File(mirror, "dir")))
        // Renamed before the watcher began, which starts on the folder where it is: only the open saw it at its old name.
        assertTrue(File(mirror, "dir").renameTo(File(mirror, "moved")))
        engine.session.keysAtOpen = mapOf(File(mirror, "dir").absolutePath to key)

        rescan()
        drain()

        assertEquals("history", device.text("moved/.git/config"), "the folder lost what the open never read")
        assertEquals("X", device.text("moved/x.txt"))
        assertFalse(device.exists("dir"), "the device kept the folder under its old name")
        assertTrue(device.deleteCalls.isEmpty(), "the rescan deleted what had only been moved")
        assertTrue(kept.isEmpty() && incomplete.isEmpty())
        assertEquals(null, engine.session.keysAtOpen, "the open's folders were kept for a later rescan")
    }

    @Test
    fun `a folder whose rename is queued is not renamed again by a rescan that knows where the open found it`() {
        device.addFile("dir/x.txt", "X")
        device.addFile("dir/.git/config", "history")
        device.addFile("keep.txt", "K")
        open()
        rescan()
        val key = checkNotNull(SafSyncEngine.directoryKeyOf(File(mirror, "dir")))
        // Heard, and queued as the rename it is; the rescan comes before the queue is sent.
        assertTrue(File(mirror, "dir").renameTo(File(mirror, "moved")))
        engine.handleMirrorEvent(FileObserver.MOVED_FROM or SafSyncEngine.IN_ISDIR, File(mirror, "dir"), mirror, device.treeUri)
        engine.handleMirrorEvent(FileObserver.MOVED_TO or SafSyncEngine.IN_ISDIR, File(mirror, "moved"), mirror, device.treeUri)
        assertEquals(listOf(SyncType.RENAME to "moved"), queued(), "precondition: the rename was not queued")
        engine.session.keysAtOpen = mapOf(File(mirror, "dir").absolutePath to key)

        rescan()
        assertEquals(listOf(SyncType.RENAME to "moved"), queued(), "the rescan queued the rename again")
        drain()

        assertEquals("history", device.text("moved/.git/config"))
        assertEquals(1, device.count("moved"), "the device holds the renamed folder twice")
        assertFalse(device.exists("dir"))
        assertTrue(device.deleteCalls.isEmpty())
        assertTrue(kept.isEmpty() && incomplete.isEmpty())
    }
}

/** The same cases on a provider whose document ids are paths, as external storage's are. */
class SafLostEventRecoveryPathIdTest : SafLostEventRecoveryTest() {
    // A getter: the base class builds its device before a subclass's own fields are set.
    override val pathIds get() = true
}
