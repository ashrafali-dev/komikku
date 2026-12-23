package com.mangatranslator.pipeline

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class OcrPrepAndDetectorTest {

    @Test
    fun cropMarginIsTwelvePercentAndClamped() {
        val box = OcrPrep.cropBoxWithMargin(BoxF(100f, 100f, 200f, 150f), 1000, 1000)
        assertEquals(88f, box.x1, 0.01f) // 100 - 12% of 100
        assertEquals(94f, box.y1, 0.01f) // 100 - 12% of 50
        assertEquals(212f, box.x2, 0.01f)
        assertEquals(156f, box.y2, 0.01f)
        val edge = OcrPrep.cropBoxWithMargin(BoxF(0f, 0f, 50f, 50f), 60, 60)
        assertEquals(0f, edge.x1, 0.01f)
        assertTrue(edge.x2 <= 60f)
    }

    @Test
    fun alphaFlattensOntoWhiteNeverBlack() {
        val out = OcrPrep.flattenOnWhite(
            intArrayOf(0x00000000, 0x80FF0000.toInt(), 0xFF112233.toInt())
        )
        assertEquals(0xFFFFFFFF.toInt(), out[0]) // transparent -> white
        assertEquals(0xFF, (out[1] ushr 24) and 0xFF)
        assertTrue(((out[1] shr 8) and 0xFF) > 100) // half-red over white is pinkish
        assertEquals(0xFF112233.toInt(), out[2]) // opaque unchanged
    }

    @Test
    fun whiteBorderHasMinimum() {
        assertTrue(OcrPrep.whiteBorderPx(20, 20) >= 8)
        assertTrue(OcrPrep.whiteBorderPx(400, 400) > 8)
    }

    @Test
    fun verticalJapaneseRotatesCounterClockwise() {
        assertEquals(-90f, OcrPrep.VERTICAL_ROTATION_DEGREES, 0.01f)
        assertTrue(OcrPrep.shouldRotate(BoxF(0f, 0f, 60f, 300f), Lang.JA))
        // Multi-column Japanese bubble: slightly taller than wide, still vertical.
        assertTrue(OcrPrep.shouldRotate(BoxF(0f, 0f, 270f, 360f), Lang.JA))
        assertFalse(OcrPrep.shouldRotate(BoxF(0f, 0f, 300f, 60f), Lang.JA))
        // Chinese manhua is horizontal unless clearly vertical.
        assertFalse(OcrPrep.shouldRotate(BoxF(0f, 0f, 270f, 360f), Lang.ZH))
        assertTrue(OcrPrep.shouldRotate(BoxF(0f, 0f, 60f, 300f), Lang.ZH))
        assertFalse(OcrPrep.shouldRotate(BoxF(0f, 0f, 60f, 300f), Lang.KO))
        assertFalse(OcrPrep.shouldRotate(BoxF(0f, 0f, 60f, 300f), Lang.EN))
    }

    @Test
    fun ctcDecodeCollapsesRepeatsAndBlanks() {
        val charset = listOf("a", "b")
        fun row(best: Int): FloatArray {
            val r = FloatArray(4)
            r[best] = 1f
            return r
        }
        val logits = arrayOf(row(1), row(1), row(0), row(2), row(3), row(1))
        assertEquals("ab a", OcrPrep.ctcDecode(logits, charset))
    }

    @Test
    fun lineBoxesFromMaskFindsRows() {
        val w = 100
        val h = 60
        val mask = BooleanArray(w * h)
        for (y in 5 until 15) for (x in 10 until 90) mask[y * w + x] = true
        for (y in 35 until 45) for (x in 10 until 70) mask[y * w + x] = true
        mask[55 * w + 5] = true // speck, dropped
        val boxes = OcrPrep.lineBoxesFromMask(mask, w, h)
        assertEquals(2, boxes.size)
        assertTrue(boxes[0].cy < boxes[1].cy)
    }

    private fun det(cls: Int, score: Float, x1: Float, y1: Float, x2: Float, y2: Float) =
        Detection(cls, score, BoxF(x1, y1, x2, y2))

    @Test
    fun nmsRemovesOverlappingSameClassOnly() {
        val kept = DetectorLogic.nms(
            listOf(
                det(DetClass.BUBBLE, 0.9f, 0f, 0f, 100f, 100f),
                det(DetClass.BUBBLE, 0.8f, 5f, 5f, 105f, 105f),
                det(DetClass.TEXT_BUBBLE, 0.85f, 10f, 10f, 90f, 90f),
            )
        )
        assertEquals(2, kept.size)
        assertEquals(0.9f, kept.first { it.cls == DetClass.BUBBLE }.score, 0.001f)
    }

    @Test
    fun pairRegionsDedupesAndPairsBubble() {
        val regions = DetectorLogic.pairRegions(
            listOf(
                det(DetClass.BUBBLE, 0.93f, 0f, 0f, 200f, 120f),
                det(DetClass.TEXT_BUBBLE, 0.90f, 20f, 20f, 180f, 100f),
                det(DetClass.TEXT_FREE, 0.63f, 18f, 18f, 182f, 102f),
            )
        )
        assertEquals(1, regions.size)
        assertNotNull(regions[0].bubbleBox)
        assertEquals(DetClass.TEXT_BUBBLE, regions[0].label)
    }

    @Test
    fun pairRegionsFreeTextHasNoBubbleAndReadingOrder() {
        val regions = DetectorLogic.pairRegions(
            listOf(
                det(DetClass.TEXT_FREE, 0.8f, 0f, 200f, 100f, 240f),
                det(DetClass.TEXT_FREE, 0.8f, 0f, 0f, 100f, 40f),
            )
        )
        assertEquals(2, regions.size)
        assertNull(regions[0].bubbleBox)
        assertTrue(regions[0].textBox.y1 < regions[1].textBox.y1)
    }
}
