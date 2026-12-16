package com.vscodroid.setup

import android.content.Context
import android.content.SharedPreferences
import android.content.res.AssetManager
import com.vscodroid.util.Logger
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files
import java.nio.file.Path

/**
 * The reclaim of the pre-pivot trees has to happen before the storage check, not
 * behind it.
 *
 * An upgrade across the pivot carries two trees this version never reads again:
 * the pre-built VS Code Server under `server/vscode-reh`, and the standalone web
 * client under `server/vscode-web`. Together they are hundreds of MB, and
 * removing them is the one thing setup can do to make room for itself.
 *
 * Behind the pre-flight it was gated by the shortfall it cures. A device with
 * less free space than the asset total returned LOW_STORAGE before the deletion
 * was reached, the trees stayed where they were, and the Retry button measured
 * the same shortfall and made the same decision, for ever, on precisely the
 * installs that had something to reclaim.
 *
 * Free space is stubbed rather than arranged. The pre-flight compares
 * `filesDir.usableSpace` against the asset total baked in at build time, and
 * both sides of that comparison are properties of the machine running the test:
 * a runner with no asset tree needs almost nothing, a developer's checkout needs
 * most of a gigabyte. Overriding the one method decides the branch outright.
 */
class PreExtractionReclaimTest {

    @TempDir
    lateinit var tmp: File

    @TempDir
    lateinit var cacheDir: File

    private lateinit var assets: AssetManager

    /**
     * A `filesDir` that reports no room.
     *
     * A subclass rather than a mock: `File(parent, child)` reads the parent's own
     * path field, which the superclass constructor fills in, so every path
     * derived from this one is the real temporary directory. Only the answer to
     * "how much room is there" changes.
     */
    private class NoRoomDir(real: File) : File(real.absolutePath) {
        override fun getUsableSpace(): Long = 1L
    }

    @BeforeEach
    fun setUp() {
        mockkObject(Logger)
        every { Logger.d(any(), any()) } just Runs
        every { Logger.i(any(), any()) } just Runs
        every { Logger.w(any(), any(), any()) } just Runs
        every { Logger.e(any(), any(), any()) } just Runs

        // An APK with nothing in it. Extraction is never reached in these runs,
        // and if a change ever lets it be reached, an empty APK keeps the run
        // short rather than silently writing 900 MB into a temporary directory.
        assets = mockk()
        every { assets.list(any()) } returns emptyArray()
        every { assets.open(any()) } throws java.io.IOException("absent")
    }

    @AfterEach
    fun tearDown() = unmockkObject(Logger)

    private fun context(previousVersionCode: Int): Context {
        val prefs = mockk<SharedPreferences>(relaxed = true)
        every { prefs.edit() } returns mockk(relaxed = true)
        every { prefs.getString(any(), any()) } returns null
        every { prefs.getInt(any(), any()) } returns previousVersionCode

        val context = mockk<Context>(relaxed = true)
        every { context.filesDir } returns NoRoomDir(tmp)
        every { context.cacheDir } returns cacheDir
        every { context.assets } returns assets
        every { context.getSharedPreferences(any(), any()) } returns prefs
        every { context.getExternalFilesDir(null) } returns File(tmp, "external")
        return context
    }

    /** The two trees a pre-pivot install carries, each with something in it. */
    private fun stalePivotTrees(): Pair<File, File> {
        val server = File(tmp, "server/vscode-reh")
        val web = File(tmp, "server/vscode-web")
        for (dir in listOf(server, web)) {
            assertTrue(File(dir, "out").mkdirs(), "could not stage $dir")
            File(dir, "out/server-main.js").writeText("// the tree this version replaces")
        }
        return server to web
    }

