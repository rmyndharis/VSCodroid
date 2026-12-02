package com.vscodroid

import android.net.Uri
import com.vscodroid.storage.SafFolderInfo
import com.vscodroid.storage.SafStorageManager
import io.mockk.mockk
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * A device folder that is only a member of a workspace gets watched.
 *
 * A page adopts its folder through its URL, and only when its own path is inside a copy. A workspace file held
 * somewhere else that lists a copy among its folders had no adoption at all, and the notice for a workspace that
 * spans copies needs two of them: with one copy listed the folder was never watched, every save in it stayed inside
 * the app, and nothing said so. The page publishes the workspace's roots (patch 0038), and that is the one place the
 * copy is named.
 */
class WorkspaceCopyAdoptionTest {

    private val root = "/data/user/0/com.vscodroid/files/saf-mirrors"
    private val first = "0123456789ab"
    private val second = "ba9876543210"

    @Test
    fun `a workspace file outside every copy cannot adopt its copy through the URL`() {
        val folder = SafFolderInfo(mockk<Uri>(relaxed = true), "Docs", 0L, "$root/$first")

        // The page's own path is the workspace file, which is in no copy, so nothing is adopted from it.
        assertNull(SafStorageManager.folderForOpenedPath(listOf(folder), "/data/user/0/com.vscodroid/files/projects/app.code-workspace"))
        // The root the page publishes for the listed folder does name the copy.
        assertEquals(
            listOf(first to "$root/by-name/$first/Docs"),
            workspaceMemberCopies(listOf("/data/user/0/com.vscodroid/files/projects/api", "$root/by-name/$first/Docs"), root),
        )
    }

    @Test
    fun `a workspace outside every copy adopts the first copy it lists`() {
        val members = listOf(first to "$root/$first/src", second to "$root/$second")

        assertEquals("$root/$first/src", workspaceCopyToAdopt(null, members, watchedMirror = null, syncingMirror = null))
    }

    @Test
    fun `a page inside a copy leaves the adoption to its URL`() {
        val members = listOf(first to "$root/$first", second to "$root/$second")

        assertNull(
            workspaceCopyToAdopt(pageMirror = first, members, watchedMirror = null, syncingMirror = null),
            "a listed copy would take the watcher from the folder the page is in",
        )
    }

    @Test
    fun `a listed copy that is watched or being synced is not adopted again`() {
        val members = listOf(first to "$root/$first", second to "$root/$second")

        assertNull(workspaceCopyToAdopt(null, members, watchedMirror = second, syncingMirror = null))
        assertNull(workspaceCopyToAdopt(null, members, watchedMirror = null, syncingMirror = first))
    }

    @Test
    fun `a workspace that lists no copy adopts nothing`() {
        assertNull(workspaceCopyToAdopt(null, emptyList(), watchedMirror = null, syncingMirror = null))
    }

    @Test
    fun `the copies a workspace lists are named in the order listed, each once per root`() {
        val roots = listOf(
            "/data/user/0/com.vscodroid/files/projects/api",
            "$root/by-name/$second/App/sub",
            "$root/$first",
            "/data/data/com.vscodroid/files/saf-mirrors/$first/more",
        )

        assertEquals(
            listOf(second to roots[1], first to roots[2], first to roots[3]),
            workspaceMemberCopies(roots, root),
        )
    }

    @Test
    fun `the roots a page publishes are what starts the adoption`() {
        val source = SourceScan.withoutComments(SourceScan.read("src/main/kotlin/com/vscodroid/MainActivity.kt"))
        val bridge = SourceScan.body(source, "private fun initBridge(")

        assertTrue("workspaceMemberCopies(" in bridge, "the listed copies are not read from the published roots")
        assertTrue("workspaceCopyToAdopt(" in bridge, "nothing decides which listed copy to watch")
        assertTrue("adoptWorkbenchFolder(copy, pagePath = page)" in bridge, "a listed copy is not adopted for the page")
    }
}
