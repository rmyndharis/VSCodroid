package com.jayvirbhai.pocode.storage

import android.content.SharedPreferences
import android.content.UriPermission
import android.net.Uri
import io.mockk.*
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.io.File
import com.jayvirbhai.pocode.util.StorageManager
import com.jayvirbhai.pocode.bridge.AndroidBridge
import com.jayvirbhai.pocode.bridge.ClipboardBridge
import com.jayvirbhai.pocode.bridge.SecurityManager
import org.json.JSONArray
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

class SafWorkspaceUsageTest : SafInitialSyncTestBase() {
    private lateinit var manager: SafStorageManager
    private lateinit var replacement: SafStorageManager
    private lateinit var folder: Uri
    private val granted = AtomicBoolean(false)
    private val recent = AtomicReference("[]")
    private val workers = mutableListOf<Worker>()

    private class Worker(val name: String, work: () -> Unit) {
        val started = CountDownLatch(1)
        val done = CountDownLatch(1)
        val error = AtomicReference<Throwable?>()
        val thread = thread(name = name, isDaemon = true) {
            started.countDown()
            try { work() } catch (e: Throwable) { error.set(e) } finally { done.countDown() }
        }
        fun finish() {
            assertTrue(done.await(5, TimeUnit.SECONDS), "$name did not finish")
            error.get()?.let { throw AssertionError("$name failed", it) }
        }
    }

    @BeforeEach
    fun setUpMirror() {
        every { context.applicationContext } returns context
        folder = named("content://tree/primary%3AProject")
        every { folder.lastPathSegment } returns "primary:Project"
        mockkStatic(Uri::class)
        val folderText = folder.toString()
        every { Uri.parse(folderText) } returns folder
        val prefs = mockk<SharedPreferences>(relaxed = true)
        every { prefs.getString(any(), any()) } answers { recent.get() }
        every { prefs.edit() } answers {
            val editor = mockk<SharedPreferences.Editor>(relaxed = true)
            var pending: String? = null
            every { editor.putString(any(), any()) } answers {
                pending = secondArg<String>()
                editor
            }
            every { editor.apply() } answers { pending?.let { recent.set(it) }; Unit }
            every { editor.commit() } answers { pending?.let { recent.set(it) }; true }
            editor
        }
        every { context.getSharedPreferences(any(), any()) } returns prefs
        every { resolver.takePersistableUriPermission(any(), any()) } answers {
            granted.set(true)
            Unit
        }
        every { resolver.releasePersistableUriPermission(any(), any()) } answers { granted.set(false) }
        every { resolver.persistedUriPermissions } answers {
            val snapshot = if (granted.get()) listOf(mockk<UriPermission> {
                every { uri } returns folder
                every { isReadPermission } returns true
                every { isWritePermission } returns true
            }) else emptyList()
            snapshot
        }
        manager = SafStorageManager(context)
        replacement = SafStorageManager(context)
        mirror = manager.getMirrorDir(folder)
        assertTrue(mirror.mkdirs())
        deviceTree(mapOf("root" to listOf(Child("notes.md", contents = "DEVICE"), Child("project.code-workspace", contents = "{\"folders\":[]}"))))
        manager.persistPermission(folder)
        runBlocking { SafSyncEngine(context).initialSync(folder, mirror) { _, _ -> } }
        assertTrue(SafSyncEngine(context).holdsOnlyVouchedCopies(mirror))
        assertTrue(record.isFile)
        assertTrue(manager.hasPersistedPermission(folder))
        assertEquals(setOf(mirror.name, record.name, sortedMark.name), mirror.parentFile.list()!!.toSet())
    }

    private fun worker(name: String, work: () -> Unit) = Worker(name, work).also { workers.add(it) }

    private fun publicationPath(kind: String): String = when (kind) {
        "direct" -> mirror.absolutePath
        "subdirectory" -> File(mirror, "src").apply { mkdir() }.absolutePath
        "workspace" -> File(mirror, "project.code-workspace").absolutePath
        "named" -> replacement.namedPathFor(mirror, "Project")!!.absolutePath
        else -> error("unknown path kind")
    }

