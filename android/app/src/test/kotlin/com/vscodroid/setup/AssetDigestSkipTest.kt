package com.vscodroid.setup

import android.content.Context
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.res.AssetManager
import com.vscodroid.SourceScan
import com.vscodroid.util.Logger
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Verifies digest-backed asset skip during upgrade, reinstall, and mixed-tree recovery,
 * together with fail-closed manifest parsing, symlink refusal, TOCTOU protection, and
 * build task wiring.
 */
class AssetDigestSkipTest {
    @TempDir
    lateinit var tempDir: File

    private lateinit var filesDir: File
    private lateinit var cacheDir: File

    @BeforeEach
    fun setUp() {
        filesDir = File(tempDir, "files").apply { mkdirs() }
        cacheDir = File(tempDir, "cache").apply { mkdirs() }
        mockkObject(Logger)
        every { Logger.d(any(), any()) } just Runs
        every { Logger.i(any(), any()) } just Runs
        every { Logger.w(any(), any(), any()) } just Runs
        every { Logger.e(any(), any(), any()) } just Runs
    }

    @AfterEach
    fun tearDown() {
        unmockkObject(Logger)
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun sha256Bytes(bytes: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(bytes)

    private fun buildManifest(files: Map<String, ByteArray>): ByteArray {
        val sb = StringBuilder()
        sb.append(AssetDigestManifest.HEADER).append('\n')
        val sorted = files.entries.sortedBy { it.key }
        for ((path, data) in sorted) {
            sb.append(sha256Hex(data)).append('\t').append(data.size).append('\t').append(path).append('\n')
        }
        sb.append(AssetDigestManifest.TRAILER_PREFIX).append(sorted.size).append('\n')
        return sb.toString().toByteArray(Charsets.UTF_8)
    }

    private fun fileKeyOf(file: File): Any? =
        Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS).fileKey()

    private class FakePrefs : SharedPreferences {
        val data = mutableMapOf<String, Any?>()

        override fun getAll(): MutableMap<String, *> = data.toMutableMap()
        override fun getString(key: String?, defValue: String?): String? = data[key] as? String ?: defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? {
            @Suppress("UNCHECKED_CAST")
            return (data[key] as? Set<String>)?.toMutableSet() ?: defValues
        }
        override fun getInt(key: String?, defValue: Int): Int = data[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = data[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = data[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = data[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = key in data
        override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = mutableMapOf<String, Any?>()
            private val removals = mutableSetOf<String>()
            private var clearAll = false

            override fun putString(key: String?, value: String?) = apply { if (key != null) pending[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply {
                if (key != null) pending[key] = values?.toSet()
            }
            override fun putInt(key: String?, value: Int) = apply { if (key != null) pending[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) pending[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) pending[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) pending[key] = value }
            override fun remove(key: String?) = apply { if (key != null) removals += key }
            override fun clear() = apply { clearAll = true }
            override fun commit(): Boolean {
                if (clearAll) data.clear()
                removals.forEach { data.remove(it) }
                data.putAll(pending)
                return true
            }
            override fun apply() {
                commit()
            }
        }
    }

    private inner class Fixture(
        val assetFiles: MutableMap<String, ByteArray>,
        manifestBytes: ByteArray? = buildManifest(assetFiles),
        val versionName: String = "1.14.0",
        val versionCode: Int = 26,
        val lastUpdateTime: Long = 2_000L,
        val usableSpace: Long? = null,
    ) {
        val prefs = FakePrefs()
        val openCalls = mutableListOf<String>()
        val listCalls = mutableListOf<String>()
        val assets: AssetManager = mockk()
        val context: Context = mockk(relaxed = true)

        init {
            val allFiles = LinkedHashMap<String, ByteArray>()
            allFiles.putAll(assetFiles)
            if (manifestBytes != null) {
                allFiles[AssetDigestManifest.ASSET_NAME] = manifestBytes
            }

            val dirChildren = LinkedHashMap<String, MutableSet<String>>()
            dirChildren[""] = linkedSetOf()
            for (path in allFiles.keys) {
                val parts = path.split("/")
                var parent = ""
                for (i in parts.indices) {
                    val child = parts[i]
                    dirChildren.getOrPut(parent) { linkedSetOf() }.add(child)
                    if (i < parts.lastIndex) {
                        parent = if (parent.isEmpty()) child else "$parent/$child"
                        dirChildren.getOrPut(parent) { linkedSetOf() }
                    }
                }
            }

            every { assets.list(any()) } answers {
                val p = firstArg<String>()
                listCalls += p
                dirChildren[p]?.toTypedArray() ?: emptyArray()
            }
            every { assets.open(any()) } answers {
                val p = firstArg<String>()
                openCalls += p
                val bytes = allFiles[p] ?: throw FileNotFoundException("Not a file: $p")
                ByteArrayInputStream(bytes)
            }

            val pm = mockk<PackageManager>(relaxed = true)
            val pkgInfo = mockk<PackageInfo>(relaxed = true).apply {
                this.versionName = this@Fixture.versionName
                this.lastUpdateTime = this@Fixture.lastUpdateTime
            }
            every { pkgInfo.longVersionCode } returns versionCode.toLong()
            @Suppress("DEPRECATION")
            every { pm.getPackageInfo("com.vscodroid", 0) } returns pkgInfo

            val exposedFilesDir: File = if (usableSpace == null) {
                filesDir
            } else {
                val fixedSpace = usableSpace
                object : File(filesDir.path) {
                    override fun getUsableSpace(): Long = fixedSpace
                }
            }

            every { context.filesDir } returns exposedFilesDir
            every { context.cacheDir } returns cacheDir
            every { context.assets } returns assets
            every { context.packageName } returns "com.vscodroid"
            every { context.packageManager } returns pm
            every { context.applicationInfo } returns ApplicationInfo().apply {
                nativeLibraryDir = File(tempDir, "native").apply { mkdirs() }.path
            }
            every { context.getSharedPreferences(any(), any()) } returns prefs
            every { context.getExternalFilesDir(null) } returns File(tempDir, "external")
            SetupStepStrings.stub(context)
        }

        fun markPriorInstall(
            prevVersion: String = "1.13.0",
            prevCode: Int = 25,
            prevUpdateTime: Long = 1_000L,
        ) {
            prefs.data["setup_version"] = prevVersion
            prefs.data["setup_version_code"] = prevCode
            prefs.data["setup_package_update_time"] = prevUpdateTime
        }

        fun totalBytes(): Long = assetFiles.values.sumOf { it.size.toLong() }
        fun serverBytes(): Long = assetFiles.filterKeys { it.startsWith("vscode-reh/") }.values.sumOf { it.size.toLong() }
        fun usrBytes(): Long = assetFiles.filterKeys { it.startsWith("usr/") }.values.sumOf { it.size.toLong() }
        fun extBytes(): Long = assetFiles.filterKeys { it.startsWith("extensions/") }.values.sumOf { it.size.toLong() }
        fun largestBytes(): Long = assetFiles.values.maxOfOrNull { it.size.toLong() } ?: 0L

        fun createSetup(
            assetBytes: Long = totalBytes(),
            largest: Long = largestBytes(),
            usr: Long = usrBytes(),
            ext: Long = extBytes(),
        ): FirstRunSetup = FirstRunSetup(context, assetBytes, largest, usr, ext)
    }

    private fun writeDisk(relPath: String, content: ByteArray): File =
        File(filesDir, relPath).apply {
            parentFile!!.mkdirs()
            writeBytes(content)
        }

    // --- Manifest parsing & fail-closed validation ---

    @Test
    fun `parses valid sorted manifest including zero-byte files and paths with spaces`() {
        val files = linkedMapOf(
            "server.js" to "console.log('hi')\n".toByteArray(),
            "vscode-reh/out/hello world.js" to "export const x = 1;".toByteArray(),
            "usr/lib/python3.12/__init__.py" to ByteArray(0),
            "extensions/vscodroid.test-1.0.0/package.json" to """{"name":"test"}""".toByteArray(),
        )
        val manifest = AssetDigestManifest.parse(ByteArrayInputStream(buildManifest(files)))
        assertNotNull(manifest)
        assertEquals(4, manifest!!.entries.size)
        for ((path, data) in files) {
            val entry = manifest.entries[path]
            assertNotNull(entry, "missing entry for $path")
            assertEquals(data.size.toLong(), entry!!.length)
            assertArrayEquals(sha256Bytes(data), entry.sha256)
        }
        assertTrue("vscode-reh" in manifest.directories)
        assertTrue("vscode-reh/out" in manifest.directories)
        assertTrue("usr/lib/python3.12" in manifest.directories)
        assertTrue("extensions/vscodroid.test-1.0.0" in manifest.directories)
    }

    @Test
    fun `parses valid empty manifest`() {
        val raw = "${AssetDigestManifest.HEADER}\n${AssetDigestManifest.TRAILER_PREFIX}0\n"
        val manifest = AssetDigestManifest.parse(ByteArrayInputStream(raw.toByteArray()))
        assertNotNull(manifest)
        assertTrue(manifest!!.entries.isEmpty())
    }

    @Test
    fun `a launch reads the rows it asks for alone, and still refuses a manifest that was cut`() {
        val files = linkedMapOf(
            "server.js" to "server".toByteArray(),
            "usr/lib/liba.so" to "library".toByteArray(),
            "vscode-reh/out/server-main.js" to "main".toByteArray(),
        )
        val whole = String(buildManifest(files))
        fun parsed(text: String) = AssetDigestManifest.parse(
            ByteArrayInputStream(text.toByteArray()), setOf("server.js", "vscode-reh/out/server-main.js", "xdg-open.js"),
        )

        val manifest = parsed(whole)!!
        assertEquals(setOf("server.js", "vscode-reh/out/server-main.js"), manifest.entries.keys)
        assertArrayEquals(sha256Bytes("main".toByteArray()), manifest.entries.getValue("vscode-reh/out/server-main.js").sha256)
        assertNull(parsed(whole.lines().filterNot { it.endsWith("usr/lib/liba.so") }.joinToString("\n")), "a row short")
        assertNull(parsed(whole.substringBefore(AssetDigestManifest.TRAILER_PREFIX)), "without its end")
    }

    @Test
    fun `rejects missing wrong version truncated malformed duplicate colliding or unsafe manifests`() {
        val h = sha256Hex("abc".toByteArray())
        val goodLine = "$h\t3\tvscode-reh/a.js"
        val invalidPayloads = listOf(
            "",
            "wrong-header\nEND\t0\n",
            "vscodroid-asset-digests-v2\nEND\t0\n",
            "${AssetDigestManifest.HEADER}\n$goodLine\n", // truncated: missing trailer
            "${AssetDigestManifest.HEADER}\n$goodLine\nEND\t2\n", // count mismatch
            "${AssetDigestManifest.HEADER}\n$goodLine\nEND\t1\nextra\n", // trailing junk after END
            "${AssetDigestManifest.HEADER}\n$goodLine\nEND\t1\n\n", // blank line after END
            "${AssetDigestManifest.HEADER}\n\nEND\t0\n", // blank line inside
            "${AssetDigestManifest.HEADER}\n${h.uppercase()}\t3\tvscode-reh/a.js\nEND\t1\n", // uppercase hex
            "${AssetDigestManifest.HEADER}\n${h.dropLast(1)}\t3\tvscode-reh/a.js\nEND\t1\n", // short sha256
            "${AssetDigestManifest.HEADER}\n${"z".repeat(64)}\t3\tvscode-reh/a.js\nEND\t1\n", // non-hex
            "${AssetDigestManifest.HEADER}\n$h\t-1\tvscode-reh/a.js\nEND\t1\n", // negative length
            "${AssetDigestManifest.HEADER}\n$h\t03\tvscode-reh/a.js\nEND\t1\n", // non-canonical leading zero
            "${AssetDigestManifest.HEADER}\n$h\t3\tvscode-reh/a.js\textra\nEND\t1\n", // extra tab column
            "${AssetDigestManifest.HEADER}\n$h\t3\nEND\t1\n", // missing path column
            "${AssetDigestManifest.HEADER}\n$goodLine\n$goodLine\nEND\t2\n", // duplicate path
            "${AssetDigestManifest.HEADER}\n$h\t3\tusr/a\n$h\t3\tusr/a/b\nEND\t2\n", // file+dir collision
            "${AssetDigestManifest.HEADER}\n$h\t3\t../escape\nEND\t1\n", // traversal
            "${AssetDigestManifest.HEADER}\n$h\t3\tvscode-reh/../escape\nEND\t1\n", // nested traversal
            "${AssetDigestManifest.HEADER}\n$h\t3\t/vscode-reh/a.js\nEND\t1\n", // leading slash
            "${AssetDigestManifest.HEADER}\n$h\t3\tvscode-reh/a.js/\nEND\t1\n", // trailing slash
            "${AssetDigestManifest.HEADER}\n$h\t3\tvscode-reh//a.js\nEND\t1\n", // double slash
            "${AssetDigestManifest.HEADER}\n$h\t3\tvscode-reh/./a.js\nEND\t1\n", // dot segment
            "${AssetDigestManifest.HEADER}\n$h\t3\tvscode-reh\\a.js\nEND\t1\n", // backslash
            "${AssetDigestManifest.HEADER}\n$h\t3\tvscode-reh/a\u0000b\nEND\t1\n", // NUL byte
            "${AssetDigestManifest.HEADER}\n$h\t3\tnls/de.json\nEND\t1\n", // disallowed root nls
            "${AssetDigestManifest.HEADER}\n$h\t3\tNOTICE.md\nEND\t1\n", // disallowed notice
            "${AssetDigestManifest.HEADER}\n$h\t3\tasset-digests.tsv\nEND\t1\n", // self reference
            "${AssetDigestManifest.HEADER}\n$h\t3\textensions/bare.json\nEND\t1\n", // bare file under extensions
            "${AssetDigestManifest.HEADER}\n$h\t3\tunknown/file.txt\nEND\t1\n", // unknown root
        )
        for (payload in invalidPayloads) {
            assertNull(
                AssetDigestManifest.parse(ByteArrayInputStream(payload.toByteArray(Charsets.UTF_8))),
                "manifest must be rejected: ${payload.replace("\n", "\\n")}",
            )
        }
        // Invalid UTF-8 bytes must fail closed too.
        val badUtf8 = "${AssetDigestManifest.HEADER}\n$h\t3\tvscode-reh/".toByteArray() +
            byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + "\nEND\t1\n".toByteArray()
        assertNull(AssetDigestManifest.parse(ByteArrayInputStream(badUtf8)))
    }

    // --- Direct fileMatchesDigest checks (TOCTOU, symlinks, NUL corruption, concurrency) ---

    @Test
    fun `fileMatchesDigest verifies content rejects symlinks redirects NUL corruption and mid-read replacement`() {
        val content = "original-content-12345".toByteArray()
        val entry = AssetDigestManifest.Entry(content.size.toLong(), sha256Bytes(content))
        val setup = Fixture(mutableMapOf()).createSetup()

        val good = writeDisk("server/vscode-reh/good.js", content)
        assertTrue(fileMatchesDigest(good, entry, setup::hasUnredirectedParent))

        val emptyEntry = AssetDigestManifest.Entry(0L, sha256Bytes(ByteArray(0)))
        val emptyFile = writeDisk("usr/lib/__init__.py", ByteArray(0))
        assertTrue(fileMatchesDigest(emptyFile, emptyEntry, setup::hasUnredirectedParent))

        // Same-length NUL-filled power-cut corruption must be rejected.
        val nulCorrupt = writeDisk("server/vscode-reh/nul.js", ByteArray(content.size))
        assertFalse(fileMatchesDigest(nulCorrupt, entry, setup::hasUnredirectedParent))

        // Truncated file must be rejected.
        val truncated = writeDisk("server/vscode-reh/short.js", content.copyOf(content.size - 1))
        assertFalse(fileMatchesDigest(truncated, entry, setup::hasUnredirectedParent))

        // Directory at destination must be rejected.
        val dirAtDest = File(filesDir, "server/vscode-reh/dir.js").apply { mkdirs() }
        assertFalse(fileMatchesDigest(dirAtDest, entry, setup::hasUnredirectedParent))

        // Final symlink pointing to identical bytes must NEVER match.
        val externalTarget = File(tempDir, "outside.js").apply { writeBytes(content) }
        val finalLink = File(filesDir, "server/vscode-reh/link.js")
        Files.createSymbolicLink(finalLink.toPath(), externalTarget.toPath())
        assertFalse(fileMatchesDigest(finalLink, entry, setup::hasUnredirectedParent))

        // Redirected parent directory holding identical bytes must NEVER match.
        val externalDir = File(tempDir, "outside-dir").apply {
            mkdirs()
            File(this, "nested.js").writeBytes(content)
        }
        val parentLink = File(filesDir, "server/vscode-reh/redirected")
        Files.createSymbolicLink(parentLink.toPath(), externalDir.toPath())
        assertFalse(fileMatchesDigest(File(parentLink, "nested.js"), entry, setup::hasUnredirectedParent))

        // Mid-check file swap between read and post-read stat must be caught.
        val toctouFile = writeDisk("server/vscode-reh/toctou.js", content)
        val swapped = fileMatchesDigest(toctouFile, entry, setup::hasUnredirectedParent, afterRead = {
            val replacement = File(toctouFile.parentFile, "swap.tmp").apply {
                writeBytes("DIFFERENT-CONTENT-XXXX".toByteArray())
            }
            assertTrue(replacement.renameTo(toctouFile))
        })
        assertFalse(swapped, "file replaced mid-verification must not be skipped")

        // Mid-check replacement by symlink must be caught.
        val toctouLink = writeDisk("server/vscode-reh/toctou-link.js", content)
        val swappedToLink = fileMatchesDigest(toctouLink, entry, setup::hasUnredirectedParent, afterRead = {
            assertTrue(toctouLink.delete())
            Files.createSymbolicLink(toctouLink.toPath(), externalTarget.toPath())
        })
        assertFalse(swappedToLink, "file swapped to symlink mid-verification must not be skipped")

        // VerifiedParentDir fast path: matches valid regular file, catches mid-read parent replacement.
        val verifiedDir = File(filesDir, "server/vscode-reh/verified-sub").apply { mkdirs() }
        val verifiedFile = File(verifiedDir, "ok.js").apply { writeBytes(content) }
        val parentAttrs = readNoFollowAttributes(verifiedDir.toPath())!!
        val verifiedParent = VerifiedParentDir(verifiedDir.toPath(), parentAttrs.fileKey())
        assertTrue(
            fileMatchesDigest(
                verifiedFile,
                entry,
                setup::hasUnredirectedParent,
                verifiedParent = verifiedParent,
            ),
        )
        val parentSwapped = fileMatchesDigest(
            verifiedFile,
            entry,
            setup::hasUnredirectedParent,
            verifiedParent = verifiedParent,
            afterRead = {
                val moved = File(filesDir, "server/vscode-reh/verified-sub-moved")
                assertTrue(verifiedDir.renameTo(moved))
                Files.createSymbolicLink(verifiedDir.toPath(), externalDir.toPath())
            },
        )
        assertFalse(parentSwapped, "parent swapped to symlink mid-verification must not be skipped")
    }

    @Test
    fun `fileMatchesDigest serializes with concurrent writeAtomically on the same destination`() {
        val oldBytes = "old-content-same-len!".toByteArray()
        val newBytes = "new-content-same-len!".toByteArray()
        val oldEntry = AssetDigestManifest.Entry(oldBytes.size.toLong(), sha256Bytes(oldBytes))
        val target = writeDisk("usr/lib/libexec_preload.so", oldBytes)
        val setup = Fixture(mutableMapOf()).createSetup()

        val insideWrite = CountDownLatch(1)
        val releaseWrite = CountDownLatch(1)
        val pool = Executors.newSingleThreadExecutor()
        try {
            val writer = pool.submit {
                writeAtomically(target, throughLink = false) { out ->
                    insideWrite.countDown()
                    assertTrue(releaseWrite.await(5, TimeUnit.SECONDS))
                    out.write(newBytes)
                }
            }
            assertTrue(insideWrite.await(5, TimeUnit.SECONDS))
            val checker = Executors.newSingleThreadExecutor()
            try {
                val parentDir = target.parentFile!!
                val verifiedParent = VerifiedParentDir(
                    parentDir.toPath(),
                    readNoFollowAttributes(parentDir.toPath())?.fileKey(),
                )
                val checkFuture = checker.submit<Boolean> {
                    fileMatchesDigest(
                        target,
                        oldEntry,
                        setup::hasUnredirectedParent,
                        verifiedParent = verifiedParent,
                    )
                }
                Thread.sleep(50)
                assertFalse(checkFuture.isDone, "digest check must wait on destination write lock")
                releaseWrite.countDown()
                writer.get(5, TimeUnit.SECONDS)
                assertFalse(
                    checkFuture.get(5, TimeUnit.SECONDS),
                    "after writer replaces file with new bytes, digest check for old bytes must fail",
                )
            } finally {
                checker.shutdownNow()
            }
        } finally {
            releaseWrite.countDown()
            pool.shutdownNow()
        }
    }

    // --- End-to-end FirstRunSetup upgrade / reinstall / recovery decision table ---

    @Test
    fun `upgrade skips unchanged assets without opening APK streams and rewrites changed truncated missing and runtime-patched files`() {
        val unchangedServer = "const unchanged = true;\n".repeat(100).toByteArray()
        val sameLenOld = "version=1.13.0;flag=AAAA".toByteArray()
        val sameLenNew = "version=1.14.0;flag=BBBB".toByteArray()
        assertEquals(sameLenOld.size, sameLenNew.size)
        val productApk = """{"nameShort":"VSCodroid","commit":"abc"}""".toByteArray()
        val productRuntimePatched = """{"nameShort":"VSCodroid","commit":"abc","runtimePatched":true}""".toByteArray()
        val workbenchApk = "<html><head></head><body>workbench</body></html>".toByteArray()
        val workbenchRuntimePatched = "<html><head><script>inject()</script></head><body>workbench</body></html>".toByteArray()
        val callbackApk = "<html>callback-v1</html>".toByteArray()
        val callbackSameLenPatched = "<html>callback-XX</html>".toByteArray()
        assertEquals(callbackApk.size, callbackSameLenPatched.size)
        val truncatedAsset = "full-tool-binary-payload-0123456789".toByteArray()
        val newAsset = "brand-new-file-in-v114".toByteArray()
        val unchangedUsr = "usr-unchanged-payload".toByteArray()
        val serverJsNew = "// server.js v1.14.0 updated\n".toByteArray()
        val dnsProxyUnchanged = "// dns-proxy unchanged\n".toByteArray()
        val extPkg = """{"name":"bundled","publisher":"vscodroid","version":"1.0.0"}""".toByteArray()
        val extUnchanged = "module.exports = 'same';".toByteArray()
        val extChangedSameLen = "module.exports = 'NEW!';".toByteArray()
        val extOldSameLen = "module.exports = 'OLD!';".toByteArray()
        assertEquals(extChangedSameLen.size, extOldSameLen.size)

        val apkFiles = linkedMapOf(
            "vscode-reh/out/unchanged.js" to unchangedServer,
            "vscode-reh/out/same-len.js" to sameLenNew,
            "vscode-reh/product.json" to productApk,
            "vscode-reh/out/vs/code/browser/workbench/workbench.html" to workbenchApk,
            "vscode-reh/out/vs/code/browser/workbench/callback.html" to callbackApk,
            "vscode-reh/out/new-file.js" to newAsset,
            "server.js" to serverJsNew,
            "dns-proxy.js" to dnsProxyUnchanged,
            "usr/bin/unchanged-tool" to unchangedUsr,
            "usr/bin/truncated-tool" to truncatedAsset,
            "extensions/vscodroid.bundled-1.0.0/package.json" to extPkg,
            "extensions/vscodroid.bundled-1.0.0/unchanged.js" to extUnchanged,
            "extensions/vscodroid.bundled-1.0.0/changed.js" to extChangedSameLen,
        )

        // Pre-populate disk as a completed previous version with runtime patches and user files.
        val unchangedServerFile = writeDisk("server/vscode-reh/out/unchanged.js", unchangedServer)
        val sameLenFile = writeDisk("server/vscode-reh/out/same-len.js", sameLenOld)
        val productFile = writeDisk("server/vscode-reh/product.json", productRuntimePatched)
        val workbenchFile = writeDisk("server/vscode-reh/out/vs/code/browser/workbench/workbench.html", workbenchRuntimePatched)
        val callbackFile = writeDisk("server/vscode-reh/out/vs/code/browser/workbench/callback.html", callbackSameLenPatched)
        writeDisk("server/server.js", "// server.js v1.13.0".toByteArray())
        val dnsProxyFile = writeDisk("server/dns-proxy.js", dnsProxyUnchanged)
        val unchangedUsrFile = writeDisk("usr/bin/unchanged-tool", unchangedUsr)
        val truncatedUsrFile = writeDisk("usr/bin/truncated-tool", truncatedAsset.copyOf(5))
        val extPkgFile = writeDisk("home/.vscodroid/extensions/vscodroid.bundled-1.0.0/package.json", extPkg)
        val extUnchangedFile = writeDisk("home/.vscodroid/extensions/vscodroid.bundled-1.0.0/unchanged.js", extUnchanged)
        val extChangedFile = writeDisk("home/.vscodroid/extensions/vscodroid.bundled-1.0.0/changed.js", extOldSameLen)

        // Unrelated user/toolchain files in shared usr/ and extensions/ must remain untouched.
        val userToolchainFile = writeDisk("usr/lib/ruby/user-gem.rb", "puts 'keep me'".toByteArray())
        val userGalleryExt = writeDisk("home/.vscodroid/extensions/user.custom-2.0.0/package.json", """{"name":"custom"}""".toByteArray())

        val keptInodes = mapOf(
            unchangedServerFile to fileKeyOf(unchangedServerFile),
            dnsProxyFile to fileKeyOf(dnsProxyFile),
            unchangedUsrFile to fileKeyOf(unchangedUsrFile),
            extPkgFile to fileKeyOf(extPkgFile),
            extUnchangedFile to fileKeyOf(extUnchangedFile),
            userToolchainFile to fileKeyOf(userToolchainFile),
            userGalleryExt to fileKeyOf(userGalleryExt),
        )
        val replacedInodes = mapOf(
            sameLenFile to fileKeyOf(sameLenFile),
            productFile to fileKeyOf(productFile),
            workbenchFile to fileKeyOf(workbenchFile),
            callbackFile to fileKeyOf(callbackFile),
            truncatedUsrFile to fileKeyOf(truncatedUsrFile),
            extChangedFile to fileKeyOf(extChangedFile),
        )

        val fixture = Fixture(apkFiles)
        fixture.markPriorInstall()
        val setup = fixture.createSetup()
        val reportedPercents = mutableListOf<Int>()
        setup.onProgress = { _, pct -> reportedPercents += pct }
        try {
            val result = runBlocking { setup.runSetup() }
            assertEquals(FirstRunSetup.SetupResult.SUCCESS, result) { "failure=${setup.lastFailure}" }
        } finally {
            setup.onProgress = null
        }

        // Unchanged files kept their exact inode AND were NEVER opened from the APK.
        for ((file, beforeKey) in keptInodes) {
            assertEquals(beforeKey, fileKeyOf(file), "unchanged file must keep original inode: ${file.path}")
        }
        for (skippedAsset in listOf(
            "vscode-reh/out/unchanged.js",
            "dns-proxy.js",
            "usr/bin/unchanged-tool",
            "extensions/vscodroid.bundled-1.0.0/package.json",
            "extensions/vscodroid.bundled-1.0.0/unchanged.js",
        )) {
            assertFalse(
                skippedAsset in fixture.openCalls,
                "unchanged asset must not be opened from APK: $skippedAsset (opens=${fixture.openCalls})",
            )
        }

        // Changed, same-length-changed, runtime-patched, truncated, and new files were all rewritten.
        assertArrayEquals(sameLenNew, sameLenFile.readBytes())
        assertArrayEquals(productApk, productFile.readBytes())
        assertArrayEquals(workbenchApk, workbenchFile.readBytes())
        assertArrayEquals(callbackApk, callbackFile.readBytes())
        assertArrayEquals(newAsset, File(filesDir, "server/vscode-reh/out/new-file.js").readBytes())
        assertArrayEquals(serverJsNew, File(filesDir, "server/server.js").readBytes())
        assertArrayEquals(truncatedAsset, truncatedUsrFile.readBytes())
        assertArrayEquals(extChangedSameLen, extChangedFile.readBytes())
        for ((file, beforeKey) in replacedInodes) {
            if (beforeKey != null) {
                assertNotEquals(beforeKey, fileKeyOf(file), "rewritten file must have a fresh inode: ${file.path}")
            }
        }

        // User files survived untouched.
        assertEquals("puts 'keep me'", userToolchainFile.readText())
        assertEquals("""{"name":"custom"}""", userGalleryExt.readText())
        assertEquals(100, reportedPercents.lastOrNull())
    }

    @Test
    fun `upgrade replaces final destination and shipped directory symlinks without modifying target`() {
        val payload = "asset-bytes-identical".toByteArray()
        val outsideTarget = File(tempDir, "outside-file.txt").apply { writeBytes(payload) }

        // Case 1: final destination is a symlink to an external file with IDENTICAL bytes.
        val apkFiles = linkedMapOf(
            "vscode-reh/app.js" to payload,
            "server.js" to "// server".toByteArray(),
        )
        val finalLink = File(filesDir, "server/vscode-reh/app.js").apply { parentFile!!.mkdirs() }
        Files.createSymbolicLink(finalLink.toPath(), outsideTarget.toPath())

        val fixture1 = Fixture(apkFiles)
        fixture1.markPriorInstall()
        assertEquals(FirstRunSetup.SetupResult.SUCCESS, runBlocking { fixture1.createSetup().runSetup() })
        assertFalse(Files.isSymbolicLink(finalLink.toPath()), "final symlink must be replaced with regular file")
        assertArrayEquals(payload, finalLink.readBytes())
        assertArrayEquals(payload, outsideTarget.readBytes())
        assertTrue("vscode-reh/app.js" in fixture1.openCalls, "symlink destination must never be skipped")

        // Case 2: shipped directory replaced by a symlink pointing outside filesDir with IDENTICAL bytes.
        val outsideDir = File(tempDir, "outside-sub").apply {
            mkdirs()
            File(this, "app.js").writeBytes(payload)
        }
        val outsideKey = fileKeyOf(File(outsideDir, "app.js"))
        val redirectedSub = File(filesDir, "server/vscode-reh/sub")
        Files.createSymbolicLink(redirectedSub.toPath(), outsideDir.toPath())
        val fixture2 = Fixture(linkedMapOf("vscode-reh/sub/app.js" to payload))
        fixture2.markPriorInstall()
        val setup2 = fixture2.createSetup()
        assertEquals(FirstRunSetup.SetupResult.SUCCESS, runBlocking { setup2.runSetup() })
        assertFalse(Files.isSymbolicLink(redirectedSub.toPath()), "shipped directory symlink must be replaced")
        assertTrue(redirectedSub.isDirectory)
        assertArrayEquals(payload, File(redirectedSub, "app.js").readBytes())
        assertArrayEquals(payload, File(outsideDir, "app.js").readBytes())
        assertEquals(outsideKey, fileKeyOf(File(outsideDir, "app.js")))
        assertTrue("vscode-reh/sub/app.js" in fixture2.openCalls, "directory behind replaced link must be extracted")
    }

    @Test
    fun `unlisted APK asset is never skipped and corrupt or missing manifest falls back safely`() {
        val listedBytes = "listed-file-same".toByteArray()
        val unlistedOld = "unlisted-OLD-val".toByteArray()
        val unlistedNew = "unlisted-NEW-val".toByteArray()
        assertEquals(unlistedOld.size, unlistedNew.size)

        val listedFile = writeDisk("server/vscode-reh/listed.js", listedBytes)
        val unlistedFile = writeDisk("server/vscode-reh/unlisted.js", unlistedOld)
        val listedKey = fileKeyOf(listedFile)

        // Manifest lists only listed.js; unlisted.js is in the APK but omitted from the manifest.
        val partialManifest = buildManifest(mapOf("vscode-reh/listed.js" to listedBytes))
        val fixture = Fixture(
            linkedMapOf(
                "vscode-reh/listed.js" to listedBytes,
                "vscode-reh/unlisted.js" to unlistedNew,
            ),
            manifestBytes = partialManifest,
        )
        fixture.markPriorInstall()
        assertEquals(FirstRunSetup.SetupResult.SUCCESS, runBlocking { fixture.createSetup().runSetup() })
        assertEquals(listedKey, fileKeyOf(listedFile), "listed unchanged file should be skipped")
        assertArrayEquals(unlistedNew, unlistedFile.readBytes(), "unlisted file must be rewritten")

        // Corrupt manifest falls back to full safe rewrite without failing setup.
        writeDisk("server/vscode-reh/listed.js", "CORRUPTED-SAME!!".toByteArray())
        val corruptFixture = Fixture(
            linkedMapOf("vscode-reh/listed.js" to listedBytes),
            manifestBytes = "not-a-valid-manifest\n".toByteArray(),
        )
        corruptFixture.markPriorInstall()
        assertEquals(FirstRunSetup.SetupResult.SUCCESS, runBlocking { corruptFixture.createSetup().runSetup() })
        assertArrayEquals(listedBytes, listedFile.readBytes())

        // Missing manifest falls back cleanly too.
        writeDisk("server/vscode-reh/listed.js", "ANOTHER-SAME-LEN".toByteArray())
        val missingFixture = Fixture(
            linkedMapOf("vscode-reh/listed.js" to listedBytes),
            manifestBytes = null,
        )
        missingFixture.markPriorInstall()
        assertEquals(FirstRunSetup.SetupResult.SUCCESS, runBlocking { missingFixture.createSetup().runSetup() })
        assertArrayEquals(listedBytes, listedFile.readBytes())
    }

    @Test
    fun `same-version reinstall and interrupted mixed-tree upgrade retry skip verified files and rewrite stale same-length ones`() {
        val unchanged = "unchanged-payload-bytes".toByteArray()
        val oldSameLen = "build-1-same-len-value".toByteArray()
        val newSameLen = "build-2-same-len-value".toByteArray()
        assertEquals(oldSameLen.size, newSameLen.size)
        val alreadyUpdated = "already-written-before-kill".toByteArray()

        // Same-version reinstall (same versionCode 25, lastUpdateTime advanced from 1000 to 2000).
        val unchangedFile = writeDisk("server/vscode-reh/unchanged.js", unchanged)
        val changedFile = writeDisk("server/vscode-reh/changed.js", oldSameLen)
        val unchangedKey = fileKeyOf(unchangedFile)
        val reinstallFixture = Fixture(
            linkedMapOf(
                "vscode-reh/unchanged.js" to unchanged,
                "vscode-reh/changed.js" to newSameLen,
            ),
            versionName = "1.13.0",
            versionCode = 25,
            lastUpdateTime = 2_000L,
        )
        reinstallFixture.markPriorInstall(prevVersion = "1.13.0", prevCode = 25, prevUpdateTime = 1_000L)
        assertEquals(FirstRunSetup.SetupResult.SUCCESS, runBlocking { reinstallFixture.createSetup().runSetup() })
        assertEquals(unchangedKey, fileKeyOf(unchangedFile))
        assertArrayEquals(newSameLen, changedFile.readBytes())
        assertFalse("vscode-reh/unchanged.js" in reinstallFixture.openCalls)

        // Interrupted upgrade / mixed poisoned unfinished tree retry:
        // alreadyUpdated holds new bytes from interrupted attempt, changedFile still holds old same-length bytes.
        val updatedFile = writeDisk("server/vscode-reh/updated.js", alreadyUpdated)
        writeDisk("server/vscode-reh/changed.js", oldSameLen)
        val updatedKey = fileKeyOf(updatedFile)
        val retryFixture = Fixture(
            linkedMapOf(
                "vscode-reh/unchanged.js" to unchanged,
                "vscode-reh/updated.js" to alreadyUpdated,
                "vscode-reh/changed.js" to newSameLen,
            ),
            versionName = "1.14.0",
            versionCode = 26,
            lastUpdateTime = 3_000L,
        )
        retryFixture.prefs.data["extraction_attempt"] = "1.14.0/26/3000!mixed"
        assertEquals(FirstRunSetup.SetupResult.SUCCESS, runBlocking { retryFixture.createSetup().runSetup() })
        assertEquals(unchangedKey, fileKeyOf(unchangedFile))
        assertEquals(updatedKey, fileKeyOf(updatedFile))
        assertArrayEquals(newSameLen, changedFile.readBytes())
        assertFalse("vscode-reh/updated.js" in retryFixture.openCalls)
    }

    /** What came before the run, where it is not an update over a run that ended well. */
    enum class Before { ONE_THAT_ENDED_WELL, ONE_CUT_SHORT, ONE_THAT_COULD_NOT_FLUSH, DAMAGE }

    @ParameterizedTest
    @EnumSource(Before::class)
    fun `the fetched extensions an update leaves alone are checked where the run before may have left them damaged`(before: Before) {
        val shipped = "module.exports = 'shipped';".toByteArray()
        fun packageJson(name: String) = """{"name":"$name","publisher":"acme","version":"1.0.0"}""".toByteArray()
        val fixture = Fixture(
            linkedMapOf(
                "vscode-reh/out/server-main.js" to "console.log('main');".toByteArray(),
                "extensions/acme.fetched-1.0.0/package.json" to packageJson("fetched"),
                "extensions/acme.fetched-1.0.0/main.js" to shipped,
                "extensions/acme.placed-1.0.0/package.json" to packageJson("placed"),
                "extensions/acme.placed-1.0.0/main.js" to shipped,
            ),
        )
        val extensions = "home/.vscodroid/extensions"
        writeDisk("$extensions/acme.fetched-1.0.0/package.json", packageJson("fetched"))
        val damaged = writeDisk("$extensions/acme.fetched-1.0.0/main.js", ByteArray(shipped.size))
        writeDisk("$extensions/acme.placed-1.0.0/package.json", packageJson("placed"))
        val placed = writeDisk("$extensions/acme.placed-1.0.0/main.js", "module.exports = 'theirs!';".toByteArray())
        writeDisk(
            "$extensions/extensions.json",
            """[{"identifier":{"id":"acme.fetched"},"version":"1.0.0","relativeLocation":"acme.fetched-1.0.0"},
                {"identifier":{"id":"acme.placed"},"version":"1.0.0","relativeLocation":"acme.placed-1.0.0",
                 "metadata":{"source":"vsix"}}]""".toByteArray(),
        )
        if (before == Before.DAMAGE) fixture.markPriorInstall("1.14.0", 26, 2_000L) else fixture.markPriorInstall()
        if (before == Before.ONE_CUT_SHORT) fixture.prefs.data["extraction_attempt"] = "1.14.0/26/2000"
        if (before == Before.ONE_THAT_COULD_NOT_FLUSH) fixture.prefs.data["setup_unflushed"] = true

        val result = runBlocking { fixture.createSetup().runSetup(forceRepair = true) }

        assertEquals(FirstRunSetup.SetupResult.SUCCESS, result)
        val left = if (before == Before.ONE_THAT_ENDED_WELL) ByteArray(shipped.size) else shipped
        assertArrayEquals(left, damaged.readBytes())
        // Nothing these tests run on has a /system/bin/sync, so this run could not flush what it wrote either.
        assertEquals(true, fixture.prefs.data["setup_unflushed"], "an unflushed run was recorded as one that is safe")
        assertEquals("module.exports = 'theirs!';", placed.readText(), "what the person installed was written over")
    }

    @Test
    fun `extractionSpace with manifest matches legacy AssetManager walk field-for-field and preserves low-storage refusal`() {
        val apkFiles = linkedMapOf(
            "vscode-reh/existing.js" to ByteArray(1_000) { 1 },
            "vscode-reh/nested/missing.js" to ByteArray(5_000) { 2 },
            "vscode-reh/empty.txt" to ByteArray(0),
            "server.js" to ByteArray(256) { 3 },
            "usr/bin/tool" to ByteArray(8_192) { 4 },
            "usr/link-dir/behind.bin" to ByteArray(2_048) { 5 },
            "extensions/vscodroid.own-1.0.0/package.json" to ByteArray(300) { 6 },
            "extensions/acme.fetched-1.0.0/package.json" to ByteArray(4_096) { 7 },
        )
        writeDisk("server/vscode-reh/existing.js", ByteArray(700) { 1 })
        writeDisk("usr/bin/tool", ByteArray(10_000) { 4 })
        val external = File(tempDir, "ext-link").apply { mkdirs(); File(this, "behind.bin").writeBytes(ByteArray(2_048)) }
        Files.createSymbolicLink(File(filesDir, "usr/link-dir").toPath(), external.toPath())
        // Mark acme.fetched-1.0.0 as already installed so it is skipped by BundledExtensionPlanner.
        writeDisk("home/.vscodroid/extensions/acme.fetched-1.0.0/package.json", ByteArray(4_096) { 7 })

        val manifestBytes = buildManifest(apkFiles)
        val parsed = AssetDigestManifest.parse(ByteArrayInputStream(manifestBytes))!!
        val fixtureWith = Fixture(apkFiles, manifestBytes = manifestBytes)
        val fixtureWithout = Fixture(apkFiles, manifestBytes = null)

        val spaceLegacy = fixtureWithout.createSetup().extractionSpace()
        val spaceManifest = fixtureWith.createSetup().extractionSpace(digests = parsed)
        assertEquals(spaceLegacy, spaceManifest)
        assertEquals(emptyList<String>(), fixtureWith.openCalls, "manifest extractionSpace must not open asset streams")

        // Low-storage preflight still refuses without touching files or attempt markers.
        val lowFixture = Fixture(apkFiles, manifestBytes = manifestBytes, usableSpace = 1024L)
        lowFixture.markPriorInstall()
        assertEquals(
            FirstRunSetup.SetupResult.LOW_STORAGE,
            runBlocking { lowFixture.createSetup(assetBytes = 500_000_000L, largest = 10_000_000L).runSetup() },
        )
        assertNull(lowFixture.prefs.data["extraction_attempt"])
    }

    @Test
    fun `build script wires GenerateAssetDigestManifestTask into androidComponents for every variant`() {
        val buildScript = File("build.gradle.kts")
        assertTrue(buildScript.isFile, "app/build.gradle.kts not found at ${buildScript.absolutePath}")
        val source = buildScript.readText()
        val taskBody = SourceScan.withoutComments(
            SourceScan.body(source, "abstract class GenerateAssetDigestManifestTask"),
        )
        assertFalse(taskBody.isEmpty(), "GenerateAssetDigestManifestTask missing from build.gradle.kts")
        assertTrue("@get:InputFiles" in taskBody, "manifest task must declare @InputFiles for content-based invalidation")
        assertTrue("PathSensitivity.RELATIVE" in taskBody, "manifest task must use PathSensitivity.RELATIVE")
        assertTrue("@get:OutputDirectory" in taskBody, "manifest task must declare @OutputDirectory")
        assertTrue("SHA-256" in taskBody, "manifest task must hash files with SHA-256")
        assertTrue(AssetDigestManifest.HEADER in taskBody, "manifest task must write header ${AssetDigestManifest.HEADER}")

        val componentsBody = SourceScan.withoutComments(SourceScan.body(source, "androidComponents"))
        assertTrue("GenerateAssetDigestManifestTask" in componentsBody, "task must be registered in androidComponents")
        assertTrue(
            "GenerateAssetDigestManifestTask::outputDir" in componentsBody,
            "task outputDir must be wired via addGeneratedSourceDirectory",
        )
        assertTrue(
            "Files.walkFileTree" in taskBody && "attrs.isSymbolicLink" in taskBody,
            "manifest task must walk without following symlinks and reject both directory and dangling leaf symlinks",
        )
        val defaultConfigBody = SourceScan.withoutComments(SourceScan.body(source, "defaultConfig"))
        assertTrue(
            "isAaptIgnoredAssetPath" in defaultConfigBody,
            "EXTRACTED_ASSET_BYTES must filter AAPT-ignored paths identically to GenerateAssetDigestManifestTask",
        )
        assertTrue(
            "extractedAssetSizes.maxOrNull()" in defaultConfigBody,
            "LARGEST_ASSET_BYTES must exclude unextracted nls bundles",
        )
    }

    @Test
    fun `fileMatchesDigest rejects FIFOs without blocking`() {
        val fifo = File(filesDir, "server/vscode-reh/pipe.js").apply { parentFile!!.mkdirs() }
        val mkfifo = runCatching { ProcessBuilder("mkfifo", fifo.absolutePath).start().waitFor() }.getOrNull()
        if (mkfifo == 0) {
            val expected = AssetDigestManifest.Entry(0L, sha256Bytes(ByteArray(0)))
            val executor = Executors.newSingleThreadExecutor()
            try {
                val future = executor.submit<Boolean> {
                    fileMatchesDigest(fifo, expected, { true })
                }
                assertFalse(
                    future.get(3, TimeUnit.SECONDS),
                    "fileMatchesDigest must return false on a FIFO without blocking",
                )
            } finally {
                executor.shutdownNow()
            }
        }
    }

    @Test
    fun `addGitHelperRows locks link path without following symlink target`() {
        val derivedSource = SourceScan.withoutComments(
            File("src/main/kotlin/com/vscodroid/setup/ToolchainDerivedFiles.kt").readText(),
        )
        val helperBody = SourceScan.body(derivedSource, "private fun addGitHelperRows(")
        assertTrue(
            "holdingWriteLock(link, throughLink = false)" in helperBody,
            "addGitHelperRows must lock the link path itself (throughLink = false) to serialize with extraction",
        )
    }
}
