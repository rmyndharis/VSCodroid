package com.vscodroid.webview

import android.content.Context
import com.vscodroid.setup.ToolchainDerivedFiles
import io.mockk.every
import io.mockk.mockk
import io.mockk.unmockkAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files
import java.nio.file.Path

/**
 * What a webview may read before the page has published its workspace.
 *
 * Patch 0038 publishes the members of the workspace when it starts and when its folders change, and
 * only logs when that fails, the token it needs being late for up to five seconds. A page also has no
 * published set from every main-frame navigation until the new document has made one. Until then the
 * fallback used to be the whole projects folder and every device-folder copy, so a webview of any
 * workspace could read every other project and every other copy. It is the fixed roots and the folder
 * the URL names, and nothing wider.
 *
 * Run on the real rules, on a real tree, with the set composed as the interceptor composes it.
 */
class FallbackResourceRootsTest {

    @TempDir
    lateinit var filesDir: File

    private val dataDir get() = filesDir.parentFile

    @AfterEach
    fun tearDown() = unmockkAll()

    private fun context(): Context {
        val context = mockk<Context>(relaxed = true)
        every { context.filesDir } returns filesDir
        every { context.dataDir } returns dataDir
        every { context.noBackupFilesDir } returns File(dataDir, "no_backup")
        every { context.cacheDir } returns File(dataDir, "cache")
        every { context.getExternalFilesDir(null) } returns null
        return context
    }

    private fun file(path: String) = File(filesDir, path).apply { parentFile.mkdirs(); writeText("x") }

    private val app get() = File(filesDir, "projects/app").canonicalPath
    private val other get() = File(filesDir, "projects/other").canonicalPath
    private val copy get() = File(filesDir, "saf-mirrors/a1b2c3d4e5f6").canonicalPath

    /** The roots in force for one request: the rules as the app resolves them, and what is known of the page. */
    private fun inForce(folder: String?, members: List<String>?): List<String> {
        val rules = ResourceRules.of(context())
        return workspaceResourceRootsInForce(rules.roots, rules.sensitive, folder, members, rules.staticRoots)
    }

    private fun outcome(path: String, roots: List<String>) = resourceOutcome(File(path).canonicalPath, roots)

    private fun served(path: String, roots: List<String>) = outcome(path, roots) is ResourceOutcome.Serve

    @Test
    fun `before the page publishes, the open folder is served and no other folder of the install is`() {
        val mine = file("projects/app/docs/diagram.png").path
        val neighbour = file("projects/other/notes/plot.png").path
        val elsewhere = file("saf-mirrors/a1b2c3d4e5f6/Notes/page.png").path
        val extension = file("server/vscode-reh/extensions/markdown-language-features/media/m.css").path

        val roots = inForce(app, members = null)

        assertEquals(true, served(mine, roots), "the folder the URL names was not served: $roots")
        assertEquals(true, served(extension, roots), "the extensions and the server tree are fixed roots")
        assertEquals(ResourceOutcome.Refused, outcome(neighbour, roots), "another project was readable by any webview")
        assertEquals(ResourceOutcome.Refused, outcome(elsewhere, roots), "another device-folder copy was readable by any webview")
    }

    @Test
    fun `before the page has a folder at all, only the fixed roots are served`() {
        val project = file("projects/app/docs/diagram.png").path
        val copyFile = file("saf-mirrors/a1b2c3d4e5f6/Notes/page.png").path

        val roots = inForce(null, members = null)

        assertEquals(ResourceOutcome.Refused, outcome(project, roots), "the projects folder is a root of its own again")
        assertEquals(ResourceOutcome.Refused, outcome(copyFile, roots), "the device-folder copies are a root of their own again")
        assertFalse(roots.any { it == File(filesDir, "projects").canonicalPath || it == File(filesDir, "saf-mirrors").canonicalPath })
    }

    @Test
    fun `the rules themselves publish no folder of the install`() {
        val rules = ResourceRules.of(context())

        assertEquals(
            listOf(File(filesDir, "server").canonicalPath, File(filesDir, "home/.vscodroid/extensions").canonicalPath),
            rules.roots,
        )
        assertEquals(rules.roots, rules.staticRoots)
    }

    @Test
    fun `a multi-root workspace reads its workspace file's folder until its members are published`() {
        // Opened from `<projects>/ws/team.code-workspace`, whose folders are `app` and a device-folder copy.
        val workspaceFolder = File(filesDir, "projects/ws").canonicalPath
        val inWorkspaceFolder = file("projects/ws/docs/a.png").path
        val member = file("projects/app/docs/diagram.png").path
        val memberCopy = file("saf-mirrors/a1b2c3d4e5f6/Notes/page.png").path

        val before = inForce(workspaceFolder, members = null)
        assertEquals(true, served(inWorkspaceFolder, before))
        assertEquals(
            listOf(ResourceOutcome.Refused, ResourceOutcome.Refused),
            listOf(outcome(member, before), outcome(memberCopy, before)),
            "the cost the fallback has, and the one the docs state: members elsewhere wait for the page",
        )

        val published = inForce(workspaceFolder, members = listOf(app, copy))
        assertEquals(listOf(true, true), listOf(served(member, published), served(memberCopy, published)))
        assertEquals(
            ResourceOutcome.Refused, outcome(inWorkspaceFolder, published),
            "a published set replaces the fallback, the workspace file's own folder included",
        )
    }

