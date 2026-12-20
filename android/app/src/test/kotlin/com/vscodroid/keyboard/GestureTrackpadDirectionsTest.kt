package com.vscodroid.keyboard

import com.vscodroid.SourceScan
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Verifies trackpad directional indicators (`← ↑ ↓ →`), adapter wiring,
 * and [ExtraKeyRow.separateArrowKeys] layout switching.
 */
class GestureTrackpadDirectionsTest {

    private fun readKeyboardSource(name: String): String =
        SourceScan.withoutComments(SourceScan.read("src/main/kotlin/com/vscodroid/keyboard/$name"))

    @Test
    fun `GesturePad defines the four directional glyphs in left up down right order`() {
        assertEquals(listOf("←", "↑", "↓", "→"), KeyItem.GesturePad.directionIndicators)
    }

    @Test
    fun `GestureTrackpad exposes directionIndicators and draws them around the crosshair`() {
        val source = readKeyboardSource("GestureTrackpad.kt")

        assertTrue(
            source.contains("var directionIndicators: List<String> = KeyItem.GesturePad.directionIndicators"),
            "GestureTrackpad must expose directionIndicators defaulting to KeyItem.GesturePad.directionIndicators",
        )

        val onDraw = SourceScan.body(source, "override fun onDraw(canvas: Canvas)")
        assertTrue(
            onDraw.contains("directionIndicators.size >= 4") || onDraw.contains("directionIndicators.size < 4"),
            "GestureTrackpad.onDraw must guard against fewer than 4 directionIndicators. It reads:\n$onDraw",
        )
        assertTrue(
            onDraw.contains("cy - (hintPaint.ascent() + hintPaint.descent()) / 2f"),
            "GestureTrackpad.onDraw must vertically center side indicators using ascent and descent. It reads:\n$onDraw",
        )
        for (index in 0..3) {
            assertTrue(
                onDraw.contains("directionIndicators[$index]"),
                "GestureTrackpad.onDraw must draw directionIndicators[$index]. It reads:\n$onDraw",
            )
        }
        assertTrue(
            source.contains("contentDescription = context.getString(R.string.trackpad_description)"),
            "GestureTrackpad must keep trackpad_description accessibility label",
        )
    }

    @Test
    fun `KeyPageAdapter passes directionIndicators from GesturePad to GestureTrackpad`() {
        val source = readKeyboardSource("KeyPageAdapter.kt")
        val onBind = SourceScan.body(source, "override fun onBindViewHolder(")
        assertTrue(
            onBind.contains("directionIndicators = item.directionIndicators"),
            "KeyPageAdapter.onBindViewHolder must pass item.directionIndicators to GestureTrackpad. It reads:\n$onBind",
        )
    }

    @Test
    fun `ExtraKeyRow supports toggling separateArrowKeys and preserves it across config changes`() {
        val source = readKeyboardSource("ExtraKeyRow.kt")
        assertTrue(
            source.contains("var separateArrowKeys: Boolean"),
            "ExtraKeyRow must declare separateArrowKeys property",
        )
        val setter = SourceScan.body(source.substringAfter("var separateArrowKeys: Boolean"), "set(value)")
        assertTrue(
            setter.contains("longPressPopup?.dismiss()") && setter.contains("longPressPopup = null"),
            "separateArrowKeys setter must dismiss any open longPressPopup. It reads:\n$setter",
        )
        assertTrue(
            setter.contains("KeyPages.forSmallestWidthDp(resources.configuration.smallestScreenWidthDp, value)") ||
                setter.contains("KeyPages.forSmallestWidthDp(resources.configuration.smallestScreenWidthDp, separateArrowKeys)"),
            "separateArrowKeys setter must repack pages with KeyPages.forSmallestWidthDp. It reads:\n$setter",
        )
        assertTrue(
            setter.contains("setupDots(targetPage)") &&
                setter.contains("setupAdapter()") &&
                setter.contains("updateDots(targetPage)"),
            "separateArrowKeys setter must rebuild dots, adapter, and sync active dot to targetPage. It reads:\n$setter",
        )
        assertTrue(
            setter.indexOf("setupDots(targetPage)") in 0 until setter.indexOf("setupAdapter()") &&
                setter.indexOf("viewPager.setCurrentItem(targetPage, false)") in 0 until setter.indexOf("updateDots(targetPage)"),
            "separateArrowKeys setter must build dots before setupAdapter and sync active dot after setCurrentItem. It reads:\n$setter",
        )
        assertTrue(
            setter.contains("repacking = true") && setter.contains("repacking = false"),
            "separateArrowKeys setter must suppress transient TalkBack announcements during repack. It reads:\n$setter",
        )
        assertTrue(
            setter.contains("coerceAtMost(pages.lastIndex)") &&
                setter.contains("requestLayout()") &&
                setter.contains("ViewCompat.requestApplyInsets(this)"),
            "separateArrowKeys setter must clamp currentItem and request layout and insets. It reads:\n$setter",
        )

        val onConfig = SourceScan.body(source, "override fun onConfigurationChanged(newConfig: Configuration)")
        assertTrue(
            onConfig.contains("KeyPages.forSmallestWidthDp(newConfig.smallestScreenWidthDp, separateArrowKeys)"),
            "ExtraKeyRow.onConfigurationChanged must pass separateArrowKeys into forSmallestWidthDp. It reads:\n$onConfig",
        )
        assertTrue(
            onConfig.contains("setupDots(targetPage)") &&
                onConfig.indexOf("setupDots(targetPage)") in 0 until onConfig.indexOf("setupAdapter()") &&
                onConfig.indexOf("viewPager.setCurrentItem(targetPage, false)") in 0 until onConfig.indexOf("updateDots(targetPage)") &&
                onConfig.contains("repacking = true") && onConfig.contains("repacking = false"),
            "ExtraKeyRow.onConfigurationChanged must rebuild dots before setupAdapter, sync after setCurrentItem, and guard announcements. It reads:\n$onConfig",
        )

        val pageText = SourceScan.body(source, "private fun pageIndicatorText(position: Int): String")
        assertTrue(
            pageText.contains("pages.size") && !pageText.contains("dots.size"),
            "pageIndicatorText must format pages.size rather than dots.size so counts are never stale. It reads:\n$pageText",
        )
    }
}
