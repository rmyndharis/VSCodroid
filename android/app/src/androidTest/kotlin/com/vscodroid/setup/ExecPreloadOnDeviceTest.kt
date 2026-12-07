package com.vscodroid.setup

import android.content.Context
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.vscodroid.util.Environment
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException

/**
 * That the exec interceptor lets a shell start what the app itself is forbidden
 * to run, and that the patches carried on it hold on this device.
 *
 * Same question as [ExecTrampolineOnDeviceTest], asked of the other mechanism.
 * SELinux denies `execute_no_trans` on `app_data_file`, so nothing under
 * `filesDir` can be execve'd whatever its mode; a shell that has
 * `libtermux-exec.so` preloaded catches the exec and starts the file through
 * `/system/bin/linker64`, which the same policy permits. Only a process running
 * as the app can ask that: `adb shell run-as` runs in a domain that may execute
 * files this one may not, so it reports success for a binary that fails here.
 *
 * The CONTROL is asserted first and is not optional, for the reason the
 * trampoline suite gives: if a direct execve of the copied payload SUCCEEDS,
 * nothing is being denied on this device and every case below passes for a
 * reason that has nothing to do with the preload.
 *
 * The library is taken from the APK's assets into the probe directory rather
 * than from `usr/lib`, so the suite does not depend on first-run state, and it
 * is left at the mode the write gives it, 0600 under the app's umask, because
 * that is the mode the extraction leaves the real one in and what the linker
 * has to be able to map. The extracted library has loaded at that mode in real
 * terminals on API 33 and 36 emulators (2026-09-23), and this suite pins the
 * case; the linker's behaviour on a missing preload and P1 to P5 of
 * `scripts/termux-exec.patch` were measured on the same emulators,
 * 2026-09-22/23, with 755-mode copies of the library. P6 and the three cases
 * added on 2026-10-01 (the relative path, the linker started by hand and the
 * exec with no argv[0]) are recorded passing, with every other case of this
 * class, on an API 29 emulator on 2026-11-21; no run of them on a newer
 * release is recorded. The three cases of P7, the options an exec-table row
 * carries for a file started by its path, are recorded passing with the rest
 * of this class on API 29 and 36 emulators on 2026-12-07, and the first of
 * them failing on a library built without P7.
 */
@RunWith(AndroidJUnit4::class)
class ExecPreloadOnDeviceTest {

    private lateinit var context: Context
    private lateinit var probeRoot: File
    private lateinit var payload: File
    private lateinit var preload: File

    @Before
    fun setUp() {
        context = InstrumentationRegistry.getInstrumentation().targetContext

        probeRoot = File(context.filesDir, "exec-preload-probe")
        probeRoot.deleteRecursively()
        probeRoot.mkdirs()

        val source = File(context.applicationInfo.nativeLibraryDir, "libmake.so")
        assertTrue("libmake.so is not in nativeLibraryDir, so there is nothing to run: $source", source.isFile)
        payload = File(probeRoot, "make")
        source.copyTo(payload, overwrite = true)
        assertTrue("could not mark the copied payload executable", payload.setExecutable(true, true))

        val asset = try {
            context.assets.open(Environment.EXEC_PRELOAD_ASSET)
        } catch (e: IOException) {
            null
        }
        assertNotNull(
            "${Environment.EXEC_PRELOAD_ASSET} is not in the APK. The APK was built without " +
                "scripts/build-termux-exec.sh having run, which ensureExecPreload() turns " +
                "into today's behaviour rather than a dead shell, so nothing else notices.",
            asset,
        )
        preload = File(probeRoot, "libtermux-exec.so")
        asset!!.use { input -> preload.outputStream().use { input.copyTo(it) } }
    }

    @After
    fun tearDown() {
        probeRoot.deleteRecursively()
    }

