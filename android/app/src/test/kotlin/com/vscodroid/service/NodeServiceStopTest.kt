package com.vscodroid.service

import android.app.Notification
import android.content.Intent
import android.os.SystemClock
import androidx.core.app.ServiceCompat
import com.vscodroid.setup.ToolchainManager
import com.vscodroid.util.Logger
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.spyk
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn

/**
 * Stop Server from the notification, run on a service whose framework half is mocked.
 *
 * Ending the server takes up to seconds (the bootstrap's own exit, an editor it left behind, a
 * temporary origin's listener), and it ran on the main thread, which froze the screen for that long.
 * It runs on a thread of its own now, with the foreground card kept until it has ended, and the
 * rest of the stop runs back on the main thread.
 */
class NodeServiceStopTest {
    private lateinit var service: NodeService
    private lateinit var processes: ProcessManager
    private val events = Collections.synchronizedList(mutableListOf<String>())
    private val posted = LinkedBlockingQueue<Runnable>()
    private val release = CountDownLatch(1)
    private val stopping = CountDownLatch(1)
    private lateinit var scope: CoroutineScope

    @BeforeEach
    fun setUp() {
        mockkObject(Logger)
        every { Logger.i(any(), any()) } just Runs
        every { Logger.w(any(), any(), any()) } just Runs
        every { Logger.e(any(), any(), any()) } just Runs
        mockkStatic(ServiceCompat::class)
        every { ServiceCompat.stopForeground(any(), any()) } answers { events += "stopForeground ${secondArg<Int>()}" }
        service = mockk(relaxed = true)
        processes = mockk(relaxed = true)
        every { processes.stopServer() } answers {
            events += "stopServer on ${Thread.currentThread().name}"
            stopping.countDown()
            release.await(10, TimeUnit.SECONDS)
            Unit
        }
        every { processes.releaseAwayOrigin() } answers { events += "releaseAwayOrigin on ${Thread.currentThread().name}" }
        NodeService::class.java.getDeclaredField("processManager").apply { isAccessible = true }.set(service, processes)
        every { service.mainExecutor } returns Executor { posted += it }
        every { service["shutdown"](any<Boolean>()) } answers { callOriginal() }
        every { service["stopEnded"]() } answers { callOriginal() }
        every { service.onStartCommand(any(), any(), any()) } answers { callOriginal() }
        every { service["promoteToForeground"](any<Boolean>()) } returns true
        every { service["removeNotification"]() } answers { events += "removeNotification" }
        every { service["launchServer"]() } answers { events += "launchServer" }
        every { service.stopSelf() } answers { events += "stopSelf" }
        every { service.onServerStopped } returns { events += "told" }
        every { service.awaitEditBackups } returns null
        every { service.editBackupsWaitMs } returns 60_000L
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        NodeService::class.java.getDeclaredField("serviceScope").apply { isAccessible = true }.set(service, scope)
    }

    @AfterEach
    fun tearDown() {
        release.countDown()
        scope.cancel()
        unmockkAll()
    }

    private fun stop() = service.onStartCommand(command(NodeService.ACTION_STOP), 0, 1)

    private fun command(action: String?) = mockk<Intent> { every { this@mockk.action } returns action }

    /** The main thread's turn once the stop thread has handed its end over. */
    private fun runEnd() {
        val end = posted.poll(10, TimeUnit.SECONDS)
        assertTrue(end != null, "the stop never handed its end to the main thread")
        end!!.run()
    }

    @Test
    fun `stop from the notification returns while the server is still being stopped`() {
        val returned = CountDownLatch(1)
        Thread { stop(); returned.countDown() }.start()

        assertTrue(returned.await(2, TimeUnit.SECONDS), "the stop held the calling thread, the main one, until the server was down")
        assertTrue(stopping.await(5, TimeUnit.SECONDS), "the server was never stopped")
        assertEquals(listOf("stopServer on server-stop"), events.toList(), "the card went, or the editor was told, before the server was down")

        release.countDown()
        runEnd()

        assertEquals(
            listOf(
                "stopServer on server-stop",
                "releaseAwayOrigin on server-stop",
                "stopForeground ${ServiceCompat.STOP_FOREGROUND_REMOVE}",
                "removeNotification",
                "stopSelf",
                "told",
            ),
            events.toList(),
            "a temporary origin is given up after the server, and the card goes and the editor is told only then",
        )
    }

