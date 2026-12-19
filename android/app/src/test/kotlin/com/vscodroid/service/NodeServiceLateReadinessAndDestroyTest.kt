package com.vscodroid.service

import android.os.SystemClock
import com.vscodroid.R
import com.vscodroid.util.Logger
import io.mockk.MockKException
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.spyk
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.fail
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn

class NodeServiceLateReadinessAndDestroyTest {

    private lateinit var processes: ProcessManager
    private lateinit var service: NodeService
    private lateinit var scope: CoroutineScope
    private val errors = mutableListOf<String>()

    private fun setField(name: String, value: Any?) {
        NodeService::class.java.getDeclaredField(name).apply { isAccessible = true }.set(service, value)
    }

    @BeforeEach
    fun setUp() {
        errors.clear()
        mockkObject(Logger)
        every { Logger.d(any(), any()) } just Runs
        every { Logger.i(any(), any()) } just Runs
        every { Logger.w(any(), any()) } just Runs
        every { Logger.w(any(), any(), any()) } just Runs
        every { Logger.e(any(), any()) } just Runs
        every { Logger.e(any(), any(), any()) } just Runs

        processes = mockk(relaxed = true)
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        service = spyk(mockk<NodeService>(relaxed = true), recordPrivateCalls = true)
        setField("tag", "NodeService")
        setField("processManager", processes)
        setField("serviceScope", scope)
        setField("isServiceRunning", true)
        every { service.getString(R.string.status_server_slow_start) } returns "Taking longer than usual"
        every { service.getString(R.string.error_server_timeout) } returns "Server timed out"
        every { service.isServerReady() } answers { callOriginal() }
        every { service.getConnectionToken() } answers { callOriginal() }
        every { service.lastStartupNotice() } answers { callOriginal() }
        every { service["reportFailure"](any<String>()) } answers { callOriginal() }
        every { service["reportStartupNotice"](any<String>(), any<Boolean>(), any<String>()) } answers { callOriginal() }
        coEvery { service["failLateReadiness"](any<Int>()) } coAnswers { callOriginal() }
        every { service["announceReady"]() } returns Unit
        service.onServerError = { errors += it }
    }

    @AfterEach
    fun tearDown() {
        scope.cancel()
        unmockkAll()
    }

    private suspend fun runAwaitLateReadiness() {
        val method = NodeService::class.java.getDeclaredMethod("awaitLateReadiness", Continuation::class.java)
            .apply { isAccessible = true }
        suspendCoroutineUninterceptedOrReturn<Unit> { cont -> method.invoke(service, cont) }
    }

    @Test
    fun `late readiness max wait constant is ten minutes`() {
        assertEquals(10 * 60_000L, LATE_READY_MAX_WAIT_MS)
    }

    @Test
    fun `awaitLateReadiness exits after LATE_READY_MAX_WAIT_MS, stops wedged server, reports failure, and retries`() = runBlocking {
        mockkStatic(SystemClock::class)
        val clockCalls = intArrayOf(0)
        every { SystemClock.elapsedRealtime() } answers {
            // startedAt = 0; first loop check reaches LATE_READY_MAX_WAIT_MS immediately.
            if (clockCalls[0]++ == 0) 0L else LATE_READY_MAX_WAIT_MS
        }
        every { processes.hasLiveServer() } returns true
        every { processes.probeReadiness() } returns false
        val stopThreads = mutableListOf<String>()
        every { processes.stopServerIfEpoch(any()) } answers {
            stopThreads += Thread.currentThread().name
            true
        }
        val retried = CountDownLatch(1)
        coEvery { service["retryOrGiveUp"]() } answers {
            retried.countDown()
            Unit
        }

        withTimeout(5_000) {
            runAwaitLateReadiness()
        }

        assertEquals(1, stopThreads.size, "wedged live server must be stopped once when late readiness expires")
        assertTrue(retried.await(2, TimeUnit.SECONDS), "retryOrGiveUp must be launched after late readiness timeout")
        assertEquals(listOf("Server timed out"), errors)
        assertEquals(StartupNotice("Server timed out", terminal = false), service.lastStartupNotice())
        verify(exactly = 0) { service["announceReady"]() }
    }

