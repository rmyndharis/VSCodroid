package com.vscodroid

import android.net.Uri
import com.vscodroid.storage.SafStorageManager
import com.vscodroid.util.Logger
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * What the notice after a device folder that failed to open may say of the folder on screen.
 *
 * `restoreWatcherAfterFailure` puts the previous folder's watcher back and answers whether write-back is running
 * for the folder the person is looking at, and the answer picks the sentence: "the folder already open is
 * unaffected", or "changes will not sync to this folder until you open it again". It used to answer yes for any
 * watcher it put back. An adoption is the case that is not so: the workbench loads a copy by itself (Open Recent),
 * so the page is already on it when its sync fails, the watcher that goes back is on the folder the page left,
 * and the folder on screen has none until another page load adopts it. Its saves stayed inside the app under a
 * notice that said nothing was the matter.
 *
 * Driven on the real function with a relaxed Activity, the way [NavigationLifetimeTest] drives the others, and
 * with real path strings, since what is compared is where the page is.
 */
class RestoreWatcherCoverageTest {

    @TempDir
    lateinit var filesDir: File

    private lateinit var activity: MainActivity
    private lateinit var storage: SafStorageManager

    private val mirrors get() = "$filesDir/saf-mirrors"
    private val watched get() = File("$mirrors/aaaaaaaaaaaa")
    private val watchedUri = uri("content://tree/watched")
    private val otherUri = uri("content://tree/other")

    private fun uri(text: String): Uri = mockk<Uri>(relaxed = true).also { every { it.toString() } returns text }

    @BeforeEach
    fun setUp() {
        mockkObject(Logger)
        every { Logger.i(any(), any()) } just Runs
        every { Logger.w(any(), any()) } just Runs
        activity = mockk(relaxed = true)
        storage = mockk(relaxed = true)
        every { activity.filesDir } returns filesDir
        every { activity.safManager } returns storage
        MainActivity::class.java.getDeclaredField("tag").apply { isAccessible = true }.set(activity, "MainActivity")
    }

    @AfterEach
    fun tearDown() = io.mockk.unmockkAll()

    /** The failure of [failed] with [watched] as the folder that was being watched, and the page on [page]. */
    private fun restoreWithPageOn(
        page: String?,
        failed: Uri = otherUri,
        mirrorUntouched: Boolean = false,
    ): Boolean {
        activity.openWorkspaceFolder = page
        return runBlocking { activity.restoreWatcherAfterFailure(watched to watchedUri, failed, mirrorUntouched) }
    }

    @Test
    fun `a page on the folder whose watcher goes back is covered`() {
        assertTrue(restoreWithPageOn("$mirrors/aaaaaaaaaaaa"))
        assertTrue(restoreWithPageOn("$mirrors/aaaaaaaaaaaa/src/main"), "a folder inside the copy is the copy")
        verify(exactly = 2) { storage.startFileWatcher(watched, watchedUri) }
        assertEquals(watched to watchedUri, activity.watchedSafFolder)
    }

    /** The adoption that failed: the page is on the other copy, and nothing watches it. The watcher still goes back. */
    @Test
    fun `a page on another device folder is not covered, and the watcher still goes back`() {
        assertFalse(restoreWithPageOn("$mirrors/bbbbbbbbbbbb"))
        assertFalse(restoreWithPageOn("$mirrors/bbbbbbbbbbbb/docs"))

        verify(exactly = 2) { storage.startFileWatcher(watched, watchedUri) }
        assertEquals(watched to watchedUri, activity.watchedSafFolder, "the previous folder's changes are still sent")
    }

    /** The workbench shows a copy under its own name where it can, and both spellings are the copy. */
    @Test
    fun `a copy opened by name is the copy it names`() {
        assertTrue(restoreWithPageOn("$mirrors/by-name/aaaaaaaaaaaa/Documents"), "the watched copy, by name")
        assertFalse(restoreWithPageOn("$mirrors/by-name/bbbbbbbbbbbb/Documents"), "another copy, by name")
    }

    /** Copy names are hash prefixes, so one that begins like the watched one is still another copy. */
    @Test
    fun `a copy whose name starts like the watched one is another copy`() {
        assertFalse(restoreWithPageOn("$mirrors/aaaaaaaaaaab"))
    }

    /** No device folder on screen means none that lacks a watcher: the answer is the one it always was. */
    @Test
    fun `a page that shows no device folder is left as it was`() {
        assertTrue(restoreWithPageOn(null), "no folder open")
        assertTrue(restoreWithPageOn("$filesDir/projects/app"), "an ordinary project folder")
    }

    /** A folder refused as busy was not touched, so its own watcher goes back, and the page on it is covered. */
    @Test
    fun `a refused reopen of the folder on screen is covered`() {
        assertTrue(restoreWithPageOn("$mirrors/aaaaaaaaaaaa", failed = watchedUri, mirrorUntouched = true))
        verify(exactly = 1) { storage.startFileWatcher(watched, watchedUri) }
    }

    /** What did not change: a part-written folder's watcher stays off, and nothing is said to be running. */
    @Test
    fun `a reopen that failed part way leaves no watcher and says so`() {
        assertFalse(restoreWithPageOn("$mirrors/aaaaaaaaaaaa", failed = watchedUri))

        verify(exactly = 0) { storage.startFileWatcher(any(), any()) }
        verify(exactly = 1) { storage.dropStoppedFolderRecording() }
    }

    @Test
    fun `with no folder watched before there is nothing running`() {
        activity.openWorkspaceFolder = "$mirrors/aaaaaaaaaaaa"

        assertFalse(runBlocking { activity.restoreWatcherAfterFailure(null, otherUri) })
        verify(exactly = 0) { storage.startFileWatcher(any(), any()) }
    }

    @Test
    fun `only a different device folder copy on screen is uncovered`() {
        assertTrue(writeBackCoversPage("aaaaaaaaaaaa", null))
        assertTrue(writeBackCoversPage("aaaaaaaaaaaa", "aaaaaaaaaaaa"))
        assertFalse(writeBackCoversPage("aaaaaaaaaaaa", "bbbbbbbbbbbb"))
    }
}
