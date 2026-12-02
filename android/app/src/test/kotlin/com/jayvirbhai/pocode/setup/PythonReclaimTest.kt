package com.jayvirbhai.pocode.setup

import android.content.Context
import android.content.res.AssetManager
import com.jayvirbhai.pocode.util.Logger
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import io.mockk.verify
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files

/**
 * Tests the Python reconciliation call site -- the order it does its two jobs
 * in, not the decision about which entries are superseded, which
 * [SupersededPythonTest] already covers.
 *
 * Reclaiming the previous version's tree and extracting the current one used to
 * sit on the same path, with the extraction first and its "not enough room"
 * branch returning out of the whole method. So the cleanup was gated behind a
 * storage check that the cleanup itself is what relieves: on a device with no
 * room, the ~29 MB sitting in `usr/lib` under a version nothing can load could
 * never be reclaimed, and every later launch made the same measurement and took
 * the same branch. Free space is the one condition under which that tree is
 * worth anything, and it was the one condition under which it was kept.
 */
class PythonReclaimTest {

    @TempDir
    lateinit var filesDir: File

    private lateinit var context: Context
    private lateinit var assets: AssetManager

    /** The runtime this build of the APK carries. */
    private val shipped = "libpython3.13.so"

    private val libDir by lazy { File(filesDir, "usr/lib") }
    private val stalePayload by lazy { File(libDir, "python3.12/os.py") }
    private val staleRuntime by lazy { File(libDir, "libpython3.12.so") }

    /**
     * A `filesDir` that reports a fixed amount of free space.
     *
     * A subclass rather than a mock: `usableSpace` is the only thing that has to
     * lie, and every other call on this object -- the path the code joins
     * `usr/lib` onto -- has to keep working normally.
     */
    private class CappedDir(path: String, private val free: Long) : File(path) {
        override fun getUsableSpace(): Long = free
    }

    /** As [CappedDir], with no room while [stray] is on disk and [free] once it is gone. */
    private class StrayHoldingDir(path: String, private val stray: File, private val free: Long) : File(path) {
        override fun getUsableSpace(): Long = if (stray.exists()) 1L else free
    }

    @BeforeEach
    fun setUp() {
        mockkStatic(Files::class)
        mockkObject(Logger)
        every { Logger.d(any(), any()) } just Runs
        every { Logger.i(any(), any()) } just Runs
        every { Logger.w(any(), any(), any()) } just Runs
        every { Logger.e(any(), any(), any()) } just Runs

        assets = mockk()
        every { assets.list("usr/lib") } returns arrayOf(shipped)

        libDir.mkdirs()
        stalePayload.parentFile?.mkdirs()
        stalePayload.writeText("the stdlib of a version whose interpreter is gone")
        staleRuntime.writeText("the runtime that shipped with it")
    }

    @AfterEach
    fun tearDown() = unmockkAll()

    private fun contextWith(freeBytes: Long): Context = mockk<Context>(relaxed = true).also {
        every { it.filesDir } returns CappedDir(filesDir.path, freeBytes)
        every { it.assets } returns assets
    }

    private fun reconcile(context: Context) {
        FirstRunSetup::class.java
            .getDeclaredMethod("reconcilePythonRuntimeLocked")
            .apply { isAccessible = true }
            .invoke(FirstRunSetup(context))
    }

    /**
     * The defect. The current runtime is absent, so the method wants to extract
     * it; there is no room, so it cannot. Reclaiming the superseded tree is both
     * the only thing it can still do and the thing that makes the extraction
     * possible next time.
     */
    @Test
    fun `reclaims a superseded Python when there is no room to extract`() {
        assertTrue(staleRuntime.exists() && stalePayload.exists(), "the fixture did not stage a stale tree")
        assertFalse(File(libDir, shipped).exists(), "the fixture must not stage the current runtime")

        reconcile(contextWith(freeBytes = 1L))

        assertFalse(
            staleRuntime.exists(),
            "the superseded runtime survived: the cleanup sits behind the storage check " +
                "whose failure it would relieve, so the space is never given back",
        )
        assertFalse(File(libDir, "python3.12").exists(), "the superseded stdlib survived")
        // Proves the low-storage branch is the one that ran. Without this the
        // test would also pass on a build that quietly found room and extracted,
        // which is a different code path and not the one under test.
        verify {
            Logger.w(any(), match { it.startsWith("Not extracting Python") }, any())
        }
    }

    /**
     * The path that already worked, kept working. Reclaiming has always run when
     * the current runtime is in place, and reordering must not have made it
     * conditional on anything new.
     */
    @Test
    fun `still reclaims when the current runtime is already installed`() {
        File(libDir, shipped).writeText("the runtime this build ships")
        File(libDir, "python3.13").mkdirs()

        reconcile(contextWith(freeBytes = 1L))

        assertFalse(staleRuntime.exists(), "the superseded runtime survived")
        assertFalse(File(libDir, "python3.12").exists(), "the superseded stdlib survived")
        assertTrue(File(libDir, shipped).exists(), "the current runtime was deleted")
        assertTrue(File(libDir, "python3.13").exists(), "the current stdlib was deleted")
    }

