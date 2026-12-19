package com.vscodroid.setup

import android.os.StatFs
import com.google.android.play.core.assetpacks.model.AssetPackStatus
import com.vscodroid.BuildConfig
import com.vscodroid.util.Logger
import com.vscodroid.util.StorageManager
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files

/**
 * HTTP fallback downloader for sideloaded and debug installs without Play Asset Delivery.
 *
 * Coordinates release pinning, digest manifest and ECDSA P-256 signature verification
 * (and that the signed manifest names the release the install was pinned to),
 * resumable ZIP download, extraction, and abandoned staging directory cleanup on
 * [ToolchainManager.ioExecutor].
 */
internal class ToolchainHttpDownloader(private val manager: ToolchainManager) {

    /**
     * A request the release cannot answer, now or on a third attempt.
     */
    private class MissingFromRelease(message: String) : IOException(message)

    /**
     * A manifest signature that is missing, oversized, malformed, or fails ECDSA P-256 verification.
     */
    private class ManifestSignatureInvalid(message: String) : IOException(message)

    /**
     * A validly signed manifest that names no release, or another one than the release it was fetched from.
     */
    private class ReleaseMismatch(message: String) : IOException(message)

    /**
     * A `Range` the origin will not serve: HTTP 416.
     */
    private class RangeRefused(message: String) : IOException(message)

    private companion object {
        private const val HTTP_TIMEOUT_MS = 30_000     // 30s connect + read timeout
        private const val MAX_RETRIES = 2
        private const val DOWNLOAD_BUFFER_SIZE = 8192
        private const val MAX_REDIRECTS = 5
    }

    /** Disconnects an active HTTP request off the calling thread so UI cancel stays non-blocking. */
    fun disconnectAsync(conn: HttpURLConnection) {
        Thread({ runCatching { conn.disconnect() } }, "toolchain-cancel").apply {
            isDaemon = true
            start()
        }
    }

    /**
     * The bytes free for a toolchain copy that needs [required], measured again after the strays
     * of a killed copy under `usr/` are removed when they are what stands between the two.
     */
    fun freeBytesFor(required: Long): Long {
        val free = StatFs(manager.context.filesDir.absolutePath).availableBytes
        if (free >= required || confinedToolchainPath(manager.context.filesDir, "usr") == null) return free
        if (sweepStrayTempsUnder(File(manager.context.filesDir, "usr")) == 0L) return free
        return StatFs(manager.context.filesDir.absolutePath).availableBytes
    }

    /**
     * The existing payload the record names for this build, without shared directories or links.
     *
     * No credit unless the record's `displayName` matches [displayName], the registry's name for
     * the build about to be downloaded.
     */
    private fun recordedInstallSpace(name: String, displayName: String?, recordedBytes: Long): InstalledTree {
        val state = manager.readStateFile()
        val filesDir = manager.context.filesDir
        for (i in 0 until state.length()) {
            val entry = state.optJSONObject(i) ?: continue
            if (entry.optString("name") != name) continue
            if (displayName == null || entry.optString("displayName") != displayName) return InstalledTree.NONE
            val paths = buildSet {
                add(entry.optString("installRoot", ""))
                ownedPaths(filesDir, entry, manager.tag).forEach { add(it.relativeTo(filesDir).path) }
                entry.optJSONArray("binaries")?.let { values ->
                    for (j in 0 until values.length()) add(values.optString(j, ""))
                }
                entry.optJSONArray("libs")?.let { values ->
                    for (j in 0 until values.length()) add("usr/lib/${values.optString(j, "")}")
                }
            }.filter(::isOwnedPathName).mapNotNull { confinedToolchainPath(filesDir, it) }
                .filterNot { Files.isSymbolicLink(it.toPath()) }
            var bytes = 0L
            var largest = 0L
            for (path in paths) {
                // A binary or owned subtree may already be covered by another recorded root.
                if (paths.any { it != path && path.toPath().startsWith(it.toPath()) }) continue
                val found = installedTreeSpace(path, filesDir, recordedBytes) { tree ->
                    sweepStrayTempsUnder(tree)
                    measureInstalledTree(tree)
                }
                bytes = minOf(recordedBytes, bytes + found.bytes)
                largest = maxOf(largest, found.largestFile)
            }
            return InstalledTree(bytes, minOf(bytes, largest))
        }
        return InstalledTree.NONE
    }

