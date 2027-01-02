package com.vscodroid.setup

import android.content.Context
import android.content.pm.InstallSourceInfo
import android.content.pm.PackageManager
import android.os.StatFs
import com.google.android.play.core.assetpacks.AssetPackManager
import com.google.android.play.core.assetpacks.AssetPackManagerFactory
import com.google.android.play.core.assetpacks.model.AssetPackStatus
import com.vscodroid.BuildConfig
import com.vscodroid.util.Logger
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkConstructor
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
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * A loopback HTTP responder built on [ServerSocket], answering fixed bytes for
 * fixed paths and recording what was asked for.
 *
 * Hand-rolled rather than taken from a library, and the reason is worth stating
 * so nobody replaces it with a dependency thinking they are tidying up. The JDK
 * has `com.sun.net.httpserver`, but this is an Android unit test: `android.jar`
 * replaces the JDK's bootclasspath, and that package is not in it. The
 * alternative is a new test dependency, which is a larger change than forty
 * lines of `ServerSocket` for a server that only ever answers two paths with
 * bytes chosen by the test.
 *
 * `Connection: close` on every response, so the client cannot hold a keep-alive
 * socket open and make the request counts ambiguous.
 */
private class LoopbackServer {
    private val socket = ServerSocket(0, 0, InetAddress.getByName("127.0.0.1"))

    val port: Int get() = socket.localPort

    /** Path to body. An absent path answers 404, which is a release with no manifest. */
    @Volatile
    var routes: Map<String, ByteArray> = emptyMap()

    /** Every path asked for, in order, including ones that answered 404 or 503. */
    val requested: MutableList<String> = Collections.synchronizedList(mutableListOf())

    /**
     * The `Range` header each of those requests carried, or null, in the same
     * order as [requested]. A resumed transfer is invisible in the path alone:
     * it is the same URL asked for a second time.
     */
    val requestedRanges: MutableList<String?> = Collections.synchronizedList(mutableListOf())

    /**
     * Paths whose FIRST response stops after this many bytes, having declared
     * the whole length, so a test can be a connection that drops mid-transfer
     * rather than one that never opened.
     */
    @Volatile
    var truncateFirstResponse: Map<String, Int> = emptyMap()

    private val truncationsServed: MutableMap<String, Int> =
        Collections.synchronizedMap(mutableMapOf())

    /**
     * Paths answered with no `Content-Length` at all, which is what a chunked
     * proxy on the path leaves the client with. The download then has no length
     * to divide by and falls back to a figure the registry carries.
     */
    @Volatile
    var omitContentLength: Set<String> = emptySet()

    /**
     * Paths that answer 416 to any `Range` request rather than serving the
     * remainder, which is what an origin says when the offset asked for is past
     * the end of what it holds: a release asset re-uploaded smaller between two
     * attempts, or an earlier attempt that wrote more bytes than were declared.
     *
     * Answered every time, deliberately. A retry that sends the same offset gets
     * the same refusal, which is the dead end the recovery has to leave.
     */
    @Volatile
    var refuseRange: Set<String> = emptySet()

    /**
     * Paths that answer 302 with a `Location`, so a test can be a release ALIAS
     * rather than an asset. Checked before [routes], and answered with no body,
     * which is what a `HEAD` gets anyway.
     *
     * Exists for the `latest` resolution: nothing else in this class needed a
     * redirect, and without one the only thing a test could check about pinning
     * was its string arithmetic.
     */
    @Volatile
    var redirects: Map<String, String> = emptyMap()

    /**
     * Paths that answer 503 for their first N requests and normally after that,
     * so a test can be a flaky connection rather than a broken one.
     */
    @Volatile
    var transientFailures: Map<String, Int> = emptyMap()

    private val failuresServed: MutableMap<String, Int> =
        Collections.synchronizedMap(mutableMapOf())

    /**
     * Paths whose connection is closed after the request is read, with no answer at all: what a
     * reset, or the end of a stall, looks like to the client. Not a 503, which is an answer.
     */
    @Volatile
    var dropped: Set<String> = emptySet()

    private val thread = Thread {
        while (!socket.isClosed) {
            try {
                socket.accept().use { serve(it) }
            } catch (e: Exception) {
                if (socket.isClosed) return@Thread
            }
        }
    }.apply { isDaemon = true; name = "loopback-fixture" }

    fun start() = thread.start()

    fun stop() = socket.close()

    private fun serve(conn: Socket) {
        // A client that connects and then sends nothing would otherwise park
        // the accept loop, and the test would fail by timing out somewhere far
        // from the cause. Nothing does that today; this keeps it that way.
        conn.soTimeout = 5_000

        val reader = conn.getInputStream().bufferedReader()
        val requestLine = reader.readLine() ?: return
        val headers = mutableMapOf<String, String>()
        while (true) {
            val header = reader.readLine() ?: break
            if (header.isEmpty()) break
            val colon = header.indexOf(':')
            if (colon > 0) {
                headers[header.substring(0, colon).trim().lowercase()] =
                    header.substring(colon + 1).trim()
            }
        }

        val path = requestLine.split(" ").getOrNull(1) ?: "/"
        requested.add(path)
        requestedRanges.add(headers["range"])

        if (path in dropped) return

        val budget = transientFailures[path] ?: 0
        val alreadyFailed = failuresServed[path] ?: 0
        if (alreadyFailed < budget) {
            failuresServed[path] = alreadyFailed + 1
            conn.getOutputStream().apply {
                write("HTTP/1.1 503 Service Unavailable\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                flush()
            }
            conn.shutdownOutput()
            return
        }

        val out = conn.getOutputStream()

        val redirectTo = redirects[path]
        if (redirectTo != null) {
            out.write(
                ("HTTP/1.1 302 Found\r\nLocation: $redirectTo\r\n" +
                    "Content-Length: 0\r\nConnection: close\r\n\r\n").toByteArray()
            )
            out.flush()
            conn.shutdownOutput()
            return
        }

        val body = routes[path]
        val cutAt = truncateFirstResponse[path] ?: 0
        val from = rangeStart(headers["range"])
        if (body == null) {
            out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
        } else if (cutAt in 1 until body.size && (truncationsServed[path] ?: 0) == 0) {
            // Declares the whole length and sends part of it, which is what a
            // connection dropping mid-transfer looks like to the client.
            truncationsServed[path] = 1
            out.write(
                "HTTP/1.1 200 OK\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray()
            )
            out.write(body, 0, cutAt)
        } else if (from != null && path in refuseRange) {
            out.write(
                ("HTTP/1.1 416 Range Not Satisfiable\r\nContent-Length: 0\r\n" +
                    "Connection: close\r\n\r\n").toByteArray()
            )
        } else if (from != null && from < body.size) {
            out.write(
                ("HTTP/1.1 206 Partial Content\r\nContent-Length: ${body.size - from}\r\n" +
                    "Content-Range: bytes $from-${body.size - 1}/${body.size}\r\n" +
                    "Connection: close\r\n\r\n").toByteArray()
            )
            out.write(body, from, body.size - from)
        } else if (path in omitContentLength) {
            out.write("HTTP/1.1 200 OK\r\nConnection: close\r\n\r\n".toByteArray())
            out.write(body)
        } else {
            out.write(
                "HTTP/1.1 200 OK\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray()
            )
            out.write(body)
        }
        out.flush()
        conn.shutdownOutput()
    }

    /** The first byte a `Range: bytes=N-` header asks for, or null. */
    private fun rangeStart(header: String?): Int? =
        header?.substringAfter("bytes=", "")?.substringBefore('-')?.trim()?.toIntOrNull()
}

/**
 * The HTTP delivery path end to end, against a loopback server.
 *
 * [ToolchainInstallTest] deliberately never opens a socket: it stubs `StatFs` to
 * report no free space so the pre-flight refusal is reached before any download.
 * That leaves everything past the pre-flight -- the manifest fetch, the digest
 * comparison, and the order the two happen in -- covered by nothing, and the
 * digest comparison is the entire point of this change. Deleting it would keep
 * every other test in the suite green.
 *
 * So this class serves the payload itself, from the [LoopbackServer] above on an
 * ephemeral port. Nothing leaves the machine and nothing is fetched from GitHub;
 * the ZIP is a few hundred bytes rather than the 179 MB the real one is.
 * [ToolchainRegistry.available] is stubbed to point at the loopback URL, which
 * is also what makes the manifest resolve there -- the production code derives
 * the manifest's URL from the ZIP's own.
 */
class ToolchainDigestInstallTest {

    @TempDir
    lateinit var filesDir: File

    private lateinit var context: Context
    private lateinit var packageManager: PackageManager
    private lateinit var packManager: AssetPackManager
    private lateinit var server: LoopbackServer

    private val events: MutableList<Triple<String, Int, Int>> =
        Collections.synchronizedList(mutableListOf())
    private val settled = CountDownLatch(1)

    /** Every failure reason reported, so a test can assert on WHY and not only that. */
    private val reasons: MutableList<ToolchainFailure> =
        Collections.synchronizedList(mutableListOf())

    /** Both derived from one directory, so a test can move the release. */
    private var releaseDir = "/download"
    private val zipPath get() = "$releaseDir/toolchain_test.zip"
    private val manifestPath get() = "$releaseDir/toolchains.sha256"

