package com.vscodroid.setup

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.InstallSourceInfo
import android.content.pm.PackageManager
import android.os.StatFs
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import com.google.android.play.core.assetpacks.AssetPackManager
import com.google.android.play.core.assetpacks.AssetPackManagerFactory
import com.google.android.play.core.assetpacks.model.AssetPackStatus
import com.vscodroid.R
import com.vscodroid.SplashActivity
import com.vscodroid.util.AppNotices
import com.vscodroid.util.Logger
import com.vscodroid.util.padForSystemBars
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import io.mockk.verify
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit

/**
 * Which toolchains the first-run screen asks for, and when.
 *
 * Play takes a request only from an app that is in front, and this screen can be left the moment
 * after Continue. The queue used to ask for a pack once the one before it had ended, so with three
 * languages ticked and Home pressed during the first, Play refused the other two one after the
 * other, and the queue ended with the picker counted as answered. Every pack is now asked for at
 * Continue. Without Play the app downloads by itself, in front or not, and takes them one by one.
 *
 * Driven through the real screen methods and a real [ToolchainManager], with Play, the direct
 * download and the framework stubbed.
 */
class SplashDownloadQueueTest {

    @TempDir
    lateinit var filesDir: File

    private lateinit var screen: SplashActivity
    private val play = mockk<AssetPackManager>(relaxed = true)
    private val asked = mutableListOf<String>()
    private val stopped = mutableListOf<String>()
    private val events = mutableListOf<String>()
    private val statusTexts = mutableListOf<TextView>()
    private var installer: String? = "com.android.vending"
    private var cancel: View.OnClickListener? = null

    private companion object {
        const val RUBY = "toolchain_ruby"
        const val JAVA = "toolchain_java"
        const val CPP = "toolchain_cpp"
    }

    private val queueRunning =
        SplashActivity::class.java.getDeclaredField("downloadQueueRunning").apply { isAccessible = true }

    private fun manager() = SplashActivity::class.java.getDeclaredField("toolchainManager")
        .apply { isAccessible = true }.get(screen) as ToolchainManager?

    @BeforeEach
    fun setUp() {
        mockkObject(Logger)
        every { Logger.d(any(), any()) } just Runs
        every { Logger.i(any(), any()) } just Runs
        every { Logger.w(any(), any()) } just Runs
        every { Logger.w(any(), any(), any()) } just Runs
        every { Logger.e(any(), any(), any()) } just Runs
        mockkConstructor(StatFs::class)
        every { anyConstructed<StatFs>().availableBytes } returns Long.MAX_VALUE
        mockkConstructor(Intent::class)
        every { anyConstructed<Intent>().setData(any()) } returns mockk(relaxed = true)
        mockkStatic("com.vscodroid.util.ViewInsetsKt")
        every { any<View>().padForSystemBars(any()) } just Runs
        mockkObject(AppNotices)
        every { AppNotices.showNotice(any(), any<CharSequence>(), any(), any(), any(), any()) } just Runs
        every { AppNotices.afterDialog(any(), any()) } returns false

        every { play.fetch(any()) } answers { asked += firstArg<List<String>>(); mockk(relaxed = true) }
        every { play.cancel(any()) } answers { stopped += firstArg<List<String>>(); mockk(relaxed = true) }
        every { play.removePack(any()) } answers { completedPackRemoval() }
        mockkStatic(AssetPackManagerFactory::class)
        every { AssetPackManagerFactory.getInstance(any()) } returns play
        mockkConstructor(ToolchainHttpDownloader::class)
        every { anyConstructed<ToolchainHttpDownloader>().downloadViaHttp(any(), any(), any(), any()) } answers {
            asked += firstArg<String>()
        }
        val packages = mockk<PackageManager>(relaxed = true)
        every { packages.getInstallSourceInfo(any()) } returns mockk<InstallSourceInfo> {
            every { installingPackageName } answers { installer }
        }
        val context = mockk<Context>(relaxed = true)
        every { context.filesDir } returns filesDir
        every { context.cacheDir } returns File(filesDir, "cache")
        every { context.packageName } returns "com.vscodroid"
        every { context.packageManager } returns packages
        File(filesDir, "home/.vscodroid").mkdirs()

        screen = mockk(relaxed = true)
        // What the constructor would have made; a mock runs none.
        for (field in SplashActivity::class.java.declaredFields) {
            field.isAccessible = true
            when (field.name) {
                "tag" -> field.set(screen, "SplashActivity")
                "progressRows", "downloading" -> field.set(screen, mutableMapOf<String, Any>())
                "downloadQueue" -> field.set(screen, mutableListOf<String>())
            }
        }
        every { screen.applicationContext } returns context
        every { screen.isFinishing } returns false
        every { screen.isDestroyed } returns false
        every { screen.finish() } answers { events += "finish" }
        every { screen.startActivity(any<Intent>()) } answers { events += "editor" }
        every { screen["publishToolchainShortcut"]() } returns Unit
        every { screen.runOnUiThread(any()) } answers { firstArg<Runnable>().run() }
        every { screen.getString(any()) } returns "status"
        every { screen.getString(R.string.progress_percent, any()) } answers { "${secondArg<Array<Any>>()[0]} percent" }
        every { screen.findViewById<View>(R.id.progressRoot) } returns mockk(relaxed = true)
        every { screen.findViewById<LinearLayout>(R.id.progressContainer) } returns mockk(relaxed = true)
        val cancelButton = mockk<Button>(relaxed = true)
        every { cancelButton.setOnClickListener(any()) } answers { cancel = firstArg() }
        every { screen.findViewById<Button>(R.id.cancelButton) } returns cancelButton
        val rowConstructor = Class.forName("com.vscodroid.SplashActivity\$ProgressRow")
            .getDeclaredConstructor(TextView::class.java, ProgressBar::class.java, TextView::class.java)
            .apply { isAccessible = true }
        every { screen["buildProgressRow"](any<ToolchainRegistry.ToolchainInfo>()) } answers {
            val status = mockk<TextView>(relaxed = true).also { statusTexts += it }
            Pair(
                mockk<View>(relaxed = true),
                rowConstructor.newInstance(mockk<TextView>(relaxed = true), mockk<ProgressBar>(relaxed = true), status),
            )
        }
        val preferences = mockk<SharedPreferences>(relaxed = true)
        every { preferences.edit() } returns mockk(relaxed = true)
        every { screen.getSharedPreferences(any(), any()) } returns preferences
        every { screen["startDownloads"](any<List<String>>()) } answers { callOriginal() }
        every { screen["handleDownloadState"](any<String>(), any<Int>(), any<Int>()) } answers { callOriginal() }
        every { screen["downloadNext"]() } answers { callOriginal() }
        every { screen["endDownloadQueue"]() } answers { callOriginal() }
        every { screen["launchMain"]() } answers { callOriginal() }
    }

