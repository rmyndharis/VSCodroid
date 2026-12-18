package com.vscodroid.setup

import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.BufferedReader
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest

/**
 * Build-generated manifest of SHA-256 digests and byte lengths for every asset extracted by
 * [FirstRunSetup].
 *
 * Parsed fail-closed: any header mismatch, missing or mismatched trailer count, duplicate path,
 * path/directory collision, unsafe path, or disallowed root rejects the whole manifest so setup
 * falls back to rewriting files rather than trusting partial metadata.
 */
internal class AssetDigestManifest(
    val entries: Map<String, Entry>,
    val directories: Set<String>,
    private val dirNodes: Map<String, DirNode>,
) {
    class Entry(
        val length: Long,
        val sha256: ByteArray,
    )

    class DirNode(
        val dirs: Map<String, DirNode>,
        val files: List<Pair<String, Long>>,
    )

    fun dirNode(path: String): DirNode? = dirNodes[path]

    companion object {
        const val ASSET_NAME = "asset-digests.tsv"
        const val HEADER = "vscodroid-asset-digests-v1"
        const val TRAILER_PREFIX = "END\t"

        private val BOOTSTRAP_ASSETS = setOf(
            "server.js",
            "process-monitor.js",
            "platform-fix.js",
            "dns-proxy.js",
            "xdg-open.js",
        )

        private const val SHA256_BYTES = 32
        private const val SHA256_HEX_LENGTH = 64

        internal fun isSafeExtractedAssetPath(path: String): Boolean {
            val len = path.length
            if (len == 0 || path[0] == '/' || path[len - 1] == '/') return false
            var segStart = 0
            var segCount = 0
            var firstSegEnd = -1
            for (i in 0..len) {
                val isEnd = i == len
                val ch = if (isEnd) '/' else path[i]
                if (!isEnd && (ch < ' ' || ch.code == 0x7F || ch == '\\')) return false
                if (ch == '/') {
                    val segLen = i - segStart
                    if (segLen == 0) return false
                    if (segLen == 1 && path[segStart] == '.') return false
                    if (segLen == 2 && path[segStart] == '.' && path[segStart + 1] == '.') return false
                    if (segCount == 0) firstSegEnd = i
                    segCount++
                    segStart = i + 1
                }
            }
            if (segCount == 1) {
                return path in BOOTSTRAP_ASSETS
            }
            return when {
                firstSegEnd == 10 && path.startsWith("vscode-reh") -> true
                firstSegEnd == 3 && path.startsWith("usr") -> true
                firstSegEnd == 10 && path.startsWith("extensions") -> segCount >= 3
                else -> false
            }
        }

        internal fun parse(input: InputStream): AssetDigestManifest? {
            val decoder = Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            val reader = BufferedReader(InputStreamReader(input, decoder), 65_536)
            val entries = HashMap<String, Entry>(32_768)
            val directories = HashSet<String>(4_096)
            var sawTrailer = false
            try {
                val header = reader.readLine() ?: return null
                if (header != HEADER) return null

                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.startsWith(TRAILER_PREFIX)) {
                        val expectedCount = parseCanonicalNonNegativeLong(line, TRAILER_PREFIX.length, line.length)
                            ?: return null
                        if (expectedCount != entries.size.toLong()) return null
                        if (reader.readLine() != null) return null
                        sawTrailer = true
                        break
                    }
                    val firstTab = line.indexOf('\t')
                    if (firstTab != SHA256_HEX_LENGTH) return null
                    val secondTab = line.indexOf('\t', firstTab + 1)
                    if (secondTab <= firstTab + 1) return null
                    if (line.indexOf('\t', secondTab + 1) >= 0) return null

                    val sha256 = decodeLowerHexSha256(line, 0, firstTab) ?: return null
                    val length = parseCanonicalNonNegativeLong(line, firstTab + 1, secondTab)
                        ?: return null
                    val path = line.substring(secondTab + 1)
                    if (!isSafeExtractedAssetPath(path)) return null
                    if (entries.put(path, Entry(length, sha256)) != null) return null
                    recordAncestors(path, directories)
                }
            } catch (_: IOException) {
                return null
            }

            if (!sawTrailer) return null
            for (path in entries.keys) {
                if (path in directories) return null
            }
            val dirNodes = buildDirNodes(entries)
            return AssetDigestManifest(entries, directories, dirNodes)
        }

        private fun parseCanonicalNonNegativeLong(text: String, start: Int, end: Int): Long? {
            val len = end - start
            if (len <= 0) return null
            if (len > 1 && text[start] == '0') return null
            var value = 0L
            for (i in start until end) {
                val digit = text[i].code - '0'.code
                if (digit !in 0..9) return null
                if (value > (Long.MAX_VALUE - digit) / 10L) return null
                value = value * 10L + digit
            }
            return value
        }

        private fun decodeLowerHexSha256(text: String, start: Int, end: Int): ByteArray? {
            if (end - start != SHA256_HEX_LENGTH) return null
            val out = ByteArray(SHA256_BYTES)
            var i = 0
            while (i < SHA256_BYTES) {
                val hi = hexDigit(text[start + i * 2])
                val lo = hexDigit(text[start + i * 2 + 1])
                if (hi < 0 || lo < 0) return null
                out[i] = ((hi shl 4) or lo).toByte()
                i++
            }
            return out
        }

        private fun hexDigit(ch: Char): Int = when (ch) {
            in '0'..'9' -> ch.code - '0'.code
            in 'a'..'f' -> ch.code - 'a'.code + 10
            else -> -1
        }

        private fun recordAncestors(path: String, directories: MutableSet<String>) {
            var slash = path.indexOf('/')
            while (slash > 0) {
                directories.add(path.substring(0, slash))
                slash = path.indexOf('/', slash + 1)
            }
        }

        private class MutableDirNode {
            val dirs = LinkedHashMap<String, MutableDirNode>()
            val files = ArrayList<Pair<String, Long>>()
        }

        private fun buildDirNodes(entries: Map<String, Entry>): Map<String, DirNode> {
            val mutableRoots = LinkedHashMap<String, MutableDirNode>()
            for ((path, entry) in entries) {
                val firstSlash = path.indexOf('/')
                if (firstSlash < 0) continue
                var current = mutableRoots.getOrPut(path.substring(0, firstSlash)) { MutableDirNode() }
                var start = firstSlash + 1
                while (true) {
                    val slash = path.indexOf('/', start)
                    if (slash < 0) {
                        current.files.add(path.substring(start) to entry.length)
                        break
                    }
                    current = current.dirs.getOrPut(path.substring(start, slash)) { MutableDirNode() }
                    start = slash + 1
                }
            }
            val result = HashMap<String, DirNode>(4_096)
            fun freeze(prefix: String, node: MutableDirNode): DirNode {
                val frozenDirs = LinkedHashMap<String, DirNode>(node.dirs.size)
                for ((name, child) in node.dirs) {
                    frozenDirs[name] = freeze("$prefix/$name", child)
                }
                val frozen = DirNode(frozenDirs, node.files)
                result[prefix] = frozen
                return frozen
            }
            for ((rootName, rootNode) in mutableRoots) {
                freeze(rootName, rootNode)
            }
            return result
        }
    }
}