    /** A notebook's backup is written by an extension, which ends with the server: a stop that came first lost the edit. */
    @Test
    fun `the server is ended only once the open editor has its edits' backups`() {
        for (action in listOf(NodeService.ACTION_STOP, NodeService.ACTION_RESTART)) {
            events.clear()
            val backups = CompletableDeferred<Unit>()
            every { service.awaitEditBackups } returns { backups.await() }
            service.onStartCommand(command(action), 0, 1)
            Thread.sleep(300)
            assertTrue(events.isEmpty(), "$action did not wait for the backups: ${events.toList()}")

            release.countDown()
            backups.complete(Unit)
            runEnd()
            assertEquals("stopServer on server-stop", events.first(), action)
        }
    }

    @Test
    fun `an editor that never says that it has them does not keep the server`() {
        every { service.editBackupsWaitMs } returns 200L
        every { service.awaitEditBackups } returns { awaitCancellation() }
        stop()
        assertTrue(stopping.await(5, TimeUnit.SECONDS), "the server was left running")
    }

    @Test
    fun `a service destroyed while it waits for the editor still ends the server`() {
        every { service.awaitEditBackups } returns { awaitCancellation() }
        stop()
        scope.cancel()
        assertTrue(stopping.await(5, TimeUnit.SECONDS), "the server was left running")
    }

    @Test
    fun `a start that arrives while the stop runs is launched when it ends, and keeps the card`() {
        stop()
        service.onStartCommand(command(null), 0, 2)
        assertTrue("launchServer" !in events, "a start launched while the old server was still running is refused as one already running")

        release.countDown()
        runEnd()

        assertEquals(listOf("stopServer on server-stop", "releaseAwayOrigin on server-stop", "launchServer"), events.toList())
    }

    @Test
    fun `a second stop while the first runs adds nothing`() {
        stop()
        stop()
        release.countDown()
        runEnd()

        verify(exactly = 1) { processes.stopServer() }
        assertEquals(1, events.count { it == "stopSelf" })
        assertTrue(posted.isEmpty(), "two ends were handed to the main thread")
    }

    @Test
    fun `a stop that throws still stops the service`() {
        every { processes.stopServer() } throws IllegalStateException("the kill was refused")
        stop()
        runEnd()

        assertTrue(events.containsAll(listOf("stopSelf", "told")), "a failed stop left the service and its card up: ${events.toList()}")
    }

    /**
     * A temporary origin, bound because home was busy, is given up by the stop so that the next start
     * tries home. A stop that threw skipped that, and the process went on holding the temporary port
     * for the next start to inherit.
     */
    @Test
    fun `a stop that throws still gives up a temporary origin`() {
        every { processes.stopServer() } throws IllegalStateException("the kill was refused")
        stop()
        runEnd()

        assertTrue("releaseAwayOrigin on server-stop" in events, "a failed stop kept the temporary origin: ${events.toList()}")
    }

    /**
     * An error from the stop, not an exception, left the stop thread uncaught, and on Android that ends
     * the process: the person who pressed Stop got a crash instead, with the stop's last steps undone.
     */
    @Test
    fun `an error from the stop stays on its thread, and the stop still ends`() {
        val escaped = LinkedBlockingQueue<Throwable>()
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, failure -> escaped += failure }
        try {
            every { processes.stopServer() } throws StackOverflowError()
            stop()
            runEnd()
            // The end is handed over before the thread leaves, so let it leave before asking what escaped.
            Thread.getAllStackTraces().keys.filter { it.name == "server-stop" }.forEach { it.join(5_000) }
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(previous)
        }