    private var savedPublicKeySpki: ByteArray? = null
    private var savedRequireSigned: Boolean = false

    /** A minimal but real pack: [ToolchainManager.installFromDirectory] needs this manifest. */
    private fun packZip(payloadBytes: Int = 0): ByteArray = ByteArrayOutputStream().also { out ->
        ZipOutputStream(out).use { zip ->
            zip.putNextEntry(ZipEntry("toolchain_test.json"))
            zip.write("""{"name":"test","installRoot":"usr/opt/test"}""".toByteArray())
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("usr/opt/test/"))
            zip.closeEntry()
            if (payloadBytes > 0) {
                // Random bytes from a fixed seed, so the entry deflates to
                // roughly its own size: a compressible filler would leave the
                // transfer several times shorter than the test asked for, and
                // every count below is against what crossed the socket.
                zip.putNextEntry(ZipEntry("usr/opt/test/payload.bin"))
                zip.write(ByteArray(payloadBytes).also { java.util.Random(7).nextBytes(it) })
                zip.closeEntry()
            }
        }
    }.toByteArray()

    /**
     * What the release serves for the ZIP. A `var` because one case needs a
     * transfer long enough to be read more than once, and everything derived from
     * it -- the digest, and the sizes the registry fixture quotes -- is computed
     * from whatever it holds at the time.
     */
    private var zipBytes: ByteArray = packZip()

    private val zipDigest: String get() = MessageDigest.getInstance("SHA-256")
        .digest(zipBytes)
        .joinToString("") { "%02x".format(it) }

    private val zipUrl get() = "http://127.0.0.1:${server.port}$zipPath"

    /**
     * What this release publishes. The ZIP is always served; the manifest is
     * served only when a test says so, and its absence is a 404 -- which is
     * exactly what a release published without one answers.
     */
    private fun publishManifest(body: String?) {
        server.routes = buildMap {
            put(zipPath, zipBytes)
            if (body != null) put(manifestPath, body.toByteArray())
        }
    }

    @BeforeEach
    fun setUp() {
        savedPublicKeySpki = ToolchainManifestVerifier.manifestPublicKeySpki
        savedRequireSigned = ToolchainManifestVerifier.requireSignedManifest
        ToolchainManifestVerifier.manifestPublicKeySpki = null
        ToolchainManifestVerifier.requireSignedManifest = false

        mockkObject(Logger)
        every { Logger.d(any(), any()) } just Runs
        every { Logger.i(any(), any()) } just Runs
        every { Logger.w(any(), any(), any()) } just Runs
        every { Logger.e(any(), any(), any()) } just Runs

        packManager = mockk(relaxed = true)
        every { packManager.removePack(any()) } answers { completedPackRemoval() }
        mockkStatic(AssetPackManagerFactory::class)
        every { AssetPackManagerFactory.getInstance(any()) } returns packManager

        // Room to spare, so the pre-flight passes and the download actually
        // happens -- the opposite of ToolchainInstallTest's arrangement, and the
        // reason both classes exist.
        mockkConstructor(StatFs::class)
        every { anyConstructed<StatFs>().availableBytes } returns 8L * 1024 * 1024 * 1024

        packageManager = mockk(relaxed = true)
        context = mockk(relaxed = true)
        every { context.filesDir } returns filesDir
        every { context.cacheDir } returns File(filesDir, "cache")
        every { context.noBackupFilesDir } returns File(filesDir, "no_backup")
        every { context.packageManager } returns packageManager
        every { context.packageName } returns "com.vscodroid"

        val source = mockk<InstallSourceInfo>()
        every { source.installingPackageName } returns "com.example.sideloader"
        every { packageManager.getInstallSourceInfo(any()) } returns source

        File(filesDir, "home/.vscodroid").mkdirs()

        server = LoopbackServer()
        server.start()
        mockkObject(ToolchainRegistry)
        publishFrom("/download")
    }

    /**
     * Points the registry, and therefore both URLs, at [dir] on the loopback
     * server. A test moves the release when the *shape of the URL* is what it
     * is about.
     */
    private fun publishFrom(dir: String, unpackedBytes: Long = zipBytes.size.toLong()) {
        releaseDir = dir
        publishManifest(null)

        val fixture = ToolchainRegistry.ToolchainInfo(
            packName = "toolchain_test",
            displayName = "Test",
            shortLabel = "Test",
            descriptionRes = com.vscodroid.R.string.toolchain_ruby_description,
            // The fixture serves the ZIP itself, so the two figures coincide by
            // default in a way they never do for a real toolchain: nothing
            // unpacks it. The space gate reads estimatedSize; the progress
            // denominator reads downloadSize, and one case below separates them
            // because a single number was answering both questions.
            estimatedSize = unpackedBytes,
            downloadSize = zipBytes.size.toLong(),
            downloadUrl = zipUrl,
        )

        every { ToolchainRegistry.available } returns listOf(fixture)
        // `find` is stubbed as well as `available`, and it has to be: inside the
        // object's own body Kotlin reads the backing field rather than calling
        // the getter, so stubbing the property alone leaves `find` looking at
        // the real three toolchains. It then answered null for the fixture and
        // `install` reported FAILED from its unknown-toolchain branch -- a
        // refusal, arriving before any socket was opened, which every negative
        // assertion in this class would have accepted as proof of the check
        // working.
        every { ToolchainRegistry.find(any()) } answers {
            if (firstArg<String>() in setOf("toolchain_test", "test")) fixture else null
        }
    }

    @AfterEach
    fun tearDown() {
        ToolchainManifestVerifier.manifestPublicKeySpki = savedPublicKeySpki
        ToolchainManifestVerifier.requireSignedManifest = savedRequireSigned
        server.stop()
        // Before unmockkAll, and not optional: the token map is process-wide, so
        // an entry a failing case left behind declines the next install of that
        // pack in this JVM and the failure names no cause.
        outstanding().clear()
        unmockkAll()
    }

    private fun timesRequested(path: String) = synchronized(server.requested) {
        server.requested.count { it == path }
    }

    /**
     * The per-request cancellation tokens `downloadViaHttp` keeps while a
     * download is outstanding. Reached by reflection because the alternative is
     * exposing a download's bookkeeping on the public surface so a test can
     * watch it, which makes the class worse to make the test simpler.
     *
     * Process-wide rather than per manager, and read with a null receiver for
     * that reason: a rotation builds a second manager while the first one's
     * download carries on, and a token only the destroyed manager could see left
     * the transfer uncancellable and let a tap start it again from the first
     * byte.
     *
     * A manager is handed to `Field.get` even though the field is static, which
     * ignores it: the same call reads an instance field too, so a change of
     * placement shows up as a failed assertion rather than as reflection
     * throwing.
     */
    @Suppress("UNCHECKED_CAST")
    private fun outstanding(m: ToolchainManager = ToolchainManager(context)): MutableMap<String, Any> =
        ToolchainManager::class.java.getDeclaredField("httpDownloads")
            .apply { isAccessible = true }
            .get(m) as MutableMap<String, Any>

    /** One download's cancellation token, as `downloadViaHttp` publishes one. */
    private fun newDownloadToken(): Any =
        Class.forName("com.vscodroid.setup.ToolchainManager\$HttpDownload")
            .declaredConstructors
            .first()
            .apply { isAccessible = true }
            .newInstance()

    private fun manager() = ToolchainManager(context).apply {
        onStateChange = { pack, status, pct, why, _ ->
            if (why != null) reasons.add(why)
            events.add(Triple(pack, status, pct))
            if (status == AssetPackStatus.COMPLETED || status == AssetPackStatus.FAILED) {
                settled.countDown()
            }
        }
    }

    private fun installAndWait() {
        manager().install("toolchain_test")
        assertTrue(settled.await(30, TimeUnit.SECONDS), "the install never reported an outcome: $events")
    }

    private fun statuses() = synchronized(events) { events.map { it.second } }

    private fun recorded(): String {
        val state = File(filesDir, "home/.vscodroid/toolchains.json")
        return if (state.exists()) state.readText() else ""
    }

    // ── the payload is what the release published ────────────────────────

    @Test
    fun `a zip matching the published digest installs`() {
        // The positive control, and it carries most of the weight: without it
        // every refusal below would pass against a build that refused
        // everything, which would be a worse bug than the one being fixed.
        publishManifest("$zipDigest  toolchain_test.zip\n")

        installAndWait()

        assertEquals(AssetPackStatus.COMPLETED, statuses().last(), "expected an install, got $events")
        assertTrue(recorded().contains("\"test\""), "the install was reported but not recorded: ${recorded()}")
    }

    @Test
    fun `launch cleanup keeps an active download with an old staging timestamp`() =
        keepActiveStageDuringLaunch("download")

    @Test
    fun `launch cleanup keeps files already extracted by an active download`() =
        keepActiveStageDuringLaunch("extract")

    @Test
    fun `launch cleanup keeps the source of an install already copying`() =
        keepActiveStageDuringLaunch("install")