    @Test
    fun `a published set serves its members and no other folder`() {
        val mine = file("projects/app/docs/diagram.png").path
        val neighbour = file("projects/other/notes/plot.png").path

        val roots = inForce(app, members = listOf(other))

        assertEquals(listOf(false, true), listOf(served(mine, roots), served(neighbour, roots)))
    }

    @Test
    fun `an installed toolchain_copilot symlink serves its webview assets under usr libexec copilot`() {
        file("usr/libexec/copilot/package.json")
        val asset = file("usr/libexec/copilot/assets/copilot.png")
        val sshKey = file("home/.ssh/id_ed25519")
        val extensions = File(filesDir, "server/vscode-reh/extensions").apply { mkdirs() }
        Files.createSymbolicLink(
            File(extensions, "copilot").toPath(),
            Path.of(ToolchainDerivedFiles.COPILOT_EXTENSION_LINK_TARGET),
        )
        val escapedLink = File(filesDir, "usr/libexec/copilot/assets/escape.key").toPath()
        Files.createSymbolicLink(escapedLink, sshKey.toPath())

        val roots = inForce(app, members = listOf(app))
        val viaExtensionLink = File(extensions, "copilot/assets/copilot.png").path
        assertEquals(
            ResourceOutcome.Serve(asset.canonicalFile),
            resourceOutcome(viaExtensionLink, roots),
            "Copilot webview asset resolved through extensions/copilot symlink was refused: $roots",
        )
        assertEquals(
            ResourceOutcome.Refused,
            resourceOutcome(escapedLink.toString(), roots),
            "a symlink inside usr/libexec/copilot escaping to ~/.ssh was served",
        )
    }

    @Test
    fun `usr libexec copilot is not published when unlinked or redirected by a symlink`() {
        val asset = file("usr/libexec/copilot/assets/copilot.png")
        file("usr/libexec/copilot/package.json")

        val unlinkedRoots = ResourceRules.of(context()).roots
        assertEquals(
            ResourceOutcome.Refused,
            resourceOutcome(asset.path, unlinkedRoots),
            "unlinked usr/libexec/copilot was published to webviews",
        )

        // Replace usr/libexec/copilot with a symlink pointing into home/secret and link extensions/copilot.
        File(filesDir, "usr/libexec/copilot").deleteRecursively()
        val outside = File(filesDir, "home/secret").apply { mkdirs() }
        File(outside, "package.json").writeText("{}")
        val secretFile = File(outside, "token.txt").apply { writeText("secret") }
        Files.createSymbolicLink(File(filesDir, "usr/libexec/copilot").toPath(), outside.toPath())
        val extensions = File(filesDir, "server/vscode-reh/extensions").apply { mkdirs() }
        Files.createSymbolicLink(
            File(extensions, "copilot").toPath(),
            Path.of(ToolchainDerivedFiles.COPILOT_EXTENSION_LINK_TARGET),
        )

        val redirectedRoots = ResourceRules.of(context()).roots
        assertFalse(
            outside.canonicalPath in redirectedRoots,
            "a symlinked usr/libexec/copilot target was published as a resource root",
        )
        assertEquals(
            ResourceOutcome.Refused,
            resourceOutcome(secretFile.path, redirectedRoots),
            "a file reached via a symlinked usr/libexec/copilot directory was served",
        )
    }

    @Test
    fun `usr libexec copilot is not published when server or extensions ancestor is a symlink`() {
        val asset = file("usr/libexec/copilot/assets/copilot.png")
        file("usr/libexec/copilot/package.json")
        val outside = File(filesDir, "home/redirected-extensions").apply { mkdirs() }
        Files.createSymbolicLink(
            File(outside, "copilot").toPath(),
            Path.of(ToolchainDerivedFiles.COPILOT_EXTENSION_LINK_TARGET),
        )
        val rehDir = File(filesDir, "server/vscode-reh").apply { mkdirs() }
        Files.createSymbolicLink(File(rehDir, "extensions").toPath(), outside.toPath())

        val roots = ResourceRules.of(context()).roots
        assertEquals(
            ResourceOutcome.Refused,
            resourceOutcome(asset.path, roots),
            "usr/libexec/copilot was published through a symlinked server/vscode-reh/extensions ancestor",
        )
    }
}
