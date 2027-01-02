package com.vscodroid.storage

import android.net.Uri
import android.os.FileObserver
import android.os.SystemClock
import android.provider.DocumentsContract
import com.vscodroid.webview.DocumentMeasure
import io.mockk.every
import io.mockk.mockkStatic
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * A file the provider refused is sent once the provider works, without the person saving it again.
 *
 * A save that failed after the device copy was readable, and a new file the provider could not be asked
 * about, used to end in `return false`: the notice was said once, the journal line stood, and nothing tried
 * again until that file was saved or the folder opened. A person who pressed Save All, saw the notice and
 * went on to other work then had files that existed only inside the app for as long as the app was used.
 * The refused write is held for the same loop that tries a held-back save, at the same waits.
 */
class SafFailedWriteRetryTest : SafInitialSyncTestBase() {

    private lateinit var treeUri: Uri

    /** What `SystemClock.elapsedRealtime()` answers: the holds and their waits are read off it. */
    private var clock = 1_000_000L

    private val journal: File get() = File(filesDir, SafSyncEngine.UPLOADS_IN_FLIGHT_FILE)

    @BeforeEach
    fun setUpRetry() {
        mockkStatic(SystemClock::class)
        every { SystemClock.elapsedRealtime() } answers { clock }
        treeUri = named("tree")
    }

    /** A device folder as [tree] describes it, which answers a read with what a write last left, opened by an engine. */
    private fun open(tree: Map<String, List<Child>?>): SafSyncEngine {
        deviceTree(tree)
        // What a save put there is what the device holds. A fixture that read the old bytes back would make every
        // retry look like another app's edit, and keep a copy of the app's own save.
        every { resolver.openInputStream(any()) } answers {
            val uri = firstArg<Uri>().toString()
            ByteArrayInputStream(
                written[uri]?.toByteArray()
                    ?: tree.values.filterNotNull().flatten().firstOrNull { "doc-uri:${it.id}" == uri }?.contents?.toByteArray()
                    ?: ByteArray(0),
            )
        }
        acceptWrites()
        val engine = SafSyncEngine(context)
        engine.onWriteBackFailed = { lost += it.name }
        runBlocking { engine.initialSync(treeUri, mirror) { _, _ -> } }
        return engine
    }

    private fun acceptWrites() {
        every { resolver.openOutputStream(any(), "wt") } answers {
            ByteArrayOutputStream().also { written[firstArg<Uri>().toString()] = it }
        }
    }

    private fun refuseWrites(failure: () -> Throwable = { IOException("the provider refused the stream") }) {
        every { resolver.openOutputStream(any(), "wt") } answers { throw failure() }
    }

    private fun refuseCreates() {
        every { DocumentsContract.createDocument(any(), any(), any(), any()) } returns null
    }

    private fun acceptCreates() {
        every { DocumentsContract.createDocument(any(), any(), any(), any()) } answers {
            created.add(thirdArg<String>() to arg<String>(3))
            named("doc-uri:doc:${arg<String>(3)}")
        }
    }

    private fun save(engine: SafSyncEngine, name: String, text: String, event: Int = FileObserver.MODIFY) {
        File(mirror, name).writeText(text)
        engine.handleMirrorEvent(event, File(mirror, name), mirror, treeUri)
        engine.runWriteBackLoop { false }
    }

    private fun held(engine: SafSyncEngine, name: String) = engine.heldBack[File(mirror, name).absolutePath]

    private fun sent(uri: String): String? = written[uri]?.toString(Charsets.UTF_8.name())

    private fun retry(engine: SafSyncEngine) = engine.retryHeldBack(WatchSession(mirror))

    @Test
    fun `a save the provider refuses is sent once it works, with no further edit`() {
        val engine = open(mapOf("root" to listOf(Child("notes.md", contents = "DEVICE"))))
        refuseWrites()

        save(engine, "notes.md", "EDIT")

        assertEquals(listOf("notes.md"), lost, "setup: the failed save was not announced")
        assertNull(sent("doc-uri:doc:notes.md"), "setup: the refused save reached the device")
        assertTrue(held(engine, "notes.md") != null, "the failed save was not held for another try")
        assertTrue(journal.isFile, "setup: the journal no longer says the device never got the edit")

        acceptWrites()
        clock += SafSyncEngine.HELD_BACK_RETRY_FIRST_MS
        assertTrue(retry(engine), "a file the provider refused was never tried again")

        assertEquals("EDIT", sent("doc-uri:doc:notes.md"), "the file the person did not save again never reached the device")
        assertEquals(listOf("notes.md"), lost, "the try that worked announced the file again")
        assertFalse(retry(engine), "a hold outlived the write it was waiting for")
        assertFalse(journal.isFile, "the journal still distrusts a document the retry has just written")
    }

