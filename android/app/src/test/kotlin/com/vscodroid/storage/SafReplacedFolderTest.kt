package com.vscodroid.storage

import android.net.Uri
import android.os.FileObserver
import io.mockk.every
import io.mockk.mockk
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
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.MethodSource
import org.junit.jupiter.params.provider.ValueSource
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Collections
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.LockSupport

/**
 * A folder made at the name another has just left, before the device was told of the departure.
 *
 * The device holds the folder that left at that name still, and what is made there since goes into it. The removal of
 * the first was then dropped as one of a folder that is back, or its rename took the second one's files along, and the
 * next open copied the files the person had deleted, or moved elsewhere, back into the editor.
 *
 * Driven end to end: a watcher thread over an engine that opened the folder, its watches told of what happens as the
 * kernel tells them, by the identity of the folder it happens in, and the engine's clock in the test's hands.
 */
open class SafReplacedFolderTest {

    open val pathIds = false

    @TempDir
    lateinit var root: File

    private lateinit var mirror: File
    private lateinit var outside: File
    private val device = SafVirtualDevice(pathIds = pathIds)
    private lateinit var engine: SafSyncEngine
    private val engines = mutableListOf<SafSyncEngine>()
    private val tags = FakeFolderTags()
    /** The engine's clock, moved by the tests alone: on the machine's, a thread that stalled closed a rename's window. */
    private val clock = AtomicLong(10_000)
    private val told: MutableList<String> = CopyOnWriteArrayList()

    /** The watches, by the identity of the folder each is on, and what the kernel has queued for them. */
    private val watches = Collections.synchronizedMap(HashMap<Any, (Int, String?) -> Unit>())
    private val watchedAs = Collections.synchronizedMap(HashMap<Any, File>())
    private val events = ArrayDeque<() -> Unit>()

    /**
     * When what the kernel queued is heard: each as it happens and handled before the next; each as it happens by a
     * watcher that handles none before the last, or none before what is told last, which it hears once it has handled
     * the rest; or all once it is over, each handled before the next is heard or not.
     */
    enum class Heard { AS_IT_HAPPENS, AND_HANDLED_LATER, BUT_THE_LAST_ONE, AFTERWARDS, AFTERWARDS_ONE_BY_ONE }

    private var heard = Heard.AFTERWARDS

    /** How many of [events] what happened before the last left, which that leaves to be heard with it. */
    private var unheard = 0

    /** What happens in a folder just before the watch of it begins, which no watch tells of. */
    private var beforeWatchOf: (File) -> Unit = {}

    /** What the watcher's thread waits for while it is to handle nothing. */
    private var handling = CountDownLatch(0)

    @BeforeEach
    fun setUp() {
        mirror = File(root, "0123456789ab").apply { mkdirs() }
        outside = File(root, "outside").apply { mkdirs() }
        engine = prepare(device.install(File(root, "files").apply { mkdirs() }))
    }

    @AfterEach
    fun tearDown() {
        handling.countDown()
        device.onRead = null
        engines.asReversed().forEach { it.shutdown() }
        unmockkAll()
    }

    private fun prepare(engine: SafSyncEngine) = engine.apply {
        folderTags = tags
        directoryWatchFactory = { dir, deliver ->
            object : OpenWatch {
                private var key: Any? = null
                override fun start() {
                    beforeWatchOf(dir)
                    key = SafSyncEngine.directoryKeyOf(dir)?.also {
                        watches[it] = deliver
                        watchedAs[it] = dir
                    }
                }
                // The kernel has one watch for a folder, which ends for every observer of it.
                override fun stop() {
                    key?.let { watches.remove(it) }
                }
            }
        }
        onKeptOnDevice = { file, _, _ -> told += "kept ${file.name}" }
        onDeleteRefused = { told += "refused ${it.name}" }
        onDeleteBusy = { told += "busy ${it.name}" }
        onWriteBackFailed = { told += "only in the app ${it.name}" }
        onLocalCopiesPreserved = { files -> told += "copies ${files.map { it.name }}" }
        onUploadIncomplete = { dir, lost, _ -> told += "incomplete ${dir.name} $lost" }
        monotonicClock = { clock.get() }
        // Each engine stands for a process of its own.
        processToken = "process-${engines.size}"
        engines += this
    }

    private fun open() {
        opensNext(engine, device.treeUri, mirror)
        engine.startWatching(mirror, device.treeUri)
        settle(engine)
    }

    /** The folder closes and is opened again by the next process. */
    private fun reopen() {
        engine.shutdown()
        nextProcess()
    }

    /** The process ends with nothing of what it heard sent, and the next one opens the folder, after [meanwhile]. */
    private fun dies(meanwhile: () -> Unit = {}) {
        hearAll()
        engine.ends()
        val ended = engine.monotonicClock()
        engine.monotonicClock = { ended }
        meanwhile()
        nextProcess()
    }

    /** What the app noted names the disk by the number an earlier boot gave it. */
    private fun renumberTheDisk() = root.walkTopDown().filter { it.isFile && !it.startsWith(mirror) }.forEach {
        it.writeText(it.readText().replace(Regex("dev=[0-9a-f]+"), "dev=1"))
    }

    private fun nextProcess() {
        watches.clear()
        engine = prepare(SafSyncEngine(device.context))
        open()
        everythingIsSent()
    }

    /** Whether nothing is left to compare with what the device holds, and no comparison is to come or under way. */
    private fun compared() = engine.session.run { unsettled.isEmpty() && !comparing && !overflowPending.get() }

    /** What the kernel queued is heard and sent, a departure's window over, as is a held save's wait, and compared. */
    private fun everythingIsSent() {
        handling.countDown()
        engine.dispatched()
        repeat(3) {
            hearAll()
            engine.dispatched()
            assertTrue(awaitTrue { engine.session.underway().isEmpty() }, "what was heard was never sent")
            clock.addAndGet(SafSyncEngine.RENAME_PAIR_WINDOW_MS * 2)
            assertTrue(
                awaitTrue {
                    synchronized(engine.vanishedLock) {
                        engine.vanishedDirectories.isEmpty() && engine.unclaimedDepartures.isEmpty()
                    } && engine.session.underway().isEmpty() &&
                        // One taken from them is in neither list nor the queue until its job is offered.
                        engine.session.worker?.state == Thread.State.TIMED_WAITING
                },
                "a departure was never settled",
            )
        }
        repeat(2) {
            assertTrue(
                awaitTrue {
                    // Which begins as the worker finds nothing to send, and it looks again once it is woken.
                    LockSupport.unpark(engine.session.worker)
                    compared() && engine.session.underway().isEmpty() &&
                        engine.session.worker?.state == Thread.State.TIMED_WAITING && compared()
                },
                "what was left open was never compared",
            )
            engine.dispatched()
        }
    }

    private fun hearAll() {
        while (events.isNotEmpty()) {
            events.removeFirst()()
            if (heard == Heard.AFTERWARDS_ONE_BY_ONE) engine.dispatched()
        }
    }

    // -- What the person and their programs do, and what the kernel tells of it --

    private fun tell(watch: ((Int, String?) -> Unit)?, event: Int, name: String) {
        if (watch != null) events += { watch(event, name) }
    }

    private fun watchOf(dir: File) = SafSyncEngine.directoryKeyOf(dir)?.let { watches[it] }

    private fun happened() {
        if (heard == Heard.AFTERWARDS || heard == Heard.AFTERWARDS_ONE_BY_ONE) return
        holdHandling()
        if (heard == Heard.BUT_THE_LAST_ONE) {
            repeat(unheard) { events.removeFirst()() }
            unheard = events.size
            return
        }
        while (events.isNotEmpty()) events.removeFirst()()
        if (heard == Heard.AS_IT_HAPPENS) engine.dispatched()
    }

    /** The watcher's thread handles nothing that is heard from here on, until [handling] is counted down. */
    private fun handlingWaits() {
        val until = CountDownLatch(1).also { handling = it }
        engine.session.dispatchObserverEvent(engine.observerQueueCapacity) { until.await(20, TimeUnit.SECONDS) }
    }

    private fun holdHandling() {
        if (heard != Heard.AND_HANDLED_LATER && heard != Heard.BUT_THE_LAST_ONE || handling.count > 0) return
        val last = CountDownLatch(1).also { handling = it }
        engine.session.dispatchObserverEvent(engine.observerQueueCapacity) { last.await(20, TimeUnit.SECONDS) }
    }

    /** Has the first of [events] heard, by which the watch of [name] begins, and [steps] happen just before it does. */
    private fun asTheWatchBeginsOf(name: String, vararg steps: () -> Unit) {
        val mode = heard
        val over = CountDownLatch(1)
        beforeWatchOf = { dir ->
            if (dir.name == name) {
                beforeWatchOf = {}
                holdHandling()
                // The watcher's thread is in the middle of an event here, and only hears what happens.
                heard = Heard.AFTERWARDS
                for (step in steps) {
                    step()
                    if (mode < Heard.AFTERWARDS) while (events.isNotEmpty()) events.removeFirst()()
                }
                heard = mode
                over.countDown()
            }
        }
        events.removeFirst()()
        assertTrue(over.await(20, TimeUnit.SECONDS), "the watch never began")
    }

    private fun mkdir(path: String) {
        val dir = File(mirror, path)
        assertTrue(dir.mkdir())
        tell(watchOf(dir.parentFile), FileObserver.CREATE or SafSyncEngine.IN_ISDIR, dir.name)
        happened()
    }

    private fun write(path: String, text: String) {
        val file = File(mirror, path)
        val made = !file.exists()
        file.writeText(text)
        if (made) tell(watchOf(file.parentFile), FileObserver.CREATE, file.name)
        tell(watchOf(file.parentFile), FileObserver.MODIFY, file.name)
        happened()
    }

