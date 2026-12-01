package com.vscodroid

import android.content.Context
import android.content.Intent
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.drawable.Icon
import android.os.Build
import com.vscodroid.util.Logger
import io.mockk.ConstantMatcher
import io.mockk.EqMatcher
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import io.mockk.verify
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.lang.reflect.InvocationTargetException

/**
 * Behavioral and wiring coverage for the platform dynamic shortcut publisher in
 * [SplashActivity].
 *
 * The shortcut is published through `ShortcutManager`, `ShortcutInfo`, and `Icon`
 * rather than AndroidX's compat wrappers so the release DEX carries no un-downsampled
 * `BitmapFactory.decodeStream` calls from `ShortcutManagerCompat` or `IconCompat`.
 */
class ToolchainShortcutTest {

    @AfterEach
    fun tearDown() = unmockkAll()

    @Test
    fun `returns false when ShortcutManager is unavailable`() {
        val shortcut = mockk<ShortcutInfo>()

        assertFalse(publishDynamicShortcut(null, shortcut, sdkInt = Build.VERSION_CODES.Q))
        assertFalse(publishDynamicShortcut(null, shortcut, sdkInt = Build.VERSION_CODES.R))
    }

    @Test
    fun `returns false without publishing when maxShortcutCountPerActivity is zero or negative`() {
        val shortcut = mockk<ShortcutInfo>()
        for (limit in listOf(0, -1)) {
            for (sdk in listOf(Build.VERSION_CODES.Q, Build.VERSION_CODES.R)) {
                val manager = mockk<ShortcutManager>(relaxed = true)
                every { manager.maxShortcutCountPerActivity } returns limit

                assertFalse(
                    publishDynamicShortcut(manager, shortcut, sdkInt = sdk),
                    "expected false for maxShortcutCountPerActivity=$limit on API $sdk",
                )
                verify(exactly = 0) { manager.pushDynamicShortcut(any()) }
                verify(exactly = 0) { manager.isRateLimitingActive }
                verify(exactly = 0) { manager.setDynamicShortcuts(any()) }
            }
        }
    }

    @Test
    fun `pushes dynamic shortcut on API 30 and above`() {
        val shortcut = mockk<ShortcutInfo>()
        for (limit in listOf(1, 4)) {
            for (sdk in listOf(Build.VERSION_CODES.R, Build.VERSION_CODES.BAKLAVA)) {
                val manager = mockk<ShortcutManager>(relaxed = true)
                every { manager.maxShortcutCountPerActivity } returns limit

                assertTrue(
                    publishDynamicShortcut(manager, shortcut, sdkInt = sdk),
                    "expected true for maxShortcutCountPerActivity=$limit on API $sdk",
                )
                verify(exactly = 1) { manager.pushDynamicShortcut(shortcut) }
                verify(exactly = 0) { manager.isRateLimitingActive }
                verify(exactly = 0) { manager.setDynamicShortcuts(any()) }
            }
        }
    }

    @Test
    fun `returns false on API 29 when rate limiting is active`() {
        val shortcut = mockk<ShortcutInfo>()
        val manager = mockk<ShortcutManager>(relaxed = true)
        every { manager.maxShortcutCountPerActivity } returns 4
        every { manager.isRateLimitingActive } returns true

        assertFalse(publishDynamicShortcut(manager, shortcut, sdkInt = Build.VERSION_CODES.Q))
        verify(exactly = 1) { manager.isRateLimitingActive }
        verify(exactly = 0) { manager.setDynamicShortcuts(any()) }
        verify(exactly = 0) { manager.pushDynamicShortcut(any()) }
    }

    @Test
    fun `sets dynamic shortcuts on API 29 when rate limiting is inactive`() {
        val shortcut = mockk<ShortcutInfo>()
        for (limit in listOf(1, 4)) {
            val manager = mockk<ShortcutManager>(relaxed = true)
            every { manager.maxShortcutCountPerActivity } returns limit
            every { manager.isRateLimitingActive } returns false
            every { manager.setDynamicShortcuts(listOf(shortcut)) } returns true

            assertTrue(
                publishDynamicShortcut(manager, shortcut, sdkInt = Build.VERSION_CODES.Q),
                "expected true for maxShortcutCountPerActivity=$limit on API 29",
            )
            verify(exactly = 1) { manager.isRateLimitingActive }
            verify(exactly = 1) { manager.setDynamicShortcuts(listOf(shortcut)) }
            verify(exactly = 0) { manager.pushDynamicShortcut(any()) }
        }
    }

