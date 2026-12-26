package com.vscodroid.service

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.IBinder
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.vscodroid.EDIT_BACKUP_MAX_MS
import com.vscodroid.R
import com.vscodroid.VSCodroidApp
import com.vscodroid.MainActivity
import com.vscodroid.setup.ToolchainManager
import com.vscodroid.util.Logger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import androidx.core.content.edit
import android.annotation.SuppressLint

/**
 * What a client that binds after a start attempt has to be told, and whether
 * that attempt was the last one.
 *
 * The two travel together because they are one fact. Recording only the message
 * left every reader guessing: a slow start and a server that has given up
 * produced the same `String?`, so an activity binding late showed a toast for
 * both and went on displaying "Starting server..." over a server that was never
 * coming, which is the exact lie the give-up page exists to replace. A parallel
 * boolean would have been the same fact in two fields, kept in step by hand at
 * the four sites that write it.
 *
 * [topic] names a notice that stops being true later, so a screen can take it back by
 * that rather than by its text, which a change of language alters.
 */
data class StartupNotice(val message: String, val terminal: Boolean, val topic: String? = null)

/**
 * Foreground Service that owns the Node.js server process.
 *
 * Responsibilities:
 * - Promoting itself to a foreground service with a persistent notification
 *   (specialUse FGS type for local dev server)
 * - Delegating process lifecycle to [ProcessManager]
 * - Automatically restarting the server on unexpected crashes (up to [MAX_RESTARTS])
 * - Exposing server state to bound clients (typically [MainActivity])
 *
 * Binding pattern: Activities bind to this service to receive the port number
 * and server readiness callbacks. The service remains alive independently of
 * any bound clients because it is started as a foreground service.
 *
 * Threading: the state this service keeps for itself, namely [restartCount],
 * [lastReadyAt], [isServiceRunning], [launchJob], [runId], [failureRaised],
 * [startupNotice] and [stopInFlight], is touched only on the main thread, which
 * is [serviceScope]'s dispatcher. Service lifecycle callbacks already arrive
 * there; the callers that do not are the watchdog, whose report
 * [setupProcessCallbacks] hands to the scope, and the stop thread, whose end
 * [shutdown] hands to the main executor.
 */
// InlinedApi: FOREGROUND_SERVICE_TYPE_SPECIAL_USE is an int constant that the
// compiler inlines, so no field is looked up at run time and no release below 34
// can fail on it. It is passed to ServiceCompat.startForeground, which is what
// decides whether the platform is told a type at all: androidx.core 1.19.0
// masks the type with 0xFF from API 29 to 33 (read from its bytecode), so on
// Android 10 to 13 `specialUse` becomes 0 and the platform is told none, a value
// the manifest's declared type always contains. The manifest declares the type
// for every release, and the permissions it names are held where they exist.
@SuppressLint("InlinedApi")
class NodeService : Service() {

    private val tag = "NodeService"
    private val binder = LocalBinder()
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private lateinit var processManager: ProcessManager
    private var restartCount = 0

    /**
     * When the currently running server reported ready, on [SystemClock.elapsedRealtime].
     *
     * Written on every readiness and consumed at [handleServerCrash] when that
     * server dies, because how long a server lasted is a quantity only for the
     * process that achieved that readiness. See [NEVER_READY_AT] for why a process
     * that has not reported ready parks this in the future rather than in the past.
     */
    private var lastReadyAt = NEVER_READY_AT
    private var isServiceRunning = false
    private var launchJob: Job? = null

    /**
     * Which run of the server this is, counted from the service's point of view.
     *
     * Exists because [isServiceRunning] cannot answer "is this still the same
     * run", and a coroutine waiting out a backoff needs to know. That backoff
     * reaches half a minute at the later attempts, and Stop can land inside it:
     * the flag goes false, and then [onStartCommand] sets it back to true for a
     * fresh run. A chain that only re-reads the flag wakes up, sees true, and
     * calls [launchServer] against the server the new run has already started --
     * which [ProcessManager.startServer] refuses, so a perfectly healthy server
     * is walked down to the terminal state with nothing wrong with it.
     *
     * Incremented wherever a run ENDS -- [shutdown] and [stopServingRecoverably]
     * -- and only from the main dispatcher, like every other field here.
     * Deliberately not incremented where one begins: a run starting cannot
     * invalidate anything, because nothing is waiting on a run that does not
     * exist yet, and every chain that could be waiting was started by a run that
     * has since had to end. So a coroutine parked in a backoff necessarily holds
     * a value below the current one, and adding an increment to [onStartCommand]
     * would fence out nothing while making the identity mean two things.
     *
     * Fences a stale retry chain and nothing else. It was briefly also the key
     * the failure message throttled on, and that was wrong for the reason this
     * doc gives above: a run ends only where it says it ends, and a server coming
     * up is not one of those places. A message deserves one FAILURE EPISODE, and
     * an episode ends on readiness too. See [failureRaised].
     */
    private var runId = 0

    /**
     * Whether this failure episode has already been raised to a bound client.
     *
     * An episode, not a run, and the difference is what an earlier shape of this
     * got wrong while it was being built; no release ever carried either shape.
     * It keyed on [runId], which changes only when a run ENDS,
     * and a run does not end when a server finally comes up. So after any
     * successful start, every later failure in that run was silent, and a run can
     * last days.
     *
     * Cleared by [announceReady] when a server comes up, and by
     * [endFailureEpisode] at each of the three points a whole episode is over: a
     * server that had lasted died, the user stopped it, or the budget ran out.
     * The first of those is the message half alone, because a server coming up
     * answers the failure before it without having lasted long enough yet to earn
     * a retry budget back.
     */
    private var failureRaised = false

    private var startupNotice: StartupNotice? = null

    /**
     * Whether a stop or restart is currently ending the server off the main thread. See [shutdown].
     * While it is, crash reports and retries do nothing ([handleServerCrash]), and [isServerReady]
     * and [getConnectionToken] withhold the retiring server so binding or resuming clients wait for
     * the fresh start instead of loading a dying backend.
     */
    @Volatile
    private var stopInFlight = false

    private var setupHoldActive = false

    @Volatile
    private var destroyed = false

    /**
     * Whether a temporary away origin must be released when the current stop or restart ends.
     *
     * Initialized on first use as well as at construction so partial test instances created without
     * running the constructor still observe a single shared flag.
     */
    @Volatile
    private var releaseOriginOnStop: AtomicBoolean? = AtomicBoolean(false)

    /**
     * Invoked when the server is healthy and accepting connections. `sameServer` is
     * [ProcessManager.continuesAnnouncedServer], read at the announcement.
     */
    var onServerReady: ((port: Int, sameServer: Boolean) -> Unit)? = null

    /** Invoked when the server fails to start or exceeds restart attempts. */
    var onServerError: ((message: String) -> Unit)? = null

    /**
     * Invoked when the user stops the server from the notification.
     *
     * A bound activity is showing an editor whose server is going away, so it is
     * told rather than left on a dead page, and until it acts on this, the
     * binding it holds is what keeps the service from being destroyed at all.
     * See [shutdown].
     */
    var onServerStopped: (() -> Unit)? = null

    /**
     * Returns once the open editor has the backups of its edits; null where none is open. A notebook's is written
     * by an extension, which ends with the server, so [shutdown] waits for this before it ends one.
     */
    var awaitEditBackups: (suspend () -> Unit)? = null

    /** The longest [shutdown] waits for [awaitEditBackups]: a page that never answers must not keep the server. */
    internal var editBackupsWaitMs = EDIT_BACKUP_MAX_MS

    /**
     * Invoked when the restart budget is spent and nothing further will be tried.
     *
     * Separate from [onServerError], which fires for a single failed attempt with
     * retries still to come, and separate from [onServerStopped], which is the
     * user asking. A client cannot tell those apart from the message alone, and
     * they call for opposite responses: wait, close, or say the server is not
     * coming and offer a way to try again.
     *
     * Two raisers, and the flag is which. [enterTerminalState] passes true: the
     * restart budget is spent, so six attempts to run the server happened and
     * `server.log` holds what they said. The STAND_DOWN arm of [onStartCommand]
     * passes false: the foreground promotion was refused before anything was
     * launched, so nothing in this episode wrote to that file and whatever is in
     * it belongs to some earlier session. An activity showing a log has to know
     * the difference or it explains a failure with the wrong evidence.
     *
     * This said "Reached only from [enterTerminalState]" until the STAND_DOWN arm
     * was read against it; that arm has raised this since the arm existed.
     *
     * Either way the service is alive and startable, which is what makes a retry
     * an honest offer rather than a button that does nothing: [enterTerminalState]
     * has already called [stopServingRecoverably], and STAND_DOWN never started
     * serving in the first place.
     */
    var onServerGaveUp: ((afterRestarts: Boolean) -> Unit)? = null

    // -- Binder --

    inner class LocalBinder : Binder() {
        fun getService(): NodeService = this@NodeService
    }

    override fun onBind(intent: Intent?): IBinder = binder

    // -- Service Lifecycle --

