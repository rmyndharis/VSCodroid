package com.vscodroid.setup

import androidx.lifecycle.Lifecycle
import androidx.recyclerview.widget.RecyclerView
import com.google.android.play.core.assetpacks.model.AssetPackStatus
import com.vscodroid.ToolchainActivity
import com.vscodroid.util.Logger
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import io.mockk.verify
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.lang.reflect.Modifier
import java.util.concurrent.atomic.AtomicBoolean

/**
 * What the Toolchains screen does while it waits for Play, where Play may never say another word:
 * after a cancel the app asked for, and on a download held for Wi-Fi.
 */
class ToolchainPlayWaitsTest {

    private val pack = "toolchain_java"
    private val manager = mockk<ToolchainManager>(relaxed = true)
    private val adapter = mockk<ToolchainPickerAdapter>(relaxed = true)
    private val grid = mockk<RecyclerView>(relaxed = true)
    private val screen = mockk<ToolchainActivity>(relaxed = true)
    private val later = mutableListOf<Pair<Runnable, Long>>()
    private var inFront = Lifecycle.State.RESUMED

    private fun field(name: String) =
        ToolchainActivity::class.java.getDeclaredField(name).apply { isAccessible = true }

    @BeforeEach
    fun setUp() {
        mockkObject(Logger)
        every { Logger.d(any(), any()) } just Runs
        every { Logger.i(any(), any()) } just Runs
        every { Logger.w(any(), any()) } just Runs
        every { Logger.e(any(), any(), any()) } just Runs
        field("tag").set(screen, "ToolchainActivity")
        field("toolchainManager").set(screen, manager)
        field("adapter").set(screen, adapter)
        field("grid").set(screen, grid)
        field("outstanding").set(screen, mutableSetOf<String>())
        field("destroyed").set(screen, AtomicBoolean(false))
        field("lastSeenDownloads").set(screen, emptyMap<String, ToolchainDownloadProgress>())
        ToolchainActivity::class.java.declaredFields.filter { it.name == "askedAboutWifi" }
            .forEach { it.isAccessible = true; it.set(screen, mutableSetOf<String>()) }
        every { grid.postDelayed(any(), any()) } answers { later += firstArg<Runnable>() to secondArg<Long>(); true }
        every { screen.lifecycle.currentState } answers { inFront }
        every {
            screen["showPackState"](
                any<String>(), any<Int>(), any<Int>(), any<ToolchainFailure>(), any<Boolean>(), any<Long>(),
            )
        } answers { callOriginal() }
        every { screen["askForCellularConfirmation"]() } answers { callOriginal() }
    }

    @AfterEach
    fun tearDown() = unmockkAll()

    private fun tapCancel() {
        ToolchainActivity::class.java.declaredMethods.single {
            Modifier.isStatic(it.modifiers) && it.parameterTypes.toList() ==
                listOf(ToolchainActivity::class.java, String::class.java, ToolchainAction::class.java)
        }.apply { isAccessible = true }.invoke(null, screen, pack, ToolchainAction.CANCEL)
    }

    private fun report(status: Int) {
        ToolchainActivity::class.java.declaredMethods.single { it.name == "showPackState" }
            .apply { isAccessible = true }.invoke(screen, pack, status, 0, null, false, null)
    }

    /**
     * Play promises a CANCELED only for a download stopped in the Play Store or its notification,
     * and its library drops every later report of a session it cancelled for the app, so the card
     * waited for one with neither progress nor a button until the screen was opened again.
     */
    @Test
    fun `a cancel Play never reports does not leave the card without a button`() {
        every { manager.cancel(pack) } returns true
        every { adapter.setCancelling(pack, null) } returns true

        tapCancel()

        verify(exactly = 0) { adapter.updateState(any(), any(), any(), any()) }
        val (giveUp, after) = later.single()
        assertTrue(after in 1_000L..10_000L, "the card is without a button for $after ms")
        giveUp.run()
        verify(exactly = 1) { adapter.endCancelWait(pack) }
    }

    @Test
    fun `a cancel whose end is sure to be reported, or not to be, is not timed`() {
        every { manager.cancel(pack) } returns false
        every { adapter.setCancelling(pack, any()) } returns true
        tapCancel()
        verify(exactly = 1) { adapter.updateState(pack, AssetPackStatus.CANCELED, 0, null) }
        assertEquals(emptyList<Pair<Runnable, Long>>(), later)

        // A download without Play holds its toolchain until it has stopped, and always says when it has.
        mockkObject(ToolchainManager.Companion)
        every { ToolchainManager.downloadProgress() } returns mapOf(pack to ToolchainDownloadProgress(7L, 10))
        every { manager.cancel(pack) } returns true
        tapCancel()
        verify(exactly = 1) { adapter.setCancelling(pack, 7L) }
        assertEquals(emptyList<Pair<Runnable, Long>>(), later, "Install is offered while the old download still holds the toolchain")
    }

    /**
     * The Play Store can be set to download over Wi-Fi only. Play then holds the download and lets
     * the app ask about mobile data; the card said nothing but offered Cancel. Asked once a wait:
     * it ends by itself once there is Wi-Fi, and this screen asks Play what it holds at each start.
     */
    @Test
    fun `a download held for Wi-Fi is asked about once`() {
        report(AssetPackStatus.WAITING_FOR_WIFI)
        report(AssetPackStatus.WAITING_FOR_WIFI)
        verify(exactly = 1) { manager.showConfirmationDialog(screen) }

        report(AssetPackStatus.DOWNLOADING)
        report(AssetPackStatus.WAITING_FOR_WIFI)
        verify(exactly = 2) { manager.showConfirmationDialog(screen) }
    }

    @Test
    fun `a download held for Wi-Fi while the screen is away is asked about on return`() {
        inFront = Lifecycle.State.CREATED
        report(AssetPackStatus.WAITING_FOR_WIFI)
        verify(exactly = 0) { manager.showConfirmationDialog(any()) }
        assertTrue(field("confirmationDeferred").getBoolean(screen), "the question is not kept for the next start")

        // The start puts it, and then hears from Play that the pack still waits.
        inFront = Lifecycle.State.STARTED
        report(AssetPackStatus.WAITING_FOR_WIFI)
        verify(exactly = 0) { manager.showConfirmationDialog(any()) }
    }
}