    /**
     * Downloads a toolchain ZIP from GitHub Releases, extracts it, and installs.
     * Runs entirely on [ToolchainManager.ioExecutor]. Fires `onStateChange` with `AssetPackStatus` constants.
     */
    fun downloadViaHttp(
        packName: String,
        url: String,
        unpackedBytes: Long,
        downloadBytes: Long,
    ) {
        // Admission and removal claims must agree before either queues file work.
        val download = synchronized(ToolchainManager.packOperationLock) {
            if (packName in ToolchainManager.installsInFlight) null
            else ToolchainManager.HttpDownload().takeIf { ToolchainManager.httpDownloads.putIfAbsent(packName, it) == null }
        }
        if (download == null) {
            Logger.i(manager.tag, "An install of $packName is already outstanding; not starting another")
            manager.reportState(packName, AssetPackStatus.UNKNOWN, 0)
            return
        }
        manager.reportState(packName, AssetPackStatus.PENDING, 0, download.transferId)

        manager.ioExecutor.execute {
            val stagingBase = StorageManager.validNoBackupDir(manager.context) ?: manager.context.filesDir
            val stagingAppRoot = stagingBase.parentFile ?: manager.context.filesDir.parentFile
            val downloadRoot = File(stagingBase, "toolchain-download")
            val tempDir = toolchainTempDir(stagingBase, packName)
            val zipFile = File(tempDir, "$packName.zip")
            val extractDir = File(tempDir, packName)
            var stagingCreated = false
            var failureToReport: ToolchainFailure? = null
            var pendingDispatch: (() -> Unit)? = null
            var unexpectedError: Throwable? = null

            try {
                if (download.cancelled) {
                    Logger.i(manager.tag, "HTTP download cancelled for $packName")
                    return@execute
                }

                val installed = recordedInstallSpace(
                    toolchainShortName(packName),
                    ToolchainRegistry.find(packName)?.displayName,
                    unpackedBytes,
                )
                val requiredBytes = toolchainInstallBytes(unpackedBytes, downloadBytes, installed)
                val availableBytes = freeBytesFor(requiredBytes)
                if (availableBytes < requiredBytes) {
                    Logger.e(
                        manager.tag,
                        "Not enough disk space: ${availableBytes / 1_000_000} MB available, " +
                            "${requiredBytes / 1_000_000} MB required",
                    )
                    failureToReport = ToolchainFailure.STORAGE
                    return@execute
                }

                if (!ensureUnredirectedDir(stagingBase, downloadRoot) ||
                    !ensureUnredirectedDir(stagingBase, tempDir)
                ) {
                    Logger.e(
                        manager.tag,
                        "Could not prepare ${stagingBase.name}/toolchain-download for $packName; path is redirected or not a directory",
                    )
                    failureToReport = ToolchainFailure.STORAGE
                    return@execute
                }
                stagingCreated = true

                if (download.cancelled) {
                    Logger.i(manager.tag, "HTTP download cancelled for $packName")
                    return@execute
                }

                // Resolve once before either request so the manifest and payload name the same release.
                val pinnedUrl = pinLatest(url, download)

                // Resolve expected digest before downloading the payload.
                val expectedDigest = publishedDigestFor(pinnedUrl, download)

                // Download
                retrying(packName, download) {
                    try {
                        downloadFile(packName, pinnedUrl, zipFile, downloadBytes, download)
                    } catch (e: RangeRefused) {
                        Logger.w(manager.tag, "$packName: the origin refuses to resume; starting again", e)
                        zipFile.delete()
                        throw e
                    }
                }

                if (download.cancelled) {
                    Logger.i(manager.tag, "HTTP download cancelled for $packName")
                    return@execute
                }

                val actualDigest = sha256Of(zipFile)
                if (!actualDigest.equals(expectedDigest, ignoreCase = true)) {
                    Logger.e(
                        manager.tag,
                        "Digest mismatch for $packName: the release publishes $expectedDigest, " +
                            "the download hashes to $actualDigest. Not installing it.",
                    )
                    failureToReport = ToolchainFailure.DIGEST
                    return@execute
                }
                Logger.i(manager.tag, "$packName matches the digest the release publishes")

                if (download.cancelled) {
                    Logger.i(manager.tag, "HTTP download cancelled for $packName")
                    return@execute
                }

                // Extract: report as TRANSFERRING (file copy phase)
                download.percent = 90
                manager.reportState(packName, AssetPackStatus.TRANSFERRING, 90, download.transferId)
                if (!ensureUnredirectedDir(stagingBase, downloadRoot) ||
                    !hasUnredirectedParent(stagingBase, extractDir)
                ) {
                    failureToReport = ToolchainFailure.STORAGE
                    return@execute
                }
                StorageManager.deleteRecursive(extractDir, stagingAppRoot)
                if (pathExistsNoFollow(extractDir)) {
                    failureToReport = ToolchainFailure.STORAGE
                    return@execute
                }
                if (!ensureUnredirectedDir(stagingBase, extractDir)) {
                    failureToReport = ToolchainFailure.STORAGE
                    return@execute
                }
                try {
                    extractZip(zipFile, extractDir, stagingAppRoot, isCancelled = { download.cancelled })
                } catch (e: IOException) {
                    if (download.cancelled) {
                        Logger.i(manager.tag, "HTTP download cancelled for $packName")
                        return@execute
                    }
                    Logger.e(manager.tag, "Could not unpack $packName", e)
                    failureToReport = ToolchainFailure.STORAGE
                    return@execute
                }
                zipFile.delete()

                if (download.cancelled) {
                    Logger.i(manager.tag, "HTTP download cancelled for $packName")
                    return@execute
                }

                if (installed.bytes > 0) {
                    val space = toolchainCopySpace(File(extractDir, "usr"), File(manager.context.filesDir, "usr"))
                    val needed = toolchainCopyBytes(unpackedBytes, space)
                    val free = freeBytesFor(needed)
                    if (free < needed) {
                        Logger.e(
                            manager.tag,
                            "Not enough disk space to replace $packName: " +
                                "${free / 1_000_000} MB available, ${needed / 1_000_000} MB required",
                        )
                        failureToReport = ToolchainFailure.STORAGE
                        return@execute
                    }
                }

                pendingDispatch = manager.installFromStagingOutcome(packName, extractDir, download).second
            } catch (e: ManifestSignatureInvalid) {
                if (download.cancelled) {
                    Logger.i(manager.tag, "HTTP download cancelled for $packName")
                } else {
                    Logger.e(manager.tag, "Digest manifest signature check failed for $packName", e)
                    failureToReport = ToolchainFailure.DIGEST
                }
            } catch (e: ReleaseMismatch) {
                if (download.cancelled) {
                    Logger.i(manager.tag, "HTTP download cancelled for $packName")
                } else {
                    Logger.e(manager.tag, "Digest manifest is not from the release $packName was pinned to", e)
                    failureToReport = ToolchainFailure.WRONG_RELEASE
                }
            } catch (e: MissingFromRelease) {
                if (download.cancelled) {
                    Logger.i(manager.tag, "HTTP download cancelled for $packName")
                } else {
                    Logger.e(manager.tag, "Not published in the release: $packName", e)
                    failureToReport = ToolchainFailure.NOT_PUBLISHED
                }
            } catch (e: IOException) {
                if (download.cancelled) {
                    Logger.i(manager.tag, "HTTP download cancelled for $packName")
                } else {
                    Logger.e(manager.tag, "HTTP download failed for $packName", e)
                    failureToReport = ToolchainFailure.NETWORK
                }
            } catch (e: SecurityException) {
                if (download.cancelled) {
                    Logger.i(manager.tag, "HTTP download cancelled for $packName")
                } else {
                    Logger.e(manager.tag, "Zip security violation for $packName", e)
                    failureToReport = ToolchainFailure.CORRUPT
                }
            } catch (e: Exception) {
                // Concurrent HttpURLConnection.disconnect() on cancel can surface non-IOException
                // failures (such as NullPointerException in JDK HttpURLConnection) on the reader thread.
                if (download.cancelled) {
                    Logger.i(manager.tag, "HTTP download cancelled for $packName")
                } else {
                    Logger.e(manager.tag, "Unexpected error downloading $packName", e)
                    failureToReport = ToolchainFailure.INTERNAL
                }
            } catch (t: Throwable) {
                unexpectedError = t
                throw t
            } finally {
                if (stagingCreated && hasUnredirectedParent(stagingBase, tempDir)) {
                    StorageManager.deleteRecursive(tempDir, stagingAppRoot)
                }
                val (heldThePack, cancelled, alreadyReported) = synchronized(download) {
                    val held = ToolchainManager.httpDownloads.remove(packName, download)
                    val wasReported = download.terminalReported
                    if (held && !wasReported && (pendingDispatch != null || download.cancelled || failureToReport != null || unexpectedError != null)) {
                        download.terminalReported = true
                    }
                    Triple(held, download.cancelled, wasReported)
                }
                if (pendingDispatch != null) {
                    pendingDispatch.invoke()
                } else if (heldThePack && !alreadyReported) {
                    if (cancelled) {
                        manager.reportState(packName, AssetPackStatus.CANCELED, 0, download.transferId)
                    } else if (failureToReport != null) {
                        manager.failState(packName, failureToReport, download.transferId)
                    } else if (unexpectedError != null) {
                        manager.failState(packName, ToolchainFailure.INTERNAL, download.transferId)
                    }
                }
            }
        }
    }

