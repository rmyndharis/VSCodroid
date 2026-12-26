package com.vscodroid.setup

import android.content.Context
import android.system.Os
import android.system.StructStat
import com.google.android.play.core.assetpacks.AssetPackManagerFactory
import com.vscodroid.R
import com.vscodroid.SourceScan
import com.vscodroid.util.Logger
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

/**
 * Verifies that [ToolchainDerivedFiles] maintains the `server/vscode-reh/extensions/copilot`
 * symlink and `@github/copilot-android-arm64` SDK alias in step with `toolchain_copilot`.
 */
class ToolchainCopilotLinkTest {

    @TempDir
    lateinit var filesDir: File

    private lateinit var context: Context
    private lateinit var stateFile: File
    private lateinit var extensionsDir: File
    private lateinit var copilotLink: File
    private lateinit var copilotPackRoot: File

    private val copilotRecord =
        """[{"name":"copilot","displayName":"GitHub Copilot Chat","version":"0.69.0",""" +
            """"installRoot":"usr/libexec/copilot","binaries":[],"env":{},"ownedPaths":[]}]"""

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

        mockkStatic(Os::class)
        every { Os.lstat(any()) } answers {
            val path = Path.of(firstArg<String>())
            if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
                throw java.io.FileNotFoundException(path.toString())
            }
            mockk<StructStat>(relaxed = true)
        }
        every { Os.readlink(any()) } answers {
            Files.readSymbolicLink(Path.of(firstArg<String>())).toString()
        }
        every { Os.symlink(any(), any()) } answers {
            Files.createSymbolicLink(Path.of(secondArg<String>()), Path.of(firstArg<String>()))
            Unit
        }
        every { Os.rename(any(), any()) } answers {
            Files.move(
                Path.of(firstArg<String>()),
                Path.of(secondArg<String>()),
                java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                java.nio.file.StandardCopyOption.ATOMIC_MOVE,
            )
            Unit
        }

        context = mockk(relaxed = true)
        every { context.filesDir } returns filesDir
        val nativeLibDir = File(filesDir, "nativeLib").apply { mkdirs() }
        File(nativeLibDir, "libnode.so").writeText("elf")
        every { context.applicationInfo } answers {
            android.content.pm.ApplicationInfo().apply {
                nativeLibraryDir = nativeLibDir.absolutePath
            }
        }

        File(filesDir, "home/.vscodroid").mkdirs()
        stateFile = File(filesDir, "home/.vscodroid/toolchains.json")
        extensionsDir = File(filesDir, "server/vscode-reh/extensions").apply { mkdirs() }
        copilotLink = File(extensionsDir, "copilot")
        copilotPackRoot = File(filesDir, ToolchainDerivedFiles.COPILOT_INSTALL_ROOT)
    }

    @AfterEach
    fun tearDown() = unmockkAll()

    private fun stageInstalledPack() {
        File(copilotPackRoot, "node_modules/@github/copilot/sdk").mkdirs()
        File(copilotPackRoot, "package.json").writeText("""{"name":"copilot-chat","version":"0.69.0"}""")
        File(copilotPackRoot, "node_modules/@github/copilot/package.json")
            .writeText("""{"name":"@github/copilot","version":"1.0.73"}""")
        File(copilotPackRoot, "node_modules/@github/copilot/sdk/index.js").writeText("// sdk")
    }

    private fun regenerate() = ToolchainManager(context).regenerateDerivedFiles()

    @Test
    fun `installing copilot links extensions copilot and sets up android sdk alias`() {
        stageInstalledPack()
        stateFile.writeText(copilotRecord)

        regenerate()

        assertTrue(Files.isSymbolicLink(copilotLink.toPath()), "extensions/copilot symlink was not created")
        assertEquals(
            ToolchainDerivedFiles.COPILOT_EXTENSION_LINK_TARGET,
            Files.readSymbolicLink(copilotLink.toPath()).toString(),
        )
        val aliasSdk = File(copilotPackRoot, "node_modules/@github/copilot-android-arm64/sdk").toPath()
        assertTrue(Files.isSymbolicLink(aliasSdk), "copilot-android-arm64/sdk alias was not created")
        assertEquals("../copilot/sdk", Files.readSymbolicLink(aliasSdk).toString())
        val aliasManifest = File(copilotPackRoot, "node_modules/@github/copilot-android-arm64/package.json")
        assertTrue(aliasManifest.isFile && "\"1.0.73\"" in aliasManifest.readText())
    }

    @Test
    fun `removing copilot from toolchains json unlinks extensions copilot`() {
        stageInstalledPack()
        stateFile.writeText(copilotRecord)
        regenerate()
        assertTrue(Files.isSymbolicLink(copilotLink.toPath()))

        stateFile.writeText("[]")
        regenerate()

        assertFalse(
            Files.exists(copilotLink.toPath(), LinkOption.NOFOLLOW_LINKS),
            "uninstalling copilot left a stale symlink under server/vscode-reh/extensions/copilot",
        )
    }

    @Test
    fun `installing copilot replaces a leftover regular copilot directory with the pack symlink`() {
        File(copilotLink, "old-dir").mkdirs()
        File(copilotLink, "package.json").writeText("{}")
        stageInstalledPack()
        stateFile.writeText(copilotRecord)

        regenerate()

        assertTrue(Files.isSymbolicLink(copilotLink.toPath()), "regular directory was not replaced by symlink")
        assertEquals(
            ToolchainDerivedFiles.COPILOT_EXTENSION_LINK_TARGET,
            Files.readSymbolicLink(copilotLink.toPath()).toString(),
        )
    }

    @Test
    fun `an unreadable record keeps the symlink only while the pack payload is still present`() {
        stageInstalledPack()
        stateFile.writeText(copilotRecord)
        regenerate()

        stateFile.writeText(copilotRecord.take(20))
        regenerate()
        assertTrue(
            Files.isSymbolicLink(copilotLink.toPath()),
            "an unreadable record unlinked an installed copilot pack",
        )

        File(copilotPackRoot, "package.json").delete()
        regenerate()
        assertFalse(
            Files.exists(copilotLink.toPath(), LinkOption.NOFOLLOW_LINKS),
            "a symlink for a removed copilot payload survived an unreadable record",
        )
    }

    @Test
    fun `uninstalling copilot never deletes a symlink owned by something else`() {
        val foreign = File(filesDir, "home/other").apply { mkdirs() }
        Files.createSymbolicLink(copilotLink.toPath(), foreign.toPath())
        stateFile.writeText("[]")

        regenerate()

        assertTrue(Files.isSymbolicLink(copilotLink.toPath()), "a foreign symlink was removed")
    }

    @Test
    fun `a copilot pack built for an older server version is unlinked and flagged in installedLabels`() {
        File(filesDir, "server/vscode-reh/package.json").writeText("""{"name":"code-oss-dev","version":"1.150.0"}""")
        stageInstalledPack()
        val matchingRecord =
            """[{"name":"copilot","displayName":"GitHub Copilot Chat 0.78","version":"0.78.0","serverVersion":"1.150.0",""" +
                """"installRoot":"usr/libexec/copilot","binaries":[],"env":{},"ownedPaths":[]}]"""
        stateFile.writeText(matchingRecord)
        regenerate()
        assertTrue(Files.isSymbolicLink(copilotLink.toPath()), "matching serverVersion must link copilot")
        assertTrue("toolchain_copilot" !in ToolchainManager(context).installedLabels())

        // Simulate upgrading Code - OSS to 1.155.0 while the 1.150.0 copilot pack remains installed.
        File(filesDir, "server/vscode-reh/package.json").writeText("""{"name":"code-oss-dev","version":"1.155.0"}""")
        regenerate()
        assertFalse(
            Files.exists(copilotLink.toPath(), LinkOption.NOFOLLOW_LINKS),
            "incompatible copilot pack from an older Code - OSS version must be unlinked",
        )
        assertTrue(
            "toolchain_copilot" in ToolchainManager(context).installedLabels(),
            "incompatible copilot pack must surface toolchain_older_build via installedLabels",
        )

        // Legacy record without serverVersion must also be unlinked against a known server version.
        stateFile.writeText(copilotRecord)
        regenerate()
        assertFalse(
            Files.exists(copilotLink.toPath(), LinkOption.NOFOLLOW_LINKS),
            "legacy unversioned copilot pack must not be linked into a newer server",
        )
        assertEquals(
            "GitHub Copilot Chat",
            ToolchainManager(context).installedLabels()["toolchain_copilot"],
        )
    }

    /** Chat is hidden where the extension is not linked, so an update that left the pack behind looked like a chat that was gone. */
    @Test
    fun `an update that leaves the pack behind records that chat is off, once`() {
        val server = File(filesDir, "server/vscode-reh/package.json")
        server.writeText("""{"version":"1.150.0"}""")
        stageInstalledPack()
        stateFile.writeText(copilotRecord.replace("\"version\"", "\"serverVersion\":\"1.150.0\",\"version\""))
        FirstRunSetup.takeRepairNotices()
        regenerate()
        assertTrue(Files.isSymbolicLink(copilotLink.toPath()))
        assertEquals(emptyList<Int>(), FirstRunSetup.takeRepairNotices())

        server.writeText("""{"version":"1.155.0"}""")
        regenerate()
        assertEquals(listOf(R.string.copilot_off_after_update), FirstRunSetup.takeRepairNotices())

        regenerate()
        assertEquals(emptyList<Int>(), FirstRunSetup.takeRepairNotices(), "said again each time the editor comes to the front")
    }

    @Test
    fun `taking the pack away records nothing, the person did it`() {
        stageInstalledPack()
        stateFile.writeText(copilotRecord)
        regenerate()
        FirstRunSetup.takeRepairNotices()

        stateFile.writeText("[]")
        regenerate()

        assertFalse(Files.exists(copilotLink.toPath(), LinkOption.NOFOLLOW_LINKS))
        assertEquals(emptyList<Int>(), FirstRunSetup.takeRepairNotices())
    }

    @Test
    fun `a symlinked copilot pack root or manifest is refused and unlinked without writing outside usr`() {
        val outside = File(filesDir, "home/redirected-copilot").apply { mkdirs() }
        File(outside, "node_modules/@github/copilot/sdk").mkdirs()
        File(outside, "package.json").writeText("""{"name":"copilot-chat","version":"0.78.0"}""")
        File(outside, "node_modules/@github/copilot/package.json")
            .writeText("""{"name":"@github/copilot","version":"1.0.73"}""")
        File(outside, "node_modules/@github/copilot/sdk/index.js").writeText("// sdk")

        copilotPackRoot.parentFile?.mkdirs()
        Files.createSymbolicLink(copilotPackRoot.toPath(), outside.toPath())
        Files.createSymbolicLink(copilotLink.toPath(), Path.of(ToolchainDerivedFiles.COPILOT_EXTENSION_LINK_TARGET))
        stateFile.writeText(copilotRecord)

        regenerate()

        assertFalse(
            Files.exists(copilotLink.toPath(), LinkOption.NOFOLLOW_LINKS),
            "symlinked usr/libexec/copilot must not remain linked into extensions/copilot",
        )
        assertFalse(
            File(outside, "node_modules/@github/copilot-android-arm64").exists(),
            "syncCopilotExtensionLinkLocked followed a symlinked copilot root and wrote an alias outside usr/",
        )

        // Also refuse a real directory whose package.json is a symlink.
        Files.delete(copilotPackRoot.toPath())
        copilotPackRoot.mkdirs()
        Files.createSymbolicLink(File(copilotPackRoot, "package.json").toPath(), File(outside, "package.json").toPath())
        Files.createSymbolicLink(copilotLink.toPath(), Path.of(ToolchainDerivedFiles.COPILOT_EXTENSION_LINK_TARGET))

        regenerate()

        assertFalse(
            Files.exists(copilotLink.toPath(), LinkOption.NOFOLLOW_LINKS),
            "copilot root with symlinked package.json must not remain linked",
        )
    }

    @Test
    fun `symlinked server or vscode-reh ancestors refuse copilot link mutations outside filesDir`() {
        stageInstalledPack()
        stateFile.writeText(copilotRecord)
        val outside = File(filesDir, "home/outside-server").apply { mkdirs() }
        val outsideCopilotDir = File(outside, "extensions/copilot").apply { mkdirs() }
        File(outsideCopilotDir, "sentinel.txt").writeText("keep")

        // Replace server/vscode-reh with a symlink to outside-server.
        val rehDir = File(filesDir, "server/vscode-reh")
        rehDir.deleteRecursively()
        Files.createSymbolicLink(rehDir.toPath(), outside.toPath())

        regenerate()

        assertTrue(
            File(outsideCopilotDir, "sentinel.txt").isFile,
            "syncCopilotExtensionLinkLocked followed a symlinked server/vscode-reh ancestor and deleted files outside the server tree",
        )
        assertFalse(
            Files.isSymbolicLink(outsideCopilotDir.toPath()),
            "syncCopilotExtensionLinkLocked replaced a directory inside a symlinked server/vscode-reh ancestor",
        )
        assertFalse(
            Files.exists(File(outside, "node").toPath(), LinkOption.NOFOLLOW_LINKS),
            "linkServerNode followed a symlinked server/vscode-reh ancestor and wrote a symlink outside the server tree",
        )
    }

    @Test
    fun `flushDerivedFilesIfNeeded defers while setup is active and regenerates synchronously once idle`() {
        stageInstalledPack()
        stateFile.writeText(copilotRecord)
        val setupActiveField = FirstRunSetup::class.java.getDeclaredField("setupActive").apply { isAccessible = true }
        val setupActive = setupActiveField.get(null) as java.util.concurrent.atomic.AtomicBoolean
        try {
            ToolchainManager.markDerivedFilesRefreshNeeded()
            setupActive.set(true)

            ToolchainManager(context).flushDerivedFilesIfNeeded()

            assertTrue(
                ToolchainManager.isDerivedFilesRefreshNeeded(),
                "flushDerivedFilesIfNeeded cleared the pending flag while setup was still active",
            )
            assertFalse(
                Files.exists(copilotLink.toPath(), LinkOption.NOFOLLOW_LINKS),
                "flushDerivedFilesIfNeeded regenerated derived files while setup was still active",
            )

            setupActive.set(false)
            ToolchainManager(context).flushDerivedFilesIfNeeded()

            assertFalse(
                ToolchainManager.isDerivedFilesRefreshNeeded(),
                "flushDerivedFilesIfNeeded left the pending flag set after regenerating",
            )
            assertTrue(
                Files.isSymbolicLink(copilotLink.toPath()),
                "flushDerivedFilesIfNeeded did not link extensions/copilot once setup ended",
            )
        } finally {
            setupActive.set(false)
            ToolchainManager(context).flushDerivedFilesIfNeeded()
        }
    }

    @Test
    fun `SplashActivity flushes deferred derived files synchronously before continuing to the editor`() {
        val splash = SourceScan.withoutComments(SourceScan.read("src/main/kotlin/com/vscodroid/SplashActivity.kt"))
        val runSetup = SourceScan.body(splash, "private fun runSetupWithRetry(")
        val flushInSetup = runSetup.indexOf("flushDerivedFilesIfNeeded()")
        val continueInSetup = runSetup.indexOf("continueAfterSetup()")
        assertTrue(
            flushInSetup in 0 until continueInSetup,
            "runSetupWithRetry must flush derived files before continueAfterSetup launches the editor",
        )

        val onCreate = SourceScan.body(splash, "override fun onCreate(")
        assertTrue(
            onCreate.contains("ToolchainManager.isDerivedFilesRefreshNeeded()") &&
                onCreate.contains("flushDerivedFilesIfNeeded()"),
            "SplashActivity.onCreate must flush any pending post-setup derived files before continuing",
        )
    }
}
