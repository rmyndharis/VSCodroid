package com.vscodroid.service

import android.app.ActivityManager
import android.content.Context
import android.system.OsConstants
import com.vscodroid.setup.commentsBlanked
import com.vscodroid.util.Environment
import com.vscodroid.util.Logger
import com.vscodroid.util.PortFinder
import com.vscodroid.util.ServerLog
import com.vscodroid.util.StorageManager
import kotlinx.coroutines.delay
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.io.Reader
import java.lang.ref.WeakReference
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.file.DirectoryStream
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.SecureDirectoryStream
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributeView
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.util.UUID
import java.util.WeakHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import androidx.core.content.edit

/** How one [ProcessManager.startServerOutcome] attempt resolved. */
internal enum class ServerStartOutcome {
    /** No server was spawned or adopted. */
    NOT_STARTED,

    /** A surviving editor server was adopted without spawning a fresh process. */
    ADOPTED,

    /** A fresh server process was spawned and accepted. */
    SPAWNED,
}

/**
 * Manages the Node.js server process lifecycle.
 *
 * Responsibilities:
 * - Starting and stopping the Node.js server process
 * - Health-checking the server -- see [isServerHealthy] for which endpoint and why
 * - Monitoring process liveness via a watchdog thread
 * - Streaming stdout/stderr output for diagnostics
 *
 * This class does NOT handle restart logic or Android service concerns;
 * those belong to [NodeService].
 */
