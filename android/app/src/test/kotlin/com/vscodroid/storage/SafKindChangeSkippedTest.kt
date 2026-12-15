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
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap

/**
 * A name that changes kind, a file for a folder or a folder for a file, where something under it, or the name itself,
 * is what an open leaves unread: a directory the sync skips by name, a file past the size limit, a folder the provider
 * will not list, or a copy that failed.
 *
 * Nothing the app never read is deleted or replaced on the device. Where the device's document has to stay, the
 * person's entry reaches the device under a `.local-` name, they are told, and later opens change nothing more.
 */
open class SafKindChangeSkippedTest {

    open val pathIds = false

    @TempDir
    lateinit var root: File

    private lateinit var mirror: File
    private lateinit var filesDir: File
    private val device = SafVirtualDevice(pathIds = pathIds)
    private lateinit var engine: SafSyncEngine
    private val engines = mutableListOf<SafSyncEngine>()
    private val deliveries = ConcurrentHashMap<String, (Int, String?) -> Unit>()

    private val kept = mutableListOf<String>()
    private val lost = mutableListOf<String>()
    private val localCopies = mutableListOf<String>()
    private val notReached = mutableListOf<Int>()
    private val notCopied = mutableListOf<Int>()
    private val leftOut = mutableListOf<String>()

    @BeforeEach
    fun setUp() {
        mirror = File(root, "0123456789ab").apply { mkdirs() }
        filesDir = File(root, "files").apply { mkdirs() }
        engine = prepare(device.install(filesDir))
    }

    @AfterEach
    fun tearDown() {
        engines.asReversed().forEach { it.shutdown() }
        File(mirror.path + SafSyncEngine.SYNCED_RECORD_SUFFIX).delete()
        File(mirror.path + SafSyncEngine.SORTED_RECORD_SUFFIX).delete()
        unmockkAll()
    }

    private fun prepare(next: SafSyncEngine) = next.apply {
        directoryWatchFactory = { dir, deliver ->
            deliveries[dir.absolutePath] = deliver
            object : OpenWatch {
                override fun start() = Unit
                override fun stop() = Unit
            }
        }
        onKeptOnDevice = { file, _, _ -> kept += file.name }
        onWriteBackFailed = { lost += it.name }
        onLocalCopiesPreserved = { files -> localCopies += files.map { it.name } }
        onUploadIncomplete = { _, count, _ -> notReached += count }
        onDocumentsNotCopied = { count, _ -> notCopied += count }
        onOpenLeftOut = { _, unread, large, names -> leftOut += "$unread/$large/$names" }
        processToken = "process-${engines.size}"
        engines += this
    }

    private fun open(on: SafSyncEngine = engine) {
        runBlocking { on.initialSync(device.treeUri, mirror) { _, _ -> } }
        on.isWatching = true
    }

    private fun openWatched() {
        open()
        engine.watchTreeImpl(mirror, mirror, device.treeUri, engine.session)
    }

    /** The next process opens the folder; the notices are those of this open alone. */
    private fun nextOpen() {
        listOf(kept, lost, localCopies, leftOut).forEach { it.clear() }
        notReached.clear()
        notCopied.clear()
        open(prepare(SafSyncEngine(device.context)))
    }

    /** Opened and watched as the app does, with the live jobs held: what is heard is queued and never sent. */
    private fun watchingHeld() {
        runBlocking { engine.initialSync(device.treeUri, mirror, recordChanges = true) { _, _ -> } }
        engine.startWatching(mirror, device.treeUri)
        assertTrue(awaitTrue { engine.replayOver() }, "precondition: what the open recorded was never sent")
        engine.session.holdLiveJobs()
    }

    /** The next process opens and watches the folder as the app does, and sends what that open found. */
    private fun nextOpenWatching() {
        listOf(kept, lost, localCopies, leftOut).forEach { it.clear() }
        notReached.clear()
        notCopied.clear()
        val next = prepare(SafSyncEngine(device.context))
        runBlocking { next.initialSync(device.treeUri, mirror, recordChanges = true) { _, _ -> } }
        next.startWatching(mirror, device.treeUri)
        settle(next, "precondition: what the open found was never sent")
    }

