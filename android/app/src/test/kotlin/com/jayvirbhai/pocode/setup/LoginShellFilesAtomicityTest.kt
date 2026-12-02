package com.jayvirbhai.pocode.setup

import android.content.Context
import com.jayvirbhai.pocode.util.Environment
import com.jayvirbhai.pocode.util.Logger
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files
import java.io.IOException
import java.lang.reflect.InvocationTargetException

/**
 * The setup files that were still written straight to their destination:
 * `.bash_profile`, `.tmux.conf`, `~/.ssh/config` and the welcome README.
 *
 * All four are guarded by their own existence and all are reached from
 * `runSetupLocked`, which `isFirstRun()` gates on versionName or versionCode.
 * The per-launch `repairTruncatedSetupFiles` writes the three dotfiles only
 * through a link whose file has gone, and never reads what is in them.
 * `writeText` creates and truncates before writing a byte, so a write that
 * failed left a file that satisfied the guard for the life of the install, and
 * one Retry tap cemented it.
 *
 * For the two shell files what that costs is confined to INTERACTIVE LOGIN
 * shells, which is what a tmux window is: they read `.bash_profile` and never
 * `.bashrc` or `BASH_ENV`, so they come up with no prompt block, no aliases and
 * no `npm`/`npx`/`claude`, while the editor's own terminals (profile args are
 * empty, so not login shells) and `bash -c` (covered by `createBashEnvFile`
 * through `BASH_ENV`) are unaffected, and `PROJECTS_DIR` still arrives through
 * the process environment.
 *
 * For `~/.ssh/config` it costs every clone, fetch and push over ssh: a truncated
 * file is still readable, so `GIT_SSH_COMMAND` passes it with `-F`, and the Termux ssh resolves `~` to
 * its own compiled-in prefix, so without the absolute `IdentityFile` and
 * `UserKnownHostsFile` it looks for the key in a directory this app cannot read.
 * The welcome README costs a greeting, which is why it warns rather than throws.
 *
 * The failure is injected at the temporary-file open in [writeAtomically].
 */
class LoginShellFilesAtomicityTest {

    @TempDir
    lateinit var filesDir: File

    private lateinit var context: Context

    private val bashProfile by lazy { File(filesDir, "home/.bash_profile") }
    private val tmuxConf by lazy { File(filesDir, "home/.tmux.conf") }
    private val sshConfig by lazy { File(filesDir, "home/.ssh/config") }
    private val welcome by lazy { File(Environment.getProjectsDir(context), "README.md") }

    @BeforeEach
    fun setUp() {
        mockkStatic(Files::class)
        mockkObject(Logger)
        every { Logger.d(any(), any()) } just Runs
        every { Logger.i(any(), any()) } just Runs
        every { Logger.w(any(), any(), any()) } just Runs
        every { Logger.e(any(), any(), any()) } just Runs

        context = mockk(relaxed = true)
        every { context.filesDir } returns filesDir
        // Pinned so the welcome README lands somewhere this test can read,
        // rather than at whatever a relaxed mock invents for the external dir.
        every { context.getExternalFilesDir(null) } returns File(filesDir, "external")

        File(filesDir, "home").mkdirs()
    }

    @AfterEach
    fun tearDown() = unmockkAll()

    private fun invoke(name: String) {
        FirstRunSetup::class.java
            .getDeclaredMethod(name)
            .apply { isAccessible = true }
            .invoke(FirstRunSetup(context))
    }

    private fun block(dest: File) = blockAtomicWritesTo(dest)

    @Test
    fun `the login shell profile is written on a first run`() {
        // The control. Both failure assertions below would also hold for a
        // writer that had stopped doing anything at all.
        invoke("createBashProfile")

        assertTrue(bashProfile.readText().contains(". \"\$HOME/.bashrc\""))
    }

