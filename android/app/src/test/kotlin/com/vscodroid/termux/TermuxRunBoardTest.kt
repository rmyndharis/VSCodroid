package com.vscodroid.termux

import com.vscodroid.termux.TermuxRunBoard.State
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** The wait for Termux's answer: one command at a time, and only its own answer ends it. */
class TermuxRunBoardTest {

    private var clock = 1_000L
    private val board = TermuxRunBoard { clock }
    private val echo = TermuxCommand("/bin/echo", listOf("a"), null)
    private val other = TermuxCommand("/bin/true", emptyList(), null)
    private val fine = TermuxResult("a\n", "", 0, null, null, 0, 0)

    @Test
    fun `nothing is waited on until a command begins`() {
        assertEquals(State.Idle, board.state)
        assertFalse(board.answer(1, fine))
        assertNull(board.expire())
        assertEquals(State.Idle, board.state)
    }

    @Test
    fun `the answer that carries the command's number ends the wait`() {
        val id = board.begin(echo)!!
        assertEquals(State.Waiting(id, echo, 1_000L), board.state)
        assertTrue(board.answer(id, fine))
        assertEquals(State.Answered(echo, fine), board.state)
    }

    @Test
    fun `a second command is not begun while one is waited on`() {
        val id = board.begin(echo)!!
        assertNull(board.begin(other))
        assertEquals(State.Waiting(id, echo, 1_000L), board.state)
    }

    @Test
    fun `an answer to another command, or to one given up, changes nothing`() {
        val first = board.begin(echo)!!
        assertFalse(board.answer(first + 1, fine))
        board.stopWaiting()
        assertEquals(State.GaveUp(echo, timedOut = false), board.state)
        assertFalse(board.answer(first, fine))
        assertEquals(State.GaveUp(echo, timedOut = false), board.state)

        val second = board.begin(other)!!
        assertNotEquals(first, second)
        assertFalse(board.answer(first, fine))
        assertEquals(State.Waiting(second, other, 1_000L), board.state)
    }

    @Test
    fun `the wait ends by itself at its limit and not before`() {
        board.begin(echo)
        clock += TermuxRunBoard.WAIT_LIMIT_MS - 1
        assertEquals(1L, board.expire())
        assertTrue(board.state is State.Waiting)
        clock += 1
        assertNull(board.expire())
        assertEquals(State.GaveUp(echo, timedOut = true), board.state)
    }

    @Test
    fun `a command that did not leave the app is not waited on`() {
        val id = board.begin(echo)!!
        board.notSent(id + 1, TermuxRunBoard.SendFailure.DENIED, "no")
        assertTrue(board.state is State.Waiting)
        board.notSent(id, TermuxRunBoard.SendFailure.DENIED, "no")
        assertEquals(State.NotSent(echo, TermuxRunBoard.SendFailure.DENIED, "no"), board.state)
        assertFalse(board.answer(id, fine))
        assertNull(board.expire())
    }

    @Test
    fun `an answer that comes after the limit is dropped though no screen ended the wait`() {
        val board = TermuxRunBoard { clock }
        val id = board.begin(echo)!!
        // Nothing called expire(): the screen was away, and its timer with it.
        clock += TermuxRunBoard.WAIT_LIMIT_MS
        assertFalse(board.answer(id, fine))
        assertEquals(State.GaveUp(echo, timedOut = true), board.state)

        val next = board.begin(other)!!
        clock += TermuxRunBoard.WAIT_LIMIT_MS - 1
        assertTrue(board.answer(next, fine))
    }

    @Test
    fun `a later process hands out numbers an earlier one never did`() {
        val earlier = TermuxRunBoard(firstId = 1_000L) { clock }
        val first = earlier.begin(echo)!!
        earlier.stopWaiting()
        val second = earlier.begin(echo)!!
        val later = TermuxRunBoard(firstId = 5_000L) { clock }
        val third = later.begin(other)!!
        assertEquals(listOf(1_001L, 1_002L, 5_001L), listOf(first, second, third))
        // The answer Termux still holds for the earlier process's command is not this one's.
        assertFalse(later.answer(second, fine))
        assertTrue(later.state is State.Waiting)
    }

    @Test
    fun `every change is told once`() {
        var told = 0
        board.onChange = { told++ }
        val id = board.begin(echo)!!
        board.begin(other)
        board.answer(id + 1, fine)
        board.answer(id, fine)
        board.stopWaiting()
        assertEquals(2, told)
    }
}