    @Test
    fun `a save whose bytes did not reach storage is held, and sent once they can`() {
        val engine = open(mapOf("root" to listOf(Child("notes.md", contents = "DEVICE"))))
        // What a full disk does: the provider took the bytes, the file system refused them, the sync alone
        // says so, and the document is left empty.
        engine.syncDocument = {
            (it as ByteArrayOutputStream).reset()
            throw IOException("the document did not reach storage")
        }

        save(engine, "notes.md", "EDIT")

        assertEquals(listOf("notes.md"), lost, "a save whose bytes were lost was not announced")
        assertEquals(SafSyncEngine.HELD_BACK_RETRY_FIRST_MS, held(engine, "notes.md")?.wait, "a save whose bytes were lost was not held")
        assertTrue(journal.isFile, "the journal no longer says the device never got the edit")
        assertNull(
            engine.deviceSeen[File(mirror, "notes.md").absolutePath]?.sha256,
            "the bytes that were lost are recorded as what the device holds",
        )

        engine.syncDocument = { true }
        clock += SafSyncEngine.HELD_BACK_RETRY_FIRST_MS
        assertTrue(retry(engine), "a save whose bytes were lost was never tried again")

        assertEquals("EDIT", sent("doc-uri:doc:notes.md"), "the save never reached the device")
        assertEquals(listOf("notes.md"), lost, "the try that worked announced the file again")
        assertFalse(journal.isFile, "the journal still distrusts a document the retry has just written")
        assertEquals(
            emptyList<String>(), mirror.list()!!.filter { ".device-" in it },
            "the document this app emptied was kept aside as another app's edit",
        )
    }

    @Test
    fun `a save that keeps failing is tried at doubling waits and told of once`() {
        val engine = open(mapOf("root" to listOf(Child("notes.md", contents = "DEVICE"))))
        refuseWrites()
        save(engine, "notes.md", "EDIT")
        val first = SafSyncEngine.HELD_BACK_RETRY_FIRST_MS

        assertEquals(first, held(engine, "notes.md")?.wait, "the first wait is not the held-back save's first wait")
        clock += first
        assertTrue(retry(engine), "the first try was not made when it fell due")
        assertFalse(retry(engine), "a try that failed again was due at once, which spins the write-back loop")
        assertEquals(first * 2, held(engine, "notes.md")?.wait, "the wait did not double")

        clock += first
        assertFalse(retry(engine), "the doubled wait was not waited")
        clock += first
        assertTrue(retry(engine))
        assertEquals(first * 4, held(engine, "notes.md")?.wait)
        assertEquals(listOf("notes.md"), lost, "a try that failed again told the person again")
    }

    @Test
    fun `a save that cannot go before a rename waits as a failed one does, and lets the others go`() {
        val engine = open(
            mapOf(
                "root" to listOf(Child("src", isDirectory = true), Child("notes.md", contents = "DEVICE")),
                "doc:src" to listOf(Child("main.c", contents = "DEVICE")),
            ),
        )
        refuseWrites()
        save(engine, "src/main.c", "EDIT")
        save(engine, "notes.md", "EDIT")
        acceptWrites()
        // The device has a folder at `src` still whose rename waits for the next open.
        val session = WatchSession(mirror)
        session.leaveStanding(File(mirror, "src").absolutePath, "another folder", renamePending = true)

        clock += SafSyncEngine.HELD_BACK_RETRY_FIRST_MS
        repeat(2) { assertTrue(engine.retryHeldBack(session), "a save that fell due was not tried") }

        assertEquals("EDIT", sent("doc-uri:doc:notes.md"), "the other save never had its turn")
        assertNull(sent("doc-uri:doc:main.c"), "setup: a save went into the folder that is still to be renamed")
        assertFalse(engine.retryHeldBack(session), "a try that could not be made was due at once, which spins the write-back loop")
        assertEquals(SafSyncEngine.HELD_BACK_RETRY_FIRST_MS * 2, held(engine, "src/main.c")?.wait, "the save is held no more")
    }

