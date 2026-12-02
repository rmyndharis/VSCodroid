package com.jayvirbhai.pocode.setup

import android.content.Context
import android.content.pm.ApplicationInfo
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
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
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
 * Tests the one-shot move of settings.json from the path this app used to write
 * to the path the workbench reads.
 *
 * The move is guarded by "does the destination already exist", which makes any
 * partial arrival permanent: a byte-copy interrupted by a full disk or by
 * process death leaves a truncated file under the destination name, the guard
 * sees it on every later launch and returns, and the intact original is left
 * behind unread. The workbench does not report a truncated settings.json as an
 * error -- it reads it as the settings -- so the user simply loses preferences
 * with nothing to say why.
 *
 * The first-run write is covered here too, for the same reason and against the
 * same guard: it also decides by asking whether the file is there.
 *
 * The failure is injected at the temporary-file open in [writeAtomically],
 * preserving the real writer and its error handling.
 */
class SettingsMigrationTest {

    @TempDir
    lateinit var filesDir: File

    private lateinit var context: Context
    private lateinit var legacy: File
    private lateinit var current: File

    /** Distinctive enough that its survival can be asserted on by name. */
    private val userSettings = """
        {
            "workbench.colorTheme": "Monokai",
            "editor.fontSize": 17
        }
    """.trimIndent()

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
        every { context.applicationInfo } returns ApplicationInfo().apply {
            nativeLibraryDir = "/data/app/~~hash==/com.jayvirbhai.pocode-hash==/lib/arm64"
        }

        legacy = File(filesDir, "home/.vscodroid/User/settings.json")
        legacy.parentFile?.mkdirs()
        legacy.writeText(userSettings)

