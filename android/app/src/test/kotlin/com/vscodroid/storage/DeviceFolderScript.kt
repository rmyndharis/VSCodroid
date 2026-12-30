package com.vscodroid.storage

import android.os.FileObserver
import android.os.SystemClock
import io.mockk.every
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.LockSupport

/**
 * What programs do in a device folder, as a script: over an engine that opened the folder, a device held in memory, and
 * a kernel that tells the watches of it, by the identity of the folder it happens in, in order, and as late as the
 * script says. The steps, a semicolon between two of them:
 *
 * `mkdir d`, `write f text`, `rm f`, `rmr d` as `rm -r`, and `mv a b`; `out d n` moves a folder out of the device folder,
 * and `in n d` back into it. `remake d` is a `mkdir` that gives the folder the number of the last one removed, as Linux may.
 *
 * `hear` has the watches told of what happened. `handle` does too, and waits until the watcher's thread has dealt with
 * it; `sent` waits until the worker has sent what came of what was heard, and `settle` until nothing is left to do.
 * `drop 2` has the kernel lose the last two things that happened, and `lost` has the watcher learn that some were lost.
 *
 * `park` has the watcher's thread wait at what is heard from then on, until `unpark`. `busy` keeps the worker at a save,
 * `hold 2` at the second question it asks the provider from then on, and `hold create` as it is about to create a
 * document, until `go`. `release` ends the save alone, and `again` lets the worker on to the next question held at.
 * `at 3` stops the watcher's thread the third time it begins a watch or asks a folder for its tag: `unpark` and `stand`
 * wait for it to stand there, `on` lets it go on, and `on 2` until the second time from there.
 *
 * `die` ends the process at the next question to the provider, and `die rename`, `die create` or `die delete` as it is
 * about to do that: what a watcher's thread that waits has heard is written down then, and no more. `device a/f k` is
 * what the device is to hold by then.
 *
 * [held] is what the device holds at first: the path of an empty folder ends in a slash, a file's text is its path.
 */
internal class DeviceFolderScript(private val base: File, pathIds: Boolean, held: List<String>) : AutoCloseable {
    private val mirror = File(base, "0123456789ab").apply { mkdirs() }
    private val outside = File(base, "outside").apply { mkdirs() }

    /** The folders removed, which keep their numbers: Linux may give that of a deleted one to the next one made (`remake`). */
    private val removed = File(base, "removed").apply { mkdirs() }
    private val device = SafVirtualDevice(pathIds = pathIds)
    private val tags = FakeFolderTags()

    /** The engine's clock, which goes on only where the script waits for a window to close. */
    private val clock = AtomicLong(10_000)
    private val engines = ArrayList<SafSyncEngine>()
    private lateinit var engine: SafSyncEngine
    private var opens = 0

    /** What the person was told. */
    private val told: MutableList<String> = CopyOnWriteArrayList()

    // -- the kernel --

    private class Watch(val dir: File, val tell: (Int, String?) -> Unit)

    private val watches = ConcurrentHashMap<Any, Watch>()
    private val events = ArrayDeque<() -> Unit>()

    /** The watch by which the engine asks for word once all that was raised before has been told. */
    @Volatile private var fence: Watch? = null

    private fun watchOf(dir: File) = SafSyncEngine.directoryKeyOf(dir)?.let { watches[it] }

    private fun raise(watch: Watch?, event: Int, name: String) {
        if (watch != null) events += { watch.tell(event, name) }
    }

    private fun answerFence() {
        val asked = fence ?: return
        for (name in asked.dir.list().orEmpty().sortedBy { it.toLong() }) {
            while (events.isNotEmpty()) events.removeFirst()()
            asked.tell(FileObserver.CREATE, name)
        }
    }

    // -- threads held in the middle of something --

    private class Stop {
        private val left = AtomicInteger()
        @Volatile private var go = CountDownLatch(0)
        @Volatile var stands = false
            private set
        val armed get() = left.get() > 0