    override fun onCreate() {
        super.onCreate()
        Logger.i(tag, "Service created")
        processManager = ProcessManager(this)
        setupProcessCallbacks()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        return when (startCommand(action, isServiceRunning) {
            promoteToForeground(forSetup = action == ACTION_HOLD)
        }) {
            StartCommand.STOP_REQUESTED -> {
                Logger.i(tag, "Stop requested from the notification")
                setupHoldActive = false
                shutdown()
                START_NOT_STICKY
            }

            StartCommand.RESTART_REQUESTED -> {
                Logger.i(tag, "Restart requested; stopping current server before launching a fresh one")
                setupHoldActive = false
                shutdown(keepOrigin = true)
                isServiceRunning = true
                servingProcessWide = true
                START_STICKY
            }

            StartCommand.ALREADY_SERVING -> START_STICKY

            StartCommand.SERVE -> {
                setupHoldActive = false
                isServiceRunning = true
                servingProcessWide = true
                // A stop still ending the last server would have this start refused as one
                // already running; [stopEnded] launches it once that stop is over.
                if (!stopInFlight) launchServer()
                START_STICKY
            }

            // Nothing is started, and that is the whole of the answer. Carrying on
            // is the tempting version and the wrong one: it would leave a Node
            // process with no foreground service behind it, no card in the shade,
            // and therefore no Stop, which is the state the notification path
            // exists to prevent. Stopping instead gives the system the process
            // back, and the next launch comes from a visible activity, which is
            // the condition the promotion was refused for.
            //
            // START_NOT_STICKY because the system re-delivering this is how it got
            // here: asking to be brought back would repeat a refusal rather than
            // recover from one.
            StartCommand.HOLD -> {
                Logger.i(tag, "Holding the process for first-run setup")
                setupHoldActive = true
                // NOT sticky. A hold exists only for the run that asked for it,
                // and a process the system restarts has no setup behind it: it
                // would come back holding itself open over nothing.
                START_NOT_STICKY
            }

            StartCommand.HOLD_REFUSED -> {
                Logger.w(tag, "Foreground promotion for first-run setup hold was refused; stopping hold")
                if (!setupHoldActive && !stopInFlight) stopSelf()
                START_NOT_STICKY
            }

            StartCommand.RELEASE_HOLD -> {
                setupHoldActive = false
                if (isServiceRunning) {
                    // A server took over while setup ran, which is the ordinary
                    // path: the hold is already irrelevant and the card is the
                    // server's.
                    START_STICKY
                } else if (stopInFlight) {
                    // The stop still running takes the card down when it ends; leaving the
                    // foreground now would leave its processes to a service on its way out.
                    START_NOT_STICKY
                } else {
                    Logger.i(tag, "First-run setup is done; giving the hold back")
                    ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                    stopSelf()
                    START_NOT_STICKY
                }
            }

            StartCommand.STAND_DOWN -> {
                // Said out loud, where every other terminal outcome is said.
                // Nothing was promoted, so there is no notification and therefore
                // no Stop control, and the activity that asked for this start is
                // sitting on the loading page: [startAndBindService] catches only
                // a throw from `startForegroundService`, and a promotion refused
                // inside the service is not one. Left silent, `bindDecision` reads
                // no notice, port 0 and not ready, answers Wait, and the page
                // stays up with no control on it. Nothing clears it either: the
                // activity is `singleTask`, so relaunching from the launcher
                // reaches `onNewIntent`, which only relays a sign-in callback.
                //
                // Both halves, because they cover different arrivals and neither
                // is sufficient. The notice is what a client binding AFTER this
                // reads, and [lastStartupNotice] has exactly one reader, inside
                // `setupServiceCallbacks`, which runs once per bind; the callback
                // is what reaches a client already bound, which is the case on the
                // retry path, where the service is started again without
                // rebinding and the notice is therefore never read.
                //
                // `stopServingRecoverably` is not reusable here: it calls
                // `startForeground`, which is the call that just failed.
                reportStartupNotice(getString(R.string.error_server_start), terminal = true)
                // false: nothing was launched, so `server.log` has nothing from
                // this episode. See [onServerGaveUp].
                onServerGaveUp?.invoke(false)
                // When a stop is already running off-main or a setup hold owns the foreground,
                // leave lifecycle teardown to that active owner.
                if (!stopInFlight && !setupHoldActive) stopSelf()
                START_NOT_STICKY
            }
        }
    }

    override fun onDestroy() {
        Logger.i(tag, "Service destroying")
        val wasStopInFlight = stopInFlight
        destroyed = true
        isServiceRunning = false
        servingProcessWide = false
        stopInFlight = false
        stopInFlightProcessWide = false
        setupHoldActive = false
        releaseOriginOnStop?.set(false)
        // Scope first, then the process (the same order [shutdown] uses), for the
        // reason it writes down: a coroutine still inside the readiness poll
        // would otherwise get a window in which it can observe a server being
        // killed and report it ready. Nothing observes that today, because this
        // instance dies with the service, but the two teardown paths disagreeing
        // is how the next reader learns the wrong order.
        serviceScope.cancel()
        val processes = if (::processManager.isInitialized) processManager else null
        if (processes != null) {
            processes.withdrawOwnedBackend()
            if (!wasStopInFlight) {
                stopOnDestroyOffMainThread(processes)
            }
        }
        // Deliberately does NOT call [removeNotification]. Reaching here after
        // [shutdown] there is nothing left to remove, and reaching here any other
        // way means the system destroyed a service that was in the terminal state,
        // where the detached card is the only place that state is visible once
        // the activity is gone, which is the whole reason it was detached rather
        // than removed. Its Stop action starts the process again and clears it,
        // which is measured to work; taking the card down here would remove the
        // trace and the lever together.
        super.onDestroy()
    }

    // -- Public API for bound clients --

    /** Returns the port the server is listening on, or 0 if not yet started. */
    fun getPort(): Int = processManager.port

    /**
     * The token for authenticated editor routes, or null while the server is not ready
     * or a stop/restart is already tearing it down.
     */
    fun getConnectionToken(): String? = if (stopInFlight || destroyed) null else processManager.connectionToken

    /**
     * Whether the server has answered a health check and has not stopped since.
     *
     * The only server-state question this class answers, and the narrowness is
     * deliberate. Two other wrappers stood here (one returning `Process.isAlive`
     * and one forwarding the blocking health probe), and both are gone: see
     * [ProcessManager.isReady] for what separates a process that exists from a
     * server that serves, and why asking the first while meaning the second put a
     * connection-refused page in front of users.
     *
     * Costs no I/O, so it is safe on the main thread. That is the property the
     * removed pair could not offer, and the reason a caller should not have to
     * choose between three names to find it.
     */
    fun isServerReady(): Boolean = !stopInFlight && !destroyed && processManager.isReady()

    /**
     * The most recent thing worth saying about the start, or null if there is
     * nothing.
     *
     * A notice rather than a failure, which the name and the strings both have
     * to keep saying. Most of what reaches here is terminal (a start that could
     * not spawn, a restart budget spent, a foreground promotion refused), and
     * the rest is not: `status_server_slow_start` is said while the server is
     * still being waited for and may still come up. Reading them all as failures
     * is what makes a slow start indistinguishable from a dead one to everything
     * downstream, which is the thing this whole path exists to avoid, and the
     * `terminal` flag rather than the count is what tells them apart.
     *
     * Exists because [onServerError] is a callback and a callback can be raised
     * at a moment when nobody is listening. A start that outlives the activity
     * that began it reports into a null field and is gone; the next activity to
     * bind then finds a service that is not ready and waits, with nothing said.
     *
     * Read on the main thread by a newly bound client and written on the main
     * thread by [launchServer], [awaitLateReadiness], [enterTerminalState],
     * [shutdown] and the STAND_DOWN arm of [onStartCommand], so it needs no
     * synchronisation of its own: the same confinement [restartCount] and
     * [launchJob] rely on.
     *
     * Cleared whenever a start begins, whenever one succeeds and when Stop ends
     * the run, so a reader that finds something here is looking at the current
     * attempt.
     */
    fun lastStartupNotice(): StartupNotice? = startupNotice

    /**
     * The home port this process had to start without, once, or 0; see
     * [ProcessManager.takeAwayFromHome].
     *
     * Not a [StartupNotice]: those mean the server is not serving, and a client that
     * finds one does not load the editor. This one is said while the editor is up.
     */
    fun takeAwayFromHome(): Int = processManager.takeAwayFromHome()

    /**
     * Posts the foreground notification again.
     *
     * There is exactly one reason to need this, and it is not a refresh of stale
     * content. `MainActivity.onCreate` asks for `POST_NOTIFICATIONS` and starts
     * this service on the next line, and the ask is a launcher call that returns
     * immediately, so `startForeground` below runs while the permission dialog
     * is still on screen and the answer is still "no". On Android 13+ the system
     * accepts the foreground promotion and drops the notification: the service
     * record ends up holding a notification that was never enqueued, which is
     * measurable as `isForeground=true` with no `NotificationRecord` anywhere.
     * Granting the permission afterwards posts nothing, because posting already
     * happened.
     *
     * Measured on an API 36 emulator: with the permission granted before launch
     * the record exists and the card is in the shade; with it granted from the
     * dialog mid-launch, neither. The only difference between the two runs is
     * when the answer arrived.
     *
     * The consequence was not a missing card. It was that the Stop action lives
     * on that card, so on a fresh install there was no way to stop the server at
     * all.
     *
     * Posting with the same id is an update rather than a second notification.
     * Refused unless this service is already in the foreground: promoting from
     * the background is what Android 12+ throws over, and in the terminal state
     * the running notification would be a false statement.
     *
     * One case is deliberately left uncovered, so that it is not solved twice.
     * A user who denies the dialog and grants the permission later from Settings
     * gets no card until the next cold start: the launcher callback that leads
     * here fires once, for the dialog. That case repairs itself: by the next
     * start the permission is already granted when `startForeground` runs, which
     * is the state this whole method exists to compensate for the absence of.
     * Android broadcasts nothing when a permission changes, so covering it would
     * mean re-checking on every `onStart`, a permanent cost for something that
     * is already temporary.
     */
    fun refreshNotification() {
        if (!isServiceRunning) {
            Logger.i(tag, "Not foreground; nothing to re-post")
            return
        }
        Logger.i(tag, "Posting the foreground notification again")
        ServiceCompat.startForeground(
            this,
            VSCodroidApp.NOTIFICATION_ID,
            createNotification(),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        )
    }

    // -- Internal --

    /**
     * Enters the foreground, or answers false when the system refuses.
     *
     * The one promotion in this class that is not an update to a card already
     * posted, which is why it is the one wrapped. [refreshNotification] and
     * [stopServingRecoverably] both run while this service is already in the
     * foreground, where `startForeground` rewrites the existing notification and
     * the restriction that governs ENTERING the foreground does not apply. That
     * last sentence is read from the documented behaviour and has not been
     * measured here; a throw from either of those is a defect worth crashing on
     * rather than absorbing.
     *
     * What is being defended against is not measured either, and it should not be
     * presented as though it were: on a START_STICKY re-delivery this app has no
     * visible component, which is the condition the Android 12 refusal is written
     * for, and nobody here has reproduced it. What decides the wrapping is the
     * comparison of the two failures rather than the odds. Uncaught, the throw
     * leaves [onStartCommand], takes the process with it, and the same re-delivery
     * brings it back: a crash loop with no screen in front of it. Caught, the
     * caller has one honest response available, which is to start nothing.
     *
     * Logged at error with the throwable, so a promotion refused for a reason
     * nobody predicted (a missing manifest type, a missing permission) still
     * arrives in the report naming itself, rather than being swallowed as a
     * quiet no-op.
     */
    private fun promoteToForeground(forSetup: Boolean = false): Boolean = try {
        ServiceCompat.startForeground(
            this,
            VSCodroidApp.NOTIFICATION_ID,
            if (forSetup) {
                // Its own face, because the server one says a server is running
                // and none is. Same id, so the card the server puts up later
                // replaces this one rather than arriving beside it. No Stop on it:
                // there is no server to stop, and the stop took the service out of
                // the foreground and ended it, with setup still writing.
                createNotification(
                    title = getString(R.string.notification_title_setup),
                    text = getString(R.string.notification_text_setup),
                    offersStop = false,
                )
            } else {
                createNotification()
            },
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        )
        true
    } catch (e: Exception) {
        Logger.e(tag, "The foreground promotion was refused; starting no server", e)
        false
    }