    /**
     * Runs [attempt] up to MAX_RETRIES + 1 times with exponential backoff.
     * Does not retry [MissingFromRelease].
     */
    @Throws(IOException::class)
    private fun <T> retrying(what: String, download: ToolchainManager.HttpDownload, attempt: () -> T): T {
        var lastException: IOException? = null
        for (n in 0..MAX_RETRIES) {
            if (download.cancelled) throw IOException("Download cancelled")
            try {
                if (n > 0) {
                    val backoffMs = (1L shl n) * 1000 // 2s, 4s
                    Logger.i(manager.tag, "Retry $n/$MAX_RETRIES for $what after ${backoffMs}ms")
                    download.waitBackoff(backoffMs)
                    if (download.cancelled) throw IOException("Download cancelled")
                }
                return attempt()
            } catch (e: ManifestSignatureInvalid) {
                throw e
            } catch (e: MissingFromRelease) {
                throw e
            } catch (e: IOException) {
                lastException = e
                if (download.cancelled) throw e
                Logger.w(manager.tag, "Attempt $n failed for $what: ${e.message}")
            }
        }
        throw lastException ?: IOException("$what failed after ${MAX_RETRIES + 1} attempts")
    }

    /** Binds [conn] to [download] so cancellation disconnects it immediately, or throws if already cancelled. */
    @Throws(IOException::class)
    private fun bindActiveConnection(download: ToolchainManager.HttpDownload?, conn: HttpURLConnection) {
        if (download == null) return
        val cancelled = synchronized(download) {
            if (download.cancelled) true
            else {
                download.activeConnection = conn
                false
            }
        }
        if (cancelled) {
            runCatching { conn.disconnect() }
            throw IOException("Download cancelled")
        }
    }