    @Test
    fun `a new file the provider could not be asked about is made once it can be`() {
        val engine = open(mapOf("root" to emptyList()))
        every { resolver.query(any(), any(), any(), any(), any()) } throws IOException("offline")

        save(engine, "new.md", "NEW", FileObserver.CREATE)

        assertEquals(listOf("new.md"), lost)
        assertTrue(created.isEmpty(), "setup: a document was made while the provider could not be asked")
        assertTrue(held(engine, "new.md") != null, "a create that failed was not held")
        assertNull(held(engine, "new.md")?.docUri, "a create has no document to hold")

        deviceTree(mapOf("root" to emptyList()))
        clock += SafSyncEngine.HELD_BACK_RETRY_FIRST_MS
        assertTrue(retry(engine), "a file the provider could not take was never tried again")

        assertEquals(listOf(SafSyncEngine.CREATED_FILE_MIME_TYPE to "new.md"), created)
        assertEquals("NEW", sent("doc-uri:doc:new.md"))
        assertEquals(listOf("new.md"), lost, "the try that worked announced the file again")
        assertFalse(retry(engine))
    }

    @Test
    fun `a create the provider answers with nothing is made once it takes one`() {
        val engine = open(mapOf("root" to emptyList()))
        refuseCreates()

        save(engine, "new.md", "NEW", FileObserver.CREATE)
        assertTrue(held(engine, "new.md") != null, "a refused create was not held")
        assertEquals(listOf("new.md"), lost)

        acceptCreates()
        clock += SafSyncEngine.HELD_BACK_RETRY_FIRST_MS
        assertTrue(retry(engine))

        assertEquals("NEW", sent("doc-uri:doc:new.md"))
    }

    @Test
    fun `a create that fails again is held again at the doubled wait`() {
        val engine = open(mapOf("root" to emptyList()))
        refuseCreates()
        save(engine, "new.md", "NEW", FileObserver.CREATE)
        val first = SafSyncEngine.HELD_BACK_RETRY_FIRST_MS

        clock += first
        assertTrue(retry(engine))

        assertEquals(first * 2, held(engine, "new.md")?.wait, "a create that failed again was not held at the doubled wait")
        assertFalse(retry(engine), "a create that failed again was due at once")
        assertEquals(listOf("new.md"), lost)
    }

    /** Another folder's write holds the provider, or another write of this folder the mirror, for longer than is waited. */
    @ParameterizedTest
    @CsvSource("notes.md, true", "notes.md, false", "new.md, true", "new.md, false")
    fun `a file another write stood in the way of is sent once that has ended`(name: String, ofThisFolder: Boolean) {
        val engine = open(mapOf("root" to listOf(Child("notes.md", contents = "DEVICE"))))
        acceptCreates()
        engine.outboundTurnWaitMs = 50
        engine.providerClaimWaitMs = 50

        val release = whileAnotherWrites(engine, ofThisFolder)
        save(engine, name, "TEXT", if (name == "new.md") FileObserver.CREATE else FileObserver.MODIFY)
        assertNull(sent("doc-uri:doc:$name"), "setup: the file did not wait")
        assertEquals(listOf(name), lost)
        release()

        clock += SafSyncEngine.HELD_BACK_RETRY_FIRST_MS
        assertTrue(retry(engine), "the file was never tried again")

        assertEquals("TEXT", sent("doc-uri:doc:$name"))
        assertEquals(listOf(name), lost, "the try that worked announced the file again")
        assertFalse(retry(engine), "a hold outlived the write it was waiting for")
    }

    /** A write under way on a thread of its own until the answer is called. */
    private fun whileAnotherWrites(engine: SafSyncEngine, ofThisFolder: Boolean): () -> Unit {
        if (!ofThisFolder) {
            val claim = checkNotNull(SafSyncEngine.claimProviderMutation(treeUri)) { "setup: the provider was not free" }
            return { SafSyncEngine.releaseProviderMutation(claim) }
        }
        val writing = CountDownLatch(1)
        val ends = CountDownLatch(1)
        val other = thread {
            engine.withCurrent(engine.outboundAccess(mirror)) {
                writing.countDown()
                ends.await(20, TimeUnit.SECONDS)
            }
        }
        assertTrue(writing.await(5, TimeUnit.SECONDS), "setup: the other write never began")
        return {
            ends.countDown()
            other.join()
        }
    }

