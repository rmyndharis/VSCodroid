package com.vscodroid.setup

import org.junit.jupiter.api.Assumptions.assumeTrue
import java.io.File

/**
 * Runs `bash --rcfile [rcFile] -i` on this host, feeds it [input] on stdin one line at a time, and answers its
 * status and merged output.
 *
 * What it is for: aliases. They are expanded when a line is parsed, and only by an interactive shell, so `bash -c`
 * (one parse for the whole string) and `source` from a script never meet the failure a person's `alias npm=...` in
 * `.bashrc` causes. Reading the file as `--rcfile` and the later lines from stdin is the one shape that does what
 * a terminal does: the file defines the aliases, and each line typed afterwards is parsed with them in force.
 *
 * Bash writes a few lines of its own to stderr when stdin is not a terminal (`no job control`); tests look for
 * lines they print themselves, with a marker.
 */
internal fun interactiveBash(
    rcFile: File,
    input: String,
    workDir: File,
    home: File,
    extraPath: List<File> = emptyList(),
): Pair<Int, String> {
    assumeTrue(File("/bin/bash").canExecute(), "no /bin/bash on this host")
    val builder = ProcessBuilder("/bin/bash", "--rcfile", rcFile.path, "-i")
        .directory(workDir)
        .redirectErrorStream(true)
    builder.environment().apply {
        // Either of these makes a non-interactive bash read another file, and the others would add startup output.
        remove("BASH_ENV")
        remove("SSH_CLIENT")
        remove("SSH2_CLIENT")
        put("HOME", home.path)
        put("PS1", "")
        put("PROMPT_COMMAND", "")
        put("HISTFILE", "/dev/null")
        put("PATH", (extraPath.map { it.path } + (get("PATH") ?: "/usr/bin:/bin")).joinToString(File.pathSeparator))
    }
    val process = builder.start()
    process.outputStream.write(input.toByteArray())
    process.outputStream.flush()
    return finishTestProcess(process)
}

/** An old-spelling definition at the start of a line: `name() {`, the one an alias of `name` turns into a syntax error. */
internal val OLD_SPELLED_DEFINITION = Regex("""(?m)^\s*[A-Za-z_][A-Za-z0-9_.:@+-]*\(\)\s*\{""")
