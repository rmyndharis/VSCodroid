package com.vscodroid.setup

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.res.AssetManager
import android.system.Os
import android.system.StructStat
import com.vscodroid.util.Logger
import com.vscodroid.webview.InMemoryPreferences
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption

class SetupHardeningTest {

    @TempDir
    lateinit var tempDir: File

    private lateinit var filesDir: File
    private lateinit var cacheDir: File
    private lateinit var context: Context
    private lateinit var assets: AssetManager
    private lateinit var prefs: InMemoryPreferences

    @BeforeEach
    fun setUp() {
        filesDir = File(tempDir, "app/files").apply { mkdirs() }
        cacheDir = File(tempDir, "app/cache").apply { mkdirs() }
        prefs = InMemoryPreferences()

        mockkObject(Logger)
        every { Logger.d(any(), any()) } just Runs
        every { Logger.i(any(), any()) } just Runs
        every { Logger.w(any(), any()) } just Runs
        every { Logger.w(any(), any(), any()) } just Runs
        every { Logger.e(any(), any()) } just Runs
        every { Logger.e(any(), any(), any()) } just Runs

        mockkStatic(Os::class)
        every { Os.lstat(any()) } answers {
            val path = File(firstArg<String>()).toPath()
            if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
                throw FileNotFoundException(path.toString())
            }
            mockk<StructStat>(relaxed = true)
        }
        every { Os.symlink(any(), any()) } answers {
            Files.createSymbolicLink(File(secondArg<String>()).toPath(), File(firstArg<String>()).toPath())
            Unit
        }
        every { Os.readlink(any()) } answers {
            Files.readSymbolicLink(File(firstArg<String>()).toPath()).toString()
        }
        every { Os.rename(any(), any()) } answers {
            Files.move(
                File(firstArg<String>()).toPath(),
                File(secondArg<String>()).toPath(),
                StandardCopyOption.REPLACE_EXISTING,
            )
            Unit
        }

        assets = mockk(relaxed = true)
        every { assets.list(any()) } returns emptyArray()
        every { assets.open(any()) } throws IOException("absent")

