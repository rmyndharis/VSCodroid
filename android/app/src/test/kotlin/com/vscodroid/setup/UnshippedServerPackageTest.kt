package com.vscodroid.setup

import android.content.Context
import android.content.res.AssetManager
import com.vscodroid.util.Logger
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

/**
 * That an upgrade removes the server's `node_modules/@github` packages the new
 * tree no longer ships, and nothing it cannot account for.
 *
 * Up to Code - OSS 1.138 the tree carried the agent host's Copilot CLI there,
 * `copilot` and `copilot-linux-arm64`, and earlier releases built a
 * `copilot-android-arm64` alias over it at runtime. From 1.139 none of the three
 * is shipped or loaded, and extraction merges without deleting, so an upgraded
 * device kept all of it. `copilot-sdk` is still shipped and has to stay.
 *
 * The same holds for `@microsoft/mxc-sdk/bin`, which the server build prunes
 * and older trees left on the device.
 */
class UnshippedServerPackageTest {

    @TempDir
    lateinit var filesDir: File

    @TempDir
    lateinit var outside: File

    private lateinit var context: Context
    private lateinit var assets: AssetManager

    private val gh by lazy { File(filesDir, "server/vscode-reh/node_modules/@github") }
    private val extensionGh by lazy {
        File(filesDir, "server/vscode-reh/extensions/copilot/node_modules/@github")
    }

    @BeforeEach
    fun setUp() {
        mockkObject(Logger)
        every { Logger.i(any(), any()) } just Runs
        assets = mockk()
        // A listing a case does not name reads as empty, which the prune takes
        // as nothing to remove; each case stubs the directory it is about.
        every { assets.list(any()) } returns emptyArray()
        context = mockk(relaxed = true)
        every { context.filesDir } returns filesDir
        every { context.assets } returns assets

        // What a device upgrading from 1.4.0 carries.
        File(gh, "copilot").mkdirs()
        File(gh, "copilot/package.json").writeText("{}")
        File(gh, "copilot-linux-arm64").mkdirs()
        File(gh, "copilot-linux-arm64/index.js").writeText("// the cli")
        File(gh, "copilot-sdk/dist").mkdirs()
        File(gh, "copilot-sdk/package.json").writeText("{}")
        File(gh, "copilot-android-arm64").mkdirs()
        File(gh, "copilot-android-arm64/package.json").writeText("{}")
        Files.createSymbolicLink(
            File(gh, "copilot-android-arm64/index.js").toPath(),
            Path.of("../copilot-linux-arm64/index.js"),
        )

        // The Copilot extension's own packages, which this prune must never reach.
        File(extensionGh, "copilot/sdk").mkdirs()
        File(extensionGh, "copilot/sdk/index.js").writeText("// the sdk")
        File(extensionGh, "copilot-android-arm64").mkdirs()
        File(extensionGh, "copilot-android-arm64/package.json").writeText("{}")
    }

    @AfterEach
    fun tearDown() = unmockkObject(Logger)

    private fun prune() {
        FirstRunSetup::class.java
            .getDeclaredMethod("pruneUnshippedServerEntries", String::class.java)
            .apply { isAccessible = true }
            .invoke(FirstRunSetup(context), "vscode-reh/node_modules/@github")
    }

    private fun shipping(vararg names: String) {
        every { assets.list("vscode-reh/node_modules/@github") } returns arrayOf(*names)
    }

    /**
     * NEGATIVE CONTROL: drop the `pruneUnshippedServerEntries` call for
     * `node_modules/@github` from `runPreExtractionMigrations`; the run-level case
     * in [PreExtractionReclaimTest] reddens. This one reddens if the filter is
     * turned into "remove everything".
     */
    @Test
    fun `packages the tree no longer ships are removed and the shipped one stays`() {
        shipping("copilot-sdk")

        prune()

        assertEquals(
            listOf("copilot-sdk"), gh.list()!!.sorted(),
            "the prune did not leave exactly the package the tree ships",
        )
        assertTrue(
            File(gh, "copilot-sdk/package.json").isFile,
            "the SDK the new tree ships was removed along with the orphans",
        )
    }

    /**
     * An entry that is itself a link is unlinked, and what it points at is left.
     *
     * NEGATIVE CONTROL: replace `StorageManager.deleteRecursive` with
     * `File.deleteRecursively` in `pruneUnshippedServerEntries`. It follows the
     * link, empties the directory behind it, and this reddens.
     */
    @Test
    fun `an alias is removed as a link, never followed`() {
        val target = File(outside, "somewhere-else")
        assertTrue(target.mkdirs())
        File(target, "keep.txt").writeText("not the app's")
        val link = File(gh, "copilot-linux-x64")
        assumeTrue(
            runCatching { Files.createSymbolicLink(link.toPath(), target.toPath()) }.isSuccess,
            "this filesystem does not allow creating symlinks",
        )
        shipping("copilot-sdk")

        prune()

        assertFalse(Files.exists(link.toPath(), LinkOption.NOFOLLOW_LINKS), "the link survived")
        assertFalse(
            Files.exists(File(gh, "copilot-android-arm64").toPath(), LinkOption.NOFOLLOW_LINKS),
            "the alias directory built over the old runtime survived",
        )
        assertEquals(
            "not the app's", File(target, "keep.txt").readText(),
            "removing a link emptied the directory it points at",
        )
    }