    private fun clearActiveConnection(download: ToolchainManager.HttpDownload?, conn: HttpURLConnection) {
        if (download == null) return
        synchronized(download) {
            if (download.activeConnection === conn) download.activeConnection = null
        }
    }

    @Throws(IOException::class)
    private fun <T> withRedirects(
        url: String,
        what: String,
        requestHeaders: Map<String, String> = emptyMap(),
        download: ToolchainManager.HttpDownload? = null,
        body: (HttpURLConnection) -> T,
    ): T {
        var currentUrl = url
        var redirects = 0

        while (redirects < MAX_REDIRECTS) {
            if (download?.cancelled == true) throw IOException("Download cancelled")
            val conn = URL(currentUrl).openConnection() as HttpURLConnection
            bindActiveConnection(download, conn)
            try {
                conn.connectTimeout = HTTP_TIMEOUT_MS
                conn.readTimeout = HTTP_TIMEOUT_MS
                conn.instanceFollowRedirects = false
                conn.setRequestProperty("User-Agent", "VSCodroid")
                conn.setRequestProperty("Accept-Encoding", "identity")
                requestHeaders.forEach { (name, value) -> conn.setRequestProperty(name, value) }

                val responseCode = conn.responseCode
                if (download?.cancelled == true) throw IOException("Download cancelled")

                if (responseCode in 300..399) {
                    val location = conn.getHeaderField("Location")
                        ?: throw IOException("Redirect with no Location header from $currentUrl")
                    currentUrl = nextRedirectUrl(currentUrl, location)
                    redirects++
                    continue
                }

                if (responseCode == 404) {
                    throw MissingFromRelease("404 Not Found: $currentUrl ($what not uploaded to release?)")
                }

                if (responseCode == 416) {
                    throw RangeRefused("416 Range Not Satisfiable: $currentUrl ($what)")
                }

                if (responseCode != 200 && responseCode != 206) {
                    throw IOException("HTTP $responseCode from $currentUrl")
                }

                return body(conn)
            } finally {
                clearActiveConnection(download, conn)
                runCatching { conn.disconnect() }
            }
        }

        throw IOException("Too many redirects ($MAX_REDIRECTS) for $url")
    }