        current = File(Environment.getMachineSettingsPath(context))
        current.parentFile?.mkdirs()
    }

    @AfterEach
    fun tearDown() = unmockkAll()

    private fun blockTheWrite() = blockAtomicWritesTo(current)

    /**
     * The control. Without it, every assertion below would also hold for a
     * migration that never runs at all.
     */
    @Test
    fun `moves the settings the workbench never read to the path it does`() {
        FirstRunSetup(context).updateSettingsNativeLibPaths()

        assertTrue(current.isFile, "settings.json never reached the path the workbench reads")
        assertTrue(current.readText().contains("Monokai"), "the user's settings did not survive the move")
        assertFalse(legacy.exists(), "the original was left behind, so the move can run twice")
    }

    /**
     * The defect: what must be true at the destination when the write cannot be
     * completed. Nothing -- because anything there at all is what the guard
     * reads on the next launch, and a partial file is indistinguishable from a
     * complete one to `exists()`.
     */
    @Test
    fun `a failed move puts nothing at the destination`() {
        blockTheWrite()

        FirstRunSetup(context).updateSettingsNativeLibPaths()

        assertFalse(
            current.exists(),
            "a file was left at the destination despite the write failing; the guard reads " +
                "that as a completed migration and the original is orphaned unread",
        )
        assertEquals(
            userSettings,
            legacy.readText(),
            "the original was consumed by a move that did not complete",
        )
    }

    /**
     * And the reason the assertion above is worth having: the failure has to be
     * something a later launch can still finish. A destination left occupied by
     * a partial copy is not.
     */
    @Test
    fun `the move completes on a later launch once the write can succeed`() {
        val blocker = blockTheWrite()
        FirstRunSetup(context).updateSettingsNativeLibPaths()

        blocker.close()
        FirstRunSetup(context).updateSettingsNativeLibPaths()

        assertTrue(current.isFile, "the migration never recovered")
        assertTrue(current.readText().contains("Monokai"), "the user's settings were lost in the retry")
        assertFalse(legacy.exists(), "the original survived a completed move")
    }

    /**
     * The settings path can be a link to a file a person keeps elsewhere. When that file has gone, the move writes
     * the settings where the link points and keeps the link, as every other writer of this file does: replaced by a
     * copy, the link was lost.
     */
    @Test
    fun `a move onto a link whose file has gone writes through the link and keeps it`() {
        val target = File(filesDir, "projects/dotfiles/settings.json").apply { parentFile?.mkdirs() }
        Files.createSymbolicLink(current.toPath(), target.toPath())

        FirstRunSetup(context).updateSettingsNativeLibPaths()

        assertTrue(Files.isSymbolicLink(current.toPath()), "the link was replaced by a copy")
        assertTrue(target.readText().contains("Monokai"), "the user's settings did not reach the file the link names")
        assertFalse(legacy.exists(), "the original was left behind, so the move can run twice")
    }

    /**
     * A launch repairs before it moves: the repair writes the file a dangling settings link names, and the move
     * then sees a file there and returns. With a legacy file waiting, the repair leaves the link to the move, or
     * the defaults took the place of the person's own settings and the legacy file was never read again.
     */
    @Test
    fun `a launch moves the legacy settings through a dangling link instead of writing defaults there`() {
        val target = File(filesDir, "projects/dotfiles/settings.json").apply { parentFile?.mkdirs() }
        Files.createSymbolicLink(current.toPath(), target.toPath())
        val setup = FirstRunSetup(context)

        setup.repairTruncatedSetupFiles()
        setup.updateSettingsNativeLibPaths()

        assertTrue(Files.isSymbolicLink(current.toPath()), "the link was replaced by a copy")
        assertTrue(target.readText().contains("Monokai"), "defaults took the place of the user's settings")
        assertFalse(legacy.exists(), "the original was left behind")
    }

    /**
     * A settings file that opens with a byte order mark, as one an editor saved in a dotfiles folder and linked
     * here can. The reader of the Antigravity setting steps over the mark, and so does the withdrawal of it; the
     * search for the root brace stopped at it, so nothing this app adds went in: no Claude launcher, without
     * which the extension refuses to start, and no layout fact.
     */
    @Test
    fun `a settings file that opens with a byte order mark still gets what this app adds`() {
        legacy.delete()
        val theirs = "\uFEFF{\n    \"editor.fontSize\": 17\n}\n"
        current.writeText(theirs)

        FirstRunSetup(context).updateSettingsNativeLibPaths()

        val text = current.readText()
        assertTrue(text.contains("\"claudeCode.claudeProcessWrapper\""), "the Claude launcher was not added: $text")
        assertTrue(text.contains("\"vscodroid.layout.compactScreen\""), "the layout fact was not added: $text")
        assertTrue(text.startsWith("\uFEFF{"), "the mark or the brace after it moved: $text")
        assertTrue(text.contains("\"editor.fontSize\": 17"), "the person's setting was lost: $text")
    }

    /** Reflection rather than widened visibility, as [TerminalShellPathTest] does. */
    private fun createDefaultSettings() {
        FirstRunSetup::class.java
            .getDeclaredMethod("createDefaultSettings")
            .apply { isAccessible = true }
            .invoke(FirstRunSetup(context))
    }

    @Test
    fun `writes the defaults on a first run`() {
        legacy.delete()

        createDefaultSettings()

        assertTrue(current.isFile, "no settings file was written")
        // A machine fact, not a preference. The preferences this file used to
        // carry moved to the welcome extension's contributed defaults, because
        // the workbench merges this file ABOVE the user's own settings; anything
        // here has to be something the user cannot express and should not have
        // to. `git.path` moves on every reinstall, which is why it is one.
        assertTrue(current.readText().contains("git.path"), "the defaults are not in it")
    }

    /**
     * Two properties, and the second is the one that took a correction.
     *
     * Leaving nothing at the destination is necessary but not sufficient. This
     * runs inside `runSetupLocked`, whose `markSetupComplete()` sits at the end
     * of the same try block -- so a failure that merely logs lets setup be
     * certified with no settings file at all, and `isFirstRun()` is keyed on
     * versionName or versionCode, meaning nothing writes it again until the app
     * updates. The
     * every-launch repair cannot help either: `updateSettingsNativeLibPaths`
     * opens with `if (!settingsFile.exists()) return`.
     *
     * So the write has to fail *loudly*. An exception reaches
     * `runSetupLocked`'s catch, becomes SetupResult.ERROR, and SplashActivity
     * puts a Retry button on screen. Atomicity is what makes that retry worth
     * offering: the destination is absent rather than truncated, so the retry's
     * `if (!settingsFile.exists())` is true and it writes the file properly.
     * Neither half achieves that alone.
     */
    @Test
    fun `a failed first-run write leaves nothing behind and fails loudly`() {
        legacy.delete()
        blockTheWrite()

        val thrown = assertThrows(InvocationTargetException::class.java) { createDefaultSettings() }

        assertTrue(
            thrown.cause is IOException,
            "the failure must reach runSetupLocked's catch as an exception so markSetupComplete " +
                "is skipped; it surfaced as ${thrown.cause}",
        )
        assertFalse(
            current.exists(),
            "a truncated defaults file was left where the guard reads it, so the retry would " +
                "skip it and the missing settings would never be written",
        )
    }
}