    /**
     * Stops the server and this service, in response to the notification's Stop
     * action.
     *
     * Every effect below used to be left to [onDestroy], and that is why Stop did
     * nothing. This service is started *and* bound: `MainActivity` binds with
     * `BIND_AUTO_CREATE` in `startAndBindService()` and unbinds only in its own
     * `onDestroy`. Android does not destroy a started, bound service on
     * `stopSelf()` alone; it waits for the last client to unbind as well. So
     * with the editor open, or merely backgrounded, pressing Stop stopped
     * nothing, removed no notification, and said nothing about it.
     *
     * Cancelling the launch coroutine first matters: a start still inside
     * `waitForReady()`'s thirty-second poll would otherwise go on to report
     * readiness for a server that is being killed, and drive the activity to load
     * a workbench that is not there.
     *
     * [ProcessManager.stopServer] is idempotent (it clears its own process
     * reference), so the call [onDestroy] makes once the activity unbinds costs a
     * log line and nothing else. A process that a start spawned while this stop ran
     * is not left to that second call: [ProcessManager.startServer] looks for a stop
     * after its spawn and ends the process itself.
     *
     * Ending the processes runs on a thread of its own ([stopOffMainThread]), and
     * the rest in [stopEnded], on the main thread, once that has returned. It can
     * take seconds: the backup of an edit just made ([awaitEditBackups]), at most
     * [editBackupsWaitMs], a second for the bootstrap's own exit, the scan for an editor
     * it left, 300 ms for each such editor's SIGTERM, and up to two seconds for the
     * gateway to give up a temporary origin. On the main thread that froze the
     * screen for as long, and a touch in it waited for the system's input timeout.
     * The foreground card stays up until then, so the system does not cache and
     * freeze the process with the stop half done; a Stop from the terminal state's
     * detached card has no such cover, and [ProcessManager.stopServer] says why
     * that costs little. [serviceScope] cannot carry it: [onDestroy] cancels that.
     *
     * The client is told last, in [stopEnded]. `MainActivity` answers that callback
     * with `runOnUiThread`, which on the main thread runs inline, so the
     * notification is taken down and the service is stopped before anything the
     * activity does can re-enter.
     */
    private fun shutdown(keepOrigin: Boolean = false) {
        isServiceRunning = false
        servingProcessWide = false
        cancelLaunch()
        // This run is over. A recovery chain already waiting out its backoff
        // cannot be cancelled from here -- it is not [launchJob] -- so it is
        // fenced off instead: it compares the run it belongs to against this one
        // when it wakes, and leaves.
        runId++
        // And the next run starts with a full budget and its own first message.
        // Without this, stopping during a crash loop and starting again gave
        // whatever was left of the previous run's allowance.
        endFailureEpisode()
        // And without the last run's startup notice. Only a launch cleared it, and a start that
        // arrives while this stop runs is launched when the stop ends: a screen that bound meanwhile
        // read the stopped run's failure or slow start ([lastStartupNotice]) and showed it.
        startupNotice = null
        val releaseFlag = releaseOriginOnStop ?: synchronized(this) {
            releaseOriginOnStop ?: AtomicBoolean(false).also { releaseOriginOnStop = it }
        }
        releaseFlag.set(!keepOrigin)
        // A second Stop while the first is still ending the server: that one finishes the job.
        if (stopInFlight) return
        stopInFlight = true
        stopInFlightProcessWide = true
        val processes = processManager
        // Waited for on the main thread, where the editor answers, and in the scope that [onDestroy] cancels, which
        // ends the wait and not the stop.
        val backups = awaitEditBackups?.let { await -> serviceScope.launch { await() } }
        stopOffMainThread(
            stop = {
                try {
                    backups?.let { runBlocking { withTimeoutOrNull(editBackupsWaitMs) { it.join() } } }
                    processes.stopServer()
                } finally {
                    // A temporary origin, taken because home was busy, goes with a stop, also
                    // one that threw: the process outlives the service, and opening the editor
                    // again must try home. A restart keeps the current origin so the open
                    // editor stays on the same page and keeps its unsaved changes.
                    if (!destroyed && releaseFlag.getAndSet(false)) processes.releaseAwayOrigin()
                }
            },
            onMain = mainExecutor,
            ended = ::stopEnded,
        )
    }

    /**
     * The rest of [shutdown], on the main thread once the server is down.
     *
     * A start that arrived meanwhile was answered in the foreground and found
     * [isServiceRunning] false, so it set it and left its launch to this: a launch
     * then would have found the old server still running and been refused. It
     * owns the card and the service now, so nothing is taken down and its server
     * is launched. Setup's hold is not such a start: setup runs only before the
     * first server of a process.
     */
    private fun stopEnded() {
        if (destroyed) return
        val release = releaseOriginOnStop
        if (release?.getAndSet(false) == true) {
            // Keep stopInFlight set until the blocking away-origin release completes off-main.
            val processes = processManager
            stopOffMainThread(
                stop = { if (!destroyed) processes.releaseAwayOrigin() },
                onMain = mainExecutor,
                ended = ::stopEnded,
            )
            return
        }
        stopInFlight = false
        stopInFlightProcessWide = false
        if (isServiceRunning) {
            launchServer()
            return
        }
        if (setupHoldActive) {
            onServerStopped?.invoke()
            return
        }
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        removeNotification()
        stopSelf()
        onServerStopped?.invoke()
    }

    /**
     * Ends the current start attempt, if there is one.
     *
     * The two statements are one operation and exist as a function so that they
     * cannot be separated again. [enterTerminalState] used to do only the second,
     * which is worse than doing neither: nulling the handle does not wake the
     * coroutine, it removes the only reference anything held to it, so the
     * `launchJob?.cancel()` at the top of [launchServer] -- the line whose whole
     * job is stopping two attempts from overlapping -- then cancelled null.
     *
     * What that cost is not theoretical, because the terminal state deliberately
     * leaves the service alive so the next `onStartCommand` can recover in place
     * on the same instance. The abandoned coroutine is usually parked in
     * [awaitLateReadiness], whose loop is bounded by whether a server of ours is
     * still there and whose sleep runs to [LATE_READY_SLOW_POLL_MS]; when the new
     * attempt produces one, that answer turns true again and the old loop simply
     * carries on against it. It is then free to call [announceReady] -- clearing
     * the failure throttle and firing `onServerReady` for an attempt it is not
     * watching, and moving the instant the next death is judged against -- and
     * free to post `status_server_slow_start` at its own ninety-second mark, over
     * a notice the new attempt had just cleared. `MainActivity` returns without
     * loading when it finds a notice, so that last one shows the user a healthy
     * server as a failed one.
     */
    private fun cancelLaunch() {
        launchJob?.cancel()
        launchJob = null
    }

    /**
     * Takes the notification down, whatever state it is in.
     *
     * `stopForeground(STOP_FOREGROUND_REMOVE)` is not enough on its own and this
     * is not belt-and-braces. [stopServingRecoverably] detaches the card, and a
     * detached card is no longer the service's foreground notification, so
     * `stopForeground` has nothing to act on. Measured on an API 36 emulator: with
     * the terminal card up, tapping Stop ran this whole method and the
     * NotificationRecord was still posted afterwards, and tapping it a second
     * time did the same again. Without an explicit cancel it is a permanent
     * button on a card nothing can clear.
     *
     * Called AFTER `stopForeground`, not before, and the order matters in the
     * other direction: while the service is still in the foreground the system
     * owns that notification, and cancelling it there is not reliable.
     * `stopForeground` handles the ordinary case, and this handles the detached
     * one. Each is a no-op where the other applies.
     *
     * The first `NotificationManager.cancel` in this app; until now the manager
     * was used only to create the channel, in `VSCodroidApp`.
     */
    private fun removeNotification() {
        getSystemService(NotificationManager::class.java)
            ?.cancel(VSCodroidApp.NOTIFICATION_ID)
    }

