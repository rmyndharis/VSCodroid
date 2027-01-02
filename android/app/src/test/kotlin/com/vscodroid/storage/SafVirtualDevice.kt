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
import java.io.FileNotFoundException
import java.io.IOException

/**
 * A device folder behind a [ContentResolver], held in memory, for the cases that need a provider with real
 * structure: a document tree that is listed, created in, written to and deleted from, and that keeps a count of
 * what it was asked.
 *
 * Install it with [install] inside a test whose teardown calls `unmockkAll()`: it stubs [DocumentsContract] and
 * [Logger] as every storage test does. Documents are `<id>` strings; the tree's root is `root`.
 *
 * With [pathIds] a document's id is its path, as external storage gives it: a rename or a move gives the document and
 * everything under it new ids and answers with the new URI, a name already taken gets " (1)" as that provider makes
 * it, and a call naming an id that no longer exists fails, as that provider's check that a document is inside the
 * granted tree does.
 */
internal class SafVirtualDevice(private val authority: String = "test", private val pathIds: Boolean = false) {

    class Node(
        val id: String,
        var parentId: String?,
        var name: String,
        val isDirectory: Boolean,
        @Volatile var bytes: ByteArray = ByteArray(0),
        @Volatile var lastModified: Long = 1_700_000_000_000L,
        /** The size the listing reports in place of the bytes' own, as for a document past the open's size limit. */
        @Volatile var reportedSize: Long? = null,
    )

    private val lock = Any()
    private val nodes = LinkedHashMap<String, Node>()
    private val uris = HashMap<String, Uri>()
    private var seq = 0

    /** The document ids `deleteDocument` was asked for, whether or not each was there. */
    val deleteCalls = ArrayList<String>()

    /** The (parent id, name) of every `createDocument`. */
    val createCalls = ArrayList<Pair<String, String>>()

    /** The document ids written to, one entry per stream opened for writing. */
    val writeCalls = ArrayList<String>()

    /** The parent ids whose children were listed, one entry per listing. */
    val listings = ArrayList<String>()

    /** While true every query fails, as a provider that is offline answers. */
    @Volatile var offline = false

    /** While true `renameDocument` renames nothing and answers null, as a provider that refuses a rename does. */
    @Volatile var refuseRenames = false

    /** While true `moveDocument` moves nothing and answers null, as a provider that refuses a move does. */
    @Volatile var refuseMoves = false

    /** The names `createDocument` creates nothing under and answers null for. */
    @Volatile var refusedCreates: Set<String> = emptySet()

    /** The name a document is stored under, by the one `createDocument` was asked for, where that is another. */
    @Volatile var storedNames: Map<String, String> = emptyMap()

    /** The names of the documents no stream opens to write, so one made under them stays empty. */
    @Volatile var refusedWrites: Set<String> = emptySet()

    /** Runs on the thread that asks the provider anything, before it is answered, outside the device's lock. */
    @Volatile var onAsked: () -> Unit = {}

    /** Runs with the name asked for before a document is created, outside the device's lock. */
    @Volatile var onCreate: ((String) -> Unit)? = null

    /** Runs with the new name before a document is renamed, outside the device's lock. */
    @Volatile var onRename: ((String) -> Unit)? = null

    /** Runs with a document's id before it is deleted, outside the device's lock. */
    @Volatile var onDelete: ((String) -> Unit)? = null

    /** While true `deleteDocument` deletes nothing and answers false, as a provider that refuses the delete does. */
    @Volatile var refuseDeletes = false

    /** The names of the documents `deleteDocument` refuses as [refuseDeletes] does, whatever folder holds them. */
    @Volatile var refusedNames: Set<String> = emptySet()

    /** The names of the documents whose own row a query does not give back, as a provider that cannot say what it stored. */
    @Volatile var unnamed: Set<String> = emptySet()

    /**
     * Runs once a listing of the children of a parent id has been read and before it is answered, outside the device's
     * lock: what a provider answers when the folder changes while it lists.
     */
    @Volatile var onListed: ((String) -> Unit)? = null

    /**
     * What becomes of the bytes a writer closed its stream on. They are the document's from then on, unless a case
     * stands in for a provider that uploads them only after that, and can lose them without the writer being told.
     */
    @Volatile var onWritten: (Node, ByteArray) -> Unit = { node, bytes ->
        node.bytes = bytes
        node.lastModified += 1_000L
    }

    /** Runs with a document's id as it is opened for reading, outside the device's lock. */
    @Volatile var onRead: ((String) -> Unit)? = null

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

    /** The id a new document [name] under [parentId] gets. */
    private fun newId(parentId: String, name: String): String =
        if (!pathIds) "doc:${++seq}" else if (parentId == rootId) "$rootId:$name" else "$parentId/$name"