    /**
     * NEGATIVE CONTROL: narrow the `isNullOrEmpty` guard to a null check. An
     * empty listing then reads as a build that ships nothing, everything goes,
     * and this reddens.
     */
    @Test
    fun `a listing that cannot be read or is empty removes nothing`() {
        every { assets.list("vscode-reh/node_modules/@github") } throws IOException("assets unavailable")
        prune()
        assertTrue(
            File(gh, "copilot-linux-arm64").isDirectory,
            "an unreadable listing was read as an empty build",
        )

        every { assets.list("vscode-reh/node_modules/@github") } returns emptyArray()
        prune()
        assertTrue(File(gh, "copilot-sdk").isDirectory, "an empty listing removed every package")

        every { assets.list("vscode-reh/node_modules/@github") } returns null
        prune()
        assertTrue(File(gh, "copilot").isDirectory, "a null listing removed every package")
    }

    /**
     * Driven through the migration an upgrade runs, not the helper alone, so it
     * is the call that is under test.
     *
     * NEGATIVE CONTROL: drop the `pruneUnshippedServerEntries` call for
     * `@microsoft/mxc-sdk` from `runPreExtractionMigrations`; `bin` survives and
     * this reddens.
     */
    @Test
    fun `an upgrade removes the mxc-sdk helpers and keeps the package`() {
        val mxc = File(filesDir, "server/vscode-reh/node_modules/@microsoft/mxc-sdk")
        File(mxc, "bin/arm64").mkdirs()
        File(mxc, "bin/arm64/wxc-exec.exe").writeText("MZ")
        File(mxc, "dist").mkdirs()
        File(mxc, "dist/index.js").writeText("// the sdk")
        File(mxc, "package.json").writeText("{}")
        shipping("copilot-sdk")
        every { assets.list("vscode-reh/node_modules/@microsoft/mxc-sdk") } returns
            arrayOf("LICENSE.md", "dist", "package.json")

        // At the pivot's version code, so the pivot reclaim is skipped and only
        // the prunes run.
        FirstRunSetup::class.java
            .getDeclaredMethod("runPreExtractionMigrations", Int::class.javaPrimitiveType)
            .apply { isAccessible = true }
            .invoke(FirstRunSetup(context), 11)

        assertEquals(
            listOf("dist", "package.json"), mxc.list()!!.sorted(),
            "the upgrade did not leave exactly what the new tree ships of mxc-sdk",
        )
    }

    /**
     * NEGATIVE CONTROL: drop the `pruneUnshippedServerEntries` call for
     * `@vscode/sandbox-runtime/vendor`; `seccomp` survives and this reddens.
     */
    @Test
    fun `an upgrade removes the x86-64 seccomp helper and keeps its source`() {
        val vendor = File(filesDir, "server/vscode-reh/node_modules/@vscode/sandbox-runtime/vendor")
        File(vendor, "seccomp/x64").mkdirs()
        File(vendor, "seccomp/x64/apply-seccomp").writeText("\u007fELF")
        File(vendor, "seccomp-src").mkdirs()
        File(vendor, "seccomp-src/apply-seccomp.c").writeText("// the source")
        shipping("copilot-sdk")
        every { assets.list("vscode-reh/node_modules/@vscode/sandbox-runtime/vendor") } returns
            arrayOf("seccomp-src")

        FirstRunSetup::class.java
            .getDeclaredMethod("runPreExtractionMigrations", Int::class.javaPrimitiveType)
            .apply { isAccessible = true }
            .invoke(FirstRunSetup(context), 11)

        assertEquals(
            listOf("seccomp-src"), vendor.list()!!.sorted(),
            "the upgrade did not leave exactly what the new tree ships of sandbox-runtime's vendor",
        )
    }