        fun at(count: Int) = left.set(count)

        /** Called by the thread at each place it can be held at. */
        fun reached() {
            if (left.get() > 1) left.decrementAndGet()
            else if (armed) {
                val until = CountDownLatch(1).also { go = it }
                stands = true
                left.set(0)
                until.await()
            }
        }

        fun goOn(count: Int = 0) {
            left.set(count)
            stands = false
            go.countDown()
        }

        /** The thread that stands here never goes on. */
        fun leave() {
            stands = false
            go = CountDownLatch(0)
        }
    }

    private class Ended : Error()

    private val sending = Stop()
    @Volatile private var heldAt: String? = null
    private val watching = Stop()
    private var save = CountDownLatch(0)
    private var parked = CountDownLatch(0)

    /** Whether the process has ended, its worker then, and what that is to do no more, or null for any question. */
    private var ended = false
    @Volatile private var dying: Thread? = null
    @Volatile private var last: String? = null
    private val dead = CountDownLatch(1)
    private val over = CountDownLatch(1)

    private fun onProviderAsked(call: String?) {
        val asking = Thread.currentThread()
        if (asking === dying && (last == null || last == call)) {
            dead.countDown()
            runCatching { over.await() }
            throw Ended()
        }
        if (asking === engine.session.worker && heldAt == call) sending.reached()
    }

    private fun onWatcher() {
        if (Thread.currentThread().name == "saf-observer-dispatch") watching.reached()
    }

    // -- the app --

    init {
        engine = prepare(device.install(File(base, "files").apply { mkdirs() }))
        every { SystemClock.elapsedRealtime() } answers { clock.get() }
        for (path in held) if (path.endsWith("/")) device.addDir(path) else device.addFile(path, path)
        open()
        settle()
        assertEquals(shown(), onDevice(), "precondition: the folder shows what the device holds")
    }

    /** What the device alone holds in a folder, by the folder's identity, and what it did in those removed since. */
    private val unread = folders().mapNotNull { dir -> unreadIn(dir)?.let { SafSyncEngine.directoryKeyOf(dir)!! to it } }
        .toMap(HashMap())
    private val unreadInRemoved = ArrayList<String>()

    init {
        device.onAsked = { onProviderAsked(null) }
        device.onCreate = { onProviderAsked("create") }
        device.onRename = { onProviderAsked("rename") }
        device.onDelete = { onProviderAsked("delete") }
    }

    private fun prepare(engine: SafSyncEngine) = engine.apply {
        folderTags = object : FolderTags by tags {
            override fun read(dir: File): String {
                onWatcher()
                return tags.read(dir)
            }
        }
        directoryWatchFactory = { dir, tell ->
            object : OpenWatch {
                private var key: Any? = null

                // The kernel has one watch for a folder: a second takes the place of the first, and ends for both.
                override fun start() {
                    onWatcher()
                    key = SafSyncEngine.directoryKeyOf(dir)?.also { watches[it] = Watch(dir, tell) }
                }

                override fun stop() {
                    key?.let(watches::remove)
                }
            }
        }
        onKeptOnDevice = { file, _, _ -> told += "kept ${nameOf(file)}" }
        onDeleteRefused = { told += "refused ${nameOf(it)}" }
        onDeleteBusy = { told += "busy ${nameOf(it)}" }
        onWriteBackFailed = { told += "only in the app ${nameOf(it)}" }
        onUploadIncomplete = { dir, _, _ -> told += "incomplete ${nameOf(dir)}" }
        onLocalCopiesPreserved = { files -> told += "copies ${files.map(::nameOf)}" }
        onDeviceCopiesPreserved = { files -> told += "device copies ${files.map(::nameOf)}" }
        monotonicClock = { clock.get() }
        processToken = "process-${++opens}"
        engines += this
    }

