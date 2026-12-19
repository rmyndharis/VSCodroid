package com.vscodroid.setup

import android.app.ActivityManager
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.res.Configuration
import android.content.res.Resources
import com.vscodroid.service.tsServerMemoryCeilingForDevice
import com.vscodroid.service.tsServerMemoryCeilingMb
import com.vscodroid.util.Environment
import com.vscodroid.util.Logger
import com.vscodroid.webview.InMemoryPreferences
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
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
    fun `tsServerMemoryCeilingMb caps RAM up to 4 GB proportionally and leaves larger devices uncapped`() {
        assertEquals(256, tsServerMemoryCeilingMb(totalRamMb = 0L, isLowRam = true))
        assertEquals(256, tsServerMemoryCeilingMb(totalRamMb = 8192L, isLowRam = true))
        assertNull(tsServerMemoryCeilingMb(totalRamMb = 0L, isLowRam = false))
        assertNull(tsServerMemoryCeilingMb(totalRamMb = -512L, isLowRam = false))
        assertEquals(256, tsServerMemoryCeilingMb(totalRamMb = 1024L, isLowRam = false))
        assertEquals(256, tsServerMemoryCeilingMb(totalRamMb = 2048L, isLowRam = false))
        assertEquals(371, tsServerMemoryCeilingMb(totalRamMb = 2968L, isLowRam = false))
        assertEquals(384, tsServerMemoryCeilingMb(totalRamMb = 3072L, isLowRam = false))
        assertEquals(512, tsServerMemoryCeilingMb(totalRamMb = 4096L, isLowRam = false))
        assertNull(tsServerMemoryCeilingMb(totalRamMb = 4097L, isLowRam = false))
        assertNull(tsServerMemoryCeilingMb(totalRamMb = 8192L, isLowRam = false))
    }

    @Test
    fun `createDefaultSettingsImpl writes maxTsServerMemory only when device RAM is at most 4 GB`() {
        stubRam(totalMb = 3072L, isLowRam = false)
        assertEquals(384, tsServerMemoryCeilingForDevice(context))
        val settingsFile = File(Environment.getMachineSettingsPath(context))

        FirstRunSetup(context).createDefaultSettingsImpl()
        val lowRamJson = JSONObject(settingsFile.readText())
        assertEquals(384, lowRamJson.getInt(TS_SERVER_MAX_MEMORY_KEY))

        settingsFile.delete()
        stubRam(totalMb = 8192L, isLowRam = false)
        assertNull(tsServerMemoryCeilingForDevice(context))

        FirstRunSetup(context).createDefaultSettingsImpl()
        val highRamJson = JSONObject(settingsFile.readText())
        assertFalse(highRamJson.has(TS_SERVER_MAX_MEMORY_KEY))
    }

    @Test
    fun `refreshSettings backfills maxTsServerMemory when absent or only commented`() {
        val settingsFile = File(Environment.getMachineSettingsPath(context)).apply {
            parentFile?.mkdirs()
            writeText(
                """
                {
                    // "$TS_SERVER_MAX_MEMORY_KEY": 2048,
                    "git.path": "/data/app/old/lib/arm64/libgit.so",
                    "vscodroid.layout.compactScreen": true
                }
                """.trimIndent(),
            )
        }
        FirstRunSetup(context).refreshSettings(settingsFile, tsServerMaxMemoryMb = 371)

        val updated = settingsFile.readText()
        assertTrue(updated.contains(""""$TS_SERVER_MAX_MEMORY_KEY": 371"""))
        assertTrue(updated.contains("""// "$TS_SERVER_MAX_MEMORY_KEY": 2048"""))
    }

    @Test
    fun `refreshSettings preserves explicit user dotted or nested maxTsServerMemory`() {
        val settingsFile = File(Environment.getMachineSettingsPath(context)).apply {
            parentFile?.mkdirs()
        }

        val dotted = """
            {
                "$TS_SERVER_MAX_MEMORY_KEY": 1024,
                "vscodroid.layout.compactScreen": true
            }
        """.trimIndent()
        settingsFile.writeText(dotted)
        FirstRunSetup(context).refreshSettings(settingsFile, tsServerMaxMemoryMb = 384)
        assertEquals(1024, JSONObject(settingsFile.readText()).getInt(TS_SERVER_MAX_MEMORY_KEY))

        val nested = """
            {
                "typescript": {
                    "tsserver": {
                        "maxTsServerMemory": 1536
                    }
                },
                "vscodroid.layout.compactScreen": true
            }
        """.trimIndent()
        settingsFile.writeText(nested)
        FirstRunSetup(context).refreshSettings(settingsFile, tsServerMaxMemoryMb = 384)
        val parsedNested = JSONObject(settingsFile.readText())
        assertFalse(parsedNested.has(TS_SERVER_MAX_MEMORY_KEY))
        assertEquals(
            1536,
            parsedNested.getJSONObject("typescript").getJSONObject("tsserver").getInt("maxTsServerMemory"),
        )

        val partialNested = """
            {
                "typescript.tsserver": {
                    "maxTsServerMemory": 768
                },
                "vscodroid.layout.compactScreen": true
            }
        """.trimIndent()
        settingsFile.writeText(partialNested)
        FirstRunSetup(context).refreshSettings(settingsFile, tsServerMaxMemoryMb = 384)
        val parsedPartial = JSONObject(settingsFile.readText())
        assertFalse(parsedPartial.has(TS_SERVER_MAX_MEMORY_KEY))
        assertEquals(
            768,
            parsedPartial.getJSONObject("typescript.tsserver").getInt("maxTsServerMemory"),
        )

        val splitNested = """
            {
                "typescript": {
                    "tsserver.maxTsServerMemory": 896
                },
                "vscodroid.layout.compactScreen": true
            }
        """.trimIndent()
        settingsFile.writeText(splitNested)
        FirstRunSetup(context).refreshSettings(settingsFile, tsServerMaxMemoryMb = 384)
        val parsedSplit = JSONObject(settingsFile.readText())
        assertFalse(parsedSplit.has(TS_SERVER_MAX_MEMORY_KEY))
        assertEquals(896, parsedSplit.getJSONObject("typescript").getInt("tsserver.maxTsServerMemory"))

        for (jsTsVariant in listOf(
            """{"js/ts.tsserver.maxMemory": 1024, "vscodroid.layout.compactScreen": true}""",
            """{"js/ts": {"tsserver": {"maxMemory": 1024}}, "vscodroid.layout.compactScreen": true}""",
            """{"js/ts.tsserver": {"maxMemory": 1024}, "vscodroid.layout.compactScreen": true}""",
            """{"js/ts": {"tsserver.maxMemory": 1024}, "vscodroid.layout.compactScreen": true}""",
        )) {
            settingsFile.writeText(jsTsVariant)
            FirstRunSetup(context).refreshSettings(settingsFile, tsServerMaxMemoryMb = 384)
            val parsed = JSONObject(settingsFile.readText())
            assertFalse(parsed.has(TS_SERVER_MAX_MEMORY_KEY), "unexpected backfill for $jsTsVariant")
        }
    }
}