    @Test
    fun `returns false on API 29 when setDynamicShortcuts refuses the update`() {
        val shortcut = mockk<ShortcutInfo>()
        val manager = mockk<ShortcutManager>(relaxed = true)
        every { manager.maxShortcutCountPerActivity } returns 4
        every { manager.isRateLimitingActive } returns false
        every { manager.setDynamicShortcuts(listOf(shortcut)) } returns false

        assertFalse(publishDynamicShortcut(manager, shortcut, sdkInt = Build.VERSION_CODES.Q))
        verify(exactly = 1) { manager.setDynamicShortcuts(listOf(shortcut)) }
        verify(exactly = 0) { manager.pushDynamicShortcut(any()) }
    }

    private fun setupActivityForShortcutPublish(
        manager: ShortcutManager?,
        shortcut: ShortcutInfo = mockk(relaxed = true),
        icon: Icon = mockk(relaxed = true),
    ): Pair<SplashActivity, MutableList<String>> {
        val warnings = mutableListOf<String>()
        mockkObject(Logger)
        every { Logger.w(any(), any(), any()) } answers { warnings += secondArg<String>() }

        val anyContext = ConstantMatcher<Context>(true)
        mockkConstructor(Intent::class)
        every {
            constructedWith<Intent>(anyContext, EqMatcher(ToolchainActivity::class.java)).setAction(any())
        } answers { self as Intent }

        mockkConstructor(ShortcutInfo.Builder::class)
        every {
            constructedWith<ShortcutInfo.Builder>(anyContext, EqMatcher("toolchains")).setShortLabel(any())
        } answers { self as ShortcutInfo.Builder }
        every {
            constructedWith<ShortcutInfo.Builder>(anyContext, EqMatcher("toolchains")).setLongLabel(any())
        } answers { self as ShortcutInfo.Builder }
        every {
            constructedWith<ShortcutInfo.Builder>(anyContext, EqMatcher("toolchains")).setIcon(any())
        } answers { self as ShortcutInfo.Builder }
        every {
            constructedWith<ShortcutInfo.Builder>(anyContext, EqMatcher("toolchains")).setIntent(any())
        } answers { self as ShortcutInfo.Builder }
        every {
            constructedWith<ShortcutInfo.Builder>(anyContext, EqMatcher("toolchains")).build()
        } returns shortcut

        val act = mockk<SplashActivity>(relaxed = true)
        SplashActivity::class.java.getDeclaredField("tag").apply {
            isAccessible = true
            set(act, "SplashActivity")
        }
        every { act.getString(R.string.shortcut_toolchains_short) } returns "Toolchains"
        every { act.getString(R.string.shortcut_toolchains_long) } returns "Manage Toolchains"
        every { act.getSystemService(ShortcutManager::class.java) } returns manager
        every { act["publishToolchainShortcut"]() } answers { callOriginal() }

        mockkStatic(Icon::class)
        every { Icon.createWithResource(act, R.drawable.ic_shortcut_toolchain) } returns icon

        return act to warnings
    }

    private fun invokePublishToolchainShortcut(act: SplashActivity): Throwable? {
        val method = SplashActivity::class.java.getDeclaredMethod("publishToolchainShortcut")
            .apply { isAccessible = true }
        return try {
            method.invoke(act)
            null
        } catch (e: InvocationTargetException) {
            e.targetException
        }
    }

