package com.vscodroid.setup

import android.content.Context
import android.content.pm.ApplicationInfo
import com.vscodroid.util.Logger
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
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
 * Tests that no half-written `.bashrc` can survive, and -- the sharper half --
 * that none can certify itself as finished.
 *
 * Every writer on this file is guarded by something the file itself contains:
 * the prompt rewrite returns early once the current version marker is present,
 * the npm block once `npm()` is, the toolchain line once the filename is. Each
 * of those strings sits near the *start* of what its writer emits, and the
 * writes truncated in place. So a write cut short by process death left a file
 * that satisfied its own guard while missing everything after the cut -- an
 * unbalanced function body, no `PROJECTS_DIR`, no `cd` into the workspace --
 * and no later launch would touch it again. The terminal opens on a syntax
 * error, permanently, and the marker says the work was done.
 *
 * Ordering the marker last would narrow the window; writing through a temporary
 * file closes it, because nothing appears under the real name until all of it
 * has. These pin the second, so the ordering inside the block stays free.
 *
 * The failure is injected at the temporary-file open in [writeAtomically].
 */
class BashrcAtomicityTest {

    @TempDir
    lateinit var filesDir: File

    private lateinit var context: Context
    private lateinit var bashrc: File

    /** The v1.0.0 prompt shape: no versioned markers, `PS1` left empty. */
    private val legacyBashrc = """
        # VSCodroid bash configuration
        # Prompt via PROMPT_COMMAND
        __vscodroid_prompt() {
            echo -n "${'$'}PWD ${'$'} "
        }
        PROMPT_COMMAND=__vscodroid_prompt
        PS1=''

        export PROJECTS_DIR='/data/projects'
        alias ll='ls -la'
    """.trimIndent() + "\n"

