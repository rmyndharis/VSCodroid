package com.vscodroid.bridge

import android.content.Context
import android.content.UriPermission
import android.net.Uri
import com.vscodroid.storage.SafStorageManager
import com.vscodroid.util.Logger
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * That reopening a recent device folder claims its copy ahead of the screen only when the copy is
 * trusted.
 *
 * The claim is for the life of the process and nothing takes it back, so a copy the person has not
 * yet been asked about must not carry one when they say no. The screen makes the claim itself, in
 * `openSafFolder`, once the answer is yes.
 */
class RecentFolderClaimTest {

    @TempDir
    lateinit var filesDir: File

    private val treeUri = "content://com.android.externalstorage.documents/tree/primary%3ADocuments%2FWork"
    private val security = SecurityManager()
    private lateinit var context: Context
    private lateinit var safManager: SafStorageManager
    private lateinit var folderUri: Uri

    @BeforeEach
    fun setUp() {
        mockkObject(Logger)
        every { Logger.i(any(), any()) } just Runs
        folderUri = mockk(relaxed = true)
        every { folderUri.toString() } returns treeUri
        mockkStatic(Uri::class)
        every { Uri.parse(treeUri) } returns folderUri
        val grant = mockk<UriPermission>()
        every { grant.uri } returns folderUri
        every { grant.isReadPermission } returns true
        every { grant.isWritePermission } returns true
        context = mockk(relaxed = true)
        every { context.filesDir } returns filesDir
        every { context.applicationContext } returns context
        every { context.contentResolver.persistedUriPermissions } returns listOf(grant)
        safManager = SafStorageManager(context)
    }

    @AfterEach
    fun tearDown() = unmockkAll()

    private fun bridge(trusted: (File) -> Boolean) = AndroidBridge(
        context = context,
        security = security,
        clipboard = mockk(relaxed = true),
        onBackPressed = mockk(relaxed = true),
        onMinimize = mockk(relaxed = true),
        safManager = safManager,
        mirrorIsTrusted = trusted,
    )

    @Test
    fun `a copy that is not trusted is not claimed by the bridge`() {
        var asked: File? = null
        bridge { asked = it; false }.openRecentFolder(security.getSessionToken(), treeUri)

        assertEquals(safManager.getMirrorDir(folderUri), asked, "the bridge asked about another copy")
        assertEquals(emptySet<String>(), safManager.usedMirrorNames())
    }

    @Test
    fun `a copy that is trusted is claimed as before`() {
        bridge { true }.openRecentFolder(security.getSessionToken(), treeUri)

        assertEquals(setOf(safManager.getMirrorDir(folderUri).name), safManager.usedMirrorNames())
    }

    @Test
    fun `a bridge built with no record of trust claims as before`() {
        AndroidBridge(
            context = context,
            security = security,
            clipboard = mockk(relaxed = true),
            onBackPressed = mockk(relaxed = true),
            onMinimize = mockk(relaxed = true),
            safManager = safManager,
        ).openRecentFolder(security.getSessionToken(), treeUri)

        assertEquals(setOf(safManager.getMirrorDir(folderUri).name), safManager.usedMirrorNames())
    }
}