    @Test
    fun `awaitLateReadiness announces ready without stopping when server answers before max wait`() = runBlocking {
        mockkStatic(SystemClock::class)
        var clock = 1_000L
        every { SystemClock.elapsedRealtime() } answers { clock }
        every { processes.hasLiveServer() } returns true
        every { processes.probeReadiness() } answers {
            clock += 10L
            true
        }
        coEvery { service["retryOrGiveUp"]() } returns Unit

        withTimeout(5_000) {
            runAwaitLateReadiness()
        }

        verify(exactly = 1) { service["announceReady"]() }
        verify(exactly = 0) { processes.stopServer() }
        verify(exactly = 0) { processes.stopServerIfEpoch(any()) }
        coVerify(exactly = 0) { service["retryOrGiveUp"]() }
        assertTrue(errors.isEmpty())
    }

    @Test
    fun `awaitLateReadiness suppresses failure and retry if stopInFlight arrives while stopping wedged server`() = runBlocking {
        mockkStatic(SystemClock::class)
        val clockCalls = intArrayOf(0)
        every { SystemClock.elapsedRealtime() } answers {
            if (clockCalls[0]++ == 0) 0L else LATE_READY_MAX_WAIT_MS
        }
        every { processes.hasLiveServer() } returns true
        every { processes.stopServerIfEpoch(any()) } answers {
            setField("stopInFlight", true)
            true
        }
        coEvery { service["retryOrGiveUp"]() } returns Unit

        withTimeout(5_000) {
            runAwaitLateReadiness()
        }

        verify(exactly = 1) { processes.stopServerIfEpoch(any()) }
        coVerify(exactly = 0) { service["retryOrGiveUp"]() }
        assertTrue(errors.isEmpty())
        assertNull(service.lastStartupNotice())
    }

    @Test
    fun `onDestroy clears readiness immediately and stops server on a non-blocking daemon thread`() {
        every { processes.isReady() } returns true
        every { processes.connectionToken } returns "secret-token"
        every { service.onDestroy() } answers { callOriginal() }

        val stopStarted = CountDownLatch(1)
        val releaseStop = CountDownLatch(1)
        val stopThreadName = AtomicReference<String?>()
        val stopThreadDaemon = AtomicBoolean(false)
        every { processes.stopServer() } answers {
            val current = Thread.currentThread()
            stopThreadName.set(current.name)
            stopThreadDaemon.set(current.isDaemon)
            stopStarted.countDown()
            releaseStop.await(10, TimeUnit.SECONDS)
            Unit
        }

        assertTrue(service.isServerReady())
        assertEquals("secret-token", service.getConnectionToken())

        val destroyReturned = CountDownLatch(1)
        val caller = Thread {
            try {
                service.onDestroy()
                fail("expected super.onDestroy() stub exception")
            } catch (e: RuntimeException) {
                val cause = if (e is MockKException) e.cause ?: e else e
                assertTrue(
                    cause?.message?.startsWith("Method onDestroy in android.app.Service not mocked.") == true,
                    "unexpected teardown failure: $cause",
                )
            } finally {
                destroyReturned.countDown()
            }
        }
        caller.start()

        try {
            assertTrue(
                destroyReturned.await(2, TimeUnit.SECONDS),
                "onDestroy blocked the calling main thread waiting on processManager.stopServer()",
            )
            assertFalse(service.isServerReady(), "isServerReady must become false immediately on destroy")
            assertNull(service.getConnectionToken(), "getConnectionToken must become null immediately on destroy")
            assertTrue(stopStarted.await(5, TimeUnit.SECONDS), "onDestroy never invoked processManager.stopServer()")
            assertEquals("server-destroy", stopThreadName.get())
            assertTrue(stopThreadDaemon.get(), "onDestroy worker thread must be a daemon thread")
            verify(exactly = 1) { processes.withdrawOwnedBackend() }
        } finally {
            releaseStop.countDown()
            caller.join(5_000)
            Thread.getAllStackTraces().keys.filter { it.name == "server-destroy" }.forEach { it.join(5_000) }
        }
    }

    @Test
    fun `onDestroy skips duplicate server-destroy thread when stopInFlight is already active`() {
        every { service.onDestroy() } answers { callOriginal() }
        setField("stopInFlight", true)

        try {
            service.onDestroy()
            fail("expected super.onDestroy() stub exception")
        } catch (e: RuntimeException) {
            val cause = if (e is MockKException) e.cause ?: e else e
            assertTrue(cause?.message?.startsWith("Method onDestroy in android.app.Service not mocked.") == true)
        }

        verify(exactly = 1) { processes.withdrawOwnedBackend() }
        verify(exactly = 0) { processes.stopServer() }
    }
}