    @Test
    fun `prunes superseded bundled pip dist-info from the current site-packages`() {
        File(libDir, shipped).writeText("the runtime this build ships")
        val sitePackages = File(libDir, "python3.13/site-packages").apply { mkdirs() }
        val oldDist = File(sitePackages, "pip-26.2.1.dist-info").apply {
            mkdirs()
            File(this, "METADATA").writeText("Version: 26.2.1\n")
        }
        val symlinkTarget = File(filesDir, "outside-pip-target").apply {
            mkdirs()
            File(this, "keep.txt").writeText("do not delete through symlink")
        }
        val symlinkedStaleDist = File(sitePackages, "pip-25.0.1.dist-info")
        java.nio.file.Files.createSymbolicLink(symlinkedStaleDist.toPath(), symlinkTarget.toPath())
        val newDist = File(sitePackages, "pip-26.2.2.dist-info").apply {
            mkdirs()
            File(this, "METADATA").writeText("Version: 26.2.2\n")
        }
        val otherDist = File(sitePackages, "pip_tools-7.4.1.dist-info").apply { mkdirs() }
        val userPkg = File(sitePackages, "requests-2.32.3.dist-info").apply { mkdirs() }
        every { assets.list("usr/lib/python3.13/site-packages") } returns
            arrayOf("pip", "pip-26.2.2.dist-info")

        FirstRunSetup(contextWith(freeBytes = 100_000_000L), 0L).pruneSupersededBundledPipDistInfoLocked()

        assertFalse(oldDist.exists(), "superseded pip-26.2.1.dist-info survived in site-packages")
        assertFalse(java.nio.file.Files.exists(symlinkedStaleDist.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS), "symlinked stale dist-info survived")
        assertTrue(File(symlinkTarget, "keep.txt").isFile, "deleting symlinked dist-info followed the link into its target")
        assertTrue(newDist.exists(), "current pip-26.2.2.dist-info was deleted")
        assertTrue(otherDist.exists(), "unrelated pip_tools dist-info was deleted")
        assertTrue(userPkg.exists(), "user-installed package dist-info was deleted")

        val source = File("src/main/kotlin/com/jayvirbhai/pocode/setup/FirstRunSetup.kt").readText()
        val setupBody = com.jayvirbhai.pocode.SourceScan.withoutComments(
            com.jayvirbhai.pocode.SourceScan.body(source, "private suspend fun runSetupLocked("),
        )
        val incompleteIdx = setupBody.indexOf("if (incomplete.isNotEmpty())")
        val pruneIdx = setupBody.indexOf("pruneSupersededBundledPipDistInfoLocked()")
        val flushIdx = setupBody.indexOf("flushWritesToMedia()")
        assertTrue(
            incompleteIdx in 0 until pruneIdx && pruneIdx < flushIdx,
            "pruneSupersededBundledPipDistInfoLocked() must run in runSetupLocked after the incomplete check and before flushWritesToMedia()",
        )
    }

    /**
     * An APK that carries no Python at all is a legitimate build shape, and it
     * must not be read as "everything installed is stale". Reordering the
     * cleanup ahead of the extraction moves it closer to this early return, so
     * the guard is worth pinning.
     */
    @Test
    fun `deletes nothing when the APK carries no Python`() {
        every { assets.list("usr/lib") } returns emptyArray()

        reconcile(contextWith(freeBytes = 1L))

        assertTrue(staleRuntime.exists(), "an APK with no Python was read as every version being stale")
        assertTrue(stalePayload.exists(), "an APK with no Python was read as every version being stale")
    }

    @Test
    fun `a failed stdlib copy keeps Python repair pending`() {
        every { assets.list(any()) } returns emptyArray()
        every { assets.open(any()) } throws java.io.IOException("absent")
        every { assets.list("usr/lib") } returns arrayOf(shipped, "python3.13")
        every { assets.list("usr/lib/python3.13") } returns arrayOf("encodings")
        every { assets.list("usr/lib/python3.13/encodings") } returns arrayOf("__init__.py")
        every { assets.open("usr/lib/python3.13/encodings/__init__.py") } answers {
            java.io.ByteArrayInputStream("# encodings".toByteArray())
        }
        every { assets.open("usr/lib/$shipped") } answers {
            java.io.ByteArrayInputStream("runtime".toByteArray())
        }
        val leaf = File(libDir, "python3.13/encodings/__init__.py")
        val blocker = blockAtomicWritesTo(leaf)
        val setup = FirstRunSetup(contextWith(512L * 1_048_576))

        kotlinx.coroutines.runBlocking { setup.reconcilePythonRuntime() }

        assertFalse(File(libDir, shipped).exists(), "the runtime was published before its stdlib")
        assertTrue(setup.pythonRuntimeNeedsWork(), "the failed stdlib no longer has a retry trigger")
        blocker.close()
        kotlinx.coroutines.runBlocking { setup.reconcilePythonRuntime() }
        org.junit.jupiter.api.Assertions.assertEquals("# encodings", leaf.readText())
        assertTrue(File(libDir, shipped).isFile)
        assertFalse(setup.pythonRuntimeNeedsWork())
    }

