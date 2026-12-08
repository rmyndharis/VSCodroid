package com.vscodroid.termux

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Takes Termux's answer to a command and notes it on the [TermuxRunBoard].
 *
 * Not exported: the only way in is the PendingIntent [TermuxSender] made for
 * one run, which Termux holds. What arrives was written by another app, so a
 * bundle that cannot be read is an answer with nothing in it and not a crash.
 */
internal class TermuxResultReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_RESULT) return
        // Reading any extra unpacks them all, Termux's with them: extras that cannot be read name no run.
        val id = try {
            intent.getLongExtra(EXTRA_RUN, NO_RUN)
        } catch (_: RuntimeException) {
            return
        }
        val result = try {
            val bundle = intent.getBundleExtra(TermuxResult.EXTRA_RESULT)
            if (bundle == null) {
                EMPTY
            } else {
                TermuxResult.read(
                    string = { bundle.getString(it) },
                    int = { if (bundle.containsKey(it)) bundle.getInt(it) else null },
                )
            }
        } catch (_: RuntimeException) {
            EMPTY
        }
        TermuxRuns.board.answer(id, result)
    }

    companion object {
        private const val ACTION_RESULT = "com.vscodroid.termux.RESULT"
        private const val EXTRA_RUN = "com.vscodroid.termux.RUN"
        private const val NO_RUN = -1L
        private val EMPTY = TermuxResult.read({ null }, { null })

        /** The intent Termux's answer to the run [id] comes back on. */
        fun intentFor(context: Context, id: Long): Intent =
            Intent(context, TermuxResultReceiver::class.java).setAction(ACTION_RESULT).putExtra(EXTRA_RUN, id)
    }
}