class ProcessManager internal constructor(
    private val context: Context,
    private val isolatedGateway: EditorGateway?,
) {
    constructor(context: Context) : this(context, null)

    private val editorGateway get() = isolatedGateway ?: EditorGateway.instance

    private val tag = "ProcessManager"

    /** Where the server's own output is kept for a bug report to pick up, fed by [startOutputReader]. */
    private val serverLog = ServerLog(File(Environment.getLogsDir(context), "server.log"))

    /**
     * The spawned bootstrap, and the thread watching it.
     *
     * Volatile for the same reason as the flags below: both are written on
     * whichever thread called [startServer], which `NodeService.launchServer`
     * puts on `Dispatchers.IO`, and both are read and written by [stopServer],
     * which runs on the thread `NodeService.shutdown` starts for the
     * notification's Stop, and on the main thread from `Service.onDestroy`.
     * Without it the second stop
     * that `NodeService.shutdown` documents as the reaper for a process spawned
     * inside its own window has no happens-before edge to that write, so it can
     * read null over a live process and leave Node running with no service and no
     * watchdog behind it.
     */
    @Volatile
    private var serverProcess: Process? = null
    // Selected backend owner, including an adoption proof in flight; guarded by readinessLock.
    private var serverRunId: String? = null
    @Volatile
    private var watchdogThread: Thread? = null

    /** The thread asking a ready, spawned server whether it still answers; see [startHealthWatch]. */
    @Volatile
    private var healthWatchThread: Thread? = null

    /**
     * The process the health watch ended because it had stopped answering, or null.
     *
     * Read by [startWatchdog] when that process exits, to report [ENDED_WHEN_SILENT] and not the status
     * the bootstrap exits with: a wedged editor ignores the SIGTERM and is SIGKILLed, so the bootstrap
     * leaves with 137, which `heapKillsAfter` charges to a user's raised heap ceiling. We ended it;
     * the ceiling did not.
     */
    @Volatile
    private var endedWhenSilent: Process? = null

    /**
     * How long the server that was last ended for its silence, or lost, had not answered: time its process
     * lived and served nobody, which its uptime must not be credited with. See `NodeService.handleServerCrash`.
     */
    @Volatile
    internal var silentForMs = 0L

    /**
     * The epoch [healthWatchThread] was started for, guarded by [readinessLock]: [probeReadiness] can
     * publish readiness more than once for one run, and one watch is enough.
     */
    private var healthWatchEpoch = -1

    /**
     * The public origin port, fixed once the application gateway binds.
     *
     * Volatile for the same reason as the fields either side of it, and it was
     * the one that missed out. It is written on whichever thread called
     * [startServer] and read from three others: the main thread through
     * `NodeService.getPort()` and the URL the WebView is pointed at, and both
     * background watches through [probeVersion]. An int write is already atomic
     * on the JVM, so the annotation is not about tearing; it is about the write
     * being SEEN, and a reader that misses it asks its question about zero.
     */
    @Volatile
    private var _port: Int = 0
    @Volatile
    private var isShuttingDown = false

    // Volatile for the same reason isShuttingDown is: the watchdog thread clears
    // it when the process exits, while the main thread reads it to decide whether
    // to navigate the WebView.
    @Volatile
    private var _isReady = false

    /**
     * How many times readiness has been cleared, so a probe can tell whether it
     * was cleared while it was asking.
     *
     * [probeReadiness] blocks for as long as its HTTP timeouts allow, and the
     * writers that clear readiness run on other threads, so without this the
     * later of the two writes wins and the probe is often the later one: it
     * received its 200, the server died a moment afterwards, and the true it then
     * records outlives the clear that was supposed to withdraw it.
     *
     * An epoch rather than a re-read of liveness on purpose. Liveness is what this
     * class is careful never to derive readiness from, and it would answer the
     * wrong thing here twice over: an adopted server has no process at all, and a
     * server this instance spawned and lost still leaves its dead [Process]
     * referenced. A counter says only "something withdrew readiness since you
     * started asking", which is exactly the question.
     *
     * [AtomicInteger] only for the read that is deliberately unlocked: the one
     * [probeReadiness] takes before its request goes out. The increment is not
     * why: it happens in exactly one place, [clearReadiness], and [readinessLock]
     * already serialises it against every other write.
     */
    private val readinessEpoch = AtomicInteger(0)

    /** Invalidates crash delivery when a stop or start supersedes the server. */
    internal val serverEpoch: Int get() = readinessEpoch.get()

    /**
     * What makes the epoch check and the write it guards one step.
     *
     * The epoch alone orders a probe against a clear, and that is only half of
     * the interleavings: two probes overlap here as readily as a probe and a
     * clear, because a launch that is superseded leaves its coroutine inside a
     * blocking [probeVersion] that cancellation cannot reach, and the attempt
     * that replaced it starts polling straight away. Without this, the loser
     * wrote true, compared, and wrote false over a readiness the WINNER had
     * already established and already announced, leaving [isReady] false for a
     * server that is serving with nothing left to re-derive it. The next
     * activity to bind then sits on the placeholder and no `onServerReady` is
     * ever coming.
     *
     * [readinessEpoch] stays an [AtomicInteger] rather than becoming a plain int
     * behind this, and the reason is the one read that is deliberately outside
     * it: [probeReadiness] takes the epoch BEFORE its request goes out, so that
     * read has to be safe on its own.
     */
    private val readinessLock = Any()

    private companion object {
        // Old service cleanup must finish before its replacement can adopt the same child.
        val startLock = Any()

        // A start that gives up a survivor and a stop that lands meanwhile reap the same editor. The
        // last look at the note and its removal are one step under this, so only one of them takes
        // it and signals. Held for that step alone: a stop must not wait out another reap's SIGTERM.
        val noteLock = Any()

        // Tracks which ProcessManager instance currently owns each live backend runId so a retiring
        // instance's background destroy/reap cannot withdraw, unlink, or signal a run adopted by a
        // replacement service instance. Guarded by runOwnerLock (leaf lock ordered after
        // readinessLock and before gateway.lock) so ownership checks and gateway select/withdraw
        // transitions stay atomic.
        val runOwnerLock = Any()
        val activeRunOwners = HashMap<String, WeakReference<ProcessManager>>()

        // Tracks which ProcessManager instance bound or inherited each gateway's current listener
        // (keyed per EditorGateway and its listenersOpened count) so an outgoing instance's
        // releaseAwayOrigin cannot tear down a temporary origin claimed by a replacement instance.
        val originOwnerLock = Any()
        val activeOriginOwners = WeakHashMap<EditorGateway, Pair<Long, WeakReference<ProcessManager>>>()
    }
    private var stopGeneration = 0L
    @Volatile
    private var ownedOriginListeners = -1L

    /**
     * Whether the server being served is one this instance found rather than
     * started.
     *
     * Volatile for the same reason the two above are: the watch thread clears it
     * when the adopted server stops answering, and the main thread reads it.
     *
     * There is no [Process] behind an adopted server, so everything that reasons
     * from `serverProcess` has to consult this too: the start guard, and
     * [stopServer], which reaps an adopted backend through its captured PID note.
     */
    @Volatile
    private var adopted = false

    /**
     * Whether the spawned private backend has still to report its expected listen path.
     *
     * Only the current process's exact run-path line clears this. A fresh keyed
     * proof separately authenticates its response before readiness publishes the token.
     * An adopted backend has already passed that proof and needs no new output line.
     */
    @Volatile
    private var listenUnreported = false

    /**
     * Whether [probeReadiness] has already said that the port is answering while
     * the process this start spawned has not reported binding it.
     *
     * The poll asks five times a second for thirty seconds and then goes on
     * asking, so an unthrottled line would be the whole of the log by the end of
     * it while saying nothing the first one did not. Cleared at each new spawn.
     */
    @Volatile
    private var unboundRefusalLogged = false

    /**
     * Whether the process the last [startServer] spawned was given a ceiling the
     * user chose that is above the one the device would otherwise have had.
     *
     * The only consumer is the kill latch in `NodeService.handleServerCrash`, and
     * what it is really recording is attribution: a SIGKILL only counts against a
     * user's number if that number is what the dead process was running with, and
     * only if that number could have caused the kill. [heapOverrideRaisesCeiling]
     * is the second half.
     *
     * Volatile for the same reason as the flags above: written on whichever thread
     * called [startServer], read from the service's main dispatcher.
     */
    @Volatile
    private var heapOverrideActive = false

    /**
     * The user's number, as [heapCeilingForDevice] took it, or null when the
     * ceiling was derived.
     *
     * The start summary names it beside the derived ceiling, and the service
     * captures it before charging a death on IO. Volatile because the service
     * reads it from a different thread than the one performing the start.
     */
    @Volatile
    private var heapOverrideAskedMb: Int? = null

    /**
     * Whether the last spawn ignored a user-chosen ceiling because its budget of
     * kills is spent.
     *
     * Derived at every spawn rather than remembered from the crash that spent the
     * budget, and that is what makes it self-clearing: [requestedHeapCeiling]
     * re-reads the value out of `settings.json` and the count out of preferences on
     * every start, and [heapKillsForValue] gives a value the user has since changed
     * a fresh count, so a repaired setting turns this off without anything having
     * to remember to.
     *
     * One start derives nothing because it spawns nothing: the adoption branch of
     * [startServer] clears this beside [heapOverrideActive], for the same reason
     * it clears that one. An adopted server was given its ceiling by a bootstrap
     * that is gone, so a value carried over from an earlier spawn in this instance
     * is not about the server being served.
     *
     * The reader runs earlier than the writer once per start, which is why
     * [stopServer] clears this too. `NodeService.onStartCommand` promotes to the
     * foreground before it decides to serve, so the first card of a start is
     * built ahead of the spawn that would set this; `announceReady` rebuilds it
     * afterwards, so the stale window is a few seconds of a card and nothing more.
     *
     * Volatile for the same reason as the flags above: written on whichever thread
     * called [startServer], read from the service's main dispatcher when the
     * notification is built.
     */
    @Volatile
    private var heapOverrideSuspendedNow = false

    /** The port the server is listening on. Only valid after [startServer] returns true. */
    val port: Int get() = _port

    /**
     * The home port this process had to start without, once, or 0.
     *
     * The page is then on another origin, so the settings, sign-ins and open
     * editors the workbench stored under home are not there. They are not lost
     * either: home is still the remembered port, and the next cold start, or a
     * start after [releaseAwayOrigin], tries it first.
     *
     * Kept by the gateway, which holds the origin for the life of the application
     * process, and not by this instance: a service the system recreates in the same
     * process makes a new manager, which starts on the origin already bound and
     * would otherwise have nothing to say. Set when a start binds the origin, once
     * per application process, so it is said once and not again for a restart or a
     * reload in the same process.
     */
    fun takeAwayFromHome(): Int = editorGateway.takeAwayFromHome()

    /**
     * Gives up a public origin this process bound only because home was busy.
     *
     * For a stop the person asked for. The gateway otherwise keeps its port for the
     * life of the application process, and Android keeps that process cached after
     * the service stops, so opening the editor again inherited the temporary port
     * instead of trying home. Home itself is never released here: it stays reserved
     * against other programs for as long as this process lives.
     */
    fun releaseAwayOrigin() {
        val gateway = editorGateway
        val home = PortFinder.rememberedPort(context)
        if (home <= 0) return
        synchronized(originOwnerLock) {
            val bound = gateway.boundPort ?: return
            if (bound == home) return
            val listeners = gateway.listenersOpened
            val owner = activeOriginOwners[gateway]
            val ownedByOther = owner != null && owner.first == listeners &&
                owner.second.get().let { it != null && it !== this }
            if (ownedByOther) return
            val expected = ownedOriginListeners
            if (expected > 0L && listeners != expected) return
            if (gateway.release(bound)) {
                _port = 0
                if (ownedOriginListeners == listeners) ownedOriginListeners = -1L
                if (owner != null && owner.first == listeners && owner.second.get() === this) {
                    activeOriginOwners.remove(gateway)
                }
                Logger.i(tag, "Released the temporary origin $bound; the next start tries $home again")
            }
        }
    }

    private fun isRunOwnedByOtherLocked(runId: String?): Boolean {
        if (runId == null) return false
        val owner = activeRunOwners[runId]?.get()
        return owner != null && owner !== this
    }

    private fun isRunOwnedByOther(runId: String?): Boolean = synchronized(runOwnerLock) {
        isRunOwnedByOtherLocked(runId)
    }

    private fun claimRunOwnerLocked(runId: String) {
        activeRunOwners.entries.removeIf { it.value.get() == null }
        activeRunOwners[runId] = WeakReference(this)
    }

    private fun claimRunOwner(runId: String) = synchronized(runOwnerLock) {
        claimRunOwnerLocked(runId)
    }

    private fun releaseRunOwnerIfOursLocked(runId: String?) {
        if (runId == null) return
        val existing = activeRunOwners[runId] ?: return
        val owner = existing.get()
        if (owner == null || owner === this) {
            activeRunOwners.remove(runId)
        }
    }

    private fun releaseRunOwnerIfOurs(runId: String?) = synchronized(runOwnerLock) {
        releaseRunOwnerIfOursLocked(runId)
    }

    private fun claimRunAndSelectBackend(gateway: EditorGateway, socket: File, runId: String) {
        synchronized(runOwnerLock) {
            claimRunOwnerLocked(runId)
            gateway.selectBackend(socket, runId)
        }
    }

    private fun withdrawBackendIfOwned(gateway: EditorGateway, runId: String) {
        synchronized(runOwnerLock) {
            if (!isRunOwnedByOtherLocked(runId)) {
                gateway.withdrawBackend(runId)
            }
        }
    }

    private fun releaseAndWithdrawBackendIfOwned(gateway: EditorGateway, runId: String) {
        synchronized(runOwnerLock) {
            if (!isRunOwnedByOtherLocked(runId)) {
                releaseRunOwnerIfOursLocked(runId)
                gateway.withdrawBackend(runId)
            }
        }
    }

    /**
     * Immediately withdraws this instance's backend from the gateway if no replacement
     * [ProcessManager] has taken ownership of the same run. Non-blocking; safe on main thread.
     */
    internal fun withdrawOwnedBackend() {
        val runId = synchronized(readinessLock) { serverRunId } ?: return
        withdrawBackendIfOwned(editorGateway, runId)
    }

    /**
     * Stops the server only if [readinessEpoch] still matches [expectedEpoch] atomically under
     * [readinessLock]. Returns `true` when this call claimed and stopped that epoch's server.
     */
    internal fun stopServerIfEpoch(expectedEpoch: Int): Boolean = stopServerInternal(expectedEpoch)

    /**
     * Gives back a temporary origin that a start refused by a stop bound itself.
     *
     * A start can be waiting to bind while Stop and [releaseAwayOrigin] run; it then
     * binds after them, finds itself stopped, and would leave the listener that the
     * stop meant to give up. That holds for a start that found a listener bound at its
     * beginning too: Stop may release that one before the bind, which then opens a new
     * listener on the same port. Whether the listener bound now was opened by this
     * start is read from the gateway's count of listeners opened, taken when the start
     * began ([listenersAtStart]); only starts open listeners, and [startLock] lets one
     * run at a time, so a count that moved since then moved in this start. Home is
     * kept, as everywhere: it stays reserved for the life of the process. A listener
     * this start did not open is left.
     */
    private fun releaseOriginOfRefusedStart(
        gateway: EditorGateway,
        listenersAtStart: Long,
        reason: String = "A stop refused this start",
        previousOriginOwner: Pair<Long, WeakReference<ProcessManager>>? = null,
    ) {
        val home = PortFinder.rememberedPort(context)
        synchronized(originOwnerLock) {
            val listeners = gateway.listenersOpened
            if (listeners == listenersAtStart) {
                val owner = activeOriginOwners[gateway]
                if (ownedOriginListeners == listeners) ownedOriginListeners = -1L
                if (owner != null && owner.first == listeners && owner.second.get() === this) {
                    if (previousOriginOwner != null && previousOriginOwner.first == listeners &&
                        previousOriginOwner.second.get() != null
                    ) {
                        activeOriginOwners[gateway] = previousOriginOwner
                    } else {
                        activeOriginOwners.remove(gateway)
                    }
                }
                return
            }
            val bound = gateway.boundPort ?: return
            if (bound == home) return
            if (gateway.release(bound)) {
                _port = 0
                if (ownedOriginListeners == listeners) ownedOriginListeners = -1L
                val owner = activeOriginOwners[gateway]
                if (owner != null && owner.first == listeners && owner.second.get() === this) {
                    activeOriginOwners.remove(gateway)
                }
                Logger.i(tag, "$reason; released the temporary origin $bound it had bound")
            }
        }
    }

    /**
     * Moves a start that followed a survivor to its recorded port, and did not adopt
     * it, back to home when home can be bound; answers false only when no origin can
     * be bound at all.
     *
     * The survivor's port is taken first because adoption needs it: the survivor was
     * started for that origin. Once it is not adopted (it fails the proof of this
     * build or of the run its note names, or it is gone) nothing ties the new editor
     * to that port, and serving it there would leave the session away from home with
     * nothing holding home. If home is taken between the check and the bind, the
     * start stays on the port it had.
     */
    private fun rebindAfterUnadoptedSurvivor(gateway: EditorGateway, home: Int, away: Int): Int {
        if (home <= 0 || away == home || !PortFinder.isPortAvailable(home) || !gateway.release(away)) return away
        synchronized(originOwnerLock) {
            val owner = activeOriginOwners[gateway]
            if (owner != null && owner.second.get() === this) {
                activeOriginOwners.remove(gateway)
            }
            ownedOriginListeners = -1L
        }
        _port = 0
        var rebound = 0
        for (port in listOf(home, away)) {
            try {
                rebound = gateway.bind(port)
                _port = rebound
                break
            } catch (_: IOException) {
            }
        }
        if (rebound == 0) {
            try {
                rebound = gateway.bind(PortFinder.getOrAllocatePort(context))
                _port = rebound
            } catch (e: IOException) {
                Logger.e(tag, "Could not reserve the editor origin again", e)
                serverLog.append("Could not reserve the editor origin: ${e.javaClass.simpleName}: ${e.message}")
                return 0
            }
        }
        synchronized(originOwnerLock) {
            if (gateway.boundPort == rebound) {
                val listeners = gateway.listenersOpened
                activeOriginOwners[gateway] = listeners to WeakReference(this)
                ownedOriginListeners = listeners
            }
        }
        gateway.noteAwayFromHome(if (rebound != home) home else 0)
        Logger.i(tag, "The editor recorded on $away was not adopted; starting on $rebound")
        return rebound
    }

    /**
     * The value the process whose kill is being charged was started with, or null when it carried none
     * of the user's: a server that was adopted rather than spawned, one that has been stopped, and one
     * given a ceiling that is not above what the device would have had anyway all answer null. Each
     * matters, because a crash attributed to a value the dead process never carried would spend the
     * user's budget on something they did not do.
     *
     * The direction is part of the question, not a detail of the answer. The only consumer is the kill
     * latch in `NodeService.chargeHeapOverride`, whose remedy is to ignore the user's number and fall
     * back to the derived one, and that remedy is only a remedy when the user's number was the larger
     * of the two. See [heapOverrideRaisesCeiling] for what a direction-blind flag cost.
     *
     * Asked about one server epoch, so the answer cannot belong to a replacement started meanwhile.
     */
    internal fun heapOverrideValueInEffect(epoch: Int): Int? = synchronized(readinessLock) {
        if (readinessEpoch.get() == epoch && heapOverrideActive) heapOverrideAskedMb else null
    }

    /**
     * Whether the ceiling in `settings.json` is currently being ignored.
     *
     * The counterpart to [heapOverrideValueInEffect] and not its negation: that one is
     * "the running server was given the user's number", this one is "the user has
     * a number and the last start refused to use it". Both are empty in the
     * ordinary case where nobody set anything.
     *
     * Exists because the suspension has no other lasting voice. It is raised once,
     * through `NodeService.chargeHeapOverride`, into a callback that is null with
     * no activity bound and into a record the very next `launchServer` clears, and
     * the suspension itself lasts until the user edits the value. So the answer is
     * put where a condition that outlives a toast belongs, on the foreground
     * notification, which stays up for as long as the condition does.
     */
    fun heapOverrideIgnored(): Boolean = heapOverrideSuspendedNow

    /**
     * Whether the server on the port was adopted rather than started here.
     *
     * Exposed so callers can distinguish "we have a server" from "we control the
     * server", which are the same question only while we started it.
     */
    fun isAdopted(): Boolean = adopted

    /** The editor server note readiness was last announced for, null before. */
    @Volatile
    private var announcedEditorNote: String? = null

    /** Whether the last adoption found the editor server [announcedEditorNote] names. */
    @Volatile
    private var adoptedAnnouncedServer = false

    /**
     * Records which editor server readiness is being announced for. `NodeService`
     * calls it on every announcement, spawned or adopted, so the next adoption can
     * tell a survivor of the page's own server from some other child. Use the
     * identity published with readiness, since the disk note may already name a replacement.
     */
    fun markReadyAnnounced() {
        synchronized(readinessLock) {
            if (_isReady) announcedEditorNote = serverEditorNote
        }
    }

    /**
     * Whether the server now ready is the very editor server readiness was last
     * announced for, reached again by adopting it after its bootstrap died.
     *
     * The page loaded against that server is still connected to it: a SIGKILLed
     * `server.js` takes nothing of its child with it. Reloading there restarts the
     * extension host and drops what has not been backed up, for a connection that
     * never broke. A different note, which names a child of a restart the page
     * never saw, answers false, because the page's own server is gone.
     */
    fun continuesAnnouncedServer(): Boolean = adopted && adoptedAnnouncedServer

    /** The bootstrap's note, or null when it cannot be read. */
    private fun recordedEditorNote(): String? = try {
        val note = File(Environment.getServerDir(context), EDITOR_PID_FILE)
        if (note.isFile) note.readText() else null
    } catch (_: Exception) {
        null
    }

    /**
     * Whether a server of ours is still there, spawned or adopted.
     *
     * The question every "is it merely slow" decision means to ask, and
     * [isRunning] answers it only for a server this instance spawned. An adopted
     * server has no [Process] at all, so `serverProcess?.isAlive` is false for one
     * that is serving perfectly well, and a caller bounded by that reads a healthy
     * adopted server as a dead one: `NodeService.launchOutcome` calls it
     * DIED_BEFORE_ANSWERING, which the crash path is supposed to own and which
     * nothing then retries, and `NodeService.awaitLateReadiness` leaves its loop on
     * the first turn.
     *
     * Not a readiness question and not a substitute for one. [isReady] is still
     * what decides whether the WebView may be pointed at the port; this only says
     * whether there is anything left whose answer could still change.
     */
    fun hasLiveServer(): Boolean = isRunning() || adopted

    /**
     * The connection token the server requires on every route except `/version`,
     * `/delay-shutdown`, `/callback` and the bounded `/vscodroid-server-proof/<nonce>`
     * challenge route, as held by the server this instance last saw become ready,
     * or null whenever it is not ready.
     *
     * Null while not ready because the port may be anyone's then: binding a
     * loopback port needs no permission, and everything that reads this sends the
     * value to that port. [probeReadiness] reads the file, under the same epoch as
     * the readiness it records, and [rotateConnectionToken] replaces it before
     * every spawn, so a token handed to whoever held the port while ours was down
     * authenticates against no server that comes back.
     *
     * The server decides what it accepts: with no connection-token flag on its
     * command line it reads the file [Environment.getConnectionTokenPath] names,
     * keeps content matching `[0-9A-Za-z_-]+`, and otherwise writes a new token
     * there with mode 0600.
     */
    val connectionToken: String?
        get() = if (_isReady) cachedToken else null

    @Volatile
    private var cachedToken: String? = null

    /** The current epoch's editor identity, guarded by [readinessLock]. */
    private var serverEditorNote: String? = null

    /**
     * Where `/proc` is mounted. A constant in production, and a `var` only so the
     * suite can point it at a fixture: the machines these tests run on have no
     * `/proc` at all, so a test for [portHeldByOurEditorServer] that used the real
     * path could only ever exercise the "process is gone" branch and would report
     * a passing adoption test while never adopting anything.
     */
    private var procDir = File("/proc")

    /**
     * How [killBootstrap] and [endEditorProcess] send SIGKILL. A `var` for the
     * same reason [procDir] is one: the suite runs on a JVM where `android.os.Process` is a
     * stub, so a test calling through to it could only ever assert that nothing happened.
     */
    internal var killRecordedProcess: (Int) -> Unit = { android.os.Process.killProcess(it) }

    /** How [endEditorProcess] sends the SIGTERM that comes first; a `var` for the same reason. */
    internal var terminateRecordedProcess: (Int) -> Unit = {
        android.os.Process.sendSignal(it, OsConstants.SIGTERM)
    }

    /**
     * The clock [waitForReady] measures its budget on, in nanoseconds, and
     * [endEditorProcess] its wait for a terminated editor.
     *
     * Monotonic, which is the whole requirement: the wall clock is corrected out
     * from under a running app and the poll's bound must not move with it. See
     * [waitForReady] for what a correction did to it.
     *
     * [System.nanoTime] rather than `SystemClock.elapsedRealtime`, which is what
     * `NodeService.awaitLateReadiness` uses for the same event. Both are immune to
     * a time correction, which is all this needs; they differ only over deep
     * sleep, and this poll runs for thirty seconds with the launch in front of the
     * user. What decides it is that this loop is reachable from the JVM suite,
     * where every `android.os` member is a stub that throws, and the bound is the
     * thing the suite has to be able to pin.
     *
     * A `var` for the same reason [procDir] is one, and not for a production
     * caller: a time correction cannot be staged from a test, so a fake clock is
     * the only way to show the loop is bounded by this and not by the wall.
     */
    internal var nanoClock: () -> Long = { System.nanoTime() }

    /**
     * How often a ready server is asked whether it still answers, by both watches. A `var` for the same
     * reason [nanoClock] is one: the suite cannot wait out [ADOPTED_WATCH_INTERVAL_MS] twice per case.
     */
    internal var watchIntervalMs: Long = ADOPTED_WATCH_INTERVAL_MS

    private data class AnchoredTokenPath(
        val root: Path,
        val parents: List<Path>,
        val leaf: Path,
    )

    private fun resolveAnchoredTokenPath(): AnchoredTokenPath? {
        val filesDir = context.filesDir
        val rawRoot = filesDir.toPath().toAbsolutePath().normalize()
        val canonicalRoot = try {
            filesDir.canonicalFile.toPath()
        } catch (_: IOException) {
            return null
        }
        if (Files.isSymbolicLink(rawRoot) || Files.isSymbolicLink(canonicalRoot)) return null
        val rawTokenPath = File(Environment.getConnectionTokenPath(context)).toPath()
        if (!rawTokenPath.isAbsolute) return null
        if (rawTokenPath.any { it.toString() == "." || it.toString() == ".." }) return null
        val target = rawTokenPath.normalize()
        val (anchorRoot, relative) = when {
            target != rawRoot && target.startsWith(rawRoot) -> rawRoot to rawRoot.relativize(target)
            target != canonicalRoot && target.startsWith(canonicalRoot) ->
                canonicalRoot to canonicalRoot.relativize(target)
            else -> return null
        }
        if (relative.nameCount < 1) return null
        if (!Files.isDirectory(anchorRoot, LinkOption.NOFOLLOW_LINKS)) return null
        val parents = (0 until relative.nameCount - 1).map { relative.getName(it) }
        return AnchoredTokenPath(anchorRoot, parents, relative.fileName)
    }

    private fun isAnchoredParentUnchanged(
        parent: SecureDirectoryStream<Path>,
        parentPath: Path,
    ): Boolean {
        val anchoredKey = parent.getFileAttributeView(BasicFileAttributeView::class.java)
            ?.readAttributes()
            ?.fileKey()
            ?: return false
        val pathAttrs = Files.readAttributes(
            parentPath,
            BasicFileAttributes::class.java,
            LinkOption.NOFOLLOW_LINKS,
        )
        return pathAttrs.isDirectory && pathAttrs.fileKey() == anchoredKey
    }

    private fun hasSingleHardLink(
        parent: SecureDirectoryStream<Path>,
        parentPath: Path,
        leaf: Path,
        anchoredLeafAttrs: BasicFileAttributes,
    ): Boolean {
        return try {
            val expectedKey = anchoredLeafAttrs.fileKey() ?: return false
            if (!isAnchoredParentUnchanged(parent, parentPath)) return false
            val unixAttrs = Files.readAttributes(
                parentPath.resolve(leaf),
                "unix:nlink,fileKey",
                LinkOption.NOFOLLOW_LINKS,
            )
            val nlink = (unixAttrs["nlink"] as? Number)?.toInt()
            nlink == 1 && unixAttrs["fileKey"] == expectedKey
        } catch (_: IOException) {
            false
        } catch (_: SecurityException) {
            false
        } catch (_: UnsupportedOperationException) {
            false
        } catch (_: IllegalArgumentException) {
            false
        }
    }

    private fun openOrCreateAnchoredSubdirectory(
        parent: SecureDirectoryStream<Path>,
        parentPath: Path,
        segment: Path,
    ): SecureDirectoryStream<Path> {
        fun readSegmentAttrs(): BasicFileAttributes? {
            val view = parent.getFileAttributeView(
                segment,
                BasicFileAttributeView::class.java,
                LinkOption.NOFOLLOW_LINKS,
            ) ?: throw IOException("File attribute view unavailable for token path segment: $segment")
            return try {
                view.readAttributes()
            } catch (_: NoSuchFileException) {
                null
            }
        }

        val existing = readSegmentAttrs()
        if (existing != null) {
            if (!existing.isDirectory) {
                throw IOException("Refusing non-directory token path segment: $segment")
            }
            try {
                return parent.newDirectoryStream(segment, LinkOption.NOFOLLOW_LINKS)
            } catch (_: NoSuchFileException) {
                // Removed between stat and open; fall through to create it.
            }
        }

        // Neither SecureDirectoryStream nor android.system.Os exposes mkdirat, so verify the
        // path still refers to the anchored parent directory before creating the segment.
        if (!isAnchoredParentUnchanged(parent, parentPath)) {
            throw IOException("Refusing directory creation under changed parent: $parentPath")
        }

        try {
            Files.createDirectory(parentPath.resolve(segment))
        } catch (_: FileAlreadyExistsException) {
            // Concurrent creation; re-check below that the segment is a real directory.
        }
        val created = readSegmentAttrs()
        if (created == null || !created.isDirectory) {
            throw IOException("Refusing non-directory token path segment: $segment")
        }
        return parent.newDirectoryStream(segment, LinkOption.NOFOLLOW_LINKS)
    }

    // Read only by [probeReadiness] and [rotateConnectionToken] / [startServer] off the main
    // thread, and kept in [cachedToken] until the next readiness replaces it: the getter is asked
    // on every intercepted request, and the workbench issues hundreds during a cold load.
    private fun readTokenFile(): String? {
        val anchored = resolveAnchoredTokenPath() ?: return null
        val streams = mutableListOf<DirectoryStream<Path>>()
        return try {
            val rootOpened = Files.newDirectoryStream(anchored.root).also { streams.add(it) }
            var current = rootOpened as? SecureDirectoryStream<Path> ?: return null
            for (segment in anchored.parents) {
                val segmentAttrs = current.getFileAttributeView(
                    segment,
                    BasicFileAttributeView::class.java,
                    LinkOption.NOFOLLOW_LINKS,
                )?.readAttributes() ?: return null
                if (!segmentAttrs.isDirectory) return null
                current = current.newDirectoryStream(segment, LinkOption.NOFOLLOW_LINKS)
                streams.add(current)
            }
            val attrs = current.getFileAttributeView(
                anchored.leaf,
                BasicFileAttributeView::class.java,
                LinkOption.NOFOLLOW_LINKS,
            )?.readAttributes() ?: return null
            if (!attrs.isRegularFile || attrs.size() > MAX_TOKEN_FILE_BYTES) return null
            current.newByteChannel(
                anchored.leaf,
                setOf(StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS),
            ).use { channel ->
                if (channel.size() > MAX_TOKEN_FILE_BYTES) return null
                val limit = MAX_TOKEN_FILE_BYTES.toInt()
                val buffer = ByteBuffer.allocate(limit + 1)
                while (buffer.hasRemaining()) {
                    if (channel.read(buffer) < 0) break
                }
                if (buffer.position() > limit) return null
                val bytes = ByteArray(buffer.position())
                buffer.flip()
                buffer.get(bytes)
                String(bytes, Charsets.UTF_8)
                    .let { if (it.endsWith("\r\n")) it.dropLast(2) else it.removeSuffix("\n") }
                    .takeIf { CONNECTION_TOKEN_PATTERN.matches(it) }
            }
        } catch (_: NoSuchFileException) {
            null
        } catch (e: Exception) {
            Logger.w(tag, "Could not read the connection token: ${e.message}")
            null
        } finally {
            streams.asReversed().forEach { runCatching { it.close() } }
        }
    }

    /**
     * Ensures a fresh, readable connection token is on disk before the server
     * spawns, and reports whether that token file can be read back.
     *
     * While our server is down the port can be bound by anything, and the page
     * and its cookie may have sent it the old token by then. A new one per spawn
     * makes what they sent worthless to the server that comes back.
     *
     * Rewritten in place when a single-link regular file already exists so no new
     * inode or block is needed on a tight partition. The app writes the token in
     * every case and the server never mints one: if the path is missing, a symbolic
     * or hard link, or could not be rewritten or read back, whatever sits there is
     * removed and a fresh UUID file is created with mode 0600. A link is never
     * written through, since truncating or rewriting through it would modify its
     * target.
     */
    private fun rotateConnectionToken(): Boolean {
        val anchored = resolveAnchoredTokenPath() ?: return false
        val freshToken = UUID.randomUUID().toString()
        val fresh = freshToken.toByteArray(Charsets.US_ASCII)
        val streams = mutableListOf<DirectoryStream<Path>>()
        return try {
            val rootOpened = Files.newDirectoryStream(anchored.root).also { streams.add(it) }
            var current = rootOpened as? SecureDirectoryStream<Path> ?: return false
            var currentPath = anchored.root
            for (segment in anchored.parents) {
                current = openOrCreateAnchoredSubdirectory(current, currentPath, segment)
                streams.add(current)
                currentPath = currentPath.resolve(segment)
            }
            var rotatedInPlace = false
            val leafAttrs = try {
                current.getFileAttributeView(
                    anchored.leaf,
                    BasicFileAttributeView::class.java,
                    LinkOption.NOFOLLOW_LINKS,
                )?.readAttributes()
            } catch (_: NoSuchFileException) {
                null
            }
            if (leafAttrs != null &&
                leafAttrs.isRegularFile &&
                hasSingleHardLink(current, currentPath, anchored.leaf, leafAttrs)
            ) {
                try {
                    val posixView = current.getFileAttributeView(
                        anchored.leaf,
                        PosixFileAttributeView::class.java,
                        LinkOption.NOFOLLOW_LINKS,
                    ) ?: throw IOException("POSIX attribute view unavailable for connection token")
                    posixView.setPermissions(TOKEN_FILE_PERMISSIONS)
                    current.newByteChannel(
                        anchored.leaf,
                        setOf(StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS),
                    ).use { channel ->
                        val buffer = ByteBuffer.wrap(fresh)
                        while (buffer.hasRemaining()) {
                            channel.write(buffer)
                        }
                        channel.truncate(fresh.size.toLong())
                    }
                    val postAttrs = posixView.readAttributes()
                    if (postAttrs.isRegularFile &&
                        postAttrs.fileKey() != null &&
                        postAttrs.fileKey() == leafAttrs.fileKey() &&
                        postAttrs.permissions() == TOKEN_FILE_PERMISSIONS
                    ) {
                        rotatedInPlace = true
                    } else {
                        Logger.w(tag, "Connection token attributes changed during in-place rewrite; replacing")
                    }
                } catch (e: IOException) {
                    Logger.w(tag, "Could not rewrite the connection token: ${e.message}")
                } catch (e: SecurityException) {
                    Logger.w(tag, "Could not rewrite the connection token: ${e.message}")
                } catch (e: UnsupportedOperationException) {
                    Logger.w(tag, "Could not rewrite the connection token: ${e.message}")
                }
            }
            val verifiedInPlace = rotatedInPlace && readTokenFile() == freshToken
            if (!verifiedInPlace) {
                try {
                    val currentLeafAttrs = try {
                        current.getFileAttributeView(
                            anchored.leaf,
                            BasicFileAttributeView::class.java,
                            LinkOption.NOFOLLOW_LINKS,
                        )?.readAttributes()
                    } catch (_: NoSuchFileException) {
                        null
                    }
                    if (currentLeafAttrs != null) {
                        try {
                            if (currentLeafAttrs.isDirectory) {
                                current.deleteDirectory(anchored.leaf)
                            } else {
                                current.deleteFile(anchored.leaf)
                            }
                        } catch (_: NoSuchFileException) {
                        }
                    }
                    val ownerOnly = PosixFilePermissions.asFileAttribute(TOKEN_FILE_PERMISSIONS)
                    current.newByteChannel(
                        anchored.leaf,
                        setOf(
                            StandardOpenOption.CREATE_NEW,
                            StandardOpenOption.WRITE,
                            LinkOption.NOFOLLOW_LINKS,
                        ),
                        ownerOnly,
                    ).use { channel ->
                        val buffer = ByteBuffer.wrap(fresh)
                        while (buffer.hasRemaining()) {
                            channel.write(buffer)
                        }
                    }
                } catch (e: IOException) {
                    Logger.w(tag, "Could not write the connection token: ${e.message}")
                    return false
                } catch (e: SecurityException) {
                    Logger.w(tag, "Could not write the connection token: ${e.message}")
                    return false
                } catch (e: UnsupportedOperationException) {
                    Logger.w(tag, "Could not write the connection token: ${e.message}")
                    return false
                }
            }
            if (verifiedInPlace) true else readTokenFile() == freshToken
        } catch (e: IOException) {
            Logger.w(tag, "Could not prepare the connection token directory: ${e.message}")
            false
        } catch (e: SecurityException) {
            Logger.w(tag, "Could not prepare the connection token directory: ${e.message}")
            false
        } finally {
            streams.asReversed().forEach { runCatching { it.close() } }
        }
    }

    // -- Callbacks --

    /**
     * Invoked on the watchdog thread when the server process exits unexpectedly.
     *
     * The thread matters to the receiver: `NodeService.setupProcessCallbacks()`
     * does nothing here but hand the exit code to its own scope, because the
     * state it needs to touch belongs to that scope's thread.
     *
     * This is the only callback of the pair that ever existed. A sibling named
     * `onServerRestarting` sat beside it with no assignment and no call site, and
     * `onServerReady` sat here too, a name [waitForReady]'s return value already
     * carried, and one shared with a live callback on `NodeService` that
     * `MainActivity` does assign. Two identically named callbacks in adjacent
     * layers, one of them dead, is a trap for whoever wires up the next one; both
     * are gone rather than documented as dead.
     */
    var onServerCrashed: ((exitCode: Int) -> Unit)? = null

    // -- Lifecycle --

    /**
     * Starts the Node.js server process.
     *
     * Resolves the port on the first call and keeps it for the lifetime of this
     * instance, builds the command line from [Environment] paths, spawns the
     * process, and begins output reading and watchdog monitoring.
     *
     * @return `true` if the process was spawned successfully, `false` on error or
     *         if a live process is already running.
     */
    fun startServer(canStart: () -> Boolean = { true }): Boolean {
        val generation = synchronized(readinessLock) { stopGeneration }
        return synchronized(startLock) { startServer(generation, canStart) } != ServerStartOutcome.NOT_STARTED
    }

    /**
     * Starts or adopts the Node.js server process and distinguishes a newly spawned process
     * from an adopted surviving editor server so callers know whether server-side state
     * (such as newly installed extensions) was reloaded.
     */
    internal fun startServerOutcome(canStart: () -> Boolean = { true }): ServerStartOutcome {
        val generation = synchronized(readinessLock) { stopGeneration }
        return synchronized(startLock) { startServer(generation, canStart) }
    }

    private fun startServer(generation: Long, canStart: () -> Boolean): ServerStartOutcome {
        // Liveness, not nullity: the crash path leaves the dead Process referenced,
        // so a null check here refused every automatic restart attempt (issue #3).
        //
        // `adopted` is the second half of the same question. There is no Process
        // behind an adopted server, so `isRunning()` answers false for one that is
        // serving perfectly well, and without this a restart would spawn a second
        // server onto a port the first still holds.
        synchronized(readinessLock) {
            if (generation != stopGeneration || !canStart()) return ServerStartOutcome.NOT_STARTED
            if (isRunning() || adopted) {
                Logger.w(tag, "Server already running")
                return ServerStartOutcome.NOT_STARTED
            }
            isShuttingDown = false
            clearReadiness()
        }
        // A server that is starting is not serving, and this is the assignment
        // that makes a restart honest: the flag survives in this instance across
        // restarts exactly as the port does, so leaving it set would report the
        // previous server's readiness for the new one during the seconds it takes
        // to bind.
        val runId = UUID.randomUUID().toString()
        val backendSocket = editorBackendSocket(context, runId) ?: run {
            Logger.e(tag, "The private editor socket is unavailable")
            return ServerStartOutcome.NOT_STARTED
        }
        val gateway = editorGateway
        val editorNote = recordedEditorNote()
        val recorded = editorNote?.let { runCatching { JSONObject(it) }.getOrNull() }
        val inheritedPort = gateway.boundPort
        val listenersAtStart = gateway.listenersOpened
        val home = PortFinder.rememberedPort(context)
        var candidatePort = inheritedPort ?: _port.takeIf { it > 0 } ?: home
        val recordedSocket = recorded?.let { recordedBackendSocket(it) }
        // An editor that outlived the application process is adopted on the port
        // it was recorded on. That is not home when its process found home busy,
        // and starting from home would neither adopt it nor end it: both compare
        // the note's port with this one. So this start continues there, and the
        // next one without a survivor goes home.
        val recordedPort = recorded?.optInt("port", 0) ?: 0
        var followedSurvivor = false
        if (inheritedPort == null && recordedSocket != null && recordedPort > 0 && recordedPort != candidatePort) {
            if (portHeldByOurEditorServer(editorNote, recordedPort)) {
                candidatePort = recordedPort
                followedSurvivor = true
            }
        }
        if (candidatePort == 0) candidatePort = PortFinder.getOrAllocatePort(context)

        // A legacy child owns TCP itself. End it before reserving the same WebView origin.
        if (inheritedPort == null && recorded != null && recordedSocket == null &&
            portHeldByOurEditorServer(editorNote, candidatePort)) {
            if (reapRecordedEditorServer("moving the editor behind its private transport", editorNote, candidatePort)) {
                portFreedByReap(candidatePort)
            }
        }
        // The origin this start bound, kept apart from _port: the release that follows the
        // notification's Stop clears that field under a running start, and the survivor's
        // note names this port and no other.
        var origin = 0
        var previousOriginOwner: Pair<Long, WeakReference<ProcessManager>>? = null
        if (inheritedPort != null) {
            synchronized(originOwnerLock) {
                if (gateway.boundPort == inheritedPort && gateway.listenersOpened == listenersAtStart) {
                    previousOriginOwner = activeOriginOwners[gateway]
                    activeOriginOwners[gateway] = listenersAtStart to WeakReference(this)
                    ownedOriginListeners = listenersAtStart
                }
            }
        }
        repeat(5) {
            if (origin > 0) return@repeat
            try {
                origin = gateway.bind(candidatePort)
                _port = origin
            } catch (e: IOException) {
                if (inheritedPort != null || it == 4) {
                    Logger.e(tag, "Could not reserve the editor origin", e)
                    serverLog.append("Could not reserve the editor origin: ${e.javaClass.simpleName}: ${e.message}")
                    releaseOriginOfRefusedStart(
                        gateway,
                        listenersAtStart,
                        "Could not reserve the editor origin",
                        previousOriginOwner,
                    )
                    return ServerStartOutcome.NOT_STARTED
                }
                if (recordedSocket != null) {
                    reapRecordedEditorServer("the public editor origin could not be retained", editorNote, candidatePort)
                }
                candidatePort = PortFinder.getOrAllocatePort(context)
            }
        }
        if (origin == 0) return ServerStartOutcome.NOT_STARTED
        synchronized(originOwnerLock) {
            if (gateway.boundPort == origin) {
                val listeners = gateway.listenersOpened
                if (activeOriginOwners[gateway]?.second?.get() !== this || activeOriginOwners[gateway]?.first != listeners) {
                    previousOriginOwner = activeOriginOwners[gateway]
                    activeOriginOwners[gateway] = listeners to WeakReference(this)
                }
                ownedOriginListeners = listeners
            }
        }
        if (inheritedPort == null) {
            // The first port an install binds is its home. A start that bound
            // another because home was busy keeps it for this process only, and
            // the person is told once: what the workbench stored under home is
            // not on this origin.
            if (home == 0) PortFinder.rememberHome(context, origin)
            gateway.noteAwayFromHome(if (home > 0 && home != origin) home else 0)
        }

        // The private backend may survive the application process, whose TCP listener did not.
        if (editorNote != null && recorded != null && recordedSocket != null &&
            portHeldByOurEditorServer(editorNote, origin)) {
            if (readTokenFile() == null) {
                reapRecordedEditorServer("the connection token is unreadable", editorNote, origin)
                if (synchronized(readinessLock) { isShuttingDown || generation != stopGeneration || !canStart() }) {
                    releaseOriginOfRefusedStart(gateway, listenersAtStart, previousOriginOwner = previousOriginOwner)
                    return ServerStartOutcome.NOT_STARTED
                }
            } else {
                val owner = recorded.optString("runId", "")
                // The reaps below run outside the lock, which [stopServer] takes, on the main thread
                // when `Service.onDestroy` calls it: each gives the editor up to REAP_TERM_GRACE_MS to
                // leave on its SIGTERM before it escalates.
                val claimStatus = synchronized(noteLock) {
                    synchronized(readinessLock) {
                        val stopped = isShuttingDown || generation != stopGeneration || !canStart()
                        when {
                            stopped -> -1
                            runCatching {
                                File(Environment.getServerDir(context), EDITOR_PID_FILE).readText()
                            }.getOrNull() != editorNote -> 0
                            else -> {
                                // Stop must be able to withdraw routing while the adoption proof is in flight.
                                val previousRunId = serverRunId
                                if (previousRunId != null && previousRunId != owner) {
                                    releaseRunOwnerIfOurs(previousRunId)
                                }
                                claimRunAndSelectBackend(gateway, recordedSocket, owner)
                                serverRunId = owner
                                1
                            }
                        }
                    }
                }
                if (claimStatus < 0) {
                    reapRecordedEditorServer("a stop landed before adoption", editorNote, origin)
                    releaseOriginOfRefusedStart(gateway, listenersAtStart, previousOriginOwner = previousOriginOwner)
                    return ServerStartOutcome.NOT_STARTED
                }
                if (claimStatus == 1) {
                    val stopped = {
                        synchronized(readinessLock) { isShuttingDown || generation != stopGeneration || !canStart() }
                    }
                    if (recordedServerIsServing(editorNote, origin, stopped) && readTokenFile() != null) {
                        synchronized(readinessLock) {
                            if (isShuttingDown || generation != stopGeneration || !canStart()) {
                                releaseAndWithdrawBackendIfOwned(gateway, owner)
                            } else {
                                adopted = true
                                adoptedAnnouncedServer = recordedEditorNote().let {
                                    it == editorNote && it == announcedEditorNote
                                }
                                clearReadiness()
                                serverProcess = null
                                serverRunId = owner
                                serverEditorNote = editorNote
                                listenUnreported = false
                                heapOverrideActive = false
                                heapOverrideSuspendedNow = false
                                startAdoptionWatch(editorNote)
                                return ServerStartOutcome.ADOPTED
                            }
                        }
                        reapRecordedEditorServer("a stop landed while it was being adopted", editorNote, origin)
                        releaseOriginOfRefusedStart(gateway, listenersAtStart, previousOriginOwner = previousOriginOwner)
                        return ServerStartOutcome.NOT_STARTED
                    }
                    releaseAndWithdrawBackendIfOwned(gateway, owner)
                    synchronized(readinessLock) {
                        if (serverRunId == owner) serverRunId = null
                    }
                    reapRecordedEditorServer("the private backend could not be adopted", editorNote, origin)
                    // A stop inside the adoption round trips also fails them; nothing is bound or spawned after it.
                    if (synchronized(readinessLock) { isShuttingDown || generation != stopGeneration || !canStart() }) {
                        releaseOriginOfRefusedStart(gateway, listenersAtStart, previousOriginOwner = previousOriginOwner)
                        return ServerStartOutcome.NOT_STARTED
                    }
                }
            }
        } else if (recorded != null && recordedSocket != null && recorded.optInt("pid", 0) > 0 &&
            Files.notExists(File(procDir, recorded.optInt("pid").toString()).toPath(), LinkOption.NOFOLLOW_LINKS)) {
            // Only confirmed process absence permits cleanup without sending a signal.
            StorageManager.deleteFile(recordedSocket, context.filesDir.parentFile)
        }
        // Not adopted: the adoption branch returned above when it adopted.
        if (followedSurvivor) {
            origin = rebindAfterUnadoptedSurvivor(gateway, home, origin)
            if (origin == 0) return ServerStartOutcome.NOT_STARTED
        }
        // A failed pid-note write leaves this owner only in memory. Retire it
        // before the next spawn replaces the identity Stop would need.
        if (editorNote == null) {
            val previousRunId = synchronized(readinessLock) { serverRunId }
            reapOwnedEditor(previousRunId, origin)
        }
        sweepOldRunSockets(backendSocket)
        unboundRefusalLogged = false
        // Below the adoption branch, which returned above: an adopted server holds
        // the token it started with in memory and must keep the file that names it.
        if (!rotateConnectionToken()) {
            Logger.e(tag, "Could not write a readable connection token")
            serverLog.append("Could not write a readable connection token")
            releaseOriginOfRefusedStart(
                gateway,
                listenersAtStart,
                "Could not write a readable connection token",
                previousOriginOwner,
            )
            return ServerStartOutcome.NOT_STARTED
        }
        Logger.i(tag, "Starting server on port $origin")

        // Ensure TMPDIR is a usable directory: Android may clear cache between
        // launches.
        //
        // `isDirectory` rather than `exists`, and the return value of `mkdirs` is
        // read rather than discarded. Both halves are the same mistake: the test
        // asked whether *something* was at that path while the code meant whether
        // a *directory* was, and they part company exactly when a file sits there,
        // at which point `mkdirs` cannot succeed and said so to nobody. This
        // path is TMPDIR and TMUX_TMPDIR for the server (Environment), so the
        // failure would surface later as temporary-file errors with no visible
        // connection to it.
        //
        // Not fatal to a start. A server with a broken TMPDIR is worse than one
        // with a working one and far better than none, and the log line is what
        // makes the eventual symptom traceable.
        val tmpDir = File(context.cacheDir, "tmp")
        if (!tmpDir.isDirectory && !tmpDir.mkdirs()) {
            Logger.w(tag, "Could not create TMPDIR at ${tmpDir.path}; " +
                "the server may fail on temporary files")
        }
        StorageManager.pruneTemporaryBytecode(context)
        StorageManager.removeLegacyPipCache(context)

        val nodePath = Environment.getNodePath(context)
        val serverScript = Environment.getServerScript(context)
        val env = Environment.buildProcessEnvironment(context, origin)

        // The bootstrap receives the public origin and private backend transport separately.
        // It forwards extensions-dir, user-data-dir, server-data-dir and logsPath,
        // and supplies the remaining editor flags.
        // From Code - OSS 1.150.0, server.main.ts honours --user-data-dir instead of
        // always deriving <server-data-dir>/data, so pass <userDataDir>/data explicitly
        // to keep token, Machine/settings.json, and User/ profiles at the established path.
        val heapMb = heapCeilingForDevice()
        val userDataDir = Environment.getUserDataDir(context)
        val command = listOf(
            nodePath,
            "--max-old-space-size=$heapMb",
            serverScript,
            "--host=127.0.0.1",
            "--port=$origin",
            "--socket-path=${backendSocket.path}",
            "--extensions-dir=${Environment.getExtensionsDir(context)}",
            "--user-data-dir=$userDataDir/data",
            "--server-data-dir=$userDataDir",
            "--logsPath=${Environment.getLogsDir(context)}",
            "--log=info"
        )

        return try {
            val processBuilder = ProcessBuilder(command).apply {
                environment().putAll(env)
                environment()["VSCODROID_SERVER_RUN_ID"] = runId
                redirectErrorStream(true)
                directory(context.filesDir)
            }
            if (synchronized(readinessLock) { isShuttingDown || generation != stopGeneration || !canStart() }) {
                releaseOriginOfRefusedStart(gateway, listenersAtStart, previousOriginOwner = previousOriginOwner)
                return ServerStartOutcome.NOT_STARTED
            }
            val spawned = processBuilder.start()
            try {
                spawned.outputStream.close()
            } catch (failure: IOException) {
                stopOwnedProcess(spawned, runId, origin)
                throw failure
            }
            // A stop that landed while this was spawning has to take the process
            // it could not see. [stopServer] runs on another thread (the stop thread
            // of `NodeService.shutdown`, or the main one from `Service.onDestroy`) and
            // reads `serverProcess`, which is still null everywhere above this line, so
            // a Stop pressed inside the few milliseconds `ProcessBuilder.start()`
            // takes destroys nothing and returns, and what it leaves behind is a
            // Node process with no foreground service tracking it and no watchdog
            // (this returns before either is started), serving a private socket
            // nothing routes to. The next cold start then finds it by its note and
            // either adopts it, which keeps the session and the working DNS proxy
            // that survivor carries, or reaps it.
            //
            // Read after the spawn rather than before it, because before it the
            // answer is meaningless: the window this closes opens at the spawn.
            val accepted = synchronized(readinessLock) {
                if (isShuttingDown || generation != stopGeneration || !canStart()) {
                    false
                } else {
                    val previousRunId = serverRunId
                    if (previousRunId != null && previousRunId != runId) {
                        releaseRunOwnerIfOurs(previousRunId)
                    }
                    claimRunAndSelectBackend(gateway, backendSocket, runId)
                    serverRunId = runId
                    serverProcess = spawned
                    // Publish the owner and its readers together so Stop captures one run.
                    listenUnreported = true
                    startOutputReader()
                    startWatchdog()
                    true
                }
            }
            if (!accepted) {
                Logger.i(tag, "A stop landed while the server was spawning; ending it again")
                stopOwnedProcess(spawned, runId, origin)
                releaseOriginOfRefusedStart(gateway, listenersAtStart, previousOriginOwner = previousOriginOwner)
                return ServerStartOutcome.NOT_STARTED
            }
            // The source is named, not only the number. A ceiling in a bug report
            // that could be either a derived value or a user's is a number nobody
            // can act on.
            //
            // What was asked for is named too, and only the word "clamped" is
            // conditional on it. The line used to say "clamped" for every honoured
            // override, including the common case where the request passed through
            // untouched, so a reader was told the app had reduced a number it had
            // not, with nothing to separate that from the case where it really had.
            val asked = heapOverrideAskedMb
            val ceilingSource = when {
                asked == null -> "derived from device RAM"
                asked == heapMb -> "user override"
                else -> "user override of ${asked}MB, clamped"
            }
            val summary =
                "Server process started with PID ${getServerPid()}, heap ceiling ${heapMb}MB " +
                    "($ceilingSource)"
            Logger.i(tag, summary)
            // And said twice on purpose. A bug report carries `server.log`, which
            // only [ServerLog] writes, while `Logger.i` reaches logcat and in a
            // release build stops there. Mirroring the one line makes the figure
            // reachable from the report, next to the server output it explains.
            // The output reader is already appending on its own thread by now;
            // each append is a separate open in append mode, so the line lands
            // whole either side of whatever the server has printed.
            serverLog.append(summary)
            ServerStartOutcome.SPAWNED
        } catch (e: Exception) {
            Logger.e(tag, "Failed to start server", e)
            // Mirrored into `server.log`, because this is the one failure that
            // otherwise writes nothing to it. Every other line in that file comes
            // from a process: the start summary above is written after the spawn,
            // and [startOutputReader] drains a pipe that only exists once there is
            // one. So a spawn that was refused left the file exactly as empty as a
            // server that had nothing to say, and the two are the ones a reader
            // most needs to tell apart. The message names the program and the
            // errno, which is what says whether the binary is missing.
            //
            // The class name as well as the message, because `message` is null on
            // plenty of throwables and the line would then read "Failed to start
            // server: null", which names nothing and looks like a bug in this
            // line rather than a report about the one above it.
            serverLog.append("Failed to start server: ${e.javaClass.simpleName}: ${e.message}")
            releaseOriginOfRefusedStart(gateway, listenersAtStart, "Failed to start server", previousOriginOwner)
            ServerStartOutcome.NOT_STARTED
        }
    }

    /**
     * Suspends until the server responds to a health check or the timeout elapses.
     *
     * Polls [probeReadiness] at [pollIntervalMs] intervals and answers with the
     * outcome. The answer is the whole contract: there is no readiness callback
     * here, because a suspending function that returns the result already told
     * the caller, and the one that used to sit here was assigned by nobody.
     *
     * The budget is measured on [nanoClock] and not on the wall clock, which is
     * the difference between a thirty-second poll and a poll that lasts thirty
     * seconds of whatever the clock happens to say. The wall clock is corrected
     * out from under a running app: NTP or NITZ lands as the network attaches,
     * which is precisely when a first launch after a boot is inside this loop, and
     * on a device whose RTC was materially wrong the step is large. Correcting
     * forward ended the poll without another probe, correcting backward kept the
     * launch coroutine in it long past the timeout, and the line below reported a
     * figure that was neither. The counterpart loop for the same event,
     * `NodeService.awaitLateReadiness`, has always used a monotonic source.
     *
     * @param timeoutMs  Maximum time to wait for the server to become ready.
     * @param pollIntervalMs  Interval between health check attempts.
     * @return `true` if the server became ready within the timeout.
     */
    suspend fun waitForReady(
        timeoutMs: Long = READY_POLL_TIMEOUT_MS,
        pollIntervalMs: Long = 200,
    ): Boolean {
        val startedAt = nanoClock()
        while (elapsedMsSince(startedAt) < timeoutMs) {
            if (probeReadiness()) {
                Logger.i(tag, "Server ready after ${elapsedMsSince(startedAt)}ms")
                return true
            }
            delay(pollIntervalMs)
        }
        Logger.e(tag, "Server failed to become ready within ${timeoutMs}ms")
        return false
    }

    /** Milliseconds since a [nanoClock] reading. */
    private fun elapsedMsSince(startNanos: Long): Long =
        TimeUnit.NANOSECONDS.toMillis(nanoClock() - startNanos)

    /**
     * Whether the recorded PID is an editor server this app started.
     *
     * Answered from a note the bootstrap left, not by asking the port holder.
     * That direction is the whole point, and the earlier version had it backwards:
     * it built `http://127.0.0.1:$port/?tkn=<token>` and treated any answer other
     * than 403 as proof of ownership. Two things were wrong with it, and the
     * second follows from the first.
     *
     * It handed the connection token to whoever held the port. Binding a loopback
     * port on Android needs no permission at all, so a process that has just taken
     * the port from a killed server is precisely the party that must not be given
     * the token, and it was given the token before anything about it was known.
     * The doc claimed the opposite ("a process that accepts it either is one of
     * ours or has read a file nothing outside this app can"), which is only true
     * of a test that asks the holder to PRODUCE the token; this one presented it.
     *
     * And "not a refusal" is not a test. 200, 302, 404 and 500 all passed it, so
     * anything that accepts a TCP connection and answers something was adopted,
     * after which readiness is a bare 200 from `/version`, and the WebView is
     * pointed at it with the bridge attached.
     *
     * So ownership is established where it is actually known. `assets/server.js`
     * writes the pid of the editor server it forked, with the port, into
     * app-private storage; this reads it back and checks the process is still
     * alive and still that server. Nothing is sent anywhere, and a stranger cannot
     * forge the answer, because the answer never leaves this app's own storage.
     *
     * Three ways this says no, all of them the safe direction: no note, a note for
     * a different port, or a pid that is gone or is now some other program. Each
     * falls through to the ordinary spawn, which is what happened before adoption
     * existed.
     *
     * What it does NOT establish is that the recorded process is the one holding
     * the socket, that would need /proc/net/tcp, which SELinux denies an app
     * outright (measured: untrusted_app against proc_net_tcp_udp returns an empty
     * mask). Nor does it establish that the recorded process ever held it: the
     * note is written at the fork, before the child has had the chance to listen
     * and whether or not it ever will.
     *
     * So this answers one question of the two, and [recordedServerIsServing]
     * answers the other before [startServer] adopts anything. This doc used to
     * end by calling the gap narrow and saying [startAdoptionWatch] caught what
     * fell through it; the watch does notice, and noticing is not catching,
     * it reports the server lost, the restart adopts the same note again, and the
     * budget is spent on a loop. Neither question is sufficient alone.
     */
    fun portHeldByOurEditorServer(capturedNote: String? = null, origin: Int = _port): Boolean {
        val note = File(Environment.getServerDir(context), EDITOR_PID_FILE)
        val recorded = try {
            if (!note.isFile) return false
            val contents = note.readText()
            if (capturedNote != null && contents != capturedNote) return false
            JSONObject(contents)
        } catch (e: Exception) {
            Logger.w(tag, "Could not read the editor server note: ${e.message}")
            return false
        }

        val pid = recorded.optInt("pid", 0)
        val port = recorded.optInt("port", 0)
        if (pid <= 0 || port != origin) {
            Logger.i(tag, "Editor server note does not describe port $origin; not adopting")
            return false
        }

        // /proc/<pid> is readable for this app's own processes, the same access
        // process-monitor.js already relies on, and unreadable for anyone
        // else's, so a pid that has been recycled into another app's process
        // reads as absent rather than as a match.
        val cmdline = try {
            File(File(procDir, pid.toString()), "cmdline").takeIf { it.isFile }?.readText()
        } catch (e: Exception) {
            null
        }
        if (cmdline == null) {
            Logger.i(tag, "Editor server $pid is gone; not adopting port $origin")
            return false
        }

        // The kernel separates argv with NULs; substring matching over the raw
        // bytes is enough and avoids caring how many arguments there are.
        val isOurServer = cmdline.contains(EDITOR_ENTRY_POINT)
        if (!isOurServer) {
            Logger.w(tag, "Pid $pid is no longer an editor server; not adopting port $origin")
        }
        return isOurServer
    }

    /**
     * Ends the editor server the note names, when it is still one of ours.
     *
     * The gap this closes: `assets/server.js` forwards SIGTERM to the editor server it
     * forked, but a SIGKILLed bootstrap forwards nothing and `fork()` sets no PDEATHSIG,
     * so the child outlives its parent. [stopServer] cannot end that one, because it holds
     * a `Process` handle only for a child it spawned itself. The survivor then keeps its
     * heap for the life of the app and counts against the 32-process limit
     * `assets/process-monitor.js` exists to stay under.
     *
     * Killing by a recorded pid has an obvious hazard: pids are recycled, so the process
     * at that number may no longer be the one the note described. Three things bound it,
     * and the first is doing most of the work:
     *
     *  - **The kernel refuses across uids.** `kill(2)` needs a matching uid, and every
     *    other app on the device runs as a different one, so a pid recycled outside this
     *    app cannot be killed here at all: the call fails rather than hitting a stranger.
     *    What remains reachable is this app's own processes, which is a much smaller set.
     *  - **The cmdline is re-read immediately before the signal**, so a pid recycled into
     *    one of our terminals or a language server does not match [EDITOR_ENTRY_POINT] and
     *    is left alone. The window between that read and the signal is what cannot be
     *    closed from userspace; it is microseconds wide and needs a recycle landing inside
     *    it onto another editor server of ours. The signal is a SIGTERM, and the SIGKILL
     *    that may follow it is preceded by the same read and a read of the run's id in its
     *    environment: see [endEditorProcess].
     *  - **The note is consumed either way**, so a pid this declines to kill is not
     *    reconsidered on the next call.
     *
     * A captured note also requires the same run identity in the process environment;
     * a replaced note or unreadable identity is left untouched.
     *
     * @return whether a process was signalled. False covers no note, a note for another
     *   port, a pid already gone, and a pid that is no longer an editor server.
     */
    internal fun reapRecordedEditorServer(reason: String, capturedNote: String? = null, origin: Int = _port): Boolean {
        val note = File(Environment.getServerDir(context), EDITOR_PID_FILE)
        val recorded = try {
            if (!note.isFile) return false
            val contents = note.readText()
            if (capturedNote != null && contents != capturedNote) return false
            JSONObject(contents)
        } catch (e: Exception) {
            Logger.w(tag, "Could not read the editor server note: ${e.message}")
            return false
        }
        val pid = recorded.optInt("pid", 0)
        val port = recorded.optInt("port", 0)
        if (pid <= 0 || port != origin) return false
        if (capturedNote != null) {
            val owner = recorded.optString("runId", "")
            val environment = try {
                File(File(procDir, pid.toString()), "environ").readText()
            } catch (_: Exception) {
                Logger.w(tag, "Could not verify editor server $pid ownership; leaving it alone ($reason)")
                return false
            }
            if (owner.isEmpty() || "VSCODROID_SERVER_RUN_ID=$owner" !in environment.split('\u0000')) {
                return false
            }
        }

        // Deliberately the last thing before the signal. Re-reading here rather than
        // trusting the check adoption already made is the whole mitigation: that one may
        // be minutes old, and this one is the only thing standing between a recycled pid
        // and a process of ours that has nothing to do with the editor.
        val cmdline = try {
            File(File(procDir, pid.toString()), "cmdline").takeIf { it.isFile }?.readText()
        } catch (e: Exception) {
            null
        }
        val recordedRunId = recorded.optString("runId", "").takeIf { it.isNotEmpty() }
        synchronized(noteLock) {
            if (isRunOwnedByOther(recordedRunId)) return false
            if (capturedNote != null && runCatching { note.readText() }.getOrNull() != capturedNote) return false
            note.delete()
        }
        if (cmdline == null) {
            Logger.i(tag, "Editor server $pid is already gone; nothing to reap ($reason)")
            return false
        }
        if (!cmdline.contains(EDITOR_ENTRY_POINT)) {
            Logger.w(tag, "Pid $pid is no longer an editor server; leaving it alone ($reason)")
            return false
        }
        return try {
            endEditorProcess(pid, recorded.optString("runId", ""))
            recordedBackendSocket(recorded)?.let { socket ->
                StorageManager.deleteFile(socket, context.filesDir.parentFile)
            }
            Logger.i(tag, "Ended the editor backend $pid for port $origin ($reason)")
            true
        } catch (e: Exception) {
            Logger.w(tag, "Could not end the editor server $pid: ${e.message}")
            false
        }
    }

    /** Wait briefly for a terminated legacy TCP backend to release the remembered origin. */
    private fun portFreedByReap(origin: Int = _port): Boolean {
        var waited = 0L
        while (true) {
            if (PortFinder.isPortAvailable(origin)) return true
            if (waited >= REAP_PORT_RELEASE_GRACE_MS) return false
            try {
                Thread.sleep(REAP_PORT_POLL_MS)
            } catch (e: InterruptedException) {
                // A stop landing inside the grace. Nothing here is worth holding
                // the interrupt for, and the honest answer for a port that has
                // not been seen free is that it is not.
                Thread.currentThread().interrupt()
                return false
            }
            waited += REAP_PORT_POLL_MS
        }
    }

    private fun recordedBackendSocket(note: JSONObject): File? {
        val expected = editorBackendSocket(context, note.optString("runId", "")) ?: return null
        return expected.takeIf { note.optString("socketPath", "") == it.path }
    }

    /**
     * Check build compatibility, then authenticate the current listener with a
     * fresh challenge keyed by the private run identity. A public version string
     * and a live recorded process alone do not establish ownership of a socket.
     * Older servers without the proof route decline adoption and are restarted.
     */
    private fun recordedServerIsServing(
        editorNote: String,
        origin: Int = _port,
        stopped: () -> Boolean,
    ): Boolean {
        // Answered first, because a build that cannot say what it is cannot
        // recognise itself on a port either. That is the fail-closed direction:
        // adoption is an optimisation, and declining it costs a spawn.
        val expected = bundledServerCommit()
        if (expected == null) {
            Logger.w(
                tag,
                "The packaged server records no commit, so nothing answering on port " +
                    "$origin can be identified as this build; spawning rather than adopting",
            )
            return false
        }

        // Asked as a running editor is watched before a recorded editor is given up on. This is reached
        // only for a live process whose command line names the editor, and the answer decides whether
        // the survivor, with the open editor and the terminals it keeps, is ended. A survivor is most
        // often busy, since what ends a bootstrap and not its editor is load, so silence is asked again
        // for up to SILENT_SERVER_LIMIT_MS while the process lives. An answer without the proof, or a
        // process that is gone, is given up after ADOPTION_PROBES asks, and a different build at once.
        val silentSince = nanoClock()
        var asked = 0
        while (true) {
            if (asked > 0) {
                try {
                    Thread.sleep(ADOPTION_PROBE_PAUSE_MS)
                } catch (_: InterruptedException) {
                    // A stop landing inside the pause: keep the interrupt, and decline as the stop will.
                    Thread.currentThread().interrupt()
                    return false
                }
            }
            asked++
            val served = probeVersion(origin)
            if (served != null && served != expected) {
                Logger.w(
                    tag,
                    "Port $origin is held by something reporting \"$served\" rather than this " +
                        "build's $expected; spawning rather than adopting it",
                )
                return false
            }
            if (served != null && provesRecordedRun(editorNote, origin)) return true
            if (asked < ADOPTION_PROBES) continue
            // A stop withdraws the backend, which a probe cannot tell from silence.
            if (served != null || stopped() || !portHeldByOurEditorServer(editorNote, origin)) break
            if (nanoClock() - silentSince >= TimeUnit.MILLISECONDS.toNanos(SILENT_SERVER_LIMIT_MS)) break
            if (asked == ADOPTION_PROBES) {
                Logger.w(
                    tag,
                    "The recorded editor on port $origin missed $asked asks while its process lives; waiting",
                )
            }
        }
        Logger.w(
            tag,
            "An editor server of ours is recorded on port $origin but nothing is " +
                "answering there as it; spawning rather than adopting it",
        )
        return false
    }

    /**
     * The commit the packaged server tree was built from, or null if it does not
     * say.
     *
     * The same file the server itself answers `/version` from: `server.js`
     * rewrites `product.json` on every start, but its overrides do not include
     * `commit`, so what is on disk is what the running server reports.
     *
     * Null covers an absent file, unreadable JSON, and a tree built without a
     * commit. All three mean the same thing here, that this build cannot be told
     * apart from anything else, and all three decline adoption rather than falling
     * back to accepting whoever answers.
     */
    private fun bundledServerCommit(): String? = try {
        File(Environment.getServerDir(context), REH_PRODUCT_FILE)
            .takeIf { it.isFile }
            ?.let { JSONObject(it.readText()).optString("commit") }
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
    } catch (e: Exception) {
        Logger.w(tag, "Could not read the packaged server's commit: ${e.message}")
        null
    }

    /**
     * Whether `http://127.0.0.1:{port}/version` answers 200.
     *
     * `/version` is answered before the connection-token check: the server handles
     * it and returns, then gates everything else, so this stays a pure liveness
     * probe and does not need the token.
     *
     * It also has to be `/version` rather than `/`. This accepted anything below
     * 500, which was fine while every route answered 200, and became wrong the
     * moment the server started requiring a token: `/` then answers 403, and a
     * readiness check that counts 403 as healthy reports a successful startup for
     * a server that will serve the user nothing but Forbidden.
     *
     * Liveness only, deliberately. [startAdoptionWatch] checks the adopted
     * process's identity separately before asking whether the port answers.
     * Which build answered is [probeVersion]'s business, and only adoption asks
     * it; [probeReadiness] settles ownership from the spawned process's own
     * output instead. An ordinary readiness poll runs every 200 ms for thirty
     * seconds and has no use for the answer.
     */
    fun isServerHealthy(): Boolean = probeVersion() != null

    /**
     * What `/version` answers, or null if the port did not answer 200.
     *
     * One request serves both questions the class asks of the port. Liveness only
     * needs the status, so [isServerHealthy] discards the body; adoption needs to
     * know which build answered, and reading it costs one more read on a socket
     * that is already open.
     *
     * Both headers and body share one monotonic deadline. A stranger holding the
     * port cannot extend a startup poll by sending a little before each timeout.
     */
    private fun probeVersion(origin: Int = _port): String? = probeBody("/version", origin)?.trim()

    private fun probeBody(path: String, origin: Int = _port): String? {
        if (origin <= 0) return null
        return try {
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(PROBE_TIMEOUT_MS)
            fun remainingMillis(): Int {
                val remaining = deadline - System.nanoTime()
                if (remaining <= 0) throw SocketTimeoutException("Probe deadline reached")
                return ((remaining + 999_999) / 1_000_000).toInt()
            }
            Socket().use { socket ->
                socket.connect(InetSocketAddress("127.0.0.1", origin), remainingMillis())
                // HTTP/1.0 asks Node for a close-delimited response, avoiding chunk framing.
                socket.getOutputStream().write(
                    "GET $path HTTP/1.0\r\nHost: 127.0.0.1:$origin\r\nConnection: close\r\n\r\n"
                        .toByteArray(Charsets.US_ASCII),
                )
                val input = socket.getInputStream()
                fun read(): Int {
                    socket.soTimeout = remainingMillis()
                    return input.read()
                }
                val header = StringBuilder()
                while (!header.endsWith("\r\n\r\n")) {
                    if (header.length >= 4096) return null
                    val byte = read()
                    if (byte < 0) return null
                    header.append(byte.toChar())
                }
                val lines = header.toString().split("\r\n")
                if (!Regex("HTTP/1\\.[01] 200(?: .*)?").matches(lines.first())) return null
                // Neither fixed route uses transfer encoding for an HTTP/1.0 request.
                if (lines.any { it.startsWith("Transfer-Encoding:", ignoreCase = true) }) return null
                val lengths = lines.filter { it.startsWith("Content-Length:", ignoreCase = true) }
                if (lengths.size > 1) return null
                val length = lengths.singleOrNull()?.substringAfter(':')?.trim()?.let {
                    it.toIntOrNull()?.takeIf { size -> size >= 0 } ?: return null
                }
                val body = ByteArray(VERSION_BODY_MAX_CHARS)
                var filled = 0
                val wanted = minOf(length ?: body.size, body.size)
                while (filled < wanted) {
                    val byte = read()
                    if (byte < 0) {
                        if (length != null) return null
                        break
                    }
                    body[filled++] = byte.toByte()
                }
                String(body, 0, filled, Charsets.US_ASCII)
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun readBounded(reader: Reader, maxChars: Int = VERSION_BODY_MAX_CHARS): String {
        val buffer = CharArray(maxChars)
        var filled = 0
        while (filled < buffer.size) {
            val read = reader.read(buffer, filled, buffer.size - filled)
            if (read < 0) break
            filled += read
        }
        return String(buffer, 0, filled)
    }

    private fun provesRecordedRun(editorNote: String, origin: Int = _port): Boolean = try {
        provesRun(JSONObject(editorNote).optString("runId", ""), origin)
    } catch (_: Exception) {
        false
    }

    private fun provesRun(runId: String, origin: Int = _port): Boolean {
        return try {
            if (runId.length !in 1..128) false else {
                val challenge = UUID.randomUUID().toString().replace("-", "")
                val actual = probeBody("/vscodroid-server-proof/$challenge", origin)?.trim() ?: return false
                val mac = Mac.getInstance("HmacSHA256")
                mac.init(SecretKeySpec(runId.toByteArray(Charsets.US_ASCII), "HmacSHA256"))
                val expected = mac.doFinal(challenge.toByteArray(Charsets.US_ASCII))
                    .joinToString("") { "%02x".format(it) }
                MessageDigest.isEqual(expected.toByteArray(Charsets.US_ASCII), actual.toByteArray(Charsets.US_ASCII))
            }
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Withdraws gateway routing and in-memory server ownership immediately so incoming
     * connections receive HTTP 503 instead of a 0-byte EOF, while keeping the public origin
     * bound so an in-place retry keeps the workbench's IndexedDB origin. Returns a blocking
     * cleanup action to reap any lingering bootstrap or surviving editor off the calling
     * thread, or null when nothing remains to reap.
     */
    fun withdrawForTerminalState(): (() -> Unit)? {
        val stoppingProcess: Process?
        val stoppingRunId: String?
        val stoppingWatchdog: Thread?
        val stoppingHealthWatch: Thread?
        val stoppingAdopted: Boolean
        val stoppingEditorNote: String?
        val stoppingPort: Int
        synchronized(readinessLock) {
            stopGeneration++
            isShuttingDown = true
            stoppingProcess = serverProcess
            stoppingRunId = serverRunId
            stoppingRunId?.let { withdrawBackendIfOwned(editorGateway, it) }
            stoppingWatchdog = watchdogThread
            stoppingHealthWatch = healthWatchThread
            stoppingAdopted = adopted
            stoppingEditorNote = serverEditorNote
            stoppingPort = _port
            serverProcess = null
            serverRunId = null
            watchdogThread = null
            healthWatchThread = null
            adopted = false
            heapOverrideActive = false
            heapOverrideSuspendedNow = false
            clearReadiness()
        }
        stoppingWatchdog?.interrupt()
        stoppingHealthWatch?.interrupt()
        if (stoppingProcess == null && !stoppingAdopted && stoppingRunId == null) return null
        return {
            synchronized(startLock) {
                // If Retry or a replacement service instance adopted the same run before this
                // cleanup ran, leave the live backend and its PID note untouched.
                val adoptedByReplacement = stoppingRunId != null && (
                    isRunOwnedByOther(stoppingRunId) ||
                        synchronized(readinessLock) { adopted && serverRunId == stoppingRunId }
                    )
                if (adoptedByReplacement) return@synchronized
                try {
                    if (stoppingAdopted) {
                        val reaped = stoppingEditorNote != null &&
                            reapRecordedEditorServer("server entered terminal state", stoppingEditorNote, stoppingPort)
                        if (!reaped && !isRunOwnedByOther(stoppingRunId)) {
                            reapOwnedEditor(stoppingRunId, stoppingPort)
                        }
                    }
                    if (stoppingProcess != null && !isRunOwnedByOther(stoppingRunId)) {
                        stopOwnedProcess(stoppingProcess, stoppingRunId, stoppingPort)
                    } else if (!stoppingAdopted && stoppingRunId != null && !isRunOwnedByOther(stoppingRunId)) {
                        reapOwnedEditor(stoppingRunId, stoppingPort)
                    }
                } finally {
                    releaseRunOwnerIfOurs(stoppingRunId)
                }
            }
        }
    }

    /**
     * Stops the server, waiting briefly for it to go before killing it.
     *
     * [isShuttingDown] is set first, and that is what keeps [startWatchdog]
     * quiet: the exit that follows is expected, so no crash callback fires and
     * nothing restarts the server behind this call. It was the one thing a
     * second, older copy of this documentation said that this one did not.
     *
     * The wait is short because it is paid on whichever thread calls this. The
     * Stop action on the notification runs it on a thread of its own
     * (`NodeService.shutdown`), so the screen keeps answering while it waits.
     * `Service.onDestroy` runs it on the main thread. There it is usually the
     * second stop of a server the first already ended, and costs a log line; when
     * the system destroys the service without a Stop it is the whole stop, and
     * input dispatched behind it waits, against a timeout of five seconds.
     *
     * Off the main thread, what keeps [killBootstrap] and the reap below
     * reachable is the notification card. `NodeService.shutdown` keeps the
     * service in the foreground until this has returned, and only then takes the
     * card down and stops the service (`stopEnded`), so the system does not cache
     * and freeze the process, or kill it, with the stop half done and Node
     * reparented to init. One stop runs without that protection: Stop on the card
     * the terminal state leaves (`stopServingRecoverably`), which is detached, and
     * a Stop never promotes the service (`startCommand`). Little is left to end
     * there, because the last server has already died: at most an editor server
     * its bootstrap left behind, which the reap finds by the run identity this
     * instance still holds. A Stop that had to start a new process for the
     * service, the old one reclaimed, holds no such identity and ends nothing; an
     * editor that outlived the reclaimed process is met by its note at the next
     * start, which adopts or reaps it.
     *
     * A second is enough because it is not the real mechanism: server.js
     * forwards SIGTERM to the editor server it forked (its own SIGTERM handler),
     * so a healthy shutdown finishes in milliseconds. The budget exists for a
     * server that has stopped responding to signals, and for that case the
     * forcible kill below is the answer rather than a longer wait.
     *
     * And the forcible kill reaches the bootstrap ONLY, which is what the reap
     * below it is for. [killBootstrap] ends it with a SIGKILL, which is not forwarded,
     * and `fork()` sets no PDEATHSIG, so an editor server nothing else signalled
     * outlives the stop still holding the port. Nothing clears the note naming it
     * either, because `assets/server.js` deletes that from the child's exit
     * handler: the state the stop leaves is exactly the orphan the adoption branch
     * of [startServer] exists for.
     *
     * A backstop, not the usual path, and reading it as the mechanism overstates
     * what it does. The SIGTERM above is answered by `assets/server.js`, whose
     * handler forwards it to the child and SIGKILLs that child
     * CHILD_KILL_AFTER_SIGTERM_MS later, well inside the budget here, so an
     * ordinary stop has already ended the editor server before the wait returns.
     * A bootstrap already dead before Stop also needs the backstop: its wait can
     * succeed while its editor child is still alive.
     */
    fun stopServer() {
        stopServerInternal(expectedEpoch = null)
    }

    private fun stopServerInternal(expectedEpoch: Int?): Boolean {
        val stoppingProcess: Process?
        val stoppingRunId: String?
        val stoppingWatchdog: Thread?
        val stoppingHealthWatch: Thread?
        val stoppingAdopted: Boolean
        val stoppingEditorNote: String?
        val stoppingPort: Int
        synchronized(readinessLock) {
            if (expectedEpoch != null && readinessEpoch.get() != expectedEpoch) return false
            stopGeneration++
            isShuttingDown = true
            stoppingProcess = serverProcess
            stoppingRunId = serverRunId
            stoppingRunId?.let { withdrawBackendIfOwned(editorGateway, it) }
            stoppingWatchdog = watchdogThread
            stoppingHealthWatch = healthWatchThread
            stoppingAdopted = adopted
            stoppingEditorNote = serverEditorNote
            stoppingPort = _port
            adopted = false
            heapOverrideActive = false
            heapOverrideSuspendedNow = false
            clearReadiness()
        }
        // Nothing of ours is running with the user's number after this, so a crash
        // report still on its way to the service must not be charged against it.
        // And the suspension with it, because the card that reports it is built
        // BEFORE the spawn that would derive it: `NodeService.onStartCommand`
        // promotes to the foreground to decide whether to serve at all, so the
        // first card of a start carries whatever the previous one left here.
        // Cleared at the stop, a start after one reports nothing until
        // `announceReady` rebuilds the card from a value this start actually read.
        Logger.i(tag, "Stopping server...")
        // The health watch is told first: a wedged editor is what it is waiting to end, and it need not
        // be the one to find the process already going.
        stoppingHealthWatch?.interrupt()
        if (isRunOwnedByOther(stoppingRunId)) {
            Logger.i(tag, "Skipping stop/reap: a replacement server manager now owns this backend")
        } else {
            try {
                if (stoppingAdopted) {
                    val reaped = stoppingEditorNote != null &&
                        reapRecordedEditorServer("service stopping", stoppingEditorNote, stoppingPort)
                    if (!reaped && !isRunOwnedByOther(stoppingRunId)) {
                        if (stoppingRunId != null) {
                            reapOwnedEditor(stoppingRunId, stoppingPort)
                        } else {
                            Logger.w(
                                tag,
                                "The server on port $stoppingPort was adopted, not started here, and could " +
                                    "not be ended from its recorded pid. It keeps running until the " +
                                    "system reclaims it.",
                            )
                        }
                    }
                }
                if (stoppingProcess != null && !isRunOwnedByOther(stoppingRunId)) {
                    stopOwnedProcess(stoppingProcess, stoppingRunId, stoppingPort)
                } else if (!stoppingAdopted && stoppingRunId != null && !isRunOwnedByOther(stoppingRunId)) {
                    // An adopted editor the watch declared lost keeps its run id and no longer counts as
                    // adopted: a Stop that lands in the restart backoff finds nothing above to end, and the
                    // editor, which stopped answering rather than died, kept running with its socket and its
                    // slot among the phantom processes.
                    reapOwnedEditor(stoppingRunId, stoppingPort)
                }
            } finally {
                releaseRunOwnerIfOurs(stoppingRunId)
            }
        }
        synchronized(readinessLock) {
            if (serverProcess === stoppingProcess && serverRunId == stoppingRunId) {
                serverProcess = null
                serverRunId = null
            }
            if (watchdogThread === stoppingWatchdog) watchdogThread = null
            if (healthWatchThread === stoppingHealthWatch) healthWatchThread = null
        }
        stoppingWatchdog?.interrupt()
        return true
    }

    private fun stopOwnedProcess(process: Process, runId: String?, origin: Int = _port) {
        try {
            process.destroy()
            val exited = process.waitFor(GRACEFUL_STOP_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            if (exited) {
                Logger.i(tag, "Server stopped with exit code ${process.exitValue()}")
            } else {
                Logger.w(tag, "Graceful shutdown timed out, force killing")
                killBootstrap(process)
            }
        } catch (e: Exception) {
            Logger.w(tag, "Shutdown failed, force killing", e)
            killBootstrap(process)
        }
        // Whatever the bootstrap did. One that answered the signal removed its note when
        // its child exited, and the reap finds nothing. One that left before its handler
        // ran (dead before Stop, or killed by the signal it had no handler for yet) left
        // the note and the child, and the reap ends that child by its run identity.
        reapOwnedEditor(runId, origin)
    }

    private fun reapOwnedEditor(runId: String?, origin: Int = _port) {
        if (runId == null) return
        // The note may first appear while the bounded bootstrap wait is running.
        val capturedNote = recordedEditorNote()?.takeIf {
            runCatching { JSONObject(it).optString("runId", "") == runId }.getOrDefault(false)
        }
        if (capturedNote != null &&
            reapRecordedEditorServer("its bootstrap could not stop it", capturedNote, origin)
        ) return
        reapUnrecordedEditor(runId)
    }

    private fun readProcFile(file: File, maxChars: Int): String? = try {
        file.reader().use { reader ->
            val text = readBounded(reader, maxChars)
            if (reader.read() < 0) text else null
        }
    } catch (_: Exception) {
        null
    }

    private fun reapUnrecordedEditor(runId: String) {
        try {
            val owned = mutableListOf<Int>()
            val uid = context.applicationInfo.uid
            if (uid <= 0) return
            val node = File(Environment.getNodePath(context)).canonicalPath
            val entry = File(Environment.getServerDir(context), "vscode-reh/out/server-main.js").canonicalPath
            val uidPattern = Regex("(?m)^Uid:\\s+(\\d+)")
            val started = System.nanoTime()
            Files.newDirectoryStream(procDir.toPath()).use { processes ->
                for (directory in processes) {
                    if (System.nanoTime() - started >= TimeUnit.MILLISECONDS.toNanos(REAP_SCAN_BUDGET_MS)) {
                        Logger.w(tag, "The owned editor check reached its time limit")
                        break
                    }
                    val pid = directory.fileName.toString().toIntOrNull()?.takeIf { it > 0 } ?: continue
                    val status = readProcFile(directory.resolve("status").toFile(), 4096) ?: continue
                    if (uidPattern.find(status)?.groupValues?.get(1)?.toIntOrNull() != uid) continue
                    val environment = readProcFile(directory.resolve("environ").toFile(), 131072) ?: continue
                    if ("VSCODROID_SERVER_RUN_ID=$runId" !in environment.split('\u0000')) continue
                    val arguments = readProcFile(directory.resolve("cmdline").toFile(), 16384)
                        ?.split('\u0000') ?: continue
                    if (arguments.firstOrNull()?.let { File(it).canonicalPath } != node ||
                        arguments.drop(1).firstOrNull { !it.startsWith('-') }
                            ?.let { File(it).canonicalPath } != entry
                    ) continue
                    owned += pid
                }
            }
            // Ended after the scan, so the wait each one gets is not taken from the scan's limit,
            // and each asked again whether it is this run's editor, since the scan.
            for (pid in owned) {
                if (isRunOwnedByOther(runId) || !editorStillRuns(pid, runId)) continue
                endEditorProcess(pid, runId)
                editorBackendSocket(context, runId)?.let { socket ->
                    StorageManager.deleteFile(socket, context.filesDir.parentFile)
                }
                Logger.i(tag, "Ended the owned editor $pid whose bootstrap left no usable note")
            }
        } catch (e: Exception) {
            Logger.w(tag, "Could not complete the owned editor check: ${e.javaClass.simpleName}")
        }
    }

    /**
     * Ends the editor server [pid] of [runId] with SIGTERM, and with SIGKILL only when it is
     * still that editor [REAP_TERM_GRACE_MS] later.
     *
     * The SIGTERM is for any handler in the editor server that has to run to end what the
     * server started; a SIGKILL runs none. An editor with no such handler dies of the SIGTERM
     * at once, and the wait costs one poll.
     *
     * The identity is read again before the SIGKILL, since the pid may have been freed while
     * this waited: a process that is gone, a zombie (which has no command line) and a pid
     * given to anything other than an editor stop naming [EDITOR_ENTRY_POINT], and a pid given
     * to an editor of another run stops carrying [runId] in its environment. An interrupt is
     * kept for the caller rather than cutting the wait short, which is bounded anyway.
     */
    private fun endEditorProcess(pid: Int, runId: String) {
        if (runId.isNotEmpty() && isRunOwnedByOther(runId)) return
        terminateRecordedProcess(pid)
        val started = nanoClock()
        var interrupted = false
        try {
            while (editorStillRuns(pid, runId)) {
                if (runId.isNotEmpty() && isRunOwnedByOther(runId)) return
                if (nanoClock() - started >= TimeUnit.MILLISECONDS.toNanos(REAP_TERM_GRACE_MS)) {
                    if (runId.isNotEmpty() && isRunOwnedByOther(runId)) return
                    killRecordedProcess(pid)
                    return
                }
                try {
                    Thread.sleep(REAP_TERM_POLL_MS)
                } catch (_: InterruptedException) {
                    interrupted = true
                }
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    private fun editorStillRuns(pid: Int, runId: String): Boolean {
        val process = File(procDir, pid.toString())
        return readProcFile(File(process, "cmdline"), 16384)?.contains(EDITOR_ENTRY_POINT) == true &&
            readProcFile(File(process, "environ"), 131072)?.split('\u0000')
                ?.contains("VSCODROID_SERVER_RUN_ID=$runId") == true
    }

    /**
     * Sweeps stale `e-<hash>.sock` run sockets under [Context.filesDir] while keeping
     * [currentBackendSocket] and any socket belonging to an `editor-server.pid` note whose
     * recorded pid has not been confirmed absent (or whose note cannot be parsed).
     */
    internal fun sweepOldRunSockets(currentBackendSocket: File) {
        val noteFile = File(Environment.getServerDir(context), EDITOR_PID_FILE)
        val keptSocketName = if (noteFile.isFile) {
            val recorded = runCatching { JSONObject(noteFile.readText()) }.getOrNull() ?: return
            val pid = recorded.optInt("pid", 0)
            val confirmedAbsent = pid > 0 &&
                Files.notExists(File(procDir, pid.toString()).toPath(), LinkOption.NOFOLLOW_LINKS)
            if (confirmedAbsent) {
                null
            } else {
                (recordedBackendSocket(recorded)
                    ?: editorBackendSocket(context, recorded.optString("runId", "")))?.name
            }
        } else {
            null
        }
        val parentRoot = context.filesDir.parentFile
        val entries = context.filesDir.listFiles() ?: return
        for (entry in entries) {
            val name = entry.name
            if (!RUN_SOCKET_NAME_REGEX.matches(name)) continue
            if (name == currentBackendSocket.name || name == keptSocketName) continue
            StorageManager.deleteFile(entry, parentRoot)
        }
    }

    /**
     * Ends a bootstrap that did not leave on the SIGTERM [Process.destroy] sent.
     *
     * On Android [Process.destroyForcibly] is [Process.destroy] again, a second SIGTERM,
     * and a bootstrap whose event loop has stopped answering signals survives both, so the
     * SIGKILL goes by pid. A pid that cannot be read, or a process that has gone since,
     * leaves it at the SIGTERM; a pid of 0 or below would signal a whole process group.
     */
    private fun killBootstrap(process: Process) {
        process.destroyForcibly()
        val pid = pidOf(process)?.takeIf { it > 0 && process.isAlive } ?: return
        killRecordedProcess(pid.toInt())
    }

    /**
     * The V8 heap ceiling for this device.
     *
     * Reading the device is the point: the flag was a literal 512 regardless of
     * whether the phone had 2 GB or 16 GB. On a small device that left no
     * headroom -- the flag caps the V8 heap, not process RSS, so the native
     * heap, ICU data and loaded addons all sit outside it, and what actually
     * ends the process is Android's low-memory killer, which does not read
     * flags. On a large device the extra RAM went unused.
     *
     * It reaches the worker hosts as well, which is worth writing down because
     * the code invites the opposite conclusion: the flag is on the command line
     * of the main isolate only, while the Extension Host and the Pty Host run as
     * `worker_threads` Workers, so handing it to them as a Worker resource limit
     * looks like a missing step. It is not one, twice over. Measured on Node
     * 22.17.1, which is a major behind the runtime that ships here:
     * `--max-old-space-size` is applied process-wide in V8, so a Worker created
     * with no resource limits at all still died at the ceiling, and a Worker given
     * an explicit, smaller limit ran past it to the ceiling instead, because the
     * command-line flag overrides `resourceLimits` rather than the other way
     * round. Separately, `fork()` passes the parent's `execArgv` on by default,
     * so the flag is already in `process.execArgv` at both places a host Worker
     * is created, and `workerAsChildProcess.ts` turns it into a resource limit
     * there. Adding a pass-through would change no number.
     *
     * READ THE PARAGRAPH ABOVE AS "EACH ISOLATE IS CAPPED AT THIS NUMBER", NOT AS
     * "THE ISOLATES SHARE ONE HEAP OF THIS SIZE". The word process-wide is about
     * where the flag applies, not about what is being divided, and taking it the
     * other way is what makes the arithmetic invisible: a Worker dying AT the
     * ceiling rather than at the ceiling minus what the main isolate already held
     * is what a per-isolate limit looks like. So the number MULTIPLIES rather than
     * divides. Today's 768 authorises about 768 in the bootstrap isolate, 768 in
     * the editor server's main isolate, 768 in the Extension Host worker, 768 in
     * the Pty Host worker and 768 in the still-forked file watcher. The forked
     * agent host would be a sixth; patch 0020 keeps it from starting on Android.
     * Anyone raising this number is taking a larger step than it looks, which is
     * the reason [heapOverrideMaxMb] is as conservative as it is.
     *
     * NOT THE ONLY V8 HEAP ON THE DEVICE, and this is the other thing the
     * number invites a reader to assume. `typescript-language-features` builds
     * tsserver's own `--max-old-space-size` from `typescript.tsserver.maxTsServerMemory`,
     * whose upstream default is 3072 with no reference to device RAM, and
     * tsserver is forked by the Extension Host so nothing here is on its path.
     * [tsServerMemoryCeilingMb] derives a limit from the RAM instead, and `server.js`
     * makes it the default of that setting, which a value of the user's still overrides.
     */
    private fun heapCeilingForDevice(): Int = try {
        val am = context.getSystemService(ActivityManager::class.java)
        val info = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        val totalMb = info.totalMem / 1_048_576
        val requested = requestedHeapCeiling(totalMb, am.isLowRamDevice)
        heapOverrideAskedMb = requested?.takeIf {
            heapOverrideHonoured(totalMb, am.isLowRamDevice, it)
        }
        // "was it taken and was it larger", not "was one present". See
        // [heapOverrideHonoured] for the first half and [heapOverrideRaisesCeiling]
        // for the second; the flag decides whose budget the next kill spends, and
        // both halves have to hold before it is the user's.
        heapOverrideActive = heapOverrideRaisesCeiling(totalMb, am.isLowRamDevice, requested)
        heapCeilingMb(totalMb, am.isLowRamDevice, requested)
    } catch (e: Exception) {
        // Reading it is not worth failing a start over, and the old literal is
        // the right thing to fall back to: it is what every device ran until now.
        heapOverrideActive = false
        heapOverrideAskedMb = null
        // Nothing was read, so nothing was suspended. Cleared alongside the two
        // above rather than left, for the reason they are: this instance survives
        // every restart, and a value carried over from an earlier start is not
        // about this one.
        heapOverrideSuspendedNow = false
        Logger.w(tag, "Could not read device memory, using the default ceiling: ${e.message}")
        HEAP_CEILING_DEFAULT_MB
    }

    /**
     * The ceiling the user has asked for, or null when there is none to honour.
     *
     * Read on every [startServer] rather than cached, and that placement is not an
     * accident: [ProcessManager] is constructed once in `NodeService.onCreate` and
     * lives for the whole service, which spans every crash restart, so a value
     * resolved in a field initialiser or a constructor would be frozen for longer
     * than the user would ever guess.
     *
     * Returns null in four cases that are deliberately not distinguished here,
     * because the answer to all four is the derived ceiling: no settings file, no
     * key in it, a value that is not a bare integer, and a value whose budget of
     * [HEAP_OVERRIDE_KILL_BUDGET] SIGKILLs is spent.
     *
     * The latch is consulted only for a request that RAISES the ceiling, which is
     * why this needs the device's numbers. Suspending a request that lowered it
     * would hand the device back a ceiling twice the size of the one the user
     * chose precisely because it was being killed, and it would do it on the
     * strength of kills the user's value cannot have caused. A device that already
     * carries a count recorded against a lowered value therefore finds that value
     * honoured again on the next start, rather than staying suspended over a count
     * nothing would ever add to.
     *
     * The write side of the latch lives here rather than beside the counter for a
     * reason worth keeping: recording the value SEEN at the moment it is honoured
     * is what lets [heapKillsForValue] tell a value that has been killing this
     * device from one the user has since changed. Written with `commit()` and not
     * `apply()`, on IO where this already runs, because the very next thing this
     * record has to survive is a SIGKILL of this app's process, and `apply()`'s
     * deferred write can lose that race.
     */
    // Lint does not hold the commit the KDoc asks for. ApplySharedPref flags a
    // call to `Editor.commit()`, not the KTX `edit(commit = true)` written here;
    // `the count is committed rather than deferred` guards this writer and
    // NodeService's.
    private fun requestedHeapCeiling(totalRamMb: Long, isLowRam: Boolean): Int? = try {
        // Answered here because this is where the suspension is actually decided,
        // and re-answered on every start so that it cannot go stale: a user who
        // edits the value gets a fresh count from [heapKillsForValue] and this
        // falls back to false on its own. See [heapOverrideIgnored] for who reads
        // it and why a value the user set has to be visible somewhere that
        // outlives a toast.
        heapOverrideSuspendedNow = false
        val settings = File(Environment.getMachineSettingsPath(context))
        val asked = settings.takeIf { it.isFile }?.let { heapOverrideFromSettings(it.readText()) }
        if (asked == null) null else if (!heapOverrideRaisesCeiling(totalRamMb, isLowRam, asked)) {
            // Nothing to charge and nothing to suspend. A device that ignores the
            // request never ran with it, and a request that lowers the ceiling
            // cannot be what a low-memory kill is about, so neither one touches
            // the record kept for a value that can.
            asked
        } else {
            val kills = synchronized(heapOverridePrefsLock) {
                val prefs = context.getSharedPreferences(HEAP_PREFS_NAME, Context.MODE_PRIVATE)
                val count = heapKillsForValue(
                    prefs.getInt(PREF_HEAP_VALUE_SEEN, 0), prefs.getInt(PREF_HEAP_KILLS, 0), asked
                )
                prefs.edit(commit = true) { putInt(PREF_HEAP_VALUE_SEEN, asked).putInt(PREF_HEAP_KILLS, count) }
                count
            }
            if (heapOverrideSuspended(kills)) {
                heapOverrideSuspendedNow = true
                Logger.w(
                    tag,
                    "The heap ceiling of ${asked}MB in settings.json was followed by $kills " +
                        "kills and is being ignored; change the value to try it again",
                )
                null
            } else asked
        }
    } catch (e: Exception) {
        // A settings file that cannot be read is not a reason to refuse a start.
        // The derived ceiling is what the device ran before the key existed.
        Logger.w(tag, "Could not read the heap ceiling from settings: ${e.message}")
        null
    }

    /**
     * Returns the PID of the running server process, or `null` if not running.
     */
    fun getServerPid(): Long? = serverProcess?.let { pidOf(it) }

    /** The pid of [process], or null where the runtime does not give it up. */
    private fun pidOf(process: Process): Long? {
        // Invoke the public Process.pid() declared on java.lang.Process rather than on
        // process.javaClass: real Process implementations (ProcessImpl / UNIXProcess) are
        // package-private, so invoking the subclass method throws IllegalAccessException.
        // Process.pid() is present on desktop JDK 9+ and Android API 37.2+.
        val pidFromMethod = runCatching {
            Process::class.java.getMethod("pid").invoke(process) as? Long
        }.getOrNull()
        if (pidFromMethod != null) return pidFromMethod

        // Fallback for Android API 29 through 37.0 (where java.lang.Process has no pid()
        // and UNIXProcess exposes an internal pid field) and Process subclasses whose
        // default Process.pid() throws UnsupportedOperationException.
        return runCatching {
            val pidField = process.javaClass.getDeclaredField("pid")
            pidField.isAccessible = true
            (pidField.get(process) as? Number)?.toLong()
        }.getOrNull()
    }

    /**
     * Whether the process this instance spawned is alive.
     *
     * The process and only the process, which is narrower than the name reads. An
     * adopted server has none, so this answers false for one that is serving
     * perfectly well; [hasLiveServer] is the question a caller deciding whether
     * anything is still there means to ask, and [isReady] is the one a caller
     * deciding whether to navigate means to ask.
     */
    fun isRunning(): Boolean = serverProcess?.isAlive == true

    /**
     * Whether the server has answered a health check and has not stopped since.
     *
     * Not the same question as [isRunning], and the gap between them is wide
     * enough to have shipped a bug. `isRunning` asks whether a process exists;
     * this asks whether the thing inside it is serving. Between the two lies
     * every start (the process is spawned in milliseconds and the editor server
     * it forks takes seconds to bind its port) and every restart after a crash.
     * A caller that navigates a WebView on `isRunning` therefore points it at a
     * port with nothing listening, and gets a connection-refused page.
     *
     * The answer costs nothing to read, which is the other half of why this
     * exists. [isServerHealthy] is the real probe and it blocks on HTTP, so it
     * cannot be called from the main thread; that constraint is what pushed the
     * navigation decision onto `isRunning` in the first place. Recording the
     * probe's own result where it already runs gives the main thread the true
     * answer without the I/O.
     *
     * Set by [probeReadiness] and withdrawn only through [clearReadiness], which
     * [startServer], [stopServer], the watchdog when the process exits and the
     * adoption watch when the server it found stops answering all call. It is deliberately not re-derived on read:
     * a server that was serving a moment ago and has since died clears this
     * through the watchdog, not through a fresh probe nobody on the main thread
     * is in a position to run.
     *
     * That leaves a window worth naming rather than implying away. Between the
     * process dying and the watchdog's `waitFor()` returning, this still answers
     * true while the port is already dead. It is the gap between two statements
     * rather than anything the app waits on (before this flag existed the same
     * caller was wrong for the whole of a restart, so the window shrank by
     * several orders of magnitude), but it did not close, and a caller that must
     * not be wrong even briefly wants [probeReadiness] instead.
     */
    fun isReady(): Boolean = _isReady

    /**
     * Withdraws readiness, and with it any probe that is still asking.
     *
     * Every clear goes through here rather than writing the flag directly, and
     * that is the whole rule: a probe blocks for a couple of seconds and cannot
     * be cancelled, so a clear that only wrote the flag would be overwritten by
     * a probe that started before it and finished after it. Bumping the epoch
     * first is what makes the write below the one that stands. See
     * [readinessEpoch].
     *
     * This is the only place `_isReady` is ever set false, and [probeReadiness]
     * is the only place it is ever set true; both writes are inside
     * [readinessLock]. A probe that loses the epoch comparison writes nothing at
     * all rather than withdrawing anything, which is why nothing else needs to
     * bump the epoch. A new clear site belongs here, not beside the flag.
     */
    private fun clearReadiness() {
        synchronized(readinessLock) {
            readinessEpoch.incrementAndGet()
            _isReady = false
            serverEditorNote = null
        }
    }

    /**
     * Asks the server once, and records the answer if it is yes.
     *
     * Blocking: it is [probeVersion] underneath, the same request [isServerHealthy]
     * makes, so it belongs off the main thread like every other caller of that.
     * Blocking also means cancellation does not reach it: a coroutine cancelled
     * while this is in flight cannot act on the result, because it resumes by
     * throwing, but the request itself runs to completion. The ceiling on that is
     * the connect and read timeouts, a little over two seconds, and it is worth
     * knowing rather than rediscovering.
     *
     * The single place `_isReady` is ever set true, which is the point of it
     * existing rather than being written inline in [waitForReady]. [waitForReady]
     * is a *bounded* poll, and something has to keep asking after that bound is
     * spent: a server the poll gave up on is not a server that failed, and it can
     * still bind its port a second later. When the only writer lived inside the
     * bounded loop, that second later was unreachable: the flag stayed false for
     * as long as the process lived, and every caller reading it refused a server
     * that was serving perfectly well.
     *
     * Being that single writer is why the ownership question below is asked here
     * and not in [isServerHealthy]: this answer is what points the WebView at the
     * port, and `MainActivity` builds that URL with the connection token in it.
     * [isServerHealthy] stays the plain liveness probe its own documentation
     * describes, which is what [startAdoptionWatch] wants of it.
     */
    fun probeReadiness(): Boolean {
        // Read before the request goes out, so the comparison at the foot of this
        // function covers the whole of it.
        val epoch = readinessEpoch.get()
        val (editorNote, runId) = synchronized(readinessLock) {
            (if (adopted) serverEditorNote ?: return false else null) to serverRunId
        }
        val served = probeVersion() ?: return false
        // The listening line must come from this spawn, but can outlive its socket.
        // Authenticate the current listener with the captured run identity before
        // publishing the private token. Adoption uses its captured note instead.
        if (listenUnreported) {
            if (!unboundRefusalLogged) {
                unboundRefusalLogged = true
                Logger.w(
                    tag,
                    "Port $_port is answering as \"$served\", but the process this start " +
                        "spawned has not reported binding it; not treating that as ready",
                )
            }
            return false
        }
        // Checked and set as one step, which is the ordering and not a
        // belt-and-braces re-read.
        //
        // Each HTTP request shares a two-second monotonic deadline and the
        // server can stop anywhere inside that window. An unguarded write would
        // land AFTER the clear the watchdog or [stopServer] issued inside it, and
        // [isReady] would answer true over a dead port until the next
        // [startServer] clears it again -- a whole restart backoff away, two
        // seconds at the first attempt. An activity binding inside that window
        // navigates to a refused port, and `onReceivedError` only logs, so
        // nothing takes that page away again.
        //
        // Writing first and validating afterwards was the earlier shape and it
        // withdrew answers that were not its own to withdraw: see
        // [readinessLock]. Under the lock a probe that lost simply never writes,
        // so it can undo neither a clear nor a later probe. What it compares is
        // the epoch and not liveness, and that difference is the whole of why
        // this is safe to do here: liveness is not this function's question and
        // never becomes it, a probe simply loses to any clear that happened
        // while it was asking.
        //
        // The token is read here and stored in the same step. `/version`
        // answering means the editor server has settled the token file, since
        // every request waits for the server object whose construction reads or
        // writes it. Under the same epoch, the value can neither outlive nor
        // predate the readiness it belongs to; a lazy read in the getter could
        // run after a new start's rotation and hand the next server's token to
        // the port before that server is ready.
        if (editorNote != null && !provesRecordedRun(editorNote)) return false
        if (editorNote == null && runId != null && !provesRun(runId)) return false
        val token = readTokenFile()
        val readyNote = editorNote ?: recordedEditorNote()
        // The request and token read must still belong to the adopted run.
        if (editorNote != null && !portHeldByOurEditorServer(editorNote)) return false
        synchronized(readinessLock) {
            if (epoch != readinessEpoch.get()) return false
            serverEditorNote = readyNote
            cachedToken = token
            _isReady = true
            // A spawned run is asked about from its first answer on; an adopted one has its own watch.
            val spawned = serverProcess
            if (editorNote == null && runId != null && spawned != null && healthWatchEpoch != epoch) {
                healthWatchEpoch = epoch
                startHealthWatch(spawned, runId, epoch)
            }
        }
        return true
    }

    // -- Internal --

    /**
     * Starts a daemon thread that reads every line from the process stdout/stderr
     * (merged via redirectErrorStream) and mirrors it into the debug log and
     * `server.log`. A line is cut at [SERVER_LINE_MAX_CHARS], and one that cannot
     * be handled does not end the drain: see [readBoundedLine].
     *
     * It is also where [listenUnreported] is cleared, and that placement is the
     * reason the flag identifies this spawn's startup progress: only a process
     * this class spawned can write to the pipe. The fresh run proof separately
     * authenticates the current listener.
     */
    private fun startOutputReader() {
        val process = serverProcess ?: return
        val listeningLine = serverRunId?.let { owner ->
            editorBackendSocket(context, owner)?.let { "$SERVER_LISTENING_LINE ${it.path}" }
        }
        thread(name = "node-stdout", isDaemon = true) {
            try {
                BufferedReader(InputStreamReader(process.inputStream)).use { reader ->
                    var handlingFailed = false
                    while (true) {
                        val line = reader.readBoundedLine(SERVER_LINE_MAX_CHARS) ?: break
                        // Not a message: see [isSettingsProbeMiss].
                        if (isSettingsProbeMiss(line)) continue
                        // One line, one failure. A throw out of the loop ends the drain, the pipe
                        // fills and the server blocks on its next write. Not logged with the line,
                        // which may carry a credential, and said once: a failure that repeats
                        // for every line would otherwise be the whole log.
                        try {
                            Logger.d(tag, "[node] $line")
                            serverLog.append(line)
                            // For the current process only. A restart replaces
                            // `serverProcess` before it raises the flag again, so a reader
                            // still draining the previous pipe cannot lower it for a spawn
                            // it knows nothing about.
                            if (line == listeningLine && serverProcess === process) {
                                listenUnreported = false
                            }
                        } catch (e: Exception) {
                            if (!handlingFailed) {
                                handlingFailed = true
                                Logger.w(tag, "A line of server output could not be handled: ${e.javaClass.simpleName}")
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                if (!isShuttingDown) {
                    Logger.w(tag, "Output reader stopped", e)
                }
            }
        }
    }

    /**
     * Watches a server nobody here spawned.
     *
     * This is the whole answer to the objection that kept adoption out of the
     * codebase: an adopted server has no [Process], so [startWatchdog]'s
     * `waitFor()` has nothing to wait on, and its death would go unnoticed while
     * this class reported it healthy forever. Trading a loud failure for a silent
     * one is what the removal of the port refusal was avoiding, and adopting
     * without this would have reintroduced it from the other side.
     *
     * The captured note must still name a live editor, and its port must answer.
     * A healthy listener alone can outlive the editor that was adopted. Pinning
     * the note also keeps a newer run from inheriting the old run's readiness.
     *
     * Two consecutive failures rather than one, because a single refused
     * connection is not evidence of death, the same reasoning [probeReadiness]
     * gives for not clearing readiness on one bad answer. Two are enough once the
     * note no longer names a live editor; while it does, the editor is given up
     * only after [SILENT_SERVER_LIMIT_MS] without an answer, because giving it up
     * reaps it, and with it the terminals adoption kept.
     *
     * Reports through [onServerCrashed] rather than a channel of its own, so the
     * recovery uses the existing restart policy even if another listener holds
     * the port after the adopted editor exits.
     */
    private fun startAdoptionWatch(editorNote: String) {
        val epoch = readinessEpoch.get()
        watchdogThread = watchServing(
            "adopted-watch",
            owned = { !isShuttingDown && adopted },
            answering = { portHeldByOurEditorServer(editorNote) && isServerHealthy() && provesRecordedRun(editorNote) },
            alive = { portHeldByOurEditorServer(editorNote) },
        ) {
            val exitEpoch = synchronized(readinessLock) {
                if (isShuttingDown || !adopted || readinessEpoch.get() != epoch) return@watchServing
                clearReadiness()
                adopted = false
                runCatching { JSONObject(editorNote).optString("runId", "") }.getOrNull()
                    ?.takeIf { it.isNotEmpty() }
                    ?.let { withdrawBackendIfOwned(editorGateway, it) }
                readinessEpoch.get()
            }
            Logger.w(tag, "Adopted editor is gone or stopped answering; treating it as lost")
            // One that lives is still the recorded one, and the start that follows would wait its silence out again.
            reapRecordedEditorServer("it stopped answering", editorNote)
            synchronized(readinessLock) {
                if (!isShuttingDown && readinessEpoch.get() == exitEpoch) {
                    onServerCrashed?.invoke(ADOPTED_SERVER_LOST)
                }
            }
        }
    }

    /**
     * Watches a server this instance spawned, from its first answer on.
     *
     * [startWatchdog] waits for the process to exit and nothing else, so an editor whose main thread is
     * wedged while its process lives stayed ready for ever: the page hung, [isReady] said true, and no
     * crash was ever reported to restart anything. A run that never answers is not this watch's
     * business, `NodeService.awaitLateReadiness` waits for those and never gives up, so it starts at
     * the moment the run becomes ready, once per run.
     *
     * It gives the server up only after [SILENT_SERVER_LIMIT_MS] without an answer, and never on fewer
     * than two misses: ending a server that was only busy ends every terminal with it. A process that
     * exits is the watchdog's to report, so this has no quicker path. What it does then is end the
     * process and nothing more. The watchdog then sees the exit, withdraws readiness
     * and reports the crash through [onServerCrashed], so the restart goes through the same backoff
     * and budget as any other death. Withdrawing readiness here first would be wrong: the watchdog
     * compares the epoch it captured with the current one and returns without reporting when it has
     * moved. The gateway is told at once, so a page held on the wedged editor gets a 503 and not a
     * wait for the process to be gone.
     */
    private fun startHealthWatch(process: Process, runId: String, epoch: Int) {
        fun ours() = !isShuttingDown && serverProcess === process && readinessEpoch.get() == epoch
        healthWatchThread = watchServing(
            "server-health",
            owned = ::ours,
            answering = { provesRun(runId) },
        ) {
            if (!synchronized(readinessLock) { ours() }) return@watchServing
            endedWhenSilent = process
            Logger.w(tag, "The server stopped answering while its process is alive; ending it so that it restarts")
            serverLog.append("Server stopped answering; ending it")
            withdrawBackendIfOwned(editorGateway, runId)
            if (!isRunOwnedByOther(runId)) {
                stopOwnedProcess(process, runId)
            }
        }
    }

    /**
     * The loop both watches run: every [watchIntervalMs], while [owned], ask [answering]. After
     * [ADOPTED_WATCH_MISSES] answers in a row that are no, hand over to [lost] and end, once [alive]
     * says the process behind the server is gone or the silence has lasted [SILENT_SERVER_LIMIT_MS].
     * One loop for both so that the count and the order of its checks cannot drift apart.
     */
    private fun watchServing(
        name: String,
        owned: () -> Boolean,
        answering: () -> Boolean,
        alive: () -> Boolean = { true },
        lost: () -> Unit,
    ): Thread = thread(name = name, isDaemon = true) {
        var misses = 0
        var silentSince = 0L
        var answeredAt = nanoClock()
        try {
            while (owned()) {
                Thread.sleep(watchIntervalMs)
                if (!owned()) return@thread
                if (answering()) {
                    misses = 0
                    answeredAt = nanoClock()
                    continue
                }
                misses++
                if (misses == 1) silentSince = nanoClock()
                if (misses < ADOPTED_WATCH_MISSES) continue
                if (alive() && nanoClock() - silentSince < TimeUnit.MILLISECONDS.toNanos(SILENT_SERVER_LIMIT_MS)) {
                    if (misses == ADOPTED_WATCH_MISSES) {
                        Logger.w(tag, "$name: the server has missed $misses asks while its process lives; waiting")
                    }
                    continue
                }
                silentForMs = TimeUnit.NANOSECONDS.toMillis(nanoClock() - answeredAt)
                lost()
                return@thread
            }
        } catch (e: InterruptedException) {
            Logger.d(tag, "$name interrupted")
        }
    }

    /**
     * Starts a daemon thread that waits for the server process to exit.
     *
     * Readiness is cleared whatever the reason and before the shutdown branch,
     * because a process that has exited is not serving.
     *
     * If [isShuttingDown] is `true`, the exit is expected and no callback fires.
     * Otherwise, [onServerCrashed] is invoked with the exit code.
     *
     * Exit code interpretation:
     * - 0: clean exit
     * - 137: SIGKILL, typically the OOM killer or the phantom process limit
     * - 129 to 192: killed by some other signal, named through [signalName].
     *   This said "unexpected crash" while the bootstrap collapsed every signal
     *   to a clean zero, which made even the 137 above unreachable
     * - anything else: unexpected crash
     */
    private fun startWatchdog() {
        val process = serverProcess ?: return
        val epoch = readinessEpoch.get()
        watchdogThread = thread(name = "node-watchdog", isDaemon = true) {
            try {
                val exitCode = process.waitFor()
                // Before the shutdown branch, not inside it. A process that has
                // exited is not serving whatever the reason, and this is the only
                // thread that learns about a crash -- leaving the flag set here
                // would have the main thread navigate to a dead port for the
                // whole restart, which is the case this flag exists for.
                val exitEpoch = synchronized(readinessLock) {
                    if (serverProcess !== process || readinessEpoch.get() != epoch) return@thread
                    clearReadiness()
                    readinessEpoch.get()
                }
                if (isShuttingDown) {
                    Logger.i(tag, "Server shut down gracefully")
                    return@thread
                }
                val silenced = endedWhenSilent === process
                val ending = when {
                    silenced -> "Server ended after it stopped answering"
                    exitCode == 0 -> "Server exited cleanly"
                    exitCode == 137 -> "Server killed (OOM or phantom limit)"
                    // The bootstrap reports a killed child as 128 + signal, so any
                    // other signal is named rather than printed as a bare number.
                    // Before, none of these could arrive: the bootstrap collapsed
                    // every signal to a clean zero, so even the 137 branch above
                    // was unreachable.
                    exitCode in 129..192 -> "Server killed by ${signalName(exitCode - 128)}"
                    else -> "Server crashed with exit code $exitCode"
                }
                when {
                    silenced || exitCode == 0 -> Logger.i(tag, ending)
                    exitCode in 129..192 -> Logger.w(tag, ending)
                    else -> Logger.e(tag, ending)
                }
                // Mirrored for the same reason as the refused spawn in
                // [startServer]: the gave-up page and the bug report read
                // server.log, and a server killed before it printed anything left
                // only its start summary there. Before the callback, so the page
                // that callback may lead to already has the line.
                serverLog.append(ending)
                // Logging can overlap a stop or restart, so delivery needs the same owner check.
                synchronized(readinessLock) {
                    if (!isShuttingDown && serverProcess === process && readinessEpoch.get() == exitEpoch) {
                        onServerCrashed?.invoke(if (silenced) ENDED_WHEN_SILENT else exitCode)
                    }
                }
            } catch (e: InterruptedException) {
                Logger.d(tag, "Watchdog interrupted")
            }
        }
    }
}

/**
 * The POSIX signal name for a number, for the few that actually end a process
 * here. Named rather than numbered because "killed by SIGKILL" and "killed by
 * SIGSEGV" send a reader to different places, while "exit code 139" sends them
 * to a search engine.
 */
internal fun signalName(signum: Int): String = when (signum) {
    2 -> "SIGINT"
    6 -> "SIGABRT"
    9 -> "SIGKILL"
    11 -> "SIGSEGV"
    15 -> "SIGTERM"
    else -> "signal $signum"
}

/**
 * How long a deliberate stop waits before killing the server outright.
 *
 * Short on purpose: this is paid on the caller's thread, which is the main
 * thread when `Service.onDestroy` stops the server. See [ProcessManager.stopServer].
 */
internal const val GRACEFUL_STOP_TIMEOUT_MS = 1_000L

/**
 * How long a start waits for a reaped server's socket to actually close.
 *
 * Half a second, and it buys the difference between "the signal was sent" and
 * "the port is free", which is what the verdict behind it actually needs. Cheap
 * because it is spent only on a start that reaped something and only while the
 * port still reads held: see `ProcessManager.portFreedByReap`. Small because the
 * alternative it competes with is not a longer wait but a wrong verdict, and the
 * holder that is still there after half a second is the one the verdict is for.
 */
internal const val REAP_PORT_RELEASE_GRACE_MS = 500L

internal const val REAP_SCAN_BUDGET_MS = 500L

/** How often the port is asked inside that grace. */
internal const val REAP_PORT_POLL_MS = 100L

/**
 * How long a reap waits for an editor server to leave on its SIGTERM before the SIGKILL.
 *
 * A handler in the editor server that ends what the server started takes a few milliseconds;
 * this bounds what an editor whose event loop is stuck costs a stop.
 */
internal const val REAP_TERM_GRACE_MS = 300L

/** How often the editor is looked for inside that grace. */
internal const val REAP_TERM_POLL_MS = 20L

/**
 * How long [ProcessManager.waitForReady] polls before giving up.
 *
 * A named constant rather than a literal default because two other numbers are
 * measured against it and could not previously say so: `LATE_READY_NOTICE_MS`
 * documents itself as "the other half of that sum", and the restart backoff has
 * to be shorter than this or a launch attempt outlives the crash path that
 * superseded it.
 *
 * Note the poll runs to the end whatever the process does -- it asks the port,
 * not the process -- so a server that dies one second in is still polled for the
 * remaining twenty-nine.
 */
internal const val READY_POLL_TIMEOUT_MS = 30_000L

/**
 * How often an adopted server is asked whether it is still there.
 *
 * Slower than a readiness poll because nothing is waiting on the answer: this
 * is a heartbeat over the life of a session, not a startup check, and it runs
 * for as long as the adopted server does.
 */
internal const val ADOPTED_WATCH_INTERVAL_MS = 5_000L

/**
 * How many consecutive unanswered probes count as gone when the process behind the server
 * is gone too, and the fewest that ever do.
 *
 * Two rather than one, for the reason [ProcessManager.probeReadiness] gives for
 * not clearing readiness on a single failure: one refused connection is not
 * evidence of death. A server whose process lives must also have been silent
 * for [SILENT_SERVER_LIMIT_MS].
 */
internal const val ADOPTED_WATCH_MISSES = 2

/**
 * How long a server whose process lives may go without answering before it is given up.
 *
 * A busy editor is not a dead one: a burst of file events, a long garbage collection or a
 * phone short of memory keeps its main thread from answering for seconds, and giving it up
 * ends every terminal and the program running in each. Two misses in a row, about ten
 * seconds, did that to editors that were only busy. The workbench's own connection waits
 * twenty seconds without data before it calls the server gone, and then reconnects rather
 * than ending anything; a minute is three of those.
 */
internal const val SILENT_SERVER_LIMIT_MS = 60_000L

/**
 * The fewest times a recorded editor is asked before it is declared not serving and ended, and
 * the pause between the asks. The count is the watch's own, for the same reason, and a silent
 * editor whose process lives is asked for up to [SILENT_SERVER_LIMIT_MS] as the watch waits; the
 * pause is a second where the watch's is five, because a start is waiting and the editor asked
 * about is, in the case this is for, alive.
 */
internal const val ADOPTION_PROBES = ADOPTED_WATCH_MISSES
internal const val ADOPTION_PROBE_PAUSE_MS = 1_000L

/**
 * The exit code reported when an adopted server stops answering.
 *
 * Negative so it cannot collide with a real process exit status, which is what
 * every other value reaching `onServerCrashed` is. Nothing branches on it today;
 * it exists so a log line naming it is not mistaken for a signal.
 */
internal const val ADOPTED_SERVER_LOST = -1

/**
 * The exit code reported when the health watch ended a spawned server that had stopped answering.
 *
 * Negative for the reason [ADOPTED_SERVER_LOST] is, and not the 137 the bootstrap leaves with after it
 * SIGKILLs a wedged editor: `heapKillsAfter` charges 137 to a user's raised heap ceiling, and three of
 * those suspend it, for a kill the ceiling had nothing to do with.
 */
internal const val ENDED_WHEN_SILENT = -2

/**
 * Where `assets/server.js` records the pid of the editor server it forked.
 *
 * Inside the server directory rather than beside the connection token: this is
 * disposable state about one run, and the token is a credential the backup rules
 * are written to keep off any cloud. Keeping them apart means a future rule about
 * one cannot silently pick up the other.
 */
internal const val EDITOR_PID_FILE = "editor-server.pid"

/**
 * The argv fragment that identifies a recorded pid as still being our server.
 *
 * A pid on its own proves nothing after it has been recycled, and Android reuses
 * them freely. This is checked against `/proc/<pid>/cmdline`, which is readable
 * for this app's own processes and not for anyone else's, so another app's
 * process reads as absent rather than as a match, and the check fails closed.
 */
internal const val EDITOR_ENTRY_POINT = "server-main.js"

internal fun editorBackendSocket(context: Context, runId: String): File? {
    if (!Regex("[A-Za-z0-9-]{1,128}").matches(runId)) return null
    return try {
        val root = context.filesDir.absoluteFile.parentFile?.canonicalFile ?: return null
        val files = context.filesDir.canonicalFile
        if (files == root || !files.toPath().startsWith(root.toPath())) return null
        val name = MessageDigest.getInstance("SHA-256").digest(runId.toByteArray(Charsets.US_ASCII))
            .take(16).joinToString("") { "%02x".format(it) }
        File(files, "e-$name.sock")
            .takeIf { it.path.toByteArray(Charsets.UTF_8).size < 108 }
    } catch (_: IOException) {
        null
    }
}

private val RUN_SOCKET_NAME_REGEX = Regex("^e-[0-9a-f]{32}\\.sock$")
private val CONNECTION_TOKEN_PATTERN = Regex("^[0-9A-Za-z_-]+$")
private const val MAX_TOKEN_FILE_BYTES = 4096L
private val TOKEN_FILE_PERMISSIONS = PosixFilePermissions.fromString("rw-------")



/**
 * What the editor server prints once its listen has succeeded.
 *
 * `server-main.js` builds this line inside its `listen` callback and writes it with
 * `console.log`, so it exists only after the socket is bound, and it arrives here
 * because `assets/server.js` forks the child with `stdio: 'inherit'`. A child that
 * lost the port prints `EADDRINUSE` and never this. [ProcessManager.probeReadiness]
 * reads it as the one statement about the port that comes from a process of ours
 * rather than from whoever holds the socket, which is what readiness has to rest
 * on before the connection token is sent there.
 *
 * Upstream text, not ours, so a VS Code bump can change it. If one does, no
 * spawned start ever becomes ready: the process is alive and bound, the poll gives
 * up, and `NodeService.awaitLateReadiness` says so at its notice and keeps asking.
 * That is visible on the first device run after the bump, and
 * `ServerListeningLineWireTest` reads the packaged tree for the line wherever that
 * tree has been fetched.
 */
internal const val SERVER_LISTENING_LINE = "Extension host agent listening on"

/**
 * Where the packaged server records which build it is, relative to the server
 * directory.
 *
 * Read for one purpose: `/version` answers `productService.commit` from this
 * file, so it is the value a holder of the port has to produce before adoption
 * will hand it the WebView. Nothing here writes it; the build does, and
 * `assets/server.js` leaves the key alone when it rewrites the file.
 */
internal const val REH_PRODUCT_FILE = "vscode-reh/product.json"

/**
 * How much of a `/version` answer is read before the reader stops.
 *
 * A commit is forty characters; this is room for that and a newline several times
 * over. The total request deadline also bounds a peer that keeps sending slowly.
 */
internal const val VERSION_BODY_MAX_CHARS = 128
internal const val PROBE_TIMEOUT_MS = 2_000L

/** What every device ran before the ceiling was derived, and the fallback. */
internal const val HEAP_CEILING_DEFAULT_MB = 512
internal const val HEAP_CEILING_MIN_MB = 256
internal const val HEAP_CEILING_MAX_MB = 768

/**
 * The divisor the override arm is bounded by, against the eighth the derived arm uses.
 *
 * A quarter is the largest fraction that still leaves the other isolates
 * somewhere to live. See [heapOverrideMaxMb] for the count of them, which is the
 * reason the fraction cannot be raised much further whatever the device holds.
 */
internal const val HEAP_OVERRIDE_DIVISOR = 4

/**
 * The hard stop on a user-chosen ceiling, whatever the device reports.
 *
 * NOT MEASURED, and it should not be presented as though it were. It is twice the
 * largest number any device gets today, which is the largest step that can be
 * argued for from the reasoning in [heapOverrideMaxMb] alone. Settling it needs a
 * device run that nobody has done: spawn the server with a raised ceiling on an
 * 8 GB device, drive a large workspace, and read VmHWM for the node child out of
 * `/proc`, which this app may do for its own children.
 */
internal const val HEAP_OVERRIDE_ABS_MAX_MB = 1536

/**
 * The `settings.json` key a user sets to override the derived ceiling.
 *
 * Duplicated in the bundled process-monitor extension's `contributes.configuration`,
 * which is what puts it in the workbench Settings UI. The two are held together by
 * `HeapSettingManifestParityTest`, because drifting them apart produces a setting
 * that appears in the UI and does nothing, with nothing failing anywhere.
 */
internal const val HEAP_SETTING_KEY = "vscodroid.server.heapCeilingMb"

/**
 * How many SIGKILLs a user-chosen ceiling is allowed before it is disabled.
 *
 * See [heapKillsAfter] for why a SIGKILL is the event counted and what that
 * deliberately over-counts.
 */
internal const val HEAP_OVERRIDE_KILL_BUDGET = 3

/**
 * Where the kill count and the value it was counted against are kept.
 *
 * SharedPreferences and not a field, because the thing being bounded outlives the
 * process. `NodeService.restartCount` is in-memory and resets on every
 * `onCreate`, so a counter kept there would hand a fatal value a fresh budget of
 * five on every relaunch and repeat forever, which is the exact loop this latch
 * exists to end.
 */
internal const val PREF_HEAP_KILLS = "heap_override_kills"
internal const val PREF_HEAP_VALUE_SEEN = "heap_override_value_seen"

/** The preferences file `PortFinder` and `SplashActivity` already share. */
internal const val HEAP_PREFS_NAME = "vscodroid"

/** Serializes value resets with charges for a process that has already ended. */
internal val heapOverridePrefsLock = Any()

/**
 * The largest ceiling a user may ask for on a device of this size.
 *
 * ```
 * heapOverrideMaxMb(T) = clamp(T / 4, heapCeilingMb(T, isLowRam = false), 1536)
 * ```
 *
 * Each bound answers a different failure, and none of the three is decorative.
 *
 * The fraction, T/4, bounds the request against the device rather than against a
 * literal. The derived arm spends an eighth because the editor server is one of
 * several processes this app is responsible for; a quarter is the most that can be
 * spent on it while the Extension Host isolate, the Pty Host isolate, the forked
 * file watcher, tsserver, the app process and the Chromium renderer still have
 * somewhere to live. Note what makes that count matter: the flag is a PER-ISOLATE
 * limit, not one heap shared between them, so a request of R authorises roughly
 * 5R of V8 old space inside the server process family before anything native is
 * counted. See [heapCeilingForDevice] for the measurement behind that.
 *
 * The absolute cap, 1536, exists because the fraction stops protecting once T is
 * large: on a 16 GiB tablet T/4 is about 3900, and five isolates of that is more
 * V8 old space than the device can hold beside the renderer. Without this bound the
 * knob would let the app destabilise the DEVICE rather than only the editor, and
 * that failure is invisible from inside the app: Android's low-memory killer works
 * from `oom_score_adj` and does not read V8 flags, so with VSCodroid in the
 * foreground the processes it reaches first belong to somebody else.
 *
 * The floor is what the DERIVED arm hands this same device, so the override
 * ceiling can never sit below the number the user would have had by setting
 * nothing at all, which would read as the setting having broken something. It is
 * computed rather than written down, and that is the correction: the floor used to
 * be [HEAP_CEILING_MAX_MB], which is the derived arm's MAXIMUM and not its value,
 * and the paragraph defending it worked from a 2 GB phone reaching 768 with no
 * setting. It reaches 256 there, `clamp(2048 / 8, 256, 768)`, pinned by `the
 * derived band binds exactly where the arithmetic says`. So T/4 exceeded a flat 768
 * only from 3072 MiB upward, and below that the fraction, which is the whole of the
 * safety argument on a small device, bound on nothing: a 2 GB phone was allowed
 * 768, and the flag being per-isolate makes that about five times 768 of V8 old
 * space on a device that holds 2048.
 *
 * `isLowRam = false` is not an assumption about the device. [heapCeilingMb]
 * consults this only on the arm where a request is honoured, and
 * [heapOverrideHonoured] requires the flag to be clear before it takes that arm, so
 * the low-RAM case cannot reach here.
 *
 * The floor also keeps the clamp it feeds non-empty, which is worth knowing before
 * anyone replaces it with a bare fraction. [heapCeilingMb] coerces a request into
 * `[HEAP_CEILING_MIN_MB, heapOverrideMaxMb(T)]` and `coerceIn` throws on a maximum
 * below its minimum; the derived arm never answers below [HEAP_CEILING_MIN_MB], so
 * this cannot. A bare T/4 could: a quarter of a 900 MiB device is 225.
 */
internal fun heapOverrideMaxMb(totalRamMb: Long): Int =
    (totalRamMb / HEAP_OVERRIDE_DIVISOR)
        .coerceIn(
            heapCeilingMb(totalRamMb, isLowRam = false).toLong(),
            HEAP_OVERRIDE_ABS_MAX_MB.toLong(),
        )
        .toInt()

/**
 * An eighth of RAM, held inside a band, unless the user has asked for a number.
 *
 * ```
 * heapCeilingMb(T, lowRam, R) =
 *     256                                       if lowRam
 *     512                                       if T <= 0
 *     clamp(R, 256, heapOverrideMaxMb(T))       if R is present
 *     clamp(T / 8, 256, 768)                    otherwise
 * ```
 *
 * The eighth is a budget rather than a measurement: the editor server is one of
 * several processes this app is responsible for, and the flag governs only the
 * V8 heap inside one of them. The floor exists because below it the editor
 * cannot open a real project at all, so a device that cannot afford the floor is
 * going to struggle whatever number is chosen. The ceiling exists because past
 * it the limit stops being what ends the process -- Android's low-memory killer
 * does, and it does not read flags.
 *
 * A device the manufacturer flagged as low-RAM gets the floor whatever its
 * total says, because that flag is the OEM stating the device is constrained in
 * ways totalMem does not show.
 *
 * THE ORDER OF THE FOUR ARMS IS THE SAFETY ARGUMENT, so it is written down rather
 * than left to the reader. Both short-circuits sit ABOVE the override on purpose.
 * The low-RAM flag is the manufacturer stating that totalMem overstates what this
 * device can spare, and a user cannot know better than the OEM about their own
 * hardware, so their number is not consulted. The unreadable-total case is above it
 * for a different reason: the override's whole protection is a clamp computed from
 * T, so with no T there is nothing to clamp a request against, and honouring one
 * there would be honouring it unbounded.
 *
 * The floor applies to a request as well, and in the RAISING direction. Below 256
 * the editor cannot open a real project, which is the existing reason for the
 * floor; a user who asks for less gains nothing and loses the editor.
 *
 * A request may lower as well as raise. That is deliberate and is worth stating,
 * because the obvious defensive move -- refusing to go below the derived value --
 * would take away the only thing a user on a struggling device can do from here.
 */
internal fun heapCeilingMb(totalRamMb: Long, isLowRam: Boolean, requestedMb: Int? = null): Int {
    if (heapOverrideHonoured(totalRamMb, isLowRam, requestedMb)) {
        return requestedMb!!.coerceIn(HEAP_CEILING_MIN_MB, heapOverrideMaxMb(totalRamMb))
    }
    if (isLowRam) return HEAP_CEILING_MIN_MB
    // Guard the unreadable case rather than trusting it: totalMem has been seen
    // to report 0 on emulators, and 0/8 would silently become the floor while
    // looking like a considered decision.
    if (totalRamMb <= 0) return HEAP_CEILING_DEFAULT_MB
    return (totalRamMb / 8).coerceIn(
        HEAP_CEILING_MIN_MB.toLong(), HEAP_CEILING_MAX_MB.toLong()
    ).toInt()
}

/**
 * The default of `typescript.tsserver.maxTsServerMemory` (in MB) on a device with this
 * much RAM, or `null` where upstream's own, 3072, should stand: an eighth of the RAM up
 * to 4 GB, and a third above it.
 *
 * `typescript-language-features` runs up to two `tsserver.js` processes with it as their
 * `--max-old-space-size`. The low-memory killer does not know them, only the app: a
 * tsserver that fills the RAM costs the person every other app, the keyboard and the
 * launcher, and then the editor. One that reaches its own limit is started again, and
 * the extension says so, with a button for the setting.
 *
 * Measured on API 36 emulators with part of the RAM filled, as other apps do, and a
 * project that fills any limit. At 3072 the app was killed on the one that reports 5485
 * MB. On the one that reports 7351 its page was, behind a browser, until it was no longer
 * reopened. At a third neither was, in front or behind the browser, also with a project
 * that stays just below the limit. The second still holds the 5,000 files of VS Code's
 * editor and platform, which need about 2400: a quarter would not. The one that reports
 * 11072 lost nothing at 3072, in front.
 *
 * With the editor open, the one that reports 3625 has about 1 GB left, so a third is too
 * much there. An eighth holds an ordinary project: React with MUI, Next.js, and NestJS
 * with the AWS SDK each worked with 453. Nothing between 3625 and 5485 was measured.
 */
internal fun tsServerMemoryCeilingMb(totalRamMb: Long, isLowRam: Boolean): Int? {
    if (isLowRam) return HEAP_CEILING_MIN_MB
    if (totalRamMb <= 0) return null
    if (totalRamMb <= 4096L) return (totalRamMb / 8L).coerceIn(256L, 512L).toInt()
    return (totalRamMb / 3L).takeIf { it < 3072L }?.toInt()
}

/** Reads device RAM via [ActivityManager] and returns [tsServerMemoryCeilingMb], or `null` if unreadable. */
internal fun tsServerMemoryCeilingForDevice(context: Context): Int? = try {
    val am = context.getSystemService(ActivityManager::class.java) ?: return null
    val info = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
    val totalMb = info.totalMem / 1_048_576L
    tsServerMemoryCeilingMb(totalMb, am.isLowRamDevice)
} catch (_: Exception) {
    null
}

/**
 * Whether a request is the arm [heapCeilingMb] will actually take.
 *
 * Split out rather than left implicit in the ordering of [heapCeilingMb]'s arms,
 * because two callers need the same answer and a second copy of the condition is
 * a copy that can drift.
 *
 * The second caller is the kill latch, and the drift would be silent in the worst
 * direction. `heapOverrideActive` records whether the running server was given the
 * user's number, and it is what decides whose budget a `SIGKILL` spends. Answering
 * it with "a request was present" rather than "a request was taken" charges a
 * low-RAM device's kills, and an unreadable-total device's kills, to a value that
 * those devices never ran with, and three of those disable a setting the user
 * never actually got to try.
 */
internal fun heapOverrideHonoured(totalRamMb: Long, isLowRam: Boolean, requestedMb: Int?): Boolean =
    requestedMb != null && !isLowRam && totalRamMb > 0

/**
 * Whether an honoured request puts the ceiling ABOVE what the device would have
 * been given with no request at all.
 *
 * The kill latch turns on this and not on [heapOverrideHonoured], and the
 * difference is the whole of it. `heapCeilingMb` supports lowering as well as
 * raising, on purpose: lowering is the only thing a user on a struggling device
 * can do from this setting. The latch's remedy for a value that keeps getting the
 * server killed is to ignore it and fall back to the derived arm, which for a
 * lowered value is the LARGER number. So a direction-blind latch answered three
 * kills on a device that was already short of memory by doubling the ceiling on
 * it, and told the user, in a notice inviting them to pick another value, that
 * their limit had been turned off. Picking another value handed them a fresh
 * budget, and the loop had no end.
 *
 * A ceiling that is not larger than the derived one cannot be the cause the latch
 * exists to end, so it is neither charged nor suspended. That is not a softening
 * of the protection: every value the latch was built for is a raise, and the
 * deliberate over-count `heapKillsAfter` documents (the phantom-process limit
 * produces the same 137) is only defensible in that direction, because the false
 * positive it accepts costs a raising user a notification and costs a lowering
 * user the device.
 *
 * Equality counts as "not raised". A request that lands exactly on the derived
 * value changes nothing about what runs, so there is nothing about it to disable.
 */
internal fun heapOverrideRaisesCeiling(
    totalRamMb: Long,
    isLowRam: Boolean,
    requestedMb: Int?,
): Boolean =
    heapOverrideHonoured(totalRamMb, isLowRam, requestedMb) &&
        heapCeilingMb(totalRamMb, isLowRam, requestedMb) >
        heapCeilingMb(totalRamMb, isLowRam, null)

/**
 * The requested ceiling, read out of a `settings.json` document, or null.
 *
 * The `(?m)^\s*` anchor is load-bearing rather than tidiness. settings.json is
 * JSONC and the documents this app writes carry comments; without the anchor a
 * commented-out `// "vscodroid.server.heapCeilingMb": 8192` sitting in the user's
 * file as an example would be honoured as though they had set it, and nothing
 * would look wrong until the device started dying. This repository has been bitten
 * by exactly that blindness before.
 *
 * The anchor answers only the `//` form, so block comments are removed first.
 * A key on a line of its own inside a `/* ... */` span starts that line exactly
 * as a live one does, and the anchor honoured it: a user who blocked out an
 * experiment to switch it off had the raised ceiling spawned anyway, the start
 * summary said "user override", and three kills later the card told them a
 * setting they believed was off had been suspended. The span is removed rather
 * than parsed around, because the reader wants nothing from inside it, and it is
 * removed non-greedily so a second comment further down does not swallow the
 * live key between the two.
 *
 * Removing a comment means recognising one, and a delimiter is only a delimiter
 * outside a string. That is not a hypothetical here: the default document this
 * app writes plants three openers itself, inside the `<node_internals>` globs of
 * its `launch` block, and no closer at all. `launch` is the last property and the
 * workbench appends new keys after the last one, so a user's ceiling lands after
 * all three openers, and the first exclude glob they add on the same settings tab
 * supplies the closer. Everything between, the ceiling included, then read as one
 * comment: the start summary said "derived from device RAM" while the settings
 * editor went on showing the number, and for a value the user had LOWERED the
 * fallback is the larger of the two. So [commentsBlanked] walks strings and
 * comments together in one left-to-right pass and keeps the strings.
 *
 * A scan over the text rather than a parse, for the reason
 * `FirstRunSetup.refreshManagedPaths` documents at length: parsing the document to
 * re-serialise it would strip the user's comments, escape every slash and turn
 * `["-i",]` into `["-i", null]`. This one only reads, so it does not even risk
 * that -- but the same reasoning says a JSON parser has no business being pointed
 * at a document it cannot faithfully reproduce.
 *
 * `\d+` and not something looser, so a quoted `"1024"` reads as absent rather than
 * as a number. A setting written with the wrong type is a mistake, and falling back
 * to the derived value is the safe reading of one.
 */
internal fun heapOverrideFromSettings(content: String): Int? =
    HEAP_SETTING_PATTERN.find(commentsBlanked(content))?.groupValues?.get(1)?.toIntOrNull()

private val HEAP_SETTING_PATTERN =
    Regex("""(?m)^\s*"${Regex.escape(HEAP_SETTING_KEY)}"\s*:\s*(\d+)""")

/**
 * Whether a user-chosen ceiling has spent its budget and must be ignored.
 *
 * A separate counter from `NodeService.restartCount` and not folded into it: that
 * one is a per-run restart budget with its own documented boundary, and reusing it
 * would change what every crash cause means, not only this one.
 */
internal fun heapOverrideSuspended(kills: Int, budget: Int = HEAP_OVERRIDE_KILL_BUDGET) =
    kills >= budget

/**
 * The kill count that applies to [currentValue], given what was last recorded.
 *
 * Changing the number is a fresh decision by the user and gets a fresh budget.
 * Without this the count would be permanent: a value disabled after three kills
 * could never be re-enabled by lowering it, because the counter it is judged
 * against would still be full, and the only way out would be clearing app data --
 * which destroys `filesDir`, and with it the user's projects, their installed
 * toolchains and their extensions.
 */
internal fun heapKillsForValue(storedValue: Int, storedKills: Int, currentValue: Int) =
    if (storedValue == currentValue) storedKills else 0

/**
 * The kill count after an exit, counting only what a too-high ceiling produces.
 *
 * 137 is `128 + SIGKILL`, which `assets/server.js` produces from its child's signal
 * and the watchdog already names. It is the right event to count and a deliberate
 * over-count, and both halves need saying.
 *
 * Right, because a ceiling set higher than the device can hold does not fail at
 * START. V8 reserves virtual address space rather than committing it, so a node
 * spawned with `--max-old-space-size=4096` on a 4 GB phone comes up normally; the
 * failure is deferred and load-dependent, and arrives as the low-memory killer.
 * A latch that asked "did the last start survive" would therefore never fire.
 *
 * Over-counting, because the phantom-process limit produces the same 137 and the
 * app cannot tell the two apart. Nothing here reads exit reasons or memory state,
 * and both arrive through the same path. The direction is chosen rather than
 * conceded: a false positive costs the user one notification and a setting to
 * re-enter, while a false negative is an app that crash-loops across every relaunch
 * with no way back in, because `restartCount` resets each launch and the terminal
 * state therefore does not stick.
 *
 * What is deliberately NOT counted is exit 134, `128 + SIGABRT`, which is what V8's
 * own heap-limit abort produces along with a `FATAL ERROR: JavaScript heap out of
 * memory` line that `startOutputReader` puts into `server.log`. That is the ceiling
 * working as intended, and disabling a value for doing its job would be backwards.
 * `ADOPTED_SERVER_LOST` is not counted for a plainer reason: an adopted server never
 * ran with this value at all.
 *
 * The flag passed in answers [heapOverrideRaisesCeiling], not merely "a value was
 * honoured". A value that lowered the ceiling is not counted, because the remedy
 * for a spent budget is the derived ceiling and that is the larger of the two.
 */
internal fun heapKillsAfter(exitCode: Int, overrideRaisedCeiling: Boolean, current: Int) =
    if (overrideRaisedCeiling && exitCode == HEAP_OVERRIDE_FATAL_EXIT) current + 1 else current

/** `128 + SIGKILL`, as `assets/server.js` reports a signalled child. */
internal const val HEAP_OVERRIDE_FATAL_EXIT = 137

/**
 * The line the editor server prints for each load of a folder that has no
 * `.vscode/settings.json`: `File not found: <absolute path>`.
 *
 * The page reads that file before it paints, to start on the folder's theme, and a
 * missing one is the usual case and answers 404, which the server's resource
 * handler logs as an error line. It says nothing, and it is the one line of the
 * server's output that names the folder the user opened, every load, so it
 * filled the tail a bug report quotes with a path that report did not need. Only
 * this probe's file is dropped: a `File not found` for anything else is still the
 * server telling us something.
 */
internal fun isSettingsProbeMiss(line: String): Boolean =
    line.startsWith("File not found: ") && line.endsWith("/.vscode/settings.json")

/**
 * The longest line of server output that is kept. A line of a stack trace or of a logged request is a
 * few hundred characters; this is room for the long ones and no more.
 */
internal const val SERVER_LINE_MAX_CHARS = 16 * 1024

/**
 * The next line of this reader, at most [limit] characters of it, or null at the end of the stream.
 *
 * `readLine` keeps a line whole however long it grows, and the server's output is not only its own: the
 * extension host's stdout is echoed into it, so one burst with no newline in it grows a string until the
 * heap gives out. That is an `OutOfMemoryError`, which the drain's `catch (e: Exception)` does not stop.
 * What lies past [limit] is read and dropped, the line says it was cut, and the lines after it are
 * still seen. A line ends at `\n`, `\r` or `\r\n`, as `readLine` ends it.
 */
internal fun BufferedReader.readBoundedLine(limit: Int): String? {
    val line = StringBuilder()
    var cut = false
    fun finished() = if (cut) line.append(" [line cut]").toString() else line.toString()
    while (true) {
        val c = read()
        when {
            c < 0 -> return if (line.isEmpty() && !cut) null else finished()
            c == '\n'.code -> return finished()
            c == '\r'.code -> {
                mark(1)
                if (read() != '\n'.code) reset()
                return finished()
            }
            line.length < limit -> line.append(c.toChar())
            else -> cut = true
        }
    }
}

