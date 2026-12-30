package com.vscodroid.setup

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.res.AssetManager
import android.os.StatFs
import android.system.Os
import android.system.StructStat
import com.google.android.gms.tasks.OnCompleteListener
import com.google.android.gms.tasks.Task
import com.google.android.play.core.assetpacks.AssetPackManager
import com.google.android.play.core.assetpacks.AssetPackManagerFactory
import com.vscodroid.util.Environment
import com.vscodroid.util.Logger
import com.vscodroid.webview.InMemoryPreferences
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.security.PublicKey
import java.security.cert.Certificate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit

class SetupHardeningTest {

    @TempDir
    lateinit var tempDir: File

    private lateinit var filesDir: File
    private lateinit var cacheDir: File
    private lateinit var noBackupDir: File
    private lateinit var context: Context
    private lateinit var assets: AssetManager
    private lateinit var prefs: InMemoryPreferences

    @BeforeEach
    fun setUp() {
        filesDir = File(tempDir, "app/files").apply { mkdirs() }
        cacheDir = File(tempDir, "app/cache").apply { mkdirs() }
        noBackupDir = File(tempDir, "app/no_backup").apply { mkdirs() }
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
        every { context.noBackupFilesDir } returns noBackupDir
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

    private fun createFifo(target: File) {
        target.parentFile?.mkdirs()
        val proc = ProcessBuilder("mkfifo", target.absolutePath).start()
        assertTrue(proc.waitFor(5, TimeUnit.SECONDS) && proc.exitValue() == 0, "mkfifo failed for $target")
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
        File(filesDir, "usr/share").mkdirs()
        val shippedLink = File(filesDir, "usr/share/terminfo")
        Files.createSymbolicLink(shippedLink.toPath(), outside.toPath())

        val tmpLink = File(cacheDir, "tmp")
        Files.createSymbolicLink(tmpLink.toPath(), File(tempDir, "dangling-target").toPath())

        invokeCreateDirectories()

        assertTrue(shippedLink.isDirectory && !Files.isSymbolicLink(shippedLink.toPath()))
        assertTrue(tmpLink.isDirectory && !Files.isSymbolicLink(tmpLink.toPath()))
        assertTrue(kept.isFile)
    }

    /** Has the APK bundle one extension, `vscodroid.test-1.0.0`, of one file. */
    private fun bundleOneExtension() {
        every { assets.list("extensions") } returns arrayOf("vscodroid.test-1.0.0")
        every { assets.list("extensions/vscodroid.test-1.0.0") } returns arrayOf("package.json")
        every { assets.open("extensions/vscodroid.test-1.0.0/package.json") } answers {
            ByteArrayInputStream("""{"publisher":"vscodroid","name":"test","version":"1.0.0"}""".toByteArray())
        }
    }

    /** Links [path] in the person's home to a folder of theirs elsewhere, and answers that folder. */
    private fun linkIntoHome(path: String): File {
        val theirs = File(tempDir, "dotfiles/${path.substringAfterLast('/')}").apply { mkdirs() }
        val link = File(filesDir, "home/$path").apply { parentFile!!.mkdirs() }
        Files.createSymbolicLink(link.toPath(), theirs.toPath())
        return theirs
    }

    @Test
    fun `an ssh folder and an extensions folder the person linked stay linked, and setup works in them`() {
        // Replaced by an empty folder at an update, the keys, the hosts and every installed extension were
        // gone from the app, with nothing said: the folders they were in are elsewhere and look whole.
        val ssh = linkIntoHome(".ssh")
        val key = File(ssh, "id_ed25519").apply { writeText("key") }
        val extensions = linkIntoHome(".vscodroid/extensions")
        val installed = File(extensions, "acme.tool-1.0.0").apply { mkdirs() }
        bundleOneExtension()

        invokeCreateDirectories()
        FirstRunSetup(context).setupSshDefaultsImpl()
        FirstRunSetup(context).extractBundledExtensionsImpl()

        for ((path, theirs) in listOf(".ssh" to ssh, ".vscodroid/extensions" to extensions)) {
            val link = File(filesDir, "home/$path")
            assertTrue(Files.isSymbolicLink(link.toPath()), "the link at $path was replaced")
            assertEquals(theirs.canonicalFile, link.canonicalFile)
        }
        assertEquals("key", key.readText())
        assertTrue(File(ssh, "config").readText().contains("IdentityFile"), "the ssh defaults were not written through the link")
        assertTrue(installed.isDirectory)
        assertTrue(File(extensions, "vscodroid.test-1.0.0/package.json").isFile, "the bundled extension was not unpacked through the link")
        assertFalse(File(extensions, "vscodroid.test-1.0.0/$UNPACK_MARKER_NAME").exists())
    }

    @Test
    fun `a link in the place of a bundled extension is replaced in a linked extensions folder too`() {
        val extensions = linkIntoHome(".vscodroid/extensions")
        val project = File(tempDir, "project").apply { mkdirs() }
        val bundled = File(extensions, "vscodroid.test-1.0.0")
        Files.createSymbolicLink(bundled.toPath(), project.toPath())
        bundleOneExtension()

        FirstRunSetup(context).extractBundledExtensionsImpl()

        assertTrue(Files.isSymbolicLink(File(filesDir, "home/.vscodroid/extensions").toPath()))
        assertTrue(bundled.isDirectory && !Files.isSymbolicLink(bundled.toPath()))
        assertTrue(File(bundled, "package.json").isFile)
        assertEquals(emptyList<String>(), project.list()!!.toList(), "the extension was unpacked into a project")
    }

    @Test
    fun `an update takes the older copy of a bundled extension out of a linked extensions folder`() {
        // Left there, it stayed on the list the editor reads, and the new one was never loaded.
        val extensions = linkIntoHome(".vscodroid/extensions")
        val older = File(extensions, "vscodroid.test-0.9.0").apply { mkdirs() }
        File(older, "package.json").writeText("""{"publisher":"vscodroid","name":"test","version":"0.9.0"}""")
        val elsewhere = File(tempDir, "project").apply { mkdirs() }
        val source = File(elsewhere, "main.js").apply { writeText("// theirs") }
        Files.createSymbolicLink(File(older, "linked").toPath(), elsewhere.toPath())
        val list = File(extensions, "extensions.json").apply {
            writeText(
                """[{"identifier":{"id":"vscodroid.test"},"version":"0.9.0","relativeLocation":"vscodroid.test-0.9.0"}]""",
            )
        }
        bundleOneExtension()

        FirstRunSetup(context).extractBundledExtensionsImpl()

        assertFalse(older.exists(), "the older copy is still there")
        assertTrue(source.isFile, "a link inside the old copy was followed")
        val listed = JSONArray(list.readText())
        assertEquals(
            listOf("vscodroid.test-1.0.0"),
            (0 until listed.length()).map { listed.getJSONObject(it).getString("relativeLocation") },
        )
    }

    @Test
    fun `a linked ssh folder that is not there is left alone, and a missing extensions folder is made`() {
        // The app runs without the first, and what it leads to can be back at the next launch. Without the
        // second there is no editor.
        val ssh = linkIntoHome(".ssh").apply { assertTrue(delete()) }
        val extensions = linkIntoHome(".vscodroid/extensions").apply { assertTrue(delete()) }
        bundleOneExtension()

        invokeCreateDirectories()
        FirstRunSetup(context).setupSshDefaultsImpl()
        FirstRunSetup(context).extractBundledExtensionsImpl()

        assertTrue(Files.isSymbolicLink(File(filesDir, "home/.ssh").toPath()), "the link was replaced")
        assertFalse(ssh.exists())
        val made = File(filesDir, "home/.vscodroid/extensions")
        assertTrue(made.isDirectory && !Files.isSymbolicLink(made.toPath()))
        assertTrue(File(made, "vscodroid.test-1.0.0/package.json").isFile)
        assertFalse(extensions.exists())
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
        File(externalLive, "package.json").writeText("""{"publisher":"ext","name":"live","version":"1.0.0"}""")
        val externalAbandoned = File(tempDir, "external/ext.abandoned-1.0.0").apply { mkdirs() }
        val externalMarked = File(tempDir, "external/ext.marked-1.0.0").apply { mkdirs() }
        File(externalMarked, "package.json").writeText("""{"publisher":"ext","name":"marked","version":"1.0.0"}""")
        File(externalMarked, UNPACK_MARKER_NAME).writeText("")
        val localAbandoned = File(extensionsDir, "local.abandoned-1.0.0").apply { mkdirs() }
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
                        put("identifier", JSONObject().put("id", "ext.abandoned"))
                        put("relativeLocation", "")
                        put("location", JSONObject().put("path", externalAbandoned.absolutePath))
                        put("metadata", JSONObject().put("source", "resource"))
                    },
                )
                put(
                    JSONObject().apply {
                        put("identifier", JSONObject().put("id", "ext.marked"))
                        put("relativeLocation", "")
                        put("location", JSONObject().put("path", externalMarked.absolutePath))
                        put("metadata", JSONObject().put("source", "resource"))
                    },
                )
                put(
                    JSONObject().apply {
                        put("identifier", JSONObject().put("id", "local.abandoned"))
                        put("relativeLocation", localAbandoned.name)
                        put("metadata", JSONObject().put("source", "vsix"))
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

    @Test
    fun `retired fetched extension sweep fails closed when another profile manifest is unreadable`() {
        val extensionsDir = File(filesDir, "home/.vscodroid/extensions").apply { mkdirs() }
        val gitlensDir = File(extensionsDir, "eamodio.gitlens-16.0.0").apply { mkdirs() }
        File(gitlensDir, "package.json").writeText("""{"publisher":"eamodio","name":"gitlens","version":"16.0.0"}""")
        File(extensionsDir, "extensions.json").writeText("[]")

        val badProfile = File(filesDir, "home/.vscodroid/data/User/profiles/work").apply { mkdirs() }
        File(badProfile, "extensions.json").writeText("{corrupt")

        val pkgJson = """{"publisher":"vscodroid","name":"test","version":"1.0.0"}"""
        every { assets.list("extensions") } returns arrayOf("vscodroid.test-1.0.0")
        every { assets.list("extensions/vscodroid.test-1.0.0") } returns arrayOf("package.json")
        every { assets.open("extensions/vscodroid.test-1.0.0/package.json") } answers {
            ByteArrayInputStream(pkgJson.toByteArray())
        }

        val setup = FirstRunSetup(context)
        setup.extractBundledExtensionsImpl()

        assertTrue(gitlensDir.isDirectory, "retired sweep must fail closed when another profile manifest is unreadable")
        assertTrue(setup.retiredExtensionsSwept().isEmpty(), "retired sweep must not be marked complete when skipped")
    }

    @Test
    fun `retired fetched extension sweep preserves directories referenced by other profiles`() {
        val extensionsDir = File(filesDir, "home/.vscodroid/extensions").apply { mkdirs() }
        val keptForProfile = File(extensionsDir, "eamodio.gitlens-16.0.0").apply { mkdirs() }
        File(keptForProfile, "package.json").writeText("""{"publisher":"eamodio","name":"gitlens","version":"16.0.0"}""")
        val unreferenced = File(extensionsDir, "eamodio.gitlens-17.0.0").apply { mkdirs() }
        File(unreferenced, "package.json").writeText("""{"publisher":"eamodio","name":"gitlens","version":"17.0.0"}""")
        File(extensionsDir, "extensions.json").writeText("[]")

        val profileDir = File(filesDir, "home/.vscodroid/data/User/profiles/work").apply { mkdirs() }
        File(profileDir, "extensions.json").writeText(
            JSONArray().put(
                JSONObject().apply {
                    put("identifier", JSONObject().put("id", "eamodio.gitlens"))
                    put("relativeLocation", keptForProfile.name)
                },
            ).toString(),
        )

        val pkgJson = """{"publisher":"vscodroid","name":"test","version":"1.0.0"}"""
        every { assets.list("extensions") } returns arrayOf("vscodroid.test-1.0.0")
        every { assets.list("extensions/vscodroid.test-1.0.0") } returns arrayOf("package.json")
        every { assets.open("extensions/vscodroid.test-1.0.0/package.json") } answers {
            ByteArrayInputStream(pkgJson.toByteArray())
        }

        val setup = FirstRunSetup(context)
        setup.extractBundledExtensionsImpl()

        assertTrue(keptForProfile.isDirectory, "retired sweep must protect directories listed by another profile")
        assertFalse(unreferenced.exists(), "unreferenced retired directory should be removed")
        assertTrue("eamodio.gitlens" in setup.retiredExtensionsSwept())
    }

    @Test
    fun `isDirectChildOfExtensionsDir accepts leaf symlinks inside extensionsDir and rejects traversal segments`() {
        val extensionsDir = File(filesDir, "home/.vscodroid/extensions").apply { mkdirs() }
        val extensionsCanonical = extensionsDir.canonicalFile
        val outsideTarget = File(tempDir, "outside/ext.link-1.0.0").apply { mkdirs() }
        val leafSymlink = File(extensionsDir, "ext.link-1.0.0")
        Files.createSymbolicLink(leafSymlink.toPath(), outsideTarget.toPath())

        assertTrue(
            isDirectChildOfExtensionsDir(leafSymlink.absolutePath, extensionsCanonical),
            "a leaf symlink placed directly in extensionsDir must be recognized without dereferencing its target",
        )
        assertFalse(isDirectChildOfExtensionsDir("", extensionsCanonical))
        assertFalse(isDirectChildOfExtensionsDir(leafSymlink.absolutePath, null))
        assertFalse(isDirectChildOfExtensionsDir("ext.link-1.0.0", extensionsCanonical))
        assertFalse(isDirectChildOfExtensionsDir("${extensionsDir.absolutePath}/.", extensionsCanonical))
        assertFalse(isDirectChildOfExtensionsDir("${extensionsDir.absolutePath}/..", extensionsCanonical))
        assertFalse(isDirectChildOfExtensionsDir("${extensionsDir.absolutePath}/sub/../ext.link-1.0.0", extensionsCanonical))
        assertFalse(isDirectChildOfExtensionsDir(outsideTarget.absolutePath, extensionsCanonical))
    }

    @Test
    fun `extractionSpace ignores redirected extensions directory when computing skipped and existing bytes`() {
        val outside = File(tempDir, "outside-extensions").apply { mkdirs() }
        val newerOutside = File(outside, "acme.sample-2.0.0").apply { mkdirs() }
        File(newerOutside, "package.json").writeText("""{"publisher":"acme","name":"sample","version":"2.0.0"}""")
        File(outside, "extensions.json").writeText(
            JSONArray().put(
                JSONObject()
                    .put("identifier", JSONObject().put("id", "acme.sample"))
                    .put("relativeLocation", newerOutside.name),
            ).toString(),
        )

        val homeUserData = File(filesDir, "home/.vscodroid").apply { mkdirs() }
        Files.createSymbolicLink(File(homeUserData, "extensions").toPath(), outside.toPath())

        val payload = ByteArray(4096) { 7 }
        every { assets.list("") } returns arrayOf("extensions")
        every { assets.list("extensions") } returns arrayOf("acme.sample-1.0.0")
        every { assets.list("extensions/acme.sample-1.0.0") } returns arrayOf("extension.js")
        every { assets.open("extensions/acme.sample-1.0.0/extension.js") } answers {
            ByteArrayInputStream(payload)
        }

        val space = FirstRunSetup(context, payload.size.toLong(), payload.size.toLong(), 0, payload.size.toLong())
            .extractionSpace()

        assertEquals(0L, space.skippedExtensionBytes, "redirected extensionsDir must not suppress bundled extraction size")
        assertEquals(0L, space.extensionBytes, "redirected extensionsDir must not earn storage credit")
        assertEquals(payload.size.toLong(), space.largestSelectedAssetBytes)
    }

    @Test
    fun `launch-repair writers guard app-owned directories against symlink redirection while keeping dotfile links`() {
        val outside = File(tempDir, "outside-target").apply { mkdirs() }
        val outsideFile = File(outside, "keep.txt").apply { writeText("untouched") }
        val outsideNpm = File(outside, "npm").apply { writeText("user-npm") }
        val outsideGitconfig = File(outside, "gitconfig").apply { writeText("outside-gitconfig") }
        val outsideGitHelper = File(outside, "git-submodule").apply {
            writeText("#!/bin/sh\n")
            setExecutable(false, false)
        }
        val nativeLibDir = File(tempDir, "native-libs").apply { mkdirs() }
        for (so in listOf("libbash.so", "libgit.so", "libnode.so", "libripgrep.so", "libgit-remote-curl.so")) {
            File(nativeLibDir, so).writeText("elf")
        }
        every { context.applicationInfo } returns ApplicationInfo().apply {
            this.nativeLibraryDir = nativeLibDir.absolutePath
        }

        val setup = FirstRunSetup(context)

        // 1. setupOpensslConfigImpl
        File(filesDir, "usr/etc").mkdirs()
        Files.createSymbolicLink(File(filesDir, "usr/etc/tls").toPath(), outside.toPath())
        setup.setupOpensslConfig()
        assertFalse(Files.isSymbolicLink(File(filesDir, "usr/etc/tls").toPath()))
        assertTrue(File(filesDir, "usr/etc/tls/openssl.cnf").isFile)
        assertFalse(File(outside, "openssl.cnf").exists())

        // 2. setupGitCaBundleImpl
        Files.delete(File(filesDir, "usr/etc/tls/openssl.cnf").toPath())
        Files.delete(File(filesDir, "usr/etc/tls").toPath())
        Files.createSymbolicLink(File(filesDir, "usr/etc/tls").toPath(), outside.toPath())
        setup.systemCaCertificateDirs = emptyList()
        setup.deviceTrustedCertificates = {
            listOf(
                object : Certificate("X.509") {
                    override fun getEncoded(): ByteArray = "ca".toByteArray()
                    override fun verify(key: PublicKey) = Unit
                    override fun verify(key: PublicKey, sigProvider: String?) = Unit
                    override fun getPublicKey(): PublicKey = throw UnsupportedOperationException()
                    override fun toString(): String = "TestCert"
                },
            )
        }
        setup.setupGitCaBundle()
        assertFalse(Files.isSymbolicLink(File(filesDir, "usr/etc/tls").toPath()))
        assertTrue(File(filesDir, "usr/etc/tls/cert.pem").isFile)
        assertFalse(File(outside, "cert.pem").exists())

        // 3. setupGitCoreImpl
        File(filesDir, "usr/etc").deleteRecursively()
        Files.createSymbolicLink(File(filesDir, "usr/etc").toPath(), outside.toPath())
        File(filesDir, "usr/lib").mkdirs()
        Files.createSymbolicLink(File(filesDir, "usr/lib/git-core").toPath(), outside.toPath())
        File(outside, "gitcore-symlinks").writeText("git-add\n")
        setup.setupGitCore()
        assertFalse(Files.isSymbolicLink(File(filesDir, "usr/etc").toPath()))
        assertFalse(Files.isSymbolicLink(File(filesDir, "usr/lib/git-core").toPath()))
        assertEquals("outside-gitconfig", outsideGitconfig.readText())
        assertFalse(File(outside, "git-add").exists())
        assertFalse(outsideGitHelper.canExecute())

        // 4. setupToolSymlinksImpl
        Files.createSymbolicLink(File(filesDir, "usr/bin").toPath(), outside.toPath())
        setup.setupToolSymlinks()
        assertFalse(Files.isSymbolicLink(File(filesDir, "usr/bin").toPath()))
        assertTrue(Files.isSymbolicLink(File(filesDir, "usr/bin/bash").toPath()))
        assertFalse(File(outside, "bash").exists())

        // 5. setupRipgrepVscodeSymlinkImpl
        Files.createSymbolicLink(File(filesDir, "server").toPath(), outside.toPath())
        setup.setupRipgrepVscodeSymlink()
        assertFalse(Files.isSymbolicLink(File(filesDir, "server").toPath()))
        assertTrue(
            Files.isSymbolicLink(
                File(filesDir, "server/vscode-reh/node_modules/@vscode/ripgrep-universal/bin/linux-arm64/rg").toPath(),
            ),
        )
        assertFalse(File(outside, "vscode-reh").exists())

        // 6. setupCopilotAndroidAliasesImpl (redirected ripgrep bin must not be mutated)
        val rgParent = File(filesDir, "server/vscode-reh/node_modules/@vscode/ripgrep-universal").apply { mkdirs() }
        val binDir = File(rgParent, "bin")
        binDir.deleteRecursively()
        val outsideRgBin = File(outside, "rg-bin").apply { mkdirs() }
        File(outsideRgBin, "linux-arm64").mkdirs()
        Files.createSymbolicLink(binDir.toPath(), outsideRgBin.toPath())
        setup.setupCopilotAndroidAliases()
        assertFalse(Files.exists(File(outsideRgBin, "android-arm64").toPath(), LinkOption.NOFOLLOW_LINKS))

        // 7. createNpmWrappersImpl (guards usr/bin and usr/etc/npmrc while keeping .bashrc throughLink=true)
        File(filesDir, "usr/lib/node_modules/npm/bin").mkdirs()
        File(filesDir, "usr/lib/node_modules/npm/bin/npm-cli.js").writeText("// npm")
        File(filesDir, "usr/bin").deleteRecursively()
        Files.createSymbolicLink(File(filesDir, "usr/bin").toPath(), outside.toPath())
        val dotfiles = File(tempDir, "dotfiles").apply { mkdirs() }
        val realBashrc = File(dotfiles, "bashrc").apply { writeText("# user bashrc\n") }
        val realNpmrc = File(dotfiles, "npmrc").apply { writeText("registry=https://example.test/\n") }
        File(filesDir, "home").mkdirs()
        Files.createSymbolicLink(File(filesDir, "home/.bashrc").toPath(), realBashrc.toPath())
        Files.createSymbolicLink(File(filesDir, "home/.npmrc").toPath(), realNpmrc.toPath())
        File(filesDir, "usr/etc").deleteRecursively()
        Files.createSymbolicLink(File(filesDir, "usr/etc").toPath(), outside.toPath())

        setup.createNpmWrappers()

        assertTrue(outsideNpm.isFile, "createNpmWrappers must not delete files inside redirected usr/bin")
        assertTrue(Files.isSymbolicLink(File(filesDir, "home/.bashrc").toPath()), "user .bashrc link must stay a link")
        assertTrue(realBashrc.readText().contains("npm-cli.js"), "user .bashrc must still be updated through its link")
        assertFalse(Files.isSymbolicLink(File(filesDir, "usr/etc").toPath()))
        assertTrue(File(filesDir, "usr/etc/npmrc").isFile)
        assertFalse(File(outside, "npmrc").exists())

        // 8. createBashEnvFileImpl
        Files.createSymbolicLink(File(filesDir, "home/.vscodroid").toPath(), outside.toPath())
        setup.createBashEnvFile()
        assertFalse(Files.isSymbolicLink(File(filesDir, "home/.vscodroid").toPath()))
        assertTrue(File(Environment.getBashEnvPath(context)).isFile)
        assertFalse(File(outside, "bash-env.sh").exists())

        assertEquals("untouched", outsideFile.readText())
    }

    @Test
    fun `ToolchainDerivedFiles refreshTrampolineLinksLocked guards usr libexec tcbin against symlink redirection`() {
        mockkStatic(AssetPackManagerFactory::class)
        every { AssetPackManagerFactory.getInstance(any()) } returns mockk(relaxed = true)

        val outside = File(tempDir, "outside-tcbin").apply { mkdirs() }
        val outsideVictim = File(outside, "stale-user-file").apply { writeText("keep") }
        File(filesDir, "usr/libexec").mkdirs()
        val tcBin = File(filesDir, "usr/libexec/tcbin")
        Files.createSymbolicLink(tcBin.toPath(), outside.toPath())

        val method = ToolchainDerivedFiles::class.java
            .getDeclaredMethod("refreshTrampolineLinksLocked", Set::class.java)
            .apply { isAccessible = true }
        val derived = ToolchainDerivedFiles(ToolchainManager(context))

        // First with empty commands: unlinks symlink without deleting files in outside target.
        method.invoke(derived, emptySet<String>())
        assertFalse(Files.isSymbolicLink(tcBin.toPath()))
        assertTrue(outsideVictim.isFile)

        // Then with commands over a redirected usr/libexec/tcbin: unlinks symlink, creates real dir, links inside filesDir.
        Files.createSymbolicLink(tcBin.toPath(), outside.toPath())
        method.invoke(derived, setOf("xdg-open"))
        assertFalse(Files.isSymbolicLink(tcBin.toPath()))
        assertTrue(tcBin.isDirectory)
        assertTrue(Files.isSymbolicLink(File(tcBin, "xdg-open").toPath()))
        assertFalse(Files.exists(File(outside, "xdg-open").toPath(), LinkOption.NOFOLLOW_LINKS))
        assertTrue(outsideVictim.isFile)
    }

    @Test
    fun `hasUnredirectedParent and setupCopilotExtensionAlias work under non-canonical filesDir`() {
        val realRoot = File(tempDir, "real-app").apply { mkdirs() }
        val realFiles = File(realRoot, "files").apply { mkdirs() }
        val aliasRoot = File(tempDir, "symlinked-app")
        Files.createSymbolicLink(aliasRoot.toPath(), realRoot.toPath())
        val nonCanonicalFilesDir = File(aliasRoot, "files")

        val copilotPack = File(nonCanonicalFilesDir, "${ToolchainDerivedFiles.COPILOT_INSTALL_ROOT}/node_modules/@github/copilot").apply {
            mkdirs()
        }
        File(copilotPack, "package.json").writeText("""{"name":"@github/copilot","version":"1.2.3"}""")
        File(copilotPack, "sdk").mkdirs()
        File(copilotPack, "sdk/index.js").writeText("export {};\n")

        val extensionsDir = File(nonCanonicalFilesDir, "server/vscode-reh/extensions").apply { mkdirs() }
        Files.createSymbolicLink(
            File(extensionsDir, "copilot").toPath(),
            File(ToolchainDerivedFiles.COPILOT_EXTENSION_LINK_TARGET).toPath(),
        )

        val canonicalPackRoot = File(realFiles.canonicalFile, ToolchainDerivedFiles.COPILOT_INSTALL_ROOT)
        assertTrue(
            hasUnredirectedParent(nonCanonicalFilesDir, canonicalPackRoot),
            "canonical child under a non-canonical filesDir must pass hasUnredirectedParent",
        )
        assertFalse(hasUnredirectedParent(nonCanonicalFilesDir, File(nonCanonicalFilesDir, "usr/./libexec/copilot")))
        assertFalse(hasUnredirectedParent(nonCanonicalFilesDir, File(nonCanonicalFilesDir, "usr/../usr/libexec/copilot")))

        setupCopilotExtensionAlias(nonCanonicalFilesDir, "SetupHardeningTest")

        val aliasDir = File(realFiles, "${ToolchainDerivedFiles.COPILOT_INSTALL_ROOT}/node_modules/@github/copilot-android-arm64")
        val aliasManifest = File(aliasDir, "package.json")
        val aliasSdk = File(aliasDir, "sdk")
        assertTrue(aliasDir.isDirectory && !Files.isSymbolicLink(aliasDir.toPath()))
        assertTrue(aliasManifest.isFile && aliasManifest.readText().contains("\"1.2.3\""))
        assertTrue(Files.isSymbolicLink(aliasSdk.toPath()))
        assertEquals("../copilot/sdk", Files.readSymbolicLink(aliasSdk.toPath()).toString())
    }

    @Test
    fun `hasUnredirectedParent and confinedToolchainPath reject dangling ancestor symlinks and ensureUnredirectedDir heals them`() {
        val missingTarget = File(tempDir, "never-created-target")
        val usrDir = File(filesDir, "usr").apply { mkdirs() }
        val danglingAncestor = File(usrDir, "etc")
        Files.createSymbolicLink(danglingAncestor.toPath(), missingTarget.toPath())

        val nestedDir = File(filesDir, "usr/etc/tls")
        assertFalse(
            hasUnredirectedParent(filesDir, nestedDir),
            "dangling ancestor symlink must not pass hasUnredirectedParent",
        )
        assertNull(
            confinedToolchainPath(filesDir, "usr/etc/tls"),
            "dangling ancestor symlink must not pass confinedToolchainPath",
        )
        assertNotNull(
            confinedToolchainPath(filesDir, "usr/etc"),
            "leaf symlink with unredirected parents stays unlinkable in confinedToolchainPath",
        )

        assertTrue(
            ensureUnredirectedDir(filesDir, nestedDir),
            "ensureUnredirectedDir must unlink a dangling ancestor symlink and create real directories",
        )
        assertFalse(Files.isSymbolicLink(danglingAncestor.toPath()))
        assertTrue(danglingAncestor.isDirectory)
        assertTrue(nestedDir.isDirectory && !Files.isSymbolicLink(nestedDir.toPath()))
        assertFalse(missingTarget.exists(), "healing a dangling ancestor symlink must not create its target")

        // Dangling leaf symlink pointing outside usr/ must be rejected by isConfinedUsrTarget.
        val binDir = File(usrDir, "bin").apply { mkdirs() }
        val danglingTarget = File(binDir, "dangling-escape")
        Files.createSymbolicLink(danglingTarget.toPath(), missingTarget.toPath())
        assertFalse(
            isConfinedUsrTarget(filesDir, "usr/bin/dangling-escape"),
            "dangling symlink escaping usr/ must be rejected by isConfinedUsrTarget",
        )

        // A dot segment inside root must not break clean child paths, while a dot segment inside the
        // relative path must be rejected by both hasUnredirectedParent and unlinkRedirectedPath.
        val dotRoot = File(tempDir, "./dot-root-files").apply { mkdirs() }
        val cleanChild = File(dotRoot, "home/.vscodroid")
        assertTrue(hasUnredirectedParent(dotRoot, cleanChild))
        assertTrue(ensureUnredirectedDir(dotRoot, cleanChild))
        assertTrue(cleanChild.isDirectory)

        val linkedSub = File(usrDir, "dot-linked")
        Files.createSymbolicLink(linkedSub.toPath(), missingTarget.toPath())
        assertFalse(
            unlinkRedirectedPath(filesDir, File(filesDir, "usr/./dot-linked")),
            "unlinkRedirectedPath must reject dot segments in the relative path without unlinking",
        )
        assertTrue(Files.isSymbolicLink(linkedSub.toPath()))
    }

    @Test
    fun `repairTruncatedSetupFilesImpl guards redirected home vscodroid and symlinked aside`() {
        val outside = File(tempDir, "outside-repair").apply { mkdirs() }
        val outsideSentinel = File(outside, "bashrc.before-repair").apply { writeText("outside-keep") }
        val homeDir = File(filesDir, "home").apply { mkdirs() }
        val userDataDir = File(homeDir, ".vscodroid")
        Files.createSymbolicLink(userDataDir.toPath(), outside.toPath())

        val cutShort = "# VSCodroid bash configuration\n\n# On-demand toolchain env vars\n" +
            "[ -f \"\$HOME/.vscodroid/toolchain-env.sh\" ] && . \"\$HOME/.vscodroid/toolchain-env.sh\"\n"
        val bashrc = File(homeDir, ".bashrc").apply { writeText(cutShort) }

        val setup = FirstRunSetup(context)
        setup.repairTruncatedSetupFiles()
        FirstRunSetup.takeRepairNotices()

        assertFalse(Files.isSymbolicLink(userDataDir.toPath()), "redirected home/.vscodroid must be unlinked")
        assertTrue(userDataDir.isDirectory)
        val aside = File(userDataDir, "bashrc.before-repair")
        assertTrue(aside.isFile && !Files.isSymbolicLink(aside.toPath()))
        assertEquals(cutShort, aside.readText())
        assertEquals("outside-keep", outsideSentinel.readText(), "outside directory must not be touched")
        assertTrue(bashrc.readText().contains("export PROJECTS_DIR"))

        // Symlinked aside pointing to an outside file with matching bytes must still be replaced with a real file.
        val matchingOutside = File(outside, "matching-aside").apply { writeText(cutShort) }
        assertTrue(aside.delete())
        Files.createSymbolicLink(aside.toPath(), matchingOutside.toPath())
        bashrc.writeText(cutShort)

        setup.repairTruncatedSetupFiles()
        FirstRunSetup.takeRepairNotices()

        assertFalse(Files.isSymbolicLink(aside.toPath()), "symlinked bashrc.before-repair must be replaced")
        assertTrue(aside.isFile && aside.readText() == cutShort)
        assertEquals(cutShort, matchingOutside.readText())
    }

    @Test
    fun `ToolchainDerivedFiles guards envFile, execTable, npm and codex launchers, and git helper dirs`() {
        mockkStatic(AssetPackManagerFactory::class)
        every { AssetPackManagerFactory.getInstance(any()) } returns mockk(relaxed = true)

        val outside = File(tempDir, "outside-derived").apply { mkdirs() }
        val outsideEnv = File(outside, "toolchain-env.sh").apply { writeText("outside-env") }
        val outsideCodex = File(outside, "codex.sh").apply { writeText("outside-codex") }
        val outsideGitHelper = File(outside, "askpass.sh").apply { writeText("#!/bin/sh\necho outside\n") }

        val homeDir = File(filesDir, "home").apply { mkdirs() }
        val userDataDir = File(homeDir, ".vscodroid")
        val manager = ToolchainManager(context)
        val derived = ToolchainDerivedFiles(manager)

        val regenEnv = ToolchainDerivedFiles::class.java
            .getDeclaredMethod("regenerateEnvFileLocked").apply { isAccessible = true }
        val regenExec = ToolchainDerivedFiles::class.java
            .getDeclaredMethod("regenerateExecTableLocked").apply { isAccessible = true }
        val addNpm = ToolchainDerivedFiles::class.java
            .getDeclaredMethod("addNpmRows", LinkedHashMap::class.java).apply { isAccessible = true }
        val addCodex = ToolchainDerivedFiles::class.java
            .getDeclaredMethod("addCodexRows", LinkedHashMap::class.java, JSONArray::class.java, Boolean::class.javaPrimitiveType)
            .apply { isAccessible = true }
        val addGitHelpers = ToolchainDerivedFiles::class.java
            .getDeclaredMethod("addGitHelperRows", LinkedHashMap::class.java, String::class.java, List::class.java)
            .apply { isAccessible = true }

        // 1. Redirected home/.vscodroid must not let readableStateFile or regenerateEnvFileLocked
        // read outside/toolchains.json or touch outside/toolchain-env.sh.
        val outsideState = File(outside, "toolchains.json").apply {
            writeText(
                JSONArray().put(
                    JSONObject()
                        .put("name", "sample")
                        .put("env", JSONObject().put("SAMPLE_HOME", "\$FILESDIR/usr/share/sample")),
                ).toString(),
            )
        }
        Files.createSymbolicLink(userDataDir.toPath(), outside.toPath())
        assertNull(
            manager.readableStateFile(),
            "readableStateFile must refuse to read toolchains.json through redirected home/.vscodroid",
        )
        regenEnv.invoke(derived)
        assertTrue(outsideEnv.isFile && outsideEnv.readText() == "outside-env")
        assertTrue(outsideState.isFile)
        assertTrue(
            Files.isSymbolicLink(userDataDir.toPath()),
            "regenerateEnvFileLocked must keep redirected home/.vscodroid untouched when readableStateFile returns null",
        )

        // 2. settleBlankRecordSync must not mutate or back up blank outside/toolchains.json through a symlink.
        outsideState.writeBytes(ByteArray(32))
        val settleBlank = ToolchainManager::class.java
            .getDeclaredMethod("settleBlankRecordSync").apply { isAccessible = true }
        settleBlank.invoke(manager)
        assertEquals(32, outsideState.length(), "settleBlankRecordSync must not overwrite outside toolchains.json")
        assertTrue(
            outside.listFiles().orEmpty().none { it.name.startsWith("toolchains.json.damaged-") },
            "settleBlankRecordSync must not create damaged backups inside redirected target",
        )

        // 3. writeStateFile unlinks redirected home/.vscodroid and writes inside filesDir without touching outside.
        val sampleState = JSONArray().put(
            JSONObject()
                .put("name", "sample")
                .put("env", JSONObject().put("SAMPLE_HOME", "\$FILESDIR/usr/share/sample")),
        )
        assertTrue(manager.writeStateFile(sampleState))
        assertFalse(Files.isSymbolicLink(userDataDir.toPath()), "writeStateFile must unlink redirected home/.vscodroid")
        assertTrue(manager.stateFile.isFile && !Files.isSymbolicLink(manager.stateFile.toPath()))
        assertEquals(32, outsideState.length(), "writeStateFile must not overwrite outside toolchains.json")

        // 4. regenerateEnvFileLocked replaces or unlinks a symlinked toolchain-env.sh without touching its target.
        Files.createSymbolicLink(manager.envFile.toPath(), outsideEnv.toPath())
        regenEnv.invoke(derived)
        assertFalse(Files.isSymbolicLink(manager.envFile.toPath()))
        assertTrue(manager.envFile.isFile && manager.envFile.readText().contains("SAMPLE_HOME"))
        assertEquals("outside-env", outsideEnv.readText())

        assertTrue(manager.writeStateFile(JSONArray()))
        assertTrue(manager.envFile.delete())
        Files.createSymbolicLink(manager.envFile.toPath(), outsideEnv.toPath())
        regenEnv.invoke(derived)
        assertFalse(pathExistsNoFollow(manager.envFile), "empty-state env cleanup must unlink symlinked toolchain-env.sh")
        assertEquals("outside-env", outsideEnv.readText(), "empty-state env cleanup must not delete symlink target")

        // 5. regenerateExecTableLocked unlinks redirected home/.vscodroid and writes inside filesDir.
        userDataDir.deleteRecursively()
        Files.createSymbolicLink(userDataDir.toPath(), outside.toPath())
        regenExec.invoke(derived)
        assertFalse(Files.isSymbolicLink(userDataDir.toPath()))
        assertTrue(manager.execTable.isFile && !Files.isSymbolicLink(manager.execTable.toPath()))
        assertFalse(File(outside, "toolchain-exec.tsv").exists())

        // 6. ToolchainUninstaller marker dirs resist symlink redirection for writes, clears, and reclaim sweeps.
        val uninstaller = ToolchainUninstaller(manager)
        val outsideReleaseMarker = File(outside, "toolchain_demo").apply { writeText("outside-release") }
        val outsideInstallMarker = File(outside, "toolchain_demo.json").apply { writeText("""{"name":"demo"}""") }

        Files.createSymbolicLink(manager.packReleaseMarkerDir.toPath(), outside.toPath())
        uninstaller.clearPackReleaseMarker("toolchain_demo")
        assertFalse(Files.isSymbolicLink(manager.packReleaseMarkerDir.toPath()))
        assertEquals("outside-release", outsideReleaseMarker.readText(), "clearPackReleaseMarker must not delete outside files")

        Files.createSymbolicLink(manager.packReleaseMarkerDir.toPath(), outside.toPath())
        uninstaller.markPackReleasePending("toolchain_demo")
        assertFalse(Files.isSymbolicLink(manager.packReleaseMarkerDir.toPath()))
        assertTrue(File(manager.packReleaseMarkerDir, "toolchain_demo").isFile)
        assertEquals("outside-release", outsideReleaseMarker.readText(), "markPackReleasePending must not overwrite outside files")

        Files.createSymbolicLink(manager.installMarkerDir.toPath(), outside.toPath())
        uninstaller.reclaimInterruptedInstallsSync()
        assertFalse(Files.isSymbolicLink(manager.installMarkerDir.toPath()))
        assertTrue(outsideInstallMarker.isFile, "reclaimInterruptedInstallsSync must not delete outside json files")

        assertTrue(manager.installMarkerDir.mkdirs())
        val symlinkMarker = File(manager.installMarkerDir, "toolchain_demo.json")
        Files.createSymbolicLink(symlinkMarker.toPath(), outsideInstallMarker.toPath())
        uninstaller.reclaimInterruptedInstallsSync()
        assertFalse(pathExistsNoFollow(symlinkMarker), "reclaimInterruptedInstallsSync must unlink symlinked marker")
        assertTrue(outsideInstallMarker.isFile, "reclaimInterruptedInstallsSync must not delete symlink marker target")

        // 7. addNpmRows guards home/.vscodroid and replaces a symlinked npm.sh even when its target matches body.
        File(filesDir, "usr/lib/node_modules/npm/bin").mkdirs()
        File(filesDir, "usr/lib/node_modules/npm/bin/npm-cli.js").writeText("// npm")
        val npmRows = LinkedHashMap<String, String>()
        addNpm.invoke(derived, npmRows)
        val npmLauncher = File(userDataDir, "npm.sh")
        val expectedNpmBody = npmLauncher.readText()
        val outsideNpmCopy = File(outside, "npm-copy.sh").apply { writeText(expectedNpmBody) }
        assertTrue(npmLauncher.delete())
        Files.createSymbolicLink(npmLauncher.toPath(), outsideNpmCopy.toPath())
        val npmRows2 = LinkedHashMap<String, String>()
        addNpm.invoke(derived, npmRows2)
        assertFalse(Files.isSymbolicLink(npmLauncher.toPath()), "symlinked npm.sh must be replaced even on body match")
        assertTrue(npmLauncher.isFile && npmLauncher.readText() == expectedNpmBody)

        userDataDir.deleteRecursively()
        Files.createSymbolicLink(userDataDir.toPath(), outside.toPath())
        val npmRows3 = LinkedHashMap<String, String>()
        addNpm.invoke(derived, npmRows3)
        assertFalse(Files.isSymbolicLink(userDataDir.toPath()))
        assertTrue(npmLauncher.isFile)
        assertFalse(File(outside, "npm.sh").exists())

        // 8. addCodexRows delete path must not delete outside codex.sh through redirected home/.vscodroid.
        userDataDir.deleteRecursively()
        Files.createSymbolicLink(userDataDir.toPath(), outside.toPath())
        addCodex.invoke(derived, LinkedHashMap<String, String>(), JSONArray(), true)
        assertFalse(Files.isSymbolicLink(userDataDir.toPath()))
        assertTrue(outsideCodex.isFile, "codex cleanup must not delete outside codex.sh")

        // 9. addCodexRows write path guards home/.vscodroid and replaces a symlinked codex.sh even on body match.
        File(filesDir, "usr/libexec/codex/lib").mkdirs()
        File(filesDir, "usr/libexec/codex/lib/codex").writeText("elf")
        val codexInstalled = JSONArray().put(JSONObject().put("name", "codex"))
        Files.createSymbolicLink(userDataDir.toPath(), outside.toPath())
        val codexRows = LinkedHashMap<String, String>()
        addCodex.invoke(derived, codexRows, codexInstalled, true)
        val codexLauncher = File(userDataDir, "codex.sh")
        assertFalse(Files.isSymbolicLink(userDataDir.toPath()))
        assertTrue(codexLauncher.isFile && !Files.isSymbolicLink(codexLauncher.toPath()))
        assertEquals("outside-codex", outsideCodex.readText())

        val expectedCodexBody = codexLauncher.readText()
        val outsideCodexCopy = File(outside, "codex-copy.sh").apply { writeText(expectedCodexBody) }
        assertTrue(codexLauncher.delete())
        Files.createSymbolicLink(codexLauncher.toPath(), outsideCodexCopy.toPath())
        addCodex.invoke(derived, LinkedHashMap<String, String>(), codexInstalled, true)
        assertFalse(Files.isSymbolicLink(codexLauncher.toPath()), "symlinked codex.sh must be replaced even on body match")
        assertTrue(codexLauncher.isFile && codexLauncher.readText() == expectedCodexBody)

        // 10. addGitHelperRows guards redirected git dist directory and symlinked scripts without mutating targets.
        val gitExtDir = File(filesDir, "server/vscode-reh/extensions/git").apply { mkdirs() }
        val gitDistLink = File(gitExtDir, "dist")
        Files.createSymbolicLink(gitDistLink.toPath(), outside.toPath())
        val gitRows = LinkedHashMap<String, String>()
        @Suppress("UNCHECKED_CAST")
        val served = addGitHelpers.invoke(
            derived,
            gitRows,
            "server/vscode-reh/extensions/git/dist",
            listOf("askpass.sh"),
        ) as Set<String>
        assertTrue(served.isEmpty(), "redirected git helper dist must not register rows")
        assertFalse(Files.isSymbolicLink(gitDistLink.toPath()), "redirected git helper dist symlink must be unlinked")
        assertTrue(outsideGitHelper.isFile && !Files.isSymbolicLink(outsideGitHelper.toPath()))
        assertFalse(File(outside, "askpass.sh.script").exists(), "outside helper script must not be renamed")

        // Under a real dist dir, a symlinked askpass.sh must not be renamed to askpass.sh.script.
        assertTrue(gitDistLink.mkdirs())
        val symlinkedHelper = File(gitDistLink, "askpass.sh")
        Files.createSymbolicLink(symlinkedHelper.toPath(), outsideGitHelper.toPath())
        @Suppress("UNCHECKED_CAST")
        val servedFromLink = addGitHelpers.invoke(
            derived,
            LinkedHashMap<String, String>(),
            "server/vscode-reh/extensions/git/dist",
            listOf("askpass.sh"),
        ) as Set<String>
        assertTrue(servedFromLink.isEmpty(), "symlinked helper script must not be served without a real .script file")
        assertFalse(
            pathExistsNoFollow(File(gitDistLink, "askpass.sh.script")),
            "symlinked askpass.sh must not be renamed into askpass.sh.script",
        )
        assertTrue(outsideGitHelper.isFile)
    }

    @Test
    fun `startRemovePack guards redirected packReleaseMarkerDir before deleting marker`() {
        val pack = "toolchain_sample_release"
        val outside = File(tempDir, "outside-release").apply { mkdirs() }
        val outsideMarker = File(outside, pack).apply { writeText("keep-outside") }

        val task = mockk<Task<Void>>(relaxed = true)
        every { task.isSuccessful } returns true
        every { task.addOnSuccessListener(any()) } returns task
        every { task.addOnFailureListener(any()) } returns task
        every { task.addOnCompleteListener(any<Executor>(), any<OnCompleteListener<Void>>()) } answers {
            val executor = firstArg<Executor>()
            val listener = secondArg<OnCompleteListener<Void>>()
            executor.execute { listener.onComplete(task) }
            task
        }
        val packManager = mockk<AssetPackManager>(relaxed = true)
        every { packManager.removePack(pack) } returns task
        mockkStatic(AssetPackManagerFactory::class)
        every { AssetPackManagerFactory.getInstance(any()) } returns packManager

        val manager = ToolchainManager(context)
        manager.packReleaseMarkerDir.parentFile?.mkdirs()
        Files.createSymbolicLink(manager.packReleaseMarkerDir.toPath(), outside.toPath())

        val generation = synchronized(ToolchainManager.packOperationLock) {
            ToolchainManager.nextPackReleaseGeneration.incrementAndGet().also {
                ToolchainManager.packReleaseGenerations[pack] = it
            }
        }
        try {
            manager.startRemovePackInternal(pack, generation)
        } finally {
            synchronized(ToolchainManager.packOperationLock) {
                ToolchainManager.packReleaseGenerations.remove(pack)
                ToolchainManager.packRemovalsInFlight.remove(pack)
            }
        }

        assertFalse(
            Files.isSymbolicLink(manager.packReleaseMarkerDir.toPath()),
            "startRemovePack must unlink redirected packReleaseMarkerDir",
        )
        assertTrue(outsideMarker.isFile, "startRemovePack must not delete files inside redirected target")
        assertEquals("keep-outside", outsideMarker.readText())
    }

    @Test
    @Timeout(5)
    fun `readableState refuses leaf symlink, directory, and FIFO without blocking`() {
        mockkStatic(AssetPackManagerFactory::class)
        every { AssetPackManagerFactory.getInstance(any()) } returns mockk(relaxed = true)

        val outside = File(tempDir, "outside-state").apply { mkdirs() }
        val outsideJson = File(outside, "toolchains.json").apply { writeText("""[{"name":"ruby"}]""") }
        val manager = ToolchainManager(context)
        manager.stateFile.parentFile?.mkdirs()

        // Leaf symlink to valid JSON must be rejected.
        Files.createSymbolicLink(manager.stateFile.toPath(), outsideJson.toPath())
        assertNull(manager.readableStateFile(), "readableState must reject a leaf symlink")
        Files.delete(manager.stateFile.toPath())

        // Directory at stateFile must be rejected.
        assertTrue(manager.stateFile.mkdirs())
        assertNull(manager.readableStateFile(), "readableState must reject a directory")
        assertTrue(manager.stateFile.delete())

        // FIFO at stateFile must return null without blocking.
        createFifo(manager.stateFile)
        assertNull(manager.readableStateFile(), "readableState must reject a FIFO without blocking")
    }

    @Test
    @Timeout(5)
    fun `installMarker guards protect deleteInstallMarker, installIsPending, and reclaimInterruptedInstallsSync`() {
        mockkStatic(AssetPackManagerFactory::class)
        every { AssetPackManagerFactory.getInstance(any()) } returns mockk(relaxed = true)

        val outside = File(tempDir, "outside-markers").apply { mkdirs() }
        val outsideMarker = File(outside, "toolchain_ruby.json").apply {
            writeText("""{"name":"ruby","installId":"outside-id"}""")
        }
        val manager = ToolchainManager(context)
        val uninstaller = ToolchainUninstaller(manager)
        manager.stateFile.parentFile?.mkdirs()
        manager.stateFile.writeText("""[{"name":"ruby","installId":"outside-id"}]""")

        // Redirected installMarkerDir: getIncompleteToolchains ignores outside markers, deleteInstallMarker unlinks dir.
        Files.createSymbolicLink(manager.installMarkerDir.toPath(), outside.toPath())
        assertTrue(
            manager.getIncompleteToolchains().isEmpty(),
            "installIsPending must ignore markers under redirected toolchain-installing",
        )
        assertFalse(manager.deleteInstallMarker("toolchain_ruby"))
        assertFalse(Files.isSymbolicLink(manager.installMarkerDir.toPath()))
        assertTrue(outsideMarker.isFile, "deleteInstallMarker must not delete outside files")

        // Real installMarkerDir with leaf symlink pointing to matching installId must not follow symlink.
        assertTrue(manager.installMarkerDir.mkdirs())
        val symlinkMarker = manager.installMarkerFile("toolchain_ruby")
        Files.createSymbolicLink(symlinkMarker.toPath(), outsideMarker.toPath())
        assertEquals(
            listOf("toolchain_ruby"),
            manager.getIncompleteToolchains(),
            "leaf symlink marker must not be trusted as matching committed installId",
        )
        assertTrue(manager.deleteInstallMarker("toolchain_ruby"))
        assertFalse(pathExistsNoFollow(symlinkMarker))
        assertTrue(outsideMarker.isFile, "deleteInstallMarker must unlink leaf symlink without deleting target")

        // FIFO at installMarkerFile must neither hang installIsPending nor reclaimInterruptedInstallsSync.
        val fifoMarker = manager.installMarkerFile("toolchain_java")
        createFifo(fifoMarker)
        assertEquals(listOf("toolchain_java"), manager.getIncompleteToolchains())
        uninstaller.reclaimInterruptedInstallsSync()
        assertFalse(pathExistsNoFollow(fifoMarker), "reclaimInterruptedInstallsSync must remove FIFO marker without blocking")
    }

    @Test
    fun `profile helpers fail closed on dangling or symlinked profiles and never mutate outside manifests`() {
        val outside = File(tempDir, "outside-profiles").apply { mkdirs() }
        val outsideWork = File(outside, "work").apply { mkdirs() }
        val oldExt = "vscodroid.test-1.0.0"
        val newExt = "vscodroid.test-2.0.0"
        val extensionsDir = File(filesDir, "home/.vscodroid/extensions").apply { mkdirs() }
        val originalManifest = JSONArray().put(
            JSONObject().apply {
                put("identifier", JSONObject().put("id", "vscodroid.test"))
                put("version", "1.0.0")
                put("relativeLocation", oldExt)
                put("location", JSONObject().put("path", File(extensionsDir, oldExt).absolutePath))
            },
        ).toString()
        val outsideManifest = File(outsideWork, "extensions.json").apply { writeText(originalManifest) }
        val setup = FirstRunSetup(context)
        val profilesDir = File(filesDir, "home/.vscodroid/data/User/profiles")
        profilesDir.parentFile?.mkdirs()

        // 1. Dangling symlink at profilesDir must fail closed (null, not emptySet).
        Files.createSymbolicLink(profilesDir.toPath(), File(tempDir, "missing-profiles").toPath())
        assertNull(setup.otherProfilesExtensionDirs(), "dangling profilesDir symlink must fail closed")
        Files.delete(profilesDir.toPath())

        // 2. Symlinked profilesDir -> outside must fail closed and not rewrite outside manifest.
        Files.createSymbolicLink(profilesDir.toPath(), outside.toPath())
        assertNull(setup.otherProfilesExtensionDirs(), "symlinked profilesDir must fail closed")
        setup.repointOwnExtensionsInProfiles(extensionsDir, listOf(newExt), listOf(oldExt), listOf(newExt))
        assertEquals(originalManifest, outsideManifest.readText(), "repoint must not rewrite manifest under symlinked profilesDir")
        Files.delete(profilesDir.toPath())

        // 3. Symlinked profile dir under real profilesDir must fail closed and not rewrite outside manifest.
        assertTrue(profilesDir.mkdirs())
        val linkedProfile = File(profilesDir, "work")
        Files.createSymbolicLink(linkedProfile.toPath(), outsideWork.toPath())
        assertNull(setup.otherProfilesExtensionDirs(), "symlinked profile directory must fail closed")
        setup.repointOwnExtensionsInProfiles(extensionsDir, listOf(newExt), listOf(oldExt), listOf(newExt))
        assertEquals(originalManifest, outsideManifest.readText(), "repoint must skip symlinked profile directory")
        Files.delete(linkedProfile.toPath())

        // 4. Symlinked or dangling extensions.json inside a real profile must fail closed and not rewrite target.
        assertTrue(linkedProfile.mkdirs())
        val linkedManifest = File(linkedProfile, "extensions.json")
        Files.createSymbolicLink(linkedManifest.toPath(), outsideManifest.toPath())
        assertNull(setup.otherProfilesExtensionDirs(), "symlinked profile extensions.json must fail closed")
        setup.repointOwnExtensionsInProfiles(extensionsDir, listOf(newExt), listOf(oldExt), listOf(newExt))
        assertEquals(originalManifest, outsideManifest.readText(), "repoint must skip symlinked profile extensions.json")
        Files.delete(linkedManifest.toPath())

        Files.createSymbolicLink(linkedManifest.toPath(), File(tempDir, "missing-manifest.json").toPath())
        assertNull(setup.otherProfilesExtensionDirs(), "dangling profile extensions.json symlink must fail closed")
    }

    @Test
    fun `setupGitCoreImpl validates gitcore-symlinks entries as single path segments`() {
        val nativeLibDir = File(tempDir, "native-gitcore").apply { mkdirs() }
        File(nativeLibDir, "libgit.so").writeText("elf")
        File(nativeLibDir, "libgit-remote-curl.so").writeText("elf")
        every { context.applicationInfo } returns ApplicationInfo().apply {
            this.nativeLibraryDir = nativeLibDir.absolutePath
        }

        val gitCore = File(filesDir, "usr/lib/git-core").apply { mkdirs() }
        val absTarget = File(tempDir, "abs-link")
        File(gitCore, "gitcore-symlinks").writeText(
            listOf(
                "git-add",
                "  git-commit  ",
                "../escape-link",
                absTarget.absolutePath,
                "nested/sub-link",
                ".",
                "..",
                "bad\\backslash",
            ).joinToString("\n", postfix = "\n"),
        )

        FirstRunSetup(context).setupGitCore()

        assertTrue(Files.isSymbolicLink(File(gitCore, "git-add").toPath()))
        assertTrue(Files.isSymbolicLink(File(gitCore, "git-commit").toPath()))
        assertFalse(pathExistsNoFollow(File(filesDir, "usr/lib/escape-link")))
        assertFalse(pathExistsNoFollow(absTarget))
        assertFalse(pathExistsNoFollow(File(gitCore, "nested/sub-link")))
        assertFalse(pathExistsNoFollow(File(gitCore, "bad\\backslash")))
    }

    @Test
    @Timeout(5)
    fun `createStorageSymlinksImpl and createNpmWrappersImpl guard redirected home and non-regular npmrc`() {
        val outside = File(tempDir, "outside-home").apply { mkdirs() }
        val outsideProjectsLink = File(outside, "projects")
        val oldTarget = File(tempDir, "old-projects").apply { mkdirs() }
        Files.createSymbolicLink(outsideProjectsLink.toPath(), oldTarget.toPath())
        val outsideNpmrc = File(outside, ".npmrc").apply { writeText("registry=https://outside.test/\n") }

        val externalProjects = File(tempDir, "external/projects").apply { mkdirs() }
        assertTrue(externalProjects.isDirectory)

        val homeDir = File(filesDir, "home")
        Files.createSymbolicLink(homeDir.toPath(), outside.toPath())

        val setup = FirstRunSetup(context)
        setup.createStorageSymlinksImpl()

        assertFalse(Files.isSymbolicLink(homeDir.toPath()), "createStorageSymlinksImpl must unlink redirected home")
        assertEquals(
            oldTarget.toPath(),
            Files.readSymbolicLink(outsideProjectsLink.toPath()),
            "createStorageSymlinksImpl must not repoint symlinks inside redirected home",
        )

        // Redirected home in non-linked .npmrc branch must be unlinked without mutating outside/.npmrc.
        File(filesDir, "usr/lib/node_modules/npm/bin").mkdirs()
        File(filesDir, "usr/lib/node_modules/npm/bin/npm-cli.js").writeText("// npm")
        Files.createSymbolicLink(homeDir.toPath(), outside.toPath())

        setup.createNpmWrappersImpl()

        assertFalse(Files.isSymbolicLink(homeDir.toPath()), "createNpmWrappersImpl must unlink redirected home")
        assertTrue(File(homeDir, ".npmrc").isFile)
        assertEquals("registry=https://outside.test/\n", outsideNpmrc.readText())

        // Non-regular home/.npmrc (directory, then FIFO) must bail cleanly without throwing or blocking.
        val ownNpmrc = File(homeDir, ".npmrc")
        assertTrue(ownNpmrc.delete())
        assertTrue(ownNpmrc.mkdirs())
        setup.createNpmWrappersImpl()
        assertTrue(ownNpmrc.isDirectory, "directory at home/.npmrc must be left untouched without throwing")
        assertTrue(ownNpmrc.delete())

        createFifo(ownNpmrc)
        setup.createNpmWrappersImpl()
        assertTrue(pathExistsNoFollow(ownNpmrc) && !ownNpmrc.isFile, "FIFO at home/.npmrc must not block or be opened")
    }

    @Test
    @Timeout(5)
    fun `launch-repair and setup file readers do not block on FIFOs or crash on directories`() {
        val setup = FirstRunSetup(context)
        val homeDir = File(filesDir, "home").apply { mkdirs() }

        // 1. setupGitCaBundleImpl marker FIFO
        val tlsDir = File(filesDir, "usr/etc/tls").apply { mkdirs() }
        val bundle = File(tlsDir, "cert.pem").apply { writeText("existing-cert") }
        val caMarker = File(tlsDir, ".user-ca-fingerprint")
        createFifo(caMarker)
        setup.systemCaCertificateDirs = emptyList()
        setup.deviceTrustedCertificates = {
            listOf(
                object : Certificate("X.509") {
                    override fun getEncoded(): ByteArray = "ca".toByteArray()
                    override fun verify(key: PublicKey) = Unit
                    override fun verify(key: PublicKey, sigProvider: String?) = Unit
                    override fun getPublicKey(): PublicKey = throw UnsupportedOperationException()
                    override fun toString(): String = "TestCert"
                },
            )
        }
        setup.setupGitCaBundle()
        assertTrue(bundle.isFile && caMarker.isFile, "CA bundle rebuild must replace FIFO marker without blocking")

        // 2. setupGitCoreImpl gitconfig FIFO and directory
        val gitconfig = File(filesDir, "usr/etc/gitconfig")
        createFifo(gitconfig)
        setup.setupGitCore()
        assertTrue(gitconfig.isFile, "setupGitCore must replace FIFO gitconfig without blocking")
        assertTrue(gitconfig.delete() && gitconfig.mkdirs())
        setup.setupGitCore()
        assertTrue(gitconfig.isDirectory, "setupGitCore must not crash when gitconfig is a directory")

        // 3. .bashrc FIFO across createNpmWrappersImpl, ensureToolchainEnvSourcingImpl, ensurePromptFixImpl, ensureStartupDirGuardImpl
        File(filesDir, "usr/lib/node_modules/npm/bin").mkdirs()
        File(filesDir, "usr/lib/node_modules/npm/bin/npm-cli.js").writeText("// npm")
        val bashrc = File(homeDir, ".bashrc")
        createFifo(bashrc)
        setup.createNpmWrappersImpl()
        setup.ensureToolchainEnvSourcingImpl()
        setup.ensurePromptFixImpl()
        setup.ensureStartupDirGuardImpl()
        assertTrue(pathExistsNoFollow(bashrc) && !bashrc.isFile)

        // 4. dropDeviceLinesFromLinkedNpmrc pointing to a FIFO
        val fifoNpmTarget = File(tempDir, "fifo-npmrc")
        createFifo(fifoNpmTarget)
        val linkedNpmrc = File(homeDir, ".npmrc-fifo-link")
        Files.createSymbolicLink(linkedNpmrc.toPath(), fifoNpmTarget.toPath())
        setup.dropDeviceLinesFromLinkedNpmrc(linkedNpmrc)
        assertTrue(Files.isSymbolicLink(linkedNpmrc.toPath()))

        // 5. ensurePipConfigImpl with FIFO and directory at home/.pip/pip.conf
        every { assets.list("usr/lib") } returns arrayOf("libpython3.14.so", "libcrypto.so.3")
        val pipConf = File(homeDir, ".pip/pip.conf")
        createFifo(pipConf)
        setup.ensurePipConfigImpl()
        assertTrue(pathExistsNoFollow(pipConf) && !pipConf.isFile, "FIFO pip.conf must be skipped without blocking")
        assertTrue(pipConf.delete() && pipConf.mkdirs())
        setup.ensurePipConfigImpl()
        assertTrue(pipConf.isDirectory, "directory pip.conf must be skipped without overwriting")

        // 6. SetupSettingsMigrator FIFO guards (refreshSettings, migrateSettingsToMachinePathImpl, withdrawRestoredEngineConsentImpl)
        val machineSettings = File(Environment.getMachineSettingsPath(context))
        createFifo(machineSettings)
        setup.refreshSettings(machineSettings)
        setup.withdrawRestoredEngineConsentImpl()
        assertTrue(machineSettings.delete())

        val legacySettings = setup.legacySettingsFile()
        createFifo(legacySettings)
        setup.migrateSettingsToMachinePathImpl()
        assertFalse(machineSettings.exists(), "FIFO legacy settings.json must not be migrated or block")

        // 7. FirstRunExtensionInstaller FIFO and symlink guards (manifestEntryFor, reconcileExtensionsManifestImpl)
        val extDir = File(filesDir, "home/.vscodroid/extensions").apply { mkdirs() }
        val sampleExt = File(extDir, "vscodroid.fifo-1.0.0").apply { mkdirs() }
        val pkgFifo = File(sampleExt, "package.json")
        createFifo(pkgFifo)
        assertNull(setup.manifestEntryFor(extDir, sampleExt.name), "FIFO package.json must return null without blocking")
        assertTrue(pkgFifo.delete())

        val outsidePkg = File(tempDir, "outside-pkg.json").apply {
            writeText("""{"publisher":"vscodroid","name":"fifo","version":"1.0.0"}""")
        }
        Files.createSymbolicLink(pkgFifo.toPath(), outsidePkg.toPath())
        assertNull(setup.manifestEntryFor(extDir, sampleExt.name), "symlinked package.json must return null")

        val manifestFifo = File(extDir, "extensions.json")
        createFifo(manifestFifo)
        setup.reconcileExtensionsManifestImpl(manifestFifo, extDir, emptyArray(), emptyList(), emptyList())
        assertTrue(pathExistsNoFollow(manifestFifo) && !manifestFifo.isFile)
        assertTrue(manifestFifo.delete())

        val outsideManifest = File(tempDir, "outside-extensions.json").apply { writeText("[]") }
        Files.createSymbolicLink(manifestFifo.toPath(), outsideManifest.toPath())
        setup.reconcileExtensionsManifestImpl(manifestFifo, extDir, emptyArray(), emptyList(), emptyList())
        assertTrue(Files.isSymbolicLink(manifestFifo.toPath()), "symlinked extensions.json must not be reconciled")
    }

    @Test
    fun `ToolchainDerivedFiles validates paths, interpreters, exec-table delimiters, and trampoline command names`() {
        mockkStatic(AssetPackManagerFactory::class)
        every { AssetPackManagerFactory.getInstance(any()) } returns mockk(relaxed = true)

        val manager = ToolchainManager(context)
        val derived = ToolchainDerivedFiles(manager)
        val elfHeader = byteArrayOf(0x7F, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte()) + ByteArray(64)

        fun writeElf(rel: String) = File(filesDir, rel).apply {
            parentFile?.mkdirs()
            writeBytes(elfHeader)
        }

        writeElf("usr/bin/ruby")
        writeElf("usr/bin/goodbin")
        val gemScript = File(filesDir, "usr/bin/gem").apply {
            parentFile?.mkdirs()
            writeText("#!/usr/bin/env ruby\n")
        }
        assertTrue(gemScript.isFile)

        // 1. Unsafe interpreter, scriptPath, binary relPath, scriptName, env delimiters, and GEM_HOME delimiters are rejected.
        val state = JSONArray().apply {
            put(
                JSONObject().apply {
                    put("name", "ruby")
                    put("installRoot", "usr/lib/ruby")
                    put(
                        "binaries",
                        JSONArray().apply {
                            put("usr/bin/ruby")
                            put("usr/bin/goodbin")
                            put("usr/bin/bad\"$(id)")
                            put("../outside/evil")
                            put("usr/bin/bad\tbin")
                            put("usr/bin/bad\rbin")
                        },
                    )
                    put(
                        "env",
                        JSONObject().apply {
                            put("GOOD_VAR", "\$FILESDIR/usr/lib/ruby")
                            put("TAB_VAL", "a\tb")
                            put("CR_VAL", "a\rb")
                            put("GEM_HOME", "\$HOME/.gem\tbad")
                        },
                    )
                    put(
                        "scriptWrappers",
                        JSONObject().apply {
                            put("interpreter", "ruby")
                            put(
                                "scripts",
                                JSONObject().apply {
                                    put("gem", "usr/bin/gem")
                                    put("../escape-script", "usr/bin/gem")
                                    put("bad\rscript", "usr/bin/gem")
                                    put("badpath", "usr/bin/x\";id#")
                                    put("relpath", "../outside/script")
                                },
                            )
                        },
                    )
                },
            )
            put(
                JSONObject().apply {
                    put("name", "badinterp")
                    put("binaries", JSONArray().put("usr/bin/ruby"))
                    put("env", JSONObject())
                    put(
                        "scriptWrappers",
                        JSONObject().apply {
                            put("interpreter", "ruby; id")
                            put("scripts", JSONObject().put("helper", "usr/bin/gem"))
                        },
                    )
                },
            )
        }
        assertTrue(manager.writeStateFile(state))
        manager.regenerateDerivedFiles()

        val envText = manager.envFile.readText()
        assertTrue(envText.contains("function goodbin "), "valid binary wrapper must be emitted:\n$envText")
        assertTrue(envText.contains("function gem { ruby "), "valid script wrapper must be emitted:\n$envText")
        assertFalse(envText.contains("\$(id)"), "unsafe binary path must not reach toolchain-env.sh:\n$envText")
        assertFalse(envText.contains("outside/evil"), "non-usr binary path must not reach toolchain-env.sh:\n$envText")
        assertFalse(envText.contains("x\";id#"), "unsafe scriptPath must not reach toolchain-env.sh:\n$envText")
        assertFalse(envText.contains("ruby; id"), "unsafe interpreter must not reach toolchain-env.sh:\n$envText")
        assertFalse(envText.contains("function helper "), "script under unsafe interpreter must be skipped:\n$envText")

        val tableLines = manager.execTable.readLines()
        assertTrue(tableLines.any { it.startsWith("\tGOOD_VAR\t") }, "valid env row must be emitted")
        assertTrue(tableLines.none { it.contains("TAB_VAL") || it.contains("CR_VAL") }, "env values with tab or CR must be rejected")
        assertTrue(tableLines.any { it.startsWith("goodbin\t") }, "valid binary row must be emitted")
        assertTrue(tableLines.any { it.startsWith("gem\t") }, "valid script row must be emitted")
        assertTrue(tableLines.none { it.contains("escape-script") || it.contains("bad\r") || it.contains("bad\t") })
        assertFalse(pathExistsNoFollow(File(filesDir, "usr/libexec/escape-script")))

        // 2. Unreadable state carry-over refuses non-single-segment command names.
        manager.execTable.writeText(
            listOf("../carry-escape", "${filesDir.absolutePath}/usr/bin/ruby").joinToString("\t") + "\n" +
                "ruby\t${filesDir.absolutePath}/usr/bin/ruby\n",
        )
        manager.stateFile.writeText("[{broken")
        manager.regenerateDerivedFiles()
        assertTrue(manager.execTable.readLines().none { it.startsWith("../carry-escape\t") })
        assertFalse(pathExistsNoFollow(File(filesDir, "usr/libexec/carry-escape")))

        // 3. refreshTrampolineLinksLocked rejects unsafe command names directly.
        val refresh = ToolchainDerivedFiles::class.java
            .getDeclaredMethod("refreshTrampolineLinksLocked", Set::class.java)
            .apply { isAccessible = true }
        refresh.invoke(derived, setOf("../escape-direct", "sub/cmd", ".", "..", "goodbin"))
        assertTrue(Files.isSymbolicLink(File(manager.tcBinDir, "goodbin").toPath()))
        assertFalse(pathExistsNoFollow(File(filesDir, "usr/libexec/escape-direct")))
        assertFalse(pathExistsNoFollow(File(manager.tcBinDir, "sub/cmd")))
    }

    @Test
    fun `setupSshDefaultsImpl changes the mode of no linked folder, and stops at a plain file`() {
        val outside = File(tempDir, "outside-ssh").apply { mkdirs() }
        val homeDir = File(filesDir, "home").apply { mkdirs() }
        val sshDir = File(homeDir, ".ssh")
        Files.createSymbolicLink(sshDir.toPath(), outside.toPath())

        val chmodCalls = mutableListOf<Pair<String, Int>>()
        every { Os.chmod(any(), any()) } answers {
            val targetPath = firstArg<String>()
            assertFalse(
                Files.isSymbolicLink(File(targetPath).toPath()),
                "Os.chmod must never be invoked on a symbolic link: $targetPath",
            )
            chmodCalls.add(targetPath to secondArg<Int>())
            Unit
        }

        FirstRunSetup(context).setupSshDefaultsImpl()

        assertTrue(Files.isSymbolicLink(sshDir.toPath()), "a linked home/.ssh is the person's")
        assertEquals(listOf(File(sshDir, "config").absolutePath), chmodCalls.map { it.first })

        // Regular file at home/.ssh must bail before Os.chmod.
        chmodCalls.clear()
        assertTrue(sshDir.delete())
        sshDir.writeText("not-a-dir")
        FirstRunSetup(context).setupSshDefaultsImpl()
        assertTrue(chmodCalls.isEmpty(), "Os.chmod must not run when home/.ssh is not a directory")
    }

    @Test
    @Timeout(5)
    fun `installedServerVersion and ToolchainHttpDownloader guard redirected server and cache download dirs`() {
        mockkStatic(AssetPackManagerFactory::class)
        every { AssetPackManagerFactory.getInstance(any()) } returns mockk(relaxed = true)
        mockkConstructor(StatFs::class)
        every { anyConstructed<StatFs>().availableBytes } returns 8L * 1024 * 1024 * 1024

        val outside = File(tempDir, "outside-cache-redirect").apply { mkdirs() }
        File(outside, "package.json").writeText("""{"version":"1.99.0"}""")
        File(filesDir, "server").mkdirs()
        Files.createSymbolicLink(File(filesDir, "server/vscode-reh").toPath(), outside.toPath())

        assertNull(
            installedServerVersion(filesDir),
            "installedServerVersion must refuse redirected server/vscode-reh symlink",
        )

        // Redirected noBackup/toolchain-download and legacy cache/toolchain-download must be unlinked
        // without deleting aged directories inside outside.
        val agedOutside = File(outside, "toolchain_java-1").apply { mkdirs() }
        File(agedOutside, "keep.txt").writeText("keep")
        assertTrue(agedOutside.setLastModified(System.currentTimeMillis() - 3 * ABANDONED_DOWNLOAD_AGE_MS))

        val downloadRoot = File(noBackupDir, "toolchain-download")
        val legacyDownloadRoot = File(cacheDir, "toolchain-download")
        Files.createSymbolicLink(downloadRoot.toPath(), outside.toPath())
        Files.createSymbolicLink(legacyDownloadRoot.toPath(), outside.toPath())

        val manager = ToolchainManager(context)
        val downloader = ToolchainHttpDownloader(manager)
        downloader.sweepAbandonedDownloadsSync()

        assertFalse(Files.isSymbolicLink(downloadRoot.toPath()), "sweepAbandonedDownloadsSync must unlink redirected download root")
        assertFalse(Files.isSymbolicLink(legacyDownloadRoot.toPath()), "sweepAbandonedDownloadsSync must unlink redirected legacy download root")
        assertTrue(File(agedOutside, "keep.txt").isFile, "sweepAbandonedDownloadsSync must not delete inside outside target")

        // Non-directory noBackup/toolchain-download must cause downloadViaHttp to fail cleanly with STORAGE.
        downloadRoot.writeText("not-a-dir")
        val failed = CountDownLatch(1)
        var failure: ToolchainFailure? = null
        manager.onStateChange = { _, _, _, why, _ ->
            if (why != null) {
                failure = why
                failed.countDown()
            }
        }
        downloader.downloadViaHttp("toolchain_sample_download", "https://github.com/example/x.zip", 1024L, 1024L)
        assertTrue(failed.await(5, TimeUnit.SECONDS), "downloadViaHttp did not report failure")
        assertEquals(ToolchainFailure.STORAGE, failure)
        assertEquals("not-a-dir", downloadRoot.readText())
    }

    @Test
    fun `removeSupersededTree ignores non-single-segment symlink names and cleans valid dangling bin links`() {
        mockkStatic(AssetPackManagerFactory::class)
        every { AssetPackManagerFactory.getInstance(any()) } returns mockk(relaxed = true)

        val oldRoot = File(filesDir, "usr/opt/old-tool").apply { mkdirs() }
        File(oldRoot, "bin").mkdirs()
        val newRoot = File(filesDir, "usr/opt/new-tool").apply { mkdirs() }
        val binDir = File(filesDir, "usr/bin").apply { mkdirs() }
        val nestedDir = File(binDir, "nested").apply { mkdirs() }

        val validDangling = File(binDir, "oldcmd")
        Files.createSymbolicLink(validDangling.toPath(), File(oldRoot, "bin/oldcmd").toPath())
        val nestedDangling = File(nestedDir, "keep-me")
        Files.createSymbolicLink(nestedDangling.toPath(), File(oldRoot, "bin/keep-me").toPath())

        val manager = ToolchainManager(context)
        val uninstaller = ToolchainUninstaller(manager)
        val replaced = JSONObject().apply {
            put("name", "sample")
            put("installRoot", "usr/opt/old-tool")
            put(
                "symlinks",
                JSONObject().apply {
                    put("oldcmd", "usr/opt/old-tool/bin/oldcmd")
                    put("nested/keep-me", "usr/opt/old-tool/bin/keep-me")
                    put("../outside-link", "usr/opt/old-tool/bin/outside")
                },
            )
        }
        val current = JSONObject().apply {
            put("name", "sample")
            put("installRoot", "usr/opt/new-tool")
            put("symlinks", JSONObject())
        }

        uninstaller.removeSupersededTree(replaced, current)

        assertFalse(oldRoot.exists(), "old installRoot must be deleted")
        assertTrue(newRoot.isDirectory)
        assertFalse(pathExistsNoFollow(validDangling), "valid dangling usr/bin symlink must be removed")
        assertTrue(
            pathExistsNoFollow(nestedDangling),
            "non-single-segment symlink key must be rejected by removeSupersededTree",
        )
    }
}
