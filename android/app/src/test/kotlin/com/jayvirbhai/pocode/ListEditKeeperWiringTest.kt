package com.jayvirbhai.pocode

import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * That the script keeping an inline list edit on screen while the keyboard
 * rises is installed where every page load passes, reads the row before the
 * workbench lays out and scrolls after, and still names what the shipped
 * workbench uses.
 *
 * Source-level, like [TouchContextMenuWiringTest], with the same ceiling: it
 * cannot see whether the scroll lands on a device, only that the script and the
 * bundle still agree on the names it depends on.
 */
class ListEditKeeperWiringTest {

    private companion object {
        const val MAIN_ACTIVITY = "src/main/kotlin/com/jayvirbhai/pocode/MainActivityPageScripts.kt"
        const val WORKBENCH = "src/main/assets/vscode-reh/out/vs/code/browser/workbench/workbench.js"
    }

    /** Comments blanked, because the KDoc names everything the cases look for. */
    private fun mainActivity(): String =
        SourceScan.withoutComments(SourceScan.read(MAIN_ACTIVITY))

    @Test
    fun `the script is installed from the path every page load takes`() {
        val source = mainActivity()
        assertTrue(
            source.contains("internal fun MainActivity.injectListEditKeeper()"),
            "injectListEditKeeper is gone, so New File or Rename on a row low in a long " +
                "Explorer tree makes the keyboard rise and fall without end.",
        )
        val bridgeToken = SourceScan.body(source, "internal fun MainActivity.injectBridgeToken(")
        assertTrue(
            bridgeToken.contains("injectListEditKeeper()"),
            "injectListEditKeeper() is not called from injectBridgeToken, the one path that " +
                "runs again after the workbench switches folders by navigating its own WebView.",
        )
    }

    @Test
    fun `the row is read before layout and scrolled after it`() {
        val script = SourceScan.scriptBody(mainActivity(), "internal fun MainActivity.injectListEditKeeper(")
        listOf(
            "addEventListener('resize'" to "the keyboard reaches the workbench as a resize; " +
                "without this listener nothing runs",
            ".monaco-list-row" to "the row holding the focused input; without it nothing is read",
            "monaco-list-rows" to "the class ListView gives its rows container, which is what " +
                "tells a list row from any other ancestor",
            "requestAnimationFrame" to "the scroll has to run after the workbench's layout and " +
                "before the frame is drawn; run at once, the list has no room to scroll yet",
            "'-monaco-gesturechange'" to "the touch-scroll event ListView listens for; a native " +
                "scroll of the Explorer's list is thrown away",
            "box.getBoundingClientRect().bottom - row.getBoundingClientRect().top" to "how far " +
                "down the row the input box ends; a Settings row can be taller than the list, " +
                "and lining the row's bottom up with the list's scrolls a box near its top out " +
                "of view above",
            "Math.floor(0.4 * viewHeight / height) * height" to "the whole rows a tree's sticky " +
                "headers may cover, at most 40% of the list; the Explorer cancels an edit whose " +
                "row lands under them",
            "Math.min(hidden + height, top - sticky)" to "the extra row of margin, capped at the " +
                "row's top below the sticky headers; scrolled exactly to the bottom edge a pixel " +
                "short cancels the edit, and a full row in a short list pushes the row's top out " +
                "or under a header and cancels it too",
        ).forEach { (name, why) ->
            assertTrue(script.contains(name), "injectListEditKeeper no longer names `$name`: $why")
        }
        assertTrue(
            Regex("""\},\s*true\)""").containsMatchIn(script),
            "the resize listener is not in the capture phase, so it can run after the " +
                "workbench has already taken the row down and has nothing left to read",
        )
    }

    @Test
    fun `the names still describe the shipped workbench`() {
        val workbench = File(WORKBENCH)
        assumeTrue(
            workbench.isFile,
            "no packaged workbench at ${workbench.path}; run scripts/fetch-vscode-oss.sh and " +
                "scripts/package-assets.sh to check the names against the shipped bundle",
        )
        val bundle = workbench.readText()
        listOf(
            "this.rowsContainer.className=\"monaco-list-rows\"" to
                "ListView no longer names its rows container this way, so the script matches no row",
            "\"-monaco-gesturechange\"" to
                "the touch-scroll event was renamed, so the dispatched scroll reaches no listener",
            "tryGetRelativeTop(l.stat)===null&&await l.data.onFinish(\"\",!1)" to
                "the Explorer's cancel-on-scroll changed; the margin the script scrolls by was " +
                "chosen against this check, so measure it again",
            "this.view.getRelativeTop(e,t?.position??this.stickyScrollController?.height)" to
                "a tree no longer counts its sticky headers as covering a row, so the cap below " +
                "them may be moving the row further than needed",
            "this.maxWidgetViewRatio=.4" to
                "the sticky headers' share of the list changed from the 40% the script keeps the " +
                "edited row below",
        ).forEach { (name, why) ->
            assertTrue(bundle.contains(name), "the packaged workbench no longer contains `$name`: $why")
        }
        assertTrue(
            Regex("""scrollTop-=\w+\.translationY""").containsMatchIn(bundle),
            "ListView no longer scrolls by the gesture's translationY, so the dispatched " +
                "event moves nothing",
        )
    }
}