    /** `mv from to`, or as [Files.move] makes it where [from] or [to] lies outside the folder. */
    private fun move(from: File, to: File) {
        val left = watchOf(from.parentFile)
        val entered = watchOf(to.parentFile)
        val flag = if (from.isDirectory) SafSyncEngine.IN_ISDIR else 0
        Files.move(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        tell(left, FileObserver.MOVED_FROM or flag, from.name)
        tell(entered, FileObserver.MOVED_TO or flag, to.name)
        happened()
    }

    private fun move(from: String, to: String) = move(File(mirror, from), File(mirror, to))

    /** `rm -r path`: what is in the folder goes first, each told to the watch of the folder it is in. */
    private fun remove(path: String) {
        for (file in File(mirror, path).walkBottomUp()) {
            val flag = if (file.isDirectory) SafSyncEngine.IN_ISDIR else 0
            assertTrue(file.delete())
            tell(watchOf(file.parentFile), FileObserver.DELETE or flag, file.name)
        }
        happened()
    }

    /** What the Explorer's delete does with a folder: it is moved into the workbench's temporary directory. */
    private fun deleteInExplorer(path: String) = move(File(mirror, path), File(outside, "${outside.list()!!.size}"))

    private fun treeOf(dir: File) = dir.walkTopDown().filter { it != dir }
        .associate { it.toRelativeString(dir) to if (it.isDirectory) "/" else it.readText() }.toSortedMap()

    private fun onDevice(): Map<String, String> {
        val tree = sortedMapOf<String, String>()
        fun walk(folder: String) {
            for (name in device.childNames(folder)) {
                val path = if (folder.isEmpty()) name else "$folder/$name"
                assertEquals(1, device.count(path), "documents on the device at $path")
                if (device.find(path)!!.isDirectory) {
                    tree[path] = "/"
                    walk(path)
                } else {
                    tree[path] = device.text(path)!!
                }
            }
        }
        walk("")
        return tree
    }

    /** [onDevice] for a poll while the device is written to: a walk the writer cuts through tells of nothing yet. */
    private fun onDeviceNow(): Map<String, String> = runCatching { onDevice() }.getOrDefault(emptyMap())

    /**
     * The device holds what the folder shows, at once and after the next open, which leaves the folder as it was; and
     * every folder is watched by its name, so that what is done in it from then on is sent too.
     */
    private fun assertDeviceFollows(vararg unread: Pair<String, String>) {
        val shown = treeOf(mirror)
        val wanted = (shown + unread).toSortedMap()
        everythingIsSent()
        assertEquals(wanted, onDevice(), "the device does not hold what the folder shows")
        val unwatched = mirror.walkTopDown().filter { it.isDirectory }.filter {
            val key = SafSyncEngine.directoryKeyOf(it)
            key !in watches || watchedAs[key] != it
        }
        assertEquals(emptyList<File>(), unwatched.toList(), "nothing hears what is done there from now on")
        reopen()
        assertEquals(shown, treeOf(mirror), "the next open changed the folder")
        assertEquals(wanted, onDevice(), "the next open changed the device")
        assertEquals(emptyList<String>(), told)
    }

    @ParameterizedTest
    @EnumSource(Heard::class)
    fun `a folder deleted in the Explorer and made again takes none of the old files over`(heard: Heard) {
        device.addFile("a/old.txt", "OLD")
        device.addFile("a/both.txt", "BEFORE")
        device.addFile("a/sub/deep.txt", "DEEP")
        device.addDir("a/empty")
        device.addFile("keep.txt", "K")
        open()
        this.heard = heard

        deleteInExplorer("a")
        mkdir("a")
        write("a/both.txt", "AFTER")
        write("a/new.txt", "NEW")

        assertDeviceFollows()
    }

    /** The first of the two is on the device by the time the removal is sent, which found nothing there when it came. */
    @ParameterizedTest
    @EnumSource(Heard::class)
    fun `a new file deleted with its folder and written again there raises no notice`(heard: Heard) {
        device.addFile("a/old.txt", "OLD")
        device.addFile("keep.txt", "K")
        open()
        this.heard = heard

        write("a/new.txt", "NEW")
        remove("a")
        mkdir("a")
        write("a/new.txt", "NEW")

        assertDeviceFollows()
    }

    /** The device could not be asked for the file when it was removed, so what it holds there still is that file. */
    private fun aFolderTakesTheNameOfAFileRemovedOffline(meanwhile: () -> Unit = {}) {
        device.addFile("a", "A")
        open()
        heard = Heard.AS_IT_HAPPENS
        engine.forgetCachedSubtree(device.treeUri, "a")
        engine.session.holdTaking()
        device.offline = true
        remove("a")
        mkdir("a")
        device.offline = false
        meanwhile()
        engine.session.releaseTaking()
    }

    @Test
    fun `a file removed while the device does not answer goes once it does, for the folder made there`() {
        aFolderTakesTheNameOfAFileRemovedOffline()

        assertDeviceFollows()
    }

    @Test
    fun `a removed file the device still holds where a folder was made is told of, and gone at the next open`() {
        aFolderTakesTheNameOfAFileRemovedOffline {
            // As a write that broke off leaves it: what the device holds is not known.
            engine.deviceSeen.remove(File(mirror, "a").absolutePath)
        }
        everythingIsSent()

        assertTrue("refused a" in told, "the device holds a file where the folder is, and nothing says so: $told")
        reopen()
        assertEquals(mapOf("a" to "/"), treeOf(mirror), "the new folder gave way to the removed file")
        assertEquals(mapOf("a" to "/"), onDevice(), "the device still holds the removed file")
    }

    /** The rename that brings the folder comes after that of the one it is in, which finds none to put the file into. */
    @Test
    fun `a file written in a folder that comes into a renamed one after it raises no notice`() {
        device.addFile("lib/z.txt", "Z")
        device.addFile("src/y.txt", "Y")
        open()

        mkdir("tmp")
        heard = Heard.AND_HANDLED_LATER
        asTheWatchBeginsOf("tmp", { move("lib", "tmp/new") })
        move("src", "tmp/src")
        write("tmp/new/x.txt", "X")
        move("tmp", "t2")

        assertDeviceFollows()
    }

    /** The watch of the new folder began with the event of the first, and goes on through what is told of its removal. */
    @ParameterizedTest
    @CsvSource("true, true", "true, false", "false, true", "false, false")
    fun `a folder moved into one made again and removed there is gone from the device`(outright: Boolean, sameNumber: Boolean) {
        device.addFile("src/x.txt", "X")
        device.addFile("keep.txt", "K")
        open()
        fun hearNext() {
            events.removeFirst()()
            engine.dispatched()
        }

        mkdir("tmp")
        if (outright) rmdir("tmp") else deleteInExplorer("tmp")
        if (sameNumber) mkdirWithNumberOfTheLast("tmp") else mkdir("tmp")
        hearNext()
        move("src", "tmp/old")
        hearNext()
        remove("tmp/old")

        assertDeviceFollows()
    }

    @Test
    fun `a folder deleted twice and made again each time holds only what was made last`() {
        device.addFile("a/old.txt", "OLD")
        open()

        deleteInExplorer("a")
        mkdir("a")
        write("a/second.txt", "SECOND")
        deleteInExplorer("a")
        mkdir("a")
        write("a/third.txt", "THIRD")

        assertDeviceFollows()
    }

    @ParameterizedTest
    @EnumSource(Heard::class)
    fun `a folder made at a deleted one's name and then renamed takes none of the old files along`(heard: Heard) {
        device.addFile("a/old.txt", "OLD")
        device.addFile("a/both.txt", "BEFORE")
        open()
        this.heard = heard

        deleteInExplorer("a")
        mkdir("a")
        write("a/both.txt", "AFTER")
        write("a/new.txt", "NEW")
        move("a", "b")

        assertDeviceFollows()
    }

    @Test
    fun `a folder made at the name of one that went into a new folder is renamed without its files`() {
        device.addFile("src/x.txt", "X")
        device.addFile("src/.git/HEAD", "ref")
        open()

        mkdir("tmp")
        move("src", "tmp/app")
        mkdir("src")
        write("src/new.txt", "NEW")
        move("src", "new")
        val shown = treeOf(mirror)
        everythingIsSent()
        reopen()

        assertEquals(shown, treeOf(mirror), "the next open changed the folder")
        assertEquals((shown + mapOf("tmp/app/.git" to "/", "tmp/app/.git/HEAD" to "ref")).toSortedMap(), onDevice())
        assertEquals(emptyList<String>(), told)
    }

    @ParameterizedTest
    @EnumSource(Heard::class)
    fun `a folder put into a new one of its own name takes its history there`(heard: Heard) {
        device.addFile("src/x.txt", "X")
        device.addFile("src/sub/y.txt", "Y")
        device.addFile("src/.git/HEAD", "ref")
        open()
        this.heard = heard

        mkdir("tmp")
        move("src", "tmp/app")
        move("tmp", "src")

        assertDeviceFollows("src/app/.git" to "/", "src/app/.git/HEAD" to "ref")
    }

    @Test
    fun `a folder put into a new one of its own name as the process ends takes its history there`() {
        device.addFile("src/x.txt", "X")
        device.addFile("src/.git/HEAD", "ref")
        open()
        engine.session.holdLiveJobs()

        mkdir("tmp")
        move("src", "tmp/app")
        move("tmp", "src")
        val shown = treeOf(mirror)
        dies()

        assertEquals(shown, treeOf(mirror), "the next open changed the folder")
        assertEquals((shown + mapOf("src/app/.git" to "/", "src/app/.git/HEAD" to "ref")).toSortedMap(), onDevice())
        assertEquals(emptyList<String>(), told)
    }

    @ParameterizedTest
    @EnumSource(Heard::class)
    fun `a folder put into a new one that then takes the place of another made at its name takes its history there`(heard: Heard) {
        device.addFile("src/x.txt", "X")
        device.addFile("src/.git/HEAD", "ref")
        open()
        this.heard = heard

        mkdir("tmp")
        move("src", "tmp/app")
        mkdir("src")
        move("tmp", "src")

        assertDeviceFollows("src/app/.git" to "/", "src/app/.git/HEAD" to "ref")
    }

    @ParameterizedTest
    @EnumSource(Heard::class)
    fun `a folder put into a new one that is renamed takes nothing of the one made at its name along`(heard: Heard) {
        device.addFile("src/x.txt", "X")
        device.addFile("src/.git/HEAD", "ref")
        open()
        this.heard = heard

        mkdir("tmp")
        move("src", "tmp/app")
        mkdir("src")
        write("src/new.txt", "NEW")
        move("tmp", "other")

        assertDeviceFollows("other/app/.git" to "/", "other/app/.git/HEAD" to "ref")
    }

    @ParameterizedTest
    @EnumSource(Heard::class)
    fun `a folder replaced by way of a temporary one that is then removed is replaced on the device`(heard: Heard) {
        device.addFile("dist/old.txt", "OLD")
        device.addFile("dist/both.txt", "BEFORE")
        open()
        this.heard = heard

        mkdir("tmp")
        mkdir("tmp/new")
        write("tmp/new/both.txt", "AFTER")
        move("dist", "tmp/old")
        move("tmp/new", "dist")
        remove("tmp")

        assertDeviceFollows()
    }

    @ParameterizedTest
    @EnumSource(Heard::class)
    fun `a folder put deep into new ones that are then deleted in the Explorer is gone from the device`(heard: Heard) {
        device.addFile("src/x.txt", "X")
        device.addFile("src/sub/y.txt", "Y")
        device.addFile("keep.txt", "K")
        open()
        this.heard = heard

        mkdir("tmp")
        mkdir("tmp/in")
        move("src", "tmp/in/app")
        deleteInExplorer("tmp")

        assertDeviceFollows()
    }

    @ParameterizedTest
    @EnumSource(Heard::class)
    fun `a folder taken through a new one that is then removed takes its history along`(heard: Heard) {
        device.addFile("src/x.txt", "X")
        device.addFile("src/.git/HEAD", "ref")
        open()
        this.heard = heard

        mkdir("tmp")
        move("src", "tmp/app")
        move("tmp/app", "new")
        remove("tmp")

        assertDeviceFollows("new/.git" to "/", "new/.git/HEAD" to "ref")
    }

    @ParameterizedTest
    @EnumSource(Heard::class)
    fun `folders that take each other's names by way of a new folder each take their history along`(heard: Heard) {
        for (name in listOf("a", "b", "c")) {
            device.addFile("$name/$name.txt", name)
            device.addFile("$name/.git/HEAD", "ref $name")
        }
        device.addFile("p/p.txt", "p")
        device.addFile("q/q.txt", "q")
        open()
        this.heard = heard

        mkdir("tmp")
        move("a", "tmp/a")
        move("b", "a")
        move("c", "b")
        move("tmp/a", "c")
        move("p", "tmp/p")
        move("q", "p")
        move("tmp/p", "q")

        assertDeviceFollows(
            "a/.git" to "/", "a/.git/HEAD" to "ref b", "b/.git" to "/", "b/.git/HEAD" to "ref c",
            "c/.git" to "/", "c/.git/HEAD" to "ref a",
        )
    }

    @ParameterizedTest
    @EnumSource(Heard::class)
    fun `folders that take each other's names as the watch of the folder between begins each take their history along`(heard: Heard) {
        for (name in listOf("a", "b", "c", "d")) {
            device.addFile("$name/$name.txt", name)
            device.addFile("$name/.git/HEAD", "ref $name")
        }
        open()

        mkdir("tmp")
        mkdir("tmp/old")
        move("a", "tmp/a")
        move("c", "tmp/old/c")
        repeat(2) {
            events.removeFirst()()
            engine.dispatched()
        }
        this.heard = heard
        move("b", "a")
        move("tmp/a", "b")
        move("d", "tmp/d")
        move("tmp/d", "c")
        move("tmp/old/c", "d")

        assertDeviceFollows(
            "a/.git" to "/", "a/.git/HEAD" to "ref b", "b/.git" to "/", "b/.git/HEAD" to "ref a",
            "c/.git" to "/", "c/.git/HEAD" to "ref d", "d/.git" to "/", "d/.git/HEAD" to "ref c",
        )
    }

    /**
     * Two folders trade names through a third while the device gives no answer, so no free name either, and it answers
     * again before anything is sent, or only once the folder is closed.
     */
    @ParameterizedTest
    @CsvSource(
        "AS_IT_HAPPENS, false", "AND_HANDLED_LATER, false", "BUT_THE_LAST_ONE, false", "AFTERWARDS, false",
        "AFTERWARDS_ONE_BY_ONE, false", "AS_IT_HAPPENS, true", "AND_HANDLED_LATER, true", "BUT_THE_LAST_ONE, true",
        "AFTERWARDS, true", "AFTERWARDS_ONE_BY_ONE, true",
    )
    fun `folders that take each other's names while the device can give no free one are right in the end`(
        heard: Heard, closed: Boolean,
    ) {
        for (name in listOf("a", "b")) {
            device.addFile("$name/$name.txt", name)
            device.addFile("$name/.git/HEAD", "ref $name")
        }
        open()
        this.heard = heard

        engine.session.holdTaking()
        device.offline = true
        mkdir("tmp")
        move("a", "tmp/a")
        move("b", "a")
        move("tmp/a", "b")
        handling.countDown()
        hearAll()
        engine.dispatched()
        if (!closed) device.offline = false
        engine.session.releaseTaking()
        everythingIsSent()
        if (closed) {
            engine.shutdown()
            // By the names of the folders where their moves were to be sent, and else by what the device has not in them.
            val names = if (heard == Heard.AS_IT_HAPPENS) listOf("tmp", "a", "b") else listOf("tmp", "b.txt", "a.txt")
            assertEquals(names.map { "only in the app $it" }, told)
            told.clear()
            device.offline = false
            nextProcess()
        }

        val wanted = mapOf(
            "a" to "/", "a/.git" to "/", "a/.git/HEAD" to "ref b", "a/b.txt" to "b",
            "b" to "/", "b/.git" to "/", "b/.git/HEAD" to "ref a", "b/a.txt" to "a", "tmp" to "/",
        )
        assertEquals(wanted, onDevice())
        reopen()
        assertEquals(wanted, onDevice())
        assertEquals(mapOf("a" to "/", "a/b.txt" to "b", "b" to "/", "b/a.txt" to "a", "tmp" to "/"), treeOf(mirror))
        assertEquals(emptyList<String>(), told)
    }

    @ParameterizedTest
    @EnumSource(Heard::class)
    fun `folders that take each other's names while the device is busy are told of by their names`(heard: Heard) {
        for (name in listOf("a", "b")) device.addFile("$name/$name.txt", name)
        open()
        this.heard = heard

        engine.providerClaimWaitMs = 1
        val busy = SafSyncEngine.claimProviderMutation(device.treeUri)!!
        try {
            mkdir("tmp")
            move("a", "tmp/a")
            move("b", "a")
            move("tmp/a", "b")
            everythingIsSent()
        } finally {
            SafSyncEngine.releaseProviderMutation(busy)
        }

        assertEquals(setOf("only in the app a", "only in the app b", "only in the app tmp"), told.toSet())
        reopen()
        assertEquals(treeOf(mirror), onDevice())
        assertEquals(mapOf("a" to "/", "a/b.txt" to "b", "b" to "/", "b/a.txt" to "a", "tmp" to "/"), onDevice())
    }

    @ParameterizedTest
    @EnumSource(Heard::class)
    fun `a folder that had a removed one's name and is back at its own by way of a new one keeps its history`(heard: Heard) {
        device.addFile("a/x.txt", "X")
        device.addFile("b/z.txt", "Z")
        device.addFile("b/.git/HEAD", "ref")
        open()

        engine.session.holdTaking()
        remove("a")
        move("b", "a")
        hearAll()
        mkdir("tmp")
        asTheWatchBeginsOf("tmp", { move("a", "tmp/old") })
        engine.dispatched()
        this.heard = heard
        move("tmp/old", "b")
        handling.countDown()
        hearAll()
        engine.dispatched()
        engine.session.releaseTaking()

        assertDeviceFollows("b/.git" to "/", "b/.git/HEAD" to "ref")
    }

    @Test
    fun `a folder that had a removed one's name keeps its history where its arrival is handled late`() {
        device.addFile("a/x.txt", "X")
        device.addFile("b/z.txt", "Z")
        device.addFile("b/.git/HEAD", "ref")
        open()

        engine.session.holdTaking()
        remove("a")
        move("b", "a")
        hearAll()
        mkdir("tmp")
        asTheWatchBeginsOf("tmp", { move("a", "tmp/old") })
        engine.dispatched()
        move("tmp/old", "c")
        // All of it is heard before any is handled, and the window of the departures is over before the arrival is.
        heard = Heard.AND_HANDLED_LATER
        holdHandling()
        repeat(2) { events.removeFirst()() }
        val late = CountDownLatch(1)
        engine.session.dispatchObserverEvent(engine.observerQueueCapacity) { late.await(20, TimeUnit.SECONDS) }
        hearAll()
        handling.countDown()
        assertTrue(awaitTrue { synchronized(engine.vanishedLock) { engine.vanishedDirectories.isNotEmpty() } })
        clock.addAndGet(SafSyncEngine.RENAME_PAIR_WINDOW_MS * 2)
        assertTrue(
            awaitTrue {
                synchronized(engine.vanishedLock) {
                    engine.vanishedDirectories.isEmpty() && engine.unclaimedDepartures.isEmpty()
                }
            },
            "no departure went by",
        )
        late.countDown()
        engine.dispatched()
        engine.session.releaseTaking()

        assertDeviceFollows("c/.git" to "/", "c/.git/HEAD" to "ref")
    }

    @Test
    fun `a folder that goes back into one it was in before, as that one comes back, is moved there`() {
        device.addFile("a/x.txt", "X")
        device.addFile("a/.git/HEAD", "ref: refs/heads/main")
        open()
        heard = Heard.AS_IT_HAPPENS

        mkdir("t")
        move("a", "t/a")
        move("t/a", "a")
        everythingIsSent()
        move(File(mirror, "t"), File(outside, "t"))
        heard = Heard.AFTERWARDS
        move(File(outside, "t"), File(mirror, "t"))
        asTheWatchBeginsOf("t", { move("a", "t/a") })

        assertDeviceFollows("t/a/.git" to "/", "t/a/.git/HEAD" to "ref: refs/heads/main")
    }

    /**
     * Has [send] offer a job, moves the folder `lib` to [to] once the device is about to carry that job out, and has the
     * move heard once that job is over.
     */
    private fun moveIntoOneBeingSent(to: String, send: () -> Unit) {
        val moved = CountDownLatch(1)
        val sending = CountDownLatch(1)
        fun hold(name: String) {
            if (name == File(to).parent) { sending.countDown(); moved.await(20, TimeUnit.SECONDS) }
        }
        device.onCreate = ::hold
        device.onRename = ::hold

        heard = Heard.AS_IT_HAPPENS
        send()
        assertTrue(sending.await(20, TimeUnit.SECONDS), "nothing was sent")
        heard = Heard.AFTERWARDS
        move("lib", to)
        moved.countDown()
        assertTrue(awaitTrue { engine.session.underway().isEmpty() }, "what was heard was never sent")
        hearAll()
        engine.dispatched()
    }

    /** `d/new.txt` is still being made on the device as `d` is moved, and the folder is removed before that is done. */
    @Test
    fun `a folder removed after it was moved while a file was being made there goes from the device too`() {
        device.addFile("d/a.txt", "A")
        open()
        val sending = CountDownLatch(1)
        val moved = CountDownLatch(1)
        device.onCreate = { if (it == "new.txt") { sending.countDown(); moved.await(20, TimeUnit.SECONDS) } }
        write("d/new.txt", "N")
        hearAll()
        engine.dispatched()
        assertTrue(sending.await(20, TimeUnit.SECONDS), "setup: the file was never made on the device")
        move("d", "d2")
        deleteInExplorer("d2")
        hearAll()
        engine.dispatched()
        moved.countDown()

        assertDeviceFollows()
    }

    /**
     * What the device was given at a name from the mirror is the folder that stands there by now, not one that left the
     * name before the device had any there: renamed for that one, it went where that one is, with the other's files.
     */
    @Test
    fun `a folder is not renamed on the device for one that left its name before the device had any there`() {
        device.addFile("src/x.txt", "X")
        device.addFile("lib/z.txt", "Z")
        open()
        val sending = CountDownLatch(1)
        val moved = CountDownLatch(1)
        device.onCreate = { if (it == "tmp") { sending.countDown(); moved.await(20, TimeUnit.SECONDS) } }
        heard = Heard.AFTERWARDS
        mkdir("tmp")
        mkdir("tmp/new")
        move("src", "tmp/old")
        hearAll()
        engine.dispatched()
        assertTrue(sending.await(20, TimeUnit.SECONDS), "nothing was sent")
        heard = Heard.AS_IT_HAPPENS
        move("tmp/new", "src")
        remove("tmp/old")
        heard = Heard.AFTERWARDS
        move("lib", "tmp/new")
        moved.countDown()
        // As a copy of it is made there, or, where none is, once what was heard is sent.
        assertTrue(
            awaitTrue { onDeviceNow().keys.count { it.endsWith("z.txt") } == 2 || engine.session.underway().isEmpty() },
            "what was heard was never sent",
        )

        assertDeviceFollows()
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `a folder is not renamed on the device for one renamed away as its name was made there`(again: Boolean) {
        device.addFile("lib/z.txt", "Z")
        open()
        val sending = CountDownLatch(1)
        val moved = CountDownLatch(1)
        device.onCreate = { if (it == "n") { sending.countDown(); moved.await(20, TimeUnit.SECONDS) } }
        heard = Heard.AS_IT_HAPPENS
        mkdir("n")
        assertTrue(sending.await(20, TimeUnit.SECONDS), "nothing was sent")
        move("n", "m")
        if (again) move("m", "k")
        heard = Heard.AFTERWARDS
        move("lib", "n")
        moved.countDown()
        assertTrue(awaitTrue { onDeviceNow().keys.any { it == "n" || it == "m" || it == "k" } }, "the folder was never made")

        assertDeviceFollows()
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `a folder made on the device once a new one has its name is still renamed there`(again: Boolean) {
        device.addFile("src/x.txt", "X")
        open()
        val sending = CountDownLatch(1)
        val moved = CountDownLatch(1)
        device.onCreate = { if (it == "tmp" && moved.count > 0) { sending.countDown(); moved.await(20, TimeUnit.SECONDS) } }
        heard = Heard.AS_IT_HAPPENS
        mkdir("tmp")
        assertTrue(sending.await(20, TimeUnit.SECONDS), "nothing was sent")
        move("src", "tmp/old")
        move("tmp", "t2")
        mkdir("tmp")
        if (again) move("t2", "t3")
        moved.countDown()

        assertDeviceFollows()
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `a folder that took the name of one being made on the device and went back leaves nothing of it there`(again: Boolean) {
        device.addFile("lib/z.txt", "Z")
        open()
        val sending = CountDownLatch(1)
        val moved = CountDownLatch(1)
        val copying = CountDownLatch(1)
        val back = CountDownLatch(1)
        device.onCreate = {
            if (it == "n" && moved.count > 0) { sending.countDown(); moved.await(20, TimeUnit.SECONDS) }
            if (it == "z.txt") { copying.countDown(); back.await(20, TimeUnit.SECONDS) }
        }
        heard = Heard.AS_IT_HAPPENS
        mkdir("n")
        assertTrue(sending.await(20, TimeUnit.SECONDS), "nothing was sent")
        move("n", "m")
        if (again) move("m", "k")
        heard = Heard.AFTERWARDS
        move("lib", "n")
        moved.countDown()
        // As a copy of it is made there, or, where none is, once the folder has gone on.
        assertTrue(
            awaitTrue { copying.count == 0L || (if (again) "k" else "m") in onDeviceNow() },
            "the folder was never made on the device",
        )
        move("n", "lib")
        back.countDown()

        assertDeviceFollows()
    }

    @Test
    fun `a folder made on the device as another took its name is put right by the next open when the process ends there`() {
        device.addFile("k.txt", "K")
        open()
        val sending = CountDownLatch(1)
        val moved = CountDownLatch(1)
        device.onCreate = { if (it == "tmp" && moved.count > 0) { sending.countDown(); moved.await(20, TimeUnit.SECONDS) } }
        heard = Heard.AS_IT_HAPPENS
        mkdir("tmp")
        assertTrue(sending.await(20, TimeUnit.SECONDS), "nothing was sent")
        write("tmp/f.txt", "A")
        move("tmp", "a")
        mkdir("tmp")
        write("tmp/g.txt", "B")
        val shown = treeOf(mirror)
        dies {
            moved.countDown()
            assertTrue(
                awaitTrue {
                    "tmp" in onDeviceNow() && engine.session.underway().isEmpty() &&
                        engine.session.worker?.state == Thread.State.TIMED_WAITING
                },
                "the folder was never made",
            )
        }

        assertEquals(shown, treeOf(mirror), "the next open changed the folder")
        assertEquals(shown, onDevice(), "the device does not hold what the folder shows")
        assertEquals(emptyList<String>(), told)
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `a folder that took the name of one being made on the device in a new folder and went back leaves nothing of it there`(again: Boolean) {
        device.addFile("lib/z.txt", "Z")
        open()
        val sending = CountDownLatch(1)
        val moved = CountDownLatch(1)
        val copying = CountDownLatch(1)
        val back = CountDownLatch(1)
        device.onCreate = {
            if (it == "p" && moved.count > 0) { sending.countDown(); moved.await(20, TimeUnit.SECONDS) }
            if (it == "z.txt") { copying.countDown(); back.await(20, TimeUnit.SECONDS) }
        }
        heard = Heard.AS_IT_HAPPENS
        mkdir("p")
        assertTrue(sending.await(20, TimeUnit.SECONDS), "nothing was sent")
        mkdir("p/n")
        move("p/n", "p/m")
        if (again) move("p/m", "p/k")
        heard = Heard.AFTERWARDS
        move("lib", "p/n")
        moved.countDown()
        // As a copy of it is made there, or, where none is, once the folder has gone on.
        assertTrue(
            awaitTrue { copying.count == 0L || (if (again) "p/k" else "p/m") in onDeviceNow() },
            "the folder was never made on the device",
        )
        move("p/n", "lib")
        back.countDown()

        assertDeviceFollows()
    }

    /**
     * The device's folder was made for the one that left. Recorded as the device's, the one that took the name had its
     * rename sent from where the first one's rename had put that folder, and the first one was on the device no more.
     */
    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `a folder in a new one that leaves its name as it is made on the device is there under its new one`(same: Boolean) {
        val y = if (same) "x.txt" else "y.txt"
        device.addFile("k.txt", "K")
        open()
        val sending = CountDownLatch(1)
        val moved = CountDownLatch(1)
        device.onCreate = { if (it == "c" && moved.count > 0) { sending.countDown(); moved.await(20, TimeUnit.SECONDS) } }
        heard = Heard.AS_IT_HAPPENS
        mkdir("p")
        mkdir("p/c")
        write("p/c/x.txt", "1")
        mkdir("p/e")
        write("p/e/$y", "2")
        assertTrue(sending.await(20, TimeUnit.SECONDS), "nothing was sent")
        heard = Heard.AFTERWARDS
        move("p/c", "p/d")
        move("p/e", "p/c")
        moved.countDown()
        assertTrue(awaitTrue { engine.session.underway().isEmpty() }, "what was heard was never sent")

        assertDeviceFollows()
    }

    /**
     * The two changed names as the device made the folder they are in. Given the second one at the first one's name, it
     * renamed that for the first, and back for the second: the first was on the device no more.
     */
    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `a folder that leaves its name as the device makes the new one it is in is there under its new one`(same: Boolean) {
        val y = if (same) "x.txt" else "y.txt"
        device.addFile("k.txt", "K")
        open()
        val sending = CountDownLatch(1)
        val moved = CountDownLatch(1)
        device.onCreate = { if (it == "p" && moved.count > 0) { sending.countDown(); moved.await(20, TimeUnit.SECONDS) } }
        heard = Heard.AS_IT_HAPPENS
        mkdir("p")
        mkdir("p/c")
        write("p/c/x.txt", "1")
        mkdir("p/e")
        write("p/e/$y", "2")
        assertTrue(sending.await(20, TimeUnit.SECONDS), "nothing was sent")
        heard = Heard.AFTERWARDS
        move("p/c", "p/d")
        move("p/e", "p/c")
        moved.countDown()
        assertTrue(awaitTrue { "p/c" in onDeviceNow() }, "the device was never given the folder at the first one's name")
        hearAll()
        engine.dispatched()
        assertTrue(awaitTrue { engine.session.underway().isEmpty() }, "what was heard was never sent")

        assertDeviceFollows()
    }

    /**
     * Neither heard made, both found in the new folder as the device made that. The second one, found at the first one's
     * name, was renamed on the device for the first one and back for itself; with both found at the names they have, the
     * first one's gave way to the second's, renamed there for it. The first was on the device no more.
     */
    @ParameterizedTest
    @CsvSource("false, false", "false, true", "true, false", "true, true")
    fun `a folder found in a new one, whose name another took before the device had made either, is there under its new one`(
        same: Boolean, late: Boolean,
    ) {
        val y = if (same) "x.txt" else "y.txt"
        device.addFile("k.txt", "K")
        open()
        val sending = CountDownLatch(1)
        val moved = CountDownLatch(1)
        device.onCreate = { if (it == "p" && moved.count > 0) { sending.countDown(); moved.await(20, TimeUnit.SECONDS) } }
        heard = Heard.AFTERWARDS
        mkdir("p")
        mkdir("p/c")
        write("p/c/x.txt", "1")
        mkdir("p/e")
        write("p/e/$y", "2")
        hearAll()
        engine.dispatched()
        assertTrue(sending.await(20, TimeUnit.SECONDS), "nothing was sent")
        move("p/c", "p/d")
        if (!late) {
            hearAll()
            engine.dispatched()
        }
        move("p/e", "p/c")
        moved.countDown()
        assertTrue(awaitTrue { engine.session.underway().isEmpty() }, "what was heard was never sent")

        assertDeviceFollows()
    }

    /**
     * The two changed names once what is in the new folder had been listed for the device and before the first was made
     * there. Made for the second one, which stood at the name by then, the device's folder was renamed for the first as
     * that rename was heard, and back for the second. The first was on the device no more.
     */
    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `a folder listed in a new one, whose name another took before the device had made it, is there under its new one`(
        same: Boolean,
    ) {
        val y = if (same) "x.txt" else "y.txt"
        device.addFile("k.txt", "K")
        open()
        val made = AtomicBoolean(false)
        val changed = AtomicBoolean(false)
        device.onCreate = { if (it == "p") made.set(true) }
        // The first listing the device answers once it is asked for the new folder is of that one, for what to make in it.
        device.onListed = {
            if (made.get() && changed.compareAndSet(false, true)) {
                move("p/c", "p/d")
                move("p/e", "p/c")
            }
        }
        heard = Heard.AFTERWARDS
        mkdir("p")
        mkdir("p/c")
        write("p/c/x.txt", "1")
        mkdir("p/e")
        write("p/e/$y", "2")
        hearAll()
        engine.dispatched()
        assertTrue(awaitTrue { engine.session.underway().isEmpty() }, "what was heard was never sent")
        assertTrue(changed.get(), "precondition: the names never changed")

        assertDeviceFollows()
    }

    /**
     * A file made where a folder in a new one had been, before the device had made either. Found there, it was renamed on
     * the device for the folder, of which the device had nothing.
     */
    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `a file that took the name of a folder found in a new one is not renamed on the device for it`(late: Boolean) {
        device.addFile("k.txt", "K")
        open()
        val sending = CountDownLatch(1)
        val moved = CountDownLatch(1)
        device.onCreate = { if (it == "p" && moved.count > 0) { sending.countDown(); moved.await(20, TimeUnit.SECONDS) } }
        heard = Heard.AFTERWARDS
        mkdir("p")
        mkdir("p/c")
        write("p/c/x.txt", "1")
        hearAll()
        engine.dispatched()
        assertTrue(sending.await(20, TimeUnit.SECONDS), "nothing was sent")
        move("p/c", "p/d")
        if (!late) {
            hearAll()
            engine.dispatched()
        }
        write("p/c", "F")
        moved.countDown()
        assertTrue(awaitTrue { engine.session.underway().isEmpty() }, "what was heard was never sent")

        assertDeviceFollows()
    }

    /**
     * As the one before, with the file made once what is in the new folder had been listed for the device: made there
     * as the file it is, it was renamed for the folder as that one's rename was heard.
     */
    @Test
    fun `a file that took the name of a folder listed in a new one is not renamed on the device for it`() {
        device.addFile("k.txt", "K")
        open()
        val made = AtomicBoolean(false)
        val changed = AtomicBoolean(false)
        device.onCreate = { if (it == "p") made.set(true) }
        device.onListed = {
            if (made.get() && changed.compareAndSet(false, true)) {
                move("p/c", "p/d")
                write("p/c", "F")
            }
        }
        heard = Heard.AFTERWARDS
        mkdir("p")
        mkdir("p/c")
        write("p/c/x.txt", "1")
        hearAll()
        engine.dispatched()
        assertTrue(awaitTrue { engine.session.underway().isEmpty() }, "what was heard was never sent")
        assertTrue(changed.get(), "precondition: the name was never taken")

        assertDeviceFollows()
    }

    /**
     * As the one before, with the file made, and heard, before the device was asked for what had been listed at the
     * name: left to its own event by the one that makes what is in the new folder, it is brought by that event.
     */
    @Test
    fun `a file that took the name of a folder listed in a new one before the device was asked for it is on the device`() {
        device.addFile("k.txt", "K")
        open()
        val making = CountDownLatch(1)
        val heardAll = CountDownLatch(1)
        device.onCreate = {
            if (it == "c" && making.count > 0) {
                making.countDown()
                heardAll.await(20, TimeUnit.SECONDS)
            }
        }
        heard = Heard.AFTERWARDS
        mkdir("p")
        mkdir("p/c")
        write("p/c/x.txt", "1")
        mkdir("p/e")
        write("p/e/y.txt", "2")
        hearAll()
        engine.dispatched()
        assertTrue(making.await(20, TimeUnit.SECONDS), "precondition: the device was never asked for the first folder")
        move("p/e", "p/f")
        write("p/e", "F")
        hearAll()
        engine.dispatched()
        heardAll.countDown()
        assertTrue(awaitTrue { engine.session.underway().isEmpty() }, "what was heard was never sent")

        assertDeviceFollows()
    }

    /**
     * `mkdir tmp; mv repo tmp/old; mv tmp t2; mv lib tmp`, the moves made while the device is asked about the new folder
     * as its making is handled. Its watch has begun by then, so what went into it is heard there, and the folder at the
     * name once the device has answered is another. Taken for the one heard made, that one was sent as new with what it
     * holds while the device's own stayed where it was, and the first reached its new name without what the device alone
     * holds of it. With [late] what comes of the making and the first two moves is over before the folder is heard to
     * arrive at its new name, and the other to leave its own.
     */
    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `a folder that takes the name of a new one while the device is asked about that one is not sent as it`(late: Boolean) {
        device.addFile("repo/x.txt", "X")
        device.addFile("repo/.git/HEAD", "ref")
        device.addFile("lib/z.txt", "Z")
        open()
        val asked = AtomicBoolean(false)
        device.onListed = {
            if (asked.compareAndSet(false, true)) {
                move("repo", "tmp/old")
                move("tmp", "t2")
                move("lib", "tmp")
            }
        }
        heard = Heard.AFTERWARDS
        mkdir("tmp")
        events.removeFirst()()
        engine.dispatched()
        assertEquals(6, events.size, "precondition: the moves were not made in a folder watched by then")
        if (late) {
            repeat(3) { events.removeFirst()() }
            engine.dispatched()
            assertTrue(awaitTrue { engine.session.underway().isEmpty() }, "what was heard was never sent")
        }
        hearAll()
        engine.dispatched()
        assertTrue(awaitTrue { engine.session.underway().isEmpty() }, "what was heard was never sent")

        assertDeviceFollows("t2/old/.git" to "/", "t2/old/.git/HEAD" to "ref")
    }

    /**
     * The same folders, with [first] of the moves made before the making of the new folder is handled, and the rest as
     * the device is asked about it. Nothing watched the new folder as the other went into it. Renamed on the device, the
     * folder made there for it stood in the record without its tag, so nothing sent what had come into it: the one moved
     * there was made again from the mirror, without what the device alone holds of it, and stayed under its old name
     * too until the next open. With two of the moves, the new folder has left its name before it is heard made, and
     * nothing told which folder its rename was of: the folder the device was given at the name, with what the one that
     * took the name holds, went on to the new name. [early] of the events that follow are handled before the device is
     * asked for the folder.
     */
    @ParameterizedTest
    @CsvSource("1, 0", "1, 1", "1, 2", "2, 0", "2, 1", "2, 2")
    fun `a folder moved into a new one before that one is heard made goes where it does`(first: Int, early: Int) {
        device.addFile("repo/x.txt", "X")
        device.addFile("repo/.git/HEAD", "ref")
        device.addFile("lib/z.txt", "Z")
        open()
        val asked = AtomicBoolean(false)
        device.onListed = {
            if (asked.compareAndSet(false, true)) {
                if (first < 2) move("tmp", "t2")
                move("lib", "tmp")
            }
        }
        heard = Heard.AFTERWARDS
        mkdir("tmp")
        move("repo", "tmp/old")
        if (first == 2) move("tmp", "t2")
        events.removeFirst()()
        engine.dispatched()
        assertTrue(asked.get(), "precondition: the device was never asked as the folder was heard made")
        repeat(early) { events.removeFirst()() }
        engine.dispatched()
        assertTrue(awaitTrue { engine.session.underway().isEmpty() }, "what was heard was never sent")
        hearAll()
        engine.dispatched()
        assertTrue(awaitTrue { engine.session.underway().isEmpty() }, "what was heard was never sent")

        assertDeviceFollows("t2/old/.git" to "/", "t2/old/.git/HEAD" to "ref")
    }

    /**
     * Two folders in a new one, and while the device makes that one, the first leaves its name and the second takes it.
     * Listed once the device has made the new folder, each is sent at the name it has by then, so the device's folder at
     * a name is that of the one standing there. The rename of the one that left the name, heard since, took that folder
     * along, and the other never reached the device. With [out] the first leaves the new folder; otherwise the two swap
     * names through a third, the first move heard before the other two are made.
     */
    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `a folder in a new one is not renamed for another that left the name before the device had it`(out: Boolean) {
        device.addFile("k.txt", "K")
        open()
        val making = CountDownLatch(1)
        val moved = CountDownLatch(1)
        device.onCreate = {
            if (it == "p" && moved.count > 0) {
                making.countDown()
                moved.await(20, TimeUnit.SECONDS)
            }
        }
        heard = Heard.AFTERWARDS
        mkdir("p")
        mkdir("p/c")
        write("p/c/x.txt", "1")
        mkdir("p/e")
        write("p/e/x.txt", "2")
        hearAll()
        engine.dispatched()
        assertTrue(making.await(20, TimeUnit.SECONDS), "precondition: the device was never asked for the new folder")
        if (out) {
            move("p/c", "d")
            move("p/e", "p/c")
        } else {
            move("p/c", "p/t")
            hearAll()
            engine.dispatched()
            move("p/e", "p/c")
            move("p/t", "p/e")
        }
        moved.countDown()
        assertTrue(awaitTrue { engine.session.underway().isEmpty() }, "what was heard was never sent")

        assertDeviceFollows()
    }

    /** Two folders with a history, one in the other, and a third, opened, with what is done next heard once it is over. */
    private fun openThreeWithHistory() {
        device.addFile("a/g.txt", "G")
        device.addFile("a/.git/HEAD", "a")
        device.addFile("a/b/f.txt", "F")
        device.addFile("a/b/.git/HEAD", "b")
        device.addFile("c/h.txt", "H")
        device.addFile("c/.git/HEAD", "c")
        open()
        heard = Heard.AFTERWARDS
    }

    /**
     * The folder the new one is in has another name on the device until its own rename, heard later, has run. Sent ahead
     * of that, the move found no folder to go into, and the folder was made again from the mirror, without its history,
     * beside the one the device kept.
     */
    @Test
    fun `a folder moved into a new one goes there once the folder that one is in has its name`() {
        openThreeWithHistory()

        mkdir("c/b")
        move("a/b", "c/b/a")
        mkdir("c/b/b")
        mkdir("a/c")
        move("c", "a/c/a")

        assertDeviceFollows(
            "a/.git" to "/", "a/.git/HEAD" to "a", "a/c/a/.git" to "/", "a/c/a/.git/HEAD" to "c",
            "a/c/a/b/a/.git" to "/", "a/c/a/b/a/.git/HEAD" to "b",
        )
    }

    /**
     * A new folder left its name, another was renamed to that name and moved on, and the new one came back elsewhere. Its
     * rename, looked up as it ran, found the other's folder at the name on the device and took that one along.
     */
    @Test
    fun `a new folder that left its name is not renamed for one renamed there since and moved on`() {
        openThreeWithHistory()

        mkdir("a/t")
        move(File(mirror, "a/t"), File(outside, "t"))
        move("a/b", "a/t")
        move(File(outside, "t"), File(mirror, "t"))
        move("a/t", "t/a")

        assertDeviceFollows(
            "a/.git" to "/", "a/.git/HEAD" to "a", "c/.git" to "/", "c/.git/HEAD" to "c",
            "t/a/.git" to "/", "t/a/.git/HEAD" to "b",
        )
    }

    /**
     * A new folder came to a name and went on with the folder it was in, so nothing is at that name once its arrival is
     * handled, while a folder that had left is found where it stands, under the new one. Taken for what came, as the one
     * thing that had left, the device's folder went to the new one's name.
     */
    @Test
    fun `a folder found where it went is not taken for one that came to a name nothing is at any more`() {
        openThreeWithHistory()

        mkdir("t")
        move(File(mirror, "a"), File(outside, "a"))
        move("t", "c/a")
        move("c", "t")
        move(File(outside, "a"), File(mirror, "t/a/a"))

        assertDeviceFollows(
            "t/.git" to "/", "t/.git/HEAD" to "c", "t/a/a/.git" to "/", "t/a/a/.git/HEAD" to "a",
            "t/a/a/b/.git" to "/", "t/a/a/b/.git/HEAD" to "b",
        )
    }

    /**
     * Two folders were on their way as one of them came to a name in the folder the other had just left, and that folder
     * was renamed before any of it was heard: nothing is at the name to be asked which one came. Taken for the one that
     * had just left, as a rename there reads, the device's folder of that one went to the name, and the one that came was
     * kept on the device beside a copy.
     */
    @ParameterizedTest
    @EnumSource(Heard::class)
    fun `a folder that came where another had just left is not taken for that one in a folder renamed since`(heard: Heard) {
        openThreeWithHistory()
        this.heard = heard

        move(File(mirror, "c"), File(outside, "c"))
        move(File(mirror, "a/b"), File(outside, "b"))
        move(File(outside, "c"), File(mirror, "a/a"))
        move(File(outside, "b"), File(mirror, "a/a/c"))
        move("a", "t")

        assertDeviceFollows(
            "t/.git" to "/", "t/.git/HEAD" to "a", "t/a/.git" to "/", "t/a/.git/HEAD" to "c",
            "t/a/c/.git" to "/", "t/a/c/.git/HEAD" to "b",
        )
    }

    /**
     * One folder listed in a new one left its name before the device had made it, and another, listed too, took the
     * name as the device was asked for that one. Both reach the device by their renames. The name was counted as an
     * entry of the new folder that had not reached the device, and said so, with nothing missing there.
     */
    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `a folder that takes the name of one listed in a new one is not said to be missing on the device`(same: Boolean) {
        val y = if (same) "x.txt" else "y.txt"
        device.addFile("k.txt", "K")
        open()
        val made = AtomicBoolean(false)
        val left = AtomicBoolean(false)
        val making = CountDownLatch(1)
        val heardBoth = CountDownLatch(1)
        device.onCreate = {
            if (it == "p") {
                made.set(true)
            } else if (it == "e" && making.count > 0) {
                making.countDown()
                heardBoth.await(20, TimeUnit.SECONDS)
            }
        }
        device.onListed = { if (made.get() && left.compareAndSet(false, true)) move("p/c", "p/d") }
        heard = Heard.AFTERWARDS
        mkdir("p")
        mkdir("p/c")
        write("p/c/x.txt", "1")
        mkdir("p/e")
        write("p/e/$y", "2")
        hearAll()
        engine.dispatched()
        assertTrue(making.await(20, TimeUnit.SECONDS), "precondition: the device was never asked for the second folder")
        move("p/e", "p/c")
        hearAll()
        engine.dispatched()
        heardBoth.countDown()
        assertTrue(awaitTrue { engine.session.underway().isEmpty() }, "what was heard was never sent")

        assertDeviceFollows()
    }

    /** The folder listed at a name still stands there where the device refuses it: that one is said to be missing. */
    @Test
    fun `a folder in a new one that the device refuses is said to be missing there`() {
        device.addFile("k.txt", "K")
        open()
        device.refusedCreates = setOf("c")
        heard = Heard.AFTERWARDS
        mkdir("p")
        mkdir("p/c")
        write("p/c/x.txt", "1")
        hearAll()
        engine.dispatched()
        assertTrue(awaitTrue { engine.session.underway().isEmpty() }, "what was heard was never sent")

        assertEquals(listOf("incomplete p 2"), told)
    }

    /**
     * Renamed twice in a new folder before the device had made it, and another renamed to its first name: all heard once
     * the device had made what was found there. The other's folder, renamed on the device for the first of the renames,
     * took the place of this one's for the second, and this one was on the device no more.
     */
    @Test
    fun `a folder found in a new one under the second name it was given stays on the device`() {
        device.addFile("k.txt", "K")
        open()
        val sending = CountDownLatch(1)
        val moved = CountDownLatch(1)
        device.onCreate = { if (it == "p" && moved.count > 0) { sending.countDown(); moved.await(20, TimeUnit.SECONDS) } }
        heard = Heard.AFTERWARDS
        mkdir("p")
        mkdir("p/c")
        write("p/c/x.txt", "1")
        mkdir("p/e")
        write("p/e/x.txt", "2")
        hearAll()
        engine.dispatched()
        assertTrue(sending.await(20, TimeUnit.SECONDS), "nothing was sent")
        move("p/c", "p/d")
        move("p/d", "p/f")
        move("p/e", "p/c")
        moved.countDown()
        assertTrue(awaitTrue { engine.session.underway().isEmpty() }, "what was heard was never sent")

        assertDeviceFollows()
    }

    /**
     * Both renames heard as the device had made the other's folder, found at the name this one left, and not yet this
     * one's, found at its new name: this one had no tag yet for its rename to tell it by, and the other's folder was
     * renamed on the device for it, and back for the other. This one was on the device no more.
     */
    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `a folder found in a new one, whose rename is heard before the device has made it there, is there under its new one`(
        same: Boolean,
    ) {
        val y = if (same) "x.txt" else "y.txt"
        device.addFile("k.txt", "K")
        open()
        val sending = CountDownLatch(1)
        val moved = CountDownLatch(1)
        val making = CountDownLatch(1)
        val heardBoth = CountDownLatch(1)
        device.onCreate = {
            if (it == "p" && moved.count > 0) {
                sending.countDown()
                moved.await(20, TimeUnit.SECONDS)
            } else if (it == "d" && making.count > 0) {
                making.countDown()
                heardBoth.await(20, TimeUnit.SECONDS)
            }
        }
        heard = Heard.AFTERWARDS
        mkdir("p")
        mkdir("p/c")
        write("p/c/x.txt", "1")
        mkdir("p/e")
        write("p/e/$y", "2")
        hearAll()
        engine.dispatched()
        assertTrue(sending.await(20, TimeUnit.SECONDS), "nothing was sent")
        move("p/c", "p/d")
        move("p/e", "p/c")
        moved.countDown()
        assertTrue(making.await(20, TimeUnit.SECONDS), "precondition: the device was never asked for the folder")
        hearAll()
        engine.dispatched()
        heardBoth.countDown()
        assertTrue(awaitTrue { engine.session.underway().isEmpty() }, "what was heard was never sent")

        assertDeviceFollows()
    }

    /**
     * As the one before, with the other's rename heard only once this one's had been sent, as the device made this
     * one's folder or the file in it: no rename was queued then to take the other's folder from the name, at which it
     * stands in the mirror.
     */
    @ParameterizedTest
    @CsvSource("d, false", "d, true", "x.txt, false")
    fun `a folder found in a new one is there under its new one where the rename of the one at its old name is heard last`(
        asMade: String, same: Boolean,
    ) {
        val y = if (same) "x.txt" else "y.txt"
        device.addFile("k.txt", "K")
        open()
        val sending = CountDownLatch(1)
        val moved = CountDownLatch(1)
        val making = CountDownLatch(1)
        val heardOne = CountDownLatch(1)
        device.onCreate = {
            if (it == "p" && moved.count > 0) {
                sending.countDown()
                moved.await(20, TimeUnit.SECONDS)
            } else if (it == asMade && moved.count == 0L && making.count > 0) {
                making.countDown()
                heardOne.await(20, TimeUnit.SECONDS)
            }
        }
        heard = Heard.AFTERWARDS
        mkdir("p")
        mkdir("p/c")
        write("p/c/x.txt", "1")
        mkdir("p/e")
        write("p/e/$y", "2")
        hearAll()
        engine.dispatched()
        assertTrue(sending.await(20, TimeUnit.SECONDS), "nothing was sent")
        move("p/c", "p/d")
        val first = events.size
        move("p/e", "p/c")
        moved.countDown()
        assertTrue(making.await(20, TimeUnit.SECONDS), "precondition: the device was never asked for $asMade")
        repeat(first) { events.removeFirst()() }
        engine.dispatched()
        heardOne.countDown()
        assertTrue(awaitTrue { engine.session.underway().isEmpty() }, "what was heard was never sent")

        assertDeviceFollows()
    }

    /** Found on the device at the name it left, another's folder went on to the new name with the other's files. */
    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `a new folder renamed away goes on without what the one that took its name holds`(fresh: Boolean) {
        device.addFile("lib/z.txt", "Z")
        if (!fresh) device.addFile("lib/.git/HEAD", "ref")
        open()
        heard = Heard.AS_IT_HAPPENS
        if (fresh) {
            mkdir("e")
            write("e/y.txt", "Y")
            assertTrue(awaitTrue { "e/y.txt" in onDeviceNow() }, "the other folder was never made")
        }
        val other = if (fresh) "e" else "lib"
        heard = Heard.AFTERWARDS
        handlingWaits()
        val first = handling
        mkdir("n")
        hearAll()
        handlingWaits()
        move("n", "m")
        hearAll()
        move(other, "n")
        hearAll()
        first.countDown()
        assertTrue(awaitTrue { engine.session.underway().isEmpty() }, "what was heard was never sent")
        handling.countDown()
        engine.dispatched()
        assertTrue(awaitTrue { engine.session.underway().isEmpty() }, "what was heard was never sent")

        if (fresh) assertDeviceFollows() else assertDeviceFollows("n/.git" to "/", "n/.git/HEAD" to "ref")
    }

    /** Made from the mirror where its rename found nothing to rename, the folder is asked for as any other made there is. */
    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `a folder renamed on as the device makes it under the name before is not sent with what took that name`(fresh: Boolean) {
        device.addFile("lib/z.txt", "Z")
        if (!fresh) device.addFile("lib/.git/HEAD", "ref")
        open()
        val sending = CountDownLatch(1)
        val moved = CountDownLatch(1)
        device.onCreate = { if (it == "b" && moved.count > 0) { sending.countDown(); moved.await(20, TimeUnit.SECONDS) } }
        heard = Heard.AS_IT_HAPPENS
        if (fresh) {
            mkdir("e")
            write("e/y.txt", "Y")
            assertTrue(awaitTrue { "e/y.txt" in onDeviceNow() }, "the folder was never made")
        }
        val other = if (fresh) "e" else "lib"
        // Sent before it was renamed, it would be on the device to be renamed there.
        engine.session.holdTaking()
        mkdir("a")
        move("a", "b")
        engine.session.releaseTaking()
        assertTrue(sending.await(20, TimeUnit.SECONDS), "nothing was sent")
        heard = Heard.AFTERWARDS
        move("b", "c")
        move(other, "b")
        moved.countDown()
        assertTrue(awaitTrue { engine.session.underway().isEmpty() }, "what was heard was never sent")

        if (fresh) assertDeviceFollows() else assertDeviceFollows("b/.git" to "/", "b/.git/HEAD" to "ref")
    }

    @Test
    fun `a folder the device made for one renamed away is not renamed again for a new one made at its name`() {
        device.addFile("k.txt", "K")
        open()
        val sending = CountDownLatch(1)
        val moved = CountDownLatch(1)
        val renaming = CountDownLatch(1)
        val again = CountDownLatch(1)
        device.onCreate = { if (it == "tmp" && moved.count > 0) { sending.countDown(); moved.await(20, TimeUnit.SECONDS) } }
        device.onRename = { if (it == "a" && again.count > 0) { renaming.countDown(); again.await(20, TimeUnit.SECONDS) } }
        heard = Heard.AS_IT_HAPPENS
        mkdir("tmp")
        assertTrue(sending.await(20, TimeUnit.SECONDS), "nothing was sent")
        write("tmp/f.txt", "A")
        move("tmp", "a")
        mkdir("tmp")
        write("tmp/g.txt", "B")
        moved.countDown()
        assertTrue(renaming.await(20, TimeUnit.SECONDS), "nothing was renamed")
        move("tmp", "b")
        again.countDown()

        assertDeviceFollows()
    }

    @Test
    fun `a folder renamed away as its name was made on the device is renamed there with what the device alone holds`() {
        device.addFile("repo/x.txt", "X")
        device.addFile("repo/.git/HEAD", "ref")
        device.addFile("lib/z.txt", "Z")
        open()
        val sending = CountDownLatch(1)
        val moved = CountDownLatch(1)
        device.onCreate = { if (it == "tmp" && moved.count > 0) { sending.countDown(); moved.await(20, TimeUnit.SECONDS) } }
        heard = Heard.AS_IT_HAPPENS
        mkdir("tmp")
        assertTrue(sending.await(20, TimeUnit.SECONDS), "nothing was sent")
        move("repo", "tmp/old")
        move("tmp", "t2")
        move("lib", "tmp")
        moved.countDown()

        assertDeviceFollows("t2/old/.git" to "/", "t2/old/.git/HEAD" to "ref")
    }

    @Test
    fun `a folder moved into a new one that is being made on the device keeps its name and its history`() {
        device.addFile("lib/z.txt", "Z")
        device.addFile("lib/.git/HEAD", "ref: refs/heads/main")
        open()

        moveIntoOneBeingSent("t/new") { mkdir("t") }

        assertDeviceFollows("t/new/.git" to "/", "t/new/.git/HEAD" to "ref: refs/heads/main")
    }

    @Test
    fun `a folder moved into one that is being renamed on the device keeps its name and its history`() {
        device.addFile("lib/z.txt", "Z")
        device.addFile("lib/.git/HEAD", "ref: refs/heads/main")
        device.addFile("p/x.txt", "X")
        open()

        moveIntoOneBeingSent("q/new") { move("p", "q") }

        assertDeviceFollows("q/new/.git" to "/", "q/new/.git/HEAD" to "ref: refs/heads/main")
    }

    /** Has the rest heard and handled as the device is about to be given a folder named [name]. */
    private fun hearTheRestAsTheDeviceGets(name: String, meanwhile: () -> Unit = {}): CountDownLatch {
        val over = CountDownLatch(1)
        device.onCreate = {
            if (it == name && over.count > 0) {
                meanwhile()
                hearAll()
                engine.dispatched()
                over.countDown()
            }
        }
        return over
    }

    @Test
    fun `a new folder renamed while the one moved into it is being sent takes that one and its history along`() {
        device.addFile("lib/z.txt", "Z")
        device.addFile("lib/.git/HEAD", "ref: refs/heads/main")
        open()

        val over = CountDownLatch(1)
        device.onRename = {
            if (it == "new" && over.count > 0) {
                heard = Heard.AFTERWARDS
                move("t", "t2")
                hearAll()
                engine.dispatched()
                over.countDown()
            }
        }
        heard = Heard.AS_IT_HAPPENS
        mkdir("t")
        move("lib", "t/new")
        assertTrue(over.await(20, TimeUnit.SECONDS), "the folder was never renamed on the device")

        assertDeviceFollows("t2/new/.git" to "/", "t2/new/.git/HEAD" to "ref: refs/heads/main")
    }

    @Test
    fun `a new folder renamed while it is being made on the device leaves nothing under its first name`() {
        device.addFile("keep.txt", "K")
        open()

        val over = hearTheRestAsTheDeviceGets("t") {
            heard = Heard.AFTERWARDS
            move("t", "t2")
        }
        heard = Heard.AS_IT_HAPPENS
        mkdir("t")
        assertTrue(over.await(20, TimeUnit.SECONDS), "the folder was never made on the device")

        assertDeviceFollows()
    }

    @Test
    fun `what is in a folder that takes the name of one still being renamed on the device is not sent into that one`() {
        device.addFile("a/b/f.txt", "F")
        device.addFile("a/b/.git/HEAD", "ref: refs/heads/main")
        device.addFile("c/h.txt", "H")
        open()

        val taken = CountDownLatch(1)
        val made = CopyOnWriteArrayList<String>()
        device.onCreate = { made += it }
        device.onRename = {
            if (taken.count > 0) {
                heard = Heard.AFTERWARDS
                move("c/t", "c/c")
                move("c/c/b", "c/t")
                taken.countDown()
            }
        }
        heard = Heard.AS_IT_HAPPENS
        move("a", "c/t")
        assertTrue(taken.await(20, TimeUnit.SECONDS), "the folder was never renamed on the device")
        assertTrue(awaitTrue { engine.session.underway().isEmpty() }, "the rename was never done")

        assertEquals(emptyList<String>(), made)
        assertDeviceFollows("c/t/.git" to "/", "c/t/.git/HEAD" to "ref: refs/heads/main")
    }

    @ParameterizedTest
    @CsvSource("f.tmp,", "f.tmp, f", "d/f.tmp,", "d/f.tmp, d/f", "d,")
    fun `what is removed or renamed while it is being made on the device leaves nothing there`(made: String, to: String?) {
        device.addFile("f", "OLD")
        open()

        val over = hearTheRestAsTheDeviceGets(File(made).name) { if (to == null) remove(made) else move(made, to) }
        engine.session.holdTaking()
        if (made.startsWith("d")) mkdir("d")
        if (made != "d") write(made, "TEXT")
        hearAll()
        engine.dispatched()
        engine.session.releaseTaking()
        assertTrue(over.await(20, TimeUnit.SECONDS), "it was never made on the device")

        assertDeviceFollows()
    }

    @Test
    fun `a file removed while an open sends it leaves nothing there`() {
        device.addFile("keep.txt", "K")
        open()
        engine.shutdown()
        File(mirror, "f.tmp").writeText("TEXT")
        heard = Heard.AS_IT_HAPPENS

        device.onCreate = { if (it == "f.tmp") remove(it) }
        nextProcess()

        assertDeviceFollows()
    }

    @Test
    fun `a folder that goes beside one of the name it had, under a new name, keeps its history`() {
        device.addFile("a/src/x.txt", "X")
        device.addFile("a/src/.git/HEAD", "ref: refs/heads/main")
        device.addFile("src/y.txt", "Y")
        open()

        move("a/src", "b")

        assertDeviceFollows("b/.git" to "/", "b/.git/HEAD" to "ref: refs/heads/main")
    }

    @Test
    fun `a folder that goes beside one of the name it had, out of a folder that holds its new one, keeps its history`() {
        device.addFile("a/src/x.txt", "X")
        device.addFile("a/src/.git/HEAD", "ref: refs/heads/main")
        device.addFile("a/b/z.txt", "Z")
        device.addFile("src/y.txt", "Y")
        open()

        move("a/src", "b")

        assertDeviceFollows("b/.git" to "/", "b/.git/HEAD" to "ref: refs/heads/main")
    }

    @Test
    fun `a folder the device will not move beside one of the name it had keeps that name`() {
        device.addFile("a/src/x.txt", "X")
        device.addFile("src/y.txt", "Y")
        open()
        device.refuseMoves = true

        move("a/src", "b")
        everythingIsSent()

        assertEquals(listOf("src"), device.childNames("a"))
        assertEquals("X", device.text("b/x.txt"))
    }

    @ParameterizedTest
    @EnumSource(Heard::class)
    fun `a file written and removed again in a folder that another takes the place of is not taken for the other's`(heard: Heard) {
        device.addDir("a")
        device.addFile("b/f.txt", "B")
        device.addFile("b/.git/HEAD", "ref")
        open()
        this.heard = heard

        write("a/f.txt", "NEW")
        remove("a/f.txt")
        move("b", "a")

        assertDeviceFollows("a/.git" to "/", "a/.git/HEAD" to "ref")
    }

    @ParameterizedTest
    @EnumSource(Heard::class)
    fun `a file saved in a folder that then makes room for another goes with its own`(heard: Heard) {
        device.addFile("a/f.txt", "A")
        device.addFile("a/.git/HEAD", "ref a")
        device.addFile("b/f.txt", "B")
        device.addFile("b/.git/HEAD", "ref b")
        open()
        this.heard = heard

        write("a/f.txt", "SAVED")
        move("a", "c")
        move("b", "a")

        assertDeviceFollows("c/.git" to "/", "c/.git/HEAD" to "ref a", "a/.git" to "/", "a/.git/HEAD" to "ref b")
    }

    @ParameterizedTest
    @EnumSource(Heard::class)
    fun `a folder made in one that then makes room for another takes nothing of the other's along`(heard: Heard) {
        device.addFile("a/f.txt", "A")
        device.addFile("a/.git/HEAD", "ref a")
        device.addFile("b/new/b.txt", "B")
        device.addFile("b/.git/HEAD", "ref b")
        open()
        this.heard = heard

        mkdir("a/new")
        write("a/new/a.txt", "NEW")
        move("a", "c")
        move("b", "a")

        assertDeviceFollows("c/.git" to "/", "c/.git/HEAD" to "ref a", "a/.git" to "/", "a/.git/HEAD" to "ref b")
    }

    @ParameterizedTest
    @EnumSource(Heard::class)
    fun `a folder made and removed again in one that another takes the place of is not taken for the other's`(heard: Heard) {
        device.addDir("a")
        device.addFile("b/new/b.txt", "B")
        device.addFile("b/.git/HEAD", "ref b")
        open()
        this.heard = heard

        mkdir("a/new")
        remove("a/new")
        move("b", "a")

        assertDeviceFollows("a/.git" to "/", "a/.git/HEAD" to "ref b")
    }

    @ParameterizedTest
    @EnumSource(Heard::class)
    fun `a folder put into one made since, which then makes room for another, goes there and with nothing of the other's`(heard: Heard) {
        device.addFile("src/x.txt", "X")
        device.addFile("src/.git/HEAD", "ref")
        device.addFile("a/f.txt", "A")
        device.addFile("b/new/b.txt", "B")
        open()
        this.heard = heard

        mkdir("a/new")
        move("src", "a/new/src")
        move("a", "c")
        move("b", "a")

        assertDeviceFollows("c/new/src/.git" to "/", "c/new/src/.git/HEAD" to "ref")
    }

    @ParameterizedTest
    @EnumSource(Heard::class)
    fun `a folder put into a new one that is then removed is gone from the device, whatever is made there since`(heard: Heard) {
        device.addFile("src/s/x.txt", "X")
        device.addFile("keep.txt", "K")
        open()
        this.heard = heard

        mkdir("tmp")
        move("src/s", "tmp/s")
        remove("tmp")
        mkdir("tmp")
        move("tmp", "t2")
        mkdir("tmp")

        assertDeviceFollows()
    }

    /** The second half of its first rename is handled once the window of the first is over, and it is elsewhere by then. */
    @Test
    fun `a folder that goes back through a name it had on its way is on the device once`() {
        device.addDir("a")
        device.addFile("e/x.txt", "X")
        device.addFile("e/.git/HEAD", "ref")
        open()

        move("e", "a/a")
        events.removeFirst()()
        heard = Heard.AND_HANDLED_LATER
        holdHandling()
        events.removeFirst()()
        clock.addAndGet(SafSyncEngine.RENAME_PAIR_WINDOW_MS * 2)
        move("a/a", "a/d")
        heard = Heard.AFTERWARDS
        beforeWatchOf = { dir ->
            if (dir.name == "d") {
                beforeWatchOf = {}
                move("a/d", "a/a")
                move("a/a", "a/e")
            }
        }
        handling.countDown()
        engine.dispatched()

        assertDeviceFollows("a/e/.git" to "/", "a/e/.git/HEAD" to "ref")
    }

    /** The watch of `src`, begun for the folder made there, is of the one that has taken the name by then. */
    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `a folder that takes a name just before the watch there begins is watched where it goes on to`(over: Boolean) {
        device.addFile("lib/z.txt", "Z")
        device.addFile("keep.txt", "K")
        open()

        mkdir("src")
        mkdir("tmp")
        if (over) asTheWatchBeginsOf("src", { move("lib", "src") })
        else asTheWatchBeginsOf("src", { move("src", "made") }, { move("lib", "src") })
        engine.dispatched()
        move("src", "tmp/old")

        assertDeviceFollows()
    }

    /**
     * The watches an open begins before it reads the device are of what has the names by then, too. Which of the two it
     * comes to first is up to the disk, so each takes the name of the other.
     */
    @ParameterizedTest
    @CsvSource("true, lib, src", "true, src, lib", "false, lib, src", "false, src, lib")
    fun `a folder that takes a name just before an open watches it there is watched once that is over`(
        outside: Boolean, from: String, to: String,
    ) {
        device.addDir(to)
        device.addFile("$from/z.txt", "Z")
        device.addFile("keep.txt", "K")
        open()
        val moving = File(if (outside) this.outside else mirror, from)
        if (outside) move(File(mirror, from), moving)
        everythingIsSent()
        heard = Heard.AS_IT_HAPPENS
        beforeWatchOf = { dir ->
            if (dir.name == to) {
                beforeWatchOf = {}
                move(moving, File(mirror, to))
            }
        }

        reopen()

        assertDeviceFollows()
    }

    @ParameterizedTest
    @EnumSource(Heard::class)
    fun `a folder that has left its name before its watch there begins is watched once it is back`(heard: Heard) {
        device.addFile("src/s/x.txt", "X")
        device.addFile("src/.git/HEAD", "ref")
        open()

        mkdir("tmp")
        move("src", "tmp/old")
        this.heard = heard
        asTheWatchBeginsOf("tmp", { move("tmp/old", "src") })
        move("src", "tmp/old")

        assertDeviceFollows("tmp/old/.git" to "/", "tmp/old/.git/HEAD" to "ref")
    }

    /**
     * The folder was out of the new one again as the watch of that one began, and was removed before its coming back
     * was handled, so nothing was at its name to be asked. It stayed watched in the new one, was told of as gone from
     * there once that one was renamed, and its removal was sent there: the device kept it at its own name, empty.
     */
    @ParameterizedTest
    @EnumSource(Heard::class)
    fun `a folder back from a new one before its watch there begins is removed where the device has it`(heard: Heard) {
        device.addFile("src/x.txt", "X")
        device.addFile("src/s/y.txt", "Y")
        device.addFile("lib/z.txt", "Z")
        open()

        mkdir("tmp")
        move("src", "tmp/old")
        this.heard = heard
        asTheWatchBeginsOf("tmp", { move("tmp/old", "src") })
        move("tmp", "t2")
        remove("src")

        assertDeviceFollows()
    }

    /**
     * A rename gives way where its folder is removed before it is sent, and the removal takes the folder at the name the
     * device still has it at. Another folder had been renamed to that name meanwhile, behind the rename that was to free
     * it. Sent ahead of the removal, it found the name taken, was made there from the copy, over the folder to be removed,
     * and stayed on the device under its old name too.
     */
    @ParameterizedTest
    @EnumSource(Heard::class)
    fun `a folder renamed to a name whose folder went on and was removed takes that name on the device`(heard: Heard) {
        device.addFile("c/f.txt", "F")
        device.addFile("d/g.txt", "G")
        device.addFile("a/x.txt", "X")
        open()
        this.heard = heard

        engine.session.holdTaking()
        move("c", "a/a")
        mkdir("a/n")
        move("d", "c")
        move(File(mirror, "a/a"), File(outside, "a"))
        move("a/n", "a/a")
        handling.countDown()
        hearAll()
        engine.dispatched()
        engine.session.releaseTaking()

        assertDeviceFollows()
    }

    @ParameterizedTest
    @EnumSource(Heard::class)
    fun `a folder renamed to a name whose folder went on and was replaced by another takes that name on the device`(
        heard: Heard,
    ) {
        device.addFile("c/f.txt", "F")
        device.addFile("d/g.txt", "G")
        device.addFile("e/h.txt", "H")
        device.addFile("a/x.txt", "X")
        open()
        this.heard = heard

        engine.session.holdTaking()
        move("c", "a/a")
        move("d", "c")
        deleteInExplorer("a/a")
        move("e", "a/a")
        handling.countDown()
        hearAll()
        engine.dispatched()
        engine.session.releaseTaking()

        assertDeviceFollows()
    }

    /**
     * Has `p`, with the folder `p/sub` of [files] in it, renamed to `q` or, if [back], moved out and back, and [meanwhile]
     * happen to that folder just before the watch of the one it is in begins again. If [made], `p` is a new one that
     * `sub` was put into, and nothing of that is sent before all is over.
     */
    private fun betweenItsWatches(made: Boolean, back: Boolean, vararg files: String, meanwhile: (String) -> Unit) {
        val at = if (made) "sub" else "p/sub"
        for (file in files) device.addFile("$at/$file", file)
        device.addFile("keep.txt", "K")
        open()
        fun handle(count: Int) {
            repeat(count) { events.removeFirst()() }
            engine.dispatched()
        }
        if (made) {
            engine.session.holdTaking()
            mkdir("p")
            handle(1)
            move("sub", "p/sub")
            handle(2)
        }
        if (back) {
            move(File(mirror, "p"), File(outside, "p"))
            move(File(outside, "p"), File(mirror, "p"))
        } else {
            move("p", "q")
        }
        handle(1)
        val now = if (back) "p" else "q"
        asTheWatchBeginsOf(now, { meanwhile("$now/sub") })
        engine.dispatched()
        engine.session.releaseTaking()
    }

    @ParameterizedTest
    @CsvSource("false, false", "false, true", "true, false", "true, true")
    fun `a folder removed from one whose watch is yet to begin again is gone from the device`(made: Boolean, back: Boolean) {
        betweenItsWatches(made, back, "x.txt") { remove(it) }

        assertDeviceFollows()
    }

    @ParameterizedTest
    @CsvSource("false, false", "false, true", "true, false", "true, true")
    fun `a folder moved out of one whose watch is yet to begin again takes its history along`(made: Boolean, back: Boolean) {
        betweenItsWatches(made, back, "x.txt", ".git/HEAD") { move(it, "lib") }

        assertDeviceFollows("lib/.git" to "/", "lib/.git/HEAD" to ".git/HEAD")
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `a folder moved out of one whose rename lands meanwhile takes its history along`(back: Boolean) {
        device.addFile("p/sub/x.txt", "X")
        device.addFile("p/sub/.git/HEAD", "ref")
        open()
        engine.session.holdTaking()
        if (back) {
            move(File(mirror, "p"), File(outside, "p"))
            move(File(outside, "p"), File(mirror, "p"))
        } else {
            move("p", "q")
        }
        hearAll()
        engine.dispatched()

        // The device answers for the name the folder went to, and then for the one it left.
        val asked = AtomicInteger()
        device.onListed = {
            if (Thread.currentThread().name == "saf-observer-dispatch" && asked.incrementAndGet() == if (back) 1 else 2) {
                engine.session.releaseTaking()
                assertTrue(awaitTrue { engine.session.underway().isEmpty() }, "the rename never landed")
            }
        }
        move(if (back) "p/sub" else "q/sub", "lib")
        hearAll()
        engine.dispatched()
        device.onListed = null
        engine.session.releaseTaking()

        assertDeviceFollows("lib/.git" to "/", "lib/.git/HEAD" to "ref")
    }

    /** What a folder no longer holds is looked for once its rename has landed, with this departure heard and not yet handled. */
    @Test
    fun `a folder moved out of one just as its rename lands takes its history along`() {
        device.addFile("p/sub/x.txt", "X")
        device.addFile("p/sub/.git/HEAD", "ref")
        open()
        engine.session.holdTaking()
        move("p", "q")
        hearAll()
        engine.dispatched()

        device.onRename = {
            device.onRename = null
            heard = Heard.AND_HANDLED_LATER
            move("q/sub", "lib")
        }
        engine.session.releaseTaking()
        assertTrue(awaitTrue { engine.session.underway().isEmpty() }, "the rename never landed")

        assertDeviceFollows("lib/.git" to "/", "lib/.git/HEAD" to "ref")
    }

    /** What a folder holds that the record does not name is sent once its rename has landed, with another there by then. */
    @Test
    fun `a folder that takes the name of one just as the rename to it lands leaves nothing in that one`() {
        device.addFile("a/x.txt", "X")
        device.addFile("b/y.txt", "Y")
        open()
        engine.session.holdTaking()
        move("a", "t")
        hearAll()
        engine.dispatched()

        device.onRename = {
            device.onRename = null
            heard = Heard.AND_HANDLED_LATER
            move("t", "c")
            move("b", "t")
        }
        engine.session.releaseTaking()
        assertTrue(awaitTrue { engine.session.underway().isEmpty() }, "the rename never landed")

        assertDeviceFollows()
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `a folder at the name of one gone before it could be watched keeps its history as the one it is in is renamed`(removed: Boolean) {
        device.addFile("k/k.txt", "K")
        device.addFile("lib/z.txt", "Z")
        device.addFile("lib/.git/HEAD", "ref")
        device.addFile("d/y.txt", "Y")
        open()

        move("k", "d/x")
        if (removed) remove("d/x") else move("d/x", "k2")
        move("lib", "d/x")
        hearAll()
        engine.dispatched()
        move("d", "e")

        assertDeviceFollows("e/x/.git" to "/", "e/x/.git/HEAD" to "ref")
    }

    @Test
    fun `a folder removed from one that is out of the folder for a while is gone from the device`() {
        device.addFile("p/sub/x.txt", "X")
        device.addFile("p/y.txt", "Y")
        open()

        move(File(mirror, "p"), File(outside, "p"))
        events.removeFirst()()
        engine.dispatched()
        File(outside, "p/sub").deleteRecursively()
        move(File(outside, "p"), File(mirror, "p"))

        assertDeviceFollows()
    }

    /** The folder it is in was gone from its new name before it could be asked there, so nothing heard names it since. */
    @ParameterizedTest
    @EnumSource(Heard::class)
    fun `a folder renamed in one that moves on with the folder it went into takes its history along`(heard: Heard) {
        device.addFile("a/g.txt", "G")
        device.addFile("a/b/f.txt", "F")
        device.addFile("a/b/.git/HEAD", "ref")
        device.addFile("c/h.txt", "H")
        open()
        this.heard = heard

        move("a", "c/t")
        move("c", "a")
        move("a/t/b", "a/t/c")
        move("a/t", "c")

        assertDeviceFollows("c/c/.git" to "/", "c/c/.git/HEAD" to "ref")
    }

    @ParameterizedTest
    @EnumSource(Heard::class)
    fun `a folder moved into another of the one it went with takes its history along`(heard: Heard) {
        device.addFile("a/g.txt", "G")
        device.addFile("a/b/f.txt", "F")
        device.addFile("c/h.txt", "H")
        device.addFile("c/.git/HEAD", "ref")
        open()
        this.heard = heard

        move("a", "t")
        move("c", "t/c")
        move("t/c", "t/b/c")
        move("t", "b")

        assertDeviceFollows("b/b/c/.git" to "/", "b/b/c/.git/HEAD" to "ref")
    }

    /** `out` and `in` move a folder to a place outside the mirror and back. */
    @ParameterizedTest
    @MethodSource("com.vscodroid.storage.SafReplacedFolderTest#quickMoves")
    fun `what only the device holds of a folder goes where quick moves take the folder`(steps: String, heard: Heard) {
        val folders = mapOf("a" to "g.txt", "a/b" to "f.txt", "c" to "h.txt")
        for ((folder, file) in folders) {
            device.addFile("$folder/$file", file)
            device.addFile("$folder/.git/HEAD", folder)
        }
        open()
        this.heard = heard

        for (step in steps.split("; ")) {
            val (what, from) = step.split(' ')
            when (what) {
                "mkdir" -> mkdir(from)
                "out" -> move(File(mirror, from), File(outside, "x"))
                "in" -> move(File(outside, "x"), File(mirror, from))
                else -> move(from, step.substringAfterLast(' '))
            }
        }

        val unread = folders.flatMap { (folder, file) ->
            val now = mirror.walkTopDown().single { it.name == file }.parentFile.toRelativeString(mirror)
            listOf("$now/.git" to "/", "$now/.git/HEAD" to folder)
        }
        assertDeviceFollows(*unread.toTypedArray())
    }

    /** The watch takes it for the one it was in, the last it heard leave, which nothing tells has gone into the new one. */
    @ParameterizedTest
    @EnumSource(Heard::class)
    fun `a folder that leaves one just moved back into a new one takes its history along`(heard: Heard) {
        device.addFile("a/b/f.txt", "F")
        device.addFile("a/b/.git/HEAD", "ref")
        device.addDir("c")
        open()
        this.heard = Heard.AS_IT_HAPPENS

        move(File(mirror, "a"), File(outside, "a"))
        this.heard = heard
        mkdir("t")
        move(File(outside, "a"), File(mirror, "t/t"))
        move("t/t/b", "c/t")

        assertDeviceFollows("c/t/.git" to "/", "c/t/.git/HEAD" to "ref")
    }

    /** Nothing hears it made: the watch of the folder it is in is yet to begin. */
    @ParameterizedTest
    @EnumSource(Heard::class)
    fun `what is made at the name of a folder that left one just moved back in is sent`(heard: Heard) {
        device.addFile("a/b/f.txt", "F")
        device.addFile("a/b/.git/HEAD", "ref")
        device.addDir("c")
        open()
        this.heard = Heard.AS_IT_HAPPENS

        move(File(mirror, "a"), File(outside, "a"))
        this.heard = Heard.AFTERWARDS
        move(File(outside, "a"), File(mirror, "c/t"))
        this.heard = heard
        asTheWatchBeginsOf("t", { move("c/t/b", "b") }, { mkdir("c/t/b") }, { write("c/t/b/n.txt", "N") })

        assertDeviceFollows("b/.git" to "/", "b/.git/HEAD" to "ref")
    }

    /** It is told to leave the first under one name of that one, and missed in it under another. */
    @ParameterizedTest
    @EnumSource(Heard::class)
    fun `a folder that went back into the one it left, itself back at its name, is on the device once`(heard: Heard) {
        device.addFile("a/g.txt", "G")
        device.addFile("a/b/f.txt", "F")
        device.addFile("a/b/.git/HEAD", "ref")
        device.addFile("c/h.txt", "H")
        open()
        this.heard = heard

        move("a", "c/b")
        move("c/b/b", "t")
        move("c/b", "a")
        move("t", "a/c")

        assertDeviceFollows("a/c/.git" to "/", "a/c/.git/HEAD" to "ref")
    }

    @ParameterizedTest
    @EnumSource(Heard::class)
    fun `a folder renamed in one that comes back to its name with the folder it is in is not told of as kept`(heard: Heard) {
        device.addFile("a/g.txt", "G")
        device.addFile("a/b/f.txt", "F")
        device.addFile("a/b/.git/HEAD", "ref")
        device.addFile("c/h.txt", "H")
        open()
        this.heard = heard

        move("a", "c/b")
        move("c", "a")
        move("a/b/b", "a/b/c")
        move("a", "c")

        assertDeviceFollows("c/b/c/.git" to "/", "c/b/c/.git/HEAD" to "ref")
    }

    private fun movedOutOfOneInAFolderJustMade(to: String, heard: Heard) {
        device.addFile("a/g.txt", "G")
        device.addFile("a/b/f.txt", "F")
        device.addFile("a/b/.git/HEAD", "ref")
        open()

        mkdir("t")
        this.heard = heard
        asTheWatchBeginsOf("t", { move("a", "t/x") }, { move("t/x/b", to) })

        assertDeviceFollows("$to/.git" to "/", "$to/.git/HEAD" to "ref")
    }

    @ParameterizedTest
    @EnumSource(Heard::class)
    fun `a folder renamed in one that went into a folder just made takes its history along`(heard: Heard) {
        movedOutOfOneInAFolderJustMade("t/x/c", heard)
    }

    @ParameterizedTest
    @EnumSource(Heard::class)
    fun `a folder moved out of one that went into a folder just made takes its history along`(heard: Heard) {
        movedOutOfOneInAFolderJustMade("b", heard)
    }

    @ParameterizedTest
    @EnumSource(Heard::class)
    fun `a folder moved out of one that went into a folder just made and into that folder takes its history along`(heard: Heard) {
        movedOutOfOneInAFolderJustMade("t/b", heard)
    }

    @ParameterizedTest
    @EnumSource(Heard::class)
    fun `a folder removed while it had the name of one that is back there is gone from the device`(heard: Heard) {
        device.addFile("a/x.txt", "X")
        device.addFile("b/z.txt", "Z")
        open()

        mkdir("tmp")
        move("a", "tmp/a")
        this.heard = heard
        asTheWatchBeginsOf("tmp", { move("b", "tmp/b") }, { move("tmp/b", "a") })
        remove("a")
        move("tmp/a", "a")

        assertDeviceFollows()
    }

    @ParameterizedTest
    @EnumSource(Heard::class)
    fun `a folder made at the name of one that is back there is on the device where it was moved to`(heard: Heard) {
        device.addFile("a/x.txt", "X")
        device.addFile("a/.git/HEAD", "ref")
        open()
        this.heard = heard

        move(File(mirror, "a"), File(outside, "a"))
        mkdir("a")
        write("a/new.txt", "NEW")
        move("a", "b")
        move(File(outside, "a"), File(mirror, "a"))
        everythingIsSent()
        // It was gone for good as far as the watcher could tell, and kept for what was never read of it.
        assertEquals(if (heard == Heard.AS_IT_HAPPENS) listOf("kept a") else emptyList(), told)
        told.clear()

        assertDeviceFollows("a/.git" to "/", "a/.git/HEAD" to "ref")
    }

    @ParameterizedTest
    @EnumSource(Heard::class)
    fun `a folder made at the name of one the device kept, which was back there and is gone, is its own`(heard: Heard) {
        device.addFile("a/x.txt", "X")
        device.addFile("a/changed.txt", "AS READ")
        open()
        this.heard = heard

        device.editElsewhere("a/changed.txt", "CHANGED ELSEWHERE")
        deleteInExplorer("a")
        everythingIsSent()
        assertEquals(listOf("kept a"), told, "setup: the device did not keep the folder")
        told.clear()
        move(File(outside, "0"), File(mirror, "a"))
        everythingIsSent()
        deleteInExplorer("a")
        everythingIsSent()
        assertEquals(emptyMap<String, String>(), onDevice(), "setup: the device kept the folder again")
        mkdir("a")
        write("a/new.txt", "NEW")
        everythingIsSent()
        move("a", "b")

        assertDeviceFollows()
    }

    /** `rmdir path`, of a folder whose number the next one made can have ([mkdirWithNumberOfTheLast]). */
    private fun rmdir(path: String) {
        val dir = File(mirror, path)
        Files.move(dir.toPath(), File(outside, "${outside.list()!!.size}").toPath())
        tell(watchOf(dir.parentFile), FileObserver.DELETE or SafSyncEngine.IN_ISDIR, dir.name)
        happened()
    }

    /** A folder made at [path] with the number of the one that was moved out of the mirror and is gone, which holds [files]. */
    private fun mkdirWithNumberOfTheLast(path: String, vararg files: String) {
        val gone = File(outside, "${outside.list()!!.size - 1}")
        gone.listFiles()!!.filter { it.name !in files }.forEach { assertTrue(it.deleteRecursively()) }
        tags.forget(gone)
        val dir = File(mirror, path)
        Files.move(gone.toPath(), dir.toPath())
        watches.remove(SafSyncEngine.directoryKeyOf(dir)!!)
        tell(watchOf(dir.parentFile), FileObserver.CREATE or SafSyncEngine.IN_ISDIR, dir.name)
        happened()
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `a file moved over one of its time and length is sent though what was told of it was lost`(folderMoved: Boolean) {
        device.addFile("a/f.txt", "1")
        device.addFile("b/f.txt", "2")
        open()

        move("a/f.txt", "b/f.txt")
        if (folderMoved) move("b", "c")
        events.clear()
        engine.onEventsLost()

        assertDeviceFollows()
    }

    @Test
    fun `a folder made with the number of a removed one is watched though what was told of the two was lost`() {
        device.addFile("a/x.txt", "X")
        device.addFile("a/sub/y.txt", "Y")
        open()

        deleteInExplorer("a")
        mkdirWithNumberOfTheLast("a", "x.txt")
        events.clear()
        engine.onEventsLost()

        assertDeviceFollows()
    }

    @ParameterizedTest
    @EnumSource(Heard::class)
    fun `a folder made with the number of a deleted one, and copies of its files, takes nothing else of it over`(heard: Heard) {
        device.addFile("a/x.txt", "X")
        device.addFile("a/gone.txt", "GONE")
        open()
        this.heard = heard

        deleteInExplorer("a")
        mkdir("a")
        mkdir("t")
        mkdirWithNumberOfTheLast("t/b", "x.txt")

        assertDeviceFollows()
    }

    @ParameterizedTest
    @EnumSource(Heard::class)
    fun `a folder renamed from the name of one that is back there takes its own history along`(heard: Heard) {
        for (name in listOf("a", "b")) {
            device.addFile("$name/$name.txt", name)
            device.addFile("$name/.git/HEAD", "ref $name")
        }
        open()

        mkdir("tmp")
        move("a", "tmp/a")
        this.heard = heard
        asTheWatchBeginsOf("tmp", { move("b", "tmp/b") }, { move("tmp/b", "a") })
        move("a", "c")
        move("tmp/a", "a")

        assertDeviceFollows("a/.git" to "/", "a/.git/HEAD" to "ref a", "c/.git" to "/", "c/.git/HEAD" to "ref b")
    }

    @Test
    fun `a folder moved over an empty one as the watch of the one it is in begins takes its history there`() {
        device.addFile("a/x.txt", "X")
        device.addFile("a/.git/HEAD", "ref")
        open()

        mkdir("tmp")
        mkdir("tmp/a")
        heard = Heard.AS_IT_HAPPENS
        asTheWatchBeginsOf("tmp", { move("a", "tmp/a") })

        assertDeviceFollows("tmp/a/.git" to "/", "tmp/a/.git/HEAD" to "ref")
    }

    @Test
    fun `folders put into a new one, the second out of which came the first, are gone with it`() {
        device.addFile("a/x.txt", "X")
        device.addFile("a/s/y.txt", "Y")
        device.addFile("keep.txt", "K")
        open()

        mkdir("tmp")
        move("a/s", "tmp/s")
        heard = Heard.AND_HANDLED_LATER
        asTheWatchBeginsOf("s", { move("a", "tmp/a") }, { move("tmp", "b") })
        heard = Heard.AFTERWARDS
        beforeWatchOf = { dir ->
            if (dir.name == "b") {
                beforeWatchOf = {}
                remove("b")
            }
        }
        everythingIsSent()

        assertDeviceFollows()
    }

    @ParameterizedTest
    @EnumSource(Heard::class)
    fun `a folder deleted and one moved out of a folder just renamed are so on the device`(heard: Heard) {
        device.addFile("a/x/x.txt", "X")
        device.addFile("a/y/y.txt", "Y")
        device.addFile("a/y/.git/HEAD", "ref")
        device.addFile("a/keep.txt", "K")
        open()
        this.heard = heard

        move("a", "b")
        deleteInExplorer("b/x")
        move("b/y", "y")

        assertDeviceFollows("y/.git" to "/", "y/.git/HEAD" to "ref")
    }

    @Test
    fun `a folder made as the watch of the one it is in begins has its files on the device`() {
        device.addFile("keep.txt", "K")
        open()
        heard = Heard.AS_IT_HAPPENS
        beforeWatchOf = { dir ->
            if (dir.name == "d") {
                beforeWatchOf = {}
                assertTrue(File(dir, "e/deep").mkdirs())
            }
        }

        mkdir("d")
        assertTrue(awaitTrue { engine.session.underway().isEmpty() })
        write("d/e/a.txt", "A")
        write("d/e/deep/b.txt", "B")

        assertDeviceFollows()
    }

    @ParameterizedTest
    @EnumSource(Heard::class)
    fun `a folder back at its name once another made there is deleted in the Explorer is on the device once`(heard: Heard) {
        device.addFile("a/x.txt", "X")
        device.addFile("a/sub/y.txt", "Y")
        device.addFile("a/.git/HEAD", "ref")
        open()
        this.heard = heard

        move("a", "b")
        mkdir("a")
        deleteInExplorer("a")
        move("b", "a")

        assertDeviceFollows("a/.git" to "/", "a/.git/HEAD" to "ref")
    }

    @ParameterizedTest
    @EnumSource(Heard::class)
    fun `a file written in a folder at the name of a removed one that held such a file is on the device`(heard: Heard) {
        device.addFile("src/x.txt", "X")
        device.addFile("lib/z.txt", "Z")
        open()
        this.heard = heard

        write("src/new.txt", "NEW")
        mkdir("tmp")
        move("src", "tmp/old")
        move("lib", "src")
        write("src/new.txt", "NEWER")
        remove("tmp")

        assertDeviceFollows()
    }

    @ParameterizedTest
    @ValueSource(strings = ["refused", "stored under another name", "stored under a name it does not give"])
    fun `a folder whose new place the device was to make goes from it with that place`(tmp: String) {
        device.addFile("src/x.txt", "X")
        device.addFile("keep.txt", "K")
        open()
        when (tmp) {
            "refused" -> device.refusedCreates = setOf("tmp")
            "stored under another name" -> device.storedNames = mapOf("tmp" to "tmp_")
            else -> device.unnamed = setOf("tmp")
        }
        heard = Heard.AS_IT_HAPPENS
        engine.session.holdTaking()

        mkdir("tmp")
        move("src", "tmp/app")
        remove("tmp")
        engine.session.releaseTaking()
        everythingIsSent()

        assertEquals(setOf("keep.txt"), onDevice().keys)
        reopen()
        assertEquals(setOf("keep.txt"), onDevice().keys)
        assertEquals(setOf("keep.txt"), treeOf(mirror).keys)
        assertEquals(emptyList<String>(), told)
    }

    @ParameterizedTest
    @EnumSource(Heard::class)
    fun `a folder taken into a new one out of one that is then removed takes its history there`(heard: Heard) {
        device.addFile("a/b/x.txt", "X")
        device.addFile("a/b/.git/HEAD", "ref")
        device.addFile("a/old.txt", "OLD")
        open()
        this.heard = heard

        mkdir("t")
        move("a/b", "t/b")
        remove("a")
        move("t", "y")

        assertDeviceFollows("y/b/.git" to "/", "y/b/.git/HEAD" to "ref")
    }

    @ParameterizedTest
    @EnumSource(Heard::class)
    fun `a folder moved into one that then goes into a new one takes its history there`(heard: Heard) {
        device.addFile("lib/y.txt", "Y")
        device.addFile("lib/.git/HEAD", "ref")
        device.addFile("src/x.txt", "X")
        open()
        this.heard = heard

        mkdir("tmp")
        move("lib", "src/lib")
        move("src", "tmp/app")

        assertDeviceFollows("tmp/app/lib/.git" to "/", "tmp/app/lib/.git/HEAD" to "ref")
    }

    @ParameterizedTest
    @EnumSource(Heard::class)
    fun `a folder moved out of one that was renamed and is back is on the device once`(heard: Heard) {
        device.addFile("a/g.txt", "G")
        device.addFile("a/b/f.txt", "F")
        device.addFile("a/b/.git/HEAD", "ref")
        open()
        this.heard = heard

        move("a", "t")
        move("t", "a")
        move("a/b", "b")

        assertDeviceFollows("b/.git" to "/", "b/.git/HEAD" to "ref")
    }

    @ParameterizedTest
    @EnumSource(Heard::class)
    fun `a folder moved out of one that took the name of one just made and removed is on the device once`(heard: Heard) {
        device.addFile("a/g.txt", "G")
        device.addFile("a/b/f.txt", "F")
        device.addFile("a/b/.git/HEAD", "ref")
        open()
        this.heard = heard

        move("a", "t")
        mkdir("c")
        remove("c")
        move("t", "c")
        move("c/b", "b")

        assertDeviceFollows("b/.git" to "/", "b/.git/HEAD" to "ref")
    }

    @ParameterizedTest
    @EnumSource(Heard::class)
    fun `a folder renamed by way of an empty one the device will not delete is there after the next open`(heard: Heard) {
        device.addFile("src/x.txt", "X")
        device.addDir("empty")
        open()
        this.heard = heard
        device.refuseDeletes = true

        move("src", "empty")
        move("empty", "new")
        everythingIsSent()
        device.refuseDeletes = false
        reopen()

        assertEquals(sortedMapOf("new" to "/", "new/x.txt" to "X"), treeOf(mirror))
        assertEquals(treeOf(mirror), onDevice())
    }

    @ParameterizedTest
    @EnumSource(Heard::class)
    fun `a folder that takes the place of one deleted in it by way of another is on the device once`(heard: Heard) {
        device.addFile("b/c/f.txt", "F")
        device.addFile("b/g.txt", "G")
        device.addFile("a/h.txt", "H")
        open()
        this.heard = heard

        deleteInExplorer("b/c")
        move("b", "a/c")
        move("a", "b")

        assertDeviceFollows()
    }

    @ParameterizedTest
    @EnumSource(Heard::class)
    fun `a folder moved into a new one that goes into one renamed before keeps its history`(heard: Heard) {
        device.addFile("a/f.txt", "F")
        device.addFile("lib/g.txt", "G")
        device.addFile("lib/.git/HEAD", "ref")
        open()
        this.heard = heard

        move("a", "b")
        mkdir("new")
        move("lib", "new/lib")
        move("new", "b/new")

        assertDeviceFollows("b/new/lib/.git" to "/", "b/new/lib/.git/HEAD" to "ref")
    }

    @ParameterizedTest
    @EnumSource(Heard::class)
    fun `a file saved in a folder made in one renamed just before raises no notice`(heard: Heard) {
        device.addFile("a/f.txt", "F")
        open()
        this.heard = heard

        move("a", "b")
        mkdir("b/new")
        write("b/new/g.txt", "G")

        assertDeviceFollows()
    }

    @ParameterizedTest
    @EnumSource(Heard::class)
    fun `a folder back in one that then goes into a new one keeps its history`(heard: Heard) {
        device.addFile("src/lib/f.txt", "F")
        device.addFile("src/lib/.git/HEAD", "ref")
        open()
        this.heard = heard

        move(File(mirror, "src/lib"), File(outside, "lib"))
        mkdir("new")
        move(File(outside, "lib"), File(mirror, "src/old"))
        move("src", "new/src")

        assertDeviceFollows("new/src/old/.git" to "/", "new/src/old/.git/HEAD" to "ref")
    }

    @ParameterizedTest
    @EnumSource(Heard::class)
    fun `a folder renamed twice and put into one made at its second name keeps its history`(heard: Heard) {
        device.addFile("lib/f.txt", "F")
        device.addFile("lib/.git/HEAD", "ref")
        open()
        this.heard = heard

        move("lib", "a")
        move("a", "b")
        mkdir("a")
        move("b", "a/lib")

        assertDeviceFollows("a/lib/.git" to "/", "a/lib/.git/HEAD" to "ref")
    }

    @ParameterizedTest
    @EnumSource(Heard::class)
    fun `folders renamed to one name and removed there one after the other are gone from the device`(heard: Heard) {
        device.addFile("src/f.txt", "F")
        device.addFile("lib/g.txt", "G")
        open()
        this.heard = heard

        for (name in listOf("src", "lib")) {
            move(name, "old")
            rmdir("old")
        }

        assertDeviceFollows()
    }

    @ParameterizedTest
    @EnumSource(Heard::class)
    fun `a folder removed at the name of one made and removed before raises no notice`(heard: Heard) {
        device.addDir("lib")
        open()
        this.heard = heard

        mkdir("tmp")
        deleteInExplorer("tmp")
        move("lib", "tmp")
        deleteInExplorer("tmp")

        assertDeviceFollows()
    }

    @ParameterizedTest
    @EnumSource(Heard::class)
    fun `folders put into one that is renamed and gone from it before are not looked for in it`(heard: Heard) {
        device.addFile("old/g.txt", "G")
        device.addFile("lib/f.txt", "F")
        device.addFile("src/k.txt", "K")
        device.addFile("doc/i.txt", "I")
        device.addFile("doc/.git/HEAD", "ref")
        open()
        this.heard = heard

        move("old", "tmp")
        move("src", "lib/src")
        remove("lib/src")
        move("doc", "lib/doc")
        move("lib/doc", "app")
        remove("tmp")
        move("lib", "tmp")

        assertDeviceFollows("app/.git" to "/", "app/.git/HEAD" to "ref")
    }

    @ParameterizedTest
    @EnumSource(Heard::class)
    fun `a folder moved out of one renamed next and removed is gone from the device`(heard: Heard) {
        device.addFile("src/lib/f.txt", "F")
        device.addFile("new/g.txt", "G")
        open()
        this.heard = heard

        move("src/lib", "tmp")
        move("src", "old")
        remove("tmp")
        move("new", "tmp")

        assertDeviceFollows()
    }

    @Test
    fun `a folder that takes the name of one removed while a file of it is being sent keeps its history`() {
        device.addDir("dist")
        device.addFile("new/app.js", "NEW")
        device.addFile("new/.git/HEAD", "ref")
        open()

        engine.session.holdTaking()
        heard = Heard.AS_IT_HAPPENS
        write("dist/app.js", "OLD")
        heard = Heard.AFTERWARDS
        remove("dist")
        move("new", "dist")
        val over = hearTheRestAsTheDeviceGets("app.js")
        engine.session.releaseTaking()
        assertTrue(over.await(20, TimeUnit.SECONDS), "the file was never sent")

        assertDeviceFollows("dist/.git" to "/", "dist/.git/HEAD" to "ref")
    }

    @ParameterizedTest
    @EnumSource(Heard::class)
    fun `a folder put into one whose name another takes with a folder of the same name in it keeps its history`(heard: Heard) {
        for (name in listOf("lib", "src/lib", "doc")) {
            device.addFile("$name/f.txt", name)
            device.addFile("$name/.git/HEAD", name)
        }
        open()
        this.heard = heard

        move("doc", "lib/doc")
        move("lib", "src/lib/doc")
        move("src/lib", "lib")

        assertDeviceFollows(
            "lib/.git" to "/", "lib/.git/HEAD" to "src/lib", "lib/doc/.git" to "/", "lib/doc/.git/HEAD" to "lib",
            "lib/doc/doc/.git" to "/", "lib/doc/doc/.git/HEAD" to "doc",
        )
    }

    @ParameterizedTest
    @EnumSource(Heard::class)
    fun `a folder put into one made at its name, where one in it was deleted before, is on the device once`(heard: Heard) {
        device.addFile("lib/lib/f.txt", "F")
        device.addFile("lib/g.txt", "G")
        device.addDir("src")
        open()
        this.heard = heard

        deleteInExplorer("lib/lib")
        move("lib", "src/lib")
        mkdir("lib")
        move("src/lib", "lib/lib")

        assertDeviceFollows()
    }

    @ParameterizedTest
    @EnumSource(Heard::class)
    fun `an empty folder replaced where it was moved to is gone from where it was`(heard: Heard) {
        device.addDir("src/lib")
        device.addDir("dst")
        open()
        this.heard = heard

        move("src/lib", "dst/tmp")
        mkdir("new")
        move("new", "dst/tmp")
        deleteInExplorer("dst")

        assertDeviceFollows()
    }

    @ParameterizedTest
    @EnumSource(Heard::class)
    fun `a folder back at its name with the one made there meanwhile in it is on the device once`(heard: Heard) {
        for (parent in listOf("app", "old")) {
            device.addFile("$parent/src/f.txt", parent)
            device.addFile("$parent/src/.git/HEAD", parent)
        }
        open()
        this.heard = heard

        move("old", "pkg")
        for (parent in listOf("app", "pkg")) {
            move("$parent/src", "$parent/lib")
            mkdir("$parent/src")
            move("$parent/src", "$parent/lib/new")
            move("$parent/lib", "$parent/src")
        }

        assertDeviceFollows(
            "app/src/.git" to "/", "app/src/.git/HEAD" to "app", "pkg/src/.git" to "/", "pkg/src/.git/HEAD" to "old",
        )
    }

    @ParameterizedTest
    @EnumSource(Heard::class)
    fun `a folder that takes the name one from it was deleted under keeps its history`(heard: Heard) {
        for (parent in listOf("app", "old")) {
            device.addFile("$parent/src/sub/f.txt", "F")
            device.addFile("$parent/src/g.txt", "G")
            device.addFile("$parent/src/.git/HEAD", parent)
        }
        open()
        this.heard = heard

        move("old", "pkg")
        for (parent in listOf("app", "pkg")) {
            move("$parent/src/sub", "$parent/lib")
            deleteInExplorer("$parent/lib")
            move("$parent/src", "$parent/lib")
            write("$parent/lib/new.txt", "N")
        }

        assertDeviceFollows(
            "app/lib/.git" to "/", "app/lib/.git/HEAD" to "app", "pkg/lib/.git" to "/", "pkg/lib/.git/HEAD" to "old",
        )
    }

    @Test
    fun `a folder found at its new name and gone from it before it is heard of there keeps its history`() {
        device.addFile("old/src/f.txt", "F")
        device.addFile("old/src/.git/HEAD", "ref")
        open()
        heard = Heard.AFTERWARDS_ONE_BY_ONE

        move("old", "tmp")
        move("tmp/src", "tmp/new")
        repeat(2) { events.removeFirst()() }
        engine.dispatched()
        move("tmp/new", "src")

        assertDeviceFollows("src/.git" to "/", "src/.git/HEAD" to "ref")
    }

    @Test
    fun `a folder that goes on from a name no watch told of keeps its history`() {
        device.addFile("old/src/f.txt", "F")
        device.addFile("old/src/.git/HEAD", "ref")
        open()

        move("old", "tmp")
        events.removeFirst()()
        engine.dispatched()
        // The folder it is in has no watch from its departure until its arrival is handled.
        move("tmp/src", "tmp/new")
        heard = Heard.AS_IT_HAPPENS
        asTheWatchBeginsOf("new", { move("tmp/new", "src") })

        assertDeviceFollows("src/.git" to "/", "src/.git/HEAD" to "ref")
    }

    /** The folder it was in had no watch as it left, and had moved on by when the watcher came to its new name. */
    @Test
    fun `a folder taken out of one that has moved on since keeps its history`() {
        device.addFile("lib/sub/f.txt", "F")
        device.addFile("lib/sub/.git/HEAD", "ref")
        device.addDir("b")
        open()

        move("lib", "b/a")
        events.removeFirst()()
        engine.dispatched()
        move("b/a/sub", "lib")
        move("b/a", "lib/b")

        assertDeviceFollows("lib/.git" to "/", "lib/.git/HEAD" to "ref")
    }

    @Test
    fun `a folder in one that is taken along as its watch begins raises no notice`() {
        device.addFile("src/g.txt", "G")
        device.addFile("lib/sub/f.txt", "F")
        open()

        move("lib", "src/lib")
        events.removeFirst()()
        engine.dispatched()
        asTheWatchBeginsOf("lib", { mkdir("lib") }, { move("src", "lib/src") })

        assertDeviceFollows()
    }

    @Test
    fun `a folder whose window ends while the device is asked for its new name keeps its history`() {
        device.addFile("a/f.txt", "F")
        device.addFile("a/.git/HEAD", "ref")
        device.addDir("b")
        open()

        move("a", "b/c")
        events.removeFirst()()
        engine.dispatched()
        var ended = false
        device.onListed = {
            device.onListed = null
            clock.addAndGet(SafSyncEngine.RENAME_PAIR_WINDOW_MS * 2)
            ended = awaitTrue { synchronized(engine.vanishedLock) { engine.movedDepartures.isNotEmpty() } }
        }
        hearAll()
        engine.dispatched()
        assertTrue(ended, "setup: the departure was not taken up meanwhile")

        assertDeviceFollows("b/c/.git" to "/", "b/c/.git/HEAD" to "ref")
    }

    /** The watch hears the halves of the first rename more than a window apart, by when the folder has moved on. */
    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `a file removed from a folder whose first rename is heard late is removed from the device`(handledAtOnce: Boolean) {
        device.addFile("a/f.txt", "F")
        device.addFile("a/g.txt", "G")
        open()
        val late = CountDownLatch(if (handledAtOnce) 0 else 1)
        engine.session.dispatchObserverEvent(engine.observerQueueCapacity) { late.await(20, TimeUnit.SECONDS) }

        move("a", "c")
        events.removeFirst()()
        if (handledAtOnce) engine.dispatched()
        clock.addAndGet(SafSyncEngine.RENAME_PAIR_WINDOW_MS * 2)
        late.countDown()
        move("c", "b")
        remove("b/f.txt")

        assertDeviceFollows()
    }

    /** The watcher stalls, at `...`, for longer than a window between the halves of a rename, and handles what it heard late. */
    @ParameterizedTest
    @ValueSource(
        strings = [
            "mv a c; hear 1; handle; mv c a; ...; hear 2; handle; mv a c",
            "mv b a/a; hear 1; handle; mv a/a b; ...; hear 2; handle; mv b a/a",
            "mv b a/b; hear 1; handle; mv a/b a/a; ...; hear 2; mv a/a a/b",
            "mv a c; mv c b/a; mv b c; hear 1; ...",
            "mv a c; mv b c/a; mv c a; hear 1; ...",
            "mv a b/a; hear 1; mv b c; ...; handle; hear 1; handle; mv c/a a; hear 4",
        ],
    )
    fun `folders renamed on while the watcher stalls within a rename keep their names and history`(steps: String) {
        val folders = listOf("a", "b")
        for (folder in folders) {
            device.addFile("$folder/$folder.txt", folder)
            device.addFile("$folder/.git/HEAD", folder)
        }
        open()
        handlingWaits()

        for (step in steps.split("; ")) {
            val words = step.split(' ')
            when (words[0]) {
                "hear" -> repeat(words[1].toInt()) { events.removeFirst()() }
                "handle" -> {
                    handling.countDown()
                    engine.dispatched()
                    handlingWaits()
                }
                "..." -> clock.addAndGet(SafSyncEngine.RENAME_PAIR_WINDOW_MS * 2)
                else -> move(words[1], words[2])
            }
        }

        val unread = folders.flatMap { folder ->
            val now = mirror.walkTopDown().single { it.name == "$folder.txt" }.parentFile.toRelativeString(mirror)
            listOf("$now/.git" to "/", "$now/.git/HEAD" to folder)
        }
        assertDeviceFollows(*unread.toTypedArray())
    }

    /**
     * Handled after its window closed, a rename's arrival is proved by what the folder holds and carries. The folder is
     * renamed on in the moment that takes, and the watch hears it go.
     */
    @Test
    fun `a folder renamed on while its late arrival is judged keeps its history`() {
        device.addFile("a/.git/HEAD", "a")
        device.addFile("b/b.txt", "b")
        device.addFile("b/.git/HEAD", "b")
        open()
        handlingWaits()

        move("a", "c")
        events.removeFirst()()
        move("b", "c/a")
        handling.countDown()
        engine.dispatched()
        handlingWaits()
        hearAll()
        clock.addAndGet(SafSyncEngine.RENAME_PAIR_WINDOW_MS * 2)
        val judged = AtomicInteger()
        engine.folderTags = object : FolderTags by tags {
            override fun read(dir: File): String {
                if (dir.name == "c" && judged.getAndIncrement() == 0) {
                    move("c", "b")
                    hearAll()
                }
                return tags.read(dir)
            }
        }
        handling.countDown()
        engine.dispatched()

        assertTrue(File(mirror, "b/a").isDirectory, "the arrival was never judged by its tag")
        assertDeviceFollows("b/.git" to "/", "b/.git/HEAD" to "a", "b/a/.git" to "/", "b/a/.git/HEAD" to "b")
    }

    /** No watch tells of the folder leaving the name it only went through: what found it back at its own says so. */
    @Test
    fun `a folder moved into one that went through another name unheard is sent there`() {
        for (folder in listOf("a", "b")) {
            device.addFile("$folder/$folder.txt", folder)
            device.addFile("$folder/.git/HEAD", folder)
        }
        open()
        handlingWaits()

        move("b", "c")
        events.removeFirst()()
        move("a", "c/b")
        handling.countDown()
        engine.dispatched()
        handlingWaits()
        repeat(2) { events.removeFirst()() }
        clock.addAndGet(SafSyncEngine.RENAME_PAIR_WINDOW_MS * 2)
        move("c/b", "a")
        everythingIsSent()
        mkdir("n")
        write("n/n.txt", "n")
        move("n", "a/n")

        assertDeviceFollows("a/.git" to "/", "a/.git/HEAD" to "a", "c/.git" to "/", "c/.git/HEAD" to "b")
    }

    /**
     * The kernel's watch of a folder goes with it to its new name. Ended as the folder's departure is handled and begun
     * again as its arrival is, it told of nothing renamed in the folder in between.
     */
    @Test
    fun `what is renamed in a folder between its departure and its arrival being handled is heard`() {
        device.addFile("p/b/g", "g")
        device.addFile("p/b/.git/HEAD", "b")
        open()

        move("p", "q")
        move("q/b", "q/a")
        mkdir("q/b")
        events.removeFirst()()
        engine.dispatched()
        move("q/b", "q/a/a")
        move("q/a", "q/b")
        hearAll()

        assertDeviceFollows("q/b/.git" to "/", "q/b/.git/HEAD" to "b")
    }

    /**
     * The Explorer deletes a folder by moving it out and unlinking each file where it went. The watches kept for a folder
     * that left tell of nothing done to it while it is at no name here: each file was removed on the device by its old
     * name, ahead of the folder's own removal, which is refused for what the device alone holds in it.
     */
    @Test
    fun `what is unlinked in a folder moved out is not removed on the device`() {
        device.addFile("a/x.txt", "x")
        device.addFile("a/.git/HEAD", "a")
        open()

        deleteInExplorer("a")
        hearAll()
        engine.dispatched()
        val gone = File(outside, "0")
        val watch = watchOf(gone)
        assertTrue(File(gone, "x.txt").delete())
        tell(watch, FileObserver.DELETE, "x.txt")
        hearAll()
        engine.dispatched()
        everythingIsSent()

        assertEquals(mapOf("a" to "/", "a/.git" to "/", "a/.git/HEAD" to "a", "a/x.txt" to "x"), onDevice())
        assertEquals(listOf("kept a"), told)
    }

    /**
     * The first files unlinked of a folder moved out are heard before the watcher has handled the folder's departure.
     * Each was sent as a removal ahead of the folder's own, and was gone from a folder then kept on the device.
     */
    @Test
    fun `what is unlinked in a folder moved out before its departure is handled is not removed on the device`() {
        device.addFile("a/x.txt", "x")
        device.addFile("a/.git/HEAD", "a")
        open()
        handlingWaits()

        deleteInExplorer("a")
        val gone = File(outside, "0")
        val watch = watchOf(gone)
        assertTrue(File(gone, "x.txt").delete())
        tell(watch, FileObserver.DELETE, "x.txt")
        hearAll()
        handling.countDown()
        engine.dispatched()
        everythingIsSent()

        assertEquals(mapOf("a" to "/", "a/.git" to "/", "a/.git/HEAD" to "a", "a/x.txt" to "x"), onDevice())
        assertEquals(listOf("kept a"), told)
    }

    /**
     * A folder kept on the device that comes back to the name it left is at that name again: the watch goes on naming
     * it as the folder that left, and what was removed in it from then on stayed on the device.
     */
    @Test
    fun `what is removed in a folder back at the name it left is removed on the device`() {
        device.addFile("a/x.txt", "x")
        device.addFile("a/.git/HEAD", "a")
        open()
        deleteInExplorer("a")
        everythingIsSent()
        assertEquals(listOf("kept a"), told)

        move(File(outside, "0"), File(mirror, "a"))
        hearAll()
        engine.dispatched()
        remove("a/x.txt")
        everythingIsSent()

        assertEquals(mapOf("a" to "/", "a/.git" to "/", "a/.git/HEAD" to "a"), onDevice())
    }

    /**
     * A file taken out of a folder moved out is gone from it as one unlinked there is, and is as little removed on the
     * device ahead of what becomes of the folder: [late] where it is heard before the folder's departure is handled.
     */
    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `what is moved out of a folder moved out is not removed on the device`(late: Boolean) {
        device.addFile("a/x.txt", "x")
        device.addFile("a/.git/HEAD", "a")
        open()
        if (late) handlingWaits()

        deleteInExplorer("a")
        if (!late) {
            hearAll()
            engine.dispatched()
        }
        val gone = File(outside, "0")
        val watch = watchOf(gone)
        Files.move(File(gone, "x.txt").toPath(), File(outside, "x.txt").toPath())
        tell(watch, FileObserver.MOVED_FROM, "x.txt")
        hearAll()
        everythingIsSent()

        assertEquals(mapOf("a" to "/", "a/.git" to "/", "a/.git/HEAD" to "a", "a/x.txt" to "x"), onDevice())
        assertEquals(listOf("kept a"), told)
    }

    /** What was removed in a folder while it was at no name here is removed on the device once the folder is back. */
    @Test
    fun `what was removed in a folder while it was out is removed on the device once it is back`() {
        device.addFile("a/x.txt", "x")
        device.addFile("a/y.txt", "y")
        device.addFile("a/.git/HEAD", "a")
        open()
        deleteInExplorer("a")
        everythingIsSent()
        assertEquals(listOf("kept a"), told)
        val gone = File(outside, "0")
        val watch = watchOf(gone)

        assertTrue(File(gone, "x.txt").delete())
        tell(watch, FileObserver.DELETE, "x.txt")
        move(gone, File(mirror, "a"))
        everythingIsSent()

        assertEquals(mapOf("a" to "/", "a/.git" to "/", "a/.git/HEAD" to "a", "a/y.txt" to "y"), onDevice())
    }

    /**
     * A folder that has the number of one the device kept is that one only by its tag: one made since can be given the
     * number, and what it lacks of the kept folder was never removed from that one.
     */
    @Test
    fun `a folder with the number of one kept on the device takes nothing from it`() {
        device.addFile("a/x.txt", "x")
        device.addFile("a/.git/HEAD", "a")
        open()
        deleteInExplorer("a")
        everythingIsSent()
        assertEquals(listOf("kept a"), told)
        val gone = File(outside, "0")

        assertTrue(File(gone, "x.txt").delete())
        tags.forget(gone)
        move(gone, File(mirror, "a"))
        everythingIsSent()

        assertEquals("x", onDevice()["a/x.txt"])
    }

    /**
     * A file unlinked in a folder moved out can be handled only once that folder's removal was refused: the folder is no
     * longer held for where it went, and stands on the device with all it holds.
     */
    @Test
    fun `what is unlinked in a folder moved out is not removed on the device once the folder was kept there`() {
        device.addFile("a/x.txt", "x")
        device.addFile("a/.git/HEAD", "a")
        open()
        val first = CountDownLatch(1).also { handling = it }
        engine.session.dispatchObserverEvent(engine.observerQueueCapacity) { first.await(20, TimeUnit.SECONDS) }

        deleteInExplorer("a")
        hearAll()
        val gone = File(outside, "0")
        val watch = watchOf(gone)
        val second = CountDownLatch(1)
        engine.session.dispatchObserverEvent(engine.observerQueueCapacity) { second.await(20, TimeUnit.SECONDS) }
        assertTrue(File(gone, "x.txt").delete())
        tell(watch, FileObserver.DELETE, "x.txt")
        hearAll()
        first.countDown()
        assertTrue(
            awaitTrue {
                clock.addAndGet(SafSyncEngine.RENAME_PAIR_WINDOW_MS * 2)
                told == listOf("kept a")
            },
            "the folder's removal was never refused",
        )
        second.countDown()
        everythingIsSent()

        assertEquals(mapOf("a" to "/", "a/.git" to "/", "a/.git/HEAD" to "a", "a/x.txt" to "x"), onDevice())
    }

    /**
     * The turn in which an event is handled is waited for no longer than [SafSyncEngine.handlingWaitMs]: the thread that
     * has it can be inside a provider that does not answer, and the thread that sends is not to stand there with it.
     */
    @Test
    fun `a removal is sent while the watcher's thread is held in an event`() {
        device.addFile("a/a.txt", "a")
        open()
        engine.handlingWaitMs = 100

        deleteInExplorer("a")
        hearAll()
        engine.dispatched()
        val held = CountDownLatch(1)
        val holding = CountDownLatch(1)
        val hearing = Thread.currentThread()
        engine.monotonicClock = {
            if (Thread.currentThread() !== hearing && Thread.currentThread() !== engine.session.worker) {
                holding.countDown()
                held.await(20, TimeUnit.SECONDS)
            }
            clock.get()
        }
        mkdir("new")
        hearAll()
        assertTrue(holding.await(20, TimeUnit.SECONDS), "the watcher's thread never came to the new folder")
        clock.addAndGet(SafSyncEngine.RENAME_PAIR_WINDOW_MS * 2)
        val sent = awaitTrue(10_000) { !device.exists("a") }
        held.countDown()

        assertTrue(sent, "the removal waited for the watcher's thread")
    }

    /**
     * A folder found where it is by now, whose arrival there no watch has told of yet, is told of by the thread that
     * sends. Its departure is in no list from there until the rename is queued, and the watch tells of the arrival in
     * that moment.
     */
    @Test
    fun `the watcher handles nothing while a folder is told of where it is by now`() {
        for (folder in listOf("a", "b")) {
            device.addFile("$folder/$folder.txt", folder)
            device.addFile("$folder/.git/HEAD", folder)
        }
        open()

        move("b", "a/b")
        events.removeFirst()()
        engine.dispatched()
        move("a/b", "c")
        val told = CountDownLatch(1)
        val telling = AtomicBoolean()
        val handledMeanwhile = CountDownLatch(1)
        engine.monotonicClock = {
            if (telling.get() && Thread.currentThread() !== engine.session.worker) handledMeanwhile.countDown()
            clock.get()
        }
        engine.folderTags = object : FolderTags by tags {
            override fun read(dir: File): String {
                val taken = synchronized(engine.vanishedLock) {
                    (engine.vanishedDirectories + engine.unclaimedDepartures + engine.movedDepartures)
                        .none { it.relativePath == "b" }
                }
                if (dir.name == "c" && taken && told.count > 0 && Thread.currentThread() === engine.session.worker) {
                    telling.set(true)
                    hearAll()
                    handledMeanwhile.await(2, TimeUnit.SECONDS)
                    telling.set(false)
                    told.countDown()
                }
                return tags.read(dir)
            }
        }
        clock.addAndGet(SafSyncEngine.RENAME_PAIR_WINDOW_MS * 2)
        assertTrue(told.await(20, TimeUnit.SECONDS), "the arrival was never told of")
        everythingIsSent()

        assertDeviceFollows("a/.git" to "/", "a/.git/HEAD" to "a", "c/.git" to "/", "c/.git/HEAD" to "b")
        assertEquals(1, handledMeanwhile.count, "the watcher's thread handled an event while the arrival was told of")
    }

    /**
     * Found where it went while the watcher's thread had the turn for longer than it is waited for, a folder is asked
     * about again: taken for one whose arrival is still to be told, it stayed under its old name on the device.
     */
    @Test
    fun `a folder found where it went is told of once the watcher's turn is free`() {
        device.addFile("a/a.txt", "a")
        device.addFile("a/.git/HEAD", "a")
        open()
        engine.handlingWaitMs = 50

        move("a", "b")
        events.removeFirst()()
        engine.dispatched()
        events.clear()
        engine.session.handling.lock()
        try {
            clock.addAndGet(SafSyncEngine.RENAME_PAIR_WINDOW_MS * 2)
            assertTrue(
                awaitTrue { synchronized(engine.vanishedLock) { engine.movedDepartures.any { it.relativePath == "a" } } },
                "the folder was never found where it went",
            )
            Thread.sleep(engine.handlingWaitMs * 4)
        } finally {
            engine.session.handling.unlock()
        }
        everythingIsSent()

        assertDeviceFollows("b/.git" to "/", "b/.git/HEAD" to "a")
    }

    /** An event that went on without its turn does not wait for it again at each thing it tells of in turn. */
    @Test
    fun `an event handled without its turn waits for the turn once`() {
        open()
        engine.handlingWaitMs = 1_000
        val session = engine.session
        val held = CountDownLatch(1)
        val over = CountDownLatch(1)
        val holder = Thread {
            session.handling.lock()
            held.countDown()
            over.await(20, TimeUnit.SECONDS)
            session.handling.unlock()
        }.also { it.start() }
        assertTrue(held.await(20, TimeUnit.SECONDS))

        val began = System.nanoTime()
        var turns = 0
        fun nested(depth: Int) {
            engine.inHandlingTurn(session) { has ->
                if (has) turns++
                if (depth > 0) nested(depth - 1)
            }
        }
        nested(9)
        val waited = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - began)
        over.countDown()
        holder.join()

        assertEquals(0, turns)
        assertTrue(waited < engine.handlingWaitMs * 5, "ten events waited $waited ms for a turn none of them had")
    }

    @ParameterizedTest
    @EnumSource(Heard::class)
    fun `a folder renamed to the name of one deleted and made again takes its history there`(heard: Heard) {
        device.addFile("b/x.txt", "X")
        device.addFile("b/.git/HEAD", "ref")
        device.addDir("c")
        open()
        this.heard = heard

        remove("c")
        mkdir("c")
        deleteInExplorer("c")
        move("b", "c")

        assertDeviceFollows("c/.git" to "/", "c/.git/HEAD" to "ref")
    }

    @ParameterizedTest
    @EnumSource(Heard::class)
    fun `an empty folder renamed and then removed is gone from the device`(heard: Heard) {
        device.addDir("c")
        device.addFile("keep.txt", "K")
        open()
        this.heard = heard

        move("c", "d")
        remove("d")

        assertDeviceFollows()
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `a file moved over one of its time and length is sent though nothing told of it`(folderMoved: Boolean) {
        device.addFile("a/f.txt", "1")
        device.addFile("f.txt", "2")
        device.addDir("b")
        open()

        if (folderMoved) {
            move("a", "b/a")
            // Its watch has ended at the old name, and there is none at the new one yet.
            events.removeFirst()()
            engine.dispatched()
            move("f.txt", "b/a/f.txt")
            assertDeviceFollows()
        } else {
            engine.session.holdLiveJobs()
            move("f.txt", "a/f.txt")
            val shown = treeOf(mirror)
            dies()
            assertEquals(shown, treeOf(mirror))
            assertEquals(shown, onDevice())
        }
    }

    @ParameterizedTest
    @EnumSource(Heard::class)
    fun `an empty folder renamed to a name that another then takes is gone from the device`(heard: Heard) {
        device.addDir("c")
        device.addFile("a/x.txt", "X")
        device.addFile("a/.git/HEAD", "ref")
        open()
        this.heard = heard

        move("c", "d")
        move("a", "d")

        assertDeviceFollows("d/.git" to "/", "d/.git/HEAD" to "ref")
    }

    @ParameterizedTest
    @EnumSource(Heard::class)
    fun `an empty folder that a new one took the place of is gone from the device once that one is removed`(heard: Heard) {
        device.addFile("b/g.txt", "G")
        device.addDir("c")
        open()
        this.heard = heard

        move("b", "e")
        mkdir("b")
        move("b", "c")
        remove("c")

        assertDeviceFollows()
    }

    @ParameterizedTest
    @EnumSource(Heard::class)
    fun `a folder put into a new one that takes the place of another new one takes its history there`(heard: Heard) {
        device.addFile("lib/z.txt", "Z")
        device.addFile("lib/.git/HEAD", "ref")
        open()
        this.heard = heard

        mkdir("tmp")
        move("tmp", "t2")
        mkdir("tmp")
        move("lib", "tmp/new")
        move("tmp", "t2")

        assertDeviceFollows("t2/new/.git" to "/", "t2/new/.git/HEAD" to "ref")
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `a folder that takes the name of an empty one while that is being sent takes its history there`(renamed: Boolean) {
        device.addDir("c")
        device.addFile("a/x.txt", "X")
        device.addFile("a/.git/HEAD", "ref")
        open()
        val sending = CountDownLatch(1)
        val taken = CountDownLatch(1)
        val hold = { name: String -> if (name == "d") { sending.countDown(); taken.await(20, TimeUnit.SECONDS) } }
        device.onCreate = hold
        device.onRename = hold
        heard = Heard.AS_IT_HAPPENS

        if (renamed) move("c", "d") else mkdir("d")
        assertTrue(sending.await(20, TimeUnit.SECONDS), "nothing was sent")
        move("a", "d")
        taken.countDown()

        assertDeviceFollows("d/.git" to "/", "d/.git/HEAD" to "ref")
    }

    @ParameterizedTest
    @EnumSource(Heard::class)
    fun `a folder moved out and back, where one was made and renamed meanwhile, raises no notice`(heard: Heard) {
        device.addFile("a/f.txt", "F")
        device.addFile("a/sub/deep.txt", "D")
        open()
        this.heard = heard

        move(File(mirror, "a"), File(outside, "a"))
        mkdir("a")
        move("a", "b")
        move(File(outside, "a"), File(mirror, "a"))

        assertDeviceFollows()
    }

    @ParameterizedTest
    @EnumSource(Heard::class)
    fun `a folder back from outside at the name of another that went out keeps its history`(heard: Heard) {
        device.addFile("dist/f.txt", "OLD")
        device.addFile("lib/f.txt", "NEW")
        device.addFile("lib/.git/HEAD", "ref")
        open()
        this.heard = heard

        move(File(mirror, "lib"), File(outside, "lib"))
        move(File(mirror, "dist"), File(outside, "dist"))
        move(File(outside, "lib"), File(mirror, "dist"))

        assertDeviceFollows("dist/.git" to "/", "dist/.git/HEAD" to "ref")
    }

    @ParameterizedTest
    @EnumSource(Heard::class)
    fun `a folder brought back and removed at once is not taken for another that went out after it`(heard: Heard) {
        device.addFile("lib/old.txt", "OLD")
        device.addFile("dist/new.txt", "NEW")
        device.addFile("dist/.git/HEAD", "ref")
        open()
        this.heard = heard

        move(File(mirror, "lib"), File(outside, "lib"))
        move(File(mirror, "dist"), File(outside, "dist"))
        move(File(outside, "lib"), File(mirror, "a"))
        remove("a")
        move(File(outside, "dist"), File(mirror, "b"))

        assertDeviceFollows("b/.git" to "/", "b/.git/HEAD" to "ref")
    }

    @ParameterizedTest
    @EnumSource(Heard::class)
    fun `a folder renamed and removed as another went out goes from the device though a new one has its number`(heard: Heard) {
        device.addFile("lib/l.txt", "L")
        device.addFile("dist/f.txt", "F")
        open()
        this.heard = heard

        move(File(mirror, "lib"), File(outside, "lib"))
        move("dist", "old")
        remove("old/f.txt")
        rmdir("old")
        mkdirWithNumberOfTheLast("new")

        assertDeviceFollows()
    }

    /** Heard only once all is over, nothing tells of the name in between, and the device keeps the one deleted at its own. */
    @ParameterizedTest
    @EnumSource(Heard::class, names = ["AS_IT_HAPPENS", "AND_HANDLED_LATER"])
    fun `a folder takes the name of one renamed and deleted in the Explorer though a new one has its number`(heard: Heard) {
        device.addFile("lib/.git/HEAD", "lib")
        device.addFile("repo/.git/HEAD", "repo")
        open()
        this.heard = heard

        move("lib", "old")
        deleteInExplorer("old")
        mkdirWithNumberOfTheLast("old")
        move("repo", "lib")
        everythingIsSent()

        assertEquals(listOf("lib", "old"), device.childNames("").sorted())
        assertEquals("repo", device.text("lib/.git/HEAD"), "the folder renamed was copied into the one deleted")
        assertEquals("lib", device.text("old/.git/HEAD"))
    }

    @ParameterizedTest
    @EnumSource(Heard::class)
    fun `a folder renamed and then deleted in the Explorer is not taken for a new one of both names with its number`(heard: Heard) {
        device.addFile("lib/.git/HEAD", "ref")
        open()
        this.heard = heard

        // Once the first rename is sent, the device keeps the folder deleted at the new name.
        engine.session.holdLiveJobs()
        move("lib", "new")
        deleteInExplorer("new")
        mkdirWithNumberOfTheLast("lib")
        move("lib", "new")
        engine.session.releaseLiveJobs()
        everythingIsSent()

        assertEquals(emptyList<String>(), device.childNames("new"), "the new folder was given what the device alone held in the other")
        assertEquals("ref", device.text("lib/.git/HEAD"))
    }

    /**
     * The open has come to one of the two, whichever the disk lists first, when the other goes, heard leaving by the
     * watch of the mirror, or one in it does, which nothing hears.
     */
    @ParameterizedTest
    @ValueSource(strings = ["", "/s"])
    fun `a folder renamed before an open comes to watch it takes its history along`(inside: String) {
        for (name in listOf("a", "b")) {
            device.addFile("$name/s/x.txt", name)
            device.addFile("$name/s/.git/HEAD", "ref")
        }
        open()
        everythingIsSent()
        heard = Heard.AS_IT_HAPPENS
        beforeWatchOf = { dir ->
            if (dir.parentFile == mirror) {
                beforeWatchOf = {}
                move((if (dir.name == "a") "b" else "a") + inside, "new")
            }
        }

        reopen()

        val folders = mirror.walkTopDown().filter { it.name == "x.txt" }.map { it.parentFile.toRelativeString(mirror) }
        assertDeviceFollows(*folders.flatMap { listOf("$it/.git" to "/", "$it/.git/HEAD" to "ref") }.toList().toTypedArray())
    }

    @Test
    fun `a file deleted before an open comes to watch its folder is deleted on the device`() {
        for (name in listOf("a", "b")) device.addFile("$name/x.txt", name)
        open()
        everythingIsSent()
        beforeWatchOf = { dir ->
            if (dir.parentFile == mirror) {
                beforeWatchOf = {}
                remove(if (dir.name == "a") "b/x.txt" else "a/x.txt")
            }
        }

        reopen()

        assertEquals(1, mirror.walkTopDown().count { it.name == "x.txt" }, "the file was fetched back")
        assertDeviceFollows()
    }

    /** Nothing tells which folder left the new one, as nothing told that it had come there. */
    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `a folder moved in and out as the watch of a new one begins, and in again, is there on the device`(atOnce: Boolean) {
        device.addFile("src/x.txt", "X")
        device.addFile("src/.git/HEAD", "ref")
        open()
        fun step(from: String, to: String) {
            move(from, to)
            if (atOnce) while (events.isNotEmpty()) events.removeFirst()()
        }

        mkdir("tmp")
        mkdir("tmp/s")
        beforeWatchOf = { dir ->
            if (dir.name == "tmp") step("src", "tmp/old")
            if (dir.name == "s") step("tmp/old", "src")
        }
        events.removeFirst()()
        engine.dispatched()
        beforeWatchOf = {}
        step("src", "tmp/old")

        assertDeviceFollows("tmp/old/.git" to "/", "tmp/old/.git/HEAD" to "ref")
    }

    /** It went in before the watch there began and left a while after, so which folder left is not known. */
    @Test
    fun `a folder made at the name of one that went through a new folder unseen raises no notice`() {
        device.addFile("lib/z.txt", "Z")
        device.addFile("keep.txt", "K")
        open()

        mkdir("tmp")
        mkdir("tmp/s")
        beforeWatchOf = { dir ->
            if (dir.name == "tmp") move("lib", "tmp/new")
            if (dir.name == "s") {
                hearAll()
                clock.addAndGet(SafSyncEngine.RENAME_PAIR_WINDOW_MS * 2)
                move("tmp/new", "src")
            }
        }
        events.removeFirst()()
        engine.dispatched()
        beforeWatchOf = {}
        mkdir("tmp/new")

        assertDeviceFollows()
    }

    @ParameterizedTest
    @EnumSource(Heard::class)
    fun `a folder moved out and back under another name leaves the one made at its old name its own files`(heard: Heard) {
        device.addFile("a/old.txt", "OLD")
        device.addFile("a/both.txt", "BEFORE")
        open()
        this.heard = heard

        move(File(mirror, "a"), File(outside, "a"))
        mkdir("a")
        write("a/both.txt", "AFTER")
        write("a/new.txt", "NEW")
        move(File(outside, "a"), File(mirror, "b"))

        assertDeviceFollows()
    }

    @Test
    fun `an empty folder made at the old name of one renamed twice is on the device`() {
        device.addFile("b/old.txt", "OLD")
        device.addDir("c")
        open()

        move("b", "c")
        mkdir("b")
        move("c", "d")

        assertDeviceFollows()
    }

    @Test
    fun `a folder moved over a new empty one and back is on the device once`() {
        device.addFile("a/in.txt", "IN")
        device.addFile("a/.git/HEAD", "ref")
        open()
        heard = Heard.AS_IT_HAPPENS
        mkdir("b")
        heard = Heard.AND_HANDLED_LATER

        write("a/new.txt", "NEW")
        move("a", "b")
        move("b", "a")

        assertDeviceFollows("a/.git" to "/", "a/.git/HEAD" to "ref")
    }

    @Test
    fun `a folder deleted while its watch was between two names leaves none of its files in the one made there`() {
        device.addFile("a/old.txt", "OLD")
        device.addFile("a/sub/deep.txt", "DEEP")
        open()

        move("a", "b")
        // Its watch has ended at the old name, and there is none at the new one yet.
        events.removeFirst()()
        engine.dispatched()
        move("b", "a")
        remove("a")
        mkdir("a")
        write("a/new.txt", "NEW")

        assertDeviceFollows()
    }

    @Test
    fun `what is removed from a folder while its rename has it unwatched is gone from the device`() {
        device.addFile("a/keep.txt", "K")
        device.addFile("a/old.txt", "OLD")
        device.addFile("a/sub/deep.txt", "DEEP")
        device.addDir("a/empty")
        open()

        move("a", "b")
        // Its watch has ended at the old name, and there is none at the new one yet.
        events.removeFirst()()
        engine.dispatched()
        listOf("b/old.txt", "b/sub", "b/empty").forEach(::remove)

        assertDeviceFollows()
    }

    @Test
    fun `a folder deleted twice, the second one empty, is gone from the device`() {
        device.addDir("a")
        device.addFile("keep.txt", "K")
        open()

        deleteInExplorer("a")
        mkdir("a")
        remove("a")

        assertDeviceFollows()
    }

    @Test
    fun `a folder at the name a file had in the deleted folder is made on the device`() {
        device.addFile("a/build", "A FILE")
        device.addFile("a/lib/in.txt", "IN")
        open()

        deleteInExplorer("a")
        mkdir("a")
        mkdir("a/build")
        write("a/build/out.txt", "OUT")
        write("a/lib", "A FILE")

        assertDeviceFollows()
    }

    @Test
    fun `folders renamed before the one they are in left its name take their files along`() {
        device.addFile("a/x/in.txt", "IN")
        device.addFile("a/x/.git/HEAD", "ref")
        open()

        move("a/x", "a/y")
        move("a", "b")
        mkdir("a")
        write("a/new.txt", "NEW")

        assertDeviceFollows("b/y/.git" to "/", "b/y/.git/HEAD" to "ref")
    }

    @Test
    fun `a deleted folder another app changed a file in stays on the device and is told of`() {
        device.addFile("a/old.txt", "OLD")
        device.addFile("a/changed.txt", "AS READ")
        open()

        deleteInExplorer("a")
        mkdir("a")
        write("a/new.txt", "NEW")
        device.editElsewhere("a/changed.txt", "CHANGED ELSEWHERE")
        everythingIsSent()

        assertEquals(
            mapOf("a" to "/", "a/changed.txt" to "CHANGED ELSEWHERE", "a/new.txt" to "NEW", "a/old.txt" to "OLD"), onDevice(),
        )
        assertEquals(listOf("kept a"), told)
    }

    @Test
    fun `a folder deleted in the Explorer and made again as the process ends takes none of the old files over`() {
        device.addFile("a/old.txt", "OLD")
        device.addFile("a/both.txt", "BEFORE")
        device.addFile("a/sub/deep.txt", "DEEP")
        device.addDir("a/empty")
        device.addFile("keep.txt", "K")
        open()
        engine.session.holdLiveJobs()

        deleteInExplorer("a")
        mkdir("a")
        write("a/both.txt", "AFTER")
        write("a/new.txt", "NEW")
        val shown = treeOf(mirror)
        dies()

        assertEquals(shown, treeOf(mirror), "the next open changed the folder")
        assertEquals(shown, onDevice(), "the device does not hold what the folder shows")
        assertEquals(emptyList<String>(), told)
    }

    @Test
    fun `a folder deleted in the Explorer and made again as its device folder is opened anew takes none of the old files over`() {
        device.addFile("a/old.txt", "OLD")
        device.addFile("a/both.txt", "BEFORE")
        device.addFile("a/build", "A FILE")
        device.addFile("a/lib/in.txt", "IN")
        device.addFile("a/sub/deep.txt", "DEEP")
        device.addDir("a/empty")
        device.addFile("keep.txt", "K")
        open()
        engine.session.holdLiveJobs()

        deleteInExplorer("a")
        mkdir("a")
        write("a/both.txt", "AFTER")
        write("a/new.txt", "NEW")
        mkdir("a/build")
        write("a/build/out.txt", "OUT")
        write("a/lib", "A FILE")
        while (events.isNotEmpty()) events.removeFirst()()
        engine.dispatched()
        val shown = treeOf(mirror)
        engine.pauseWatching()
        watches.clear()
        open()

        assertEquals(shown, treeOf(mirror), "the open changed the folder")
        assertDeviceFollows()
    }

    @Test
    fun `a file another app changed in the deleted folder as the process ended comes back with the next open`() {
        device.addFile("a/old.txt", "OLD")
        device.addFile("a/changed.txt", "AS READ")
        open()
        engine.session.holdLiveJobs()

        deleteInExplorer("a")
        mkdir("a")
        write("a/new.txt", "NEW")
        device.editElsewhere("a/changed.txt", "CHANGED ELSEWHERE")
        device.find("a/changed.txt")!!.lastModified = System.currentTimeMillis() + 60_000L
        dies()

        val wanted = mapOf("a" to "/", "a/changed.txt" to "CHANGED ELSEWHERE", "a/new.txt" to "NEW")
        assertEquals(wanted, treeOf(mirror))
        assertEquals(wanted, onDevice())
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `what the app had not sent by a reboot that gives the disk another number is sent by the next open`(told: Boolean) {
        device.addFile("b/f.txt", "F")
        device.addFile("b/.git/HEAD", "ref")
        device.addFile("gone.txt", "G")
        open()
        engine.session.holdLiveJobs()

        mkdir("a")
        move("b", "a/b")
        remove("gone.txt")
        val shown = treeOf(mirror)
        if (!told) events.clear()
        dies(::renumberTheDisk)

        assertEquals(shown, treeOf(mirror), "the next open changed the folder")
        assertEquals((shown + mapOf("a/b/.git" to "/", "a/b/.git/HEAD" to "ref")).toSortedMap(), onDevice())
        assertEquals(emptyList<String>(), this.told)
    }

    @Test
    fun `folders deleted while their device folder closes for another are gone at its next open`() {
        val names = listOf("a", "b", "c")
        for (name in names) device.addFile("$name/in.txt", name)
        device.addFile("keep.txt", "K")
        open()
        val closing = engine.session
        // The device is slow to answer while the first of them is sent.
        val asked = CountDownLatch(1)
        val answers = CountDownLatch(1)
        device.onRead = {
            if (asked.count > 0L) {
                asked.countDown()
                answers.await(10, TimeUnit.SECONDS)
            }
        }
        names.forEach(::deleteInExplorer)
        while (events.isNotEmpty()) events.removeFirst()()
        engine.dispatched()
        clock.addAndGet(SafSyncEngine.RENAME_PAIR_WINDOW_MS * 2)
        assertTrue(asked.await(10, TimeUnit.SECONDS), "setup: no folder was being sent")

        val otherTree = mockk<Uri>(relaxed = true)
        every { otherTree.authority } returns "test"
        every { otherTree.toString() } returns "doc-uri:another-tree"
        engine.pauseWatching()
        runBlocking { engine.initialSync(otherTree, File(root, "ba9876543210").apply { mkdirs() }) { _, _ -> } }
        answers.countDown()
        assertTrue(awaitTrue { closing.abandoned }, "setup: the closing folder never ended its work")
        device.onRead = null
        assertEquals(emptyList<String>(), told)
        reopen()

        assertEquals(mapOf("keep.txt" to "K"), treeOf(mirror))
        assertEquals(mapOf("keep.txt" to "K"), onDevice())
        assertEquals(emptyList<String>(), told)
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `a folder moved into one just being made as the device folder closes goes there on the device`(handled: Boolean) {
        device.addFile("lib/z.txt", "Z")
        device.addFile("lib/.git/HEAD", "ref")
        device.addFile("k.txt", "K")
        open()
        var closing: Thread? = null
        val waited = CopyOnWriteArrayList<Boolean>()
        device.onCreate = { name ->
            if (name == "a") move("lib", "a/b/c")
            // Heard once what is in `a` has been listed to be made, and handled at once or by when it is asked for, and
            // the folder closes on it.
            if (name == "b") {
                if (!handled) handlingWaits()
                hearAll()
                if (handled) engine.dispatched()
                closing = Thread {
                    if (!handled) {
                        waited += awaitTrue { engine.session.worker?.state == Thread.State.TIMED_WAITING }
                        handling.countDown()
                        engine.dispatched()
                    }
                    engine.shutdown()
                }.apply { start() }
                if (handled) waited += awaitTrue { !engine.isWatching }
            }
        }
        mkdir("a")
        mkdir("a/b")
        hearAll()
        assertTrue(awaitTrue { closing != null }, "setup: `a/b` was never made on the device")
        closing!!.join(20_000)
        assertEquals(listOf(true), waited.toList(), "setup: the folder was not closed where the script has it close")

        assertEquals(
            mapOf(
                "a" to "/", "a/b" to "/", "a/b/c" to "/", "a/b/c/.git" to "/", "a/b/c/.git/HEAD" to "ref",
                "a/b/c/z.txt" to "Z", "k.txt" to "K",
            ),
            onDevice(),
        )
        assertEquals(emptyList<String>(), told)
    }

    @Test
    fun `no comparison begins while the job in hand is only just being left to it`() {
        val session = WatchSession().apply { compares = true }
        session.offer(SyncJob(SyncType.RENAME, "/m/b", null, null, null, 0L), live = false)
        val job = session.take()!!
        assertTrue(session.defer(job.localPath, 0L))

        assertFalse(
            session.beginComparing(session.lastQueued()),
            "what that job renames would be taken for one on its way, and sent by neither",
        )
        session.finished()
        val looked = session.lastQueued()
        session.offer(SyncJob(SyncType.DELETE, "/m/d", null, null, null, 0L), live = false)
        assertFalse(session.beginComparing(looked), "what was queued since nothing was on its way is to be left to it too")
        assertTrue(session.beginComparing(session.lastQueued()))
        assertFalse(session.defer("/m/c", 0L), "left to one that has begun, it would be asked after by none")
    }

    @Test
    fun `a folder removed and made again at its name is on the device once the device folder has closed`() {
        device.addFile("dist/a.txt", "A")
        open()
        remove("dist")
        mkdir("dist")
        tags.forget(File(mirror, "dist"))
        write("dist/b.txt", "B")
        hearAll()
        engine.dispatched()
        engine.shutdown()

        assertEquals(mapOf("dist" to "/", "dist/b.txt" to "B"), onDevice())
        assertEquals(emptyList<String>(), told)
    }

    /**
     * `repo` and `lib` swap names through a folder that is gone by the time it is to be made, which leaves them to a
     * comparison. What is heard from then on waits to be handled.
     */
    private fun swapped() {
        for ((path, text) in listOf("repo/a/f.txt" to "R", "repo/a/.git/HEAD" to "unread", "lib/a/f.txt" to "L", "k.txt" to "K")) {
            device.addFile(path, text)
        }
        open()
        engine.session.holdTaking()
        mkdir("n")
        hearAll()
        engine.dispatched()
        move("repo", "n/r")
        move("lib", "repo")
        move("n/r", "lib")
        remove("n")
        hearAll()
        engine.dispatched()
        handlingWaits()
        engine.session.releaseTaking()
        assertTrue(awaitTrue { engine.session.deferringSince != null }, "setup: nothing was left to a comparison")
    }

    /** Of the folders of one name in the two, the one the app did not read whole is told from the other by which it is in. */
    @Test
    fun `folders in two that swapped names as the process ended stay with their own`() {
        for ((path, text) in listOf("repo/a/f.txt" to "R", "repo/a/.git/HEAD" to "unread", "lib/a/f.txt" to "L")) {
            device.addFile(path, text)
        }
        open()
        engine.session.holdTaking()
        move("repo", "t")
        move("lib", "repo")
        move("t", "lib")
        dies()

        assertEquals(treeOf(mirror) + mapOf("lib/a/.git" to "/", "lib/a/.git/HEAD" to "unread"), onDevice())
        assertEquals("R", File(mirror, "lib/a/f.txt").readText())
        assertEquals(emptyList<String>(), told)
    }

    /** What [meanwhile] does is heard ahead of the comparison's turn, which comes while the device is given a file. */
    private fun heardAheadOfTheComparison(meanwhile: () -> Unit) {
        clock.incrementAndGet()
        val given = CountDownLatch(1)
        val taken = CountDownLatch(1)
        val takes = device.onWritten
        device.onWritten = { node, bytes ->
            given.countDown()
            taken.await(20, TimeUnit.SECONDS)
            takes(node, bytes)
        }
        write("k.txt", "K2")
        meanwhile()
        hearAll()
        assertTrue(awaitTrue { engine.session.overflowPending.get() }, "setup: no comparison ever waited")
        handling.countDown()
        assertTrue(given.await(20, TimeUnit.SECONDS), "setup: the file was never sent")
        engine.dispatched()
        taken.countDown()
    }

    /** Has [act] done once on the thread that compares, at the first tag it reads while [at] holds. */
    private fun asItCompares(at: () -> Boolean = { true }, act: () -> Unit): CountDownLatch {
        val done = CountDownLatch(1)
        val once = AtomicBoolean()
        engine.folderTags = object : FolderTags by tags {
            override fun read(dir: File): String {
                if (engine.session.comparing && Thread.currentThread().name == "saf-observer-dispatch" && at() &&
                    once.compareAndSet(false, true)
                ) {
                    act()
                    done.countDown()
                }
                return tags.read(dir)
            }
        }
        return done
    }

    @ParameterizedTest
    @ValueSource(strings = ["repo/a repo/b", "repo/a lib/c", "repo q"])
    fun `a folder renamed as a comparison is about to begin is the one the device renames`(names: String) {
        swapped()
        heardAheadOfTheComparison { names.split(' ').let { (from, to) -> move(from, to) } }

        assertDeviceFollows("lib/a/.git" to "/", "lib/a/.git/HEAD" to "unread")
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `what a comparison was to send is told of where the folder closes before it is over`(queued: Boolean) {
        swapped()
        move("repo/a", "repo/b")
        hearAll()
        var closing: Thread? = null
        val cut = asItCompares({ !queued || engine.session.queued().any { it.type == SyncType.RENAME } }) {
            closing = Thread { engine.shutdown() }.apply { start() }
            awaitTrue { !engine.isWatching }
        }
        handling.countDown()
        assertTrue(cut.await(20, TimeUnit.SECONDS), "setup: nothing was compared")
        closing!!.join(20_000)

        assertEquals(listOf("only in the app b", "only in the app lib", "only in the app repo"), told.sorted())
        told.clear()
        nextProcess()
        assertEquals(treeOf(mirror) + mapOf("lib/a/.git" to "/", "lib/a/.git/HEAD" to "unread"), onDevice())
        assertEquals(emptyList<String>(), told)
    }

    /** The job of each was left at the name it had then, which the folder it is in has left since for the one the device has it by. */
    @ParameterizedTest
    @ValueSource(strings = ["x.txt", "n/x.txt"])
    fun `what is new in a folder moved away and back is told of where the folder closes before it is compared`(new: String) {
        device.addFile("e/f.txt", "E")
        swapped()
        move("e", "t")
        if ('/' in new) mkdir("t/n")
        write("t/$new", "new")
        move("t", "e")
        hearAll()
        var closing: Thread? = null
        val cut = asItCompares {
            closing = Thread { engine.shutdown() }.apply { start() }
            awaitTrue { !engine.isWatching }
        }
        handling.countDown()
        assertTrue(cut.await(20, TimeUnit.SECONDS), "setup: nothing was compared")
        closing!!.join(20_000)

        assertEquals(listOf("lib", "repo", new.substringBefore('/')).sorted().map { "only in the app $it" }, told.sorted())
        told.clear()
        nextProcess()
        assertEquals(treeOf(mirror) + mapOf("lib/a/.git" to "/", "lib/a/.git/HEAD" to "unread"), onDevice())
        assertEquals(emptyList<String>(), told)
    }

    @Test
    fun `what was put back as it was before the folder closes is not told of`() {
        swapped()
        move("lib", "t")
        move("repo", "lib")
        move("t", "repo")
        hearAll()
        engine.shutdown()

        assertEquals(emptyList<String>(), told)
        nextProcess()
        assertEquals(treeOf(mirror) + mapOf("repo/a/.git" to "/", "repo/a/.git/HEAD" to "unread"), onDevice())
        assertEquals(emptyList<String>(), told)
    }

    @Test
    fun `a switch that fails goes on to compare what was left`() {
        swapped()
        val pausing = Thread { engine.pauseWatching() }
        synchronized(engine.watchersLock) {
            pausing.start()
            // It has noted by then what was left open, and stops the watcher once it has this lock.
            assertTrue(awaitTrue { pausing.state == Thread.State.BLOCKED }, "setup: the watcher was never to stop")
            handling.countDown()
            assertTrue(awaitTrue { engine.session.comparing }, "setup: nothing was compared")
        }
        pausing.join(20_000)
        assertEquals(listOf("only in the app lib", "only in the app repo"), told.sorted())
        told.clear()
        engine.startWatching(mirror, device.treeUri)

        assertDeviceFollows("lib/a/.git" to "/", "lib/a/.git/HEAD" to "unread")
    }

    @Test
    fun `events lost as a comparison is about to begin have a rescan of their own`() {
        device.addDir("e")
        swapped()
        assertTrue(awaitTrue { engine.session.overflowPending.get() }, "setup: no comparison ever waited")
        synchronized(engine.vanishedLock) {
            handling.countDown()
            // It asks what is on its way, and waits for this lock to be told.
            assertTrue(
                awaitTrue {
                    Thread.getAllStackTraces().keys.any { it.name == "saf-observer-dispatch" && it.state == Thread.State.BLOCKED }
                },
                "setup: the comparison never came to its turn",
            )
            // The kernel ended a watch, and what it told of that is lost: only a rescan begins them all again.
            watches.remove(SafSyncEngine.directoryKeyOf(File(mirror, "e")))
            engine.onEventsLost()
        }

        assertDeviceFollows("lib/a/.git" to "/", "lib/a/.git/HEAD" to "unread")
    }

    @Test
    fun `what was lost while a comparison waits its turn is read again too`() {
        device.addFile("k.txt", "K")
        open()
        // The folder is gone from its name once the device has it, which leaves its place to be compared.
        device.onCreate = { name ->
            if (name == "x") {
                move("x", "y")
                handlingWaits()
                hearAll()
            }
        }
        mkdir("x")
        hearAll()
        assertTrue(
            awaitTrue {
                clock.addAndGet(100)
                LockSupport.unpark(engine.session.worker)
                engine.session.overflowPending.get()
            },
            "setup: no comparison ever waited",
        )
        File(mirror, "k.txt").writeText("K2")
        engine.onEventsLost()
        // And the rename is on its way as its turn comes.
        val asked = CountDownLatch(1)
        val answers = CountDownLatch(1)
        device.onRename = {
            asked.countDown()
            answers.await(20, TimeUnit.SECONDS)
        }
        handling.countDown()
        assertTrue(asked.await(20, TimeUnit.SECONDS), "setup: the rename was never sent")
        engine.dispatched()
        answers.countDown()

        assertDeviceFollows()
    }

    companion object {
        @JvmStatic
        fun quickMoves() = listOf(
            "mkdir c/c; mv a c/c/t; mv c/c/t/b c/c/a; mv c/c b",
            "mkdir a/t; mv a/b a/t/c; mv a/t a/b; mkdir a/b/c/c",
            "mkdir c/c; mv a c/c/b; mv c/c/b/b c/c/b/c; mv c/c/b c/a",
            "mkdir t; out a; in t/t; mv t/t/b c/t",
            "mv a c/a; mkdir b; mv c b/a; mv b/a/a/b b/t",
            "mv a c/a; mv c b; mv b/a/b c; mv b c/a",
            "mv a c/a; out c; in b; mv b/a/b b/c",
            "mv a c/c; mv c b; mv b/c/b b/c/c; mv b/c c",
            "mv a c/c; mv c/c/b c/c/a; mv c/c a; mv a/a c/b",
            "mv a c/c; out c; in a; mv a/c/b a/c/c",
            "mv a/b c/b; out a; mv c/b b; in c/b",
            "mv a/b c/t; out c; mkdir t; in t/t; mv t/t/t a/a",
            "out a; in c/b; mkdir c/b/a; mv c/b/b c/b/a/a; mv c/b/a c/b/b",
            "out a; in c/c; mv c/c/b c/c/t; mv c a",
            "out a; in c/t; mv c/t/b b; mkdir c/t/b",
            "out a; in c/t; mv c/t/b c/a; mv c b",
            "out a; in t; mkdir c/b; mv t/b c/b/t; mv t c/b/t/t",
            "out a; mkdir c/b; in c/b/c; mv c/b/c/b c/c",
            "out a; mkdir c/t; in c/t/c; mv c/t/c/b c/c; mkdir c/t/c/t",
            "out a; mkdir t; in t/b; mv t/b/b c/a; mv t/b c/c",
            "out a; mv c a; in t; mv t/b a/b",
            "out a; mv c b; in b/a; mv b/a/b b/t",
            "out a; mv c b; in b/c; mv b/c/b a",
            "out a; mv c t; in t/a; mv t/a/b c",
            "out a/b; mv a c/t; mv c b; mv b/t b/b; in b/t",
            "out c; mv a b; mv b/b b/t; in b/b; mv b/t b/b/a",
            "out c; mv a/b a/a; in a/c; mkdir a/b; mv a/c a/b/a",
        ).flatMap { steps -> Heard.entries.filterNot { it == Heard.AS_IT_HAPPENS && steps in keptOnceHeard }.map { Arguments.of(steps, it) } }

        /**
         * Heard at once, the folder moved out in these is still away as another takes its name, or that of the folder it
         * was in: what only the device holds of it is kept there then, and said.
         */
        private val keptOnceHeard = setOf(
            "out a; mv c a; in t; mv t/b a/b",
            "out a/b; mv a c/t; mv c b; mv b/t b/b; in b/t",
        )
    }
}

/** The same cases on a provider whose document ids are paths, as external storage's are. */
class SafReplacedFolderPathIdTest : SafReplacedFolderTest() {
    // A getter: the base class builds its device before a subclass's own fields are set.
    override val pathIds get() = true
}