    /**
     * Launches the server and waits for it to become ready.
     * Notifies [onServerReady] on success or [onServerError] on failure/timeout.
     *
     * The coroutine body runs on [serviceScope]'s main dispatcher and steps out to
     * IO only for the two calls that block. That is what keeps [restartCount] and
     * [launchJob] on a single thread; see [setupProcessCallbacks] for why they
     * need to be.
     *
     * **Precondition: the server process must not be alive when this is called.**
     * Not a style preference: it is what holds up a sentence shown to users.
     * [ProcessManager.startServer] answers `false` for a process that is already
     * running, so re-entering here cancels [awaitLateReadiness] through
     * `launchJob?.cancel()`, clears the notice, takes the `!started` branch and
     * returns. That leaves a live process with nothing polling it, and
     * `status_server_slow_start` has already promised the reader that the editor
     * will open as soon as the server is ready. Nothing would be asking.
     *
     * Every route in is closed today, but by bookkeeping that belongs to a
     * different concern and does not know it is load-bearing here. There are two,
     * and this paragraph listed only the first until [retryOrGiveUp] became the
     * live one:
     *
     *  - [onStartCommand], which guards on [isServiceRunning];
     *  - [retryOrGiveUp], reached either from [handleServerCrash] (which the
     *    watchdog raises only after the process has exited) or from the launch
     *    path's own [endsUnreported] branch. `NOT_STARTED` spawned no process,
     *    so no process can remain behind that retry. It also calls `cancelLaunch()`
     *    before its backoff, so no earlier attempt is still in flight when it
     *    arrives here.
     *
     * [shutdown] and [onDestroy] kill the process rather than reaching this.
     *
     * A "restart the server" action added later that calls this directly would
     * satisfy none of it, break nothing that compiles or tests, and make that
     * sentence false.
     *
     * So: stop the process before calling this, or add the guard here rather
     * than relying on the caller having read this paragraph.
     */
    private fun launchServer() {
        // A crash during startup restarts the server while the previous attempt is
        // still inside waitForReady()'s 30s poll. Without this the two overlap and
        // both report readiness for the same server.
        launchJob?.cancel()
        // A fresh attempt is not a failed one. Cleared here rather than on
        // success, so that the window in which a client can bind and read a
        // stale verdict from the previous attempt does not exist.
        startupNotice = null
        launchJob = serviceScope.launch {
            var launchedEpoch = 0
            val outcome = launchOutcome(
                start = {
                    withContext(Dispatchers.IO) {
                        startServerAndUpdateCopilotRestart {
                            processManager.startServerOutcome { isActive }
                        }.also { launchedEpoch = processManager.serverEpoch }
                    }
                },
                awaitReady = { withContext(Dispatchers.IO) { processManager.waitForReady() } },
                // [ProcessManager.hasLiveServer] and not `isRunning()`, which is
                // `serverProcess?.isAlive` and is structurally false for an adopted
                // server: that branch returns without ever assigning a Process,
                // because there is none. A slow adopted server asked the narrower
                // question therefore lands in DIED_BEFORE_ANSWERING, which
                // [endsUnreported] treats as already owned by the crash path, so
                // nothing retries it and the user gets one toast over a placeholder.
                isAlive = { processManager.hasLiveServer() },
            )
            when (outcome) {
                LaunchOutcome.NOT_STARTED -> {
                    Logger.e(tag, "Failed to start server process")
                    reportFailure(getString(R.string.error_server_start))
                }

                LaunchOutcome.READY -> {
                    if (processManager.serverEpoch == launchedEpoch && isServiceRunning && !stopInFlight && !destroyed) {
                        announceReady()
                    }
                }

                // The poll is bounded; the server is not obliged to agree. A
                // process that is still alive has not failed at anything -- it is
                // slow. This used to say the device harness budgets 120 seconds
                // for the same event, which is not what that number measures:
                // `scripts/device-test.sh` spends TIMEOUT on the wait for
                // first-run setup, and its readiness wait is
                // `derive_ready_budget_seconds`, which reads
                // READY_POLL_TIMEOUT_MS and the restart constants out of these
                // sources. The harness follows the app rather than disagreeing
                // with it. Reporting a failure for a live process would still be
                // a false alarm, and, worse, stopping here used to
                // make it permanent: nothing else in the app ever probes again, so
                // a server that bound its port at t=35s stayed unreachable for as
                // long as it ran.
                LaunchOutcome.DIED_BEFORE_ANSWERING -> {
                    Logger.e(tag, "Server timeout and the process is gone")
                    // Through the same gate as the branch above. These two are the
                    // failure pair and were treated unevenly -- one throttled, one
                    // not -- which is a difference nothing could justify from the
                    // user's side, since both mean the same thing to them.
                    reportFailure(getString(R.string.error_server_timeout))
                }

                LaunchOutcome.STILL_COMING_UP -> {
                    Logger.w(tag, "Server has not answered yet; still watching a live process")
                    awaitLateReadiness()
                }
            }

            // A start that produced no process, and one whose process was just
            // stopped up there, both leave nothing behind that will notice this
            // run ended. Every other outcome does have something, `startWatchdog`
            // fires `onServerCrashed` for every exit code, and only a deliberate
            // stop suppresses it, so handing those to the retry chain as well
            // would drive two recoveries for one death.
            //
            // Saying why it failed is not the same as leaving the app able to try
            // again, and for a long time only the first happened: the branches
            // above recorded a notice and returned, the flag [onStartCommand]
            // guards on stayed true, and every later launch was a no-op. Handing
            // the run to the same budget a crash gets is what closes that, and it
            // closes more than the flag. A start refused because the port is held
            // now retries, so an orphan that dies -- which is how it got there --
            // is recovered from without the user doing anything, and a budget that
            // runs out ends in the terminal state, which says so where they can
            // see it.
            //
            // On a separate job, not this one: [retryOrGiveUp] cancels the launch
            // job, and that is this one, finishing.
            if (endsUnreported(outcome)) serviceScope.launch { retryOrGiveUp() }
        }
    }

    /**
     * Another attempt on the shared budget, or the end of the road.
     *
     * The same decision the crash path makes, because a run that ended without a
     * server is the same event however it ended -- and keeping one implementation
     * is what stops the two drifting into different budgets.
     *
     * Nothing here clears [isServiceRunning] on its own. That was tried and it is
     * what produced the defect this replaced: the launch path wrote "nothing is
     * running" while a restart was already in flight, and the check on the far
     * side of the backoff read it as the user having stopped the server and
     * returned. One owner ends a run -- [enterTerminalState], reached when the
     * budget is gone -- and everything else either retries or leaves.
     */
    private suspend fun retryOrGiveUp() {
        // A stop still running owns what comes next: see [handleServerCrash].
        when (crashAction(isServiceRunning && !stopInFlight, restartCount)) {
            CrashAction.IGNORE -> return

            CrashAction.GIVE_UP -> enterTerminalState()

            CrashAction.RESTART -> {
                // Captured before the wait, compared after. See [runId].
                val startedRun = runId
                restartCount++
                // The superseded attempt ends here, not when its own poll expires.
                //
                // [ProcessManager.waitForReady] asks the port and never the
                // process, so it runs its whole READY_POLL_TIMEOUT_MS budget even
                // though the process it waits for has just died -- which is the
                // crash being handled. [launchServer] normally prevents the
                // overlap by cancelling the previous job as its first act, but
                // that only helps while the backoff is shorter than what remains
                // of the poll, and by the last attempt the backoff alone exceeds
                // the whole poll. Cancelling here makes the handover immediate,
                // and stops half a minute of HTTP probes against a port whose
                // process is known to be gone.
                cancelLaunch()
                delay(restartBackoffMs(restartCount))
                // Checked again on the far side of the pause, which is measured in
                // seconds and grows. Stop can land while it elapses, and so can a
                // Stop followed by a relaunch -- which is why the run is compared
                // and not just the flag. Restarting the server the user just
                // stopped, or restarting on top of one a newer run has already
                // started, are both outcomes nothing downstream would explain.
                if (!stillOurRun(isServiceRunning, startedRun, runId)) return
                launchServer()
            }
        }
    }

    /** Records a ready server and tells whoever is listening. */
    private fun announceReady() {
        if (!isServiceRunning || stopInFlight || destroyed) return
        // The instant this server became ready, and deliberately not the retry
        // budget with it. What earns a fresh budget is a server that LASTED, and
        // the difference between two readiness announcements is not that: it is
        // the previous server's uptime PLUS the backoff and the whole start poll
        // that followed its death, up to sixty-two seconds during which no server
        // existed at all. Judging recovery here therefore credited a device that
        // kills the server twenty seconds after every start with having recovered
        // by the fifth attempt, so the count never reached [MAX_RESTARTS],
        // [enterTerminalState] was unreachable, and the workbench reloaded every
        // half minute for as long as the app stayed open. The judgement lives in
        // [handleServerCrash], where the uptime is a knowable number; this is only
        // the reading it is judged against. See [READY_STABLE_MS].
        lastReadyAt = SystemClock.elapsedRealtime()
        // The message half of an episode does end here, and unconditionally,
        // which is the half that is not about the budget. Whatever failure was
        // raised before this server came up has been answered by it coming up, so
        // the next failure is a new one and has to be heard. Leaving the throttle
        // set until some later death happens to refill the budget would silence
        // the first failure of every later episode in the same run.
        failureRaised = false
        startupNotice = null
        Logger.i(tag, "Server is ready on port ${processManager.port}")
        // Unconditional, and that is the fix for what the guarded version got
        // wrong. [degradableNotificationText] derives the line every time the
        // card is built, so re-posting is always right and never needs to know
        // which way the state moved. A guard that fired only when the condition
        // arrived covered half of it: nothing re-posted when it went away, so a
        // healthy session kept telling the user something was wrong with it.
        //
        // Deliberately not [reportStartupNotice], which is the path that reads
        // "the server is not serving": MainActivity toasts one of those and
        // returns WITHOUT loading the editor. A server running on a ceiling the
        // app chose for it is serving, and the user should get their editor. What
        // is wrong is narrower than the startup path can express, so it goes on
        // the card instead, where it lasts as long as the condition does rather
        // than for a toast.
        refreshNotification()
        val sameServer = processManager.continuesAnnouncedServer()
        processManager.markReadyAnnounced()
        onServerReady?.invoke(processManager.port, sameServer)
    }

    /**
     * Keeps asking after the start poll has given up.
     *
     * The bound on [ProcessManager.waitForReady] is patience, not a verdict, and
     * separating the two is the whole of this function. Without it the app had a
     * cliff: a start slower than the poll left `isReady()` false permanently,
     * both call sites in `MainActivity` refused, `onServerReady` could never fire
     * because the coroutine that fires it had already returned, and the only ways
     * out were a crash or a kill. A server that was running and serving could not
     * be reached.
     *
     * Bounded by whether a server of ours is still there rather than by time,
     * which is the honest bound: while there is one the answer can still change,
     * and when it goes the watchdog takes over -- `onServerCrashed` drives the
     * restart, so this loop leaves quietly rather than reporting a failure the
     * crash path is about to report properly.
     *
     * "Still there" and not `isRunning()`, which is the process and only the
     * process. An adopted server has none, so the narrower question ended this
     * loop on its first turn for a server that was serving; the watch inside
     * [ProcessManager] is what reports an adopted one going away, through the
     * same `onServerCrashed`.
     *
     * The public origin is reserved before the private backend starts. Failure
     * to reserve it returns NOT_STARTED without creating a process.
     *
     * Separating patience from a verdict is only half of it, though, and the
     * first version of this stopped there. A process that stays alive and never
     * answers then produced *no* verdict at all: nothing raised, nothing recorded
     * for the next activity to read, nothing on the notification, and a user in
     * front of a placeholder that is indistinguishable from still-loading. That
     * traded a wrong answer for no answer, and no answer is the harder one to
     * act on. So the verdict is separated from the *informing* as well: the loop
     * never gives up, and at [LATE_READY_NOTICE_MS] it says so once.
     *
     * That state is not hypothetical in kind. [ProcessManager.isServerHealthy]
     * accepts only 200 from `/version`, and its own documentation records why it
     * is that route: `/` began answering 403 once the server required a
     * connection token, which made every probe against it wrong while the server
     * was serving perfectly. The same change one endpoint over leaves a process
     * that is alive, bound and serving while [ProcessManager.probeReadiness]
     * answers false forever; so does a VS Code bump that rewords the listening
     * line that probe waits for (`SERVER_LISTENING_LINE`), which
     * `verify-server-tree.py` checks the packaged tree for at build time.
     *
     * The interval widens rather than the loop ending, which bounds the cost
     * without bounding the time: two seconds while an answer is still plausible,
     * a slow heartbeat after that. Waiting is free; asking is not.
     */
    private suspend fun awaitLateReadiness() {
        val startedAt = SystemClock.elapsedRealtime()
        val epoch = processManager.serverEpoch
        var noticed = false

        // The same question the launch outcome asks, and for the same reason: an
        // adopted server has no Process, so `isRunning()` would end this loop on
        // its first turn for a server that is perfectly capable of answering a
        // moment later. The adoption watch inside [ProcessManager] is what bounds
        // the adopted half, reporting through the crash path, which cancels this
        // job.
        while (processManager.hasLiveServer() && processManager.serverEpoch == epoch) {
            val elapsedBeforeDelay = SystemClock.elapsedRealtime() - startedAt
            if (elapsedBeforeDelay >= LATE_READY_MAX_WAIT_MS) {
                failLateReadiness(epoch)
                return
            }
            val pollDelay = lateReadinessPollMs(elapsedBeforeDelay)
                .coerceAtMost((LATE_READY_MAX_WAIT_MS - elapsedBeforeDelay).coerceAtLeast(1L))
            delay(pollDelay)

            if (processManager.serverEpoch != epoch) return
            val ready = withContext(Dispatchers.IO) { processManager.probeReadiness() }
            if (ready) {
                if (processManager.serverEpoch != epoch || !isServiceRunning || stopInFlight || destroyed) return
                Logger.i(tag, "Server answered after the start poll had given up")
                announceReady()
                return
            }

            val elapsed = SystemClock.elapsedRealtime() - startedAt
            if (elapsed >= LATE_READY_MAX_WAIT_MS) {
                failLateReadiness(epoch)
                return
            }
            if (!noticed && elapsed >= LATE_READY_NOTICE_MS) {
                noticed = true
                Logger.w(tag, "Server still has not answered; saying so while continuing to ask")
                // Not error_server_timeout, which is what the branch above says
                // when the process is gone. This one is said while the server is
                // still being waited for, so it has to read as a status rather
                // than an ending -- and a message that reads as an ending is how
                // the whole of this loop stops meaning anything to the person
                // reading it.
                reportStartupNotice(getString(R.string.status_server_slow_start), topic = TOPIC_SLOW_START)
            }
        }
        // "No server of ours" rather than "the process exited", because this loop
        // is bounded by [ProcessManager.hasLiveServer] and an adopted server has
        // no process at all: it leaves here when the adoption watch clears the
        // flag just as readily as when a spawned process dies.
        Logger.w(tag, "No server of ours is left to answer; nothing more to ask")
    }