        assertTrue(escaped.isEmpty(), "the error left the stop thread: ${escaped.toList()}")
        assertTrue(
            events.containsAll(listOf("releaseAwayOrigin on server-stop", "stopSelf", "told")),
            "the stop did not end: ${events.toList()}",
        )
    }

    /**
     * The notice the last run left, a terminal one or a slow start, is about a server the person has
     * just stopped. Only a launch cleared it, and a start that arrives while the stop runs waits for
     * the stop to end before it launches, so a screen that bound meanwhile showed the stopped run's
     * failure instead of waiting for the new server.
     */
    @Test
    fun `a stop takes the last run's startup notice with it`() {
        every { service.lastStartupNotice() } answers { callOriginal() }
        NodeService::class.java.getDeclaredField("startupNotice").apply { isAccessible = true }
            .set(service, StartupNotice("the restart budget is spent", terminal = true))

        stop()
        service.onStartCommand(command(null), 0, 2)

        assertNull(service.lastStartupNotice(), "a screen that binds while the stop runs is shown the stopped run's notice")
    }

    /**
     * Setup's card is up for the minutes the unpack takes, and a Stop on it ran the whole stop: the
     * service left the foreground and stopped itself with setup still writing, the hold it takes against
     * the low-memory killer gone. No server runs behind that card, so it offers no Stop.
     */
    @Test
    fun `setup's card offers no Stop, and the server's card does`() {
        val offered = mutableListOf<Boolean>()
        every { service["promoteToForeground"](any<Boolean>()) } answers { callOriginal() }
        every { ServiceCompat.startForeground(any(), any(), any(), any()) } just Runs
        every { service["createNotification"](any<String>(), any<String>(), any<Boolean>(), any<Boolean>()) } answers {
            offered += arg<Boolean>(3)
            mockk<Notification>()
        }

        service.onStartCommand(command(NodeService.ACTION_HOLD), 0, 1)
        service.onStartCommand(command(null), 0, 2)

        assertEquals(listOf(false, true), offered, "setup's card and the server's card, in that order")
    }

    /**
     * The service with its real crash handling, stopped by the notification and started again while
     * the stop thread still runs, which leaves the start to [NodeService.stopEnded]. Only the framework
     * half is stubbed, as in [setUp].
     */
    private fun restartedDuringStop(): NodeService {
        mockkStatic(SystemClock::class)
        every { SystemClock.elapsedRealtime() } returns 1_000L
        every { processes.serverEpoch } returns EPOCH
        every { processes.heapOverrideValueInEffect(any()) } returns null
        val running = spyk(mockk<NodeService>(relaxed = true))
        for ((name, value) in listOf("tag" to "NodeService", "processManager" to processes)) {
            NodeService::class.java.getDeclaredField(name).apply { isAccessible = true }.set(running, value)
        }
        every { running.mainExecutor } returns Executor { posted += it }
        every { running["promoteToForeground"](any<Boolean>()) } returns true
        every { running["removeNotification"]() } answers { events += "removeNotification" }
        every { running["launchServer"]() } answers { events += "launchServer" }
        every { running.stopSelf() } answers { events += "stopSelf" }
        running.onStartCommand(command(NodeService.ACTION_STOP), 0, 1)
        running.onStartCommand(command(null), 0, 2)
        return running
    }

    private fun restartCount(service: NodeService) =
        NodeService::class.java.getDeclaredField("restartCount").apply { isAccessible = true }.getInt(service)

    /**
     * Calls a private suspending member of [service] and reports whether it ran to its end without
     * suspending. A retry suspends in its backoff, so a call that stays suspended scheduled one.
     */
    private fun completes(service: NodeService, name: String, vararg args: Int): Boolean = runBlocking {
        val types = args.map { Int::class.javaPrimitiveType } + Continuation::class.java
        val member = NodeService::class.java.getDeclaredMethod(name, *types.toTypedArray()).apply { isAccessible = true }
        val call = launch(start = CoroutineStart.UNDISPATCHED) {
            suspendCoroutineUninterceptedOrReturn<Unit> { member.invoke(service, *args.toTypedArray(), it) }
        }
        val done = call.isCompleted
        call.cancel()
        done
    }

    /**
     * A crash report already on its way to the service when Stop was pressed lands after a start that
     * arrived while the stop thread runs. The start is the stop's to launch when it ends, so a retry
     * here would be a second chain beside that launch, spending the new run's budget on the old
     * server's exit.
     */
    @Test
    fun `a crash report that lands while the stop runs schedules no restart`() {
        val running = restartedDuringStop()

        assertTrue(completes(running, "handleServerCrash", 137, EPOCH), "a retry is waiting out its backoff beside the stop's launch")
        assertEquals(0, restartCount(running), "the old server's exit spent a restart of the new run")
        // The report is turned away at its door: it does not reach the heap ceiling's count of kills
        // either, which would charge the old server's exit to the person's chosen ceiling.
        verify(exactly = 0) { processes.heapOverrideValueInEffect(any()) }

        release.countDown()
        runEnd()
        assertEquals(listOf("launchServer"), events.filter { it == "launchServer" }, "the start was not launched once, by the stop's end")
    }

    /** The same decision on the start path's way in, which shares it. */
    @Test
    fun `an unreported start while the stop runs schedules no restart`() {
        val running = restartedDuringStop()

        assertTrue(completes(running, "retryOrGiveUp"), "a retry is waiting out its backoff beside the stop's launch")
        assertEquals(0, restartCount(running), "a restart was spent while the stop runs")
    }

    @Test
    fun `setup's hold given back during a stop leaves the card to the stop`() {
        stop()
        service.onStartCommand(command(NodeService.ACTION_RELEASE_HOLD), 0, 2)
        assertTrue(stopping.await(5, TimeUnit.SECONDS), "the server was never stopped")
        assertEquals(listOf("stopServer on server-stop"), events.toList(), "the foreground was left with the server still being stopped")

        release.countDown()
        runEnd()
        assertEquals(1, events.count { it == "stopSelf" })
    }

    @Test
    fun `a stop from the notification still gives up a temporary port`() {
        stop()
        assertTrue(stopping.await(5, TimeUnit.SECONDS), "ACTION_STOP never started stopping the server")

        release.countDown()
        runEnd()

        assertTrue(
            "releaseAwayOrigin on server-stop" in events,
            "a stop from the notification must still release a temporary port: ${events.toList()}",
        )
        verify(exactly = 1) { processes.releaseAwayOrigin() }
    }

    @Test
    fun `restart stops the running server and launches a fresh one without closing the editor`() {
        val result = service.onStartCommand(command(NodeService.ACTION_RESTART), 0, 1)
        assertEquals(android.app.Service.START_STICKY, result)
        assertTrue(stopping.await(5, TimeUnit.SECONDS), "restart never stopped the previous server")
        assertEquals(listOf("stopServer on server-stop"), events.toList())

        release.countDown()
        runEnd()

        assertEquals(
            listOf(
                "stopServer on server-stop",
                "launchServer",
            ),
            events.toList(),
            "restart must stop the old server and launch a fresh server without releasing the origin or calling stopSelf or onServerStopped",
        )
    }

    @Test
    fun `a restart on the home port changes nothing`() {
        every { processes.port } returns 13337
        val result = service.onStartCommand(command(NodeService.ACTION_RESTART), 0, 1)
        assertEquals(android.app.Service.START_STICKY, result)
        assertTrue(stopping.await(5, TimeUnit.SECONDS), "restart never stopped the previous server")

        release.countDown()
        runEnd()

        assertEquals(
            listOf(
                "stopServer on server-stop",
                "launchServer",
            ),
            events.toList(),
            "restart on the home port must stop the old server and launch a fresh one: ${events.toList()}",
        )
        verify(exactly = 0) { processes.releaseAwayOrigin() }
    }

    @Test
    fun `while a restart or stop is in flight the retiring server is neither ready nor tokenized`() {
        every { processes.isReady() } returns true
        every { processes.connectionToken } returns "old-token"
        every { service.isServerReady() } answers { callOriginal() }
        every { service.getConnectionToken() } answers { callOriginal() }

        assertTrue(service.isServerReady())
        assertEquals("old-token", service.getConnectionToken())

        service.onStartCommand(command(NodeService.ACTION_RESTART), 0, 1)
        assertTrue(stopping.await(5, TimeUnit.SECONDS), "restart never started stopping the old server")

        assertTrue(
            NodeService.isStopInFlight,
            "process-wide stopInFlight indicator was false during ACTION_RESTART",
        )
        assertFalse(
            service.isServerReady(),
            "a binding or resuming activity saw the retiring server as ready during ACTION_RESTART",
        )
        assertNull(
            service.getConnectionToken(),
            "a caller read the retiring server's token during ACTION_RESTART",
        )

        release.countDown()
        runEnd()

        assertFalse(NodeService.isStopInFlight, "process-wide stopInFlight indicator stayed true after stopEnded")
        assertTrue(service.isServerReady(), "readiness stayed masked after stopEnded completed")
        assertEquals("old-token", service.getConnectionToken())
    }

    @Test
    fun `stopping the server clears isStopInFlight without disarming copilotRestartNeeded before a fresh spawn`() {
        try {
            ToolchainManager.clearCopilotRestartNeeded()
            ToolchainManager.markCopilotRestartNeeded()

            stop()
            assertTrue(stopping.await(5, TimeUnit.SECONDS), "ACTION_STOP never started stopping the server")
            assertTrue(NodeService.isStopInFlight, "isStopInFlight must be true while ACTION_STOP is stopping")

            release.countDown()
            runEnd()

            assertFalse(NodeService.isStopInFlight, "isStopInFlight must be false once ACTION_STOP completes")
            assertTrue(
                ToolchainManager.isCopilotRestartNeeded(),
                "ACTION_STOP must leave copilotRestartNeeded armed until a fresh server spawns, in case an adopted survivor is re-adopted",
            )
        } finally {
            ToolchainManager.clearCopilotRestartNeeded()
        }
    }

    @Test
    fun `startServerAndUpdateCopilotRestart clears flag only on fresh spawn and preserves newer changes`() {
        try {
            ToolchainManager.clearCopilotRestartNeeded()
            ToolchainManager.markCopilotRestartNeeded()

            assertFalse(
                startServerAndUpdateCopilotRestart { ServerStartOutcome.NOT_STARTED },
                "NOT_STARTED must report failure to launchOutcome",
            )
            assertTrue(
                ToolchainManager.isCopilotRestartNeeded(),
                "failed start must keep the Copilot restart flag armed",
            )

            assertTrue(
                startServerAndUpdateCopilotRestart { ServerStartOutcome.ADOPTED },
                "ADOPTED must report a live server to launchOutcome",
            )
            assertTrue(
                ToolchainManager.isCopilotRestartNeeded(),
                "adopting a surviving server must keep the Copilot restart flag armed",
            )

            assertTrue(
                startServerAndUpdateCopilotRestart {
                    // Copilot changes after the spawn snapshot is captured.
                    ToolchainManager.markCopilotRestartNeeded()
                    ServerStartOutcome.SPAWNED
                },
            )
            assertTrue(
                ToolchainManager.isCopilotRestartNeeded(),
                "a Copilot change landing during or after fresh server spawn must not be cleared",
            )

            assertTrue(startServerAndUpdateCopilotRestart { ServerStartOutcome.SPAWNED })
            assertFalse(
                ToolchainManager.isCopilotRestartNeeded(),
                "a fresh server spawn with no intervening Copilot change must clear the restart flag",
            )

            // Guard against clamping regressions or out-of-range generation clears.
            ToolchainManager.clearCopilotRestartNeeded(Long.MAX_VALUE)
            ToolchainManager.markCopilotRestartNeeded()
            assertTrue(
                ToolchainManager.isCopilotRestartNeeded(),
                "clearing with a future generation must not suppress a later Copilot change",
            )
            ToolchainManager.clearCopilotRestartNeeded(-1L)
            assertTrue(
                ToolchainManager.isCopilotRestartNeeded(),
                "clearing with a stale generation must leave a newer Copilot change armed",
            )
        } finally {
            ToolchainManager.clearCopilotRestartNeeded()
        }
    }

    @Test
    fun `launchServer clears copilot restart flag only when spawning a fresh server`() {
        mockkStatic(SystemClock::class)
        every { SystemClock.elapsedRealtime() } returns 5_000L
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val launched = spyk(mockk<NodeService>(relaxed = true), recordPrivateCalls = true)
        for ((name, value) in listOf(
            "tag" to "NodeService",
            "processManager" to processes,
            "serviceScope" to scope,
            "isServiceRunning" to true,
        )) {
            NodeService::class.java.getDeclaredField(name).apply { isAccessible = true }.set(launched, value)
        }
        every { launched.getString(any()) } returns "server error"
        every { launched.refreshNotification() } just Runs
        coEvery { launched["retryOrGiveUp"]() } returns Unit
        every { processes.port } returns 18080
        every { processes.hasLiveServer() } returns true
        every { processes.continuesAnnouncedServer() } returns true
        coEvery { processes.waitForReady() } returns true

        fun runLaunchAndJoin() {
            NodeService::class.java.getDeclaredMethod("launchServer").apply {
                isAccessible = true
                invoke(launched)
            }
            val job = NodeService::class.java.getDeclaredField("launchJob").apply {
                isAccessible = true
            }.get(launched) as? Job
            runBlocking { job?.join() }
        }

        try {
            // 1. Adopted surviving server: flag stays armed even after announceReady().
            ToolchainManager.clearCopilotRestartNeeded()
            ToolchainManager.markCopilotRestartNeeded()
            every { processes.startServerOutcome(any()) } returns ServerStartOutcome.ADOPTED
            runLaunchAndJoin()
            assertTrue(
                ToolchainManager.isCopilotRestartNeeded(),
                "launchServer must keep copilotRestartNeeded armed when adopting a surviving server",
            )

            // 2. Failed start (NOT_STARTED): flag stays armed.
            every { processes.startServerOutcome(any()) } returns ServerStartOutcome.NOT_STARTED
            runLaunchAndJoin()
            assertTrue(
                ToolchainManager.isCopilotRestartNeeded(),
                "launchServer must keep copilotRestartNeeded armed when startServer fails",
            )

            // 3. Fresh spawn with concurrent Copilot change during spawn: newer change stays armed.
            every { processes.startServerOutcome(any()) } answers {
                ToolchainManager.markCopilotRestartNeeded()
                ServerStartOutcome.SPAWNED
            }
            runLaunchAndJoin()
            assertTrue(
                ToolchainManager.isCopilotRestartNeeded(),
                "launchServer must not clear a Copilot change that occurred while or after the server spawned",
            )

            // 4. Clean fresh spawn with no concurrent Copilot change: flag is cleared.
            every { processes.startServerOutcome(any()) } returns ServerStartOutcome.SPAWNED
            runLaunchAndJoin()
            assertFalse(
                ToolchainManager.isCopilotRestartNeeded(),
                "launchServer must clear copilotRestartNeeded once a fresh server process spawns",
            )
        } finally {
            scope.cancel()
            ToolchainManager.clearCopilotRestartNeeded()
        }
    }

    private companion object {
        const val EPOCH = 3
    }
}
