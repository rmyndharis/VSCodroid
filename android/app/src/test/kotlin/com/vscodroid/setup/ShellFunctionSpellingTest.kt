package com.vscodroid.setup

import android.content.Context
import android.content.pm.ApplicationInfo
import com.vscodroid.util.Environment
import com.vscodroid.util.Logger
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import org.junit.jupiter.params.provider.ValueSource
import java.io.File

/**
 * A person's alias of a command must not stop this app's wrappers, or the rest of `.bashrc`, from being read.
 *
 * Interactive bash expands an alias at the command position before it reads the name of a function definition,
 * so after `alias npm='npm --no-fund'` the line `npm() {` is a syntax error and bash stops reading the file: the
 * toolchain environment, the prompt and every block after it are never run, with a message the person has no
 * way to connect to the alias. `function npm {` is not expanded, and neither is anything else in the app's blocks
 * that could be: an alias is also expanded in a function's body when the function is defined, so `pip3` calls
 * `\pip`, which an `alias pip=pip3` cannot reach.
 *
 * Every one of these runs a real interactive bash (see [interactiveBash]); the first three are the failure and
 * its fix, the rest are what a `.bashrc` that releases before this one wrote does when this one reads it.
 */
class ShellFunctionSpellingTest {

    @TempDir
    lateinit var filesDir: File

    private lateinit var context: Context
    private lateinit var bashrc: File
    private val home get() = File(filesDir, "home")

    @BeforeEach
    fun setUp() {
        mockkObject(Logger)
        every { Logger.d(any(), any()) } just Runs
        every { Logger.i(any(), any()) } just Runs
        every { Logger.w(any(), any()) } just Runs
        every { Logger.w(any(), any(), any()) } just Runs
        every { Logger.e(any(), any(), any()) } just Runs

        context = mockk(relaxed = true)
        every { context.filesDir } returns filesDir
        every { context.applicationInfo } returns ApplicationInfo().apply {
            nativeLibraryDir = "/data/app/~~hash==/com.vscodroid-hash==/lib/arm64"
        }
        every { context.getExternalFilesDir(null) } returns File(filesDir, "external")

        bashrc = File(filesDir, "home/.bashrc")
        bashrc.parentFile?.mkdirs()
        val cli = File(filesDir, "usr/lib/node_modules/npm/bin/npm-cli.js")
        cli.parentFile?.mkdirs()
        cli.writeText("// npm")
    }

    @AfterEach
    fun tearDown() = unmockkAll()

    private val aliases = """
        alias npm='npm --no-fund'
        alias npx='npx --yes'
        alias pip=pip3
        alias claude='claude --verbose'
        alias ssh='ssh -v'
        alias scp='scp -r'
        alias sftp='sftp -C'
    """.trimIndent() + "\n"

    private val functionNames = listOf(
        "npm", "npx", "pip", "pip3", "claude", "ssh", "scp", "sftp",
        "__vscodroid_symlink_note", "__vscodroid_pip_explain",
    )

    /** A stand-in `python3` that answers every call with a marker line, found before any real one. */
    private fun fakePython(): File {
        val bin = File(filesDir, "fakebin").apply { mkdirs() }
        File(bin, "python3").apply {
            writeText("#!/bin/sh\necho MARK:PYTHON3-CALLED\n")
            setExecutable(true)
        }
        return bin
    }

    private fun bytes(text: String) = text.toByteArray(Charsets.ISO_8859_1)

    private fun latin1(file: File) = String(file.readBytes(), Charsets.ISO_8859_1)

    // -- the failure, and the fix -------------------------------------------------------------------------

    /** The premise itself: the old spelling under an alias, in a real bash. If this stops failing, the rest proves nothing. */
    @Test
    fun `the old spelling stops the file at an alias of its own name`() {
        val rc = File(filesDir, "old.sh")
        rc.writeText("alias npm='npm --no-fund'\nnpm() { echo wrapped; }\necho MARK:END-OF-RCFILE\n")

        val (_, out) = interactiveBash(rc, "exit\n", filesDir, home)

        assertTrue(out.contains("syntax error"), "the premise no longer holds, an alias does not break `npm() {`: $out")
        assertFalse(out.contains("MARK:END-OF-RCFILE"), "bash read on past the syntax error: $out")
    }