    private suspend fun failLateReadiness(expectedEpoch: Int) {
        Logger.e(tag, "Server did not become ready within ${LATE_READY_MAX_WAIT_MS / 1000}s; stopping wedged server")
        val stopped = withContext(Dispatchers.IO) { processManager.stopServerIfEpoch(expectedEpoch) }
        if (!stopped || !isServiceRunning || stopInFlight || destroyed) return
        reportFailure(getString(R.string.error_server_timeout))
        serviceScope.launch { retryOrGiveUp() }
    }

    /**
     * Says something about the start, now and later.
     *
     * Both halves matter and only the first used to happen. The callback reaches
     * an activity that is bound *now*; the field reaches the next one to bind,
     * which on a start that outlives its activity is the only one there is. See
     * [lastStartupNotice] for why neither is called a failure.
     */
    private fun reportFailure(message: String) {
        // The record is NOT throttled. Only the callback is, and separating them
        // is the whole of this function.
        //
        // They are two different audiences. `onServerError` reaches a client that
        // is bound right now, and `MainActivity` answers it with a long toast, so
        // repeating it turns one failure into a queue of six. [startupNotice] is
        // read on demand by a client that binds LATER -- that is the only reason
        // the field exists, as [lastStartupNotice] says -- and nobody sees it
        // twice, so throttling it buys nothing and costs the thing it was for.
        //
        // Throttling both is what an earlier draft of this did, and [launchServer]
        // nulls the field at the top of every attempt, so from the second attempt
        // onward the gate returned before restoring it. `lastStartupNotice()`
        // answered null for the rest of the episode: a client binding into that
        // window sat on the placeholder with nothing said, which is the harm the
        // throttle was added to prevent, moved rather than removed.
        startupNotice = StartupNotice(message, terminal = false)
        if (failureRaised) return
        failureRaised = true
        onServerError?.invoke(message)
    }

    private fun reportStartupNotice(message: String, terminal: Boolean = false, topic: String? = null) {
        startupNotice = StartupNotice(message, terminal, topic)
        // A terminal notice is followed at once by [onServerGaveUp], whose page says it to a client
        // already bound, and is recorded above for one that binds later. Raised here as well it was a
        // notice that page took down the moment it came up: a dialog that flashed wherever the text is
        // too long for a toast.
        if (!terminal) onServerError?.invoke(message)
    }

    /**
     * Ends the current failure episode: the next one gets a full retry budget and
     * its own first message.
     *
     * The two always move together, which is why they are one function rather
     * than a pair repeated three times. Every place that refreshes the budget is
     * also a place a fresh failure deserves to be heard (a server that had lasted
     * died, the user stopped it, or the budget ran out), and an earlier draft
     * refreshed the budget at all three and the message key at none of them.
     * [announceReady] clears the message half on its own, because a server coming
     * up answers the failure that preceded it without yet having lasted long
     * enough to earn anything back.
     */
    private fun endFailureEpisode() {
        restartCount = 0
        failureRaised = false
        // Parked with the budget: whatever server this run had is gone, so there
        // is no uptime left for the next death to be judged against, and a run
        // that never gets one must not be credited with an uptime it never had.
        lastReadyAt = NEVER_READY_AT
    }

    /**
     * Routes [ProcessManager.onServerCrashed] into [handleServerCrash].
     *
     * The hop onto [serviceScope] is the point. That callback fires on the
     * watchdog thread, and what it reaches for ([restartCount] and [launchJob])
     * is also read and written by [launchServer]'s coroutine. Neither field was
     * synchronised, so the watchdog could raise the count while the coroutine
     * reset it, and `launchJob?.cancel()` followed by an assignment is a compound
     * action two threads can interleave into an orphaned coroutine that is still
     * polling for readiness on a server nobody is waiting for.
     *
     * `@Volatile` would not have fixed that second one: it makes each access
     * visible, not the pair atomic. Confining both fields to one dispatcher does,
     * and it needs no additional state to say so.
     *
     * A cancelled scope drops this silently, which is exactly what should happen
     * after [onDestroy].
     */
    private fun setupProcessCallbacks() {
        processManager.onServerCrashed = { exitCode ->
            dispatchServerCrash(serviceScope, processManager, exitCode, ::handleServerCrash)
        }
    }

    /**
     * Decides what a crashed server gets: another attempt after a growing pause,
     * or the terminal state.
     */
    private suspend fun handleServerCrash(exitCode: Int, epoch: Int) {
        // A report that arrives after the service has stopped describes a process
        // the user asked to be rid of. The watchdog suppresses the expected exit
        // itself, but a crash already on its way to this scope when Stop was
        // pressed still lands here; reviving it, or rewriting a notification
        // that has just been taken down, would both be wrong. So does one that
        // lands while that stop still runs after a start arrived: the start set
        // [isServiceRunning] again and is [stopEnded]'s to launch, and a retry
        // here would be a second chain beside that launch.
        val action = crashAction(isServiceRunning && !stopInFlight, restartCount)
        if (action == CrashAction.IGNORE) {
            Logger.i(tag, "Server exit ($exitCode) after the service stopped; nothing to restart")
            return
        }

        // A server that held for [READY_STABLE_MS] before dying recovered from
        // whatever episode preceded it, so the death that ends it opens a fresh
        // budget rather than spending the last of an old one. Judged here because
        // this is the only moment its uptime exists as a number: everything after
        // it, the backoff and then the start poll, is time with no server in it,
        // and folding that waiting into the measurement is what let a server that
        // lasted twenty seconds pass for one that lasted a minute.
        //
        // Not in [retryOrGiveUp], for the same reason [chargeHeapOverride] is not
        // there either: two paths reach it for one death, and only this one is fed
        // by a server that ever ran. Consuming [lastReadyAt] here, before
        // [chargeHeapOverride] suspends, ensures a crash loop of replacements that
        // never reach [announceReady] cannot inherit an earlier server's timestamp
        // once the clock passes [READY_STABLE_MS], and cannot overwrite a
        // replacement run's readiness recorded while preference I/O was in flight.
        //
        // A server ended for its silence held only until that began. The silence is as long as the window,
        // so counted in it every such death was a recovery, and one that hangs each time was never given up.
        val silent = when (exitCode) {
            ENDED_WHEN_SILENT, ADOPTED_SERVER_LOST -> processManager.silentForMs
            else -> 0L
        }
        if (readinessIsRecovery(SystemClock.elapsedRealtime() - silent, lastReadyAt)) {
            endFailureEpisode()
        }
        lastReadyAt = NEVER_READY_AT
        Logger.w(tag, "Server crashed (exit=$exitCode), restart #${restartCount + 1}")
        chargeHeapOverride(exitCode, epoch)
        // Preference I/O can outlive a stop and a replacement start.
        if (processManager.serverEpoch != epoch) return
        // The decision and the waiting both live in [retryOrGiveUp], shared with
        // the start path. Recomputing `crashAction` there costs nothing, and it
        // is what lets the refill above count: the `action` read at the top of
        // this function answers only the IGNORE question, which the budget does
        // not enter into, while the decision that spends an attempt is taken
        // after a server that lasted has been credited. The charge above
        // suspends, so the two reads are not separated by non-suspending
        // statements alone; what keeps them on one thread is that both fields are
        // confined to this dispatcher and the charge resumes on it before
        // returning.
        retryOrGiveUp()
    }

