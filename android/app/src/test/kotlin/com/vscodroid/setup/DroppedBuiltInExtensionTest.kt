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
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

/**
 * That an upgrade removes a built-in extension its server tree dropped, and nothing
 * it cannot account for. Extraction merges, and the server loads every directory
 * under `server/vscode-reh/extensions`, so a dropped or renamed built-in kept loading
 * beside its replacement.
 */
class DroppedBuiltInExtensionTest {

    @TempDir
    lateinit var filesDir: File

    private lateinit var context: Context
    private lateinit var assets: AssetManager
    private val builtIns by lazy { File(filesDir, "server/vscode-reh/extensions") }

    @BeforeEach
    fun setUp() {
        mockkObject(Logger)
        every { Logger.i(any(), any()) } just Runs
        assets = mockk()
        context = mockk(relaxed = true)
        every { context.filesDir } returns filesDir
        every { context.assets } returns assets
        File(builtIns, "git").mkdirs()
        File(builtIns, "copilot/node_modules").mkdirs()
        File(builtIns, "image-preview").mkdirs()
        File(builtIns, "image-preview/package.json").writeText("{}")
    }

    @AfterEach
    fun tearDown() = unmockkObject(Logger)

    private fun prune() {
        FirstRunSetup::class.java
            .getDeclaredMethod("pruneDroppedBuiltInExtensions")
            .apply { isAccessible = true }
            .invoke(FirstRunSetup(context))
    }

    @Test
    fun `a built-in the new tree no longer carries is removed and the rest stay`() {
        every { assets.list("vscode-reh/extensions") } returns arrayOf("git", "copilot", "media-preview")

        prune()

        assertFalse(File(builtIns, "image-preview").exists(), "the dropped built-in still loads beside its replacement")
        assertTrue(File(builtIns, "git").isDirectory, "a built-in the build still ships was removed")
        assertTrue(File(builtIns, "copilot/node_modules").isDirectory, "the Copilot extension was removed")
    }

    @Test
    fun `a listing that cannot be read removes nothing`() {
        every { assets.list("vscode-reh/extensions") } throws IOException("assets unavailable")
        prune()
        assertTrue(File(builtIns, "image-preview").isDirectory, "an unreadable listing was read as an empty build")

        every { assets.list("vscode-reh/extensions") } returns emptyArray()
        prune()
        assertTrue(File(builtIns, "git").isDirectory, "an empty listing removed every built-in")
    }

    @Test
    fun `a bundled copilot directory is removed when no longer shipped in base assets`() {
        every { assets.list("vscode-reh/extensions") } returns arrayOf("git", "media-preview")

        prune()

        assertFalse(File(builtIns, "copilot").exists(), "old bundled copilot directory was not reclaimed")
        assertTrue(File(builtIns, "git").isDirectory, "a shipped built-in was removed")
    }

    @Test
    fun `an installed toolchain_copilot symlink is preserved during upgrade pruning`() {
        File(builtIns, "copilot").deleteRecursively()
        val packDir = File(filesDir, "usr/libexec/copilot").apply { mkdirs() }
        File(packDir, "package.json").writeText("""{"name":"copilot-chat","version":"0.69.0"}""")
        val link = File(builtIns, "copilot").toPath()
        Files.createSymbolicLink(link, Path.of(ToolchainDerivedFiles.COPILOT_EXTENSION_LINK_TARGET))
        every { assets.list("vscode-reh/extensions") } returns arrayOf("git", "media-preview")

        prune()

        assertTrue(
            Files.isSymbolicLink(link),
            "upgrade pruning removed the installed toolchain_copilot symlink",
        )
        assertTrue(File(packDir, "package.json").isFile, "the pack payload under usr/libexec/copilot was touched")
    }

