package com.vscodroid

import android.content.Context
import android.net.Uri
import com.vscodroid.bridge.AndroidBridge
import com.vscodroid.bridge.ClipboardBridge
import com.vscodroid.bridge.SecurityManager
import com.vscodroid.storage.SafFolderInfo
import com.vscodroid.webview.ExactFile
import com.vscodroid.webview.ExactFolder
import com.vscodroid.webview.ProjectsConfigFiles
import com.vscodroid.webview.UncheckedFolder
import io.mockk.every
import io.mockk.mockk
import io.mockk.unmockkAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * Manage Trusted Folders, from the bundled extension's command to the record: the bridge method, the
 * relay branch, the screen's wiring and the dialog, and the name each row gives a folder. The dialog
 * belongs to an Activity no JVM test here can build, so its wiring is read out of the source; what
 * forgetting does to the record is `WorkspaceTrustForgetTest`, and the extension's command and the
 * relay are run by `scripts/test-bridge-relay.js`.
 */
class TrustedFoldersWiringTest {

    private val screen = SourceScan.readAll(SourceScan.MAIN_ACTIVITY_FILES)

    private fun code(declaration: String) = SourceScan.withoutComments(SourceScan.body(screen, declaration))

    private fun squash(text: String) = text.replace(Regex("""\s+"""), " ")

    @AfterEach
    fun tearDown() = unmockkAll()

    @Test
    fun `the bridge opens the list for the session token and for nothing else`() {
        val security = mockk<SecurityManager>()
        every { security.validateToken(any()) } answers { firstArg<String>() == "session" }
        var opened = 0
        val bridge = AndroidBridge(
            mockk<Context>(), security, mockk<ClipboardBridge>(), { false }, {},
            onManageTrustedFolders = { opened++ },
        )

        bridge.manageTrustedFolders("stale")
        assertEquals(0, opened, "a caller without the session token opened the list")
        bridge.manageTrustedFolders("session")
        assertEquals(1, opened)
    }

    @Test
    fun `the relay forwards the command with the session token`() {
        val relay = squash(SourceScan.scriptBody(screen, "internal fun MainActivity.injectBridgeRelay("))
        assertTrue(
            "} else if (d.cmd === 'manageTrustedFolders') { AndroidBridge.manageTrustedFolders(token); " +
                "ch.postMessage({id: d.id, ok: true});" in relay,
        ) {
            "the relay has no branch for manageTrustedFolders, so the command answers that VSCodroid does not know it"
        }
    }

    @Test
    fun `the screen shows the list on the main thread`() {
        val wiring = squash(code("private fun initBridge("))
        assertTrue("onManageTrustedFolders = { runOnUiThread { showTrustedFoldersDialog() } }," in wiring) {
            "the bridge is not wired to the dialog, or the dialog is built on the bridge's thread: $wiring"
        }
    }

    @Test
    fun `the dialog is not shown on a screen that is gone, is tracked, and forgets only what is checked`() {
        val show = code("internal fun MainActivity.showTrustedFoldersDialog(")
        assertTrue(show.trimStart('{').trimStart().startsWith("if (isFinishing || isDestroyed) return")) {
            "showTrustedFoldersDialog does not start by checking that its screen is still there:\n$show"
        }
        val flat = squash(show)
        val rows = flat.indexOf("withContext(Dispatchers.IO) {")
        val guard = flat.indexOf("if (isFinishing || isDestroyed) return@launch")
        val dialog = flat.indexOf("AlertDialog.Builder(")
        assertTrue(rows in 0 until guard && guard < dialog) {
            "the rows are not made off the main thread, or the dialog is built without asking again whether " +
                "the screen outlived that work: $flat"
        }
        assertEquals(2, Regex("""showWithReachableButtons\(""").findAll(show).count()) {
            "the list and the empty answer are not both shown through the screen's tracked dialogs: $flat"
        }
        assertTrue(!show.contains(".show()")) { "a dialog is shown untracked: $flat" }
        assertTrue(
            ".setPositiveButton(R.string.trusted_folders_forget) { _, _ -> " +
                "workspaceTrust.forget(rows.filterIndexed { i, _ -> checked[i] }.map { it.first }) }" in flat,
        ) {
            "Forget does not take back exactly the checked folders: $flat"
        }
        assertTrue("dialog.getButton(DialogInterface.BUTTON_POSITIVE).isEnabled = false" in flat) {
            "Forget is offered before anything is checked: $flat"
        }
        assertTrue(Regex("""R\.id\.customPanel\)\?\.layoutParams as\? LinearLayoutCompat\.LayoutParams\) \?\.weight = 0f""").containsMatchIn(flat)) {
            "the note under the list keeps the weight showWithReachableButtons gives it, so a long list " +
                "can squeeze it to nothing: $flat"
        }
    }

