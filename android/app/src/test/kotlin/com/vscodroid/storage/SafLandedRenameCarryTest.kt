package com.vscodroid.storage

import android.os.FileObserver
import io.mockk.unmockkAll
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.io.File
import java.io.IOException

/**
 * What the person did in a device folder's copy that the device took only in part when the process ended, or that the
 * app could not write down after the device took it: a folder the device renamed while the journal's lines and the
 * record's rows under its old name had not followed, a folder renamed twice of which the device took one rename, and a
 * folder made in the editor that never reached the device. The next open finishes what the person did, from what the
 * journal, the record and the folder's mark hold, without bringing back what was removed and without removing what was
 * not.
 *
 * Engines stand for processes as in [SafPendingDeleteTest]: one left without being shut down is a process that ended,
 * and what the journal, the record and the marks held at the moment it ended is put back before the next one opens.
 * `device.onRename` runs before the device renames, so what it takes is what the app's files hold just after the device
 * renamed and before anything else of that rename is done.
 */
class SafLandedRenameCarryTest {

    @TempDir
    lateinit var root: File

    private lateinit var mirror: File
    private lateinit var filesDir: File
    private val device = SafVirtualDevice()
    private lateinit var first: SafSyncEngine
    private val engines = mutableListOf<SafSyncEngine>()

    /** The tags the folders carry on the filesystem, which a process that ends leaves where they are. */
    private val fakeTags = FakeFolderTags()
    private var tags: FolderTags = fakeTags

