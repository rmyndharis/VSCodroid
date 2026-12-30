package com.vscodroid.setup

import android.content.Context
import com.google.android.play.core.assetpacks.AssetPackManagerFactory
import com.google.android.play.core.assetpacks.model.AssetPackStatus
import com.vscodroid.util.Logger
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import org.json.JSONArray
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.io.File
import java.nio.channels.FileChannel
import java.nio.file.OpenOption
import java.nio.file.Path
import java.util.Collections
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit

/**
 * What `toolchains.json` may look like after a power cut, and what each look costs.
 *
 * The record is the only list of what is installed and of the files each toolchain put there. It used to be
 * written with a rename that nothing forced out, so a power cut shortly after an install could leave the file
 * with its length and no text (NUL bytes on f2fs, nothing on ext4). Every later Install then answered
 * "Install failed. The app log has the details." and every Remove was refused, until the file was deleted by
 * hand, because a file that parses as nothing was read as damaged and a damaged record is never written over.
 *
 * Two different files hide behind "does not parse", and they are told apart here. A blank one (empty, NUL bytes,
 * white space) holds nothing a person wrote: it is an empty record, an install goes through and writes a real
 * one, and the launch repair makes it one. One that holds text which is not a list may be a person's edit or the
 * cut half of the real record: it stays exactly as it is, nothing is written over it, and the person is told what
 * to do instead of being sent to the log.
 */
class ToolchainRecordDamageTest {

    @TempDir
    lateinit var filesDir: File

    private lateinit var context: Context
    private lateinit var stateFile: File
    private val managers = mutableListOf<ToolchainManager>()

    /** Pack, status and reason of every outcome a manager sent to its listener. */
    private val outcomes: MutableList<Triple<String, Int, ToolchainFailure?>> =
        Collections.synchronizedList(mutableListOf())

    @BeforeEach
    fun setUp() {
        mockkObject(Logger)
        every { Logger.d(any(), any()) } just Runs
        every { Logger.i(any(), any()) } just Runs
        every { Logger.w(any(), any()) } just Runs
        every { Logger.w(any(), any(), any()) } just Runs
        every { Logger.e(any(), any(), any()) } just Runs
        mockkStatic(AssetPackManagerFactory::class)
        every { AssetPackManagerFactory.getInstance(any()) } returns mockk(relaxed = true)

        context = mockk(relaxed = true)
        every { context.filesDir } returns filesDir
        every { context.cacheDir } returns File(filesDir, "cache")
        every { context.packageName } returns "com.vscodroid"

        File(filesDir, "home/.vscodroid").mkdirs()
        stateFile = File(filesDir, "home/.vscodroid/toolchains.json")
    }

    @AfterEach
    fun tearDown() {
        val executors = managers.map { manager ->
            ToolchainManager::class.java.getDeclaredField("ioExecutor")
                .apply { isAccessible = true }.get(manager) as ExecutorService
        }
        try {
            executors.forEach { it.shutdown() }
            executors.forEach { it.awaitTermination(10, TimeUnit.SECONDS) }
        } finally {
            executors.forEach { it.shutdownNow() }
            unmockkAll()
        }
    }

    private fun manager() = ToolchainManager(context).also { managers.add(it) }.apply {
        onStateChange = { pack, status, _, why, _ -> outcomes.add(Triple(pack, status, why)) }
    }

    /** What a pack delivers: a manifest and a tree under `usr/`, laid out as an extracted ZIP is. */
    private fun stage(): File {
        val dir = File(filesDir, "stage").apply { mkdirs() }
        File(dir, "toolchain_demo.json").writeText(
            """{"name":"demo","installRoot":"usr/opt/demo","binaries":["usr/opt/demo/bin/demo"],"env":{}}""",
        )
        File(dir, "usr/opt/demo/bin/demo").apply { parentFile?.mkdirs(); writeText("payload") }
        return dir
    }

    private fun payload() = File(filesDir, "usr/opt/demo/bin/demo")

    private fun marker() = File(filesDir, "home/.vscodroid/toolchain-installing/toolchain_demo.json")

    private fun uninstall(m: ToolchainManager, name: String) {
        ToolchainManager::class.java.getDeclaredMethod("uninstallSync", String::class.java)
            .apply { isAccessible = true }
            .invoke(m, name)
    }

