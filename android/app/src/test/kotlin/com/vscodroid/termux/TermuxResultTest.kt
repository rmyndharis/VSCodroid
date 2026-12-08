package com.vscodroid.termux

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** What is read from the bundle Termux answers with. */
class TermuxResultTest {

    private fun read(strings: Map<String, String?> = emptyMap(), ints: Map<String, Int> = emptyMap()): TermuxResult =
        TermuxResult.read({ strings[it] }, { ints[it] })

    @Test
    fun `a command that ran carries its output and its exit status and no error`() {
        val result = read(
            mapOf("stdout" to "hello\n", "stdout_original_length" to "6", "stderr" to "", "stderr_original_length" to "0", "errmsg" to null),
            mapOf("exitCode" to 3, "err" to -1),
        )
        assertEquals(TermuxResult("hello\n", "", 3, null, null, 0, 0), result)
        assertFalse(result.failed)
    }

    @Test
    fun `a request Termux refused carries its error and no exit status`() {
        val result = read(mapOf("errmsg" to "allow-external-apps is not set"), mapOf("err" to 2))
        assertEquals(null, result.exitCode)
        assertEquals(2, result.errorCode)
        assertEquals("allow-external-apps is not set", result.errorMessage)
        assertTrue(result.failed)
    }

    @Test
    fun `an error number alone and a message alone are both a refusal`() {
        assertTrue(read(ints = mapOf("err" to 2)).failed)
        assertTrue(read(strings = mapOf("errmsg" to "no")).failed)
        assertFalse(read(strings = mapOf("errmsg" to "  "), ints = mapOf("err" to -1)).failed)
    }

    @Test
    fun `what Termux left out of a stream is counted from the length it states`() {
        val result = read(mapOf("stdout" to "abc", "stdout_original_length" to "10", "stderr" to "xy", "stderr_original_length" to " 2 "))
        assertEquals(7, result.stdoutCut)
        assertEquals(0, result.stderrCut)
    }

    @Test
    fun `a bundle with nothing in it and lengths that are not numbers read as empty`() {
        assertEquals(TermuxResult("", "", null, null, null, 0, 0), read())
        assertEquals(0, read(mapOf("stdout" to "abc", "stdout_original_length" to "many")).stdoutCut)
        assertEquals(0, read(mapOf("stdout" to "abc", "stdout_original_length" to "1")).stdoutCut)
    }
}