    @Test
    fun `a file deleted before the provider recovers is dropped, not tried`() {
        val engine = open(mapOf("root" to listOf(Child("notes.md", contents = "DEVICE"))))
        refuseWrites()
        save(engine, "notes.md", "EDIT")
        assertTrue(File(mirror, "notes.md").delete())

        acceptWrites()
        clock += SafSyncEngine.HELD_BACK_RETRY_FIRST_MS

        assertFalse(retry(engine), "a hold for a file that is gone was tried")
        assertNull(held(engine, "notes.md"), "a hold for a file that is gone stayed, and would spin the loop")
    }

    @Test
    fun `a revoked grant is announced and not held, since nothing improves until the folder is granted again`() {
        val engine = open(mapOf("root" to listOf(Child("notes.md", contents = "DEVICE"))))
        refuseWrites { SecurityException("permission revoked") }

        save(engine, "notes.md", "EDIT")

        assertEquals(listOf("notes.md"), lost, "a revoked grant was not announced")
        assertNull(held(engine, "notes.md"), "a revoked grant was held and tried again every few minutes for nothing")
    }

    @Test
    fun `a file that reached the device is told of again if it later fails again`() {
        val engine = open(mapOf("root" to listOf(Child("notes.md", contents = "DEVICE"))))
        refuseWrites()
        save(engine, "notes.md", "FIRST")
        acceptWrites()
        clock += SafSyncEngine.HELD_BACK_RETRY_FIRST_MS
        assertTrue(retry(engine))
        assertEquals("FIRST", sent("doc-uri:doc:notes.md"), "setup: the retry did not land")

        refuseWrites()
        save(engine, "notes.md", "SECOND")

        assertEquals(
            listOf("notes.md", "notes.md"), lost,
            "a file whose notice was spent by an earlier failure, and that has reached the device since, " +
                "failed again and was not told of",
        )
    }

    @Test
    fun `a refused save is held with the document it was going to, a refused create with the tree`() {
        val engine = open(mapOf("root" to listOf(Child("notes.md", contents = "DEVICE"))))
        refuseWrites()
        save(engine, "notes.md", "EDIT")
        refuseCreates()
        save(engine, "new.md", "NEW", FileObserver.CREATE)

        assertTrue(held(engine, "notes.md")?.docUri != null)
        assertNull(held(engine, "notes.md")?.tree)
        assertNull(held(engine, "new.md")?.docUri)
        assertEquals(treeUri, held(engine, "new.md")?.tree)
    }

    @Test
    fun `the fixture answers a read with what a write left`() {
        val engine = open(mapOf("root" to listOf(Child("notes.md", contents = "DEVICE"))))

        save(engine, "notes.md", "EDIT")

        assertEquals("EDIT", sent("doc-uri:doc:notes.md"))
        assertTrue(engine.heldBack.isEmpty())
        assertEquals(emptyList<String>(), lost)
    }

    @Test
    fun `a save that cannot fit leaves the device document as it was and is held back`() {
        val engine = open(mapOf("root" to listOf(Child("notes.md", contents = "DEVICE"))))
        engine.documentRoom = { DocumentMeasure(10, occupied = 4096, free = 0) }
        var wtOpened = false
        every { resolver.openOutputStream(any(), "wt") } answers {
            wtOpened = true
            ByteArrayOutputStream().also { written[firstArg<Uri>().toString()] = it }
        }

        save(engine, "notes.md", "X".repeat(100_000))

        assertFalse(wtOpened, "a save that cannot fit opened the document with wt and truncated it")
        assertNull(sent("doc-uri:doc:notes.md"), "a save that cannot fit wrote to the device document")
        assertEquals(listOf("notes.md"), lost, "a save that cannot fit was not announced")
        assertTrue(held(engine, "notes.md") != null, "a save that cannot fit was not held back")
        assertTrue(journal.isFile, "the journal no longer says the device never got the edit")
    }

    @Test
    fun `a document whose room cannot be measured is written as before`() {
        val engine = open(mapOf("root" to listOf(Child("notes.md", contents = "DEVICE"))))
        engine.documentRoom = { null }

        save(engine, "notes.md", "UPDATED CONTENT")

        assertEquals("UPDATED CONTENT", sent("doc-uri:doc:notes.md"))
        assertTrue(engine.heldBack.isEmpty())
        assertEquals(emptyList<String>(), lost)
    }
}