    /** Whether the journal of removals still to be sent names [path]. */
    private fun journaled(path: String) = synchronized(SafSyncEngine.deleteJournalLock) {
        engine.readDeleteJournal().any { File(it.path).toRelativeString(mirror) == path }
    }

    /** An event the watch of the folder holding [path] delivers, as the kernel's would. */
    private fun fire(type: Int, path: String) {
        val file = File(mirror, path)
        deliveries.getValue(file.parentFile.absolutePath)(type, file.name)
    }

    private fun event(type: Int, path: String) =
        engine.handleMirrorEvent(type, File(mirror, path), mirror, device.treeUri)

    private fun drain() = engine.runWriteBackLoop { false }

    private fun rescan() {
        engine.isWatching = true
        engine.reconcileAfterOverflow(mirror, device.treeUri, engine.session)
    }

    private fun deviceTree(path: String = ""): List<String> = device.childNames(path).distinct().flatMap { name ->
        val child = if (path.isEmpty()) name else "$path/$name"
        if (device.find(child)!!.isDirectory) listOf("$child/") + deviceTree(child) else listOf(child)
    }

    private fun mirrorTree(): List<String> = mirror.walkTopDown().drop(1)
        .map { it.toRelativeString(mirror) + if (it.isDirectory) "/" else "" }.sorted().toList()

    private fun state() =
        "device=${deviceTree()} mirror=${mirrorTree()} kept=$kept lost=$lost local=$localCopies " +
            "notReached=$notReached notCopied=$notCopied leftOut=$leftOut"

    private fun aside(name: String) = mirror.list().orEmpty().filter { it.startsWith("$name.local-") }

    private fun deviceAside(name: String) = device.childNames("").filter { it.startsWith("$name.local-") }

    /** Opens again and asserts that it neither changes the device nor sets anything more aside. */
    private fun assertNextOpenSettled(name: String) {
        val deviceBefore = deviceTree()
        val mirrorBefore = mirrorTree()
        val created = device.createCalls.size
        nextOpen()
        assertEquals(emptyList<Pair<String, String>>(), device.createCalls.drop(created), "made again: ${state()}")
        assertEquals(deviceBefore, deviceTree(), "the device changed: ${state()}")
        assertEquals(mirrorBefore, mirrorTree(), "the mirror changed: ${state()}")
        assertTrue(localCopies.isEmpty() && notReached.isEmpty() && lost.isEmpty(), "told again: ${state()}")
        assertTrue(aside(name).size <= 1, "set aside again: ${state()}")
    }

    enum class Unread { SKIPPED_DIRECTORY, OVERSIZED_FILE, UNREADABLE_FOLDER, FAILED_COPY }

    /** Puts in the device folder [dir] what an open leaves unread, of [kind]; answers the path and its text. */
    private fun unreadIn(dir: String, kind: Unread): Pair<String, String> = when (kind) {
        Unread.SKIPPED_DIRECTORY -> "$dir/.git/config".also { device.addFile(it, "history") } to "history"
        Unread.OVERSIZED_FILE -> "$dir/big.bin".also {
            device.addFile(it, "big")
            device.find(it)!!.reportedSize = SafSyncEngine.MAX_FILE_SIZE + 1
        } to "big"
        Unread.UNREADABLE_FOLDER -> "$dir/sub/x.txt".also {
            device.addFile(it, "X")
            unlistable(device.find("$dir/sub")!!.id)
        } to "X"
        Unread.FAILED_COPY -> "$dir/f.txt".also {
            device.addFile(it, "F0")
            unreadable(device.find(it)!!.id)
        } to "F0"
    }