    @Throws(IOException::class)
    private fun fetchManifestBytes(
        url: String,
        download: ToolchainManager.HttpDownload,
        enforceExactLimit: Boolean,
    ): ByteArray = withRedirects(url, "digest manifest", download = download) { conn ->
        val limit = ToolchainManifestVerifier.MAX_MANIFEST_BYTES
        val declared = conn.contentLengthLong
        if (enforceExactLimit && declared > limit) {
            throw ManifestSignatureInvalid("Digest manifest exceeds $limit bytes ($declared declared)")
        }
        val out = ByteArrayOutputStream()
        val buf = ByteArray(4096)
        conn.inputStream.use { input ->
            while (true) {
                if (download.cancelled) throw IOException("Download cancelled")
                val remaining = (limit + 1) - out.size()
                if (remaining <= 0) break
                val n = input.read(buf, 0, minOf(buf.size, remaining))
                if (n < 0) break
                out.write(buf, 0, n)
            }
            if (download.cancelled) throw IOException("Download cancelled")
        }
        val bytes = out.toByteArray()
        if (bytes.size > limit) {
            if (enforceExactLimit) {
                throw ManifestSignatureInvalid("Digest manifest exceeds $limit bytes")
            }
            return@withRedirects bytes.copyOf(limit)
        }
        if (enforceExactLimit && !isCompleteTransfer(declared, bytes.size.toLong())) {
            throw IOException("Incomplete digest manifest: received ${bytes.size} bytes of $declared declared")
        }
        bytes
    }

    @Throws(IOException::class)
    private fun fetchManifestSignatureBytes(
        url: String,
        download: ToolchainManager.HttpDownload,
    ): ByteArray = withRedirects(url, "digest manifest signature", download = download) { conn ->
        val limit = ToolchainManifestVerifier.MAX_SIGNATURE_BYTES
        val declared = conn.contentLengthLong
        if (declared > limit) {
            throw ManifestSignatureInvalid("Digest manifest signature exceeds $limit bytes ($declared declared)")
        }
        val out = ByteArrayOutputStream()
        val buf = ByteArray(limit + 1)
        conn.inputStream.use { input ->
            while (true) {
                if (download.cancelled) throw IOException("Download cancelled")
                val remaining = (limit + 1) - out.size()
                if (remaining <= 0) break
                val n = input.read(buf, 0, remaining)
                if (n < 0) break
                out.write(buf, 0, n)
            }
            if (download.cancelled) throw IOException("Download cancelled")
        }
        val bytes = out.toByteArray()
        if (bytes.size > limit) {
            throw ManifestSignatureInvalid("Digest manifest signature exceeds $limit bytes")
        }
        if (!isCompleteTransfer(declared, bytes.size.toLong())) {
            throw IOException("Incomplete digest manifest signature: received ${bytes.size} bytes of $declared declared")
        }
        bytes
    }