    private fun keepActiveStageDuringLaunch(phase: String) {
        val payload = ByteArray(256 * 1024).also { java.util.Random(71).nextBytes(it) }
        val library = "shared library payload".toByteArray()
        zipBytes = ByteArrayOutputStream().also { out ->
            ZipOutputStream(out).use { zip ->
                for ((name, bytes) in listOf(
                    "usr/lib/libtest.so" to library,
                    "usr/opt/test/payload.bin" to payload,
                    "toolchain_test.json" to """{"name":"test","displayName":"Test","installRoot":"usr/opt/test","libs":["libtest.so"]}""".toByteArray(),
                )) {
                    zip.putNextEntry(ZipEntry(name))
                    zip.write(bytes)
                    zip.closeEntry()
                }
            }
        }.toByteArray()
        publishFrom("/download")
        publishManifest("$zipDigest  toolchain_test.zip\n")
        val reached = CountDownLatch(1)
        val release = CountDownLatch(1)
        val downloading = manager()
        fun pause() {
            reached.countDown()
            assertTrue(release.await(30, TimeUnit.SECONDS), "launch cleanup did not release $phase")
        }
        when (phase) {
            "download" -> {
                val recordEvent = downloading.onStateChange
                var held = false
                downloading.onStateChange = { pack, status, percent, why, transfer ->
                    recordEvent?.invoke(pack, status, percent, why, transfer)
                    if (!held && status == AssetPackStatus.DOWNLOADING && percent in 1..84) {
                        held = true
                        pause()
                    }
                }
            }
            "extract" -> {
                mockkConstructor(java.util.zip.ZipInputStream::class)
                every { anyConstructed<java.util.zip.ZipInputStream>().nextEntry } answers {
                    (callOriginal() as ZipEntry?).also {
                        if (it?.name == "usr/opt/test/payload.bin") pause()
                    }
                }
            }
            "install" -> every {
                Logger.i(any(), "Installing toolchain: test (from toolchain_test)")
            } answers { pause() }
            else -> error("unknown phase $phase")
        }
        downloading.install("toolchain_test")
        try {
            assertTrue(reached.await(30, TimeUnit.SECONDS), "$phase was not reached: $events; $reasons")
            assertTrue(ToolchainManager.packsDownloading().containsKey("toolchain_test"))
            val root = File(context.noBackupFilesDir ?: context.filesDir, "toolchain-download")
            val active = root.listFiles()!!.single()
            val old = System.currentTimeMillis() - 2 * ABANDONED_DOWNLOAD_AGE_MS
            assertTrue(active.setLastModified(old))
            val samePack = File(root, "toolchain_test-earlier").apply { mkdirs(); setLastModified(old) }
            val abandoned = File(root, "toolchain_other-earlier").apply { mkdirs(); setLastModified(old) }
            val fresh = File(root, "toolchain_other-fresh").apply { mkdirs() }
            val extractedLibrary = File(active, "toolchain_test/usr/lib/libtest.so")
            if (phase != "download") assertTrue(extractedLibrary.isFile)

            val launching = ToolchainManager(context)
            launching.repairInstalledToolchains()
            awaitLaunchPass(launching)

            assertTrue(active.isDirectory, "launch cleanup removed the $phase source")
            if (phase != "download") assertTrue(extractedLibrary.isFile)
            assertTrue(samePack.isDirectory, "all staging for a live pack must stay")
            assertFalse(abandoned.exists(), "an unrelated old stage was not reclaimed")
            assertTrue(fresh.isDirectory, "an unrelated fresh stage was reclaimed")
        } finally {
            release.countDown()
            awaitLaunchPass(downloading)
        }
        assertTrue(statuses().contains(AssetPackStatus.COMPLETED), "$events; $reasons")
        assertTrue(reasons.isEmpty(), "$reasons")
        assertTrue(payload.contentEquals(File(filesDir, "usr/opt/test/payload.bin").readBytes()))
        assertTrue(library.contentEquals(File(filesDir, "usr/lib/libtest.so").readBytes()))
    }

    @Test
    fun `launch cleanup keeps staging while an install claim has no HTTP transfer`() {
        val root = File(context.noBackupFilesDir ?: context.filesDir, "toolchain-download/toolchain_test-earlier").apply { mkdirs() }
        assertTrue(root.setLastModified(System.currentTimeMillis() - 2 * ABANDONED_DOWNLOAD_AGE_MS))
        val installing = ToolchainManager(context)
        val claim = ToolchainManager::class.java.getDeclaredMethod("claimPack", String::class.java, Boolean::class.javaPrimitiveType)
            .apply { isAccessible = true }
        val release = ToolchainManager::class.java.getDeclaredMethod("releasePackClaim", String::class.java)
            .apply { isAccessible = true }
        assertTrue(claim.invoke(installing, "toolchain_test", false) as Boolean)
        assertFalse(ToolchainManager.packsDownloading().containsKey("toolchain_test"))
        try {
            val launching = ToolchainManager(context)
            launching.repairInstalledToolchains()
            awaitLaunchPass(launching)
            assertTrue(root.isDirectory, "an install's staging was reclaimed")
        } finally {
            release.invoke(installing, "toolchain_test")
        }
    }

    /**
     * The ZIP path installs from its own staging tree, so a removal of Play's copy of
     * the pack, which a cancel on a Play install posts, is none of its business.
     * Claimed as a reader of that copy it was declined and reported UNKNOWN after the
     * download had already been paid for.
     *
     * NEGATIVE CONTROL: claim the pack with `claimPack` in `installFromStagingOutcome`,
     * as for a delivered one, and this ends on UNKNOWN with nothing recorded.
     */
    @Test
    fun `a zip install is not held up by a removal of Play's copy of the pack`() {
        publishManifest("$zipDigest  toolchain_test.zip\n")
        @Suppress("UNCHECKED_CAST")
        val removals = ToolchainManager::class.java.getDeclaredField("packRemovalsInFlight")
            .apply { isAccessible = true }
            .get(null) as MutableSet<String>
        removals.add("toolchain_test")
        try {
            installAndWait()
        } finally {
            removals.remove("toolchain_test")
        }

        assertEquals(AssetPackStatus.COMPLETED, statuses().last(), "expected an install, got $events")
        assertTrue(recorded().contains("\"test\""), "the install was reported but not recorded: ${recorded()}")
    }

    // ── the payload is not what the release published ────────────────────

    @Test
    fun `a zip whose digest does not match is refused and nothing is installed`() {
        // The defect, as a test. Before this change the bytes were extracted,
        // chmodded and symlinked into usr/ with nothing having looked at them.
        //
        // Deleting the digest comparison in downloadViaHttp turns this red and
        // leaves every test in ToolchainInstallTest green, because that class
        // never reaches past the disk-space pre-flight.
        publishManifest("${"0".repeat(64)}  toolchain_test.zip\n")

        installAndWait()

        assertEquals(AssetPackStatus.FAILED, statuses().last(), "a mismatched payload was not refused: $events")
        assertFalse(recorded().contains("\"test\""), "a mismatched payload was recorded as installed")
        assertFalse(
            File(filesDir, "usr/opt/test").exists(),
            "a mismatched payload was extracted into the install tree",
        )
    }

    @Test
    fun `a release with no manifest refuses rather than trusting the zip`() {
        // The fallback question, answered. Treating an absent manifest as
        // permission to install is the behaviour being removed, so it must not
        // be what happens when the manifest 404s.
        publishManifest(null)

        installAndWait()

        assertEquals(AssetPackStatus.FAILED, statuses().last(), "an unverifiable release installed anyway: $events")
        assertFalse(recorded().contains("\"test\""))
    }

    @Test
    fun `a manifest that does not name this zip refuses it`() {
        // A release that packaged this ZIP and published digests for the others.
        // The manifest fetch succeeds, so this is a different path from the 404
        // above and fails for a different reason.
        publishManifest("${"a".repeat(64)}  toolchain_other.zip\n")

        installAndWait()

        assertEquals(AssetPackStatus.FAILED, statuses().last())
        assertFalse(recorded().contains("\"test\""))
    }

    // ── the order the two fetches happen in ──────────────────────────────

    @Test
    fun `the zip is not downloaded when the release cannot vouch for it`() {
        // Ordering, which no assertion about the outcome can see: refusing after
        // downloading is just as safe and costs the user 179 MB on a phone
        // connection before saying no. The request counters are the only way to
        // tell the two apart.
        publishManifest(null)

        installAndWait()

        assertEquals(1, timesRequested(manifestPath), "the manifest was not fetched")
        assertEquals(
            0, timesRequested(zipPath),
            "the payload was downloaded before the release was asked to vouch for it",
        )
    }

    // ── the manifest is as fault-tolerant as the payload ─────────────────

    /**
     * The manifest fetch runs *before* the ZIP, and the ZIP has always had three
     * attempts with backoff. Putting a zero-tolerance request in front of a
     * fault-tolerant one would mean a single stall on mobile data ends an
     * install that used to survive it -- a hardening change lowering the odds of
     * getting a payload at all.
     *
     * Taking `retrying(...)` back out of `publishedDigestFor` turns this red:
     * the 503 becomes the outcome instead of a hiccup.
     */
    @Test
    fun `a manifest request that fails once is retried rather than ending the install`() {
        publishManifest("$zipDigest  toolchain_test.zip\n")
        server.transientFailures = mapOf(manifestPath to 1)

        installAndWait()

        assertEquals(
            AssetPackStatus.COMPLETED, statuses().last(),
            "one failed manifest request ended the install: $events",
        )
        assertEquals(2, timesRequested(manifestPath), "the manifest request was not retried")
    }