    /** [name], or with [pathIds] the first of "name (1)", "name (2)" that no other child of [parentId] carries. */
    private fun freeName(parentId: String, name: String, except: String? = null): String {
        if (!pathIds) return name
        fun taken(candidate: String) = nodes.values.any { it.parentId == parentId && it.name == candidate && it.id != except }
        if (!taken(name)) return name
        val dot = name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
        return generateSequence(1) { it + 1 }.map { "${name.substring(0, dot)} ($it)${name.substring(dot)}" }.first { !taken(it) }
    }

    /**
     * Gives the document [docId] the parent [parentId] and the name [name], and with [pathIds] it and everything under
     * it the ids of their new paths, in place in the listing order. Answers the document's id after the change.
     */
    private fun relocate(docId: String, parentId: String, name: String): String {
        val node = nodes.getValue(docId)
        if (!pathIds) {
            node.parentId = parentId
            node.name = name
            return docId
        }
        val renamed = HashMap<String, String>()
        fun walk(id: String, to: String) {
            renamed[id] = to
            nodes.values.filter { it.parentId == id }.forEach { walk(it.id, "$to/${it.name}") }
        }
        walk(docId, newId(parentId, name))
        val rebuilt = LinkedHashMap<String, Node>()
        for ((id, old) in nodes) {
            val to = renamed[id]
            rebuilt[to ?: id] = if (to == null) old else Node(
                to,
                if (id == docId) parentId else renamed.getValue(checkNotNull(old.parentId)),
                if (id == docId) name else old.name,
                old.isDirectory, old.bytes, old.lastModified, old.reportedSize,
            )
        }
        nodes.clear()
        nodes.putAll(rebuilt)
        return renamed.getValue(docId)
    }

    /** With [pathIds], what that provider's tree check answers for an id that names nothing. */
    private fun requireDocument(docId: String) {
        if (pathIds && docId !in nodes) {
            throw IllegalArgumentException("Failed to determine if $docId is child of $rootId: missing file for $docId")
        }
    }

    fun addDir(path: String): String = synchronized(lock) {
        var parent = rootId
        for (segment in path.split('/').filter { it.isNotEmpty() }) {
            parent = nodes.values.firstOrNull { it.parentId == parent && it.name == segment }?.id
                ?: newId(parent, segment).also { nodes[it] = Node(it, parent, segment, isDirectory = true) }
        }
        parent
    }