    /**
     * [zipUrl] pointed at a concrete release, or [zipUrl] unchanged when none
     * can be resolved. Prefers this build's own release tag before resolving `latest`.
     *
     * Moves from one release to the next only on an answer: a 404 for the asset says this build's release
     * lacks it, and a redirect (or none, or a 404) from `latest` says what it names. A probe that fails or
     * answers with an error is thrown as a network failure, so a stall never moves an install to another release.
     */
    @Throws(IOException::class)
    private fun pinLatest(zipUrl: String, download: ToolchainManager.HttpDownload): String {
        if (download.cancelled) return zipUrl
        ownReleaseAssetUrl(zipUrl, download)?.let {
            Logger.i(manager.tag, "Pinned this install to ${it.substringBeforeLast('/')}")
            return it
        }
        if (download.cancelled) return zipUrl
        val latestUrl = latestReleaseUrlFor(zipUrl) ?: return zipUrl
        val pinned = retrying("the latest release name", download) { latestAssetUrl(latestUrl, zipUrl, download) }
        if (pinned == null) {
            Logger.w(
                manager.tag,
                "Falling back to the unpinned release URL; the digest and the payload " +
                    "may come from different releases if one is published mid-download",
            )
            return zipUrl
        }
        Logger.i(manager.tag, "Pinned this install to ${pinned.substringBeforeLast('/')}")
        return pinned
    }

    /**
     * What `latest` names, as [zipUrl] pinned to it: null when it names no release (a 404, a 2xx, or a redirect
     * to something that is not a release tag), so the install keeps the unpinned URL.
     *
     * An error status is thrown rather than read as "names nothing", because that reading drops the pin.
     */
    @Throws(IOException::class)
    private fun latestAssetUrl(latestUrl: String, zipUrl: String, download: ToolchainManager.HttpDownload): String? {
        val conn = URL(latestUrl).openConnection() as HttpURLConnection
        bindActiveConnection(download, conn)
        try {
            conn.connectTimeout = HTTP_TIMEOUT_MS
            conn.readTimeout = HTTP_TIMEOUT_MS
            conn.instanceFollowRedirects = false
            conn.requestMethod = "HEAD"
            conn.setRequestProperty("User-Agent", "VSCodroid")
            val code = conn.responseCode
            return when {
                code in 300..399 ->
                    conn.getHeaderField("Location")?.let { releaseTagFromLocation(it) }?.let { pinnedAssetUrl(zipUrl, it) }
                code in 200..299 || code == 404 -> null
                else -> throw IOException("HTTP $code from $latestUrl")
            }
        } finally {
            clearActiveConnection(download, conn)
            runCatching { conn.disconnect() }
        }
    }

    /**
     * [zipUrl] served from this build's own release, or null when that release answers 404 for it.
     */
    @Throws(IOException::class)
    private fun ownReleaseAssetUrl(zipUrl: String, download: ToolchainManager.HttpDownload): String? {
        val ownTag = appReleaseTag(BuildConfig.VERSION_NAME) ?: return null
        val url = pinnedAssetUrl(zipUrl, ownTag) ?: return null
        if (retrying("$ownTag release", download) { assetIsPublished(url, download) }) return url
        Logger.i(
            manager.tag,
            "Release $ownTag does not publish ${zipUrl.substringAfterLast('/')}; " +
                "falling back to the latest release",
        )
        return null
    }

    /**
     * Whether the server will serve [url], asked with a HEAD and no body: true for 200 to 399 (a release asset
     * answers 302 to its CDN address), false only for 404, the one answer that says the release lacks the asset.
     *
     * Every other status, and any I/O error (a timeout, a reset, a 5xx, a rate limit), is thrown. The question
     * was not answered, and reading that as "no" took the install to the newest release.
     */
    @Throws(IOException::class)
    private fun assetIsPublished(url: String, download: ToolchainManager.HttpDownload): Boolean {
        val conn = URL(url).openConnection() as HttpURLConnection
        bindActiveConnection(download, conn)
        try {
            conn.connectTimeout = HTTP_TIMEOUT_MS
            conn.readTimeout = HTTP_TIMEOUT_MS
            conn.instanceFollowRedirects = false
            conn.requestMethod = "HEAD"
            conn.setRequestProperty("User-Agent", "VSCodroid")
            val code = conn.responseCode
            return when {
                code in 200..399 -> true
                code == 404 -> false
                else -> throw IOException("HTTP $code from $url")
            }
        } finally {
            clearActiveConnection(download, conn)
            runCatching { conn.disconnect() }
        }
    }

