package com.mangatranslator.pipeline

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class BubbleCleanerTest {

    private val white = 0xFFFFFFFF.toInt()
    private val black = 0xFF000000.toInt()
    private val darkPanel = 0xFF101018.toInt()

    @Test
    fun sampleBackgroundFindsWhiteInterior() {
        val pixels = IntArray(1000) { if (it % 10 == 0) darkPanel else white }
        val bg = BubbleCleaner.sampleBackground(pixels)
        assertNotNull(bg)
        assertTrue(bg!!.r > 245 && bg.g > 245 && bg.b > 245)
        assertTrue(bg.isSolid)
    }

    @Test
    fun sampleBackgroundEmptyOrTransparentIsNull() {
        assertNull(BubbleCleaner.sampleBackground(IntArray(0)))
        assertNull(BubbleCleaner.sampleBackground(IntArray(100) { 0x00000000 }))
    }

    @Test
    fun sampleIgnoresDarkPanelOutsideBubble() {
        // 100x100 page: dark panel everywhere, white bubble 20..80 with
        // black text strokes inside 40..60. The sample must come from the
        // bubble interior only — the old ring-sampling bug read the panel.
        val page = IntArray(100 * 100) { darkPanel }
        for (y in 20 until 80) for (x in 20 until 80) page[y * 100 + x] = white
        for (y in 40 until 60) for (x in 40 until 60) {
            if ((x + y) % 3 == 0) page[y * 100 + x] = black
        }
        val region = Region(
            textBox = BoxF(40f, 40f, 60f, 60f),
            bubbleBox = BoxF(20f, 20f, 80f, 80f),
            label = DetClass.TEXT_BUBBLE, score = 0.9f,
        )
        val bg = BubbleCleaner.sampleRegionBackground(page, 100, 100, region)
        assertNotNull(bg)
        assertTrue(bg!!.luminance > 245f, "bg=$bg")
    }

    @Test
    fun whiteBubbleNeverCleansToBlack() {
        // White patch with black strokes.
        val w = 60
        val h = 40
        val pixels = IntArray(w * h) { white }
        for (y in 15 until 25) for (x in 10 until 50) {
            if ((x * y) % 4 == 0) pixels[y * w + x] = black
        }
        val bg = BubbleCleaner.sampleBackground(pixels)!!
        val cleaned = BubbleCleaner.cleanPixels(pixels, w, h, bg)
        assertEquals("solid-fill", cleaned.method)
        for (p in cleaned.pixels) {
            val lum = (((p shr 16) and 0xFF) + ((p shr 8) and 0xFF) + (p and 0xFF)) / 3
            assertTrue(lum > 200, "pixel went dark: lum=$lum")
            assertEquals(0xFF, (p ushr 24) and 0xFF)
        }
    }

    @Test
    fun cleanOnlyWritesMaskPixels() {
        // Coloured artwork patch: non-stroke pixels must be verbatim.
        val w = 40
        val h = 40
        val art = 0xFF3366CC.toInt()
        val pixels = IntArray(w * h) { art }
        for (i in 0 until w) pixels[20 * w + i] = black // one stroke line
        val bg = BubbleCleaner.BgSample(0x33, 0x66, 0xCC, 0.9f, 1f)
        val cleaned = BubbleCleaner.cleanPixels(pixels, w, h, bg)
        // Far from the stroke (beyond 2px dilation): unchanged.
        for (y in 0 until 15) for (x in 0 until w) {
            assertEquals(art, cleaned.pixels[y * w + x])
        }
        // The stroke itself is gone.
        assertEquals(bg.argb, cleaned.pixels[20 * w + 20])
    }

    @Test
    fun blackCleanOnWhiteFailsSanityCheck() {
        val bg = BubbleCleaner.BgSample(255, 255, 255, 0.9f, 1f)
        assertFalse(BubbleCleaner.cleanLooksRight(0f, bg))
        assertTrue(BubbleCleaner.cleanLooksRight(250f, bg))
    }

    @Test
    fun diffusionInpaintForNonSolidBackground() {
        // Gradient background (not solid) with a black stroke.
        val w = 50
        val h = 30
        val pixels = IntArray(w * h) { i ->
            val x = i % w
            val v = 120 + x * 2
            (0xFF shl 24) or (v shl 16) or (v shl 8) or v
        }
        for (x in 5 until 45) pixels[15 * w + x] = black
        val bg = BubbleCleaner.BgSample(170, 170, 170, 0.2f, 40f)
        assertFalse(bg.isSolid)
        val cleaned = BubbleCleaner.cleanPixels(pixels, w, h, bg)
        val mid = cleaned.pixels[15 * w + 25]
        val lum = (((mid shr 16) and 0xFF) + ((mid shr 8) and 0xFF) + (mid and 0xFF)) / 3
        assertTrue(lum in 100..230, "inpainted lum=$lum")
    }

    @Test
    fun ellipseMaskKeepsCornersUntouched() {
        // Korean-webtoon bug (research/e2e-proof.md): white bubble on a dark
        // panel, text box reaching into the bubble-box corners. Without the
        // ellipse limit the corner panel pixels get filled white.
        val w = 100
        val h = 100
        val pixels = IntArray(w * h) { darkPanel }
        val bubble = BoxF(10f, 10f, 90f, 90f)
        for (y in 0 until h) for (x in 0 until w) {
            val dx = (x - 50f) / 40f
            val dy = (y - 50f) / 40f
            if (dx * dx + dy * dy <= 1f) pixels[y * w + x] = white
        }
        for (y in 45 until 55) for (x in 30 until 70) {
            if ((x + y) % 3 == 0) pixels[y * w + x] = black // text strokes
        }
        val bg = BubbleCleaner.BgSample(255, 255, 255, 0.9f, 1f)
        val allowed = BubbleCleaner.ellipseMask(w, h, bubble, 0, 0)
        assertFalse(allowed[12 * w + 12]) // corner: outside the ellipse
        assertTrue(allowed[50 * w + 50]) // centre: inside
        val cleaned = BubbleCleaner.cleanPixels(pixels, w, h, bg, allowed)
        assertEquals("solid-fill(ellipse-mask)", cleaned.method)
        // Corners stay dark panel — no white rectangle.
        assertEquals(darkPanel, cleaned.pixels[12 * w + 12])
        assertEquals(darkPanel, cleaned.pixels[12 * w + 87])
        assertEquals(darkPanel, cleaned.pixels[87 * w + 12])
        // Strokes inside the ellipse are cleaned to the bubble colour.
        assertEquals(white, cleaned.pixels[50 * w + 50])
    }

    @Test
    fun textColorFollowsBackgroundLuminance() {
        val light = BubbleCleaner.BgSample(255, 255, 255, 0.9f, 1f)
        val dark = BubbleCleaner.BgSample(10, 10, 12, 0.9f, 1f)
        assertEquals(0xFF141414.toInt(), BubbleCleaner.textColors(light).first)
        assertEquals(0xFFF5F5F5.toInt(), BubbleCleaner.textColors(dark).first)
    }
}
