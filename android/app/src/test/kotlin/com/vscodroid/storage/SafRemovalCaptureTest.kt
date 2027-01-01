package com.vscodroid.storage

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.io.FileOutputStream

/**
 * A copy of a document the device deleted is renamed out of the way before its bytes are proved and removed.
 * A process that dies in between leaves it under that name, and the name decides what the next open does with
 * it: under an ordinary one it is a file only this app has, and it was created on the device again.
 */
class SafRemovalCaptureTest : SafInitialSyncTestBase() {

    @Test
    fun `the name of a copy taken for deletion is a machine-temporary one`() {
        val name = SafSyncEngine.removalCaptureName()

        assertFalse(SafSyncEngine.shouldWriteBack("dir/$name", isDirectory = false), "a change to it would be written back")
        assertTrue(name.endsWith(SafSyncEngine.PARTIAL_SUFFIX))
    }

    @Test
    fun `an upload plan leaves it out and keeps the files around it`() {
        File(mirror, "dir").mkdirs()
        File(mirror, "dir/kept.txt").writeText("work")
        File(mirror, "dir/${SafSyncEngine.removalCaptureName()}").writeText("bytes of a deleted document")

        val plan = SafSyncEngine.uploadPlan(mirror, limit = 10)

        assertEquals(setOf("dir", "dir/kept.txt"), plan.entries.map { it.relativeTo(mirror).path }.toSet())
    }

    @Test
    fun `each copy gets a name of its own`() {
        assertNotEquals(SafSyncEngine.removalCaptureName(), SafSyncEngine.removalCaptureName())
    }

    /**
     * What the mirror holds, besides keep.txt, each time a copy holding [contents] has been read through while
     * [name] is not at its place: the moments the copy is away from its name.
     */
    private fun heldWhileAway(name: String, contents: String): List<String> {
        val seen = mutableListOf<String>()
        afterReading(contents) {
            if (!mirrorFile(name).isFile) seen += mirror.list().orEmpty().filter { it != "keep.txt" && it != name }
        }
        return seen
    }

    private fun assertNeverSent(held: List<String>) {
        assertTrue(held.isNotEmpty(), "the copy was proved where it stood and removed after")
        for (name in held) {
            assertTrue(SafSyncEngine.isRemovalCaptureName(name), "the copy was held under $name, which is no removal's name")
            assertFalse(SafSyncEngine.shouldWriteBack(name, isDirectory = false), "the copy was held under $name, which an open sends")
        }
    }

    @Test
    fun `a deletion holds the copy under that name while it proves the bytes`() {
        deviceTree(mapOf("root" to listOf(Child("keep.txt", contents = "k"), Child("notes.txt", contents = "first draft"))))
        sync()
        deviceTree(mapOf("root" to listOf(Child("keep.txt", contents = "k"))))
        val held = heldWhileAway("notes.txt", "first draft")

        sync()

        assertNeverSent(held)
        assertEquals(listOf("keep.txt"), mirror.list()?.sorted(), "the copy of the deleted document was not removed")
        assertEquals(emptyList<Pair<String, String>>(), created)
    }

    /**
     * A program has the file open and has written nothing into it yet, so its bytes are the recorded ones. The copy
     * went with the document, and what the program wrote after went into a file nobody could find any more.
     */
    @Test
    fun `a copy a program has open to write into is kept when the device deletes its document`() {
        deviceTree(mapOf("root" to listOf(Child("keep.txt", contents = "k"), Child("notes.txt", contents = "first draft"))))
        sync()
        deviceTree(mapOf("root" to listOf(Child("keep.txt", contents = "k"))))

        val announced = mutableListOf<String>()
        FileOutputStream(mirrorFile("notes.txt"), true).use { writer ->
            runBlocking {
                val engine = SafSyncEngine(context)
                engine.onLocalCopiesPreserved = { copies -> announced += copies.map { it.name } }
                engine.openForWriting = { true }
                engine.initialSync(named("tree"), mirror) { _, _ -> }
            }
            writer.write(", and a line added later".toByteArray())
        }

        val kept = mirror.list()!!.single { it != "keep.txt" }
        assertTrue(kept.startsWith("notes.txt" + SafSyncEngine.LOCAL_COPY_SUFFIX), "the copy was kept as $kept")
        assertEquals("first draft, and a line added later", mirrorFile(kept).readText())
        assertEquals(listOf(kept), announced, "nothing said where the copy was kept")
        sync()
        assertEquals(listOf(kept), created.map { it.second }, "the copy did not go to the device folder at the next open")
    }

    /** Whether a program has it open is asked before it is read, so one that writes and closes between is read. */
    @Test
    fun `a save made into a removal's copy as it is looked at is kept`() {
        deviceTree(mapOf("root" to listOf(Child("keep.txt", contents = "k"), Child("notes.txt", contents = "first draft"))))
        sync()
        deviceTree(mapOf("root" to listOf(Child("keep.txt", contents = "k"))))

        runBlocking {
            val engine = SafSyncEngine(context)
            engine.openForWriting = {
                File(it.directory, it.name).writeText("saved as it was looked at")
                false
            }
            engine.initialSync(named("tree"), mirror) { _, _ -> }
        }

        val kept = mirror.list()!!.single { it != "keep.txt" }
        assertTrue(kept.startsWith("notes.txt" + SafSyncEngine.LOCAL_COPY_SUFFIX), "the copy was kept as $kept")
        assertEquals("saved as it was looked at", mirrorFile(kept).readText())
    }

    @Test
    fun `a file the device replaced with a folder is held under that name while its bytes are proved`() {
        deviceTree(mapOf("root" to listOf(Child("keep.txt", contents = "k"), Child("foo", contents = "first draft"))))
        sync()
        deviceTree(
            mapOf(
                "root" to listOf(Child("keep.txt", contents = "k"), Child("foo", isDirectory = true)),
                "doc:foo" to emptyList(),
            ),
        )
        val held = heldWhileAway("foo", "first draft")

        sync()

        assertNeverSent(held)
        assertTrue(mirrorFile("foo").isDirectory, "the device folder never took its name")
        assertEquals(listOf("foo", "keep.txt"), mirror.list()?.sorted(), "the copy the folder replaced was not removed")
        assertEquals(emptyList<Pair<String, String>>(), created)
    }
}