    /**
     * The whole point. Setup still refuses, one deletion does not conjure a
     * gigabyte, but it refuses having freed what it could, so the next attempt
     * measures a different device.
     */
    @Test
    fun `an upgrade short of space still reclaims the trees it no longer reads`() {
        val (server, web) = stalePivotTrees()

        val result = runBlocking { FirstRunSetup(context(previousVersionCode = 10)).runSetup() }

        assertEquals(FirstRunSetup.SetupResult.LOW_STORAGE, result)
        assertFalse(
            server.exists(),
            "the previous server tree survived a low-storage refusal, so Retry measures the " +
                "same shortfall for ever with hundreds of MB sitting there unreachable",
        )
        assertFalse(web.exists(), "the orphaned web client tree survived a low-storage refusal")
    }

    /**
     * The control, and it is what makes the test above mean anything: the same
     * run, the same shortfall, the same trees, and an upgrade from a version that
     * postdates the pivot leaves them alone. Without this, a `deleteRecursively`
     * anywhere in the low-storage path would satisfy the assertion above.
     */
    @Test
    fun `an upgrade from a post-pivot version reclaims nothing`() {
        val (server, web) = stalePivotTrees()

        val result = runBlocking { FirstRunSetup(context(previousVersionCode = 11)).runSetup() }

        assertEquals(FirstRunSetup.SetupResult.LOW_STORAGE, result)
        assertTrue(server.exists(), "a post-pivot upgrade deleted the server tree it still uses")
        assertTrue(web.exists(), "a post-pivot upgrade deleted a tree the migration does not own")
    }

    /**
     * An upgrade that postdates the pivot still sheds the server packages the new
     * tree does not ship, and does it ahead of the pre-flight, which then measures
     * that room as free instead of crediting it as tree already unpacked. The
     * orphan here stands for the agent host's Copilot CLI a 1.4.0 install carries.
     *
     * NEGATIVE CONTROL: move the `pruneUnshippedServerEntries` call for
     * `node_modules/@github` out of `runPreExtractionMigrations`, or drop it; the
     * low-storage refusal then returns first and this reddens.
     */
    @Test
    fun `an upgrade short of space still sheds the packages the tree no longer ships`() {
        val gh = File(tmp, "server/vscode-reh/node_modules/@github")
        assertTrue(File(gh, "copilot-linux-arm64").mkdirs())
        File(gh, "copilot-linux-arm64/index.js").writeText("// the old runtime")
        assertTrue(File(gh, "copilot-sdk").mkdirs())
        every { assets.list("vscode-reh/node_modules/@github") } returns arrayOf("copilot-sdk")

        val result = runBlocking { FirstRunSetup(context(previousVersionCode = 11)).runSetup() }

        assertEquals(FirstRunSetup.SetupResult.LOW_STORAGE, result)
        assertFalse(
            File(gh, "copilot-linux-arm64").exists(),
            "the old runtime survived a low-storage refusal, so the pre-flight kept crediting it",
        )
        assertTrue(File(gh, "copilot-sdk").isDirectory, "a package the new tree ships was removed")
    }

    /**
     * An update across an ICU major still sheds the libraries it replaced, and does it
     * ahead of the pre-flight, which then measures that room as free instead of crediting
     * it as tree already unpacked. Nothing loads them: the Node runtime in the new APK asks
     * for the major the APK carries.
     *
     * NEGATIVE CONTROL: drop the `pruneSupersededIcu` call from `runSetupLocked`, or move it
     * behind the pre-flight; the low-storage refusal then returns first and this reddens.
     */
    @Test
    fun `an upgrade short of space still removes the ICU libraries it replaced`() {
        val lib = File(tmp, "usr/lib")
        assertTrue(lib.mkdirs())
        for (name in listOf("libicudata.so.78", "libicui18n.so.78", "libicuuc.so.78", "libz.so.1")) {
            File(lib, name).writeText("elf")
        }
        every { assets.list("usr/lib") } returns
            arrayOf("libicudata.so.79", "libicui18n.so.79", "libicuuc.so.79", "libz.so.1")

        val result = runBlocking { FirstRunSetup(context(previousVersionCode = 11)).runSetup() }

        assertEquals(FirstRunSetup.SetupResult.LOW_STORAGE, result)
        assertEquals(
            listOf("libz.so.1"), lib.list()!!.sorted(),
            "the replaced ICU libraries survived a low-storage refusal, so the pre-flight kept counting 38 MB it could have had",
        )
    }

