package com.vscodroid

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Invariants for the compact color picker CSS injected by [injectTouchTargetCSS].
 *
 * Upstream sizes `.colorpicker-widget` at 314x190px and lays out a combined
 * color-picker + CSS docs hover up to 400+px wide and 250px tall. On a phone in
 * portrait (narrow width) or landscape (short height), including with an
 * external mouse attached (`pointer: fine`), that covers most of the editor.
 *
 * Reading source rather than rendering, for the same reason
 * [MenuSeparatorFloorTest] and [JsSizedElementFloorTest] do: no JVM test can
 * lay out a WebView stylesheet, so these checks hold the media queries,
 * component geometry arithmetic, coarse `.slider` floor compatibility,
 * standalone header preservation, and `:has()` rule isolation together.
 */
class ColorPickerCompactCssTest {

    private val injected: String =
        SourceScan.body(
            SourceScan.read("src/main/kotlin/com/vscodroid/MainActivityPageScripts.kt"),
            "internal fun MainActivity.injectTouchTargetCSS(",
        )

    private val cssLines: List<String> =
        injected.lineSequence()
            .map { it.trim() }
            .filterNot { it.startsWith("//") }
            .mapNotNull { Regex("""^'(.*)',?$""").find(it)?.groupValues?.get(1) }
            .toList()

    private val fullCss: String = cssLines.joinToString("\n")

    private fun mediaBlock(header: String): String {
        val start = fullCss.indexOf(header)
        assertTrue(start >= 0, "media block `$header` is missing from injectTouchTargetCSS")
        val openBrace = fullCss.indexOf('{', start)
        assertTrue(openBrace >= 0, "media block `$header` has no opening brace")
        var depth = 0
        for (i in openBrace until fullCss.length) {
            if (fullCss[i] == '{') depth++
            if (fullCss[i] == '}' && --depth == 0) {
                return fullCss.substring(openBrace + 1, i)
            }
        }
        error("media block `$header` is not closed")
    }

    private fun blocksIn(css: String): List<Pair<String, String>> {
        val stripped = css.replace(Regex("""/\*[\s\S]*?\*/"""), "")
        val out = mutableListOf<Pair<String, String>>()
        var i = 0
        while (i < stripped.length) {
            val open = stripped.indexOf('{', i)
            if (open == -1) break
            val header = stripped.substring(i, open).trim().replace(Regex("""\s+"""), " ")
            var depth = 1
            var j = open + 1
            while (j < stripped.length && depth > 0) {
                if (stripped[j] == '{') depth++ else if (stripped[j] == '}') depth--
                j++
            }
            assertEquals(0, depth, "unbalanced braces in CSS near `$header`")
            val body = stripped.substring(open + 1, j - 1).trim()
            if (header.isNotEmpty()) {
                out += header to body
            }
            i = j
        }
        return out
    }

    private fun rulesIn(css: String): List<Pair<String, String>> =
        blocksIn(css).flatMap { (header, body) ->
            if (header.startsWith("@")) rulesIn(body) else listOf(header to body)
        }

    private val compactMedia = "@media (max-width: 533px), (max-height: 500px) and (max-width: 960px)"
    private val shortPhoneMedia = "@media (max-height: 500px) and (max-width: 960px)"

    private fun pxProp(rules: List<Pair<String, String>>, selector: String, property: String): Int {
        val decls = rules.find { it.first == selector }?.second
        assertNotNull(decls, "missing CSS rule for `$selector`")
        val match = Regex("""(?<![-\w])${Regex.escape(property)}\s*:\s*(\d+)px""").find(decls!!)
        assertNotNull(match, "missing `$property: <N>px` in `$selector` ($decls)")
        return match!!.groupValues[1].toInt()
    }