    /**
     * Retryability is decided by the exception's type, not by whether `"404"`
     * happens to appear in its text.
     *
     * Three of the retryable messages carry a URL -- a redirect with no
     * `Location`, a non-200 status, and running out of hops -- and after
     * GitHub's redirect that URL is a signed `objects.githubusercontent.com`
     * link full of hex. A 64-character hex string contains `404` about 1.5% of
     * the time (measured over 400k samples), and such a URL has several hex
     * components, so a real slice of transient failures used to be read as
     * permanent and given up on after one attempt instead of three.
     *
     * The release directory here contains `404` for exactly that reason: the
     * server answers 503 once, which is retryable, and its message carries the
     * URL. Restoring `e.message?.contains("404")` in place of the
     * `MissingFromRelease` catch turns this red -- the install gives up on the
     * first attempt and reports FAILED.
     */
    @Test
    fun `a retryable failure whose URL contains 404 is still retried`() {
        publishFrom("/releases/a404b/download")
        publishManifest("$zipDigest  toolchain_test.zip\n")
        server.transientFailures = mapOf(manifestPath to 1)

        installAndWait()

        assertEquals(
            AssetPackStatus.COMPLETED, statuses().last(),
            "a transient failure was treated as permanent because its URL contained 404: $events",
        )
        assertEquals(2, timesRequested(manifestPath), "the request was not retried")
    }

    /**
     * A 404 must still fail on the first attempt. Retrying it would spend two
     * backoffs re-asking for a file the release does not carry, and the answer
     * would not change.
     */
    @Test
    fun `a missing manifest is not retried`() {
        publishManifest(null)

        installAndWait()

        assertEquals(AssetPackStatus.FAILED, statuses().last())
        assertEquals(1, timesRequested(manifestPath), "a 404 manifest was retried")
    }

    // ── cancellation is honoured before the first request ────────────────

    /**
     * Every other read of the cancellation flag sits past the manifest fetch, so
     * a pack cancelled while queued behind another one still spent a request --
     * and on a stalled connection, up to three read timeouts of it, with the
     * first-run queue waiting behind it.
     *
     * Made deterministic by blocking the task inside the disk-space pre-flight,
     * which is the last thing that happens before the check under test, rather
     * than racing `cancel()` against the executor.
     */
    @Test
    fun `a cancelled install does not request anything`() {
        publishManifest("$zipDigest  toolchain_test.zip\n")

        val reachedPreflight = CountDownLatch(1)
        val release = CountDownLatch(1)
        every { anyConstructed<StatFs>().availableBytes } answers {
            reachedPreflight.countDown()
            release.await(10, TimeUnit.SECONDS)
            8L * 1024 * 1024 * 1024
        }

        val manager = manager()
        manager.install("toolchain_test")
        assertTrue(reachedPreflight.await(10, TimeUnit.SECONDS), "the task never reached the pre-flight")

        manager.cancel("toolchain_test")
        release.countDown()

        // Waited on the task's own bookkeeping rather than on its CANCELED
        // report: downloadViaHttp drops its token in the same finally that makes
        // that report, and drops it first, so the token going is the earlier of
        // the two signals and this waits for the whole task either way.
        val tokens = outstanding()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (tokens.containsKey("toolchain_test") && System.nanoTime() < deadline) Thread.sleep(20)
        assertFalse(tokens.containsKey("toolchain_test"), "the cancelled task never finished")

        assertEquals(0, timesRequested(manifestPath), "a cancelled install still fetched the manifest")
        assertEquals(0, timesRequested(zipPath), "a cancelled install still fetched the payload")
    }