    /**
     * A context whose SharedPreferences remember what was written to them.
     *
     * The relaxed mock above answers every read with a default and drops every
     * write, which is exactly what a run-once record cannot be tested against:
     * the second run would read the same false whatever the first one did.
     */
    private fun rememberingContext(previousVersionCode: Int): Context {
        val stored = mutableMapOf<String, Boolean>()
        val editor = mockk<SharedPreferences.Editor>(relaxed = true)
        every { editor.putBoolean(any(), any()) } answers {
            stored[firstArg()] = secondArg()
            editor
        }

        val prefs = mockk<SharedPreferences>(relaxed = true)
        every { prefs.edit() } returns editor
        every { prefs.getString(any(), any()) } returns null
        every { prefs.getInt(any(), any()) } returns previousVersionCode
        every { prefs.getBoolean(any(), any()) } answers { stored[firstArg()] ?: secondArg() }

        val context = mockk<Context>(relaxed = true)
        every { context.filesDir } returns NoRoomDir(tmp)
        every { context.cacheDir } returns cacheDir
        every { context.assets } returns assets
        every { context.getSharedPreferences(any(), any()) } returns prefs
        every { context.getExternalFilesDir(null) } returns File(tmp, "external")
        return context
    }

    /**
     * The reclaim runs once per device, so a retry keeps what the last attempt
     * wrote.
     *
     * `previousVersionCode` is written by `markSetupComplete`, the last statement
     * of a successful run, so every failed attempt and every Retry still reads
     * the pre-upgrade code. Deciding from that alone, this deleted
     * `server/vscode-reh` again on each attempt, and by then that path holds the
     * partly written NEW tree: the gate measured a freshly emptied device,
     * passed, and the unpack failed in the same place for ever, with no figure
     * the user could act on. Which is the one thing the abort in `runSetupLocked`
     * says cannot happen.
     */
    @Test
    fun `the pivot reclaim runs once, so a retry keeps the tree it has written`() {
        val (server, _) = stalePivotTrees()
        val context = rememberingContext(previousVersionCode = 10)

        assertEquals(FirstRunSetup.SetupResult.LOW_STORAGE, runBlocking { FirstRunSetup(context).runSetup() })
        assertFalse(server.exists(), "the first attempt must still reclaim the pre-pivot tree")

        // What a partly finished attempt leaves at the same path. Nothing about
        // it says which release wrote it, which is why the record and not the
        // directory has to answer.
        assertTrue(File(server, "out").mkdirs())
        File(server, "out/server-main.js").writeText("what this attempt got through")

        assertEquals(FirstRunSetup.SetupResult.LOW_STORAGE, runBlocking { FirstRunSetup(context).runSetup() })
        assertTrue(
            server.exists(),
            "the retry threw away everything the previous attempt wrote, so the gate " +
                "measures an emptied device, passes, and the unpack fails in the same " +
                "place with nothing the user can act on",
        )
    }

    /**
     * A fresh install has no previous versionCode, so there is no migration to
     * run and nothing to reclaim. Stated because the branch is decided by
     * `previousVersionCode > 0` and `0 < PIVOT_VERSION_CODE` is true, reading
     * the second test alone, a fresh install looks like it should qualify.
     */
    @Test
    fun `an upgrade short of space reclaims old bundled copilot before preflight while keeping an installed pack link`() {
        val extensions = File(tmp, "server/vscode-reh/extensions")
        assertTrue(File(extensions, "copilot/node_modules").mkdirs())
        File(extensions, "copilot/package.json").writeText("{}")
        assertTrue(File(extensions, "git").mkdirs())
        every { assets.list("vscode-reh/extensions") } returns arrayOf("git")

        val result = runBlocking { FirstRunSetup(context(previousVersionCode = 11)).runSetup() }

        assertEquals(FirstRunSetup.SetupResult.LOW_STORAGE, result)
        assertFalse(
            File(extensions, "copilot").exists(),
            "old bundled extensions/copilot survived a low-storage refusal ahead of preflight",
        )
        assertTrue(File(extensions, "git").isDirectory, "a shipped built-in extension was removed")

        val packDir = File(tmp, "usr/libexec/copilot").apply { mkdirs() }
        File(packDir, "package.json").writeText("""{"name":"copilot-chat","version":"0.69.0"}""")
        val link = File(extensions, "copilot").toPath()
        Files.createSymbolicLink(link, Path.of(ToolchainDerivedFiles.COPILOT_EXTENSION_LINK_TARGET))

        val second = runBlocking { FirstRunSetup(context(previousVersionCode = 11)).runSetup() }
        assertEquals(FirstRunSetup.SetupResult.LOW_STORAGE, second)
        assertTrue(Files.isSymbolicLink(link), "pre-extraction prune removed an installed toolchain_copilot symlink")
    }

