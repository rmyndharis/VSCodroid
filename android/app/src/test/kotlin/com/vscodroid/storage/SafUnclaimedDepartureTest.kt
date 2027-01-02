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
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/**
 * A folder deleted in the Explorer is deleted on the device.
 *
 * The workbench removes a folder by renaming it into its temporary directory, so the delete arrives as a MOVED_FROM and
 * nothing else. The watcher holds such a directory for the MOVED_TO a rename would send; when the window closed with
 * none, nothing acted, the device kept the folder, and the next open copied it back into the editor.
 *
 * Driven end to end: a real watcher thread over an engine that opened the folder, with the engine's clock in the test's
 * hands, and the device read back afterwards. The loop is what wakes at the moment a window closes, so nothing here
 * calls the code that sends the delete.
 */
open class SafUnclaimedDepartureTest {

    open val pathIds = false

    @TempDir
    lateinit var root: File

    private lateinit var mirror: File
    private lateinit var filesDir: File
    private val device = SafVirtualDevice(pathIds = pathIds)
    private lateinit var engine: SafSyncEngine
    private val clock = AtomicLong(10_000L)
    private val kept = mutableListOf<Pair<String, Boolean>>()
    private val refused = mutableListOf<String>()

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
        engine.monotonicClock = { clock.get() }
        engine.onKeptOnDevice = { file, isDirectory, _ -> kept += file.name to isDirectory }
        engine.onDeleteRefused = { refused += it.name }
    }

    @AfterEach
    fun tearDown() {
        engine.shutdown()
        File(mirror.path + SafSyncEngine.SYNCED_RECORD_SUFFIX).delete()
        File(mirror.path + SafSyncEngine.SORTED_RECORD_SUFFIX).delete()
        unmockkAll()
    }

    private fun watching() {
        runBlocking { engine.initialSync(device.treeUri, mirror) { _, _ -> } }
        engine.startWatching(mirror, device.treeUri)
    }

    private fun leavesTheMirror(name: String) {
        assertTrue(File(mirror, name).deleteRecursively())
        engine.handleMirrorEvent(
            FileObserver.MOVED_FROM or SafSyncEngine.IN_ISDIR, File(mirror, name), mirror, device.treeUri,
        )
    }

    private fun windowCloses() {
        clock.addAndGet(SafSyncEngine.RENAME_PAIR_WINDOW_MS + 1)
    }

    @Test
    fun `a folder that left the mirror and that no rename claimed is deleted on the device`() {
        device.addFile("dir/a.txt", "A")
        device.addFile("dir/b.txt", "B")
        device.addFile("keep.txt", "K")
        watching()

        leavesTheMirror("dir")
        Thread.sleep(600)
        assertTrue(device.exists("dir"), "the folder was deleted inside the window a rename may still claim it in")

        windowCloses()

        assertTrue(
            awaitTrue { !device.exists("dir") },
            "the folder the person deleted in the Explorer was still on the device after nothing claimed it",
        )
        assertTrue(device.exists("keep.txt"), "the delete took more than the folder")
        assertTrue(kept.isEmpty())
    }

    @Test
    fun `a folder that was renamed is moved and not deleted when the window closes`() {
        device.addFile("old/a.txt", "A")
        watching()

        assertTrue(File(mirror, "old").renameTo(File(mirror, "new")))
        engine.handleMirrorEvent(
            FileObserver.MOVED_FROM or SafSyncEngine.IN_ISDIR, File(mirror, "old"), mirror, device.treeUri,
        )
        engine.handleMirrorEvent(
            FileObserver.MOVED_TO or SafSyncEngine.IN_ISDIR, File(mirror, "new"), mirror, device.treeUri,
        )
        assertTrue(awaitTrue { device.exists("new/a.txt") }, "setup: the rename did not reach the device")
        windowCloses()
        Thread.sleep(600)

        assertTrue(device.deleteCalls.isEmpty(), "a folder a rename had claimed was deleted when its window closed")
        assertFalse(device.exists("old"))
        assertEquals("A", device.text("new/a.txt"))
    }

    @Test
    fun `a folder renamed and then deleted in the Explorer is deleted on the device`() {
        device.addFile("lib/a.ts", "A")
        device.addFile("lib/sub/b.ts", "B")
        device.addDir("lib/empty")
        device.addFile("keep.txt", "K")
        watching()
        assertTrue(File(mirror, "lib").renameTo(File(mirror, "src")))
        engine.handleMirrorEvent(
            FileObserver.MOVED_FROM or SafSyncEngine.IN_ISDIR, File(mirror, "lib"), mirror, device.treeUri,
        )
        engine.handleMirrorEvent(
            FileObserver.MOVED_TO or SafSyncEngine.IN_ISDIR, File(mirror, "src"), mirror, device.treeUri,
        )
        assertTrue(
            awaitTrue { device.exists("src/a.ts") && engine.session.underway().isEmpty() },
            "setup: the rename did not reach the device",
        )

        leavesTheMirror("src")
        windowCloses()

        assertTrue(
            awaitTrue { !device.exists("src") || kept.isNotEmpty() || refused.isNotEmpty() },
            "the folder was neither deleted nor kept with a notice",
        )
        assertTrue(kept.isEmpty() && refused.isEmpty(), "the renamed folder was kept on the device as changed: $kept $refused")
        assertFalse(device.exists("src"), "a folder renamed and then deleted in the Explorer stayed on the device")
        assertTrue(device.exists("keep.txt"), "the delete took more than the folder")
    }

    @Test
    fun `a folder renamed twice before the first rename was sent and then deleted in the Explorer is deleted on the device`() {
        device.addFile("a/x.txt", "X")
        device.addFile("a/sub/y.txt", "Y")
        device.addFile("keep.txt", "K")
        watching()
        engine.session.holdLiveJobs()
        assertTrue(File(mirror, "a").renameTo(File(mirror, "b")))
        engine.handleMirrorEvent(FileObserver.MOVED_FROM or SafSyncEngine.IN_ISDIR, File(mirror, "a"), mirror, device.treeUri)
        engine.handleMirrorEvent(FileObserver.MOVED_TO or SafSyncEngine.IN_ISDIR, File(mirror, "b"), mirror, device.treeUri)
        assertTrue(File(mirror, "b").renameTo(File(mirror, "c")))
        engine.handleMirrorEvent(FileObserver.MOVED_FROM or SafSyncEngine.IN_ISDIR, File(mirror, "b"), mirror, device.treeUri)
        engine.handleMirrorEvent(FileObserver.MOVED_TO or SafSyncEngine.IN_ISDIR, File(mirror, "c"), mirror, device.treeUri)
        engine.session.releaseLiveJobs()
        assertTrue(
            awaitTrue { device.exists("c/sub/y.txt") && engine.session.underway().isEmpty() },
            "setup: the renames did not reach the device",
        )

        leavesTheMirror("c")
        windowCloses()

        assertTrue(
            awaitTrue { !device.exists("c") || kept.isNotEmpty() || refused.isNotEmpty() },
            "the folder was neither deleted nor kept with a notice",
        )
        assertTrue(kept.isEmpty() && refused.isEmpty(), "the renamed folder was kept on the device as changed: $kept $refused")
        assertFalse(device.exists("c"), "a folder renamed twice and then deleted in the Explorer stayed on the device")
        assertTrue(device.exists("keep.txt"), "the delete took more than the folder")
    }

    @Test
    fun `a folder whose rename came after the window closed is not deleted`() {
        device.addFile("old/a.txt", "A")
        watching()
        assertTrue(File(mirror, "old").renameTo(File(mirror, "new")))
        // The first half is handled and the second waits behind a backlog of events, past the window.
        engine.handleMirrorEvent(
            FileObserver.MOVED_FROM or SafSyncEngine.IN_ISDIR, File(mirror, "old"), mirror, device.treeUri,
        )
        windowCloses()

        assertTrue(awaitTrue { device.exists("new/a.txt") }, "the folder is not on the device where the mirror has it")
        assertTrue(device.deleteCalls.isEmpty(), "a folder that had only been renamed was deleted on the device")
        assertTrue(refused.isEmpty() && kept.isEmpty(), "told of a delete nobody asked for")
    }

    private fun windowClosedWithNothingLeft() = assertTrue(
        awaitTrue { synchronized(engine.vanishedLock) { engine.vanishedDirectories.isEmpty() && engine.unclaimedDepartures.isEmpty() } },
        "setup: the loop did not take the departure up when its window closed",
    )

    @Test
    fun `a folder whose rename came after the window closed is renamed on the device when the arrival is handled`() {
        device.addFile("old/a.txt", "A")
        device.addFile("old/.git/config", "history")
        watching()
        val createsBefore = device.createCalls.size
        assertTrue(File(mirror, "old").renameTo(File(mirror, "new")))
        engine.handleMirrorEvent(FileObserver.MOVED_FROM or SafSyncEngine.IN_ISDIR, File(mirror, "old"), mirror, device.treeUri)
        windowCloses()
        windowClosedWithNothingLeft()

        // The second half, handled after the loop took the first up: a provider slow to answer its lookups is enough.
        engine.handleMirrorEvent(FileObserver.MOVED_TO or SafSyncEngine.IN_ISDIR, File(mirror, "new"), mirror, device.treeUri)

        assertTrue(awaitTrue { device.exists("new/a.txt") && engine.session.underway().isEmpty() }, "the folder never reached its new name")
        assertFalse(device.exists("old"), "the device kept the folder under its old name beside a copy made from the mirror")
        assertEquals("history", device.text("new/.git/config"), "the folder at its new name lost what the open never read")
        assertEquals(createsBefore, device.createCalls.size, "the renamed folder was made again on the device from the mirror")
        assertTrue(device.deleteCalls.isEmpty() && kept.isEmpty() && refused.isEmpty(), "$kept $refused")
    }

    @Test
    fun `a folder whose rename came after the window closed is renamed on the device though the loop had not taken its departure up`() {
        device.addFile("old/a.txt", "A")
        device.addFile("old/.git/config", "history")
        device.addFile("notes.txt", "N")
        watching()
        val createsBefore = device.createCalls.size
        // The write-back thread is in a save, so nothing takes the departure up when its window closes.
        val release = loopHeldInSave("notes.txt")
        assertTrue(File(mirror, "old").renameTo(File(mirror, "new")))
        engine.handleMirrorEvent(FileObserver.MOVED_FROM or SafSyncEngine.IN_ISDIR, File(mirror, "old"), mirror, device.treeUri)
        windowCloses()
        engine.handleMirrorEvent(FileObserver.MOVED_TO or SafSyncEngine.IN_ISDIR, File(mirror, "new"), mirror, device.treeUri)
        release.countDown()

        renamedWhole(createsBefore)
    }

    @Test
    fun `a folder whose rename came after the window closed is renamed on the device though its departure was waiting to be sent`() {
        device.addFile("old/a.txt", "A")
        device.addFile("old/.git/config", "history")
        device.addFile("other/b.txt", "B")
        device.addFile("notes.txt", "N")
        watching()
        val createsBefore = device.createCalls.size
        val release = loopHeldInSave("notes.txt")
        assertTrue(File(mirror, "old").renameTo(File(mirror, "new")))
        engine.handleMirrorEvent(FileObserver.MOVED_FROM or SafSyncEngine.IN_ISDIR, File(mirror, "old"), mirror, device.treeUri)
        windowCloses()
        // Another folder leaving sets the first departure aside, to be sent as the delete it now looks like.
        leavesTheMirror("other")
        engine.handleMirrorEvent(FileObserver.MOVED_TO or SafSyncEngine.IN_ISDIR, File(mirror, "new"), mirror, device.treeUri)
        release.countDown()

        renamedWhole(createsBefore)
    }

    @Test
    fun `a folder whose rename came while the loop read whether it had moved is renamed on the device`() {
        device.addFile("old/a.txt", "A")
        device.addFile("old/.git/config", "history")
        watching()
        val createsBefore = device.createCalls.size
        // The second half is handled, as by the watcher's thread, while the loop reads the mirror for the first.
        engine.departureCheck = { check ->
            thread {
                engine.handleMirrorEvent(FileObserver.MOVED_TO or SafSyncEngine.IN_ISDIR, File(mirror, "new"), mirror, device.treeUri)
            }.join(5_000)
            check()
        }
        assertTrue(File(mirror, "old").renameTo(File(mirror, "new")))
        engine.handleMirrorEvent(FileObserver.MOVED_FROM or SafSyncEngine.IN_ISDIR, File(mirror, "old"), mirror, device.treeUri)
        windowCloses()

        renamedWhole(createsBefore)
    }

    @Test
    fun `a folder its rename claimed while the loop read the mirror is not deleted though that read did not find it`() {
        device.addFile("old/a.txt", "A")
        device.addFile("old/.git/config", "history")
        watching()
        val createsBefore = device.createCalls.size
        // The arrival is handled during the read, which answers as one that missed the folder does.
        engine.departureCheck = {
            thread {
                engine.handleMirrorEvent(FileObserver.MOVED_TO or SafSyncEngine.IN_ISDIR, File(mirror, "new"), mirror, device.treeUri)
            }.join(5_000)
            null
        }
        assertTrue(File(mirror, "old").renameTo(File(mirror, "new")))
        engine.handleMirrorEvent(FileObserver.MOVED_FROM or SafSyncEngine.IN_ISDIR, File(mirror, "old"), mirror, device.treeUri)
        windowCloses()

        renamedWhole(createsBefore)
    }

    @Test
    fun `a folder whose late rename the device refused stays at its old name though the loop had not taken its departure up`() {
        device.addFile("old/a.txt", "A")
        device.addFile("old/.git/config", "history")
        device.addFile("notes.txt", "N")
        watching()
        device.refuseRenames = true
        val release = loopHeldInSave("notes.txt")
        assertTrue(File(mirror, "old").renameTo(File(mirror, "new")))
        engine.handleMirrorEvent(FileObserver.MOVED_FROM or SafSyncEngine.IN_ISDIR, File(mirror, "old"), mirror, device.treeUri)
        windowCloses()
        engine.handleMirrorEvent(FileObserver.MOVED_TO or SafSyncEngine.IN_ISDIR, File(mirror, "new"), mirror, device.treeUri)
        release.countDown()

        refusedRenameLeftAlone()
    }

    @Test
    fun `a folder whose late rename the device refused stays at its old name though the rename came while the loop read the mirror`() {
        device.addFile("old/a.txt", "A")
        device.addFile("old/.git/config", "history")
        watching()
        device.refuseRenames = true
        engine.departureCheck = {
            thread {
                engine.handleMirrorEvent(FileObserver.MOVED_TO or SafSyncEngine.IN_ISDIR, File(mirror, "new"), mirror, device.treeUri)
            }.join(5_000)
            null
        }
        assertTrue(File(mirror, "old").renameTo(File(mirror, "new")))
        engine.handleMirrorEvent(FileObserver.MOVED_FROM or SafSyncEngine.IN_ISDIR, File(mirror, "old"), mirror, device.treeUri)
        windowCloses()

        refusedRenameLeftAlone()
    }

    /** Holds the write-back thread in a save of [name] until the latch it answers is counted down. */
    private fun loopHeldInSave(name: String): CountDownLatch {
        val inSave = CountDownLatch(1)
        val release = CountDownLatch(1)
        engine.syncDocument = {
            inSave.countDown()
            release.await(10, TimeUnit.SECONDS)
        }
        File(mirror, name).writeText("edited")
        engine.handleMirrorEvent(FileObserver.MODIFY, File(mirror, name), mirror, device.treeUri)
        assertTrue(inSave.await(5, TimeUnit.SECONDS), "setup: the write-back thread never reached the save")
        return release
    }

    /** `old` reached the device as `new` by its rename, with what the open never read, and nothing waits for it. */
    private fun renamedWhole(createsBefore: Int) {
        assertTrue(awaitTrue { device.exists("new/a.txt") && engine.session.underway().isEmpty() }, "the folder never reached its new name")
        // Long enough for the loop to take up anything left behind, which it does on each idle turn.
        Thread.sleep(3 * SafSyncEngine.WRITEBACK_POLL_MS)
        assertFalse(device.exists("old"), "the device kept the folder under its old name beside a copy made from the mirror")
        assertEquals("history", device.text("new/.git/config"), "the folder at its new name lost what the open never read")
        assertEquals(createsBefore, device.createCalls.size, "the renamed folder was made again on the device from the mirror")
        assertTrue(device.deleteCalls.isEmpty() && kept.isEmpty() && refused.isEmpty(), "${device.deleteCalls} $kept $refused")
        assertTrue(
            synchronized(engine.vanishedLock) {
                (engine.vanishedDirectories + engine.unclaimedDepartures + engine.movedDepartures).none { it.relativePath == "old" }
            },
            "the departure of the folder was left waiting after its rename landed",
        )
    }

    /**
     * The device refused the rename of `old`, so it keeps that folder whole, as the watcher leaves a refused rename,
     * `new` is made from the mirror beside it, and nothing is left to send the old name as a delete.
     */
    private fun refusedRenameLeftAlone() {
        assertTrue(awaitTrue { device.exists("new/a.txt") && engine.session.underway().isEmpty() }, "the new name was never made")
        Thread.sleep(3 * SafSyncEngine.WRITEBACK_POLL_MS)
        assertEquals("history", device.text("old/.git/config"), "the device lost the folder whose rename it refused")
        assertEquals("A", device.text("old/a.txt"), "the device lost a file of the folder whose rename it refused")
        assertTrue(device.deleteCalls.isEmpty() && kept.isEmpty() && refused.isEmpty(), "${device.deleteCalls} $kept $refused")
        assertTrue(
            synchronized(engine.vanishedLock) {
                (engine.vanishedDirectories + engine.unclaimedDepartures + engine.movedDepartures).none { it.relativePath == "old" }
            },
            "the departure of the folder was left waiting after its rename was refused",
        )
    }

    @Test
    fun `a folder whose departure window closed before its arrival was lost is renamed on the device by the rescan`() {
        device.addFile("repo/a.txt", "A")
        device.addFile("repo/.git/config", "history")
        device.addFile("keep.txt", "K")
        watching()
        val createsBefore = device.createCalls.size
        assertTrue(File(mirror, "repo").renameTo(File(mirror, "repo2")))
        // The departure was heard; the arrival was lost to a full queue, which is what starts the rescan.
        engine.handleMirrorEvent(FileObserver.MOVED_FROM or SafSyncEngine.IN_ISDIR, File(mirror, "repo"), mirror, device.treeUri)
        windowCloses()
        windowClosedWithNothingLeft()

        engine.reconcileAfterOverflow(mirror, device.treeUri, engine.session)

        assertTrue(awaitTrue { device.exists("repo2/a.txt") && engine.session.underway().isEmpty() }, "the folder never reached its new name")
        assertTrue(device.deleteCalls.isEmpty(), "the rescan deleted the files of a folder that had only been renamed")
        assertEquals("history", device.text("repo2/.git/config"), "the folder at its new name lost what the open never read")
        assertFalse(device.exists("repo"), "the device kept the folder under its old name")
        assertEquals(createsBefore, device.createCalls.size, "the renamed folder was made again on the device from the mirror")
        assertTrue(kept.isEmpty() && refused.isEmpty(), "$kept $refused")
    }

    @Test
    fun `a folder whose arrival was lost while its departure was held is renamed on the device by the rescan`() {
        device.addFile("repo/a.txt", "A")
        device.addFile("repo/.git/config", "history")
        watching()
        val createsBefore = device.createCalls.size
        assertTrue(File(mirror, "repo").renameTo(File(mirror, "repo2")))
        engine.handleMirrorEvent(FileObserver.MOVED_FROM or SafSyncEngine.IN_ISDIR, File(mirror, "repo"), mirror, device.treeUri)

        engine.reconcileAfterOverflow(mirror, device.treeUri, engine.session)

        assertTrue(awaitTrue { device.exists("repo2/a.txt") && engine.session.underway().isEmpty() }, "the folder never reached its new name")
        assertFalse(device.exists("repo"), "the device kept the folder under its old name beside a copy made from the mirror")
        assertEquals("history", device.text("repo2/.git/config"), "the folder at its new name lost what the open never read")
        assertEquals(createsBefore, device.createCalls.size, "the renamed folder was made again on the device from the mirror")
        assertTrue(device.deleteCalls.isEmpty() && kept.isEmpty() && refused.isEmpty(), "$kept $refused")
    }

    @Test
    fun `a folder that left with an identity now on a folder holding none of its files is deleted when the window closes`() {
        device.addFile("dir/a.txt", "A")
        device.addFile("keep.txt", "K")
        watching()
        // The identity at another name, as a folder made where the kernel gave it the number of one removed has, and
        // nothing under it that the record names under the old one.
        assertTrue(File(mirror, "dir").renameTo(File(mirror, "other")))
        File(mirror, "other/a.txt").writeText("something else")
        engine.handleMirrorEvent(FileObserver.MOVED_FROM or SafSyncEngine.IN_ISDIR, File(mirror, "dir"), mirror, device.treeUri)

        windowCloses()

        assertTrue(awaitTrue { !device.exists("dir") }, "a folder removed in the editor stayed on the device for a number another folder took")
        assertTrue(device.exists("keep.txt"), "the delete took more than the folder")
        assertTrue(kept.isEmpty() && refused.isEmpty(), "$kept $refused")
    }

    @Test
    fun `a folder whose identity is unknown is left on the device and the person is told`() {
        device.addFile("ghost/a.txt", "A")
        watching()
        engine.watchedDirectoryKeys.remove(File(mirror, "ghost").absolutePath)

        leavesTheMirror("ghost")
        windowCloses()

        assertTrue(awaitTrue { refused.isNotEmpty() }, "a folder that could not be proved deleted was neither deleted nor told of")
        assertEquals(listOf("ghost"), refused)
        assertTrue(device.exists("ghost/a.txt") && device.deleteCalls.isEmpty())
    }

    /** One made and moved out again before it was watched: said to be refused, it sent the person to look for nothing. */
    @Test
    fun `a folder whose identity is unknown is not told of where the device holds nothing at its name`() {
        device.addFile("dir/a.txt", "A")
        watching()
        assertTrue(File(mirror, "ghost").mkdir())

        leavesTheMirror("ghost")
        leavesTheMirror("dir")
        windowCloses()

        assertTrue(awaitTrue { !device.exists("dir") }, "setup: the departure after it was not taken up")
        assertTrue(refused.isEmpty(), "told that the device would not delete $refused, which it does not hold")
    }

    @Test
    fun `a folder holding documents the open never read is kept, and said so`() {
        device.addFile("dir/a.txt", "A")
        device.addFile("dir/.git/config", "history")
        watching()

        leavesTheMirror("dir")
        windowCloses()

        assertTrue(awaitTrue { kept.isNotEmpty() }, "the folder was neither deleted nor kept with a notice")
        assertEquals(listOf("dir" to true), kept)
        assertTrue(device.exists("dir/.git/config"), "a folder holding what the open never read was deleted")
        assertTrue(device.deleteCalls.isEmpty())
    }

    @Test
    fun `a folder holding no file, renamed with the second half lost, is renamed on the device and not deleted`() {
        engine.folderTags = FakeFolderTags()
        device.addDir("old/inner")
        watching()

        assertTrue(File(mirror, "old").renameTo(File(mirror, "new")))
        engine.handleMirrorEvent(
            FileObserver.MOVED_FROM or SafSyncEngine.IN_ISDIR, File(mirror, "old"), mirror, device.treeUri,
        )
        windowCloses()

        assertTrue(awaitTrue { device.exists("new/inner") }, "the folder is not on the device where the mirror has it")
        assertTrue(device.deleteCalls.isEmpty(), "a delete was sent for a folder that was moved")
    }

    @Test
    fun `a folder holding no file whose departure never reached the watcher is renamed on the device as it arrives`() {
        engine.folderTags = FakeFolderTags()
        device.addDir("old/inner")
        watching()

        assertTrue(File(mirror, "old").renameTo(File(mirror, "new")))
        engine.handleMirrorEvent(
            FileObserver.MOVED_TO or SafSyncEngine.IN_ISDIR, File(mirror, "new"), mirror, device.treeUri,
        )

        assertTrue(awaitTrue { device.exists("new/inner") && !device.exists("old") }, "the folder was not renamed on the device")
    }

    @Test
    fun `a departure that expired while the loop was busy is still sent`() {
        device.addFile("dir/a.txt", "A")
        watching()
        leavesTheMirror("dir")

        // Another folder's arrival asks whether anything is claimable, a long time after: the lazy prune takes the
        // expired entry off the list, which is all it ever did.
        engine.hasVanishedCandidate(clock.get() + SafSyncEngine.RENAME_PAIR_WINDOW_MS + 1)

        assertTrue(
            awaitTrue { !device.exists("dir") },
            "a departure the lazy prune took off the list was forgotten, and the folder stayed on the device",
        )
    }

    @Test
    fun `a departure of a folder no watcher serves is dropped at the stop, not sent`() {
        device.addFile("dir/a.txt", "A")
        // No watcher, so no session that could send it: the folder is opened and events arrive.
        runBlocking { engine.initialSync(device.treeUri, mirror) { _, _ -> } }
        leavesTheMirror("dir")
        engine.hasVanishedCandidate(clock.get() + SafSyncEngine.RENAME_PAIR_WINDOW_MS + 1)
        assertEquals(1, synchronized(engine.vanishedLock) { engine.unclaimedDepartures.size }, "setup: nothing expired")

        engine.stopWatching()

        assertTrue(device.deleteCalls.isEmpty(), "a departure no watcher served was deleted on the device")
        assertTrue(synchronized(engine.vanishedLock) { engine.unclaimedDepartures.isEmpty() })
    }

    /** Each way a watched folder closes: a stop, a switch to another folder, and the screen going away. */
    @ParameterizedTest
    @ValueSource(strings = ["stop", "switch", "teardown"])
    fun `a folder deleted just before the folder closes is deleted on the device and does not come back`(close: String) {
        device.addFile("dir/a.txt", "A")
        device.addFile("keep.txt", "K")
        watching()

        // The window a rename may still claim it in has not closed when the folder closes.
        leavesTheMirror("dir")
        when (close) {
            "stop" -> engine.stopWatching()
            "switch" -> engine.pauseWatching()
            else -> engine.shutdown()
        }

        assertFalse(device.exists("dir"), "the folder deleted before the folder closed was left on the device")
        assertTrue(device.exists("keep.txt"), "the delete took more than the folder")
        assertTrue(synchronized(engine.vanishedLock) { engine.vanishedDirectories.isEmpty() && engine.unclaimedDepartures.isEmpty() })

        runBlocking { engine.initialSync(device.treeUri, mirror) { _, _ -> } }
        assertFalse(File(mirror, "dir").exists(), "the next open copied the deleted folder back")
    }

    /**
     * The delete of a folder the device was never told of looks the folder up with the provider, and the stop sends it
     * on the observer thread within that thread's wait: on the stopping thread, a provider that did not answer held the
     * stop, and a switch waiting behind it, for as long as it did not.
     */
    @Test
    fun `a provider that does not answer the lookup of a deleted folder does not hold the stop`() {
        device.addFile("keep.txt", "K")
        runBlocking { engine.initialSync(device.treeUri, mirror) { _, _ -> } }
        // Made after the open, so no lookup of it is cached and its delete asks the provider.
        assertTrue(File(mirror, "fresh").mkdirs())
        engine.startWatching(mirror, device.treeUri)
        engine.observerDrainGraceMs = 150L
        val asked = CountDownLatch(1)
        val release = CountDownLatch(1)
        every { device.resolver.query(any(), any(), any(), any(), any()) } answers {
            asked.countDown()
            val end = System.nanoTime() + 10_000_000_000L
            while (System.nanoTime() < end) {
                try {
                    if (release.await(100, TimeUnit.MILLISECONDS)) break
                } catch (_: InterruptedException) {
                    // A binder call does not end at an interrupt.
                }
            }
            throw IOException("not answered")
        }
        leavesTheMirror("fresh")

        val stopped = CountDownLatch(1)
        thread(isDaemon = true) {
            engine.stopWatching()
            stopped.countDown()
        }
        try {
            assertTrue(asked.await(5, TimeUnit.SECONDS), "setup: the delete of the folder did not ask the provider")
            assertTrue(
                stopped.await(SafSyncEngine.DRAIN_GRACE_MS + 2_000L, TimeUnit.MILLISECONDS),
                "the stop waited for a provider that did not answer",
            )
        } finally {
            release.countDown()
        }
    }

    @Test
    fun `a folder renamed just before the folder closes is not deleted at the close`() {
        device.addFile("old/a.txt", "A")
        watching()
        assertTrue(File(mirror, "old").renameTo(File(mirror, "new")))
        // Only the first half is handled before the folder closes.
        engine.handleMirrorEvent(
            FileObserver.MOVED_FROM or SafSyncEngine.IN_ISDIR, File(mirror, "old"), mirror, device.treeUri,
        )

        engine.stopWatching()

        assertTrue(device.deleteCalls.isEmpty(), "a folder that had only been renamed was deleted when the folder closed")
        assertEquals("A", device.text("old/a.txt"))
    }
}

/** The same cases on a provider whose document ids are paths, as external storage's are. */
class SafUnclaimedDeparturePathIdTest : SafUnclaimedDepartureTest() {
    // A getter: the base class builds its device before a subclass's own fields are set.
    override val pathIds get() = true
}
