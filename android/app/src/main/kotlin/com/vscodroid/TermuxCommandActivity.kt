package com.vscodroid

import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.appbar.MaterialToolbar
import com.vscodroid.termux.TermuxCommand
import com.vscodroid.termux.TermuxCommand.Refusal
import com.vscodroid.termux.TermuxResult
import com.vscodroid.termux.TermuxRunBoard.SendFailure
import com.vscodroid.termux.TermuxRunBoard.State
import com.vscodroid.termux.TermuxRuns
import com.vscodroid.termux.TermuxSender
import com.vscodroid.util.Logger
import com.vscodroid.util.drawBehindSystemBars

/**
 * Runs one command in the Termux app, for the person at the screen.
 *
 * The program, its arguments and the directory are typed here and nowhere
 * else. [com.vscodroid.bridge.AndroidBridge.openTermuxCommand] opens this
 * screen with its fields empty and passes nothing in, so a page, an extension
 * or an assistant can bring the screen up and cannot fill it or press its
 * button. A command leaves the app from one place, the Run button of the
 * question that shows it whole ([confirm]), and only through Termux's own
 * service ([TermuxSender]).
 *
 * Termux runs the command as itself and answers with the output and the exit
 * status, which are shown as plain text. The command and the answer live in
 * memory ([TermuxRuns]) until the app's process ends; nothing is written down.
 */
class TermuxCommandActivity : AppCompatActivity() {

    private val board get() = TermuxRuns.board
    private val handler = Handler(Looper.getMainLooper())
    private val expire = Runnable { render() }
    private var confirmDialog: AlertDialog? = null

    /** Whether Android has refused the permission request without showing it, so only the settings can grant it. */

    private lateinit var readiness: TextView
    private lateinit var readinessAction: Button
    private lateinit var program: EditText
    private lateinit var arguments: EditText
    private lateinit var directory: EditText
    private lateinit var run: Button
    private lateinit var stop: Button
    private lateinit var status: TextView
    private lateinit var output: TextView

