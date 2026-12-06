package com.vscodroid

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The checks that follow an arrival in the projects directory ([checkProjectsUntilSettled]), on a clock of
 * the test's own: every wait is recorded and returns at once, and every check answers from a script, true
 * while the page would still be asked about and has not gone.
 */
class ProjectsReloadChecksTest {

    /** Runs the checks over [answers]; an arrival comes during each check whose number is in [arrivals]. */
    private class Run(answers: List<Boolean>, private val arrivals: Set<Int> = emptySet()) {
        val waits = mutableListOf<Long>()
        val toldAt = mutableListOf<Int>()
        var checks = 0
        private val script = ArrayDeque(answers)
        private var news = true

        fun go() = apply {
            runBlocking {
                checkProjectsUntilSettled(
                    arrived = { news.also { news = false } },
                    wait = { waits += it },
                    check = {
                        checks++
                        if (checks in arrivals) news = true
                        script.removeFirstOrNull() ?: error("checked again after check $checks, with nothing left to ask about")
                    },
                    tell = { toldAt += checks },
                )
            }
        }
    }

    private fun stays(times: Int) = List(times) { true }

    @Test
    fun `a page that the first reload moves is checked once`() {
        val run = Run(listOf(false)).go()
        assertEquals(listOf(PROJECTS_SETTLE_MS), run.waits)
        assertEquals(emptyList<Int>(), run.toldAt)
    }

    @Test
    fun `a page that stays is tried for a minute and then more slowly, and never given up on`() {
        val run = Run(stays(200) + false).go()
        assertEquals(201, run.checks, "the tries stop while the page would still be asked about")
        assertEquals(PROJECTS_SETTLE_MS, run.waits.first())
        assertEquals(List(PROJECTS_RETRIES) { PROJECTS_RETRY_MS }, run.waits.subList(1, PROJECTS_RETRIES + 1))
        assertEquals(List(200 - PROJECTS_RETRIES) { PROJECTS_SLOW_RETRY_MS }, run.waits.subList(PROJECTS_RETRIES + 1, 201))
        assertTrue(PROJECTS_SLOW_RETRY_MS > PROJECTS_RETRY_MS)
    }

    @Test
    fun `the person is told once, when a minute of tries has not moved the page`() {
        assertEquals(listOf(PROJECTS_RETRIES + 1), Run(stays(200) + false).go().toldAt)
        assertEquals(listOf(PROJECTS_RETRIES + 1), Run(stays(PROJECTS_RETRIES + 1) + false).go().toldAt)
        assertEquals(emptyList<Int>(), Run(stays(PROJECTS_RETRIES) + false).go().toldAt, "told about a page that went at the last quick try")
    }

    @Test
    fun `an arrival during the tries starts the count again, and the person is not told twice`() {
        val run = Run(stays(60) + false, arrivals = setOf(30)).go()
        assertEquals(61, run.checks)
        assertEquals(PROJECTS_SETTLE_MS, run.waits[30], "the check after an arrival does not wait for arrivals to settle")
        assertEquals(List(PROJECTS_RETRIES) { PROJECTS_RETRY_MS }, run.waits.subList(31, 31 + PROJECTS_RETRIES))
        assertEquals(PROJECTS_SLOW_RETRY_MS, run.waits[31 + PROJECTS_RETRIES])
        assertEquals(listOf(PROJECTS_RETRIES + 1), run.toldAt)
    }

    @Test
    fun `an arrival after the page went starts the checks again`() {
        val run = Run(listOf(false, false), arrivals = setOf(1)).go()
        assertEquals(2, run.checks)
        assertEquals(listOf(PROJECTS_SETTLE_MS, PROJECTS_SETTLE_MS), run.waits)
    }
}