    /** The provider will not list the folder [id]. */
    private fun unlistable(id: String) {
        every {
            device.resolver.query(match { it.toString() == "doc-uri:children|$id" }, any(), any(), any(), any())
        } throws IOException("unlistable")
    }

    /** The provider will not open the document [id] to read. */
    private fun unreadable(id: String) {
        every { device.resolver.openInputStream(match { it.toString() == "doc-uri:$id" }) } throws IOException("unreadable")
    }

    /** `rm -r [path]; echo F > [path]` in the editor; with [heard], every event comes, deepest first, through [send]. */
    private fun folderReplacedByFile(path: String, heard: Boolean, send: (Int, String) -> Unit = ::event) {
        val before = File(mirror, path).walkBottomUp().map { it.isDirectory to it.toRelativeString(mirror) }.toList()
        assertTrue(File(mirror, path).deleteRecursively(), "precondition: $path was not removed")
        File(mirror, path).writeText("F")
        if (!heard) return
        for ((isDirectory, relative) in before) {
            send(if (isDirectory) FileObserver.DELETE or SafSyncEngine.IN_ISDIR else FileObserver.DELETE, relative)
        }
        send(FileObserver.CREATE, path)
        send(FileObserver.CLOSE_WRITE, path)
    }

    // A folder holding what the open left unread, replaced by a file in the editor.

    @ParameterizedTest
    @EnumSource(Unread::class)
    fun `a folder holding unread content replaced by a file keeps the folder and sends the file under another name`(
        kind: Unread,
    ) {
        device.addFile("out/a.txt", "A")
        val (unread, text) = unreadIn("out", kind)
        device.addFile("keep.txt", "K")
        openWatched()

        folderReplacedByFile("out", heard = true)
        drain()

        assertEquals(text, device.text(unread), state())
        assertTrue(device.find("out")!!.isDirectory, state())
        assertTrue("out" in kept && "out" in lost, "not told: ${state()}")

        nextOpen()
        assertEquals(text, device.text(unread), state())
        val aside = aside("out").single()
        assertEquals("F", File(mirror, aside).readText())
        assertEquals(listOf(aside), localCopies, state())
        if (kind == Unread.UNREADABLE_FOLDER) {
            // An open that could not list the whole folder writes nothing to the device; it says what it could not read.
            assertEquals(emptyList<String>(), deviceAside("out"), state())
            assertEquals(listOf("1/0/0"), leftOut, state())
        } else {
            assertEquals(listOf(aside), deviceAside("out"), state())
            assertEquals("F", device.text(aside))
        }
        assertNextOpenSettled("out")
    }

    @Test
    fun `a folder holding a skipped directory replaced by a file while events were lost keeps the folder`() {
        device.addFile("out/a.txt", "A")
        val (unread, text) = unreadIn("out", Unread.SKIPPED_DIRECTORY)
        device.addFile("keep.txt", "K")
        open()
        rescan()
        drain()

        folderReplacedByFile("out", heard = false)
        rescan()
        drain()

        assertEquals(text, device.text(unread), state())
        assertTrue(device.find("out")!!.isDirectory, state())
        assertTrue("out" in kept && "out" in lost, "not told: ${state()}")

        nextOpen()
        val aside = aside("out").single()
        assertEquals(listOf(aside), deviceAside("out"), state())
        assertEquals("F", device.text(aside))
        assertEquals(listOf(aside), localCopies, state())
        assertNextOpenSettled("out")
    }

    /**
     * The process ends before anything is sent: unheard, as when it ended before the events came or the folder was past
     * the watch cap, or heard and still queued.
     */
    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `a folder holding a skipped directory replaced by a file before the process sent anything keeps the folder`(
        heard: Boolean,
    ) {
        device.addFile("out/a.txt", "A")
        device.addFile("out/.git/config", "history")
        device.addFile("keep.txt", "K")
        watchingHeld()

        folderReplacedByFile("out", heard, ::fire)
        if (heard) {
            engine.dispatched()
            assertTrue("out" in kept || journaled("out"), "precondition: the removal was never heard")
        }
        nextOpenWatching()

        assertEquals("history", device.text("out/.git/config"), state())
        val aside = aside("out").single()
        assertEquals(listOf(aside), deviceAside("out"), state())
        assertEquals("F", device.text(aside))
        assertEquals(listOf(aside), localCopies, state())
        assertNextOpenSettled("out")
    }