    /**
     * NEGATIVE CONTROL: put `bashProfile.writeText(content)` back in place of
     * the atomic write. Nothing then goes near the temp path, the write
     * succeeds, and both assertions fail: no exception is thrown and a file is
     * left behind.
     */
    @Test
    fun `a failed profile write leaves nothing behind and fails loudly`() {
        block(bashProfile)

        val thrown = assertThrows(InvocationTargetException::class.java) { invoke("createBashProfile") }

        assertTrue(
            thrown.cause is IOException,
            "the failure must reach runSetupLocked's catch, which is what offers the Retry; " +
                "it surfaced as ${thrown.cause}",
        )
        assertFalse(
            bashProfile.exists(),
            "a truncated .bash_profile was left behind, and its own exists() guard means no " +
                "retry and no later launch would ever replace it",
        )
    }

    @Test
    fun `the tmux configuration is written on a first run`() {
        invoke("createTmuxConf")

        assertTrue(tmuxConf.readText().contains("set -g mouse on"))
    }

    /**
     * The one place these two part company. A lost `.tmux.conf` costs the
     * mouse, the colours and the scrollback, and tmux starts perfectly well
     * without them, so failing an 875 MB unpack over five options would cost
     * the user more than the options are worth.
     *
     * NEGATIVE CONTROL: restore `tmuxConf.writeText(content)`. The write then
     * succeeds past the blocked temp path and the file exists, so the assertion
     * that nothing partial was left fails. Making it throw instead reddens the
     * first half.
     */
    @Test
    fun `a failed tmux write is quiet and leaves nothing behind`() {
        block(tmuxConf)

        // Must not throw: it runs between createBashrc and the extension unpack.
        invoke("createTmuxConf")

        assertFalse(
            tmuxConf.exists(),
            "a truncated .tmux.conf was left behind; tmux reads it on every start and " +
                "nothing here would ever rewrite it",
        )
    }

    @Test
    fun `the ssh client configuration is written on a first run`() {
        invoke("setupSshDefaults")

        // The absolute IdentityFile is the whole reason this file exists, so it
        // is what the control reads.
        assertTrue(sshConfig.readText().contains("IdentityFile ${filesDir.absolutePath}/home/.ssh/id_ed25519"))
    }

    /**
     * Loud like `.bash_profile`, and for a heavier reason: a truncated ssh config
     * satisfies its own `exists()` guard for the life of the install, and the
     * only writer sits in `runSetupLocked` behind a version change. What that
     * leaves is ssh looking for the key under Termux's compiled-in prefix, so
     * every clone, fetch and push over ssh fails and nothing on device rewrites
     * the file.
     *
     * NEGATIVE CONTROL: put `sshConfig.writeText(content)` back. The write then
     * lands past the blocked temp path, so nothing is thrown and a file is left
     * behind, and both assertions fail.
     */
    @Test
    fun `a failed ssh config write leaves nothing behind and fails loudly`() {
        assertTrue(sshConfig.parentFile!!.mkdirs(), "could not stage the .ssh directory")
        block(sshConfig)

        val thrown = assertThrows(InvocationTargetException::class.java) { invoke("setupSshDefaults") }

        assertTrue(
            thrown.cause is IOException,
            "the failure must reach runSetupLocked's catch, which is what offers the Retry; " +
                "it surfaced as ${thrown.cause}",
        )
        assertFalse(
            sshConfig.exists(),
            "a truncated ssh config was left behind, and its own exists() guard means no " +
                "launch would ever replace it",
        )
    }

    @Test
    fun `the welcome readme is written on a first run`() {
        assertTrue(welcome.parentFile!!.mkdirs(), "could not stage the projects directory")

        invoke("createWelcomeProject")

        assertTrue(welcome.readText().contains("# Welcome to VSCodroid"))
    }

