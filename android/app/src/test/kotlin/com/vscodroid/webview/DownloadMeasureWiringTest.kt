package com.vscodroid.webview

import com.vscodroid.SourceScan
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * That the Activity measures a chosen document through a descriptor of its own opened
 * read-only, and from nothing else.
 *
 * The coordinator removes a document only when this measurement says it is empty, so the
 * measurement is what stands between a failed download and a file the user had. Measured
 * through the descriptor the download writes with, a provider that truncates on "wt" makes
 * every document look empty; measured from the provider's listing, a lagging size or a
 * coarse clock decides. Source reading, because `ContentResolver` and `Os` are not
 * reachable from this JVM.
 *
 * NEGATIVE CONTROL, run: with the mode "r" changed to "w", and with the occupied bytes taken
 * from `st_size`, a case reddens.
 */
class DownloadMeasureWiringTest {
    private val body = SourceScan.withoutComments(
        SourceScan.body(
            SourceScan.read("src/main/kotlin/com/vscodroid/MainActivity.kt"),
            "override fun measureDestination(",
        )
    )
    private val measureDocumentBody = SourceScan.withoutComments(
        SourceScan.body(
            SourceScan.read("src/main/kotlin/com/vscodroid/util/DocumentRoom.kt"),
            "internal fun measureDocument(",
        )
    )

    @Test
    fun `the chosen document is measured through a read-only descriptor`() {
        assertTrue(measureDocumentBody.contains("resolver.openFileDescriptor(uri, \"r\")")) {
            "measureDocument no longer opens the document read-only, so the look itself can truncate it"
        }
        assertTrue(measureDocumentBody.contains("Os.fstat(") && measureDocumentBody.contains("OsConstants.S_ISREG(")) {
            "measureDocument no longer reads the length from the descriptor of a regular file"
        }
        assertTrue(measureDocumentBody.contains("Os.fstatvfs(fd)")) {
            "measureDocument no longer asks the document's own file system for the room an app may use"
        }
        for (listing in listOf(".query(", "COLUMN_SIZE", "COLUMN_LAST_MODIFIED", "currentTimeMillis")) {
            assertFalse(measureDocumentBody.contains(listing)) {
                "measureDocument reads $listing, and a listing or a clock cannot tell a new document from one the user had"
            }
        }
    }

    @Test
    fun `the previous contents of a replaced document are read, kept under home and told of`() {
        val activity = SourceScan.withoutComments(SourceScan.read("src/main/kotlin/com/vscodroid/MainActivity.kt"))
        val initializer = activity
            .substringAfter("private val downloads: DownloadCoordinator = DownloadCoordinator(", "")
            .substringBefore("private val serviceConnection", "")
        assertTrue(initializer.contains("override fun readDestination(destination: Uri): InputStream? = contentResolver.openInputStream(destination)"))
        assertTrue(initializer.contains("override fun reportIncomplete(fileName: String, kept: File)"))
        assertTrue(initializer.contains("AppNotices.showNotice(this@MainActivity, message, Toast.LENGTH_LONG, asDialog = true)")) {
            "the incomplete download is told in a toast again, which Android 10 and 11 take away unread"
        }
        assertTrue(initializer.contains("keptDir = { File(Environment.getHomeDir(this@MainActivity), \"recovered-downloads\") }"))
        assertTrue(SourceScan.body(activity, "override fun onCreate(savedInstanceState: Bundle?)").contains("downloads.tellInterrupted()")) {
            "a replacement the app did not finish is no longer told of at the next launch"
        }
    }

    @Test
    fun `staging room uses the app storage helper`() {
        val activity = SourceScan.withoutComments(SourceScan.read("src/main/kotlin/com/vscodroid/MainActivity.kt"))
        val initializer = activity
            .substringAfter("private val downloads: DownloadCoordinator = DownloadCoordinator(", "")
            .substringBefore("private val serviceConnection", "")
        assertTrue(initializer.contains("stagingRoom = { StorageManager.getAvailableStorage(this@MainActivity) }"))
    }

    @Test
    fun `nothing but the descriptor decides`() {
        assertTrue(body.contains("measureDocument(contentResolver, destination)")) {
            "measureDestination in MainActivity no longer delegates to measureDocument(contentResolver, destination)"
        }
        for (listing in listOf(".query(", "COLUMN_SIZE", "COLUMN_LAST_MODIFIED", "currentTimeMillis")) {
            assertFalse(body.contains(listing)) {
                "measureDestination reads $listing, and a listing or a clock cannot tell a new document from one the user had"
            }
        }
    }

    @Test
    fun `the document opened for writing can say that its bytes did not reach storage`() {
        val open = SourceScan.withoutComments(
            SourceScan.body(
                SourceScan.read("src/main/kotlin/com/vscodroid/MainActivity.kt"),
                "override fun openDestination(",
            )
        )
        assertTrue(open.contains("sync = { requireStored(fd) }")) {
            "openDestination no longer asks the descriptor whether the bytes reached storage, and the close of a " +
                "ParcelFileDescriptor drops the error a full disk gives, so a lost download is reported saved"
        }
    }

    @Test
    fun `the chosen document's display name is read back from the provider`() {
        val nameBody = SourceScan.withoutComments(
            SourceScan.body(
                SourceScan.read("src/main/kotlin/com/vscodroid/MainActivity.kt"),
                "override fun destinationName(",
            )
        )
        assertTrue(nameBody.contains("contentResolver.query(") && nameBody.contains("DocumentsContract.Document.COLUMN_DISPLAY_NAME")) {
            "destinationName in MainActivity does not query COLUMN_DISPLAY_NAME for the chosen document"
        }
    }
}
