package com.vscodroid.storage

import android.content.ContentResolver
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.SystemClock
import android.provider.DocumentsContract
import com.vscodroid.util.Logger
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException

/**
 * A device folder behind a [ContentResolver], held in memory, for the cases that need a provider with real
 * structure: a document tree that is listed, created in, written to and deleted from, and that keeps a count of
 * what it was asked.
 *
 * Install it with [install] inside a test whose teardown calls `unmockkAll()`: it stubs [DocumentsContract] and
 * [Logger] as every storage test does. Documents are `<id>` strings; the tree's root is `root`.
 */
internal class SafVirtualDevice(private val authority: String = "test") {

    class Node(
        val id: String,
        var parentId: String?,
        var name: String,
        val isDirectory: Boolean,
        @Volatile var bytes: ByteArray = ByteArray(0),
        @Volatile var lastModified: Long = 1_700_000_000_000L,
    )

    private val lock = Any()
    private val nodes = LinkedHashMap<String, Node>()
    private val uris = HashMap<String, Uri>()
    private var seq = 0

    /** The document ids `deleteDocument` was asked for, whether or not each was there. */
    val deleteCalls = ArrayList<String>()

    /** The (parent id, name) of every `createDocument`. */
    val createCalls = ArrayList<Pair<String, String>>()

    /** The parent ids whose children were listed, one entry per listing. */
    val listings = ArrayList<String>()

    /** While true every query fails, as a provider that is offline answers. */
    @Volatile var offline = false

    val rootId = "root"
    val treeUri: Uri

    lateinit var resolver: ContentResolver
        private set
    lateinit var context: Context
        private set

    init {
        nodes[rootId] = Node(rootId, null, "", isDirectory = true)
        treeUri = uriFor(rootId)
    }

    private fun uriFor(docId: String): Uri = synchronized(lock) {
        uris.getOrPut(docId) {
            mockk<Uri>(relaxed = true).also {
                every { it.authority } returns authority
                every { it.toString() } returns "doc-uri:$docId"
            }
        }
    }

    fun addDir(path: String): String = synchronized(lock) {
        var parent = rootId
        for (segment in path.split('/').filter { it.isNotEmpty() }) {
            parent = nodes.values.firstOrNull { it.parentId == parent && it.name == segment }?.id
                ?: "doc:${++seq}".also { nodes[it] = Node(it, parent, segment, isDirectory = true) }
        }
        parent
    }

    fun addFile(path: String, text: String): String = synchronized(lock) {
        val parts = path.split('/').filter { it.isNotEmpty() }
        val parent = if (parts.size == 1) rootId else addDir(parts.dropLast(1).joinToString("/"))
        val id = "doc:${++seq}"
        nodes[id] = Node(id, parent, parts.last(), isDirectory = false, bytes = text.toByteArray())
        id
    }

    fun find(path: String): Node? = synchronized(lock) {
        var current = rootId
        for (segment in path.split('/').filter { it.isNotEmpty() }) {
            current = nodes.values.firstOrNull { it.parentId == current && it.name == segment }?.id
                ?: return@synchronized null
        }
        nodes[current]
    }

    fun text(path: String): String? = find(path)?.bytes?.toString(Charsets.UTF_8)

    fun exists(path: String) = find(path) != null

    /** Changes a document's bytes as another app would, without this app being told. */
    fun editElsewhere(path: String, text: String) {
        val node = checkNotNull(find(path)) { "no document at $path" }
        node.bytes = text.toByteArray()
        node.lastModified += 5_000L
    }

    /** How many times the children of [path] were listed. */
    fun listingsOf(path: String): Int {
        val id = checkNotNull(find(path)) { "no document at $path" }.id
        return synchronized(lock) { listings.count { it == id } }
    }

    private fun removeTree(docId: String) {
        nodes.values.filter { it.parentId == docId }.map { it.id }.forEach { removeTree(it) }
        nodes.remove(docId)
    }

    private fun cursorFor(rows: List<Node>): Cursor {
        var index = -1
        return mockk<Cursor>(relaxed = true) {
            every { extras } returns null
            every { moveToFirst() } answers {
                index = 0
                rows.isNotEmpty()
            }
            every { moveToNext() } answers { ++index < rows.size }
            every { getColumnIndexOrThrow(any()) } answers {
                when (firstArg<String>()) {
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID -> 0
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME -> 1
                    DocumentsContract.Document.COLUMN_MIME_TYPE -> 2
                    DocumentsContract.Document.COLUMN_SIZE -> 3
                    else -> 4
                }
            }
            every { getColumnIndex(any()) } answers {
                when (firstArg<String>()) {
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID -> 0
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME -> 1
                    DocumentsContract.Document.COLUMN_MIME_TYPE -> 2
                    DocumentsContract.Document.COLUMN_SIZE -> 3
                    DocumentsContract.Document.COLUMN_LAST_MODIFIED -> 4
                    else -> -1
                }
            }
            every { isNull(any<Int>()) } returns false
            every { getString(0) } answers { rows[index].id }
            every { getString(1) } answers { rows[index].name }
            every { getString(2) } answers {
                if (rows[index].isDirectory) DocumentsContract.Document.MIME_TYPE_DIR else "text/plain"
            }
            every { getLong(3) } answers { rows[index].bytes.size.toLong() }
            every { getLong(4) } answers { rows[index].lastModified }
        }
    }