    private fun open() {
        runBlocking { engine.initialSync(device.treeUri, mirror, recordChanges = true) { _, _ -> } }
        engine.startWatching(mirror, device.treeUri)
        engine.eventQueue = EventQueueProbe(
            File(base, "fence"),
            { dir, tell ->
                object : OpenWatch {
                    override fun start() {
                        fence = Watch(dir, tell)
                    }

                    override fun stop() = Unit
                }
            },
            engine::onEventsLost,
        )
    }

    private fun await(what: String, condition: () -> Boolean) = assertTrue(
        awaitTrue(20_000) {
            answerFence()
            LockSupport.unpark(engine.session.worker)
            condition()
        },
        what,
    )

    private fun handled(): CountDownLatch =
        CountDownLatch(1).also { engine.session.dispatchObserverEvent(engine.observerQueueCapacity, it::countDown) }

    private fun handle() = handled().let { behind -> await("what was heard was never handled") { behind.count == 0L } }

    /** Whether the worker has nothing to do before the clock goes on, or was never started. */
    private fun resting() = engine.session.run {
        underway().isEmpty() && worker.let { it == null || it.state == Thread.State.TIMED_WAITING }
    }

    /** Whether the watcher's thread has not either. */
    private fun idle() = engine.session.run { !comparing && !overflowPending.get() } && resting()

    /** Whether it has nothing to do at all: no departure waits for its arrival either, and no name was left open. */
    private fun quiet() = idle() && engine.session.unsettled.isEmpty() && synchronized(engine.vanishedLock) {
        engine.vanishedDirectories.isEmpty() && engine.unclaimedDepartures.isEmpty()
    } && idle()

    /**
     * All that happened is heard, handled and sent, and the time a departure waits for its arrival is over: three times,
     * as one can lead to another.
     */
    private fun settle() {
        await("what the open found was never rescanned") { engine.replayOver() && engine.session.owed == null }
        repeat(3) {
            hear()
            handle()
            await("what was handled was never sent") { engine.session.underway().isEmpty() }
            clock.addAndGet(SafSyncEngine.RENAME_PAIR_WINDOW_MS * 2)
            await("the worker never came to rest", ::quiet)
        }
    }

    private fun hear() {
        while (events.isNotEmpty()) events.removeFirst()()
        if (sending.armed) await("the worker was never held") { sending.stands }
    }

    /** Whether the watcher's thread came to stand where it was to, before all was at rest again. */
    private fun stand(): Boolean {
        clock.addAndGet(SafSyncEngine.RENAME_PAIR_WINDOW_MS * 2)
        val behind = handled()
        await("the watcher neither stands nor rests") { watching.stands || behind.count == 0L && quiet() }
        return watching.stands
    }

    // -- the script --

    /** Whether the watcher's thread stood wherever [script] has it stand. */
    fun run(script: String): Boolean = script.split(';').map { it.trim() }.filter { it.isNotEmpty() }.all(::step)