    /** The delivery of each directory the watching engine watches, as the kernel would call it. */
    private val deliveries = mutableMapOf<String, (Int, String?) -> Unit>()
    private val refused = mutableListOf<String>()
    private val markDir by lazy { File(filesDir, SafSyncEngine.WATCH_MARK_DIR) }
    private val record by lazy { File(mirror.path + SafSyncEngine.SYNCED_RECORD_SUFFIX) }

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
        // A folder's departure is never sent on its own: the window a rename may claim it in never closes.
        first.monotonicClock = { 10_000L }
    }

    @AfterEach
    fun tearDown() {
        engines.asReversed().forEach { it.shutdown() }
        record.delete()
        File(mirror.path + SafSyncEngine.SORTED_RECORD_SUFFIX).delete()
        unmockkAll()
    }

    private fun prepare(engine: SafSyncEngine) = engine.apply {
        folderTags = tags
        // A process that ended writes nothing more: what the engines before were told of is handled first.
        engines.forEach { it.dispatched() }
        directoryWatchFactory = { _, _ ->
            object : OpenWatch {
                override fun start() = Unit
                override fun stop() = Unit
            }
        }
        onDeleteRefused = { refused += it.name }
        // Each engine stands for a process of its own, whose marks the next one settles.
        processToken = "process-${engines.size}"
        engines += this
    }

    /** The first engine opens the folder as the editor does and watches it; [holding] keeps what it queues from being sent. */
    private fun watching(holding: Boolean = true) {
        runBlocking { first.initialSync(device.treeUri, mirror, recordChanges = true) { _, _ -> } }
        first.startWatching(mirror, device.treeUri)
        assertTrue(awaitTrue { first.replayOver() }, "precondition: what the open recorded was never sent")
        if (holding) first.session.holdLiveJobs()
    }

    private fun fire(event: Int, path: String) {
        val file = File(mirror, path)
        deliveries.getValue(file.parentFile.absolutePath)(event, file.name)
    }

    /**
     * The next process opens the folder and watches it, as the editor does, so that a rescan the open asks for runs.
     * With [hearing], [fire] tells this engine's watches, and its departures wait as the first engine's do.
     */
    private fun nextOpenWatching(hearing: Boolean = false): SafSyncEngine {
        val engine = prepare(SafSyncEngine(device.context))
        if (hearing) {
            engine.directoryWatchFactory = first.directoryWatchFactory
            engine.monotonicClock = { 10_000L }
        }
        opensNext(engine, device.treeUri, mirror)
        engine.startWatching(mirror, device.treeUri)
        settle(engine)
        return engine
    }

    /**
     * What the journal, the record, its receipts, the folders it names beside it and the marks hold now, which [putBack]
     * leaves as a process ending now would.
     */
    private fun appFiles(): Map<File, ByteArray?> =
        (listOf(first.deleteJournal(), record, first.receiptsJournal(record), File(mirror.path + SafSyncEngine.SORTED_RECORD_SUFFIX)) +
            markDir.listFiles().orEmpty())
            .associateWith { file -> file.takeIf { it.isFile }?.readBytes() }

    private fun putBack(files: Map<File, ByteArray?>) {
        markDir.listFiles()?.forEach { it.delete() }
        for ((file, bytes) in files) if (bytes == null) file.delete() else file.writeBytes(bytes)
    }

    private fun journal(): Map<String, PendingDelete> = synchronized(SafSyncEngine.deleteJournalLock) {
        first.readDeleteJournal().associateBy { File(it.path).toRelativeString(mirror) }
    }

    /** The removals still to be sent; one the device declined, kept for what comes after it, is not one. */
    private fun pending(): Set<String> = synchronized(SafSyncEngine.deleteJournalLock) {
        first.readDeleteJournal().filterNot { it.kept }.mapTo(HashSet()) { File(it.path).toRelativeString(mirror) }
    }

    /** Whether the record has a row for the file at [path]. */
    private fun recordNames(path: String) = record.readLines().any { it.startsWith("$path\t") }

    /** The editor renames the folder [from] to [to] and the watching engine hears it. */
    private fun renamedUnsent(from: String, to: String) {
        assertTrue(File(mirror, from).renameTo(File(mirror, to)), "precondition: $from was not renamed")
        fire(FileObserver.MOVED_FROM or SafSyncEngine.IN_ISDIR, from)
        fire(FileObserver.MOVED_TO or SafSyncEngine.IN_ISDIR, to)
        assertTrue(
            awaitTrue { deliveries.containsKey(File(mirror, to).absolutePath) },
            "precondition: the folder renamed was not watched under its new name",
        )
    }

    private fun removed(path: String, isDirectory: Boolean = false) {
        assertTrue(File(mirror, path).delete(), "precondition: $path was not removed")
        fire(if (isDirectory) FileObserver.DELETE or SafSyncEngine.IN_ISDIR else FileObserver.DELETE, path)
    }

    private fun sentOut(engine: SafSyncEngine = first) =
        assertTrue(awaitTrue { engine.session.underway().isEmpty() }, "precondition: the engine was still sending")

    /** `rm dir/a.txt` heard, which the device refuses, so its line, with the device's copy, stays while the person goes on. */
    private fun refusedRemoval() {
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

    /** The file removed at [path] is on neither side after the next open. */
    private fun assertStaysRemoved(path: String) {
        assertFalse(device.exists(path), "the file removed came back on the device")
        assertFalse(File(mirror, path).exists(), "the file removed came back in the editor")
    }

    @Test
    fun `a refused removal in a folder renamed where the device does not give the new name back stays removed`() {
        refusedRemoval()
        device.unnamed = setOf("moved")
        renamedUnsent("dir", "moved")
        first.dispatched()
        sentOut()
        device.unnamed = emptySet()
        assertTrue(device.find("moved")?.isDirectory == true, "precondition: the device did not rename the folder")

        nextOpenWatching()

        assertStaysRemoved("moved/a.txt")
        assertEquals("B", device.text("moved/b.txt"))
    }

    // A file removal whose line carries no copy of the device's file, in a folder the device then renamed.

    /** How far the job of a rename the device took had gone when the process ended. */
    private enum class RenameJobReached { DEVICE_RENAMED, LINES_MOVED, ROWS_MOVED }

    /**
     * `rm dir/a.txt`, unheard before the process ended: the next process, which this answers watching and hearing, writes
     * its removal down from the mark the first left, with no copy of the device's file, and the device refuses its delete.
     */
    private fun lostRemovalRefused(): SafSyncEngine {
        device.addFile("dir/a.txt", "A")
        device.addFile("dir/b.txt", "B")
        watching()
        assertTrue(File(mirror, "dir/a.txt").delete())

        device.refuseDeletes = true
        val second = nextOpenWatching(hearing = true)
        device.refuseDeletes = false
        assertEquals(setOf("dir/a.txt"), pending(), "precondition: the removal found after the process ended was not kept")
        assertNull(journal().getValue("dir/a.txt").deviceCopy(), "precondition: the removal's line carries a copy of its own")
        return second
    }

    @Test
    fun `a rename whose rows cannot be saved leaves its line for the next open, which sends a removal with no copy of its own`() {
        val second = lostRemovalRefused()
        // Not empty, so that it outlasts the failed rewrites, which clear what stands at their scratch name.
        val blocker = File(record.path + SafSyncEngine.PARTIAL_SUFFIX)
        assertTrue(File(blocker, "stays").mkdirs(), "precondition: nothing stands in the way of the record's rewrite")
        // The device takes no removal yet, or the comparison made for the rows that stay behind sends it in this session.
        device.refuseDeletes = true
        renamedUnsent("dir", "moved")
        second.dispatched()
        sentOut(second)
        compared(second)
        device.refuseDeletes = false
        assertEquals("A", device.text("moved/a.txt"), "precondition: the device did not rename the folder")
        assertTrue(recordNames("dir/b.txt"), "precondition: the record's rows followed the rename")
        assertTrue(blocker.deleteRecursively())

        nextOpenWatching()

        assertStaysRemoved("moved/a.txt")
        assertEquals("B", device.text("moved/b.txt"))
    }

    /**
     * `rm dir/a.txt`, unheard before the process ended: the next process writes its removal down from the mark the first
     * left, with no copy of the device's file, and the device refuses its delete. Then `mv dir moved` in that process,
     * which the device takes, and that process ends where [reached] says.
     *
     * A process ending between the steps of the rename's job is put together from what each file held then: the job moves
     * the journal's lines under the new name, then the record's rows and the folders it names, then finishes the rename's
     * own line and marks the old name done. Each of those replaces or adds to one file, so the files are those at the
     * device's rename with the steps before the end applied by the code that makes them.
     */
    private fun lostRemovalThenRenamed(reached: RenameJobReached, thenOpen: Boolean = true) {
        val second = lostRemovalRefused()

        var atRename: Map<File, ByteArray?>? = null
        device.onRename = { if (atRename == null) atRename = appFiles() }
        // The device takes no removal yet, or a comparison made once the rename is over can send it in this process.
        device.refuseDeletes = true
        renamedUnsent("dir", "moved")
        second.dispatched()
        sentOut(second)
        compared(second)
        device.refuseDeletes = false
        device.onRename = null
        assertEquals("A", device.text("moved/a.txt"), "precondition: the device did not rename the folder")
        putBack(checkNotNull(atRename))
        assertEquals(setOf("dir/a.txt", "dir"), pending(), "precondition: the journal moved on before the device renamed")
        assertTrue(recordNames("dir/b.txt") && !recordNames("moved/b.txt"), "precondition: the record's rows followed the rename")
        if (reached != RenameJobReached.DEVICE_RENAMED) {
            val departure = journal().getValue("dir")
            val moved = File(mirror, "moved")
            assertTrue(second.carryDeletesUnder(departure.path, departure.key, departure.path, moved.path))
            assertEquals(setOf("moved/a.txt", "dir"), pending(), "precondition: the removal's line did not follow the rename")
            if (reached == RenameJobReached.ROWS_MOVED) {
                second.moveRecordedUnder(File(mirror, "dir"), moved)
                assertTrue(
                    recordNames("moved/b.txt") && !recordNames("dir/b.txt"),
                    "precondition: the record's rows did not follow the rename",
                )
            } else {
                assertTrue(recordNames("dir/b.txt") && !recordNames("moved/b.txt"), "precondition: the record's rows followed the rename")
            }
        }

        if (thenOpen) nextOpenWatching()
    }

    /**
     * The open of the next process, with a directory standing where [file]'s rewrite writes: it fails, having copied
     * nothing back, and the directory goes before the open after.
     */
    private fun openFailsWhileItCannotReplace(file: File) {
        val blocker = File(file.path + SafSyncEngine.PARTIAL_SUFFIX)
        assertTrue(blocker.mkdir(), "precondition: nothing stands in the way of the rewrite")
        val blocked = prepare(SafSyncEngine(device.context))
        assertThrows(PendingRemovalsUnsavedException::class.java) {
            opensNext(blocked, device.treeUri, mirror)
        }
        assertFalse(File(mirror, "moved/a.txt").exists(), "the open copied the removed file back")
        // The failed rewrite of the record clears what stands at its scratch name; the journal's does not.
        assertTrue(!blocker.exists() || blocker.delete(), "precondition: the directory in the way of the rewrite stayed")
    }

    @Test
    fun `a file removal found after the process ended, in a folder then renamed on the device, is sent at the next open when the process ended before its line and row followed`() {
        lostRemovalThenRenamed(RenameJobReached.DEVICE_RENAMED)

        assertStaysRemoved("moved/a.txt")
        assertEquals("B", device.text("moved/b.txt"))
        assertFalse(device.exists("dir"))
    }

    @Test
    fun `a file removal found after the process ended, in a folder then renamed on the device, is sent at the next open when the process ended after its line followed and before its row did`() {
        lostRemovalThenRenamed(RenameJobReached.LINES_MOVED)

        assertStaysRemoved("moved/a.txt")
        assertEquals("B", device.text("moved/b.txt"))
        assertFalse(device.exists("dir"))
    }

    @Test
    fun `a file removal found after the process ended, in a folder then renamed on the device, is sent at the next open when the process ended after its line and row followed and before the rename was done with`() {
        lostRemovalThenRenamed(RenameJobReached.ROWS_MOVED)

        assertStaysRemoved("moved/a.txt")
        assertEquals("B", device.text("moved/b.txt"))
        assertFalse(device.exists("dir"))
    }

    @Test
    fun `a file removal a rescan after lost events wrote under a folder's new name is sent at the next open when the process ended as the device took the rename`() {
        device.addFile("dir/a.txt", "A")
        device.addFile("dir/b.txt", "B")
        watching(holding = false)
        // Renamed and a file in it removed while events were lost: the rescan sends the rename and writes the removal
        // down under the new name.
        assertTrue(File(mirror, "dir").renameTo(File(mirror, "moved")))
        assertTrue(File(mirror, "moved/a.txt").delete())
        var atRename: Map<File, ByteArray?>? = null
        var writtenFirst = false
        device.onRename = {
            if (atRename == null) {
                // The rename the rescan sends is taken while the rescan still looks for what was removed: the device
                // renames here once the removal is written down.
                writtenFirst = awaitTrue { "moved/a.txt" in pending() }
                atRename = appFiles()
            }
        }
        // Nothing after the rename reaches the device, as with a process that ends there.
        device.refuseDeletes = true
        first.reconcileAfterOverflow(mirror, device.treeUri, first.session)
        first.dispatched()
        sentOut()
        device.onRename = null
        device.refuseDeletes = false
        assertEquals("A", device.text("moved/a.txt"), "precondition: the device did not rename the folder")
        assertTrue(writtenFirst, "precondition: the rescan did not write the removal down before the device renamed")
        putBack(checkNotNull(atRename))
        assertTrue("moved/a.txt" in pending(), "precondition: the rescan did not write the removal down: ${pending()}")
        assertNull(journal().getValue("moved/a.txt").deviceCopy(), "precondition: the removal's line carries a copy of its own")
        assertTrue(recordNames("dir/b.txt") && !recordNames("moved/b.txt"), "precondition: the record's rows followed the rename")

        nextOpenWatching()

        assertStaysRemoved("moved/a.txt")
        assertEquals("B", device.text("moved/b.txt"))
        assertFalse(device.exists("dir"))
    }

    @Test
    fun `a rename a rescan after lost events sends is not taken before the removal that rescan found is written down`() {
        device.addFile("dir/a.txt", "A")
        device.addFile("dir/b.txt", "B")
        // Rows the rescan has to look at, so that working out what was removed takes it longer than the device takes to rename.
        repeat(1500) { device.addFile("pad/f$it.txt", "p$it") }
        watching(holding = false)
        assertTrue(File(mirror, "dir").renameTo(File(mirror, "moved")))
        assertTrue(File(mirror, "moved/a.txt").delete())
        var writtenAtRename: Boolean? = null
        // Not waited for: a process that ends once the device has renamed leaves what is written by then and nothing else.
        device.onRename = { if (writtenAtRename == null) writtenAtRename = "moved/a.txt" in pending() }

        first.reconcileAfterOverflow(mirror, device.treeUri, first.session)
        first.dispatched()
        sentOut()
        device.onRename = null

        assertEquals(true, writtenAtRename, "the device renamed the folder before the removal was written down")
        assertStaysRemoved("moved/a.txt")
        assertEquals("B", device.text("moved/b.txt"))
        assertFalse(device.exists("dir"))
    }

    // A file removal in a folder the device renamed, whose line the app could not move after it.

    /**
     * `rm dir/a.txt`, which the device refuses, then `mv dir moved`, which the device takes, while the journal cannot be
     * replaced: a directory stands where its rewrite writes. The removal's line stays under the old name, and with it the
     * record's rows and the rename's own line, which tell the next open that the device took the rename.
     */
    private fun renamedWhileTheJournalCannotBeReplaced() {
        refusedRemoval()
        val blocker = File(first.deleteJournal().path + SafSyncEngine.PARTIAL_SUFFIX)
        assertTrue(blocker.mkdir(), "precondition: nothing stands in the way of the journal's rewrite")
        // The device takes no removal yet, or the comparison made for the line that stays behind sends it in this session.
        device.refuseDeletes = true
        renamedUnsent("dir", "moved")
        first.dispatched()
        sentOut()
        compared(first)
        device.refuseDeletes = false
        assertTrue(blocker.delete(), "precondition: the directory in the way of the journal's rewrite stayed")
        assertEquals("A", device.text("moved/a.txt"), "precondition: the device did not rename the folder")
        assertTrue(pending().containsAll(listOf("dir/a.txt", "dir")), "precondition: the removal's line followed the rename")
        assertTrue(recordNames("dir/b.txt") && !recordNames("moved/b.txt"), "precondition: the record's rows followed the rename")
    }

    @Test
    fun `a file removal in a folder renamed on the device is sent at the next open when its line could not be moved and the folder was closed`() {
        renamedWhileTheJournalCannotBeReplaced()
        first.stopWatching()

        nextOpenWatching()

        assertStaysRemoved("moved/a.txt")
        assertEquals("B", device.text("moved/b.txt"))
    }

    @Test
    fun `an open that cannot save where a pending removal went fails, and the open after sends it`() {
        lostRemovalThenRenamed(RenameJobReached.DEVICE_RENAMED, thenOpen = false)

        openFailsWhileItCannotReplace(first.deleteJournal())
        nextOpenWatching()

        assertStaysRemoved("moved/a.txt")
        assertEquals("B", device.text("moved/b.txt"))
    }

    @Test
    fun `an open that cannot save the rows it moves fails, and the open after sends a removal that has no copy of its own`() {
        lostRemovalThenRenamed(RenameJobReached.DEVICE_RENAMED, thenOpen = false)

        openFailsWhileItCannotReplace(record)
        nextOpenWatching()

        assertStaysRemoved("moved/a.txt")
        assertEquals("B", device.text("moved/b.txt"))
    }

    @Test
    fun `a folder that keeps no identity is renamed on the device where a folder moved about inside it tells the rename`() {
        device.addDir("o/i")
        device.addFile("keep.txt", "K")
        fakeTags.refused += "o"
        watching()
        // Put there by another app: a rename carries it, and a delete and a create do not.
        device.addFile("o/other.txt", "O")
        assertTrue(File(mirror, "o").renameTo(File(mirror, "p")))
        assertTrue(File(mirror, "p/i").renameTo(File(mirror, "p/j")))

        nextOpenWatching()

        assertEquals(listOf("keep.txt", "p"), device.childNames("").sorted(), "the folder was not renamed on the device")
        assertEquals(listOf("j", "other.txt"), device.childNames("p").sorted())
    }

    @Test
    fun `a folder renamed here and removed by another app before the rename was sent keeps its files in the editor`() {
        device.addFile("d/a.txt", "A")
        device.addFile("keep.txt", "K")
        watching()
        renamedUnsent("d", "d2")
        device.removeElsewhere("d")

        nextOpenWatching()

        assertEquals("A", File(mirror, "d2/a.txt").takeIf { it.isFile }?.readText(), "the renamed folder lost its file in the editor")
        assertEquals("K", device.text("keep.txt"))
    }

    @Test
    fun `a file removal in a folder renamed on the device is still sent at the next open when its line could not be moved and the process ended`() {
        renamedWhileTheJournalCannotBeReplaced()

        nextOpenWatching()

        assertStaysRemoved("moved/a.txt")
        assertEquals("B", device.text("moved/b.txt"))
    }

    // Folders that hold no file the record can name.

    @Test
    fun `a folder removal inside a folder holding only empty folders, that folder then renamed on the device, is sent at the next open when the process ended before its line followed`() {
        device.addDir("e/f")
        device.addDir("e/g")
        device.addFile("keep.txt", "K")
        watching(holding = false)
        device.refuseDeletes = true
        removed("e/f", isDirectory = true)
        first.dispatched()
        sentOut()
        device.refuseDeletes = false
        assertEquals(setOf("e/f"), pending(), "precondition: the refused removal was not kept")

        var atRename: Map<File, ByteArray?>? = null
        device.onRename = { if (atRename == null) atRename = appFiles() }
        renamedUnsent("e", "e2")
        first.dispatched()
        sentOut()
        device.onRename = null
        assertTrue(device.find("e2/f")?.isDirectory == true, "precondition: the device did not rename the folder")
        putBack(checkNotNull(atRename))

        nextOpenWatching()

        assertFalse(device.exists("e2/f"), "the folder removed came back on the device")
        assertFalse(File(mirror, "e2/f").exists(), "the folder removed came back in the editor")
        assertTrue(device.find("e2/g")?.isDirectory == true, "a folder the person never removed was removed on the device")
        assertFalse(device.exists("e"), "the folder was made again on the device at its old name")
    }

    @Test
    fun `a folder holding only empty folders, renamed unheard before the process ended, is on the device only at its new name`() {
        device.addDir("e/f")
        device.addDir("e/g")
        device.addFile("keep.txt", "K")
        watching()

        assertTrue(File(mirror, "e").renameTo(File(mirror, "e2")))
        nextOpenWatching()

        assertFalse(device.exists("e"), "the folder stayed on the device under its old name: ${device.childNames("")}")
        assertTrue(device.find("e2")?.isDirectory == true, "the folder did not reach the device at its new name")
        assertEquals(listOf("f", "g"), device.childNames("e2"), "the folder lost what it holds on the way")
        assertFalse(File(mirror, "e").exists(), "the next open took the folder back under its old name")
        assertEquals("K", device.text("keep.txt"))
    }

    @Test
    fun `a folder holding only empty folders, removed unheard before the process ended, its identity taken by a folder made after, is still removed on the device and not renamed`() {
        device.addDir("e/f")
        device.addDir("e/g")
        device.addFile("keep.txt", "K")
        watching()

        // `rm -r e; mkdir n`, where `/data` gives the number `e` gave up to `n`: written as a rename of the emptied folder,
        // as the host's filesystem never reuses one. A folder made there has no tag, whatever number it is given.
        assertTrue(File(mirror, "e/f").delete() && File(mirror, "e/g").delete())
        assertTrue(File(mirror, "e").renameTo(File(mirror, "n")))
        fakeTags.forget(File(mirror, "n"))
        File(mirror, "n/new.txt").writeText("N")
        nextOpenWatching()

        assertFalse(device.exists("e"), "the folder removed stayed on the device")
        assertFalse(File(mirror, "e").exists(), "the folder removed came back in the editor")
        assertEquals("N", device.text("n/new.txt"))
        assertEquals(listOf("new.txt"), device.childNames("n"), "the new folder was taken for the removed one renamed")
        assertEquals("K", device.text("keep.txt"))
    }

    @Test
    fun `an empty folder renamed on the device as the process ended is still not made again at its old name`() {
        device.addDir("d")
        device.addFile("keep.txt", "K")
        watching(holding = false)

        var atRename: Map<File, ByteArray?>? = null
        device.onRename = { if (atRename == null) atRename = appFiles() }
        renamedUnsent("d", "d2")
        first.dispatched()
        sentOut()
        device.onRename = null
        assertTrue(device.find("d2")?.isDirectory == true, "precondition: the device did not rename the folder")
        putBack(checkNotNull(atRename))

        nextOpenWatching()

        assertFalse(device.exists("d"), "the folder was made again on the device at its old name")
        assertTrue(device.find("d2")?.isDirectory == true, "the folder renamed left the device")
        assertFalse(File(mirror, "d").exists(), "the next open took the folder back under its old name")
    }

    // A folder renamed twice, of which the device took the first rename.

    /** Where the process ended, in the second rename of a folder renamed twice. */
    private enum class SecondRename { BEFORE_FIRST_JOB_ENDED, AFTER_FIRST_JOB_ENDED }

    /**
     * `mv dir moved; mv moved final`, both heard before either is sent; the device takes the first and refuses the
     * second, and the process ends where [ended] says. With [removal], `rm dir/a.txt` came first and the device refused it.
     */
    private fun renamedTwiceFirstLanded(ended: SecondRename, removal: Boolean) {
        // History the mirror never holds, which only a rename carries along.
        device.addFile("dir/.git/HEAD", "ref")
        if (removal) {
            refusedRemoval()
        } else {
            device.addFile("dir/a.txt", "A")
            device.addFile("dir/b.txt", "B")
            watching(holding = false)
        }
        var atDeath: Map<File, ByteArray?>? = null
        device.onRename = { name ->
            if (ended == SecondRename.BEFORE_FIRST_JOB_ENDED && name == "moved" ||
                ended == SecondRename.AFTER_FIRST_JOB_ENDED && name == "final"
            ) atDeath = appFiles()
            // The second rename never lands, nor anything made in its place: the process is gone.
            if (name == "final") device.refuseRenames = true
        }
        device.refusedCreates = setOf("final")
        first.session.holdTaking()
        renamedUnsent("dir", "moved")
        renamedUnsent("moved", "final")
        first.dispatched()
        first.session.releaseTaking()
        sentOut()
        // Nor does it try again, once the device would take it.
        compared(first)
        device.onRename = null
        device.refuseRenames = false
        device.refusedCreates = emptySet()
        assertTrue(device.exists("moved/b.txt") && !device.exists("final"), "precondition: the device holds ${device.childNames("")}")
        putBack(checkNotNull(atDeath) { "precondition: the device was never asked to rename" })

        nextOpenWatching()
    }

    @Test
    fun `a folder renamed twice, the device taking only the first rename before the process ended, reaches the device at its last name with its history`() {
        renamedTwiceFirstLanded(SecondRename.BEFORE_FIRST_JOB_ENDED, removal = false)

        assertFalse(device.exists("moved"), "the folder stayed on the device under the name it passed through")
        assertEquals(listOf("A", "B", "ref"), listOf("final/a.txt", "final/b.txt", "final/.git/HEAD").map(device::text))
        assertFalse(device.exists("dir"))
    }

    @Test
    fun `a folder renamed twice, the first rename done with before the process ended, still reaches the device at its last name with its history`() {
        renamedTwiceFirstLanded(SecondRename.AFTER_FIRST_JOB_ENDED, removal = false)

        assertFalse(device.exists("moved"), "the folder stayed on the device under the name it passed through")
        assertEquals(listOf("A", "B", "ref"), listOf("final/a.txt", "final/b.txt", "final/.git/HEAD").map(device::text))
        assertFalse(device.exists("dir"))
    }

    @Test
    fun `a file removal in a folder renamed twice, the device taking only the first rename before the process ended, is sent at the next open`() {
        renamedTwiceFirstLanded(SecondRename.BEFORE_FIRST_JOB_ENDED, removal = true)

        assertStaysRemoved("final/a.txt")
        assertFalse(device.exists("moved"), "the folder stayed on the device under the name it passed through")
        assertEquals(listOf("B", "ref"), listOf("final/b.txt", "final/.git/HEAD").map(device::text))
        assertFalse(device.exists("dir"))
    }

    @Test
    fun `a file removal in a folder renamed twice, the first rename done with before the process ended, is still sent at the next open`() {
        renamedTwiceFirstLanded(SecondRename.AFTER_FIRST_JOB_ENDED, removal = true)

        assertStaysRemoved("final/a.txt")
        assertFalse(device.exists("moved"), "the folder stayed on the device under the name it passed through")
        assertEquals(listOf("B", "ref"), listOf("final/b.txt", "final/.git/HEAD").map(device::text))
        assertFalse(device.exists("dir"))
    }

    // Renamed unheard after the folder was made or renamed in this session, so only the identity noted then can tell:
    // a file another app puts in it is what a rename carries and a delete and a create do not.

    @Test
    fun `a folder the editor made and the device took, then renamed unheard before the process ended, is renamed on the device`() {
        device.addFile("keep.txt", "K")
        watching(holding = false)
        assertTrue(File(mirror, "made").mkdir())
        fire(FileObserver.CREATE or SafSyncEngine.IN_ISDIR, "made")
        first.dispatched()
        sentOut()
        assertTrue(device.find("made")?.isDirectory == true, "precondition: the folder made was not sent")
        device.addFile("made/other.txt", "O")
        assertTrue(File(mirror, "made").renameTo(File(mirror, "made2")))

        nextOpenWatching()

        assertEquals(listOf("keep.txt", "made2"), device.childNames("").sorted(), "the folder was not renamed on the device")
        assertEquals("O", device.text("made2/other.txt"))
        assertFalse(File(mirror, "made").exists(), "the next open took the folder back under its old name")
    }

    @Test
    fun `a folder renamed on the device and then renamed unheard before the process ended is renamed on the device again`() {
        device.addDir("d")
        device.addFile("keep.txt", "K")
        watching(holding = false)
        renamedUnsent("d", "d2")
        first.dispatched()
        sentOut()
        assertTrue(device.find("d2")?.isDirectory == true, "precondition: the first rename was not sent")
        device.addFile("d2/other.txt", "O")
        assertTrue(File(mirror, "d2").renameTo(File(mirror, "d3")))

        nextOpenWatching()

        assertEquals(listOf("d3", "keep.txt"), device.childNames("").sorted(), "the folder was not renamed on the device once more")
        assertEquals("O", device.text("d3/other.txt"))
        assertFalse(File(mirror, "d2").exists(), "the next open took the folder back under the name it had passed through")
    }

    // Empty folders made or removed on one side only.

    @Test
    fun `a folder made again in the editor where it removed one, not sent before the process ended, is kept and reaches the device`() {
        device.addDir("d")
        device.addFile("keep.txt", "K")
        watching(holding = false)
        removed("d", isDirectory = true)
        first.dispatched()
        sentOut()
        assertFalse(device.exists("d"), "precondition: the removal was not sent")
        first.session.holdLiveJobs()
        madeUnsent("d")

        nextOpenWatching()

        assertTrue(File(mirror, "d").isDirectory, "the folder made again was taken out of the editor")
        assertTrue(device.find("d")?.isDirectory == true, "the folder made again never reached the device")
    }

    @Test
    fun `an empty folder made in the editor reaches the device at the next open when the process ended before its create was sent`() {
        device.addFile("keep.txt", "K")
        watching()
        assertTrue(File(mirror, "fresh").mkdir())
        fire(FileObserver.CREATE or SafSyncEngine.IN_ISDIR, "fresh")
        assertTrue(
            awaitTrue { first.session.underway().any { it.type == SyncType.CREATE && it.localPath == File(mirror, "fresh").path } },
            "precondition: the create of the folder was not queued",
        )

        nextOpenWatching()

        assertTrue(File(mirror, "fresh").isDirectory, "the folder made in the editor was taken out of it")
        assertTrue(device.find("fresh")?.isDirectory == true, "the empty folder made in the editor never reached the device")
    }

    /**
     * The device side of what `SafPendingDeleteTest`'s "folders another app removed from the device leave the copy at the
     * next open, and the empty ones with them" pins on the mirror side after an open that watches nothing: here the
     * process that watched the folder ended, and the next one opens it, watches it and sends what its rescan finds.
     */
    @Test
    fun `an empty folder another app removed from the device is not made again there by the next open after the process ended`() {
        device.addDir("empty")
        device.addFile("keep.txt", "K")
        watching()
        device.removeElsewhere("empty")

        nextOpenWatching()

        assertFalse(device.exists("empty"), "an empty folder another app removed came back on the device")
        assertFalse(File(mirror, "empty").exists(), "an empty folder another app removed stands in the editor")
        assertEquals("K", device.text("keep.txt"))
    }

    @Test
    fun `a folder copied in by an open that ended before its record was written is not made again after another app removed it`() {
        device.addFile("keep.txt", "K")
        watching()
        device.addDir("added")
        val ended = prepare(SafSyncEngine(device.context))
        ended.beforeOpenRecord = { throw IOException("the process ends here") }
        runCatching { opensNext(ended, device.treeUri, mirror) }
        assertTrue(File(mirror, "added").isDirectory, "precondition: the open did not copy the folder in")
        device.removeElsewhere("added")

        nextOpenWatching()

        assertFalse(device.exists("added"), "a folder another app removed was made again on the device")
        assertEquals("K", device.text("keep.txt"))
    }

    @Test
    fun `an empty folder another app removed from the device is not made again where the folder could not keep its identity`() {
        device.addDir("empty")
        device.addFile("keep.txt", "K")
        fakeTags.refused += "empty"
        watching()
        device.removeElsewhere("empty")

        nextOpenWatching()

        assertFalse(device.exists("empty"), "an empty folder another app removed came back on the device")
        assertEquals("K", device.text("keep.txt"))
    }

    /** `mkdir fresh` heard, which the process then ended without sending. */
    private fun madeUnsent(name: String) {
        assertTrue(File(mirror, name).mkdir())
        fire(FileObserver.CREATE or SafSyncEngine.IN_ISDIR, name)
        assertTrue(
            awaitTrue { first.session.underway().any { it.type == SyncType.CREATE && it.localPath == File(mirror, name).path } },
            "precondition: the create of the folder was not queued",
        )
    }

    @Test
    fun `an empty folder the next open put on the device is not made again there after another app removed it`() {
        device.addFile("keep.txt", "K")
        watching()
        madeUnsent("fresh")
        nextOpenWatching()
        assertTrue(device.find("fresh")?.isDirectory == true, "precondition: the open did not put the folder on the device")
        device.removeElsewhere("fresh")

        nextOpenWatching()

        assertFalse(device.exists("fresh"), "an empty folder another app removed came back on the device")
        assertFalse(File(mirror, "fresh").exists(), "an empty folder another app removed stands in the editor")
        assertEquals("K", device.text("keep.txt"))
    }

    @Test
    fun `a folder another app removed is not made again by a later open while the mirror still holds what the device never had in it`() {
        device.addDir("proj")
        device.addFile("keep.txt", "K")
        watching(holding = false)
        // Skipped content, which no open sends and which keeps the folder in the mirror when the device loses it.
        assertTrue(File(mirror, "proj/node_modules").mkdirs())
        File(mirror, "proj/node_modules/x.js").writeText("x")
        device.removeElsewhere("proj")

        nextOpenWatching()
        nextOpenWatching()

        assertFalse(device.exists("proj"), "a folder another app removed came back on the device")
        assertTrue(File(mirror, "proj/node_modules/x.js").isFile, "what the device never had was taken out of the mirror")
    }

    @Test
    fun `an empty folder made in the editor is not put on the device where the filesystem keeps no folder tags`() {
        tags = NoFolderTags
        first.folderTags = NoFolderTags
        device.addFile("keep.txt", "K")
        watching()
        madeUnsent("fresh")

        nextOpenWatching()

        assertTrue(File(mirror, "fresh").isDirectory, "the folder made in the editor was taken out of it")
        assertFalse(device.exists("fresh"), "a folder nothing could tell from one the device removed was made there")
    }

    @Test
    fun `an empty folder made in the editor is put on the device over a mark of folders an earlier build wrote only by the open after`() {
        device.addFile("keep.txt", "K")
        watching()
        madeUnsent("fresh")
        // What an earlier build left: the names of the folders and no rows, which say nothing of a folder made since.
        File(mirror.path + SafSyncEngine.SORTED_RECORD_SUFFIX).writeText("")

        nextOpenWatching()
        assertTrue(File(mirror, "fresh").isDirectory, "the folder made in the editor was taken out of it")
        assertFalse(device.exists("fresh"), "a folder was made over a mark that says nothing of the folders")

        nextOpenWatching()
        assertTrue(device.find("fresh")?.isDirectory == true, "the empty folder made in the editor never reached the device")
    }

    @Test
    fun `nested and multi-hop landed renames preserve inner file rows and folder tags`() {
        device.addFile("a/b/file.txt", "F")
        device.addDir("a/empty")
        watching()

        // Inner rename a/b -> a/c followed by outer rename a -> d, plus a two-hop empty folder rename.
        renamedUnsent("a/b", "a/c")
        renamedUnsent("a", "d")
        renamedUnsent("d/empty", "d/mid")
        renamedUnsent("d/mid", "d/end")

        // Let the device take the renames while the app files stay at pre-carry state (process killed mid-carry).
        val snapshot = appFiles()
        first.session.releaseLiveJobs()
        first.dispatched()
        sentOut()
        assertTrue(device.exists("d/c/file.txt"))
        assertTrue(device.find("d/end")?.isDirectory == true)

        putBack(snapshot)
        nextOpenWatching()

        assertEquals("F", device.text("d/c/file.txt"))
        assertEquals("F", File(mirror, "d/c/file.txt").readText())
        assertTrue(device.find("d/end")?.isDirectory == true, "multi-hop renamed empty folder lost its tag or disappeared")
        assertTrue(File(mirror, "d/end").isDirectory)
        assertFalse(device.exists("a"))
    }

    /**
     * `mv -T src empty; mv empty new` as a process that ended there leaves it: the device has `src` at `new` already, and
     * the empty folder still, with a line that says it went to `new`.
     */
    private fun wentThroughTheNameOfAnEmptyFolder() {
        watching(holding = false)
        // The kernel tells nothing of an empty folder another is renamed onto.
        assertTrue(File(mirror, "empty").delete())
        assertTrue(File(mirror, "src").renameTo(File(mirror, "new")), "precondition: src was not renamed")
        fire(FileObserver.MOVED_FROM or SafSyncEngine.IN_ISDIR, "src")
        fire(FileObserver.MOVED_TO or SafSyncEngine.IN_ISDIR, "new")
        first.dispatched()
        sentOut()
        assertEquals("A", device.text("new/a.txt"), "precondition: the device did not rename the folder")
        assertTrue(device.exists("empty"), "precondition: the device holds the empty folder no more")
        val key = checkNotNull(SafSyncEngine.directoryKeyOf(File(mirror, "new")))
        first.noteDeletePending(File(mirror, "empty"), isDirectory = true, key = key)
        first.noteMoved(File(mirror, "empty"), File(mirror, "new"), key)
    }

    /** Where nothing tells the folder at the new name from the one the line is of, that one gives way on the device. */
    private fun withoutTags() {
        tags = NoFolderTags
        first.folderTags = NoFolderTags
    }

    private fun assertNewKeepsItsFile() {
        assertEquals("A", File(mirror, "new/a.txt").takeIf { it.isFile }?.readText(), "the file is gone from the app")
        assertEquals("A", device.text("new/a.txt"), "the file is gone from the device")
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `a folder that gives way on the device to one renamed onto it at the next open keeps its files`(tagged: Boolean) {
        if (!tagged) withoutTags()
        device.addFile("src/a.txt", "A")
        device.addDir("empty")
        wentThroughTheNameOfAnEmptyFolder()

        nextOpenWatching()
        nextOpenWatching()

        assertNewKeepsItsFile()
    }

    @Test
    fun `a folder the device has at its new name keeps its files where the process ends as the empty folder it went through is removed`() {
        device.addFile("src/a.txt", "A")
        device.addDir("empty")
        wentThroughTheNameOfAnEmptyFolder()
        val empty = checkNotNull(device.find("empty")).id
        var ended: Map<File, ByteArray?>? = null
        device.onDelete = { if (ended == null) ended = appFiles() }
        nextOpenWatching()
        device.onDelete = null
        assertEquals(listOf(empty), device.deleteCalls.toList(), "the folder at its new name gave way on the device")
        putBack(checkNotNull(ended) { "precondition: the empty folder was not removed on the device" })

        nextOpenWatching()

        assertNewKeepsItsFile()
    }

    @Test
    fun `a folder that gives way on the device keeps its files where the process ends as the device removes it`() {
        withoutTags()
        device.addFile("src/a.txt", "A")
        device.addDir("empty")
        wentThroughTheNameOfAnEmptyFolder()
        val new = checkNotNull(device.find("new")).id
        var ended: Map<File, ByteArray?>? = null
        device.onDelete = { if (ended == null) ended = appFiles() }
        nextOpenWatching()
        device.onDelete = null
        assertEquals(listOf(new), device.deleteCalls.toList(), "precondition: the folder at the new name did not give way")
        putBack(checkNotNull(ended))
        device.removeElsewhere("new")
        device.addDir("empty")

        nextOpenWatching()

        assertNewKeepsItsFile()
    }

    /** The record keeps such a copy with a row without a digest, and the folder it is in is renamed onto on the device. */
    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `a copy the app keeps to itself in a folder that gives way on the device is not sent there`(tagged: Boolean) {
        if (!tagged) withoutTags()
        device.addFile("src/a.txt", "A")
        device.addFile("src/kept.txt", "K")
        device.addDir("empty")
        wentThroughTheNameOfAnEmptyFolder()
        record.writeText(
            record.readLines().joinToString("\n") { if (it.startsWith("new/kept.txt\t")) it.substringBeforeLast('\t') else it },
        )
        device.removeElsewhere("new/kept.txt")

        nextOpenWatching()
        nextOpenWatching()

        assertNewKeepsItsFile()
        assertFalse(device.exists("new/kept.txt"), "a file the device had deleted was put back there")
        assertEquals("K", File(mirror, "new/kept.txt").takeIf { it.isFile }?.readText(), "the app's own copy is gone")
    }

    @Test
    fun `rescanMirror preserves a pending delete whose path is tracked in renamedDocIds`() {
        device.addFile("orig.txt", "O")
        watching(holding = false)

        val renamedPath = File(mirror, "moved.txt")
        val stalePath = File(mirror, "ghost.txt")
        synchronized(first.docIdCache) {
            first.renamedDocIds["moved.txt"] = "doc:orig.txt"
        }
        first.writeDeletesPending(
            listOf(
                PendingDelete(path = renamedPath.absolutePath, isDirectory = false, seenAt = 10_000L, tries = 0, key = null),
                PendingDelete(path = stalePath.absolutePath, isDirectory = false, seenAt = 10_000L, tries = 0, key = null),
            ),
        )
        assertEquals(setOf("moved.txt", "ghost.txt"), pending())

        deliveries.getValue(mirror.absolutePath)(SafSyncEngine.IN_Q_OVERFLOW, null)
        assertTrue(
            awaitTrue { "ghost.txt" !in pending() },
            "precondition: rescanMirror did not run to clear an untracked pending delete",
        )
        assertTrue(
            "moved.txt" in pending(),
            "rescanMirror cleared a pending delete tracked in renamedDocIds",
        )
    }
}