    /** The marker the prompt rewrite writes, and the guard it reads back. */
    private val currentMarker = ">>> vscodroid prompt"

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
            nativeLibraryDir = "/data/app/~~hash==/com.vscodroid-hash==/lib/arm64"
        }
        // createBashrc interpolates this into PROJECTS_DIR; pinned so the file
        // it writes does not depend on what a relaxed mock invents.
        every { context.getExternalFilesDir(null) } returns File(filesDir, "external")

        bashrc = File(filesDir, "home/.bashrc")
        bashrc.parentFile?.mkdirs()
        bashrc.writeText(legacyBashrc)
    }

    @AfterEach
    fun tearDown() = unmockkAll()

    private fun blockTheWrite() = blockAtomicWritesTo(bashrc)

    /** What [FirstRunSetup.createNpmWrappers] needs on disk before it will do anything. */
    private fun bundleNpm() {
        val cli = File(filesDir, "usr/lib/node_modules/npm/bin/npm-cli.js")
        cli.parentFile?.mkdirs()
        cli.writeText("// npm")
    }

    @Test
    fun `rewrites the legacy prompt and keeps everything after it`() {
        // The control. Every failure assertion below would also hold for a
        // method that had stopped doing anything at all.
        FirstRunSetup(context).ensurePromptFix()

        val written = bashrc.readText()
        assertTrue(written.contains(currentMarker), "the prompt block was not brought up to date")
        assertTrue(written.contains("export PROJECTS_DIR"), "the rewrite ate what followed the prompt")
        assertTrue(written.contains("alias ll="), "the rewrite ate what followed the prompt")
        assertFalse(written.contains("PS1=''"), "the legacy empty prompt survived the rewrite")
    }

    @Test
    fun `a failed prompt rewrite leaves neither a partial file nor its marker`() {
        blockTheWrite()

        FirstRunSetup(context).ensurePromptFix()

        assertEquals(
            legacyBashrc,
            bashrc.readText(),
            "the shell configuration was modified by a write that could not be completed",
        )
        assertFalse(
            bashrc.readText().contains(currentMarker),
            "the marker was left behind by an incomplete write, so every later launch " +
                "reads it as done and the file is never repaired",
        )
    }

    @Test
    fun `the prompt rewrite completes on a later launch once the write can succeed`() {
        val blocker = blockTheWrite()
        FirstRunSetup(context).ensurePromptFix()

        blocker.close()
        FirstRunSetup(context).ensurePromptFix()

        assertTrue(bashrc.readText().contains(currentMarker), "the rewrite never recovered")
        assertTrue(bashrc.readText().contains("export PROJECTS_DIR"), "the retry ate what followed the prompt")
    }

    @Test
    fun `appends the toolchain sourcing line`() {
        FirstRunSetup(context).ensureToolchainEnvSourcing()

        assertTrue(bashrc.readText().contains("toolchain-env.sh"), "the sourcing line was not appended")
        assertTrue(bashrc.readText().contains("alias ll="), "the append lost what was already there")
    }

    @Test
    fun `a failed toolchain sourcing append leaves the file as it was`() {
        blockTheWrite()

        FirstRunSetup(context).ensureToolchainEnvSourcing()

        assertEquals(
            legacyBashrc,
            bashrc.readText(),
            "a partial append survived; `toolchain-env.sh` near its start is this writer's " +
                "own guard, so the half-written line would never be completed",
        )
    }

    /**
     * An append must not rewrite what it appends to.
     *
     * These two writers used `appendText`, which never read the file. Routing
     * them through an atomic write turned each into a read-modify-write, and
     * `File.readText` decodes UTF-8 with CodingErrorAction.REPLACE -- so any
     * byte in the user's `.bashrc` that is not valid UTF-8 comes back as U+FFFD
     * and is written out as EF BF BD. A single-byte Latin-1 accent in a comment
     * or an alias, which a terminal editor will happily put there, is silently
     * replaced by adding an unrelated line to the end of the file.
     *
     * Atomicity was worth having; this was not part of the trade. The bytes are
     * carried through untouched now and only the new block is encoded.
     */
    @Test
    fun `an append leaves bytes the file already held exactly as they were`() {
        // 0xE9 is Latin-1 'e' with an acute accent and is not valid UTF-8 on
        // its own. Spelled as a byte rather than as a source literal, so the
        // test does not depend on how this file is encoded.
        val original = "# caf".toByteArray() +
            byteArrayOf(0xE9.toByte()) +
            " -- written by hand\nalias l='ls'\n".toByteArray()
        bashrc.writeBytes(original)

        FirstRunSetup(context).ensureToolchainEnvSourcing()

        val after = bashrc.readBytes()
        assertTrue(after.size > original.size, "nothing was appended; the harness is wrong")
        assertArrayEquals(
            original,
            after.copyOf(original.size),
            "the existing bytes were re-encoded by the append; a byte that is not valid " +
                "UTF-8 came back as U+FFFD",
        )
        assertTrue(String(after).contains("toolchain-env.sh"), "the sourcing line was not appended")
    }

    /**
     * The third writer on this file, and the one that runs most often.
     *
     * The two appends carry the user's bytes through untouched; this one
     * rewrites the whole file, and it fires from SplashActivity on every launch
     * whenever the current marker is absent -- which is every device's first
     * launch after a PROMPT_VERSION bump. Decoding as UTF-8 to do the surgery
     * would replace any byte that is not valid UTF-8, so the same Latin-1 accent
     * the append preserves would be destroyed by the rewrite instead.
     */
    @Test
    fun `the prompt rewrite leaves bytes it does not own exactly as they were`() {
        val tail = "# caf".toByteArray() +
            byteArrayOf(0xE9.toByte()) +
            " -- written by hand\nalias l='ls'\n".toByteArray()
        bashrc.writeBytes(legacyBashrc.toByteArray() + tail)

        FirstRunSetup(context).ensurePromptFix()

        // Latin-1 makes a byte-subsequence search into a string search, since
        // every byte maps to exactly one character.
        val after = String(bashrc.readBytes(), Charsets.ISO_8859_1)
        assertTrue(after.contains(currentMarker), "the prompt block was not brought up to date")
        assertTrue(
            after.contains(String(tail, Charsets.ISO_8859_1)),
            "the bytes after the prompt block were re-encoded by the rewrite",
        )
        // EF BF BD is U+FFFD encoded as UTF-8, which is what a lossy decode
        // leaves behind. Spelled as bytes so this file stays ASCII.
        val replacementChar = String(
            byteArrayOf(0xEF.toByte(), 0xBF.toByte(), 0xBD.toByte()),
            Charsets.ISO_8859_1,
        )
        assertFalse(
            after.contains(replacementChar),
            "a byte was replaced with U+FFFD, so the rewrite decoded what it should have copied",
        )
    }

    @Test
    fun `appends the npm and claude functions`() {
        bundleNpm()

        FirstRunSetup(context).createNpmWrappers()

        val written = bashrc.readText()
        assertTrue(written.contains("function npm {"), "the npm function was not appended")
        assertTrue(written.contains("function npx {"), "the npx function was not appended")
        assertTrue(written.contains("function claude {"), "the claude function was not appended")
        assertTrue(written.contains("alias ll="), "the append lost what was already there")
    }

    /**
     * The block has to be able to change again, which `npm()` as its own guard
     * made impossible: every install that has ever run this matches that string,
     * so whatever the release which first wrote the file happened to say was
     * frozen onto the device for good. What it says now includes the one line
     * that explains an npm install failing in a folder on shared storage, which
     * cannot hold the `node_modules/.bin` links npm writes, and those are exactly
     * the installs that keep such a folder.
     *
     * Two definitions of `npm` in the file afterwards, and that is the trade:
     * bash takes the last, and appending is the only way to touch a file the
     * user is free to edit.
     */
    @Test
    fun `an install that already has the old wrappers still gets the current block`() {
        bundleNpm()
        bashrc.appendText("\n# npm/npx: shell functions\nnpm() { node /old/npm-cli.js; }\nnpx() { :; }\nclaude() { :; }\n")

        FirstRunSetup(context).createNpmWrappers()

        val written = bashrc.readText()
        assertTrue(
            written.contains("function __vscodroid_symlink_note {"),
            "an install with the older wrappers never receives a change to them",
        )
        assertTrue(
            written.indexOf("/old/npm-cli.js") < written.lastIndexOf("function npm {"),
            "the current definition does not come last, so the older one is what bash runs",
        )
        assertTrue(written.contains("alias ll="), "the append lost what was already there")
    }

    /**
     * The pip block repeated the defect the npm block had already fixed, and
     * this is what ends it.
     *
     * `pip()` was its own guard, so every device that has ever run a release
     * carrying the pair matched it and no later launch could change a word. The
     * block now carries the one line that says why a package with a compiled
     * part cannot install here, and the devices that need that sentence are
     * exactly the ones the old guard excluded.
     *
     * This is also the only channel that reaches a phone already in someone's
     * hands: `createNpmWrappers` runs from the unconditional per-launch repair,
     * not behind `isFirstRun`, so the file is reconciled on the next launch
     * after an app update with no re-extraction.
     */
    @Test
    fun `an install that already has the old pip wrappers still gets the current block`() {
        bundleNpm()
        bashrc.appendText(V1_3_0_PIP_BLOCK)

        FirstRunSetup(context).createNpmWrappers()

        val written = bashrc.readText()
        assertTrue(
            written.contains("function __vscodroid_pip_explain {"),
            "an install with the older pip wrappers never receives a change to them, so the " +
                "line explaining why a compiled package cannot install here reaches nobody",
        )
        assertTrue(
            written.lastIndexOf("function pip {") > written.indexOf("function pip { python3 -m pip"),
            "the current pip definition does not come last, so the older one is what bash runs",
        )
        assertTrue(written.contains("alias ll="), "the append lost what was already there")
    }

    /** What v1.3.0 appended to `.bashrc`, byte for byte. */
    private val V1_3_0_PIP_BLOCK = """

# pip/pip3: shell functions. pip is installed as a library, not as a program:
# its console script is a #! text file under filesDir, which SELinux refuses to
# execute. The module form is the same pip and always has been.
pip() { python3 -m pip "${'$'}@"; }
pip3() { python3 -m pip "${'$'}@"; }
"""

    /**
     * The block that came after v1.3.0's noted any failed install, typo included,
     * and was keyed on that note's name, so a device carrying it matched the
     * guard and would never be given the note that reads what pip reported.
     */
    @Test
    fun `an install that has the note on any failure gets the one that reads the error`() {
        bundleNpm()
        bashrc.appendText(ANY_FAILURE_PIP_BLOCK)

        FirstRunSetup(context).createNpmWrappers()

        val written = bashrc.readText()
        assertTrue(
            written.contains("function __vscodroid_pip_explain {"),
            "an install with the previous pip block keeps telling a missing package it failed to build",
        )
        assertTrue(
            written.lastIndexOf("function pip {") > written.indexOf("__vscodroid_pip_note()"),
            "the current pip definition does not come last, so the older one is what bash runs",
        )
    }

    /** The shape of that block: its header, one `pip()`, one `pip3()` and the note. */
    private val ANY_FAILURE_PIP_BLOCK = """

# pip/pip3: shell functions. pip is installed as a library, not as a program:
pip() {
    python3 -m pip "${'$'}@"
    local __pip_status=${'$'}?
    [ ${'$'}__pip_status -eq 0 ] || __vscodroid_pip_note "${'$'}@"
    return ${'$'}__pip_status
}
pip3() { pip "${'$'}@"; }
__vscodroid_pip_note() {
    echo "vscodroid: if that failed while building a package, this device has no C" >&2
}
"""

    /**
     * The shape a user customising v1.3.0's wrapper most naturally writes: their
     * own definition below it, since bash takes the last one. The count of the
     * app's blocks is what tells the two apart.
     */
    @Test
    fun `a pip function the user added below the old wrapper is not overridden`() {
        bundleNpm()
        bashrc.appendText(V1_3_0_PIP_BLOCK + "pip() { python3 -m pip --user \"${'$'}@\"; }\n")

        FirstRunSetup(context).createNpmWrappers()

        assertFalse(bashrc.readText().contains("function __vscodroid_pip_explain {"), "the user's pip() was overridden")
    }

    /**
     * The other spellings bash accepts for the same definition, and a `pip3` of the
     * user's, which the new block would replace just the same.
     */
    @Test
    fun `a pip function the user spelled another way is not overridden`() {
        listOf(
            "function pip { python3 -m pip --user \"${'$'}@\"; }",
            "pip () { python3 -m pip --user \"${'$'}@\"; }",
            "function pip() { python3 -m pip --user \"${'$'}@\"; }",
            "pip3() { python3 -m pip --user \"${'$'}@\"; }",
        ).forEach { definition ->
            bashrc.delete()
            bundleNpm()
            bashrc.appendText(V1_3_0_PIP_BLOCK + definition + "\n")

            FirstRunSetup(context).createNpmWrappers()

            assertFalse(
                bashrc.readText().contains("function __vscodroid_pip_explain {"),
                "the user's `$definition` was overridden",
            )
        }
    }

    /**
     * The block this release writes has to stay replaceable by the next one, or
     * the marker bought nothing. Its own `pip()` must not read as the user's.
     */
    @Test
    fun `a later pip block still replaces the one this release wrote`() {
        bundleNpm()
        FirstRunSetup(context).createNpmWrappers()
        // What a later release sees: this block, under a marker it no longer uses.
        bashrc.writeText(bashrc.readText().replace(
            "Native builds may need the optional C/C++ toolchain", "Native build guidance v1",
        ))

        FirstRunSetup(context).createNpmWrappers()

        assertTrue(bashrc.readText().contains("Native builds may need the optional C/C++ toolchain"),
            "the app's own block froze the next one out")
    }

    /**
     * A `pip()` that is not one this app wrote is the user's. Before the app
     * shipped a wrapper, `pip` was "command not found" and writing one was the
     * obvious fix; appending the current block after it would replace it,
     * because bash takes the last definition.
     */
    @Test
    fun `a pip function the user wrote is not overridden`() {
        bundleNpm()
        bashrc.appendText("\npip() { python3 -m pip --user \"$@\"; }\n")

        FirstRunSetup(context).createNpmWrappers()

        val written = bashrc.readText()
        assertFalse(written.contains("function __vscodroid_pip_explain {"), "the user's pip() was overridden")
        assertTrue(written.contains("--user"), "the user's pip() was lost")
    }

    @Test
    fun `a bashrc whose only npm function is the person's own gets no npm block`() {
        listOf(
            "npm() { command npm --no-fund \"${'$'}@\"; }",
            "function npm { command npm --no-fund \"${'$'}@\"; }",
            "npx() { command npx --yes \"${'$'}@\"; }",
        ).forEach { definition ->
            bashrc.writeText(legacyBashrc + "\n" + definition + "\n")
            bundleNpm()

            FirstRunSetup(context).createNpmWrappers()

            val written = bashrc.readText()
            assertFalse(
                written.contains("function __vscodroid_symlink_note {"),
                "the person's `$definition` was overridden by the app's npm block",
            )
            assertTrue(written.contains(definition), "the person's `$definition` was lost")
        }
    }

    @Test
    fun `a bashrc with an older stock npm block still gets the current one`() {
        val olderStockBlock = """
            |
            |# npm/npx: shell functions
            |npm() { VSCODROID_PLATFORM_FIX=1 node /old/npm-cli.js "${'$'}@"; }
            |npx() { VSCODROID_PLATFORM_FIX=1 node /old/npx-cli.js "${'$'}@"; }
        """.trimMargin() + "\n"
        bundleNpm()
        bashrc.appendText(olderStockBlock)

        FirstRunSetup(context).createNpmWrappers()

        val written = bashrc.readText()
        assertTrue(
            written.contains("function __vscodroid_symlink_note {"),
            "an install carrying an older stock npm block never received the current block",
        )
        assertTrue(
            written.lastIndexOf("function npm {") > written.indexOf("/old/npm-cli.js"),
            "the current npm definition does not come after the older stock block",
        )
    }

    @Test
    fun `a person's npm beside the stock block is kept and nothing is appended twice`() {
        val olderStockBlock = """
            |
            |# npm/npx: shell functions
            |npm() { VSCODROID_PLATFORM_FIX=1 node /old/npm-cli.js "${'$'}@"; }
            |npx() { VSCODROID_PLATFORM_FIX=1 node /old/npx-cli.js "${'$'}@"; }
            |npm() { command npm --custom "${'$'}@"; }
        """.trimMargin() + "\n"
        bundleNpm()
        bashrc.appendText(olderStockBlock)

        val setup = FirstRunSetup(context)
        setup.createNpmWrappers()
        val once = bashrc.readText()
        assertFalse(
            once.contains("function __vscodroid_symlink_note {"),
            "a person's npm definition beside a stock block was overridden",
        )
        assertTrue(once.contains("--custom"), "the person's npm definition was lost")

        setup.createNpmWrappers()
        assertEquals(once, bashrc.readText(), "repeated launches changed the file")
    }

    /** Once it is there, a second launch must not append it again. */
    @Test
    fun `the block is not appended twice`() {
        bundleNpm()
        val setup = FirstRunSetup(context)

        setup.createNpmWrappers()
        val once = bashrc.readText()
        setup.createNpmWrappers()

        assertEquals(once, bashrc.readText(), "every launch appends the wrappers again")
    }

    @Test
    fun `a failed npm wrapper append leaves the file as it was`() {
        bundleNpm()
        blockTheWrite()

        FirstRunSetup(context).createNpmWrappers()

        assertEquals(
            legacyBashrc,
            bashrc.readText(),
            "a partial append survived; `claude()` opens this writer's own block, so a body " +
                "cut short by process death would satisfy the guard and never be repaired",
        )
    }

    /**
     * `.npmrc` is written by the same call and matters for a different reason.
     *
     * It carries `script-shell`, which points npm at the bundled bash. Without
     * that line npm falls back to `/bin/sh`. That path exists on Android, as a
     * symlink into `/system/bin`, so the failure is not ENOENT: it is mksh
     * running a script written for bash, which dies on `[[`, arrays or `source`.
     * Nothing on screen connects that to storage.
     *
     * The file also sits outside every repair: `repairTruncatedSetupFiles` covers
     * `.bashrc` and `settings.json`, and an emptied `.npmrc` cannot be told from
     * one a user emptied deliberately. The rewrite here only runs when the content
     * differs, which an empty file does, but only on a launch with room to write,
     * which is not the launch that emptied it.
     */
    @Test
    fun `a failed npmrc write leaves the previous file rather than emptying it`() {
        bundleNpm()
        val npmrc = File(filesDir, "home/.npmrc").apply { writeText("script-shell=/old/bash\n") }
        blockTheNpmrcWrite()

        FirstRunSetup(context).createNpmWrappers()

        assertEquals(
            "script-shell=/old/bash\n",
            npmrc.readText(),
            "the previous .npmrc was destroyed by a write that could not finish; an empty " +
                "one means no script-shell, and npm then hands lifecycle scripts to " +
                "/bin/sh, which on Android is mksh rather than the bash they assume",
        )
    }

    @Test
    fun `the npmrc write is what the failure case is withholding`() {
        // Control. Without it, a createNpmWrappers that stopped writing .npmrc at
        // all would satisfy the case above.
        bundleNpm()
        val npmrc = File(filesDir, "home/.npmrc").apply { writeText("script-shell=/old/bash\n") }

        FirstRunSetup(context).createNpmWrappers()

        assertTrue(
            npmrc.readText().contains("libbash.so"),
            "the unblocked write did not point script-shell at the bundled bash: " +
                npmrc.readText(),
        )
    }

    /**
     * `.npmrc` is npm's file too, and the app is a guest in it.
     *
     * `npm config set` writes here: the registry for a private mirror, the auth
     * token that reaches it, `cafile`, `strict-ssl`. The launch-time update used
     * to replace the whole file with the three lines this app owns, so every one
     * of those was discarded the next time the app was opened, silently, with
     * nothing in the log naming the app as the cause. A token lost twice gives a
     * user no way to reach the right conclusion.
     */
    @Test
    fun `the launch-time update keeps the keys npm itself wrote`() {
        bundleNpm()
        val npmrc = File(filesDir, "home/.npmrc").apply {
            writeText(
                "script-shell=/old/bash\n" +
                    "registry=https://registry.internal.example/\n" +
                    "//registry.internal.example/:_authToken=abc123\n" +
                    "strict-ssl=false\n" +
                    "os[]=linux\n",
            )
        }

        FirstRunSetup(context).createNpmWrappers()

        val after = npmrc.readText()
        for (line in listOf(
            "registry=https://registry.internal.example/",
            "//registry.internal.example/:_authToken=abc123",
            "strict-ssl=false",
        )) {
            assertTrue(line in after, "the launch-time update discarded `$line`:\n$after")
        }
    }

    /**
     * The other half, and it is not implied by the one above: carrying user lines
     * through is worthless if the owned keys stop being maintained, because
     * `script-shell` has to follow nativeLibraryDir across every reinstall.
     */
    @Test
    fun `the owned keys are still corrected, exactly once each`() {
        bundleNpm()
        File(filesDir, "home/.npmrc").apply {
            writeText("script-shell=/old/bash\nregistry=https://x.example/\nos[]=linux\n")
        }

        FirstRunSetup(context).createNpmWrappers()

        val lines = File(filesDir, "home/.npmrc").readText().lines().filter { it.isNotBlank() }
        assertEquals(
            1, lines.count { it.startsWith("script-shell=") },
            "script-shell is duplicated or missing: $lines",
        )
        assertTrue(
            lines.none { it == "script-shell=/old/bash" },
            "the stale script-shell survived, so npm would still reach a bash that moved: $lines",
        )
        assertEquals(
            1, lines.count { it == "os=android" }, "os=android is duplicated or missing: $lines",
        )
    }

    /**
     * `os` is one string to npm, and earlier releases wrote it as two.
     *
     * `os[]=linux` and `os[]=android` reach npm as the array `linux,android`,
     * which npm-install-checks compares with each entry of a package's own `os`
     * list by `===`. An array equals no entry, so every optional dependency
     * whose `os` list names a platform it supports is skipped, the
     * android-arm64 bindings of rollup, rolldown and lightningcss included, and
     * Vite stops at "Cannot find native binding".
     * The old lines have to go on the first launch after an upgrade, because
     * npm appends a plain `os=` to an array already opened by `os[]=`. The last
     * line is what `npm config set os android` left once the next launch had
     * put the old lines back in front of it, which read as `linux,android,android`.
     */
    @Test
    fun `an npmrc from an earlier release comes out with the one os npm can match`() {
        bundleNpm()
        val npmrc = File(filesDir, "home/.npmrc").apply {
            writeText(
                "script-shell=/old/bash\nos[]=linux\nos[]=android\n" +
                    "registry=https://x.example/\nos=android\n",
            )
        }

        FirstRunSetup(context).createNpmWrappers()

        assertEquals(
            "script-shell=/data/app/~~hash==/com.vscodroid-hash==/lib/arm64/libbash.so\n" +
                "os=android\nregistry=https://x.example/\n",
            npmrc.readText(),
        )
    }

    /** npm keeps a registry token in it, so the file that takes the old one's place has to outlast a power cut. */
    @Test
    fun `the npmrc is forced to the medium and gives up the NULs of an earlier power cut`() {
        bundleNpm()
        val token = "//registry.example/:_authToken=abc\n"
        val npmrc = File(filesDir, "home/.npmrc").apply { writeText("script-shell=/old/bash\n" + token + String(CharArray(200))) }
        val forced = textOfForcedFiles()

        FirstRunSetup(context).createNpmWrappers()

        assertEquals(
            "script-shell=/data/app/~~hash==/com.vscodroid-hash==/lib/arm64/libbash.so\nos=android\n$token",
            npmrc.readText(),
        )
        assertTrue(npmrc.readText() in forced, "the .npmrc was not forced")
    }

    /**
     * Only the exact `os=android` line is the app's. npm reads a plain key given
     * twice as its last value, so an `os=` the user set is carried through below
     * the owned one and still decides. Owning every `os=` line would discard it
     * on the next launch, which is the loss the carry-through exists to prevent.
     */
    @Test
    fun `an os the user chose is carried through after the owned one`() {
        bundleNpm()
        val npmrc = File(filesDir, "home/.npmrc").apply { writeText("script-shell=/old/bash\nos=linux\n") }

        FirstRunSetup(context).createNpmWrappers()

        assertTrue(
            npmrc.readText().endsWith("\nos=android\nos=linux\n"),
            "the user's os is gone or no longer last, so it no longer wins: ${npmrc.readText()}",
        )
    }

    /** A file the app has never seen comes out as the owned lines and nothing else. */
    @Test
    fun `a fresh npmrc is the owned lines and nothing else`() {
        bundleNpm()

        FirstRunSetup(context).createNpmWrappers()

        val after = File(filesDir, "home/.npmrc").readText()
        assertTrue(
            Regex("""^script-shell=\S*libbash\.so\nos=android\n$""").matches(after),
            "a fresh .npmrc is no longer the two owned lines and nothing else: $after",
        )
    }

    /** The `.bashrc` append ahead of `.npmrc` still succeeds. */
    private fun blockTheNpmrcWrite() = blockAtomicWritesTo(File(filesDir, "home/.npmrc"))

    /**
     * The repair has to REWRITE, not just clear.
     *
     * Both writers of these files live in `runSetupLocked`, which an install
     * that is already marked complete never re-enters, and every per-launch
     * repair opens with `if (bashrc.exists())`. So deleting a truncated file
     * without replacing it turns a bad `.bashrc` into no `.bashrc` -- worse, and
     * with nothing that would ever put it back. This is the assertion that
     * catches that, and it caught it: the first version of the repair only
     * deleted.
     */
    @Test
    fun `an emptied bashrc is cleared and written again, not just cleared`() {
        bashrc.writeText("")

        FirstRunSetup(context).repairTruncatedSetupFiles()

        assertTrue(bashrc.isFile, "the repair removed the file and left nothing in its place")
        val written = bashrc.readText()
        assertTrue(written.contains("export PROJECTS_DIR"), "the rewritten file is not the one we write")
        assertTrue(written.contains(currentMarker), "the rewritten file has no prompt block")
    }

    /**
     * A `.bashrc` a person keeps in a repository and links into the home directory is written through,
     * so it stays a link and the repository's file is the one that gets the block.
     */
    @Test
    fun `a bashrc that is a link keeps being a link when a block is added to it`() {
        val theirs = File(filesDir, "dotfiles/.bashrc").apply {
            parentFile.mkdirs()
            writeText("# my own shell setup\nalias g='git'\n")
        }
        bashrc.delete()
        Files.createSymbolicLink(bashrc.toPath(), theirs.toPath())
        File(filesDir, "usr/lib/node_modules/npm/bin/npm-cli.js").apply { parentFile.mkdirs(); writeText("") }

        FirstRunSetup(context).createNpmWrappers()

        assertTrue(Files.isSymbolicLink(bashrc.toPath()), "the link was replaced by a copy")
        assertTrue(theirs.readText().startsWith("# my own shell setup\nalias g='git'\n"), "their text did not survive")
        assertTrue(theirs.readText().contains("function npm {"), "the block went somewhere the shell does not read")
    }

    @Test
    fun `every writer of the bashrc writes through a link`() {
        val source = listOf(
            "src/main/kotlin/com/vscodroid/setup/FirstRunSetup.kt",
            "src/main/kotlin/com/vscodroid/setup/FirstRunShellConfig.kt",
        ).joinToString("\n") { com.vscodroid.SourceScan.read(it) }
        val writers = Regex("""writeAtomically\(bashrc\b""").findAll(source).count()
        val through = Regex("""writeAtomically\(bashrc, throughLink = true\)""").findAll(source).count()

        assertTrue(writers > 0 && writers == through) {
            "$writers writers of the bashrc, $through of them write through a link"
        }
    }

    /**
     * A `.npmrc` that is a link is the person's file kept elsewhere, and the two lines are this device's
     * alone: written through the link they landed in a file other machines may read, where a bash under
     * this install's library directory does not exist and the platform is not android.
     */
    @Test
    fun `an npmrc that is a link is left as it is and the lines the app owns go to npm's global file`() {
        val theirs = File(filesDir, "dotfiles/.npmrc").apply {
            parentFile.mkdirs()
            writeText("registry=https://registry.example/\n")
        }
        val npmrc = File(filesDir, "home/.npmrc")
        npmrc.delete()
        Files.createSymbolicLink(npmrc.toPath(), theirs.toPath())
        File(filesDir, "usr/lib/node_modules/npm/bin/npm-cli.js").apply { parentFile.mkdirs(); writeText("") }

        FirstRunSetup(context).createNpmWrappers()

        assertTrue(Files.isSymbolicLink(npmrc.toPath()), "the link was replaced by a copy")
        assertEquals("registry=https://registry.example/\n", theirs.readText(), "the person's file was written to")
        assertTrue(
            Regex("""^script-shell=\S*libbash\.so\nos=android\n$""").matches(File(filesDir, "usr/etc/npmrc").readText()),
            "the lines the app owns are not in the file npm reads for every user of this prefix",
        )
    }

    /**
     * The linked file can hold the app's own lines: written into `~/.npmrc` before the person moved
     * it into a repository and linked it back. npm reads a user file before the global one, so a
     * script shell left there from before an update named a bash that is gone, and every npm
     * script failed. They are taken out, through the link, and only they.
     */
    @Test
    fun `the lines the app wrote into a file that is now linked are taken out of it`() {
        val theirs = File(filesDir, "dotfiles/.npmrc").apply {
            parentFile.mkdirs()
            writeText(
                "script-shell=/data/app/~~old==/com.vscodroid-old==/lib/arm64/libbash.so\nos=android\n" +
                    "registry=https://registry.example/\r\nos[]=linux\n//registry.example/:_authToken=abc\n",
            )
        }
        val npmrc = File(filesDir, "home/.npmrc")
        npmrc.delete()
        Files.createSymbolicLink(npmrc.toPath(), theirs.toPath())
        File(filesDir, "usr/lib/node_modules/npm/bin/npm-cli.js").apply { parentFile.mkdirs(); writeText("") }

        FirstRunSetup(context).createNpmWrappers()

        assertTrue(Files.isSymbolicLink(npmrc.toPath()), "the link was replaced by a copy")
        assertEquals(
            "registry=https://registry.example/\r\n//registry.example/:_authToken=abc\n", theirs.readText(),
            "the app's lines stayed in the linked file, or a line of the person's went with them",
        )
        assertTrue(File(filesDir, "usr/etc/npmrc").readText().startsWith("script-shell="), "npm is left with no script shell")
    }

    /** A script shell and a platform the person set are theirs, in whatever file: they stay and still override. */
    @Test
    fun `a script shell and an os the person set in the linked file stay`() {
        val own = "script-shell=/bin/zsh\nos=linux\nscript-shell = /opt/libbash.so.bak\n"
        val theirs = File(filesDir, "dotfiles/.npmrc").apply { parentFile.mkdirs(); writeText(own) }
        val npmrc = File(filesDir, "home/.npmrc")
        npmrc.delete()
        Files.createSymbolicLink(npmrc.toPath(), theirs.toPath())
        File(filesDir, "usr/lib/node_modules/npm/bin/npm-cli.js").apply { parentFile.mkdirs(); writeText("") }

        FirstRunSetup(context).createNpmWrappers()

        assertEquals(own, theirs.readText(), "a line the person set was taken for one of the app's")
    }

    /** The lines leave the linked file only once npm's global file holds them. */
    @Test
    fun `the linked file keeps the app's lines while the global file cannot be written`() {
        val held = "script-shell=/data/app/x/lib/arm64/libbash.so\nos=android\n"
        val theirs = File(filesDir, "dotfiles/.npmrc").apply { parentFile.mkdirs(); writeText(held) }
        val npmrc = File(filesDir, "home/.npmrc")
        npmrc.delete()
        Files.createSymbolicLink(npmrc.toPath(), theirs.toPath())
        File(filesDir, "usr/lib/node_modules/npm/bin/npm-cli.js").apply { parentFile.mkdirs(); writeText("") }
        val blocker = blockAtomicWritesTo(File(filesDir, "usr/etc/npmrc").apply { parentFile.mkdirs() })

        FirstRunSetup(context).createNpmWrappers()
        blocker.close()

        assertEquals(held, theirs.readText(), "npm was left with no script shell in either file")
    }

    /** What `npm config set -g` wrote into the global file is carried through, like the person's own file. */
    @Test
    fun `the global file keeps what npm wrote there`() {
        val theirs = File(filesDir, "dotfiles/.npmrc").apply { parentFile.mkdirs(); writeText("") }
        val npmrc = File(filesDir, "home/.npmrc")
        npmrc.delete()
        Files.createSymbolicLink(npmrc.toPath(), theirs.toPath())
        val global = File(filesDir, "usr/etc/npmrc").apply { parentFile.mkdirs(); writeText("fund=false\n") }
        File(filesDir, "usr/lib/node_modules/npm/bin/npm-cli.js").apply { parentFile.mkdirs(); writeText("") }

        FirstRunSetup(context).createNpmWrappers()

        assertTrue(global.readText().startsWith("script-shell="), "the lines the app owns are not first")
        assertTrue(global.readText().endsWith("\nfund=false\n"), "a line npm wrote was dropped: ${global.readText()}")
    }

    /** The global file is found by npm through NPM_CONFIG_PREFIX, so the two have to name one directory. */
    @Test
    fun `the global file is under the prefix npm is given`() {
        val environment = com.vscodroid.SourceScan.read("src/main/kotlin/com/vscodroid/util/Environment.kt")
        val setup = listOf(
            "src/main/kotlin/com/vscodroid/setup/FirstRunSetup.kt",
            "src/main/kotlin/com/vscodroid/setup/FirstRunShellConfig.kt",
        ).joinToString("\n") { com.vscodroid.SourceScan.read(it) }

        assertTrue(environment.contains("\"NPM_CONFIG_PREFIX\" to \"\$filesDir/usr\""), "npm's prefix moved")
        assertTrue(setup.contains("File(context.filesDir, \"usr/etc/npmrc\")"), "the global file moved")
    }

    /**
     * Every name the source gives the machine settings file, not only `settingsFile`: the move from the legacy path
     * calls it `current`, and a count by one name passed while that writer replaced the link.
     */
    @Test
    fun `every writer of the settings writes through a link`() {
        val source = listOf(
            "src/main/kotlin/com/vscodroid/setup/FirstRunSetup.kt",
            "src/main/kotlin/com/vscodroid/setup/FirstRunShellConfig.kt",
            "src/main/kotlin/com/vscodroid/setup/SetupSettingsMigrator.kt",
        ).joinToString("\n") { com.vscodroid.SourceScan.read(it) }
        val names = Regex("""val (\w+) = File\(Environment\.getMachineSettingsPath\(context\)\)""")
            .findAll(source).map { it.groupValues[1] }.toSet()
        val writers = names.sumOf { Regex("""writeAtomically\($it\b""").findAll(source).count() }
        val through = names.sumOf { Regex("""writeAtomically\($it, throughLink = true\)""").findAll(source).count() }

        assertTrue("settingsFile" in names && writers > 0 && writers == through) {
            "$writers writers of the settings under $names, $through of them write through a link"
        }
    }

    @Test
    fun `a bashrc cut off after our header is cleared and written again`() {
        // The other shape an interrupted write leaves: our first line, and then
        // nothing that should have followed it.
        bashrc.writeText("# VSCodroid bash configuration\n# >>> vscodroid prompt")

        FirstRunSetup(context).repairTruncatedSetupFiles()

        assertTrue(bashrc.readText().contains("export PROJECTS_DIR"), "the truncated file was kept")
    }

    /**
     * The line this repair must not cross.
     *
     * A file the user wrote themselves is theirs, and a partial file that got
     * far enough to look plausible cannot be told from one they shortened. Both
     * are left alone, and that is the deliberate limit of the repair rather
     * than an oversight -- clearing them would destroy real work to fix a state
     * we would only be guessing at.
     */
    @Test
    fun `a bashrc the user wrote is never touched`() {
        val theirs = "# my own shell setup\nalias g='git'\n"
        bashrc.writeText(theirs)

        FirstRunSetup(context).repairTruncatedSetupFiles()

        assertEquals(theirs, bashrc.readText(), "a file the user wrote was cleared")
    }

    @Test
    fun `a plausible-looking partial file is left alone and not guessed at`() {
        // Has our header AND the export, so nothing here can tell it from a
        // complete file that the user later trimmed. Left as it is, on purpose.
        val partial = "# VSCodroid bash configuration\nexport PROJECTS_DIR='/data/projects'\n"
        bashrc.writeText(partial)

        FirstRunSetup(context).repairTruncatedSetupFiles()

        assertEquals(partial, bashrc.readText(), "a file the repair cannot classify was rewritten anyway")
    }

    /**
     * A `.bashrc` that is GONE is written again, which nothing did.
     *
     * `createBashrc` is reached only from `runSetupLocked`, on a version change,
     * and every per-launch appender opens with `bashrc.exists()` or returns on
     * its absence. So `rm ~/.bashrc` in the bundled terminal cost the shell its
     * prompt, PROJECTS_DIR, aliases, npm/npx/claude and the startup `cd` until
     * the next app update, while `ensureProjectsDir` sat three calls away in the
     * same block precisely because a path can vanish between launches.
     *
     * It is not the line the repair refuses to cross either: nothing of the
     * user's is in a file that is not there.
     */
    @Test
    fun `a bashrc that has been deleted is written again`() {
        assertTrue(bashrc.delete(), "could not stage the missing .bashrc")

        FirstRunSetup(context).repairTruncatedSetupFiles()

        assertTrue(bashrc.isFile, "a deleted .bashrc was left missing, as it was before")
        val written = bashrc.readText()
        assertTrue(written.contains("export PROJECTS_DIR"), "the recreated file is not the one we write")
        assertTrue(written.contains(currentMarker), "the recreated file has no prompt block")
    }

    /**
     * And a failed recreate leaves the path absent rather than half a file, so
     * the next launch enters the same branch again. Same contract the two
     * rewrites above have, reached through the same blocked temporary path.
     */
    @Test
    fun `a blocked recreate leaves nothing behind and heals on the next launch`() {
        assertTrue(bashrc.delete(), "could not stage the missing .bashrc")
        val blocker = blockTheWrite()

        FirstRunSetup(context).repairTruncatedSetupFiles()

        assertFalse(bashrc.exists(), "a failed recreate left a file the appenders would extend")

        blocker.close()
        FirstRunSetup(context).repairTruncatedSetupFiles()

        assertTrue(
            bashrc.readText().contains("export PROJECTS_DIR"),
            "the install did not heal once there was room to write",
        )
    }

    @Test
    fun `a healthy bashrc is left exactly as it is`() {
        // The control. Without it every assertion above would also hold for a
        // repair that had stopped doing anything.
        val before = bashrc.readText()

        FirstRunSetup(context).repairTruncatedSetupFiles()

        assertEquals(before, bashrc.readText(), "the repair rewrote a file that was fine")
    }

    private fun createBashrc() {
        FirstRunSetup::class.java
            .getDeclaredMethod("createBashrc")
            .apply { isAccessible = true }
            .invoke(FirstRunSetup(context))
    }

    @Test
    fun `writes the shell configuration on a first run`() {
        bashrc.delete()

        createBashrc()

        assertTrue(bashrc.isFile, "no .bashrc was written")
        assertTrue(bashrc.readText().contains("export PROJECTS_DIR"), "the file is not the one we write")
    }

    /**
     * The first-run write is not like the three above it, and the difference is
     * which loop gets to try again.
     *
     * Those three run from SplashActivity on every launch, so a failure heals by
     * itself next time. This one runs only inside `runSetupLocked`, whose
     * `markSetupComplete()` sits at the end of the same try block, and
     * `isFirstRun()` is keyed on versionName or versionCode -- so a failure that
     * merely logs lets setup be certified with no .bashrc at all, and nothing
     * writes one until the app updates. The every-launch repairs cannot fill the gap
     * either: `createNpmWrappers`, `ensureToolchainEnvSourcing` and
     * `ensurePromptFix` all open with `if (bashrc.exists())`, so with the file
     * absent all three no-op forever too.
     *
     * Failing loudly reaches `runSetupLocked`'s catch, which SplashActivity
     * turns into an error screen with a Retry button. Atomicity is what makes
     * that retry worth pressing: the file is absent rather than truncated, so
     * the retry's own `if (!bashrc.exists())` is true and it writes a complete
     * one. On main the truncated file satisfied that guard and the retry skipped
     * it, so neither half alone produces a working shell.
     */
    @Test
    fun `a failed first-run write leaves nothing behind and fails loudly`() {
        bashrc.delete()
        blockTheWrite()

        val thrown = assertThrows(InvocationTargetException::class.java) { createBashrc() }

        assertTrue(
            thrown.cause is IOException,
            "the failure must reach runSetupLocked's catch so markSetupComplete is skipped; " +
                "it surfaced as ${thrown.cause}",
        )
        assertFalse(
            bashrc.exists(),
            "a truncated .bashrc was left behind; the retry's own exists() guard would skip it",
        )
    }
}