    @Test
    fun `an upgrade removes dropped top-level scopes and microsoft packages`() {
        val ms = File(filesDir, "server/vscode-reh/node_modules/@microsoft")
        File(ms, "mxc-sdk/dist").mkdirs()
        File(ms, "mxc-sdk/package.json").writeText("{}")
        File(ms, "copilot-sdk/dist").mkdirs()
        File(ms, "copilot-sdk/package.json").writeText("{}")
        File(filesDir, "server/vscode-reh/node_modules/web-tree-sitter").mkdirs()

        // Code - OSS 1.150.0 no longer ships @github or @microsoft/mxc-sdk at all.
        every { assets.list("vscode-reh/node_modules") } returns arrayOf("@microsoft", "@vscode", "node-pty")
        every { assets.list("vscode-reh/node_modules/@microsoft") } returns arrayOf("copilot-sdk")

        FirstRunSetup::class.java
            .getDeclaredMethod("runPreExtractionMigrations", Int::class.javaPrimitiveType)
            .apply { isAccessible = true }
            .invoke(FirstRunSetup(context), 11)

        assertFalse(gh.exists(), "dropped @github scope survived when node_modules/@github disappeared")
        assertFalse(
            File(filesDir, "server/vscode-reh/node_modules/web-tree-sitter").exists(),
            "dropped top-level server package survived upgrade",
        )
        assertEquals(
            listOf("copilot-sdk"), ms.list()!!.sorted(),
            "dropped @microsoft/mxc-sdk survived when its asset dir disappeared",
        )
        assertTrue(File(extensionGh, "copilot/sdk/index.js").isFile, "extension packages were touched")
    }

    @Test
    fun `the Copilot extension's own packages are untouched`() {
        shipping("copilot-sdk")

        prune()

        assertTrue(File(extensionGh, "copilot/sdk/index.js").isFile, "the extension's SDK was removed")
        assertTrue(
            File(extensionGh, "copilot-android-arm64/package.json").isFile,
            "the extension's alias was removed",
        )
    }

    @Test
    fun `an upgrade prunes reorganized extension webview outputs, katex files, and sandbox-runtime modules`() {
        val mermaid = File(filesDir, "server/vscode-reh/extensions/mermaid-markdown-features")
        File(mermaid, "notebook-out").mkdirs()
        File(mermaid, "notebook-out/index.js").writeText("// old")
        File(mermaid, "markdown-preview-out").mkdirs()
        File(mermaid, "chat-webview-out").mkdirs()
        File(mermaid, "webview-out").mkdirs()
        File(mermaid, "webview-out/index.js").writeText("// new")

        val mdOut = File(filesDir, "server/vscode-reh/extensions/markdown-language-features/markdown-editor-out")
        mdOut.mkdirs()
        File(mdOut, "chunk-old123.js").writeText("// old chunk")
        File(mdOut, "chunk-new456.js").writeText("// new chunk")

        val katex = File(filesDir, "server/vscode-reh/node_modules/katex")
        File(katex, "src").mkdirs()
        File(katex, "contrib").mkdirs()
        File(katex, "katex.js").writeText("// old root file")
        File(katex, "cli.js").writeText("// kept root file")
        File(katex, "src/old.js").writeText("// dropped src")
        File(katex, "src/fontMetricsData.js").writeText("// kept src")
        File(katex, "contrib/old-ext").mkdirs()
        File(katex, "contrib/auto-render").mkdirs()

        val sandboxMods = File(filesDir, "server/vscode-reh/node_modules/@vscode/sandbox-runtime/node_modules")
        File(sandboxMods, "commander").mkdirs()
        File(sandboxMods, "zod").mkdirs()

        every { assets.list("vscode-reh/extensions/mermaid-markdown-features") } returns arrayOf("webview-out", "package.json")
        every { assets.list("vscode-reh/extensions/markdown-language-features/markdown-editor-out") } returns arrayOf("chunk-new456.js")
        every { assets.list("vscode-reh/node_modules/katex") } returns arrayOf("cli.js", "src", "contrib")
        every { assets.list("vscode-reh/node_modules/katex/src") } returns arrayOf("fontMetricsData.js")
        every { assets.list("vscode-reh/node_modules/katex/contrib") } returns arrayOf("auto-render")
        every { assets.list("vscode-reh/node_modules/@vscode/sandbox-runtime/node_modules") } returns arrayOf("zod")

        FirstRunSetup::class.java
            .getDeclaredMethod("runPreExtractionMigrations", Int::class.javaPrimitiveType)
            .apply { isAccessible = true }
            .invoke(FirstRunSetup(context), 11)

        assertEquals(listOf("webview-out"), mermaid.list()!!.sorted())
        assertEquals(listOf("chunk-new456.js"), mdOut.list()!!.sorted())
        assertEquals(listOf("cli.js", "contrib", "src"), katex.list()!!.sorted())
        assertEquals(listOf("fontMetricsData.js"), File(katex, "src").list()!!.sorted())
        assertEquals(listOf("auto-render"), File(katex, "contrib").list()!!.sorted())
        assertEquals(listOf("zod"), sandboxMods.list()!!.sorted())
    }
}