    /**
     * Quiet like `.tmux.conf`. What is lost is a greeting, and failing an 875 MB
     * unpack over one is not a trade worth making; what must not happen is a half
     * sentence under a name whose own existence is the guard, greeting every
     * later launch.
     *
     * NEGATIVE CONTROL: restore `welcomeFile.writeText(content)`. The write then
     * succeeds and the file exists, so the assertion reddens.
     */
    @Test
    fun `a failed welcome readme write is quiet and leaves nothing behind`() {
        assertTrue(welcome.parentFile!!.mkdirs(), "could not stage the projects directory")
        val blocker = block(welcome)

        // Must not throw: it runs in the middle of the first-run unpack.
        invoke("createWelcomeProject")

        assertFalse(
            welcome.exists(),
            "a half-written README was left in the projects directory, where its own " +
                "exists() guard greets every later launch with it",
        )
        blocker.close()
        invoke("createWelcomeProject")
        val delivered = welcome.readText()
        assertTrue(delivered.startsWith("# Welcome to VSCodroid\n"))
        assertTrue(delivered.contains("`${welcome.parentFile!!.absolutePath}/`"))
        invoke("createWelcomeProject")
        assertEquals(delivered, welcome.readText())
    }

    @Test
    fun `an existing user readme is left intact on repeated setup`() {
        assertTrue(welcome.parentFile!!.mkdirs())
        welcome.writeText("user project instructions")

        invoke("createWelcomeProject")
        invoke("createWelcomeProject")

        assertEquals("user project instructions", welcome.readText())
    }

    /** The three setup files and the name each one's file has in a dotfiles folder. */
    private fun linkedFiles() = mapOf(bashProfile to "bash_profile", tmuxConf to "tmux.conf", sshConfig to "ssh_config")

    /**
     * A person who keeps these files in a dotfiles folder links them into the home directory, and a link
     * whose file has gone (a branch checked out without it) reads as absent, so setup writes it. The app's
     * text goes where the link points and the link stays: the rename used to land on the link and replace
     * it with a copy, which ssh, tmux and every login shell then read while the person's own file came
     * back beside it unread.
     */
    @Test
    fun `setup's files are written where a link to nothing points and the links stay`() {
        val dotfiles = File(filesDir, "projects/dotfiles").apply { mkdirs() }
        assertTrue(sshConfig.parentFile!!.mkdirs(), "could not stage the .ssh directory")
        for ((link, name) in linkedFiles()) Files.createSymbolicLink(link.toPath(), File(dotfiles, name).toPath())

        for (writer in listOf("createBashProfile", "createTmuxConf", "setupSshDefaults")) invoke(writer)

        for (link in linkedFiles().keys) {
            assertTrue(Files.isSymbolicLink(link.toPath()), "${link.name} was replaced by a copy")
        }
        assertTrue(File(dotfiles, "bash_profile").readText().contains(". \"\$HOME/.bashrc\""))
        assertTrue(File(dotfiles, "tmux.conf").readText().contains("set -g mouse on"))
        assertTrue(
            File(dotfiles, "ssh_config").readText().contains("IdentityFile ${filesDir.absolutePath}/home/.ssh/id_ed25519"),
        )
    }

    /**
     * The same links once the folder they point into has gone too. Making that folder again would undo a
     * move the person made, so nothing is written and the links stay, and setup carries on: a throw here
     * would stop it on every update for as long as the folder is away.
     */
    @Test
    fun `setup leaves links into a folder that has gone as they are and carries on`() {
        assertTrue(sshConfig.parentFile!!.mkdirs(), "could not stage the .ssh directory")
        val gone = File(filesDir, "projects/dotfiles")
        for ((link, name) in linkedFiles()) Files.createSymbolicLink(link.toPath(), File(gone, name).toPath())

        for (writer in listOf("createBashProfile", "createTmuxConf", "setupSshDefaults")) invoke(writer)

        for (link in linkedFiles().keys) {
            assertTrue(Files.isSymbolicLink(link.toPath()), "${link.name} was replaced by a copy")
        }
        assertFalse(gone.exists(), "the folder the person moved was made again")
    }
}
