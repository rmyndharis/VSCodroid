package com.vscodroid.setup

import android.content.Context
import android.content.pm.InstallSourceInfo
import android.content.pm.PackageManager
import android.os.StatFs
import com.google.android.gms.tasks.OnSuccessListener
import com.google.android.gms.tasks.Task
import com.google.android.play.core.assetpacks.AssetPackManager
import com.google.android.play.core.assetpacks.AssetPackManagerFactory
import com.google.android.play.core.assetpacks.AssetPackState
import com.google.android.play.core.assetpacks.AssetPackStateUpdateListener
import com.google.android.play.core.assetpacks.AssetPackStates
import com.google.android.play.core.assetpacks.model.AssetPackErrorCode
import com.google.android.play.core.assetpacks.model.AssetPackStatus
import com.vscodroid.util.Logger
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
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.io.File
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit

/**
 * Play Asset Delivery status filtering in [ToolchainManager.handleStateUpdate].
 *
 * VSCodroid's internal `onStateChange` protocol uses `NOT_INSTALLED` for a completed
 * uninstall from `filesDir/usr/` and `toolchains.json`, and `UNKNOWN` for a declined
 * install or failed removal. Play Core's `removePack()` frees the duplicate asset pack
 * cache after a toolchain is copied into `usr/`, and Play can subsequently broadcast
 * `NOT_INSTALLED` (or a duplicate `COMPLETED` after the pack directory is gone).
 * Forwarding Play's storage-level statuses directly to `onStateChange` drops an installed
 * toolchain from [ToolchainCardState] seconds after install completes.
 */
class PlayStateUpdateFilteringTest {

    @TempDir
    lateinit var filesDir: File

    private lateinit var context: Context
    private lateinit var packManager: AssetPackManager
    private val listeners = Collections.synchronizedList(mutableListOf<AssetPackStateUpdateListener>())
    private val managers = mutableListOf<ToolchainManager>()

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

        packManager = mockk(relaxed = true)
        every { packManager.registerListener(any()) } answers {
            val l = firstArg<AssetPackStateUpdateListener>()
            synchronized(listeners) {
                if (l !in listeners) listeners.add(l)
            }
            Unit
        }
        every { packManager.unregisterListener(any()) } answers {
            listeners.remove(firstArg())
            Unit
        }
        every { packManager.getPackLocation(any()) } returns null
        every { packManager.removePack(any()) } answers { completedPackRemoval() }

        mockkStatic(AssetPackManagerFactory::class)
        every { AssetPackManagerFactory.getInstance(any()) } returns packManager

        val packages = mockk<PackageManager>(relaxed = true)
        every { packages.getInstallSourceInfo(any()) } returns mockk<InstallSourceInfo> {
            every { installingPackageName } returns "com.android.vending"
        }

        context = mockk(relaxed = true)
        every { context.filesDir } returns filesDir
        every { context.cacheDir } returns File(filesDir, "cache")
        every { context.packageName } returns "com.vscodroid"
        every { context.packageManager } returns packages

