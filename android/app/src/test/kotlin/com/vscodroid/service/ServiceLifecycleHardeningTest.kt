package com.vscodroid.service

import android.app.Notification
import android.content.Context
import android.content.Intent
import androidx.core.app.ServiceCompat
import com.vscodroid.util.Environment
import com.vscodroid.util.Logger
import com.vscodroid.util.PortFinder
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.spyk
import io.mockk.unmockkAll
import io.mockk.verify
import org.json.JSONObject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.thread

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
    }

    @AfterEach
    fun tearDown() {
        release.countDown()
        managers.forEach { it.stopServer() }
        gateways.forEach { it.close() }
        unmockkAll()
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

        verify(exactly = 1) { processes.releaseAwayOrigin() }
        assertTrue("stopSelf" in events)
        assertFalse("launchServer" in events)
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

        assertEquals(true, rotate.invoke(manager))
        assertEquals(
            PosixFilePermissions.fromString("rw-------"),
            Files.getPosixFilePermissions(tokenFile.toPath()),
            "new connection token file must be created with 0600 permissions",
        )

        Files.setPosixFilePermissions(tokenFile.toPath(), PosixFilePermissions.fromString("rw-r--r--"))
        assertEquals(true, rotate.invoke(manager))
        assertEquals(
            PosixFilePermissions.fromString("rw-------"),
            Files.getPosixFilePermissions(tokenFile.toPath()),
            "in-place token rotation must ensure 0600 permissions",
        )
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
        assertEquals("valid_Token-123", readToken.invoke(manager))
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
}