    private fun horizontalPaddingPx(rules: List<Pair<String, String>>, selector: String): Int {
        val decls = rules.find { it.first == selector }?.second
        assertNotNull(decls, "missing CSS rule for `$selector`")
        val match = Regex("""(?<![-\w])padding\s*:\s*([^;!]+)""").find(decls!!)
        assertNotNull(match, "missing `padding` in `$selector` ($decls)")
        val tokens = match!!.groupValues[1].trim().split(Regex("""\s+""")).filter { it.isNotEmpty() }
        val values = tokens.map { token ->
            if (token == "0") {
                0
            } else {
                Regex("""^(\d+)px$""").matchEntire(token)?.groupValues?.get(1)?.toInt()
                    ?: error("unsupported padding token `$token` in `$selector`: ${match.groupValues[1]}")
            }
        }
        return when (values.size) {
            1 -> values[0] * 2
            2, 3 -> values[1] * 2
            4 -> values[1] + values[3]
            else -> error("unexpected padding shorthand in `$selector`: ${match.groupValues[1]}")
        }
    }

    @Test
    fun `compact color picker rules gate on viewport size and stay outside pointer coarse`() {
        val coarseBlock = mediaBlock("@media (pointer: coarse)")
        assertFalse(
            coarseBlock.contains(".colorpicker-"),
            "compact color picker rules must not live inside `@media (pointer: coarse)`, or " +
                "phone users with an external mouse (`pointer: fine`) keep the oversized picker",
        )

        val compactBlock = mediaBlock(compactMedia)
        val rules = rulesIn(compactBlock)
        assertTrue(
            rules.any { it.first == ".colorpicker-widget" },
            "compact media block must style `.colorpicker-widget` for narrow portrait and short landscape phone screens",
        )
    }

