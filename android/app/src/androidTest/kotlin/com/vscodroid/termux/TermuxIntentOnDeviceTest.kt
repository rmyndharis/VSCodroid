package com.vscodroid.termux

import android.content.ComponentName
import android.os.Bundle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.vscodroid.termux.TermuxRunBoard.State
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The two ends of a command for Termux as Android itself holds them: the intent
 * that is sent, and the bundle the answer is read from.
 *
 * Neither needs Termux on the device. What Termux does with the intent is the
 * device checklist's rows, which need the app and a setting inside it.
 */
@RunWith(AndroidJUnit4::class)
class TermuxIntentOnDeviceTest {

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun command(program: String, arguments: String, directory: String): TermuxCommand =
        (TermuxCommand.parse(program, arguments, directory) as TermuxCommand.Parsed.Command).command

    @Test
    fun theIntentNamesTermuxsServiceAndCarriesEachArgumentWhole() {
        val arguments = listOf("-c", "two words", "it's \"quoted\"", "a,b,c", "; rm -rf ~ | \$(id) && `id` > out")
        val intent = TermuxSender.intentFor(command("sh", arguments.joinToString("\n"), "/sdcard/Download"), null)

        assertEquals(ComponentName("com.termux", "com.termux.app.RunCommandService"), intent.component)
        assertEquals("com.termux.RUN_COMMAND", intent.action)
        assertEquals("/data/data/com.termux/files/usr/bin/sh", intent.getStringExtra("com.termux.RUN_COMMAND_PATH"))
        assertArrayEquals(arguments.toTypedArray(), intent.getStringArrayExtra("com.termux.RUN_COMMAND_ARGUMENTS"))
        assertEquals("/sdcard/Download", intent.getStringExtra("com.termux.RUN_COMMAND_WORKDIR"))
        assertTrue(intent.getBooleanExtra("com.termux.RUN_COMMAND_BACKGROUND", false))
        // No answer was asked for here, and nothing else rides along.
        assertEquals(
            setOf(
                "com.termux.RUN_COMMAND_PATH", "com.termux.RUN_COMMAND_ARGUMENTS",
                "com.termux.RUN_COMMAND_WORKDIR", "com.termux.RUN_COMMAND_BACKGROUND",
            ),
            intent.extras?.keySet(),
        )
    }

    @Test
    fun theAnswerIsReadFromTermuxsBundleAndOnlyForTheRunWaitedOn() {
        val board = TermuxRuns.board
        val echo = command("echo", "a", "")
        val id = board.begin(echo)
        assertTrue("another command is being waited on in this process", id != null)
        id!!

        fun answer(run: Long, bundle: Bundle?) = TermuxResultReceiver().onReceive(
            context,
            TermuxResultReceiver.intentFor(context, run).apply { bundle?.let { putExtra("result", it) } },
        )

        // An answer to another run changes nothing.
        answer(id + 1, Bundle().apply { putInt("exitCode", 0) })
        assertTrue(board.state is State.Waiting)

        answer(
            id,
            Bundle().apply {
                putString("stdout", "a\n")
                putString("stdout_original_length", "2")
                putString("stderr", "")
                putString("stderr_original_length", "0")
                putInt("exitCode", 3)
                putInt("err", -1)
                putString("errmsg", null)
            },
        )
        assertEquals(State.Answered(echo, TermuxResult("a\n", "", 3, null, null, 0, 0)), board.state)

        // An answer with no bundle at all is an answer with nothing in it, not a crash.
        val second = board.begin(echo)!!
        answer(second, null)
        val empty = (board.state as State.Answered).result
        assertEquals(TermuxResult("", "", null, null, null, 0, 0), empty)
        assertFalse(empty.failed)
    }
}