    /**
     * The process dies after the watch wrote the folder's deletion to the journal and before the observer thread
     * could mark it kept, while a file already stands at its name. Reopening must still keep the device folder and
     * set the mirror file aside on that open rather than offering a delete the replay will refuse.
     */
    @ParameterizedTest
    @ValueSource(strings = ["out/.git/config", "out/sub/.git/config"])
    fun `a folder holding a skipped directory replaced by a file before its removal was marked kept still sets the file aside`(
        skippedPath: String,
    ) {
        device.addFile("out/a.txt", "A")
        device.addFile(skippedPath, "history")
        device.addFile("keep.txt", "K")
        open()
        val key = SafSyncEngine.directoryKeyOf(File(mirror, "out"))!!

        assertTrue(File(mirror, "out").deleteRecursively())
        File(mirror, "out").writeText("F")
        engine.noteDeletePending(File(mirror, "out/a.txt"), isDirectory = false, key = null)
        engine.noteDeletePending(File(mirror, "out"), isDirectory = true, key = key, unlinked = true)

        nextOpenWatching()

        assertEquals("history", device.text(skippedPath), state())
        assertEquals(null, device.find("out/a.txt"), state())
        assertFalse(journaled("out"), "stale delete remained in journal: ${state()}")
        val aside = aside("out").single()
        assertEquals(listOf(aside), deviceAside("out"), state())
        assertEquals("F", device.text(aside))
        assertEquals(listOf(aside), localCopies, state())
        assertNextOpenSettled("out")
    }

    @Test
    fun `a folder holding an oversized file replaced by a file before its removal was marked kept still sets the file aside`() {
        device.addFile("out/a.txt", "A")
        val (unread, text) = unreadIn("out", Unread.OVERSIZED_FILE)
        device.addFile("keep.txt", "K")
        open()
        val key = SafSyncEngine.directoryKeyOf(File(mirror, "out"))!!

        assertTrue(File(mirror, "out").deleteRecursively())
        File(mirror, "out").writeText("F")
        engine.noteDeletePending(File(mirror, "out/a.txt"), isDirectory = false, key = null)
        engine.noteDeletePending(File(mirror, "out"), isDirectory = true, key = key, unlinked = true)

        nextOpenWatching()

        assertEquals(text, device.text(unread), state())
        assertEquals(null, device.find("out/a.txt"), state())
        assertFalse(journaled("out"), "stale delete remained in journal: ${state()}")
        val aside = aside("out").single()
        assertEquals(listOf(aside), deviceAside("out"), state())
        assertEquals("F", device.text(aside))
        assertEquals(listOf(aside), localCopies, state())
        assertNextOpenSettled("out")
    }

    @Test
    fun `a clean non-empty folder moved away and replaced by a file before crash is still replaced on reopen`() {
        device.addFile("out/a.txt", "A")
        device.addFile("out/sub/b.txt", "B")
        device.addFile("keep.txt", "K")
        open()
        val key = SafSyncEngine.directoryKeyOf(File(mirror, "out"))!!

        assertTrue(File(mirror, "out").deleteRecursively())
        File(mirror, "out").writeText("F")
        // MOVED_FROM (e.g. Explorer delete or mv outside mirror) journals only the folder line.
        engine.noteDeletePending(File(mirror, "out"), isDirectory = true, key = key, unlinked = false)

        nextOpenWatching()

        val node = device.find("out")
        assertTrue(node != null && !node.isDirectory, "expected regular file out on device: ${state()}")
        assertEquals("F", device.text("out"), state())
        assertEquals(emptyList<String>(), aside("out") + deviceAside("out"), state())
        assertTrue(localCopies.isEmpty() && kept.isEmpty() && lost.isEmpty(), state())
        assertNextOpenSettled("out")
    }