    /**
     * The control. A copy of a working binary, under filesDir, mode 0755, run by
     * absolute path with no preload. It must not start.
     */
    @Test
    fun a_payload_under_filesDir_cannot_be_executed_directly() {
        val result = run(listOf(payload.absolutePath, "--version"), emptyMap())

        assertNotEquals(
            "a binary under filesDir executed directly. SELinux is not denying " +
                "execve on this device, so every preload case beside this one " +
                "would pass whether or not the preload works. Output: ${result.second}",
            0, result.first,
        )
    }

    /**
     * The library is mapped into a system shell started with it, at mode 0600.
     * The shell's own maps, by its pid, rather than `/proc/self/maps`, which a
     * forked `cat` would read as its own.
     */
    @Test
    fun the_preload_loads_into_a_shell_started_with_it() {
        val result = sh("cat /proc/\$\$/maps", preloadEnv())

        assertEquals("the shell did not start: ${result.second}", 0, result.first)
        assertTrue(
            "the shell started without the library mapped, so nothing below it is intercepted",
            result.second.contains("libtermux-exec.so"),
        )
    }

    /** The subject. Same binary, same mode, same path, exec'd by a preloaded shell. */
    @Test
    fun a_preloaded_shell_runs_the_same_payload_by_absolute_path() {
        val result = sh("${payload.absolutePath} --version", preloadEnv())

        assertEquals("make did not run through the preload: ${result.second}", 0, result.first)
        assertTrue("something ran, but not GNU Make: ${result.second}", result.second.contains("GNU Make"))
    }

    /**
     * `./make` from the directory that holds it, the `./a.out` a user types.
     * The interceptor makes a relative path absolute with getcwd(), and the
     * kernel reports a directory under the app's data as
     * `/data/data/<package>` for user 0 rather than the `/data/user/0` that
     * filesDir names, so only the TERMUX_APP__LEGACY_DATA_DIR row lets it see
     * the file as the app's. Every absolute-path case here passes without that
     * row. With it unset, every relative exec of a filesDir ELF was refused
     * with 126 on API 33 and 36 emulators, 2026-09-22/23 (the note on the row
     * in `Environment.buildProcessEnvironment`); this case itself has not been
     * run without it. `pwd -P` puts the kernel's spelling into a failure
     * message.
     */
    @Test
    fun a_preloaded_shell_runs_the_payload_by_a_relative_path() {
        val result = sh("cd ${probeRoot.absolutePath} && pwd -P && ./make --version", preloadEnv())

        assertEquals("./make did not run through the preload: ${result.second}", 0, result.first)
        assertTrue("something ran, but not GNU Make: ${result.second}", result.second.contains("GNU Make"))
    }

    /**
     * A shebang script under filesDir. Without the preload the kernel answers
     * EACCES for the script's own inode before it reads the interpreter line;
     * with it the interceptor reads the line itself and starts the interpreter.
     */
    @Test
    fun a_script_under_filesDir_runs_from_a_preloaded_shell() {
        val script = script("sys_sh.sh", "#!/system/bin/sh\necho script-ok\n")

        val result = sh(script.absolutePath, preloadEnv())

        assertEquals("the script did not run: ${result.second}", 0, result.first)
        assertTrue("the script ran something else: ${result.second}", result.second.contains("script-ok"))
    }

    /**
     * `#!/bin/sh`, which is what git hooks, npm shims and every script written
     * off a Linux box carry. Android has a `/bin/sh`, through its `/bin` link
     * onto `/system/bin`, but the interceptor rewrites `/bin/sh` into the
     * prefix before the kernel sees it, and the prefix has no `sh`, so this
     * runs only through the patch's fallback to `/system/bin/sh`.
     */
    @Test
    fun a_script_naming_slash_bin_slash_sh_runs_from_a_preloaded_shell() {
        val script = script("bin_sh.sh", "#!/bin/sh\necho bin-sh-ok\n")

        val result = sh(script.absolutePath, preloadEnv())

        assertEquals("the script did not run: ${result.second}", 0, result.first)
        assertTrue("the script ran something else: ${result.second}", result.second.contains("bin-sh-ok"))
    }