    /** What is typed but not sendable, shown until the next press. */
    private var refusal: Refusal? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        // Before super.onCreate(), as the call it replaces required.
        drawBehindSystemBars()
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_termux_command)
        padForBarsAndKeyboard(findViewById(R.id.termuxRoot))

        findViewById<MaterialToolbar>(R.id.toolbar).setNavigationOnClickListener { finish() }
        readiness = findViewById(R.id.termuxReadiness)
        readinessAction = findViewById(R.id.termuxReadinessAction)
        program = findViewById(R.id.termuxProgram)
        arguments = findViewById(R.id.termuxArguments)
        directory = findViewById(R.id.termuxDirectory)
        run = findViewById(R.id.termuxRun)
        stop = findViewById(R.id.termuxStop)
        status = findViewById(R.id.termuxStatus)
        output = findViewById(R.id.termuxOutput)

        run.setOnClickListener { onRunPressed() }
        stop.setOnClickListener { board.stopWaiting() }
        readinessAction.setOnClickListener { onReadinessAction() }
    }

    override fun onResume() {
        super.onResume()
        board.onChange = { render() }
        render()
    }

    override fun onPause() {
        board.onChange = null
        handler.removeCallbacks(expire)
        super.onPause()
    }

    override fun onDestroy() {
        confirmDialog?.dismiss()
        super.onDestroy()
    }

    /**
     * The root keeps clear of the bars, the cutout and the keyboard. The window
     * is drawn edge to edge, so the keyboard resizes nothing by itself and the
     * lower fields would sit under it.
     */
    private fun padForBarsAndKeyboard(root: View) {
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime()
            )
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        ViewCompat.requestApplyInsets(root)
    }

    private enum class Readiness { READY, NOT_INSTALLED, NO_PERMISSION }

    private fun readiness(): Readiness {
        val installed = try {
            packageManager.getPackageInfo(TermuxCommand.TERMUX_PACKAGE, 0)
            true
        } catch (_: PackageManager.NameNotFoundException) {
            false
        }
        return when {
            !installed -> Readiness.NOT_INSTALLED
            ContextCompat.checkSelfPermission(this, TermuxCommand.PERMISSION_RUN_COMMAND) !=
                PackageManager.PERMISSION_GRANTED -> Readiness.NO_PERMISSION
            else -> Readiness.READY
        }
    }

    private fun onReadinessAction() {
        if (TermuxRuns.permissionOnlyInSettings) {
            try {
                startActivity(
                    Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.fromParts("package", packageName, null),
                    ),
                )
            } catch (e: ActivityNotFoundException) {
                Logger.w("TermuxCommandActivity", "App details settings screen unavailable: ${e.message}")
            }
        } else {
            ActivityCompat.requestPermissions(this, arrayOf(TermuxCommand.PERMISSION_RUN_COMMAND), REQUEST_PERMISSION)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_PERMISSION) return
        val granted = grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED
        // Refused, and Android will not show its question again: the settings are the way left.
        TermuxRuns.permissionOnlyInSettings = !granted &&
            !ActivityCompat.shouldShowRequestPermissionRationale(this, TermuxCommand.PERMISSION_RUN_COMMAND)
        render()
    }

    private fun onRunPressed() {
        refusal = null
        when (val parsed = TermuxCommand.parse(program.text.toString(), arguments.text.toString(), directory.text.toString())) {
            is TermuxCommand.Parsed.Refused -> refusal = parsed.why
            is TermuxCommand.Parsed.Command -> if (readiness() == Readiness.READY) confirm(parsed.command)
        }
        render()
    }

    /** Shows the command whole and sends it only if the person says so. */
    private fun confirm(command: TermuxCommand) {
        // What is sent, as it is sent: the program by its path, each argument on a line of its own.
        val arguments = command.arguments.joinToString(separator = System.lineSeparator())
        val question = getString(
            R.string.termux_confirm_message,
            command.program,
            arguments.ifEmpty { getString(R.string.termux_confirm_no_arguments) },
            command.workingDirectory ?: getString(R.string.termux_confirm_home),
        )
        confirmDialog?.dismiss()
        confirmDialog = AlertDialog.Builder(this)
            .setTitle(R.string.termux_confirm_title)
            .setMessage(question)
            .setPositiveButton(R.string.termux_run) { _, _ -> send(command) }
            .setNegativeButton(android.R.string.cancel, null)
            .setOnDismissListener { confirmDialog = null }
            .show()
    }

    private fun send(command: TermuxCommand) {
        val id = board.begin(command) ?: return
        // What becomes of the command is said under the fields, which is where the keyboard is.
        WindowCompat.getInsetsController(window, status).hide(WindowInsetsCompat.Type.ime())
        TermuxSender.send(applicationContext, command, id)?.let { (why, detail) -> board.notSent(id, why, detail) }
    }

    private fun render() {
        handler.removeCallbacks(expire)
        // Ends a wait that has lasted too long, and comes back when one still running would.
        board.expire()?.let { handler.postDelayed(expire, it) }

        val ready = readiness()
        val state = board.state
        val waiting = state is State.Waiting

        readiness.visibility = if (ready == Readiness.READY) View.GONE else View.VISIBLE
        readinessAction.visibility = if (ready == Readiness.NO_PERMISSION) View.VISIBLE else View.GONE
        when (ready) {
            Readiness.READY -> Unit
            Readiness.NOT_INSTALLED -> readiness.setText(R.string.termux_not_installed)
            Readiness.NO_PERMISSION -> {
                readiness.setText(
                    if (TermuxRuns.permissionOnlyInSettings) R.string.termux_permission_refused else R.string.termux_permission_needed
                )
                readinessAction.setText(
                    if (TermuxRuns.permissionOnlyInSettings) R.string.termux_permission_settings else R.string.termux_permission_allow
                )
            }
        }

        run.isEnabled = ready == Readiness.READY && !waiting
        run.alpha = if (run.isEnabled) 1f else DISABLED_ALPHA
        stop.visibility = if (waiting) View.VISIBLE else View.GONE

        val refused = refusal
        val (line, text) = when {
            refused != null -> getString(refusalText(refused)) to null
            else -> describe(state)
        }
        status.visibility = if (line == null) View.GONE else View.VISIBLE
        status.text = line
        output.visibility = if (text.isNullOrEmpty()) View.GONE else View.VISIBLE
        output.text = text
    }

    /** The line that says what became of the command, and what Termux sent back for it. */
    private fun describe(state: State): Pair<String?, String?> = when (state) {
        State.Idle -> null to null
        is State.Waiting -> getString(R.string.termux_waiting) to null
        is State.GaveUp ->
            getString(if (state.timedOut) R.string.termux_timed_out else R.string.termux_gave_up) to null
        is State.NotSent -> when (state.why) {
            SendFailure.NO_SERVICE -> getString(R.string.termux_not_sent_no_service)
            SendFailure.DENIED -> getString(R.string.termux_not_sent_denied, state.detail.orEmpty())
        } to null
        is State.Answered -> {
            val result = state.result
            val line = when {
                // Termux's number for "no error" is not one to show: a refusal that came with a message alone has none.
                result.failed && (result.errorCode ?: TermuxResult.NO_ERROR) == TermuxResult.NO_ERROR ->
                    getString(R.string.termux_error_unnumbered)
                result.failed -> getString(R.string.termux_error, result.errorCode ?: TermuxResult.NO_ERROR)
                result.exitCode != null -> getString(R.string.termux_exit_status, result.exitCode)
                else -> getString(R.string.termux_no_exit_status)
            }
            line to outputOf(result)
        }
    }

    private fun outputOf(result: TermuxResult): String = buildString {
        result.errorMessage?.let { appendLine(it).appendLine() }
        if (result.stdout.isNotEmpty() || result.stdoutCut > 0) {
            appendLine(getString(R.string.termux_output_heading))
            appendLine(result.stdout.trimEnd('\n'))
            if (result.stdoutCut > 0) appendLine(getString(R.string.termux_output_cut))
            appendLine()
        }
        if (result.stderr.isNotEmpty() || result.stderrCut > 0) {
            appendLine(getString(R.string.termux_errors_heading))
            appendLine(result.stderr.trimEnd('\n'))
            if (result.stderrCut > 0) appendLine(getString(R.string.termux_output_cut))
        }
    }.trimEnd()

    private fun refusalText(why: Refusal): Int = when (why) {
        Refusal.NO_PROGRAM -> R.string.termux_refused_no_program
        Refusal.PROGRAM_NOT_A_PATH -> R.string.termux_refused_program_path
        Refusal.DIRECTORY_NOT_A_PATH -> R.string.termux_refused_directory_path
        Refusal.UNUSABLE_CHARACTER -> R.string.termux_refused_character
        Refusal.TOO_LONG -> R.string.termux_refused_too_long
        Refusal.TOO_MANY_ARGUMENTS -> R.string.termux_refused_too_many
    }

    private companion object {
        const val REQUEST_PERMISSION = 1
        const val DISABLED_ALPHA = 0.4f
    }
}
