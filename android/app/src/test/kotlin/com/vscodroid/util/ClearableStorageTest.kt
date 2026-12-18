package com.vscodroid.util

import android.content.Context
import com.vscodroid.setup.ToolchainManager
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * Which storage rows the clear action can actually free.
 *
 * The screen offered every row to one action. Five of the seven are directories
 * that action does not touch, so choosing the device-folder mirrors, the server
 * tree, the extensions or the installed tools ran a cache clear that freed
 * nothing and then reported either "Freed 0 B" or "nothing to clear" -- neither
 * of which was about the row picked. A user out of space was told their largest
 * directory had already been dealt with.
 *
 * Pinned by behaviour rather than by reading the set back. A list that merely
 * agrees with itself is what the two sides had before; what has to hold is that
 * every key named as clearable is one `clearCaches` empties, and every key not
 * named is one it leaves alone.
 */
class ClearableStorageTest {

    @TempDir
    lateinit var filesDir: File

    @TempDir
    lateinit var cacheDir: File

    @TempDir
    lateinit var noBackupDir: File

    private lateinit var context: Context

    @BeforeEach
    fun setUp() {
        mockkObject(Logger)
        every { Logger.i(any(), any()) } just Runs
        every { Logger.d(any(), any()) } just Runs
        every { Logger.w(any(), any()) } just Runs
        every { Logger.e(any(), any()) } just Runs
        every { Logger.e(any(), any(), any()) } just Runs

        context = mockk(relaxed = true)
        every { context.filesDir } returns filesDir
        every { context.cacheDir } returns cacheDir
        every { context.noBackupFilesDir } returns noBackupDir
        // getStorageBreakdown asks Environment.getProjectsDir, which reads the
        // shared-storage directory; a relaxed mock answers a File with no path.
        every { context.getExternalFilesDir(null) } returns File(filesDir.parentFile, "external")
    }

    @AfterEach
    fun tearDown() = unmockkAll()

    /** Where each breakdown key measures, so a file can be planted in it. */
    private fun directoryFor(key: String): File = when (key) {
        "vscode_server" -> File(filesDir, "server")
        "extensions" -> File(filesDir, "home/.vscodroid/extensions")
        "user_data" -> File(filesDir, "home/.vscodroid/data/User")
        "logs" -> File(filesDir, "home/.vscodroid/data/logs")
        "tools" -> File(filesDir, "usr")
        "saf_mirrors" -> File(filesDir, "saf-mirrors")
        "cache" -> File(cacheDir, "npm-cache")
        else -> error("no directory known for the breakdown key '$key'")
    }

    private val allKeys = listOf(
        "vscode_server", "extensions", "user_data", "logs", "tools", "saf_mirrors", "cache",
    )

    private fun plant(key: String): File =
        File(directoryFor(key), "planted.bin").apply {
            parentFile?.mkdirs()
            writeText("x".repeat(4096))
        }

    @Test
    fun `every key named clearable is one the action empties`() {
        for (key in StorageManager.CLEARABLE_KEYS) {
            val planted = plant(key)

            val freed = StorageManager.clearCaches(context)

            assertTrue(
                !planted.exists(),
                "'$key' is offered as clearable but $planted survived the clear",
            )
            assertTrue(freed > 0, "'$key' is offered as clearable but nothing was freed")
        }
    }

    @Test
    fun `every other key is one the action leaves alone`() {
        val others = allKeys.filterNot { it in StorageManager.CLEARABLE_KEYS }
        assertTrue(others.isNotEmpty(), "nothing is unclearable, so this proves nothing")

        for (key in others) {
            val planted = plant(key)

            StorageManager.clearCaches(context)

            assertTrue(
                planted.exists(),
                "'$key' is not offered as clearable, yet the clear deleted $planted",
            )
            planted.delete()
        }
    }

    /**
     * The staging directory a toolchain download expands into sits under
     * `cacheDir`, so the `cache` row has always counted it and the screen has
     * always offered that row to the clear action. Nothing cleared it: an
     * abandoned Java download is roughly 180 MB, against a few MB for everything
     * else the action reaches, so the button reported success and left the
     * largest number on the screen exactly where it was.
     */
    @Test
    fun `the toolchain staging bytes the cache row counts are bytes the clear frees`() {
        val staging = File(noBackupDir, "toolchain-download/toolchain_java-1700000000/payload.bin")
        staging.parentFile?.mkdirs()
        staging.writeText("x".repeat(8192))
        val legacyStaging = File(cacheDir, "toolchain-download/toolchain_ruby-1600000000/legacy.bin")
        legacyStaging.parentFile?.mkdirs()
        legacyStaging.writeText("y".repeat(4096))

        val breakdown = StorageManager.getStorageBreakdown(context)
        val counted = breakdown.getLong("cache")
        assertTrue(
            counted >= 8192 + 4096,
            "the cache row does not count active and legacy staging bytes ($counted), so this proves nothing",
        )
        assertEquals(counted, breakdown.getLong("total"), "staging bytes should be counted once in total")

        val freed = StorageManager.clearCaches(context)

        assertTrue(!staging.exists(), "$staging survived a clear that counted it")
        assertTrue(!legacyStaging.exists(), "$legacyStaging survived a clear that counted it")
        assertTrue(freed >= 8192 + 4096, "only $freed bytes were reported freed")
    }