    /**
     * The sweep by the first write into a directory comes after the check of room, so the temporary
     * file of a copy that was killed counted against the 64 MiB this check asks for, and a device
     * with the room once it was gone kept Python unavailable.
     */
    @Test
    fun `a temporary file a killed copy left is removed before the room is measured`() {
        every { assets.list(any()) } returns emptyArray()
        every { assets.open(any()) } throws java.io.IOException("absent")
        every { assets.list("usr/lib") } returns arrayOf(shipped, "python3.13")
        every { assets.list("usr/lib/python3.13") } returns arrayOf("encodings")
        every { assets.list("usr/lib/python3.13/encodings") } returns arrayOf("__init__.py")
        every { assets.open("usr/lib/python3.13/encodings/__init__.py") } answers {
            java.io.ByteArrayInputStream("# encodings".toByteArray())
        }
        every { assets.open("usr/lib/$shipped") } answers {
            java.io.ByteArrayInputStream("runtime".toByteArray())
        }
        val stray = File(libDir, "python3.13/encodings/.vscodroid-1f-0e9d7c61-3b52-4a0f-8f4e-6c1d9b7a5e32.tmp~")
            .apply { parentFile.mkdirs(); writeText("half of a file") }
        val context = mockk<Context>(relaxed = true).also {
            every { it.filesDir } returns StrayHoldingDir(filesDir.path, stray, free = 64L * 1_048_576L)
            every { it.assets } returns assets
        }
        val setup = FirstRunSetup(context)

        kotlinx.coroutines.runBlocking { setup.reconcilePythonRuntime() }

        assertFalse(stray.exists(), "the temporary file of the killed copy was left")
        assertTrue(File(libDir, shipped).isFile, "Python was not extracted although there was room once the file was gone")
        verify(exactly = 0) { Logger.w(any(), match { it.startsWith("Not extracting Python") }, any()) }
    }

    /** The extraction does not write behind a link, and the sweep that serves its check does not go there either. */
    @Test
    fun `a tree behind a link above usr is not swept`() {
        val strayName = ".vscodroid-1f-0e9d7c61-3b52-4a0f-8f4e-6c1d9b7a5e32.tmp~"
        File(libDir, strayName).writeText("half of a runtime")
        assertTrue(File(filesDir, "usr").renameTo(File(filesDir, "elsewhere")))
        Files.createSymbolicLink(File(filesDir, "usr").toPath(), File(filesDir, "elsewhere").toPath())
        val behind = File(filesDir, "elsewhere/lib/$strayName")
        val context = mockk<Context>(relaxed = true).also {
            every { it.filesDir } returns StrayHoldingDir(filesDir.path, behind, free = 64L * 1_048_576L)
            every { it.assets } returns assets
        }

        reconcile(context)

        assertTrue(behind.exists(), "the sweep followed a link above usr")
        verify { Logger.w(any(), match { it.startsWith("Not extracting Python") }, any()) }
    }

    @Test
    fun `an unavailable stdlib root keeps runtime repair pending until a complete retry`() {
        every { assets.list(any()) } returns emptyArray()
        every { assets.open(any()) } throws java.io.IOException("absent")
        every { assets.list("usr/lib") } returns arrayOf(shipped, "python3.13")
        every { assets.open("usr/lib/python3.13") } throws java.io.IOException("stdlib root unavailable")
        every { assets.open("usr/lib/$shipped") } answers {
            java.io.ByteArrayInputStream("runtime".toByteArray())
        }
        val setup = FirstRunSetup(contextWith(512L * 1_048_576))
        kotlinx.coroutines.runBlocking { setup.reconcilePythonRuntime() }
        assertFalse(File(libDir, shipped).exists(), "runtime accepted an unavailable stdlib root")
        assertTrue(setup.pythonRuntimeNeedsWork())

        every { assets.list("usr/lib/python3.13") } returns arrayOf("encodings")
        every { assets.list("usr/lib/python3.13/encodings") } returns arrayOf("__init__.py")
        every { assets.open("usr/lib/python3.13/encodings/__init__.py") } answers {
            java.io.ByteArrayInputStream("# encodings".toByteArray())
        }
        kotlinx.coroutines.runBlocking { setup.reconcilePythonRuntime() }
        assertTrue(File(libDir, "python3.13/encodings/__init__.py").isFile)
        assertTrue(File(libDir, shipped).isFile)
        assertFalse(setup.pythonRuntimeNeedsWork())
    }

}