    @Test
    fun `a folder whose child folder was renamed out and then replaced by a file before crash preserves the rename and file`() {
        device.addFile("out/a.txt", "A")
        device.addFile("out/sub/b.txt", "B")
        device.addFile("keep.txt", "K")
        open()
        val outKey = SafSyncEngine.directoryKeyOf(File(mirror, "out"))!!
        val subKey = SafSyncEngine.directoryKeyOf(File(mirror, "out/sub"))!!

        assertTrue(File(mirror, "out/sub").renameTo(File(mirror, "moved_sub")))
        assertTrue(File(mirror, "out").deleteRecursively())
        File(mirror, "out").writeText("F")
        engine.noteDeletePending(File(mirror, "out/sub"), isDirectory = true, key = subKey, unlinked = false)
        engine.noteDeletePending(File(mirror, "out/a.txt"), isDirectory = false, key = null)
        engine.noteDeletePending(File(mirror, "out"), isDirectory = true, key = outKey, unlinked = true)

        nextOpenWatching()

        assertEquals("B", device.text("moved_sub/b.txt"), state())
        val node = device.find("out")
        assertTrue(node != null && !node.isDirectory, "expected regular file out on device: ${state()}")
        assertEquals("F", device.text("out"), state())
        assertEquals(emptyList<String>(), aside("out") + deviceAside("out"), state())
        assertTrue(localCopies.isEmpty() && kept.isEmpty() && lost.isEmpty(), state())
        assertNextOpenSettled("out")
    }

    @Test
    fun `a folder holding an unreadable subfolder replaced by a file before its removal was marked kept sets the file aside`() {
        device.addFile("out/a.txt", "A")
        val (unread, text) = unreadIn("out", Unread.UNREADABLE_FOLDER)
        device.addFile("keep.txt", "K")
        open()
        val key = SafSyncEngine.directoryKeyOf(File(mirror, "out"))!!

        assertTrue(File(mirror, "out").deleteRecursively())
        File(mirror, "out").writeText("F")
        engine.noteDeletePending(File(mirror, "out/a.txt"), isDirectory = false, key = null)
        engine.noteDeletePending(File(mirror, "out"), isDirectory = true, key = key, unlinked = true)

        nextOpenWatching()

        assertEquals(text, device.text(unread), state())
        assertFalse(journaled("out"), "stale delete remained in journal: ${state()}")
        val aside = aside("out").single()
        assertEquals("F", File(mirror, aside).readText(), state())
        assertEquals(listOf(aside), localCopies, state())
        assertEquals(listOf("1/0/0"), leftOut, state())
        assertNextOpenSettled("out")
    }

    @Test
    fun `a folder holding an unsafe child name replaced by a file before its removal was marked kept sets the file aside`() {
        device.addFile("out/a.txt", "A")
        device.addFile("out/bad\\name", "unsafe")
        device.addFile("keep.txt", "K")
        open()
        val key = SafSyncEngine.directoryKeyOf(File(mirror, "out"))!!

        assertTrue(File(mirror, "out").deleteRecursively())
        File(mirror, "out").writeText("F")
        engine.noteDeletePending(File(mirror, "out/a.txt"), isDirectory = false, key = null)
        engine.noteDeletePending(File(mirror, "out"), isDirectory = true, key = key, unlinked = true)

        nextOpenWatching()

        assertEquals("unsafe", device.text("out/bad\\name"), state())
        assertEquals(null, device.find("out/a.txt"), state())
        assertFalse(journaled("out"), "stale delete remained in journal: ${state()}")
        val aside = aside("out").single()
        assertEquals(listOf(aside), deviceAside("out"), state())
        assertEquals("F", device.text(aside), state())
        assertEquals(listOf(aside), localCopies, state())
        assertNextOpenSettled("out")
    }