    @Test
    fun `publishToolchainShortcut builds shortcut with platform APIs and logs nothing on success`() {
        val shortcut = mockk<ShortcutInfo>(relaxed = true)
        val icon = mockk<Icon>(relaxed = true)
        val manager = mockk<ShortcutManager>(relaxed = true)
        every { manager.maxShortcutCountPerActivity } returns 4
        every { manager.isRateLimitingActive } returns false
        every { manager.setDynamicShortcuts(listOf(shortcut)) } returns true

        val (act, warnings) = setupActivityForShortcutPublish(manager, shortcut, icon)

        val anyContext = ConstantMatcher<Context>(true)
        assertNull(invokePublishToolchainShortcut(act))
        assertEquals(emptyList<String>(), warnings)
        verify(exactly = 1) { Icon.createWithResource(act, R.drawable.ic_shortcut_toolchain) }
        verify(exactly = 1) {
            constructedWith<ShortcutInfo.Builder>(anyContext, EqMatcher("toolchains"))
                .setShortLabel("Toolchains")
        }
        verify(exactly = 1) {
            constructedWith<ShortcutInfo.Builder>(anyContext, EqMatcher("toolchains"))
                .setLongLabel("Manage Toolchains")
        }
        verify(exactly = 1) {
            constructedWith<ShortcutInfo.Builder>(anyContext, EqMatcher("toolchains"))
                .setIcon(icon)
        }
        verify(exactly = 1) {
            constructedWith<Intent>(anyContext, EqMatcher(ToolchainActivity::class.java))
                .setAction(Intent.ACTION_VIEW)
        }
        verify(exactly = 1) {
            constructedWith<ShortcutInfo.Builder>(anyContext, EqMatcher("toolchains"))
                .setIntent(any())
        }
        verify(exactly = 1) {
            constructedWith<ShortcutInfo.Builder>(anyContext, EqMatcher("toolchains"))
                .build()
        }
        verify(exactly = 1) { manager.setDynamicShortcuts(listOf(shortcut)) }
    }

    @Test
    fun `publishToolchainShortcut logs refusal warning when publication returns false`() {
        val (act, warnings) = setupActivityForShortcutPublish(manager = null)

        assertNull(invokePublishToolchainShortcut(act))
        assertEquals(
            listOf("Toolchain shortcut was refused; the screen has no other entry point"),
            warnings,
        )
    }

    @Test
    fun `publishToolchainShortcut swallows and logs exceptions from ShortcutManager`() {
        val manager = mockk<ShortcutManager>(relaxed = true)
        every { manager.maxShortcutCountPerActivity } returns 4
        every { manager.isRateLimitingActive } returns false
        every { manager.setDynamicShortcuts(any()) } throws SecurityException("user locked")

        val (act, warnings) = setupActivityForShortcutPublish(manager)

        assertNull(invokePublishToolchainShortcut(act))
        assertEquals(
            listOf("Could not publish the toolchain shortcut: user locked"),
            warnings,
        )
    }

    @Test
    fun `publishToolchainShortcut forwards Build VERSION SDK_INT to publishDynamicShortcut`() {
        val source = SourceScan.withoutComments(
            SourceScan.read("src/main/kotlin/com/vscodroid/SplashActivity.kt"),
        )
        val rawBody = SourceScan.body(source, "private fun publishToolchainShortcut(")
        val body = rawBody.replace(Regex("\\s+"), " ")

        val callPattern = Regex(
            """publishDynamicShortcut\(\s*getSystemService\(ShortcutManager::class\.java\)\s*,\s*shortcut\s*,\s*Build\.VERSION\.SDK_INT\s*,?\s*\)""",
        )
        assertTrue(
            callPattern.containsMatchIn(body),
            "publishToolchainShortcut must pass Build.VERSION.SDK_INT to publishDynamicShortcut so API 30+ uses pushDynamicShortcut and API 29 uses setDynamicShortcuts. Body: $body",
        )
        assertTrue(
            rawBody.lines().any { "Intent(this, ToolchainActivity::class.java)" in it },
            "publishToolchainShortcut must keep Intent(this, ToolchainActivity::class.java) on one line for scripts/device-test.sh",
        )
    }

    @Test
    fun `app sources do not reference AndroidX shortcut or icon compat wrappers`() {
        val sources = File("src/main/kotlin").walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .sortedBy { it.path }
            .toList()
        assertTrue(sources.size > 10, "only ${sources.size} sources walked; the walk is wrong")

        val banned = listOf("ShortcutManagerCompat", "ShortcutInfoCompat", "IconCompat")
        val offenders = sources.flatMap { file ->
            val code = SourceScan.withoutComments(file.readText())
            banned.mapNotNull { token ->
                if (Regex("""\b$token\b""").containsMatchIn(code)) "${file.path}: $token" else null
            }
        }

        assertEquals(
            emptyList<String>(),
            offenders,
            "AndroidX shortcut/icon compat wrappers pull BitmapFactory.decodeStream without downsampling options into the release DEX: $offenders",
        )
    }
}