    /** Stubs the platform calls the engine makes and answers an engine over this device. */
    fun install(filesDir: File): SafSyncEngine {
        mockkObject(Logger)
        every { Logger.i(any(), any()) } just Runs
        every { Logger.d(any(), any()) } just Runs
        every { Logger.w(any(), any()) } just Runs
        every { Logger.w(any(), any(), any()) } just Runs
        every { Logger.e(any(), any()) } just Runs
        every { Logger.e(any(), any(), any()) } just Runs

        // The write-back thread reads the clock on every idle turn, and an unanswered read ends that thread.
        mockkStatic(SystemClock::class)
        every { SystemClock.elapsedRealtime() } answers { System.nanoTime() / 1_000_000L }

        mockkStatic(DocumentsContract::class)
        every { DocumentsContract.getTreeDocumentId(any()) } returns rootId
        every { DocumentsContract.buildChildDocumentsUriUsingTree(any(), any()) } answers {
            uriFor("children|${secondArg<String>()}")
        }
        every { DocumentsContract.buildDocumentUriUsingTree(any(), any()) } answers { uriFor(secondArg()) }
        every { DocumentsContract.getDocumentId(any()) } answers {
            firstArg<Uri>().toString().removePrefix("doc-uri:")
        }
        every { DocumentsContract.createDocument(any(), any(), any(), any()) } answers {
            val parentId = secondArg<Uri>().toString().removePrefix("doc-uri:")
            val name = arg<String>(3)
            val isDirectory = thirdArg<String>() == DocumentsContract.Document.MIME_TYPE_DIR
            synchronized(lock) {
                createCalls += parentId to name
                val id = "doc:${++seq}"
                nodes[id] = Node(id, parentId, name, isDirectory)
                uriFor(id)
            }
        }
        every { DocumentsContract.deleteDocument(any(), any()) } answers {
            val docId = secondArg<Uri>().toString().removePrefix("doc-uri:")
            synchronized(lock) {
                deleteCalls += docId
                val existed = nodes.containsKey(docId)
                if (existed) removeTree(docId)
                existed
            }
        }
        every { DocumentsContract.renameDocument(any(), any(), any()) } answers {
            val docUri = secondArg<Uri>()
            synchronized(lock) { nodes[docUri.toString().removePrefix("doc-uri:")]?.name = thirdArg<String>() }
            docUri
        }
        every { DocumentsContract.moveDocument(any(), any(), any(), any()) } answers {
            val docUri = secondArg<Uri>()
            synchronized(lock) {
                nodes[docUri.toString().removePrefix("doc-uri:")]?.parentId = arg<Uri>(3).toString().removePrefix("doc-uri:")
            }
            docUri
        }

        resolver = mockk(relaxed = true)
        every { resolver.query(any(), any(), any(), any(), any()) } answers {
            if (offline) throw IOException("offline")
            val raw = firstArg<Uri>().toString().removePrefix("doc-uri:")
            val rows = synchronized(lock) {
                if (raw.startsWith("children|")) {
                    val parentId = raw.removePrefix("children|")
                    listings += parentId
                    nodes.values.filter { it.parentId == parentId }.toList()
                } else {
                    listOfNotNull(nodes[raw])
                }
            }
            cursorFor(rows)
        }
        every { resolver.openInputStream(any()) } answers {
            if (offline) throw IOException("offline")
            val docId = firstArg<Uri>().toString().removePrefix("doc-uri:")
            ByteArrayInputStream(synchronized(lock) { nodes[docId]?.bytes ?: ByteArray(0) })
        }
        every { resolver.openOutputStream(any(), any()) } answers {
            if (offline) throw IOException("offline")
            val docId = firstArg<Uri>().toString().removePrefix("doc-uri:")
            object : ByteArrayOutputStream() {
                override fun close() {
                    super.close()
                    synchronized(lock) {
                        nodes[docId]?.let {
                            it.bytes = toByteArray()
                            it.lastModified += 1_000L
                        }
                    }
                }
            }
        }

        context = mockk(relaxed = true)
        every { context.contentResolver } returns resolver
        every { context.filesDir } returns filesDir
        return SafSyncEngine(context)
    }
}