    @Test
    fun `an alias of every wrapper's name does not stop the file being read`() {
        bashrc.writeText(aliases)

        FirstRunSetup(context).createNpmWrappers()
        bashrc.appendText("echo MARK:END-OF-RCFILE\n")
        val (_, out) = interactiveBash(
            bashrc, "declare -F ${functionNames.joinToString(" ")}\nexit\n", filesDir, home,
        )

        assertFalse(out.contains("syntax error"), "an alias made a definition a syntax error: $out")
        assertTrue(out.contains("MARK:END-OF-RCFILE"), "bash stopped reading .bashrc before its end: $out")
        val defined = out.lines().map { it.trim() }.filter { it in functionNames }.toSet()
        assertEquals(functionNames.toSet(), defined, "a wrapper is not defined under an alias of its name: $out")
    }

    /**
     * `alias pip=pip3` is a line in a great many dotfiles. The wrapper for `pip3` calls `pip`, and an alias is
     * expanded in the body of a function when it is defined, so that call used to be a call of `pip3` and
     * recursed until bash gave up. Measured with bash 3.2 and 5.2: no output at all, then "maximum function
     * nesting level exceeded".
     */
    @Test
    fun `pip3 does not call itself under an alias of pip`() {
        bashrc.writeText("alias pip=pip3\n")
        FirstRunSetup(context).createNpmWrappers()

        val (_, out) = interactiveBash(
            bashrc, "FUNCNEST=40\npip --version\necho MARK:status=\$?\nexit\n", filesDir, home, listOf(fakePython()),
        )

        assertFalse(out.contains("nesting level"), "pip3 called itself through the alias: $out")
        assertEquals(1, out.lines().count { it.trim() == "MARK:PYTHON3-CALLED" }, "pip did not reach python3 exactly once: $out")
        assertTrue(out.contains("MARK:status=0"), "pip through the alias did not succeed: $out")
    }

    @Test
    fun `no block this app writes carries the spelling an alias breaks`() {
        FirstRunSetup(context).createBashEnvFile()
        File(Environment.getBashEnvPath(context)).readText().let {
            assertFalse(OLD_SPELLED_DEFINITION.containsMatchIn(it), "bash-env.sh has a `name() {` definition:\n$it")
        }

        bashrc.writeText(FirstRunSetup(context).bashrcText())
        FirstRunSetup(context).createNpmWrappers()
        FirstRunSetup(context).ensurePromptFix()
        val written = bashrc.readText()
        assertFalse(OLD_SPELLED_DEFINITION.containsMatchIn(written), "a new .bashrc has a `name() {` definition:\n$written")
    }

    // -- what the old blocks become ----------------------------------------------------------------------

    @Test
    fun `the blocks this app writes now are the frozen ones of the last release, respelled`() {
        assertEquals(npmBashFunctions(), modernizeBlock(LEGACY_NPM_V1_2))
        assertEquals(pipBashFunctions(), modernizeBlock(LEGACY_PIP_V1_6))
        assertEquals(claudeBashFunction(), modernizeBlock(LEGACY_CLAUDE_V1_4))
        assertTrue(modernizeBlock(LEGACY_SSH_V1_7).contains("function ssh {"), "ssh is not respelled")
        assertEquals(
            String(PROMPT_BLOCK.toByteArray(), Charsets.ISO_8859_1),
            LEGACY_PROMPT_BLOCK_V3
                .replace("__vscodroid_prompt() {", "function __vscodroid_prompt {")
                .replace("prompt v3", "prompt v4"),
            "the prompt block differs from the frozen v3 by more than its spelling and its version",
        )
    }

    @ParameterizedTest
    @MethodSource("blocks")
    fun `a block an earlier release wrote comes to the new spelling once and nothing around it moves`(index: Int) {
        val block = LEGACY_FUNCTION_BLOCKS[index]
        val before = "# my own setup\nalias ll='ls -la'\n"
        val after = "export PATH=\"\$HOME/bin:\$PATH\"\n"
        bashrc.writeBytes(bytes(before + block + after))

        FirstRunSetup(context).createNpmWrappers()

        val written = latin1(bashrc)
        assertTrue(
            written.startsWith(before + modernizeBlock(block) + after),
            "block $index was not respelled in place, or something around it changed:\n$written",
        )
        assertFalse(
            OLD_SPELLED_DEFINITION.containsMatchIn(written),
            "block $index left a `name() {` definition behind:\n$written",
        )

        val once = bashrc.readBytes()
        FirstRunSetup(context).createNpmWrappers()
        assertTrue(once.contentEquals(bashrc.readBytes()), "a second launch changed the file again")
    }

