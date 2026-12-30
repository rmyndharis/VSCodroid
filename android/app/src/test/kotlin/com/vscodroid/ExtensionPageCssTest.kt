package com.vscodroid

import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.io.File

/**
 * That the rules which fit the page of an extension to a phone still name what the
 * shipped workbench builds. Its header is laid out by the workbench's own stylesheet,
 * so a rule whose class is gone matches nothing and says nothing: the text of the page
 * is back in a strip of 61px in landscape. How the page looks is row SC-19 of
 * `docs/DEVICE_TEST_CHECKLIST.md`.
 */
class ExtensionPageCssTest {

    private companion object {
        const val WORKBENCH = "src/main/assets/vscode-reh/out/vs/code/browser/workbench/workbench"
    }

    private val rules = SourceScan.scriptBody(
        SourceScan.read("src/main/kotlin/com/vscodroid/MainActivityPageScripts.kt"),
        "internal fun MainActivity.injectTouchTargetCSS(",
    ).lines().map { it.trim() }.filter { it.startsWith("'") && ".extension-editor" in it }

    @Test
    fun `a finger scrolls a page whose header takes more than half of it`() {
        assertTrue(
            rules.any { it.startsWith("'.extension-editor.scrolls {") && "overflow-y: auto !important" in it },
            "the workbench scrolls such a page for the wheel only, and what lies below the header is out of reach",
        )
    }

    @Test
    fun `the names still describe the shipped workbench`() {
        val css = File("$WORKBENCH.css")
        val js = File("$WORKBENCH.js")
        assumeTrue(css.isFile && js.isFile, "no packaged workbench; run scripts/fetch-vscode-oss.sh and scripts/package-assets.sh")
        val shipped = css.readText() + js.readText()
        val names = rules.flatMap { rule -> Regex("""\.([a-z][a-z-]+)""").findAll(rule.substringBefore('{')).map { it.groupValues[1] } }.toSet()
        assertTrue(names.size >= 12, "found only $names; the rules moved or changed shape")
        for (name in names) assertTrue(name in shipped, "the workbench no longer has the class `$name`, so its rule matches nothing")
    }
}
