package com.vscodroid.termux

import com.vscodroid.termux.TermuxCommand.Parsed
import com.vscodroid.termux.TermuxCommand.Refusal
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test

/** What the Termux screen's three fields become, and what is sent to Termux for them. */
class TermuxCommandTest {

    private fun command(program: String, arguments: String = "", directory: String = ""): TermuxCommand =
        (TermuxCommand.parse(program, arguments, directory) as Parsed.Command).command

    private fun refusal(program: String, arguments: String = "", directory: String = ""): Refusal =
        (TermuxCommand.parse(program, arguments, directory) as Parsed.Refused).why

    @Test
    fun `a program named without a path is the one in Termux's bin`() {
        assertEquals("/data/data/com.termux/files/usr/bin/pkg", command(" pkg ").program)
        assertEquals("/system/bin/id", command("/system/bin/id").program)
    }

    @Test
    fun `a program that is neither a name nor an absolute path is refused`() {
        assertEquals(Refusal.NO_PROGRAM, refusal("   "))
        assertEquals(Refusal.PROGRAM_NOT_A_PATH, refusal("bin/pkg"))
        assertEquals(Refusal.PROGRAM_NOT_A_PATH, refusal("./run.sh"))
    }

    @Test
    fun `each line is one argument exactly as typed`() {
        val typed = listOf("two words", "it's \"quoted\"", "a,b,c", "; rm -rf ~ | \$(id) && `id` > out", "  kept spaces  ")
        assertEquals(typed, command("echo", typed.joinToString("\n")).arguments)
    }

    @Test
    fun `an empty line is an empty argument but a final Enter adds none`() {
        assertEquals(listOf("a", "", "b"), command("echo", "a\n\nb\n").arguments)
        assertEquals(listOf("a", ""), command("echo", "a\n\n").arguments)
        assertEquals(emptyList<String>(), command("echo", "").arguments)
        assertEquals(listOf("a", "b"), command("echo", "a\r\nb\r\n").arguments)
    }

    @Test
    fun `the directory is Termux's home when empty and an absolute path otherwise`() {
        assertEquals(null, command("pwd", directory = "  ").workingDirectory)
        assertEquals("/sdcard/Download", command("pwd", directory = " /sdcard/Download ").workingDirectory)
        assertEquals(Refusal.DIRECTORY_NOT_A_PATH, refusal("pwd", directory = "projects"))
    }

    @Test
    fun `a field with a NUL, a field too long and too many arguments are refused`() {
        assertEquals(Refusal.UNUSABLE_CHARACTER, refusal("echo", "a\u0000b"))
        assertEquals(Refusal.UNUSABLE_CHARACTER, refusal("/bin/e\u0000cho"))
        assertEquals(Refusal.TOO_LONG, refusal("echo", "x".repeat(TermuxCommand.MAX_FIELD_CHARS + 1)))
        assertEquals("x".repeat(TermuxCommand.MAX_FIELD_CHARS), command("echo", "x".repeat(TermuxCommand.MAX_FIELD_CHARS)).arguments.single())
        assertEquals(Refusal.TOO_MANY_ARGUMENTS, refusal("echo", List(TermuxCommand.MAX_ARGUMENTS + 1) { "a" }.joinToString("\n")))
        assertEquals(TermuxCommand.MAX_ARGUMENTS, command("echo", List(TermuxCommand.MAX_ARGUMENTS) { "a" }.joinToString("\n")).arguments.size)
    }

    @Test
    fun `the extras are Termux's own names and carry the arguments as an array`() {
        val extras = command("echo", "a b\nc", "/sdcard").extras()
        assertEquals("/data/data/com.termux/files/usr/bin/echo", extras["com.termux.RUN_COMMAND_PATH"])
        assertArrayEquals(arrayOf("a b", "c"), extras["com.termux.RUN_COMMAND_ARGUMENTS"] as Array<*>)
        assertEquals("/sdcard", extras["com.termux.RUN_COMMAND_WORKDIR"])
        assertEquals(true, extras["com.termux.RUN_COMMAND_BACKGROUND"])
        assertFalse(command("echo").extras().containsKey("com.termux.RUN_COMMAND_WORKDIR"))
        assertEquals("com.termux.app.RunCommandService", TermuxCommand.RUN_COMMAND_SERVICE)
        assertEquals("com.termux.RUN_COMMAND", TermuxCommand.ACTION_RUN_COMMAND)
        assertEquals("com.termux.permission.RUN_COMMAND", TermuxCommand.PERMISSION_RUN_COMMAND)
    }
}