    @Test
    fun `compact color picker geometry is mutually consistent across hover and standalone modes`() {
        val compactBlock = mediaBlock(compactMedia)
        val rules = rulesIn(compactBlock)

        val widgetHeight = pxProp(rules, ".colorpicker-widget", "height")
        val headerHeight = pxProp(rules, ".colorpicker-header", "height")
        val pickedLineHeight = pxProp(rules, ".colorpicker-header .picked-color", "line-height")
        val headerPickedWidth = pxProp(rules, ".colorpicker-header:not(.standalone-colorpicker) .picked-color", "width")
        val headerOrigWidth = pxProp(rules, ".colorpicker-header:not(.standalone-colorpicker) .original-color", "width")
        val bodyPadding = pxProp(rules, ".colorpicker-body", "padding")
        val satHeight = pxProp(rules, ".colorpicker-body .saturation-wrap", "height")
        val satMinWidth = pxProp(rules, ".colorpicker-body .saturation-wrap", "min-width")
        val stripWidth = pxProp(rules, ".colorpicker-body .strip", "width")
        val stripHeight = pxProp(rules, ".colorpicker-body .strip", "height")
        val overlayHeight = pxProp(rules, ".colorpicker-body .strip .overlay", "height")
        val standaloneStripWidth = pxProp(rules, ".colorpicker-body .standalone-strip", "width")
        val standaloneStripHeight = pxProp(rules, ".colorpicker-body .standalone-strip", "height")
        val standaloneOverlayHeight = pxProp(rules, ".colorpicker-body .standalone-strip .standalone-overlay", "height")
        val stripGap = pxProp(rules, ".colorpicker-body .hue-strip, .colorpicker-body .opacity-strip", "margin-left")
        val insertHeight = pxProp(rules, ".colorpicker-body .insert-button", "height")
        val insertWidth = pxProp(rules, ".colorpicker-body .insert-button", "width")
        val insertRight = pxProp(rules, ".colorpicker-body .insert-button", "right")
        val insertBottom = pxProp(rules, ".colorpicker-body .insert-button", "bottom")

        assertEquals(headerHeight, pickedLineHeight, "picked-color line-height must match header height")
        assertEquals(
            headerHeight + 2 * bodyPadding + satHeight,
            widgetHeight,
            ".colorpicker-widget height must equal header + body padding + saturation height",
        )
        assertEquals(satHeight, stripHeight, ".strip height must match .saturation-wrap height")
        assertEquals(satHeight, overlayHeight, ".strip .overlay height must match .strip height")

        val bodyWidth = 2 * bodyPadding + satMinWidth + 2 * (stripGap + stripWidth)
        assertEquals(
            bodyWidth,
            headerPickedWidth + headerOrigWidth,
            "hover header width must match compact body width so the picker stays aligned",
        )
        assertTrue(bodyWidth < 302, "compact body width ($bodyWidth) must shrink below upstream's 302px minimum")
        assertTrue(widgetHeight < 190, "compact widget height ($widgetHeight) must shrink below upstream's 190px height")

        // Saturation canvas must fill .saturation-wrap 1:1 so high-DPI painting matches pointer drag math.
        val satBoxDecls = rules.find { it.first == ".colorpicker-body .saturation-box" }?.second
        assertNotNull(satBoxDecls, "missing CSS rule for `.colorpicker-body .saturation-box`")
        assertTrue(
            satBoxDecls!!.contains("width: 100%") && satBoxDecls.contains("height: 100%"),
            ".saturation-box must fill .saturation-wrap (width: 100%; height: 100%) so painted colors match drag coordinates",
        )

        // Standalone picker: hover header widths must keep !important behind
        // :not(.standalone-colorpicker), while standalone header widths must omit
        // !important so they shrink the initial layout before JS measures
        // saturationBox.clientWidth without blocking JS inline style.width.
        val hoverPickedDecls = rules.find { it.first == ".colorpicker-header:not(.standalone-colorpicker) .picked-color" }?.second
        val hoverOrigDecls = rules.find { it.first == ".colorpicker-header:not(.standalone-colorpicker) .original-color" }?.second
        assertTrue(
            hoverPickedDecls != null && hoverPickedDecls.contains("!important") &&
                hoverOrigDecls != null && hoverOrigDecls.contains("!important"),
            "hover header widths must keep !important behind :not(.standalone-colorpicker)",
        )
        assertFalse(
            rules.any {
                (it.first == ".colorpicker-header .picked-color" || it.first == ".colorpicker-header .original-color") &&
                    Regex("""(?<![-\w])width\s*:""").containsMatchIn(it.second)
            },
            "unscoped header width rules must not override StandaloneColorPickerWidget's inline widths",
        )
        val standalonePickedDecls = rules.find { it.first == ".colorpicker-header.standalone-colorpicker .picked-color" }?.second
        val standaloneOrigDecls = rules.find { it.first == ".colorpicker-header.standalone-colorpicker .original-color" }?.second
        assertNotNull(standalonePickedDecls, "missing non-!important standalone .picked-color width rule")
        assertNotNull(standaloneOrigDecls, "missing non-!important standalone .original-color width rule")
        assertFalse(
            standalonePickedDecls!!.contains("!important") || standaloneOrigDecls!!.contains("!important"),
            "standalone header width rules must omit !important so StandaloneColorPickerWidget inline style.width still wins",
        )
        val standalonePickedWidth = pxProp(rules, ".colorpicker-header.standalone-colorpicker .picked-color", "width")
        val standaloneOrigWidth = pxProp(rules, ".colorpicker-header.standalone-colorpicker .original-color", "width")
        // Positive controls: horizontalPaddingPx must parse unitless 0 tokens across 1/2/3/4-value shorthands.
        assertEquals(0, horizontalPaddingPx(rulesIn(".sample { padding: 0 !important; }"), ".sample"))
        assertEquals(0, horizontalPaddingPx(rulesIn(".sample { padding: 3px 0 !important; }"), ".sample"))
        assertEquals(6, horizontalPaddingPx(rulesIn(".sample { padding: 0 3px !important; }"), ".sample"))
        assertEquals(0, horizontalPaddingPx(rulesIn(".sample { padding: 2px 0 4px !important; }"), ".sample"))
        assertEquals(3, horizontalPaddingPx(rulesIn(".sample { padding: 2px 0 2px 3px !important; }"), ".sample"))

        // Close button width = 1px border-left + 16px codicon + horizontal padding of .close-icon.
        val closeButtonWidth = 1 + 16 + horizontalPaddingPx(rules, ".colorpicker-header .close-icon")
        assertEquals(
            bodyWidth,
            standalonePickedWidth + standaloneOrigWidth + closeButtonWidth,
            "initial standalone header width must match compact body width before JS measures saturationBox.clientWidth",
        )
        assertEquals(stripWidth, standaloneStripWidth, "standalone strip width must match hover strip width")
        assertEquals(standaloneStripHeight, standaloneOverlayHeight, "standalone overlay height must match standalone strip height")
        assertEquals(
            satHeight,
            standaloneStripHeight + stripGap + insertHeight,
            "standalone strips plus gap and Insert button must match saturation height",
        )
        assertEquals(
            2 * standaloneStripWidth + stripGap,
            insertWidth,
            "Insert button width must align across both standalone strips and their gap",
        )
        assertEquals(bodyPadding, insertRight, "Insert button right inset must match body padding")
        assertEquals(bodyPadding, insertBottom, "Insert button bottom inset must match body padding")
    }