    /**
     * A system binary keeps the preload for the program it starts. Upstream
     * strips `LD_PRELOAD` on every exec of a `/system` path, so `env`, the first
     * hop of every `#!/usr/bin/env` script, would start its target with no
     * interceptor and a filesDir target would be refused one hop later.
     */
    @Test
    fun a_system_binary_keeps_the_preload_for_what_it_starts() {
        val result = sh("/system/bin/env ${payload.absolutePath} --version", preloadEnv())

        assertEquals("env lost the preload before starting make: ${result.second}", 0, result.first)
        assertTrue("something ran, but not GNU Make: ${result.second}", result.second.contains("GNU Make"))
    }

    /**
     * A symlink under filesDir onto a binary outside it is started directly,
     * not through the linker. `usr/bin/node` and `usr/bin/bash` are that shape,
     * and a node started through the linker reports `linker64` as its own path,
     * which breaks everything that re-executes `process.execPath`. A link onto
     * the system shell stands in for them so the case needs no extracted tree.
     *
     * This case also passes with no preload at all, since the kernel follows
     * the link to a system file the app may exec, so it holds the direct start
     * against a regression to upstream's linker route and says nothing about
     * the library being present; the maps case is what shows it loaded.
     */
    @Test
    fun a_symlink_onto_a_system_binary_is_started_as_itself() {
        val link = File(probeRoot, "sh")
        val linked = run(listOf("/system/bin/ln", "-sf", "/system/bin/sh", link.absolutePath), emptyMap())
        assertEquals(linked.second, 0, linked.first)
        assertTrue("the link was not created", link.exists())

        // The linked shell's own exe, by its pid: `/proc/self/exe` would be the
        // forked readlink's.
        val result = sh("${link.absolutePath} -c 'readlink /proc/\$\$/exe'", preloadEnv())

        assertEquals("the linked shell did not start: ${result.second}", 0, result.first)
        val exe = result.second.trim()
        assertFalse("the shell was started through the linker and reports it as itself: $exe", exe.contains("linker"))
        assertTrue("the shell reports something other than a system path: $exe", exe.startsWith("/system/"))
    }

    /**
     * A program that starts the linker itself, `linker64 <payload>`, as the
     * exec trampoline and the toolchain launchers do, has the payload named in
     * TERMUX_EXEC__PROC_SELF_EXE where upstream stripped the variable, so a
     * payload that finds itself through it still can. The payload is a copy of
     * the system shell under filesDir, so it can print what it was given.
     */
    @Test
    fun a_linker_started_by_hand_names_its_payload_in_the_environment() {
        val shell = File(probeRoot, "shell")
        File("/system/bin/sh").copyTo(shell, overwrite = true)

        val result = sh(
            "/system/bin/linker64 ${shell.absolutePath} -c 'echo \"self=\$TERMUX_EXEC__PROC_SELF_EXE\"'",
            preloadEnv(),
        )

        assertEquals("the copied shell did not start through the linker: ${result.second}", 0, result.first)
        assertTrue(
            "the payload was not named to itself: ${result.second}",
            result.second.contains("self=${shell.absolutePath}"),
        )
    }

    /**
     * A file started by its path gets the options its exec-table row carries,
     * ahead of the caller's own, as the trampoline gives them to the same
     * program found by name. `$JAVA_HOME/bin/java` is the start this is for: a
     * Gradle wrapper, and every JVM that starts another, name Java that way,
     * and without the row's options the JVM took its home from Termux's prefix.
     *
     * GNU Make stands in for the launcher: a variable given on its command line
     * is an option it reports through `$(info)`, and of two it keeps the last,
     * as a JVM does with `-D`. So `first` shows the row's options arrived and
     * `second` that the caller's came after them.
     */
    @Test
    fun a_file_started_by_its_path_gets_the_options_of_its_table_row() {
        val result = sh("${payload.absolutePath} -f ${rowProbe().absolutePath} SECOND=from-the-caller", rowEnv(payload))

        assertEquals("make did not run through the preload: ${result.second}", 0, result.first)
        assertTrue(
            "the row's options did not reach the program ahead of the caller's: ${result.second}",
            result.second.contains("first=from-the-row second=from-the-caller"),
        )
    }