    /**
     * Spends one of a user-chosen heap ceiling's lives, when this death was one.
     *
     * Only a ceiling the user RAISED has lives to spend, which is the question
     * [ProcessManager.heapOverrideValueInEffect] answers. The remedy at the end of the
     * budget is to fall back to the derived ceiling, and for a value the user
     * lowered that is the larger number, on the device that was being killed at
     * the smaller one.
     *
     * Placed in [handleServerCrash] and NOT in [retryOrGiveUp], which is the more
     * obvious home and is the wrong one. Two paths reach [retryOrGiveUp] for a
     * single death -- the watchdog through here, and [launchServer]'s
     * `endsUnreported` branch -- so a counter incremented there would charge one
     * kill twice and disable a value after a death and a half.
     *
     * Decided on this dispatcher, like every other piece of state this service
     * keeps, and for the same reason the class header gives. Only the two touches
     * of the preference file hop off it, and the body says why.
     *
     * The notification is raised only at the boundary, not on every kill. Before
     * the boundary the server is still being restarted with the user's value and
     * telling them it has been turned off would be untrue; at it, the next start
     * will ignore the value and they need to know why the editor's behaviour just
     * changed under them.
     */
    // Lint does not hold the commit below. ApplySharedPref flags a call to
    // `Editor.commit()`, not the KTX `edit(commit = true)` written here, so
    // lint says nothing if it becomes apply(), which turns the latch off
    // silently.
    // `the count is committed rather than deferred` is the guard.
    private suspend fun chargeHeapOverride(exitCode: Int, epoch: Int) {
        val endedValue = processManager.heapOverrideValueInEffect(epoch) ?: return
        // Both touches of the preference file hop to IO; the decision between them
        // and the message after them do not. `getSharedPreferences` blocks the
        // caller until the file has been parsed, and `commit()` writes it back
        // synchronously, so on this dispatcher they are disk work sitting in front
        // of the notification this method may go on to raise.
        //
        // Suspending rather than launching, because the order is what the latch is
        // made of: [handleServerCrash] must not reach [retryOrGiveUp] until the
        // count is on disk, since the start that follows reads it straight back in
        // `ProcessManager.requestedHeapCeiling` to decide whether the user's value
        // still gets to be honoured.
        // NonCancellable, and that is the half of this that is not about threads.
        // `withContext` is a cancellation point and this scope is cancelled in
        // `onDestroy`, so a crash arriving while the service is being torn down
        // could reach the read and never reach the write. What is written is not
        // work in progress a cancelled caller no longer wants: it is the record of
        // a death that has already happened, and losing it means a ceiling that
        // kills the server every time is never charged for the last of those kills
        // and so is never suspended. Before these touches hopped off this
        // dispatcher the read and the write ran to completion once entered, and
        // this is what keeps that true.
        //
        // One block rather than three, so nothing can land between the read and
        // the write that is based on it.
        //
        // commit(), not apply(): the event being recorded is a SIGKILL, and the
        // kill of this app's own process often follows the one it is reacting to.
        // apply()'s deferred write is exactly what loses that race, and a latch
        // whose count does not survive is a latch that never latches.
        // Null when this death does not move the count, which is every exit that is
        // not the kill the ceiling is charged for, and the early return it drives is
        // what keeps the line below and the notice after it from firing on an
        // ordinary crash.
        val after = withContext(NonCancellable + Dispatchers.IO) {
            synchronized(heapOverridePrefsLock) {
                val prefs = getSharedPreferences(HEAP_PREFS_NAME, MODE_PRIVATE)
                if (prefs.getInt(PREF_HEAP_VALUE_SEEN, 0) != endedValue) return@synchronized null
                val before = prefs.getInt(PREF_HEAP_KILLS, 0)
                val charged = heapKillsAfter(exitCode, overrideRaisedCeiling = true, current = before)
                if (charged == before) return@synchronized null
                prefs.edit(commit = true) { putInt(PREF_HEAP_KILLS, charged) }
                charged
            }
        } ?: return
        // Keep the death recorded without publishing its warning into a replacement run.
        if (processManager.serverEpoch != epoch) return
        Logger.w(tag, "Server killed with a user heap ceiling in effect ($after of $HEAP_OVERRIDE_KILL_BUDGET)")
        if (heapOverrideSuspended(after)) {
            reportStartupNotice(getString(R.string.heap_override_suspended))
        }
    }

    /**
     * Records, where the user can actually see it, that the server is not coming
     * back.
     *
     * This branch used to log and raise [onServerError], which is null until an
     * activity binds and a Toast afterwards, so on a headless crash loop it
     * reached nobody, and the notification went on reading "VSCodroid is running"
     * over a server that had stopped five attempts ago.
     *
     * The notification is rewritten through `startForeground` rather than posted
     * again, because updating the foreground notification needs no notification
     * permission of its own; a separate `notify()` on API 33+ does. It is then
     * detached rather than removed: it is the only place this state is visible
     * once the activity is gone, so it has to outlive the foreground status
     * instead of disappearing with it.
     *
     * Clearing [isServiceRunning] is what makes the app recoverable. The flag
     * otherwise stays true for the life of the process, and this service outlives
     * the activity, so relaunching would bind to a service that believes it is
     * already running, start nothing, and leave the editor waiting for a
     * readiness callback that can no longer fire.
     *
     * The service deliberately does not stop itself here. Stopping is not what
     * makes the state visible, and staying alive is what lets the next
     * `onStartCommand` recover in place, with the port the workbench's IndexedDB
     * is already bound to. The connection token is not kept: the next spawn
     * replaces it.
     */
    private fun enterTerminalState() {
        Logger.e(tag, "Max restarts exceeded ($MAX_RESTARTS)")
        cancelLaunch()
        stopServingRecoverably()
        // Recorded as well as raised: this is the terminal state, so an activity
        // that binds after it has to be told too. The notification says the same
        // thing, but the notification is not on screen while the editor is.
        reportStartupNotice(getString(R.string.notification_text_stopped), terminal = true)
        onServerGaveUp?.invoke(true)
    }

    /**
     * Leaves the service alive, saying it is not serving, and able to be started
     * again.
     *
     * The whole of it is [isServiceRunning] and the notification, and the flag is
     * the part that matters. [onStartCommand] guards on it, so while it is true a
     * relaunch is a no-op: `startForegroundService` reaches a body that is
     * skipped, nothing is started, and the editor waits for a readiness callback
     * that nothing will fire. That is the state a failed start used to leave --
     * for the life of the process, with the notification still reading "VSCodroid
     * is running" and offering to Stop a server that does not exist. The only way
     * out was to press that Stop, or to force-stop the app.
     *
     * It is a function rather than four lines inside [enterTerminalState] because
     * ending a run is one operation with one owner, and it took two wrong shapes
     * to find that. Calling it from the launch path directly was the first: it
     * cleared the flag while a restart was already waiting out its backoff, and
     * the check on the far side read that as the user having stopped the server
     * and returned without restarting. So the launch path now hands unreported
     * runs to [retryOrGiveUp] instead, and this is reached from one place --
     * [enterTerminalState], when the budget is gone.
     *
     * The notification is rewritten through `startForeground` rather than posted
     * again, because updating the foreground notification needs no notification
     * permission of its own; a separate `notify()` on API 33+ does. It is then
     * detached rather than removed: it is the only place this state is visible
     * once the activity is gone, so it has to outlive the foreground status
     * instead of disappearing with it.
     *
     * The service deliberately does not stop itself. Stopping is not what makes
     * the state visible, and staying alive is what lets the next `onStartCommand`
     * recover in place, with the port the workbench's IndexedDB is already bound
     * to. The connection token is not kept: the next spawn replaces it.
     *
     * Deliberately does **not** cancel the launch coroutine. [enterTerminalState]
     * does that first, and it is reached from a job that is not the launch job, so
     * the cancel lands on something other than its own caller.
     */
    private fun stopServingRecoverably() {
        isServiceRunning = false
        servingProcessWide = false
        // This run is over too, for the same reason [shutdown] says so.
        runId++
        // A fresh budget and a fresh first message for whoever starts it next.
        // Readiness was once the only reset, so a run that ended without ever
        // becoming ready left its count standing: a user who relaunched after five
        // crashes got one retry rather than five, and nothing on screen said why.
        // This is the end of a run, and the next one is not a continuation of it.
        endFailureEpisode()
        // Withdraw gateway routing immediately so clients get HTTP 503 while keeping
        // the public origin bound for Retry, then reap any lingering child off the main thread.
        processManager.withdrawForTerminalState()?.let(::reapOffMainThread)
        ServiceCompat.startForeground(
            this,
            VSCodroidApp.NOTIFICATION_ID,
            createNotification(
                getString(R.string.notification_title_stopped),
                getString(R.string.notification_text_stopped),
                serverRunning = false,
            ),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        )
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_DETACH)
    }

    /**
     * The running card's line, derived rather than remembered.
     *
     * The condition it reports is raised by a crash and the card is rebuilt on
     * the readiness that follows the restart, so the card is built once before
     * the answer exists and again after. Holding the answer in a field would mean
     * [refreshNotification] rebuilding with defaults and quietly reverting it,
     * which is the shape of bug that outlives whoever wrote it. Asking
     * [ProcessManager] each time cannot drift.
     *
     * The suspended heap ceiling is here rather than only in [chargeHeapOverride]
     * because that path cannot reach a user who is not looking. It raises the
     * message through [reportStartupNotice], which fires a callback that is null
     * with no activity bound and records a notice that the retry's own
     * [launchServer] clears as its first statement -- so the whole of it can last
     * one backoff, two seconds at the first attempt. The suspension itself lasts
     * until the user edits the value. This card is where a condition that outlives
     * a toast belongs.
     *
     * An adopted server used to have a line of its own here, telling the user
     * the session had no network. That was true while `assets/server.js` bound
     * the DNS proxy inside the bootstrap: an adopted server is by construction
     * one whose bootstrap is gone, so it went on pointing HTTPS_PROXY at a closed
     * port for the rest of its life. The proxy is now preloaded into the child
     * that bootstrap forks and lives exactly as long as it does, so the proxy the
     * survivor lost is back and that particular line has nothing left to report.
     * Check those two files before adding one back.
     *
     * The process monitor follows the same lifecycle: `assets/server.js`
     * preloads `assets/process-monitor.js` into the editor server
     * (`server-main.js`) rather than running it inside the bootstrap process,
     * so process counts and idle language-server marking continue updating
     * after bootstrap exit and server adoption. `ProcessManager.isAdopted` is
     * still the right question for whether we CONTROL the server; it is no
     * longer a question about either the network proxy or process metrics.
     */
    private fun degradableNotificationText(): String = when {
        processManager.heapOverrideIgnored() -> getString(R.string.heap_override_suspended)
        else -> getString(R.string.notification_text)
    }

    /**
     * Builds the notification shown while the server is running, (with
     * [serverRunning] cleared and its own wording) the one left behind after it
     * has stopped for good, and (with [offersStop] cleared) setup's.
     *
     * Always tapping through to [MainActivity], and carrying the Stop action on
     * every card but setup's, which has no server behind it. [serverRunning]
     * governs only whether the notification is ongoing, one the user cannot
     * dismiss, which is only fair while something is still running behind it.
     *
     * The action used to be withheld from the stopped card, on the reasoning that
     * it is a `PendingIntent.getService` and sending one at a service whose
     * process has been reclaimed is a background service start. **Measured on an
     * API 36 emulator, that is not what happens.** With the process confirmed gone
     * by both `ps` and `pidof`, tapping the action from the shade created the
     * process for the service and ran the stop:
     *
     *     ActivityManager: Start proc 7532:com.vscodroid.debug for service .../NodeService
     *     NodeService: Service created
     *     NodeService: Stop requested from the notification
     *
     * No ForegroundServiceStartNotAllowedException, no
     * BackgroundServiceStartNotAllowedException, nothing refused. A notification
     * action is a user-initiated send and is exempted.
     *
     * Withholding it was therefore not protection, it was the only lever removed.
     * `MainActivity` is `singleTask` and re-issues the service start only from
     * `onCreate`, so while that activity lives nothing else can restart the
     * service: the launcher tap reaches `onNewIntent`, which handles the OAuth
     * relay and nothing else. With no Stop on the card there was no way back at
     * all short of force-stopping the app.
     */

    private fun createNotification(
        title: String = getString(R.string.notification_title),
        text: String = degradableNotificationText(),
        serverRunning: Boolean = true,
        offersStop: Boolean = true,
    ): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pendingOpen = PendingIntent.getActivity(
            this, 0, openIntent, PendingIntent.FLAG_IMMUTABLE
        )

        val builder = NotificationCompat.Builder(this, VSCodroidApp.NOTIFICATION_CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(text)
            // The expanded form of the same line, because without a style the card
            // renders ONE truncated line in both its collapsed and expanded state.
            // The longest thing that reaches here is `heap_override_suspended`, a
            // little over 160 characters, and the half that goes missing is the
            // actionable half: the name of the settings key to change, which is
            // the whole point of the sentence. This card is the only
            // surface that outlives both the toast and the startup notice, so a
            // message truncated here is a message the user never gets.
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(pendingOpen)
            .setOngoing(serverRunning)
            .setSilent(true)
            // A stated intent, not a fix for anything measured here. Android 12+
            // is documented to hold a foreground-service notification back for
            // about ten seconds when its channel sits below IMPORTANCE_DEFAULT,
            // which this one does at IMPORTANCE_LOW, but the delay did not
            // reproduce: on an API 36 emulator the NotificationRecord was already
            // present three seconds after launch both with this call and without
            // it. Whether the emulator does not apply the deferral, or the
            // deferral needs conditions that run did not create, is not known.
            //
            // Kept because it is the documented way to say "show this now" and
            // costs nothing, and because a server the user cannot see is also a
            // server the user cannot stop: the Stop action lives on this card.
            // Do not write it up as having fixed a delay; nobody has seen one.
            //
            // Not in tension with setSilent above: that governs whether it makes
            // a sound, this governs whether it waits.
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)

        // On both of the server's cards. On the stopped one it is the only route
        // back: see the KDoc above for what was measured about sending it at a
        // reclaimed process, and why withholding it left no way out at all.
        if (offersStop) {
            val stopIntent = Intent(this, NodeService::class.java).apply {
                action = ACTION_STOP
            }
            val pendingStop = PendingIntent.getService(
                this, 0, stopIntent, PendingIntent.FLAG_IMMUTABLE
            )
            builder.addAction(0, getString(R.string.action_stop), pendingStop)
        }

        return builder.build()
    }

    companion object {
        /** Intent action to gracefully stop the server and this service. */
        const val ACTION_STOP = "com.vscodroid.action.STOP_SERVER"

        /** Intent action to stop any running server and launch a fresh one in place. */
        const val ACTION_RESTART = "com.vscodroid.action.RESTART_SERVER"

        @Volatile
        private var servingProcessWide = false

        @Volatile
        private var stopInFlightProcessWide = false

        /** Whether this process's [NodeService] is currently serving. */
        internal val isServing: Boolean
            get() = servingProcessWide

        /** Whether this process's [NodeService] is currently stopping or restarting a server. */
        internal val isStopInFlight: Boolean
            get() = stopInFlightProcessWide

        /**
         * Hold the process while first-run setup writes, without starting a server.
         *
         * Extraction copies 810 MiB out of the APK and takes minutes, and until
         * this existed the only thing keeping the process alive through it was an
         * Activity the user could leave. A stopped Activity's process is among the
         * first the low-memory killer takes, and what it takes is the middle of a
         * write; the run then resumes rather than restarting, but resuming still
         * costs the user the wait twice.
         *
         * Deliberately NOT [ACTION_STOP]'s opposite: this promotes to the
         * foreground and starts nothing. [isServiceRunning] stays false, which is
         * what lets the real start that follows be answered with
         * [StartCommand.SERVE] rather than [StartCommand.ALREADY_SERVING]. Getting
         * that wrong is silent and total: the editor would open on a server that
         * was never launched.
         */
        const val ACTION_HOLD = "com.vscodroid.action.HOLD_FOR_SETUP"

        /**
         * Release the hold [ACTION_HOLD] took.
         *
         * Ends the service when nothing is serving, and is a no-op when something
         * is, because by then the foreground status belongs to the server.
         */
        const val ACTION_RELEASE_HOLD = "com.vscodroid.action.RELEASE_SETUP_HOLD"

        /** The topic of `status_server_slow_start`, which readiness takes back. */
        const val TOPIC_SLOW_START = "server_slow_start"
    }
}

