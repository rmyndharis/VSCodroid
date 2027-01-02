package com.vscodroid.service

import android.app.Notification
import android.content.Context
import android.content.Intent
import androidx.core.app.ServiceCompat
import com.vscodroid.util.EditorPortLock
import com.vscodroid.util.Environment
import com.vscodroid.util.Logger
import com.vscodroid.util.PortFinder
import io.mockk.MockKException
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.spyk
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import org.json.JSONObject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.fail
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.channels.SeekableByteChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.OpenOption
import java.nio.file.Path
import java.nio.file.SecureDirectoryStream
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.FileAttribute
import java.nio.file.attribute.FileAttributeView
import java.nio.file.attribute.FileTime
import java.nio.file.attribute.GroupPrincipal
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFileAttributes
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import java.nio.file.attribute.UserPrincipal
import java.util.Collections
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.thread

@ExtendWith(EditorPortLock::class)
class ServiceLifecycleHardeningTest {

    @TempDir
    lateinit var tempDir: File

    private lateinit var context: Context
    private lateinit var service: NodeService
    private lateinit var processes: ProcessManager
    private val events = Collections.synchronizedList(mutableListOf<String>())
    private val posted = LinkedBlockingQueue<Runnable>()
    private var release = CountDownLatch(1)
    private var stopping = CountDownLatch(1)
    private val gateways = mutableListOf<EditorGateway>()
    private val managers = mutableListOf<ProcessManager>()

    @BeforeEach
    fun setUp() {
        resetNodeServiceProcessWideState()
        events.clear()
        posted.clear()
        release = CountDownLatch(1)
        stopping = CountDownLatch(1)

        mockkObject(Logger)
        every { Logger.d(any(), any()) } just Runs
        every { Logger.i(any(), any()) } just Runs
        every { Logger.w(any(), any()) } just Runs
        every { Logger.w(any(), any(), any()) } just Runs
        every { Logger.e(any(), any()) } just Runs
        every { Logger.e(any(), any(), any()) } just Runs

        mockkStatic(ServiceCompat::class)
        every { ServiceCompat.stopForeground(any(), any()) } answers { events += "stopForeground ${secondArg<Int>()}" }

        context = mockk(relaxed = true)
        every { context.filesDir } returns tempDir
        every { context.cacheDir } returns tempDir

        service = mockk(relaxed = true)
        processes = mockk(relaxed = true)
        every { processes.stopServer() } answers {
            events += "stopServer on ${Thread.currentThread().name}"
            stopping.countDown()
            release.await(10, TimeUnit.SECONDS)
            Unit
        }
        every { processes.releaseAwayOrigin() } answers {
            events += "releaseAwayOrigin on ${Thread.currentThread().name}"
        }
        NodeService::class.java.getDeclaredField("processManager").apply { isAccessible = true }.set(service, processes)
        every { service.mainExecutor } returns Executor { posted += it }
        every { service["shutdown"](any<Boolean>()) } answers { callOriginal() }
        every { service["stopEnded"]() } answers { callOriginal() }
        every { service.onStartCommand(any(), any(), any()) } answers { callOriginal() }
        every { service["promoteToForeground"](any<Boolean>()) } returns true
        every { service["createNotification"](any<String>(), any<String>(), any<Boolean>(), any<Boolean>()) } returns mockk<Notification>(relaxed = true)
        every { service["removeNotification"]() } answers { events += "removeNotification" }
        every { service["launchServer"]() } answers { events += "launchServer" }
        every { service.stopSelf() } answers { events += "stopSelf" }
        every { service.onServerStopped } returns { events += "told" }
        every { service.awaitEditBackups } returns null
    }

    @AfterEach
    fun tearDown() {
        release.countDown()
        Thread.getAllStackTraces().keys
            .filter { it.name == "server-stop" }
            .forEach { it.join(5_000) }
        resetNodeServiceProcessWideState()
        managers.forEach { it.stopServer() }
        gateways.forEach { it.close() }
        unmockkAll()
    }

    private fun resetNodeServiceProcessWideState() {
        NodeService::class.java.getDeclaredField("servingProcessWide")
            .apply { isAccessible = true }
            .setBoolean(null, false)
        NodeService::class.java.getDeclaredField("stopInFlightProcessWide")
            .apply { isAccessible = true }
            .setBoolean(null, false)
    }

    private fun destroy(target: NodeService) {
        try {
            target.onDestroy()
            fail("expected super.onDestroy() stub exception")
        } catch (e: RuntimeException) {
            val cause = if (e is MockKException) e.cause ?: e else e
            assertTrue(
                cause is RuntimeException &&
                    cause !is MockKException &&
                    cause.message?.startsWith("Method onDestroy in android.app.Service not mocked.") == true,
                "unexpected teardown failure: $cause",
            )
        }
    }

    private fun command(action: String?) = mockk<Intent> { every { this@mockk.action } returns action }

    private fun runEnd() {
        val end = posted.poll(10, TimeUnit.SECONDS)
        assertTrue(end != null, "stop worker never posted stopEnded")
        end!!.run()
    }

    @Test
    fun `ACTION_STOP arriving during ACTION_RESTART worker releases away origin`() {
        service.onStartCommand(command(NodeService.ACTION_RESTART), 0, 1)
        assertTrue(stopping.await(5, TimeUnit.SECONDS))

        service.onStartCommand(command(NodeService.ACTION_STOP), 0, 2)
        release.countDown()
        runEnd()

        verify(exactly = 1) { processes.releaseAwayOrigin() }
        assertTrue("stopSelf" in events)
        assertFalse("launchServer" in events)
    }

    @Test
    fun `ACTION_STOP arriving after restart worker finally and before stopEnded releases away origin`() {
        service.onStartCommand(command(NodeService.ACTION_RESTART), 0, 1)
        assertTrue(stopping.await(5, TimeUnit.SECONDS))

        release.countDown()
        val end = posted.poll(10, TimeUnit.SECONDS)
        assertTrue(end != null, "stop worker never posted stopEnded")
        Thread.getAllStackTraces().keys.filter { it.name == "server-stop" }.forEach { it.join(5_000) }
        verify(exactly = 0) { processes.releaseAwayOrigin() }

        service.onStartCommand(command(NodeService.ACTION_STOP), 0, 2)
        end!!.run()
        assertTrue(
            NodeService.isStopInFlight,
            "isStopInFlight must remain true until deferred releaseAwayOrigin completes",
        )
        assertFalse("stopSelf" in events, "stopSelf must not run before deferred releaseAwayOrigin finishes")

        runEnd()

        assertFalse(NodeService.isStopInFlight, "isStopInFlight must clear once releaseAwayOrigin finishes")
        verify(exactly = 1) { processes.releaseAwayOrigin() }
        assertTrue("releaseAwayOrigin on server-stop" in events)
        assertTrue("stopSelf" in events)
        assertFalse("launchServer" in events)
        assertTrue(
            events.indexOf("releaseAwayOrigin on server-stop") < events.indexOf("stopSelf"),
            "releaseAwayOrigin must complete before stopSelf: $events",
        )
    }