        context = mockk(relaxed = true)
        every { context.filesDir } returns filesDir
        every { context.cacheDir } returns cacheDir
        every { context.assets } returns assets
        every { context.getSharedPreferences(any(), any()) } returns prefs
        every { context.getString(any()) } returns "Extracting extensions"
        every { context.getExternalFilesDir(null) } returns File(tempDir, "external")
        every { context.applicationInfo } returns ApplicationInfo().apply {
            nativeLibraryDir = "/data/app/lib/arm64"
        }
    }

    @AfterEach
    fun tearDown() = unmockkAll()

    private fun invokeCreateDirectories() {
        FirstRunSetup::class.java
            .getDeclaredMethod("createDirectories")
            .apply { isAccessible = true }
            .invoke(FirstRunSetup(context))
    }

    @Test
    fun `unlinkRedirectedPath rejects parent traversal through a symlink before normalize`() {
        val outside = File(tempDir, "outside").apply { mkdirs() }
        val victim = File(outside, "victim").apply { mkdirs() }
        val link = File(filesDir, "redirect")
        Files.createSymbolicLink(link.toPath(), outside.toPath())

        assertFalse(
            unlinkRedirectedPath(filesDir, File(filesDir, "redirect/../victim")),
            "a path containing .. must be rejected before lexical normalize hides symlink traversal",
        )
        assertTrue(Files.isSymbolicLink(link.toPath()), "rejected traversal must leave link untouched")
        assertTrue(victim.isDirectory, "rejected traversal must leave outside target untouched")
    }

    @Test
    fun `unlinkRedirectedPath removes symlinks strictly inside root without touching targets`() {
        val outside = File(tempDir, "outside").apply { mkdirs() }
        val sentinel = File(outside, "keep.txt").apply { writeText("keep") }
        val home = File(filesDir, "home").apply { mkdirs() }
        val redirected = File(home, ".ssh")
        Files.createSymbolicLink(redirected.toPath(), outside.toPath())

        assertTrue(unlinkRedirectedPath(filesDir, redirected))
        assertFalse(Files.isSymbolicLink(redirected.toPath()))
        assertTrue(sentinel.isFile)
    }

    @Test
    fun `createDirectories unlinks symlinks under filesDir and cacheDir tmp`() {
        val outside = File(tempDir, "outside").apply { mkdirs() }
        val kept = File(outside, "secret.txt").apply { writeText("secret") }
        File(filesDir, "home").mkdirs()
        val sshLink = File(filesDir, "home/.ssh")
        Files.createSymbolicLink(sshLink.toPath(), outside.toPath())

        val tmpLink = File(cacheDir, "tmp")
        Files.createSymbolicLink(tmpLink.toPath(), File(tempDir, "dangling-target").toPath())

        invokeCreateDirectories()

        assertTrue(sshLink.isDirectory && !Files.isSymbolicLink(sshLink.toPath()))
        assertTrue(tmpLink.isDirectory && !Files.isSymbolicLink(tmpLink.toPath()))
        assertTrue(kept.isFile)
    }

    @Test
    fun `extractBundledExtensionsImpl unlinks symlinks at destination before mkdirs and unpack marker`() {
        val outside = File(tempDir, "outside").apply { mkdirs() }
        val markerTarget = File(outside, UNPACK_MARKER_NAME)
        val extensionsDir = File(filesDir, "home/.vscodroid/extensions").apply { mkdirs() }
        val destLink = File(extensionsDir, "vscodroid.test-1.0.0")
        Files.createSymbolicLink(destLink.toPath(), outside.toPath())

        val pkgJson = """{"publisher":"vscodroid","name":"test","version":"1.0.0"}"""
        every { assets.list("extensions") } returns arrayOf("vscodroid.test-1.0.0")
        every { assets.list("extensions/vscodroid.test-1.0.0") } returns arrayOf("package.json")
        every { assets.open("extensions/vscodroid.test-1.0.0/package.json") } answers {
            ByteArrayInputStream(pkgJson.toByteArray())
        }

        FirstRunSetup(context).extractBundledExtensionsImpl()

        assertTrue(destLink.isDirectory && !Files.isSymbolicLink(destLink.toPath()))
        assertTrue(File(destLink, "package.json").isFile)
        assertFalse(markerTarget.exists(), "unpack marker must not be created inside symlink target")
        assertFalse(File(outside, "package.json").exists(), "files must not be extracted into symlink target")
    }

    @Test
    fun `retired fetched extension sweep skips deletion and sweep mark when manifest is unreadable`() {
        val extensionsDir = File(filesDir, "home/.vscodroid/extensions").apply { mkdirs() }
        val gitlensDir = File(extensionsDir, "eamodio.gitlens-16.0.0").apply { mkdirs() }
        File(gitlensDir, "package.json").writeText("""{"publisher":"eamodio","name":"gitlens","version":"16.0.0"}""")
        File(extensionsDir, "extensions.json").writeText("{corrupt")

        val pkgJson = """{"publisher":"vscodroid","name":"test","version":"1.0.0"}"""
        every { assets.list("extensions") } returns arrayOf("vscodroid.test-1.0.0")
        every { assets.list("extensions/vscodroid.test-1.0.0") } returns arrayOf("package.json")
        every { assets.open("extensions/vscodroid.test-1.0.0/package.json") } answers {
            ByteArrayInputStream(pkgJson.toByteArray())
        }

        val setup = FirstRunSetup(context)
        setup.extractBundledExtensionsImpl()

        assertTrue(gitlensDir.isDirectory, "retired sweep must not delete directories when extensions.json is unreadable")
        assertTrue(setup.retiredExtensionsSwept().isEmpty(), "retired sweep must not be marked complete when skipped")
    }

    @Test
    fun `retiredFetchedExtensionDirs preserves user-installed universal gallery or vsix entries`() {
        val present = listOf("eamodio.gitlens-16.0.0", "eamodio.gitlens-17.0.0", "other.ext-1.0.0")
        assertEquals(
            listOf("eamodio.gitlens-17.0.0"),
            retiredFetchedExtensionDirs(
                present = present,
                retiredIds = listOf("eamodio.gitlens"),
                userInstalled = setOf("eamodio.gitlens-16.0.0"),
            ),
        )
    }

    @Test
    fun `bundledDirsToExtract skips bundled extension when user holds external resource install of same id`() {
        assertEquals(
            emptyList<String>(),
            bundledDirsToExtract(
                present = emptyList(),
                bundled = listOf("ms-python.python-2026.1.0"),
                userInstalledIds = setOf("ms-python.python"),
            ),
        )
    }

    @Test
    fun `reconcileExtensionsManifestImpl preserves resource entry with empty relativeLocation when external path exists`() {
        val extensionsDir = File(filesDir, "home/.vscodroid/extensions").apply { mkdirs() }
        val externalLive = File(tempDir, "external/ext.live-1.0.0").apply { mkdirs() }
        val externalGone = File(tempDir, "external/ext.gone-1.0.0")

        val manifestFile = File(extensionsDir, "extensions.json")
        manifestFile.writeText(
            JSONArray().apply {
                put(
                    JSONObject().apply {
                        put("identifier", JSONObject().put("id", "ext.live"))
                        put("relativeLocation", "")
                        put("location", JSONObject().put("path", externalLive.absolutePath))
                        put("metadata", JSONObject().put("source", "resource"))
                    },
                )
                put(
                    JSONObject().apply {
                        put("identifier", JSONObject().put("id", "ext.gone"))
                        put("relativeLocation", "")
                        put("location", JSONObject().put("path", externalGone.absolutePath))
                        put("metadata", JSONObject().put("source", "resource"))
                    },
                )
            }.toString(2),
        )

        FirstRunSetup(context).reconcileExtensionsManifestImpl(
            manifestFile = manifestFile,
            extensionsDir = extensionsDir,
            bundledDirs = emptyArray(),
            bundledIds = emptyList(),
            supersededDirs = emptyList(),
        )

        val result = JSONArray(manifestFile.readText())
        assertEquals(1, result.length())
        assertEquals("ext.live", result.getJSONObject(0).getJSONObject("identifier").getString("id"))
    }

    @Test
    fun `createNpmWrappersImpl does not treat user comment starting with npm npx prefix as VSCodroid block`() {
        val cli = File(filesDir, "usr/lib/node_modules/npm/bin/npm-cli.js").apply {
            parentFile?.mkdirs()
            writeText("// npm")
        }
        assertTrue(cli.isFile)
        val bashrc = File(filesDir, "home/.bashrc").apply {
            parentFile?.mkdirs()
            writeText(
                """
                # npm/npx custom user override
                npm() { echo "custom-npm"; }
                npx() { echo "custom-npx"; }
                """.trimIndent() + "\n",
            )
        }

        FirstRunSetup(context).createNpmWrappersImpl()

        val updated = bashrc.readText()
        assertTrue(updated.contains("echo \"custom-npm\""))
        assertFalse(updated.contains("npm-cli.js"), "user npm/npx definitions must not be shadowed when comment starts with # npm/npx")
    }
}