    @Test
    fun `dangling or redirected copilot symlinks are unlinked without touching their target`() {
        File(builtIns, "copilot").deleteRecursively()
        val link = File(builtIns, "copilot").toPath()
        Files.createSymbolicLink(link, Path.of(ToolchainDerivedFiles.COPILOT_EXTENSION_LINK_TARGET))
        every { assets.list("vscode-reh/extensions") } returns arrayOf("git", "media-preview")

        prune()
        assertFalse(
            Files.exists(link, LinkOption.NOFOLLOW_LINKS),
            "a dangling copilot symlink with no installed pack survived pruning",
        )

        val outside = File(filesDir, "home/keep").apply { mkdirs() }
        File(outside, "sentinel.txt").writeText("keep")
        Files.createSymbolicLink(link, Path.of("../../../home/keep"))

        prune()
        assertFalse(
            Files.exists(link, LinkOption.NOFOLLOW_LINKS),
            "a foreign copilot symlink survived pruning",
        )
        assertTrue(File(outside, "sentinel.txt").isFile, "pruning followed the foreign symlink")
    }

    @Test
    fun `an unrecorded or server-incompatible copilot symlink is unlinked when toolchains json is readable`() {
        File(builtIns, "copilot").deleteRecursively()
        val packDir = File(filesDir, "usr/libexec/copilot").apply { mkdirs() }
        File(packDir, "package.json").writeText("""{"name":"copilot-chat","version":"0.78.0"}""")
        File(filesDir, "server/vscode-reh/package.json").writeText("""{"name":"code-oss-dev","version":"1.150.0"}""")
        val stateDir = File(filesDir, "home/.vscodroid").apply { mkdirs() }
        val stateFile = File(stateDir, "toolchains.json")
        val link = File(builtIns, "copilot").toPath()
        every { assets.list("vscode-reh/extensions") } returns arrayOf("git", "media-preview")

        // Readable toolchains.json without a copilot entry must unlink the orphaned symlink.
        stateFile.writeText("[]")
        Files.createSymbolicLink(link, Path.of(ToolchainDerivedFiles.COPILOT_EXTENSION_LINK_TARGET))
        prune()
        assertFalse(
            Files.exists(link, LinkOption.NOFOLLOW_LINKS),
            "an orphaned copilot symlink not recorded in toolchains.json survived pruning",
        )
        assertTrue(File(packDir, "package.json").isFile, "pruning must not delete usr/libexec/copilot files")

        // Recorded copilot for an older serverVersion must also be unlinked.
        stateFile.writeText("""[{"name":"copilot","serverVersion":"1.141.2"}]""")
        Files.createSymbolicLink(link, Path.of(ToolchainDerivedFiles.COPILOT_EXTENSION_LINK_TARGET))
        prune()
        assertFalse(
            Files.exists(link, LinkOption.NOFOLLOW_LINKS),
            "a copilot symlink built for an older serverVersion survived pruning",
        )

        // Recorded copilot matching the current serverVersion must be preserved.
        stateFile.writeText("""[{"name":"copilot","serverVersion":"1.150.0"}]""")
        Files.createSymbolicLink(link, Path.of(ToolchainDerivedFiles.COPILOT_EXTENSION_LINK_TARGET))
        prune()
        assertTrue(
            Files.isSymbolicLink(link),
            "a compatible recorded copilot symlink was removed by pruning",
        )

        // A symlinked usr/libexec/copilot root must be unlinked without touching its target.
        val outside = File(filesDir, "home/fake-copilot").apply { mkdirs() }
        File(outside, "package.json").writeText("""{"name":"copilot-chat","version":"0.78.0"}""")
        packDir.deleteRecursively()
        Files.createSymbolicLink(packDir.toPath(), outside.toPath())
        prune()
        assertFalse(
            Files.exists(link, LinkOption.NOFOLLOW_LINKS),
            "a copilot symlink whose usr/libexec/copilot root is a symlink survived pruning",
        )
        assertTrue(File(outside, "package.json").isFile, "pruning followed the symlinked copilot root")

        // A real usr/libexec/copilot whose package.json is a symlink must also be unlinked.
        Files.delete(packDir.toPath())
        packDir.mkdirs()
        Files.createSymbolicLink(File(packDir, "package.json").toPath(), File(outside, "package.json").toPath())
        Files.createSymbolicLink(link, Path.of(ToolchainDerivedFiles.COPILOT_EXTENSION_LINK_TARGET))
        prune()
        assertFalse(
            Files.exists(link, LinkOption.NOFOLLOW_LINKS),
            "a copilot symlink whose package.json is a symlink survived pruning",
        )
    }
}
