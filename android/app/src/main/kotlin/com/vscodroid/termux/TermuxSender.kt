package com.vscodroid.termux

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.PendingIntentCompat
import com.vscodroid.termux.TermuxRunBoard.SendFailure
import com.vscodroid.util.Logger

/**
 * Hands a command to Termux's `RunCommandService`, and nothing else does.
 *
 * The intent names that service by package and class, so no other app can take
 * it, and Android delivers it only while this app holds Termux's permission.
 * There is no second route: a start that is refused is reported and the command
 * is not run some other way.
 */
internal object TermuxSender {

    private const val TAG = "TermuxSender"

    /** The intent that asks Termux to run [command] and to answer through [answer]. */
    fun intentFor(command: TermuxCommand, answer: PendingIntent?): Intent =
        Intent(TermuxCommand.ACTION_RUN_COMMAND).apply {
            setClassName(TermuxCommand.TERMUX_PACKAGE, TermuxCommand.RUN_COMMAND_SERVICE)
            for ((name, value) in command.extras()) {
                when (value) {
                    is String -> putExtra(name, value)
                    is Boolean -> putExtra(name, value)
                    is Array<*> -> putExtra(name, value.filterIsInstance<String>().toTypedArray())
                }
            }
            answer?.let { putExtra(TermuxCommand.EXTRA_PENDING_INTENT, it) }
        }

    /**
     * Sends [command] as the run [id]. Null when Android took it; otherwise why
     * it did not, with what Android said.
     */
    fun send(context: Context, command: TermuxCommand, id: Long): Pair<SendFailure, String?>? {
        // Termux adds its result to this intent, so it has to be changeable. It
        // names this app's own receiver, which is not exported, and is good once.
        // One left over under the same request code, from a process that is gone,
        // is cancelled and not handed out again: it carries that run's number.
        val answer = PendingIntentCompat.getBroadcast(
            context, id.toInt(), TermuxResultReceiver.intentFor(context, id),
            PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_CANCEL_CURRENT, true,
        )
        val failure = try {
            // Termux's service puts itself in the foreground as soon as it starts.
            if (context.startForegroundService(intentFor(command, answer)) == null) SendFailure.NO_SERVICE to null else null
        } catch (e: SecurityException) {
            SendFailure.DENIED to e.message
        } catch (e: IllegalStateException) {
            SendFailure.DENIED to e.message
        }
        if (failure != null) {
            answer?.cancel()
            Logger.w(TAG, "Termux did not get the command: ${failure.first}")
        }
        return failure
    }
}