    @Test
    fun `compact strip sliders stay wider than the coarse-pointer slider floor`() {
        val coarseRules = rulesIn(mediaBlock("@media (pointer: coarse)"))
        val sliderFloor = pxProp(coarseRules, ".slider", "min-width")

        val compactRules = rulesIn(mediaBlock(compactMedia))
        val stripWidth = pxProp(compactRules, ".colorpicker-body .strip", "width")
        val standaloneStripWidth = pxProp(compactRules, ".colorpicker-body .standalone-strip", "width")

        // Upstream sets .colorpicker-body .slider { width: calc(100% + 4px) }.
        assertTrue(
            stripWidth + 4 > sliderFloor && standaloneStripWidth + 4 > sliderFloor,
            "compact color picker slider width (${stripWidth + 4}px / ${standaloneStripWidth + 4}px) must stay above the coarse .slider floor (${sliderFloor}px)",
        )
    }

    private fun declarations(body: String): List<String> =
        body.split(";")
            .map { it.trim().replace(Regex("""\s+"""), " ") }
            .filter { it.isNotEmpty() }

    private fun hasIacvtBorderTopFallback(css: String): String? {
        for ((selector, body) in rulesIn(css)) {
            val borderDecls = declarations(body).filter { Regex("""^border-top\s*:""").containsMatchIn(it) }
            if (borderDecls.any { !it.contains("color-mix(") } &&
                borderDecls.any { it.contains("color-mix(") && it.contains("var(") }
            ) {
                return selector
            }
        }
        return null
    }

    private fun splitTopLevelCommas(selector: String): List<String> {
        val parts = mutableListOf<String>()
        val current = StringBuilder()
        var parenDepth = 0
        var bracketDepth = 0
        var quote: Char? = null
        var escaped = false
        for (ch in selector) {
            if (escaped) {
                current.append(ch)
                escaped = false
                continue
            }
            if (ch == '\\') {
                current.append(ch)
                escaped = true
                continue
            }
            if (quote != null) {
                if (ch == quote) quote = null
                current.append(ch)
                continue
            }
            when (ch) {
                '"', '\'' -> {
                    quote = ch
                    current.append(ch)
                }
                '(' -> {
                    parenDepth++
                    current.append(ch)
                }
                ')' -> {
                    if (parenDepth > 0) parenDepth--
                    current.append(ch)
                }
                '[' -> {
                    bracketDepth++
                    current.append(ch)
                }
                ']' -> {
                    if (bracketDepth > 0) bracketDepth--
                    current.append(ch)
                }
                ',' -> if (parenDepth == 0 && bracketDepth == 0) {
                    parts += current.toString().trim()
                    current.setLength(0)
                } else {
                    current.append(ch)
                }
                else -> current.append(ch)
            }
        }
        parts += current.toString().trim()
        return parts
    }

    private fun hasMixedHasSelector(css: String): String? {
        for ((selector, _) in rulesIn(css)) {
            if (selector.contains(":has(")) {
                val parts = splitTopLevelCommas(selector)
                if (parts.any { !it.contains(":has(") }) {
                    return selector
                }
            }
        }
        return null
    }