    /**
     * Exact text only. A block the person changed, in a character or in the line ends, is theirs: it matches
     * nothing, stays as written, and so does everything around it. That leaves `name() {` in it, which an alias
     * would still break, and is the price of never rewriting what a person edited.
     */
    @ParameterizedTest
    @MethodSource("blocks")
    fun `a block the person changed is left exactly as they wrote it`(index: Int) {
        val block = LEGACY_FUNCTION_BLOCKS[index]
        val before = "# my own setup\n"
        val after = "alias after='1'\n"
        val variants = mapOf(
            "a word in a comment" to block.replaceFirst("# ", "# my note "),
            "line ends of a Windows editor" to block.replace("\n", "\r\n"),
            "a space at the end of every line" to block.replace("\n", " \n"),
            "one line less" to block.lines().drop(3).joinToString("\n"),
        )
        for ((what, edited) in variants) {
            assertTrue(edited != block, "the variant ($what) is not a change")
            bashrc.writeBytes(bytes(before + edited + after))

            FirstRunSetup(context).createNpmWrappers()

            assertTrue(
                latin1(bashrc).startsWith(before + edited + after),
                "block $index was rewritten although the person had changed it ($what):\n${latin1(bashrc)}",
            )
        }
    }

    // -- one name, two spellings, and the guards that count them ----------------------------------------------

    @Test
    fun `a block in the new spelling is not appended again, and a second block of the same name does not appear`() {
        bashrc.writeText("# mine\n")
        val setup = FirstRunSetup(context)

        setup.createNpmWrappers()
        val once = bashrc.readText()
        setup.createNpmWrappers()

        assertEquals(once, bashrc.readText(), "every launch appends the blocks again")
        for (name in listOf("npm", "npx", "pip", "pip3", "claude", "ssh", "scp", "sftp")) {
            assertEquals(1, once.windowed("function $name {".length).count { it == "function $name {" }, "$name is defined once")
        }
    }