/**
 * Verified parent-directory state captured once per directory in [FirstRunSetup.extractAssetChildren]
 * so checking thousands of sibling files reuses the directory's canonical path and inode without
 * repeating `realpath` per file.
 */
internal class VerifiedParentDir(
    val dirPath: Path,
    val canonicalPath: String,
    val fileKey: Any?,
    val dev: Long = 0L,
    val ino: Long = 0L,
    val hasPosixIdentity: Boolean = false,
    val lockKeyPrefix: String = lockKey(dirPath.toFile()),
)

internal fun knownLockKeyFor(verifiedParent: VerifiedParentDir, file: File): String =
    Paths.get(verifiedParent.lockKeyPrefix, file.name).normalize().toString()

private val POSIX_OS_AVAILABLE: Boolean = try {
    Os.lstat("/")
    true
} catch (_: Throwable) {
    false
}

private fun isRegularFileMode(stMode: Int): Boolean = (stMode and 0xF000) == 0x8000

private fun isDirectoryMode(stMode: Int): Boolean = (stMode and 0xF000) == 0x4000

internal fun verifyParentDirSnapshot(dir: File, canonicalPath: String = lockKey(dir)): VerifiedParentDir? {
    val parentLockKey = lockKey(dir)
    if (POSIX_OS_AVAILABLE) {
        val st = try {
            Os.lstat(dir.absolutePath)
        } catch (_: ErrnoException) {
            return null
        } catch (_: RuntimeException) {
            return null
        }
        if (isSymlinkMode(st.st_mode) || !isDirectoryMode(st.st_mode)) return null
        return VerifiedParentDir(
            dirPath = dir.toPath(),
            canonicalPath = canonicalPath,
            fileKey = null,
            dev = st.st_dev,
            ino = st.st_ino,
            hasPosixIdentity = true,
            lockKeyPrefix = parentLockKey,
        )
    }
    val dirPath = dir.toPath()
    val attrs = readNoFollowAttributes(dirPath) ?: return null
    if (attrs.isSymbolicLink || !attrs.isDirectory) return null
    return VerifiedParentDir(dirPath, canonicalPath, attrs.fileKey(), lockKeyPrefix = parentLockKey)
}