    @Test
    fun `a clean folder replaced by a file before crash still succeeds when an unrelated folder is unreadable`() {
        device.addFile("out/a.txt", "A")
        device.addFile("other/sub/x.txt", "X")
        unlistable(device.find("other/sub")!!.id)
        device.addFile("keep.txt", "K")
        open()
        val key = SafSyncEngine.directoryKeyOf(File(mirror, "out"))!!

        assertTrue(File(mirror, "out").deleteRecursively())
        File(mirror, "out").writeText("F")
        engine.noteDeletePending(File(mirror, "out/a.txt"), isDirectory = false, key = null)
        engine.noteDeletePending(File(mirror, "out"), isDirectory = true, key = key, unlinked = true)

        nextOpenWatching()

        val node = device.find("out")
        assertTrue(node != null && !node.isDirectory, "expected regular file out on device: ${state()}")
        assertEquals("F", device.text("out"), state())
        assertEquals(emptyList<String>(), aside("out") + deviceAside("out"), state())
        assertNextOpenSettled("out")
    }

    // A file the open left unread, replaced by a folder in the editor.

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `an unread file replaced by a folder stays on the device and the folder goes under another name`(
        oversized: Boolean,
    ) {
        device.addFile("out", "built")
        if (oversized) device.find("out")!!.reportedSize = SafSyncEngine.MAX_FILE_SIZE + 1
        else unreadable(device.find("out")!!.id)
        device.addFile("keep.txt", "K")
        openWatched()
        assertFalse(File(mirror, "out").exists(), "precondition: the file was read")

        assertTrue(File(mirror, "out").mkdir())
        File(mirror, "out/n.txt").writeText("N")
        event(FileObserver.CREATE or SafSyncEngine.IN_ISDIR, "out")
        drain()

        assertEquals("built", device.text("out"), state())
        assertEquals(listOf("out"), lost, state())

        nextOpen()
        assertEquals("built", device.text("out"), state())
        val aside = aside("out").single()
        assertEquals(listOf(aside), deviceAside("out"), state())
        assertEquals("N", device.text("$aside/n.txt"))
        assertEquals(listOf(aside), localCopies, state())
        assertNextOpenSettled("out")
    }

    // The name itself is one the sync skips as a directory.

    @Test
    fun `a file made where the device holds a skipped directory reaches the device once under another name`() {
        device.addFile(".env/pyvenv.cfg", "home = /usr")
        device.addFile("keep.txt", "K")
        openWatched()

        File(mirror, ".env").writeText("KEY=1")
        event(FileObserver.CREATE, ".env")
        event(FileObserver.CLOSE_WRITE, ".env")
        drain()
        assertEquals(listOf(".env"), lost, state())

        nextOpen()
        assertEquals("home = /usr", device.text(".env/pyvenv.cfg"), state())
        val aside = aside(".env").single()
        assertEquals(listOf(aside), deviceAside(".env"), state())
        assertEquals("KEY=1", device.text(aside))
        assertEquals(listOf(aside), localCopies, state())
        assertEquals(emptyList<Int>(), notReached, state())
        assertNextOpenSettled(".env")
    }

    @Test
    fun `a link at the name of a device folder the open skips is left as it is`() {
        device.addFile(".env/pyvenv.cfg", "home = /usr")
        device.addFile("keep.txt", "K")
        open()
        Files.createSymbolicLink(File(mirror, ".env").toPath(), File(mirror, "keep.txt").toPath())

        nextOpen()

        assertTrue(Files.isSymbolicLink(File(mirror, ".env").toPath()), state())
        assertEquals(emptyList<String>(), aside(".env"), state())
        assertEquals("home = /usr", device.text(".env/pyvenv.cfg"), state())
    }