    /** A person's own definition, in any spelling, beside a block of ours in the old one. */
    @ParameterizedTest
    @ValueSource(
        strings = [
            "pip() { echo mine; }", "pip () { echo mine; }", "function pip { echo mine; }", "function pip() { echo mine; }",
        ],
    )
    fun `a pip function of the person's is not replaced beside an old block`(definition: String) {
        bashrc.writeBytes(bytes(LEGACY_PIP_V1_6 + definition + "\n"))

        FirstRunSetup(context).createNpmWrappers()

        val written = latin1(bashrc)
        assertTrue(written.startsWith(modernizeBlock(LEGACY_PIP_V1_6) + definition + "\n"), "the old block or the person's line moved:\n$written")
        assertEquals(1, written.windowed("# pip/pip3: shell functions.".length).count { it == "# pip/pip3: shell functions." }, "a pip block was appended after the person's own pip:\n$written")
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "claude() { echo mine; }", "claude () { echo mine; }", "function claude { echo mine; }", "function claude() { echo mine; }",
        ],
    )
    fun `a claude function of the person's is not replaced`(definition: String) {
        bashrc.writeText("$definition\n")

        FirstRunSetup(context).createNpmWrappers()

        assertFalse(bashrc.readText().contains("libclaude-launch.so"), "a block was appended after the person's own claude:\n${bashrc.readText()}")
    }

    @Test
    fun `an old claude block is respelled and no second one is appended`() {
        bashrc.writeBytes(bytes(LEGACY_CLAUDE_V1_4))

        FirstRunSetup(context).createNpmWrappers()

        val written = latin1(bashrc)
        assertEquals(1, written.windowed("function claude {".length).count { it == "function claude {" })
        assertFalse(written.contains("claude() {"))
    }

    // -- a .bashrc as the last release left it ----------------------------------------------------------------

    @Test
    fun `a bashrc as v1_11_0 left it is brought to the new spelling in one launch and stays put`() {
        bashrc.writeBytes(
            stockWith(LEGACY_PROMPT_BLOCK_V3) + bytes(LEGACY_NPM_V1_2 + LEGACY_PIP_V1_6 + LEGACY_CLAUDE_V1_4 + LEGACY_SSH_V1_7),
        )

        fun launch() {
            val setup = FirstRunSetup(context)
            setup.createNpmWrappers()
            setup.ensurePromptFix()
        }
        launch()
        val once = bashrc.readBytes()
        launch()

        assertTrue(once.contentEquals(bashrc.readBytes()), "a second launch changed the file")
        val written = bashrc.readText()
        assertFalse(OLD_SPELLED_DEFINITION.containsMatchIn(written), "a `name() {` definition is left:\n$written")
        assertTrue(written.contains("# >>> vscodroid prompt v4 >>>") && !written.contains("prompt v3"), "the prompt is not v4")
        for (name in listOf("npm", "npx", "pip", "pip3", "claude", "ssh", "scp", "sftp", "__vscodroid_prompt")) {
            assertEquals(
                1, written.windowed("function $name {".length).count { it == "function $name {" },
                "$name is not defined exactly once after the migration",
            )
        }
        assertTrue(written.contains("export PROJECTS_DIR="), "what the migration does not own was lost")

        // And the whole file reads in a bash that has an alias of every name in it, to its last line.
        val rc = File(filesDir, "with-aliases.sh")
        rc.writeText(aliases + "\n" + written.replace("cd \"\$PROJECTS_DIR\" 2>/dev/null || true", "true") + "echo MARK:END-OF-RCFILE\n")
        val (_, out) = interactiveBash(rc, "exit\n", filesDir, home)
        assertFalse(out.contains("syntax error"), out)
        assertTrue(out.contains("MARK:END-OF-RCFILE"), "the migrated .bashrc is not read to its end under aliases: $out")
    }

    // -- the prompt block ------------------------------------------------------------------------------------

    /** The `.bashrc` a fresh install of an earlier release wrote: the stock text, with that release's prompt block in it. */
    private fun stockWith(block: String): ByteArray {
        val text = String(block.toByteArray(Charsets.ISO_8859_1), Charsets.UTF_8)
        return FirstRunSetup(context).bashrcText().replace(PROMPT_BLOCK, text).toByteArray()
    }

    /** Every prompt block that carried a version marker before the current one: v1.1.0, v1.2.0 to v1.4.0 and v1.5.0 to v1.11.0. */
    @ParameterizedTest
    @MethodSource("promptBlocks")
    fun `a prompt block an earlier release wrote comes to v4 exactly, once, and nothing else in the file moves`(index: Int) {
        val mine = "alias mine='1'\n".toByteArray()
        bashrc.writeBytes(stockWith(LEGACY_PROMPT_BLOCKS[index]) + mine)

        FirstRunSetup(context).ensurePromptFix()

        assertEquals(
            FirstRunSetup(context).bashrcText() + String(mine),
            bashrc.readText(),
            "the file is not the current stock text with the person's line after it (block $index)",
        )
        val once = bashrc.readBytes()
        FirstRunSetup(context).ensurePromptFix()
        assertTrue(once.contentEquals(bashrc.readBytes()), "a second launch changed the file")
    }

    @ParameterizedTest
    @MethodSource("promptBlocks")
    fun `a prompt block the person changed is left as they wrote it`(index: Int) {
        val original = String(stockWith(LEGACY_PROMPT_BLOCKS[index]))
        val edited = original.replace("\\[\\033[32m\\]", "\\[\\033[31m\\]")
        assertTrue(edited != original, "the edit is not a change")
        bashrc.writeText(edited)

        FirstRunSetup(context).ensurePromptFix()

        assertEquals(edited, bashrc.readText(), "the person's own prompt was replaced (block $index)")
    }

    companion object {
        @JvmStatic
        fun blocks(): List<Int> = LEGACY_FUNCTION_BLOCKS.indices.toList()

        @JvmStatic
        fun promptBlocks(): List<Int> = LEGACY_PROMPT_BLOCKS.indices.toList()
    }
}
