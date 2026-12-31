package com.vscodroid.setup

import android.app.ActivityManager
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.res.Configuration
import android.content.res.Resources
import com.google.android.play.core.assetpacks.AssetPackManagerFactory
import com.vscodroid.service.tsServerMemoryCeilingMb
import com.vscodroid.util.Environment
import com.vscodroid.util.Logger
import com.vscodroid.webview.InMemoryPreferences
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import org.json.JSONObject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class TsServerMemoryCapTest {

    @TempDir
    lateinit var tempDir: File

    private lateinit var filesDir: File
    private lateinit var prefs: InMemoryPreferences
    private lateinit var context: Context

    @BeforeEach
    fun setUp() {
        filesDir = File(tempDir, "files").apply { mkdirs() }
        prefs = InMemoryPreferences()

        mockkObject(Logger)
        every { Logger.d(any(), any()) } just Runs
        every { Logger.i(any(), any()) } just Runs
        every { Logger.w(any(), any()) } just Runs
        every { Logger.w(any(), any(), any()) } just Runs
        every { Logger.e(any(), any()) } just Runs
        every { Logger.e(any(), any(), any()) } just Runs

        val resources = mockk<Resources>()
        every { resources.configuration } returns Configuration().apply { smallestScreenWidthDp = 411 }

        context = mockk(relaxed = true)
        every { context.filesDir } returns filesDir
        every { context.cacheDir } returns File(tempDir, "cache").apply { mkdirs() }
        every { context.resources } returns resources
        every { context.getSharedPreferences(any(), any()) } returns prefs
        every { context.getExternalFilesDir(null) } returns File(tempDir, "external")
        every { context.applicationInfo } returns ApplicationInfo().apply {
            nativeLibraryDir = "/data/app/com.vscodroid/lib/arm64"
        }
        every { context.packageName } returns "com.vscodroid"
        // Environment.buildProcessEnvironment makes a ToolchainManager, whose Play Core setup needs a device.
        mockkStatic(AssetPackManagerFactory::class)
        every { AssetPackManagerFactory.getInstance(any()) } returns mockk(relaxed = true)
    }

    @AfterEach
    fun tearDown() = unmockkAll()

    private fun stubRam(totalMb: Long, isLowRam: Boolean) {
        val am = mockk<ActivityManager>()
        every { am.isLowRamDevice } returns isLowRam
        every { am.getMemoryInfo(any()) } answers {
            val info = firstArg<ActivityManager.MemoryInfo>()
            info.totalMem = totalMb * 1_048_576L
        }
        every { context.getSystemService(ActivityManager::class.java) } returns am
    }

    @Test
    fun `the limit is an eighth of the RAM up to 4 GB, a third of it up to 9, and upstream's above that`() {
        assertEquals(256, tsServerMemoryCeilingMb(totalRamMb = 0L, isLowRam = true))
        assertEquals(256, tsServerMemoryCeilingMb(totalRamMb = 8192L, isLowRam = true))
        assertNull(tsServerMemoryCeilingMb(totalRamMb = 0L, isLowRam = false))
        assertNull(tsServerMemoryCeilingMb(totalRamMb = -512L, isLowRam = false))
        assertEquals(256, tsServerMemoryCeilingMb(totalRamMb = 1024L, isLowRam = false))
        assertEquals(256, tsServerMemoryCeilingMb(totalRamMb = 2048L, isLowRam = false))
        assertEquals(371, tsServerMemoryCeilingMb(totalRamMb = 2968L, isLowRam = false))
        assertEquals(384, tsServerMemoryCeilingMb(totalRamMb = 3072L, isLowRam = false))
        assertEquals(512, tsServerMemoryCeilingMb(totalRamMb = 4096L, isLowRam = false))
        assertEquals(1365, tsServerMemoryCeilingMb(totalRamMb = 4097L, isLowRam = false))
        // What the emulators report that have the memory of a 6 GB phone and of an 8 GB one.
        assertEquals(1828, tsServerMemoryCeilingMb(totalRamMb = 5485L, isLowRam = false))
        assertEquals(2450, tsServerMemoryCeilingMb(totalRamMb = 7351L, isLowRam = false))
        assertEquals(3071, tsServerMemoryCeilingMb(totalRamMb = 9215L, isLowRam = false))
        assertNull(tsServerMemoryCeilingMb(totalRamMb = 9216L, isLowRam = false))
        assertNull(tsServerMemoryCeilingMb(totalRamMb = 11072L, isLowRam = false))
    }

    @Test
    fun `the limit goes to the server, and into no settings file`() {
        // The workbench reads settings.json on top of the user's own settings, so there it beat the limit a
        // person set in the Settings editor. The server gives it to the page as a default.
        val settingsFile = File(Environment.getMachineSettingsPath(context))
        for ((ramMb, limit) in listOf(3072L to "384", 6144L to "2048", 12288L to "")) {
            stubRam(ramMb, isLowRam = false)
            settingsFile.delete()

            FirstRunSetup(context).createDefaultSettingsImpl()

            assertFalse(LIMIT in settingsFile.readText(), "a device with $ramMb MB")
            assertEquals(limit, Environment.buildProcessEnvironment(context, 1234)["VSCODROID_TSSERVER_MEMORY_MB"])
        }
    }

    /** What the launch leaves of settings.json when it holds [setting], on a device whose limit is [limitMb]. */
    private fun refreshed(setting: String, limitMb: Int?, setUp: Boolean = true): String {
        prefs.edit().clear().apply { if (setUp) putString("setup_version", "1.14.2").putInt("setup_version_code", 28) }.commit()
        val settingsFile = File(Environment.getMachineSettingsPath(context)).apply { parentFile!!.mkdirs() }
        settingsFile.writeText("{\n    $setting,\n    \"vscodroid.layout.compactScreen\": true\n}\n")
        FirstRunSetup(context).refreshSettings(settingsFile, limitMb)
        JSONObject(settingsFile.readText().replace(Regex("(?m)//.*$"), ""))
        return settingsFile.readText()
    }

    @Test
    fun `a limit this app wrote into settings json is taken out`() {
        assertFalse(LIMIT in refreshed(""""$LIMIT": 371""", limitMb = 371))
        // The RAM a device reports moves a little with a firmware update.
        assertFalse(LIMIT in refreshed(""""$LIMIT": 373""", limitMb = 371))
        // settings.json is in the backup, so a new phone starts with the old one's limit.
        assertFalse(LIMIT in refreshed(""""$LIMIT": 512""", limitMb = null, setUp = false))
        assertFalse(LIMIT in refreshed(""""$LIMIT": 256""", limitMb = 371, setUp = false))
    }

    @Test
    fun `a limit the person wrote into settings json stays`() {
        for (setting in listOf(
            """"$LIMIT": 1024""",
            """"$LIMIT": 512""",
            """"typescript": { "tsserver": { "maxTsServerMemory": 371 } }""",
            """"js/ts.tsserver.maxMemory": 371""",
            """// "$LIMIT": 371,
    "git.path": "/custom/git"""",
        )) {
            assertTrue(setting in refreshed(setting, limitMb = 371), "lost: $setting")
        }
        // The app never wrote a limit above 512 MB there.
        assertTrue(""""$LIMIT": 1828""" in refreshed(""""$LIMIT": 1828""", limitMb = 1828))
        assertTrue(""""$LIMIT": 512""" in refreshed(""""$LIMIT": 512""", limitMb = null))
        assertTrue(""""$LIMIT": 1024""" in refreshed(""""$LIMIT": 1024""", limitMb = null, setUp = false))
    }

    private companion object {
        const val LIMIT = "typescript.tsserver.maxTsServerMemory"
    }
}