    @AfterEach
    fun tearDown() {
        manager()?.let {
            val executor = ToolchainManager::class.java.getDeclaredField("ioExecutor")
                .apply { isAccessible = true }.get(it) as ExecutorService
            executor.shutdown()
            executor.awaitTermination(5, TimeUnit.SECONDS)
        }
        queueRunning.set(null, false)
        unmockkAll()
    }

    private fun startDownloads(vararg packs: String) {
        SplashActivity::class.java.getDeclaredMethod("startDownloads", List::class.java)
            .apply { isAccessible = true }.invoke(screen, packs.toList())
    }

    private fun report(pack: String, status: Int, percent: Int = 0) =
        manager()!!.onStateChange?.invoke(pack, status, percent, null, null)

    @Test
    fun `every ticked toolchain is asked of Play while the screen is in front`() {
        startDownloads(RUBY, JAVA, CPP)

        assertEquals(
            listOf(RUBY, JAVA, CPP), asked,
            "the rest are asked for only as each one ends, which Play refuses once the person has left the app",
        )
        report(RUBY, AssetPackStatus.COMPLETED, 100)
        assertEquals(3, asked.size, "a toolchain already asked for was asked for again")
    }

    @Test
    fun `without Play the toolchains are downloaded one by one`() {
        installer = null
        startDownloads(RUBY, JAVA)
        assertEquals(listOf(RUBY), asked)

        report(JAVA, AssetPackStatus.COMPLETED, 100)
        assertEquals(listOf(RUBY), asked, "word of a toolchain not asked for yet moved the queue past the one coming")
        assertEquals(emptyList<String>(), events)

        report(RUBY, AssetPackStatus.FAILED)
        assertEquals(listOf(RUBY, JAVA), asked, "the end of one did not start the next")
        report(JAVA, AssetPackStatus.COMPLETED, 100)
        assertEquals(listOf("editor", "finish"), events)
    }

    @Test
    fun `toolchains that end in another order are all drawn, and the last to end closes the queue`() {
        startDownloads(RUBY, JAVA)

        report(JAVA, AssetPackStatus.DOWNLOADING, 40)
        verify { statusTexts[1].text = "40 percent" }
        report(JAVA, AssetPackStatus.COMPLETED, 100)
        report(JAVA, AssetPackStatus.COMPLETED, 100)
        report(JAVA, AssetPackStatus.DOWNLOADING, 50)
        assertEquals(emptyList<String>(), events, "the editor opened with a toolchain still coming")

        report(RUBY, AssetPackStatus.DOWNLOADING, 10)
        verify { statusTexts[0].text = "10 percent" }
        report(RUBY, AssetPackStatus.COMPLETED, 100)
        assertEquals(listOf("editor", "finish"), events, "the last end did not open the editor, once")
    }

    @Test
    fun `a toolchain Play refuses at once does not close the queue on the others`() {
        every { play.fetch(listOf(RUBY)) } throws IllegalStateException("refused")

        startDownloads(RUBY, JAVA)

        assertEquals(listOf(JAVA), asked)
        assertEquals(emptyList<String>(), events, "the editor opened with a toolchain still coming")
        report(JAVA, AssetPackStatus.COMPLETED, 100)
        assertEquals(listOf("editor", "finish"), events)
    }

    @Test
    fun `cancel stops every toolchain still coming`() {
        startDownloads(RUBY, JAVA, CPP)
        report(RUBY, AssetPackStatus.COMPLETED, 100)

        cancel!!.onClick(mockk(relaxed = true))

        assertEquals(listOf(JAVA, CPP), stopped, "a download goes on behind the editor after Cancel")
        assertEquals(listOf("editor", "finish"), events)
    }
}