        File(filesDir, "home/.vscodroid").mkdirs()
    }

    @AfterEach
    fun tearDown() {
        for (manager in managers) {
            val executor = ioExecutorOf(manager)
            executor.shutdown()
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS), "ioExecutor did not terminate")
        }
        listeners.clear()
        unmockkAll()
    }

    private fun manager(): ToolchainManager = ToolchainManager(context).also { managers.add(it) }

    private fun ioExecutorOf(manager: ToolchainManager): ExecutorService =
        ToolchainManager::class.java.getDeclaredField("ioExecutor")
            .apply { isAccessible = true }
            .get(manager) as ExecutorService

    private fun awaitIo(manager: ToolchainManager) {
        ioExecutorOf(manager).submit {}.get(5, TimeUnit.SECONDS)
    }

    private fun packState(
        packName: String,
        status: Int,
        bytesDownloaded: Long = 0L,
        totalBytes: Long = 0L,
        errorCode: Int = AssetPackErrorCode.NO_ERROR,
    ): AssetPackState = mockk {
        every { name() } returns packName
        every { status() } returns status
        every { bytesDownloaded() } returns bytesDownloaded
        every { totalBytesToDownload() } returns totalBytes
        every { errorCode() } returns errorCode
    }

    private fun deliverCppPack(dirName: String = "delivered-cpp"): File {
        val dir = File(filesDir, dirName).apply { mkdirs() }
        File(dir, "toolchain_cpp.json").writeText(
            """{"name":"cpp","displayName":"C/C++","preloadOnly":true,"binaries":["usr/bin/clang-21"],"ownedPaths":["usr/include/stdio.h"]}""",
        )
        File(dir, "usr/bin").mkdirs()
        File(dir, "usr/bin/clang-21").writeText("clang-binary")
        File(dir, "usr/include").mkdirs()
        File(dir, "usr/include/stdio.h").writeText("// header")
        return dir
    }

    private fun emit(state: AssetPackState) {
        listeners.toList().forEach { it.onStateUpdate(state) }
    }

    /** What Play says of the C/C++ pack when it is asked, each time at once, or as the returned call is made. */
    private fun playAnswers(status: Int, later: Boolean = false): () -> Unit {
        val answers = mockk<AssetPackStates> {
            every { packStates() } returns mapOf("toolchain_cpp" to packState("toolchain_cpp", status))
        }
        val asked = mutableListOf<OnSuccessListener<in AssetPackStates>>()
        val task = mockk<Task<AssetPackStates>>()
        every { task.addOnSuccessListener(any()) } answers {
            val listener = firstArg<OnSuccessListener<in AssetPackStates>>()
            if (later) asked += listener else listener.onSuccess(answers)
            task
        }
        every { task.addOnFailureListener(any()) } returns task
        every { packManager.getPackStates(any()) } returns task
        return { asked.forEach { it.onSuccess(answers) } }
    }

    @Test
    fun `Play NOT_INSTALLED emitted after removePack does not clear an installed C++ card`() {
        val delivery = deliverCppPack()
        var playHasDelivery = true
        every { packManager.getPackLocation("toolchain_cpp") } answers {
            if (!playHasDelivery) null else mockk {
                every { assetsPath() } returns delivery.path
            }
        }
        every { packManager.removePack("toolchain_cpp") } answers {
            playHasDelivery = false
            delivery.deleteRecursively()
            // Play Store notifies listeners that the asset pack cache is now absent.
            emit(packState("toolchain_cpp", AssetPackStatus.NOT_INSTALLED))
            completedPackRemoval()
        }

        val cardState = ToolchainCardState(ToolchainCardMode.MANAGER)
        val events = Collections.synchronizedList(mutableListOf<Pair<Int, ToolchainFailure?>>())
        val m = manager()
        m.onStateChange = { packName, status, percent, why, transferId ->
            events.add(status to why)
            cardState.updateState(packName, status, percent, transferId)
        }
        m.registerListener()
        m.install("toolchain_cpp")

        emit(packState("toolchain_cpp", AssetPackStatus.COMPLETED, 100L, 100L))
        awaitIo(m)

        assertFalse(playHasDelivery, "installed delivery should have been released via removePack")
        assertEquals(listOf("cpp"), m.getInstalledToolchains())
        assertEquals(
            listOf(AssetPackStatus.COMPLETED to null),
            events.toList(),
            "Play's post-removePack NOT_INSTALLED must not be forwarded as an uninstall: $events",
        )
        val card = cardState.card("toolchain_cpp")
        assertEquals(ToolchainBadge.INSTALLED, card.badge, "Installed badge disappeared after removePack")
        assertEquals(ToolchainAction.REMOVE, card.action, "Card reverted to Install after removePack")
    }

    @Test
    fun `Play NOT_INSTALLED arriving during a new Play install leaves progress and request intact`() {
        val cardState = ToolchainCardState(ToolchainCardMode.MANAGER)
        val events = Collections.synchronizedList(mutableListOf<Int>())
        val m = manager()
        m.onStateChange = { packName, status, percent, _, transferId ->
            events.add(status)
            cardState.updateState(packName, status, percent, transferId)
        }
        m.registerListener()
        m.install("toolchain_cpp")

        emit(packState("toolchain_cpp", AssetPackStatus.DOWNLOADING, 40L, 100L))
        playAnswers(AssetPackStatus.DOWNLOADING)
        // Simulate a delayed NOT_INSTALLED broadcast from an earlier removePack.
        emit(packState("toolchain_cpp", AssetPackStatus.NOT_INSTALLED))

        assertEquals(listOf(AssetPackStatus.DOWNLOADING), events.toList())
        val card = cardState.card("toolchain_cpp")
        assertEquals(40, card.progressPercent)
        assertEquals(ToolchainAction.CANCEL, card.action)

        // The active Play request is still tracked, so a duplicate install call does not re-fetch.
        m.install("toolchain_cpp")
        verify(exactly = 1) { packManager.fetch(listOf("toolchain_cpp")) }
    }

    @Test
    fun `Play UNKNOWN update is ignored and does not trigger a false decline or strand the request`() {
        val events = Collections.synchronizedList(mutableListOf<Pair<Int, ToolchainFailure?>>())
        val m = manager()
        m.onStateChange = { _, status, _, why, _ -> events.add(status to why) }
        m.registerListener()
        m.install("toolchain_cpp")

        emit(packState("toolchain_cpp", AssetPackStatus.UNKNOWN))

        assertTrue(events.isEmpty(), "Play UNKNOWN must not be forwarded as a decline: $events")

        emit(packState("toolchain_cpp", AssetPackStatus.CANCELED))
        assertEquals(listOf(AssetPackStatus.CANCELED to null), events.toList())

        m.install("toolchain_cpp")
        verify(exactly = 2) { packManager.fetch(listOf("toolchain_cpp")) }
    }

    @Test
    fun `unrecognized Play status code is ignored without aborting an active download`() {
        val cardState = ToolchainCardState(ToolchainCardMode.MANAGER)
        val events = Collections.synchronizedList(mutableListOf<Int>())
        val m = manager()
        m.onStateChange = { packName, status, percent, _, transferId ->
            events.add(status)
            cardState.updateState(packName, status, percent, transferId)
        }
        m.registerListener()
        m.install("toolchain_cpp")

        emit(packState("toolchain_cpp", AssetPackStatus.DOWNLOADING, 30L, 100L))
        playAnswers(AssetPackStatus.DOWNLOADING)
        emit(packState("toolchain_cpp", 9999))

        assertEquals(listOf(AssetPackStatus.DOWNLOADING), events.toList())
        val card = cardState.card("toolchain_cpp")
        assertEquals(30, card.progressPercent)
        assertEquals(ToolchainAction.CANCEL, card.action)
    }

    /** The first-run row of such a pack stayed at "Waiting", with every toolchain behind it, until the person cancelled. */
    @ParameterizedTest
    @ValueSource(ints = [AssetPackStatus.NOT_INSTALLED, AssetPackStatus.UNKNOWN, 9999])
    fun `a request Play has dropped ends as failed and can be made again`(said: Int) {
        val events = Collections.synchronizedList(mutableListOf<Pair<Int, ToolchainFailure?>>())
        val m = manager()
        m.onStateChange = { _, status, _, why, _ -> events.add(status to why) }
        m.registerListener()
        m.install("toolchain_cpp")
        emit(packState("toolchain_cpp", AssetPackStatus.PENDING))

        playAnswers(AssetPackStatus.NOT_INSTALLED)
        emit(packState("toolchain_cpp", said))

        assertEquals(
            listOf(AssetPackStatus.PENDING to null, AssetPackStatus.FAILED to ToolchainFailure.INTERNAL), events.toList(),
        )
        m.install("toolchain_cpp")
        verify(exactly = 2) { packManager.fetch(listOf("toolchain_cpp")) }
    }

    @Test
    fun `Play saying that it had dropped a request does not end the one made since`() {
        val events = Collections.synchronizedList(mutableListOf<Int>())
        val m = manager()
        m.onStateChange = { _, status, _, _, _ -> events.add(status) }
        m.registerListener()
        m.install("toolchain_cpp")
        val answer = playAnswers(AssetPackStatus.NOT_INSTALLED, later = true)
        emit(packState("toolchain_cpp", AssetPackStatus.NOT_INSTALLED))
        m.cancel("toolchain_cpp")
        m.install("toolchain_cpp")

        answer()

        assertTrue(events.isEmpty(), "the new request was reported as ended: $events")
    }

    /** The library tells of the part it was copying as the download was cancelled once it has copied it. */
    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `progress of a cancelled download does not bring its card back until it is asked for again`(ownScreen: Boolean) {
        val cardState = ToolchainCardState(ToolchainCardMode.MANAGER)
        val m = manager()
        val screen = if (ownScreen) m else manager()
        screen.onStateChange = { packName, status, percent, _, transferId ->
            cardState.updateState(packName, status, percent, transferId)
        }
        m.registerListener()
        screen.registerListener()
        m.install("toolchain_cpp")
        emit(packState("toolchain_cpp", AssetPackStatus.TRANSFERRING, 100L, 100L))
        assertEquals(ToolchainAction.CANCEL, cardState.card("toolchain_cpp").action)

        m.cancel("toolchain_cpp")
        cardState.updateState("toolchain_cpp", AssetPackStatus.CANCELED, 0)
        emit(packState("toolchain_cpp", AssetPackStatus.TRANSFERRING, 100L, 100L))
        assertEquals(ToolchainAction.INSTALL, cardState.card("toolchain_cpp").action)

        m.install("toolchain_cpp")
        emit(packState("toolchain_cpp", AssetPackStatus.PENDING))
        assertEquals(ToolchainAction.CANCEL, cardState.card("toolchain_cpp").action)
    }

    /** Only a download under way can be cancelled on Play: one that had ended, or that it goes on with, is delivered. */
    @ParameterizedTest
    @ValueSource(strings = ["queued", "later", "gone", "found"])
    fun `a toolchain delivered though its download was cancelled is given back and not installed`(delivered: String) {
        val delivery = deliverCppPack()
        every { packManager.getPackLocation("toolchain_cpp") } answers {
            if (delivered == "gone") null else mockk { every { assetsPath() } returns delivery.path }
        }
        val events = Collections.synchronizedList(mutableListOf<Int>())
        val m = manager()
        m.onStateChange = { _, status, _, _, _ -> events.add(status) }
        m.registerListener()
        m.install("toolchain_cpp")
        val busy = CountDownLatch(1)
        ioExecutorOf(m).execute { busy.await(5, TimeUnit.SECONDS) }

        if (delivered == "queued") emit(packState("toolchain_cpp", AssetPackStatus.COMPLETED, 100L, 100L))
        m.cancel("toolchain_cpp")
        if (delivered == "later" || delivered == "gone") emit(packState("toolchain_cpp", AssetPackStatus.COMPLETED, 100L, 100L))
        if (delivered == "found") m.reconcileDeliveredPacks()
        busy.countDown()
        awaitIo(m)

        assertEquals(emptyList<String>(), m.getInstalledToolchains())
        assertEquals(listOf(AssetPackStatus.CANCELED), events.toList())
        verify(atLeast = 1) { packManager.removePack("toolchain_cpp") }
    }

    @Test
    fun `duplicate Play COMPLETED after removePack does not overwrite an installed card with FAILED`() {
        val delivery = deliverCppPack()
        var playHasDelivery = true
        every { packManager.getPackLocation("toolchain_cpp") } answers {
            if (!playHasDelivery) null else mockk {
                every { assetsPath() } returns delivery.path
            }
        }
        every { packManager.removePack("toolchain_cpp") } answers {
            playHasDelivery = false
            delivery.deleteRecursively()
            completedPackRemoval()
        }

        val cardState = ToolchainCardState(ToolchainCardMode.MANAGER)
        val events = Collections.synchronizedList(mutableListOf<Pair<Int, ToolchainFailure?>>())
        val m = manager()
        m.onStateChange = { packName, status, percent, why, transferId ->
            events.add(status to why)
            cardState.updateState(packName, status, percent, transferId)
        }
        m.registerListener()
        m.install("toolchain_cpp")

        emit(packState("toolchain_cpp", AssetPackStatus.COMPLETED, 100L, 100L))
        awaitIo(m)
        assertFalse(playHasDelivery)

        // Play Core allows COMPLETED -> COMPLETED re-delivery after removePack deleted the pack dir.
        emit(packState("toolchain_cpp", AssetPackStatus.COMPLETED, 100L, 100L))
        awaitIo(m)

        assertTrue(
            events.none { it.first == AssetPackStatus.FAILED },
            "duplicate COMPLETED after pack release turned an installed toolchain into FAILED: $events",
        )
        val card = cardState.card("toolchain_cpp")
        assertEquals(ToolchainBadge.INSTALLED, card.badge)
        assertEquals(ToolchainAction.REMOVE, card.action)
    }

    @Test
    fun `second listener receiving COMPLETED after another manager installed and released the pack settles as INSTALLED`() {
        val delivery = deliverCppPack()
        var playHasDelivery = true
        every { packManager.getPackLocation("toolchain_cpp") } answers {
            if (!playHasDelivery) null else mockk {
                every { assetsPath() } returns delivery.path
            }
        }
        every { packManager.removePack("toolchain_cpp") } answers {
            playHasDelivery = false
            delivery.deleteRecursively()
            completedPackRemoval()
        }

        val first = manager()
        val firstDone = CountDownLatch(1)
        first.onStateChange = { _, status, _, _, _ ->
            if (status == AssetPackStatus.COMPLETED) firstDone.countDown()
        }
        first.registerListener()
        first.install("toolchain_cpp")

        // Second screen registers after rotation, observes progress, and hears COMPLETED only
        // after the first manager has already installed and removed Play's copy.
        val secondCard = ToolchainCardState(ToolchainCardMode.MANAGER)
        val secondEvents = Collections.synchronizedList(mutableListOf<Pair<Int, ToolchainFailure?>>())
        val second = manager()
        second.onStateChange = { packName, status, percent, why, transferId ->
            secondEvents.add(status to why)
            secondCard.updateState(packName, status, percent, transferId)
        }
        second.registerListener()
        val secondListener = listeners.last()
        secondListener.onStateUpdate(packState("toolchain_cpp", AssetPackStatus.DOWNLOADING, 75L, 100L))
        assertEquals(ToolchainAction.CANCEL, secondCard.card("toolchain_cpp").action)

        val firstListener = listeners.first()
        firstListener.onStateUpdate(packState("toolchain_cpp", AssetPackStatus.COMPLETED, 100L, 100L))
        assertTrue(firstDone.await(5, TimeUnit.SECONDS))
        awaitIo(first)
        assertFalse(playHasDelivery)

        secondListener.onStateUpdate(packState("toolchain_cpp", AssetPackStatus.COMPLETED, 100L, 100L))
        awaitIo(second)

        assertTrue(secondEvents.none { it.first == AssetPackStatus.FAILED }, "unexpected failure: $secondEvents")
        val card = secondCard.card("toolchain_cpp")
        assertEquals(ToolchainBadge.INSTALLED, card.badge)
        assertEquals(ToolchainAction.REMOVE, card.action)
    }

    @Test
    fun `missing assetsPath on COMPLETED for an explicit reinstall still fails with INTERNAL`() {
        File(filesDir, "home/.vscodroid/toolchains.json").writeText(
            """[{"name":"cpp","displayName":"C/C++","binaries":["usr/bin/clang-21"]}]""",
        )
        val events = Collections.synchronizedList(mutableListOf<Pair<Int, ToolchainFailure?>>())
        val m = manager()
        m.onStateChange = { _, status, _, why, _ -> events.add(status to why) }
        m.registerListener()
        m.install("toolchain_cpp")

        emit(packState("toolchain_cpp", AssetPackStatus.COMPLETED, 100L, 100L))
        awaitIo(m)

        assertEquals(listOf(AssetPackStatus.FAILED to ToolchainFailure.INTERNAL), events.toList())
    }

    @Test
    fun `missing assetsPath on COMPLETED for an incomplete installed pack still fails with INTERNAL`() {
        File(filesDir, "home/.vscodroid/toolchains.json").writeText(
            """[{"name":"cpp","displayName":"C/C++","installId":"old"}]""",
        )
        val markerDir = File(filesDir, "home/.vscodroid/toolchain-installing").apply { mkdirs() }
        File(markerDir, "toolchain_cpp.json").writeText(
            """{"name":"cpp","displayName":"C/C++","installId":"in-progress"}""",
        )
        val events = Collections.synchronizedList(mutableListOf<Pair<Int, ToolchainFailure?>>())
        val m = manager()
        m.onStateChange = { _, status, _, why, _ -> events.add(status to why) }
        m.registerListener()

        emit(packState("toolchain_cpp", AssetPackStatus.COMPLETED, 100L, 100L))
        awaitIo(m)

        assertEquals(listOf(AssetPackStatus.FAILED to ToolchainFailure.INTERNAL), events.toList())
    }

    @Test
    fun `missing assetsPath on COMPLETED while another manager is actively installing still fails with INTERNAL`() {
        File(filesDir, "home/.vscodroid/toolchains.json").writeText(
            """[{"name":"cpp","displayName":"C/C++","binaries":["usr/bin/clang-21"]}]""",
        )
        ToolchainManager.installsInFlight.add("toolchain_cpp")
        try {
            val events = Collections.synchronizedList(mutableListOf<Pair<Int, ToolchainFailure?>>())
            val m = manager()
            m.onStateChange = { _, status, _, why, _ -> events.add(status to why) }
            m.registerListener()

            emit(packState("toolchain_cpp", AssetPackStatus.COMPLETED, 100L, 100L))
            awaitIo(m)

            assertEquals(listOf(AssetPackStatus.FAILED to ToolchainFailure.INTERNAL), events.toList())
        } finally {
            ToolchainManager.installsInFlight.remove("toolchain_cpp")
        }
    }

    @Test
    fun `explicit uninstall still reports NOT_INSTALLED and clears the installed card`() {
        val delivery = deliverCppPack()
        every { packManager.getPackLocation("toolchain_cpp") } returns mockk {
            every { assetsPath() } returns delivery.path
        }
        val cardState = ToolchainCardState(ToolchainCardMode.MANAGER)
        val events = Collections.synchronizedList(mutableListOf<Int>())
        val m = manager()
        m.onStateChange = { packName, status, percent, _, transferId ->
            events.add(status)
            cardState.updateState(packName, status, percent, transferId)
        }
        m.registerListener()
        m.install("toolchain_cpp")
        emit(packState("toolchain_cpp", AssetPackStatus.COMPLETED, 100L, 100L))
        awaitIo(m)
        assertEquals(ToolchainBadge.INSTALLED, cardState.card("toolchain_cpp").badge)

        m.uninstall("cpp")
        awaitIo(m)

        assertEquals(listOf(AssetPackStatus.COMPLETED, AssetPackStatus.NOT_INSTALLED), events.toList())
        val card = cardState.card("toolchain_cpp")
        assertEquals(ToolchainBadge.NONE, card.badge)
        assertEquals(ToolchainAction.INSTALL, card.action)
    }
}
