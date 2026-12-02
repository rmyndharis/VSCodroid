package com.vscodroid.storage

import android.content.res.Resources
import com.vscodroid.R
import com.vscodroid.openLeftOutNotice
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * That what an open left out of the editor reaches the person, and in what words.
 *
 * Two halves, like [WriteBackNoticeWiringTest]'s: the engine's seam defaults to a no-op because the engine has no
 * screen, so an unwired seam is indistinguishable from the silence the notice ends; and the text, which is one line
 * for each thing that applies, built from the base strings as the platform builds them.
 */
class OpenLeftOutNoticeTest {

    private val activity = File("../../android/app/src/main/kotlin/com/vscodroid/MainActivity.kt")

    /**
     * Read from the source rather than driven through the Activity, which needs a device. Anchored at the start of a
     * line for the reason [WriteBackNoticeWiringTest] gives: a commented-out call must not satisfy it.
     */
    @Test
    fun `MainActivity asks to be told what an open left out`() {
        assertTrue(activity.isFile, "MainActivity.kt is not where this test expects it")
        val source = activity.readText()

        assertTrue(
            Regex("""(?m)^\s*safManager\.onOpenLeftOut\s*\{""").containsMatchIn(source),
            "nothing wires the notice for what an open left out, so a folder that opened without part of it says nothing",
        )
        assertTrue(
            Regex("""(?m)^\s*[^/\n]*openLeftOutNotice\(""").containsMatchIn(source),
            "the notice is not built by the helper that names the three lines",
        )
    }

    /** The manager's forward is unthrottled: once per open, and the engine has decided which counts are news. */
    @Test
    fun `the manager passes every notice of an open on`() {
        val manager = SafStorageManager(mockk<android.content.Context>(relaxed = true))
        val engine = SafStorageManager::class.java.getDeclaredField("syncEngine")
            .apply { isAccessible = true }
            .get(manager) as SafSyncEngine
        val told = mutableListOf<List<Any>>()
        manager.onOpenLeftOut { folder, unread, large, names -> told += listOf(folder.name, unread, large, names) }

        engine.onOpenLeftOut(File("Docs"), 2, 0, 1)
        engine.onOpenLeftOut(File("Docs"), 1, 3, 0)

        assertEquals(listOf(listOf("Docs", 2, 0, 1), listOf("Docs", 1, 3, 0)), told)
    }

    /** The base strings, read from the file AAPT2 compiles, so a sentence is formatted as it ships. */
    private val strings by lazy {
        DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(File("src/main/res/values/strings.xml"))
    }

    private fun template(name: String, quantity: String): String {
        val plurals = strings.getElementsByTagName("plurals")
        val node = (0 until plurals.length).map { plurals.item(it) as Element }.single { it.getAttribute("name") == name }
        val items = node.getElementsByTagName("item")
        return (0 until items.length).map { items.item(it) as Element }
            .single { it.getAttribute("quantity") == quantity }.textContent
    }

    /** Resources that format the three plurals from the base strings, as the platform does in English. */
    private fun englishResources(): Resources = mockk {
        for ((id, name) in listOf(
            R.plurals.saf_open_folders_unread to "saf_open_folders_unread",
            R.plurals.saf_open_files_too_large to "saf_open_files_too_large",
            R.plurals.saf_open_names_unusable to "saf_open_names_unusable",
        )) {
            every { getQuantityString(id, any(), *anyVararg()) } answers {
                template(name, if (secondArg<Int>() == 1) "one" else "other").format(*(args.last() as Array<*>))
            }
        }
    }

    @Test
    fun `each thing that was left out is a line of its own, in the order of what the person can do about it`() {
        val resources = englishResources()

        val lines = openLeftOutNotice(resources, "Docs", 2, 3, 1).lines()

        assertEquals(3, lines.size, lines.toString())
        assertTrue(lines[0].startsWith("Docs: ") && "2 folders" in lines[0], lines[0])
        assertTrue(lines[1].startsWith("Docs: ") && "3 files over 50 MiB" in lines[1], lines[1])
        assertTrue(lines[2].startsWith("Docs: ") && "1 items" !in lines[2] && "an item" in lines[2], lines[2])
        verify { resources.getQuantityString(R.plurals.saf_open_folders_unread, 2, 2, "Docs") }
        verify { resources.getQuantityString(R.plurals.saf_open_files_too_large, 3, 3, "Docs") }
        verify { resources.getQuantityString(R.plurals.saf_open_names_unusable, 1, 1, "Docs") }
    }

    @Test
    fun `a thing that was not left out has no line`() {
        val resources = englishResources()

        val message = openLeftOutNotice(resources, "Docs", 0, 2, 0)

        assertEquals(1, message.lines().size, message)
        assertTrue("2 files over 50 MiB" in message, message)
        verify(exactly = 0) { resources.getQuantityString(R.plurals.saf_open_folders_unread, any(), *anyVararg()) }
        verify(exactly = 0) { resources.getQuantityString(R.plurals.saf_open_names_unusable, any(), *anyVararg()) }
    }

    /** True of a folder below the one opened and of the folder itself, which is why the sentence names neither. */
    @Test
    fun `a single folder that could not be read says what to do`() {
        val message = openLeftOutNotice(englishResources(), "Docs", 1, 0, 0)

        assertTrue(message.startsWith("Docs: a folder could not be read"), message)
        assertTrue("Open the folder again" in message, message)
    }
}