    /**
     * The control, and the rule that keeps a person's own program their own: a
     * row is about one file, so another file of the same name gets nothing. A
     * project can hold a `java` or a `make` of its own.
     */
    @Test
    fun another_file_of_the_same_name_gets_no_row_options() {
        val other = File(probeRoot, "project/make")
        other.parentFile!!.mkdirs()
        payload.copyTo(other, overwrite = true)
        assertTrue("could not mark the second payload executable", other.setExecutable(true, true))

        val result = sh("${other.absolutePath} -f ${rowProbe().absolutePath}", rowEnv(payload))

        assertEquals("make did not run through the preload: ${result.second}", 0, result.first)
        assertTrue(
            "a file the row is not about was given its options: ${result.second}",
            result.second.contains("first= second="),
        )
    }

    /**
     * The linker started by hand is left alone. That is what the trampoline and
     * the shell functions exec after adding the row's options themselves, so
     * adding them here as well would hand every such start its options twice.
     */
    @Test
    fun a_linker_started_by_hand_gets_no_row_options() {
        val result = sh(
            "/system/bin/linker64 ${payload.absolutePath} -f ${rowProbe().absolutePath} SECOND=from-the-caller",
            rowEnv(payload),
        )

        assertEquals("make did not start through the linker: ${result.second}", 0, result.first)
        assertTrue(
            "a start that names the linker itself was given the row's options: ${result.second}",
            result.second.contains("first= second=from-the-caller"),
        )
    }

    /**
     * A process that kept the preload but lost the prefix still reaches
     * `/system/bin/sh` for `/bin/sh`. The rows are split, LD_PRELOAD in the
     * terminal setting and the prefix in the server environment, so a child
     * that scrubs its environment can arrive in exactly this state.
     */
    @Test
    fun a_shell_without_the_prefix_still_finds_slash_bin_slash_sh() {
        val result = sh("/bin/sh -c 'echo no-prefix-ok'", preloadEnv() - "TERMUX__PREFIX")

        assertEquals("/bin/sh was not mapped with the prefix unset: ${result.second}", 0, result.first)
        assertTrue(result.second.contains("no-prefix-ok"))
    }

    /**
     * An exec with no argv[0] goes to the kernel as it stands, as it did with
     * no preload, so a payload under filesDir is refused rather than handed to
     * the linker. Linux accepts argc 0, and the rewrite sized the linker's argv
     * from argc: it wrote one pointer past the end and gave the linker no
     * program, which printed its usage and exited 0.
     *
     * No shell can make that call, so [ExecveWithArgv] makes it from Java under
     * `app_process`, through `Os.execve` into the libc `execve` the preload
     * replaces. The first run is the control: the same route with an ordinary
     * argv has to start the payload through the linker, or a refusal in the
     * second run would say nothing about the library.
     */
    @Test
    fun an_exec_with_no_argv0_is_refused_as_it_is_without_the_preload() {
        val control = execveFromJava(payload.absolutePath, "--version")
        assertTrue(
            "app_process did not start the payload through the preload, so this case " +
                "cannot speak for it: ${control.second}",
            control.second.contains("GNU Make"),
        )

        val result = execveFromJava()

        assertTrue(
            "an exec with no argv[0] was not refused the way the kernel refuses it: ${result.second}",
            result.second.contains("execve: EACCES"),
        )
    }

