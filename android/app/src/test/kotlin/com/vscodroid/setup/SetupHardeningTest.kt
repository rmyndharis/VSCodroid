package com.vscodroid.setup

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.res.AssetManager
import android.system.Os
import android.system.StructStat
import com.google.android.play.core.assetpacks.AssetPackManagerFactory
import com.vscodroid.util.Environment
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
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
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
import java.security.PublicKey
import java.security.cert.Certificate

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
        assertFalse(
            !Files.isSymbolicLink(userDataDir.toPath()) && manager.envFile.exists(),
            "regenerateEnvFileLocked must not materialize env from outside/toolchains.json",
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
}