    private fun raceClaim(kind: String) {
        val target = publicationPath(kind)
        val sizeReached = CountDownLatch(1)
        val finishSize = CountDownLatch(1)
        val armed = AtomicBoolean(true)
        val answer = AtomicReference<Long?>()
        mockkObject(StorageManager)
        every { StorageManager.dirSize(any()) } answers {
            val size = callOriginal()
            if (firstArg<File>().absolutePath == mirror.absolutePath &&
                Thread.currentThread().name == "removal" && armed.compareAndSet(true, false)) {
                sizeReached.countDown()
                check(finishSize.await(15, TimeUnit.SECONDS)) { "the real size walk was not released" }
            }
            size
        }
        try {
            val old = worker("removal") { answer.set(manager.reclaimMirror(mirror.name, force = true)) }
            assertTrue(sizeReached.await(5, TimeUnit.SECONDS), "removal did not complete its real size walk")
            val publication = worker("publication") {
                assertTrue(replacement.claimWorkspacePaths(listOf(target)), "publication was rejected before removal committed")
                File(mirror, "retained.txt").writeText("UNIQUE LOCAL BYTES")
            }
            publication.finish()
            finishSize.countDown()
            old.finish()
            assertAll(
                { assertEquals(SafStorageManager.RECLAIM_IN_USE, answer.get()) },
                { assertTrue(mirror.isDirectory) },
                { assertTrue(record.isFile) },
                { assertEquals("DEVICE", File(mirror, "notes.md").readText()) },
                { assertEquals("UNIQUE LOCAL BYTES", File(mirror, "retained.txt").readText()) },
                { assertTrue(replacement.hasPersistedPermission(folder)) },
                { assertTrue(replacement.getPersistedFolders().any { it.uri == folder }) },
                { assertFalse(File(mirror.parentFile, SafStorageManager.DISCARD_PREFIX + mirror.name).exists()) },
            )
        } finally {
            finishSize.countDown()
            workers.forEach { it.thread.join(5_000) }
            unmockkObject(StorageManager)
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["direct", "subdirectory", "workspace", "named"])
    fun `a synchronous publication claim wins against a removal still sizing`(kind: String) = raceClaim(kind)

    @Test
    fun `a replacement manager sees ownership retained by an earlier manager`() {
        assertTrue(manager.claimWorkspacePaths(listOf(mirror.absolutePath)))
        assertEquals(SafStorageManager.RECLAIM_IN_USE, replacement.reclaimMirror(mirror.name, force = true))
        assertTrue(mirror.isDirectory)
        assertTrue(replacement.hasPersistedPermission(folder))
    }

    @Test
    fun `a resolved member outside its configuration container is protected through the native bridge`() {
        val config = File(filesDir, "projects/example.code-workspace").apply {
            parentFile.mkdirs()
            writeText("{\"folders\":[{\"path\":\"${mirror.absolutePath}\"}]}")
        }
        val security = mockk<SecurityManager>()
        every { security.validateToken("session") } returns true
        val bridge = AndroidBridge(context, security, mockk<ClipboardBridge>(relaxed = true),
            onBackPressed = { false }, onMinimize = {}, safManager = replacement)
        assertTrue(bridge.claimWorkspacePaths("session", JSONArray(listOf(config.absolutePath, mirror.absolutePath)).toString()))
        assertEquals(SafStorageManager.RECLAIM_IN_USE, manager.reclaimMirror(mirror.name, force = true))
        assertEquals("DEVICE", File(mirror, "notes.md").readText())
    }

    @Test
    fun `a rejected bridge token leaves an unused copy reclaimable`() {
        val security = mockk<SecurityManager>()
        every { security.validateToken("stale") } returns false
        val bridge = AndroidBridge(context, security, mockk<ClipboardBridge>(relaxed = true),
            onBackPressed = { false }, onMinimize = {}, safManager = replacement)
        assertFalse(bridge.claimWorkspacePaths("stale", JSONArray(listOf(mirror.absolutePath)).toString()))
        assertTrue(manager.reclaimMirror(mirror.name, force = true) >= 0)
        assertFalse(mirror.exists())
    }

    @Test
    fun `an unused copy remains removable after an unrelated workspace publication`() {
        val ordinary = File(filesDir, "projects").apply { mkdirs() }
        assertTrue(replacement.claimWorkspacePaths(listOf(ordinary.absolutePath)))
        assertTrue(replacement.claimWorkspacePaths(emptyList()))
        assertTrue(manager.reclaimMirror(mirror.name, force = true) >= 0)
        assertFalse(mirror.exists())
        assertFalse(record.exists())
        assertFalse(replacement.hasPersistedPermission(folder))
    }

    @Test
    fun `a removal that commits first refuses later publication of the missing copy`() {
        assertTrue(manager.reclaimMirror(mirror.name, force = true) >= 0)
        assertFalse(replacement.claimWorkspacePaths(listOf(mirror.absolutePath)))
        assertFalse(mirror.exists())
        assertFalse(replacement.hasPersistedPermission(folder))
    }

    @Test
    fun `closing or abandoning an attempt retains its process ownership until restart`() {
        assertTrue(replacement.claimMirrorOpen(mirror))
        assertTrue(replacement.claimWorkspacePaths(emptyList()))
        assertEquals(SafStorageManager.RECLAIM_IN_USE, manager.reclaimMirror(mirror.name, force = true))
        assertTrue(mirror.isDirectory)
    }

    @Test
    fun `workspace claims never wait behind a removal relocating the upload journal`() {
        val journalLock = SafSyncEngine::class.java.getDeclaredField("uploadJournalLock")
            .apply { isAccessible = true }.get(null)
        val answer = AtomicReference<Long?>()
        synchronized(journalLock) {
            val removal = worker("journal-removal") { answer.set(manager.reclaimMirror(mirror.name, force = true)) }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (mirror.exists() && System.nanoTime() < deadline) Thread.sleep(10)
            assertFalse(mirror.exists(), "removal did not commit its real directory rename before waiting for the journal")
            val claim = worker("publication") {
                assertFalse(replacement.claimWorkspacePaths(listOf(mirror.absolutePath)), "an already removed directory cannot be published")
            }
            claim.finish()
            assertEquals(1L, removal.done.count, "the journal synchronization boundary was not reached")
        }
        workers.first { it.name == "journal-removal" }.finish()
        assertTrue(answer.get()!! >= 0)
        assertFalse(replacement.hasPersistedPermission(folder))
    }

    @Test
    fun `mirrorNamesForPaths counts distinct device folder copies across direct and named paths`() {
        val root = File(filesDir, "saf-mirrors").absolutePath
        val firstHash = "0123456789ab"
        val secondHash = "fedcba987654"
        assertEquals(
            setOf(firstHash),
            SafStorageManager.mirrorNamesForPaths(
                listOf(
                    "$root/$firstHash/a",
                    "$root/by-name/$firstHash/Project/b",
                    "$root/${firstHash}_extra/c",
                    File(filesDir, "projects/local").absolutePath,
                ),
                root,
            ),
        )
        assertEquals(
            setOf(firstHash, secondHash),
            SafStorageManager.mirrorNamesForPaths(
                listOf(
                    "$root/$firstHash/a",
                    "$root/by-name/$secondHash/Other/b",
                ),
                root,
            ),
        )
        val targetInFirst = File(root, "$firstHash/subdir").apply { mkdirs() }
        val symlinkOutside = File(filesDir, "projects/linked-mirror").apply {
            parentFile.mkdirs()
            java.nio.file.Files.createSymbolicLink(toPath(), targetInFirst.toPath())
        }
        assertEquals(
            setOf(firstHash),
            SafStorageManager.mirrorNamesForPaths(
                listOf(symlinkOutside.absolutePath),
                root,
            ),
            "a symlink resolving into a mirror directory must count that mirror",
        )
        assertEquals(
            setOf(firstHash),
            SafStorageManager.mirrorNamesForPaths(
                listOf(
                    "/data/data/com.jayvirbhai.pocode.debug/files/saf-mirrors/$firstHash/a",
                    "/data/user/0/com.jayvirbhai.pocode.debug/files/saf-mirrors/by-name/$firstHash/Project/b",
                ),
                "/data/user/0/com.jayvirbhai.pocode.debug/files/saf-mirrors",
            ),
            "/data/data and /data/user/0 aliases for the same mirror must count as one folder",
        )
    }

    @Test
    fun `shouldAnnounceMultipleDeviceFolders announces once per generation when two or more copies are open`() {
        val announced = mutableSetOf<Long>()
        assertFalse(com.jayvirbhai.pocode.shouldAnnounceMultipleDeviceFolders(0, 1L, announced))
        assertFalse(com.jayvirbhai.pocode.shouldAnnounceMultipleDeviceFolders(1, 1L, announced))
        assertFalse(com.jayvirbhai.pocode.shouldAnnounceMultipleDeviceFolders(2, 0L, announced))
        assertTrue(com.jayvirbhai.pocode.shouldAnnounceMultipleDeviceFolders(2, 1L, announced))
        assertFalse(
            com.jayvirbhai.pocode.shouldAnnounceMultipleDeviceFolders(2, 1L, announced),
            "same generation must not repeat the toast",
        )
        assertTrue(
            com.jayvirbhai.pocode.shouldAnnounceMultipleDeviceFolders(3, 2L, announced),
            "new generation must announce again",
        )
    }

    @Test
    fun `claimWorkspacePaths refuses a mixed intact and missing mirror list and claims both when intact`() {
        val unclaimedMirror = File(mirror.parentFile, "aaaa11112222").apply { mkdirs() }
        val secondMirror = File(mirror.parentFile, "fedcba987654").apply { mkdirs() }
        val missingMirror = File(mirror.parentFile, "111122223333")
        assertFalse(
            replacement.claimWorkspacePaths(listOf(unclaimedMirror.absolutePath, missingMirror.absolutePath)),
            "a list containing a missing mirror directory must be refused as a unit",
        )
        assertFalse(missingMirror.exists(), "refusing a missing mirror must not create its directory")
        assertTrue(
            manager.reclaimMirror(unclaimedMirror.name, force = true) >= 0L,
            "refusing a mixed list must not leave the intact mirror claimed in usedMirrorsThisProcess",
        )
        assertTrue(
            replacement.claimWorkspacePaths(listOf(mirror.absolutePath, secondMirror.absolutePath)),
            "two intact synced mirrors in one workspace must both be claimed",
        )
        assertEquals(SafStorageManager.RECLAIM_IN_USE, manager.reclaimMirror(mirror.name, force = true))
        assertEquals(SafStorageManager.RECLAIM_IN_USE, manager.reclaimMirror(secondMirror.name, force = true))
    }

    @Test
    fun `onWorkspaceRoots counts distinct device folder copies and hops to the UI thread for the notice`() {
        val source = File("src/main/kotlin/com/jayvirbhai/pocode/MainActivity.kt").readText()
        val initBridgeBody = com.jayvirbhai.pocode.SourceScan.withoutComments(
            com.jayvirbhai.pocode.SourceScan.body(source, "private fun initBridge("),
        )
        assertTrue(initBridgeBody.contains("safManager.mirrorNamesForWorkspacePaths("))
        assertTrue(initBridgeBody.contains("paths + resolved.map { it.toString() }"))
        assertTrue(initBridgeBody.contains("if (isFinishing || isDestroyed) return@runOnUiThread"))
        assertTrue(initBridgeBody.contains("shouldAnnounceMultipleDeviceFolders(mirrorCount, generation, announcedMultiMirrorGenerations)"))
        assertTrue(initBridgeBody.contains("applicationContext"))
        assertTrue(initBridgeBody.contains("R.string.saf_workspace_multiple_folders"))
        assertTrue(initBridgeBody.contains("published"))
    }

    @Test
    fun `openRecentFolder claims the mirror only when the folder grant is still held`() {
        val security = mockk<SecurityManager>()
        every { security.validateToken("valid") } returns true
        val opened = mutableListOf<Uri>()
        val bridge = AndroidBridge(
            context,
            security,
            mockk<ClipboardBridge>(relaxed = true),
            onBackPressed = { false },
            onMinimize = {},
            safManager = replacement,
            onOpenRecentFolder = { opened += it },
        )
        granted.set(false)
        assertFalse(replacement.hasPersistedPermission(folder))

        bridge.openRecentFolder("valid", folder.toString())

        assertEquals(listOf(folder), opened)
        assertTrue(
            manager.reclaimMirror(mirror.name, force = true) >= 0L,
            "openRecentFolder claimed a mirror whose folder grant was already revoked",
        )

        assertTrue(mirror.mkdirs())
        granted.set(true)
        assertTrue(replacement.hasPersistedPermission(folder))

        bridge.openRecentFolder("valid", folder.toString())

        assertEquals(SafStorageManager.RECLAIM_IN_USE, manager.reclaimMirror(mirror.name, force = true))
    }

    private fun finishWorkers() {
        workers.forEach { it.thread.join(5_000) }
        workers.filter { it.thread.isAlive }.forEach { it.thread.interrupt() }
        workers.forEach { it.thread.join(5_000) }
        assertTrue(workers.none { it.thread.isAlive }, "a fixture worker did not terminate")
        workers.forEach { it.error.get()?.let { e -> throw AssertionError("${it.name} failed", e) } }
    }

    @AfterEach
    fun finishMirrorWorkers() = finishWorkers()
}