    /**
     * The digest the release publishes for [zipUrl], or a refusal.
     *
     * Fetches the raw wire bytes of `toolchains.sha256` and, whenever a verification key is
     * configured or [ToolchainManifestVerifier.requireSignedManifest] is enabled, fetches
     * `toolchains.sha256.sig` and verifies the ECDSA P-256 signature over those exact bytes
     * before parsing the manifest.
     *
     * A signature says the key holder signed these bytes, not that they belong to the release being installed:
     * a signed set from an older release copied into a newer release's assets verifies too. So a verified
     * manifest must also name a release on its first line ([releaseFromManifest]), and when [zipUrl] is pinned
     * to one ([releaseTagOfAssetUrl]: this build's own, or the tag `latest` named) it must be that release.
     * An unpinned URL has no tag to compare, so there the line has to be present and nothing more.
     */
    @Throws(IOException::class)
    private fun publishedDigestFor(zipUrl: String, download: ToolchainManager.HttpDownload): String {
        val zipName = zipUrl.substringAfterLast('/')
        val publicKeySpki = ToolchainManifestVerifier.manifestPublicKeySpki
        val mustVerify = publicKeySpki != null || ToolchainManifestVerifier.requireSignedManifest
        val manifestBytes = retrying("$zipName digest manifest", download) {
            fetchManifestBytes(manifestUrlFor(zipUrl), download, enforceExactLimit = mustVerify)
        }
        val manifest = manifestBytes.toString(Charsets.UTF_8)
        if (mustVerify) {
            if (publicKeySpki == null) {
                throw ManifestSignatureInvalid(
                    "Signed digest manifest required for $zipName, but no valid verification key is configured"
                )
            }
            val sigBytes = try {
                retrying("$zipName digest manifest signature", download) {
                    fetchManifestSignatureBytes(manifestSignatureUrlFor(zipUrl), download)
                }
            } catch (e: MissingFromRelease) {
                throw ManifestSignatureInvalid(
                    "Digest manifest signature missing for $zipName: ${e.message}"
                )
            }
            if (!ToolchainManifestVerifier.verify(manifestBytes, sigBytes, publicKeySpki)) {
                throw ManifestSignatureInvalid(
                    "ECDSA P-256 signature verification failed for $zipName digest manifest"
                )
            }
            Logger.i(manager.tag, "Verified ECDSA P-256 signature for $zipName digest manifest")
            val named = releaseFromManifest(manifest)
            val pinnedTo = releaseTagOfAssetUrl(zipUrl)
            if (named == null) {
                throw ReleaseMismatch(
                    "Signed digest manifest for $zipName names no release, so it cannot be told " +
                        "from one an older release published"
                )
            }
            if (pinnedTo != null && named != pinnedTo) {
                throw ReleaseMismatch(
                    "Signed digest manifest for $zipName names release $named, but it was fetched from $pinnedTo"
                )
            }
        } else {
            Logger.w(
                manager.tag,
                "No manifest signing public key configured; relying on HTTPS-pinned SHA-256 verification",
            )
        }
        return digestFromManifest(manifest, zipName)
            ?: throw MissingFromRelease(
                "The release's digest manifest does not name $zipName; refusing to install a " +
                    "payload nothing vouches for"
            )
    }