    private fun step(step: String): Boolean {
        val words = step.split(' ')
        fun path(at: Int) = File(mirror, words[at])
        val count = words.getOrNull(1)?.toIntOrNull()
        when (words[0]) {
            "mkdir", "remake" -> path(1).let {
                assertTrue(if (words[0] == "mkdir") it.mkdir() else removed.listFiles()!!.maxBy { it.name.toInt() }.renameTo(it), step)
                tags.forget(it)
                raise(watchOf(it.parentFile), FileObserver.CREATE or SafSyncEngine.IN_ISDIR, it.name)
            }
            "write" -> path(1).let {
                if (it.createNewFile()) raise(watchOf(it.parentFile), FileObserver.CREATE, it.name)
                it.writeText(words[2])
                raise(watchOf(it.parentFile), FileObserver.MODIFY, it.name)
            }
            "rm", "rmr" -> remove(path(1))
            "mv" -> move(path(1), path(2))
            "out" -> move(path(1), File(outside, words[2]))
            "in" -> move(File(outside, words[1]), path(2))
            "hear" -> hear()
            "handle" -> {
                hear()
                handle()
            }
            "sent" -> {
                if (parked.count == 0L && !watching.stands) handle()
                await("what was handled was never sent") { engine.session.underway().isEmpty() }
            }
            "settle" -> settle()
            "device" -> assertEquals(words.drop(1), leavesOf(onDevice()), step)
            "drop" -> repeat(minOf(count!!, events.size)) { events.removeLast() }
            "lost" -> {
                hear()
                engine.onEventsLost()
            }
            "park" -> CountDownLatch(1).let {
                parked = it
                engine.session.dispatchObserverEvent(engine.observerQueueCapacity) { it.await() }
            }
            "unpark" -> {
                // Asked before the thread goes on: it can stand there by the next line.
                val stops = watching.armed
                parked.countDown()
                if (stops) return stand()
                handle()
            }
            "release" -> save.countDown()
            "again" -> sending.goOn(1)
            "busy" -> {
                val writing = CountDownLatch(1)
                val until = CountDownLatch(1).also { save = it }
                engine.documentRoom = {
                    writing.countDown()
                    until.await()
                    null
                }
                step("write busy v")
                hear()
                assertTrue(writing.await(20, TimeUnit.SECONDS), "the save never began")
            }
            "hold" -> {
                heldAt = if (count == null) words[1] else null
                sending.at(count ?: 1)
            }
            "go" -> {
                save.countDown()
                sending.goOn()
            }
            "at" -> watching.at(count!!)
            "stand" -> return stand()
            "on" -> {
                watching.goOn(count ?: 0)
                if (count != null) return stand()
            }
            "die" -> die(words.getOrNull(1))
            else -> error("no such step: $step")
        }
        return true
    }

    private fun move(from: File, to: File) {
        val left = watchOf(from.parentFile)
        val entered = watchOf(to.parentFile)
        assertFalse(to.exists(), "$to is there")
        val flag = if (from.isDirectory) SafSyncEngine.IN_ISDIR else 0
        assertTrue(from.renameTo(to), "$from cannot be moved to $to")
        raise(left, FileObserver.MOVED_FROM or flag, from.name)
        raise(entered, FileObserver.MOVED_TO or flag, to.name)
    }

    private fun remove(file: File) {
        val key = if (file.isDirectory) SafSyncEngine.directoryKeyOf(file) else null
        file.listFiles()?.sorted()?.forEach(::remove)
        val gone = if (key == null) file.delete() else file.renameTo(File(removed, "${removed.list()!!.size}"))
        assertTrue(gone, "$file cannot be removed")
        if (key != null) {
            watches.remove(key)
            unread.remove(key)?.let(unreadInRemoved::add)
        }
        raise(watchOf(file.parentFile), FileObserver.DELETE or if (key != null) SafSyncEngine.IN_ISDIR else 0, file.name)
    }

    private fun die(call: String?) {
        hear()
        // What a watcher's thread that waits has not come to is written down, and handled by nobody any more.
        val waits = parked.count > 0L || watching.stands
        when {
            parked.count > 0L -> parked = CountDownLatch(0)
            watching.stands -> watching.leave()
            else -> handle()
        }
        ended = true
        val then = clock.get()
        engine.monotonicClock = { then }
        last = call
        dying = engine.session.worker?.apply { setUncaughtExceptionHandler { _, _ -> } }
        save.countDown()
        sending.goOn()
        // At rest each time it was woken: it asks nothing more.
        var rounds = 0
        await("the process never ended") {
            rounds = if (idle() || waits && resting()) rounds + 1 else 0
            dead.count == 0L || rounds > 2
        }
        last = null
        engines -= engine
        // What a process holds goes with it.
        SafSyncEngine.uploadClaims.clear()
        SafSyncEngine.documentAccess.clear()
        SafSyncEngine.providerMutations.clear()
        SafSyncEngine.mirrorCopiesInFlight.clear()
        SafSyncEngine.inboundScratchPaths.clear()
        SafSyncEngine.mirrorAccess.clear()
    }