    /** A link is never sent, so nothing of the device's may be put beside it either: each open added one more copy. */
    @ParameterizedTest
    @ValueSource(strings = ["conf", ".git"])
    fun `a device file at the name of a link to a folder is left on the device and no copy of it is made`(name: String) {
        device.addFile("lib/a.txt", "A")
        open()
        Files.createSymbolicLink(File(mirror, name).toPath(), File(mirror, "lib").toPath())
        device.addFile(name, "another app's file")

        nextOpen()
        assertEquals(listOf("0/0/1"), leftOut, "not told: ${state()}")
        nextOpen()

        assertEquals(listOf(name, "lib"), device.childNames("").sorted(), state())
        assertEquals("another app's file", device.text(name), state())
        assertEquals(listOf("a.txt"), device.childNames("lib"), state())
        assertTrue(Files.isSymbolicLink(File(mirror, name).toPath()), state())
    }

    @Test
    fun `an edited file the device replaced by a skipped directory reaches the device under another name`() {
        device.addFile(".env", "KEY=1")
        device.addFile("keep.txt", "K")
        open()
        File(mirror, ".env").writeText("KEY=2")
        File(mirror, ".env").setLastModified(System.currentTimeMillis() + 60_000)
        device.removeElsewhere(".env")
        device.addFile(".env/pyvenv.cfg", "home = /usr")

        nextOpen()
        assertEquals("home = /usr", device.text(".env/pyvenv.cfg"), state())
        val aside = aside(".env").single()
        assertEquals(listOf(aside), deviceAside(".env"), state())
        assertEquals("KEY=2", device.text(aside))
        assertEquals(emptyList<Int>(), notReached, state())
        assertNextOpenSettled(".env")
    }

    @Test
    fun `an unchanged file the device replaced by a skipped directory leaves the mirror`() {
        device.addFile(".env", "KEY=1")
        device.addFile("keep.txt", "K")
        open()
        device.removeElsewhere(".env")
        device.addFile(".env/pyvenv.cfg", "home = /usr")

        nextOpen()
        assertFalse(File(mirror, ".env").exists(), state())
        assertEquals(emptyList<String>(), aside(".env") + deviceAside(".env"), state())
        assertTrue(localCopies.isEmpty() && notReached.isEmpty(), state())
        assertEquals("home = /usr", device.text(".env/pyvenv.cfg"))
        assertNextOpenSettled(".env")
    }

    @Test
    fun `a file replaced by a skipped directory in the editor is removed from the device and the directory stays in the app`() {
        device.addFile(".env", "KEY=1")
        device.addFile("keep.txt", "K")
        openWatched()

        assertTrue(File(mirror, ".env").delete())
        event(FileObserver.DELETE, ".env")
        File(mirror, ".env/bin").mkdirs()
        File(mirror, ".env/pyvenv.cfg").writeText("home = /usr")
        event(FileObserver.CREATE or SafSyncEngine.IN_ISDIR, ".env")
        drain()

        assertEquals(null, device.find(".env"), state())
        nextOpen()
        assertEquals(null, device.find(".env"), state())
        assertEquals("home = /usr", File(mirror, ".env/pyvenv.cfg").readText())
        assertNextOpenSettled(".env")
    }

    @Test
    fun `a file replaced by a skipped directory before the process sent its removal is removed from the device`() {
        device.addFile(".env", "KEY=1")
        device.addFile("keep.txt", "K")
        watchingHeld()

        assertTrue(File(mirror, ".env").delete())
        fire(FileObserver.DELETE, ".env")
        assertTrue(
            awaitTrue {
                journaled(".env") &&
                    engine.session.underway().any { it.type == SyncType.DELETE && it.localPath == File(mirror, ".env").path }
            },
            "precondition: the removal was never queued",
        )
        File(mirror, ".env/bin").mkdirs()
        File(mirror, ".env/pyvenv.cfg").writeText("home = /usr")
        fire(FileObserver.CREATE or SafSyncEngine.IN_ISDIR, ".env")
        nextOpenWatching()

        assertEquals(null, device.find(".env"), state())
        assertEquals("home = /usr", File(mirror, ".env/pyvenv.cfg").readText())
        assertTrue(kept.isEmpty() && lost.isEmpty() && leftOut.isEmpty(), "told: ${state()}")
        assertNextOpenSettled(".env")
    }