    /**
     * Downloads the toolchain ZIP, reporting progress as DOWNLOADING, with Range resume support.
     */
    @Throws(IOException::class)
    private fun downloadFile(
        packName: String,
        url: String,
        destFile: File,
        expectedTransferBytes: Long,
        download: ToolchainManager.HttpDownload,
    ) {
        val alreadyHave = destFile.length()
        val headers =
            if (alreadyHave > 0) mapOf("Range" to "bytes=$alreadyHave-") else emptyMap()
        withRedirects(url, "toolchain ZIP", headers, download = download) { conn ->
            val resumed = conn.responseCode == 206
            val startAt = if (resumed) alreadyHave else 0L
            if (alreadyHave > 0 && !resumed) {
                Logger.i(manager.tag, "$packName: the server did not honour Range, starting again")
            }
            val declaredBytes = conn.contentLengthLong
            val totalBytes = if (declaredBytes > 0) startAt + declaredBytes else expectedTransferBytes

            fun percentOf(bytes: Long): Int =
                if (totalBytes > 0) ((bytes * 85) / totalBytes).toInt().coerceAtMost(85) else 0

            val startPercent = percentOf(startAt)
            manager.reportState(packName, AssetPackStatus.DOWNLOADING, startPercent, download.transferId)
            download.percent = startPercent

            var bytesRead = 0L
            var lastReported = startPercent
            BufferedInputStream(conn.inputStream).use { input ->
                FileOutputStream(destFile, resumed).use { output ->
                    val buffer = ByteArray(DOWNLOAD_BUFFER_SIZE)
                    var len: Int

                    while (input.read(buffer).also { len = it } != -1) {
                        if (download.cancelled) {
                            throw IOException("Download cancelled")
                        }
                        output.write(buffer, 0, len)
                        bytesRead += len
                        val percent = percentOf(startAt + bytesRead)
                        download.percent = percent
                        if (percent != lastReported) {
                            lastReported = percent
                            manager.reportState(packName, AssetPackStatus.DOWNLOADING, percent, download.transferId)
                        }
                    }
                }
            }

            if (!isCompleteTransfer(declaredBytes, bytesRead)) {
                throw IOException(
                    "Incomplete download for $packName: received $bytesRead bytes of $declaredBytes declared"
                )
            }

            Logger.i(manager.tag, "Downloaded $packName: ${destFile.length() / 1_000_000} MB")
        }
    }

    /**
     * Extracts a ZIP archive to the destination directory.
     * Enforces zip-slip protection, cancellation checks, and total byte/entry limits.
     */
    @Throws(IOException::class, SecurityException::class)
    private fun extractZip(
        zipFile: File,
        destDir: File,
        appRoot: File?,
        isCancelled: () -> Boolean = { false },
        maxBytes: Long = MAX_EXTRACT_BYTES,
        maxEntries: Int = MAX_EXTRACT_ENTRIES,
    ) {
        extractToolchainZip(
            zipFile = zipFile,
            destDir = destDir,
            appRoot = appRoot,
            isCancelled = isCancelled,
            maxBytes = maxBytes,
            maxEntries = maxEntries,
        )
        Logger.i(manager.tag, "Extracted ${zipFile.name} to ${destDir.absolutePath}")
    }

    /**
     * Deletes staging directories left behind by a download that never reached its `finally`.
     * Inspects the active `noBackupFilesDir ?: filesDir` staging root as well as legacy `cacheDir`.
     */
    fun sweepAbandonedDownloadsSync() {
        val stagingBase = StorageManager.validNoBackupDir(manager.context) ?: manager.context.filesDir
        val bases = listOfNotNull(stagingBase, manager.context.cacheDir)
            .filter { !runCatching { it.path }.getOrNull().isNullOrEmpty() }
            .distinctBy { base -> runCatching { base.canonicalPath }.getOrElse { base.absolutePath } }
        val listed = bases.mapNotNull { base ->
            val root = File(base, "toolchain-download")
            if (!ensureUnredirectedExistingDir(base, root)) return@mapNotNull null
            val entries = root.listFiles() ?: return@mapNotNull null
            (base.parentFile ?: manager.context.filesDir.parentFile) to entries
        }
        if (listed.isEmpty()) return
        // Read active sets after listing so a download/install starting in between is seen.
        val inFlight = ToolchainManager.packsDownloading().keys + ToolchainManager.installsInFlight
        val now = System.currentTimeMillis()
        var removed = 0
        for ((appRoot, entries) in listed) {
            for (entry in entries) {
                if (inFlight.any { entry.name.startsWith("$it-") }) continue
                if (!isAbandonedDownload(entry.lastModified(), now)) continue
                StorageManager.deleteRecursive(entry, appRoot)
                if (!entry.exists() && !Files.isSymbolicLink(entry.toPath())) removed++
            }
        }
        if (removed > 0) {
            Logger.i(manager.tag, "Removed $removed abandoned toolchain download directories")
        }
    }
}
