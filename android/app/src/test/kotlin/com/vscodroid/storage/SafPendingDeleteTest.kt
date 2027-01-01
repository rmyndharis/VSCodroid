package com.vscodroid.storage

import android.os.FileObserver
import android.provider.DocumentsContract
import io.mockk.mockk
import io.mockk.unmockkAll
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.EnumSource
import java.io.File
import java.io.IOException
import java.lang.management.ManagementFactory
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.LockSupport
import kotlin.concurrent.thread

/**
 * A removal the person made in a device folder's copy that had not reached the device when the process died, or when
 * the folder closed under it, is sent by the next open of the folder instead of being copied back from the device.
 *
 * The first engine opens the folder and hears each removal as its watcher would, and is then left as a dead process
 * leaves it: its queue is never drained. A second engine over the same app storage opens the folder as the next
 * process does, recording, and sends what the open recorded ([SafSyncEngine.replayChangesDuringOpen]).
 */
open class SafPendingDeleteTest {

    open val pathIds = false

    @TempDir
    lateinit var root: File

    private lateinit var mirror: File
    private lateinit var filesDir: File
    private val device = SafVirtualDevice(pathIds = pathIds)
    private lateinit var first: SafSyncEngine
    private val engines = mutableListOf<SafSyncEngine>()

    /** The tags the folders carry once [withFolderTags] says they do, which a process that ends leaves where they are. */
    private var tagged: FolderTags? = null

    /** The delivery of each directory the first engine watches, as the kernel would call it. */
    private val deliveries = ConcurrentHashMap<String, (Int, String?) -> Unit>()
    private val kept = CopyOnWriteArrayList<String>()
    private val refused = CopyOnWriteArrayList<String>()
    private val busy = CopyOnWriteArrayList<String>()
    private val localCopies = CopyOnWriteArrayList<String>()

    @BeforeEach
    fun setUp() {
        mirror = File(root, "0123456789ab").apply { mkdirs() }
        filesDir = File(root, "files").apply { mkdirs() }
        first = prepare(device.install(filesDir))
        first.directoryWatchFactory = { dir, deliver ->
            deliveries[dir.absolutePath] = deliver
            object : OpenWatch {
                override fun start() = Unit
                override fun stop() = Unit
            }
        }
        // A folder's departure is never sent by the first engine: the window a rename may claim it in never closes.
        first.monotonicClock = { 10_000L }
    }

    @AfterEach
    fun tearDown() {
        engines.asReversed().forEach { it.shutdown() }
        File(mirror.path + SafSyncEngine.SYNCED_RECORD_SUFFIX).delete()
        File(mirror.path + SafSyncEngine.SORTED_RECORD_SUFFIX).delete()
        unmockkAll()
    }

    /** The folders carry tags from here on, in every process, as they do where the filesystem keeps extended attributes. */
    private fun withFolderTags() = FakeFolderTags().also { tags ->
        tagged = tags
        engines.forEach { it.folderTags = tags }
    }

    private fun prepare(engine: SafSyncEngine) = engine.apply {
        tagged?.let { folderTags = it }
        // A process that ended writes nothing more: what the engines before were told of is handled first, or its lines
        // reached the journal after this one's open had read it.
        engines.forEach { it.ends() }
        directoryWatchFactory = { _, _ ->
            object : OpenWatch {
                override fun start() = Unit
                override fun stop() = Unit
            }
        }
        onKeptOnDevice = { file, _, _ -> kept += file.name }
        onDeleteRefused = { refused += it.name }
        onDeleteBusy = { busy += it.name }
        onLocalCopiesPreserved = { files -> localCopies += files.map { it.name } }
        // Each engine stands for a process of its own, whose marks the next one settles.
        processToken = "process-${engines.size}"
        engines += this
    }

    /** The first engine opens the folder as the editor does and watches it; [holding] keeps what it queues from being sent, as death does. */
    private fun watching(holding: Boolean = true) {
        runBlocking { first.initialSync(device.treeUri, mirror, recordChanges = true) { _, _ -> } }
        first.startWatching(mirror, device.treeUri)
        // A rescan asked for before then waits for what the open recorded to be sent, and the tests ask for theirs directly.
        assertTrue(awaitTrue { first.replayOver() }, "precondition: what the open recorded was never sent")
        // Held only now: the replay lets live jobs go once it is done, those held before it too.
        if (holding) first.session.holdLiveJobs()
    }

    private fun fire(event: Int, path: String) {
        val file = File(mirror, path)
        deliveries.getValue(file.parentFile.absolutePath)(event, file.name)
    }

    /** The person deletes the file at [path] and the first engine hears it and queues the delete, which never runs. */
    private fun deletedUnsent(path: String) {
        assertTrue(File(mirror, path).delete())
        fire(FileObserver.DELETE, path)
        assertTrue(
            awaitTrue { first.session.underway().any { it.type == SyncType.DELETE && it.localPath == File(mirror, path).path } },
            "precondition: the first engine never queued the delete of $path",
        )
    }

    /** The next process opens the folder as the editor does, recording, and [sending] what the open recorded. */
    private fun nextOpen(sending: Boolean = true, beforeSending: (SafSyncEngine) -> Unit = {}): SafSyncEngine {
        val engine = prepare(SafSyncEngine(device.context))
        opensNext(engine, device.treeUri, mirror)
        val changes = checkNotNull(engine.takeChangesDuringOpen(mirror)) { "the open kept no record of its changes" }
        if (sending) {
            beforeSending(engine)
            engine.replayChangesDuringOpen(changes, mirror, device.treeUri)
            engine.runWriteBackLoop { false }
        } else {
            changes.close()
        }
        return engine
    }

    /**
     * [engine] opens the folder, recording, and the process dies where [install] puts the stop it is given: what the
     * journal, the marks and the record held there is put back after the open's own ending, which a process that died
     * never runs.
     */
    private fun diedOpening(engine: SafSyncEngine = first, install: (stop: () -> Unit) -> Unit) {
        var disk: Map<File, ByteArray?>? = null
        install {
            disk = appFiles()
            throw ProcessDeath()
        }
        val died = runCatching { opensNext(engine, device.treeUri, mirror) }
        engine.beforeOpenRecord = {}
        engine.afterOwnMove = {}
        assertTrue(died.exceptionOrNull() is ProcessDeath, "precondition: the open did not die as arranged: $died")
        putBack(checkNotNull(disk))
    }

    /** What the journal, the record and the marks hold now, which [putBack] leaves as a death at this moment would. */
    private fun appFiles(): Map<File, ByteArray?> =
        (listOf(first.deleteJournal(), File(mirror.path + SafSyncEngine.SYNCED_RECORD_SUFFIX), first.takenCopies(mirror)) +
            markDir.listFiles().orEmpty())
            .associateWith { file -> file.takeIf { it.isFile }?.readBytes() }

    private fun putBack(files: Map<File, ByteArray?>) {
        markDir.listFiles()?.forEach { it.delete() }
        for ((file, bytes) in files) if (bytes == null) file.delete() else file.writeBytes(bytes)
    }

    @Test
    fun `files deleted while a folder opened, their events lost, are deleted on the device after the process died during that open`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        device.addFile("c.txt", "C")
        runBlocking { first.initialSync(device.treeUri, mirror) { _, _ -> } }
        // Changed on the device since: the open takes the old copy from its name itself, to put the new one there.
        device.editElsewhere("c.txt", "C as another app wrote it")
        // New on the device and new in the editor since: the open fetches the one, into a folder it makes, and sends the
        // other, and its record takes neither row before the process dies.
        device.addFile("new.txt", "N")
        device.addFile("made/n.txt", "M")
        File(mirror, "up.txt").writeText("U")
        val removed = listOf("b.txt", "c.txt", "new.txt", "made/n.txt", "up.txt")
        var deleted = false
        diedOpening(install = { stop ->
            first.beforeOpenRecord = {
                deleted = removed.map { File(mirror, it).delete() }.all { it }
                stop()
            }
        })
        assertTrue(deleted, "precondition: the files were not deleted as the open ran")
        assertEquals("U", device.text("up.txt"), "precondition: the open did not send the new file")

        // Their events never reach the watcher: the process dies with them in the kernel's queue.
        nextOpen()

        for (path in removed) assertFalse(device.exists(path), "$path, deleted while the folder opened, was left on the device")
        for (path in removed) assertFalse(File(mirror, path).exists(), "$path was copied back")
        assertEquals("A", device.text("a.txt"))
        assertEquals(emptySet<String>(), pending())
        noNotices()
    }

    @Test
    fun `a file deleted during a folder's first open, its event lost, is deleted on the device after the process died during it`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        var deleted = false
        diedOpening(install = { stop ->
            first.beforeOpenRecord = {
                deleted = File(mirror, "b.txt").delete()
                stop()
            }
        })
        assertTrue(deleted, "precondition: the file was not deleted as the open ran")

        nextOpen()

        assertFalse(device.exists("b.txt"), "the file deleted during the first open was left on the device")
        assertEquals("A", device.text("a.txt"))
        assertEquals(emptySet<String>(), pending())
        noNotices()
    }

    /**
     * The take of the copy being replaced is the open's own move. Heard as the person's removal, with a folder at the name
     * by the time what the open recorded is sent, it was told of as a file kept in the device folder, which nobody removed.
     */
    @Test
    fun `a folder made at a file's name as the device's newer copy replaces it is not told of as the file's removal`() {
        device.addFile("x.txt", "first")
        runBlocking { first.initialSync(device.treeUri, mirror) { _, _ -> } }
        device.editElsewhere("x.txt", "edited elsewhere")
        val file = File(mirror, "x.txt")
        first.takeOldCopy = { dest, take ->
            take()
            if (dest == file) {
                // As the kernel tells the open's recording of the take, and of the folder made at the name after it.
                fire(FileObserver.MOVED_FROM, "x.txt")
                assertTrue(file.mkdir())
                fire(FileObserver.CREATE or SafSyncEngine.IN_ISDIR, "x.txt")
            }
        }

        watching(holding = false)
        first.stopWatching()

        assertTrue(file.isDirectory, "precondition: no folder was made at the name as the copy was replaced")
        assertTrue(device.deleteCalls.isEmpty(), "a delete was sent: ${device.deleteCalls}")
        assertEquals("edited elsewhere", device.text("x.txt"))
        assertEquals(emptyList<String>(), kept + refused, "the take was told of as a removal the device would not have")
    }

    @Test
    fun `a file whose edited copy an open set aside, the process dying before the device's took its name, stays on the device`() {
        device.addFile("a.txt", "A")
        device.addFile("keep.txt", "K")
        runBlocking { first.initialSync(device.treeUri, mirror) { _, _ -> } }
        // Another app wrote the file again as it was, later than an edit no sync wrote.
        device.editElsewhere("a.txt", "A")
        File(mirror, "a.txt").apply { writeText("edited in the editor") }.setLastModified(1_000L)
        diedOpening(install = { stop -> first.afterOwnMove = stop })
        assertFalse(File(mirror, "a.txt").exists(), "precondition: the open did not set the edited copy aside")

        nextOpen()

        assertEquals("A", device.text("a.txt"), "the file whose copy the open set aside was deleted on the device")
        assertTrue(device.deleteCalls.isEmpty(), "a delete was sent: ${device.deleteCalls}")
        assertEquals(emptySet<String>(), pending())
    }

    @Test
    fun `a folder renamed and made again under its name, the next process dying while it opened, loses nothing and is renamed after`() {
        device.addFile("dir/x.txt", "X")
        device.addFile("dir/.git/HEAD", "ref")
        watching()
        renamedUnsent("dir", "moved")
        assertTrue(File(mirror, "dir").mkdir())
        // A new file under the old name, of the same name as one the renamed folder holds.
        File(mirror, "dir/x.txt").writeText("a new one")
        fire(FileObserver.CREATE or SafSyncEngine.IN_ISDIR, "dir")
        val second = prepare(SafSyncEngine(device.context))

        var deleted = false
        diedOpening(second, install = { stop ->
            second.beforeOpenRecord = {
                deleted = File(mirror, "dir/x.txt").delete()
                stop()
            }
        })
        assertTrue(deleted, "precondition: the new file was not deleted as the open ran")
        nextOpenWatching()

        assertTrue(awaitTrue { device.find("dir")?.isDirectory == true && device.exists("moved/x.txt") })
        assertEquals(listOf("X", "ref"), settledOnDevice("moved/x.txt", "moved/.git/HEAD"), "the folder lost what the open never reached")
        assertTrue(device.deleteCalls.isEmpty(), "a delete was sent for what had only been moved: ${device.deleteCalls}")
    }

    @Test
    fun `folders another app removed from the device leave the copy at the next open, and the empty ones with them`() {
        device.addFile("gone/a.txt", "A")
        device.addFile("gone/sub/b.txt", "B")
        device.addDir("empty")
        device.addFile("held/f.txt", "F")
        device.addFile("keep.txt", "K")
        runBlocking { first.initialSync(device.treeUri, mirror) { _, _ -> } }
        assertTrue(File(mirror, "empty").isDirectory, "precondition: the empty folder was not copied")
        // Only in the app: a folder made in the editor and not yet sent, and history in a folder the device had.
        assertTrue(File(mirror, "mine").mkdir() && File(mirror, "held/.git").mkdirs())
        File(mirror, "held/.git/HEAD").writeText("ref")
        for (folder in listOf("gone", "empty", "held")) device.removeElsewhere(folder)

        runBlocking { first.initialSync(device.treeUri, mirror, recordChanges = true) { _, _ -> } }

        assertFalse(File(mirror, "gone").exists(), "a folder removed on the device stands empty in the editor")
        assertFalse(File(mirror, "empty").exists(), "an empty folder removed on the device stands in the editor")
        assertEquals("ref", File(mirror, "held/.git/HEAD").readText(), "a folder holding what only the app has was removed")
        assertFalse(File(mirror, "held/f.txt").exists())
        assertTrue(File(mirror, "mine").isDirectory, "a folder made in the editor was removed")
        assertTrue(device.deleteCalls.isEmpty(), "a delete was sent: ${device.deleteCalls}")
        assertEquals(emptySet<String>(), pending(), "the open's own removals were written down as the person's")
    }

    @Test
    fun `a folder another app removed leaves a copy whose record no complete open listed folders for`() {
        device.addFile("gone/sub/b.txt", "B")
        device.addFile("keep.txt", "K")
        runBlocking { first.initialSync(device.treeUri, mirror) { _, _ -> } }
        // As an earlier build left the sorted mark: empty.
        File(mirror.path + SafSyncEngine.SORTED_RECORD_SUFFIX).writeText("")
        device.removeElsewhere("gone")

        runBlocking { first.initialSync(device.treeUri, mirror, recordChanges = true) { _, _ -> } }

        assertFalse(File(mirror, "gone").exists(), "a folder removed on the device stands empty in the editor")
        assertEquals("K", File(mirror, "keep.txt").readText())
    }

    @Test
    fun `a folder an open removed as the device did is not taken for the person's after the process died`() {
        device.addFile("gone/a.txt", "A")
        device.addFile("keep.txt", "K")
        runBlocking { first.initialSync(device.treeUri, mirror) { _, _ -> } }
        device.removeElsewhere("gone")
        watching(holding = false)
        // Another app makes it again, empty, before the process dies.
        device.addDir("gone")
        nextOpen()

        assertTrue(device.find("gone")?.isDirectory == true, "the folder another app made again was deleted")
        assertTrue(device.deleteCalls.isEmpty(), "a delete was sent: ${device.deleteCalls}")
        assertEquals(emptySet<String>(), pending())
    }

    /**
     * A folder past the watch cap, opened once: its watches go to the root and the folders directly in it, so that
     * `deep/er`, a level further down, is never watched.
     */
    private fun pastTheCap() {
        device.addFile("deep/er/x.txt", "X")
        device.addFile("deep/er/y.txt", "Y")
        device.addFile("deep/er/.git/HEAD", "ref")
        device.addFile("keep.txt", "K")
        // On the device, as a project holds them: made empty in the copy alone, they were all new to the rescan after
        // the next open, which sent each, and the provider calls the test records took the whole heap.
        repeat(SafSyncEngine.MAX_WATCHED_DIRECTORIES) { device.addDir("f%04d".format(it)) }
        runBlocking { first.initialSync(device.treeUri, mirror) { _, _ -> } }
    }

    @Test
    fun `a file deleted in a folder past the watch cap is deleted on the device when the folder is opened again`() {
        pastTheCap()
        watching(holding = false)
        assertTrue(first.watchers.keys.none { it == File(mirror, "deep/er") }, "precondition: the folder was watched")

        assertTrue(File(mirror, "deep/er/x.txt").delete())
        first.stopWatching()
        nextOpen()

        assertFalse(device.exists("deep/er/x.txt"), "the file deleted past the watch cap was left on the device")
        assertFalse(File(mirror, "deep/er/x.txt").exists(), "the next open copied the deleted file back")
        assertEquals("Y", device.text("deep/er/y.txt"))
        assertEquals(emptySet<String>(), pending())
    }

    /** A folder past the cap is not watched as its folder opens either, so a deletion there waits for the next open. */
    @Test
    fun `a file deleted past the watch cap while its folder opens is deleted on the device at the next open`() {
        pastTheCap()
        val deep = device.find("deep/er")!!.id
        var deleted = false
        device.onListed = { parent -> if (parent == deep && File(mirror, "deep/er/x.txt").delete()) deleted = true }
        nextOpen()
        device.onListed = null
        assertTrue(deleted, "precondition: the file was deleted while the folder opened")

        nextOpen()

        assertFalse(device.exists("deep/er/x.txt"), "the file deleted as the folder opened was left on the device")
        assertFalse(File(mirror, "deep/er/x.txt").exists(), "the next open copied the deleted file back")
        assertEquals("Y", device.text("deep/er/y.txt"))
    }

    @Test
    fun `a file deleted past the watch cap while a switch had left the folder is deleted on the device when it is opened again`() {
        pastTheCap()
        watching(holding = false)
        first.pauseWatching()

        assertTrue(File(mirror, "deep/er/x.txt").delete())
        // The switch lands: the other folder's watcher begins, and the recording of this one ends.
        first.dropPausedRecording()
        assertTrue(awaitTrue { "deep/er/x.txt" in pending() }, "the removal past the watch cap was not written down: ${pending()}")
        nextOpen()

        assertFalse(device.exists("deep/er/x.txt"), "the file deleted past the watch cap was left on the device")
        assertEquals("Y", device.text("deep/er/y.txt"))
    }

    @Test
    fun `a file deleted past the watch cap before the process died is deleted on the device at the next open`() {
        pastTheCap()
        watching(holding = false)

        assertTrue(File(mirror, "deep/er/x.txt").delete())
        nextOpen()

        assertFalse(device.exists("deep/er/x.txt"), "the file deleted past the watch cap was left on the device")
        assertEquals("Y", device.text("deep/er/y.txt"))
    }

    /** Nothing can be added to the journal, as on a full device: a directory stands where it is kept. */
    private fun journalBlocked(): File = first.deleteJournal().also {
        it.delete()
        assertTrue(File(it, "stays").mkdirs(), "precondition: nothing stands in the way of the journal")
    }

    @Test
    fun `an open that cannot write down what a dead process left removed copies nothing, and a later one sends it`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        watching()
        // Unheard, as a removal whose event was lost with the process.
        assertTrue(File(mirror, "a.txt").delete())
        val journal = journalBlocked()

        assertThrows(PendingRemovalsUnsavedException::class.java) { nextOpen() }
        assertFalse(File(mirror, "a.txt").exists(), "the open copied the removed file back")

        assertTrue(journal.deleteRecursively())
        nextOpen()

        assertFalse(device.exists("a.txt"), "the removed file was left on the device")
        assertFalse(File(mirror, "a.txt").exists(), "the removed file came back")
        assertEquals("B", device.text("b.txt"))
        assertEquals(emptySet<String>(), pending())
    }

    @Test
    fun `a removal a watch's end could not write down is kept for the next open of the folder in the same process`() {
        pastTheCap()
        watching(holding = false)
        first.pauseWatching()
        assertTrue(File(mirror, "deep/er/x.txt").delete())
        val journal = journalBlocked()
        // The switch lands, and the recording of this folder ends with nowhere to write.
        first.dropPausedRecording()
        fun reopen() = runBlocking { first.initialSync(device.treeUri, mirror, recordChanges = true) { _, _ -> } }

        assertThrows(PendingRemovalsUnsavedException::class.java) { reopen() }
        assertFalse(File(mirror, "deep/er/x.txt").exists(), "the open copied the removed file back")

        assertTrue(journal.deleteRecursively())
        reopen()
        first.replayChangesDuringOpen(checkNotNull(first.takeChangesDuringOpen(mirror)), mirror, device.treeUri)
        first.runWriteBackLoop { false }

        assertFalse(device.exists("deep/er/x.txt"), "the file deleted past the watch cap was left on the device")
        assertEquals("Y", device.text("deep/er/y.txt"))
    }

    @Test
    fun `a file deleted past the watch cap while an open that then failed ran is deleted on the device at the next open`() {
        pastTheCap()
        var deleted = false
        // The open fails as it lists the folder, before it reaches any file.
        device.onListed = {
            deleted = File(mirror, "deep/er/x.txt").delete()
            throw ProcessDeath()
        }
        val failure = runCatching { runBlocking { first.initialSync(device.treeUri, mirror, recordChanges = true) { _, _ -> } } }
        device.onListed = null
        assertTrue(deleted && failure.isFailure, "precondition: the open did not fail as arranged: $failure")
        assertTrue(awaitTrue { "deep/er/x.txt" in pending() }, "the removal past the watch cap was not written down: ${pending()}")

        nextOpen()

        assertFalse(device.exists("deep/er/x.txt"), "the file deleted past the watch cap was left on the device")
        assertEquals("Y", device.text("deep/er/y.txt"))
    }

    @Test
    fun `a folder renamed past the watch cap before the folder closed is renamed on the device at the next open`() {
        pastTheCap()
        watching(holding = false)

        assertTrue(File(mirror, "deep/er").renameTo(File(mirror, "deep/moved")))
        first.stopWatching()
        nextOpenWatching()

        assertEquals(listOf("X", "ref"), settledOnDevice("deep/moved/x.txt", "deep/moved/.git/HEAD"))
        assertFalse(device.exists("deep/er"), "the device kept the folder under its old name")
        assertTrue(device.deleteCalls.isEmpty(), "a delete was sent for a rename: ${device.deleteCalls}")
    }

    @Test
    fun `a file deleted past the watch cap while the folder opened is deleted on the device when it is opened again`() {
        pastTheCap()
        var deleted = false
        device.onListed = { if (!deleted) deleted = File(mirror, "deep/er/x.txt").delete() }
        runBlocking { first.initialSync(device.treeUri, mirror, recordChanges = true) { _, _ -> } }
        device.onListed = null
        assertTrue(deleted, "precondition: the file was not deleted as the folder opened")
        assertFalse(File(mirror, "deep/er/x.txt").exists(), "the open copied the file deleted while it ran back")
        first.startWatching(mirror, device.treeUri)
        first.stopWatching()
        nextOpen()

        assertFalse(device.exists("deep/er/x.txt"), "the file deleted past the watch cap was left on the device")
    }

    @Test
    fun `a folder renamed past the watch cap while the folder opened is renamed on the device by that open's watch`() {
        pastTheCap()
        var moved = false
        device.onListed = { if (!moved) moved = File(mirror, "deep/er").renameTo(File(mirror, "deep/moved")) }
        runBlocking { first.initialSync(device.treeUri, mirror, recordChanges = true) { _, _ -> } }
        device.onListed = null
        assertTrue(moved, "precondition: the folder was not renamed as the folder opened")

        first.startWatching(mirror, device.treeUri)

        assertTrue(awaitTrue { device.exists("deep/moved/.git/HEAD") && !device.exists("deep/er") }, "the rename was not sent")
        assertEquals("X", device.text("deep/moved/x.txt"))
    }

    @Test
    fun `a file in a folder made past the watch cap while a folder opened, deleted before the process died then, is deleted on the device`() {
        pastTheCap()
        // New on the device: the open makes the folder, which no watch is left for.
        device.addFile("zz/new.txt", "N")
        var deleted = false
        diedOpening(install = { stop ->
            first.beforeOpenRecord = {
                deleted = File(mirror, "zz/new.txt").delete()
                stop()
            }
        })
        assertTrue(deleted, "precondition: the file was not deleted as the open ran")

        nextOpen()

        assertFalse(device.exists("zz/new.txt"), "the file deleted past the watch cap was left on the device")
        assertEquals(emptySet<String>(), pending())
    }

    @Test
    fun `a file replaced by a folder past the watch cap before the process died keeps the device's file and the person's folder`() {
        pastTheCap()
        watching(holding = false)
        assertTrue(first.watchers.keys.none { it == File(mirror, "deep/er") }, "precondition: the folder was watched")

        // No watch reaches this folder, so nothing of it is heard: the open meets two kinds at one name.
        val replaced = File(mirror, "deep/er/x.txt")
        assertTrue(replaced.delete())
        assertTrue(replaced.mkdir())
        File(replaced, "n.txt").writeText("N")
        nextOpen()

        assertEquals("X", device.text("deep/er/x.txt"), "the device's file was replaced")
        assertEquals(1, device.count("deep/er/x.txt"))
        assertEquals("X", File(mirror, "deep/er/x.txt").readText(), "the copy of the device's file was not put back")
        val kept = File(mirror, "deep/er").list().orEmpty().filter { it.startsWith("x.txt.local-") }
        assertEquals(1, kept.size, "the person's folder was not kept: ${File(mirror, "deep/er").list()?.toList()}")
        assertEquals("N", File(mirror, "deep/er/${kept.single()}/n.txt").readText())
        assertEquals("N", device.text("deep/er/${kept.single()}/n.txt"), "the person's folder did not reach the device")
        assertEquals(listOf(kept.single()), localCopies, "the person was not told of the folder kept")
        assertTrue(device.deleteCalls.isEmpty(), "a delete was sent: ${device.deleteCalls}")
        assertEquals("Y", device.text("deep/er/y.txt"))
    }

    /** The next process opens the folder and watches it, as the editor does, so that a rescan the open asks for runs. */
    private fun nextOpenWatching(heard: Boolean = false): SafSyncEngine {
        val engine = prepare(SafSyncEngine(device.context))
        // [fire] then tells this engine's watches, as it told the first one's.
        if (heard) engine.directoryWatchFactory = first.directoryWatchFactory
        opensNext(engine, device.treeUri, mirror)
        engine.startWatching(mirror, device.treeUri)
        settle(engine)
        return engine
    }

    private fun journal(): Map<String, PendingDelete> = synchronized(SafSyncEngine.deleteJournalLock) {
        first.readDeleteJournal().associateBy { File(it.path).toRelativeString(mirror) }
    }

    /** The removals still to be sent; one the device declined, kept for what comes after it ([PendingDelete.kept]), is not one. */
    private fun pending(): Set<String> = synchronized(SafSyncEngine.deleteJournalLock) {
        first.readDeleteJournal().filterNot { it.kept }.mapTo(HashSet()) { File(it.path).toRelativeString(mirror) }
    }

    private fun noNotices() = assertTrue(kept.isEmpty() && refused.isEmpty() && busy.isEmpty(), "told $kept $refused $busy")

    private val probeDir by lazy { File(root, "probe") }

    /** The first engine measures the kernel's queue of events with a probe whose watch the test drives. */
    private fun probing(): EventQueueProbe = first.newEventQueue(probeDir).also {
        first.eventQueue = it
        first.lostEventsWork = { work -> work() }
    }

    /** The probes on their way, oldest first. */
    private fun probes(): List<String> = probeDir.list().orEmpty().sortedBy { it.toLong() }

    private fun arrive(name: String) = deliveries.getValue(probeDir.absolutePath)(FileObserver.CREATE, name)

    /** The kernel's queue drops events: of the probes on their way and the two the next events write, only the last arrives. */
    private fun eventsLost() {
        val queue = checkNotNull(first.eventQueue)
        val before = queue.epoch
        repeat(2 * EventQueueProbe.PROBE_EVERY.toInt()) { queue.delivered() }
        arrive(probes().last())
        assertEquals(before + 1, queue.epoch, "precondition: the probe did not tell of the loss")
    }

    /** Every probe on its way arrives, in the order written: nothing was lost. */
    private fun probesArrive() = probes().forEach(::arrive)

    /** Another folder's watcher starts, which ends what a switch recorded of this one. */
    private fun otherFolderWatched() =
        first.startWatching(File(filesDir, "other-mirror").apply { mkdirs() }, mockk(relaxed = true))

    @Test
    fun `a file deleted in the editor whose delete never ran is deleted on the device at the next open`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        watching()

        deletedUnsent("b.txt")
        assertEquals(setOf("b.txt"), pending(), "the removal was not written down as it was heard")

        nextOpen()

        assertFalse(device.exists("b.txt"), "the file deleted before the process died was left on the device")
        assertFalse(File(mirror, "b.txt").exists(), "the next open copied the deleted file back")
        assertEquals("A", device.text("a.txt"))
        assertEquals(emptySet<String>(), pending(), "the removal sent was left in the journal")
        noNotices()
    }

    @Test
    fun `a folder deleted in the Explorer just before the process died is deleted on the device at the next open`() {
        device.addFile("dir/a.txt", "A")
        device.addFile("dir/b.txt", "B")
        device.addFile("keep.txt", "K")
        watching()

        // The Explorer deletes by moving the folder out of the tree, and its delete waits for a rename to claim it.
        assertTrue(File(mirror, "dir").deleteRecursively())
        fire(FileObserver.MOVED_FROM or SafSyncEngine.IN_ISDIR, "dir")
        assertTrue(
            awaitTrue { synchronized(first.vanishedLock) { first.vanishedDirectories.isNotEmpty() } },
            "precondition: the first engine never held the departure",
        )
        assertEquals(setOf("dir"), pending())

        nextOpen()

        assertFalse(device.exists("dir"), "the folder deleted before the process died was left on the device")
        assertFalse(File(mirror, "dir").exists(), "the next open copied the deleted folder back")
        assertEquals("K", device.text("keep.txt"))
        assertEquals(emptySet<String>(), pending())
        noNotices()
    }

    @Test
    fun `a folder removed with rm -r that died part way is gone from the device after the next open`() {
        device.addFile("dir/a.txt", "A")
        device.addFile("dir/b.txt", "B")
        device.addFile("keep.txt", "K")
        watching()

        // rm -r removes the files before the folder, and the first file's delete had reached the device.
        deletedUnsent("dir/a.txt")
        device.removeElsewhere("dir/a.txt")
        deletedUnsent("dir/b.txt")
        assertTrue(File(mirror, "dir").delete())
        fire(FileObserver.DELETE or SafSyncEngine.IN_ISDIR, "dir")
        assertEquals(setOf("dir/a.txt", "dir/b.txt", "dir"), pending())

        nextOpen()

        assertFalse(device.exists("dir"), "part of the folder removed before the process died was left on the device")
        assertFalse(File(mirror, "dir").exists(), "the next open copied part of the removed folder back")
        assertEquals("K", device.text("keep.txt"))
        assertEquals(emptySet<String>(), pending())
        noNotices()
    }

    @Test
    fun `a file deleted while a switch had left the folder is deleted on the device when the folder opens again`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        watching(holding = false)
        first.pauseWatching()

        assertTrue(File(mirror, "b.txt").delete())
        fire(FileObserver.DELETE, "b.txt")
        assertEquals(setOf("b.txt"), pending(), "the switch's recording did not write the removal down")

        // Opening the folder again ends what the switch recorded before the open's own watches start.
        runBlocking { first.initialSync(device.treeUri, mirror, recordChanges = true) { _, _ -> } }
        first.replayChangesDuringOpen(checkNotNull(first.takeChangesDuringOpen(mirror)), mirror, device.treeUri)
        first.runWriteBackLoop { false }

        assertFalse(device.exists("b.txt"), "the file deleted while the folder was switched away from was left on the device")
        assertFalse(File(mirror, "b.txt").exists(), "opening the folder again copied the deleted file back")
        assertEquals(emptySet<String>(), pending())
        noNotices()
    }

    @Test
    fun `a file deleted while a switch had left the folder is deleted on the device after another folder was watched`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        watching(holding = false)
        first.pauseWatching()
        assertTrue(File(mirror, "b.txt").delete())
        fire(FileObserver.DELETE, "b.txt")

        // Another folder's watcher ends the recording of the folder the switch left.
        first.startWatching(File(filesDir, "other-mirror").apply { mkdirs() }, mockk(relaxed = true))
        first.pauseWatching()
        nextOpen()

        assertFalse(device.exists("b.txt"), "the file deleted while the folder was switched away from was left on the device")
        assertFalse(File(mirror, "b.txt").exists(), "the next open copied the deleted file back")
        assertEquals(emptySet<String>(), pending())
        noNotices()
    }

    @Test
    fun `a file deleted after the open was done but before the watcher took over is deleted on the device at the next open`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        runBlocking { first.initialSync(device.treeUri, mirror, recordChanges = true) { _, _ -> } }

        // The open's own watches still record, and the process ends before the watcher takes over from them.
        assertTrue(File(mirror, "b.txt").delete())
        fire(FileObserver.DELETE, "b.txt")
        assertEquals(setOf("b.txt"), pending(), "the removal was not written down as it was heard")

        nextOpen()

        assertFalse(device.exists("b.txt"), "the file deleted before the process died was left on the device")
        assertFalse(File(mirror, "b.txt").exists(), "the next open copied the deleted file back")
        assertEquals("A", device.text("a.txt"))
        assertEquals(emptySet<String>(), pending())
        noNotices()
    }

    @Test
    fun `a file deleted after the open passed it is deleted on the device though the process died before the watcher took over`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        runBlocking { first.initialSync(device.treeUri, mirror) { _, _ -> } }

        // Deleted while the folder opens again, once that open has passed it; the process ends before the watcher starts.
        runBlocking {
            first.initialSync(device.treeUri, mirror, recordChanges = true) { done, _ ->
                if (done == 1 && File(mirror, "a.txt").delete()) fire(FileObserver.DELETE, "a.txt")
            }
        }
        assertEquals(setOf("a.txt"), pending(), "the open did not write down the removal it recorded")

        nextOpen()

        assertFalse(device.exists("a.txt"), "the file deleted while the folder opened was left on the device")
        assertFalse(File(mirror, "a.txt").exists(), "the next open copied the deleted file back")
        assertEquals("B", device.text("b.txt"))
        assertEquals(emptySet<String>(), pending())
        noNotices()
    }

    @Test
    fun `a file deleted while an open that then failed ran is deleted on the device at the next open`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        runBlocking { first.initialSync(device.treeUri, mirror) { _, _ -> } }

        // Deleted while the folder opens again, and that open then fails: no watcher takes over what it recorded.
        val failure = runCatching {
            runBlocking {
                first.initialSync(device.treeUri, mirror, recordChanges = true) { _, _ ->
                    if (File(mirror, "b.txt").delete()) {
                        fire(FileObserver.DELETE, "b.txt")
                        throw IllegalStateException("the provider went away")
                    }
                }
            }
        }.exceptionOrNull()
        assertEquals("the provider went away", failure?.message, "precondition: the open did not fail as arranged")
        assertEquals(setOf("b.txt"), pending(), "the failed open did not write down the removal it recorded")

        nextOpen()

        assertFalse(device.exists("b.txt"), "the file deleted while the failed open ran was left on the device")
        assertFalse(File(mirror, "b.txt").exists(), "the next open copied the deleted file back")
        assertEquals("A", device.text("a.txt"))
        assertEquals(emptySet<String>(), pending())
        noNotices()
    }

    @Test
    fun `a file deleted before the open reached it is deleted on the device though the process died during the open`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        device.addFile("c.txt", "C")
        runBlocking { first.initialSync(device.treeUri, mirror) { _, _ -> } }

        // The open goes through the device's documents in order: b.txt is deleted once it has passed a.txt, and the
        // process dies once it has passed b.txt, before it ends.
        val passedB = CountDownLatch(1)
        val death = CountDownLatch(1)
        val opening = thread {
            runCatching {
                runBlocking {
                    first.initialSync(device.treeUri, mirror, recordChanges = true) { done, _ ->
                        if (done == 1 && File(mirror, "b.txt").delete()) fire(FileObserver.DELETE, "b.txt")
                        if (done == 2) {
                            passedB.countDown()
                            death.await()
                            throw IllegalStateException("the process is gone")
                        }
                    }
                }
            }
        }
        val journalAtDeath = try {
            assertTrue(passedB.await(10, TimeUnit.SECONDS), "precondition: the open never passed b.txt")
            assertEquals(setOf("b.txt"), pending(), "the open did not write the removal down when it reached the path")
            first.deleteJournal().readBytes()
        } finally {
            death.countDown()
            opening.join(10_000)
        }
        // The rest of the open ran only to free the folder, which a dead process holds no more: what it wrote goes.
        first.deleteJournal().writeBytes(journalAtDeath)

        nextOpen()

        assertFalse(device.exists("b.txt"), "the file deleted while the folder opened was left on the device")
        assertFalse(File(mirror, "b.txt").exists(), "the next open copied the deleted file back")
        assertEquals("C", device.text("c.txt"))
        assertEquals(emptySet<String>(), pending())
        noNotices()
    }

    @Test
    fun `a file deleted after the open passed it is deleted on the device though the process died during the open`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        device.addFile("c.txt", "C")
        runBlocking { first.initialSync(device.treeUri, mirror) { _, _ -> } }

        // a.txt is deleted once the open has passed it and b.txt, and the process dies before the open ends.
        val deleted = CountDownLatch(1)
        val death = CountDownLatch(1)
        val opening = thread {
            runCatching {
                runBlocking {
                    first.initialSync(device.treeUri, mirror, recordChanges = true) { done, _ ->
                        if (done == 2) {
                            if (File(mirror, "a.txt").delete()) fire(FileObserver.DELETE, "a.txt")
                            deleted.countDown()
                            death.await()
                            throw IllegalStateException("the process is gone")
                        }
                    }
                }
            }
        }
        val journalAtDeath = try {
            assertTrue(deleted.await(10, TimeUnit.SECONDS), "precondition: the open never passed b.txt")
            assertEquals(setOf("a.txt"), pending(), "the removal was not written down as it was heard")
            first.deleteJournal().readBytes()
        } finally {
            death.countDown()
            opening.join(10_000)
        }
        // The rest of the open ran only to free the folder, which a dead process holds no more: what it wrote goes.
        first.deleteJournal().writeBytes(journalAtDeath)

        nextOpen()

        assertFalse(device.exists("a.txt"), "the file deleted while the folder opened was left on the device")
        assertFalse(File(mirror, "a.txt").exists(), "the next open copied the deleted file back")
        assertEquals("C", device.text("c.txt"))
        assertEquals(emptySet<String>(), pending())
        noNotices()
    }

    /**
     * The first engine opens the folder, recording; once the open has fetched the device's [text] into [path] the
     * person deletes the copy, and the process dies before the open ends. The journal is left as the death left it:
     * the rest of the open ran only to free the folder, which a dead process holds no more.
     */
    private fun deletedAfterFetchThenDied(path: String, text: String) {
        val deleted = CountDownLatch(1)
        val death = CountDownLatch(1)
        val opening = thread {
            runCatching {
                runBlocking {
                    first.initialSync(device.treeUri, mirror, recordChanges = true) { _, _ ->
                        val copy = File(mirror, path)
                        if (deleted.count > 0 && copy.isFile && copy.readText() == text && copy.delete()) {
                            fire(FileObserver.DELETE, path)
                            deleted.countDown()
                            death.await()
                            throw IllegalStateException("the process is gone")
                        }
                    }
                }
            }
        }
        val journalAtDeath = try {
            assertTrue(deleted.await(10, TimeUnit.SECONDS), "precondition: the open never fetched $path")
            assertEquals(setOf(path), pending(), "the removal was not written down as it was heard")
            first.deleteJournal().readBytes()
        } finally {
            death.countDown()
            opening.join(10_000)
        }
        first.deleteJournal().writeBytes(journalAtDeath)
    }

    @Test
    fun `a file new on the device, deleted after the open fetched it, is deleted on the device though the process died during the open`() {
        device.addFile("a.txt", "A")
        device.addFile("c.txt", "C")
        runBlocking { first.initialSync(device.treeUri, mirror) { _, _ -> } }
        // New since that open, so no row of the record vouches for it: the open that dies is the first to read it.
        device.addFile("b.txt", "B")

        deletedAfterFetchThenDied("b.txt", "B")
        nextOpen()

        assertFalse(device.exists("b.txt"), "the new file deleted while the folder opened was left on the device")
        assertFalse(File(mirror, "b.txt").exists(), "the next open copied the deleted file back")
        assertEquals("C", device.text("c.txt"))
        assertEquals(emptySet<String>(), pending())
        noNotices()
    }

    @Test
    fun `a file another app changed since the last open, deleted after the open fetched it, is deleted on the device though the process died during the open`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        device.addFile("c.txt", "C")
        runBlocking { first.initialSync(device.treeUri, mirror) { _, _ -> } }
        // The record's row holds the digest of the version before; the open that dies fetches this one.
        device.editElsewhere("b.txt", "B as another app wrote it")

        deletedAfterFetchThenDied("b.txt", "B as another app wrote it")
        nextOpen()

        assertFalse(device.exists("b.txt"), "the version the person deleted was left on the device")
        assertFalse(File(mirror, "b.txt").exists(), "the next open copied the deleted file back")
        assertEquals("C", device.text("c.txt"))
        assertEquals(emptySet<String>(), pending())
        noNotices()
    }

    @Test
    fun `an open that died as it set the editor's version of a file aside deletes nothing at the next open`() {
        device.addFile("a.txt", "A")
        device.addFile("x.txt", "X")
        watching(holding = false)
        first.pauseWatching()
        // Changed on both sides while the folder was closed, the device's later: the open moves the editor's aside.
        File(mirror, "x.txt").writeText("edited in the editor")
        assertTrue(File(mirror, "x.txt").setLastModified(1_600_000_000_000L))
        device.editElsewhere("x.txt", "edited elsewhere")
        var journalAtDeath: ByteArray? = null
        first.exclusiveMove = { from, to ->
            val (left, taken) = listOf(from, to).map { File(it.directory, it.name) }
            Files.move(left.toPath(), taken.toPath())
            // The kernel reports the move at once, and the process dies before the device's version is in place.
            fire(FileObserver.MOVED_FROM, left.toRelativeString(mirror))
            fire(FileObserver.MOVED_TO, taken.toRelativeString(mirror))
            journalAtDeath = first.deleteJournal().takeIf { it.isFile }?.readBytes() ?: ByteArray(0)
            throw ProcessDeath()
        }
        val died = runCatching {
            runBlocking { first.initialSync(device.treeUri, mirror, recordChanges = true) { _, _ -> } }
        }
        assertTrue(died.exceptionOrNull() is ProcessDeath, "precondition: the open did not set the file aside: $died")
        first.deleteJournal().writeBytes(checkNotNull(journalAtDeath))
        assertFalse(File(mirror, "x.txt").exists(), "precondition: the death left the editor's version aside")

        nextOpen()

        assertTrue(device.deleteCalls.isEmpty(), "what the open moved aside for itself was taken for a removal")
        assertEquals("edited elsewhere", device.text("x.txt"))
        assertEquals("edited elsewhere", File(mirror, "x.txt").readText(), "the device's version was not fetched")
        assertEquals(emptySet<String>(), pending())
        noNotices()
    }

    /**
     * The open takes a file's old copy from its name before it puts the device's newer version there, and deletes the
     * old copy last. A process that dies in between leaves the name free or taken, and the old copy beside it: the next
     * open neither takes the free name for a removal, which would delete the document, nor leaves the old copy there.
     * One a program wrote into meanwhile is work, and is kept.
     */
    @ParameterizedTest
    @CsvSource("false,false", "false,true", "true,false", "true,true")
    fun `an open that died as it replaced a file deletes nothing at the next open and keeps a save`(placed: Boolean, saved: Boolean) {
        device.addFile("a.txt", "A")
        device.addFile("x.txt", "X")
        watching(holding = false)
        first.pauseWatching()
        device.editElsewhere("x.txt", "edited elsewhere")
        val file = File(mirror, "x.txt")
        diedOpening(install = { stop ->
            first.takeOldCopy = { _, take ->
                take()
                if (saved) mirror.listFiles()!!.single { SafSyncEngine.isRemovalCaptureName(it.name) }.writeText("saved")
                if (!placed) stop()
            }
            // Asked once the device's version is in place.
            first.openForWriting = {
                stop()
                false
            }
        })
        assertEquals(placed, file.exists(), "precondition: the death did not come where it was meant to")

        nextOpen()

        assertTrue(device.deleteCalls.isEmpty(), "what the open took from its name for itself was taken for a removal")
        // Put back under its name, a save in the old copy is newer than the device's version and is sent over it, which
        // is then the one kept beside; with the device's version already in place, the save is the one beside.
        val (named, other) = if (saved && !placed) "saved" to "edited elsewhere" else "edited elsewhere" to "saved"
        assertEquals(named, file.readText())
        assertEquals(named, device.text("x.txt"))
        val beside = mirror.list()!!.toSet() - setOf("a.txt", "x.txt")
        if (saved) {
            assertEquals(other, File(mirror, beside.single()).readText(), "one of the two versions is gone")
            assertEquals(other, device.text(beside.single()), "it did not go to the device folder")
        } else {
            assertEquals(emptySet<String>(), beside, "the old copy stayed in the folder")
        }
        assertEquals(emptySet<String>(), pending())
    }

    /** The process dies as the open has taken a file's old copy from its name, before the device's is put there. */
    private fun diedReplacing(then: () -> Unit = {}) {
        device.addFile("a.txt", "A")
        device.addFile("x.txt", "X")
        watching(holding = false)
        first.pauseWatching()
        device.editElsewhere("x.txt", "edited elsewhere")
        diedOpening(install = { stop ->
            first.takeOldCopy = { _, take ->
                take()
                then()
                stop()
            }
        })
        assertFalse(File(mirror, "x.txt").exists(), "precondition: the death did not leave the name free")
    }

    @Test
    fun `the old copy of a file being replaced when the process died goes back though the next open cannot read the device's`() {
        diedReplacing()
        device.onRead = { if (it == device.find("x.txt")!!.id) throw IOException("the provider cannot read it") }

        nextOpen()

        assertEquals(listOf("a.txt", "x.txt"), mirror.list()!!.sorted(), "the old copy stayed in the folder under a name that is never sent")
        assertEquals("X", File(mirror, "x.txt").readText())
        assertEquals("edited elsewhere", device.text("x.txt"))
        assertTrue(device.deleteCalls.isEmpty(), "a delete was sent: ${device.deleteCalls}")
    }

    @Test
    fun `a file being replaced when the process died is not deleted though the mark lost the line of its take`() {
        diedReplacing {
            markDir.listFiles()!!.forEach { mark ->
                mark.writeText(mark.readLines().filterNot { it.startsWith("D\t") }.joinToString("") { "$it\n" })
            }
        }
        // Another app puts the file back as it was, which is what the record names.
        device.editElsewhere("x.txt", "X")

        nextOpen()

        assertTrue(device.deleteCalls.isEmpty(), "the file the app took from its name itself was deleted: ${device.deleteCalls}")
        assertEquals("X", device.text("x.txt"))
    }

    @Test
    fun `a file the open itself removed is not deleted when it comes back on an undated device after the process died`() {
        device.addFile("a.txt", "A")
        device.addFile("x.txt", "X")
        watching(holding = false)
        first.pauseWatching()
        device.removeElsewhere("x.txt")
        val records = listOf(SafSyncEngine.SYNCED_RECORD_SUFFIX, SafSyncEngine.SORTED_RECORD_SUFFIX)
            .map { File(mirror.path + it) }
        val before = records.associateWith { it.takeIf(File::isFile)?.readBytes() }
        val marksBefore = marks()
        runBlocking { first.initialSync(device.treeUri, mirror, recordChanges = true) { _, _ -> } }
        assertFalse(File(mirror, "x.txt").exists(), "precondition: the open removed the copy the device no longer lists")
        // The kernel reports the move that took the copy away, and the process died before the open wrote its record,
        // and so before it marked the folder, which it does once the record is written.
        fire(FileObserver.MOVED_FROM, "x.txt")
        before.forEach { (file, bytes) -> if (bytes == null) file.delete() else file.writeBytes(bytes) }
        (marks() - marksBefore.toSet()).forEach { assertTrue(File(markDir, it).delete()) }
        // Another app puts the same file back, on a provider that dates nothing.
        device.addFile("x.txt", "X")
        checkNotNull(device.find("x.txt")).lastModified = 0L

        nextOpen()

        assertEquals("X", device.text("x.txt"), "a file the open had removed itself was deleted when it came back")
        assertEquals("X", File(mirror, "x.txt").readText(), "a file back on the device was not fetched")
        assertTrue(device.deleteCalls.isEmpty())
        assertEquals(emptySet<String>(), pending())
    }

    @Test
    fun `a file deleted while lost events were rescanned is deleted on the device at the next open`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        watching()

        // Deleted while the events were lost: the rescan is what finds it.
        assertTrue(File(mirror, "b.txt").delete())
        first.reconcileAfterOverflow(mirror, device.treeUri, first.session)
        assertEquals(setOf("b.txt"), pending(), "the rescan did not write down the removal it found")

        nextOpen()

        assertFalse(device.exists("b.txt"), "the file the rescan found deleted was left on the device")
        assertFalse(File(mirror, "b.txt").exists(), "the next open copied the deleted file back")
        assertEquals(emptySet<String>(), pending())
        noNotices()
    }

    @Test
    fun `a folder deleted while lost events were rescanned is deleted on the device at the next open`() {
        device.addFile("dir/a.txt", "A")
        device.addFile("dir/b.txt", "B")
        device.addFile("keep.txt", "K")
        watching()

        // Deleted while the events were lost: the rescan is what finds it, after its watch has been let go.
        assertTrue(File(mirror, "dir").deleteRecursively())
        first.reconcileAfterOverflow(mirror, device.treeUri, first.session)
        assertEquals(setOf("dir/a.txt", "dir/b.txt", "dir"), pending(), "the rescan did not write down the removals it found")

        nextOpen()

        assertFalse(device.exists("dir"), "the folder the rescan found deleted was left on the device")
        assertFalse(File(mirror, "dir").exists(), "the next open copied the deleted folder back")
        assertEquals("K", device.text("keep.txt"))
        assertEquals(emptySet<String>(), pending())
        noNotices()
    }

    @Test
    fun `a folder deleted inside one renamed while lost events were rescanned is deleted on the device by a later open`() {
        device.addFile("dir/sub/a.txt", "A")
        device.addFile("dir/keep.txt", "K")
        watching(holding = false)

        // Renamed, and a folder in it deleted, while the events were lost; the rename and the file's delete land, and
        // the folder's delete is refused, which keeps it for the next open.
        assertTrue(File(mirror, "dir").renameTo(File(mirror, "moved")))
        assertTrue(File(mirror, "moved/sub").deleteRecursively())
        device.refusedNames = setOf("sub")
        first.reconcileAfterOverflow(mirror, device.treeUri, first.session)
        assertTrue(awaitTrue { "sub" in refused }, "precondition: the delete of the folder was not refused: $refused $kept")
        assertEquals("K", device.text("moved/keep.txt"), "precondition: the rename did not reach the device")
        assertFalse(device.exists("moved/sub/a.txt"), "precondition: the file's delete did not reach the device")
        assertEquals(setOf("moved/sub"), pending(), "precondition: the refused delete was not kept for the next open")
        first.stopWatching()
        device.refusedNames = emptySet()

        nextOpen()

        assertFalse(device.exists("moved/sub"), "the folder deleted inside the renamed one was left on the device")
        assertFalse(File(mirror, "moved/sub").exists(), "the next open copied the deleted folder back")
        assertEquals("K", device.text("moved/keep.txt"))
        assertEquals(emptySet<String>(), pending())
    }

    @Test
    fun `what a rescan finds gone in a folder whose rename it is sending is written down under the new name alone`() {
        device.addFile("dir/sub/a.txt", "A")
        device.addFile("dir/keep.txt", "K")
        // Nothing is sent while the rescan writes down what it found: the record still names everything under the old name.
        watching()

        assertTrue(File(mirror, "dir").renameTo(File(mirror, "moved")))
        assertTrue(File(mirror, "moved/sub").deleteRecursively())
        first.reconcileAfterOverflow(mirror, device.treeUri, first.session)

        assertRenameWritten("dir", "moved")
        assertEquals(setOf("moved/sub", "moved/sub/a.txt"), pending() - "dir")
    }

    /** The journal holds the rename of [from] to [to], as a rename and not a removal. */
    private fun assertRenameWritten(from: String, to: String) =
        assertEquals(File(mirror, to).path, journal()[from]?.movedTo, "the rename the rescan sends was not written down")

    @Test
    fun `a file deleted while lost events were rescanned is deleted on the device though the folder closed during the rescan`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        watching()

        // Deleted while the events were lost, beside a folder made then. A stop clears the watching flag before it waits
        // for the lock the rescan holds while it watches that folder, which is where this one closes.
        assertTrue(File(mirror, "b.txt").delete())
        File(mirror, "fresh").mkdirs()
        File(mirror, "fresh/x.txt").writeText("X")
        closeWhenWatched("fresh")
        first.reconcileAfterOverflow(mirror, device.treeUri, first.session)
        assertEquals(setOf("b.txt"), pending(), "the removal was not written down before the folder closed")

        nextOpen()

        assertFalse(device.exists("b.txt"), "the file deleted while events were lost was left on the device")
        assertFalse(File(mirror, "b.txt").exists(), "the next open copied the deleted file back")
        assertEquals("X", device.text("fresh/x.txt"), "the next open did not send what the rescan had not")
        assertEquals(emptySet<String>(), pending())
        noNotices()
    }

    @Test
    fun `a file deleted while a folder was renamed and events were lost is deleted on the device though the folder closed then`() {
        device.addFile("dir/a.txt", "A")
        device.addFile("b.txt", "B")
        watching()

        // The renamed folder is watched again at its new name before its rename is queued, and the folder closes there.
        assertTrue(File(mirror, "dir").renameTo(File(mirror, "moved")))
        assertTrue(File(mirror, "b.txt").delete())
        closeWhenWatched("moved")
        first.reconcileAfterOverflow(mirror, device.treeUri, first.session)
        assertEquals(setOf("b.txt"), pending(), "the removal was not written down before the folder closed")

        nextOpenWatching()

        assertEquals(listOf("A"), settledOnDevice("moved/a.txt"), "the folder renamed before the folder closed was not renamed")
        assertFalse(device.exists("dir"))
        assertFalse(device.exists("b.txt"), "the file deleted while events were lost was left on the device")
        assertFalse(File(mirror, "b.txt").exists(), "the next open copied the deleted file back")
    }

    @Test
    fun `a removal of a file the device never had is let go by the rescan, and every other is kept`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        device.addFile("rowonly.txt", "R")
        watching(holding = false)
        // Nothing is sent while the rescan looks: what is on its way stays on its way.
        first.session.holdTaking()
        // Written down as the watcher writes a removal it hears, with the event that would have sent it dropped by the
        // full queue: files made and deleted while events were lost, as a build or a test run makes them by the thousand.
        fun heardAndDropped(path: String, isDirectory: Boolean = false) =
            first.noteDeletePending(File(mirror, path), isDirectory, if (isDirectory) "(dev=0,ino=0)" else null)
        fun queued(path: String, type: SyncType) = assertTrue(
            awaitTrue { first.session.underway().any { it.type == type && it.localPath == File(mirror, path).path } },
            "precondition: no $type of $path was queued",
        )
        // A file being sent as the rescan looks.
        File(mirror, "sending.txt").writeText("S")
        fire(FileObserver.CREATE, "sending.txt")
        queued("sending.txt", SyncType.CREATE)
        assertEquals(File(mirror, "sending.txt").path, first.session.take(draining = true)?.localPath)
        assertTrue(File(mirror, "sending.txt").delete())
        heardAndDropped("sending.txt")
        heardAndDropped("burst-1.txt")
        // One whose upload is still queued, which finds nothing to send when it runs.
        File(mirror, "burst-2.txt").writeText("2")
        fire(FileObserver.CREATE, "burst-2.txt")
        queued("burst-2.txt", SyncType.CREATE)
        assertTrue(File(mirror, "burst-2.txt").delete())
        heardAndDropped("burst-2.txt")
        // A file the device holds, by its row and by the document the open listed.
        assertTrue(File(mirror, "b.txt").delete())
        heardAndDropped("b.txt")
        // A file the device holds by its row alone, as one in a folder an open could not list.
        assertTrue(File(mirror, "rowonly.txt").delete())
        synchronized(first.docIdCache) { first.docIdCache.remove("rowonly.txt") }
        heardAndDropped("rowonly.txt")
        // A file the write-back has made on the device, whose row is not written yet.
        first.cacheDocId(device.treeUri, "made.txt", "doc:made")
        heardAndDropped("made.txt")
        // A file whose delivery waits for its row.
        first.deliveredDuringSync[File(mirror, "receipt.txt").absolutePath] = "receipt"
        heardAndDropped("receipt.txt")
        // A file whose delete is on its way.
        File(mirror, "queued.txt").writeText("Q")
        assertTrue(File(mirror, "queued.txt").delete())
        fire(FileObserver.DELETE, "queued.txt")
        queued("queued.txt", SyncType.DELETE)
        // A path that holds a file again.
        File(mirror, "again.txt").writeText("again")
        heardAndDropped("again.txt")
        // A folder, which an open whose listing was cut short may still find on the device.
        heardAndDropped("gone-dir", isDirectory = true)
        // Another folder's.
        val other = File(root, "ba9876543210/x.txt")
        first.noteDeletePending(other, false, null)

        first.reconcileAfterOverflow(mirror, device.treeUri, first.session)
        first.session.finished()

        assertEquals(
            setOf(
                "b.txt", "rowonly.txt", "made.txt", "receipt.txt", "sending.txt", "queued.txt", "again.txt", "gone-dir",
                other.toRelativeString(mirror),
            ),
            pending(),
        )
    }

    @Test
    fun `a removal the rescan finds under a folder renamed while events were lost stays written down`() {
        device.addFile("dir/sub/a.txt", "A")
        device.addFile("dir/keep.txt", "K")
        watching()

        // Its row and the document the open listed still name it under the old name until the rename runs.
        assertTrue(File(mirror, "dir").renameTo(File(mirror, "moved")))
        assertTrue(File(mirror, "moved/sub/a.txt").delete())
        first.reconcileAfterOverflow(mirror, device.treeUri, first.session)

        assertRenameWritten("dir", "moved")
        assertEquals(setOf("moved/sub/a.txt"), pending() - "dir")
    }

    @Test
    fun `a rescan lets go of no removal while the cache speaks for another folder`() {
        device.addFile("a.txt", "A")
        watching()
        first.noteDeletePending(File(mirror, "burst.txt"), false, null)

        // As the open of another folder does before the watch of this one is stopped.
        first.resetCache(mockk())
        first.reconcileAfterOverflow(mirror, device.treeUri, first.session)

        assertEquals(setOf("burst.txt"), pending())
    }

    /** Ends the first engine's watching as a stop does first, at the moment a watch of the folder [name] starts. */
    private fun closeWhenWatched(name: String) {
        first.directoryWatchFactory = { dir, _ ->
            object : OpenWatch {
                override fun start() {
                    if (dir.name == name) first.isWatching = false
                }
                override fun stop() = Unit
            }
        }
    }

    @Test
    fun `a deleted file another app changed is kept on the device at the next open, said so, and let go`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        watching()
        deletedUnsent("b.txt")
        // Dated before the removal: what the bytes say is all that tells the edit.
        device.editElsewhere("b.txt", "another app's edit")

        nextOpen()

        assertEquals("another app's edit", device.text("b.txt"), "a document another app changed was deleted")
        assertEquals(listOf("b.txt"), kept, "the person was not told the device kept the file")
        assertEquals(emptySet<String>(), pending(), "a delete the device declined was kept for the next open")
    }

    @Test
    fun `a deleted file another app wrote after the removal is fetched again and not deleted`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        first.wallClock = { 1_800_000_000_000L }
        watching()
        deletedUnsent("b.txt")
        device.editElsewhere("b.txt", "written later")
        checkNotNull(device.find("b.txt")).lastModified = 1_800_000_060_000L

        nextOpen()

        assertEquals("written later", device.text("b.txt"), "a document written after the removal was deleted")
        assertEquals("written later", File(mirror, "b.txt").readText(), "the later version did not reach the editor")
        assertEquals(emptySet<String>(), pending())
        noNotices()
    }

    @Test
    fun `a file made again at the path before the next open is not deleted`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        watching()
        deletedUnsent("b.txt")
        File(mirror, "b.txt").writeText("made again")

        nextOpen()

        assertTrue(device.deleteCalls.isEmpty(), "the device was asked to delete a path the person made again")
        assertTrue(device.exists("b.txt"))
        assertEquals(emptySet<String>(), pending())
    }

    /** The editor renames the folder [from] to [to] and the first engine hears it; what it queues is never sent. */
    private fun renamedUnsent(from: String, to: String) {
        assertTrue(File(mirror, from).renameTo(File(mirror, to)), "precondition: $from was not renamed")
        fire(FileObserver.MOVED_FROM or SafSyncEngine.IN_ISDIR, from)
        fire(FileObserver.MOVED_TO or SafSyncEngine.IN_ISDIR, to)
        assertTrue(
            awaitTrue { deliveries.containsKey(File(mirror, to).absolutePath) },
            "precondition: the folder renamed was not watched under its new name",
        )
    }

    /**
     * What the device holds at [paths], read once nothing is pending in the journal and the engine opened last has
     * finished sending: a rename's job sends what the rename carried after its line is gone.
     */
    private fun settledOnDevice(vararg paths: String): List<String?> {
        assertTrue(awaitTrue { pending().isEmpty() }, "a removal was left in the journal: ${first.pendingRemovals()}")
        assertTrue(awaitTrue { engines.last().session.underway().isEmpty() }, "the engine was still sending")
        return paths.map(device::text)
    }

    @Test
    fun `a file in a folder made at a renamed folder's old name before the rename landed, deleted before the process died, is deleted on the device`() {
        device.addFile("dir/a.txt", "A")
        watching(holding = false)
        // The rename waits while the folder under the old name is made and watched, and goes first.
        first.session.holdTaking()
        renamedUnsent("dir", "moved")
        assertTrue(File(mirror, "dir").mkdir())
        fire(FileObserver.CREATE or SafSyncEngine.IN_ISDIR, "dir")
        assertTrue(awaitTrue { first.session.underway().any { it.localPath == File(mirror, "dir").path } })
        first.session.releaseTaking()
        assertTrue(
            awaitTrue { device.exists("moved/a.txt") && device.exists("dir") && first.session.underway().isEmpty() },
            "precondition: the rename and the new folder were not sent",
        )
        madeAndSent("dir/n.txt", "N")

        // Its event never reaches the watcher: the process dies with it in the kernel's queue.
        assertTrue(File(mirror, "dir/n.txt").delete())
        nextOpen()

        assertFalse(device.exists("dir/n.txt"), "the file deleted before the process died was left on the device")
        assertEquals("A", device.text("moved/a.txt"))
        assertEquals(emptySet<String>(), pending())
    }

    @Test
    fun `a folder renamed in the editor before the process died is renamed on the device at the next open`() {
        device.addFile("dir/a.txt", "A")
        device.addFile("dir/.git/HEAD", "ref")
        device.addFile("keep.txt", "K")
        watching()

        renamedUnsent("dir", "moved")
        assertTrue(awaitTrue { pending() == setOf("dir") }, "precondition: the departure was not written down: ${pending()}")

        nextOpenWatching()

        assertEquals(listOf("A", "ref"), settledOnDevice("moved/a.txt", "moved/.git/HEAD"), "the folder was not renamed on the device")
        assertFalse(device.exists("dir"), "the device kept the folder under its old name")
        assertEquals(1, device.count("moved"))
        assertTrue(device.deleteCalls.isEmpty(), "a delete was sent for a rename: ${device.deleteCalls}")
        assertFalse(File(mirror, "dir").exists(), "the next open copied the folder back under its old name")
        noNotices()
    }

    @Test
    fun `a folder renamed and another made under its name before the process died is renamed on the device, and the new one sent`() {
        device.addFile("dir/a.txt", "A")
        device.addFile("dir/.git/HEAD", "ref")
        watching()

        renamedUnsent("dir", "moved")
        assertTrue(File(mirror, "dir").mkdir())
        File(mirror, "dir/a.txt").writeText("a new one")
        File(mirror, "dir/n.txt").writeText("N")
        fire(FileObserver.CREATE or SafSyncEngine.IN_ISDIR, "dir")

        nextOpenWatching()

        assertTrue(awaitTrue { device.text("dir/n.txt") == "N" }, "the new folder under the old name did not reach the device")
        assertEquals(
            listOf("A", "ref", "a new one"), settledOnDevice("moved/a.txt", "moved/.git/HEAD", "dir/a.txt"),
            "the renamed folder or the new one is not on the device as the editor has them",
        )
        assertFalse(device.exists("dir/.git"), "the new folder was given the renamed one's history")
        assertEquals("A", File(mirror, "moved/a.txt").readText())
        assertEquals("a new one", File(mirror, "dir/a.txt").readText())
        assertTrue(device.deleteCalls.isEmpty(), "a delete was sent: ${device.deleteCalls}")
    }

    @Test
    fun `folders renamed one inside the other before the process died are renamed on the device at the next open`() {
        device.addFile("dir/sub/b.txt", "B")
        device.addFile("dir/sub/.git/HEAD", "ref")
        device.addFile("dir/o.txt", "O")
        watching()

        renamedUnsent("dir", "moved")
        renamedUnsent("moved/sub", "moved/inner")

        nextOpenWatching()

        assertEquals(
            listOf("B", "ref", "O"), settledOnDevice("moved/inner/b.txt", "moved/inner/.git/HEAD", "moved/o.txt"),
            "the nested renames did not reach the device",
        )
        assertFalse(device.exists("dir"))
        assertFalse(device.exists("moved/sub"))
        assertTrue(device.deleteCalls.isEmpty(), "a delete was sent: ${device.deleteCalls}")
    }

    @Test
    fun `folders that swapped names before the process died swap them on the device at the next open`() {
        device.addFile("a/x.txt", "AX")
        device.addFile("a/.git/HEAD", "ga")
        device.addFile("b/y.txt", "BY")
        device.addFile("b/.git/HEAD", "gb")
        watching()

        renamedUnsent("a", "t")
        renamedUnsent("b", "a")
        renamedUnsent("t", "b")

        nextOpenWatching()

        assertEquals(
            listOf("BY", "gb", "AX", "ga"), settledOnDevice("a/y.txt", "a/.git/HEAD", "b/x.txt", "b/.git/HEAD"),
            "the swap did not reach the device",
        )
        assertEquals(listOf("a", "b"), device.childNames("").filter { !it.startsWith(".") }.sorted())
        assertTrue(device.deleteCalls.isEmpty(), "a delete was sent: ${device.deleteCalls}")
    }

    /** The folder `p` holding history of its own, and two folders each with a file and history. */
    private fun historiesIn() {
        device.addFile("p/.git/HEAD", "gp")
        device.addFile("p/a/x.txt", "AX")
        device.addFile("p/a/.git/HEAD", "ga")
        device.addFile("p/b/y.txt", "BY")
        device.addFile("p/b/.git/HEAD", "gb")
    }

    /** The device has `q`, renamed from `p` with its history, and in it the two folders under each other's names. */
    private fun assertSwappedInRenamed() {
        fun held() = listOf("q/.git/HEAD", "q/a/y.txt", "q/a/.git/HEAD", "q/b/x.txt", "q/b/.git/HEAD").map(device::text)
        val expected = listOf("gp", "BY", "gb", "AX", "ga")
        assertTrue(awaitTrue { held() == expected }, "the folder or those in it did not reach the device with their history: ${held()}")
        assertFalse(device.exists("p"), "the device kept the folder under its old name")
        sentByLast()
        // Lines written under a name the outer rename took are let go once the next open finds nothing there.
        nextOpen()
        assertEquals(expected, held())
        assertEquals(emptySet<String>(), pending())
        assertTrue(device.deleteCalls.isEmpty(), "a delete was sent: ${device.deleteCalls}")
    }

    @Test
    fun `folders swapped inside a folder, then it renamed, before the process died reach the device with their history`() {
        historiesIn()
        watching()

        renamedUnsent("p/a", "p/t")
        renamedUnsent("p/b", "p/a")
        renamedUnsent("p/t", "p/b")
        renamedUnsent("p", "q")

        nextOpenWatching()

        assertSwappedInRenamed()
    }

    @Test
    fun `a folder renamed, then the folders in it swapped, before the process died reach the device with their history`() {
        historiesIn()
        watching()

        renamedUnsent("p", "q")
        renamedUnsent("q/a", "q/t")
        renamedUnsent("q/b", "q/a")
        renamedUnsent("q/t", "q/b")

        nextOpenWatching()

        assertSwappedInRenamed()
    }

    @Test
    fun `a folder renamed and the folders in it swapped while the folder opened reach the device with their history`() {
        historiesIn()
        runBlocking { first.initialSync(device.treeUri, mirror) { _, _ -> } }

        changedUnheardWhileOpening {
            fun move(from: String, to: String) = assertTrue(File(mirror, from).renameTo(File(mirror, to)))
            move("p", "q")
            move("q/a", "q/t")
            move("q/b", "q/a")
            move("q/t", "q/b")
        }
        first.startWatching(mirror, device.treeUri)

        assertTrue(awaitTrue { device.exists("q/b/x.txt") && !device.exists("p") }, "the renames were not sent")
        assertSwappedInRenamed()
    }

    /**
     * A next open of the folder, with [change] made as it lists the device, or [lateInIt] once it is done with the
     * pending removals and about to write its record, and each event of it told to the watches the open has started
     * (tell takes the path under the mirror), then watched. [keptInApp] takes what it says stayed there.
     */
    private fun nextOpenChanged(
        lateInIt: Boolean = false,
        keptInApp: MutableList<String> = mutableListOf(),
        change: (tell: (Int, String) -> Unit) -> Unit,
    ): SafSyncEngine {
        val (engine, tell) = hearing()
        engine.onFilesKeptInApp = { _, _, first -> keptInApp += first }
        var changed = false
        val now = {
            if (!changed) {
                change(tell)
                changed = true
            }
        }
        if (lateInIt) engine.beforeOpenRecord = now else device.onListed = { now() }
        opensNext(engine, device.treeUri, mirror)
        device.onListed = null
        assertTrue(changed, "precondition: the folder was not changed as it opened")
        engine.startWatching(mirror, device.treeUri)
        return engine
    }

    /** A new engine, and a way to tell the watches it starts of an event of a path under the mirror, as the kernel would. */
    private fun hearing(): Pair<SafSyncEngine, (Int, String) -> Unit> {
        val engine = prepare(SafSyncEngine(device.context))
        val heard = ConcurrentHashMap<String, (Int, String?) -> Unit>()
        engine.directoryWatchFactory = { dir, deliver ->
            heard[dir.absolutePath] = deliver
            object : OpenWatch {
                override fun start() = Unit
                override fun stop() = Unit
            }
        }
        return engine to { event, path -> File(mirror, path).let { heard.getValue(it.parentFile.absolutePath)(event, it.name) } }
    }

    /** A new engine opens the folder, [change] made and heard late in that open, and the process dies there. */
    private fun diedOpeningChanged(change: (tell: (Int, String) -> Unit) -> Unit) {
        val (engine, tell) = hearing()
        var changed = false
        diedOpening(engine) { stop ->
            engine.beforeOpenRecord = {
                change(tell)
                changed = true
                stop()
            }
        }
        assertTrue(changed, "precondition: the folder was not changed as it opened")
    }

    /** Writes each of [paths] anew, unheard, as an edit no watcher tells of. */
    private fun rewritten(vararg paths: String) = paths.forEach { File(mirror, it).writeText("rewritten $it") }

    @Test
    fun `a folder renamed twice before the process died, every file in it then rewritten, reaches the device under its last name`() {
        device.addFile("dir/a.txt", "A")
        device.addFile("dir/.git/HEAD", "ref")
        watching()
        renamedUnsent("dir", "mid")
        renamedUnsent("mid", "last")
        rewritten("last/a.txt")

        nextOpenWatching()

        assertEquals(listOf("rewritten last/a.txt", "ref"), settledOnDevice("last/a.txt", "last/.git/HEAD"))
        assertEquals(listOf("last"), device.childNames(""))
        assertTrue(device.deleteCalls.isEmpty(), "a delete was sent: ${device.deleteCalls}")
    }

    @Test
    fun `a folder renamed in one renamed and renamed back before the process died, all rewritten, is renamed with its history`() {
        device.addFile("p/c/x.txt", "X")
        device.addFile("p/c/.git/HEAD", "ref")
        device.addFile("p/y.txt", "Y")
        watching()
        renamedUnsent("p", "q")
        renamedUnsent("q/c", "q/d")
        renamedUnsent("q", "p")
        rewritten("p/d/x.txt", "p/y.txt")

        nextOpenWatching()

        assertHeldAfterNextOpen(
            listOf("rewritten p/d/x.txt", "ref", "rewritten p/y.txt"),
            "p/d/x.txt", "p/d/.git/HEAD", "p/y.txt",
        )
        assertEquals(listOf("p"), device.childNames(""))
        assertEquals(listOf("d", "y.txt"), device.childNames("p").sorted())
    }

    @Test
    fun `a folder renamed in one renamed after it, before the process died, all rewritten, reaches the device with its history`() {
        device.addFile("p/c/x.txt", "X")
        device.addFile("p/c/.git/HEAD", "ref")
        device.addFile("p/y.txt", "Y")
        watching()
        renamedUnsent("p/c", "p/d")
        renamedUnsent("p", "q")
        rewritten("q/d/x.txt", "q/y.txt")

        nextOpenWatching()

        assertHeldAfterNextOpen(
            listOf("rewritten q/d/x.txt", "ref", "rewritten q/y.txt"),
            "q/d/x.txt", "q/d/.git/HEAD", "q/y.txt",
        )
        assertEquals(listOf("q"), device.childNames(""))
        assertEquals(listOf("d", "y.txt"), device.childNames("q").sorted())
    }

    /**
     * The device comes to hold [expected] at [paths], and keeps it as the next open lets go of the lines written under a
     * name an outer rename took.
     */
    private fun assertHeldAfterNextOpen(expected: List<String>, vararg paths: String) {
        fun held() = paths.map(device::text)
        assertTrue(awaitTrue { held() == expected }, "the folders did not reach the device renamed: ${held()}")
        sentByLast()
        nextOpen()
        assertEquals(expected, held())
        assertEquals(emptySet<String>(), pending())
        assertTrue(device.deleteCalls.isEmpty(), "a delete was sent: ${device.deleteCalls}")
    }

    /** The engine opened last goes idle: a next open finds the folder busy while it still sends. */
    private fun sentByLast() {
        val sender = engines.last()
        sender.dispatched()
        assertTrue(awaitTrue { sender.session.underway().isEmpty() }, "precondition: the renames' sends never ended")
    }

    @Test
    fun `a folder renamed and renamed back before the process died, every file in it then rewritten, stays where it is`() {
        device.addFile("dir/a.txt", "A")
        device.addFile("dir/.git/HEAD", "ref")
        watching()
        renamedUnsent("dir", "mid")
        renamedUnsent("mid", "dir")
        rewritten("dir/a.txt")

        nextOpenWatching()

        assertEquals(listOf("rewritten dir/a.txt", "ref"), settledOnDevice("dir/a.txt", "dir/.git/HEAD"))
        assertEquals(listOf("dir"), device.childNames(""))
        assertTrue(device.deleteCalls.isEmpty(), "a delete was sent: ${device.deleteCalls}")
    }

    @Test
    fun `folders that swapped names before the process died, every file in them then rewritten, swap them on the device`() {
        device.addFile("a/x.txt", "AX")
        device.addFile("a/.git/HEAD", "ga")
        device.addFile("b/y.txt", "BY")
        device.addFile("b/.git/HEAD", "gb")
        watching()
        renamedUnsent("a", "t")
        renamedUnsent("b", "a")
        renamedUnsent("t", "b")
        rewritten("a/y.txt", "b/x.txt")

        nextOpenWatching()

        assertSwapped()
    }

    @Test
    fun `folders that swapped names while events were lost, rescanned but never sent, then rewritten, swap them on the device`() {
        device.addFile("a/x.txt", "AX")
        device.addFile("a/.git/HEAD", "ga")
        device.addFile("b/y.txt", "BY")
        device.addFile("b/.git/HEAD", "gb")
        watching()
        for ((from, to) in listOf("a" to "t", "b" to "a", "t" to "b")) {
            assertTrue(File(mirror, from).renameTo(File(mirror, to)))
        }
        // The rescan queues the swap, which is never sent: the process dies.
        first.reconcileAfterOverflow(mirror, device.treeUri, first.session)
        rewritten("a/y.txt", "b/x.txt")

        nextOpenWatching()

        assertSwapped()
    }

    /** The device has the folders `a` and `b` under each other's names, each with its history and its file rewritten. */
    private fun assertSwapped() {
        assertEquals(
            listOf("rewritten a/y.txt", "gb", "rewritten b/x.txt", "ga"),
            settledOnDevice("a/y.txt", "a/.git/HEAD", "b/x.txt", "b/.git/HEAD"),
        )
        assertEquals(listOf("a", "b"), device.childNames("").sorted())
        assertTrue(device.deleteCalls.isEmpty(), "a delete was sent: ${device.deleteCalls}")
    }

    @Test
    fun `a folder renamed as a folder opened, then rewritten, is renamed on the device after the process died during that open`() {
        device.addFile("dir/a.txt", "A")
        device.addFile("dir/.git/HEAD", "ref")
        runBlocking { first.initialSync(device.treeUri, mirror) { _, _ -> } }

        diedOpeningChanged { tell ->
            movedTelling(tell, "dir", "moved")
            rewritten("moved/a.txt")
        }
        nextOpenWatching()

        assertEquals(listOf("rewritten moved/a.txt", "ref"), settledOnDevice("moved/a.txt", "moved/.git/HEAD"))
        assertEquals(listOf("moved"), device.childNames(""))
    }

    @Test
    fun `a folder renamed onto an empty one and again as a folder opened is renamed once after the process died during it`() {
        device.addFile("c/a.txt", "A")
        device.addFile("a/.git/HEAD", "of the folder replaced")
        runBlocking { first.initialSync(device.treeUri, mirror) { _, _ -> } }

        diedOpeningChanged { tell ->
            movedTelling(tell, "c", "a")
            movedTelling(tell, "a", "b")
        }
        nextOpenWatching()

        assertEquals(listOf("A", "of the folder replaced"), settledOnDevice("b/a.txt", "a/.git/HEAD"))
        assertEquals(listOf("a", "b"), device.childNames("").sorted())
        assertTrue(device.deleteCalls.isEmpty(), "a delete was sent: ${device.deleteCalls}")
    }

    @Test
    fun `a folder renamed unheard while a folder opened, rewritten late in that open, is renamed on the device`() {
        device.addFile("dir/a.txt", "A")
        device.addFile("dir/.git/HEAD", "ref")
        runBlocking { first.initialSync(device.treeUri, mirror) { _, _ -> } }
        var listed = false
        device.onListed = {
            if (!listed) {
                listed = true
                assertTrue(File(mirror, "dir").renameTo(File(mirror, "moved")))
            }
        }
        first.beforeOpenRecord = { rewritten("moved/a.txt") }

        runBlocking { first.initialSync(device.treeUri, mirror, recordChanges = true) { _, _ -> } }
        device.onListed = null
        first.beforeOpenRecord = {}
        first.startWatching(mirror, device.treeUri)

        assertTrue(
            awaitTrue { device.text("moved/a.txt") == "rewritten moved/a.txt" && !device.exists("dir") },
            "the folder did not reach the device renamed",
        )
        assertEquals("ref", device.text("moved/.git/HEAD"))
    }

    @Test
    fun `a folder renamed before the process died, heard deleted as the next open ran, is not renamed to what takes its name`() {
        removedAndMadeAnew(FileObserver.DELETE)
    }

    @Test
    fun `a folder renamed before the process died, heard moved out as the next open ran, is not renamed to what takes its name`() {
        removedAndMadeAnew(FileObserver.MOVED_FROM)
    }

    /** As the next open runs, [event] tells of the renamed folder going, and what stands there after has its identity. */
    private fun removedAndMadeAnew(event: Int) {
        device.addFile("dir/a.txt", "A")
        device.addFile("dir/.git/HEAD", "ref")
        watching()
        renamedUnsent("dir", "moved")

        nextOpenChanged(lateInIt = true) { tell ->
            tell(event or SafSyncEngine.IN_ISDIR, "moved")
            rewritten("moved/a.txt")
        }

        assertTrue(awaitTrue { device.text("moved/a.txt") == "rewritten moved/a.txt" }, "the new folder was not sent")
        assertEquals("ref", device.text("dir/.git/HEAD"))
        assertNull(device.text("moved/.git/HEAD"), "the folder removed was renamed to what took its name")
    }

    @Test
    fun `a folder renamed and then removed before the process died is removed, not renamed to what takes its name`() {
        device.addFile("dir/a.txt", "A")
        watching()
        renamedUnsent("dir", "moved")
        // What stands there after has the identity of the one removed, as the next folder made can.
        fire(FileObserver.DELETE or SafSyncEngine.IN_ISDIR, "moved")
        rewritten("moved/a.txt")

        nextOpenWatching()

        assertEquals(listOf(null, "rewritten moved/a.txt"), settledOnDevice("dir/a.txt", "moved/a.txt"))
        assertFalse(device.exists("dir"), "the folder removed was left on the device")
    }

    @Test
    fun `a folder with history renamed and then removed before the process died is kept on the device, and said so`() {
        device.addFile("dir/a.txt", "A")
        device.addFile("dir/.git/HEAD", "ref")
        watching()
        renamedUnsent("dir", "moved")
        fire(FileObserver.DELETE or SafSyncEngine.IN_ISDIR, "moved")
        rewritten("moved/a.txt")

        nextOpenWatching()

        assertEquals(listOf("ref", "rewritten moved/a.txt"), settledOnDevice("dir/.git/HEAD", "moved/a.txt"))
        assertNull(device.text("moved/.git/HEAD"), "the folder removed was renamed to what took its name")
        assertEquals(listOf("dir"), kept)
    }

    @Test
    fun `a folder renamed while the watcher's thread was behind, every file then rewritten, is renamed on the device`() {
        device.addFile("dir/a.txt", "A")
        device.addFile("dir/.git/HEAD", "ref")
        watching()

        // The process dies with the watcher's thread still behind what it was told.
        putBack(
            heardWhileBehind {
                movedTelling(::fire, "dir", "moved")
                rewritten("moved/a.txt")
            },
        )
        nextOpenWatching()

        assertEquals(listOf("rewritten moved/a.txt", "ref"), settledOnDevice("moved/a.txt", "moved/.git/HEAD"))
        assertEquals(listOf("moved"), device.childNames(""))
        assertTrue(device.deleteCalls.isEmpty(), "a delete was sent: ${device.deleteCalls}")
    }

    @Test
    fun `a folder renamed and removed before the watcher's thread handled either is removed, not renamed to what takes its name`() {
        device.addFile("dir/a.txt", "A")
        watching()

        // The process dies once the watcher's thread has caught up.
        heardWhileBehind {
            movedTelling(::fire, "dir", "moved")
            fire(FileObserver.DELETE or SafSyncEngine.IN_ISDIR, "moved")
            rewritten("moved/a.txt")
        }
        nextOpenWatching()

        assertEquals(listOf(null, "rewritten moved/a.txt"), settledOnDevice("dir/a.txt", "moved/a.txt"))
        assertFalse(device.exists("dir"), "the folder removed was left on the device")
    }

    /** Watches the folder, then queues what [meanwhile] does before the write-back thread takes any of it. */
    private fun queuedTogether(meanwhile: () -> Unit) {
        watching(holding = false)
        first.session.holdTaking()
        meanwhile()
        first.dispatched()
        first.session.releaseTaking()
    }

    private fun removed(path: String) {
        assertTrue(File(mirror, path).delete(), "precondition: $path was not removed")
        fire(FileObserver.DELETE, path)
    }

    @Test
    fun `a file deleted before its folder was renamed and made again under the same names is not carried along`() {
        device.addFile("dir/f", "F")

        queuedTogether {
            removed("dir/f")
            renamedUnsent("dir", "moved")
            madeHolding("dir", "f")
        }

        assertEquals(listOf(null, "f"), settledOnDevice("moved/f", "dir/f"))
    }

    @Test
    fun `a file deleted, then saved again in its folder made anew after a rename, is not carried along`() {
        device.addFile("dir/f", "F")

        queuedTogether {
            removed("dir/f")
            renamedUnsent("dir", "moved")
            madeHolding("dir", "f")
            fire(FileObserver.CLOSE_WRITE, "dir/f")
        }

        assertEquals(listOf(null, "f"), settledOnDevice("moved/f", "dir/f"))
    }

    @Test
    fun `a file deleted again in its folder made anew after a rename is deleted under both names`() {
        device.addFile("dir/f", "F")

        queuedTogether {
            removed("dir/f")
            renamedUnsent("dir", "moved")
            madeHolding("dir", "f")
            removed("dir/f")
        }

        assertEquals(listOf(null, null), settledOnDevice("moved/f", "dir/f"))
    }

    @Test
    fun `a folder removed and made again, the new one renamed, takes nothing of the removed one along`() {
        device.addFile("d/k.txt", "K")

        queuedTogether {
            assertTrue(File(mirror, "d").deleteRecursively())
            fire(FileObserver.DELETE or SafSyncEngine.IN_ISDIR, "d")
            madeHolding("d", "n")
            renamedUnsent("d", "e")
        }

        assertEquals(listOf(null, null, "n"), settledOnDevice("d/k.txt", "e/k.txt", "e/n"))
        assertEquals(listOf("e"), device.childNames(""))
    }

    @Test
    fun `a folder the device keeps after its removal is not carried along when a new one at its name is renamed`() {
        // Never copied into the mirror, so the device keeps the folder when it is removed.
        device.addFile("d/.git/HEAD", "ref")

        queuedTogether {
            assertTrue(File(mirror, "d").deleteRecursively())
            fire(FileObserver.DELETE or SafSyncEngine.IN_ISDIR, "d")
            madeHolding("d", "n")
            renamedUnsent("d", "e")
        }

        assertEquals(listOf("ref", null, "n"), settledOnDevice("d/.git/HEAD", "e/.git/HEAD", "e/n"))
        assertEquals(listOf("d", "e"), device.childNames("").sorted())
        assertEquals(listOf("d"), kept)
    }

    /** `mv dir moved; mkdir dir; echo > dir/a.txt`, queued together, with the device renaming nothing meanwhile. */
    private fun renamedAndMadeAgain() = queuedTogether {
        renamedUnsent("dir", "moved")
        madeHolding("dir", "a.txt")
    }

    /** What the first engine was given to send has been sent or given up. */
    private fun sentOut() = assertTrue(awaitTrue { first.session.underway().isEmpty() }, "the engine was still sending")

    @Test
    fun `a folder made at the name of one the device could not rename is not sent into it`() {
        device.addFile("dir/a.txt", "A")
        device.refuseRenames = true
        // Nor the copy of it that is made where a rename is refused.
        device.refusedCreates = setOf("moved")
        renamedAndMadeAgain()
        sentOut()
        assertEquals("A", device.text("dir/a.txt"), "the new folder was sent into the one the device could not rename")

        device.refuseRenames = false
        device.refusedCreates = emptySet()
        nextOpenWatching()

        assertEquals(listOf("A", "a.txt"), settledOnDevice("moved/a.txt", "dir/a.txt"))
        assertEquals(listOf("dir", "moved"), device.childNames("").sorted())
    }

    @Test
    fun `a folder made at the name of one whose rename found the device busy is not sent into it`() {
        device.addFile("dir/a.txt", "A")
        first.providerClaimWaitMs = 200
        val held = checkNotNull(SafSyncEngine.claimProviderMutation(device.treeUri))
        first.onWriteBackFailed = { if (it.name == "moved") SafSyncEngine.releaseProviderMutation(held) }
        try {
            renamedAndMadeAgain()
            sentOut()
        } finally {
            SafSyncEngine.releaseProviderMutation(held)
        }
        assertEquals("A", device.text("dir/a.txt"), "the new folder was sent into the one never renamed")

        nextOpenWatching()

        assertEquals(listOf("A", "a.txt"), settledOnDevice("moved/a.txt", "dir/a.txt"))
        assertEquals(listOf("dir", "moved"), device.childNames("").sorted())
    }

    @Test
    fun `a folder removed at the name of one still to be renamed leaves that name to the rename`() {
        device.addFile("dir/a.txt", "A")
        device.addFile("dir/.git/HEAD", "ref")
        device.refuseRenames = true
        device.refusedCreates = setOf("moved")
        watching(holding = false)
        renamedUnsent("dir", "moved")
        first.dispatched()
        sentOut()
        madeHolding("dir", "n.txt")
        first.dispatched()
        sentOut()
        assertTrue(File(mirror, "dir").deleteRecursively())
        fire(FileObserver.DELETE, "dir/n.txt")
        fire(FileObserver.DELETE or SafSyncEngine.IN_ISDIR, "dir")
        first.dispatched()
        madeHolding("dir", "b.txt")
        first.dispatched()
        sentOut()
        assertNull(device.text("dir/b.txt"), "the folder made anew was sent into the one still to be renamed")

        device.refuseRenames = false
        device.refusedCreates = emptySet()
        nextOpenWatching()

        assertEquals(listOf("A", "ref", "b.txt"), settledOnDevice("moved/a.txt", "moved/.git/HEAD", "dir/b.txt"))
    }

    @Test
    fun `a folder put back and renamed again while its refused rename waited leaves no name held`() {
        device.addFile("dir/a.txt", "A")
        // Only the rename to this name is refused.
        device.onRename = { device.refuseRenames = it == "moved" }

        queuedTogether {
            renamedUnsent("dir", "moved")
            renamedUnsent("moved", "dir")
            renamedUnsent("dir", "last")
        }
        sentOut()
        madeHolding("moved", "n.txt")
        first.dispatched()
        sentOut()

        assertEquals(listOf("A", "n.txt"), listOf("last/a.txt", "moved/n.txt").map(device::text))
    }

    /** The person removes the folder [d], with its file [k], and the removal is sent. */
    private fun folderRemovedAndSent() {
        watching(holding = false)
        assertTrue(File(mirror, "d").deleteRecursively(), "precondition: d was not removed")
        fire(FileObserver.DELETE, "d/k.txt")
        fire(FileObserver.DELETE or SafSyncEngine.IN_ISDIR, "d")
        first.dispatched()
        sentOut()
    }

    /** A new folder at the name of the one the device kept is made and renamed, and the process dies with both unsent. */
    private fun madeAndRenamedThenDied() {
        first.session.holdLiveJobs()
        madeHolding("d", "n.txt")
        renamedUnsent("d", "e")
        nextOpenWatching()
    }

    @Test
    fun `a folder the device keeps for what it never mirrors is not carried off after a death`() {
        device.addFile("d/k.txt", "K")
        device.addFile("d/.git/HEAD", "ref")
        folderRemovedAndSent()

        madeAndRenamedThenDied()

        assertEquals(listOf("ref", null, "n.txt"), settledOnDevice("d/.git/HEAD", "e/.git/HEAD", "e/n.txt"))
    }

    @Test
    fun `a folder removal the device declined is dropped from the journal by the next open that lists it`() {
        device.addFile("d/k.txt", "K")
        device.addFile("d/.git/HEAD", "ref")
        folderRemovedAndSent()
        assertEquals(listOf(true), first.pendingRemovals().map { it.kept }, "precondition: the removal was not kept")

        nextOpenWatching()

        assertEquals(emptyList<PendingDelete>(), first.pendingRemovals())
        assertEquals("ref", device.text("d/.git/HEAD"))
        assertTrue(device.deleteCalls.size == 1, "the folder kept was asked for again: ${device.deleteCalls}")
    }

    @Test
    fun `a folder removal the device declined is not told of again by the next open when the mark could not be written`() {
        device.addFile("d/k.txt", "K")
        device.addFile("d/.git/HEAD", "ref")
        watching(holding = false)
        // Where the watch adds to its mark there is a folder now, which nothing can be appended to.
        val mark = File(markDir, marks().single())
        assertTrue(mark.delete() && mark.mkdir(), "precondition: the mark was not replaced")
        assertTrue(File(mirror, "d").deleteRecursively(), "precondition: d was not removed")
        fire(FileObserver.DELETE, "d/k.txt")
        fire(FileObserver.DELETE or SafSyncEngine.IN_ISDIR, "d")
        first.dispatched()
        sentOut()
        assertEquals(listOf("d"), kept, "precondition: the device did not keep the folder")

        nextOpenWatching()

        assertEquals(listOf("d"), kept, "the folder the device kept was told of again")
        assertEquals("ref", device.text("d/.git/HEAD"))
    }

    @Test
    fun `a folder removal the device declined is not told of again by the next open when the process died before its mark said so`() {
        device.addFile("d/k.txt", "K")
        device.addFile("d/.git/HEAD", "ref")
        watching(holding = false)
        val marksBefore = appFiles().filterKeys { it.parentFile == markDir }
        assertTrue(File(mirror, "d").deleteRecursively(), "precondition: d was not removed")
        fire(FileObserver.DELETE, "d/k.txt")
        fire(FileObserver.DELETE or SafSyncEngine.IN_ISDIR, "d")
        first.dispatched()
        sentOut()
        assertEquals(listOf("d"), kept, "precondition: the device did not keep the folder")
        assertEquals(listOf(true), first.pendingRemovals().map { it.kept }, "precondition: the removal was not kept")
        // The mark says nothing of the removal, as when the process died before it was written.
        putBack(marksBefore)

        nextOpenWatching()

        assertEquals(listOf("d"), kept, "the folder the device kept was told of again")
        assertEquals("ref", device.text("d/.git/HEAD"))
        assertEquals(emptyList<PendingDelete>(), first.pendingRemovals())
    }

    @Test
    fun `a folder removal the device declined is not told of again by the next open when the folder moved away and back as it opened`() {
        device.addFile("d/a.txt", "A")
        device.addFile("d/.git/HEAD", "ref")
        runBlocking { first.initialSync(device.treeUri, mirror) { _, _ -> } }
        lateinit var tell: (Int, String) -> Unit
        val engine = nextOpenChanged(lateInIt = true) { told ->
            tell = told
            movedTelling(told, "d", "e")
            movedTelling(told, "e", "d")
        }
        settle(engine)
        assertTrue(File(mirror, "d").deleteRecursively(), "precondition: d was not removed")
        tell(FileObserver.DELETE, "d/a.txt")
        tell(FileObserver.DELETE or SafSyncEngine.IN_ISDIR, "d")
        engine.dispatched()
        assertTrue(awaitTrue { engine.session.underway().isEmpty() }, "precondition: the removal was never sent")
        assertEquals(listOf("d"), kept, "precondition: the device did not keep the folder")

        nextOpenWatching()

        assertEquals(listOf("d"), kept, "the folder the device kept was told of again")
        assertEquals(emptyList<PendingDelete>(), first.pendingRemovals())
        assertEquals("ref", device.text("d/.git/HEAD"))
    }

    /**
     * The device keeps the folder p/d removed with it, the folder p is renamed to q, and a new folder at the kept one's
     * name now is sent into it.
     */
    private fun keptThenHolderRenamed() {
        device.addFile("p/d/k.txt", "K")
        device.addFile("p/d/.git/HEAD", "ref")
        watching(holding = false)
        assertTrue(File(mirror, "p/d").deleteRecursively(), "precondition: p/d was not removed")
        fire(FileObserver.DELETE, "p/d/k.txt")
        fire(FileObserver.DELETE or SafSyncEngine.IN_ISDIR, "p/d")
        first.dispatched()
        sentOut()
        renamedUnsent("p", "q")
        first.dispatched()
        sentOut()
        assertEquals("ref", device.text("q/d/.git/HEAD"), "precondition: p was not renamed on the device")
        madeHolding("q/d", "n.txt")
        first.dispatched()
        sentOut()
    }

    @Test
    fun `a folder the device keeps is still told apart after the folder holding it is renamed`() {
        keptThenHolderRenamed()

        renamedUnsent("q/d", "q/e")
        first.dispatched()
        sentOut()

        assertEquals(listOf("ref", null, "n.txt"), listOf("q/d/.git/HEAD", "q/e/.git/HEAD", "q/e/n.txt").map(device::text))
    }

    @Test
    fun `a folder the device keeps is still told apart after the folder holding it is renamed and the process dies`() {
        keptThenHolderRenamed()

        first.session.holdLiveJobs()
        renamedUnsent("q/d", "q/e")
        nextOpenWatching()

        assertEquals(listOf("ref", null, "n.txt"), settledOnDevice("q/d/.git/HEAD", "q/e/.git/HEAD", "q/e/n.txt"))
    }

    /** The device keeps the folder p/d removed with it, and the rename of p to q after it is never sent. */
    private fun keptThenHolderRenamedUnsent() {
        device.addFile("p/d/k.txt", "K")
        device.addFile("p/d/.git/HEAD", "ref")
        watching(holding = false)
        assertTrue(File(mirror, "p/d").deleteRecursively(), "precondition: p/d was not removed")
        fire(FileObserver.DELETE, "p/d/k.txt")
        fire(FileObserver.DELETE or SafSyncEngine.IN_ISDIR, "p/d")
        first.dispatched()
        sentOut()
        first.session.holdLiveJobs()
        renamedUnsent("p", "q")
    }

    @Test
    fun `a folder the device keeps is told apart where the folder holding it is renamed as the process dies`() {
        keptThenHolderRenamedUnsent()
        madeHolding("q/d", "n.txt")
        renamedUnsent("q/d", "q/e")

        nextOpenWatching()

        assertEquals(listOf("ref", null, "n.txt"), settledOnDevice("q/d/.git/HEAD", "q/e/.git/HEAD", "q/e/n.txt"))
    }

    @Test
    fun `a folder the device keeps is told apart after the next open sends the rename of the folder holding it`() {
        keptThenHolderRenamedUnsent()
        val second = nextOpenWatching(heard = true)
        fun settled() = assertTrue(awaitTrue { second.session.underway().isEmpty() }, "the engine was still sending")
        assertEquals(listOf("ref"), settledOnDevice("q/d/.git/HEAD"), "precondition: p was not renamed on the device")

        madeHolding("q/d", "n.txt")
        second.dispatched()
        settled()
        renamedUnsent("q/d", "q/e")
        second.dispatched()
        settled()

        assertEquals(listOf("ref", null, "n.txt"), listOf("q/d/.git/HEAD", "q/e/.git/HEAD", "q/e/n.txt").map(device::text))
    }

    @Test
    fun `a folder the device keeps stays told apart while the rename of the folder holding it keeps failing`() {
        keptThenHolderRenamedUnsent()
        // The next open cannot send the rename, and the new folder is made and renamed before that process ends too.
        device.refuseRenames = true
        device.refusedCreates = setOf("q")
        val second = nextOpenWatching(heard = true)
        second.session.holdLiveJobs()
        madeHolding("q/d", "n.txt")
        renamedUnsent("q/d", "q/e")
        device.refuseRenames = false
        device.refusedCreates = emptySet()

        nextOpenWatching()

        assertEquals(listOf("ref", null, "n.txt"), settledOnDevice("q/d/.git/HEAD", "q/e/.git/HEAD", "q/e/n.txt"))
    }

    @Test
    fun `no removal is written down for a name a kept folder was never at when the open cannot list the folder holding it`() {
        keptThenHolderRenamedUnsent()
        madeHolding("q/d", "n.txt")
        renamedUnsent("q/d", "q/e")
        val holder = checkNotNull(device.find("p")).id
        device.onListed = { if (it == holder) throw IOException("offline") }

        nextOpenWatching()
        device.onListed = null

        assertFalse("q/d/n.txt" in pending(), "a removal was written down for a file the kept folder never held: ${pending()}")
    }

    @Test
    fun `a folder whose rename was refused is renamed after the folder holding it is`() {
        device.addFile("p/d/k.txt", "K")
        device.addFile("p/d/.git/HEAD", "ref")
        device.onRename = { device.refuseRenames = it == "e" }
        device.refusedCreates = setOf("e")
        watching(holding = false)
        renamedUnsent("p/d", "p/e")
        first.dispatched()
        sentOut()
        renamedUnsent("p", "q")
        first.dispatched()
        sentOut()
        assertEquals("ref", device.text("q/d/.git/HEAD"), "precondition: p was not renamed on the device")
        device.onRename = null
        device.refuseRenames = false
        device.refusedCreates = emptySet()

        nextOpenWatching()

        assertEquals(listOf("ref", "K"), settledOnDevice("q/e/.git/HEAD", "q/e/k.txt"))
        assertEquals(listOf("e"), device.childNames("q"))
    }

    @Test
    fun `a folder the device keeps is still told apart after a switch that failed puts the watcher back`() {
        device.addFile("d/k.txt", "K")
        device.addFile("d/.git/HEAD", "ref")
        folderRemovedAndSent()

        first.pauseWatching()
        first.startWatching(mirror, device.treeUri)
        assertTrue(awaitTrue { first.replayOver() }, "precondition: what the switch recorded was never sent")
        madeHolding("d", "n.txt")
        first.dispatched()
        sentOut()
        renamedUnsent("d", "e")
        first.dispatched()
        sentOut()

        assertEquals(listOf("ref", null, "n.txt"), listOf("d/.git/HEAD", "e/.git/HEAD", "e/n.txt").map(device::text))
    }

    /** The device keeps the folder [d] removed with it, and a new one at its name, holding [n], is sent into it. */
    private fun madeAndSentAtTheKeptName() {
        device.addFile("d/k.txt", "K")
        device.addFile("d/.git/HEAD", "ref")
        folderRemovedAndSent()
        madeHolding("d", "n.txt")
        first.dispatched()
        sentOut()
        assertEquals("n.txt", device.text("d/n.txt"), "precondition: the new folder was not sent")
    }

    @Test
    fun `a folder made in one the device kept leaves nothing there when it is renamed`() {
        madeAndSentAtTheKeptName()
        madeHolding("d/sub", "f.txt")
        first.dispatched()
        sentOut()

        renamedUnsent("d", "e")
        first.dispatched()
        sentOut()

        assertEquals(listOf("ref", "n.txt", "f.txt"), listOf("d/.git/HEAD", "e/n.txt", "e/sub/f.txt").map(device::text))
        assertEquals(listOf(".git"), device.childNames("d"), "what was renamed away is still in the kept folder")
    }

    @Test
    fun `a folder made in one the device kept leaves nothing there when the process dies as it is renamed`() {
        madeAndSentAtTheKeptName()
        madeHolding("d/sub", "f.txt")
        first.dispatched()
        sentOut()

        first.session.holdLiveJobs()
        renamedUnsent("d", "e")
        nextOpenWatching()

        assertEquals(listOf("ref", "n.txt", "f.txt"), settledOnDevice("d/.git/HEAD", "e/n.txt", "e/sub/f.txt"))
        assertTrue(awaitTrue { device.childNames("d") == listOf(".git") }, "left in the kept folder: ${device.childNames("d")}")
        assertFalse(File(mirror, "d/n.txt").exists() || File(mirror, "d/sub").exists(), "what was renamed away came back")
    }

    @Test
    fun `a folder renamed inside one made in a folder the device kept leaves nothing at its old name`() {
        madeAndSentAtTheKeptName()
        madeHolding("d/sub", "f.txt")
        first.dispatched()
        sentOut()

        renamedUnsent("d/sub", "d/other")
        first.dispatched()
        sentOut()

        assertEquals("f.txt", device.text("d/other/f.txt"))
        assertEquals(listOf(".git", "n.txt", "other"), device.childNames("d").sorted())
    }

    @Test
    fun `a folder renamed inside one made in a folder the device kept leaves nothing at its old name after a death`() {
        madeAndSentAtTheKeptName()
        madeHolding("d/sub", "f.txt")
        first.dispatched()
        sentOut()
        first.session.holdLiveJobs()
        renamedUnsent("d/sub", "d/other")

        nextOpenWatching()

        assertEquals(listOf("f.txt"), settledOnDevice("d/other/f.txt"))
        assertEquals(listOf(".git", "n.txt", "other"), device.childNames("d").sorted())
        assertFalse(File(mirror, "d/sub").exists(), "the folder renamed away came back")
    }

    @Test
    fun `a file another app changed in a folder made in a kept one stays there when it is renamed`() {
        madeAndSentAtTheKeptName()
        device.editElsewhere("d/n.txt", "theirs")

        renamedUnsent("d", "e")
        first.dispatched()
        sentOut()

        assertEquals(listOf("theirs", "n.txt"), listOf("d/n.txt", "e/n.txt").map(device::text))
    }

    @Test
    fun `a file dated after the renamed folder's departure stays in the kept folder when the process dies as the folder is renamed`() {
        madeAndSentAtTheKeptName()
        first.session.holdLiveJobs()
        // The departure is written at a time before any document on the device was stamped, so every one is dated after it.
        first.wallClock = { 1_600_000_000_000L }
        renamedUnsent("d", "e")

        nextOpenWatching()

        assertEquals(
            listOf("ref", "n.txt", "n.txt"),
            settledOnDevice("d/.git/HEAD", "e/n.txt", "d/n.txt"),
            "a document dated after the departure was taken out of the kept folder",
        )
    }

    @Test
    fun `a file the new place did not take stays in the kept folder until it does`() {
        madeAndSentAtTheKeptName()
        madeHolding("d/sub", "f.txt")
        first.dispatched()
        sentOut()
        device.refusedCreates = setOf("f.txt")

        renamedUnsent("d", "e")
        first.dispatched()
        sentOut()

        assertEquals(listOf(null, "f.txt"), listOf("d/n.txt", "d/sub/f.txt").map(device::text))
        device.refusedCreates = emptySet()
        nextOpenWatching()
        assertEquals(listOf("f.txt", "n.txt"), settledOnDevice("e/sub/f.txt", "e/n.txt"))
        assertEquals(listOf(".git"), device.childNames("d"))
    }

    @Test
    fun `a file the new place does not take stays in the kept folder when the process dies as it is renamed`() {
        madeAndSentAtTheKeptName()
        madeHolding("d/sub", "f.txt")
        first.dispatched()
        sentOut()
        first.session.holdLiveJobs()
        renamedUnsent("d", "e")
        device.refusedCreates = setOf("f.txt")

        nextOpenWatching()

        assertEquals(listOf(null, "f.txt"), listOf("d/n.txt", "d/sub/f.txt").map(device::text))
        device.refusedCreates = emptySet()
        nextOpenWatching()
        assertEquals(listOf("f.txt", "n.txt"), settledOnDevice("e/sub/f.txt", "e/n.txt"))
        assertEquals(listOf(".git"), device.childNames("d"))
    }

    @Test
    fun `what the new place has not taken stays in the kept folder after the folder holding both is renamed`() {
        device.addFile("p/d/k.txt", "K")
        device.addFile("p/d/.git/HEAD", "ref")
        watching(holding = false)
        assertTrue(File(mirror, "p/d").deleteRecursively(), "precondition: p/d was not removed")
        fire(FileObserver.DELETE, "p/d/k.txt")
        fire(FileObserver.DELETE or SafSyncEngine.IN_ISDIR, "p/d")
        first.dispatched()
        sentOut()
        madeHolding("p/d", "n.txt")
        first.dispatched()
        sentOut()
        device.refusedCreates = setOf("n.txt")
        renamedUnsent("p/d", "p/e")
        first.dispatched()
        sentOut()
        renamedUnsent("p", "q")
        first.dispatched()
        sentOut()

        nextOpenWatching()

        assertEquals("n.txt", device.text("q/d/n.txt"))
    }

    @Test
    fun `a file the new place made but could not write stays in the kept folder until it holds it`() {
        madeAndSentAtTheKeptName()
        device.refusedWrites = setOf("n.txt")
        renamedUnsent("d", "e")
        first.dispatched()
        sentOut()

        assertEquals("n.txt", device.text("d/n.txt"))
        device.refusedWrites = emptySet()
        nextOpenWatching()
        assertEquals(listOf("n.txt"), settledOnDevice("e/n.txt"))
        assertEquals(listOf(".git"), device.childNames("d"))
    }

    @Test
    fun `a name two folders left from keeps its file in the kept folder until both new places hold theirs`() {
        madeAndSentAtTheKeptName()
        device.refusedCreates = setOf("e", "f")
        renamedUnsent("d", "e")
        first.dispatched()
        sentOut()
        madeHolding("d", "n.txt", "second")
        first.dispatched()
        sentOut()
        assertEquals("second", device.text("d/n.txt"), "precondition: the second folder was not sent")
        renamedUnsent("d", "f")
        first.dispatched()
        sentOut()
        device.refusedCreates = setOf("f")

        nextOpenWatching()

        assertEquals("second", device.text("d/n.txt"))
        device.refusedCreates = emptySet()
        nextOpenWatching()
        assertEquals(listOf("n.txt", "second"), settledOnDevice("e/n.txt", "f/n.txt"))
        assertEquals(listOf(".git"), device.childNames("d"))
    }

    @Test
    fun `a name two folders left from keeps a file only the first sent until its new place holds it`() {
        madeAndSentAtTheKeptName()
        first.session.holdLiveJobs()
        renamedUnsent("d", "e")
        madeHolding("d", "n.txt", "second")
        renamedUnsent("d", "f")
        device.refusedCreates = setOf("e")

        nextOpenWatching()

        assertEquals("n.txt", device.text("d/n.txt"))
        device.refusedCreates = emptySet()
        nextOpenWatching()
        assertEquals(listOf("n.txt", "second"), settledOnDevice("e/n.txt", "f/n.txt"))
        assertEquals(listOf(".git"), device.childNames("d"))
    }

    @Test
    fun `a removal still waiting for the first new place also waits for a second after a death`() {
        madeAndSentAtTheKeptName()
        device.refusedWrites = setOf("n.txt")
        renamedUnsent("d", "e")
        first.dispatched()
        sentOut()
        device.refusedWrites = emptySet()
        madeHolding("d", "n.txt", "second")
        first.dispatched()
        sentOut()
        assertEquals("second", device.text("d/n.txt"), "precondition: the second folder was not sent")
        first.session.holdLiveJobs()
        renamedUnsent("d", "f")
        device.refusedCreates = setOf("f")

        nextOpenWatching()

        assertEquals("second", device.text("d/n.txt"), "removed before its new place held it: ${first.pendingRemovals()}")
        device.refusedCreates = emptySet()
        nextOpenWatching()
        assertEquals(listOf("n.txt", "second"), settledOnDevice("e/n.txt", "f/n.txt"))
        assertEquals(listOf(".git"), device.childNames("d"))
    }

    @Test
    fun `what a new folder sent into a kept one is removed once an open after a death can list it`() {
        madeAndSentAtTheKeptName()
        madeHolding("d/sub", "f.txt")
        first.dispatched()
        sentOut()
        first.session.holdLiveJobs()
        renamedUnsent("d", "e")
        val sub = checkNotNull(device.find("d/sub")).id
        device.onListed = { if (it == sub) throw IOException("offline") }

        nextOpenWatching()
        device.onListed = null
        nextOpenWatching()

        assertEquals(listOf("f.txt", "n.txt"), settledOnDevice("e/sub/f.txt", "e/n.txt"))
        assertEquals(listOf(".git"), device.childNames("d"))
    }

    @Test
    fun `a file deleted before the process died is deleted though the next open cannot list a folder beside it`() {
        device.addFile("d/n.txt", "N")
        device.addFile("d/sub/f.txt", "F")
        watching()
        deletedUnsent("d/n.txt")
        val sub = checkNotNull(device.find("d/sub")).id
        device.onListed = { if (it == sub) throw IOException("offline") }

        nextOpen()

        assertFalse(File(mirror, "d/n.txt").exists(), "the file deleted came back")
        assertFalse(device.exists("d/n.txt"), "the file deleted was left on the device")
        assertEquals(emptySet<String>(), pending())
    }

    @Test
    fun `a folder removed before the process died stays removed though the next open cannot list a folder in it`() {
        device.addFile("d/n.txt", "N")
        device.addFile("d/sub/f.txt", "F")
        watching()
        assertTrue(File(mirror, "d").deleteRecursively(), "precondition: d was not removed")
        fire(FileObserver.DELETE, "d/sub/f.txt")
        fire(FileObserver.DELETE or SafSyncEngine.IN_ISDIR, "d/sub")
        fire(FileObserver.DELETE, "d/n.txt")
        fire(FileObserver.DELETE or SafSyncEngine.IN_ISDIR, "d")
        assertTrue(awaitTrue { first.session.underway().size == 4 }, "precondition: ${first.session.underway()}")
        val sub = checkNotNull(device.find("d/sub")).id
        device.onListed = { if (it == sub) throw IOException("offline") }

        nextOpenWatching()

        assertFalse(File(mirror, "d").exists(), "the folder removed came back while it could not be listed")
        device.onListed = null
        nextOpenWatching()
        assertFalse(File(mirror, "d").exists(), "the folder removed came back")
        assertTrue(awaitTrue { !device.exists("d") }, "the folder removed was left on the device: ${first.pendingRemovals()}")
        assertEquals(emptySet<String>(), pending())
    }

    @Test
    fun `a file never sent to the kept folder is not told of as kept there when the new folder is renamed`() {
        madeAndSentAtTheKeptName()
        device.addFile("d/o.txt", "theirs")
        kept.clear()
        first.session.holdTaking()
        File(mirror, "d/o.txt").writeText("mine")
        fire(FileObserver.CLOSE_WRITE, "d/o.txt")
        renamedUnsent("d", "e")
        first.session.releaseTaking()
        first.dispatched()
        sentOut()

        assertEquals(listOf("theirs", "mine", null), listOf("d/o.txt", "e/o.txt", "d/n.txt").map(device::text))
        assertEquals(emptyList<String>(), kept)
    }

    @Test
    fun `an empty folder another app made where a kept one is to move before that rename is sent stays`() {
        device.addFile("p/d/k.txt", "K")
        device.addFile("p/d/.git/HEAD", "ref")
        watching(holding = false)
        assertTrue(File(mirror, "p/d").deleteRecursively(), "precondition: p/d was not removed")
        fire(FileObserver.DELETE, "p/d/k.txt")
        fire(FileObserver.DELETE or SafSyncEngine.IN_ISDIR, "p/d")
        first.dispatched()
        sentOut()
        first.session.holdLiveJobs()
        renamedUnsent("p", "q")
        assertTrue(File(mirror, "q/d").mkdir())
        deliveries.remove(File(mirror, "q/d").absolutePath)
        fire(FileObserver.CREATE or SafSyncEngine.IN_ISDIR, "q/d")
        assertTrue(awaitTrue { deliveries.containsKey(File(mirror, "q/d").absolutePath) }, "precondition: q/d was not watched")
        renamedUnsent("q/d", "q/e")
        device.addDir("q/d")

        nextOpenWatching()

        assertTrue(awaitTrue { engines.last().session.underway().isEmpty() }, "the engine was still sending")
        assertTrue(device.exists("q/d"), "another app's folder was removed")
    }

    /** The device keeps the folder [d] for a file another app changed in [sub], and a new one at its name shares [sub]. */
    private fun madeSharingASubfolderOfTheKeptName() {
        device.addFile("d/k.txt", "K")
        device.addFile("d/sub/x.md", "x")
        watching(holding = false)
        device.editElsewhere("d/sub/x.md", "theirs")
        assertTrue(File(mirror, "d").deleteRecursively(), "precondition: d was not removed")
        fire(FileObserver.DELETE, "d/k.txt")
        fire(FileObserver.DELETE, "d/sub/x.md")
        fire(FileObserver.DELETE or SafSyncEngine.IN_ISDIR, "d/sub")
        fire(FileObserver.DELETE or SafSyncEngine.IN_ISDIR, "d")
        first.dispatched()
        sentOut()
        madeHolding("d", "n.txt")
        madeHolding("d/sub", "f.txt")
        first.dispatched()
        sentOut()
        assertEquals(listOf("theirs", "f.txt"), listOf("d/sub/x.md", "d/sub/f.txt").map(device::text), "precondition")
    }

    @Test
    fun `a file another app changed in a subfolder the new folder shares stays there when it is renamed`() {
        madeSharingASubfolderOfTheKeptName()

        renamedUnsent("d", "e")
        first.dispatched()
        sentOut()

        assertEquals(
            listOf("theirs", null, null, "f.txt"),
            listOf("d/sub/x.md", "d/sub/f.txt", "d/n.txt", "e/sub/f.txt").map(device::text),
        )
    }

    @Test
    fun `a file another app changed in a shared subfolder stays there when the process dies as the new folder is renamed`() {
        madeSharingASubfolderOfTheKeptName()
        first.session.holdLiveJobs()
        renamedUnsent("d", "e")

        nextOpenWatching()

        assertEquals(
            listOf("theirs", null, null, "f.txt"),
            listOf("d/sub/x.md", "d/sub/f.txt", "d/n.txt", "e/sub/f.txt").map(device::text),
        )
    }

    /** Makes in the mirror folder [path] a repository of its own, which is never mirrored. */
    private fun repositoryMadeIn(path: String) {
        assertTrue(File(mirror, "$path/.git").mkdir())
        File(mirror, "$path/.git/HEAD").writeText("mine")
    }

    @Test
    fun `the repository of a kept folder stays when a new folder made in it with its own is renamed`() {
        madeAndSentAtTheKeptName()
        repositoryMadeIn("d")

        renamedUnsent("d", "e")
        first.dispatched()
        sentOut()

        assertEquals(listOf("ref", null), listOf("d/.git/HEAD", "e/.git/HEAD").map(device::text))
        assertEquals(listOf(".git"), device.childNames("d"))
        assertEquals(emptySet<String>(), pending())
    }

    @Test
    fun `the repository of a kept folder stays when the process dies as a new folder with its own is renamed`() {
        madeAndSentAtTheKeptName()
        repositoryMadeIn("d")
        first.session.holdLiveJobs()
        renamedUnsent("d", "e")

        nextOpenWatching()

        assertEquals(listOf("ref", null), listOf("d/.git/HEAD", "e/.git/HEAD").map(device::text))
        assertEquals(listOf(".git"), device.childNames("d"))
    }

    @Test
    fun `a new folder made at a name a folder is still to be renamed from takes nothing of it when renamed`() {
        device.addFile("d/a.txt", "A")
        device.onRename = { device.refuseRenames = it == "x" }
        device.refusedCreates = setOf("x")
        watching(holding = false)
        renamedUnsent("d", "x")
        first.dispatched()
        sentOut()
        device.onRename = null
        device.refuseRenames = false
        device.refusedCreates = emptySet()
        madeHolding("d", "a.txt")
        first.dispatched()
        sentOut()

        renamedUnsent("d", "y")
        first.dispatched()
        sentOut()

        assertEquals(listOf("A", "a.txt"), listOf("d/a.txt", "y/a.txt").map(device::text))
        nextOpenWatching()
        assertEquals(listOf("A", "a.txt"), settledOnDevice("x/a.txt", "y/a.txt"))
        assertEquals(listOf("x", "y"), device.childNames(""))
    }

    @Test
    fun `a folder removed and made again, the new one renamed and another made at its name, takes nothing of the removed one along`() {
        device.addFile("d/k.txt", "K")

        // `rm -r d; mkdir d; mv d e; mkdir d`, queued together: a folder stands at the removed one's name when its delete runs.
        queuedTogether {
            assertTrue(File(mirror, "d").deleteRecursively())
            fire(FileObserver.DELETE or SafSyncEngine.IN_ISDIR, "d")
            madeHolding("d", "n")
            renamedUnsent("d", "e")
            madeHolding("d", "m")
        }

        assertEquals(listOf(null, null, "n", "m"), settledOnDevice("d/k.txt", "e/k.txt", "e/n", "d/m"))
        assertEquals(listOf("d", "e"), device.childNames("").sorted())
    }

    @Test
    fun `a folder removed in one renamed after it, another made at its name, is removed on the device and not carried to the new name`() {
        device.addFile("p/a.txt", "A")
        device.addFile("p/sub/k.txt", "K")

        // `rm -r p/sub; mv p q; mkdir p; mkdir p/sub`, queued together.
        queuedTogether {
            assertTrue(File(mirror, "p/sub").deleteRecursively())
            fire(FileObserver.DELETE or SafSyncEngine.IN_ISDIR, "p/sub")
            renamedUnsent("p", "q")
            madeHolding("p", "x")
            madeHolding("p/sub", "n")
        }

        assertEquals(listOf("A", null, "x", "n"), settledOnDevice("q/a.txt", "q/sub/k.txt", "p/x", "p/sub/n"))
        assertFalse(device.exists("q/sub"), "the folder removed was carried to the new name of the one it was in")
    }

    @Test
    fun `a folder moved out of one renamed after it, another made at its name, is removed on the device and not carried to the new name`() {
        device.addFile("p/a.txt", "A")
        device.addFile("p/sub/k.txt", "K")

        // `mv p/sub elsewhere; mv p q; mkdir p; mkdir p/sub`, queued together, the move out told as a removal once its window closed.
        queuedTogether {
            movedOutUnsent("p/sub")
            renamedUnsent("p", "q")
            madeHolding("p", "x")
            madeHolding("p/sub", "n")
        }

        assertEquals(listOf("A", null, "x", "n"), settledOnDevice("q/a.txt", "q/sub/k.txt", "p/x", "p/sub/n"))
        assertFalse(device.exists("q/sub"), "the folder moved out was carried to the new name of the one it was in")
    }

    @Test
    fun `a folder moved out of one, another made at its name and the folder holding both renamed, is removed on the device and not carried to the new name`() {
        device.addFile("p/a.txt", "A")
        device.addFile("p/sub/k.txt", "K")

        // `mv p/sub elsewhere; mkdir p/sub; mv p q`, queued together.
        queuedTogether {
            movedOutUnsent("p/sub")
            madeHolding("p/sub", "n")
            renamedUnsent("p", "q")
        }

        assertEquals(listOf("A", null, "n"), settledOnDevice("q/a.txt", "q/sub/k.txt", "q/sub/n"))
    }

    @Test
    fun `a folder moved out of one, another made at its name and renamed, is removed on the device and not carried to the new name`() {
        device.addFile("p/sub/k.txt", "K")

        // `mv p/sub elsewhere; mkdir p/sub; mv p/sub p/y`, queued together.
        queuedTogether {
            movedOutUnsent("p/sub")
            madeHolding("p/sub", "n")
            renamedUnsent("p/sub", "p/y")
        }

        assertEquals(listOf(null, "n"), settledOnDevice("p/y/k.txt", "p/y/n"))
        assertFalse(device.exists("p/sub"), "the folder moved out stayed on the device at its name")
    }

    @Test
    fun `a folder moved out of one, another made at its name and renamed, is removed on the device when the process dies as they are made`() {
        device.addFile("p/sub/k.txt", "K")
        watching()

        movedOutUnsent("p/sub")
        madeHolding("p/sub", "n")
        renamedUnsent("p/sub", "p/y")

        nextOpenWatching()

        assertEquals(listOf(null, "n"), settledOnDevice("p/y/k.txt", "p/y/n"))
        assertFalse(device.exists("p/sub"), "the folder moved out stayed on the device at its name")
    }

    @Test
    fun `a folder moved out of one renamed after it, another made at its name, is removed on the device when the process dies as they are made`() {
        device.addFile("p/a.txt", "A")
        device.addFile("p/sub/k.txt", "K")
        watching()

        movedOutUnsent("p/sub")
        renamedUnsent("p", "q")
        madeHolding("p", "x")
        madeHolding("p/sub", "n")

        nextOpenWatching()

        assertEquals(listOf("A", null, "x", "n"), settledOnDevice("q/a.txt", "q/sub/k.txt", "p/x", "p/sub/n"))
        assertFalse(device.exists("q/sub"), "the folder moved out was carried to the new name of the one it was in")
    }

    @Test
    fun `a folder moved out of one, another made at its name and the folder holding both renamed, is removed on the device when the process dies as they are made`() {
        device.addFile("p/a.txt", "A")
        device.addFile("p/sub/k.txt", "K")
        watching()

        movedOutUnsent("p/sub")
        madeHolding("p/sub", "n")
        renamedUnsent("p", "q")

        nextOpenWatching()

        assertEquals(listOf("A", null, "n"), settledOnDevice("q/a.txt", "q/sub/k.txt", "q/sub/n"))
    }

    @Test
    fun `a folder emptied by a delete that was sent stays one folder on the device when the one holding it is renamed`() {
        device.addFile("p/a.txt", "A")
        device.addFile("p/sub/k.txt", "K")
        watching(holding = false)

        removed("p/sub/k.txt")
        first.dispatched()
        sentOut()
        val made = device.createCalls.size
        renamedUnsent("p", "q")
        first.dispatched()
        sentOut()

        assertEquals(listOf("a.txt", "sub"), device.childNames("q").sorted())
        assertEquals(emptyList<String>(), device.childNames("q/sub"))
        assertEquals(made, device.createCalls.size, "the rename made a document the device already held")
    }

    /** Renames the file [from] to [to] under the mirror, and tells of both halves. */
    private fun fileRenamed(from: String, to: String) {
        assertTrue(File(mirror, from).renameTo(File(mirror, to)), "precondition: $from was not renamed")
        fire(FileObserver.MOVED_FROM, from)
        fire(FileObserver.MOVED_TO, to)
    }

    @Test
    fun `a file renamed in a folder made in a kept one leaves nothing under its old name`() {
        madeAndSentAtTheKeptName()

        fileRenamed("d/n.txt", "d/m.txt")
        first.dispatched()
        sentOut()

        assertEquals(listOf(".git", "m.txt"), device.childNames("d"))
    }

    @Test
    fun `a file renamed in a folder made in a kept one leaves nothing under its old name after a death`() {
        madeAndSentAtTheKeptName()
        first.session.holdLiveJobs()
        fileRenamed("d/n.txt", "d/m.txt")

        nextOpenWatching()

        assertEquals("n.txt", settledOnDevice("d/m.txt").single())
        assertEquals(listOf(".git", "m.txt"), device.childNames("d"))
    }

    @Test
    fun `a file added to a folder the device kept, removed before the process died, is removed on the device`() {
        madeAndSentAtTheKeptName()

        first.session.holdLiveJobs()
        removed("d/n.txt")
        nextOpenWatching()

        assertEquals(listOf(null, "ref"), settledOnDevice("d/n.txt", "d/.git/HEAD"))
        assertFalse(File(mirror, "d/n.txt").exists(), "the file removed came back")
    }

    @Test
    fun `a folder added to a folder the device kept, removed before the process died, is removed on the device`() {
        madeAndSentAtTheKeptName()
        madeHolding("d/sub", "f.txt")
        first.dispatched()
        sentOut()
        assertEquals("f.txt", device.text("d/sub/f.txt"), "precondition: the folder made in it was not sent")

        first.session.holdLiveJobs()
        assertTrue(File(mirror, "d/sub").deleteRecursively(), "precondition: d/sub was not removed")
        fire(FileObserver.DELETE, "d/sub/f.txt")
        fire(FileObserver.DELETE or SafSyncEngine.IN_ISDIR, "d/sub")
        nextOpenWatching()

        assertEquals(listOf("ref"), settledOnDevice("d/.git/HEAD"))
        assertFalse(device.exists("d/sub"), "the folder removed is still on the device")
    }

    @Test
    fun `a folder the device keeps for a file added there is not carried off when the new one is renamed`() {
        device.addFile("d/k.txt", "K")
        watching(holding = false)
        device.addFile("d/added.txt", "x")
        assertTrue(File(mirror, "d").deleteRecursively(), "precondition: d was not removed")
        fire(FileObserver.DELETE, "d/k.txt")
        fire(FileObserver.DELETE or SafSyncEngine.IN_ISDIR, "d")
        first.dispatched()
        sentOut()

        madeHolding("d", "n.txt")
        first.dispatched()
        sentOut()
        renamedUnsent("d", "e")
        first.dispatched()
        sentOut()

        assertEquals(listOf("x", null, "n.txt"), listOf("d/added.txt", "e/added.txt", "e/n.txt").map(device::text))
    }

    @Test
    fun `a folder the device keeps for a file added there is not carried off after a death`() {
        device.addFile("d/k.txt", "K")
        watching(holding = false)
        device.addFile("d/added.txt", "x")
        assertTrue(File(mirror, "d").deleteRecursively(), "precondition: d was not removed")
        fire(FileObserver.DELETE, "d/k.txt")
        fire(FileObserver.DELETE or SafSyncEngine.IN_ISDIR, "d")
        first.dispatched()
        sentOut()

        madeAndRenamedThenDied()

        assertEquals(listOf("x", null, "n.txt"), settledOnDevice("d/added.txt", "e/added.txt", "e/n.txt"))
    }

    @Test
    fun `a folder the device kept, back in the editor since the next open, is renamed on the device`() {
        device.addFile("d/k.txt", "K")
        device.addFile("d/.git/HEAD", "ref")
        folderRemovedAndSent()
        val second = nextOpenWatching(heard = true)
        second.session.holdLiveJobs()
        renamedUnsent("d", "f")

        nextOpenWatching()

        assertEquals(listOf("ref", null), settledOnDevice("f/.git/HEAD", "d/.git/HEAD"))
    }

    @Test
    fun `a removal in a folder brought to a renamed folder's old name before the process died leaves the renamed one whole`() {
        device.addFile("dir/sub/k.txt", "k")
        device.addFile("other/sub/o.txt", "o")
        watching()
        renamedUnsent("dir", "x")
        deliveries.remove(File(mirror, "dir/sub").absolutePath)
        renamedUnsent("other", "dir")
        assertTrue(awaitTrue { deliveries.containsKey(File(mirror, "dir/sub").absolutePath) }, "precondition: not watched")
        assertTrue(File(mirror, "dir/sub").deleteRecursively(), "precondition: dir/sub was not removed")
        fire(FileObserver.DELETE, "dir/sub/o.txt")
        fire(FileObserver.DELETE or SafSyncEngine.IN_ISDIR, "dir/sub")

        nextOpenWatching()

        // The removal reaches the sub folder that was brought here, and only that one.
        assertEquals(listOf("k", null), settledOnDevice("x/sub/k.txt", "dir/sub/o.txt"))
        assertEquals(listOf("sub"), device.childNames("x"))
        assertEquals(emptyList<String>(), device.childNames("dir"))
    }

    /** The folder [dir] is moved out of the mirror and its watcher gives up on a pair, with nothing sent. */
    private fun movedOutUnsent(dir: String) {
        assertTrue(File(mirror, dir).renameTo(File(root, "moved-out")), "precondition: $dir was not moved out")
        fire(FileObserver.MOVED_FROM or SafSyncEngine.IN_ISDIR, dir)
        first.dispatched()
        first.closeWindows()
        first.expireVanished(first.session)
    }

    /** A folder [path] is made in the mirror and its watcher waits for it. */
    private fun subFolderMade(path: String) {
        assertTrue(File(mirror, path).mkdir(), "precondition: $path was not made")
        deliveries.remove(File(mirror, path).absolutePath)
        fire(FileObserver.CREATE or SafSyncEngine.IN_ISDIR, path)
        assertTrue(awaitTrue { deliveries.containsKey(File(mirror, path).absolutePath) }, "precondition: $path was not watched")
    }

    @Test
    fun `a folder removed in one made at the name of a moved-out folder takes no folder of the moved one`() {
        device.addFile("dir/sub/old.txt", "o")
        watching()
        // Added after the open, so the removal of the moved-out folder is declined and the device keeps it.
        device.addFile("dir/added.txt", "x")
        val sub = checkNotNull(device.find("dir/sub")).id
        movedOutUnsent("dir")
        madeHolding("dir", "m.txt")
        subFolderMade("dir/sub")
        assertTrue(File(mirror, "dir").deleteRecursively(), "precondition: dir was not removed")
        fire(FileObserver.DELETE or SafSyncEngine.IN_ISDIR, "dir/sub")
        fire(FileObserver.DELETE, "dir/m.txt")
        fire(FileObserver.DELETE or SafSyncEngine.IN_ISDIR, "dir")

        nextOpenWatching()

        // The move takes the moved folder's files the device holds unchanged, as removing it would; the removal of the
        // folder made there since takes nothing more.
        assertEquals(listOf("x"), settledOnDevice("dir/added.txt"))
        assertFalse(sub in device.deleteCalls, "the removal of the folder made at the name reached the moved one's")
    }

    @Test
    fun `a folder renamed out of one made at the name of a moved-out folder takes nothing of the moved one`() {
        device.addFile("dir/sub/old.txt", "o")
        watching()
        // Added after the open, so the device keeps the folder it is in.
        device.addFile("dir/sub/added.txt", "x")
        movedOutUnsent("dir")
        madeHolding("dir", "m.txt")
        subFolderMade("dir/sub")
        File(mirror, "dir/sub/n.txt").writeText("n")
        renamedUnsent("dir/sub", "y")

        nextOpenWatching()

        assertEquals(listOf(null, null, "n", "x"), settledOnDevice("y/old.txt", "y/added.txt", "y/n.txt", "dir/sub/added.txt"))
    }

    @Test
    fun `a folder renamed out of one made at the name of a removed folder takes nothing of the removed one`() {
        device.addFile("dir/sub/old.txt", "o")
        watching()
        // Added after the open, so the device keeps the folder it is in.
        device.addFile("dir/sub/added.txt", "x")
        assertTrue(File(mirror, "dir").deleteRecursively(), "precondition: dir was not removed")
        fire(FileObserver.DELETE, "dir/sub/old.txt")
        fire(FileObserver.DELETE or SafSyncEngine.IN_ISDIR, "dir/sub")
        fire(FileObserver.DELETE or SafSyncEngine.IN_ISDIR, "dir")
        madeHolding("dir", "m.txt")
        subFolderMade("dir/sub")
        File(mirror, "dir/sub/n.txt").writeText("n")
        renamedUnsent("dir/sub", "y")

        nextOpenWatching()

        assertEquals(listOf(null, null, "n", "x"), settledOnDevice("y/old.txt", "y/added.txt", "y/n.txt", "dir/sub/added.txt"))
    }

    @Test
    fun `a folder made at the name of one whose rename the opens gave up on takes nothing of it after their holder is renamed`() {
        device.addFile("p/d/a.txt", "A")
        device.addFile("p/d/.git/HEAD", "ref")
        device.onRename = { device.refuseRenames = it == "x" }
        device.refusedCreates = setOf("x")
        watching(holding = false)
        renamedUnsent("p/d", "p/x")
        first.dispatched()
        sentOut()
        nextOpenWatching()
        nextOpenWatching()
        val third = nextOpenWatching(heard = true)
        third.session.holdLiveJobs()
        renamedUnsent("p", "q")
        // Rewritten, so that no file tells where the departed folder went.
        File(mirror, "q/x/a.txt").writeText("rewritten since")
        madeHolding("q/d", "n.txt")
        renamedUnsent("q/d", "q/e")
        device.onRename = null
        device.refuseRenames = false
        device.refusedCreates = emptySet()

        nextOpenWatching()

        // The folder made at the old name takes nothing of the departed one, which keeps what was never mirrored.
        assertEquals(
            listOf("ref", null, "n.txt", "rewritten since"),
            settledOnDevice("q/d/.git/HEAD", "q/e/.git/HEAD", "q/e/n.txt", "q/x/a.txt"),
        )
    }

    @Test
    fun `a removal made in a folder whose refused rename was made from the copy is sent at the next open`() {
        device.addFile("dir/a.txt", "A")
        device.refuseRenames = true
        watching(holding = false)
        renamedUnsent("dir", "moved")
        first.dispatched()
        sentOut()
        device.refuseRenames = false
        madeHolding("dir", "n.txt")
        first.dispatched()
        sentOut()
        assertEquals("n.txt", device.text("dir/n.txt"), "precondition: the new folder was not sent")

        first.session.holdLiveJobs()
        removed("dir/n.txt")
        nextOpenWatching()

        assertEquals(listOf<String?>(null), settledOnDevice("dir/n.txt"))
    }

    @Test
    fun `a folder renamed in one put back after its refused rename is renamed on the device after a death`() {
        device.addFile("dir/sub/s.txt", "s")
        device.onRename = { device.refuseRenames = it == "moved" }
        device.refusedCreates = setOf("moved")
        watching(holding = false)
        renamedUnsent("dir", "moved")
        first.dispatched()
        sentOut()
        renamedUnsent("moved", "dir")
        first.dispatched()
        sentOut()
        first.session.holdLiveJobs()
        deliveries.remove(File(mirror, "dir/sub2").absolutePath)
        renamedUnsent("dir/sub", "dir/sub2")

        nextOpenWatching()

        assertEquals(listOf("s"), settledOnDevice("dir/sub2/s.txt"))
        assertEquals(listOf("sub2"), device.childNames("dir"))
    }

    @Test
    fun `a folder moved out and back, then renamed, keeps what the device holds in it`() {
        device.addFile("repo/a.txt", "A")
        device.addFile("repo/.git/HEAD", "ref")
        val out = File(root, "moved-out")

        queuedTogether {
            assertTrue(File(mirror, "repo").renameTo(out))
            fire(FileObserver.MOVED_FROM or SafSyncEngine.IN_ISDIR, "repo")
            first.dispatched()
            first.closeWindows()
            first.expireVanished(first.session)
            assertTrue(out.renameTo(File(mirror, "repo")))
            fire(FileObserver.MOVED_TO or SafSyncEngine.IN_ISDIR, "repo")
            first.dispatched()
            renamedUnsent("repo", "repo2")
        }

        assertEquals(listOf("A", "ref"), settledOnDevice("repo2/a.txt", "repo2/.git/HEAD"))
        assertEquals(listOf("repo2"), device.childNames(""))
        assertTrue(device.deleteCalls.isEmpty(), "a delete was sent: ${device.deleteCalls}")
    }

    /**
     * Tells the first engine of [meanwhile] while its watcher's thread is behind, then lets that thread handle it, with
     * nothing sent; answers what was on disk before it did.
     */
    private fun heardWhileBehind(meanwhile: () -> Unit): Map<File, ByteArray?> {
        val behind = CountDownLatch(1)
        first.session.dispatchObserverEvent(first.observerQueueCapacity) { behind.await(10, TimeUnit.SECONDS) }
        meanwhile()
        val before = appFiles()
        first.session.holdTaking()
        behind.countDown()
        first.dispatched()
        return before
    }

    @Test
    fun `a folder renamed, another made at its name and renamed too, before the process died, both reach the device`() {
        device.addFile("dir/a.txt", "A")
        device.addFile("dir/.git/HEAD", "ref")
        watching()
        renamedUnsent("dir", "moved")
        madeHolding("dir", "n.txt")
        renamedUnsent("dir", "other")

        nextOpenWatching()

        assertEquals(listOf("A", "ref", "n.txt"), settledOnDevice("moved/a.txt", "moved/.git/HEAD", "other/n.txt"))
        assertEquals(listOf("moved", "other"), device.childNames("").sorted())
        assertTrue(device.deleteCalls.isEmpty(), "a delete was sent: ${device.deleteCalls}")
    }

    @Test
    fun `a folder renamed, another made at its name and removed, before the process died is renamed on the device`() {
        device.addFile("dir/a.txt", "A")
        device.addFile("dir/.git/HEAD", "ref")
        watching()
        renamedUnsent("dir", "moved")
        madeHolding("dir", "n.txt")
        assertTrue(File(mirror, "dir").deleteRecursively())
        fire(FileObserver.DELETE, "dir/n.txt")
        fire(FileObserver.DELETE or SafSyncEngine.IN_ISDIR, "dir")

        nextOpenWatching()

        assertEquals(listOf("A", "ref"), settledOnDevice("moved/a.txt", "moved/.git/HEAD"))
        assertEquals(listOf("moved"), device.childNames(""))
    }

    @Test
    fun `a file made and deleted at a renamed folder's old name before the process died leaves the renamed folder whole`() {
        device.addFile("dir/a.txt", "A")
        watching()
        renamedUnsent("dir", "moved")
        madeHolding("dir", "a.txt")
        assertTrue(File(mirror, "dir/a.txt").delete())
        fire(FileObserver.DELETE, "dir/a.txt")

        nextOpenWatching()

        assertEquals(listOf("A"), settledOnDevice("moved/a.txt"))
        nextOpen()
        assertEquals("A", File(mirror, "moved/a.txt").takeIf { it.isFile }?.readText())
    }

    @Test
    fun `a file deleted in a folder renamed before the process died is deleted on the device at the next open`() {
        device.addFile("dir/a.txt", "A")
        device.addFile("dir/b.txt", "B")
        watching()
        renamedUnsent("dir", "moved")
        deletedUnsent("moved/a.txt")

        nextOpenWatching()

        assertEquals(listOf(null, "B"), settledOnDevice("moved/a.txt", "moved/b.txt"))
        assertFalse(device.exists("dir"))
        nextOpen()
        assertFalse(File(mirror, "moved/a.txt").exists(), "the file deleted came back")
    }

    @Test
    fun `a file deleted unheard in a folder renamed before the process died is deleted on the device at the next open`() {
        device.addFile("dir/a.txt", "A")
        device.addFile("dir/b.txt", "B")
        watching()
        renamedUnsent("dir", "moved")
        assertTrue(File(mirror, "moved/a.txt").delete())

        nextOpenWatching()

        assertEquals(listOf(null, "B"), settledOnDevice("moved/a.txt", "moved/b.txt"))
        nextOpen()
        assertFalse(File(mirror, "moved/a.txt").exists(), "the file deleted came back")
    }

    @Test
    fun `a file removal the device refused, in a folder then renamed on the device, is sent at the next open when the process died before its line followed`() {
        device.addFile("dir/a.txt", "A")
        device.addFile("dir/b.txt", "B")
        watching(holding = false)
        device.refuseDeletes = true
        removed("dir/a.txt")
        first.dispatched()
        sentOut()
        device.refuseDeletes = false
        assertEquals(setOf("dir/a.txt"), pending(), "precondition: the refused removal was not kept")

        // The process dies as the device has the folder renamed, before the line of the removal follows it.
        var disk: Map<File, ByteArray?>? = null
        device.onRename = { disk = appFiles() }
        renamedUnsent("dir", "moved")
        first.dispatched()
        sentOut()
        device.onRename = null
        assertTrue(device.exists("moved/a.txt"), "precondition: the folder was not renamed on the device")
        putBack(checkNotNull(disk))

        nextOpenWatching()

        assertEquals(listOf(null, "B"), settledOnDevice("moved/a.txt", "moved/b.txt"))
        assertFalse(File(mirror, "moved/a.txt").exists(), "the file deleted came back")
    }

    @Test
    fun `a folder deleted unheard between two renames before the process died is deleted on the device at the next open`() {
        device.addFile("dir/a.txt", "A")
        device.addFile("dir/sub/c.txt", "C")
        watching()
        renamedUnsent("dir", "mid")
        assertTrue(File(mirror, "mid/sub").deleteRecursively())
        renamedUnsent("mid", "last")

        nextOpenWatching()

        assertEquals(listOf("A", null), settledOnDevice("last/a.txt", "last/sub/c.txt"))
        nextOpen()
        assertFalse(File(mirror, "last/sub").exists(), "the folder deleted came back")
    }

    @Test
    fun `a folder removed whose identity the next folder made took before the process died is deleted on the device`() {
        device.addFile("dir/a.txt", "A")
        watching()
        assertTrue(File(mirror, "dir/a.txt").delete())
        fire(FileObserver.DELETE, "dir/a.txt")
        removedItsIdentityTaken("dir", "other")

        nextOpenWatching()

        assertTrue(awaitTrue { !device.exists("dir") }, "the device holds ${device.childNames("")}")
        assertFalse(File(mirror, "dir").exists(), "the folder removed was copied back")
    }

    @Test
    fun `a folder renamed and removed whose identity the next folder made took before the process died is deleted on the device`() {
        device.addFile("dir/a.txt", "A")
        watching()
        renamedUnsent("dir", "moved")
        assertTrue(File(mirror, "moved/a.txt").delete())
        fire(FileObserver.DELETE, "moved/a.txt")
        removedItsIdentityTaken("moved", "other")

        nextOpenWatching()

        // The new folder is empty, and an empty folder the device never had is not sent at an open.
        assertTrue(awaitTrue { !device.exists("dir") }, "the device holds ${device.childNames("")}")
        assertEquals(emptyList<String>(), device.childNames(""))
        assertFalse(File(mirror, "dir").exists(), "the folder removed was copied back")
    }

    @Test
    fun `a folder renamed and another made at its name, the first rename alone landed before the process died, loses nothing`() {
        device.addFile("dir/a.txt", "A")
        device.addFile("dir/.git/HEAD", "ref")
        watching(holding = false)
        first.session.holdTaking()
        renamedUnsent("dir", "moved")
        madeHolding("dir", "n.txt")
        renamedUnsent("dir", "other")
        var atDeath: Map<File, ByteArray?>? = null
        var renamed = false
        device.onRename = { renamed = true }
        // The first listing after the rename is a later job's: the rename has landed, and the process dies here.
        device.onListed = {
            if (renamed && atDeath == null) {
                atDeath = appFiles()
                device.offline = true
            }
        }
        first.session.releaseTaking()
        assertTrue(awaitTrue { atDeath != null && first.session.underway().isEmpty() }, "precondition: nothing ran after the first rename")
        first.session.holdTaking()
        device.onRename = null
        device.onListed = null
        device.offline = false
        putBack(checkNotNull(atDeath))

        nextOpenWatching()

        assertTrue(awaitTrue { device.text("other/n.txt") == "n.txt" && !device.exists("dir") }, "${device.childNames("")}")
        assertEquals("ref", device.text("moved/.git/HEAD"))
        assertEquals(listOf("moved", "other"), device.childNames("").sorted())
    }

    @Test
    fun `a folder renamed back and away, its first rename landing before the watcher heard the rest, keeps its history`() {
        device.addFile("dir/a.txt", "A")
        device.addFile("dir/.git/HEAD", "ref")
        watching(holding = false)
        first.session.holdTaking()
        val behind = CountDownLatch(1)
        val caughtUp = CountDownLatch(1)
        val rest = CountDownLatch(1)
        first.session.dispatchObserverEvent(first.observerQueueCapacity) { behind.await(10, TimeUnit.SECONDS) }
        movedTelling(::fire, "dir", "x")
        // The watcher stops once it has queued that rename, with the two after it heard and written down.
        first.session.dispatchObserverEvent(first.observerQueueCapacity) { caughtUp.countDown(); rest.await(10, TimeUnit.SECONDS) }
        movedTelling(::fire, "x", "dir")
        movedTelling(::fire, "dir", "y")
        rewritten("y/a.txt")
        behind.countDown()
        assertTrue(caughtUp.await(5, TimeUnit.SECONDS), "precondition: the first rename was never handled")
        first.session.releaseTaking()
        assertTrue(awaitTrue { device.exists("x") && first.session.underway().isEmpty() }, "precondition: the first rename never landed")
        val atDeath = appFiles()
        first.session.holdTaking()
        rest.countDown()
        first.dispatched()
        putBack(atDeath)

        nextOpenWatching()

        assertEquals(listOf("rewritten y/a.txt", "ref"), settledOnDevice("y/a.txt", "y/.git/HEAD"))
        assertEquals(listOf("y"), device.childNames(""))
    }

    @Test
    fun `a name another folder took and left while the watcher's thread was behind keeps the first rename`() {
        device.addFile("dir/a.txt", "A")
        device.addFile("dir/.git/HEAD", "ref")
        watching()

        putBack(
            heardWhileBehind {
                movedTelling(::fire, "dir", "moved")
                assertTrue(File(mirror, "dir").mkdir())
                fire(FileObserver.CREATE or SafSyncEngine.IN_ISDIR, "dir")
                movedTelling(::fire, "dir", "other")
                rewritten("moved/a.txt")
            },
        )
        nextOpenWatching()

        assertTrue(awaitTrue { device.text("moved/a.txt") == "rewritten moved/a.txt" && !device.exists("dir") }, "${device.childNames("")}")
        assertEquals("ref", device.text("moved/.git/HEAD"))
    }

    @Test
    fun `a folder renamed twice before the watcher's thread heard either, every file then rewritten, reaches the device`() {
        device.addFile("dir/a.txt", "A")
        device.addFile("dir/.git/HEAD", "ref")
        watching()

        putBack(
            heardWhileBehind {
                assertTrue(File(mirror, "dir").renameTo(File(mirror, "mid")))
                assertTrue(File(mirror, "mid").renameTo(File(mirror, "last")))
                for ((event, name) in listOf(FileObserver.MOVED_FROM to "dir", FileObserver.MOVED_TO to "mid", FileObserver.MOVED_FROM to "mid", FileObserver.MOVED_TO to "last")) {
                    fire(event or SafSyncEngine.IN_ISDIR, name)
                }
                rewritten("last/a.txt")
            },
        )
        nextOpenWatching()

        assertEquals(listOf("rewritten last/a.txt", "ref"), settledOnDevice("last/a.txt", "last/.git/HEAD"))
        assertEquals(listOf("last"), device.childNames(""))
    }

    @Test
    fun `a folder renamed, another made at its name and removed while the watcher's thread was behind, is renamed on the device`() {
        device.addFile("dir/a.txt", "A")
        device.addFile("dir/.git/HEAD", "ref")
        watching()

        putBack(
            heardWhileBehind {
                movedTelling(::fire, "dir", "moved")
                assertTrue(File(mirror, "dir").mkdir())
                fire(FileObserver.CREATE or SafSyncEngine.IN_ISDIR, "dir")
                assertTrue(File(mirror, "dir").delete())
                fire(FileObserver.DELETE or SafSyncEngine.IN_ISDIR, "dir")
                rewritten("moved/a.txt")
            },
        )
        nextOpenWatching()

        assertEquals(listOf("rewritten moved/a.txt", "ref"), settledOnDevice("moved/a.txt", "moved/.git/HEAD"))
        assertEquals(listOf("moved"), device.childNames(""))
    }

    @Test
    fun `a folder renamed inside a renamed one while the watcher's thread was behind, its files rewritten, reaches the device`() {
        device.addFile("a/sub/c.txt", "C")
        device.addFile("a/sub/.git/HEAD", "ref")
        watching()

        putBack(
            heardWhileBehind {
                movedTelling(::fire, "a", "b")
                // The watch of the renamed folder tells what is in it by the path it was placed at.
                assertTrue(File(mirror, "b/sub").renameTo(File(mirror, "b/sub2")))
                fire(FileObserver.MOVED_FROM or SafSyncEngine.IN_ISDIR, "a/sub")
                fire(FileObserver.MOVED_TO or SafSyncEngine.IN_ISDIR, "a/sub2")
                rewritten("b/sub2/c.txt")
            },
        )
        nextOpenWatching()

        assertEquals(listOf("rewritten b/sub2/c.txt", "ref"), settledOnDevice("b/sub2/c.txt", "b/sub2/.git/HEAD"))
        assertEquals(listOf("sub2"), device.childNames("b"))
    }

    @Test
    fun `a folder renamed two levels inside a renamed one while the watcher's thread was behind reaches the device`() {
        device.addFile("a/x/sub/c.txt", "C")
        device.addFile("a/x/sub/.git/HEAD", "ref")
        watching()

        putBack(
            heardWhileBehind {
                movedTelling(::fire, "a", "b")
                // A watch placed in the renamed folder tells what is in it by the path it was placed at.
                assertTrue(File(mirror, "b/x/sub").renameTo(File(mirror, "b/x/sub2")))
                fire(FileObserver.MOVED_FROM or SafSyncEngine.IN_ISDIR, "a/x/sub")
                fire(FileObserver.MOVED_TO or SafSyncEngine.IN_ISDIR, "a/x/sub2")
                rewritten("b/x/sub2/c.txt")
            },
        )
        nextOpenWatching()

        assertEquals(listOf("rewritten b/x/sub2/c.txt", "ref"), settledOnDevice("b/x/sub2/c.txt", "b/x/sub2/.git/HEAD"))
        assertEquals(listOf("sub2"), device.childNames("b/x"))
    }

    @Test
    fun `a folder in one moved to a name another had left, renamed while the watcher's thread was behind, is renamed`() {
        device.addFile("a/k.txt", "K")
        device.addFile("b/x/f.txt", "F")
        device.addFile("b/x/.git/HEAD", "ref")
        watching(holding = false)
        madeHolding("a/x", "n.txt")
        assertTrue(awaitTrue { device.text("a/x/n.txt") == "n.txt" && first.session.underway().isEmpty() })
        // Moved out of the folder, and removed on the device by another app, so that its name is free there and nothing
        // of its departure is left to send.
        assertTrue(File(mirror, "a").renameTo(File(mirror.parentFile, "gone")))
        fire(FileObserver.MOVED_FROM or SafSyncEngine.IN_ISDIR, "a")
        device.removeElsewhere("a")
        first.dispatched()
        first.closeWindows()
        first.expireVanished(first.session)
        assertTrue(awaitTrue { pending().isEmpty() && first.session.underway().isEmpty() }, "precondition: ${first.pendingRemovals()}")
        val before = deliveries.getValue(File(mirror, "a").absolutePath)
        movedTelling(::fire, "b", "a")
        assertTrue(
            awaitTrue { device.text("a/x/.git/HEAD") == "ref" && !device.exists("b") && first.session.underway().isEmpty() },
            "precondition: b never reached the device as a: ${device.childNames("")}",
        )
        assertTrue(awaitTrue { deliveries[File(mirror, "a").absolutePath] !== before }, "precondition: a was not watched anew")

        putBack(
            heardWhileBehind {
                movedTelling(::fire, "a/x", "a/y")
                rewritten("a/y/f.txt")
            },
        )
        nextOpenWatching()

        assertEquals(listOf("rewritten a/y/f.txt", "ref"), settledOnDevice("a/y/f.txt", "a/y/.git/HEAD"))
        assertEquals(listOf("y"), device.childNames("a"))
    }

    @Test
    fun `a folder in one moved to a name another had left, that departure still unsent, is renamed after the process died`() {
        device.addFile("a/k.txt", "K")
        device.addFile("b/x/f.txt", "F")
        device.addFile("b/x/.git/HEAD", "ref")
        watching(holding = false)
        // Moved out of the folder, and removed on the device by another app while its departure waits to be sent.
        assertTrue(File(mirror, "a").renameTo(File(mirror.parentFile, "gone")))
        fire(FileObserver.MOVED_FROM or SafSyncEngine.IN_ISDIR, "a")
        device.removeElsewhere("a")
        movedTelling(::fire, "b", "a")
        assertTrue(
            awaitTrue { device.text("a/x/.git/HEAD") == "ref" && !device.exists("b") && first.session.underway().isEmpty() },
            "precondition: b never reached the device as a: ${device.childNames("")}",
        )
        first.dispatched()

        putBack(
            heardWhileBehind {
                movedTelling(::fire, "a/x", "a/y")
                rewritten("a/y/f.txt")
            },
        )
        nextOpenWatching()

        assertEquals(listOf("rewritten a/y/f.txt", "ref"), settledOnDevice("a/y/f.txt", "a/y/.git/HEAD"))
        assertEquals(listOf("y"), device.childNames("a"))
        assertTrue(device.deleteCalls.isEmpty(), "a delete was sent: ${device.deleteCalls}")
    }

    @Test
    fun `a folder in one made at a name another had left, that departure still unsent, is renamed after the process died`() {
        device.addFile("a/k.txt", "K")
        watching(holding = false)
        assertTrue(File(mirror, "a").renameTo(File(mirror.parentFile, "gone")))
        fire(FileObserver.MOVED_FROM or SafSyncEngine.IN_ISDIR, "a")
        device.removeElsewhere("a")
        madeHolding("a", "n.txt")
        madeHolding("a/x", "f.txt")
        assertTrue(awaitTrue { device.exists("a/x/f.txt") && first.session.underway().isEmpty() }, "precondition: a/x never reached the device")
        device.addFile("a/x/.git/HEAD", "ref")

        putBack(
            heardWhileBehind {
                movedTelling(::fire, "a/x", "a/y")
                rewritten("a/y/f.txt")
            },
        )
        nextOpenWatching()

        assertEquals(listOf("rewritten a/y/f.txt", "ref"), settledOnDevice("a/y/f.txt", "a/y/.git/HEAD"))
        assertEquals(listOf("n.txt", "y"), device.childNames("a"))
        assertTrue(device.deleteCalls.isEmpty(), "a delete was sent: ${device.deleteCalls}")
    }

    @Test
    fun `a folder renamed inside a renamed one while the watcher's thread was behind is renamed on the device in the session`() {
        device.addFile("a/sub/c.txt", "C")
        device.addFile("a/sub/.git/HEAD", "ref")
        watching(holding = false)

        heardWhileBehind {
            movedTelling(::fire, "a", "b")
            // The watch of the renamed folder tells what is in it by the path it was placed at.
            assertTrue(File(mirror, "b/sub").renameTo(File(mirror, "b/sub2")))
            fire(FileObserver.MOVED_FROM or SafSyncEngine.IN_ISDIR, "a/sub")
            fire(FileObserver.MOVED_TO or SafSyncEngine.IN_ISDIR, "a/sub2")
            rewritten("b/sub2/c.txt")
        }
        first.session.releaseTaking()

        assertTrue(
            awaitTrue { first.session.underway().isEmpty() && pending().isEmpty() },
            "a removal was left in the journal: ${first.pendingRemovals()}",
        )
        assertEquals(listOf("sub2"), device.childNames("b"))
        assertEquals("ref", device.text("b/sub2/.git/HEAD"))
    }

    @Test
    fun `a folder moved into one renamed before the watcher's thread heard either, its files rewritten, reaches the device`() {
        device.addFile("a/k.txt", "K")
        device.addFile("dir/x.txt", "X")
        device.addFile("dir/.git/HEAD", "ref")
        watching()

        putBack(
            heardWhileBehind {
                assertTrue(File(mirror, "dir").renameTo(File(mirror, "a/mid")))
                assertTrue(File(mirror, "a").renameTo(File(mirror, "b")))
                for ((event, name) in listOf(FileObserver.MOVED_FROM to "dir", FileObserver.MOVED_TO to "a/mid", FileObserver.MOVED_FROM to "a", FileObserver.MOVED_TO to "b")) {
                    fire(event or SafSyncEngine.IN_ISDIR, name)
                }
                rewritten("b/mid/x.txt")
            },
        )
        nextOpenWatching()

        assertEquals(listOf("rewritten b/mid/x.txt", "ref", "K"), settledOnDevice("b/mid/x.txt", "b/mid/.git/HEAD", "b/k.txt"))
        assertEquals(listOf("b"), device.childNames(""))
        assertEquals(listOf("k.txt", "mid"), device.childNames("b").sorted())
    }

    @Test
    fun `a folder renamed, one in it renamed, and it renamed again, before the watcher's thread heard any, reaches the device`() {
        device.addFile("a/sub/c.txt", "C")
        device.addFile("a/sub/.git/HEAD", "ref")
        watching()

        putBack(
            heardWhileBehind {
                assertTrue(File(mirror, "a").renameTo(File(mirror, "b")))
                assertTrue(File(mirror, "b/sub").renameTo(File(mirror, "b/sub2")))
                assertTrue(File(mirror, "b").renameTo(File(mirror, "c")))
                for ((event, name) in listOf(
                    FileObserver.MOVED_FROM to "a", FileObserver.MOVED_TO to "b", FileObserver.MOVED_FROM to "a/sub",
                    FileObserver.MOVED_TO to "a/sub2", FileObserver.MOVED_FROM to "b", FileObserver.MOVED_TO to "c",
                )) {
                    fire(event or SafSyncEngine.IN_ISDIR, name)
                }
                rewritten("c/sub2/c.txt")
            },
        )
        nextOpenWatching()

        assertEquals(listOf("rewritten c/sub2/c.txt", "ref"), settledOnDevice("c/sub2/c.txt", "c/sub2/.git/HEAD"))
        assertEquals(listOf("c"), device.childNames(""))
        assertEquals(listOf("sub2"), device.childNames("c"))
    }

    @Test
    fun `a folder renamed and removed before the watcher's thread heard either, its number taken since, is removed on the device`() {
        device.addFile("dir/a.txt", "A")
        watching()

        putBack(
            heardWhileBehind {
                // The folder made since takes the number of the one removed, which here it is.
                assertTrue(File(mirror, "dir/a.txt").delete())
                assertTrue(File(mirror, "dir").renameTo(File(mirror, "next")))
                File(mirror, "next/b.txt").writeText("B")
                fire(FileObserver.MOVED_FROM or SafSyncEngine.IN_ISDIR, "dir")
                fire(FileObserver.MOVED_TO or SafSyncEngine.IN_ISDIR, "mid")
                fire(FileObserver.DELETE, "dir/a.txt")
                fire(FileObserver.DELETE or SafSyncEngine.IN_ISDIR, "mid")
                fire(FileObserver.CREATE or SafSyncEngine.IN_ISDIR, "next")
            },
        )
        nextOpenWatching()

        assertTrue(
            awaitTrue { device.childNames("") == listOf("next") && device.text("next/b.txt") == "B" },
            "${device.childNames("")}",
        )
        assertTrue(awaitTrue { pending().isEmpty() }, "a removal was left in the journal: ${first.pendingRemovals()}")
    }

    @Test
    fun `a folder made at a name anew while events were lost, renamed while the watcher's thread was behind, is renamed`() {
        watching(holding = false)
        madeHolding("n", "f.txt")
        assertTrue(awaitTrue { device.exists("n/f.txt") && first.session.underway().isEmpty() }, "precondition: n never reached the device")
        // Lost with the events: n removed, and another folder made at its name.
        assertTrue(File(mirror, "n").renameTo(File(mirror.parentFile, "gone")))
        assertTrue(File(mirror, "n").mkdir())
        File(mirror, "n/g.txt").writeText("G")
        val made = deliveries.getValue(File(mirror, "n").absolutePath)
        deliveries.getValue(mirror.absolutePath)(SafSyncEngine.IN_Q_OVERFLOW, null)
        assertTrue(
            awaitTrue { deliveries[File(mirror, "n").absolutePath] !== made && device.exists("n/g.txt") && first.session.underway().isEmpty() },
            "precondition: the rescan never sent the folder made anew: ${device.childNames("n")}",
        )
        device.addFile("n/.git/HEAD", "ref")

        putBack(
            heardWhileBehind {
                movedTelling(::fire, "n", "moved")
                rewritten("moved/g.txt")
            },
        )
        nextOpenWatching()

        assertEquals(listOf("rewritten moved/g.txt", "ref"), settledOnDevice("moved/g.txt", "moved/.git/HEAD"))
        assertEquals(listOf("moved"), device.childNames(""))
    }

    @Test
    fun `a folder renamed, one in it renamed, and it renamed again, before the watcher's thread heard any, is renamed in the session`() {
        device.addFile("a/sub/c.txt", "C")
        device.addFile("a/sub/.git/HEAD", "ref")
        watching(holding = false)

        heardWhileBehind {
            assertTrue(File(mirror, "a").renameTo(File(mirror, "b")))
            assertTrue(File(mirror, "b/sub").renameTo(File(mirror, "b/sub2")))
            assertTrue(File(mirror, "b").renameTo(File(mirror, "c")))
            for ((event, name) in listOf(
                FileObserver.MOVED_FROM to "a", FileObserver.MOVED_TO to "b", FileObserver.MOVED_FROM to "a/sub",
                FileObserver.MOVED_TO to "a/sub2", FileObserver.MOVED_FROM to "b", FileObserver.MOVED_TO to "c",
            )) {
                fire(event or SafSyncEngine.IN_ISDIR, name)
            }
        }
        first.session.releaseTaking()

        assertTrue(
            awaitTrue { first.session.underway().isEmpty() && device.text("c/sub2/.git/HEAD") == "ref" },
            "${device.childNames("")}",
        )
        // The departures the watcher's thread heard under names no longer there close their windows.
        first.dispatched()
        first.closeWindows()
        first.expireVanished(first.session)
        assertTrue(
            awaitTrue { first.session.underway().isEmpty() && pending().isEmpty() },
            "a removal was left in the journal: ${first.pendingRemovals()}",
        )
        assertTrue(device.deleteCalls.isEmpty(), "a delete was sent: ${device.deleteCalls}")
        assertEquals(listOf("c"), device.childNames(""))
        assertEquals(listOf("sub2"), device.childNames("c"))
    }

    @Test
    fun `a folder renamed, one in it renamed, and it renamed again, each heard at once, before the process died, reaches the device`() {
        device.addFile("a/sub/c.txt", "C")
        device.addFile("a/sub/.git/HEAD", "ref")
        watching()

        renamedUnsent("a", "b")
        renamedUnsent("b/sub", "b/sub2")
        renamedUnsent("b", "c")
        nextOpenWatching()

        assertEquals(listOf("C", "ref"), settledOnDevice("c/sub2/c.txt", "c/sub2/.git/HEAD"))
        assertEquals(listOf("c"), device.childNames(""))
        assertEquals(listOf("sub2"), device.childNames("c"))
    }

    @Test
    fun `a folder renamed onto an empty one before the process died takes its place on the device`() {
        device.addFile("repo/a.txt", "A")
        device.addFile("repo/.git/HEAD", "ref")
        device.addDir("empty")
        watching()

        renamedUnsent("repo", "empty")
        // Changed since, so no file the record names can prove the rename: only that it was heard.
        rewritten("empty/a.txt")
        nextOpenWatching()

        assertEquals(listOf("rewritten empty/a.txt", "ref"), settledOnDevice("empty/a.txt", "empty/.git/HEAD"))
        assertEquals(listOf("empty"), device.childNames(""))
    }

    /** `rm -r dist; mv dist.new dist`, none of it sent when the process ended, [meanwhile] on the device before the next open. */
    private fun removedAndRenamedOverUnsent(file: String, meanwhile: () -> Unit = {}) {
        watching()
        removed("dist/$file")
        assertTrue(File(mirror, "dist").delete())
        fire(FileObserver.DELETE or SafSyncEngine.IN_ISDIR, "dist")
        renamedUnsent("dist.new", "dist")
        meanwhile()
        nextOpenWatching()
    }

    /** `rm dist; mv dist.new dist` where `dist` was a file, none of it sent, [meanwhile] on the device before the next open. */
    private fun fileRemovedAndRenamedOverUnsent(meanwhile: () -> Unit = {}): SafSyncEngine {
        device.addFile("dist", "built")
        device.addFile("dist.new/a.txt", "new")
        device.addFile("dist.new/.git/HEAD", "ref")
        watching()
        deletedUnsent("dist")
        renamedUnsent("dist.new", "dist")
        meanwhile()
        return nextOpenWatching()
    }

    @Test
    fun `a folder renamed onto a file removed just before the process died takes its place on the device`() {
        val engine = fileRemovedAndRenamedOverUnsent()

        assertTookItsPlace()
        assertEquals(listOf(".git", "a.txt"), device.childNames("dist"))
        assertEquals(listOf("dist"), mirror.list().orEmpty().sorted())
        // The removal of the file, replayed after the folder stood there, took nothing from its watch.
        assertTrue(File(mirror, "dist") in engine.watchers.keys, "the folder renamed there is no longer watched")
    }

    @Test
    fun `a file another app changed since its removal stays where a folder was renamed onto its name`() {
        fileRemovedAndRenamedOverUnsent { changedSince("dist") }

        assertEquals("changed elsewhere", device.text("dist"), "the file another app changed was removed")
        assertEquals("ref", device.text("dist.new/.git/HEAD"), "the history was lost")
        assertEquals("new", device.text("dist.new/a.txt"))
        assertKeptCopyBeside("dist")
        assertEquals(emptySet<String>(), pending())
    }

    /** Dated before the removal, a change shows in the bytes alone, which the delete reads before it takes anything. */
    @Test
    fun `a file another app changed, dated before its removal, stays where a folder was renamed onto its name`() {
        fileRemovedAndRenamedOverUnsent { device.editElsewhere("dist", "changed elsewhere") }

        assertEquals("changed elsewhere", device.text("dist"), "the file another app changed was removed")
        assertEquals("ref", device.text("dist.new/.git/HEAD"), "the history was lost")
        assertTrue("dist" in kept, "the person was not told the device kept the file: $kept")
        assertTrue(File(mirror, "dist/a.txt").isFile, "the folder renamed there was not left")

        nextOpenWatching()

        assertEquals("changed elsewhere", device.text("dist"), "a later open removed the file")
        assertEquals("ref", device.text("dist.new/.git/HEAD"), "a later open lost the history")
        assertKeptCopyBeside("dist")
        assertEquals(emptySet<String>(), pending())
    }

    /** Another app edits [path] on the device after what was done here, as the document's time then says. */
    private fun changedSince(path: String) {
        device.editElsewhere(path, "changed elsewhere")
        checkNotNull(device.find(path)).lastModified = System.currentTimeMillis() + 60_000
    }

    /** What stood at [name] in the mirror is kept beside it, and the person is told. */
    private fun assertKeptCopyBeside(name: String) {
        assertTrue(
            mirror.list().orEmpty().any { it.startsWith("$name.local-") },
            "what was made at $name was not kept: ${mirror.list()?.toList()}",
        )
        assertTrue(localCopies.isNotEmpty(), "the person was not told of the copy kept")
    }

    /** `rm out; mkdir out` and a file in it, where `out` was a file, heard and queued, none of it sent. */
    private fun fileReplacedByFolderUnsent(meanwhile: () -> Unit = {}) {
        device.addFile("out", "built")
        watching()
        deletedUnsent("out")
        assertTrue(File(mirror, "out").mkdir())
        File(mirror, "out/n.txt").writeText("N")
        fire(FileObserver.CREATE or SafSyncEngine.IN_ISDIR, "out")
        meanwhile()
        nextOpenWatching()
    }

    @Test
    fun `a file replaced by a folder before the process died is replaced on the device`() {
        fileReplacedByFolderUnsent()

        assertEquals(listOf("N"), settledOnDevice("out/n.txt"))
        assertEquals(1, device.count("out"))
        assertEquals(listOf("out"), mirror.list().orEmpty().sorted())
        assertEquals(emptyList<String>(), localCopies)
        noNotices()
    }

    /**
     * The device holds the file at `out` until the replay deletes it, and the replay sends the folder after that. A file
     * of the folder sent by the open ahead of the delete is created inside the document that is a file there, which a
     * provider may refuse, and sent again once the folder is made.
     */
    @Test
    fun `a file in a folder made at the name of a file removed before the process died is sent once, after the removal`() {
        fileReplacedByFolderUnsent()

        assertEquals(listOf("N"), settledOnDevice("out/n.txt"))
        assertEquals(1, device.createCalls.count { it.second == "n.txt" }, "the file was created more than once: ${device.createCalls}")
        assertEquals(1, device.writeCalls.size, "the file was written more than once: ${device.writeCalls}")
    }

    @Test
    fun `a file another app changed since its removal stays where a folder was made at its name`() {
        fileReplacedByFolderUnsent { changedSince("out") }

        assertEquals(listOf("changed elsewhere"), settledOnDevice("out"))
        assertKeptCopyBeside("out")
        assertEquals(emptySet<String>(), pending())
    }

    /** Dated before the removal, a change shows in the bytes alone, which the delete reads before it takes anything. */
    @Test
    fun `a file another app changed, dated before its removal, stays where a folder was made at its name`() {
        fileReplacedByFolderUnsent { device.editElsewhere("out", "changed elsewhere") }

        assertEquals(listOf("changed elsewhere"), settledOnDevice("out"))
        assertTrue("out" in kept, "the person was not told the device kept the file: $kept")
        assertEquals("N", File(mirror, "out/n.txt").readText(), "what was made there was lost")

        nextOpenWatching()

        assertEquals(listOf("changed elsewhere"), settledOnDevice("out"))
        assertKeptCopyBeside("out")
        assertTrue(mirror.walkTopDown().any { it.isFile && it.readText() == "N" }, "what was made there was lost")
        assertEquals(emptySet<String>(), pending())
    }

    /** `rm -r out; echo > out`, where `out` was a folder, heard and queued, none of it sent. */
    private fun folderReplacedByFileUnsent(meanwhile: () -> Unit = {}) {
        device.addFile("out/a.txt", "A")
        watching()
        deletedUnsent("out/a.txt")
        assertTrue(File(mirror, "out").delete())
        fire(FileObserver.DELETE or SafSyncEngine.IN_ISDIR, "out")
        assertTrue(awaitTrue { first.session.underway().any { it.type == SyncType.DELETE && it.localPath == File(mirror, "out").path } })
        File(mirror, "out").writeText("F")
        fire(FileObserver.CREATE, "out")
        meanwhile()
        nextOpenWatching()
    }

    @Test
    fun `a folder replaced by a file before the process died is replaced on the device`() {
        folderReplacedByFileUnsent()

        assertEquals(listOf("F"), settledOnDevice("out"))
        assertEquals(1, device.count("out"))
        assertEquals(listOf("out"), mirror.list().orEmpty().sorted())
        assertEquals(emptyList<String>(), localCopies)
        noNotices()
    }

    /** What another app added to the folder keeps it, and the file made at its name is kept beside it. */
    @Test
    fun `a folder another app added to stays where a file was made at its name before the process died`() {
        folderReplacedByFileUnsent { device.addFile("out/theirs.txt", "another app's") }

        assertEquals(listOf("another app's"), settledOnDevice("out/theirs.txt"))
        assertEquals(emptySet<String>(), pending())
        assertTrue(
            mirror.walkTopDown().any { it.isFile && it.readText() == "F" },
            "the file made there was lost: ${mirror.walkTopDown().toList()}",
        )
        assertTrue(kept.isNotEmpty() || localCopies.isNotEmpty(), "the person was not told")
    }

    /** `rm out; mkdir out` and a file in it, each event heard, as [tell] tells them. */
    private fun fileReplacedByFolder(tell: (Int, String) -> Unit) {
        assertTrue(File(mirror, "out").delete(), "precondition: out was not removed")
        tell(FileObserver.DELETE, "out")
        assertTrue(File(mirror, "out").mkdir())
        File(mirror, "out/n.txt").writeText("N")
        tell(FileObserver.CREATE or SafSyncEngine.IN_ISDIR, "out")
    }

    /** `rm -r out; echo > out`, each event heard, as [tell] tells them. */
    private fun folderReplacedByFile(tell: (Int, String) -> Unit) {
        assertTrue(File(mirror, "out/a.txt").delete(), "precondition: out/a.txt was not removed")
        tell(FileObserver.DELETE, "out/a.txt")
        assertTrue(File(mirror, "out").delete())
        tell(FileObserver.DELETE or SafSyncEngine.IN_ISDIR, "out")
        File(mirror, "out").writeText("F")
        tell(FileObserver.CREATE, "out")
    }

    /** [fileReplacedByFolder], and then the name goes to a file and back to a folder: `rm out; echo > out; rm out; mkdir out`. */
    private fun fileFlapped(tell: (Int, String) -> Unit) {
        fileReplacedByFolder(tell)
        val out = File(mirror, "out")
        assertTrue(out.deleteRecursively())
        tell(FileObserver.DELETE or SafSyncEngine.IN_ISDIR, "out")
        out.writeText("F")
        tell(FileObserver.CREATE, "out")
        assertTrue(out.delete())
        tell(FileObserver.DELETE, "out")
        assertTrue(out.mkdir())
        File(out, "n.txt").writeText("N")
        tell(FileObserver.CREATE or SafSyncEngine.IN_ISDIR, "out")
    }

    /** [folderReplacedByFile], and then the name goes to a folder and back to a file: `rm out; mkdir out; rmdir out; echo > out`. */
    private fun folderFlapped(tell: (Int, String) -> Unit) {
        folderReplacedByFile(tell)
        val out = File(mirror, "out")
        assertTrue(out.delete())
        tell(FileObserver.DELETE, "out")
        assertTrue(out.mkdir())
        tell(FileObserver.CREATE or SafSyncEngine.IN_ISDIR, "out")
        assertTrue(out.delete())
        tell(FileObserver.DELETE or SafSyncEngine.IN_ISDIR, "out")
        out.writeText("F")
        tell(FileObserver.CREATE, "out")
    }

    private fun replacedWhileOpening(late: Boolean, folder: Boolean, flapping: Boolean = false) {
        device.addFile(if (folder) "out/a.txt" else "out", "A")
        runBlocking { first.initialSync(device.treeUri, mirror) { _, _ -> } }
        val keptInApp = mutableListOf<String>()

        settle(nextOpenChanged(late, keptInApp) {
            when {
                folder && flapping -> folderFlapped(it)
                folder -> folderReplacedByFile(it)
                flapping -> fileFlapped(it)
                else -> fileReplacedByFolder(it)
            }
        })

        assertEquals(if (folder) "F" else "N", device.text(if (folder) "out" else "out/n.txt"))
        assertEquals(1, device.count("out"))
        assertEquals(listOf("out"), mirror.list().orEmpty().sorted())
        assertEquals(emptyList<String>(), keptInApp)
        assertEquals(emptyList<String>(), localCopies)
        assertEquals(emptySet<String>(), pending()) {
            "a line was left in the journal: ${synchronized(SafSyncEngine.deleteJournalLock) { first.readDeleteJournal() }}"
        }
        noNotices()
    }

    @Test
    fun `a file replaced by a folder as a folder opened is replaced on the device`() =
        replacedWhileOpening(late = false, folder = false)

    @Test
    fun `a file replaced by a folder late as a folder opened is replaced on the device`() =
        replacedWhileOpening(late = true, folder = false)

    @Test
    fun `a folder replaced by a file as a folder opened is replaced on the device`() =
        replacedWhileOpening(late = false, folder = true)

    @Test
    fun `a folder replaced by a file late as a folder opened is replaced on the device`() =
        replacedWhileOpening(late = true, folder = true)

    /**
     * `rm out; tar xpf out.tar`, where `out` was a file only the app holds, or `rm -r out; cp -p old out`, where it was a
     * folder, as a folder the device lists as empty opens. What the person made is dated before the record, which an open
     * that finds nothing on the device leaves inside the app, but not under a name where a removal goes first: the replay
     * sends it after the removal.
     */
    private fun oldCopyMadeAtARemovedName(folder: Boolean) {
        watching()
        val out = File(mirror, "out")
        if (folder) {
            assertTrue(out.mkdir())
            File(out, "a.txt").writeText("A")
        } else {
            out.writeText("A")
        }
        val recordedAt = File(mirror.path + SafSyncEngine.SYNCED_RECORD_SUFFIX).lastModified()
        val made = if (folder) "out" else "out/n.txt"
        val keptInApp = mutableListOf<String>()

        settle(nextOpenChanged(keptInApp = keptInApp) { tell ->
            if (folder) folderReplacedByFile(tell) else fileReplacedByFolder(tell)
            assertTrue(File(mirror, made).setLastModified(recordedAt - 60_000))
        })

        assertEquals(listOf(if (folder) "F" else "N"), settledOnDevice(made), "what was made there did not reach the device")
        assertEquals(emptyList<String>(), keptInApp, "what was made there was told of as staying inside the app")
        noNotices()
    }

    @Test
    fun `a file dated before the record in a folder made at a removed file's name over an empty listing is sent, not kept inside the app`() =
        oldCopyMadeAtARemovedName(folder = false)

    @Test
    fun `a file dated before the record made at a removed folder's name over an empty listing is sent, not kept inside the app`() =
        oldCopyMadeAtARemovedName(folder = true)

    /** `rm out; echo > out`, or `rm -r out; mkdir out`, as a folder opened, each event heard: the name holds its kind again. */
    private fun madeAgainWhileOpening(late: Boolean, folder: Boolean) {
        device.addFile(if (folder) "out/a.txt" else "out", "A")
        runBlocking { first.initialSync(device.treeUri, mirror) { _, _ -> } }
        val keptInApp = mutableListOf<String>()

        settle(nextOpenChanged(late, keptInApp) { tell ->
            val out = File(mirror, "out")
            if (folder) {
                assertTrue(out.deleteRecursively())
                tell(FileObserver.DELETE, "out/a.txt")
                tell(FileObserver.DELETE or SafSyncEngine.IN_ISDIR, "out")
                assertTrue(out.mkdir())
                File(out, "n.txt").writeText("N")
                tell(FileObserver.CREATE or SafSyncEngine.IN_ISDIR, "out")
            } else {
                assertTrue(out.delete())
                tell(FileObserver.DELETE, "out")
                out.writeText("new")
                tell(FileObserver.CREATE, "out")
            }
        })

        assertEquals(if (folder) "N" else "new", device.text(if (folder) "out/n.txt" else "out"))
        assertEquals(1, device.count("out"))
        assertEquals(emptyList<String>(), keptInApp)
        assertEquals(emptyList<String>(), localCopies)
        assertEquals(emptySet<String>(), pending()) {
            "a line was left in the journal: ${synchronized(SafSyncEngine.deleteJournalLock) { first.readDeleteJournal() }}"
        }
        noNotices()
    }

    @Test
    fun `a file removed and made again as a folder opened leaves no removal pending`() =
        madeAgainWhileOpening(late = false, folder = false)

    @Test
    fun `a file removed and made again late as a folder opened leaves no removal pending`() =
        madeAgainWhileOpening(late = true, folder = false)

    @Test
    fun `a folder removed and made again as a folder opened leaves no removal pending`() =
        madeAgainWhileOpening(late = false, folder = true)

    @Test
    fun `a folder removed and made again late as a folder opened leaves no removal pending`() =
        madeAgainWhileOpening(late = true, folder = true)

    @Test
    fun `a file replaced by a folder, a file and a folder again as a folder opened is replaced on the device`() =
        replacedWhileOpening(late = false, folder = false, flapping = true)

    @Test
    fun `a file replaced by a folder, a file and a folder again late as a folder opened is replaced on the device`() =
        replacedWhileOpening(late = true, folder = false, flapping = true)

    @Test
    fun `a folder replaced by a file, a folder and a file again as a folder opened is replaced on the device`() =
        replacedWhileOpening(late = false, folder = true, flapping = true)

    @Test
    fun `a folder replaced by a file, a folder and a file again late as a folder opened is replaced on the device`() =
        replacedWhileOpening(late = true, folder = true, flapping = true)

    /** `rm out; mkdir out; rmdir out; echo new > out`, each event heard, as [tell] tells them: the name holds a file again. */
    private fun fileMadeAgainThroughFolder(tell: (Int, String) -> Unit) {
        val out = File(mirror, "out")
        assertTrue(out.delete(), "precondition: out was not removed")
        tell(FileObserver.DELETE, "out")
        assertTrue(out.mkdir())
        tell(FileObserver.CREATE or SafSyncEngine.IN_ISDIR, "out")
        assertTrue(out.delete())
        tell(FileObserver.DELETE or SafSyncEngine.IN_ISDIR, "out")
        out.writeText("new")
        tell(FileObserver.CREATE, "out")
    }

    /** The name holds a file on both sides, so what another app wrote there stays and the editor's file is kept beside it. */
    @Test
    fun `a file another app changed stays under its name where a file was made again through a folder as a folder opened`() {
        device.addFile("out", "A")
        runBlocking { first.initialSync(device.treeUri, mirror) { _, _ -> } }
        changedSince("out")

        settle(nextOpenChanged { fileMadeAgainThroughFolder(it) })

        assertEquals(listOf("changed elsewhere"), settledOnDevice("out"), "another app's change was overwritten")
        assertKeptCopyBeside("out")
        assertEquals(listOf("new"), settledOnDevice(mirror.list().orEmpty().single { it.startsWith("out.local-") }))
        assertEquals(emptySet<String>(), pending())
        noNotices()
    }

    /** `rm out; echo regenerated > out` as a folder opens, each event heard, where another app made `out` a folder. */
    @Test
    fun `a file made again where another app put a folder is kept beside the folder as a folder opened`() {
        device.addFile("out", "A")
        runBlocking { first.initialSync(device.treeUri, mirror) { _, _ -> } }
        device.removeElsewhere("out")
        device.addFile("out/kid.txt", "K")

        settle(nextOpenChanged { tell ->
            val out = File(mirror, "out")
            assertTrue(out.delete(), "precondition: out was not removed")
            tell(FileObserver.DELETE, "out")
            out.writeText("regenerated")
            tell(FileObserver.CREATE, "out")
        })

        assertKeptCopyBeside("out")
        val copy = mirror.list().orEmpty().single { it.startsWith("out.local-") }
        assertEquals(listOf("regenerated", "K"), settledOnDevice(copy, "out/kid.txt"))
        assertEquals("K", File(mirror, "out/kid.txt").readText(), "the device's folder did not take its name")
        assertEquals(emptySet<String>(), pending())
        noNotices()
    }

    private fun assertTookItsPlace() {
        assertEquals(listOf("new", "ref"), settledOnDevice("dist/a.txt", "dist/.git/HEAD"))
        assertEquals(listOf("dist"), device.childNames(""))
        noNotices()
    }

    @Test
    fun `a folder renamed onto one removed just before the process died takes its place on the device`() {
        device.addFile("dist/old.txt", "old")
        device.addFile("dist.new/a.txt", "new")
        device.addFile("dist.new/.git/HEAD", "ref")

        removedAndRenamedOverUnsent("old.txt")

        assertTookItsPlace()
        assertEquals(listOf(".git", "a.txt"), device.childNames("dist"))
    }

    @Test
    fun `a folder renamed onto one removed just before the process died, that held a file of the same name, takes its place`() {
        device.addFile("dist/a.txt", "old")
        device.addFile("dist.new/a.txt", "new")
        device.addFile("dist.new/.git/HEAD", "ref")

        removedAndRenamedOverUnsent("a.txt")

        assertTookItsPlace()
    }

    @Test
    fun `a file another app puts in a folder removed and renamed over before the process died is kept there`() {
        device.addFile("dist/old.txt", "old")
        device.addFile("dist.new/a.txt", "new")

        removedAndRenamedOverUnsent("old.txt") { device.addFile("dist/theirs.txt", "another app's") }

        assertEquals(listOf("new", "another app's"), settledOnDevice("dist/a.txt", "dist/theirs.txt"))
        assertFalse(device.exists("dist/old.txt"), "the file removed is still on the device")
        assertEquals(1, device.count("dist"), "the device holds two folders of that name")
    }

    @Test
    fun `a folder another app puts in a folder removed and renamed over before the process died is not removed on its own`() {
        device.addFile("dist/old.txt", "old")
        device.addFile("dist.new/a.txt", "new")
        withFolderTags()

        removedAndRenamedOverUnsent("old.txt") { device.addFile("dist/theirs/t.txt", "theirs") }

        assertEquals(listOf("new", "theirs"), settledOnDevice("dist/a.txt", "dist/theirs/t.txt"))
        assertFalse(device.exists("dist/old.txt"), "the file removed is still on the device")
        assertEquals(emptyList<String>(), kept + refused, "the person was told of a removal nobody asked for")
    }

    @Test
    fun `an empty folder another app puts in a folder removed and renamed over before the process died leaves no removal behind`() {
        device.addFile("dist/old.txt", "old")
        device.addFile("dist.new/a.txt", "new")
        withFolderTags()

        removedAndRenamedOverUnsent("old.txt") { device.addDir("dist/theirs") }

        assertEquals(listOf("new"), settledOnDevice("dist/a.txt"))
        assertEquals(emptyList<String>(), kept + refused, "the person was told of a removal nobody asked for")
    }

    /** `mv dist.new tmp; rm -r dist; mv tmp dist`, none of it sent when the process ended. */
    @Test
    fun `a file another app puts in a folder removed and renamed over by way of another name is kept there`() {
        device.addFile("dist/old.txt", "old")
        device.addFile("dist.new/a.txt", "new")
        watching()
        renamedUnsent("dist.new", "tmp")
        removed("dist/old.txt")
        assertTrue(File(mirror, "dist").delete())
        fire(FileObserver.DELETE or SafSyncEngine.IN_ISDIR, "dist")
        renamedUnsent("tmp", "dist")
        device.addFile("dist/theirs.txt", "another app's")
        nextOpenWatching()

        assertEquals(listOf("new", "another app's"), settledOnDevice("dist/a.txt", "dist/theirs.txt"))
        assertFalse(device.exists("dist/old.txt"), "the file removed is still on the device")
        assertEquals(1, device.count("dist"), "the device holds two folders of that name")
    }

    @Test
    fun `a file another app changes in a folder removed and renamed over before the process died is kept`() {
        device.addFile("dist/a.txt", "old")
        device.addFile("dist.new/a.txt", "new")

        removedAndRenamedOverUnsent("a.txt") { device.editElsewhere("dist/a.txt", "changed elsewhere") }

        assertEquals(listOf("new"), settledOnDevice("dist/a.txt"))
        val copies = File(mirror, "dist").listFiles().orEmpty()
        assertTrue(
            copies.any { it.name.startsWith("a.txt.device-") && it.readText() == "changed elsewhere" },
            "what another app wrote was not kept: ${copies.map { it.name }}",
        )
    }

    /** `mv dist dist.old; mkdir dist; cp dist.old/LICENSE dist; rm -r dist; mv next dist`, none of it sent. */
    @Test
    fun `a file made and removed where a swapped folder stood before the process died leaves that folder's own`() {
        device.addFile("dist/LICENSE", "L")
        device.addFile("dist/a.txt", "A")
        device.addFile("next/b.txt", "B")
        watching()

        renamedUnsent("dist", "dist.old")
        val before = deliveries[File(mirror, "dist").absolutePath]
        assertTrue(File(mirror, "dist").mkdir())
        fire(FileObserver.CREATE or SafSyncEngine.IN_ISDIR, "dist")
        assertTrue(awaitTrue { deliveries[File(mirror, "dist").absolutePath] !== before }, "precondition: not watched")
        File(mirror, "dist/LICENSE").writeText("L")
        fire(FileObserver.CREATE, "dist/LICENSE")
        removed("dist/LICENSE")
        assertTrue(File(mirror, "dist").delete())
        fire(FileObserver.DELETE or SafSyncEngine.IN_ISDIR, "dist")
        renamedUnsent("next", "dist")
        nextOpenWatching()

        assertEquals(listOf("L", "A", "B"), settledOnDevice("dist.old/LICENSE", "dist.old/a.txt", "dist/b.txt"))
        assertFalse(device.exists("dist/LICENSE"), "the new folder holds the file removed from the one before it")
        assertEquals("L", File(mirror, "dist.old/LICENSE").readText())
        noNotices()
    }

    @Test
    fun `a folder renamed over the folder it was taken out of before the process died takes its place on the device`() {
        device.addFile("pkg/inner/a.txt", "A")
        device.addFile("pkg/inner/.git/HEAD", "ref")
        watching()

        renamedUnsent("pkg/inner", "tmp")
        renamedUnsent("tmp", "pkg")
        nextOpenWatching()

        assertEquals(listOf("A", "ref"), settledOnDevice("pkg/a.txt", "pkg/.git/HEAD"))
        assertEquals(listOf("pkg"), device.childNames(""))
        noNotices()
    }

    @Test
    fun `a folder in one renamed three times before the watcher's thread heard, renamed again in the session, is renamed`() {
        device.addFile("a/sub/c.txt", "C")
        device.addFile("a/sub/.git/HEAD", "ref")
        watching(holding = false)

        heardWhileBehind {
            assertTrue(File(mirror, "a").renameTo(File(mirror, "b")))
            assertTrue(File(mirror, "b/sub").renameTo(File(mirror, "b/sub2")))
            assertTrue(File(mirror, "b").renameTo(File(mirror, "c")))
            tellMoves("a" to "b", "a/sub" to "a/sub2", "b" to "c")
        }
        first.session.releaseTaking()
        assertTrue(
            awaitTrue { first.session.underway().isEmpty() && device.text("c/sub2/.git/HEAD") == "ref" },
            "${device.childNames("")}",
        )
        assertTrue(awaitTrue { deliveries.containsKey(File(mirror, "c").absolutePath) }, "precondition: c was not watched")
        // While the departures heard under names no longer there are still within their windows.
        movedTelling(::fire, "c/sub2", "c/sub3")

        assertTrue(
            awaitTrue { first.session.underway().isEmpty() && device.text("c/sub3/.git/HEAD") == "ref" },
            "${device.childNames("c")}",
        )
        first.dispatched()
        first.closeWindows()
        first.expireVanished(first.session)
        assertTrue(
            awaitTrue { first.session.underway().isEmpty() && pending().isEmpty() },
            "a removal was left in the journal: ${first.pendingRemovals()}",
        )
        assertTrue(device.deleteCalls.isEmpty(), "a delete was sent: ${device.deleteCalls}")
        assertEquals(listOf("sub3"), device.childNames("c"))
    }

    @Test
    fun `a folder moved out of one renamed twice before the watcher's thread heard is moved on the device`() {
        device.addFile("a/k.txt", "K")
        device.addFile("a/sub/c.txt", "C")
        device.addFile("a/sub/.git/HEAD", "ref")
        watching()

        putBack(
            heardWhileBehind {
                assertTrue(File(mirror, "a").renameTo(File(mirror, "b")))
                assertTrue(File(mirror, "b/sub").renameTo(File(mirror, "x")))
                assertTrue(File(mirror, "b").renameTo(File(mirror, "c")))
                tellMoves("a" to "b", "a/sub" to "x", "b" to "c")
                rewritten("x/c.txt")
            },
        )
        nextOpenWatching()

        assertEquals(listOf("rewritten x/c.txt", "ref", "K"), settledOnDevice("x/c.txt", "x/.git/HEAD", "c/k.txt"))
        assertEquals(listOf("c", "x"), device.childNames("").sorted())
        assertEquals(listOf("k.txt"), device.childNames("c"))
        assertEquals(emptySet<String>(), pending())
        assertTrue(device.deleteCalls.isEmpty(), "a delete was sent: ${device.deleteCalls}")
    }

    @Test
    fun `a folder moved out of one renamed twice before the watcher's thread heard is moved in the session`() {
        device.addFile("a/k.txt", "K")
        device.addFile("a/sub/c.txt", "C")
        device.addFile("a/sub/.git/HEAD", "ref")
        watching(holding = false)

        heardWhileBehind {
            assertTrue(File(mirror, "a").renameTo(File(mirror, "b")))
            assertTrue(File(mirror, "b/sub").renameTo(File(mirror, "x")))
            assertTrue(File(mirror, "b").renameTo(File(mirror, "c")))
            tellMoves("a" to "b", "a/sub" to "x", "b" to "c")
        }
        first.session.releaseTaking()

        assertTrue(
            awaitTrue { first.session.underway().isEmpty() && device.text("x/.git/HEAD") == "ref" },
            "${device.childNames("")} ${device.childNames("x")} ${device.childNames("c")}",
        )
        first.dispatched()
        first.closeWindows()
        first.expireVanished(first.session)
        assertTrue(
            awaitTrue { first.session.underway().isEmpty() && pending().isEmpty() },
            "a removal was left in the journal: ${first.pendingRemovals()}",
        )
        assertTrue(device.deleteCalls.isEmpty(), "a delete was sent: ${device.deleteCalls}")
        assertEquals(listOf("c", "x"), device.childNames("").sorted())
        assertEquals(listOf("k.txt"), device.childNames("c"))
    }

    @Test
    fun `a folder renamed in one renamed twice and then moved out, before the watcher's thread heard, is moved`() {
        device.addFile("a/k.txt", "K")
        device.addFile("a/sub/c.txt", "C")
        device.addFile("a/sub/.git/HEAD", "ref")
        watching()

        putBack(
            heardWhileBehind {
                assertTrue(File(mirror, "a").renameTo(File(mirror, "b")))
                assertTrue(File(mirror, "b/sub").renameTo(File(mirror, "b/x")))
                assertTrue(File(mirror, "b").renameTo(File(mirror, "c")))
                assertTrue(File(mirror, "c/x").renameTo(File(mirror, "y")))
                // The watch of the renamed folder tells what is in it by the path it was placed at.
                tellMoves("a" to "b", "a/sub" to "a/x", "b" to "c", "a/x" to "y")
                rewritten("y/c.txt")
            },
        )
        nextOpenWatching()

        assertEquals(listOf("rewritten y/c.txt", "ref", "K"), settledOnDevice("y/c.txt", "y/.git/HEAD", "c/k.txt"))
        assertEquals(listOf("c", "y"), device.childNames("").sorted())
        assertEquals(listOf("k.txt"), device.childNames("c"))
        assertEquals(emptySet<String>(), pending())
        assertTrue(device.deleteCalls.isEmpty(), "a delete was sent: ${device.deleteCalls}")
    }

    @Test
    fun `a folder removed from one renamed twice before the watcher's thread heard is removed on the device`() {
        device.addFile("a/k.txt", "K")
        device.addFile("a/sub/c.txt", "C")
        watching()

        putBack(
            heardWhileBehind {
                assertTrue(File(mirror, "a").renameTo(File(mirror, "b")))
                assertTrue(File(mirror, "b/sub").deleteRecursively())
                assertTrue(File(mirror, "b").renameTo(File(mirror, "c")))
                tellMoves("a" to "b")
                fire(FileObserver.DELETE, "a/sub/c.txt")
                fire(FileObserver.DELETE or SafSyncEngine.IN_ISDIR, "a/sub")
                tellMoves("b" to "c")
            },
        )
        nextOpenWatching()

        assertTrue(
            awaitTrue { device.childNames("") == listOf("c") && device.childNames("c") == listOf("k.txt") },
            "${device.childNames("")} ${device.childNames("c")}",
        )
        assertFalse(File(mirror, "c/sub").exists(), "the folder removed was copied back")
    }

    @Test
    fun `a file deleted in a folder renamed twice before the watcher's thread heard is deleted in the session`() {
        device.addFile("a/k.txt", "K")
        device.addFile("a/f.txt", "F")
        watching(holding = false)

        heardWhileBehind {
            assertTrue(File(mirror, "a").renameTo(File(mirror, "b")))
            assertTrue(File(mirror, "b/f.txt").delete())
            assertTrue(File(mirror, "b").renameTo(File(mirror, "c")))
            tellMoves("a" to "b")
            fire(FileObserver.DELETE, "a/f.txt")
            tellMoves("b" to "c")
        }
        first.session.releaseTaking()

        assertTrue(
            awaitTrue { first.session.underway().isEmpty() && device.childNames("") == listOf("c") },
            "${device.childNames("")}",
        )
        first.dispatched()
        first.closeWindows()
        first.expireVanished(first.session)
        assertTrue(
            awaitTrue { first.session.underway().isEmpty() && pending().isEmpty() },
            "a removal was left in the journal: ${first.pendingRemovals()}",
        )
        assertEquals(listOf("k.txt"), device.childNames("c"))
        nextOpen()
        assertFalse(device.exists("c/f.txt"), "the file deleted was left on the device")
        assertFalse(File(mirror, "c/f.txt").exists(), "the file deleted was copied back")
    }

    @Test
    fun `a file saved in a folder moved to a name just left, while the watcher's thread was behind, reaches that name`() {
        device.addFile("a/f.txt", "A")
        device.addFile("z/f.txt", "Z")
        watching(holding = false)
        device.writeCalls.clear()

        heardWhileBehind {
            assertTrue(File(mirror, "a").renameTo(File(mirror, "b")))
            assertTrue(File(mirror, "z").renameTo(File(mirror, "a")))
            assertTrue(File(mirror, "b").renameTo(File(mirror, "c")))
            tellMoves("a" to "b", "z" to "a", "b" to "c")
            // Saved in the folder now at a, and told by its watch, placed at z.
            rewritten("a/f.txt")
            fire(FileObserver.CLOSE_WRITE, "z/f.txt")
        }
        first.session.releaseTaking()

        assertTrue(
            awaitTrue { first.session.underway().isEmpty() && device.text("a/f.txt") == "rewritten a/f.txt" },
            "${device.childNames("")} ${device.text("a/f.txt")} ${device.text("c/f.txt")}",
        )
        assertEquals("A", device.text("c/f.txt"))
        val other = checkNotNull(device.find("c/f.txt")).id
        assertFalse(other in device.writeCalls, "the other folder's file was written: ${device.writeCalls}")
        assertEquals(listOf("a", "c"), device.childNames("").sorted())
    }

    @Test
    fun `a file deleted in a folder moved to a name just left, while the watcher's thread was behind, is deleted there`() {
        device.addFile("a/f.txt", "A")
        device.addFile("z/f.txt", "Z")
        device.addFile("z/own.txt", "O")
        watching(holding = false)

        heardWhileBehind {
            assertTrue(File(mirror, "a").renameTo(File(mirror, "b")))
            assertTrue(File(mirror, "z").renameTo(File(mirror, "a")))
            assertTrue(File(mirror, "b").renameTo(File(mirror, "c")))
            tellMoves("a" to "b", "z" to "a", "b" to "c")
            assertTrue(File(mirror, "a/own.txt").delete())
            fire(FileObserver.DELETE, "z/own.txt")
        }
        first.session.releaseTaking()

        assertTrue(
            awaitTrue { first.session.underway().isEmpty() && device.exists("a/f.txt") && !device.exists("a/own.txt") },
            "${device.childNames("")} ${device.childNames("a")}",
        )
        assertEquals(listOf("A", "Z"), listOf(device.text("c/f.txt"), device.text("a/f.txt")))
    }

    /** [meanwhile], the renames of a and its sub told while a folder is made at the name between before any is heard. */
    private fun renamedTwiceAndRemadeBetween(meanwhile: () -> Unit) {
        assertTrue(File(mirror, "a").renameTo(File(mirror, "b")))
        meanwhile()
        assertTrue(File(mirror, "b").renameTo(File(mirror, "c")))
        assertTrue(File(mirror, "b").mkdir())
    }

    private fun madeBetween() = fire(FileObserver.CREATE or SafSyncEngine.IN_ISDIR, "b")

    @Test
    fun `a folder moved out of one renamed twice, a folder made at the name between before any was heard, is moved on the device`() {
        device.addFile("a/k.txt", "K")
        device.addFile("a/sub/c.txt", "C")
        device.addFile("a/sub/.git/HEAD", "ref")
        watching()

        putBack(
            heardWhileBehind {
                renamedTwiceAndRemadeBetween { assertTrue(File(mirror, "b/sub").renameTo(File(mirror, "x"))) }
                tellMoves("a" to "b", "a/sub" to "x", "b" to "c")
                madeBetween()
                rewritten("x/c.txt")
            },
        )
        nextOpenWatching()

        assertEquals(listOf("rewritten x/c.txt", "ref", "K"), settledOnDevice("x/c.txt", "x/.git/HEAD", "c/k.txt"))
        assertEquals(listOf("b", "c", "x"), device.childNames("").sorted())
        assertEquals(listOf("k.txt"), device.childNames("c"))
    }

    @Test
    fun `a folder moved out of one renamed twice, a folder made at the name between before any was heard, is moved in the session`() {
        device.addFile("a/k.txt", "K")
        device.addFile("a/sub/c.txt", "C")
        device.addFile("a/sub/.git/HEAD", "ref")
        watching(holding = false)

        heardWhileBehind {
            renamedTwiceAndRemadeBetween { assertTrue(File(mirror, "b/sub").renameTo(File(mirror, "x"))) }
            tellMoves("a" to "b", "a/sub" to "x", "b" to "c")
            madeBetween()
        }
        first.session.releaseTaking()

        assertTrue(
            awaitTrue { first.session.underway().isEmpty() && device.text("x/.git/HEAD") == "ref" },
            "${device.childNames("")} ${device.childNames("x")} ${device.childNames("c")}",
        )
        first.dispatched()
        first.closeWindows()
        first.expireVanished(first.session)
        assertTrue(
            awaitTrue { first.session.underway().isEmpty() && pending().isEmpty() },
            "a removal was left in the journal: ${first.pendingRemovals()}",
        )
        assertEquals(listOf("b", "c", "x"), device.childNames("").sorted())
        assertEquals(listOf("k.txt"), device.childNames("c"))
    }

    @Test
    fun `a file deleted in a folder renamed twice, a folder made at the name between before any was heard, is deleted`() {
        device.addFile("a/k.txt", "K")
        device.addFile("a/f.txt", "F")
        watching(holding = false)

        heardWhileBehind {
            renamedTwiceAndRemadeBetween { assertTrue(File(mirror, "b/f.txt").delete()) }
            tellMoves("a" to "b")
            fire(FileObserver.DELETE, "a/f.txt")
            tellMoves("b" to "c")
            madeBetween()
        }
        first.session.releaseTaking()

        assertTrue(
            awaitTrue { first.session.underway().isEmpty() && device.childNames("c") == listOf("k.txt") },
            "${device.childNames("")} ${device.childNames("c")}",
        )
        first.dispatched()
        first.closeWindows()
        first.expireVanished(first.session)
        assertTrue(
            awaitTrue { first.session.underway().isEmpty() && pending().isEmpty() },
            "a removal was left in the journal: ${first.pendingRemovals()}",
        )
        nextOpen()
        assertEquals(listOf("k.txt"), device.childNames("c"))
        assertFalse(File(mirror, "c/f.txt").exists(), "the file deleted was copied back")
    }

    /**
     * a/x renamed to y and on to z with a folder made at y between, and a renamed to b as the arrival at z is heard, so
     * that it names a folder already gone.
     */
    private fun renamedTwiceBelowAParentRenamedBeforeTheLastArrival() {
        assertTrue(File(mirror, "a/x").renameTo(File(mirror, "a/y")))
        assertTrue(File(mirror, "a/y").renameTo(File(mirror, "a/z")))
        assertTrue(File(mirror, "a/y").mkdir())
        tellMoves("a/x" to "a/y")
        fire(FileObserver.MOVED_FROM or SafSyncEngine.IN_ISDIR, "a/y")
        assertTrue(File(mirror, "a").renameTo(File(mirror, "b")))
        fire(FileObserver.MOVED_TO or SafSyncEngine.IN_ISDIR, "a/z")
        fire(FileObserver.CREATE or SafSyncEngine.IN_ISDIR, "a/y")
        tellMoves("a" to "b")
    }

    @Test
    fun `a folder renamed twice below one renamed before the second arrival was heard reaches the device after a death`() {
        device.addFile("a/k.txt", "K")
        device.addFile("a/x/c.txt", "C")
        device.addFile("a/x/.git/HEAD", "ref")
        watching()

        putBack(
            heardWhileBehind {
                renamedTwiceBelowAParentRenamedBeforeTheLastArrival()
                rewritten("b/z/c.txt")
            },
        )
        nextOpenWatching()

        assertEquals(listOf("rewritten b/z/c.txt", "ref", "K"), settledOnDevice("b/z/c.txt", "b/z/.git/HEAD", "b/k.txt"))
        assertEquals(listOf("b"), device.childNames(""))
        assertEquals(listOf("k.txt", "y", "z"), device.childNames("b").sorted())
    }

    @Test
    fun `a folder renamed twice below one renamed before the second arrival was heard is moved in the session`() {
        device.addFile("a/k.txt", "K")
        device.addFile("a/x/c.txt", "C")
        device.addFile("a/x/.git/HEAD", "ref")
        watching(holding = false)

        heardWhileBehind { renamedTwiceBelowAParentRenamedBeforeTheLastArrival() }
        first.session.releaseTaking()

        assertTrue(
            awaitTrue { first.session.underway().isEmpty() && device.text("b/z/.git/HEAD") == "ref" },
            "${device.childNames("")} ${device.childNames("b")} ${device.childNames("b/z")}",
        )
        first.dispatched()
        first.closeWindows()
        first.expireVanished(first.session)
        assertTrue(
            awaitTrue { first.session.underway().isEmpty() && pending().isEmpty() },
            "a removal was left in the journal: ${first.pendingRemovals()}",
        )
        assertEquals(listOf("b"), device.childNames(""))
        assertEquals(listOf("k.txt", "y", "z"), device.childNames("b").sorted())
        assertEquals("C", device.text("b/z/c.txt"))
    }

    @Test
    fun `a file deleted in a folder watched at a name another folder left as the watcher came to it is deleted there`() {
        device.addFile("x/own.txt", "O")
        device.addFile("x/keep.txt", "K")
        watching(holding = false)

        val behind = CountDownLatch(1)
        first.session.dispatchObserverEvent(first.observerQueueCapacity) { behind.await(10, TimeUnit.SECONDS) }
        assertTrue(File(mirror, "a").mkdir())
        deliveries.remove(File(mirror, "a").absolutePath)
        fire(FileObserver.CREATE or SafSyncEngine.IN_ISDIR, "a")
        assertTrue(File(mirror, "a").renameTo(File(mirror, "d")))
        assertTrue(File(mirror, "x").renameTo(File(mirror, "a")))
        // The watcher's thread comes to the folder made at a once another has taken its name, and watches that one.
        behind.countDown()
        first.dispatched()
        assertTrue(awaitTrue { deliveries.containsKey(File(mirror, "a").absolutePath) }, "precondition: a was not watched")
        assertTrue(
            awaitTrue { first.session.underway().isEmpty() && device.exists("a/own.txt") },
            "precondition: what stood at a was not sent: ${device.childNames("a")}",
        )
        heardWhileBehind {
            tellMoves("a" to "d", "x" to "a")
            assertTrue(File(mirror, "a/own.txt").delete())
            fire(FileObserver.DELETE, "a/own.txt")
        }
        first.session.releaseTaking()

        assertTrue(
            awaitTrue { first.session.underway().isEmpty() && device.childNames("a") == listOf("keep.txt") },
            "${device.childNames("")} ${device.childNames("a")}",
        )
    }

    /**
     * A folder made at [made] in a, which is renamed to d with x renamed to a before the watcher's thread comes to it, so
     * that it watches what stands there then, the folder x brought, and sends it. The renames are heard after that, and
     * own.txt in it, removed then.
     */
    private fun deletedBelowANameAnotherFolderTook(made: String) {
        watching(holding = false)
        val behind = CountDownLatch(1)
        first.session.dispatchObserverEvent(first.observerQueueCapacity) { behind.await(10, TimeUnit.SECONDS) }
        assertTrue(File(mirror, made).mkdirs())
        deliveries.remove(File(mirror, made).absolutePath)
        fire(FileObserver.CREATE or SafSyncEngine.IN_ISDIR, made)
        assertTrue(File(mirror, "a").renameTo(File(mirror, "d")))
        assertTrue(File(mirror, "x").renameTo(File(mirror, "a")))
        behind.countDown()
        first.dispatched()
        assertTrue(awaitTrue { deliveries.containsKey(File(mirror, "a/n").absolutePath) }, "precondition: a/n was not watched")
        assertTrue(
            awaitTrue { first.session.underway().isEmpty() && device.exists("a/n/own.txt") },
            "precondition: what stood at a was not sent: ${device.childNames("a")}",
        )
        heardWhileBehind {
            tellMoves("a" to "d", "x" to "a")
            assertTrue(File(mirror, "a/n/own.txt").delete())
            fire(FileObserver.DELETE, "a/n/own.txt")
        }
        first.session.releaseTaking()

        assertTrue(
            awaitTrue { first.session.underway().isEmpty() && device.childNames("a/n") == listOf("keep.txt") },
            "${device.childNames("")} ${device.childNames("a")} ${device.childNames("a/n")}",
        )
    }

    @Test
    fun `a file deleted in a folder watched under a name another folder left as the watcher came to it is deleted there`() {
        device.addFile("x/n/own.txt", "O")
        device.addFile("x/n/keep.txt", "K")

        deletedBelowANameAnotherFolderTook("a")
    }

    @Test
    fun `a file deleted in a folder watched alone below a name another folder left is deleted there`() {
        device.addFile("a/k.txt", "A")
        device.addFile("x/n/own.txt", "O")
        device.addFile("x/n/keep.txt", "K")

        deletedBelowANameAnotherFolderTook("a/n")
    }

    @Test
    fun `a file deleted in a folder moved into another that is renamed after, both heard late, is deleted there`() {
        device.addFile("p/f/own.txt", "O")
        device.addFile("p/f/keep.txt", "K")
        device.addFile("q/other.txt", "Q")
        watching(holding = false)

        heardWhileBehind {
            assertTrue(File(mirror, "p/f").renameTo(File(mirror, "q/f")))
            assertTrue(File(mirror, "q").renameTo(File(mirror, "r")))
            tellMoves("p/f" to "q/f", "q" to "r")
            assertTrue(File(mirror, "r/f/own.txt").delete())
            fire(FileObserver.DELETE, "p/f/own.txt")
        }
        first.session.releaseTaking()

        assertTrue(
            awaitTrue { first.session.underway().isEmpty() && device.childNames("r/f") == listOf("keep.txt") },
            "${device.childNames("")} ${device.childNames("r")} ${device.childNames("r/f")}",
        )
    }

    @Test
    fun `a watch placed late with a renamed folder's identity at the name it left removes nothing of that folder`() {
        val file = device.addFile("a/f.txt", "F")
        watching()
        val key = SafSyncEngine.directoryKeyOf(File(mirror, "a"))

        putBack(
            heardWhileBehind {
                assertTrue(File(mirror, "a").renameTo(File(mirror, "b")))
                tellMoves("a" to "b")
                assertTrue(File(mirror, "a").mkdir())
                // A walk that read the identity before the rename places its watch on the folder made there after it.
                first.DirectoryObserver(File(mirror, "a"), mirror, device.treeUri, first.session, listOf(key))
                    .startWatching()
                File(mirror, "a/f.txt").writeText("F")
                assertTrue(File(mirror, "a/f.txt").delete())
                fire(FileObserver.DELETE, "a/f.txt")
            },
        )
        nextOpenWatching()

        assertEquals(listOf("F"), settledOnDevice("b/f.txt"))
        assertFalse(file in device.deleteCalls, "the renamed folder's file was removed: ${device.deleteCalls}")
    }

    /** Tells the first engine of each rename of [moves] as its watches tell it, by the paths they were placed at. */
    private fun tellMoves(vararg moves: Pair<String, String>) = moves.forEach { (from, to) ->
        fire(FileObserver.MOVED_FROM or SafSyncEngine.IN_ISDIR, from)
        fire(FileObserver.MOVED_TO or SafSyncEngine.IN_ISDIR, to)
    }

    /** The editor makes the folder [path] holding the file [name], whose text is [text], and the first engine hears it. */
    private fun madeHolding(path: String, name: String, text: String = name) {
        assertTrue(File(mirror, path).mkdir())
        File(mirror, "$path/$name").writeText(text)
        deliveries.remove(File(mirror, path).absolutePath)
        fire(FileObserver.CREATE or SafSyncEngine.IN_ISDIR, path)
        assertTrue(awaitTrue { deliveries.containsKey(File(mirror, path).absolutePath) }, "precondition: $path was not watched")
    }

    /** The folder [path], emptied, is removed, and the folder [next] made after takes its identity, which no rename tells. */
    private fun removedItsIdentityTaken(path: String, next: String) {
        assertTrue(File(mirror, path).renameTo(File(mirror, next)))
        fire(FileObserver.DELETE or SafSyncEngine.IN_ISDIR, path)
        fire(FileObserver.CREATE or SafSyncEngine.IN_ISDIR, next)
        assertTrue(awaitTrue { deliveries.containsKey(File(mirror, next).absolutePath) }, "precondition: $next was not watched")
    }

    /** Renames [from] to [to] under the mirror and tells [tell] of both halves. */
    private fun movedTelling(tell: (Int, String) -> Unit, from: String, to: String) {
        assertTrue(File(mirror, from).renameTo(File(mirror, to)), "precondition: $from was not renamed")
        tell(FileObserver.MOVED_FROM or SafSyncEngine.IN_ISDIR, from)
        tell(FileObserver.MOVED_TO or SafSyncEngine.IN_ISDIR, to)
    }

    /**
     * The folder `dir`, renamed to `moved` before the process died, with folders in it and beside it, some of them with
     * history.
     */
    private fun renamedBeforeDeath() {
        device.addFile("dir/a.txt", "A")
        device.addFile("dir/.git/HEAD", "ref")
        device.addFile("dir/sub/c.txt", "C")
        device.addFile("dir/sub/.git/HEAD", "sub history")
        device.addFile("dir/plain/p.txt", "P")
        device.addFile("other/o.txt", "O")
        device.addFile("other/inner/i.txt", "I")
        device.addFile("other/inner/.git/HEAD", "inner history")
        watching()
        renamedUnsent("dir", "moved")
    }

    /** When the write-back thread takes what the watcher queued before the rescan that sends what an open found renamed. */
    enum class Taken { AT_ONCE, AFTER_THE_RENAMES }

    /**
     * The next process opens the folder, and [change] is made and heard by the watcher once what the open recorded is
     * sent, before the rescan that sends what the open found renamed; what it queues is [taken] as that says, and
     * [thereafter] follows on the write-back thread. [opening] is made and heard late in the open itself. Returns once
     * the rescan has run and what it queued is sent.
     */
    private fun nextOpenChangedBeforeRescan(
        taken: Taken,
        thereafter: (SafSyncEngine) -> Unit = {},
        opening: ((tell: (Int, String) -> Unit) -> Unit)? = null,
        change: (tell: (Int, String) -> Unit) -> Unit,
    ) {
        val (engine, tell) = hearing()
        if (opening != null) engine.beforeOpenRecord = {
            engine.beforeOpenRecord = {}
            opening(tell)
        }
        val done = AtomicReference<Result<Unit>>()
        engine.afterOpenReplay = {
            done.set(
                runCatching {
                    val session = engine.session
                    // Until the rescan has queued its renames, which lets go.
                    if (taken == Taken.AFTER_THE_RENAMES) session.holdTaking()
                    change(tell)
                    thereafter(engine)
                    // The rescan, on the dispatcher behind what was told, waits until the write-back thread has sent it.
                    if (taken == Taken.AT_ONCE) {
                        session.dispatchObserverEvent(engine.observerQueueCapacity) { awaitTrue { session.underway().isEmpty() } }
                    }
                }.map { },
            )
        }
        opensNext(engine, device.treeUri, mirror)
        engine.startWatching(mirror, device.treeUri)
        assertTrue(awaitTrue { done.get() != null }, "precondition: the folder was not changed before the rescan")
        done.get().getOrThrow()
        val session = engine.session
        assertTrue(
            awaitTrue { !session.rescanWaitsForReplay && session.keysAtOpen == null },
            "precondition: the rescan never began",
        )
        val ran = CountDownLatch(1)
        session.dispatchObserverEvent(engine.observerQueueCapacity) { ran.countDown() }
        assertTrue(ran.await(10, TimeUnit.SECONDS), "precondition: the rescan never ended")
        assertTrue(awaitTrue { session.underway().isEmpty() }, "precondition: what the rescan queued was never sent")
    }

    /** As [nextOpenChangedBeforeRescan], the folder closed before the rescan runs. */
    private fun nextOpenClosedBeforeRescan(change: (tell: (Int, String) -> Unit) -> Unit) {
        val (engine, tell) = hearing()
        // Long enough for what the stop sends last to run once the dispatcher is let go.
        engine.observerDrainGraceMs = 10_000
        val done = AtomicReference<Result<Unit>>()
        engine.afterOpenReplay = {
            done.set(
                runCatching {
                    change(tell)
                    // Holds the rescan, on the dispatcher behind what was told, until the folder closes.
                    engine.session.dispatchObserverEvent(engine.observerQueueCapacity) { awaitTrue { !engine.isWatching } }
                }.map { },
            )
        }
        opensNext(engine, device.treeUri, mirror)
        engine.startWatching(mirror, device.treeUri)
        assertTrue(awaitTrue { done.get() != null }, "precondition: the folder was not changed before the rescan")
        done.get().getOrThrow()
        engine.stopWatching()
    }

    /** The device holds the folder renamed under its new name alone, with its history, and [expected] at [paths]. */
    private fun assertRenamedHolding(expected: List<String?>, vararg paths: String) {
        fun held() = (listOf("moved/.git/HEAD") + paths).map(device::text)
        assertTrue(
            awaitTrue { held() == listOf("ref") + expected && !device.exists("dir/.git") },
            "the folder did not reach the device renamed: ${held()} ${device.childNames("")}",
        )
        assertEquals(1, device.count("moved"), "the device holds the renamed folder twice")
    }

    @ParameterizedTest
    @EnumSource(Taken::class)
    fun `a file saved in a folder renamed before the process died, before the rescan sent the rename, goes into it`(taken: Taken) {
        renamedBeforeDeath()

        nextOpenChangedBeforeRescan(taken) { tell ->
            File(mirror, "moved/a.txt").writeText("saved before the rescan")
            tell(FileObserver.MODIFY, "moved/a.txt")
        }

        assertRenamedHolding(listOf("saved before the rescan", "sub history"), "moved/a.txt", "moved/sub/.git/HEAD")
    }

    @ParameterizedTest
    @EnumSource(Taken::class)
    fun `a file deleted in a folder renamed before the process died, before the rescan sent the rename, is deleted`(taken: Taken) {
        renamedBeforeDeath()

        nextOpenChangedBeforeRescan(taken) { tell ->
            assertTrue(File(mirror, "moved/a.txt").delete())
            tell(FileObserver.DELETE, "moved/a.txt")
        }

        assertRenamedHolding(listOf(null, "C"), "moved/a.txt", "moved/sub/c.txt")
        nextOpen()
        assertNull(device.text("moved/a.txt"), "the deleted file came back to the device")
        assertFalse(File(mirror, "moved/a.txt").exists(), "the deleted file came back to the editor")
    }

    @ParameterizedTest
    @EnumSource(Taken::class)
    fun `a folder removed in one renamed before the process died, before the rescan sent that rename, is removed`(taken: Taken) {
        renamedBeforeDeath()

        nextOpenChangedBeforeRescan(taken) { tell ->
            assertTrue(File(mirror, "moved/plain/p.txt").delete())
            tell(FileObserver.DELETE, "moved/plain/p.txt")
            assertTrue(File(mirror, "moved/plain").delete())
            tell(FileObserver.DELETE or SafSyncEngine.IN_ISDIR, "moved/plain")
        }

        assertRenamedHolding(listOf(null, "C"), "moved/plain/p.txt", "moved/sub/c.txt")
        assertFalse(device.exists("moved/plain"), "the device kept the removed folder")
    }

    @ParameterizedTest
    @EnumSource(Taken::class)
    fun `a folder deleted in the Explorer in one renamed before the process died, before the rescan sent it, is deleted`(
        taken: Taken,
    ) {
        renamedBeforeDeath()

        // The Explorer's delete moves the folder out of the folder, and nothing arrives in it.
        nextOpenChangedBeforeRescan(taken) { tell ->
            assertTrue(File(mirror, "moved/plain").renameTo(File(root, "trash")))
            tell(FileObserver.MOVED_FROM or SafSyncEngine.IN_ISDIR, "moved/plain")
        }

        assertRenamedHolding(listOf(null, "C"), "moved/plain/p.txt", "moved/sub/c.txt")
        assertTrue(awaitTrue { !device.exists("moved/plain") }, "the device kept the deleted folder")
    }

    @ParameterizedTest
    @EnumSource(Taken::class)
    fun `a folder renamed in one renamed before the process died, before the rescan sent that rename, keeps its history`(
        taken: Taken,
    ) {
        renamedBeforeDeath()

        nextOpenChangedBeforeRescan(taken) { movedTelling(it, "moved/sub", "moved/sub2") }

        assertRenamedHolding(listOf("sub history", "C", null), "moved/sub2/.git/HEAD", "moved/sub2/c.txt", "moved/sub/c.txt")
    }

    @ParameterizedTest
    @EnumSource(Taken::class)
    fun `a folder renamed there before the rescan, every file in it then rewritten, keeps its history`(taken: Taken) {
        renamedBeforeDeath()

        nextOpenChangedBeforeRescan(taken) {
            movedTelling(it, "moved/sub", "moved/sub2")
            rewritten("moved/sub2/c.txt")
        }

        assertRenamedHolding(
            listOf("sub history", "rewritten moved/sub2/c.txt", null),
            "moved/sub2/.git/HEAD", "moved/sub2/c.txt", "moved/sub/c.txt",
        )
    }

    @ParameterizedTest
    @EnumSource(Taken::class)
    fun `a folder moved out of one renamed before the process died, before the rescan sent that rename, keeps its history`(
        taken: Taken,
    ) {
        renamedBeforeDeath()

        nextOpenChangedBeforeRescan(taken) { movedTelling(it, "moved/sub", "other/sub") }

        assertRenamedHolding(listOf("sub history", "C", null), "other/sub/.git/HEAD", "other/sub/c.txt", "moved/sub/c.txt")
    }

    @ParameterizedTest
    @EnumSource(Taken::class)
    fun `a folder moved out of one before the rescan sent its rename, every file in it then rewritten, keeps its history`(
        taken: Taken,
    ) {
        renamedBeforeDeath()

        nextOpenChangedBeforeRescan(taken) {
            movedTelling(it, "moved/sub", "other/sub")
            rewritten("other/sub/c.txt")
        }

        assertRenamedHolding(
            listOf("sub history", "rewritten other/sub/c.txt", null),
            "other/sub/.git/HEAD", "other/sub/c.txt", "moved/sub/c.txt",
        )
    }

    @ParameterizedTest
    @EnumSource(Taken::class)
    fun `a folder moved into one renamed before the process died, before the rescan sent that rename, keeps its history`(
        taken: Taken,
    ) {
        renamedBeforeDeath()

        nextOpenChangedBeforeRescan(taken) { movedTelling(it, "other/inner", "moved/inner") }

        assertRenamedHolding(
            listOf("inner history", "I", null), "moved/inner/.git/HEAD", "moved/inner/i.txt", "other/inner/i.txt",
        )
    }

    @ParameterizedTest
    @EnumSource(Taken::class)
    fun `a folder moved into one before the rescan sent its rename, every file in it then rewritten, keeps its history`(
        taken: Taken,
    ) {
        renamedBeforeDeath()

        nextOpenChangedBeforeRescan(taken) {
            movedTelling(it, "other/inner", "moved/inner")
            rewritten("moved/inner/i.txt")
        }

        assertRenamedHolding(
            listOf("inner history", "rewritten moved/inner/i.txt", null),
            "moved/inner/.git/HEAD", "moved/inner/i.txt", "other/inner/i.txt",
        )
    }

    @ParameterizedTest
    @EnumSource(Taken::class)
    fun `a folder renamed before the process died and again before the rescan sent it reaches the device under its last name`(
        taken: Taken,
    ) {
        renamedBeforeDeath()

        nextOpenChangedBeforeRescan(taken) { movedTelling(it, "moved", "last") }

        assertTrue(
            awaitTrue { device.text("last/.git/HEAD") == "ref" && !device.exists("dir") && !device.exists("moved") },
            "the folder did not reach the device under its last name: ${device.childNames("")}",
        )
        assertEquals("sub history", device.text("last/sub/.git/HEAD"))
        assertEquals("A", device.text("last/a.txt"))
    }

    @ParameterizedTest
    @EnumSource(Taken::class)
    fun `a folder made at the old name of one renamed before the process died, before the rescan sent the rename, is new`(
        taken: Taken,
    ) {
        renamedBeforeDeath()

        nextOpenChangedBeforeRescan(taken) { tell ->
            assertTrue(File(mirror, "dir").mkdir())
            File(mirror, "dir/n.txt").writeText("new")
            tell(FileObserver.CREATE or SafSyncEngine.IN_ISDIR, "dir")
        }

        assertTrue(awaitTrue { device.text("dir/n.txt") == "new" && device.text("moved/.git/HEAD") == "ref" })
        assertNull(device.text("moved/n.txt"), "what was made in the new folder was sent into the renamed one")
        assertEquals(listOf("n.txt"), device.childNames("dir"))
        assertEquals("A", device.text("moved/a.txt"))
        assertEquals(1, device.count("moved"), "the device holds the renamed folder twice")
    }

    /** `mkdir` of [path], told as the kernel does, and a file `new.txt` made in it before the watch there began. */
    private fun madeWithFile(tell: (Int, String) -> Unit, path: String) {
        assertTrue(File(mirror, path).mkdir(), "precondition: $path was not made")
        File(mirror, "$path/new.txt").writeText("NEW")
        tell(FileObserver.CREATE or SafSyncEngine.IN_ISDIR, path)
    }

    @ParameterizedTest
    @EnumSource(Taken::class)
    fun `a folder made before the rescan at the name of one moved into a renamed one holds its own files alone`(taken: Taken) {
        renamedBeforeDeath()

        nextOpenChangedBeforeRescan(taken) { tell ->
            movedTelling(tell, "other/inner", "moved/inner")
            madeWithFile(tell, "other/inner")
        }

        assertRenamedHolding(
            listOf("inner history", "I", null, "NEW", null),
            "moved/inner/.git/HEAD", "moved/inner/i.txt", "moved/inner/new.txt", "other/inner/new.txt", "other/inner/i.txt",
        )
        noNotices()
    }

    @ParameterizedTest
    @EnumSource(Taken::class)
    fun `a folder made before the rescan at the name of one moved out of a renamed one holds its own files alone`(taken: Taken) {
        renamedBeforeDeath()

        nextOpenChangedBeforeRescan(taken) { tell ->
            movedTelling(tell, "moved/sub", "other/sub")
            madeWithFile(tell, "moved/sub")
        }

        assertRenamedHolding(
            listOf("sub history", "C", null, "NEW", null),
            "other/sub/.git/HEAD", "other/sub/c.txt", "other/sub/new.txt", "moved/sub/new.txt", "moved/sub/c.txt",
        )
        noNotices()
    }

    @ParameterizedTest
    @EnumSource(Taken::class)
    fun `a folder made before the rescan at the name of one deleted in a renamed one holds its own files alone`(taken: Taken) {
        renamedBeforeDeath()

        nextOpenChangedBeforeRescan(taken) { tell ->
            assertTrue(File(mirror, "moved/plain").renameTo(File(root, "trash")))
            tell(FileObserver.MOVED_FROM or SafSyncEngine.IN_ISDIR, "moved/plain")
            madeWithFile(tell, "moved/plain")
        }

        assertRenamedHolding(listOf("NEW", null, "C"), "moved/plain/new.txt", "moved/plain/p.txt", "moved/sub/c.txt")
        noNotices()
    }

    @Test
    fun `what changed before the rescan in a folder closed before it ran reaches the device at the next open`() {
        renamedBeforeDeath()

        nextOpenClosedBeforeRescan { tell ->
            File(mirror, "moved/a.txt").writeText("saved before the rescan")
            tell(FileObserver.MODIFY, "moved/a.txt")
            assertTrue(File(mirror, "moved/plain/p.txt").delete())
            tell(FileObserver.DELETE, "moved/plain/p.txt")
        }
        nextOpenWatching()

        assertRenamedHolding(listOf("saved before the rescan", null), "moved/a.txt", "moved/plain/p.txt")
        noNotices()
    }

    @Test
    fun `a folder renamed before the rescan, every file in it rewritten, keeps its history though closed before the rescan`() {
        renamedBeforeDeath()

        nextOpenClosedBeforeRescan {
            movedTelling(it, "moved/sub", "moved/sub2")
            rewritten("moved/sub2/c.txt")
        }
        nextOpenWatching()

        assertRenamedHolding(
            listOf("sub history", "rewritten moved/sub2/c.txt", null),
            "moved/sub2/.git/HEAD", "moved/sub2/c.txt", "moved/sub/c.txt",
        )
        noNotices()
    }

    @ParameterizedTest
    @EnumSource(Taken::class)
    fun `a folder moved into one before the rescan and out again, every file in it rewritten, keeps its history`(taken: Taken) {
        renamedBeforeDeath()
        var told: ((Int, String) -> Unit)? = null

        // The watcher handles the arrival while the folder stands in the renamed one, which only then does it leave.
        nextOpenChangedBeforeRescan(taken, thereafter = { engine ->
            engine.dispatched()
            movedTelling(checkNotNull(told), "moved/inner", "other/inner2")
            rewritten("other/inner2/i.txt")
        }) { tell ->
            told = tell
            movedTelling(tell, "other/inner", "moved/inner")
        }

        assertRenamedHolding(
            listOf("inner history", "rewritten other/inner2/i.txt", null, null),
            "other/inner2/.git/HEAD", "other/inner2/i.txt", "other/inner/i.txt", "moved/inner/i.txt",
        )
        noNotices()
    }

    @ParameterizedTest
    @EnumSource(Taken::class)
    fun `a folder moved out of one renamed as the next open ran, then moved again before the rescan, keeps its history`(
        taken: Taken,
    ) {
        device.addFile("third/t.txt", "T")
        renamedBeforeDeath()

        nextOpenChangedBeforeRescan(taken, opening = { movedTelling(it, "moved/sub", "other/sub") }) {
            movedTelling(it, "other/sub", "third/sub")
            rewritten("third/sub/c.txt")
        }

        assertRenamedHolding(
            listOf("sub history", "rewritten third/sub/c.txt", null, null),
            "third/sub/.git/HEAD", "third/sub/c.txt", "other/sub/c.txt", "moved/sub/c.txt",
        )
        noNotices()
    }

    @Test
    fun `a folder made before the rescan, one moved into it, then moved into a renamed one, keeps that one's history`() {
        renamedBeforeDeath()
        var told: ((Int, String) -> Unit)? = null

        // The new folder is not on the device yet when it moves: what the watcher queued is sent after the rescan.
        nextOpenChangedBeforeRescan(Taken.AFTER_THE_RENAMES, thereafter = { engine ->
            val tell = checkNotNull(told)
            engine.dispatched()
            movedTelling(tell, "other/inner", "other/new/mid")
            engine.dispatched()
            movedTelling(tell, "other/new", "moved/new")
            rewritten("moved/new/mid/i.txt")
        }) { tell ->
            told = tell
            assertTrue(File(mirror, "other/new").mkdir())
            tell(FileObserver.CREATE or SafSyncEngine.IN_ISDIR, "other/new")
        }

        assertRenamedHolding(
            listOf("inner history", "rewritten moved/new/mid/i.txt", null, null),
            "moved/new/mid/.git/HEAD", "moved/new/mid/i.txt", "other/inner/i.txt", "other/new/mid/i.txt",
        )
        assertFalse(device.exists("other/new"), "the device holds the new folder under its first name")
        noNotices()
    }

    @Test
    fun `a file saved in a folder renamed before the process died, once the rescan has run, is sent as it is saved`() {
        renamedBeforeDeath()
        val (engine, tell) = hearing()
        opensNext(engine, device.treeUri, mirror)
        engine.startWatching(mirror, device.treeUri)
        assertTrue(
            awaitTrue { engine.session.keysAtOpen == null && engine.session.underway().isEmpty() && device.exists("moved/a.txt") },
            "precondition: the rescan never sent the rename",
        )

        File(mirror, "moved/a.txt").writeText("saved after the rescan")
        tell(FileObserver.MODIFY, "moved/a.txt")

        assertTrue(awaitTrue { device.text("moved/a.txt") == "saved after the rescan" }, "the save was left to a rescan")
    }

    /** The windows of the departures held so far close. */
    private fun SafSyncEngine.closeWindows() {
        val clock = monotonicClock
        monotonicClock = { clock() + SafSyncEngine.RENAME_PAIR_WINDOW_MS + 1 }
    }

    @Test
    fun `a folder moved into one before the rescan, every file in it rewritten, keeps its history though its window closed`() {
        renamedBeforeDeath()

        // The window of its departure closes, and the write-back thread looks, while the rescan still waits.
        nextOpenChangedBeforeRescan(Taken.AT_ONCE, thereafter = { engine ->
            engine.dispatched()
            engine.closeWindows()
            engine.expireVanished(engine.session)
        }) { tell ->
            movedTelling(tell, "other/inner", "moved/inner")
            rewritten("moved/inner/i.txt")
        }

        assertRenamedHolding(
            listOf("inner history", "rewritten moved/inner/i.txt", null),
            "moved/inner/.git/HEAD", "moved/inner/i.txt", "other/inner/i.txt",
        )
        noNotices()
    }

    @Test
    fun `a folder moved into one before the rescan keeps its history though its window closed as it arrived`() {
        renamedBeforeDeath()
        var arrive: () -> Unit = {}

        // The write-back thread has taken the departure as expired and reads the mirror for it as the arrival is handled.
        nextOpenChangedBeforeRescan(Taken.AT_ONCE, thereafter = { engine ->
            engine.dispatched()
            engine.closeWindows()
            val check = engine.departureCheck
            engine.departureCheck = { read ->
                engine.departureCheck = check
                arrive()
                engine.dispatched()
                check(read)
            }
            engine.expireVanished(engine.session)
        }) { tell ->
            assertTrue(File(mirror, "other/inner").renameTo(File(mirror, "moved/inner")))
            tell(FileObserver.MOVED_FROM or SafSyncEngine.IN_ISDIR, "other/inner")
            rewritten("moved/inner/i.txt")
            arrive = { tell(FileObserver.MOVED_TO or SafSyncEngine.IN_ISDIR, "moved/inner") }
        }

        assertRenamedHolding(
            listOf("inner history", "rewritten moved/inner/i.txt", null),
            "moved/inner/.git/HEAD", "moved/inner/i.txt", "other/inner/i.txt",
        )
        noNotices()
    }

    @Test
    fun `a folder moved into one before the rescan, every file in it rewritten, keeps its history though closed before it`() {
        renamedBeforeDeath()

        // Its departure, from a folder the rescan does not rename, was sent as it came.
        nextOpenClosedBeforeRescan {
            movedTelling(it, "other/inner", "moved/inner")
            rewritten("moved/inner/i.txt")
        }
        assertInnerMovedAfterReopen()
    }

    /** The watcher hears [change] while the folder is open. Its dispatcher handles it once the watches have ended. */
    private fun closeBeforeHandling(change: (tell: (Int, String) -> Unit) -> Unit) {
        val stopped = AtomicBoolean()
        nextOpenClosedBeforeRescan { tell ->
            val engine = engines.last()
            engine.monotonicClock = { 10_000L }
            engine.session.dispatchObserverEvent(engine.observerQueueCapacity) {
                stopped.set(awaitTrue { !engine.isWatching && engine.watchedDirectoryKeys.isEmpty() })
            }
            change(tell)
        }
        assertTrue(stopped.get(), "precondition: the move did not wait for the watches to end")
    }

    @Test
    fun `a move heard before the folder closes but handled after its watches end keeps its history without a refusal`() {
        renamedBeforeDeath()

        closeBeforeHandling { tell ->
            movedTelling(tell, "other/inner", "moved/inner")
            rewritten("moved/inner/i.txt")
        }

        assertInnerMovedAfterReopen()
    }

    @Test
    fun `a folder moved out before the watches end is deleted when the queued departure runs at close`() {
        device.addFile("gone/a.txt", "A")
        renamedBeforeDeath()

        closeBeforeHandling { tell ->
            assertTrue(File(mirror, "gone").renameTo(File(root, "trash")))
            tell(FileObserver.MOVED_FROM or SafSyncEngine.IN_ISDIR, "gone")
        }

        assertFalse(device.exists("gone"), "the device kept the folder deleted in the Explorer")
        nextOpenWatching()
        assertFalse(File(mirror, "gone").exists(), "the next open copied the deleted folder back")
        assertRenamedHolding(listOf("O"), "other/o.txt")
        noNotices()
    }

    @Test
    fun `a move into a folder awaiting its rescan keeps its history when the arrival waits past the window`() {
        renamedBeforeDeath()

        nextOpenClosedBeforeRescan { tell ->
            val engine = engines.last()
            val arrival = CountDownLatch(1)
            try {
                assertTrue(File(mirror, "other/inner").renameTo(File(mirror, "moved/inner")))
                tell(FileObserver.MOVED_FROM or SafSyncEngine.IN_ISDIR, "other/inner")
                engine.dispatched()
                val timedOut = AtomicBoolean()
                engine.session.dispatchObserverEvent(engine.observerQueueCapacity) {
                    timedOut.set(!arrival.await(10, TimeUnit.SECONDS))
                }
                tell(FileObserver.MOVED_TO or SafSyncEngine.IN_ISDIR, "moved/inner")
                rewritten("moved/inner/i.txt")
                // Both halves were heard. Give the idle writer one turn before the dispatcher handles the arrival.
                engine.closeWindows()
                var turns = 0
                engine.runWriteBackLoop { turns++ == 0 }
                assertFalse(timedOut.get(), "precondition: the arrival did not wait for the writer")
            } finally {
                arrival.countDown()
            }
        }
        assertInnerMovedAfterReopen()
    }

    @Test
    fun `a folder moved out as the rescan sends a rename is deleted without a warning about its child`() {
        device.addFile("gone/a.txt", "A")
        renamedBeforeDeath()
        val turned = AtomicBoolean()
        val tried = AtomicBoolean()

        nextOpenChangedBeforeRescan(Taken.AFTER_THE_RENAMES, thereafter = { engine ->
            engine.dispatched()
            val session = engine.session
            val now = engine.monotonicClock()
            val scanning = AtomicBoolean()
            // The writer waits once in each of its turns.
            fun turns() = ManagementFactory.getThreadMXBean().getThreadInfo(session.worker!!.id).waitedCount
            engine.monotonicClock = {
                // Close the window as the dispatcher handles the rescan's rename, while the writer is idle, which drops a
                // retry of a missing file only once the rescan has read what the device lacks.
                if (Thread.currentThread() !== session.worker && scanning.compareAndSet(false, true)) {
                    val missing = File(mirror, "missing").absolutePath
                    engine.heldBack[missing] = HeldBackSave(null, 0L, 0L, device.treeUri)
                    val before = turns()
                    turned.set(awaitTrue {
                        LockSupport.unpark(session.worker)
                        turns() > before + 1
                    })
                    tried.set(!engine.heldBack.containsKey(missing))
                }
                if (scanning.get()) now + SafSyncEngine.RENAME_PAIR_WINDOW_MS + 1 else now
            }
        }) { tell ->
            assertTrue(File(mirror, "gone").renameTo(File(root, "trash")))
            tell(FileObserver.MOVED_FROM or SafSyncEngine.IN_ISDIR, "gone")
        }

        assertTrue(turned.get(), "precondition: the writer had no turn while the rescan read what the device lacks")
        assertFalse(tried.get(), "a held save was tried again while the rescan read what the device lacks")
        assertTrue(awaitTrue { !device.exists("gone") }, "the device kept the folder after the rescan")
        assertRenamedHolding(listOf("O"), "other/o.txt")
        noNotices()
    }

    @Test
    fun `a live arrival delayed past the window keeps history after all the files changed`() {
        delayedArrival(overflow = false)
    }

    @Test
    fun `a live arrival lost to a full queue keeps history after all the files changed`() {
        delayedArrival(overflow = true)
    }

    @Test
    fun `two moves waiting for the watcher carry the history to the final name`() {
        delayedArrival(overflow = false, twice = true)
    }

    @Test
    fun `two moves lost to a full queue carry the history to the final name`() {
        delayedArrival(overflow = true, twice = true)
    }

    @Test
    fun `a delayed move preserves an interrupted upload for repair on reopen`() {
        delayedArrival(overflow = false, repair = true)
    }

    @Test
    fun `a move lost to overflow preserves an interrupted upload for repair on reopen`() {
        delayedArrival(overflow = true, repair = true)
    }

    @Test
    fun `a writer failing while its move waits for the watcher keeps the edit`() {
        delayedArrival(overflow = false, repair = true, failAt = Failure.DISPATCH)
    }

    @Test
    fun `a writer failing before the watch hears a folder move keeps the edit`() {
        delayedArrival(overflow = false, repair = true, failAt = Failure.BEFORE_MOVE)
    }

    @Test
    fun `a writer failing after the old folder name was reused keeps the moved edit`() {
        delayedArrival(overflow = false, repair = true, failAt = Failure.AFTER_RECREATE)
    }

    @Test
    fun `a writer failing between the two folder events keeps the edit`() {
        delayedArrival(overflow = false, repair = true, failAt = Failure.BETWEEN_EVENTS)
    }

    @Test
    fun `a writer failing during a move out leaves no record after expiry`() {
        device.addFile("old/full.txt", "complete")
        watching(holding = false)
        val path = File(mirror, "old/full.txt").absolutePath
        val claim = checkNotNull(first.markUploadInFlightImpl(path))
        assertTrue(File(mirror, "old").renameTo(File(root, "trash")))
        fire(FileObserver.MOVED_FROM or SafSyncEngine.IN_ISDIR, "old")
        first.dispatched()
        first.releaseUploadClaimImpl(claim)
        first.closeWindows()
        first.expireVanished(first.session)
        assertTrue(awaitTrue { !device.exists("old") })
        assertFalse(path in first.uploadsInFlight())
        noNotices()
    }

    @Test
    fun `a link replacing a moved file cannot keep its upload record`() {
        device.addFile("old/full.txt", "complete")
        watching(holding = false)
        val path = File(mirror, "old/full.txt").absolutePath
        val claim = checkNotNull(first.markUploadInFlightImpl(path))
        val newDir = File(mirror, "new")
        assertTrue(File(mirror, "old").renameTo(newDir))
        val moved = File(newDir, "full.txt")
        assertTrue(moved.delete())
        Files.createSymbolicLink(moved.toPath(), File(root, "outside").apply { writeText("other") }.toPath())
        first.releaseUploadClaimImpl(claim)
        assertFalse(path in first.uploadsInFlight())
    }

    private enum class Failure { BEFORE_MOVE, AFTER_RECREATE, BETWEEN_EVENTS, DISPATCH }

    private fun delayedArrival(
        overflow: Boolean, twice: Boolean = false, repair: Boolean = false, failAt: Failure? = null,
    ) {
        if (repair) device.addFile("old/full.txt", "complete")
        device.addFile("old/a.txt", "A")
        device.addFile("old/.git/HEAD", "ref")
        val capacity = if (overflow) 1 else 3
        val destination = if (twice) "final" else "new"
        first.observerQueueCapacity = capacity
        watching(holding = false)
        var active: UploadClaim? = null
        if (repair) {
            val original = File(mirror, "old/full.txt")
            val claim = checkNotNull(first.markUploadInFlightImpl(original.absolutePath))
            if (failAt != null) active = claim else first.releaseUploadClaimImpl(claim)
            device.editElsewhere("old/full.txt", "com")
            assertTrue(original.absolutePath in first.uploadsInFlight())
        }
        assertTrue(File(mirror, "old").renameTo(File(mirror, "new")))
        val reused = failAt == Failure.AFTER_RECREATE
        if (reused) assertTrue(File(mirror, "old").mkdir())
        if (reused || failAt == Failure.BEFORE_MOVE) first.releaseUploadClaimImpl(checkNotNull(active))
        fire(FileObserver.MOVED_FROM or SafSyncEngine.IN_ISDIR, "old")
        assertTrue(awaitTrue { synchronized(first.vanishedLock) { first.vanishedDirectories.isNotEmpty() } })
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            assertTrue(first.session.dispatchObserverEvent(capacity) {
                entered.countDown()
                release.await(10, TimeUnit.SECONDS)
            })
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            if (overflow) assertTrue(first.session.dispatchObserverEvent(1) {})
            if (failAt == Failure.BETWEEN_EVENTS) first.releaseUploadClaimImpl(checkNotNull(active))
            fire(FileObserver.MOVED_TO or SafSyncEngine.IN_ISDIR, "new")
            if (reused) fire(FileObserver.CREATE or SafSyncEngine.IN_ISDIR, "old")
            if (twice) {
                assertTrue(File(mirror, "new").renameTo(File(mirror, destination)))
                tellMoves("new" to destination)
            }
            assertEquals(overflow, first.session.overflowed)
            rewritten("$destination/a.txt")
            first.closeWindows()
            if (repair) assertFalse(first.hasVanishedCandidate(first.monotonicClock()))
            first.expireVanished(first.session)
            if (failAt == Failure.DISPATCH) first.releaseUploadClaimImpl(checkNotNull(active))
        } finally {
            release.countDown()
        }
        assertTrue(awaitTrue { device.text("$destination/.git/HEAD") == "ref" && first.session.underway().isEmpty() },
            "the move left the history behind: ${device.childNames("")}")
        if (reused) {
            assertTrue(awaitTrue { device.find("old")?.isDirectory == true })
            assertFalse(device.exists("old/full.txt"))
        } else assertFalse(device.exists("old"))
        assertEquals("rewritten $destination/a.txt", device.text("$destination/a.txt"))
        if (twice) assertFalse(device.exists("new"))
        if (repair) {
            first.stopWatching()
            val pending = first.uploadsInFlight()
            nextOpenWatching()
            assertEquals("complete", File(mirror, "new/full.txt").readText(), "unrepaired after move: $pending")
            assertEquals("complete", device.text("new/full.txt"))
        }
        noNotices()
    }

    @Test
    fun `a new folder taking a departed identity before stop does not bring back the deleted one`() {
        device.addFile("gone/a.txt", "A")
        renamedBeforeDeath()
        closeBeforeHandling { tell ->
            assertTrue(File(mirror, "gone").renameTo(File(mirror, "unrelated")))
            tell(FileObserver.MOVED_FROM or SafSyncEngine.IN_ISDIR, "gone")
            rewritten("unrelated/a.txt")
            tell(FileObserver.CREATE or SafSyncEngine.IN_ISDIR, "unrelated")
        }
        assertFalse(device.exists("gone"), "a new folder kept the removed folder on the device")
        nextOpenWatching()
        assertFalse(File(mirror, "gone").exists(), "the removed folder came back")
        noNotices()
    }

    @Test
    fun `a closed move window does not keep a removed folder for an identity reused at stop`() {
        device.addFile("gone/a.txt", "A")
        renamedBeforeDeath()
        closeBeforeHandling { tell ->
            // Simulate a new directory getting the number of one removed outside the mirror.
            assertTrue(File(mirror, "gone").renameTo(File(mirror, "unrelated")))
            tell(FileObserver.MOVED_FROM or SafSyncEngine.IN_ISDIR, "gone")
            rewritten("unrelated/a.txt")
            engines.last().closeWindows()
        }
        assertFalse(device.exists("gone"), "an unrelated folder kept the deleted one on the device")
        assertFalse(device.exists("unrelated"), "an identity alone caused a rename")
        noNotices()
    }

    @Test
    fun `a move heard across the stop keeps its history when every mirrored file changed`() {
        renamedBeforeDeath()
        val heard = AtomicBoolean()
        closeBeforeHandling { tell ->
            val engine = engines.last()
            engine.session.dispatchObserverEvent(engine.observerQueueCapacity) {
                if (!engine.isWatching) {
                    tell(FileObserver.MOVED_TO or SafSyncEngine.IN_ISDIR, "moved/inner")
                    heard.set(engine.pendingRemovals().any {
                        it.path == File(mirror, "other/inner").path &&
                            it.movedTo == File(mirror, "moved/inner").path && !it.kept
                    })
                }
            }
            assertTrue(File(mirror, "other/inner").renameTo(File(mirror, "moved/inner")))
            tell(FileObserver.MOVED_FROM or SafSyncEngine.IN_ISDIR, "other/inner")
            rewritten("moved/inner/i.txt")
        }
        assertTrue(heard.get(), "the stopped watch never recorded the destination")
        assertInnerMovedAfterReopen()
    }

    @Test
    fun `a move arriving after the drain keeps the history when every mirrored file changed`() {
        renamedBeforeDeath()
        lateinit var late: (Int, String) -> Unit
        closeBeforeHandling { tell ->
            late = tell
            assertTrue(File(mirror, "other/inner").renameTo(File(mirror, "moved/inner")))
            tell(FileObserver.MOVED_FROM or SafSyncEngine.IN_ISDIR, "other/inner")
            rewritten("moved/inner/i.txt")
        }
        late(FileObserver.MOVED_TO or SafSyncEngine.IN_ISDIR, "moved/inner")
        assertInnerMovedAfterReopen()
    }

    @Test
    fun `a full observer queue still sends a departure when the folder closes`() {
        device.addFile("gone/a.txt", "A")
        renamedBeforeDeath()
        val entered = CountDownLatch(1)
        val full = CountDownLatch(1)
        val closed = AtomicBoolean()
        nextOpenClosedBeforeRescan { tell ->
            val engine = engines.last()
            engine.observerQueueCapacity = 1
            val owner = engine.session
            owner.dispatchObserverEvent(1) {
                entered.countDown()
                // While this task holds the worker, the departure fills the queue.
                // A submission stops reporting a full queue only once the stop closes it.
                if (full.await(10, TimeUnit.SECONDS)) closed.set(awaitTrue { owner.dispatchObserverEvent(1) {} })
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertTrue(File(mirror, "gone").renameTo(File(root, "trash")))
            tell(FileObserver.MOVED_FROM or SafSyncEngine.IN_ISDIR, "gone")
            assertFalse(owner.dispatchObserverEvent(1) {}, "precondition: the queue did not fill")
            full.countDown()
        }
        assertTrue(closed.get(), "the dispatcher did not wait for the stop")
        assertFalse(device.exists("gone"), "the stop failed to send the folder removal")
        nextOpenWatching()
        assertFalse(File(mirror, "gone").exists(), "the folder came back on reopen")
        noNotices()
    }

    private fun assertInnerMovedAfterReopen() {
        nextOpenWatching()

        assertRenamedHolding(
            listOf("inner history", "rewritten moved/inner/i.txt", null),
            "moved/inner/.git/HEAD", "moved/inner/i.txt", "other/inner/i.txt",
        )
        assertTrue(device.deleteCalls.isEmpty(), "a delete was sent for a move: ${device.deleteCalls}")
        noNotices()
    }

    /** The first engine hears the folder renamed [from] to [to] and queues it, the [count]th rename waiting. */
    private fun renamedQueued(from: String, to: String, count: Int) {
        renamedUnsent(from, to)
        assertTrue(
            awaitTrue { first.session.underway().count { it.type == SyncType.RENAME } == count },
            "precondition: the rename to $to was never queued",
        )
    }

    /** The first engine watches the folder, its rename to `mid` waiting on the device for [queued]; [reached] runs then. */
    private fun watchingHeldAtMid(queued: CountDownLatch, reached: (String) -> Unit) {
        watching(holding = false)
        device.onRename = { name -> if (name == "mid") queued.await(10, TimeUnit.SECONDS); reached(name) }
    }

    /** The next open leaves neither the folder deleted once its renames were sent nor its former name between. */
    private fun assertStaysDeleted() {
        nextOpenWatching()
        assertTrue(
            awaitTrue { !device.exists("dir") && !device.exists("mid") },
            "the deleted folder came back: ${device.childNames("")}",
        )
        assertFalse(File(mirror, "dir").exists(), "the next open copied the deleted folder back")
    }

    @Test
    fun `a folder deleted in the Explorer once a rename took it back stays deleted though the process died first`() {
        device.addFile("dir/a.txt", "A")
        val queued = CountDownLatch(1)
        watchingHeldAtMid(queued) {}
        renamedQueued("dir", "mid", 1)
        renamedQueued("mid", "dir", 2)
        // The Explorer deletes by moving out of the folder, which the first engine holds for the other half.
        assertTrue(File(mirror, "dir").renameTo(File(root, "trash")))
        fire(FileObserver.MOVED_FROM or SafSyncEngine.IN_ISDIR, "dir")
        assertTrue(awaitTrue { first.hasVanishedCandidate(10_000L) }, "precondition: the departure was never held")
        queued.countDown()
        assertTrue(awaitTrue { first.session.underway().isEmpty() && device.exists("dir") }, "precondition: no rename ran")

        assertStaysDeleted()
    }

    @Test
    fun `a folder removed in the terminal once a rename took it back stays removed though the process died first`() {
        device.addFile("dir/a.txt", "A")
        val queued = CountDownLatch(1)
        // The rename back lands, and the process dies before anything after it is sent.
        watchingHeldAtMid(queued) { name -> if (name == "dir") first.session.holdTaking() }
        renamedQueued("dir", "mid", 1)
        renamedQueued("mid", "dir", 2)
        assertTrue(File(mirror, "dir/a.txt").delete())
        fire(FileObserver.DELETE, "dir/a.txt")
        assertTrue(File(mirror, "dir").delete())
        fire(FileObserver.DELETE or SafSyncEngine.IN_ISDIR, "dir")
        assertTrue(
            awaitTrue { first.session.underway().count { it.type == SyncType.DELETE } == 2 },
            "precondition: the removal was never queued",
        )
        queued.countDown()
        assertTrue(
            awaitTrue { device.exists("dir") && first.session.beingSentAndPending().first == null },
            "precondition: the rename back never ran",
        )

        assertStaysDeleted()
    }

    @Test
    fun `an empty folder removed as a rename took it back stays removed though the process died before the watcher told`() {
        device.addDir("dir")
        device.addFile("keep.txt", "K")
        val queued = CountDownLatch(1)
        watchingHeldAtMid(queued) {}
        renamedQueued("dir", "mid", 1)
        renamedQueued("mid", "dir", 2)
        // Removed while the watcher's thread is behind: the removal is written down as it is heard, and nothing else.
        val behind = CountDownLatch(1)
        first.session.dispatchObserverEvent(first.observerQueueCapacity) { behind.await(10, TimeUnit.SECONDS) }
        assertTrue(File(mirror, "dir").delete())
        fire(FileObserver.DELETE or SafSyncEngine.IN_ISDIR, "dir")
        queued.countDown()
        assertTrue(awaitTrue { first.session.underway().isEmpty() && device.exists("dir") }, "precondition: no rename ran")
        val atDeath = appFiles()
        first.session.holdTaking()
        behind.countDown()
        first.dispatched()
        putBack(atDeath)

        assertStaysDeleted()
    }

    @Test
    fun `an empty folder renamed away, back and removed while the watcher's thread was behind stays removed`() {
        device.addDir("dir")
        device.addFile("keep.txt", "K")
        val queued = CountDownLatch(1)
        val back = CountDownLatch(1)
        // Nothing is taken after the rename back, so the process dies with the removal still to be sent.
        watchingHeldAtMid(queued) { name ->
            if (name != "dir") return@watchingHeldAtMid
            first.session.holdTaking()
            back.countDown()
        }
        val behind = CountDownLatch(1)
        first.session.dispatchObserverEvent(first.observerQueueCapacity) { behind.await(10, TimeUnit.SECONDS) }
        for ((from, to) in listOf("dir" to "mid", "mid" to "dir")) {
            assertTrue(File(mirror, from).renameTo(File(mirror, to)))
            fire(FileObserver.MOVED_FROM or SafSyncEngine.IN_ISDIR, from)
            fire(FileObserver.MOVED_TO or SafSyncEngine.IN_ISDIR, to)
        }
        assertTrue(File(mirror, "dir").delete())
        fire(FileObserver.DELETE or SafSyncEngine.IN_ISDIR, "dir")
        behind.countDown()
        first.dispatched()
        queued.countDown()
        assertTrue(back.await(10, TimeUnit.SECONDS), "precondition: the rename back never ran")
        assertTrue(
            awaitTrue { device.exists("dir") && first.session.beingSentAndPending().first == null },
            "precondition: the rename back never landed",
        )
        putBack(appFiles())

        assertStaysDeleted()
    }

    @Test
    fun `an empty folder renamed away and back before the first rename landed, then removed unheard, is removed`() {
        device.addDir("dir")
        device.addFile("keep.txt", "K")
        val queued = CountDownLatch(1)
        watchingHeldAtMid(queued) {}
        renamedQueued("dir", "mid", 1)
        renamedQueued("mid", "dir", 2)
        queued.countDown()
        assertTrue(awaitTrue { first.session.underway().isEmpty() && device.exists("dir") }, "precondition: no rename ran")

        assertTrue(File(mirror, "dir").delete())
        first.reconcileAfterOverflow(mirror, device.treeUri, first.session)

        assertTrue(awaitTrue { !device.exists("dir") }, "the folder removed was left on the device")
        assertTrue(awaitTrue { pending().isEmpty() }, "a removal was left in the journal: ${pending()}")
        noNotices()
    }

    @Test
    fun `an empty folder made at a renamed folder's old name while that rename was sent, then removed unheard, is removed`() {
        device.addDir("dir")
        device.addFile("keep.txt", "K")
        val queued = CountDownLatch(1)
        watchingHeldAtMid(queued) {}
        renamedQueued("dir", "mid", 1)
        val former = deliveries[File(mirror, "dir").absolutePath]
        assertTrue(File(mirror, "dir").mkdir())
        fire(FileObserver.CREATE or SafSyncEngine.IN_ISDIR, "dir")
        assertTrue(awaitTrue { deliveries[File(mirror, "dir").absolutePath] !== former }, "precondition: not watched")
        queued.countDown()
        assertTrue(
            awaitTrue { device.exists("mid") && device.exists("dir") && first.session.underway().isEmpty() },
            "precondition: the rename and the new folder were never sent",
        )

        assertTrue(File(mirror, "dir").delete())
        first.reconcileAfterOverflow(mirror, device.treeUri, first.session)

        assertTrue(awaitTrue { !device.exists("dir") }, "the folder removed was left on the device")
        assertTrue(device.exists("mid"), "the renamed folder was removed")
        assertTrue(awaitTrue { pending().isEmpty() }, "a removal was left in the journal: ${pending()}")
        noNotices()
    }

    @Test
    fun `a folder made at a renamed folder's old name and renamed on reaches the device though the process died`() {
        device.addFile("dir/a.txt", "A")
        device.addFile("dir/.git/HEAD", "ref")
        val queued = CountDownLatch(1)
        watchingHeldAtMid(queued) { first.session.holdTaking() }
        renamedQueued("dir", "mid", 1)
        val former = deliveries[File(mirror, "dir").absolutePath]
        assertTrue(File(mirror, "dir").mkdir())
        fire(FileObserver.CREATE or SafSyncEngine.IN_ISDIR, "dir")
        assertTrue(awaitTrue { deliveries[File(mirror, "dir").absolutePath] !== former }, "precondition: not watched")
        File(mirror, "dir/new.txt").writeText("new")
        fire(FileObserver.CREATE, "dir/new.txt")
        renamedUnsent("dir", "last")
        assertTrue(
            awaitTrue { first.session.underway().any { it.localPath == File(mirror, "last").path } },
            "precondition: the new folder was never queued",
        )
        queued.countDown()
        assertTrue(
            awaitTrue { device.exists("mid") && first.session.beingSentAndPending().first == null },
            "precondition: the first rename never ran",
        )

        nextOpenWatching()

        assertTrue(awaitTrue { device.text("last/new.txt") == "new" }, "the new folder never reached the device")
        assertEquals("ref", device.text("mid/.git/HEAD"))
        assertEquals(setOf("last", "mid"), device.childNames("").toSet())
        noNotices()
    }

    @Test
    fun `a folder renamed back and away while its first rename was sent is put there though the process died`() {
        device.addFile("dir/a.txt", "A")
        device.addFile("dir/.git/HEAD", "ref")
        watching(holding = false)
        val queued = CountDownLatch(1)
        val atDeath = AtomicReference<Map<File, ByteArray?>>()
        device.onRename = { name ->
            if (name == "mid") queued.await(10, TimeUnit.SECONDS)
            else if (atDeath.get() == null) {
                // The first rename has landed, and the process dies as the next is sent: it is refused, and nothing
                // after it is taken.
                first.session.holdTaking()
                atDeath.set(appFiles())
                device.refuseRenames = true
            }
        }

        listOf("dir" to "mid", "mid" to "dir", "dir" to "last").forEachIndexed { sent, (from, to) ->
            renamedUnsent(from, to)
            assertTrue(
                awaitTrue { first.session.underway().count { it.type == SyncType.RENAME } == sent + 1 },
                "precondition: the rename to $to was never queued",
            )
        }
        queued.countDown()
        assertTrue(
            awaitTrue { atDeath.get() != null && first.session.beingSentAndPending().first == null },
            "precondition: nothing died",
        )
        putBack(atDeath.get())
        device.refuseRenames = false
        device.onRename = null
        refused.clear()
        File(mirror, "last/a.txt").writeText("rewritten with the app gone")

        nextOpenWatching()

        assertTrue(
            awaitTrue { device.text("last/.git/HEAD") == "ref" && device.text("last/a.txt") == "rewritten with the app gone" },
            "the folder did not reach the device under its last name: ${device.childNames("")}",
        )
        assertEquals(listOf("last"), device.childNames(""))
        noNotices()
    }

    @Test
    fun `a folder renamed before the process died and again as the next open ran reaches the device under its last name`() {
        device.addFile("dir/a.txt", "A")
        device.addFile("dir/.git/HEAD", "ref")
        watching()
        renamedUnsent("dir", "mid")

        val keptInApp = mutableListOf<String>()
        val engine = nextOpenChanged(keptInApp = keptInApp) { movedTelling(it, "mid", "last") }

        assertTrue(
            awaitTrue { device.text("last/.git/HEAD") == "ref" && !device.exists("dir") && engine.session.underway().isEmpty() },
            "the folder did not reach the device under its last name with its history",
        )
        assertEquals("A", device.text("last/a.txt"))
        assertEquals(listOf("last"), device.childNames(""), "the device holds the folder twice or under the name it had between")
        assertTrue(keptInApp.isEmpty(), "told of files kept in the app that the rename carried: $keptInApp")
    }

    @Test
    fun `a file edited in a folder renamed before the process died, as the next open ran, does not make the folder twice`() {
        device.addFile("dir/a.txt", "A")
        // Unchanged, which is what proves the rename.
        device.addFile("dir/b.txt", "B")
        device.addFile("dir/.git/HEAD", "ref")
        watching()
        renamedUnsent("dir", "moved")

        val keptInApp = mutableListOf<String>()
        val engine = nextOpenChanged(keptInApp = keptInApp) { tell ->
            File(mirror, "moved/a.txt").writeText("edited as the folder opened")
            tell(FileObserver.MODIFY, "moved/a.txt")
            File(mirror, "moved/new.txt").writeText("made as the folder opened")
            tell(FileObserver.CREATE, "moved/new.txt")
        }

        assertTrue(
            awaitTrue { device.text("moved/new.txt") == "made as the folder opened" && engine.session.underway().isEmpty() },
            "what changed in the renamed folder did not reach the device",
        )
        assertEquals("edited as the folder opened", device.text("moved/a.txt"))
        assertEquals("ref", device.text("moved/.git/HEAD"))
        assertEquals(listOf("moved"), device.childNames(""), "the device holds the folder twice")
        assertTrue(keptInApp.isEmpty(), "told of files kept in the app that were sent: $keptInApp")
    }

    @Test
    fun `a folder renamed and then edited in every file before the process died is renamed on the device with its history`() {
        device.addFile("dir/a.txt", "A")
        device.addFile("dir/.git/HEAD", "ref")
        watching()
        renamedUnsent("dir", "moved")
        File(mirror, "moved/a.txt").writeText("edited after the rename")
        fire(FileObserver.MODIFY, "moved/a.txt")

        nextOpenWatching()

        assertTrue(
            awaitTrue { device.text("moved/a.txt") == "edited after the rename" && !device.exists("dir") },
            "the folder did not reach the device renamed",
        )
        assertEquals("ref", device.text("moved/.git/HEAD"))
        assertEquals(listOf("moved"), device.childNames(""))
    }

    @Test
    fun `a folder renamed before the process died whose every file changed as the next open listed it is renamed on the device`() {
        everyFileChanged(lateInIt = false)
    }

    @Test
    fun `a folder renamed before the process died whose every file changed late in the next open is renamed on the device`() {
        everyFileChanged(lateInIt = true)
    }

    private fun everyFileChanged(lateInIt: Boolean) {
        device.addFile("dir/a.txt", "A")
        device.addFile("dir/.git/HEAD", "ref")
        watching()
        renamedUnsent("dir", "moved")

        nextOpenChanged(lateInIt) { tell ->
            File(mirror, "moved/a.txt").writeText("edited as the folder opened")
            tell(FileObserver.MODIFY, "moved/a.txt")
        }

        assertTrue(
            awaitTrue { device.text("moved/a.txt") == "edited as the folder opened" && !device.exists("dir") },
            "the folder did not reach the device renamed",
        )
        assertEquals("ref", device.text("moved/.git/HEAD"))
        assertEquals(listOf("moved"), device.childNames(""))
    }

    @Test
    fun `a file deleted in a folder renamed before the process died, as the next open listed it, is deleted on the device`() {
        deletedInRenamed(lateInIt = false)
    }

    @Test
    fun `a file deleted in a folder renamed before the process died, late in the next open, is deleted on the device`() {
        deletedInRenamed(lateInIt = true)
    }

    private fun deletedInRenamed(lateInIt: Boolean) {
        device.addFile("dir/a.txt", "A")
        device.addFile("dir/b.txt", "B")
        watching()
        renamedUnsent("dir", "moved")

        nextOpenChanged(lateInIt) { tell ->
            assertTrue(File(mirror, "moved/a.txt").delete())
            tell(FileObserver.DELETE, "moved/a.txt")
        }

        assertTrue(
            awaitTrue { device.exists("moved/b.txt") && !device.exists("moved/a.txt") && !device.exists("dir") },
            "the delete did not reach the device",
        )
        assertEquals(listOf("moved"), device.childNames(""))
    }

    @Test
    fun `a folder moved out of one renamed before the process died, as the next open listed it, is moved on the device with its history`() {
        movedOutOfRenamed(lateInIt = false)
    }

    @Test
    fun `a folder moved out of one renamed before the process died, late in the next open, is moved on the device with its history`() {
        movedOutOfRenamed(lateInIt = true)
    }

    private fun movedOutOfRenamed(lateInIt: Boolean) {
        device.addFile("dir/b.txt", "B")
        device.addFile("dir/sub/c.txt", "C")
        device.addFile("dir/sub/.git/HEAD", "ref")
        device.addFile("other/o.txt", "O")
        watching()
        renamedUnsent("dir", "moved")

        nextOpenChanged(lateInIt) { movedTelling(it, "moved/sub", "other/sub") }

        assertTrue(
            awaitTrue { device.text("other/sub/.git/HEAD") == "ref" && !device.exists("moved/sub") && !device.exists("dir") },
            "the folder moved out did not reach the device with its history",
        )
        assertEquals("C", device.text("other/sub/c.txt"))
        assertEquals(listOf("b.txt"), device.childNames("moved"))
    }

    @Test
    fun `a folder renamed in one renamed before the process died, as the next open listed it, is renamed on the device with its history`() {
        renamedInRenamed(lateInIt = false)
    }

    @Test
    fun `a folder renamed in one renamed before the process died, late in the next open, is renamed on the device with its history`() {
        renamedInRenamed(lateInIt = true)
    }

    private fun renamedInRenamed(lateInIt: Boolean) {
        device.addFile("dir/b.txt", "B")
        device.addFile("dir/sub/c.txt", "C")
        device.addFile("dir/sub/.git/HEAD", "ref")
        watching()
        renamedUnsent("dir", "moved")

        nextOpenChanged(lateInIt) { movedTelling(it, "moved/sub", "moved/sub2") }

        assertTrue(
            awaitTrue { device.text("moved/sub2/.git/HEAD") == "ref" && !device.exists("moved/sub") && !device.exists("dir") },
            "the folder renamed did not reach the device with its history",
        )
        assertEquals("C", device.text("moved/sub2/c.txt"))
        assertEquals(listOf("b.txt", "sub2"), device.childNames("moved"))
    }

    @Test
    fun `a folder moved into one renamed before the process died, as the next open listed it, is moved on the device with its history`() {
        movedIntoRenamed(lateInIt = false)
    }

    @Test
    fun `a folder moved into one renamed before the process died, late in the next open, is moved on the device with its history`() {
        movedIntoRenamed(lateInIt = true)
    }

    private fun movedIntoRenamed(lateInIt: Boolean) {
        device.addFile("dir/b.txt", "B")
        device.addFile("other/inner/i.txt", "I")
        device.addFile("other/inner/.git/HEAD", "inner")
        watching()
        renamedUnsent("dir", "moved")

        nextOpenChanged(lateInIt) { movedTelling(it, "other/inner", "moved/inner") }

        assertTrue(
            awaitTrue { device.text("moved/inner/.git/HEAD") == "inner" && !device.exists("other/inner") && !device.exists("dir") },
            "the folder moved in did not reach the device with its history",
        )
        assertEquals("I", device.text("moved/inner/i.txt"))
        assertEquals(listOf("b.txt", "inner"), device.childNames("moved"))
    }

    @Test
    fun `a folder renamed twice before the process died reaches the device under its last name`() {
        device.addFile("dir/a.txt", "A")
        device.addFile("dir/.git/HEAD", "ref")
        watching()

        renamedUnsent("dir", "mid")
        renamedUnsent("mid", "last")

        nextOpenWatching()

        assertEquals(listOf("A", "ref"), settledOnDevice("last/a.txt", "last/.git/HEAD"))
        assertFalse(device.exists("dir"))
        assertFalse(device.exists("mid"))
        assertTrue(device.deleteCalls.isEmpty(), "a delete was sent: ${device.deleteCalls}")
    }

    @Test
    fun `a folder renamed before the process died to a name another app took on the device is left under both names`() {
        device.addFile("dir/a.txt", "A")
        watching()

        renamedUnsent("dir", "moved")
        device.addFile("moved/other.txt", "O")

        nextOpenWatching()

        assertEquals(listOf("A", "O"), settledOnDevice("dir/a.txt", "moved/other.txt"))
        assertEquals(1, device.count("moved"))
        assertTrue(device.deleteCalls.isEmpty(), "a delete was sent: ${device.deleteCalls}")
    }

    @Test
    fun `a folder renamed before the process died, every file in it then rewritten unheard, is renamed on the device`() {
        device.addFile("dir/a.txt", "A")
        watching()

        renamedUnsent("dir", "moved")
        File(mirror, "moved/a.txt").writeText("rewritten")

        nextOpenWatching()

        assertEquals(listOf("rewritten"), settledOnDevice("moved/a.txt"))
        assertEquals(listOf("moved"), device.childNames(""))
        assertTrue(device.deleteCalls.isEmpty(), "a delete was sent: ${device.deleteCalls}")
    }

    @Test
    fun `a folder renamed unheard with every file rewritten before the process died is left under both names where the folders carry no tag`() {
        device.addFile("dir/a.txt", "A")
        watching()

        assertTrue(File(mirror, "dir").renameTo(File(mirror, "moved")))
        File(mirror, "moved/a.txt").writeText("rewritten")

        nextOpenWatching()

        assertEquals(listOf("A", "rewritten"), settledOnDevice("dir/a.txt", "moved/a.txt"))
        assertEquals("A", File(mirror, "dir/a.txt").readText())
        assertEquals("rewritten", File(mirror, "moved/a.txt").readText())
        assertTrue(device.deleteCalls.isEmpty(), "a delete was sent: ${device.deleteCalls}")
    }

    @Test
    fun `a folder renamed unheard with every file rewritten before the process died is renamed on the device where the folders carry a tag`() {
        withFolderTags()
        device.addFile("dir/a.txt", "A")
        device.addFile("dir/.git/HEAD", "ref")
        watching()

        assertTrue(File(mirror, "dir").renameTo(File(mirror, "moved")))
        File(mirror, "moved/a.txt").writeText("rewritten")

        nextOpenWatching()

        assertEquals(listOf("rewritten", "ref"), settledOnDevice("moved/a.txt", "moved/.git/HEAD"))
        assertEquals(listOf("moved"), device.childNames(""))
        assertTrue(device.deleteCalls.isEmpty(), "a delete was sent: ${device.deleteCalls}")
    }

    @Test
    fun `a folder holding only what the open never read, renamed unheard before the process died, is renamed on the device where the folders carry a tag`() {
        withFolderTags()
        device.addFile("repo/.git/HEAD", "ref")
        device.addFile("keep.txt", "K")
        watching()

        assertTrue(File(mirror, "repo").renameTo(File(mirror, "repo2")))

        nextOpenWatching()

        assertEquals(listOf("ref"), settledOnDevice("repo2/.git/HEAD"))
        assertEquals(listOf("keep.txt", "repo2"), device.childNames("").sorted())
        assertTrue(device.deleteCalls.isEmpty(), "a delete was sent: ${device.deleteCalls}")
        noNotices()
    }

    @Test
    fun `a folder removed unheard, its number given to a folder made after, is not renamed where the folders carry a tag`() {
        val tags = withFolderTags()
        device.addFile("old/a.txt", "A")
        device.addFile("keep.txt", "K")
        watching()

        // `rm -r old; mkdir new`, where the number `old` gave up is given to `new`: it carries no tag.
        assertTrue(File(mirror, "old").renameTo(File(mirror, "new")))
        tags.forget(File(mirror, "new"))
        File(mirror, "new/a.txt").writeText("something else")

        nextOpenWatching()

        assertTrue(awaitTrue { engines.last().session.underway().isEmpty() }, "the engine was still sending")
        assertEquals(listOf("A", "something else"), settledOnDevice("old/a.txt", "new/a.txt"))
        assertTrue(device.deleteCalls.isEmpty(), "a delete was sent: ${device.deleteCalls}")
    }

    @Test
    fun `a folder renamed into one the next open cannot list is left under both names`() {
        device.addFile("dir/a.txt", "A")
        device.addFile("other/moved/y.txt", "Y")
        watching()
        File(mirror, "other").mkdirs()

        assertTrue(File(mirror, "other/moved").deleteRecursively())
        renamedUnsent("dir", "other/moved")
        // The first engine's own look at the device is done before the open's listing is made to fail.
        assertTrue(awaitTrue { first.session.underway().any { it.localPath == File(mirror, "other/moved").path } })
        val other = checkNotNull(device.find("other")).id
        // The open cannot list the folder; the provider answers again by the time anything is sent.
        var failed = false
        device.onListed = {
            if (it == other && !failed) {
                failed = true
                throw IOException("offline")
            }
        }

        val engine = nextOpenWatching()
        device.onListed = null
        assertTrue(failed, "precondition: the open did not try to list the folder")

        // Nothing is to happen, so the time a rescan would take to send a rename is given to it.
        Thread.sleep(500)
        assertTrue(awaitTrue { engine.session.underway().isEmpty() })
        assertEquals("A", device.text("dir/a.txt"), "the folder was renamed into a folder the open could not read")
        assertEquals("Y", device.text("other/moved/y.txt"))
        assertFalse(device.exists("other/moved/a.txt"), "the folder was merged into one the open could not read")
        assertEquals(1, device.count("other/moved"))
    }

    @Test
    fun `a delete the device refused at the next open is sent by the open after it`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        watching()
        deletedUnsent("b.txt")

        device.refuseDeletes = true
        nextOpen()
        device.refuseDeletes = false
        assertTrue(device.exists("b.txt"))
        assertEquals(listOf("b.txt"), refused, "the person was not told the delete was refused")
        assertEquals(setOf("b.txt"), pending(), "a delete the device refused was not kept for the next open")
        assertFalse(File(mirror, "b.txt").exists(), "the open copied back a file whose delete it was sending")

        nextOpen()

        assertFalse(device.exists("b.txt"), "the open after a refusal did not send the delete again")
        assertFalse(File(mirror, "b.txt").exists())
        assertEquals(emptySet<String>(), pending())
    }

    @Test
    fun `a delete whose provider stayed busy at the next open is sent by the open after it`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        watching()
        deletedUnsent("b.txt")
        val docUri = DocumentsContract.buildDocumentUriUsingTree(device.treeUri, checkNotNull(device.find("b.txt")).id)

        val claim = checkNotNull(SafSyncEngine.claimProviderMutation(docUri)) { "precondition: the provider was free" }
        try {
            nextOpen { it.providerClaimWaitMs = 50L }
        } finally {
            SafSyncEngine.releaseProviderMutation(claim)
        }
        assertTrue(device.exists("b.txt"))
        assertEquals(listOf("b.txt"), busy, "the person was not told the provider was busy")
        assertEquals(setOf("b.txt"), pending(), "a delete the provider was too busy for was not kept for the next open")

        nextOpen()

        assertFalse(device.exists("b.txt"), "the open after a busy provider did not send the delete again")
        assertEquals(emptySet<String>(), pending())
    }

    @Test
    fun `a removal no open could send is offered at three opens and let go at the fourth`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        watching()
        deletedUnsent("b.txt")

        // Each open leaves the removal to a replay that never runs, and keeps the row that vouches for the device's copy.
        repeat(SafSyncEngine.MAX_DELETE_TRIES) { open ->
            nextOpen(sending = false)
            assertFalse(File(mirror, "b.txt").exists(), "open ${open + 1} copied back a removal it was to send")
            assertEquals(open + 1, journal().getValue("b.txt").tries)
        }
        nextOpen(sending = false)

        assertEquals("B", File(mirror, "b.txt").readText(), "a removal no open could send was kept for ever")
        assertTrue(device.exists("b.txt"))
        assertEquals(emptySet<String>(), pending())
    }

    @Test
    fun `a file the open itself removed is fetched again when it comes back on the device`() {
        device.addFile("a.txt", "A")
        device.addFile("x.txt", "X")
        watching(holding = false)
        // Another app removes it, and the next open of the folder removes its copy, hearing the removal it made.
        device.removeElsewhere("x.txt")
        first.pauseWatching()
        runBlocking { first.initialSync(device.treeUri, mirror, recordChanges = true) { _, _ -> } }
        assertFalse(File(mirror, "x.txt").exists(), "precondition: the open removed the copy the device no longer lists")
        fire(FileObserver.DELETE, "x.txt")
        // The process dies before the watcher starts, and the file comes back on the device with the same bytes.
        device.addFile("x.txt", "X")

        nextOpen()

        assertEquals("X", device.text("x.txt"), "a file the open had removed itself was deleted when it came back")
        assertEquals("X", File(mirror, "x.txt").readText(), "a file back on the device was not fetched")
        assertTrue(device.deleteCalls.isEmpty())
        assertEquals(emptySet<String>(), pending())
    }

    @Test
    fun `an open that died while it kept both versions of a file deletes nothing at the next open`() {
        device.addFile("a.txt", "A")
        device.addFile("x.txt", "X")
        watching(holding = false)
        first.pauseWatching()
        // Changed on both sides while the folder was closed: the open keeps one of them under another name.
        File(mirror, "x.txt").writeText("edited in the editor")
        device.editElsewhere("x.txt", "edited elsewhere")
        val died = runCatching {
            runBlocking {
                first.initialSync(device.treeUri, mirror, recordChanges = true) { done, total ->
                    if (done == total) throw IllegalStateException("the process died")
                }
            }
        }
        assertTrue(died.isFailure, "precondition: the open was cut short")

        nextOpen()

        assertTrue(device.deleteCalls.isEmpty(), "what the open moved for itself was taken for a removal")
        assertTrue(
            device.childNames("").any { device.text(it) == "edited elsewhere" },
            "the device's version was lost: ${device.childNames("")}",
        )
        assertEquals(emptySet<String>(), pending())
    }

    @Test
    fun `a folder rename that lands takes the departure's line with it`() {
        device.addFile("dir/a.txt", "A")
        first.monotonicClock = { 0L }
        watching(holding = false)

        assertTrue(File(mirror, "dir").renameTo(File(mirror, "moved")))
        fire(FileObserver.MOVED_FROM or SafSyncEngine.IN_ISDIR, "dir")
        fire(FileObserver.MOVED_TO or SafSyncEngine.IN_ISDIR, "moved")

        assertTrue(awaitTrue { device.exists("moved/a.txt") }, "precondition: the rename reached the device")
        assertTrue(awaitTrue { pending().isEmpty() }, "a departure a rename claimed was left in the journal: ${pending()}")
    }

    // The kernel's queue of file events drops what comes once it is full, and `FileObserver` never says so: three
    // programs renaming files in a folder a switch had left, while another folder opened, lost the events of three of
    // the four files deleted meanwhile, and the next open copied those three back. [EventQueueProbe] tells of the loss.

    @Test
    fun `a file deleted while a switch had left the folder and the kernel dropped its event is deleted on the device at the next open`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        probing()
        watching(holding = false)
        first.pauseWatching()

        assertTrue(File(mirror, "b.txt").delete())
        eventsLost()
        otherFolderWatched()
        assertEquals(emptySet<String>(), pending(), "the copy was read before the events queued for the folder had arrived")
        probesArrive()
        assertEquals(setOf("b.txt"), pending(), "the removal whose event was lost was not written down")
        first.pauseWatching()

        nextOpen()

        assertFalse(device.exists("b.txt"), "the file whose event the kernel dropped was left on the device")
        assertFalse(File(mirror, "b.txt").exists(), "the next open copied the deleted file back")
        assertEquals("A", device.text("a.txt"))
        assertEquals(emptySet<String>(), pending())
        noNotices()
    }

    @Test
    fun `a file missing from the folder a switch had left is copied back when no event of it was lost`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        probing()
        // Lost before this folder was watched, which is no loss of the switch's recording of it.
        eventsLost()
        watching(holding = false)
        first.pauseWatching()

        // Gone without an event while none was lost: nothing says the person removed it, as for a folder past the cap.
        assertTrue(File(mirror, "b.txt").delete())
        otherFolderWatched()
        probesArrive()
        first.pauseWatching()
        assertEquals(emptySet<String>(), pending(), "a removal was written down though no event was lost")

        nextOpen()

        assertEquals("B", device.text("b.txt"))
        assertEquals("B", File(mirror, "b.txt").readText(), "the next open did not copy the file back")
    }

    @Test
    fun `a folder deleted while a switch had left the folder and its events were lost is deleted on the device at the next open`() {
        device.addFile("dir/a.txt", "A")
        device.addFile("dir/sub/b.txt", "B")
        device.addFile("keep.txt", "K")
        probing()
        watching(holding = false)
        first.pauseWatching()

        assertTrue(File(mirror, "dir").deleteRecursively())
        eventsLost()
        otherFolderWatched()
        probesArrive()
        // Its files too, as the watcher hears them: a folder delete the device declines leaves them where they are.
        assertEquals(setOf("dir/a.txt", "dir/sub/b.txt", "dir"), pending(), "the folder whose events were lost was not written down")
        first.pauseWatching()

        nextOpen()

        assertFalse(device.exists("dir"), "the folder whose events the kernel dropped was left on the device")
        assertFalse(File(mirror, "dir").exists(), "the next open copied the deleted folder back")
        assertEquals("K", device.text("keep.txt"))
        assertEquals(emptySet<String>(), pending())
        noNotices()
    }

    @Test
    fun `a folder deleted while a switch had left the folder and its events were lost loses its files on the device and keeps what no open read`() {
        device.addFile("dir/a.txt", "A")
        device.addFile("dir/.git/HEAD", "ref")
        device.addFile("keep.txt", "K")
        probing()
        watching(holding = false)
        first.pauseWatching()

        assertTrue(File(mirror, "dir").deleteRecursively())
        eventsLost()
        otherFolderWatched()
        probesArrive()
        first.pauseWatching()

        nextOpen()

        assertTrue(awaitTrue { !device.exists("dir/a.txt") }, "the file of the folder deleted while its events were lost was left on the device")
        assertFalse(File(mirror, "dir/a.txt").exists(), "the next open copied the deleted file back")
        assertEquals("ref", device.text("dir/.git/HEAD"))
        assertEquals("K", device.text("keep.txt"))
        assertTrue(awaitTrue { kept == listOf("dir") }, "the folder holding what no open read was not kept and said so: $kept")
        assertTrue(awaitTrue { pending().isEmpty() }, "the declined folder was left for later opens to offer again: ${pending()}")
        assertTrue(refused.isEmpty() && busy.isEmpty(), "told $refused $busy")
    }

    @Test
    fun `a folder deleted and made again while a switch had left the folder and its events were lost loses its files on the device and stays`() {
        device.addFile("dir/a.txt", "A")
        device.addFile("dir/sub/b.txt", "B")
        device.addFile("keep.txt", "K")
        probing()
        watching(holding = false)
        first.pauseWatching()

        assertTrue(removedAndMadeAgain("dir"))
        eventsLost()
        otherFolderWatched()
        probesArrive()
        // Not the folder itself, which something stands at again, and which the next open would let go.
        assertEquals(setOf("dir/a.txt", "dir/sub/b.txt", "dir/sub"), pending(), "what the folder held was not written down")
        first.pauseWatching()

        nextOpen()

        assertFalse(device.exists("dir/a.txt"), "a file of the folder removed while its events were lost was left on the device")
        assertFalse(device.exists("dir/sub"), "a folder of the folder removed while its events were lost was left on the device")
        assertEquals(true, device.find("dir")?.isDirectory, "the folder made again under its name was taken off the device")
        assertFalse(File(mirror, "dir/a.txt").exists(), "the next open copied a removed file back")
        assertEquals("K", device.text("keep.txt"))
        assertEquals(emptySet<String>(), pending())
        noNotices()
    }

    @Test
    fun `a file whose delete the device declined is not tried again when events were lost later`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        probing()
        watching(holding = false)

        device.editElsewhere("b.txt", "another app's edit")
        assertTrue(File(mirror, "b.txt").delete())
        fire(FileObserver.DELETE, "b.txt")
        assertTrue(awaitTrue { kept == listOf("b.txt") }, "precondition: the delete of a file another app changed was not declined: $kept")
        assertTrue(awaitTrue { pending().isEmpty() }, "precondition: the declined delete was left in the journal: ${pending()}")

        // Events are lost later in the same watch, and the rescan that follows reads the folder again.
        first.reconcileAfterOverflow(mirror, device.treeUri, first.session)
        assertTrue(awaitTrue { first.session.underway().isEmpty() }, "the rescan's work was never done")

        assertEquals(listOf("b.txt"), kept, "the delete the device declined was tried again and told of again")
        assertEquals("another app's edit", device.text("b.txt"))
        assertTrue(device.deleteCalls.isEmpty(), "a delete was sent: ${device.deleteCalls}")
        assertEquals(emptySet<String>(), pending())
    }

    @Test
    fun `a folder the watcher declined to delete is not tried again when events were lost later`() {
        device.addFile("dir/a.txt", "A")
        device.addFile("dir/b.txt", "B")
        device.addFile("dir/.git/HEAD", "ref")
        device.addFile("keep.txt", "K")
        watching(holding = false)

        assertTrue(File(mirror, "dir").deleteRecursively())
        // The event of dir/b.txt never comes.
        fire(FileObserver.DELETE, "dir/a.txt")
        fire(FileObserver.DELETE or SafSyncEngine.IN_ISDIR, "dir")
        assertTrue(awaitTrue { !device.exists("dir/a.txt") }, "precondition: the file's delete was not sent")
        assertTrue(awaitTrue { kept == listOf("dir") }, "precondition: the folder holding what no open read was not kept: $kept")

        // Events are lost later in the same watch, and the rescan that follows reads the folder again.
        first.reconcileAfterOverflow(mirror, device.treeUri, first.session)
        assertTrue(awaitTrue { !device.exists("dir/b.txt") }, "the rescan did not send the delete whose event was lost")
        assertTrue(awaitTrue { first.session.underway().isEmpty() }, "the rescan's work was never done")

        assertEquals(listOf("dir"), kept, "the folder declined once was tried again and told of again")
        assertEquals("ref", device.text("dir/.git/HEAD"))
        assertEquals("K", device.text("keep.txt"))
        assertEquals(emptySet<String>(), pending())
    }

    @Test
    fun `a file the watcher declined to delete for what the open could not read is not tried again when events were lost later`() {
        device.addFile("a.txt", "A")
        val b = device.addFile("b.txt", "B")
        runBlocking { first.initialSync(device.treeUri, mirror) { _, _ -> } }
        // Another app changes the file, and the open that follows cannot read it.
        device.editElsewhere("b.txt", "another app's edit")
        device.onRead = { if (it == b) throw IOException("offline") }
        watching(holding = false)
        device.onRead = null

        assertTrue(File(mirror, "b.txt").delete())
        fire(FileObserver.DELETE, "b.txt")
        assertTrue(awaitTrue { kept == listOf("b.txt") }, "precondition: the delete of a file the open could not read was not declined: $kept")

        // Events are lost later in the same watch, and the rescan that follows reads the folder again.
        first.reconcileAfterOverflow(mirror, device.treeUri, first.session)
        assertTrue(awaitTrue { first.session.underway().isEmpty() }, "the rescan's work was never done")

        assertEquals(listOf("b.txt"), kept, "the delete declined once was tried again and told of again")
        assertEquals("another app's edit", device.text("b.txt"))
        assertTrue(device.deleteCalls.isEmpty(), "a delete was sent: ${device.deleteCalls}")
        assertEquals(emptySet<String>(), pending())
    }

    @Test
    fun `a folder the watcher declined to delete for what the open could not list is not tried again when events were lost later`() {
        device.addFile("sub/a.txt", "A")
        device.addFile("keep.txt", "K")
        runBlocking { first.initialSync(device.treeUri, mirror) { _, _ -> } }
        val sub = checkNotNull(device.find("sub")).id
        device.onListed = { if (it == sub) throw IOException("offline") }
        watching(holding = false)
        device.onListed = null

        assertTrue(File(mirror, "sub").deleteRecursively())
        fire(FileObserver.DELETE, "sub/a.txt")
        fire(FileObserver.DELETE or SafSyncEngine.IN_ISDIR, "sub")
        assertTrue(awaitTrue { "sub" in kept && first.session.underway().isEmpty() }, "precondition: the folder no open listed was not kept: $kept")
        val told = kept.toList()

        // Events are lost later in the same watch, and the rescan that follows reads the folder again.
        first.reconcileAfterOverflow(mirror, device.treeUri, first.session)
        assertTrue(awaitTrue { first.session.underway().isEmpty() }, "the rescan's work was never done")

        assertEquals(told, kept, "what was declined once was tried again and told of again")
        assertEquals("A", device.text("sub/a.txt"))
        assertTrue(device.deleteCalls.isEmpty(), "a delete was sent: ${device.deleteCalls}")
        assertEquals(emptySet<String>(), pending())
    }

    @Test
    fun `a file the watcher declined to delete is not written down again when events were lost later`() {
        device.addFile("sub/a.txt", "A")
        device.addFile("sub/b.txt", "B")
        device.addFile("keep.txt", "K")
        runBlocking { first.initialSync(device.treeUri, mirror) { _, _ -> } }
        probing()
        // The open cannot list the folder, so a delete inside it is declined for what the folder may hold unread.
        val sub = checkNotNull(device.find("sub")).id
        device.onListed = { if (it == sub) throw IOException("offline") }
        watching(holding = false)
        device.onListed = null

        assertTrue(File(mirror, "sub/b.txt").delete())
        fire(FileObserver.DELETE, "sub/b.txt")
        assertTrue(awaitTrue { kept == listOf("b.txt") }, "precondition: the delete inside a folder no open read was not declined: $kept")
        assertTrue(awaitTrue { pending().isEmpty() }, "the declined delete was left for later opens to offer again: ${pending()}")

        eventsLost()
        first.pauseWatching()
        otherFolderWatched()
        probesArrive()
        assertEquals(emptySet<String>(), pending(), "the declined delete was written down as one the lost events may have taken")
        first.pauseWatching()

        nextOpen()

        assertEquals("B", device.text("sub/b.txt"), "a delete declined once was made by a later open")
        assertEquals("B", File(mirror, "sub/b.txt").readText(), "the next open did not bring the declined file back")
        assertEquals(listOf("b.txt"), kept, "the declined delete was tried again and told of again")
        assertEquals(emptySet<String>(), pending())
    }

    @Test
    fun `a folder renamed while a switch had left the folder and its events were lost is renamed on the device at the next open`() {
        device.addFile("dir/x.txt", "X")
        device.addFile("dir/.git/HEAD", "ref")
        device.addFile("keep.txt", "K")
        probing()
        watching(holding = false)
        first.pauseWatching()

        // Its files sent as deletes would leave the device the folder's `.git`, which nothing writes back, alone.
        assertTrue(File(mirror, "dir").renameTo(File(mirror, "moved")))
        eventsLost()
        otherFolderWatched()
        probesArrive()
        assertFalse("dir/x.txt" in pending(), "a file of the folder renamed while events were lost was written down as removed")
        first.pauseWatching()

        nextOpenWatching()

        assertEquals(listOf("X", "ref", "K"), settledOnDevice("moved/x.txt", "moved/.git/HEAD", "keep.txt"))
        assertFalse(device.exists("dir"), "the device kept the folder under its old name")
        assertTrue(device.deleteCalls.isEmpty(), "a delete was sent for the renamed folder: ${device.deleteCalls}")
    }

    @Test
    fun `a file deleted while a switch had left the folder is deleted on the device when the folder opens before its events arrived`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        probing()
        first.fenceWaitMs = 50
        watching(holding = false)
        first.pauseWatching()

        // The events queued for the folder have not arrived when it opens again: none of them can be shown not lost.
        assertTrue(File(mirror, "b.txt").delete())
        runBlocking { first.initialSync(device.treeUri, mirror, recordChanges = true) { _, _ -> } }
        first.replayChangesDuringOpen(checkNotNull(first.takeChangesDuringOpen(mirror)), mirror, device.treeUri)
        first.runWriteBackLoop { false }

        assertFalse(device.exists("b.txt"), "the file deleted before the folder's events arrived was left on the device")
        assertFalse(File(mirror, "b.txt").exists(), "opening the folder again copied the deleted file back")
        assertEquals(emptySet<String>(), pending())
        noNotices()
    }

    @Test
    fun `a file deleted while the folder was watched and the kernel dropped its event is deleted on the device`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        probing()
        watching(holding = false)

        assertTrue(File(mirror, "b.txt").delete())
        eventsLost()

        assertTrue(awaitTrue { !device.exists("b.txt") }, "the file whose event the kernel dropped was left on the device")
        assertEquals("A", device.text("a.txt"))
        assertTrue(awaitTrue { pending().isEmpty() }, "the removal sent was left in the journal: ${pending()}")
        noNotices()
        first.stopWatching()
        probesArrive()
        first.shutdown()
        assertFalse(probeDir.exists(), "the probe outlived the engine's teardown")
    }

    @Test
    fun `a file deleted while the folder was watched, whose rescan a switch cut short, is deleted on the device at the next open`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        probing()
        watching(holding = false)

        // A rescan is already waiting when the loss shows, and the switch comes before it runs.
        assertTrue(File(mirror, "b.txt").delete())
        first.session.overflowPending.set(true)
        eventsLost()
        first.pauseWatching()
        otherFolderWatched()
        probesArrive()
        assertEquals(setOf("b.txt"), pending(), "the removal the cut rescan would have found was not written down")
        first.pauseWatching()

        nextOpen()

        assertFalse(device.exists("b.txt"), "the file whose event the kernel dropped was left on the device")
        assertFalse(File(mirror, "b.txt").exists(), "the next open copied the deleted file back")
        assertEquals(emptySet<String>(), pending())
        noNotices()
    }

    @Test
    fun `a file missing once the open was done is copied back when no event of it was lost`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        probing()
        // Lost before this folder opened, which is no loss of the open's recording.
        eventsLost()
        runBlocking { first.initialSync(device.treeUri, mirror, recordChanges = true) { _, _ -> } }

        assertTrue(File(mirror, "b.txt").delete())
        first.startWatching(mirror, device.treeUri)
        first.stopWatching()
        probesArrive()
        assertEquals(emptySet<String>(), pending(), "a removal was written down though no event was lost")

        nextOpen()

        assertEquals("B", device.text("b.txt"))
        assertEquals("B", File(mirror, "b.txt").readText(), "the next open did not copy the file back")
    }

    @Test
    fun `a file deleted while an open that then failed ran, its event lost, is deleted on the device at the next open`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        probing()
        runBlocking { first.initialSync(device.treeUri, mirror) { _, _ -> } }

        val failure = runCatching {
            runBlocking {
                first.initialSync(device.treeUri, mirror, recordChanges = true) { _, _ ->
                    if (File(mirror, "b.txt").delete()) {
                        eventsLost()
                        throw IllegalStateException("the provider went away")
                    }
                }
            }
        }.exceptionOrNull()
        assertEquals("the provider went away", failure?.message, "precondition: the open did not fail as arranged")
        probesArrive()
        // The mark made as the open began tells it from what the copy already lacked, so it is written down.
        assertEquals(setOf("b.txt"), pending(), "the removal made while the open that failed ran was not written down")

        nextOpen()

        assertFalse(device.exists("b.txt"), "the file deleted while the open ran was left on the device")
        assertFalse(File(mirror, "b.txt").exists(), "the next open copied the deleted file back")
        assertEquals(emptySet<String>(), pending())
        noNotices()
    }

    @Test
    fun `a file deleted once the open was done, its event lost, is deleted on the device at the next open though no watcher took over`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        probing()
        runBlocking { first.initialSync(device.treeUri, mirror, recordChanges = true) { _, _ -> } }

        // A stop ends the open's recording before any watcher takes it over.
        assertTrue(File(mirror, "b.txt").delete())
        eventsLost()
        first.stopWatching()
        probesArrive()
        assertEquals(setOf("b.txt"), pending(), "the removal the open's recording lost was not written down")

        nextOpen()

        assertFalse(device.exists("b.txt"), "the file whose event the kernel dropped was left on the device")
        assertFalse(File(mirror, "b.txt").exists(), "the next open copied the deleted file back")
        assertEquals(emptySet<String>(), pending())
        noNotices()
    }

    @Test
    fun `a file deleted once the open was done, whose event the kernel dropped, is deleted on the device when the watcher takes over`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        probing()
        var unsent = 0
        first.onOpenChangesUnsent = { _, _ -> unsent++ }
        runBlocking { first.initialSync(device.treeUri, mirror, recordChanges = true) { _, _ -> } }

        assertTrue(File(mirror, "b.txt").delete())
        eventsLost()
        first.startWatching(mirror, device.treeUri)

        assertTrue(awaitTrue { !device.exists("b.txt") }, "the file whose event the open's recording lost was left on the device")
        assertTrue(awaitTrue { pending().isEmpty() }, "the removal sent was left in the journal: ${pending()}")
        assertEquals(0, unsent, "the lost events were told of as changes not sent, though the rescan sends them")
        noNotices()
    }

    @Test
    fun `a folder deleted while a switch that failed had left the folder, its events lost, is deleted on the device at the next open`() {
        device.addFile("dir/a.txt", "A")
        device.addFile("dir/b.txt", "B")
        device.addFile("keep.txt", "K")
        probing()
        watching(holding = false)
        first.pauseWatching()

        assertTrue(File(mirror, "dir").deleteRecursively())
        eventsLost()
        // The other folder did not open, which left the cache speaking for it, and this folder's watcher is put back.
        first.resetCache(mockk(relaxed = true))
        first.startWatching(mirror, device.treeUri)
        assertTrue(awaitTrue { "dir" in pending() }, "the folder whose events the switch's recording lost was not written down")
        first.stopWatching()

        nextOpen()

        assertFalse(device.exists("dir"), "the folder whose events the kernel dropped was left on the device")
        assertFalse(File(mirror, "dir").exists(), "the next open copied the deleted folder back")
        assertEquals("K", device.text("keep.txt"))
        assertEquals(emptySet<String>(), pending())
        noNotices()
    }

    @Test
    fun `a file deleted after a switch that failed put the watcher back, its event lost, is deleted on the device at the next open`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        probing()
        watching(holding = false)
        first.pauseWatching()
        first.resetCache(mockk(relaxed = true))
        first.startWatching(mirror, device.treeUri)

        // The cache the failed switch emptied does not know the document, so the rescan cannot send its delete now.
        assertTrue(File(mirror, "b.txt").delete())
        eventsLost()
        assertTrue(awaitTrue { "b.txt" in pending() }, "the removal the rescan cannot send was not written down")
        first.stopWatching()

        nextOpen()

        assertFalse(device.exists("b.txt"), "the file whose event the kernel dropped was left on the device")
        assertFalse(File(mirror, "b.txt").exists(), "the next open copied the deleted file back")
        assertEquals(emptySet<String>(), pending())
        noNotices()
    }

    @Test
    fun `a file deleted as the folder closed, whose event arrives after the watcher stopped, is deleted on the device at the next open`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        watching()

        // The kernel had queued the event before the stop, and hands it to the watch once the watcher has stopped.
        assertTrue(File(mirror, "b.txt").delete())
        first.shutdown()
        fire(FileObserver.DELETE, "b.txt")
        assertEquals(setOf("b.txt"), pending(), "the removal heard after the stop was not written down")

        nextOpen()

        assertFalse(device.exists("b.txt"), "the file deleted as the folder closed was left on the device")
        assertFalse(File(mirror, "b.txt").exists(), "the next open copied the deleted file back")
        assertEquals(emptySet<String>(), pending())
        noNotices()
    }

    @Test
    fun `a folder deleted as the folder closed, whose events arrive after the watcher stopped, is deleted on the device at the next open`() {
        device.addFile("dir/a.txt", "A")
        device.addFile("keep.txt", "K")
        watching()

        // Its identity goes with its line, which is what tells the next open it was not renamed.
        assertTrue(File(mirror, "dir").deleteRecursively())
        first.shutdown()
        fire(FileObserver.DELETE, "dir/a.txt")
        fire(FileObserver.DELETE or SafSyncEngine.IN_ISDIR, "dir")
        assertEquals(setOf("dir/a.txt", "dir"), pending(), "the removals heard after the stop were not written down")

        nextOpen()

        assertFalse(device.exists("dir"), "the folder deleted as the folder closed was left on the device")
        assertFalse(File(mirror, "dir").exists(), "the next open copied the deleted folder back")
        assertEquals("K", device.text("keep.txt"))
        assertEquals(emptySet<String>(), pending())
        noNotices()
    }

    @Test
    fun `a file deleted before the folder closed, whose event the kernel dropped, is deleted on the device at the next open`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        val queue = probing()
        watching()

        // The loss shows only once the folder has closed: the probe written before the close never arrives.
        assertTrue(File(mirror, "b.txt").delete())
        repeat(EventQueueProbe.PROBE_EVERY.toInt()) { queue.delivered() }
        first.shutdown()
        assertEquals(emptySet<String>(), pending(), "the copy was read before the events queued for the folder had arrived")
        arrive(probes().last())
        assertEquals(setOf("b.txt"), pending(), "the removal whose event was lost was not written down")
        assertFalse(probeDir.exists(), "the probe outlived the engine's teardown")

        nextOpen()

        assertFalse(device.exists("b.txt"), "the file whose event the kernel dropped was left on the device")
        assertFalse(File(mirror, "b.txt").exists(), "the next open copied the deleted file back")
        assertEquals(emptySet<String>(), pending())
        noNotices()
    }

    // A process that dies while a folder is watched takes the events still in the kernel's queue with it, and the
    // probe on its way: the folder's mark tells the next open, which writes down what the copy no longer holds.

    private val markDir by lazy { File(filesDir, SafSyncEngine.WATCH_MARK_DIR) }

    /**
     * `rm -r` of the folder at [path] and a `mkdir` there, unheard. The old folder goes out of the mirror and is not deleted:
     * Linux may give the number of a deleted one to the next, and that of a folder in it reads as a rename where none has a tag.
     */
    private fun removedAndMadeAgain(path: String) =
        File(mirror, path).renameTo(File(root, "removed")) && File(mirror, path).mkdir()

    private fun marks(): List<String> = markDir.list().orEmpty().filter { it.startsWith("${mirror.name}.") }

    @Test
    fun `a file deleted while the folder was watched is deleted on the device at the next open after the process died`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        watching()
        val mark = marks().single()

        // Its event never reaches the watcher: the process dies with it in the kernel's queue.
        assertTrue(File(mirror, "b.txt").delete())
        nextOpen()

        assertFalse(device.exists("b.txt"), "the file deleted before the process died was left on the device")
        assertFalse(File(mirror, "b.txt").exists(), "the next open copied the deleted file back")
        assertEquals("A", device.text("a.txt"))
        assertEquals(emptySet<String>(), pending())
        assertFalse(mark in marks(), "the mark the dead process left outlived the open that read it")
        noNotices()
    }

    @Test
    fun `a folder moved out of one removed after it, unheard before the process died, is moved on the device with its history`() {
        device.addFile("p/p.txt", "P")
        device.addFile("p/a/pa.txt", "PA")
        device.addFile("p/a/.git/HEAD", "ref")
        device.addFile("keep.txt", "K")
        watching()

        // Their events never reach the watcher: the process dies with them in the kernel's queue.
        assertTrue(File(mirror, "p/a").renameTo(File(mirror, "q")))
        assertTrue(File(mirror, "p/p.txt").delete())
        assertTrue(File(mirror, "p").delete())
        nextOpenWatching()

        assertEquals(listOf("PA", "ref"), settledOnDevice("q/pa.txt", "q/.git/HEAD"), "the folder moved out lost what the open never read")
        assertFalse(device.exists("p"), "the folder removed stayed on the device")
        assertEquals("K", device.text("keep.txt"))
        noNotices()
    }

    @Test
    fun `a folder moved out of one moved out of one removed after them, unheard before the process died, is moved on the device with its history`() {
        device.addFile("p/p.txt", "P")
        device.addFile("p/a/pa.txt", "PA")
        device.addFile("p/a/b/pb.txt", "PB")
        device.addFile("p/a/b/.git/HEAD", "ref")
        watching()

        assertTrue(File(mirror, "p/a/b").renameTo(File(mirror, "r")))
        assertTrue(File(mirror, "p/a").renameTo(File(mirror, "q")))
        assertTrue(File(mirror, "p/p.txt").delete())
        assertTrue(File(mirror, "p").delete())
        nextOpenWatching()

        assertEquals(
            listOf("PB", "ref", "PA"),
            settledOnDevice("r/pb.txt", "r/.git/HEAD", "q/pa.txt"),
            "the folder moved out lost what the open never read",
        )
        assertFalse(device.exists("q/b"), "the folder moved out stayed on the device inside the one it left")
        assertFalse(device.exists("p"), "the folder removed stayed on the device")
        noNotices()
    }

    @Test
    fun `a folder moved out of one moved out of one renamed after them, unheard before the process died, is moved on the device with its history`() {
        device.addFile("p/p.txt", "P")
        device.addFile("p/a/pa.txt", "PA")
        device.addFile("p/a/b/pb.txt", "PB")
        device.addFile("p/a/b/.git/HEAD", "ref")
        watching()

        assertTrue(File(mirror, "p/a/b").renameTo(File(mirror, "r")))
        assertTrue(File(mirror, "p/a").renameTo(File(mirror, "q")))
        assertTrue(File(mirror, "p").renameTo(File(mirror, "w")))
        nextOpenWatching()

        assertEquals(
            listOf("P", "PA", "PB", "ref"),
            settledOnDevice("w/p.txt", "q/pa.txt", "r/pb.txt", "r/.git/HEAD"),
            "a folder moved out lost what the open never read",
        )
        assertFalse(device.exists("w/a"), "the folder moved out stayed on the device inside the one it left")
        assertFalse(device.exists("q/b"), "the folder moved out stayed on the device inside the one it left")
        assertFalse(device.exists("p"), "the folder renamed stayed on the device under its old name")
        noNotices()
    }

    @Test
    fun `a folder moved out of one that was moved out of one before, all unheard before the process died, is moved on the device with its history`() {
        device.addFile("p/p.txt", "P")
        device.addFile("p/a/pa.txt", "PA")
        device.addFile("p/a/b/pb.txt", "PB")
        device.addFile("p/a/b/.git/HEAD", "ref")
        watching()

        assertTrue(File(mirror, "p/a").renameTo(File(mirror, "q")))
        assertTrue(File(mirror, "q/b").renameTo(File(mirror, "r")))
        assertTrue(File(mirror, "p/p.txt").delete())
        assertTrue(File(mirror, "p").delete())
        nextOpenWatching()

        assertEquals(
            listOf("PB", "ref", "PA"),
            settledOnDevice("r/pb.txt", "r/.git/HEAD", "q/pa.txt"),
            "a folder moved out lost what the open never read",
        )
        assertFalse(device.exists("q/b"), "the folder moved out stayed on the device inside the one it left")
        assertFalse(device.exists("p"), "the folder removed stayed on the device")
        noNotices()
    }

    @Test
    fun `a folder moved out of one renamed after it, unheard before the process died, is moved on the device with its history`() {
        device.addFile("x/x.txt", "X")
        device.addFile("x/y/y.txt", "Y")
        device.addFile("x/y/.git/HEAD", "ref")
        device.addFile("keep.txt", "K")
        watching()

        assertTrue(File(mirror, "x/y").renameTo(File(mirror, "z")))
        assertTrue(File(mirror, "x").renameTo(File(mirror, "w")))
        nextOpenWatching()

        assertEquals(
            listOf("X", "Y", "ref"),
            settledOnDevice("w/x.txt", "z/y.txt", "z/.git/HEAD"),
            "the folder moved out lost what the open never read",
        )
        assertFalse(device.exists("x"), "the folder renamed stayed on the device under its old name")
        assertFalse(device.exists("w/y"), "the folder moved out stayed on the device inside the one it left")
        assertEquals(listOf("keep.txt", "w", "z"), device.childNames("").sorted())
        noNotices()
    }

    @Test
    fun `a folder removed in one and the one renamed right after, both heard, is removed on the device at the new name`() {
        device.addFile("repo/a.txt", "A")
        device.addFile("repo/.git/config", "history")
        device.addDir("repo/empty")
        watching(holding = false)

        // The write-back thread is behind the watcher: the delete waits in the queue while the rename is claimed.
        first.session.holdTaking()
        assertTrue(File(mirror, "repo/empty").delete())
        fire(FileObserver.DELETE or SafSyncEngine.IN_ISDIR, "repo/empty")
        assertTrue(File(mirror, "repo").renameTo(File(mirror, "repo2")))
        fire(FileObserver.MOVED_FROM or SafSyncEngine.IN_ISDIR, "repo")
        fire(FileObserver.MOVED_TO or SafSyncEngine.IN_ISDIR, "repo2")
        first.session.releaseTaking()

        assertEquals(listOf("A", "history"), settledOnDevice("repo2/a.txt", "repo2/.git/config"))
        assertFalse(device.exists("repo2/empty"), "the folder removed stayed on the device inside the one renamed")
        assertFalse(device.exists("repo"), "the folder renamed stayed on the device under its old name")
        noNotices()
    }

    @Test
    fun `a folder removed before the claim of the rename of the folder above it, sent after, is removed on the device`() {
        device.addFile("repo/a.txt", "A")
        device.addDir("repo/empty")
        watching(holding = false)

        first.session.holdTaking()
        assertTrue(File(mirror, "repo/empty").delete())
        fire(FileObserver.DELETE or SafSyncEngine.IN_ISDIR, "repo/empty")
        assertTrue(
            awaitTrue { first.session.underway().any { it.type == SyncType.DELETE && it.localPath == File(mirror, "repo/empty").path } },
            "precondition: the delete was not queued",
        )
        // What the claim of a rename of repo does to the cache while the delete waits for the write-back thread.
        first.forgetCachedSubtree(device.treeUri, "repo", first.session)
        first.session.releaseTaking()

        assertTrue(awaitTrue { !device.exists("repo/empty") }, "the folder removed stayed on the device: ${device.childNames("repo")}")
        assertEquals("A", device.text("repo/a.txt"))
        noNotices()
    }

    @Test
    fun `a folder moved out of one removed after it, both heard, is moved on the device with its history where the removed one holds more unread`() {
        device.addFile("p/a/pa.txt", "PA")
        device.addFile("p/a/.git/HEAD", "ref")
        device.addFile("p/other/.git/HEAD", "other")
        watching(holding = false)

        // The write-back thread is behind the watcher: the removal is declined for what p holds before the rename runs.
        first.session.holdTaking()
        assertTrue(File(mirror, "p/a").renameTo(File(mirror, "q")))
        fire(FileObserver.MOVED_FROM or SafSyncEngine.IN_ISDIR, "p/a")
        fire(FileObserver.MOVED_TO or SafSyncEngine.IN_ISDIR, "q")
        assertTrue(File(mirror, "p/other").delete())
        fire(FileObserver.DELETE or SafSyncEngine.IN_ISDIR, "p/other")
        assertTrue(File(mirror, "p").delete())
        fire(FileObserver.DELETE or SafSyncEngine.IN_ISDIR, "p")
        first.session.releaseTaking()

        assertEquals(listOf("PA", "ref"), settledOnDevice("q/pa.txt", "q/.git/HEAD"), "the folder moved out lost what the open never read")
        assertFalse(device.exists("p/a"), "the folder moved out stayed on the device inside the one removed")
        assertEquals("other", device.text("p/other/.git/HEAD"), "the folder removed lost what the open never read")
    }

    @Test
    fun `a folder removed in one renamed, unheard before the process died, is removed on the device at the new name`() {
        device.addFile("repo/a.txt", "A")
        device.addFile("repo/.git/config", "history")
        device.addDir("repo/empty")
        watching()

        assertTrue(File(mirror, "repo").renameTo(File(mirror, "repo2")))
        assertTrue(File(mirror, "repo2/empty").delete())
        nextOpenWatching()

        assertEquals(listOf("A", "history"), settledOnDevice("repo2/a.txt", "repo2/.git/config"))
        assertFalse(device.exists("repo2/empty"), "the folder removed stayed on the device inside the one renamed")
        assertFalse(device.exists("repo"), "the folder renamed stayed on the device under its old name")
        noNotices()
    }

    @Test
    fun `a file deleted during a switch is deleted on the device at the next open when the process died before its probe came back`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        probing()
        watching(holding = false)
        first.pauseWatching()

        assertTrue(File(mirror, "b.txt").delete())
        otherFolderWatched()
        // The process dies here, the probe after the folder's events still on its way.
        assertEquals(emptySet<String>(), pending(), "precondition: the removal was written down before its probe came back")
        nextOpen()

        assertFalse(device.exists("b.txt"), "the file deleted before the process died was left on the device")
        assertFalse(File(mirror, "b.txt").exists(), "the next open copied the deleted file back")
        assertEquals(emptySet<String>(), pending())
        noNotices()
    }

    @Test
    fun `a folder's mark goes from the open to the watcher, through a switch and back, and leaves with the watch's end`() {
        device.addFile("a.txt", "A")
        probing()
        runBlocking { first.initialSync(device.treeUri, mirror, recordChanges = true) { _, _ -> } }
        val mark = marks().single()
        first.startWatching(mirror, device.treeUri)
        assertEquals(listOf(mark), marks(), "the watcher did not take over the open's mark")

        first.pauseWatching()
        assertEquals(listOf(mark), marks(), "the switch did not carry the folder's mark")
        // The other folder did not open, and the watcher is put back.
        first.startWatching(mirror, device.treeUri)
        assertEquals(listOf(mark), marks(), "the watcher put back did not keep the folder's mark")

        first.stopWatching()
        assertEquals(listOf(mark), marks(), "the mark went before the events queued for the folder had arrived")
        probesArrive()
        assertEquals(emptyList<String>(), marks(), "the mark outlived the watch's end")
    }

    // The record keeps rows that name no copy for reasons of its own, and the mark says which, so a death leaves
    // nothing to be sent that the person did not remove.

    /** The length the record's row of [path] names, or null where it has none. */
    private fun recordedLength(path: String): Long? =
        File(mirror.path + SafSyncEngine.SYNCED_RECORD_SUFFIX).readLines()
            .firstOrNull { it.substringBefore('\t') == path }?.split('\t')?.getOrNull(2)?.toLongOrNull()

    private fun sentDelete(path: String) {
        assertTrue(File(mirror, path).delete())
        fire(FileObserver.DELETE, path)
        assertTrue(awaitTrue { !device.exists(path) && pending().isEmpty() }, "precondition: the delete of $path was not sent")
    }

    /** The file at [path] is made in the editor and the watcher sends it, row and all. */
    private fun madeAndSent(path: String, text: String) {
        File(mirror, path).writeText(text)
        fire(FileObserver.CREATE, path)
        assertTrue(
            awaitTrue { device.text(path) == text && first.session.underway().isEmpty() },
            "precondition: $path was not sent",
        )
    }

    @Test
    fun `a file whose delete was sent and that another app put back is kept at the next open after the process died`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        watching(holding = false)
        sentDelete("b.txt")

        // The record keeps the row until the next open. Another app puts the same file back, and the process dies.
        device.addFile("b.txt", "B")
        nextOpen()

        assertEquals("B", device.text("b.txt"), "a file put back after its delete was sent was deleted again")
        assertEquals("B", File(mirror, "b.txt").readText(), "the file put back was not fetched")
        assertEquals(1, device.deleteCalls.size)
        noNotices()
    }

    @Test
    fun `a file deleted and sent, made again and sent, then deleted before the process died is deleted on the device at the next open`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        watching(holding = false)
        sentDelete("b.txt")
        madeAndSent("b.txt", "B again")

        // Its event never reaches the watcher: the process dies with it in the kernel's queue.
        assertTrue(File(mirror, "b.txt").delete())
        nextOpen()

        assertFalse(device.exists("b.txt"), "the file deleted again before the process died was left on the device")
        assertFalse(File(mirror, "b.txt").exists(), "the next open copied the deleted file back")
        assertEquals(emptySet<String>(), pending())
        noNotices()
    }

    @Test
    fun `a file deleted and sent, made again and sent, then deleted while events were lost is deleted on the device by the rescan`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        watching(holding = false)
        sentDelete("b.txt")
        madeAndSent("b.txt", "B again")

        assertTrue(File(mirror, "b.txt").delete())
        first.reconcileAfterOverflow(mirror, device.treeUri, first.session)

        assertTrue(awaitTrue { !device.exists("b.txt") }, "the file the record named again was left on the device")
        assertEquals("A", device.text("a.txt"))
        assertTrue(awaitTrue { pending().isEmpty() }, "a removal was left in the journal: ${pending()}")
        noNotices()
    }

    @Test
    fun `a folder deleted and sent, made again and watched, then deleted while events were lost is deleted on the device by the rescan`() {
        device.addFile("dir/a.txt", "A")
        device.addFile("keep.txt", "K")
        watching(holding = false)
        assertTrue(File(mirror, "dir").deleteRecursively())
        fire(FileObserver.DELETE, "dir/a.txt")
        fire(FileObserver.DELETE or SafSyncEngine.IN_ISDIR, "dir")
        assertTrue(awaitTrue { !device.exists("dir") && pending().isEmpty() }, "precondition: the folder's delete was not sent")
        assertTrue(File(mirror, "dir").mkdir())
        fire(FileObserver.CREATE or SafSyncEngine.IN_ISDIR, "dir")
        assertTrue(
            awaitTrue { device.exists("dir") && deliveries.containsKey(File(mirror, "dir").absolutePath) && first.session.underway().isEmpty() },
            "precondition: the folder made again was not made on the device and watched",
        )

        assertTrue(File(mirror, "dir").delete())
        first.reconcileAfterOverflow(mirror, device.treeUri, first.session)

        assertTrue(awaitTrue { !device.exists("dir") }, "the folder made again and watched was left on the device")
        assertEquals("K", device.text("keep.txt"))
        assertTrue(awaitTrue { pending().isEmpty() }, "a removal was left in the journal: ${pending()}")
        noNotices()
    }

    @Test
    fun `a file in a folder made after the open, deleted before the process died, is deleted on the device at the next open`() {
        device.addFile("a.txt", "A")
        watching(holding = false)
        assertTrue(File(mirror, "new").mkdir())
        fire(FileObserver.CREATE or SafSyncEngine.IN_ISDIR, "new")
        assertTrue(
            awaitTrue { device.exists("new") && deliveries.containsKey(File(mirror, "new").absolutePath) },
            "precondition: the folder made after the open was not made on the device and watched",
        )
        madeAndSent("new/n.txt", "N")

        assertTrue(File(mirror, "new/n.txt").delete())
        nextOpen()

        assertFalse(device.exists("new/n.txt"), "the file deleted before the process died was left on the device")
        assertFalse(File(mirror, "new/n.txt").exists(), "the next open copied the deleted file back")
        assertEquals(emptySet<String>(), pending())
        noNotices()
    }

    @Test
    fun `a file made in a folder empty at its first open, deleted before the process died, is deleted on the device at the next open`() {
        watching(holding = false)
        madeAndSent("n.txt", "N")

        assertTrue(File(mirror, "n.txt").delete())
        nextOpen()

        assertFalse(device.exists("n.txt"), "the file deleted before the process died was left on the device")
        assertFalse(File(mirror, "n.txt").exists(), "the next open copied the deleted file back")
        noNotices()
    }

    @Test
    fun `a file made in a folder still empty at its second open, deleted before the process died, is deleted on the device at the next open`() {
        watching(holding = false)
        first.stopWatching()
        // The device lists nothing, which proves nothing, and the record stays as it is.
        watching(holding = false)
        madeAndSent("n.txt", "N")

        assertTrue(File(mirror, "n.txt").delete())
        nextOpen()

        assertFalse(device.exists("n.txt"), "the file deleted before the process died was left on the device")
        assertFalse(File(mirror, "n.txt").exists(), "the next open copied the deleted file back")
        noNotices()
    }

    @Test
    fun `a row the open kept for a copy already gone is not taken for a removal at the next open after the process died`() {
        device.addFile("sub/a.txt", "A")
        device.addFile("sub/b.txt", "B")
        device.addFile("keep.txt", "K")
        watching(holding = false)
        first.stopWatching()
        // Gone from the copy while nothing watched it, and from the device. A removal's copy, of bytes a document the
        // device lists holds, appears beside it while the next open lists the folder, and the open keeps the row for
        // that copy to settle.
        assertTrue(File(mirror, "sub/a.txt").delete())
        device.removeElsewhere("sub/a.txt")
        var captured = false
        device.onListed = {
            if (!captured) File(mirror, "sub/" + SafSyncEngine.removalCaptureName()).writeText("B")
            captured = true
        }
        runBlocking { first.initialSync(device.treeUri, mirror, recordChanges = true) { _, _ -> } }
        device.onListed = null
        assertEquals(1L, recordedLength("sub/a.txt"), "precondition: the open did not keep the row of the copy already gone")

        // The process dies, and another app puts the same file back.
        device.addFile("sub/a.txt", "A")
        nextOpen()

        assertEquals("A", device.text("sub/a.txt"), "a row kept for a copy already gone was taken for a removal")
        assertTrue(device.deleteCalls.isEmpty())
    }

    @Test
    fun `a file whose delete was sent and that another app put back is kept after an open that could not list its folder died`() {
        device.addFile("sub/a.txt", "A")
        device.addFile("sub/b.txt", "B")
        device.addFile("keep.txt", "K")
        watching(holding = false)
        sentDelete("sub/a.txt")
        first.stopWatching()
        // The next open cannot list the folder, so it carries the rows under it as they stand.
        val sub = checkNotNull(device.find("sub")).id
        device.onListed = { if (it == sub) throw IOException("offline") }
        runBlocking { first.initialSync(device.treeUri, mirror, recordChanges = true) { _, _ -> } }
        device.onListed = null
        assertEquals(listOf(null, 1L), listOf("sub/a.txt", "sub/b.txt").map(::recordedLength), "precondition: the rows carried")

        // The process dies, and another app puts the same file back.
        device.addFile("sub/a.txt", "A")
        nextOpen()

        assertEquals("A", device.text("sub/a.txt"), "a file put back after its delete was sent was deleted again")
        assertEquals(1, device.deleteCalls.size)
    }

    @Test
    fun `a file whose delete the device declined is kept after an open that could not list its folder died`() {
        device.addFile("sub/a.txt", "A")
        device.addFile("sub/b.txt", "B")
        device.addFile("keep.txt", "K")
        watching(holding = false)
        val document = checkNotNull(device.find("sub/a.txt"))
        document.bytes = "another app's".toByteArray()
        assertTrue(File(mirror, "sub/a.txt").delete())
        fire(FileObserver.DELETE, "sub/a.txt")
        assertTrue(awaitTrue { kept.isNotEmpty() && pending().isEmpty() }, "precondition: the delete was not declined")
        first.stopWatching()
        // The next open cannot list the folder, so the row the declined delete left is carried as it stands.
        val sub = checkNotNull(device.find("sub")).id
        device.onListed = { if (it == sub) throw IOException("offline") }
        runBlocking { first.initialSync(device.treeUri, mirror, recordChanges = true) { _, _ -> } }
        device.onListed = null
        assertEquals(1L, recordedLength("sub/a.txt"), "precondition: the open did not carry the row the declined delete left")

        // The process dies, and the other app takes its change back.
        document.bytes = "A".toByteArray()
        nextOpen()

        assertEquals("A", device.text("sub/a.txt"), "a file the device had kept was deleted by the next open")
        assertTrue(device.deleteCalls.isEmpty())
    }

    @Test
    fun `a file deleted after an open that could not list a folder, its event lost, is deleted on the device at the next open after the process died`() {
        device.addFile("sub/a.txt", "A")
        device.addFile("keep.txt", "K")
        runBlocking { first.initialSync(device.treeUri, mirror) { _, _ -> } }
        val sub = checkNotNull(device.find("sub")).id
        device.onListed = { if (it == sub) throw IOException("offline") }
        runBlocking { first.initialSync(device.treeUri, mirror, recordChanges = true) { _, _ -> } }
        device.onListed = null

        assertTrue(File(mirror, "keep.txt").delete())
        nextOpen()

        assertFalse(device.exists("keep.txt"), "the file deleted before the process died was left on the device")
        assertFalse(File(mirror, "keep.txt").exists(), "the next open copied the deleted file back")
        assertEquals("A", device.text("sub/a.txt"))
        noNotices()
    }

    @Test
    fun `a copy an open that could not write its record removed itself is not taken for the person's after the process died`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        runBlocking { first.initialSync(device.treeUri, mirror) { _, _ -> } }
        device.removeElsewhere("b.txt")
        // Where the record is written before it takes its place.
        val partial = File(mirror.path + SafSyncEngine.SYNCED_RECORD_SUFFIX + SafSyncEngine.PARTIAL_SUFFIX)
        assertTrue(partial.mkdir())

        runBlocking { first.initialSync(device.treeUri, mirror, recordChanges = true) { _, _ -> } }

        assertFalse(File(mirror, "b.txt").exists(), "precondition: the open did not remove the copy the device no longer lists")
        partial.delete()
        // Another app puts the file back with the same bytes, and the process dies.
        device.addFile("b.txt", "B")
        nextOpen()

        assertEquals("B", device.text("b.txt"), "a file another app put back was deleted for the open's own removal")
        assertTrue(device.deleteCalls.isEmpty(), "a delete was sent: ${device.deleteCalls}")
        assertEquals(emptySet<String>(), pending())
    }

    @Test
    fun `a copy replaced whole while the process was dead takes nothing off the device`() {
        device.addFile("a.txt", "A")
        device.addFile("d/b.txt", "B")
        watching()

        // Moved aside rather than deleted, so the new directory cannot be given the old one's identity.
        assertTrue(mirror.renameTo(File(root, "aside")) && mirror.mkdirs())
        nextOpen()

        assertEquals(listOf("A", "B"), listOf(device.text("a.txt"), device.text("d/b.txt")), "a copy replaced from outside took the folder")
        assertTrue(device.deleteCalls.isEmpty(), "a delete was sent: ${device.deleteCalls}")
    }

    @Test
    fun `a rescan after lost events does not write down a file whose delete was sent and that another app put back`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        watching(holding = false)
        sentDelete("b.txt")
        device.addFile("b.txt", "B")

        first.reconcileAfterOverflow(mirror, device.treeUri, first.session)

        assertEquals(emptySet<String>(), pending(), "the rescan wrote down a removal the device had been sent")
    }

    @Test
    fun `a rescan after lost events writes a removal it finds down once, with the copy the device last had from the engine`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        watching()
        // Its event never reaches the watcher.
        assertTrue(File(mirror, "b.txt").delete())

        first.reconcileAfterOverflow(mirror, device.treeUri, first.session)

        val line = SafSyncEngine.escapeRecordPath(File(mirror, "b.txt").absolutePath)
        val written = first.deleteJournal().readLines().count { it.startsWith("A\t$line\t") }
        // Every line is read again by each open, about a second for 40,000 of them.
        assertEquals(1, written, "the rescan wrote the removal down more than once")
        assertTrue(journal()["b.txt"]?.deviceCopy() != null, "the removal lost the copy the device last had from the engine")
    }

    @Test
    fun `a removal sent while the folder's mark cannot be written to keeps its line for the next open`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        watching(holding = false)
        val mark = File(markDir, marks().single())
        assertTrue(mark.delete() && mark.mkdir())

        assertTrue(File(mirror, "b.txt").delete())
        fire(FileObserver.DELETE, "b.txt")

        assertTrue(awaitTrue { !device.exists("b.txt") && first.session.underway().isEmpty() }, "precondition: the delete was not sent")
        assertEquals(setOf("b.txt"), pending(), "the line went though the mark could not say the removal was done with")
    }

    @Test
    fun `a file deleted while the journal could not be written is deleted on the device at the next open after the process died`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        watching()
        // A full disk, as far as the journal's writer can tell.
        val journal = first.deleteJournal()
        assertTrue((!journal.exists() || journal.delete()) && journal.mkdir())

        deletedUnsent("b.txt")
        // The process dies with the delete still queued, and the next one finds room again.
        assertTrue(journal.delete(), "precondition: the journal's place was not given back")
        nextOpen()

        assertFalse(device.exists("b.txt"), "a file deleted while its removal could not be written down came back")
        assertFalse(File(mirror, "b.txt").exists(), "the next open copied the deleted file back")
        assertEquals("A", device.text("a.txt"))
        noNotices()
    }

    @Test
    fun `a rename that lands while the folder's mark cannot be written to keeps the departure's line for the next open`() {
        device.addFile("dir/a.txt", "A")
        first.monotonicClock = { 0L }
        watching(holding = false)
        val mark = File(markDir, marks().single())
        assertTrue(mark.delete() && mark.mkdir())

        assertTrue(File(mirror, "dir").renameTo(File(mirror, "moved")))
        fire(FileObserver.MOVED_FROM or SafSyncEngine.IN_ISDIR, "dir")
        fire(FileObserver.MOVED_TO or SafSyncEngine.IN_ISDIR, "moved")

        assertTrue(
            awaitTrue { device.exists("moved/a.txt") && first.session.underway().isEmpty() },
            "precondition: the rename did not reach the device",
        )
        assertEquals(setOf("dir"), pending(), "the line went though the mark could not say the departure was done with")
    }

    @Test
    fun `a file renamed to the name of one whose delete was sent, then deleted before the process died, is deleted on the device at the next open`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        device.addFile("c.txt", "C")
        watching(holding = false)
        sentDelete("c.txt")
        assertTrue(File(mirror, "b.txt").renameTo(File(mirror, "c.txt")))
        fire(FileObserver.MOVED_FROM, "b.txt")
        fire(FileObserver.MOVED_TO, "c.txt")
        assertTrue(
            awaitTrue { device.text("c.txt") == "B" && !device.exists("b.txt") && first.session.underway().isEmpty() },
            "precondition: the rename did not reach the device",
        )

        assertTrue(File(mirror, "c.txt").delete())
        nextOpen()

        assertFalse(device.exists("c.txt"), "the file deleted before the process died was left on the device")
        assertFalse(File(mirror, "c.txt").exists(), "the next open copied the deleted file back")
        noNotices()
    }

    @Test
    fun `a file in a folder renamed to the name of one whose delete was sent, deleted before the process died, is deleted on the device at the next open`() {
        device.addFile("c/x.txt", "old")
        device.addFile("b/x.txt", "new")
        device.addFile("keep.txt", "K")
        first.monotonicClock = { 0L }
        watching(holding = false)
        sentDelete("c/x.txt")
        assertTrue(File(mirror, "c").delete())
        fire(FileObserver.DELETE or SafSyncEngine.IN_ISDIR, "c")
        assertTrue(
            awaitTrue { !device.exists("c") && first.session.underway().isEmpty() },
            "precondition: the delete of the folder was not sent",
        )
        // A folder, unlike a file, is renamed on the device as the folder it is, so its rows move with it.
        assertTrue(File(mirror, "b").renameTo(File(mirror, "c")))
        fire(FileObserver.MOVED_FROM or SafSyncEngine.IN_ISDIR, "b")
        fire(FileObserver.MOVED_TO or SafSyncEngine.IN_ISDIR, "c")
        assertTrue(
            awaitTrue { device.text("c/x.txt") == "new" && !device.exists("b") && first.session.underway().isEmpty() },
            "precondition: the rename did not reach the device",
        )

        // Its event never reaches the watcher: the process dies with it in the kernel's queue.
        assertTrue(File(mirror, "c/x.txt").delete())
        nextOpen()

        assertFalse(device.exists("c/x.txt"), "the file deleted before the process died was left on the device")
        assertFalse(File(mirror, "c/x.txt").exists(), "the next open copied the deleted file back")
        assertEquals("K", device.text("keep.txt"))
        noNotices()
    }

    @Test
    fun `an open marks the folder as it begins, and anew once it has written its record`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        runBlocking { first.initialSync(device.treeUri, mirror) { _, _ -> } }
        var duringOpen: List<String>? = null

        runBlocking {
            first.initialSync(device.treeUri, mirror, recordChanges = true) { done, _ -> if (done == 1) duringOpen = marks() }
        }

        assertEquals(1, duringOpen?.size, "the folder was not marked while it opened")
        assertEquals(1, marks().size, "the open did not leave one mark once its record was written")
        assertNotEquals(duringOpen, marks(), "the mark made as the open began stands over the record it wrote")
    }

    @Test
    fun `an open whose recording a stop ended while it ran leaves no mark`() {
        device.addFile("a.txt", "A")
        runBlocking { first.initialSync(device.treeUri, mirror) { _, _ -> } }
        var stopped = false
        // What a stop arriving during the open does to its recording.
        device.onListed = {
            if (!stopped) first.dropChangesDuringOpen()
            stopped = true
        }

        runBlocking { first.initialSync(device.treeUri, mirror, recordChanges = true) { _, _ -> } }
        device.onListed = null

        assertTrue(stopped, "precondition: the open listed nothing")
        assertEquals(emptyList<String>(), marks(), "an open whose recording had ended marked the folder")
    }

    @Test
    fun `an open leaves the mark of a watch of the folder in its own process to that watch`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        watching()
        val mark = marks().single()
        assertTrue(File(mirror, "b.txt").delete())

        // Another engine of the same process, as a screen made again while the old one closes, opens the folder.
        val other = prepare(SafSyncEngine(device.context)).apply { processToken = first.processToken }
        opensNext(other, device.treeUri, mirror)

        assertTrue(mark in marks(), "an open took the mark of a watch still running in its process")
        assertEquals(emptySet<String>(), pending(), "a removal was inferred from the mark of a watch still running")
    }

    @Test
    fun `a mark the end of its watch took away is not made again by a later line`() {
        val mark = File(markDir.apply { mkdirs() }, "${mirror.name}.gone.1")

        assertTrue(first.appendMark(mark, listOf("D\tb.txt")))

        assertFalse(mark.exists(), "a line written after its watch ended made the mark again")
    }

    @Test
    fun `the lines of a mark a death left decide what is written down`() {
        for (dir in listOf("d", "w", "moved", "gone")) File(mirror, dir).mkdirs()
        val rows = listOf("x.txt", "t.txt", "q.txt", "d/y.txt", "w/k.txt", "moved/m.txt", "gone/g.txt")
        File(mirror.path + SafSyncEngine.SYNCED_RECORD_SUFFIX)
            .writeText((listOf(SafSyncEngine.RECORD_HEADER) + rows.map { "$it\t1\t1" }).joinToString("\n"))
        fun key(path: String) = checkNotNull(SafSyncEngine.directoryKeyOf(File(mirror, path))).toString()
        val lines = listOf(
            // Already gone when the record was complete, and removals the device was sent.
            "A\tt.txt", "D\tx.txt", "D\td/y.txt", "D\tw/k.txt",
            "W\t${key("")}\t", "W\t${key("d")}\td", "W\t${key("w")}\tw",
            // A name is watched for the last folder there, and a folder renamed while watched is watched where it went.
            "W\t(dev=0,ino=3)\tgone", "W\t${key("moved")}\tgone", "W\t${key("moved")}\tmoved", "W\t${key("gone")}\tgone",
            // A folder watched and gone, whose delete was sent; one whose delete was sent, made again and gone again.
            "W\t(dev=0,ino=2)\tz", "D\tz", "D\tr", "W\t(dev=0,ino=1)\tr",
            // Named by the record again, with what is under it; a folder watched again names only itself.
            "L\td", "W\t${key("w")}\tw",
        )
        // A death cut the last line off before its end.
        File(markDir.apply { mkdirs() }, "${mirror.name}.dead.1").writeText(lines.joinToString("") { "$it\n" } + "D\tq.txt")

        first.settleLeftMarks(mirror)

        assertEquals(setOf("q.txt", "d/y.txt", "moved/m.txt", "gone/g.txt", "r"), pending())
        assertEquals(emptyList<String>(), marks(), "the mark outlived what it told")
    }

    /**
     * Opens the folder again, recording, with [change] made to the copy once the open has begun and before it reaches
     * any file, and no event of it delivered, as when the kernel's queue drops what another program floods it with;
     * [lost] says whether the probe then tells of a loss.
     */
    private fun changedUnheardWhileOpening(lost: Boolean = true, change: () -> Unit) {
        probing()
        var changed = false
        device.onListed = {
            if (!changed) {
                changed = true
                change()
                if (lost) eventsLost()
            }
        }
        runBlocking { first.initialSync(device.treeUri, mirror, recordChanges = true) { _, _ -> } }
        device.onListed = null
        assertTrue(changed, "precondition: the open listed nothing")
    }

    @Test
    fun `a file deleted while the folder opened, whose event the kernel dropped, is deleted on the device`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        device.addFile("c.txt", "C")
        runBlocking { first.initialSync(device.treeUri, mirror) { _, _ -> } }

        changedUnheardWhileOpening { assertTrue(File(mirror, "b.txt").delete()) }
        assertFalse(File(mirror, "b.txt").exists(), "the open copied the file deleted while it ran back")
        first.startWatching(mirror, device.treeUri)

        assertTrue(awaitTrue { !device.exists("b.txt") }, "the file deleted while the folder opened was left on the device")
        assertTrue(awaitTrue { pending().isEmpty() }, "the removal sent was left in the journal: ${pending()}")
        assertEquals("A", device.text("a.txt"))
        assertEquals("C", device.text("c.txt"))
        assertFalse(File(mirror, "b.txt").exists())
        noNotices()
    }

    @Test
    fun `a file deleted while the folder opened, whose event came once the open had passed it, is deleted on the device`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        runBlocking { first.initialSync(device.treeUri, mirror) { _, _ -> } }

        changedUnheardWhileOpening(lost = false) { assertTrue(File(mirror, "b.txt").delete()) }
        fire(FileObserver.DELETE, "b.txt")
        first.startWatching(mirror, device.treeUri)

        assertTrue(awaitTrue { !device.exists("b.txt") }, "the file whose event came late was left on the device")
        assertTrue(awaitTrue { pending().isEmpty() }, "the removal sent was left in the journal: ${pending()}")
        assertEquals(1, device.deleteCalls.size, "the removal was not sent once: ${device.deleteCalls}")
        assertFalse(File(mirror, "b.txt").exists(), "the open copied the file deleted while it ran back")
        assertEquals("A", device.text("a.txt"))
        noNotices()
    }

    @Test
    fun `a file deleted while the folder opened, its event lost, is deleted on the device at the next open after the process died`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        device.addFile("c.txt", "C")
        runBlocking { first.initialSync(device.treeUri, mirror) { _, _ -> } }
        probing()

        // The process dies once the open has gone through every document, before it writes its record: as the last one,
        // the one removed, is counted.
        var journalAtDeath: ByteArray? = null
        device.onListed = { if (File(mirror, "c.txt").delete()) eventsLost() }
        val died = runCatching {
            runBlocking {
                first.initialSync(device.treeUri, mirror, recordChanges = true) { done, total ->
                    if (done == total) {
                        journalAtDeath = first.deleteJournal().takeIf { it.isFile }?.readBytes() ?: ByteArray(0)
                        throw ProcessDeath()
                    }
                }
            }
        }
        device.onListed = null
        assertTrue(died.exceptionOrNull() is ProcessDeath, "precondition: the open did not die as arranged: $died")
        first.deleteJournal().writeBytes(checkNotNull(journalAtDeath))

        nextOpen()

        assertFalse(device.exists("c.txt"), "the file deleted while the folder opened was left on the device")
        assertFalse(File(mirror, "c.txt").exists(), "the next open copied the deleted file back")
        assertEquals("A", device.text("a.txt"))
        assertEquals("B", device.text("b.txt"))
        assertEquals(emptySet<String>(), pending())
        noNotices()
    }

    @Test
    fun `a folder removed while the folder opened, its events lost, loses its files on the device and keeps what no open read`() {
        device.addFile("dir/a.txt", "A")
        device.addFile("dir/sub/b.txt", "B")
        device.addFile("dir/.git/HEAD", "ref")
        device.addFile("keep.txt", "K")
        runBlocking { first.initialSync(device.treeUri, mirror) { _, _ -> } }

        changedUnheardWhileOpening { assertTrue(File(mirror, "dir").deleteRecursively()) }
        assertFalse(File(mirror, "dir").exists(), "the open copied the folder removed while it ran back")
        first.startWatching(mirror, device.treeUri)

        assertTrue(
            awaitTrue { !device.exists("dir/a.txt") && !device.exists("dir/sub/b.txt") },
            "the files of the folder removed while it opened were left on the device",
        )
        assertTrue(awaitTrue { kept == listOf("dir") }, "the folder holding what no open read was not kept and said so: $kept")
        assertEquals("ref", device.text("dir/.git/HEAD"))
        assertEquals("K", device.text("keep.txt"))
        assertTrue(awaitTrue { pending().isEmpty() }, "the declined folder was left for later opens to offer again: ${pending()}")
        assertTrue(refused.isEmpty() && busy.isEmpty(), "told $refused $busy")
    }

    @Test
    fun `a folder removed while the folder opened, its events lost, loses its files on the device at the next open after the process died`() {
        device.addFile("dir/a.txt", "A")
        device.addFile("dir/sub/b.txt", "B")
        device.addFile("dir/.git/HEAD", "ref")
        device.addFile("keep.txt", "K")
        runBlocking { first.initialSync(device.treeUri, mirror) { _, _ -> } }
        probing()

        var journalAtDeath: ByteArray? = null
        var removed = false
        device.onListed = {
            if (!removed) {
                removed = File(mirror, "dir").deleteRecursively()
                eventsLost()
            }
        }
        val died = runCatching {
            runBlocking {
                first.initialSync(device.treeUri, mirror, recordChanges = true) { done, total ->
                    if (done == total) {
                        journalAtDeath = first.deleteJournal().takeIf { it.isFile }?.readBytes() ?: ByteArray(0)
                        throw ProcessDeath()
                    }
                }
            }
        }
        device.onListed = null
        assertTrue(removed && died.exceptionOrNull() is ProcessDeath, "precondition: the open did not die as arranged: $died")
        first.deleteJournal().writeBytes(checkNotNull(journalAtDeath))

        nextOpen()

        assertFalse(device.exists("dir/a.txt"), "a file of the folder removed while it opened was left on the device")
        assertFalse(device.exists("dir/sub/b.txt"), "a file of the folder removed while it opened was left on the device")
        assertFalse(File(mirror, "dir/a.txt").exists(), "the next open copied a removed file back")
        assertEquals("ref", device.text("dir/.git/HEAD"))
        assertEquals("K", device.text("keep.txt"))
        assertEquals(listOf("dir"), kept, "the folder holding what no open read was not kept and said so")
        assertTrue(awaitTrue { pending().isEmpty() }, "the declined folder was left for later opens to offer again: ${pending()}")
        assertTrue(refused.isEmpty() && busy.isEmpty(), "told $refused $busy")
    }

    @Test
    fun `a folder renamed while the folder opened, its events lost, is renamed on the device with what no open read`() {
        device.addFile("dir/x.txt", "X")
        device.addFile("dir/.git/HEAD", "ref")
        device.addFile("keep.txt", "K")
        runBlocking { first.initialSync(device.treeUri, mirror) { _, _ -> } }

        changedUnheardWhileOpening { assertTrue(File(mirror, "dir").renameTo(File(mirror, "moved"))) }
        assertFalse(File(mirror, "dir").exists(), "the open copied the folder renamed while it ran back")
        first.startWatching(mirror, device.treeUri)

        assertTrue(awaitTrue { device.exists("moved/.git/HEAD") }, "the folder renamed while it opened was not renamed on the device")
        assertTrue(awaitTrue { first.session.underway().isEmpty() })
        assertEquals("X", device.text("moved/x.txt"))
        assertEquals("ref", device.text("moved/.git/HEAD"))
        assertFalse(device.exists("dir"), "the device kept the folder under its old name")
        assertEquals(1, device.count("moved"), "the device holds the renamed folder twice")
        assertTrue(device.deleteCalls.isEmpty(), "a delete was sent for the renamed folder: ${device.deleteCalls}")
        assertTrue(device.createCalls.none { it.second == "x.txt" }, "a file of the renamed folder was sent as new")
        assertEquals("K", device.text("keep.txt"))
        assertEquals(emptySet<String>(), pending())
        noNotices()
    }

    @Test
    fun `a folder renamed while the folder opened and made again under its name, its events lost, is renamed on the device`() {
        device.addFile("dir/x.txt", "X")
        device.addFile("dir/.git/HEAD", "ref")
        runBlocking { first.initialSync(device.treeUri, mirror) { _, _ -> } }

        changedUnheardWhileOpening {
            assertTrue(File(mirror, "dir").renameTo(File(mirror, "moved")))
            assertTrue(File(mirror, "dir").mkdir())
        }
        first.startWatching(mirror, device.treeUri)

        assertTrue(awaitTrue { device.exists("moved/.git/HEAD") }, "the folder renamed while it opened was not renamed on the device")
        assertTrue(awaitTrue { device.find("dir")?.isDirectory == true }, "the folder made again under the old name was not made on the device")
        assertTrue(awaitTrue { first.session.underway().isEmpty() })
        assertEquals("X", device.text("moved/x.txt"))
        assertEquals(emptyList<String>(), device.childNames("dir"), "the folder made again holds what the renamed one held")
        assertTrue(device.deleteCalls.isEmpty(), "a delete was sent for the renamed folder: ${device.deleteCalls}")
        assertEquals(emptySet<String>(), pending())
        noNotices()
    }

    @Test
    fun `a folder renamed while the folder opened, its events lost, is renamed on the device at the next open after the process died`() {
        device.addFile("dir/x.txt", "X")
        device.addFile("dir/.git/HEAD", "ref")
        runBlocking { first.initialSync(device.treeUri, mirror) { _, _ -> } }
        probing()

        var journalAtDeath: ByteArray? = null
        var moved = false
        device.onListed = {
            if (!moved) {
                moved = File(mirror, "dir").renameTo(File(mirror, "moved"))
                eventsLost()
            }
        }
        val died = runCatching {
            runBlocking {
                first.initialSync(device.treeUri, mirror, recordChanges = true) { done, total ->
                    if (done == total) {
                        journalAtDeath = first.deleteJournal().takeIf { it.isFile }?.readBytes() ?: ByteArray(0)
                        throw ProcessDeath()
                    }
                }
            }
        }
        device.onListed = null
        assertTrue(moved && died.exceptionOrNull() is ProcessDeath, "precondition: the open did not die as arranged: $died")
        assertFalse("dir/x.txt" in journal().keys, "a file of the folder renamed while it opened was written down as removed")
        first.deleteJournal().writeBytes(checkNotNull(journalAtDeath))

        nextOpenWatching()

        assertEquals(listOf("X", "ref"), settledOnDevice("moved/x.txt", "moved/.git/HEAD"), "the folder was not renamed on the device")
        assertFalse(device.exists("dir"))
        assertTrue(device.deleteCalls.isEmpty(), "a folder renamed before the process died lost files on the device: ${device.deleteCalls}")
        assertEquals("X", File(mirror, "moved/x.txt").readText())
        assertFalse(File(mirror, "dir").exists(), "the next open copied the folder back under its old name")
    }

    @Test
    fun `an empty folder renamed, unheard before the process died, is on the device only at its new name`() {
        device.addDir("tmp")
        device.addFile("keep.txt", "K")
        watching()

        assertTrue(File(mirror, "tmp").renameTo(File(mirror, "tmp2")))
        nextOpenWatching()

        // No file in the folder proves the rename, and the device holds nothing in it to lose.
        assertTrue(awaitTrue { device.find("tmp2")?.isDirectory == true && !device.exists("tmp") }, "the device holds ${device.childNames("")}")
        assertFalse(File(mirror, "tmp").exists(), "the next open took the folder back under its old name")
        assertEquals("K", device.text("keep.txt"))
        settledOnDevice()
        noNotices()
    }

    @Test
    fun `an empty folder renamed beside one holding files, both unheard before the process died, is on the device only at its new name`() {
        device.addDir("tmp")
        device.addFile("d/x.txt", "X")
        watching()

        assertTrue(File(mirror, "tmp").renameTo(File(mirror, "tmp2")))
        assertTrue(File(mirror, "d").renameTo(File(mirror, "d2")))
        nextOpenWatching()

        assertEquals(listOf("X"), settledOnDevice("d2/x.txt"))
        assertTrue(awaitTrue { device.find("tmp2")?.isDirectory == true && !device.exists("tmp") }, "the device holds ${device.childNames("")}")
        assertFalse(device.exists("d"), "the folder renamed stayed on the device under its old name")
        noNotices()
    }

    @Test
    fun `a folder holding only what no open read, renamed unheard before the process died, stays on the device beside its new name`() {
        device.addFile("tmp/.git/HEAD", "ref")
        device.addFile("d/x.txt", "X")
        watching()

        assertTrue(File(mirror, "tmp").renameTo(File(mirror, "tmp2")))
        assertTrue(File(mirror, "d").renameTo(File(mirror, "d2")))
        nextOpenWatching()

        assertEquals(listOf("X"), settledOnDevice("d2/x.txt"))
        assertEquals("ref", device.text("tmp/.git/HEAD"), "what no open read was removed with the folder")
        assertTrue(awaitTrue { device.find("tmp2")?.isDirectory == true }, "the folder at its new name did not reach the device")
    }

    @Test
    fun `an empty folder removed, whose identity a folder at another name holds, is removed on the device at the next open`() {
        device.addDir("e")
        device.addFile("repo/r.txt", "R")
        device.addFile("keep.txt", "K")
        runBlocking { first.initialSync(device.treeUri, mirror) { _, _ -> } }

        // `/data` gives a removed folder's inode to the next one made, so a removal can carry the identity of a folder made
        // since: written by hand, as the host's filesystem never reuses one.
        val key = checkNotNull(SafSyncEngine.directoryKeyOf(File(mirror, "repo"))).toString()
        assertTrue(File(mirror, "e").delete())
        first.deleteJournal().appendText(
            "\nA\t${File(mirror, "e").absolutePath}\tD\t${System.currentTimeMillis()}\t0\t${SafSyncEngine.escapeRecordPath(key)}\t.",
        )
        nextOpenWatching()

        assertTrue(awaitTrue { !device.exists("e") }, "the empty folder removed was left on the device")
        assertEquals(listOf("R"), settledOnDevice("repo/r.txt"))
        assertEquals("R", File(mirror, "repo/r.txt").readText())
        assertFalse(File(mirror, "e").exists(), "the next open copied the folder removed back")
        assertEquals("K", device.text("keep.txt"))
        noNotices()
    }

    @Test
    fun `an empty folder removed, whose identity a folder at another name holds, stays on the device when the next open cannot list a folder beside it`() {
        device.addDir("e")
        device.addFile("repo/r.txt", "R")
        device.addFile("other/sub/f.txt", "F")
        device.addFile("keep.txt", "K")
        runBlocking { first.initialSync(device.treeUri, mirror) { _, _ -> } }

        val key = checkNotNull(SafSyncEngine.directoryKeyOf(File(mirror, "repo"))).toString()
        assertTrue(File(mirror, "e").delete())
        first.deleteJournal().appendText(
            "\nA\t${File(mirror, "e").absolutePath}\tD\t${System.currentTimeMillis()}\t0\t${SafSyncEngine.escapeRecordPath(key)}\t.",
        )
        val sub = checkNotNull(device.find("other/sub")).id
        device.onListed = { if (it == sub) throw IOException("offline") }

        nextOpenWatching()
        device.onListed = null

        assertTrue(device.exists("e"), "the empty folder was removed on the word of a listing that left a folder out")
        assertEquals("F", device.text("other/sub/f.txt"))
        assertEquals("K", device.text("keep.txt"))
    }

    @Test
    fun `a folder whose only file was removed, renamed unheard before the process died, is on the device only at its new name`() {
        device.addFile("d/x.txt", "X")
        device.addFile("keep.txt", "K")
        watching()

        deletedUnsent("d/x.txt")
        assertTrue(File(mirror, "d").renameTo(File(mirror, "d2")))
        nextOpenWatching()

        // The device's folder holds only what the removal takes, so nothing in it is lost with it.
        assertTrue(awaitTrue { device.find("d2")?.isDirectory == true && !device.exists("d") }, "the device holds ${device.childNames("")}")
        assertEquals("K", device.text("keep.txt"))
        assertFalse(File(mirror, "d").exists(), "the next open took the folder back under its old name")
        settledOnDevice()
        noNotices()
    }

    @Test
    fun `a folder renamed unheard before the process died stays on the device with what another app put in it beside its new name`() {
        device.addFile("d/x.txt", "X")
        device.addFile("keep.txt", "K")
        watching()

        deletedUnsent("d/x.txt")
        assertTrue(File(mirror, "d").renameTo(File(mirror, "d2")))
        device.addFile("d/other.txt", "O")
        nextOpenWatching()

        assertEquals("O", device.text("d/other.txt"), "what another app put in the folder was removed with it")
        assertFalse(device.exists("d/x.txt"), "the file removed was left on the device")
    }

    @Test
    fun `a folder made and removed as the folder opened leaves no removal pending`() {
        device.addFile("keep.txt", "K")
        runBlocking { first.initialSync(device.treeUri, mirror) { _, _ -> } }
        val engine = nextOpenChanged(lateInIt = true) { told ->
            assertTrue(File(mirror, "e").mkdir())
            told(FileObserver.CREATE or SafSyncEngine.IN_ISDIR, "e")
            assertTrue(File(mirror, "e").delete())
            told(FileObserver.DELETE or SafSyncEngine.IN_ISDIR, "e")
        }
        settle(engine)

        assertEquals(emptySet<String>(), pending(), "the removal of a folder the device never had stayed pending")
        assertTrue(device.deleteCalls.isEmpty(), "a delete was sent for a folder the device never had: ${device.deleteCalls}")
        noNotices()
    }

    @Test
    fun `a folder removal the device declined is not told of again by the next open when the folder passed through that name as it opened`() {
        device.addFile("d/a.txt", "A")
        device.addFile("d/.git/HEAD", "ref")
        runBlocking { first.initialSync(device.treeUri, mirror) { _, _ -> } }
        lateinit var tell: (Int, String) -> Unit
        val engine = nextOpenChanged(lateInIt = true) { told ->
            tell = told
            movedTelling(told, "d", "e")
            movedTelling(told, "e", "d")
        }
        settle(engine)
        // It goes to the name it passed through as the open ran, and is removed there, which the device declines.
        movedTelling(tell, "d", "e")
        engine.dispatched()
        assertTrue(awaitTrue { engine.session.underway().isEmpty() && device.exists("e") }, "precondition: the rename was never sent")
        assertTrue(File(mirror, "e").deleteRecursively(), "precondition: e was not removed")
        tell(FileObserver.DELETE or SafSyncEngine.IN_ISDIR, "e")
        engine.dispatched()
        assertTrue(awaitTrue { engine.session.underway().isEmpty() }, "precondition: the removal was never sent")
        assertEquals(listOf("e"), kept, "precondition: the device did not keep the folder")

        nextOpenWatching()

        assertEquals(listOf("e"), kept, "the folder the device kept was told of again")
        assertEquals(emptyList<PendingDelete>(), first.pendingRemovals())
        assertEquals("ref", device.text("e/.git/HEAD"))
    }

    @Test
    fun `a folder moved after the open checked for renames keeps its device history when the old name is reused`() {
        withFolderTags()
        device.addFile("dir/.git/HEAD", "ref")
        device.addFile("keep.txt", "K")
        runBlocking { first.initialSync(device.treeUri, mirror) { _, _ -> } }
        first.beforeOpenRecord = {
            assertTrue(File(mirror, "dir").renameTo(File(mirror, "moved")))
            assertTrue(File(mirror, "dir").mkdir())
        }
        runBlocking { first.initialSync(device.treeUri, mirror, recordChanges = true) { _, _ -> } }

        nextOpenWatching()

        assertEquals("ref", device.text("moved/.git/HEAD"))
        assertTrue(device.find("dir")?.isDirectory == true)
        assertFalse(device.exists("dir/.git/HEAD"))
        assertTrue(device.deleteCalls.isEmpty())
    }

    @Test
    fun `a folder renamed while the folder opened and made again under its name is renamed on the device after the process died`() {
        reopenAfterMove(sendRename = false)
    }

    @Test
    fun `a folder made at the old name reaches the device after the process died between the rename and the create`() {
        withFolderTags()
        reopenAfterMove(sendRename = true)
    }

    private fun reopenAfterMove(sendRename: Boolean) {
        device.addFile("dir/x.txt", "X")
        device.addFile("dir/.git/HEAD", "ref")
        runBlocking { first.initialSync(device.treeUri, mirror) { _, _ -> } }

        // No event of it came before the process died, and the watcher had begun on both folders where they are.
        changedUnheardWhileOpening(lost = false) {
            assertTrue(File(mirror, "dir").renameTo(File(mirror, "moved")))
            assertTrue(File(mirror, "dir").mkdir())
        }
        // Stop the rescan's jobs before the worker can take either of them.
        first.afterOpenReplay = { first.session.holdLiveJobs() }
        first.startWatching(mirror, device.treeUri)
        assertTrue(awaitTrue { first.replayOver() })
        first.dispatched()
        val session = first.session
        assertEquals(listOf(SyncType.RENAME, SyncType.CREATE), session.underway().map { it.type })
        assertTrue(device.exists("dir/x.txt"))
        assertFalse(device.exists("moved"))
        if (sendRename) {
            // The rename alone goes; the create stays held.
            session.holdTaking()
            session.releaseLiveJobs()
            session.holdLiveJobs()
            val create = session.queue.single { it.type == SyncType.CREATE }
            session.queue.remove(create)
            session.offer(create, live = true)
            session.releaseTaking()
            assertTrue(awaitTrue { device.exists("moved/x.txt") && session.underway().size == 1 })
            assertFalse(device.exists("dir"))
            val original = first.folderTags.read(File(mirror, "moved"))
            assertTrue(original.isNotEmpty())
            assertEquals(original, first.recordedFolders(mirror)?.get("moved"))
            assertEquals("", first.folderTags.read(File(mirror, "dir")))
        }
        val next = nextOpenWatching()

        assertTrue(awaitTrue { device.find("dir")?.isDirectory == true && device.exists("moved/x.txt") })
        assertEquals(listOf("X", "ref"), settledOnDevice("moved/x.txt", "moved/.git/HEAD"), "the folder was not renamed on the device")
        assertFalse(device.exists("dir/x.txt"), "the new folder under the old name was given the renamed one's files")
        assertTrue(device.deleteCalls.isEmpty(), "a folder renamed before the process died lost files on the device: ${device.deleteCalls}")
        if (sendRename) {
            val replacement = next.folderTags.read(File(mirror, "dir"))
            assertTrue(replacement.isNotEmpty())
            assertEquals(replacement, next.recordedFolders(mirror)?.get("dir"))
            device.removeElsewhere("dir")
            nextOpenWatching()
            assertFalse(device.exists("dir"), "a folder removed by another app came back")
            assertEquals("ref", device.text("moved/.git/HEAD"))
        }
    }

    @Test
    fun `a folder renamed while the folder opened is renamed on the device when the loss shows while what the open recorded is sent`() {
        device.addFile("dir/x.txt", "X")
        device.addFile("dir/.git/HEAD", "ref")
        device.addFile("keep.txt", "K")
        runBlocking { first.initialSync(device.treeUri, mirror) { _, _ -> } }
        changedUnheardWhileOpening(lost = false) { assertTrue(File(mirror, "dir").renameTo(File(mirror, "moved"))) }

        // The probe tells of the loss once the watcher has begun, before the open's folders are handed to the rescan.
        var asked: Result<Boolean>? = null
        first.afterOpenReplay = {
            asked = runCatching {
                eventsLost()
                awaitTrue { !first.session.overflowPending.get() }
            }
        }
        first.startWatching(mirror, device.treeUri)

        assertTrue(awaitTrue { device.exists("moved/.git/HEAD") }, "the folder renamed while it opened was not renamed on the device")
        assertEquals(true, asked?.getOrThrow(), "precondition: the loss did not ask for a rescan in time")
        assertTrue(awaitTrue { first.session.underway().isEmpty() })
        assertEquals("X", device.text("moved/x.txt"))
        assertFalse(device.exists("dir"), "the device kept the folder under its old name")
        assertEquals(1, device.count("moved"), "the device holds the renamed folder twice")
        assertTrue(device.deleteCalls.isEmpty(), "a delete was sent for the renamed folder: ${device.deleteCalls}")
        assertEquals(emptySet<String>(), pending())
        noNotices()
    }

    @Test
    fun `a folder the open set aside for a file the device put at its name, its events lost, leaves the device's file where it is`() {
        device.addFile("d/a.txt", "A")
        device.addFile("d/b.txt", "B")
        device.addFile("keep.txt", "K")
        runBlocking { first.initialSync(device.treeUri, mirror) { _, _ -> } }
        // Another app put a file where the folder was, and the folder holds an edit no sync wrote beside a file the
        // record names as it is, which is what tells a renamed folder.
        device.removeElsewhere("d")
        device.addFile("d", "a file now")
        File(mirror, "d/a.txt").writeText("edited in the editor")

        changedUnheardWhileOpening { }
        val aside = checkNotNull(mirror.list()?.firstOrNull { it.startsWith("d.local-") }) { "precondition: the open set nothing aside" }
        first.startWatching(mirror, device.treeUri)

        assertTrue(awaitTrue { device.text("$aside/a.txt") == "edited in the editor" }, "the folder set aside did not reach the device")
        assertTrue(awaitTrue { first.session.underway().isEmpty() })
        assertEquals("a file now", device.text("d"), "the device's file was moved or changed")
        assertEquals(false, device.find("d")?.isDirectory)
        assertEquals(1, device.count(aside))
        assertTrue(device.deleteCalls.isEmpty(), "a delete was sent: ${device.deleteCalls}")
    }

    /**
     * Has the kernel tell the open's recording of the open's own move of [name] aside, as it would, when the open
     * reads the document [read]; answers the name it was moved to once the open has run.
     */
    private fun ownMoveHeard(name: String, read: String, isDirectory: Boolean, then: () -> Unit = {}): () -> String {
        val kind = if (isDirectory) SafSyncEngine.IN_ISDIR else 0
        var aside: String? = null
        device.onRead = { id ->
            if (id == read && aside == null) {
                aside = mirror.list()?.firstOrNull { it.startsWith("$name.local-") }
                aside?.let {
                    fire(FileObserver.MOVED_FROM or kind, name)
                    fire(FileObserver.MOVED_TO or kind, it)
                    then()
                }
            }
        }
        return {
            device.onRead = null
            checkNotNull(aside) { "precondition: the open set nothing aside before it read the device's document" }
        }
    }

    @Test
    fun `a folder the open set aside for a file the device put at its name, its events heard, leaves the device's file where it is at the next open`() {
        device.addFile("d/a.txt", "A")
        device.addFile("d/b.txt", "B")
        device.addFile("keep.txt", "K")
        runBlocking { first.initialSync(device.treeUri, mirror) { _, _ -> } }
        device.removeElsewhere("d")
        val file = device.addFile("d", "a file now")
        File(mirror, "d/a.txt").writeText("edited in the editor")

        val moved = ownMoveHeard("d", read = file, isDirectory = true)
        changedUnheardWhileOpening(lost = false) { }
        val aside = moved()
        first.startWatching(mirror, device.treeUri)

        assertTrue(awaitTrue { device.text("$aside/a.txt") == "edited in the editor" }, "the folder set aside did not reach the device")
        assertTrue(awaitTrue { first.session.underway().isEmpty() })
        assertEquals("a file now", device.text("d"), "the device's file was moved or changed")
        first.stopWatching()
        nextOpen()

        assertEquals("a file now", device.text("d"), "the next open moved or deleted the device's file")
        assertEquals(false, device.find("d")?.isDirectory)
        assertEquals(1, device.count(aside))
        assertEquals("B", device.text("$aside/b.txt"))
        assertTrue(device.deleteCalls.isEmpty(), "a delete was sent: ${device.deleteCalls}")
        assertEquals(emptySet<String>(), pending())
    }

    @Test
    fun `a folder the open set aside for a file it could not fetch, its events lost, is not told of as a delete`() {
        device.addFile("d/a.txt", "A")
        device.addFile("d/b.txt", "B")
        device.addFile("keep.txt", "K")
        runBlocking { first.initialSync(device.treeUri, mirror) { _, _ -> } }
        // Another app put a file where the folder was, and the folder holds an edit no sync wrote.
        device.removeElsewhere("d")
        val file = device.addFile("d", "a file now")
        File(mirror, "d/a.txt").writeText("edited in the editor")
        device.onRead = { if (it == file) throw IOException("offline") }

        changedUnheardWhileOpening { }
        device.onRead = null
        val aside = checkNotNull(mirror.list()?.firstOrNull { it.startsWith("d.local-") }) { "precondition: the open set nothing aside" }
        assertFalse(File(mirror, "d").exists(), "precondition: the device's file was fetched")
        first.startWatching(mirror, device.treeUri)

        assertTrue(awaitTrue { device.text("$aside/a.txt") == "edited in the editor" }, "the folder set aside did not reach the device")
        assertTrue(awaitTrue { first.session.underway().isEmpty() })
        assertEquals("a file now", device.text("d"))
        assertTrue(device.deleteCalls.isEmpty(), "a delete was sent: ${device.deleteCalls}")
        assertTrue(kept.isEmpty(), "the folder the open moved aside itself was told of as a delete: $kept")
    }

    @Test
    fun `a folder renamed while the folder opened, whose old name the device no longer holds, is put there by the open`() {
        device.addFile("d/a.txt", "A")
        device.addFile("keep.txt", "K")
        runBlocking { first.initialSync(device.treeUri, mirror) { _, _ -> } }
        device.removeElsewhere("d")

        changedUnheardWhileOpening { assertTrue(File(mirror, "d").renameTo(File(mirror, "e"))) }

        // Nothing on the device to rename, so the open sends it, rather than the rescan once the folder is watched.
        assertEquals("A", device.text("e/a.txt"), "the folder renamed while the folder opened was not put on the device")
    }

    @Test
    fun `a folder renamed while the folder opened with every file rewritten is put on the device by the open as new`() {
        device.addFile("d/a.txt", "A")
        device.addFile("keep.txt", "K")
        runBlocking { first.initialSync(device.treeUri, mirror) { _, _ -> } }

        changedUnheardWhileOpening {
            assertTrue(File(mirror, "d").renameTo(File(mirror, "e")))
            File(mirror, "e/a.txt").writeText("rewritten")
        }

        assertEquals("rewritten", device.text("e/a.txt"), "the folder no file proves a rename was not put on the device")
        assertEquals("A", device.text("d/a.txt"), "the device's folder was deleted though nothing proved what became of it")
    }

    @Test
    fun `a file the open set aside for a folder the device put at its name, its events lost, leaves the device's folder where it is`() {
        device.addFile("d", "the file")
        device.addFile("keep.txt", "K")
        runBlocking { first.initialSync(device.treeUri, mirror) { _, _ -> } }
        // Another app put a folder where the file was, and the file holds an edit no sync wrote.
        device.removeElsewhere("d")
        device.addFile("d/a.txt", "A")
        File(mirror, "d").writeText("edited in the editor")

        changedUnheardWhileOpening { }
        val aside = checkNotNull(mirror.list()?.firstOrNull { it.startsWith("d.local-") }) { "precondition: the open set nothing aside" }
        first.startWatching(mirror, device.treeUri)

        assertTrue(awaitTrue { device.text(aside) == "edited in the editor" }, "the file set aside did not reach the device")
        assertTrue(awaitTrue { first.session.underway().isEmpty() })
        assertEquals("A", device.text("d/a.txt"), "the device's folder was moved or changed")
        first.stopWatching()
        nextOpen()

        assertEquals("A", device.text("d/a.txt"), "the next open moved or deleted the device's folder")
        assertEquals(1, device.count(aside))
        assertTrue(device.deleteCalls.isEmpty(), "a delete was sent: ${device.deleteCalls}")
        assertEquals(emptySet<String>(), pending())
    }

    @Test
    fun `a file the open set aside for a folder the device put at its name, its events heard, leaves the device's folder where it is at the next open`() {
        device.addFile("d", "the file")
        device.addFile("keep.txt", "K")
        runBlocking { first.initialSync(device.treeUri, mirror) { _, _ -> } }
        device.removeElsewhere("d")
        val inside = device.addFile("d/a.txt", "A")
        File(mirror, "d").writeText("edited in the editor")

        val moved = ownMoveHeard("d", read = inside, isDirectory = false)
        changedUnheardWhileOpening(lost = false) { }
        val aside = moved()
        first.startWatching(mirror, device.treeUri)

        assertTrue(awaitTrue { device.text(aside) == "edited in the editor" }, "the file set aside did not reach the device")
        assertTrue(awaitTrue { first.session.underway().isEmpty() })
        assertEquals("A", device.text("d/a.txt"), "the device's folder was moved or changed")
        first.stopWatching()
        nextOpen()

        assertEquals("A", device.text("d/a.txt"), "the next open moved or deleted the device's folder")
        assertEquals(1, device.count(aside))
        assertTrue(device.deleteCalls.isEmpty(), "a delete was sent: ${device.deleteCalls}")
        assertEquals(emptySet<String>(), pending())
    }

    @Test
    fun `a file the open set aside for a folder the device put at its name, its events heard with the folder made, is sent once and leaves the folder alone`() {
        device.addFile("d", "the file")
        device.addFile("keep.txt", "K")
        runBlocking { first.initialSync(device.treeUri, mirror) { _, _ -> } }
        device.removeElsewhere("d")
        val inside = device.addFile("d/a.txt", "A")
        device.addFile("d/b.txt", "B")
        File(mirror, "d").writeText("edited in the editor")

        val moved = ownMoveHeard("d", read = inside, isDirectory = false) {
            fire(FileObserver.CREATE or SafSyncEngine.IN_ISDIR, "d")
        }
        changedUnheardWhileOpening(lost = false) { }
        val aside = moved()
        first.startWatching(mirror, device.treeUri)
        settle(first)

        assertEquals("edited in the editor", device.text(aside), "the file set aside did not reach the device")
        assertEquals(1, device.count(aside))
        assertEquals(listOf("a.txt", "b.txt"), device.childNames("d").sorted(), "something was written into the device's folder")
        assertEquals("A", device.text("d/a.txt"))
        assertEquals("B", device.text("d/b.txt"))
        assertEquals(listOf("keep.txt", "d", aside).sorted(), device.childNames("").sorted(), "the device gained or lost a name")
        assertTrue(device.deleteCalls.isEmpty(), "a delete was sent: ${device.deleteCalls}")
        assertEquals(emptySet<String>(), pending())
        noNotices()
    }

    @Test
    fun `a folder the open set aside for a file the device put at its name, the file then removed and a folder made there by the person, takes the device's file's place`() {
        device.addFile("d/a.txt", "A")
        device.addFile("d/b.txt", "B")
        device.addFile("keep.txt", "K")
        runBlocking { first.initialSync(device.treeUri, mirror) { _, _ -> } }
        device.removeElsewhere("d")
        val file = device.addFile("d", "a file now")
        File(mirror, "d/a.txt").writeText("edited in the editor")

        val moved = ownMoveHeard("d", read = file, isDirectory = true)
        first.beforeOpenRecord = {
            val d = File(mirror, "d")
            assertTrue(d.isFile, "precondition: the open did not put the device's file at the name")
            assertTrue(d.delete())
            fire(FileObserver.DELETE, "d")
            assertTrue(d.mkdir())
            File(d, "n.txt").writeText("N")
            fire(FileObserver.CREATE or SafSyncEngine.IN_ISDIR, "d")
        }
        changedUnheardWhileOpening(lost = false) { }
        val aside = moved()
        first.startWatching(mirror, device.treeUri)
        settle(first)

        assertEquals(true, device.find("d")?.isDirectory, "the device kept its file at the name of the folder the person made")
        assertEquals(1, device.count("d"))
        assertEquals("N", device.text("d/n.txt"))
        assertEquals("edited in the editor", device.text("$aside/a.txt"), "the folder set aside did not reach the device")
        assertEquals("B", device.text("$aside/b.txt"))
        assertEquals(1, device.count(aside))
        assertEquals(emptySet<String>(), pending())
        noNotices()
    }

    @Test
    fun `a folder removed while the folder opened and made again under its name, its events lost, loses its files on the device and stays`() {
        device.addFile("dir/a.txt", "A")
        device.addFile("dir/sub/b.txt", "B")
        device.addFile("keep.txt", "K")
        runBlocking { first.initialSync(device.treeUri, mirror) { _, _ -> } }

        changedUnheardWhileOpening {
            assertTrue(removedAndMadeAgain("dir"))
        }
        first.startWatching(mirror, device.treeUri)

        assertTrue(
            awaitTrue { !device.exists("dir/a.txt") && !device.exists("dir/sub") },
            "what the folder held when it was removed was left on the device: ${device.childNames("dir")}",
        )
        assertTrue(awaitTrue { first.session.underway().isEmpty() })
        assertEquals(true, device.find("dir")?.isDirectory, "the folder made again under its name was taken off the device")
        assertEquals(emptyList<String>(), device.childNames("dir"))
        assertEquals("K", device.text("keep.txt"))
        assertTrue(awaitTrue { pending().isEmpty() }, "a removal was left in the journal: ${pending()}")
        noNotices()
    }

    @Test
    fun `a folder removed while the folder opened and made again under its name, its events lost, loses its files on the device at the next open after the process died`() {
        device.addFile("dir/a.txt", "A")
        device.addFile("dir/sub/b.txt", "B")
        device.addFile("keep.txt", "K")
        runBlocking { first.initialSync(device.treeUri, mirror) { _, _ -> } }
        probing()

        var journalAtDeath: ByteArray? = null
        var made = false
        device.onListed = {
            if (!made) {
                made = removedAndMadeAgain("dir")
                eventsLost()
            }
        }
        val died = runCatching {
            runBlocking {
                first.initialSync(device.treeUri, mirror, recordChanges = true) { done, total ->
                    if (done == total) {
                        journalAtDeath = first.deleteJournal().takeIf { it.isFile }?.readBytes() ?: ByteArray(0)
                        throw ProcessDeath()
                    }
                }
            }
        }
        device.onListed = null
        assertTrue(made && died.exceptionOrNull() is ProcessDeath, "precondition: the open did not die as arranged: $died")
        first.deleteJournal().writeBytes(checkNotNull(journalAtDeath))

        nextOpen()

        assertFalse(device.exists("dir/a.txt"), "a file of the folder removed while it opened was left on the device")
        assertFalse(device.exists("dir/sub"), "a folder of the folder removed while it opened was left on the device")
        assertEquals(true, device.find("dir")?.isDirectory, "the folder made again under its name was taken off the device")
        assertEquals("K", device.text("keep.txt"))
        assertEquals(emptySet<String>(), pending())
        noNotices()
    }

    @Test
    fun `a folder removed and made again under its name while the folder was watched loses its files on the device at the next open after the process died`() {
        device.addFile("dir/a.txt", "A")
        device.addFile("dir/sub/b.txt", "B")
        device.addFile("keep.txt", "K")
        watching()

        // Their events never reach the watcher: the process dies with them in the kernel's queue.
        assertTrue(removedAndMadeAgain("dir"))
        nextOpen()

        assertFalse(device.exists("dir/a.txt"), "a file of the folder removed before the process died was left on the device")
        assertFalse(device.exists("dir/sub"), "a folder of the folder removed before the process died was left on the device")
        assertEquals(true, device.find("dir")?.isDirectory, "the folder made again under its name was taken off the device")
        assertFalse(File(mirror, "dir/a.txt").exists(), "the next open copied a removed file back")
        assertEquals("K", device.text("keep.txt"))
        assertEquals(emptySet<String>(), pending())
        noNotices()
    }

    @Test
    fun `a row no path can be made of does not keep the next open after the process died from deleting a removed file`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        watching()
        val record = File(mirror.path + SafSyncEngine.SYNCED_RECORD_SUFFIX)
        val lines = record.readLines()
        val bad = SafSyncEngine.recordLine("${SafSyncEngine.escapeRecordPath("a\u0000.txt")}\t1\t5", ByteArray(32))
        record.writeText((listOf(lines.first(), bad) + lines.drop(1)).joinToString("\n"))

        // Its event never reaches the watcher: the process dies with it in the kernel's queue.
        assertTrue(File(mirror, "b.txt").delete())
        nextOpen()

        assertFalse(device.exists("b.txt"), "a row no path can be made of kept the removal from being written down (NUL)")
        assertFalse(File(mirror, "b.txt").exists(), "the next open copied the deleted file back")
        assertEquals("A", device.text("a.txt"))
        assertEquals(emptySet<String>(), pending())
    }

    @Test
    fun `a file deleted while an open that could not list its folder ran, its event lost, is deleted on the device at the next open after the process died`() {
        device.addFile("sub/a.txt", "A")
        device.addFile("sub/b.txt", "B")
        device.addFile("keep.txt", "K")
        runBlocking { first.initialSync(device.treeUri, mirror) { _, _ -> } }
        probing()
        val sub = checkNotNull(device.find("sub")).id
        var removed = false
        device.onListed = {
            if (it == sub) {
                if (!removed) {
                    removed = File(mirror, "sub/b.txt").delete()
                    eventsLost()
                }
                throw IOException("offline")
            }
        }
        runBlocking { first.initialSync(device.treeUri, mirror, recordChanges = true) { _, _ -> } }
        device.onListed = null
        assertTrue(removed, "precondition: the open did not list the folder")
        assertEquals(setOf("sub/b.txt"), pending(), "what the open wrote down of the folder it could not list")

        // The process dies before the watcher takes over.
        nextOpen()

        assertFalse(device.exists("sub/b.txt"), "the file deleted while the folder opened was left on the device")
        assertFalse(File(mirror, "sub/b.txt").exists(), "the next open copied the deleted file back")
        assertEquals("A", device.text("sub/a.txt"))
        assertEquals("K", device.text("keep.txt"))
        assertEquals(emptySet<String>(), pending())
        noNotices()
    }

    @Test
    fun `files deleted once the open had passed them, as it wrote its record, are deleted on the device at the next open after the process died`() {
        device.addFile("a.txt", "A")
        device.addFile("b.txt", "B")
        runBlocking { first.initialSync(device.treeUri, mirror) { _, _ -> } }
        // New on the device since: the open fetches it.
        device.addFile("new.txt", "N")
        var removed = false
        first.beforeOpenRecord = { removed = File(mirror, "b.txt").delete() && File(mirror, "new.txt").delete() }
        runBlocking { first.initialSync(device.treeUri, mirror, recordChanges = true) { _, _ -> } }
        first.beforeOpenRecord = {}
        assertTrue(removed, "precondition: the files were not deleted as the open wrote its record")

        // Their events never reach the watcher: the process dies with them in the kernel's queue.
        nextOpen()

        assertFalse(device.exists("b.txt"), "the file deleted once the open had passed it was left on the device")
        assertFalse(device.exists("new.txt"), "the file fetched and deleted while the folder opened was left on the device")
        assertEquals("A", device.text("a.txt"))
        assertEquals(emptySet<String>(), pending())
        noNotices()
    }

    @Test
    fun `a file deleted as an open that could not list its folder wrote its record is deleted on the device at the next open after the process died`() {
        device.addFile("sub/a.txt", "A")
        device.addFile("sub/b.txt", "B")
        device.addFile("keep.txt", "K")
        runBlocking { first.initialSync(device.treeUri, mirror) { _, _ -> } }
        val sub = checkNotNull(device.find("sub")).id
        device.onListed = { if (it == sub) throw IOException("offline") }
        var removed = false
        first.beforeOpenRecord = { removed = File(mirror, "sub/b.txt").delete() }
        runBlocking { first.initialSync(device.treeUri, mirror, recordChanges = true) { _, _ -> } }
        first.beforeOpenRecord = {}
        device.onListed = null
        assertTrue(removed, "precondition: the file was not deleted as the open wrote its record")

        // Its event never reaches the watcher: the process dies with it in the kernel's queue.
        nextOpen()

        assertFalse(device.exists("sub/b.txt"), "the file deleted as the open wrote its record was left on the device")
        assertFalse(File(mirror, "sub/b.txt").exists(), "the next open copied the deleted file back")
        assertEquals("A", device.text("sub/a.txt"))
        assertEquals("K", device.text("keep.txt"))
        assertEquals(emptySet<String>(), pending())
        noNotices()
    }

    @Test
    fun `a folder removed while an open that could not list the folder around it ran, its events lost, loses its files on the device and keeps what no open read at the next open after the process died`() {
        device.addFile("sub/a.txt", "A")
        device.addFile("sub/inner/c.txt", "C")
        device.addFile("sub/inner/deeper/d.txt", "D")
        device.addFile("sub/inner/deeper/.git/HEAD", "ref")
        device.addFile("keep.txt", "K")
        runBlocking { first.initialSync(device.treeUri, mirror) { _, _ -> } }
        probing()
        val sub = checkNotNull(device.find("sub")).id
        var removed = false
        device.onListed = {
            if (it == sub) {
                if (!removed) {
                    removed = File(mirror, "sub/inner").deleteRecursively()
                    eventsLost()
                }
                throw IOException("offline")
            }
        }
        runBlocking { first.initialSync(device.treeUri, mirror, recordChanges = true) { _, _ -> } }
        device.onListed = null
        assertTrue(removed, "precondition: the open did not list the folder")

        // The process dies before the watcher takes over.
        nextOpen()

        assertFalse(device.exists("sub/inner/c.txt"), "a file of the folder removed while the folder opened was left on the device")
        assertFalse(device.exists("sub/inner/deeper/d.txt"), "a file of the folder removed while the folder opened was left on the device")
        assertEquals("ref", device.text("sub/inner/deeper/.git/HEAD"))
        // One folder told of: the delete of the highest covers what is under it.
        assertEquals(listOf("inner"), kept, "the folder holding what no open read was not kept and said so")
        assertEquals("A", device.text("sub/a.txt"))
        assertEquals("K", device.text("keep.txt"))
        assertTrue(awaitTrue { pending().isEmpty() }, "a removal was left in the journal: ${pending()}")
        assertTrue(refused.isEmpty() && busy.isEmpty(), "told $refused $busy")
    }

    @Test
    fun `a folder renamed while an open that could not list the folder around it ran, its events lost, is renamed on the device after the process died`() {
        device.addFile("sub/a.txt", "A")
        device.addFile("sub/inner/c.txt", "C")
        device.addFile("sub/inner/.git/HEAD", "ref")
        device.addFile("keep.txt", "K")
        runBlocking { first.initialSync(device.treeUri, mirror) { _, _ -> } }
        probing()
        val sub = checkNotNull(device.find("sub")).id
        var moved = false
        device.onListed = {
            if (it == sub) {
                if (!moved) {
                    moved = File(mirror, "sub/inner").renameTo(File(mirror, "sub/moved"))
                    eventsLost()
                }
                throw IOException("offline")
            }
        }
        runBlocking { first.initialSync(device.treeUri, mirror, recordChanges = true) { _, _ -> } }
        device.onListed = null
        assertTrue(moved, "precondition: the open did not list the folder")

        // The process dies before the watcher takes over.
        nextOpenWatching()

        assertEquals(
            listOf("C", "ref", "A", "K"), settledOnDevice("sub/moved/c.txt", "sub/moved/.git/HEAD", "sub/a.txt", "keep.txt"),
            "the folder renamed while its events were lost was not renamed on the device",
        )
        assertFalse(device.exists("sub/inner"))
        assertTrue(device.deleteCalls.isEmpty(), "a delete was sent for what had only been moved: ${device.deleteCalls}")
    }

    @Test
    fun `a file whose copy was gone before an open that could not list its folder began is not deleted on the device`() {
        device.addFile("sub/a.txt", "A")
        device.addFile("sub/b.txt", "B")
        device.addFile("keep.txt", "K")
        runBlocking { first.initialSync(device.treeUri, mirror) { _, _ -> } }
        // Gone while nothing watched the folder: nothing says the person removed it.
        assertTrue(File(mirror, "sub/b.txt").delete())
        val sub = checkNotNull(device.find("sub")).id
        device.onListed = { if (it == sub) throw IOException("offline") }
        runBlocking { first.initialSync(device.treeUri, mirror, recordChanges = true) { _, _ -> } }
        device.onListed = null

        nextOpen()

        assertEquals("B", device.text("sub/b.txt"), "a file no removal in a watch took was deleted on the device")
        assertEquals("B", File(mirror, "sub/b.txt").readText(), "the next open did not copy the file back")
        assertEquals(emptySet<String>(), pending())
    }

    /**
     * The person removes the folder d with its file k.txt, and another app puts late.txt in the device's d once the
     * watcher has queued the removal: the device declines it when the writer sends it, for the file the mirror never read.
     */
    private fun declinedDrainRemovedAndSent() {
        first.session.holdTaking()
        assertTrue(File(mirror, "d").deleteRecursively(), "precondition: d was not removed")
        fire(FileObserver.DELETE, "d/k.txt")
        fire(FileObserver.DELETE or SafSyncEngine.IN_ISDIR, "d")
        first.dispatched()
        assertTrue(
            awaitTrue { first.session.underway().any { it.type == SyncType.DELETE && it.localPath == File(mirror, "d").path } },
            "precondition: the removal of d was never queued",
        )
        assertEquals(emptyList<String>(), kept, "precondition: the removal was declined before it was sent")
        device.addFile("d/late.txt", "L")
        first.session.releaseTaking()
        sentOut()
        assertEquals(listOf("d"), kept, "precondition: the device did not keep the folder")
    }

    @Test
    fun `a folder removal the device declined is not told of again by the next open when the mark could not be written as the writer sent it`() {
        device.addFile("d/k.txt", "K")
        watching(holding = false)
        // Where the watch adds to its mark there is a folder now, which nothing can be appended to.
        val mark = File(markDir, marks().single())
        assertTrue(mark.delete() && mark.mkdir(), "precondition: the mark was not replaced")
        declinedDrainRemovedAndSent()

        nextOpenWatching()

        assertEquals(listOf("d"), kept, "the folder the device kept was told of again")
        assertEquals("L", device.text("d/late.txt"))
        assertEquals(emptySet<String>(), pending())
    }

    @Test
    fun `a lost removal of another folder at the name of one the device declined to remove is written down`() {
        device.addFile("d/k.txt", "K")
        watching(holding = false)
        declinedDrainRemovedAndSent()
        val declined = first.pendingRemovals().single { it.isDirectory }
        assertTrue(declined.kept, "precondition: the removal was not kept")
        // A death left a mark of another folder watched at d since, gone from the copy with its events.
        val rootKey = checkNotNull(SafSyncEngine.directoryKeyOf(mirror)).toString()
        val other = rootKey.replace(Regex("ino=[0-9]+"), "ino=7")
        assertNotEquals(other, declined.key, "precondition: the folder kept is the other one")
        File(markDir, "${mirror.name}.dead.1").writeText("W\t$rootKey\t\nW\t$other\td\n")

        first.settleLeftMarks(mirror)

        assertEquals(
            listOf(other), first.pendingRemovals().filter { it.path == File(mirror, "d").path && !it.kept }.map { it.key },
            "the removal of the other folder was not written down",
        )
    }

    @Test
    fun `a folder renamed, its inner folders made again at the old name, unheard before the process died, is renamed on the device with its history`() {
        device.addFile("p/a/pa.txt", "PA")
        device.addFile("p/a/b/pb.txt", "PB")
        device.addFile("p/a/b/.git/HEAD", "ref")
        watching()

        assertTrue(File(mirror, "p").renameTo(File(mirror, "q")))
        assertTrue(File(mirror, "p/a/b").mkdirs())
        nextOpenWatching()

        assertTrue(awaitTrue { engines.last().session.underway().isEmpty() }, "the engine was still sending")
        assertEquals(
            listOf("PA", "PB", "ref"),
            listOf("q/a/pa.txt", "q/a/b/pb.txt", "q/a/b/.git/HEAD").map(device::text),
            "the folder renamed lost what the open never read",
        )
        assertTrue(device.exists("p/a/b"), "the folder made again did not reach the device")
        assertEquals(emptyList<String>(), device.childNames("p/a/b"), "the folder made again holds what the renamed one held")
        assertTrue(device.deleteCalls.isEmpty(), "a delete was sent: ${device.deleteCalls}")
        noNotices()
    }

    /** How many documents named [name] the device holds directly in any folder at its top. */
    private fun landedCarryCopiesOf(name: String) = device.childNames("").distinct().sumOf { device.count("$it/$name") }

    /** `rm dir/a.txt`, which the device refuses, so its line stays in the journal while the person goes on. */
    private fun landedCarryRefusedRemoval() {
        device.addFile("dir/a.txt", "A")
        device.addFile("dir/b.txt", "B")
        watching(holding = false)
        device.refuseDeletes = true
        removed("dir/a.txt")
        first.dispatched()
        sentOut()
        device.refuseDeletes = false
        assertEquals(setOf("dir/a.txt"), pending(), "precondition: the refused removal was not kept")
    }

    @Test
    fun `a file removal the device refused, in a folder whose rename the device refused, is sent at the next open where another app made a folder at the new name`() {
        landedCarryRefusedRemoval()

        // The process dies as the device refuses the rename, before anything else of it is done.
        var disk: Map<File, ByteArray?>? = null
        device.onRename = { if (disk == null) disk = appFiles() }
        device.refuseRenames = true
        device.refusedCreates = setOf("moved")
        renamedUnsent("dir", "moved")
        first.dispatched()
        sentOut()
        device.onRename = null
        device.refuseRenames = false
        device.refusedCreates = emptySet()
        putBack(checkNotNull(disk))
        assertEquals("A", device.text("dir/a.txt"), "precondition: the device renamed the folder")
        device.addFile("moved/m.txt", "M")

        nextOpenWatching()

        assertTrue(awaitTrue { engines.last().session.underway().isEmpty() }, "the engine was still sending")
        assertEquals(0, landedCarryCopiesOf("a.txt"), "the file removed came back")
        assertEquals(1, landedCarryCopiesOf("m.txt"), "the other app's file was not kept")
    }

    @Test
    fun `a file removal the device refused, in a folder renamed twice on the device, is sent at the next open when the process died before its line followed`() {
        landedCarryRefusedRemoval()

        // Both renames are heard before either is sent, and the process dies as the device takes the first of them.
        var disk: Map<File, ByteArray?>? = null
        device.onRename = { if (disk == null) disk = appFiles() }
        first.session.holdTaking()
        renamedUnsent("dir", "moved")
        renamedUnsent("moved", "final")
        first.dispatched()
        first.session.releaseTaking()
        sentOut()
        device.onRename = null
        assertTrue(device.exists("final/a.txt"), "precondition: the folder was not renamed on the device")
        putBack(checkNotNull(disk))

        nextOpenWatching()

        assertEquals(listOf(null, "B"), settledOnDevice("final/a.txt", "final/b.txt"))
        assertFalse(device.exists("moved"), "the folder stayed on the device under the name it passed through")
        assertFalse(File(mirror, "final/a.txt").exists(), "the file deleted came back")
    }

    /**
     * `mv dir moved` heard and never sent, then another app on the device removed `dir` and made a folder of its own at
     * `moved`, holding a file of the same bytes as the one the person removed.
     */
    private fun landedCarryRenameHeldAndReplacedElsewhere(beforeRename: () -> Unit = {}) {
        landedCarryRefusedRemoval()
        first.session.holdLiveJobs()
        beforeRename()
        renamedUnsent("dir", "moved")
        first.dispatched()
        device.removeElsewhere("dir")
        device.addFile("moved/a.txt", "A")
    }

    @Test
    fun `a file removal the device refused is not sent into a folder another app made at the name its folder was renamed to and put back from`() {
        var marksBefore = emptyMap<File, ByteArray?>()
        landedCarryRenameHeldAndReplacedElsewhere { marksBefore = appFiles().filterKeys { it.parentFile == markDir } }
        // Put back unheard, with the mark of before the rename, as when the process died before the watch told of either.
        assertTrue(File(mirror, "moved").renameTo(File(mirror, "dir")), "precondition: the folder was not put back")
        putBack(appFiles().filterKeys { it.parentFile != markDir } + marksBefore)

        nextOpenWatching()

        assertTrue(awaitTrue { engines.last().session.underway().isEmpty() }, "the engine was still sending")
        assertEquals("A", device.text("moved/a.txt"), "a file the person never removed was deleted on the device")
    }

    @Test
    fun `a file removal the device refused is not sent into a folder another app made at its folder's new name when the record cannot be read`() {
        landedCarryRenameHeldAndReplacedElsewhere()
        File(mirror.path + SafSyncEngine.SYNCED_RECORD_SUFFIX).writeText("not a record\n")

        nextOpenWatching()

        assertTrue(awaitTrue { engines.last().session.underway().isEmpty() }, "the engine was still sending")
        assertEquals("A", device.text("moved/a.txt"), "a file the person never removed was deleted on the device")
    }

    @Test
    fun `a file removal the device refused is not sent into a folder another app made at its folder's new name when the record names no file under the old name`() {
        // A folder whose name starts as the old one does, under which the record names a file.
        device.addFile("dir2/z.txt", "Z")
        landedCarryRenameHeldAndReplacedElsewhere()
        val record = File(mirror.path + SafSyncEngine.SYNCED_RECORD_SUFFIX)
        record.writeText(record.readLines().filterNot { it.startsWith("dir/") }.joinToString("\n", postfix = "\n"))
        assertTrue(record.readLines().any { it.startsWith("dir2/z.txt\t") }, "precondition: the record names no file under dir2")

        nextOpenWatching()

        assertTrue(awaitTrue { engines.last().session.underway().isEmpty() }, "the engine was still sending")
        assertEquals("A", device.text("moved/a.txt"), "a file the person never removed was deleted on the device")
        assertEquals("Z", device.text("dir2/z.txt"))
    }

    @Test
    fun `a file removal the device refused is not sent into a folder another app made at its folder's new name when the old name could not be listed`() {
        device.addFile("x/dir/a.txt", "A")
        device.addFile("x/dir/b.txt", "B")
        device.addDir("y")
        watching(holding = false)
        device.refuseDeletes = true
        removed("x/dir/a.txt")
        first.dispatched()
        sentOut()
        device.refuseDeletes = false
        assertEquals(setOf("x/dir/a.txt"), pending(), "precondition: the refused removal was not kept")
        first.session.holdLiveJobs()
        renamedUnsent("x/dir", "y/moved")
        first.dispatched()
        device.addFile("y/moved/a.txt", "A")
        val x = checkNotNull(device.find("x")).id
        device.onListed = { if (it == x) throw IOException("offline") }

        nextOpenWatching()

        assertTrue(awaitTrue { engines.last().session.underway().isEmpty() }, "the engine was still sending")
        device.onListed = null
        assertEquals("A", device.text("y/moved/a.txt"), "a file the person never removed was deleted on the device")
    }
}

/** How a test ends an open where a death would, past every handler that would carry on. */
private class ProcessDeath : Error("the process is gone")

/** The same cases on a provider whose document ids are their paths, as external storage gives them. */
class SafPendingDeletePathIdTest : SafPendingDeleteTest() {
    override val pathIds get() = true
}
