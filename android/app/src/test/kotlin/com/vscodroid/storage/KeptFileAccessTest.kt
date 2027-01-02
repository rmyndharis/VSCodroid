package com.vscodroid.storage

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.UriPermission
import android.net.Uri
import android.provider.DocumentsContract
import com.vscodroid.util.Logger
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import io.mockk.verify
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * Lasting access to a file picked on its own, which its tab needs after a restart, and the
 * bound on it: Android caps an app's persisted grants and drops the oldest first, which could
 * be a device folder's.
 */
class KeptFileAccessTest {

    @TempDir
    lateinit var filesDir: File

    private lateinit var manager: SafStorageManager
    private val resolver = mockk<ContentResolver>(relaxed = true)
    private val grants = mutableListOf<UriPermission>()
    private val trees = mutableSetOf<Uri>()
    private val released = mutableListOf<Uri>()
    private val readWrite =
        Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION

    @BeforeEach
    fun setUp() {
        mockkObject(Logger)
        every { Logger.w(any(), any()) } just Runs
        mockkStatic(DocumentsContract::class)
        every { DocumentsContract.isTreeUri(any()) } answers { firstArg<Uri>() in trees }
        every { resolver.persistedUriPermissions } answers { grants.toList() }
        every { resolver.releasePersistableUriPermission(any(), any()) } answers {
            released += firstArg<Uri>()
        }
        val context = mockk<Context>(relaxed = true)
        every { context.filesDir } returns filesDir
        every { context.applicationContext } returns context
        every { context.contentResolver } returns resolver
        manager = SafStorageManager(context)
    }

    @AfterEach
    fun tearDown() = unmockkAll()

    private fun grant(at: Long, uri: Uri = mockk()): Uri {
        val permission = mockk<UriPermission>()
        every { permission.uri } returns uri
        every { permission.persistedTime } returns at
        grants += permission
        return uri
    }

    @Test
    fun `a picked file keeps access and only the newest file grants stay`() {
        val folder = grant(at = 1).also { trees += it }
        val older = (2L..71L).map { grant(at = it) }
        val picked = mockk<Uri>()
        every { resolver.takePersistableUriPermission(picked, any()) } answers {
            grant(at = 100, uri = picked)
        }

        manager.keepFileAccess(picked)

        verify { resolver.takePersistableUriPermission(picked, readWrite) }
        val dropped = older.size + 1 - SafStorageManager.MAX_FILE_GRANTS
        assertEquals(older.take(dropped).toSet(), released.toSet())
        assertTrue(folder !in released)
    }

    @Test
    fun `a pick that gives no lasting access releases nothing`() {
        repeat(SafStorageManager.MAX_FILE_GRANTS + 5) { grant(at = it.toLong()) }
        every { resolver.takePersistableUriPermission(any(), any()) } throws SecurityException()

        manager.keepFileAccess(mockk())

        assertTrue(released.isEmpty())
    }
}