    @Test
    fun `a file replaced by a skipped directory while events were lost is removed from the device`() {
        device.addFile(".env", "KEY=1")
        device.addFile("keep.txt", "K")
        open()
        rescan()
        drain()

        assertTrue(File(mirror, ".env").delete())
        File(mirror, ".env/bin").mkdirs()
        File(mirror, ".env/pyvenv.cfg").writeText("home = /usr")
        rescan()
        drain()

        assertEquals(null, device.find(".env"), state())
        assertTrue(kept.isEmpty() && lost.isEmpty(), "told: ${state()}")
        nextOpen()
        assertEquals("home = /usr", File(mirror, ".env/pyvenv.cfg").readText())
        assertTrue(leftOut.isEmpty(), "told: ${state()}")
        assertNextOpenSettled(".env")
    }

    /**
     * Another app replaced a folder by a file while the mirror's folder holds a directory the sync keeps inside the app.
     * The folder is set aside whole; what the sync skips stays inside the app.
     */
    @Test
    fun `a folder the device replaced by a file keeps its skipped directory inside the app`() {
        device.addFile("proj/a.txt", "A")
        device.addFile("keep.txt", "K")
        openWatched()
        File(mirror, "proj/node_modules").mkdirs()
        File(mirror, "proj/node_modules/x.js").writeText("x")
        event(FileObserver.CREATE or SafSyncEngine.IN_ISDIR, "proj/node_modules")
        drain()
        device.removeElsewhere("proj")
        device.addFile("proj", "another app's")

        nextOpen()
        assertEquals("another app's", device.text("proj"), state())
        val aside = aside("proj").single()
        assertEquals("x", File(mirror, "$aside/node_modules/x.js").readText())
        assertFalse(deviceTree().any { "node_modules" in it }, state())
        assertEquals(listOf(aside), localCopies, state())
        assertNextOpenSettled("proj")
    }

    /**
     * A device file at the name of a directory the sync keeps only inside the app, as a `.env` another app wrote beside
     * an environment made in the editor. Neither side is the other's to replace, and the directory is never sent.
     */
    @ParameterizedTest
    @ValueSource(strings = [".env", ".git"])
    fun `a device file at the name of a directory kept inside the app is left on the device and the directory stays`(
        name: String,
    ) {
        device.addFile("keep.txt", "K")
        openWatched()
        File(mirror, "$name/bin").mkdirs()
        File(mirror, "$name/cfg").writeText("app only")
        File(mirror, "$name/bin/tool").writeText("tool")
        event(FileObserver.CREATE or SafSyncEngine.IN_ISDIR, name)
        drain()
        device.addFile(name, "another app's file")

        val created = device.createCalls.size
        nextOpen()
        assertEquals("another app's file", device.text(name), state())
        assertEquals("app only", File(mirror, "$name/cfg").readText(), state())
        assertEquals(emptyList<String>(), aside(name) + deviceAside(name), state())
        assertEquals(emptyList<Pair<String, String>>(), device.createCalls.drop(created), state())
        assertEquals(listOf("0/0/1"), leftOut, "not told: ${state()}")
        assertNextOpenSettled(name)

        // Once the directory is gone from the app, the device's file comes in.
        assertTrue(File(mirror, name).deleteRecursively())
        nextOpen()
        assertEquals("another app's file", File(mirror, name).readText(), state())
    }
}

/** The same cases on a provider whose document ids are paths, as external storage's are. */
class SafKindChangeSkippedPathIdTest : SafKindChangeSkippedTest() {
    // A getter: the base class builds its device before a subclass's own fields are set.
    override val pathIds get() = true
}