    @Test
    fun `an upgrade short of space reclaims dropped top-level scopes and microsoft packages ahead of preflight`() {
        val nodeModules = File(tmp, "server/vscode-reh/node_modules")
        assertTrue(File(nodeModules, "@github/copilot-sdk").mkdirs())
        assertTrue(File(nodeModules, "@microsoft/mxc-sdk").mkdirs())
        assertTrue(File(nodeModules, "@microsoft/copilot-sdk").mkdirs())
        every { assets.list("vscode-reh/node_modules") } returns arrayOf("@microsoft")
        every { assets.list("vscode-reh/node_modules/@microsoft") } returns arrayOf("copilot-sdk")

        val result = runBlocking { FirstRunSetup(context(previousVersionCode = 11)).runSetup() }

        assertEquals(FirstRunSetup.SetupResult.LOW_STORAGE, result)
        assertFalse(File(nodeModules, "@github").exists(), "dropped @github scope survived low-storage refusal")
        assertFalse(File(nodeModules, "@microsoft/mxc-sdk").exists(), "dropped mxc-sdk survived low-storage refusal")
        assertTrue(File(nodeModules, "@microsoft/copilot-sdk").isDirectory, "shipped @microsoft/copilot-sdk was removed")
    }

    @Test
    fun `a fresh install reclaims nothing`() {
        val (server, web) = stalePivotTrees()

        val result = runBlocking { FirstRunSetup(context(previousVersionCode = 0)).runSetup() }

        assertEquals(FirstRunSetup.SetupResult.LOW_STORAGE, result)
        assertTrue(server.exists(), "a fresh install deleted a tree no migration was asked for")
        assertTrue(web.exists(), "a fresh install deleted a tree no migration was asked for")
    }

    @Test
    fun `an interrupted fresh install updated across releases still reclaims dropped copilot and packages before preflight`() {
        val extensions = File(tmp, "server/vscode-reh/extensions")
        assertTrue(File(extensions, "copilot/node_modules").mkdirs())
        File(extensions, "copilot/package.json").writeText("{}")
        assertTrue(File(extensions, "git").mkdirs())
        val nodeModules = File(tmp, "server/vscode-reh/node_modules")
        assertTrue(File(nodeModules, "@github/copilot-sdk").mkdirs())
        assertTrue(File(nodeModules, "@microsoft/copilot-sdk").mkdirs())

        every { assets.list("vscode-reh/extensions") } returns arrayOf("git")
        every { assets.list("vscode-reh/node_modules") } returns arrayOf("@microsoft")

        val result = runBlocking { FirstRunSetup(context(previousVersionCode = 0)).runSetup() }

        assertEquals(FirstRunSetup.SetupResult.LOW_STORAGE, result)
        assertFalse(
            File(extensions, "copilot").exists(),
            "old bundled copilot from an interrupted prior install survived pre-flight",
        )
        assertFalse(
            File(nodeModules, "@github").exists(),
            "dropped @github scope from an interrupted prior install survived pre-flight",
        )
        assertTrue(File(extensions, "git").isDirectory, "a shipped built-in extension was removed")
        assertTrue(File(nodeModules, "@microsoft/copilot-sdk").isDirectory, "a shipped package was removed")
    }
}