    /** The launch repair, run to its end: it hands its work to the I/O thread. */
    private fun launchRepair(m: ToolchainManager) {
        m.repairInstalledToolchains()
        awaitLaunchPass(m)
    }

    /** Every blank shape a power cut or a full disk leaves: nothing a person wrote. */
    private fun blank(shape: String): ByteArray = when (shape) {
        "empty" -> ByteArray(0)
        "nul" -> ByteArray(300)
        "white space" -> " \n\t\n".toByteArray()
        else -> byteArrayOf(0, 0, 10, 32, 0)
    }

    private val shapes = arrayOf("empty", "nul", "white space", "nul and white space")

    private fun namesInRecord(): List<String> {
        val record = JSONArray(stateFile.readText())
        return (0 until record.length()).map { record.getJSONObject(it).getString("name") }
    }

    // -- a blank record --------------------------------------------------------------------------------------

    @ParameterizedTest
    @ValueSource(strings = ["empty", "nul", "white space", "nul and white space"])
    fun `an install goes through over a blank record and writes a real one`(shape: String) {
        stateFile.writeBytes(blank(shape))

        assertTrue(manager().installFromStaging("toolchain_demo", stage()), "the install was refused over a blank record ($shape)")

        assertEquals(listOf("demo"), namesInRecord(), "the record does not name the toolchain just installed")
        assertTrue(payload().isFile)
        assertTrue(outcomes.none { it.third != null }, "a failure was sent: $outcomes")
    }

    @ParameterizedTest
    @ValueSource(strings = ["empty", "nul", "white space", "nul and white space"])
    fun `a removal over a blank record says the toolchain is not installed and is not refused`(shape: String) {
        stateFile.writeBytes(blank(shape))

        uninstall(manager(), "demo")

        assertEquals(listOf(Triple("toolchain_demo", AssetPackStatus.NOT_INSTALLED, null)), outcomes.toList())
    }

    @ParameterizedTest
    @ValueSource(strings = ["empty", "nul", "white space", "nul and white space"])
    fun `the launch repair makes a blank record a record and keeps what the blank file held`(shape: String) {
        val bytes = blank(shape)
        stateFile.writeBytes(bytes)

        launchRepair(manager())

        assertEquals("[]", stateFile.readText(), "the blank file is not a record after the launch repair")
        val copies = stateFile.parentFile!!.listFiles { f -> f.name.startsWith("toolchains.json.damaged-") }.orEmpty()
        if (bytes.isEmpty()) {
            assertTrue(copies.isEmpty(), "a copy was kept of nothing")
        } else {
            assertEquals(1, copies.size, "the bytes the blank file held were not kept")
            assertArrayEquals(bytes, copies.single().readBytes())
        }
    }

    /**
     * The reconcile: an install the power cut stopped has its marker, and over an unreadable record the
     * marker was never acted on (a reclaim asks the record first, and could not read it). With the blank
     * record read as empty the launch repair gives the tree back.
     */
    @Test
    fun `a marker beside a blank record is reclaimed by the launch repair`() {
        stateFile.writeBytes(ByteArray(64))
        payload().apply { parentFile?.mkdirs(); writeText("payload of an install the power cut stopped") }
        marker().apply {
            parentFile?.mkdirs()
            writeText("""{"name":"demo","installRoot":"usr/opt/demo","binaries":["usr/opt/demo/bin/demo"],"env":{}}""")
        }

        launchRepair(manager())

        assertFalse(payload().exists(), "the tree of the interrupted install was left on the disk")
        assertFalse(marker().exists(), "the marker outlived the reclaim it asked for")
        assertEquals("[]", stateFile.readText())
    }

    /**
     * What a blank record costs besides the list. The shell's commands are derived from the record, so with the
     * record empty the launch takes them away, and installing the toolchain again brings them back. Keeping the
     * last ones would leave commands in the shell that the Toolchains screen calls not installed, and the next
     * launch would drop them anyway.
     */
    @Test
    fun `the launch repair drops the shell commands a blank record can no longer name`() {
        val env = File(filesDir, "home/.vscodroid/toolchain-env.sh").apply { writeText("# old\nfunction ruby { :; }\n") }
        stateFile.writeBytes(ByteArray(64))

        launchRepair(manager())

        assertFalse(env.exists(), "the env file of a record that names nothing was kept")
    }