/** Maximum number of automatic restart attempts before giving up. */
internal const val MAX_RESTARTS = 5

/** Delay before the first restart attempt. Each later attempt doubles it. */
internal const val RESTART_DELAY_MS = 2000L

/** Cap on the doubling, so the wait cannot grow without bound. */
internal const val MAX_BACKOFF_SHIFT = 4

/**
 * How long a ready server has to last before its readiness counts as recovery.
 *
 * [MAX_RESTARTS] is only a bound while something spends the budget. A server
 * that binds, answers, and is killed again seconds later has recovered from
 * nothing, so refilling on that readiness leaves the count oscillating between
 * zero and one and [enterTerminalState] unreachable: the workspace reloads
 * every twenty-odd seconds for as long as the app is open, the notification
 * goes on saying it is running, and the user is never told the device cannot
 * hold this workspace nor offered the page that would let them retry.
 *
 * A minute rather than something derived from the poll timeout, which measures
 * how long to wait for a server rather than how long one survived. It is long
 * enough that a memory kill under load lands inside the window, and short
 * enough that a person who fixes the cause and reopens is not still being
 * judged by it.
 */
internal const val READY_STABLE_MS = 60_000L

/**
 * What [NodeService.lastReadyAt] holds while the current server has not reported ready.
 *
 * In the future rather than in the past, and that direction is the whole of it.
 * The one question asked of that instant is how long the server that just died
 * had been ready, so a process with no readiness behind it has to answer "not long
 * enough". Parked in the past, which is where it sat while readiness itself
 * asked the question, every crash of a server that never answered would hand out
 * a fresh budget, and the terminal state would be unreachable for exactly the
 * run that cannot get a server up at all.
 *
 * Half of Long.MAX_VALUE so that subtracting it from a clock reading cannot
 * overflow.
 */
internal const val NEVER_READY_AT = Long.MAX_VALUE / 2

/**
 * Whether the server that has been ready since [lastReadyAt] lasted long enough
 * for its readiness to count as a recovery.
 *
 * Pure, and separate from [NodeService.handleServerCrash] for the reason
 * [crashAction] and [hasRestartBudget] are: the decision is the part worth
 * pinning, and the caller around it needs a Service to exist.
 *
 * The quantity matters as much as the comparison. `now` is the instant the
 * server DIED, not the instant the next one answered: the gap between two
 * readiness announcements also contains the backoff and the start poll between
 * them, which is time with no server in it. [NEVER_READY_AT] is far in the
 * future, so a run whose server never became ready answers false here without
 * that having to be a special case.
 */
internal fun readinessIsRecovery(
    now: Long,
    lastReadyAt: Long,
    window: Long = READY_STABLE_MS,
): Boolean = now - lastReadyAt >= window

/**
 * How often a server is asked again once the start poll has given up on it.
 *
 * Slower than the start poll's 200 ms because the urgency has passed and the
 * process may sit here for as long as it lives; fast enough that a server which
 * binds late is found within a couple of seconds of binding rather than at the
 * next thing that happens to ask.
 */
internal const val LATE_READY_POLL_MS = 2_000L

/**
 * How often it is asked once even a late answer has stopped being likely.
 *
 * The loop still never ends (a server can answer at any point while its process
 * lives), but by this stage the cost of asking matters more than the seconds
 * between an answer and noticing it. Two seconds forever is a probe every two
 * seconds for as long as a wedged process is alive, on a battery.
 */
internal const val LATE_READY_SLOW_POLL_MS = 30_000L

/**
 * How long the late poll runs before the app says the start is taking too long.
 *
 * Ninety seconds here, on top of the thirty the start poll has already spent:
 * two minutes before the app says anything at all.
 *
 * That total used to be justified as matching `scripts/device-test.sh`'s
 * `TIMEOUT=120`, and it does not: that number is the harness's wait for
 * first-run setup to finish, and its readiness wait is
 * `derive_ready_budget_seconds`, which is computed from READY_POLL_TIMEOUT_MS,
 * [MAX_RESTARTS], [RESTART_DELAY_MS] and [MAX_BACKOFF_SHIFT] and comes out around
 * four minutes. The harness reads these constants; nothing reads this one. So the
 * ninety seconds is a choice about when a person waiting deserves to be told
 * something, not a figure matched to anything, and moving it moves nothing else.
 *
 * It is a moment to speak, not a moment to stop. The message is raised and
 * recorded once and the loop carries on, so a server that answers afterwards
 * still opens the editor.
 */
internal const val LATE_READY_NOTICE_MS = 90_000L

/**
 * Maximum time [awaitLateReadiness] waits for a live process to answer before
 * treating it as wedged, stopping it, and handing recovery to [retryOrGiveUp].
 */
internal const val LATE_READY_MAX_WAIT_MS = 10 * 60_000L

/**
 * How long to wait before the next probe, given how long the late poll has run.
 *
 * A step rather than a curve, because the only thing it has to get right is that
 * the interval never reaches zero: the loop has no other brake, so an interval
 * of zero is a spin on the IO dispatcher for as long as a wedged process lives.
 */
internal fun lateReadinessPollMs(elapsedMs: Long): Long =
    if (elapsedMs < LATE_READY_NOTICE_MS) LATE_READY_POLL_MS else LATE_READY_SLOW_POLL_MS

/** Where one start attempt ends up. */
internal enum class LaunchOutcome {
    /** The process could not be spawned at all. */
    NOT_STARTED,

    /** The server answered inside the start poll. */
    READY,

    /** The poll gave up and the process is gone. */
    DIED_BEFORE_ANSWERING,

    /** The poll gave up, but the process is alive and may still answer. */
    STILL_COMING_UP,
}

/**
 * Which of the four outcomes a start attempt reaches.
 *
 * Extracted because the branch it replaces lived inside a coroutine on a
 * `Dispatchers.Main` scope owned by a `Service`, and nothing in a plain JVM can
 * reach either: `Service` needs a base context and the main dispatcher needs a
 * Looper. This suite has neither Robolectric nor `kotlinx-coroutines-test`, so
 * the whole of the start state machine was reached by no test at all -- the same
 * reason [hasRestartBudget] and [restartBackoffMs] sit out here.
 *
 * The steps arrive as suspending suppliers rather than as three booleans, and
 * that is the point rather than a convenience. Written to take values, every
 * caller would have to run all three before asking -- so a start that failed to
 * spawn would still sit through [ProcessManager.waitForReady]'s thirty-second
 * poll before being told it had failed. Short-circuiting is behaviour, so it is
 * expressed here where a test can hold it, instead of in the caller where the
 * previous version of it lived unobserved.
 */