    /**
     * A cancelled transfer says so, to the manager that began it.
     *
     * Every read of the cancellation flag leaves through a bare `return@execute`,
     * so the download used to end in silence, and silence reaches the one party
     * nothing else can speak for: a report goes to the manager that began the
     * download and to no other. The toolchain screen takes the pack out of its
     * own outstanding set when Cancel is tapped, but that set belongs to the
     * screen the tap happened on, while the cancel token is process-wide so that
     * a rebuilt screen can stop a transfer the destroyed one began. Cancelled
     * that way, the destroyed screen's set kept the pack and the Play Core
     * registration `ToolchainActivity.shouldReleaseSubscription` hands back only
     * when that set empties, for the life of the process and once per repetition.
     * The first-run queue is the other reader: `handleDownloadState` advances on
     * a terminal status, so a pack cancelled from the toolchain screen left its
     * row where it was and every pack queued behind it waiting.
     *
     * Blocked inside the disk-space pre-flight rather than raced against the
     * executor, exactly as the queued-cancel case above.
     *
     * NEGATIVE CONTROL: drop the `report(packName, AssetPackStatus.CANCELED, 0)`
     * from the `finally` in `downloadViaHttp` and this goes red on a status list
     * that ends at the PENDING the request was published with.
     */
    @Test
    fun `a cancelled download reports that it stopped`() {
        publishManifest("$zipDigest  toolchain_test.zip\n")

        val reachedPreflight = CountDownLatch(1)
        val release = CountDownLatch(1)
        every { anyConstructed<StatFs>().availableBytes } answers {
            reachedPreflight.countDown()
            release.await(10, TimeUnit.SECONDS)
            8L * 1024 * 1024 * 1024
        }

        val manager = manager()
        manager.install("toolchain_test")
        assertTrue(reachedPreflight.await(10, TimeUnit.SECONDS), "the task never reached the pre-flight")

        manager.cancel("toolchain_test")
        release.countDown()

        // The report is the last thing the task does, after the token it is
        // waited on elsewhere has already gone, so this waits for the report
        // itself rather than for the bookkeeping that precedes it.
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!statuses().contains(AssetPackStatus.CANCELED) && System.nanoTime() < deadline) {
            Thread.sleep(20)
        }
        assertTrue(
            statuses().contains(AssetPackStatus.CANCELED),
            "the cancelled download reported nothing, so the screen that began it keeps the " +
                "pack outstanding and its Play Core listener with it: $events",
        )
        assertFalse(
            statuses().contains(AssetPackStatus.COMPLETED),
            "the cancelled download installed the toolchain anyway: $events",
        )
    }

    @Test
    fun `a verifiable release fetches the manifest and then the payload`() {
        // The other half of the ordering test: it must not conclude that
        // "never downloads the ZIP" is correct behaviour in general.
        publishManifest("$zipDigest  toolchain_test.zip\n")

        installAndWait()

        assertEquals(1, timesRequested(manifestPath))
        assertEquals(1, timesRequested(zipPath), "the payload was not downloaded on a release that vouches for it")
    }

    /**
     * The pin, proved by behaviour rather than by string arithmetic.
     *
     * `LatestReleasePinningTest` checks the URL functions against inputs it
     * chooses, which cannot tell a pin that engages from one that is never
     * called. Here the release is served ONLY under its concrete tag: the
     * `latest/download/` paths answer 404. So the install can succeed only if
     * `pinLatest` resolved the alias and built both URLs from the answer, and
     * deleting the call turns this red rather than leaving it green.
     */
    @Test
    fun `an install resolves latest once and fetches both files from that release`() {
        publishFrom("/o/r/releases/latest/download")
        val tagged = "/o/r/releases/download/v9.9.9"

        server.redirects = mapOf(
            "/o/r/releases/latest" to "http://127.0.0.1:${server.port}/o/r/releases/tag/v9.9.9"
        )
        // Deliberately NOT serving anything under latest/download/. If the pin
        // does not engage, both requests 404 and the install reports FAILED.
        server.routes = mapOf(
            "$tagged/toolchain_test.zip" to zipBytes,
            "$tagged/toolchains.sha256" to "$zipDigest  toolchain_test.zip\n".toByteArray(),
        )

        installAndWait()

        assertTrue(
            statuses().contains(AssetPackStatus.COMPLETED),
            "the install did not complete, so the alias was never resolved: ${statuses()}",
        )
        assertEquals(1, timesRequested("/o/r/releases/latest"), "the alias was not resolved exactly once")
        assertEquals(1, timesRequested("$tagged/toolchains.sha256"), "the manifest did not come from the pinned release")
        assertEquals(1, timesRequested("$tagged/toolchain_test.zip"), "the payload did not come from the pinned release")
        assertEquals(
            0,
            timesRequested("/o/r/releases/latest/download/toolchain_test.zip"),
            "the unpinned URL was used even though the alias resolved",
        )
    }

    /**
     * And the floor underneath it.
     *
     * The alias answers 404 here, so nothing can be pinned. The install must
     * still work, through the unpinned URL, because that is what shipped before
     * pinning existed and a resolution failure must never cost more than the
     * behaviour it replaced.
     */
    @Test
    fun `an install still works when the alias cannot be resolved`() {
        publishFrom("/o/r/releases/latest/download")

        // No redirects map at all: /o/r/releases/latest answers 404.
        publishManifest("$zipDigest  toolchain_test.zip\n")

        installAndWait()

        assertTrue(
            statuses().contains(AssetPackStatus.COMPLETED),
            "a failed resolution cost the install: ${statuses()}",
        )
        assertEquals(1, timesRequested(manifestPath), "the manifest was not fetched from the unpinned URL")
        assertEquals(1, timesRequested(zipPath), "the payload was not fetched from the unpinned URL")
    }

    // -- a pack already being fetched is not fetched again --

    /**
     * The rotation, from the other side of the claim that could not see it.
     *
     * `installsInFlight` is claimed only where the two delivery paths converge,
     * once the archive has been downloaded and expanded, so for the whole of a
     * transfer -- 64 MB for Java 21, minutes on a phone connection -- it reads
     * free. `ToolchainActivity` declares no `configChanges`, so turning the phone
     * destroys it and rebuilds it with a second manager whose card knows nothing
     * of the download still running and offers Install again. The tap spent the
     * whole download a second time; the claim further down then made exactly one
     * of the two copies happen, so the disk was right and the data allowance was
     * not.
     *
     * Arranged as the state that rotation leaves: a token in the process-wide map
     * for a download this manager did not start. Removing the check in
     * `downloadViaHttp` turns this red -- both files are requested.
     */
    @Test
    fun `a pack with a download already outstanding is not downloaded again`() {
        publishManifest("$zipDigest  toolchain_test.zip\n")
        outstanding()["toolchain_test"] = newDownloadToken()

        // The decline happens on the calling thread, before anything is queued,
        // so there is nothing to wait for.
        manager().install("toolchain_test")

        assertEquals(
            listOf(AssetPackStatus.UNKNOWN), statuses(),
            "a second request for a pack already downloading did not decline: $events",
        )
        assertEquals(0, timesRequested(manifestPath), "the manifest was fetched a second time")
        assertEquals(0, timesRequested(zipPath), "the payload was downloaded a second time")
    }

    // -- which release an install is pinned to --

    /**
     * A build fetches from its own release when that release publishes the asset,
     * and does not consult `latest` at all.
     *
     * `latest` names whichever release is newest at the moment of the request,
     * which is not necessarily the one this app was built alongside. Measured on
     * 2026-08-19 with `latest` naming v1.1.0: `releases/latest/download/
     * toolchain_go.zip` answered 404 while `releases/download/v1.0.0/` answered
     * 200 for the same asset, so an installed v1.0.0 could no longer fetch a
     * payload its own release still carried.
     *
     * Only the falling-back direction was covered: the fixture never published
     * anything under the app's own tag, so every case exercised the null return.
     * A HEAD policy that started answering false -- a status outside 200..399, a
     * broadened catch -- would have taken the feature out with nothing going red.
     *
     * The tag is derived here the way production derives it rather than written
     * down, so a `versionNameSuffix` change cannot leave this asserting on a tag
     * no build produces.
     */
    @Test
    fun `an install fetches from its own release without asking latest`() {
        publishFrom("/o/r/releases/latest/download")
        val ownTag = appReleaseTag(BuildConfig.VERSION_NAME)
        assertTrue(ownTag != null, "this build's version name yields no release tag")
        val own = "/o/r/releases/download/$ownTag"

        // Served ONLY under the app's own tag. Nothing under latest/download/,
        // and no redirect for /o/r/releases/latest either, so an install can
        // succeed only by pinning to its own release.
        server.routes = mapOf(
            "$own/toolchain_test.zip" to zipBytes,
            "$own/toolchains.sha256" to "$zipDigest  toolchain_test.zip\n".toByteArray(),
        )

        installAndWait()

        assertEquals(
            AssetPackStatus.COMPLETED, statuses().last(),
            "the install did not take its own release: ${statuses()}",
        )
        assertEquals(
            0, timesRequested("/o/r/releases/latest"),
            "the alias was resolved even though this build's own release publishes the asset",
        )
        assertEquals(
            1, timesRequested("$own/toolchains.sha256"),
            "the manifest did not come from this build's own release",
        )
        // Two: the HEAD that asks whether the asset is published, then the GET.
        assertEquals(
            2, timesRequested("$own/toolchain_test.zip"),
            "expected a HEAD and a GET against this build's own release",
        )
    }

    /**
     * And the fallback when the own-release probe says no.
     *
     * The asset is published only under a different tag, reached through the
     * alias, so the own-release HEAD must 404 and the install must carry on to
     * `latest` rather than refusing. Making `assetIsPublished` accept a 404 turns
     * this red: the pin would name a release that does not carry the file and the
     * install would fail on the manifest fetch.
     */
    @Test
    fun `a release of this build that does not publish the asset falls back to latest`() {
        publishFrom("/o/r/releases/latest/download")
        val ownTag = appReleaseTag(BuildConfig.VERSION_NAME)
        val tagged = "/o/r/releases/download/v9.9.9"

        server.redirects = mapOf(
            "/o/r/releases/latest" to "http://127.0.0.1:${server.port}/o/r/releases/tag/v9.9.9"
        )
        server.routes = mapOf(
            "$tagged/toolchain_test.zip" to zipBytes,
            "$tagged/toolchains.sha256" to "$zipDigest  toolchain_test.zip\n".toByteArray(),
        )

        installAndWait()

        assertEquals(
            AssetPackStatus.COMPLETED, statuses().last(),
            "an own release without the asset cost the install: ${statuses()}",
        )
        assertEquals(
            1, timesRequested("/o/r/releases/download/$ownTag/toolchain_test.zip"),
            "the own-release asset was never asked about",
        )
        assertEquals(1, timesRequested("/o/r/releases/latest"), "the alias was not resolved")
        assertEquals(1, timesRequested("$tagged/toolchain_test.zip"), "the payload was not fetched")
    }

    // -- a probe that is not answered does not choose the release --

    /**
     * The newest release, installable in every respect, so that an install which ends up there is the
     * defect and not a lucky outcome. Reached through the alias.
     */
    private fun serveNewestRelease(tag: String = "v9.9.9") {
        server.redirects = mapOf(
            "/o/r/releases/latest" to "http://127.0.0.1:${server.port}/o/r/releases/tag/$tag"
        )
        server.routes = server.routes + mapOf(
            "/o/r/releases/download/$tag/toolchain_test.zip" to zipBytes,
            "/o/r/releases/download/$tag/toolchains.sha256" to "$zipDigest  toolchain_test.zip\n".toByteArray(),
        )
    }

    private val ownTag get() = appReleaseTag(BuildConfig.VERSION_NAME)!!
    private val ownRelease get() = "/o/r/releases/download/$ownTag"

    private fun assertStayedOffTheNewestRelease() {
        assertEquals(0, timesRequested("/o/r/releases/latest"), "the alias was asked after the own release failed")
        assertEquals(0, timesRequested("/o/r/releases/download/v9.9.9/toolchains.sha256"), "the newest release's manifest was fetched")
        assertEquals(0, timesRequested("/o/r/releases/download/v9.9.9/toolchain_test.zip"), "the newest release's payload was fetched")
    }

    /**
     * A HEAD that gets no answer used to read as "this release lacks the asset", so a stalled connection
     * took a 1.11.0 install to the NEWEST release's toolchains. Only a 404 says the release lacks it.
     *
     * Reverting `assetIsPublished` to answer false for an IOException turns this red: the install
     * completes from v9.9.9.
     */
    @Test
    fun `a probe of this build's release that gets no answer is a network failure, not another release`() {
        publishFrom("/o/r/releases/latest/download")
        serveNewestRelease()
        server.dropped = setOf("$ownRelease/toolchain_test.zip")

        installAndWait()

        assertEquals(AssetPackStatus.FAILED, statuses().last(), "the install went on without an answer: $events")
        assertEquals(listOf(ToolchainFailure.NETWORK), synchronized(reasons) { reasons.toList() })
        assertStayedOffTheNewestRelease()
        assertFalse(recorded().contains("\"test\""), "something was installed")
    }

    @Test
    fun `a probe of this build's release that answers 5xx is a network failure after three attempts`() {
        publishFrom("/o/r/releases/latest/download")
        serveNewestRelease()
        server.transientFailures = mapOf("$ownRelease/toolchain_test.zip" to 99)

        installAndWait()

        assertEquals(AssetPackStatus.FAILED, statuses().last(), "the install went on past a 503: $events")
        assertEquals(listOf(ToolchainFailure.NETWORK), synchronized(reasons) { reasons.toList() })
        assertEquals(3, timesRequested("$ownRelease/toolchain_test.zip"), "the probe was not asked three times")
        assertStayedOffTheNewestRelease()
    }

    /**
     * The other half, so that failing the probe is not just failing: one 503 is a hiccup on mobile data,
     * the manifest and the payload already ride one out, and the install stays on its own release.
     */
    @Test
    fun `a probe that fails once is asked again and the install stays on this build's release`() {
        publishFrom("/o/r/releases/latest/download")
        server.routes = mapOf(
            "$ownRelease/toolchain_test.zip" to zipBytes,
            "$ownRelease/toolchains.sha256" to "$zipDigest  toolchain_test.zip\n".toByteArray(),
        )
        server.transientFailures = mapOf("$ownRelease/toolchain_test.zip" to 1)

        installAndWait()

        assertEquals(AssetPackStatus.COMPLETED, statuses().last(), "one 503 ended the install: $events")
        // The 503, the HEAD that answers, and the GET.
        assertEquals(3, timesRequested("$ownRelease/toolchain_test.zip"))
        assertEquals(0, timesRequested("/o/r/releases/latest"))
    }

    /**
     * The same defect one step further on. `latest` that cannot be asked used to drop the pin and fetch
     * from the unpinned URL, which is the newest release again, with nothing to compare a manifest against.
     * A 404 from it still means "names nothing" (`an install still works when the alias cannot be resolved`).
     */
    @Test
    fun `an alias that cannot be asked is a network failure, not an unpinned install`() {
        publishFrom("/o/r/releases/latest/download")
        serveNewestRelease()
        server.routes = server.routes + mapOf(
            "/o/r/releases/latest/download/toolchain_test.zip" to zipBytes,
            "/o/r/releases/latest/download/toolchains.sha256" to "$zipDigest  toolchain_test.zip\n".toByteArray(),
        )
        server.transientFailures = mapOf("/o/r/releases/latest" to 99)

        installAndWait()

        assertEquals(AssetPackStatus.FAILED, statuses().last(), "the install went on without the alias: $events")
        assertEquals(listOf(ToolchainFailure.NETWORK), synchronized(reasons) { reasons.toList() })
        assertEquals(3, timesRequested("/o/r/releases/latest"))
        assertEquals(0, timesRequested("/o/r/releases/latest/download/toolchains.sha256"), "the unpinned manifest was fetched")
        assertEquals(0, timesRequested("/o/r/releases/latest/download/toolchain_test.zip"), "the unpinned payload was fetched")
    }

    // -- a signed manifest has to name the release it was fetched from --

    private fun p256(): KeyPair =
        KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()

    /**
     * Turns signature enforcement on, with a key made here, and serves the ZIP, [manifest] and a valid
     * signature of it under [dir]. The class runs with enforcement off, as a build with no embedded key
     * does, and the release line is read only under enforcement: nothing vouches for it without one.
     * tearDown puts the real values back.
     */
    private fun serveSigned(dir: String, manifest: String) {
        val keys = p256()
        ToolchainManifestVerifier.manifestPublicKeySpki = keys.public.encoded
        ToolchainManifestVerifier.requireSignedManifest = true
        val bytes = manifest.toByteArray()
        val signature = Signature.getInstance("SHA256withECDSA").run {
            initSign(keys.private)
            update(bytes)
            sign()
        }
        server.routes = mapOf(
            "$dir/toolchain_test.zip" to zipBytes,
            "$dir/toolchains.sha256" to bytes,
            "$dir/toolchains.sha256.sig" to signature,
        )
    }

    private fun assertRefusedAsAnotherRelease() {
        assertEquals(AssetPackStatus.FAILED, statuses().last(), "a manifest of another release was installed: $events")
        assertEquals(listOf(ToolchainFailure.WRONG_RELEASE), synchronized(reasons) { reasons.toList() })
        assertFalse(recorded().contains("\"test\""), "a set of another release was recorded as installed")
        assertFalse(File(filesDir, "usr/opt/test").exists(), "a set of another release was extracted")
    }

    @Test
    fun `a signed manifest that names this build's release installs`() {
        // The positive control: without it every refusal below passes against a build that refuses
        // every signed manifest.
        publishFrom("/o/r/releases/latest/download")
        serveSigned(ownRelease, "# release $ownTag\n$zipDigest  toolchain_test.zip\n")

        installAndWait()

        assertEquals(AssetPackStatus.COMPLETED, statuses().last(), "the install did not complete: $events; $reasons")
        assertTrue(reasons.isEmpty(), "unexpected failures: $reasons")
    }

    /**
     * The replay: a manifest, signature and ZIP set that a release before this one published, copied into
     * this build's release. Every byte of it is validly signed, and it used to install.
     *
     * Not downloaded either: the HEAD is the one request the payload sees, against two (the HEAD and the
     * GET) when it installs.
     *
     * Reverting the comparison in `publishedDigestFor` turns this red: the install completes.
     */
    @Test
    fun `a signed manifest from before releases were named is refused and its payload is not downloaded`() {
        publishFrom("/o/r/releases/latest/download")
        serveSigned(ownRelease, "$zipDigest  toolchain_test.zip\n")

        installAndWait()

        assertRefusedAsAnotherRelease()
        assertEquals(1, timesRequested("$ownRelease/toolchain_test.zip"), "the payload was downloaded after the refusal")
    }

    @Test
    fun `a signed manifest that names another release is refused and its payload is not downloaded`() {
        publishFrom("/o/r/releases/latest/download")
        serveSigned(ownRelease, "# release v0.0.1\n$zipDigest  toolchain_test.zip\n")

        installAndWait()

        assertRefusedAsAnotherRelease()
        assertEquals(1, timesRequested("$ownRelease/toolchain_test.zip"), "the payload was downloaded after the refusal")
    }

    @Test
    fun `a release line that is not the first line does not count`() {
        publishFrom("/o/r/releases/latest/download")
        serveSigned(ownRelease, "$zipDigest  toolchain_test.zip\n# release $ownTag\n")

        installAndWait()

        assertRefusedAsAnotherRelease()
    }

    @Test
    fun `a signed manifest is compared with the tag latest named when the own release lacks the asset`() {
        publishFrom("/o/r/releases/latest/download")
        server.redirects = mapOf(
            "/o/r/releases/latest" to "http://127.0.0.1:${server.port}/o/r/releases/tag/v9.9.9"
        )
        serveSigned("/o/r/releases/download/v9.9.9", "# release v9.9.9\n$zipDigest  toolchain_test.zip\n")

        installAndWait()

        assertEquals(AssetPackStatus.COMPLETED, statuses().last(), "the install did not complete: $events; $reasons")
        assertEquals(1, timesRequested("/o/r/releases/latest"))
    }

    /**
     * The release this build belongs to is not the one `latest` names: a set of this build's own release,
     * replayed into the newer one, is refused as it is in the build's own release.
     */
    @Test
    fun `a signed manifest that names another release than the one latest named is refused`() {
        publishFrom("/o/r/releases/latest/download")
        server.redirects = mapOf(
            "/o/r/releases/latest" to "http://127.0.0.1:${server.port}/o/r/releases/tag/v9.9.9"
        )
        serveSigned("/o/r/releases/download/v9.9.9", "# release $ownTag\n$zipDigest  toolchain_test.zip\n")

        installAndWait()

        assertRefusedAsAnotherRelease()
        assertEquals(0, timesRequested("/o/r/releases/download/v9.9.9/toolchain_test.zip"), "the payload was downloaded")
    }

    @Test
    fun `when no release was pinned the manifest has to name one, and any is accepted`() {
        // The unpinned URL is the floor under every resolution failure, and it has no tag in it to
        // compare. It still refuses a manifest of the shape that cannot be told from a replay.
        publishFrom("/download")
        serveSigned("/download", "$zipDigest  toolchain_test.zip\n")

        installAndWait()

        assertRefusedAsAnotherRelease()
        assertEquals(0, timesRequested(zipPath), "the payload was downloaded after the refusal")
    }

    @Test
    fun `when no release was pinned a signed manifest that names one installs`() {
        publishFrom("/download")
        serveSigned("/download", "# release v1.2.3\n$zipDigest  toolchain_test.zip\n")

        installAndWait()

        assertEquals(AssetPackStatus.COMPLETED, statuses().last(), "the install did not complete: $events; $reasons")
    }

    /**
     * Without enforcement nothing signs the line, and anyone who can replace the assets can write it.
     * An unprovisioned build keeps what it documents: HTTPS-pinned SHA-256 verification.
     */
    @Test
    fun `an unprovisioned build does not read the release line`() {
        publishFrom("/o/r/releases/latest/download")
        server.routes = mapOf(
            "$ownRelease/toolchain_test.zip" to zipBytes,
            "$ownRelease/toolchains.sha256" to "# release v0.0.1\n$zipDigest  toolchain_test.zip\n".toByteArray(),
        )

        installAndWait()

        assertEquals(AssetPackStatus.COMPLETED, statuses().last(), "the install did not complete: $events; $reasons")
    }

    // -- redirects on the payload itself --

    /**
     * The download follows a redirect, which is what every real fetch does:
     * `releases/download/<tag>/<asset>` answers 302 to a signed CDN address.
     *
     * Here so that the hop resolution is exercised in production rather than only
     * against inputs a test chooses. `nextRedirectUrl` is what the loop advances
     * with, and a version of it that returned the URL it was given would spend
     * MAX_REDIRECTS hops and fail the install rather than fetching anything.
     */
    @Test
    fun `a payload served through a redirect is still fetched and verified`() {
        publishManifest("$zipDigest  toolchain_test.zip\n")
        val moved = "/cdn/signed-toolchain_test.zip"
        server.routes = server.routes + (moved to zipBytes)
        server.redirects = mapOf(zipPath to "http://127.0.0.1:${server.port}$moved")

        installAndWait()

        assertEquals(
            AssetPackStatus.COMPLETED, statuses().last(),
            "a redirected payload was not followed: $events",
        )
        assertEquals(1, timesRequested(zipPath), "the original URL was not asked for")
        assertEquals(1, timesRequested(moved), "the redirect was not followed")
    }

    @Test
    fun `a release that does not publish the manifest says so, and does not blame the network`() {
        // The manifest 404s, which arrives as MissingFromRelease. It extends
        // IOException and used to be caught with it, so the user was told to
        // check their connection for a file the release does not contain.
        publishManifest(null)

        installAndWait()

        assertTrue(statuses().contains(AssetPackStatus.FAILED), "the install should have been refused")
        assertEquals(
            listOf(ToolchainFailure.NOT_PUBLISHED),
            synchronized(reasons) { reasons.toList() },
            "a file the release never published is not a network fault",
        )
    }

    // -- what the transfer reports, and what it does when it is stopped --

    /**
     * Serves a pack big enough to be read many times over, and publishes the
     * digest for it. [publishFrom] is called again because the registry fixture
     * quotes the payload's size, and it was built for the small one.
     */
    private fun serveLargePack(payloadBytes: Int) {
        zipBytes = packZip(payloadBytes)
        publishFrom(releaseDir)
        publishManifest("$zipDigest  toolchain_test.zip\n")
    }

    /**
     * Progress is a figure, not a heartbeat.
     *
     * The read loop reports into a 8 KB buffer, and the percentage it carries has
     * 86 values to take, so a 55 MB toolchain reported 6,763 times to say 86
     * different things. Every one of those is posted to the main thread by both
     * consumers: `ToolchainActivity` rebinds the card and the first-run row
     * re-formats its text, neither of which returns early on an unchanged value.
     *
     * The two assertions are independent. The first says the loop no longer
     * reports per read -- the transfer is at least [minimumReads] reads long, and
     * it cannot be shortened, because a socket read may return less than the
     * buffer but never more. The second says nothing repeats.
     *
     * NEGATIVE CONTROL: drop the `if (percent != lastReported)` guard in
     * `downloadFile` and this goes red on both. Measured.
     */
    @Test
    fun `a long transfer reports each percentage once rather than each read`() {
        serveLargePack(1_400_000)

        installAndWait()

        val downloading = synchronized(events) {
            events.filter { it.second == AssetPackStatus.DOWNLOADING }.map { it.third }
        }
        // 8192 is DOWNLOAD_BUFFER_SIZE. Named here rather than read from the
        // class because it is the figure the assertion is about.
        val minimumReads = zipBytes.size / 8192
        assertTrue(
            minimumReads > 100,
            "the fixture served ${zipBytes.size} bytes, which is not a transfer worth counting",
        )
        assertTrue(
            downloading.size >= 50,
            "only ${downloading.size} progress reports for a ${zipBytes.size}-byte transfer; " +
                "this case cannot tell a dedupe from a progress channel that went silent",
        )
        assertTrue(
            downloading.size < minimumReads,
            "${downloading.size} reports for at least $minimumReads reads: the loop is " +
                "still reporting per read rather than per percentage",
        )
        assertEquals(
            downloading.distinct(), downloading,
            "the same percentage was reported more than once, and each one costs a main " +
                "thread post and a card rebind",
        )
    }

    /**
     * Cancel is honoured after the payload has arrived, not only during it.
     *
     * The flag was read three times on the success path and all three sat before
     * the digest check, so a cancel from that point on was collected by nobody:
     * the archive was hashed, expanded and copied into `usr/` -- about 180 MB for
     * Java 21 -- and recorded as installed. The card offers Cancel throughout,
     * because TRANSFERRING is one of the states that draws it.
     *
     * Deterministic without a race: the cancel is issued from inside the report
     * that opens the window. `downloadViaHttp` reports TRANSFERRING once, on the
     * download's own thread, between the digest check and the extraction, so by
     * the time it returns the flag is set and every later read of it is under
     * test.
     *
     * NEGATIVE CONTROL: remove the `if (download.cancelled)` check that precedes
     * `installFromDirectory` and this goes red -- COMPLETED is reported and the
     * record names the toolchain. Measured. The sibling check one step earlier,
     * between the digest and the extraction, is the same predicate at the other
     * expensive boundary and nothing here can land a cancel inside the digest
     * hash, which emits no report to fire from.
     */
    @Test
    fun `a cancel after the payload arrives installs nothing`() {
        publishManifest("$zipDigest  toolchain_test.zip\n")

        val manager = ToolchainManager(context)
        manager.onStateChange = { pack, status, percent, why, _ ->
            if (why != null) reasons.add(why)
            events.add(Triple(pack, status, percent))
            // The user's own tap, through the same call the Cancel button makes.
            if (status == AssetPackStatus.TRANSFERRING) manager.cancel("toolchain_test")
        }
        manager.install("toolchain_test")

        // The task's own bookkeeping is what says it finished, exactly as the
        // queued-cancel case above waits, and for the reason given there.
        val tokens = outstanding()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        while (tokens.containsKey("toolchain_test") && System.nanoTime() < deadline) Thread.sleep(20)
        assertFalse(tokens.containsKey("toolchain_test"), "the cancelled task never finished")

        assertTrue(
            statuses().contains(AssetPackStatus.TRANSFERRING),
            "the download never reached the window this case is about: ${statuses()}",
        )
        assertFalse(
            statuses().contains(AssetPackStatus.COMPLETED),
            "a cancelled install reported itself complete: $events",
        )
        assertFalse(
            recorded().contains("\"test\""),
            "the toolchain the user cancelled was installed anyway: ${recorded()}",
        )
    }

    /**
     * A dropped transfer costs the bytes it did not get, not the bytes it did.
     *
     * Every attempt used to open the destination truncating and ask for the whole
     * file, so a connection dropping at 50 MB of the 55.4 MB Java ZIP spent those
     * 50 MB again, and three attempts could spend about 166 MB of a metered
     * allowance on one toolchain. This is the delivery path every non-Play
     * install uses, including the APKs the project publishes itself.
     *
     * The digest is what makes resuming safe to do at all: an append that lands
     * at the wrong offset produces an archive the release did not publish, and
     * the check refuses it. So the two assertions are complementary -- the Range
     * header says bytes were saved, and COMPLETED says the file assembled from
     * two responses is byte for byte the published one.
     *
     * NEGATIVE CONTROL: the run still ends in COMPLETED without the resume,
     * because the fixture serves the whole body on the second request. Only the
     * header assertion goes red.
     */
    @Test
    fun `a transfer that drops picks up where it stopped`() {
        serveLargePack(300_000)
        val cut = 120_000
        server.truncateFirstResponse = mapOf(zipPath to cut)

        installAndWait()

        assertEquals(
            AssetPackStatus.COMPLETED, statuses().last(),
            "the resumed archive did not match the published digest: $events",
        )
        assertEquals(2, timesRequested(zipPath), "expected one dropped attempt and one retry")
        val ranges = synchronized(server.requestedRanges) {
            server.requestedRanges.filterNotNull()
        }
        assertEquals(1, ranges.size, "expected exactly one resumed request, got $ranges")
        // Not the exact offset: what survived the drop is however much of the
        // 120,000 bytes reached the client before the socket closed, and the
        // resume is right whatever that is. What must be true is that it asked
        // for a remainder rather than for the file.
        val resumeFrom = ranges[0].removePrefix("bytes=").removeSuffix("-").toLong()
        assertTrue(
            resumeFrom in 1..cut.toLong(),
            "the retry asked from byte $resumeFrom, which is not where the first attempt stopped",
        )
    }

    /**
     * An origin that refuses the resume offset is recovered from, not asked
     * again in the same words.
     *
     * The `Range` a retry sends is derived from the bytes already on disk, so a
     * 416 is a refusal every attempt in the loop repeats verbatim: all three
     * fail identically, minutes apart, and the user is told to check their
     * connection about an origin that is answering perfectly well. Dropping the
     * partial file is the only thing that changes what the next attempt asks
     * for, which is why it happens between attempts rather than inside one.
     *
     * NEGATIVE CONTROL: take `zipFile.delete()` out of the RangeRefused branch
     * and this ends in FAILED, having sent the same refused Range twice.
     */
    @Test
    fun `an origin that refuses the resume offset is asked for the whole file`() {
        serveLargePack(300_000)
        // The truncation is what puts bytes on disk for the retry to resume
        // from; the refusal is what the retry then runs into.
        server.truncateFirstResponse = mapOf(zipPath to 120_000)
        server.refuseRange = setOf(zipPath)

        installAndWait()

        assertEquals(
            AssetPackStatus.COMPLETED, statuses().last(),
            "a refused resume ended the install instead of starting it again: $events",
        )
        val ranges = synchronized(server.requestedRanges) {
            server.requestedRanges.filterNotNull()
        }
        assertEquals(
            1, ranges.size,
            "expected one refused resume and then a request for the whole file, got $ranges",
        )
    }

    /**
     * The progress bar divides by what crosses the network, not by what the
     * toolchain unpacks to.
     *
     * `install` handed one figure to the download for two jobs. The space gate
     * needs the unpacked size, and the bar needs the transfer size, and they
     * differ by about three times: for Java 21, 186,000,000 against a 64,000,000
     * byte ZIP. A response with no Content-Length -- a chunked proxy on the path
     * -- has nothing else to divide by, so the bar topped out near 30% and sat
     * there for the rest of the transfer.
     */
    @Test
    fun `progress with no declared length divides by the download size`() {
        zipBytes = packZip(200_000)
        publishFrom(releaseDir, unpackedBytes = zipBytes.size * 3L)
        publishManifest("$zipDigest  toolchain_test.zip\n")
        server.omitContentLength = setOf(zipPath)

        installAndWait()

        val furthest = synchronized(events) {
            events.filter { it.second == AssetPackStatus.DOWNLOADING }.maxOf { it.third }
        }
        // 85 is where the download's own share of the bar ends; the rest belongs
        // to the extraction and the copy.
        assertTrue(
            furthest >= 80,
            "the bar stopped at $furthest% for a transfer that finished: the denominator " +
                "is the unpacked size rather than the download size",
        )
    }

    @Test
    fun `a payload that does not match the published digest says that`() {
        // A manifest that names the ZIP with someone else's digest. The bytes
        // arrive complete and wrong, which is the one case Content-Length cannot
        // see, and the reason has to distinguish it from a dropped connection.
        publishManifest("${"0".repeat(64)}  toolchain_test.zip\n")

        installAndWait()

        assertEquals(
            listOf(ToolchainFailure.DIGEST),
            synchronized(reasons) { reasons.toList() },
            "a complete body with the wrong digest is its own answer",
        )
    }

    /**
     * A write that cannot finish is answered by the stage it happened in, not by
     * the transfer that had already succeeded.
     *
     * Unpacking is the second bulk write an install performs, and about 180 MB of
     * it for the Java 21 that ships today. The copy into `usr/` that follows has
     * caught its own IOException and reported STORAGE ever since a device with a
     * full disk was told to check its connection; the unpacking had no such
     * catch, so the identical event one stage earlier unwound into the
     * `catch (e: IOException)` that speaks for the transfer and came out as
     * "Download failed. Check your connection and try again." The remedy that
     * message names is a better connection, so the user moves to wifi and retries
     * for ever, while the disk stays full.
     *
     * Driven with an archive cut short rather than with a full disk, which no JVM
     * test can arrange: what is being pinned is which stage answers, and both
     * causes reach it the same way. The digest is published for the truncated
     * bytes, so the check above passes and the failure lands where it is meant to.
     */
    @Test
    fun `an unpacking that cannot finish is not reported as a network failure`() {
        // Cut inside the payload entry's compressed data: the local header is
        // read, the entry opens, and the deflate stream ends before it should.
        zipBytes = packZip(64 * 1024).let { it.copyOf(it.size - 4_096) }
        publishFrom(releaseDir)
        publishManifest("$zipDigest  toolchain_test.zip\n")

        installAndWait()

        assertEquals(
            listOf(ToolchainFailure.STORAGE),
            synchronized(reasons) { reasons.toList() },
            "the unpacking ran out of somewhere to write and the user was told about " +
                "their connection",
        )
        assertFalse(
            File(filesDir, "usr/opt/test").exists(),
            "a half-unpacked tree was copied into usr/ anyway",
        )
    }

    // ── an installed toolchain is credited, and the credit is confirmed ───

    /** A file of [bytes] length with nothing written, which `File.length()` reports in full. */
    private fun sparse(path: String, bytes: Long) {
        val file = File(filesDir, path)
        file.parentFile?.mkdirs()
        java.io.RandomAccessFile(file, "rw").use { it.setLength(bytes) }
    }

    /** The record an earlier install of this fixture's build left, naming the root its files went to. */
    private fun recordInstalled() {
        File(filesDir, "home/.vscodroid/toolchains.json").writeText(
            """[{"name":"test","displayName":"Test","installRoot":"usr/opt/test"}]"""
        )
    }

    /**
     * 800 MB free is more than a reinstall of a 400 MB tree needs (750 MB: one tree
     * plus its largest file, 300 MB) and less than a first install does (850 MB).
     * Planted files carry the credit; the extracted payload overwrites one of them.
     */
    @Test
    fun `a reinstall that fits only with the credit installs`() {
        zipBytes = packZip(2_048)
        publishFrom(releaseDir, unpackedBytes = 400_000_000L)
        publishManifest("$zipDigest  toolchain_test.zip\n")
        recordInstalled()
        sparse("usr/opt/test/payload.bin", 300_000_000L)
        sparse("usr/opt/test/lib.bin", 100_000_000L)
        every { anyConstructed<StatFs>().availableBytes } returns 800_000_000L

        installAndWait()

        assertEquals(AssetPackStatus.COMPLETED, statuses().last(), "the reinstall was refused: $events")
        assertEquals(
            2_048L,
            File(filesDir, "usr/opt/test/payload.bin").length(),
            "the payload was not written over the installed file",
        )
    }

    /** The control: the same device with nothing installed is refused, before anything is fetched. */
    @Test
    fun `the same device is refused when nothing is installed`() {
        zipBytes = packZip(2_048)
        publishFrom(releaseDir, unpackedBytes = 400_000_000L)
        publishManifest("$zipDigest  toolchain_test.zip\n")
        every { anyConstructed<StatFs>().availableBytes } returns 800_000_000L

        installAndWait()

        assertEquals(listOf(ToolchainFailure.STORAGE), synchronized(reasons) { reasons.toList() })
        assertEquals(0, timesRequested(zipPath), "the archive was fetched for a device that cannot hold it")
    }

    /**
     * The credit rests on a record, and the record does not say which files the
     * payload will replace. The archive here carries a file the installed tree
     * does not have and none of its own, so the copy would add the whole tree, and
     * the device that was admitted on the credit does not have the room. The
     * refusal comes before the copy, so the installed files are untouched.
     */
    @Test
    fun `a credit the extracted files do not honour is refused before anything is copied`() {
        zipBytes = packZip(2_048)
        publishFrom(releaseDir, unpackedBytes = 400_000_000L)
        publishManifest("$zipDigest  toolchain_test.zip\n")
        recordInstalled()
        sparse("usr/opt/test/old-a.bin", 300_000_000L)
        sparse("usr/opt/test/old-b.bin", 100_000_000L)
        // The pre-flight reads the free space once, then the extraction has used some.
        // 420 MB is more than the record's own files would leave the copy needing
        // (350 MB: the margin and the 300 MB file it writes beside) and less than the
        // archive really adds (450 MB: the whole tree and the margin), so only a check
        // that measures the extracted files against the installed ones refuses it.
        var reads = 0
        every { anyConstructed<StatFs>().availableBytes } answers {
            if (reads++ == 0) 800_000_000L else 420_000_000L
        }

        installAndWait()

        assertEquals(
            listOf(ToolchainFailure.STORAGE),
            synchronized(reasons) { reasons.toList() },
            "the install was not refused for space: $events",
        )
        assertFalse(
            File(filesDir, "usr/opt/test/payload.bin").exists(),
            "the copy started although the device had no room for it",
        )
        assertEquals(300_000_000L, File(filesDir, "usr/opt/test/old-a.bin").length())
        assertEquals(1, timesRequested(zipPath), "the refusal should come after the download, not before it")
    }

    // ── what a killed copy left is given back before a refusal ───────────

    /**
     * Where the atomic writer of a copy that was killed partway left its temporary file: beside the file it was
     * replacing, under the name the writer gives it. Only the next write into that folder removes it, and that comes
     * after the checks of free room.
     */
    private fun strayCopy(folder: String, bytes: Long): File {
        val hash = Integer.toUnsignedString("libbig.so".hashCode(), 16)
        val stray = File(filesDir, "$folder/.vscodroid-$hash-${java.util.UUID.randomUUID()}.tmp~")
        sparse(stray.relativeTo(filesDir).path, bytes)
        return stray
    }

    /** The same device as the refusal above, which a killed copy's 100 MB file is all that keeps from installing. */
    @Test
    fun `a pre-flight about to refuse first takes back what a killed copy left`() {
        zipBytes = packZip(2_048)
        publishFrom(releaseDir, unpackedBytes = 400_000_000L)
        publishManifest("$zipDigest  toolchain_test.zip\n")
        val stray = strayCopy("usr/lib", 100_000_000L)
        every { anyConstructed<StatFs>().availableBytes } answers {
            800_000_000L + if (stray.exists()) 0L else 100_000_000L
        }

        installAndWait()

        assertEquals(AssetPackStatus.COMPLETED, statuses().last(), "refused for room a killed copy held: $events")
        assertFalse(stray.exists(), "the killed copy's temporary file is still there")
    }

    /**
     * The check after the extraction asks the same. The stray sits outside the recorded tree, so the first check,
     * which the credit passes, has no reason to look for it.
     */
    @Test
    fun `the check after the extraction also takes back what a killed copy left`() {
        zipBytes = packZip(2_048)
        publishFrom(releaseDir, unpackedBytes = 400_000_000L)
        publishManifest("$zipDigest  toolchain_test.zip\n")
        recordInstalled()
        sparse("usr/opt/test/old-a.bin", 300_000_000L)
        sparse("usr/opt/test/old-b.bin", 100_000_000L)
        val stray = strayCopy("usr/lib", 100_000_000L)
        var reads = 0
        every { anyConstructed<StatFs>().availableBytes } answers {
            if (reads++ == 0) 800_000_000L else 420_000_000L + if (stray.exists()) 0L else 100_000_000L
        }

        installAndWait()

        assertEquals(AssetPackStatus.COMPLETED, statuses().last(), "refused for room a killed copy held: $events")
        assertFalse(stray.exists(), "the killed copy's temporary file is still there")
    }
}