    // -- what comes of it --

    private fun nameOf(file: File) = file.toRelativeString(mirror)

    private fun treeOf(names: (String) -> List<String>, textOf: (String) -> String?) = sortedMapOf<String, String>().also {
        fun walk(folder: String) {
            for (name in names(folder)) {
                if (name == UNREAD) continue
                val path = if (folder.isEmpty()) name else "$folder/$name"
                val text = textOf(path)
                it[path] = text ?: "/"
                if (text == null) walk(path)
            }
        }
        walk("")
    }

    /** What the folder shows: a file with its text, a folder with a slash. */
    private fun shown() = treeOf(
        { File(mirror, it).list()!!.sorted() },
        { path -> File(mirror, path).takeIf { it.isFile }?.readText() },
    )

    private fun onDevice() = treeOf(device::childNames) { path ->
        assertEquals(1, device.count(path), "documents on the device at $path")
        if (device.find(path)!!.isDirectory) null else device.text(path)
    }

    /** The files and the empty folders of [tree], as [held] writes them. */
    private fun leavesOf(tree: Map<String, String>) = tree.keys.filter { path -> tree.keys.none { it.startsWith("$path/") } }
        .map { if (tree[it] == "/") "$it/" else it }

    private fun folders() = mirror.walkTopDown().filter { it.isDirectory && it != mirror }.toList()

    private fun unreadIn(folder: File) = device.text("${nameOf(folder)}/$UNREAD/HEAD")

    /**
     * The device holds what the folder shows, each folder with what the device alone holds in it, as soon as all is
     * sent, and after each of the next two opens, which leave the folder as it was. A folder that was removed stays on the
     * device at [kept] for what the device alone holds in it: the person is told, and the next open brings it back.
     */
    fun assertDeviceFollows(kept: String? = null) {
        val shown = shown()
        val alone = folders().associateTo(sortedMapOf()) { nameOf(it) to unread[SafSyncEngine.directoryKeyOf(it)] }
        val wanted = shown.toSortedMap()
        if (kept != null) {
            wanted[kept] = "/"
            alone[kept] = unreadInRemoved.single()
        }
        fun check(after: String) {
            assertEquals(wanted, onDevice(), "what the device holds $after")
            val held = wanted.filterValues { it == "/" }.keys.associateWith { device.text("$it/$UNREAD/HEAD") }
            assertEquals(alone, held.toSortedMap(), "what the device alone holds $after")
        }
        if (!ended) {
            settle()
            assertEquals(shown, shown(), "what the folder shows once all is sent")
            check("once all is sent")
            assertEquals(emptyList<File>(), folders().filter { watchOf(it)?.dir != it }, "folders nothing hears from")
        }
        for (after in listOf("after the next open", "after the open after that")) {
            if (engine in engines) shutDown(engine)
            events.clear()
            watches.clear()
            engine = prepare(SafSyncEngine(device.context))
            open()
            settle()
            assertEquals(wanted, shown(), "what the folder shows $after")
            check(after)
        }
        assertEquals(listOfNotNull(kept?.let { "kept $it" }), told)
    }

    private fun shutDown(engine: SafSyncEngine) {
        engine.eventQueue = null
        engine.shutdown()
        engine.session.worker?.join(20_000)
    }

    override fun close() {
        watching.goOn()
        sending.goOn()
        parked.countDown()
        save.countDown()
        over.countDown()
        // One that asked nothing more waits for work: only an interrupt ends it.
        dying?.run {
            repeat(200) {
                if (isAlive) interrupt()
                join(100)
            }
        }
        engines.asReversed().forEach(::shutDown)
    }

    private companion object {
        /** A folder whose contents the app never reads, so what a folder holds in it is on the device alone. */
        const val UNREAD = ".git"
    }
}
