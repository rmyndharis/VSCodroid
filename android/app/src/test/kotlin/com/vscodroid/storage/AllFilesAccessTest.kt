package com.vscodroid.storage

import org.junit.jupiter.api.Assertions.assertEquals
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
    fun `Android 11 and later are answered by the special access, whatever the storage permission says`() {
        for (sdk in listOf(30, 33, 36)) {
            for (manager in listOf(true, false)) {
                assertEquals(manager, AllFilesAccess.granted(sdk, manager = { manager }, legacy = { fail("not asked from Android 11") }))
            }
        }
    }
}