internal suspend fun launchOutcome(
    start: suspend () -> Boolean,
    awaitReady: suspend () -> Boolean,
    isAlive: () -> Boolean,
): LaunchOutcome = when {
    !start() -> LaunchOutcome.NOT_STARTED
    awaitReady() -> LaunchOutcome.READY
    !isAlive() -> LaunchOutcome.DIED_BEFORE_ANSWERING
    else -> LaunchOutcome.STILL_COMING_UP
}

/**
 * Runs [startServer] and clears any Copilot restart flag that existed before a fresh
 * server process was spawned.
 *
 * Adopting a surviving editor server ([ServerStartOutcome.ADOPTED]) or failing to start
 * ([ServerStartOutcome.NOT_STARTED]) does not reload the editor server, so the restart
 * flag stays armed. Capturing the generation before [startServer] runs ensures a Copilot
 * install or uninstall finishing while or after the new process spawns is never cleared.
 */
internal fun startServerAndUpdateCopilotRestart(
    startServer: () -> ServerStartOutcome,
): Boolean {
    val copilotGeneration = ToolchainManager.copilotRestartGeneration()
    val outcome = startServer()
    if (outcome == ServerStartOutcome.SPAWNED) {
        ToolchainManager.clearCopilotRestartNeeded(copilotGeneration)
    }
    return outcome != ServerStartOutcome.NOT_STARTED
}

/**
 * Whether [outcome] means nothing else is going to report that this run ended, so
 * the launch path has to hand it to the retry budget itself.
 *
 * The distinction decides who owns the recovery, and getting it wrong is what
 * produced a defect worth writing down. `DIED_BEFORE_ANSWERING` looks like a
 * sibling of `NOT_STARTED` -- both end with nothing running -- but a process
 * existed and died, so `ProcessManager`'s watchdog has already reported it and
 * the crash path is already acting. Treating the two alike gives one death two
 * recoveries, and the slower of them writes its conclusion over the other's.
 *
 * NOT_STARTED creates no process and therefore has no watchdog or crash
 * callback. The launch path must send that failure to the retry budget.
 *
 * Exhaustive over the enum rather than an `else`, so adding an outcome is a
 * compile error here instead of a silent `false`.
 */
internal fun endsUnreported(outcome: LaunchOutcome): Boolean = when (outcome) {
    LaunchOutcome.NOT_STARTED -> true
    LaunchOutcome.READY,
    LaunchOutcome.STILL_COMING_UP,
    LaunchOutcome.DIED_BEFORE_ANSWERING -> false
}

/**
 * Whether a coroutine that has just woken from a backoff still belongs to the run
 * that started it.
 *
 * Two conditions and they catch different things. [serviceRunning] false means the
 * user stopped the server and nothing should restart it. The run comparison
 * catches the case the flag cannot: a Stop followed by a relaunch inside the same
 * backoff, which sets the flag back to true for a *different* run. A chain that
 * only re-read the flag would then restart on top of a server that new run had
 * already started -- refused as a live process, so it arrives as a start failure
 * with nothing actually wrong, and spends the budget down to the terminal state.
 *
 * A counter rather than a job handle because the crash route registers itself from
 * the watchdog thread, and a field written there is outside the single-dispatcher
 * confinement everything else in the service relies on. Comparing two ints read on
 * the main dispatcher needs no such promise.
 */
internal fun stillOurRun(serviceRunning: Boolean, startedRun: Int, currentRun: Int): Boolean =
    serviceRunning && startedRun == currentRun

/** Where one start command ends up. */
internal enum class StartCommand {
    /** The notification's Stop action; nothing is promoted and nothing is started. */
    STOP_REQUESTED,

    /** A start arriving at a service that is already serving. */
    ALREADY_SERVING,

    /** The service is in the foreground and the server may be launched. */
    SERVE,

    /** The foreground promotion was refused, so nothing is started. */
    STAND_DOWN,

    /** Promote and hold the process for first-run setup, starting no server. */
    HOLD,

    /** The foreground promotion for first-run setup's hold was refused, so no hold is kept. */
    HOLD_REFUSED,

    /** Give that hold back. */
    RELEASE_HOLD,

    /** Stop any existing server and launch a fresh one without closing the editor. */
    RESTART_REQUESTED,
}

/**
 * Which of the outcomes a start command reaches.
 *
 * Extracted for the reason [launchOutcome] gives: the branch it replaces lived in
 * a `Service` method, and nothing in a plain JVM can build one, so the decision
 * was reached by no test at all.
 *
 * The promotion arrives as a supplier rather than as a boolean because the ORDER
 * is the behaviour, not a detail of it. Written to take a value, every caller
 * would have to promote before asking, so the Stop action would promote the
 * service it is about to tear down, and a start arriving at a service that is
 * already serving would re-enter the foreground for nothing. Short-circuiting is
 * what is being pinned, so it is expressed where a test can hold it.
 *
 * A refused promotion is [StartCommand.STAND_DOWN] for a server start and
 * [StartCommand.HOLD_REFUSED] for a setup hold, never a quieter form of
 * [StartCommand.SERVE]. The caller has no card, so it has no Stop lever and
 * nowhere to say what happened, and a server started into that has nothing
 * tracking it. A refused setup hold stops quietly without recording a terminal
 * server-start failure for a server that was never requested.
 */
internal fun startCommand(
    action: String?,
    serviceRunning: Boolean,
    promote: () -> Boolean,
): StartCommand = when {
    action == NodeService.ACTION_STOP -> StartCommand.STOP_REQUESTED
    action == NodeService.ACTION_RELEASE_HOLD -> StartCommand.RELEASE_HOLD
    action == NodeService.ACTION_RESTART -> when {
        serviceRunning -> StartCommand.RESTART_REQUESTED
        promote() -> StartCommand.RESTART_REQUESTED
        else -> StartCommand.STAND_DOWN
    }
    // Ahead of the `serviceRunning` arm on purpose. A hold asked for while a
    // server is already up needs no promotion and must not be mistaken for one:
    // the process is held by that server, and answering SERVE here would start a
    // second one.
    action == NodeService.ACTION_HOLD -> when {
        serviceRunning -> StartCommand.ALREADY_SERVING
        promote() -> StartCommand.HOLD
        else -> StartCommand.HOLD_REFUSED
    }
    serviceRunning -> StartCommand.ALREADY_SERVING
    promote() -> StartCommand.SERVE
    else -> StartCommand.STAND_DOWN
}

/**
 * Runs [stop] on a thread of its own and then [ended] through [onMain], also when
 * [stop] throws, an error as much as an exception: the service is still to be
 * stopped, and a throw left on that thread would end the process, turning the
 * person's Stop into a crash. [NodeService.shutdown] says why the stop leaves the
 * main thread.
 */
internal fun stopOffMainThread(stop: () -> Unit, onMain: Executor, ended: () -> Unit) {
    Thread({
        try {
            stop()
        } catch (e: Throwable) {
            Logger.e("NodeService", "Stopping the server failed", e)
        } finally {
            onMain.execute(ended)
        }
    }, "server-stop").start()
}

private fun reapOffMainThread(reap: () -> Unit) {
    Thread({
        try {
            reap()
        } catch (e: Throwable) {
            Logger.e("NodeService", "Reaping the terminal server failed", e)
        }
    }, "server-terminal-reap").apply {
        isDaemon = true
        start()
    }
}

internal fun stopOnDestroyOffMainThread(processes: ProcessManager) {
    Thread({
        try {
            processes.stopServer()
        } catch (e: Throwable) {
            Logger.e("NodeService", "Stopping the server during destroy failed", e)
        }
    }, "server-destroy").apply {
        isDaemon = true
        start()
    }
}

/** What a crash report gets. */
internal enum class CrashAction {
    /** The service has stopped; the exit describes a process the user asked to be rid of. */
    IGNORE,

    /** The restart budget is spent. */
    GIVE_UP,

    /** Another attempt, after a pause. */
    RESTART,
}

/**
 * What to do about a server that has exited.
 *
 * [serviceRunning] is checked before the budget, and the order carries the
 * meaning: a crash already on its way to the service scope when Stop was pressed
 * still lands here, and spending a restart on it -- or worse, rewriting a
 * notification that has just been taken down -- would both be wrong. A stopped
 * service is not a failing one.
 */
internal fun crashAction(
    serviceRunning: Boolean,
    restartCount: Int,
    maxRestarts: Int = MAX_RESTARTS,
): CrashAction = when {
    !serviceRunning -> CrashAction.IGNORE
    !hasRestartBudget(restartCount, maxRestarts) -> CrashAction.GIVE_UP
    else -> CrashAction.RESTART
}

internal fun dispatchServerCrash(
    scope: CoroutineScope,
    manager: ProcessManager,
    exitCode: Int,
    handle: suspend (Int, Int) -> Unit,
) {
    val epoch = manager.serverEpoch
    scope.launch {
        if (manager.serverEpoch == epoch) handle(exitCode, epoch)
    }
}

/**
 * Whether a server that has already crashed [restartCount] times gets another
 * attempt.
 *
 * The boundary is the whole content: [MAX_RESTARTS] is a count of attempts, so
 * the fifth is granted and the sixth is not. Written as `<=` it silently becomes
 * six, and the only place that shows is a crash loop lasting a minute longer than
 * anyone intended.
 */
internal fun hasRestartBudget(restartCount: Int, maxRestarts: Int = MAX_RESTARTS): Boolean =
    restartCount < maxRestarts

/**
 * How long to wait before restart number [attempt], counting from one.
 *
 * Doubling, with the shift held inside a band rather than the result. Kotlin
 * masks a shift distance to the low six bits, so an unbounded `1L shl (n - 1)`
 * wraps back to `1 shl 0` at attempt 65 and retries instantly: the opposite of
 * a backoff, at the point where backing off matters most. The lower bound
 * matters for the same reason from the other end: a zero attempt would shift by
 * -1, which masks to 63 and produces a negative delay.
 *
 * Neither bound is reachable through the service today, because
 * [hasRestartBudget] gates the count first. They are here because a function is
 * the thing that gets reused, and a total one cannot be reused wrongly.
 */
internal fun restartBackoffMs(attempt: Int): Long =
    RESTART_DELAY_MS * (1L shl (attempt - 1).coerceIn(0, MAX_BACKOFF_SHIFT))
