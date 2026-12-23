package com.mangatranslator.pipeline

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class PlacementTest {

    private fun region(text: BoxF, bubble: BoxF?) =
        Region(text, bubble, DetClass.TEXT_BUBBLE, 0.9f)

    @Test
    fun safeRectInsetsBubbleByTenPercent() {
        val safe = Placement.safeRect(
            region(BoxF(60f, 50f, 140f, 90f), BoxF(0f, 0f, 200f, 140f))
        )
        assertEquals(20f, safe.x1, 0.01f)
        assertEquals(14f, safe.y1, 0.01f)
        assertEquals(180f, safe.x2, 0.01f)
        assertEquals(126f, safe.y2, 0.01f)
    }

    @Test
    fun safeRectNeverSmallerThanTextBox() {
        val safe = Placement.safeRect(
            region(BoxF(10f, 10f, 190f, 110f), BoxF(0f, 0f, 200f, 120f))
        )
        assertTrue(safe.x1 <= 10f && safe.y1 <= 10f && safe.x2 >= 190f && safe.y2 >= 110f)
    }

    @Test
    fun safeRectFreeTextUsesTextBox() {
        val text = BoxF(5f, 5f, 105f, 45f)
        assertEquals(text, Placement.safeRect(region(text, null)))
    }

    @Test
    fun safeRectClampsToPage() {
        val safe = Placement.safeRect(
            region(BoxF(180f, 90f, 260f, 130f), BoxF(160f, 70f, 280f, 150f)),
            pageW = 240, pageH = 140,
        )
        assertTrue(safe.x2 <= 240f && safe.y2 <= 140f)
    }

    @Test
    fun fitFontSizePicksLargestThatFits() {
        // Measurer: height = size * 2 lines always; rect height 100 -> size 50.
        val measurer = Placement.TextMeasurer { _, size, _ ->
            Placement.Measured(size * 2f, 2, 10f)
        }
        val fit = Placement.fitFontSize("x", BoxF(0f, 0f, 200f, 100f), measurer)
        assertTrue(fit.fits)
        assertEquals(50f, fit.fontSizePx, 1f)
    }

    @Test
    fun fitFontSizeReportsOverflowAtMinimum() {
        val measurer = Placement.TextMeasurer { _, size, _ ->
            Placement.Measured(size * 20f, 20, 10f)
        }
        val fit = Placement.fitFontSize("long", BoxF(0f, 0f, 100f, 50f), measurer)
        assertFalse(fit.fits)
        assertEquals(10f, fit.fontSizePx, 0.01f)
    }

    @Test
    fun fitBengaliTextInBubbleWithEstimator() {
        val rect = BoxF(0f, 0f, 220f, 140f)
        val fit = Placement.fitFontSize(
            "তুমি কি সত্যিই এটা করতে চাও? আমি তো বিশ্বাসই করতে পারছি না!",
            rect, Placement.estimatingMeasurer,
        )
        assertTrue(fit.fits)
        assertTrue(fit.heightPx <= rect.h)
        assertTrue(fit.fontSizePx >= 10f)
    }

    @Test
    fun biggerBubbleGetsBiggerOrEqualFont() {
        val text = "চলো, আমরা এখনই বেরিয়ে পড়ি।"
        val small = Placement.fitFontSize(text, BoxF(0f, 0f, 140f, 80f), Placement.estimatingMeasurer)
        val big = Placement.fitFontSize(text, BoxF(0f, 0f, 320f, 200f), Placement.estimatingMeasurer)
        assertTrue(big.fontSizePx >= small.fontSizePx)
    }

    @Test
    fun widthEstimatorIgnoresCombiningMarks() {
        // ক্ষ = ক + ্ (virama, non-spacing) + ষ : two base glyphs, not three.
        val units = Placement.estimateWidthUnits("ক্ষ")
        assertTrue(units < 1.6f, "units=$units")
        assertTrue(Placement.estimateWidthUnits("কক") > units - 0.01f)
    }

    @Test
    fun estimateLinesWrapsLongText() {
        assertEquals(1, Placement.estimateLines("হ্যাঁ", 20f, 200f))
        assertTrue(
            Placement.estimateLines(
                "এটা একটা অনেক লম্বা বাক্য যা এক লাইনে ধরবে না কোনোভাবেই", 20f, 120f
            ) > 1
        )
    }
}
