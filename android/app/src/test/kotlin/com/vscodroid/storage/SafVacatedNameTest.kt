package com.vscodroid.storage

import android.os.FileObserver
import android.provider.DocumentsContract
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

/**
 * A folder made at the name a queued rename is taking a device folder away from, as `mv repo repo.bak; mkdir repo`
 * leaves it, every event seen. Until that rename runs, the device holds the leaving folder at the old name, so a
 * lookup there finds it and what is under it; on a provider whose document ids do not change with a rename, what was
 * made or changed in the new folder then went into the renamed one.
 */
open class SafVacatedNameTest {

    open val pathIds = false

    @TempDir
    lateinit var root: File

    private lateinit var mirror: File
    private val device = SafVirtualDevice(pathIds = pathIds)
    private lateinit var engine: SafSyncEngine
    private val kept = mutableListOf<String>()
    private val refused = mutableListOf<String>()
    private val lost = mutableListOf<String>()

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
        engine.onDeleteRefused = { refused += it.name }
        engine.onWriteBackFailed = { lost += it.name }
    }

    @AfterEach
    fun tearDown() {
        engine.shutdown()
        File(mirror.path + SafSyncEngine.SYNCED_RECORD_SUFFIX).delete()
        File(mirror.path + SafSyncEngine.SORTED_RECORD_SUFFIX).delete()
        unmockkAll()
    }

    private fun drain() = engine.runWriteBackLoop { false }

    private fun event(type: Int, path: String) = engine.handleMirrorEvent(type, File(mirror, path), mirror, device.treeUri)

    private fun open() {
        runBlocking { engine.initialSync(device.treeUri, mirror) { _, _ -> } }
        engine.isWatching = true
    }

    /** [open], with every folder watched as the watcher watches it, which is where a folder that leaves is told from. */
    private fun openWatched() {
        open()
        engine.watchTreeImpl(mirror, mirror, device.treeUri, engine.session)
    }

    /** `mv from to` in the editor, both halves heard. */
    private fun move(from: String, to: String) {
        assertTrue(File(mirror, from).renameTo(File(mirror, to)), "precondition: $from was not renamed")
        event(FileObserver.MOVED_FROM or SafSyncEngine.IN_ISDIR, from)
        event(FileObserver.MOVED_TO or SafSyncEngine.IN_ISDIR, to)
    }

    private fun assertNothingTold() =
        assertTrue(kept.isEmpty() && refused.isEmpty() && lost.isEmpty(), "told of a kept, refused or lost file: $kept $refused $lost")

    /** The device refuses to rename what is at [path] once it is there, as a provider without rename support does. */
    private fun renameRefusedFor(path: String) {
        every {
            DocumentsContract.renameDocument(any(), match { uri -> device.find(path)?.let { uri.toString() == "doc-uri:${it.id}" } == true }, any())
        } returns null
    }

    /** `mv repo repo.bak; mkdir repo`, every event seen and nothing sent yet. */
    private fun renameAwayAndTakeTheName() {
        device.addFile("repo/a.txt", "A")
        device.addFile("repo/.git/config", "history")
        open()
        renameAndMakeAgain()
    }

    private fun renameAndMakeAgain() {
        assertTrue(File(mirror, "repo").renameTo(File(mirror, "repo.bak")))
        event(FileObserver.MOVED_FROM or SafSyncEngine.IN_ISDIR, "repo")
        event(FileObserver.MOVED_TO or SafSyncEngine.IN_ISDIR, "repo.bak")
        assertTrue(File(mirror, "repo").mkdir())
        event(FileObserver.CREATE or SafSyncEngine.IN_ISDIR, "repo")
    }

    private fun assertRenamedFolderWhole() {
        assertEquals("history", device.text("repo.bak/.git/config"), "the renamed folder lost what the open never read")
        assertEquals("A", device.text("repo.bak/a.txt"), "the renamed folder's file was changed or removed")
        assertFalse(device.exists("repo/.git"), "the new folder holds what the rename took away")
        assertTrue(kept.isEmpty() && refused.isEmpty() && lost.isEmpty(), "told of a kept, refused or lost file: $kept $refused $lost")
    }

    @Test
    fun `a file made in the new folder goes there and not into the renamed one`() {
        renameAwayAndTakeTheName()
        File(mirror, "repo/new.txt").writeText("N")
        event(FileObserver.CREATE, "repo/new.txt")
        event(FileObserver.MODIFY, "repo/new.txt")

        drain()

        assertRenamedFolderWhole()
        assertEquals("N", device.text("repo/new.txt"), "the file made in the new folder did not reach the device")
        assertFalse(device.exists("repo.bak/new.txt"), "what was made in the new folder went into the renamed one")
    }

    @Test
    fun `a file made in the new folder under the name of one the renamed folder holds leaves that one alone`() {
        renameAwayAndTakeTheName()
        File(mirror, "repo/a.txt").writeText("new A")
        event(FileObserver.CREATE, "repo/a.txt")
        event(FileObserver.MODIFY, "repo/a.txt")

        drain()

        assertRenamedFolderWhole()
        assertEquals("new A", device.text("repo/a.txt"), "the file made in the new folder did not reach the device")
    }

    @Test
    fun `a file made and removed in the new folder leaves the renamed folder's file of that name alone`() {
        renameAwayAndTakeTheName()
        File(mirror, "repo/a.txt").writeText("new A")
        event(FileObserver.CREATE, "repo/a.txt")
        assertTrue(File(mirror, "repo/a.txt").delete())
        event(FileObserver.DELETE, "repo/a.txt")

        drain()

        assertRenamedFolderWhole()
        assertFalse(device.exists("repo/a.txt"), "a file removed in the new folder is on the device")
    }

    @Test
    fun `a folder made at the old name and removed again leaves the renamed folder alone, and says nothing`() {
        renameAwayAndTakeTheName()
        assertTrue(File(mirror, "repo").delete())
        event(FileObserver.DELETE or SafSyncEngine.IN_ISDIR, "repo")

        drain()

        assertRenamedFolderWhole()
        assertFalse(device.exists("repo"), "the folder removed at the old name is on the device")
    }

    @Test
    fun `a folder made at the old name and removed again, where the device refused the rename away, keeps the device's folder and says so`() {
        renameRefusedFor("repo")
        renameAwayAndTakeTheName()
        assertTrue(File(mirror, "repo").delete())
        event(FileObserver.DELETE or SafSyncEngine.IN_ISDIR, "repo")

        drain()

        // The rename was refused, so its folder was made at the new name from the mirror, and the device's own folder,
        // with what the open never read, is still at the old name: not what the person removed there.
        assertEquals("A", device.text("repo.bak/a.txt"), "the folder whose rename was refused was not made at its new name")
        assertEquals("history", device.text("repo/.git/config"), "the device's folder went with the one removed at its name")
        assertTrue(kept.isNotEmpty() || refused.isNotEmpty(), "the folder left on the device was not told of")
    }

    @Test
    fun `a folder made at the old name and renamed again goes to its new name, and the renamed folder stays where it went`() {
        renameAwayAndTakeTheName()
        File(mirror, "repo/new.txt").writeText("N")
        event(FileObserver.CREATE, "repo/new.txt")
        assertTrue(File(mirror, "repo").renameTo(File(mirror, "repo2")))
        event(FileObserver.MOVED_FROM or SafSyncEngine.IN_ISDIR, "repo")
        event(FileObserver.MOVED_TO or SafSyncEngine.IN_ISDIR, "repo2")

        drain()

        assertRenamedFolderWhole()
        assertEquals("N", device.text("repo2/new.txt"), "the new folder did not reach the device at its new name")
        assertFalse(device.exists("repo2/.git") || device.exists("repo2/a.txt"), "the renamed folder was moved on to the new folder's name")
        assertFalse(device.exists("repo"), "a folder is on the device at the name both left")
    }

    /** `mv -T repo empty`: rename(2) replaces an empty folder. */
    @Test
    fun `a folder renamed over an empty one takes its place on the device with its history`() {
        device.addFile("repo/a.txt", "A")
        device.addFile("repo/.git/config", "history")
        device.addDir("empty")
        openWatched()
        move("repo", "empty")

        drain()

        assertEquals("history", device.text("empty/.git/config"), "the folder at its new name lost what the open never read")
        assertEquals("A", device.text("empty/a.txt"))
        assertFalse(device.exists("repo"), "the device kept the folder under the name it had before")
        assertEquals(1, device.count("empty"), "the device holds two folders of that name")
        assertFalse(device.exists("empty (1)"), "the device made up a name")
        assertNothingTold()
    }

    @Test
    fun `a folder renamed over one the device keeps something in leaves it there`() {
        device.addFile("repo/a.txt", "A")
        device.addFile("old/.git/HEAD", "of the folder replaced")
        openWatched()
        move("repo", "old")

        drain()

        assertEquals("of the folder replaced", device.text("old/.git/HEAD"), "what the device kept in the replaced folder was lost")
        assertEquals("A", device.text("old/a.txt"))
    }

    /** Another app puts a file in the empty folder while the rename waits to be sent. */
    @Test
    fun `a file another app puts in an empty folder before the rename replacing it is sent is kept`() {
        device.addFile("repo/a.txt", "A")
        device.addDir("empty")
        openWatched()
        move("repo", "empty")
        device.addFile("empty/theirs.txt", "another app's")

        drain()

        assertEquals("another app's", device.text("empty/theirs.txt"), "the file another app put there was removed")
        assertEquals("A", device.text("empty/a.txt"), "the folder renamed onto the empty one did not reach it")
        assertEquals(1, device.count("empty"), "the device holds two folders of that name")
    }

    /**
     * Another app replaces the empty folder with a new one while the rename waits to be sent. The document cache holds
     * no id for the new folder, but the folder holds nothing, so it gives way.
     */
    @Test
    fun `a folder renamed over an empty one another app made in its place before the rename is sent takes its place on the device`() {
        device.addFile("repo/a.txt", "A")
        device.addDir("empty")
        openWatched()
        move("repo", "empty")
        device.removeElsewhere("empty")
        device.addDir("empty")

        drain()

        assertEquals("A", device.text("empty/a.txt"), "the folder renamed onto the empty one did not reach it")
        assertFalse(device.exists("repo"), "the device kept the folder under the name it had before")
        assertEquals(1, device.count("empty"), "the device holds two folders of that name")
        assertFalse(device.exists("empty (1)"), "the device made up a name")
        assertNothingTold()
    }

    /**
     * The device will not delete the empty folder. Renamed onto a name the device holds, a folder is given another name
     * by the provider, so the rename is not sent: the folder is made at its new name from the copy, and the device's own
     * folder stays where it was.
     */
    @Test
    fun `a folder renamed over an empty one the device will not delete is not renamed onto it`() {
        device.addFile("repo/a.txt", "A")
        device.addDir("empty")
        openWatched()
        device.refusedNames = setOf("empty")
        move("repo", "empty")

        drain()

        assertEquals(1, device.count("empty"), "the device holds two folders of that name")
        assertFalse(device.exists("empty (1)"), "the device made up a name")
        assertEquals("A", device.text("repo/a.txt"), "the folder was renamed onto a name the device still held")
        assertEquals("A", device.text("empty/a.txt"), "the folder renamed onto the empty one did not reach it")
    }

    @Test
    fun `a file changed and one made in a folder renamed over an empty one, before that is sent, are in it`() {
        device.addFile("repo/a.txt", "A")
        device.addDir("empty")
        openWatched()
        move("repo", "empty")
        File(mirror, "empty/a.txt").writeText("edited after")
        event(FileObserver.MODIFY, "empty/a.txt")
        File(mirror, "empty/new.txt").writeText("N")
        event(FileObserver.CREATE, "empty/new.txt")
        event(FileObserver.MODIFY, "empty/new.txt")

        drain()

        assertEquals("edited after", device.text("empty/a.txt"), "the change did not reach the renamed folder")
        assertEquals("N", device.text("empty/new.txt"), "the new file did not reach the renamed folder")
        assertFalse(device.exists("repo"), "the device kept the folder under the name it had before")
        assertNothingTold()
    }

    /**
     * A folder left whose identity nothing recorded, and one from outside the copy was moved over an empty folder: the
     * two cannot be told for one, and the empty folder is not removed on a guess.
     */
    @Test
    fun `a folder of unknown identity that left is not renamed over an empty folder`() {
        device.addFile("util/u.txt", "U")
        device.addDir("empty")
        open()
        assertTrue(File(mirror, "util").renameTo(File(root, "outside")))
        event(FileObserver.MOVED_FROM or SafSyncEngine.IN_ISDIR, "util")
        File(root, "incoming").apply { mkdirs() }.resolve("i.txt").writeText("I")
        assertTrue(File(root, "incoming").renameTo(File(mirror, "empty")))
        event(FileObserver.MOVED_TO or SafSyncEngine.IN_ISDIR, "empty")

        drain()

        assertFalse(device.exists("empty/u.txt"), "the folder that left was renamed over the empty one")
        assertEquals("I", device.text("empty/i.txt"), "the folder moved in did not reach the device")
    }

    /** `rm dist; mv dist.new dist` where `dist` was a file, heard once both are done, as a watcher that lags hears them. */
    @Test
    fun `a folder renamed onto a file removed just before takes its place on the device`() {
        fileAndFolderToTakeItsName()
        openWatched()
        assertTrue(File(mirror, "dist").delete())
        assertTrue(File(mirror, "dist.new").renameTo(File(mirror, "dist")))
        event(FileObserver.DELETE, "dist")
        event(FileObserver.MOVED_FROM or SafSyncEngine.IN_ISDIR, "dist.new")
        event(FileObserver.MOVED_TO or SafSyncEngine.IN_ISDIR, "dist")

        drain()

        assertTookTheName()
    }

    /** `mv dist dist.bak; mv dist.new dist` where `dist` was a file, heard once both are done. */
    @Test
    fun `a folder renamed onto a file moved aside just before takes its place on the device`() {
        fileAndFolderToTakeItsName()
        openWatched()
        assertTrue(File(mirror, "dist").renameTo(File(mirror, "dist.bak")))
        assertTrue(File(mirror, "dist.new").renameTo(File(mirror, "dist")))
        event(FileObserver.MOVED_FROM, "dist")
        event(FileObserver.MOVED_TO, "dist.bak")
        event(FileObserver.MOVED_FROM or SafSyncEngine.IN_ISDIR, "dist.new")
        event(FileObserver.MOVED_TO or SafSyncEngine.IN_ISDIR, "dist")

        drain()

        assertEquals("built", device.text("dist.bak"))
        assertTookTheName()
    }

    private fun fileAndFolderToTakeItsName() {
        device.addFile("dist", "built")
        device.addFile("dist.new/a.txt", "new")
        device.addFile("dist.new/.git/config", "history")
    }

    private fun assertTookTheName() {
        assertFalse(device.exists("dist.new"), "the device kept the folder under the name it had before")
        assertEquals(listOf(".git", "a.txt"), device.childNames("dist"), "the folder renamed there did not take the name")
        assertEquals("history", device.text("dist/.git/config"))
        assertNothingTold()
        assertEquals(emptyList<PendingDelete>(), engine.pendingRemovals(), "a line was left for what was replaced")
    }

    /** The device keeps a file at the name, which only its delete may take away: a folder renamed there never does. */
    @Test
    fun `a folder renamed onto the name of a file the device keeps leaves the file`() {
        device.addFile("repo/a.txt", "A")
        device.addFile("x", "of the file")
        openWatched()
        device.editElsewhere("x", "changed elsewhere")
        assertTrue(File(mirror, "x").delete())
        event(FileObserver.DELETE, "x")
        move("repo", "x")

        drain()
        closeWindows()
        drain()

        assertEquals("changed elsewhere", device.text("x"), "the file the device kept was lost")
        assertEquals("A", device.text("repo/a.txt"), "the folder was renamed onto the file the device kept")
        assertFalse(kept.isEmpty() && refused.isEmpty() && lost.isEmpty(), "the person was told nothing")
        assertMadeAtOldNameStaysOut()
    }

    /** What another app put at the new name, which nothing here removed, keeps the folder from going there. */
    @Test
    fun `a folder renamed onto a file another app put there leaves the file`() {
        device.addFile("repo/a.txt", "A")
        device.addFile("repo/.git/config", "history")
        openWatched()
        device.addFile("x", "another app's")
        move("repo", "x")

        drain()
        closeWindows()
        drain()

        assertEquals("another app's", device.text("x"), "the file another app put there was lost")
        assertEquals("history", device.text("repo/.git/config"), "the history was lost")
        assertEquals("A", device.text("repo/a.txt"))
        assertFalse(kept.isEmpty() && refused.isEmpty() && lost.isEmpty(), "the person was told nothing")
        assertEquals(
            emptyList<PendingDelete>(), engine.pendingRemovals().filter { it.movedTo == null },
            "a removal was left for a later open to send",
        )
        assertMadeAtOldNameStaysOut()
    }

    /** What is made at `repo` once the device keeps the folder that left that name goes nowhere into it. */
    private fun assertMadeAtOldNameStaysOut() {
        assertTrue(File(mirror, "repo").mkdir(), "precondition: repo is still in the mirror")
        File(mirror, "repo/n.txt").writeText("N")
        lost.clear()

        event(FileObserver.CREATE or SafSyncEngine.IN_ISDIR, "repo")
        drain()

        assertFalse(device.exists("repo/n.txt"), "what was made at the name went into the folder the device kept there")
        assertEquals("A", device.text("repo/a.txt"))
        assertTrue(lost.isNotEmpty(), "the person was not told it stayed in the app")
    }

    /** `rm out; mkdir out` and a file in it, where `out` was a file. */
    @Test
    fun `a file replaced by a folder is replaced on the device`() {
        device.addFile("out", "built")
        openWatched()
        assertTrue(File(mirror, "out").delete())
        assertTrue(File(mirror, "out").mkdir())
        File(mirror, "out/n.txt").writeText("N")
        event(FileObserver.DELETE, "out")
        event(FileObserver.CREATE or SafSyncEngine.IN_ISDIR, "out")

        drain()

        assertEquals("N", device.text("out/n.txt"))
        assertReplaced()
    }

    /** `rm -r out; echo > out`, where `out` was a folder. */
    @Test
    fun `a folder replaced by a file is replaced on the device`() {
        device.addFile("out/a.txt", "A")
        openWatched()
        assertTrue(File(mirror, "out").deleteRecursively())
        File(mirror, "out").writeText("F")
        event(FileObserver.DELETE, "out/a.txt")
        event(FileObserver.DELETE or SafSyncEngine.IN_ISDIR, "out")
        event(FileObserver.CREATE, "out")

        drain()

        assertEquals("F", device.text("out"))
        assertReplaced()
    }

    private fun assertReplaced() {
        assertEquals(1, device.count("out"), "the device holds two documents of that name")
        assertNothingTold()
        assertEquals(emptyList<PendingDelete>(), engine.pendingRemovals(), "a line was left for what was replaced")
    }

    private fun closeWindows() {
        val clock = engine.monotonicClock
        engine.monotonicClock = { clock() + SafSyncEngine.RENAME_PAIR_WINDOW_MS + 1 }
    }

    /** `rm -r dist; mv dist.new dist`, nothing yet sent when the rename arrives. */
    private fun removeDistAndRenameOver(file: String) {
        openWatched()
        assertTrue(File(mirror, "dist").deleteRecursively())
        event(FileObserver.DELETE, "dist/$file")
        event(FileObserver.DELETE or SafSyncEngine.IN_ISDIR, "dist")
        move("dist.new", "dist")
        drain()
        assertEquals("history", device.text("dist/.git/config"), "the folder at its new name lost what the open never read")
        assertEquals("new", device.text("dist/a.txt"))
        assertFalse(device.exists("dist.new"), "the device kept the folder under the name it had before")
        assertEquals(1, device.count("dist"), "the device holds two folders of that name")
        assertNothingTold()
    }

    @Test
    fun `a folder renamed onto one removed just before takes its place with its history`() {
        device.addFile("dist/old.txt", "old")
        device.addFile("dist.new/a.txt", "new")
        device.addFile("dist.new/.git/config", "history")

        removeDistAndRenameOver("old.txt")

        assertFalse(device.exists("dist/old.txt"), "the file removed is in the folder renamed there")
    }

    @Test
    fun `a folder renamed onto one removed just before that held a file of the same name takes its place with its history`() {
        device.addFile("dist/a.txt", "old")
        device.addFile("dist.new/a.txt", "new")
        device.addFile("dist.new/.git/config", "history")

        removeDistAndRenameOver("a.txt")
    }

    /** `mv [from] [through]; mv [through] [to]`, heard once both are done, as a watcher that lags hears them. */
    private fun moveThrough(from: String, through: String, to: String) {
        assertTrue(File(mirror, from).renameTo(File(mirror, through)), "precondition: $from was not renamed")
        assertTrue(File(mirror, through).renameTo(File(mirror, to)), "precondition: $through was not renamed")
        event(FileObserver.MOVED_FROM or SafSyncEngine.IN_ISDIR, from)
        event(FileObserver.MOVED_TO or SafSyncEngine.IN_ISDIR, through)
        event(FileObserver.MOVED_FROM or SafSyncEngine.IN_ISDIR, through)
        event(FileObserver.MOVED_TO or SafSyncEngine.IN_ISDIR, to)
    }

    /** `rm -r bak; mv dist bak; mv bak dist`. */
    @Test
    fun `a folder removed whose name another folder went through is gone from the device`() {
        device.addFile("dist/a.txt", "A")
        device.addFile("bak/b.txt", "B")
        openWatched()
        assertTrue(File(mirror, "bak").deleteRecursively())
        event(FileObserver.DELETE, "bak/b.txt")
        event(FileObserver.DELETE or SafSyncEngine.IN_ISDIR, "bak")
        moveThrough("dist", "bak", "dist")

        drain()

        assertEquals(listOf("dist"), device.childNames(""), "the device kept the folder removed")
        assertEquals("A", device.text("dist/a.txt"))
        assertNothingTold()
    }

    /** `mv -T dist empty; mv empty dist`. */
    @Test
    fun `a folder back at the name it has on the device is not made again there`() {
        device.addFile("dist/a.txt", "A")
        device.addDir("empty")
        openWatched()
        moveThrough("dist", "empty", "dist")

        drain()

        assertEquals("A", device.text("dist/a.txt"))
        assertTrue(device.writeCalls.isEmpty(), "the files the device holds were written again: ${device.writeCalls}")
        assertNothingTold()
    }

    /** The same with nothing in `dist`, which may give way to any folder, itself included. */
    @Test
    fun `an empty folder back at the name it has on the device stays there`() {
        device.addDir("dist")
        device.addDir("empty")
        openWatched()
        moveThrough("dist", "empty", "dist")

        drain()

        assertTrue(device.exists("dist"), "the device lost the folder")
        assertNothingTold()
    }

    /** `mv pkg/inner tmp; mv -T tmp pkg`, which puts a folder in the place of the one around it. */
    @Test
    fun `a folder renamed over the folder it was taken out of takes its place with its history`() {
        device.addFile("pkg/inner/a.txt", "A")
        device.addFile("pkg/inner/.git/config", "history")
        openWatched()
        move("pkg/inner", "tmp")
        move("tmp", "pkg")

        drain()

        assertEquals("history", device.text("pkg/.git/config"), "the folder at its new name lost what the open never read")
        assertEquals("A", device.text("pkg/a.txt"))
        assertEquals(listOf("pkg"), device.childNames(""), "the device holds the folder under another name")
        assertEquals(listOf(".git", "a.txt"), device.childNames("pkg"))
        assertNothingTold()
    }

    @Test
    fun `a folder renamed onto the name another folder's rename is taking away is moved there whole`() {
        device.addFile("dist/a.txt", "A")
        device.addFile("dist/.git/config", "old history")
        device.addFile("next/b.txt", "B")
        device.addFile("next/.git/config", "new history")
        open()
        // `mv dist dist.old; mv next dist`
        assertTrue(File(mirror, "dist").renameTo(File(mirror, "dist.old")))
        event(FileObserver.MOVED_FROM or SafSyncEngine.IN_ISDIR, "dist")
        event(FileObserver.MOVED_TO or SafSyncEngine.IN_ISDIR, "dist.old")
        assertTrue(File(mirror, "next").renameTo(File(mirror, "dist")))
        event(FileObserver.MOVED_FROM or SafSyncEngine.IN_ISDIR, "next")
        event(FileObserver.MOVED_TO or SafSyncEngine.IN_ISDIR, "dist")

        drain()

        assertEquals("old history", device.text("dist.old/.git/config"))
        assertEquals("A", device.text("dist.old/a.txt"))
        assertEquals("new history", device.text("dist/.git/config"), "the folder renamed onto the name lost what the open never read")
        assertEquals("B", device.text("dist/b.txt"))
        assertFalse(device.exists("next"), "the device kept the folder under the name it had before the rename")
        assertTrue(kept.isEmpty() && refused.isEmpty() && lost.isEmpty(), "told of a kept, refused or lost file: $kept $refused $lost")
    }

    @Test
    fun `a folder renamed onto a name whose own rename the device refused is not renamed onto it`() {
        device.addFile("dist/a.txt", "A")
        device.addFile("dist/.git/config", "old history")
        device.addFile("next/b.txt", "B")
        device.addFile("next/.git/config", "new history")
        open()
        renameRefusedFor("dist")
        assertTrue(File(mirror, "dist").renameTo(File(mirror, "dist.old")))
        event(FileObserver.MOVED_FROM or SafSyncEngine.IN_ISDIR, "dist")
        event(FileObserver.MOVED_TO or SafSyncEngine.IN_ISDIR, "dist.old")
        assertTrue(File(mirror, "next").renameTo(File(mirror, "dist")))
        event(FileObserver.MOVED_FROM or SafSyncEngine.IN_ISDIR, "next")
        event(FileObserver.MOVED_TO or SafSyncEngine.IN_ISDIR, "dist")

        drain()

        assertEquals("old history", device.text("dist/.git/config"), "the folder whose rename was refused lost its history")
        assertEquals("new history", device.text("next/.git/config"), "the folder was renamed onto a name the device still held")
        assertFalse(device.exists("dist (1)"), "the device made up a name for a rename onto a name it held")
    }

    /** `rm -r repo; mkdir repo; mv repo x` where the device refuses to make `x`: it holds nothing at `repo` by then. */
    @Test
    fun `a name the device no longer holds is not left standing by a folder that could not be made elsewhere`() {
        device.addFile("repo/a.txt", "A")
        openWatched()
        device.refusedCreates = setOf("x")
        assertTrue(File(mirror, "repo").deleteRecursively())
        event(FileObserver.DELETE, "repo/a.txt")
        event(FileObserver.DELETE or SafSyncEngine.IN_ISDIR, "repo")
        assertTrue(File(mirror, "repo").mkdir())
        event(FileObserver.CREATE or SafSyncEngine.IN_ISDIR, "repo")
        move("repo", "x")
        drain()
        assertFalse(device.exists("repo"), "precondition: the device still holds the folder removed")
        device.refusedCreates = emptySet()
        closeWindows()

        assertTrue(File(mirror, "repo").mkdir())
        File(mirror, "repo/n.txt").writeText("N")
        event(FileObserver.CREATE or SafSyncEngine.IN_ISDIR, "repo")
        event(FileObserver.CREATE, "repo/n.txt")
        event(FileObserver.MODIFY, "repo/n.txt")
        drain()

        assertEquals("N", device.text("repo/n.txt"), "what was made at a name the device holds nothing at never reached it")
    }

    @Test
    fun `a file made in the new folder under the name of one the open never read is sent there, and that one goes with the rename`() {
        device.addFile("repo/a.txt", "A")
        device.addFile("repo/big.bin", "unread")
        // Past the open's size limit, so the open leaves it on the device unread.
        device.find("repo/big.bin")!!.reportedSize = SafSyncEngine.MAX_FILE_SIZE + 1
        device.addFile("repo/.git/config", "history")
        open()
        assertFalse(File(mirror, "repo/big.bin").exists(), "setup: the open read the document")
        renameAndMakeAgain()
        File(mirror, "repo/big.bin").writeText("new")
        event(FileObserver.CREATE, "repo/big.bin")
        event(FileObserver.MODIFY, "repo/big.bin")

        drain()

        assertRenamedFolderWhole()
        assertEquals("unread", device.text("repo.bak/big.bin"), "the document the open never read did not go with the rename")
        assertEquals("new", device.text("repo/big.bin"), "the file made in the new folder did not reach the device")
    }
}

/** The same cases on a provider whose document ids are paths, as external storage's are. */
class SafVacatedNamePathIdTest : SafVacatedNameTest() {
    // A getter: the base class builds its device before a subclass's own fields are set.
    override val pathIds get() = true
}
