package com.vscodroid.storage

import android.content.ActivityNotFoundException
import android.content.Intent
import io.mockk.mockk
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.fail
import org.junit.jupiter.api.Test

/** Which of Android's two answers says that shared storage is open to the app by path. */
class AllFilesAccessTest {

    @Test
    fun `Android 10 is answered by the storage permission and never asks for the special access`() {
        for (legacy in listOf(true, false)) {
            assertEquals(legacy, AllFilesAccess.granted(29, manager = { fail("Android 10 has no such access") }, legacy = { legacy }))
        }
    }

    @Test
    fun `Android 10's question counts as gone only after it was asked and Android gives no reason to show`() {
        // Never asked: Android gives no reason to show yet, and the question still comes.
        assertEquals(false, AllFilesAccess.questionNoLongerShown(askedBefore = false, rationale = false))
        // Refused once: the question comes again, with the choice to refuse for good.
        assertEquals(false, AllFilesAccess.questionNoLongerShown(askedBefore = true, rationale = true))
        // Refused for good: a request is answered no with nothing shown.
        assertEquals(true, AllFilesAccess.questionNoLongerShown(askedBefore = true, rationale = false))
        assertEquals(false, AllFilesAccess.questionNoLongerShown(askedBefore = false, rationale = true))
    }

    @Test
    fun `Android 11 and later are answered by the special access, whatever the storage permission says`() {
        for (sdk in listOf(30, 33, 36)) {
            for (manager in listOf(true, false)) {
                assertEquals(manager, AllFilesAccess.granted(sdk, manager = { manager }, legacy = { fail("not asked from Android 11") }))
            }
        }
    }

    @Test
    fun `settings fallback tries each candidate and returns false instead of throwing when none exist`() {
        val first = mockk<Intent>()
        val second = mockk<Intent>()
        val third = mockk<Intent>()
        val tried = mutableListOf<Intent>()

        val opened = AllFilesAccess.startFirstAvailable(
            start = { intent ->
                tried.add(intent)
                if (intent !== third) throw ActivityNotFoundException("missing")
            },
            first,
            second,
            third,
        )
        assertTrue(opened)
        assertEquals(listOf(first, second, third), tried)

        val noneOpened = AllFilesAccess.startFirstAvailable(
            start = { throw ActivityNotFoundException("missing") },
            first,
            second,
        )
        assertFalse(noneOpened, "missing settings activities must not throw an uncaught ActivityNotFoundException")
    }
}
