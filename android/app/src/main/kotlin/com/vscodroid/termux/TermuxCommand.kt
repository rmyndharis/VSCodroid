package com.vscodroid.termux

/**
 * One command a person asked the Termux app to run: a program by its path, its
 * arguments one by one, and the directory to run it in.
 *
 * Termux runs it under its own user, through the service it documents for other
 * apps (`RunCommandService`), once the person has allowed that on both sides: the
 * `allow-external-apps` property in Termux, and the permission below for this app
 * in Android's settings. Nothing here reaches into Termux's files.
 *
 * The program and each argument travel as separate strings and no shell reads
 * them, so a space, a quote, a comma or a `;` in an argument is that character
 * and nothing more. The names of the action and its extras are Termux's own
 * (`TermuxConstants.RUN_COMMAND_SERVICE` in termux-app 0.118.3).
 */
internal data class TermuxCommand(
    val program: String,
    val arguments: List<String>,
    val workingDirectory: String?,
) {

    /** What goes into the intent, by extra name. The result's PendingIntent is added by the sender. */
    fun extras(): Map<String, Any> = buildMap {
        put(EXTRA_PATH, program)
        put(EXTRA_ARGUMENTS, arguments.toTypedArray())
        workingDirectory?.let { put(EXTRA_WORKDIR, it) }
        // No terminal session in Termux: the output comes back to the person who asked, here.
        put(EXTRA_BACKGROUND, true)
    }

    /** Why what was typed is not a command that can be sent. */
    enum class Refusal { NO_PROGRAM, PROGRAM_NOT_A_PATH, DIRECTORY_NOT_A_PATH, UNUSABLE_CHARACTER, TOO_LONG, TOO_MANY_ARGUMENTS }

    sealed interface Parsed {
        data class Command(val command: TermuxCommand) : Parsed
        data class Refused(val why: Refusal) : Parsed
    }

    companion object {
        const val TERMUX_PACKAGE = "com.termux"
        const val RUN_COMMAND_SERVICE = "com.termux.app.RunCommandService"
        const val ACTION_RUN_COMMAND = "com.termux.RUN_COMMAND"
        const val PERMISSION_RUN_COMMAND = "com.termux.permission.RUN_COMMAND"
        const val EXTRA_PATH = "com.termux.RUN_COMMAND_PATH"
        const val EXTRA_ARGUMENTS = "com.termux.RUN_COMMAND_ARGUMENTS"
        const val EXTRA_WORKDIR = "com.termux.RUN_COMMAND_WORKDIR"
        const val EXTRA_BACKGROUND = "com.termux.RUN_COMMAND_BACKGROUND"
        const val EXTRA_PENDING_INTENT = "com.termux.RUN_COMMAND_PENDING_INTENT"

        /**
         * Where Termux keeps its programs, for a program named without a path.
         * Another app's directory, spelled as Termux spells its own prefix: no
         * call on this app's Context can give it, which is what lint suggests.
         */
        @Suppress("SdCardPath")
        const val TERMUX_BIN = "/data/data/com.termux/files/usr/bin"

        const val MAX_ARGUMENTS = 64
        const val MAX_FIELD_CHARS = 4096

        /**
         * The command the three fields of the screen describe: the program, the
         * arguments one per line, and the directory, which may be empty for
         * Termux's home.
         *
         * A program named without a path is the one of that name in Termux's
         * `bin`. A line of the arguments is one argument exactly as typed, an
         * empty line included, except one empty line at the very end, which a
         * final Enter leaves.
         */
        fun parse(program: String, argumentLines: String, workingDirectory: String): Parsed {
            val name = program.trim()
            if (name.isEmpty()) return Parsed.Refused(Refusal.NO_PROGRAM)
            val path = when {
                name.startsWith("/") -> name
                '/' !in name -> "$TERMUX_BIN/$name"
                else -> return Parsed.Refused(Refusal.PROGRAM_NOT_A_PATH)
            }

            val directory = workingDirectory.trim().ifEmpty { null }
            if (directory != null && !directory.startsWith("/")) return Parsed.Refused(Refusal.DIRECTORY_NOT_A_PATH)

            val lines = argumentLines.replace("\r\n", "\n").split('\n')
            val arguments = if (lines.last().isEmpty()) lines.dropLast(1) else lines
            if (arguments.size > MAX_ARGUMENTS) return Parsed.Refused(Refusal.TOO_MANY_ARGUMENTS)

            val fields = listOfNotNull(path, directory) + arguments
            if (fields.any { '\u0000' in it }) return Parsed.Refused(Refusal.UNUSABLE_CHARACTER)
            if (fields.any { it.length > MAX_FIELD_CHARS }) return Parsed.Refused(Refusal.TOO_LONG)

            return Parsed.Command(TermuxCommand(path, arguments, directory))
        }
    }
}