    /**
     * The failure shape every repair of the value has to keep in mind. Bionic
     * treats a preload name like a `DT_NEEDED`: one it cannot find aborts the
     * exec, the system shell included, with no warning mode. This is why the
     * value is a real file under filesDir and why the line is only ever written
     * once that file is there.
     */
    @Test
    fun a_preload_naming_a_missing_file_is_fatal_to_the_shell_itself() {
        val missing = File(probeRoot, "nope.so")
        val result = sh("echo ok", preloadEnv() + ("LD_PRELOAD" to missing.absolutePath))

        assertNotEquals("the shell started with a preload it cannot have loaded", 0, result.first)
        assertTrue(
            "the failure is not the linker's: ${result.second}",
            result.second.contains("CANNOT LINK EXECUTABLE"),
        )
    }

    /**
     * What a terminal exports: the library, and the three rows the server
     * environment carries for it, taken from the real composition so a renamed
     * row fails here rather than on a device.
     */
    private fun preloadEnv(): Map<String, String> =
        Environment.buildProcessEnvironment(context, 0).filterKeys { it.startsWith("TERMUX") } +
            ("LD_PRELOAD" to preload.absolutePath)

    /** A makefile that prints the two variables the row cases pass as options. */
    private fun rowProbe(): File =
        File(probeRoot, "row.mk").apply { writeText("\$(info first=\$(FIRST) second=\$(SECOND))\nall: ;\n") }

    /** [preloadEnv] with an exec table whose one row is about [target] and carries two options. */
    private fun rowEnv(target: File): Map<String, String> {
        val table = File(probeRoot, "toolchain-exec.tsv")
        table.writeText("${target.name}\t${target.absolutePath}\tFIRST=from-the-row\tSECOND=from-the-row\n")
        return preloadEnv() + ("VSCODROID_EXEC_TABLE" to table.absolutePath)
    }

    private fun script(name: String, body: String): File =
        File(probeRoot, name).apply {
            writeText(body)
            assertTrue("could not mark $name executable", setExecutable(true, true))
        }

    /** [command] as the system shell runs it, with exactly [env] added. */
    private fun sh(command: String, env: Map<String, String>): Pair<Int, String> =
        run(listOf("/system/bin/sh", "-c", command), env)

    /**
     * `execve(payload, argv, environ)` made by [ExecveWithArgv] in a process
     * started with the preload. The app's own APK joins the test APK on the
     * class path for the Kotlin runtime, which the test APK leaves to it.
     */
    private fun execveFromJava(vararg argv: String): Pair<Int, String> {
        val testApk = InstrumentationRegistry.getInstrumentation().context.packageCodePath
        return run(
            listOf(
                "/system/bin/app_process",
                "-Djava.class.path=$testApk:${context.packageCodePath}",
                "/system/bin",
                ExecveWithArgv::class.java.name,
                payload.absolutePath,
            ) + argv,
            preloadEnv(),
        )
    }

    /** Exit status and merged output of one command, run with exactly [env] added. */
    private fun run(command: List<String>, env: Map<String, String>): Pair<Int, String> {
        val builder = ProcessBuilder(command).redirectErrorStream(true)
        builder.environment().putAll(env)
        val process = try {
            builder.start()
        } catch (e: IOException) {
            // A refused execve arrives as an IOException from ProcessBuilder
            // rather than as a non-zero status, and for the control that is the
            // expected shape. Reported as 126, the status a shell gives for
            // "found but could not be executed".
            return 126 to (e.message ?: e.toString())
        }
        return finishTestProcess(process)
    }
}

/**
 * `execve(args[0], args[1..], environ)` from Java, which can pass an argv no
 * shell can write: an empty one. Run under `app_process` by
 * [ExecPreloadOnDeviceTest]; prints the errno's name when the exec is refused.
 */
object ExecveWithArgv {
    @JvmStatic
    fun main(args: Array<String>) {
        val env = System.getenv().map { (key, value) -> "$key=$value" }.toTypedArray()
        try {
            Os.execve(args[0], args.copyOfRange(1, args.size), env)
        } catch (e: ErrnoException) {
            println("execve: ${OsConstants.errnoName(e.errno)}")
            System.out.flush()
        }
    }
}