    @Test
    fun `every key of the record is a row, the projects directory's files and a folder's unchecked answer included`() {
        val flat = squash(code("internal fun MainActivity.showTrustedFoldersDialog("))
        assertTrue(
            "val filesTitle = getString(R.string.trusted_folders_files)" in flat &&
                "trustedKeyLabel(it, deviceFolders, filesTitle) { name -> getString(R.string.trusted_folders_unchecked, name) }" in flat,
        ) {
            "a key that names no folder gets the row of a folder, with a path that leads nowhere: $flat"
        }
    }

    @Test
    fun `the row for the projects directory's files lists them, and one for an unchecked folder names the folder and its path`(
        @TempDir directory: File,
    ) {
        File(directory, ".eslintrc.json").writeText("{}")
        File(directory, "tailwind.config.js").writeText("module.exports = {}")
        val filesKey = ProjectsConfigFiles.keyFor(directory, ProjectsConfigFiles.presentIn(directory))
        val files = "/data/user/0/com.vscodroid/files"
        val named = "$files/saf-mirrors/0123456789ab"
        val title = "~/projects (configuration files)"
        val unchecked = { name: String -> "$name (links not fully checked)" }
        val folders = listOf(SafFolderInfo(mockk(), "Work", 0L, named))

        assertEquals("$title\n.eslintrc.json, tailwind.config.js", trustedKeyLabel(filesKey, emptyList(), title, unchecked))
        assertEquals(
            "app (links not fully checked)\n$files/projects/app",
            trustedKeyLabel(UncheckedFolder.keyFor("$files/projects/app"), emptyList(), title, unchecked),
        )
        assertEquals(
            "Work (links not fully checked)\n$named",
            trustedKeyLabel(UncheckedFolder.keyFor(named), folders, title, unchecked),
            "a device folder's copy keeps its own name in the row",
        )
        assertEquals(
            "app\n$files/projects/app",
            trustedKeyLabel("$files/projects/app", emptyList(), title, unchecked),
            "a key that is a folder is a folder's row, as it was",
        )
        assertEquals(
            "app\n$files/projects/app",
            trustedKeyLabel(ExactFolder.keyFor("$files/projects/app"), emptyList(), title, unchecked),
            "the place a link was trusted to lead to is listed as that place",
        )
        val above = File(directory, ".eslintrc.json")
        assertEquals(
            trustedFolderLabel(above.path, emptyList()),
            trustedKeyLabel(ExactFile.keyFor(above), emptyList(), title, unchecked),
            "a file trusted for what is in it is listed by its name and path",
        )
    }

    /**
     * Paths spelled as a device spells them and present on no test machine, so they resolve to
     * themselves and stay under the length a row shows whole; a temporary directory can be longer.
     */
    @Test
    fun `a row names the folder as its question did, with the path under it`() {
        val files = "/data/user/0/com.vscodroid/files"
        val named = "$files/saf-mirrors/0123456789ab"
        val unnamed = "$files/saf-mirrors/abcdef012345"
        val tree = mockk<Uri> { every { lastPathSegment } returns "primary:Documents/Notes" }
        val folders = listOf(
            SafFolderInfo(mockk(), "Work", 0L, named),
            SafFolderInfo(tree, "primary:Documents/Notes", 0L, unnamed, named = false),
        )

        assertEquals("app\n$files/projects/app", trustedFolderLabel("$files/projects/app", folders))
        assertEquals("Work\n$named", trustedFolderLabel(named, folders))
        assertEquals("Notes\n$unnamed", trustedFolderLabel(unnamed, folders))
        assertEquals(
            "fedcba987654\n$files/saf-mirrors/fedcba987654",
            trustedFolderLabel("$files/saf-mirrors/fedcba987654", folders),
            "a copy whose grant is gone has no other name than its directory's",
        )
        assertEquals("src\n$named/src", trustedFolderLabel("$named/src", folders))
        assertEquals(
            "evilname\n/tmp/evilname", trustedFolderLabel("/tmp/evil‮name", emptyList()),
            "a folder name can turn the row's text around",
        )
        assertEquals(
            "line break\n/tmp/line break", trustedFolderLabel("/tmp/line\nbreak", emptyList()),
            "a line break in a folder name adds a line to the row",
        )
    }
}