    // -- text that is not a record --------------------------------------------------------------------------

    private val cutHalf = """[{"name":"ruby","installRoot":"usr/op"""

    @Test
    fun `an install is refused over text that is not a list, says what to do, and writes nothing`() {
        stateFile.writeText(cutHalf)

        assertFalse(manager().installFromStaging("toolchain_demo", stage()))

        assertEquals(cutHalf, stateFile.readText(), "a record that holds a person's text was written over")
        assertEquals(
            listOf(Triple("toolchain_demo", AssetPackStatus.FAILED, ToolchainFailure.RECORD)), outcomes.toList(),
            "the failure does not say what is wrong with the record",
        )
        assertFalse(payload().exists(), "files were copied although the record could not take the install")
    }

    @Test
    fun `a removal is refused over text that is not a list and says so`() {
        stateFile.writeText(cutHalf)

        uninstall(manager(), "demo")

        assertEquals(listOf(Triple("toolchain_demo", AssetPackStatus.UNKNOWN, ToolchainFailure.RECORD)), outcomes.toList())
        assertEquals(cutHalf, stateFile.readText())
    }

    @Test
    fun `the launch repair leaves text that is not a list exactly as it is`() {
        stateFile.writeText(cutHalf)

        launchRepair(manager())

        assertEquals(cutHalf, stateFile.readText())
        assertTrue(
            stateFile.parentFile!!.listFiles { f -> f.name.startsWith("toolchains.json.damaged-") }.orEmpty().isEmpty(),
            "a copy was made of text the person may want in place",
        )
    }

    @Test
    fun `the launch repair keeps the shell commands as they stand while the record is text it cannot read`() {
        val env = File(filesDir, "home/.vscodroid/toolchain-env.sh").apply { writeText("# old\nfunction ruby { :; }\n") }
        stateFile.writeText(cutHalf)

        launchRepair(manager())

        assertEquals("# old\nfunction ruby { :; }\n", env.readText(), "the commands were dropped over a record that may still name them")
    }

    @Test
    fun `the message for a damaged record names the file and what to do`() {
        // The string itself is a resource; the reason has to carry one that is not the generic log pointer.
        assertTrue(ToolchainFailure.RECORD.message != ToolchainFailure.INTERNAL.message)
        assertTrue(ToolchainFailure.RECORD.message != ToolchainFailure.REMOVAL.message)
    }

    // -- the record is written durably -----------------------------------------------------------------------

    /** Every directory forced to the medium while [block] ran, by name. */
    private fun directoriesForcedDuring(block: () -> Unit): Set<String> {
        val forced = mutableSetOf<String>()
        mockkStatic(FileChannel::class)
        every { FileChannel.open(any<Path>(), *anyVararg<OpenOption>()) } answers {
            val path = firstArg<Path>()
            if (path.toFile().isDirectory) forced += path.fileName.toString()
            callOriginal()
        }
        block()
        return forced
    }

    @Test
    fun `the record is forced to the medium when it is written`() {
        val forced = directoriesForcedDuring { assertTrue(manager().writeStateFile(JSONArray("""[{"name":"demo"}]"""))) }

        assertEquals(setOf(".vscodroid"), forced, "the record was renamed in with nothing forced after it")
        assertEquals(listOf("demo"), namesInRecord())
    }

    @Test
    fun `an install forces its marker and its record`() {
        val forced = directoriesForcedDuring { assertTrue(manager().installFromStaging("toolchain_demo", stage())) }

        assertTrue("toolchain-installing" in forced, "the marker an interrupted install is reclaimed by was not forced: $forced")
        assertTrue(".vscodroid" in forced, "the record was not forced: $forced")
    }
}

/** An install as [ToolchainHttpDownloader] makes it once a ZIP is unpacked, its report given out at once. */
internal fun ToolchainManager.installFromStaging(
    packName: String,
    stage: File,
    download: ToolchainManager.HttpDownload = ToolchainManager.HttpDownload(),
): Boolean {
    val (installed, dispatch) = installFromStagingOutcome(packName, stage, download)
    dispatch?.invoke()
    return installed
}