    @Test
    fun `a staging directory a running download owns survives the clear`() {
        mockkObject(ToolchainManager.Companion)
        every { ToolchainManager.packsDownloading() } returns mapOf("toolchain_java" to 40)

        val live = File(noBackupDir, "toolchain-download/toolchain_java-1700000000/payload.bin")
        live.parentFile?.mkdirs()
        live.writeText("x".repeat(8192))
        val abandoned = File(noBackupDir, "toolchain-download/toolchain_ruby-1600000000/payload.bin")
        abandoned.parentFile?.mkdirs()
        abandoned.writeText("x".repeat(8192))

        StorageManager.clearCaches(context)

        assertTrue(live.exists(), "$live was pulled out from under a running download")
        assertTrue(!abandoned.exists(), "$abandoned belongs to no download and should have gone")
    }

    @Test
    fun `a staging directory owned by an in-flight toolchain install survives the clear`() {
        ToolchainManager.installsInFlight.add("toolchain_python")
        try {
            val installing = File(noBackupDir, "toolchain-download/toolchain_python-1700000000/extract.bin")
            installing.parentFile?.mkdirs()
            installing.writeText("x".repeat(8192))
            val abandoned = File(noBackupDir, "toolchain-download/toolchain_ruby-1600000000/payload.bin")
            abandoned.parentFile?.mkdirs()
            abandoned.writeText("x".repeat(8192))

            StorageManager.clearCaches(context)

            assertTrue(installing.exists(), "$installing was pulled out from under an in-flight install")
            assertTrue(!abandoned.exists(), "$abandoned belongs to no install and should have gone")
        } finally {
            ToolchainManager.installsInFlight.remove("toolchain_python")
        }
    }

    @Test
    fun `null noBackupFilesDir falls back to filesDir without double-counting total`() {
        every { context.noBackupFilesDir } returns null
        val fallbackStaging = File(filesDir, "toolchain-download/toolchain_java-1700000000/payload.bin")
        fallbackStaging.parentFile?.mkdirs()
        fallbackStaging.writeText("z".repeat(4096))

        val breakdown = StorageManager.getStorageBreakdown(context)
        assertEquals(4096L, breakdown.getLong("cache"))
        assertEquals(4096L, breakdown.getLong("total"))

        val freed = StorageManager.clearCaches(context)
        assertTrue(!fallbackStaging.exists())
        assertTrue(freed >= 4096L)
    }

    /**
     * The row's arithmetic, which the two behavioural cases above do not touch: they
     * plant the `cache` sample inside `npm-cache`, so they pin the row's name rather
     * than what it adds up.
     *
     * Every directory the row counts has to be one the action empties. The row is
     * offered to that action by [StorageManager.CLEARABLE_KEYS], and a figure that
     * counts bytes the action cannot reach is the same "the report is not about the row
     * you picked" failure that set exists to end, surviving inside the one row still
     * offered.
     *
     * Negative control, measured: add a name to `CLEARABLE_CACHE_DIRS` that
     * `clearCaches` does not delete and this goes red.
     */
    @Test
    fun `every directory the cache row counts is one the clear empties`() {
        assertTrue(
            StorageManager.CLEARABLE_CACHE_DIRS.isNotEmpty(),
            "the row counts nothing, so this proves nothing",
        )
        for (name in StorageManager.CLEARABLE_CACHE_DIRS) {
            val planted = File(cacheDir, "$name/planted.bin").apply {
                parentFile?.mkdirs()
                writeText("x".repeat(4096))
            }
            val counted = StorageManager.getStorageBreakdown(context).getLong("cache")
            assertTrue(counted >= 4096, "'$name' is not even counted, so this proves nothing")

            StorageManager.clearCaches(context)

            assertTrue(
                !planted.exists(),
                "the cache row counts $planted, which the clear it is offered to leaves " +
                    "behind, so the figure the user picked does not move",
            )
        }
    }

    /**
     * And the other half: the cache directory is not this app's alone.
     *
     * The platform WebView keeps its own store there, named after
     * `WebView.setDataDirectorySuffix("vscodroid")`, and on a debug install after one
     * short editor session that was 9356 KiB of the 9428 KiB in the directory, against
     * 40 KiB the action could reach. Counting it made a user out of disk tap a button
     * that could not move the figure it had just shown them.
     *
     * The second assertion is the reason the fix is on the row rather than on the
     * action: Chromium holds that store open in a live renderer, so emptying it is not
     * this app's to do.
     *
     * Negative control, measured: restore `put("cache", dirSize(cacheDir))` and the
     * first assertion goes red.
     */
    @Test
    fun `the cache row leaves out the bytes the clear cannot free`() {
        val webview = File(cacheDir, "webview_vscodroid/Default/HTTP Cache/data_0").apply {
            parentFile?.mkdirs()
            writeText("x".repeat(8192))
        }

        assertEquals(
            0L, StorageManager.getStorageBreakdown(context).getLong("cache"),
            "the cache row counts the WebView's own store, which the clear action it is " +
                "offered to cannot free",
        )

        StorageManager.clearCaches(context)

        assertTrue(
            webview.exists(),
            "the clear deleted the platform WebView's store, which a live renderer holds " +
                "open and which this app does not own",
        )
    }

    @Test
    fun `the breakdown carries the set the screen has to branch on`() {
        val json = StorageManager.getStorageBreakdown(context)
        val clearable = json.getJSONArray("clearable")

        assertEquals(
            StorageManager.CLEARABLE_KEYS,
            (0 until clearable.length()).map { clearable.getString(it) }.toSet(),
            "the screen reads this array; without it every row is offered to one action",
        )
    }
}