    fun addFile(path: String, text: String): String = synchronized(lock) {
        val parts = path.split('/').filter { it.isNotEmpty() }
        val parent = if (parts.size == 1) rootId else addDir(parts.dropLast(1).joinToString("/"))
        val id = newId(parent, parts.last())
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

    /** How many documents answer to [path], which on a provider that allows two children of one name can be more than one. */
    fun count(path: String): Int = synchronized(lock) {
        var current = listOf(rootId)
        for (segment in path.split('/').filter { it.isNotEmpty() }) {
            current = nodes.values.filter { it.parentId in current && it.name == segment }.map { it.id }
        }
        current.size
    }

    /** The names of what the folder at [path] holds, sorted; the root is the empty path. */
    fun childNames(path: String): List<String> = synchronized(lock) {
        val id = if (path.isEmpty()) rootId else checkNotNull(find(path)) { "no folder at $path" }.id
        nodes.values.filter { it.parentId == id }.map { it.name }.sorted()
    }

    fun text(path: String): String? = find(path)?.bytes?.toString(Charsets.UTF_8)

    fun exists(path: String) = find(path) != null

    /** Changes a document's bytes as another app would, without this app being told. */
    fun editElsewhere(path: String, text: String) {
        val node = checkNotNull(find(path)) { "no document at $path" }
        node.bytes = text.toByteArray()
        node.lastModified += 5_000L
    }

    /** Removes the document at [path] and what it holds, as a delete that already landed or another app does. */
    fun removeElsewhere(path: String) = synchronized(lock) {
        removeTree(checkNotNull(find(path)) { "no document at $path" }.id)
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

    /** A cursor over [listed] as they were when it was made, as a provider answers with the rows it read. */
    private fun cursorFor(listed: List<Node>): Cursor {
        val rows = listed.map { Node(it.id, it.parentId, it.name, it.isDirectory, it.bytes, it.lastModified, it.reportedSize) }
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
            every { getLong(3) } answers { rows[index].let { it.reportedSize ?: it.bytes.size.toLong() } }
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
        // The helpers in DocumentsContract catch what the provider throws and answer null or false.
        every { DocumentsContract.createDocument(any(), any(), any(), any()) } answers {
            val parentId = secondArg<Uri>().toString().removePrefix("doc-uri:")
            val isDirectory = thirdArg<String>() == DocumentsContract.Document.MIME_TYPE_DIR
            onAsked()
            onCreate?.invoke(arg(3))
            synchronized(lock) {
                createCalls += parentId to arg<String>(3)
                if (pathIds && parentId !in nodes || arg<String>(3) in refusedCreates) return@synchronized null
                if (nodes[parentId]?.isDirectory == false) return@synchronized null
                val name = freeName(parentId, storedNames[arg(3)] ?: arg(3))
                val id = newId(parentId, name)
                nodes[id] = Node(id, parentId, name, isDirectory)
                uriFor(id)
            }
        }
        every { DocumentsContract.deleteDocument(any(), any()) } answers {
            val docId = secondArg<Uri>().toString().removePrefix("doc-uri:")
            onAsked()
            onDelete?.invoke(docId)
            synchronized(lock) {
                deleteCalls += docId
                val existed = nodes[docId].let { it != null && !refuseDeletes && it.name !in refusedNames }
                if (existed) removeTree(docId)
                existed
            }
        }
        every { DocumentsContract.renameDocument(any(), any(), any()) } answers {
            val docUri = secondArg<Uri>()
            val docId = docUri.toString().removePrefix("doc-uri:")
            onAsked()
            onRename?.invoke(thirdArg())
            if (refuseRenames) null else synchronized(lock) {
                val node = nodes[docId]
                when {
                    node == null -> null
                    !pathIds -> {
                        node.name = thirdArg<String>()
                        docUri
                    }
                    else -> {
                        val parentId = checkNotNull(node.parentId)
                        uriFor(relocate(docId, parentId, freeName(parentId, thirdArg(), except = docId)))
                    }
                }
            }
        }
        every { DocumentsContract.moveDocument(any(), any(), any(), any()) } answers {
            val docUri = secondArg<Uri>()
            val docId = docUri.toString().removePrefix("doc-uri:")
            val target = arg<Uri>(3).toString().removePrefix("doc-uri:")
            onAsked()
            if (refuseMoves) null else synchronized(lock) {
                val node = nodes[docId]
                // rename(2) puts no folder into itself, which the platform's provider answers by throwing.
                check(generateSequence(target) { nodes[it]?.parentId }.none { it == docId }) {
                    "Failed to move a folder into itself"
                }
                when {
                    node == null || target !in nodes -> null
                    !pathIds -> {
                        node.parentId = target
                        docUri
                    }
                    // The platform's provider renames nothing aside for a move, unlike for a rename.
                    freeName(target, node.name) != node.name -> error("Already exists ${node.name}")
                    else -> uriFor(relocate(docId, target, node.name))
                }
            }
        }

        resolver = mockk(relaxed = true)
        every { resolver.query(any(), any(), any(), any(), any()) } answers {
            onAsked()
            if (offline) throw IOException("offline")
            val raw = firstArg<Uri>().toString().removePrefix("doc-uri:")
            val parentId = raw.takeIf { it.startsWith("children|") }?.removePrefix("children|")
            val rows = synchronized(lock) {
                requireDocument(parentId ?: raw)
                if (parentId != null) {
                    listings += parentId
                    nodes.values.filter { it.parentId == parentId }.toList()
                } else {
                    listOfNotNull(nodes[raw]?.takeUnless { it.name in unnamed })
                }
            }
            cursorFor(rows).also { if (parentId != null) onListed?.invoke(parentId) }
        }
        every { resolver.openInputStream(any()) } answers {
            onAsked()
            if (offline) throw IOException("offline")
            val docId = firstArg<Uri>().toString().removePrefix("doc-uri:")
            synchronized(lock) {
                if (docId !in nodes) throw FileNotFoundException("missing file for $docId")
                if (nodes[docId]?.isDirectory == true) throw IOException("$docId is a directory")
            }
            onRead?.invoke(docId)
            ByteArrayInputStream(synchronized(lock) { nodes[docId]?.bytes ?: ByteArray(0) })
        }
        every { resolver.openOutputStream(any(), any()) } answers {
            onAsked()
            if (offline) throw IOException("offline")
            val docId = firstArg<Uri>().toString().removePrefix("doc-uri:")
            synchronized(lock) {
                if (docId !in nodes) throw FileNotFoundException("missing file for $docId")
                if (nodes[docId]?.isDirectory == true) throw FileNotFoundException("$docId is a directory")
                if (nodes[docId]?.name in refusedWrites) throw IOException("write refused")
                writeCalls += docId
            }
            object : ByteArrayOutputStream() {
                override fun close() {
                    super.close()
                    onAsked()
                    synchronized(lock) { nodes[docId]?.let { onWritten(it, toByteArray()) } }
                }
            }
        }

        context = mockk(relaxed = true)
        every { context.contentResolver } returns resolver
        every { context.filesDir } returns filesDir
        return SafSyncEngine(context)
    }
}