    @Test
    fun `combined hover clamps isolate has selectors and never clip the compact picker`() {
        val compactBlock = mediaBlock(compactMedia)
        val compactRules = rulesIn(compactBlock)
        val widgetHeight = pxProp(compactRules, ".colorpicker-widget", "height")

        // Positive and negative controls for hasMixedHasSelector(): multi-line selector lists
        // and commented @media blocks mixing plain + :has() must be caught, while commas inside
        // :has(.a, .b) must not false-positive.
        assertNotNull(
            hasMixedHasSelector(".plain,\n  .foo:has(.bar) { color: red; }"),
            "rulesIn() must parse multi-line selector lists so mixed :has() rules cannot slip past isolation checks",
        )
        assertNotNull(
            hasMixedHasSelector("/* leading comment */\n@media (pointer: coarse) {\n  .plain, .foo:has(.bar) { color: red; }\n}"),
            "rulesIn() must strip block comments before recursing into @media blocks so mixed :has() rules inside commented blocks cannot slip past",
        )
        assertEquals(
            null,
            hasMixedHasSelector(".monaco-hover:has(.a, .b) { color: red; }"),
            "hasMixedHasSelector() must split on top-level commas only so valid :has(.a, .b) selectors do not false-positive",
        )
        assertNotNull(
            hasMixedHasSelector(".monaco-hover:has(.a, .b), .plain { color: red; }"),
            "hasMixedHasSelector() must still catch a plain selector paired with :has(.a, .b)",
        )
        assertTrue(
            rulesIn(fullCss).any { it.first.contains(".action-item:has(> .action-label.separator)") },
            "rulesIn(fullCss) must descend into @media (pointer: coarse) past its leading block comment",
        )

        // Never mix :has() with a non-:has() selector in a single rule, so pre-Chromium-105
        // engines drop only the :has() rule.
        val mixed = hasMixedHasSelector(fullCss)
        assertTrue(
            mixed == null,
            "rule `$mixed` mixes :has() with a plain selector; split it so older WebViews keep the plain rule",
        )

        val hoverRowClamp = compactRules.find {
            it.first == ".monaco-hover:has(.colorpicker-widget) .hover-row"
        }
        assertNotNull(
            hoverRowClamp,
            "compact block must clamp .hover-row inside a color-picker hover so diagnostics, copy-button padding and verbosity columns stay within 220px",
        )
        assertTrue(
            hoverRowClamp!!.second.contains("max-width:") && hoverRowClamp.second.contains("box-sizing: border-box"),
            "sibling .hover-row clamp must constrain border-box max-width",
        )

        val hoverContentsClamp = compactRules.find {
            it.first == ".monaco-hover:has(.colorpicker-widget) .hover-row .hover-contents"
        }
        assertNotNull(
            hoverContentsClamp,
            "compact block must clamp all .hover-row .hover-contents (markdown, code blocks and diagnostic markers)",
        )
        assertTrue(
            hoverContentsClamp!!.second.contains("max-width: 100%") &&
                hoverContentsClamp.second.contains("min-width: 0") &&
                hoverContentsClamp.second.contains("box-sizing: border-box") &&
                hoverContentsClamp.second.contains("overflow-wrap: anywhere"),
            "sibling .hover-contents clamp must set max-width: 100%, min-width: 0, border-box sizing and overflow-wrap: anywhere",
        )

        val statusBarClamp = compactRules.find {
            it.first == ".monaco-hover:has(.colorpicker-widget) .hover-row.status-bar .actions"
        }
        assertNotNull(statusBarClamp, "compact block must wrap sibling hover status bar actions when paired with a color picker")
        assertTrue(
            statusBarClamp!!.second.contains("flex-wrap: wrap"),
            "sibling hover status bar actions must wrap so action links do not widen the picker",
        )

        val flexContent = compactRules.find {
            it.first == ".monaco-hover:has(.colorpicker-widget) .monaco-hover-content"
        }
        assertNotNull(flexContent, "compact block must lay out .monaco-hover-content as a flex column for both portrait and landscape phones")
        assertTrue(
            flexContent!!.second.contains("display: flex") && flexContent.second.contains("flex-direction: column"),
            "compact .monaco-hover-content must use flex-direction: column so visual ordering can keep the picker first",
        )

        val pickerOrder = compactRules.find {
            it.first == ".monaco-hover:has(.colorpicker-widget) .monaco-hover-content > .colorpicker-widget"
        }
        assertNotNull(pickerOrder, "compact block must place .colorpicker-widget first with order: -1")
        assertTrue(
            pickerOrder!!.second.contains("order: -1") && pickerOrder.second.contains("flex-shrink: 0"),
            "compact .colorpicker-widget must set order: -1 and flex-shrink: 0 so wrapped markers (hoverOrdinal 1) never push it past Monaco's 250px portrait cap or the short-viewport cap",
        )

        val rowShrink = compactRules.find {
            it.first == ".monaco-hover:has(.colorpicker-widget) .monaco-hover-content > .hover-row"
        }
        assertNotNull(rowShrink, "compact block must prevent sibling .hover-row compression with flex-shrink: 0")
        assertTrue(
            rowShrink!!.second.contains("flex-shrink: 0"),
            "compact .hover-row must set flex-shrink: 0 so diagnostics and docs scroll cleanly below the picker",
        )

        val firstRowSelector =
            ".monaco-hover:has(.colorpicker-widget) .monaco-hover-content > .hover-row:first-child:not(:empty)"
        val solidBorderPattern =
            Regex("""^border-top\s*:\s*1px solid var\(--vscode-editorHoverWidget-border\)\s*!important$""")
        val compactBlocks = blocksIn(compactBlock)

        val unguardedFirstRowIdx = compactBlocks.indexOfFirst { (header, body) ->
            header == firstRowSelector &&
                declarations(body).any { solidBorderPattern.matches(it) }
        }
        assertTrue(
            unguardedFirstRowIdx >= 0,
            "compact block must declare an unguarded solid var(--vscode-editorHoverWidget-border) border-top fallback for Chromium 105-110",
        )
        assertFalse(
            declarations(compactBlocks[unguardedFirstRowIdx].second).any { it.contains("color-mix(") },
            "unguarded solid border-top fallback rule must not contain color-mix(), which triggers CSS IACVT on Chromium 105-110",
        )

        val colorMixSupportsIdx = compactBlocks.indexOfFirst { (header, body) ->
            header.startsWith("@supports") &&
                Regex("""@supports\s*\(\s*color\s*:\s*color-mix\(""").containsMatchIn(header) &&
                rulesIn(body).any { (selector, declBody) ->
                    selector == firstRowSelector &&
                        declarations(declBody).any { decl ->
                            decl.startsWith("border-top:") &&
                                decl.contains("color-mix(") &&
                                decl.contains("var(--vscode-editorHoverWidget-border)") &&
                                decl.endsWith("!important")
                        }
                }
        }
        assertTrue(
            colorMixSupportsIdx >= 0,
            "reordered DOM-first .hover-row color-mix() border-top override must live inside @supports (color: color-mix(...))",
        )
        assertFalse(
            compactBlocks[colorMixSupportsIdx].first.contains("var("),
            "@supports condition for color-mix() must use a literal color, never var(), so Chromium 105-110 evaluates it to false",
        )
        assertTrue(
            unguardedFirstRowIdx < colorMixSupportsIdx,
            "unguarded solid border-top fallback must precede the @supports color-mix() override",
        )

        // Positive control: a single rule combining a border-top fallback with color-mix()+var()
        // fails on Chromium 105-110 due to CSS IACVT and must be rejected.
        assertNotNull(
            hasIacvtBorderTopFallback(
                ".sample { border-top: 1px solid var(--x) !important; border-top: 1px solid color-mix(in srgb, var(--x) 50%, transparent) !important; }",
            ),
            "hasIacvtBorderTopFallback() must catch dual border-top declarations mixing a fallback and color-mix()+var()",
        )
        val iacvtDualBorderRule = hasIacvtBorderTopFallback(fullCss)
        assertTrue(
            iacvtDualBorderRule == null,
            "rule `$iacvtDualBorderRule` combines a border-top fallback with color-mix()+var() in one rule; guard color-mix() with @supports instead",
        )

        val shortRules = rulesIn(mediaBlock(shortPhoneMedia))
        val heightCap = shortRules.find {
            it.first.contains(":has(.colorpicker-widget)") && it.second.contains("max-height:")
        }
        assertNotNull(heightCap, "short-viewport block must cap combined color-picker hover height")
        assertTrue(
            heightCap!!.first.contains(".monaco-resizable-hover:has(> .monaco-hover .colorpicker-widget)"),
            "short-viewport max-height cap must include .monaco-resizable-hover so sash resizing leaves no blank band",
        )
        val floorMatch = Regex("""max\((\d+)px,""").find(heightCap.second)
        assertNotNull(floorMatch, "short-viewport max-height cap must declare a px lower bound so the picker is never clipped")
        val capFloor = floorMatch!!.groupValues[1].toInt()
        assertTrue(
            capFloor >= widgetHeight,
            "short-viewport hover height floor (${capFloor}px) must be >= compact picker height (${widgetHeight}px)",
        )
    }
}