/**
 * Verifies that [file] is an unredirected regular file (never a symlink) whose exact byte length
 * and SHA-256 digest match [expected], serialized against concurrent [writeAtomically] updates on
 * the same destination and re-checked after reading to catch mid-check replacement.
 */
internal fun fileMatchesDigest(
    file: File,
    expected: AssetDigestManifest.Entry,
    parentIsUnredirected: (File) -> Boolean,
    buffer: ByteArray = ByteArray(65_536),
    byteBuffer: ByteBuffer = ByteBuffer.wrap(buffer),
    digest: MessageDigest = MessageDigest.getInstance("SHA-256"),
    verifiedParent: VerifiedParentDir? = null,
    afterRead: (() -> Unit)? = null,
): Boolean {
    if (expected.length < 0L || expected.sha256.size != 32) return false
    if (POSIX_OS_AVAILABLE) {
        return fileMatchesDigestPosix(
            file = file,
            expected = expected,
            parentIsUnredirected = parentIsUnredirected,
            buffer = buffer,
            digest = digest,
            verifiedParent = verifiedParent,
            afterRead = afterRead,
        )
    }
    return fileMatchesDigestNio(
        file = file,
        expected = expected,
        parentIsUnredirected = parentIsUnredirected,
        buffer = buffer,
        byteBuffer = byteBuffer,
        digest = digest,
        verifiedParent = verifiedParent,
        afterRead = afterRead,
    )
}

private fun fileMatchesDigestPosix(
    file: File,
    expected: AssetDigestManifest.Entry,
    parentIsUnredirected: (File) -> Boolean,
    buffer: ByteArray,
    digest: MessageDigest,
    verifiedParent: VerifiedParentDir?,
    afterRead: (() -> Unit)?,
): Boolean {
    val filePath = if (verifiedParent != null) {
        "${verifiedParent.canonicalPath}${File.separator}${file.name}"
    } else {
        file.absolutePath
    }
    if (verifiedParent == null) {
        val probe = try {
            Os.lstat(filePath)
        } catch (_: ErrnoException) {
            return false
        }
        if (isSymlinkMode(probe.st_mode) || !isRegularFileMode(probe.st_mode) || probe.st_size != expected.length) {
            return false
        }
        if (!parentIsUnredirected(file)) return false
    }
    val knownLockKey = if (verifiedParent != null) knownLockKeyFor(verifiedParent, file) else null

    return holdingWriteLock(file, throughLink = false, knownLockKey = knownLockKey) {
        if (verifiedParent == null && !parentIsUnredirected(file)) return@holdingWriteLock false
        val fd = try {
            Os.open(filePath, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW or OsConstants.O_NONBLOCK, 0)
        } catch (_: ErrnoException) {
            return@holdingWriteLock false
        }
        val stOpen = try {
            val st = Os.fstat(fd)
            if (!isRegularFileMode(st.st_mode) || st.st_size != expected.length) {
                return@holdingWriteLock false
            }
            digest.reset()
            var totalRead = 0L
            while (true) {
                val read = Os.read(fd, buffer, 0, buffer.size)
                if (read <= 0) break
                totalRead += read
                if (totalRead > expected.length) return@holdingWriteLock false
                digest.update(buffer, 0, read)
            }
            if (totalRead != expected.length) return@holdingWriteLock false
            if (!MessageDigest.isEqual(digest.digest(), expected.sha256)) return@holdingWriteLock false
            st
        } catch (_: ErrnoException) {
            return@holdingWriteLock false
        } catch (_: IOException) {
            return@holdingWriteLock false
        } finally {
            try {
                Os.close(fd)
            } catch (_: ErrnoException) {
            }
        }
        afterRead?.invoke()
        if (verifiedParent != null) {
            val stParent = try {
                Os.lstat(verifiedParent.canonicalPath)
            } catch (_: ErrnoException) {
                return@holdingWriteLock false
            }
            if (isSymlinkMode(stParent.st_mode) || !isDirectoryMode(stParent.st_mode)) {
                return@holdingWriteLock false
            }
            if (verifiedParent.hasPosixIdentity &&
                (stParent.st_dev != verifiedParent.dev || stParent.st_ino != verifiedParent.ino)
            ) {
                return@holdingWriteLock false
            }
        } else if (!parentIsUnredirected(file)) {
            return@holdingWriteLock false
        }
        val stAfter = try {
            Os.lstat(filePath)
        } catch (_: ErrnoException) {
            return@holdingWriteLock false
        }
        !isSymlinkMode(stAfter.st_mode) &&
            isRegularFileMode(stAfter.st_mode) &&
            stAfter.st_size == expected.length &&
            stAfter.st_dev == stOpen.st_dev &&
            stAfter.st_ino == stOpen.st_ino &&
            stAfter.st_mtim.tv_sec == stOpen.st_mtim.tv_sec &&
            stAfter.st_mtim.tv_nsec == stOpen.st_mtim.tv_nsec
    }
}

