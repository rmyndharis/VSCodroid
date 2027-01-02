package com.vscodroid.service

import android.content.Context
import com.vscodroid.util.EditorPortLock
import com.vscodroid.util.Environment
import com.vscodroid.util.Logger
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * That a spawn nobody could perform still says so in `server.log`.
 *
 * Every other line in that file comes from a process: the start summary is
 * appended after the spawn returns, and `startOutputReader` drains a pipe that
 * exists only once there is a child on the other end of it. So the one failure
 * where no process was ever created was also the one failure that wrote nothing
 * at all, and an empty `server.log` read exactly like a server that had started
 * fine and had nothing to say. That is the pair a reader most needs to tell
 * apart, and it is the pair the gave-up page now puts on screen.
 *
 * Run for real: the node binary is a path that does not exist, so `ProcessBuilder.start` throws,
 * and the file is read back. What it must say is the class of the failure and the program that
 * could not be run, which is what tells a missing binary from a refused one.
 */
@ExtendWith(EditorPortLock::class)
class SpawnFailureLoggedTest {

    @TempDir
    lateinit var tempDir: File

    private val missing get() = File(tempDir, "no-such-node").path

    @BeforeEach
    fun setUp() {
        mockEditorGateway()
        mockkObject(Logger)
        every { Logger.w(any(), any(), any()) } just Runs
        every { Logger.w(any(), any()) } just Runs
        every { Logger.i(any(), any()) } just Runs
        every { Logger.d(any(), any()) } just Runs
        every { Logger.e(any(), any(), any()) } just Runs
        every { Logger.e(any(), any()) } just Runs
        mockkObject(Environment)
        every { Environment.getNodePath(any()) } returns missing
        every { Environment.getServerScript(any()) } returns "server.js"
        every { Environment.buildProcessEnvironment(any(), any()) } returns emptyMap()
        every { Environment.getExtensionsDir(any()) } returns "extensions"
        every { Environment.getUserDataDir(any()) } returns File(tempDir, "data").path
        every { Environment.getLogsDir(any()) } returns File(tempDir, "logs").path
    }

    @AfterEach
    fun tearDown() = unmockkAll()

    private fun manager(): ProcessManager {
        val context = mockk<Context>(relaxed = true)
        every { context.cacheDir } returns tempDir
        every { context.filesDir } returns tempDir
        return ProcessManager(context)
    }

    private fun serverLog(): List<String> =
        File(tempDir, "logs/server.log").takeIf { it.isFile }?.readLines().orEmpty()

    @Test
    fun `the refused spawn is written to the server log, not only to logcat`() {
        val manager = manager()

        assertFalse(manager.startServer(), "the fixture must refuse the spawn or nothing here is measured")

        val written = serverLog().filter { it.startsWith("Failed to start server") }
        assertEquals(1, written.size, "a refused spawn leaves one line in server.log: ${serverLog()}")
        assertTrue(
            written.single().startsWith("Failed to start server: IOException:"),
            "the line must name the class of the failure: ${written.single()}",
        )
        assertTrue(
            missing in written.single(),
            "the line must name the program that could not be run, which is what a missing binary " +
                "looks like: ${written.single()}",
        )
    }

    @Test
    fun `a spawn that happens does not write that line`() {
        every { Environment.getNodePath(any()) } returns "/bin/echo"
        val manager = manager()
        val exited = java.util.concurrent.CountDownLatch(1)
        manager.onServerCrashed = { exited.countDown() }

        assertTrue(manager.startServer())
        assertTrue(exited.await(10, java.util.concurrent.TimeUnit.SECONDS))

        assertTrue(serverLog().none { it.startsWith("Failed to start server") }, "the control writes it too: ${serverLog()}")
    }
}