    @Test
    fun `stopEnded dispatches releaseAwayOrigin on server-stop thread and holds stopInFlight until release completes`() {
        val releaseStarted = CountDownLatch(1)
        val allowReleaseFinish = CountDownLatch(1)
        try {
            every { processes.releaseAwayOrigin() } answers {
                events += "releaseAwayOrigin on ${Thread.currentThread().name}"
                releaseStarted.countDown()
                assertTrue(allowReleaseFinish.await(5, TimeUnit.SECONDS))
            }

            service.onStartCommand(command(NodeService.ACTION_RESTART), 0, 1)
            assertTrue(stopping.await(5, TimeUnit.SECONDS))
            release.countDown()
            val firstEnd = posted.poll(10, TimeUnit.SECONDS)!!
            Thread.getAllStackTraces().keys.filter { it.name == "server-stop" }.forEach { it.join(5_000) }

            service.onStartCommand(command(NodeService.ACTION_STOP), 0, 2)
            firstEnd.run()

            assertTrue(releaseStarted.await(5, TimeUnit.SECONDS), "releaseAwayOrigin was not dispatched off main")
            assertTrue(NodeService.isStopInFlight, "isStopInFlight must remain true while releaseAwayOrigin runs")
            assertTrue(posted.isEmpty(), "second stopEnded must not be posted before releaseAwayOrigin returns")

            allowReleaseFinish.countDown()
            runEnd()

            assertFalse(NodeService.isStopInFlight)
            assertTrue("releaseAwayOrigin on server-stop" in events)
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
            )
        } finally {
            allowReleaseFinish.countDown()
        }
    }

    @Test
    fun `rapid ACTION_RESTART then ACTION_STOP then ACTION_START waits for releaseAwayOrigin before launching`() {
        val releaseStarted = CountDownLatch(1)
        val allowReleaseFinish = CountDownLatch(1)
        try {
            every { processes.releaseAwayOrigin() } answers {
                events += "releaseAwayOrigin on ${Thread.currentThread().name}"
                releaseStarted.countDown()
                assertTrue(allowReleaseFinish.await(5, TimeUnit.SECONDS))
            }

            service.onStartCommand(command(NodeService.ACTION_RESTART), 0, 1)
            assertTrue(stopping.await(5, TimeUnit.SECONDS))
            release.countDown()
            val firstEnd = posted.poll(10, TimeUnit.SECONDS)!!
            Thread.getAllStackTraces().keys.filter { it.name == "server-stop" }.forEach { it.join(5_000) }

            service.onStartCommand(command(NodeService.ACTION_STOP), 0, 2)
            firstEnd.run()

            assertTrue(releaseStarted.await(5, TimeUnit.SECONDS))
            service.onStartCommand(command(null), 0, 3)
            assertFalse("launchServer" in events, "ACTION_START must wait until releaseAwayOrigin completes")
            assertTrue(NodeService.isStopInFlight)

            allowReleaseFinish.countDown()
            runEnd()

            assertFalse(NodeService.isStopInFlight)
            assertFalse("stopSelf" in events)
            assertEquals(
                listOf(
                    "stopServer on server-stop",
                    "releaseAwayOrigin on server-stop",
                    "launchServer",
                ),
                events.toList(),
            )
        } finally {
            allowReleaseFinish.countDown()
        }
    }

    @Test
    fun `releaseAwayOrigin throwing an exception still completes teardown and clears stopInFlight`() {
        every { processes.releaseAwayOrigin() } throws IllegalStateException("gateway release failed")

        service.onStartCommand(command(NodeService.ACTION_RESTART), 0, 1)
        assertTrue(stopping.await(5, TimeUnit.SECONDS))
        release.countDown()
        val firstEnd = posted.poll(10, TimeUnit.SECONDS)!!
        Thread.getAllStackTraces().keys.filter { it.name == "server-stop" }.forEach { it.join(5_000) }

        service.onStartCommand(command(NodeService.ACTION_STOP), 0, 2)
        firstEnd.run()
        runEnd()

        assertFalse(NodeService.isStopInFlight, "stopInFlight must clear even if releaseAwayOrigin throws")
        assertTrue(events.containsAll(listOf("stopForeground ${ServiceCompat.STOP_FOREGROUND_REMOVE}", "removeNotification", "stopSelf", "told")))
        assertFalse("launchServer" in events)
    }

    @Test
    fun `releaseAwayOrigin throwing an exception still launches pending ACTION_START`() {
        every { processes.releaseAwayOrigin() } throws IllegalStateException("gateway release failed")

        service.onStartCommand(command(NodeService.ACTION_RESTART), 0, 1)
        assertTrue(stopping.await(5, TimeUnit.SECONDS))
        release.countDown()
        val firstEnd = posted.poll(10, TimeUnit.SECONDS)!!
        Thread.getAllStackTraces().keys.filter { it.name == "server-stop" }.forEach { it.join(5_000) }

        service.onStartCommand(command(NodeService.ACTION_STOP), 0, 2)
        service.onStartCommand(command(null), 0, 3)
        firstEnd.run()
        runEnd()

        assertFalse(NodeService.isStopInFlight)
        assertTrue("launchServer" in events)
        assertFalse("stopSelf" in events)
    }

    @Test
    fun `rotateConnectionToken creates new token file with 0600 permissions and enforces 0600 on rotation`() {
        mockkObject(Environment)
        val tokenFile = File(tempDir, "data/token")
        every { Environment.getConnectionTokenPath(any()) } returns tokenFile.path

        val gateway = EditorGateway().also { gateways += it }
        val manager = ProcessManager(context, gateway).also { managers += it }
        val rotate = ProcessManager::class.java.getDeclaredMethod("rotateConnectionToken").apply {
            isAccessible = true
        }

        val readToken = ProcessManager::class.java.getDeclaredMethod("readTokenFile").apply {
            isAccessible = true
        }

        assertEquals(true, rotate.invoke(manager))
        val firstToken = readToken.invoke(manager) as? String
        assertTrue(firstToken != null && runCatching { UUID.fromString(firstToken) }.isSuccess)
        assertEquals(
            PosixFilePermissions.fromString("rw-------"),
            Files.getPosixFilePermissions(tokenFile.toPath()),
            "new connection token file must be created with 0600 permissions",
        )

        Files.setPosixFilePermissions(tokenFile.toPath(), PosixFilePermissions.fromString("rw-r--r--"))
        assertEquals(true, rotate.invoke(manager))
        val secondToken = readToken.invoke(manager) as? String
        assertTrue(secondToken != null && runCatching { UUID.fromString(secondToken) }.isSuccess)
        assertNotEquals(firstToken, secondToken, "rotation must mint a new UUID token")
        assertEquals(
            PosixFilePermissions.fromString("rw-------"),
            Files.getPosixFilePermissions(tokenFile.toPath()),
            "in-place token rotation must ensure 0600 permissions",
        )

        Files.setPosixFilePermissions(tokenFile.toPath(), PosixFilePermissions.fromString("r--------"))
        assertEquals(true, rotate.invoke(manager))
        val thirdToken = readToken.invoke(manager) as? String
        assertTrue(thirdToken != null && runCatching { UUID.fromString(thirdToken) }.isSuccess)
        assertNotEquals(secondToken, thirdToken, "0400 rotation must mint a new UUID token")
        assertEquals(
            PosixFilePermissions.fromString("rw-------"),
            Files.getPosixFilePermissions(tokenFile.toPath()),
            "0400 token file must be restored to 0600 permissions",
        )
    }

    @Test
    fun `rotateConnectionToken falls back to delete and CREATE_NEW 0600 when chmod fails`() {
        mockkObject(Environment)
        val tokenFile = File(tempDir, "data/token").apply {
            parentFile!!.mkdirs()
            writeText("stale-token-before-chmod-failure")
        }
        Files.setPosixFilePermissions(tokenFile.toPath(), PosixFilePermissions.fromString("rw-r--r--"))
        val originalInode = Files.getAttribute(tokenFile.toPath(), "unix:ino")
        val pinnedOriginal = File(tempDir, "data/token-original-link")
        every { Environment.getConnectionTokenPath(any()) } returns tokenFile.path

        val stats = FallbackStats()
        mockkStatic(Files::class)
        every { Files.newDirectoryStream(any<Path>()) } answers {
            val dir = firstArg<Path>()
            val real = callOriginal() as SecureDirectoryStream<Path>
            if (dir == tempDir.toPath()) {
                ChmodFailingSecureDirectoryStream(
                    real,
                    stats,
                    onChmod = {
                        // Pin the original inode across unlink so ext4/tmpfs cannot recycle originalInode
                        // for CREATE_NEW, after the single-link check has entered the in-place path.
                        Files.createLink(pinnedOriginal.toPath(), tokenFile.toPath())
                    },
                )
            } else {
                real
            }
        }

        val gateway = EditorGateway().also { gateways += it }
        val manager = ProcessManager(context, gateway).also { managers += it }
        val rotate = ProcessManager::class.java.getDeclaredMethod("rotateConnectionToken").apply {
            isAccessible = true
        }
        val readToken = ProcessManager::class.java.getDeclaredMethod("readTokenFile").apply {
            isAccessible = true
        }

        assertEquals(true, rotate.invoke(manager))
        val rotated = readToken.invoke(manager) as? String
        assertTrue(rotated != null && runCatching { UUID.fromString(rotated) }.isSuccess)
        assertNotEquals("stale-token-before-chmod-failure", rotated)
        assertEquals(
            PosixFilePermissions.fromString("rw-------"),
            Files.getPosixFilePermissions(tokenFile.toPath()),
            "chmod failure fallback must create a fresh 0600 file",
        )
        assertNotEquals(
            originalInode,
            Files.getAttribute(tokenFile.toPath(), "unix:ino"),
            "chmod failure must fall back to delete + CREATE_NEW rather than writing through the old inode",
        )
        assertEquals(
            originalInode,
            Files.getAttribute(pinnedOriginal.toPath(), "unix:ino"),
            "pinned sibling hard link must retain the original inode",
        )
        assertEquals(
            "stale-token-before-chmod-failure",
            pinnedOriginal.readText(),
            "chmod failure fallback must not write through the original inode",
        )
        assertEquals(
            PosixFilePermissions.fromString("rw-r--r--"),
            Files.getPosixFilePermissions(pinnedOriginal.toPath()),
            "original inode permissions must remain untouched after chmod failure",
        )
        assertEquals(1, stats.chmodAttempts, "in-place rotation must attempt chmod once before falling back")
        assertEquals(1, stats.deleteCalls, "chmod failure fallback must unlink the existing token file once")
        assertEquals(1, stats.createNewCalls, "chmod failure fallback must create the replacement with CREATE_NEW once")
    }

    @Test
    fun `rotateConnectionToken rejects parent symlinks, escaped paths, and symlinked filesDir`() {
        mockkObject(Environment)
        val outside = File(tempDir.parentFile, "outside-${UUID.randomUUID()}").apply { mkdirs() }
        try {
            val gateway = EditorGateway().also { gateways += it }
            val manager = ProcessManager(context, gateway).also { managers += it }
            val rotate = ProcessManager::class.java.getDeclaredMethod("rotateConnectionToken").apply {
                isAccessible = true
            }

            // Parent directory symlink under filesDir pointing outside.
            val linkedParent = File(tempDir, "linked-parent")
            Files.createSymbolicLink(linkedParent.toPath(), outside.toPath())
            every { Environment.getConnectionTokenPath(any()) } returns File(linkedParent, "token").path
            assertEquals(false, rotate.invoke(manager), "symlinked parent directory must be rejected")
            assertFalse(File(outside, "token").exists(), "must not create token through symlinked parent")

            // Path with '..' traversal out of filesDir.
            File(tempDir, "data").mkdirs()
            every { Environment.getConnectionTokenPath(any()) } returns "${tempDir.path}/data/../outside-rel/token"
            assertEquals(false, rotate.invoke(manager), "dot-dot segments in token path must be rejected")
            assertFalse(File(tempDir, "outside-rel/token").exists())

            // Path strictly outside filesDir.
            every { Environment.getConnectionTokenPath(any()) } returns File(outside, "direct-token").path
            assertEquals(false, rotate.invoke(manager), "token path outside filesDir must be rejected")
            assertFalse(File(outside, "direct-token").exists())

            // Symlinked context.filesDir.
            val symlinkedFiles = File(tempDir, "symlinked-files")
            Files.createSymbolicLink(symlinkedFiles.toPath(), outside.toPath())
            every { context.filesDir } returns symlinkedFiles
            every { Environment.getConnectionTokenPath(any()) } returns File(symlinkedFiles, "data/token").path
            assertEquals(false, rotate.invoke(manager), "symlinked filesDir must be rejected")
            assertFalse(File(outside, "data/token").exists())
        } finally {
            outside.deleteRecursively()
        }
    }

    @Test
    fun `readTokenFile rejects symlinks, oversized files, and invalid characters while accepting valid tokens`() {
        mockkObject(Environment)
        val tokenFile = File(tempDir, "data/token").apply { parentFile!!.mkdirs() }
        every { Environment.getConnectionTokenPath(any()) } returns tokenFile.path

        val gateway = EditorGateway().also { gateways += it }
        val manager = ProcessManager(context, gateway).also { managers += it }
        val readToken = ProcessManager::class.java.getDeclaredMethod("readTokenFile").apply {
            isAccessible = true
        }

        val target = File(tempDir, "real-token").apply { writeText("valid-token-123") }
        Files.createSymbolicLink(tokenFile.toPath(), target.toPath())
        assertNull(readToken.invoke(manager), "symlink token file must be rejected")

        Files.delete(tokenFile.toPath())
        tokenFile.writeText("a".repeat(4097))
        assertNull(readToken.invoke(manager), "token file over 4096 bytes must be rejected")

        tokenFile.writeText("bad token with spaces!")
        assertNull(readToken.invoke(manager), "token with invalid characters must be rejected")

        tokenFile.writeText("  valid_Token-123 \n")
        assertNull(readToken.invoke(manager), "leading/trailing spaces must not be trimmed")

        tokenFile.writeText("  valid_Token-123\n")
        assertNull(readToken.invoke(manager), "leading spaces must be rejected")

        tokenFile.writeText("valid_Token-123 \n")
        assertNull(readToken.invoke(manager), "trailing spaces must be rejected")

        tokenFile.writeText("valid_Token-123\n")
        assertEquals("valid_Token-123", readToken.invoke(manager))

        tokenFile.writeText("valid_Token-123\r\n")
        assertEquals("valid_Token-123", readToken.invoke(manager))

        tokenFile.writeText("valid_Token-123\r")
        assertNull(readToken.invoke(manager), "bare trailing CR must be rejected to match server-main.js")
    }

    @Test
    @Timeout(5)
    fun `readTokenFile enforces 4096 byte boundary and rejects directories, FIFOs, dangling symlinks, and parent symlinks`() {
        mockkObject(Environment)
        val tokenFile = File(tempDir, "data/token").apply { parentFile!!.mkdirs() }
        every { Environment.getConnectionTokenPath(any()) } returns tokenFile.path

        val gateway = EditorGateway().also { gateways += it }
        val manager = ProcessManager(context, gateway).also { managers += it }
        val readToken = ProcessManager::class.java.getDeclaredMethod("readTokenFile").apply {
            isAccessible = true
        }

        // Exact 4096-byte boundary.
        val exact4096 = "a".repeat(4096)
        tokenFile.writeText(exact4096)
        assertEquals(exact4096, readToken.invoke(manager), "4096-byte token must be accepted")

        tokenFile.writeText("a".repeat(4094) + "\r\n")
        assertEquals("a".repeat(4094), readToken.invoke(manager), "4096-byte file with CRLF must be accepted")

        tokenFile.writeText("a".repeat(4096) + "\n")
        assertNull(readToken.invoke(manager), "4097-byte token file must be rejected")

        // Directory at token path.
        assertTrue(tokenFile.delete())
        assertTrue(tokenFile.mkdir())
        assertNull(readToken.invoke(manager), "directory at token path must be rejected")
        assertTrue(tokenFile.delete())

        // Dangling symlink at token path.
        Files.createSymbolicLink(tokenFile.toPath(), File(tempDir, "missing-target").toPath())
        assertNull(readToken.invoke(manager), "dangling symlink at token path must be rejected")
        Files.delete(tokenFile.toPath())

        // FIFO (named pipe) at token path must be rejected immediately without blocking.
        val mkfifoExit = ProcessBuilder("mkfifo", tokenFile.path).start().waitFor()
        assertEquals(0, mkfifoExit, "mkfifo must succeed on test host")
        assertNull(readToken.invoke(manager), "FIFO at token path must be rejected without blocking")
        Files.delete(tokenFile.toPath())

        // Parent directory symlink pointing outside filesDir.
        val outside = File(tempDir.parentFile, "outside-read-${UUID.randomUUID()}").apply { mkdirs() }
        try {
            File(outside, "token").writeText("valid-outside-token")
            val linkedParent = File(tempDir, "linked-read-parent")
            Files.createSymbolicLink(linkedParent.toPath(), outside.toPath())
            every { Environment.getConnectionTokenPath(any()) } returns File(linkedParent, "token").path
            assertNull(readToken.invoke(manager), "symlinked parent directory must be rejected")

            // Escaped relative path must be rejected.
            every { Environment.getConnectionTokenPath(any()) } returns "${tempDir.path}/data/../data/token"
            tokenFile.writeText("valid-token")
            assertNull(readToken.invoke(manager), "dot-dot segments in token path must be rejected")
        } finally {
            outside.deleteRecursively()
        }
    }

    @Test
    fun `adoption skips selectBackend and probing when readTokenFile is null while still reaping orphan`() {
        mockkObject(Environment)
        val tokenFile = File(tempDir, "data/token").apply { parentFile!!.mkdirs() }
        every { Environment.getConnectionTokenPath(any()) } returns tokenFile.path
        every { Environment.getNodePath(any()) } returns "/nonexistent/vscodroid-node"
        every { Environment.getServerScript(any()) } returns "server.js"
        every { Environment.buildProcessEnvironment(any(), any()) } returns emptyMap()
        every { Environment.getExtensionsDir(any()) } returns "extensions"
        every { Environment.getUserDataDir(any()) } returns File(tempDir, "data").path
        every { Environment.getLogsDir(any()) } returns File(tempDir, "logs").path
        every { Environment.getServerDir(any()) } returns File(tempDir, "server").path

        val port = PortFinder.findAvailablePort()
        val prefs = mockk<android.content.SharedPreferences>(relaxed = true) {
            every { getInt("server_port", any()) } returns port
        }
        every { context.getSharedPreferences(any(), any()) } returns prefs

        val runId = "orphan-run-4242"
        val recordedSocket = editorBackendSocket(context, runId)!!
        File(tempDir, "server").mkdirs()
        File(tempDir, "server/editor-server.pid").writeText(
            JSONObject()
                .put("pid", 4242)
                .put("port", port)
                .put("runId", runId)
                .put("socketPath", recordedSocket.path)
                .toString(),
        )
        File(tempDir, "proc/4242").mkdirs()
        File(tempDir, "proc/4242/cmdline").writeText("/lib/libnode.so\u0000/data/server/vscode-reh/out/server-main.js\u0000")
        File(tempDir, "proc/4242/environ").writeText("VSCODROID_SERVER_RUN_ID=$runId\u0000")

        // Invalid token file -> readTokenFile() == null.
        tokenFile.writeText("not a valid token!")

        val gateway = spyk(EditorGateway()).also { gateways += it }
        val manager = ProcessManager(context, gateway).also { managers += it }
        ProcessManager::class.java.getDeclaredField("procDir").apply { isAccessible = true }
            .set(manager, File(tempDir, "proc"))

        val reaped = mutableListOf<Int>()
        manager.killRecordedProcess = { pid -> reaped += pid }
        manager.editorsDieOfTheirSigterm(File(tempDir, "proc"))

        assertEquals(ServerStartOutcome.NOT_STARTED, manager.startServerOutcome())
        assertFalse(manager.isAdopted())
        verify(exactly = 0) { gateway.selectBackend(recordedSocket, runId) }
        verify(exactly = 0) { gateway.withdrawBackend(runId) }
        assertEquals(listOf(4242), reaped, "orphaned survivor must still be reaped when token file is unreadable")
        assertFalse(File(tempDir, "server/editor-server.pid").exists())
    }

    @Test
    fun `mid-probe token disappearance withdraws backend and reaps recorded server`() {
        mockkObject(Environment)
        val tokenFile = File(tempDir, "data/token").apply {
            parentFile!!.mkdirs()
            writeText("valid-initial-token")
        }
        every { Environment.getConnectionTokenPath(any()) } returns tokenFile.path
        every { Environment.getNodePath(any()) } returns "/nonexistent/vscodroid-node"
        every { Environment.getServerScript(any()) } returns "server.js"
        every { Environment.buildProcessEnvironment(any(), any()) } returns emptyMap()
        every { Environment.getExtensionsDir(any()) } returns "extensions"
        every { Environment.getUserDataDir(any()) } returns File(tempDir, "data").path
        every { Environment.getLogsDir(any()) } returns File(tempDir, "logs").path
        every { Environment.getServerDir(any()) } returns File(tempDir, "server").path

        val commit = "0123456789abcdef0123456789abcdef01234567"
        File(tempDir, "server/vscode-reh/product.json").apply {
            parentFile!!.mkdirs()
            writeText(JSONObject().put("commit", commit).toString())
        }

        val runId = "mid-probe-run-4243"
        val stub = ServerSocket(0, 0, InetAddress.getByName("127.0.0.1"))
        val stubPort = stub.localPort
        val stubThread = thread(isDaemon = true) {
            while (!stub.isClosed) {
                val client = try {
                    stub.accept()
                } catch (_: Exception) {
                    break
                }
                try {
                    client.use { socket ->
                        val requestLine = socket.getInputStream().bufferedReader(Charsets.US_ASCII).readLine().orEmpty()
                        val path = requestLine.split(' ').getOrNull(1).orEmpty()
                        val body = when {
                            path == "/version" -> commit
                            path.startsWith("/vscodroid-server-proof/") -> {
                                // Token disappears during recordedServerIsServing proof check.
                                tokenFile.delete()
                                val challenge = path.removePrefix("/vscodroid-server-proof/")
                                val mac = Mac.getInstance("HmacSHA256").apply {
                                    init(SecretKeySpec(runId.toByteArray(Charsets.US_ASCII), "HmacSHA256"))
                                }
                                mac.doFinal(challenge.toByteArray(Charsets.US_ASCII))
                                    .joinToString("") { "%02x".format(it) }
                            }
                            else -> ""
                        }
                        val response = "HTTP/1.1 200 OK\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body"
                        socket.getOutputStream().write(response.toByteArray(Charsets.US_ASCII))
                    }
                } catch (_: Exception) {
                }
            }
        }
        try {
            val prefs = mockk<android.content.SharedPreferences>(relaxed = true) {
                every { getInt("server_port", any()) } returns stubPort
            }
            every { context.getSharedPreferences(any(), any()) } returns prefs

            val recordedSocket = editorBackendSocket(context, runId)!!
            File(tempDir, "server/editor-server.pid").writeText(
                JSONObject()
                    .put("pid", 4243)
                    .put("port", stubPort)
                    .put("runId", runId)
                    .put("socketPath", recordedSocket.path)
                    .toString(),
            )
            File(tempDir, "proc/4243").mkdirs()
            File(tempDir, "proc/4243/cmdline").writeText("/lib/libnode.so\u0000/data/server/vscode-reh/out/server-main.js\u0000")
            File(tempDir, "proc/4243/environ").writeText("VSCODROID_SERVER_RUN_ID=$runId\u0000")

            val gateway = mockEditorGateway()
            val manager = ProcessManager(context, gateway).also { managers += it }
            ProcessManager::class.java.getDeclaredField("procDir").apply { isAccessible = true }
                .set(manager, File(tempDir, "proc"))

            val reaped = mutableListOf<Int>()
            manager.killRecordedProcess = { pid -> reaped += pid }
            manager.editorsDieOfTheirSigterm(File(tempDir, "proc"))

            assertEquals(ServerStartOutcome.NOT_STARTED, manager.startServerOutcome())
            assertFalse(manager.isAdopted())
            verify(exactly = 1) { gateway.selectBackend(recordedSocket, runId) }
            verify(exactly = 1) { gateway.withdrawBackend(runId) }
            assertEquals(listOf(4243), reaped, "mid-probe token loss must still reap the recorded server")
            assertFalse(
                File(tempDir, "server/editor-server.pid").exists(),
                "mid-probe token loss must delete editor-server.pid",
            )
        } finally {
            stub.close()
            stubThread.join(1_000)
        }
    }

    @Test
    fun `rotateConnectionToken replaces an existing symlink with 0600 file without modifying target`() {
        mockkObject(Environment)
        val tokenFile = File(tempDir, "data/token").apply { parentFile!!.mkdirs() }
        every { Environment.getConnectionTokenPath(any()) } returns tokenFile.path

        val victimTarget = File(tempDir, "victim.txt").apply { writeText("keep-me-unchanged") }
        Files.createSymbolicLink(tokenFile.toPath(), victimTarget.toPath())

        val gateway = EditorGateway().also { gateways += it }
        val manager = ProcessManager(context, gateway).also { managers += it }
        val rotate = ProcessManager::class.java.getDeclaredMethod("rotateConnectionToken").apply {
            isAccessible = true
        }

        assertEquals(true, rotate.invoke(manager))
        assertFalse(Files.isSymbolicLink(tokenFile.toPath()), "symlink at token path must be replaced")
        assertTrue(Files.isRegularFile(tokenFile.toPath()))
        assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(tokenFile.toPath()))
        assertEquals("keep-me-unchanged", victimTarget.readText(), "symlink target must not be modified")
    }

    @Test
    fun `rotateConnectionToken replaces an empty directory with 0600 file and refuses non-empty directory`() {
        mockkObject(Environment)
        val tokenFile = File(tempDir, "data/token").apply { mkdirs() }
        every { Environment.getConnectionTokenPath(any()) } returns tokenFile.path

        val gateway = EditorGateway().also { gateways += it }
        val manager = ProcessManager(context, gateway).also { managers += it }
        val rotate = ProcessManager::class.java.getDeclaredMethod("rotateConnectionToken").apply {
            isAccessible = true
        }
        val readToken = ProcessManager::class.java.getDeclaredMethod("readTokenFile").apply {
            isAccessible = true
        }

        assertTrue(Files.isDirectory(tokenFile.toPath(), LinkOption.NOFOLLOW_LINKS))
        assertEquals(true, rotate.invoke(manager))
        assertTrue(Files.isRegularFile(tokenFile.toPath(), LinkOption.NOFOLLOW_LINKS))
        assertFalse(Files.isDirectory(tokenFile.toPath(), LinkOption.NOFOLLOW_LINKS))
        assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(tokenFile.toPath()))
        val rotated = readToken.invoke(manager) as? String
        assertTrue(rotated != null && runCatching { UUID.fromString(rotated) }.isSuccess)

        // Non-empty directory at token path must fail cleanly without deleting its contents.
        assertTrue(tokenFile.delete())
        assertTrue(tokenFile.mkdir())
        val child = File(tokenFile, "keep.txt").apply { writeText("keep") }
        assertEquals(false, rotate.invoke(manager))
        assertTrue(child.isFile)
    }

    @Test
    fun `rotateConnectionToken fallback re-checks leaf type if regular file becomes an empty directory`() {
        mockkObject(Environment)
        val tokenFile = File(tempDir, "data/token").apply {
            parentFile!!.mkdirs()
            writeText("stale-token-before-swap")
        }
        every { Environment.getConnectionTokenPath(any()) } returns tokenFile.path

        val stats = FallbackStats()
        mockkStatic(Files::class)
        every { Files.newDirectoryStream(any<Path>()) } answers {
            val dir = firstArg<Path>()
            val real = callOriginal() as SecureDirectoryStream<Path>
            if (dir == tempDir.toPath()) {
                ChmodFailingSecureDirectoryStream(
                    real,
                    stats,
                    onChmod = {
                        assertTrue(tokenFile.delete())
                        assertTrue(tokenFile.mkdir())
                    },
                )
            } else {
                real
            }
        }

        val gateway = EditorGateway().also { gateways += it }
        val manager = ProcessManager(context, gateway).also { managers += it }
        val rotate = ProcessManager::class.java.getDeclaredMethod("rotateConnectionToken").apply {
            isAccessible = true
        }
        val readToken = ProcessManager::class.java.getDeclaredMethod("readTokenFile").apply {
            isAccessible = true
        }

        assertEquals(true, rotate.invoke(manager))
        assertTrue(Files.isRegularFile(tokenFile.toPath(), LinkOption.NOFOLLOW_LINKS))
        assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(tokenFile.toPath()))
        val rotated = readToken.invoke(manager) as? String
        assertTrue(rotated != null && runCatching { UUID.fromString(rotated) }.isSuccess)
        assertEquals(1, stats.chmodAttempts)
        assertEquals(0, stats.deleteCalls)
        assertEquals(1, stats.deleteDirectoryCalls)
        assertEquals(1, stats.createNewCalls)
    }

    @Test
    @Timeout(5)
    fun `FIFO at token parent segment fails without blocking for read and rotate`() {
        mockkObject(Environment)
        val parentFifo = File(tempDir, "data")
        val tokenFile = File(parentFifo, "token")
        every { Environment.getConnectionTokenPath(any()) } returns tokenFile.path

        val mkfifoExit = ProcessBuilder("mkfifo", parentFifo.path).start().waitFor()
        assertEquals(0, mkfifoExit, "mkfifo must succeed on test host")

        val gateway = EditorGateway().also { gateways += it }
        val manager = ProcessManager(context, gateway).also { managers += it }
        val readToken = ProcessManager::class.java.getDeclaredMethod("readTokenFile").apply {
            isAccessible = true
        }
        val rotate = ProcessManager::class.java.getDeclaredMethod("rotateConnectionToken").apply {
            isAccessible = true
        }

        try {
            assertNull(readToken.invoke(manager), "FIFO at parent segment must return null without blocking")
            assertEquals(false, rotate.invoke(manager), "FIFO at parent segment must fail rotation without blocking")
            assertFalse(Files.isDirectory(parentFifo.toPath(), LinkOption.NOFOLLOW_LINKS))
        } finally {
            Files.deleteIfExists(parentFifo.toPath())
        }
    }

    @Test
    fun `rotateConnectionToken replaces hardlinked token file with fresh 0600 inode without modifying linked target`() {
        mockkObject(Environment)
        val tokenFile = File(tempDir, "data/token").apply { parentFile!!.mkdirs() }
        val victimTarget = File(tempDir, "victim-hardlink.txt").apply {
            writeText("keep-hardlink-unchanged")
        }
        Files.setPosixFilePermissions(victimTarget.toPath(), PosixFilePermissions.fromString("rw-r--r--"))
        Files.createLink(tokenFile.toPath(), victimTarget.toPath())
        val originalInode = Files.getAttribute(victimTarget.toPath(), "unix:ino")
        every { Environment.getConnectionTokenPath(any()) } returns tokenFile.path

        val gateway = EditorGateway().also { gateways += it }
        val manager = ProcessManager(context, gateway).also { managers += it }
        val rotate = ProcessManager::class.java.getDeclaredMethod("rotateConnectionToken").apply {
            isAccessible = true
        }
        val readToken = ProcessManager::class.java.getDeclaredMethod("readTokenFile").apply {
            isAccessible = true
        }

        assertEquals(true, rotate.invoke(manager))
        val rotated = readToken.invoke(manager) as? String
        assertTrue(rotated != null && runCatching { UUID.fromString(rotated) }.isSuccess)
        assertNotEquals("keep-hardlink-unchanged", rotated)
        assertEquals(
            PosixFilePermissions.fromString("rw-------"),
            Files.getPosixFilePermissions(tokenFile.toPath()),
            "replacement token file must have 0600 permissions",
        )
        assertNotEquals(
            originalInode,
            Files.getAttribute(tokenFile.toPath(), "unix:ino"),
            "hardlinked token path must be replaced with a fresh inode",
        )
        assertEquals(
            originalInode,
            Files.getAttribute(victimTarget.toPath(), "unix:ino"),
            "hardlinked target must retain its original inode",
        )
        assertEquals(
            "keep-hardlink-unchanged",
            victimTarget.readText(),
            "hardlinked target content must not be modified",
        )
        assertEquals(
            PosixFilePermissions.fromString("rw-r--r--"),
            Files.getPosixFilePermissions(victimTarget.toPath()),
            "hardlinked target permissions must not be modified",
        )
    }

    @Test
    fun `rotateConnectionToken replaces file when permissions or inode change between chmod and write`() {
        mockkObject(Environment)
        val tokenFile = File(tempDir, "data/token").apply {
            parentFile!!.mkdirs()
            writeText("stale-token-before-swap")
        }
        Files.setPosixFilePermissions(tokenFile.toPath(), PosixFilePermissions.fromString("rw-------"))
        every { Environment.getConnectionTokenPath(any()) } returns tokenFile.path

        val stats = FallbackStats()
        var swapped = false
        mockkStatic(Files::class)
        every { Files.newDirectoryStream(any<Path>()) } answers {
            val dir = firstArg<Path>()
            val real = callOriginal() as SecureDirectoryStream<Path>
            if (dir == tempDir.toPath()) {
                ChmodFailingSecureDirectoryStream(
                    real,
                    stats,
                    failChmod = false,
                    onWrite = {
                        if (!swapped) {
                            swapped = true
                            assertTrue(tokenFile.delete())
                            tokenFile.writeText("swapped-target")
                            Files.setPosixFilePermissions(
                                tokenFile.toPath(),
                                PosixFilePermissions.fromString("rw-r--r--"),
                            )
                        }
                    },
                )
            } else {
                real
            }
        }

        val gateway = EditorGateway().also { gateways += it }
        val manager = ProcessManager(context, gateway).also { managers += it }
        val rotate = ProcessManager::class.java.getDeclaredMethod("rotateConnectionToken").apply {
            isAccessible = true
        }
        val readToken = ProcessManager::class.java.getDeclaredMethod("readTokenFile").apply {
            isAccessible = true
        }

        assertEquals(true, rotate.invoke(manager))
        val rotated = readToken.invoke(manager) as? String
        assertTrue(rotated != null && runCatching { UUID.fromString(rotated) }.isSuccess)
        assertEquals(
            PosixFilePermissions.fromString("rw-------"),
            Files.getPosixFilePermissions(tokenFile.toPath()),
            "post-write verification failure must replace the swapped file with a 0600 file",
        )
        assertEquals(1, stats.chmodAttempts)
        assertEquals(1, stats.deleteCalls)
        assertEquals(1, stats.createNewCalls)
    }

    @Test
    fun `stopEnded arriving after onDestroy does not release away origin, clear newer stopInFlight, or cancel notification`() {
        every { service.onDestroy() } answers { callOriginal() }
        NodeService::class.java.getDeclaredField("serviceScope").apply { isAccessible = true }
            .set(service, CoroutineScope(SupervisorJob()))
        NodeService::class.java.getDeclaredField("tag").apply { isAccessible = true }
            .set(service, "NodeService")

        every { processes.stopServer() } answers {
            if (Thread.currentThread().name == "server-stop") {
                events += "stopServer on server-stop"
                stopping.countDown()
                release.await(10, TimeUnit.SECONDS)
            }
            Unit
        }

        service.onStartCommand(command(NodeService.ACTION_STOP), 0, 1)
        assertTrue(stopping.await(5, TimeUnit.SECONDS))
        assertTrue(NodeService.isStopInFlight)

        destroy(service)
        assertFalse(NodeService.isStopInFlight, "onDestroy must clear stopInFlightProcessWide")

        // Simulate a newer service instance entering its own stopInFlight window before the
        // destroyed instance's server-stop thread finishes and posts stopEnded.
        NodeService::class.java.getDeclaredField("stopInFlightProcessWide")
            .apply { isAccessible = true }
            .setBoolean(null, true)
        events.clear()

        release.countDown()
        val delayedStopEnded = posted.poll(10, TimeUnit.SECONDS)
        assertTrue(delayedStopEnded != null, "destroyed instance worker never posted stopEnded")
        Thread.getAllStackTraces().keys.filter { it.name == "server-stop" }.forEach { it.join(5_000) }
        verify(exactly = 0) { processes.releaseAwayOrigin() }

        delayedStopEnded!!.run()

        verify(exactly = 0) { processes.releaseAwayOrigin() }
        assertTrue(
            NodeService.isStopInFlight,
            "destroyed instance stopEnded must not clear a newer instance's stopInFlightProcessWide",
        )
        assertTrue(
            events.isEmpty(),
            "destroyed instance stopEnded must not stopForeground, cancel notification, stopSelf, or invoke callbacks: $events",
        )
        assertTrue(posted.isEmpty(), "destroyed instance stopEnded must not dispatch deferred origin release")
    }

    @Test
    fun `STAND_DOWN while stopInFlight defers stopSelf until stopEnded completes`() {
        val gaveUp = mutableListOf<Boolean>()
        every { service.getString(any()) } returns "error"
        every { service.onServerGaveUp } returns { afterRestarts -> gaveUp += afterRestarts }
        every { service["promoteToForeground"](any<Boolean>()) } returns false

        // When no stop is in flight, STAND_DOWN stops the service immediately.
        val standaloneResult = service.onStartCommand(command(null), 0, 1)
        assertEquals(android.app.Service.START_NOT_STICKY, standaloneResult)
        assertEquals(listOf(false), gaveUp)
        assertTrue("stopSelf" in events, "STAND_DOWN must call stopSelf when no stop is in flight")

        events.clear()
        gaveUp.clear()

        // Start an off-main stop so stopInFlight is true.
        service.onStartCommand(command(NodeService.ACTION_STOP), 0, 2)
        assertTrue(stopping.await(5, TimeUnit.SECONDS))
        assertTrue(NodeService.isStopInFlight)

        // While stopInFlight is true, STAND_DOWN must not call stopSelf prematurely.
        val duringStopResult = service.onStartCommand(command(null), 0, 3)
        assertEquals(android.app.Service.START_NOT_STICKY, duringStopResult)
        assertEquals(listOf(false), gaveUp, "STAND_DOWN must still notify bound clients")
        assertFalse("stopSelf" in events, "STAND_DOWN must not call stopSelf while stopInFlight is true")
        assertTrue(NodeService.isStopInFlight, "stopInFlight must stay true until teardown completes")

        release.countDown()
        runEnd()

        assertFalse(NodeService.isStopInFlight)
        assertTrue("stopSelf" in events, "stopEnded must call stopSelf once teardown completes")
        assertTrue(
            events.indexOf("releaseAwayOrigin on server-stop") < events.indexOf("stopSelf"),
            "teardown must complete before stopSelf: $events",
        )
    }

    @Test
    fun `HOLD_REFUSED while stopInFlight defers stopSelf until stopEnded completes`() {
        every { service["promoteToForeground"](any<Boolean>()) } returns false

        service.onStartCommand(command(NodeService.ACTION_STOP), 0, 1)
        assertTrue(stopping.await(5, TimeUnit.SECONDS))
        assertTrue(NodeService.isStopInFlight)

        val duringStopResult = service.onStartCommand(command(NodeService.ACTION_HOLD), 0, 2)
        assertEquals(android.app.Service.START_NOT_STICKY, duringStopResult)
        assertFalse("stopSelf" in events, "HOLD_REFUSED must not call stopSelf while stopInFlight is true")

        release.countDown()
        runEnd()

        assertFalse(NodeService.isStopInFlight)
        assertTrue("stopSelf" in events, "stopEnded must call stopSelf once teardown completes")
    }

    @Test
    fun `onDestroy prevents deferred releaseAwayOrigin worker from releasing a newer instance origin`() {
        every { service.onDestroy() } answers { callOriginal() }
        NodeService::class.java.getDeclaredField("serviceScope").apply { isAccessible = true }
            .set(service, CoroutineScope(SupervisorJob()))
        NodeService::class.java.getDeclaredField("tag").apply { isAccessible = true }
            .set(service, "NodeService")
        val capturedStop = mutableListOf<() -> Unit>()
        val capturedEnded = mutableListOf<() -> Unit>()
        every { processes.releaseAwayOrigin() } answers {
            events += "releaseAwayOrigin"
            Unit
        }

        // Start a restart (keeps away origin initially), let its first stop worker finish, then queue ACTION_STOP.
        service.onStartCommand(command(NodeService.ACTION_RESTART), 0, 1)
        assertTrue(stopping.await(5, TimeUnit.SECONDS))
        release.countDown()
        val firstEnd = posted.poll(10, TimeUnit.SECONDS)
        assertTrue(firstEnd != null, "stop worker never posted stopEnded")
        Thread.getAllStackTraces().keys.filter { it.name == "server-stop" }.forEach { it.join(5_000) }

        service.onStartCommand(command(NodeService.ACTION_STOP), 0, 2)

        // Capture stopEnded()'s deferred stopOffMainThread call so onDestroy runs before its worker executes.
        mockkStatic("com.vscodroid.service.NodeServiceKt")
        every {
            stopOffMainThread(any(), any(), any())
        } answers {
            capturedStop += firstArg<() -> Unit>()
            capturedEnded += thirdArg<() -> Unit>()
        }

        firstEnd!!.run()
        assertEquals(1, capturedStop.size, "stopEnded must dispatch deferred releaseAwayOrigin off main")

        destroy(service)
        capturedStop.single().invoke()
        capturedEnded.single().invoke()

        assertFalse(
            "releaseAwayOrigin" in events,
            "destroyed instance deferred release worker must not call releaseAwayOrigin: $events",
        )
    }

    @Test
    fun `ACTION_RESTART arriving during ACTION_STOP keeps the away origin`() {
        service.onStartCommand(command(NodeService.ACTION_STOP), 0, 1)
        assertTrue(stopping.await(5, TimeUnit.SECONDS))

        service.onStartCommand(command(NodeService.ACTION_RESTART), 0, 2)
        release.countDown()
        runEnd()

        verify(exactly = 0) { processes.releaseAwayOrigin() }
        assertTrue("launchServer" in events)
        assertFalse("stopSelf" in events)
    }

    @Test
    fun `ACTION_HOLD during off-main stop keeps foreground service alive across stopEnded`() {
        service.onStartCommand(command(NodeService.ACTION_STOP), 0, 1)
        assertTrue(stopping.await(5, TimeUnit.SECONDS))

        service.onStartCommand(command(NodeService.ACTION_HOLD), 0, 2)
        release.countDown()
        runEnd()

        assertFalse("stopSelf" in events, "setup hold must survive stopEnded: $events")
        assertFalse("removeNotification" in events, "setup hold notification must remain active: $events")
        assertFalse(events.any { it.startsWith("stopForeground") }, "setup hold must not drop foreground: $events")
        assertTrue("told" in events, "stopEnded must still notify onServerStopped when a setup hold keeps the service alive: $events")
    }

    @Test
    fun `refused start or hold does not tear down an already-active setup hold`() {
        service.onStartCommand(command(NodeService.ACTION_STOP), 0, 1)
        assertTrue(stopping.await(5, TimeUnit.SECONDS))
        service.onStartCommand(command(NodeService.ACTION_HOLD), 0, 2)
        release.countDown()
        runEnd()
        events.clear()

        // Simulate foreground promotion refusal on a subsequent ACTION_HOLD or ACTION_START while setupHoldActive is true.
        every { service["promoteToForeground"](any<Boolean>()) } returns false
        service.onStartCommand(command(NodeService.ACTION_HOLD), 0, 3)
        service.onStartCommand(command(null), 0, 4)

        assertFalse("stopSelf" in events, "refused follow-up start/hold must not stopSelf while an active setup hold owns the service: $events")
    }

    @Test
    fun `stopServerIfEpoch rejects a mismatched epoch without withdrawing or stopping`() {
        val gateway = mockEditorGateway()
        val manager = ProcessManager(context, gateway).also { managers += it }
        val currentEpoch = manager.serverEpoch
        assertFalse(manager.stopServerIfEpoch(currentEpoch + 99))
        assertEquals(currentEpoch, manager.serverEpoch)
    }

    private class FallbackStats {
        var chmodAttempts = 0
        var deleteCalls = 0
        var deleteDirectoryCalls = 0
        var createNewCalls = 0
    }

    private class ChmodFailingSecureDirectoryStream(
        private val delegate: SecureDirectoryStream<Path>,
        private val stats: FallbackStats,
        private val onChmod: (() -> Unit)? = null,
        private val failChmod: Boolean = true,
        private val onWrite: (() -> Unit)? = null,
    ) : SecureDirectoryStream<Path> by delegate {
        override fun newDirectoryStream(path: Path, vararg options: LinkOption): SecureDirectoryStream<Path> =
            ChmodFailingSecureDirectoryStream(
                delegate.newDirectoryStream(path, *options),
                stats,
                onChmod,
                failChmod,
                onWrite,
            )

        override fun deleteFile(path: Path) {
            stats.deleteCalls++
            delegate.deleteFile(path)
        }

        override fun deleteDirectory(path: Path) {
            stats.deleteDirectoryCalls++
            delegate.deleteDirectory(path)
        }

        override fun newByteChannel(
            path: Path,
            options: Set<OpenOption>,
            vararg attrs: FileAttribute<*>,
        ): SeekableByteChannel {
            if (StandardOpenOption.CREATE_NEW in options) {
                stats.createNewCalls++
            } else if (StandardOpenOption.WRITE in options) {
                onWrite?.invoke()
            }
            return delegate.newByteChannel(path, options, *attrs)
        }

        @Suppress("UNCHECKED_CAST")
        override fun <V : FileAttributeView> getFileAttributeView(
            path: Path,
            type: Class<V>,
            vararg options: LinkOption,
        ): V {
            val view = delegate.getFileAttributeView(path, type, *options)
            if (type == PosixFileAttributeView::class.java && view is PosixFileAttributeView) {
                return object : PosixFileAttributeView {
                    override fun name(): String = view.name()
                    override fun readAttributes(): PosixFileAttributes = view.readAttributes()
                    override fun setTimes(
                        lastModifiedTime: FileTime?,
                        lastAccessTime: FileTime?,
                        createTime: FileTime?,
                    ) = view.setTimes(lastModifiedTime, lastAccessTime, createTime)

                    override fun setOwner(owner: UserPrincipal) = view.setOwner(owner)
                    override fun getOwner(): UserPrincipal = view.getOwner()
                    override fun setGroup(group: GroupPrincipal) = view.setGroup(group)
                    override fun setPermissions(perms: Set<PosixFilePermission>) {
                        stats.chmodAttempts++
                        onChmod?.invoke()
                        if (failChmod) {
                            throw IOException("chmod refused")
                        }
                        view.setPermissions(perms)
                    }
                } as V
            }
            return view
        }
    }
}