private fun fileMatchesDigestNio(
    file: File,
    expected: AssetDigestManifest.Entry,
    parentIsUnredirected: (File) -> Boolean,
    buffer: ByteArray,
    byteBuffer: ByteBuffer,
    digest: MessageDigest,
    verifiedParent: VerifiedParentDir?,
    afterRead: (() -> Unit)?,
): Boolean {
    val path = file.toPath()
    if (verifiedParent == null) {
        if (!file.exists()) return false
        val probe = readNoFollowAttributes(path) ?: return false
        if (probe.isSymbolicLink || !probe.isRegularFile || probe.size() != expected.length) return false
        if (!parentIsUnredirected(file)) return false
    }
    val knownLockKey = if (verifiedParent != null) {
        knownLockKeyFor(verifiedParent, file)
    } else {
        null
    }

    return holdingWriteLock(file, throughLink = false, knownLockKey = knownLockKey) {
        if (verifiedParent == null && !parentIsUnredirected(file)) return@holdingWriteLock false
        val attrsBefore = readNoFollowAttributes(path) ?: return@holdingWriteLock false
        if (attrsBefore.isSymbolicLink || !attrsBefore.isRegularFile || attrsBefore.size() != expected.length) {
            return@holdingWriteLock false
        }
        val matched = try {
            FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { channel ->
                digest.reset()
                var totalRead = 0L
                while (true) {
                    byteBuffer.clear()
                    val read = channel.read(byteBuffer)
                    if (read < 0) break
                    if (read == 0) return@use false
                    totalRead += read
                    if (totalRead > expected.length) return@use false
                    digest.update(buffer, 0, read)
                }
                if (totalRead != expected.length) return@use false
                MessageDigest.isEqual(digest.digest(), expected.sha256)
            }
        } catch (_: IOException) {
            false
        } catch (_: UnsupportedOperationException) {
            false
        } catch (_: SecurityException) {
            false
        }
        if (!matched) return@holdingWriteLock false
        afterRead?.invoke()
        if (verifiedParent != null) {
            val parentAfter = readNoFollowAttributes(verifiedParent.dirPath) ?: return@holdingWriteLock false
            if (parentAfter.isSymbolicLink || !parentAfter.isDirectory ||
                (verifiedParent.fileKey != null && parentAfter.fileKey() != verifiedParent.fileKey)
            ) {
                return@holdingWriteLock false
            }
        } else if (!parentIsUnredirected(file)) {
            return@holdingWriteLock false
        }
        val attrsAfter = readNoFollowAttributes(path) ?: return@holdingWriteLock false
        !attrsAfter.isSymbolicLink &&
            attrsAfter.isRegularFile &&
            attrsAfter.size() == expected.length &&
            attrsAfter.lastModifiedTime() == attrsBefore.lastModifiedTime() &&
            (attrsBefore.fileKey() == null || attrsAfter.fileKey() == attrsBefore.fileKey())
    }
}

internal fun readNoFollowAttributes(path: Path): BasicFileAttributes? = try {
    Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
} catch (_: IOException) {
    null
} catch (_: UnsupportedOperationException) {
    null
} catch (_: SecurityException) {
    null
}
