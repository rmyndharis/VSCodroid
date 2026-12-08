package com.vscodroid.termux

/**
 * What Termux answered for one command, read from the bundle its result carries
 * (`ResultSender.sendCommandResultDataWithPendingIntent` in termux-shared 0.118.3).
 *
 * Everything in it was written by another app and by the program that ran: it is
 * shown as plain text and nothing reads it for meaning.
 */
internal data class TermuxResult(
    val stdout: String,
    val stderr: String,
    /** The program's exit status. Absent when Termux did not run it. */
    val exitCode: Int?,
    /** Termux's own error for the request, when it has one: its number and what it says of it. */
    val errorCode: Int?,
    val errorMessage: String?,
    /** How many characters Termux left out of each stream to fit its answer. */
    val stdoutCut: Int,
    val stderrCut: Int,
) {
    /** Whether Termux refused the request or failed to run it, as opposed to the program ending with a status. */
    val failed: Boolean get() = errorCode != null

    companion object {
        /** The extra of the result intent that holds the bundle, and the bundle's keys. */
        const val EXTRA_RESULT = "result"
        const val KEY_STDOUT = "stdout"
        const val KEY_STDOUT_LENGTH = "stdout_original_length"
        const val KEY_STDERR = "stderr"
        const val KEY_STDERR_LENGTH = "stderr_original_length"
        const val KEY_EXIT_CODE = "exitCode"
        const val KEY_ERROR = "err"
        const val KEY_ERROR_MESSAGE = "errmsg"

        /** `Errno.ERRNO_SUCCESS` there, which is `Activity.RESULT_OK`. */
        const val NO_ERROR = -1

        /**
         * The result in a bundle, given how to read a string and a whole number
         * from it by key; each answers null for a key that is absent. The two
         * lengths arrive as strings.
         */
        fun read(string: (String) -> String?, int: (String) -> Int?): TermuxResult {
            val stdout = string(KEY_STDOUT).orEmpty()
            val stderr = string(KEY_STDERR).orEmpty()
            val code = int(KEY_ERROR)?.takeIf { it != NO_ERROR }
            val message = string(KEY_ERROR_MESSAGE)?.takeIf { it.isNotBlank() }
            return TermuxResult(
                stdout = stdout,
                stderr = stderr,
                exitCode = int(KEY_EXIT_CODE),
                // A message with no number is still a refusal.
                errorCode = code ?: message?.let { NO_ERROR },
                errorMessage = message,
                stdoutCut = cut(string(KEY_STDOUT_LENGTH), stdout),
                stderrCut = cut(string(KEY_STDERR_LENGTH), stderr),
            )
        }

        private fun cut(originalLength: String?, shown: String): Int =
            ((originalLength?.trim()?.toIntOrNull() ?: shown.length) - shown.length).coerceAtLeast(0)
    }
}
