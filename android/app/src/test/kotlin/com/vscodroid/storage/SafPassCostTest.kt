package com.vscodroid.storage

import android.os.FileObserver
import android.provider.DocumentsContract
import io.mockk.unmockkAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * What a pass over a big folder costs the provider and the engine, counted.
 *
 * Making an entry asked the provider for the parent's children, to write into a document that already carries the
 * name and never fork it, and then scanned every entry of the id cache for the path the parent is cached at. A
 * folder copied out with N files did the first N times and the second N times over a cache of the whole folder, all
 * of it behind a dialog nobody can cancel.
 */
class SafPassCostTest {

    @TempDir
    lateinit var root: File

    private lateinit var mirror: File
    private val device = SafVirtualDevice()
    private lateinit var engine: SafSyncEngine

    @BeforeEach
    fun setUp() {
        mirror = File(root, "0123456789ab").apply { mkdirs() }
        engine = device.install(File(root, "files").apply { mkdirs() })
    }

    @AfterEach
    fun tearDown() {
        File(mirror.path + SafSyncEngine.SYNCED_RECORD_SUFFIX).delete()
        unmockkAll()
    }

    private fun copyOut(count: Int) {
        val folder = File(mirror, "proj").apply { mkdirs() }
        (0 until count).forEach { File(folder, "f%02d.txt".format(it)).writeText("v$it") }
        // As an open leaves it: the cache speaks for the tree and holds the root.
        engine.resetCache(device.treeUri)
        engine.cacheDocId(device.treeUri, "", device.rootId)
        engine.handleMirrorEvent(FileObserver.CREATE or SafSyncEngine.IN_ISDIR, folder, mirror, device.treeUri)
        engine.runWriteBackLoop { false }
    }

    @Test
    fun `a folder copied out with many files is listed on the device once`() {
        copyOut(30)

        assertEquals(
            (0 until 30).map { "v$it" }, (0 until 30).map { device.text("proj/f%02d.txt".format(it)) },
            "setup: the copy did not reach the device",
        )
        assertEquals(
            1, device.listingsOf("proj"),
            "the folder was listed once for each file made in it",
        )
    }

    @Test
    fun `the parent's path is found without scanning the id cache`() {
        val scans = AtomicInteger()
        val counting = object : ConcurrentHashMap<String, String>() {
            override val entries: MutableSet<MutableMap.MutableEntry<String, String>>
                get() {
                    scans.incrementAndGet()
                    return super.entries
                }
        }
        SafSyncEngine::class.java.getDeclaredField("docIdCache")
            .apply { isAccessible = true }
            .set(engine, counting)

        copyOut(30)

        assertEquals("v29", device.text("proj/f29.txt"), "setup: the copy did not reach the device")
        assertEquals(0, scans.get(), "each file made scanned every entry of the id cache for its parent's path")
    }

    @Test
    fun `a name the device already holds is written into and not made again`() {
        val existing = device.addFile("proj/a.txt", "DEVICE")
        val folder = File(mirror, "proj").apply { mkdirs() }
        File(folder, "a.txt").writeText("MIRROR EDIT")
        File(folder, "b.txt").writeText("B")
        engine.resetCache(device.treeUri)
        val parent = DocumentsContract.buildDocumentUriUsingTree(device.treeUri, device.find("proj")!!.id)

        engine.createChildrenInSaf(folder, parent, device.treeUri, mirror)

        assertEquals(listOf(device.find("proj")!!.id to "b.txt"), device.createCalls, "the document the device holds was made again")
        assertEquals(existing, device.find("proj/a.txt")!!.id)
        assertEquals("MIRROR EDIT", device.text("proj/a.txt"))
        assertEquals("B", device.text("proj/b.txt"))
    }

    @Test
    fun `the cache answers which path a document is at, and only what it holds`() {
        engine.resetCache(device.treeUri)
        engine.cacheDocId(device.treeUri, "", "root")
        engine.cacheDocId(device.treeUri, "a", "id-a")
        engine.cacheDocId(device.treeUri, "a/b", "id-b")

        assertEquals("a/b", engine.cachedPathOf(device.treeUri, "id-b"))
        assertEquals("", engine.cachedPathOf(device.treeUri, "root"))
        assertNull(engine.cachedPathOf(device.treeUri, "id-gone"))

        engine.forgetCachedSubtree(device.treeUri, "a")
        assertNull(engine.cachedPathOf(device.treeUri, "id-b"), "a path the cache forgot was still answered")
        assertNull(engine.cachedPathOf(device.treeUri, "id-a"))

        engine.resetCache(device.treeUri)
        assertNull(engine.cachedPathOf(device.treeUri, "root"), "a cache that was emptied still answered")
    }

    @Test
    fun `an index that lost or kept a stale entry falls back to what the cache holds`() {
        engine.resetCache(device.treeUri)
        engine.cacheDocId(device.treeUri, "a", "id-a")
        engine.cacheDocId(device.treeUri, "b", "id-a")

        // The same document is at two paths (renamed on a provider whose ids survive it): either is an answer.
        assertTrue(engine.cachedPathOf(device.treeUri, "id-a") in setOf("a", "b"))

        synchronized(engine.docIdCache) { engine.docIdPaths.clear() }
        assertTrue(engine.cachedPathOf(device.treeUri, "id-a") in setOf("a", "b"), "a lost index entry lost the answer")

        synchronized(engine.docIdCache) { engine.docIdPaths["id-a"] = "gone/long/ago" }
        assertTrue(engine.cachedPathOf(device.treeUri, "id-a") in setOf("a", "b"), "a stale index entry was believed")

        assertNull(engine.cachedPathOf(mockTree(), "id-a"), "a cache that speaks for another tree answered")
    }

    private fun mockTree() = io.mockk.mockk<android.net.Uri>(relaxed = true)

    @Test
    fun `a folder is read once however many names are asked for, and its own additions are found`() {
        val listings = ChildListings()
        val reads = AtomicInteger()
        val list = {
            reads.incrementAndGet()
            mapOf("a" to listOf(ChildDocument("id-a", false)))
        }

        assertEquals("id-a", listings.find("p", "a", list)?.docId)
        assertNull(listings.find("p", "b", list))
        listings.added("p", "b", ChildDocument("id-b", false))
        assertEquals("id-b", listings.find("p", "b", list)?.docId, "an entry the pass made was not found")

        assertEquals(1, reads.get(), "a folder was read again for each name asked for")
        assertEquals("id-a", listings.find("p", "a", list)?.docId)
        listings.find("q", "a", list)
        assertEquals(2, reads.get(), "a second folder shared the first one's listing")
    }

    @Test
    fun `a listing that failed is not kept and a name listed twice is ambiguous`() {
        val listings = ChildListings()
        var fail = true
        val list = {
            if (fail) throw IOException("the listing is incomplete")
            mapOf("dup" to listOf(ChildDocument("1", false), ChildDocument("2", false)), "one" to listOf(ChildDocument("3", true)))
        }

        assertThrows(IOException::class.java) { listings.find("p", "one", list) }
        fail = false
        assertEquals("3", listings.find("p", "one", list)?.docId, "a failed listing was kept as an empty folder")
        assertEquals(true, listings.find("p", "one", list)?.isDirectory)
        assertThrows(IOException::class.java) { listings.find("p", "dup", list) }
    }
}
