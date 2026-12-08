package com.vscodroid.termux

/**
 * The one command sent to Termux that this app is waiting on, and what became of
 * the last one.
 *
 * Kept in memory for the life of the process and nowhere else: a command and its
 * output may hold a path or a secret, so neither is written down. The screen
 * that shows it may be made again while Termux works (a turn of the phone), which
 * is why this is not the screen's own state.
 *
 * Read and changed on the main thread only: the screen and the receiver of
 * Termux's answer both run there.
 */
internal class TermuxRunBoard(firstId: Long = 0L, private val now: () -> Long) {

    sealed interface State {
        /** Nothing has been sent since the app started, or the last outcome was put away. */
        data object Idle : State

        /** Sent, and Termux has not answered. */
        data class Waiting(val id: Long, val command: TermuxCommand, val since: Long) : State

        /** Termux answered. */
        data class Answered(val command: TermuxCommand, val result: TermuxResult) : State

        /** The wait was ended here, by the person or by the clock. The command may still be running in Termux. */
        data class GaveUp(val command: TermuxCommand, val timedOut: Boolean) : State

        /** Android or Termux did not take the command, so nothing ran. */
        data class NotSent(val command: TermuxCommand, val why: SendFailure, val detail: String?) : State
    }

    /** Why a command did not leave this app. */
    enum class SendFailure { NO_SERVICE, DENIED }

    var state: State = State.Idle
        private set

    /** Told of every change, for the screen that is showing. */
    var onChange: (() -> Unit)? = null

    /**
     * The number of the last command. It starts where the process says, which is
     * later for every new process: Termux may still be holding the answer of a
     * command an earlier process sent, and that answer must not carry a number
     * this one hands out.
     */
    private var lastId = firstId

    /** Notes that [command] is about to be sent and returns the number its answer has to carry, or null while another is waited on. */
    fun begin(command: TermuxCommand): Long? {
        if (state is State.Waiting) return null
        val id = ++lastId
        set(State.Waiting(id, command, now()))
        return id
    }

    /** The answer to the command [id]. One for a command no longer waited on, or that comes after the limit, is dropped. */
    fun answer(id: Long, result: TermuxResult): Boolean {
        // The limit holds while no screen is up to end the wait, too.
        expire()
        val waiting = state as? State.Waiting ?: return false
        if (waiting.id != id) return false
        set(State.Answered(waiting.command, result))
        return true
    }

    /** The person does not want the answer any more. */
    fun stopWaiting() {
        val waiting = state as? State.Waiting ?: return
        set(State.GaveUp(waiting.command, timedOut = false))
    }

    /** The command [id] did not leave this app after all. */
    fun notSent(id: Long, why: SendFailure, detail: String?) {
        val waiting = state as? State.Waiting ?: return
        if (waiting.id == id) set(State.NotSent(waiting.command, why, detail))
    }

    /** Ends a wait that has lasted [WAIT_LIMIT_MS], and says how long is left of one that has not. */
    fun expire(): Long? {
        val waiting = state as? State.Waiting ?: return null
        val left = waiting.since + WAIT_LIMIT_MS - now()
        if (left > 0) return left
        set(State.GaveUp(waiting.command, timedOut = true))
        return null
    }

    private fun set(next: State) {
        state = next
        onChange?.invoke()
    }

    companion object {
        /** How long an answer is waited for. A package install can take minutes; nothing waits for ever. */
        const val WAIT_LIMIT_MS = 10 * 60 * 1000L
    }
}
