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
