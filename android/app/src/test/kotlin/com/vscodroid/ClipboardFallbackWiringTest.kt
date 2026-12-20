package com.vscodroid

import com.vscodroid.setup.finishTestProcess
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Verifies that `injectClipboardReadFallback()` is wired into every page bootstrap
 * (`injectBridgeToken()`), patches both `readText` and `writeText` onto `AndroidBridge`,
 * and passes all JS behavioral cases in `scripts/test-clipboard-fallback.js`.
 */
class ClipboardFallbackWiringTest {

    private companion object {
        const val PAGE_SCRIPTS = "src/main/kotlin/com/vscodroid/MainActivityPageScripts.kt"
        const val BRIDGE = "src/main/kotlin/com/vscodroid/bridge/AndroidBridge.kt"
    }

    @Test
    fun `clipboard fallback is called from injectBridgeToken`() {
        val source = SourceScan.withoutComments(SourceScan.read(PAGE_SCRIPTS))
        assertTrue(
            source.contains("internal fun MainActivity.injectClipboardReadFallback()"),
            "injectClipboardReadFallback() declaration is missing from MainActivityPageScripts.kt",
        )
        val bridgeToken = SourceScan.body(source, "internal fun MainActivity.injectBridgeToken(")
        assertTrue(
            bridgeToken.contains("injectClipboardReadFallback()"),
            "injectClipboardReadFallback() is not invoked from injectBridgeToken()",
        )
    }

    @Test
    fun `clipboard fallback wraps both readText and writeText and matches AndroidBridge`() {
        val pageSource = SourceScan.withoutComments(SourceScan.read(PAGE_SCRIPTS))
        val script = SourceScan.scriptBody(pageSource, "internal fun MainActivity.injectClipboardReadFallback(")
        listOf(
            "__vscodroidClipboardPatched",
            "window.Clipboard.prototype",
            "readText",
            "writeText",
            "AndroidBridge.readFromClipboard",
            "AndroidBridge.copyToClipboard",
        ).forEach { token ->
            assertTrue(
                script.contains(token),
                "injectClipboardReadFallback() script is missing `$token`",
            )
        }

        val bridgeSource = SourceScan.withoutComments(SourceScan.read(BRIDGE))
        val copyMethod = SourceScan.body(bridgeSource, "fun copyToClipboard(")
        val readMethod = SourceScan.body(bridgeSource, "fun readFromClipboard(")
        assertTrue(
            copyMethod.contains("security.validateToken(authToken)"),
            "AndroidBridge.copyToClipboard must validate authToken",
        )
        assertTrue(
            readMethod.contains("security.validateToken(authToken)"),
            "AndroidBridge.readFromClipboard must validate authToken",
        )
    }

    @Test
    fun `clipboard fallback JS behavioral suite passes`() {
        val result = finishTestProcess(
            ProcessBuilder("node", "scripts/test-clipboard-fallback.js")
                .directory(File("../.."))
                .redirectErrorStream(true)
                .start(),
            timeoutMillis = 20_000,
        )
        assertEquals(0, result.first, result.second)
    }
}
