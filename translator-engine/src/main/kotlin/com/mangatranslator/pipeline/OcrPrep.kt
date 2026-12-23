package com.mangatranslator.pipeline

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Pure crop preparation + OCR post-processing. [OcrEngine] (Android / ONNX
 * Runtime) calls into this; everything here is JVM-tested.
 *
 * Crop recipe, from measured behaviour on raw JP/ZH/KO pages:
 *  - OCR reads the detector's text crop only, expanded by a 12% margin so
 *    strokes touching the box edge are not clipped;
 *  - alpha is flattened onto white first (transparent pixels otherwise read
 *    as black garbage in the tensor);
 *  - a white border is padded around the crop so the line detector sees the
 *    text as interior, not edge;
 *  - vertical Japanese columns are rotated 90 degrees **counter-clockwise**
 *    before OCR (clockwise was measured to produce garbage).
 */
object OcrPrep {

    const val MARGIN_FRACTION = 0.12f

    /** Counter-clockwise rotation for vertical text, in degrees. */
    const val VERTICAL_ROTATION_DEGREES = -90f

    /** Text box expanded by 12% of its own size on every side, page-clamped. */
    fun cropBoxWithMargin(textBox: BoxF, pageW: Int, pageH: Int): BoxF =
        textBox.expandBy(MARGIN_FRACTION, MARGIN_FRACTION)
            .clamp(pageW.toFloat(), pageH.toFloat())

    /** White border thickness for a crop of this size. */
    fun whiteBorderPx(cropW: Int, cropH: Int): Int =
        max(8, (min(cropW, cropH) * 0.04f).roundToInt())

    /**
     * Composite ARGB pixels over white and force opaque alpha.
     * A fully transparent pixel becomes white, never black.
     */
    fun flattenOnWhite(pixels: IntArray): IntArray {
        val out = IntArray(pixels.size)
        for (i in pixels.indices) {
            val p = pixels[i]
            val a = (p ushr 24) and 0xFF
            if (a == 0xFF) {
                out[i] = p or 0xFF000000.toInt()
            } else {
                val inv = 255 - a
                val r = (((p shr 16) and 0xFF) * a + 255 * inv) / 255
                val g = (((p shr 8) and 0xFF) * a + 255 * inv) / 255
                val b = ((p and 0xFF) * a + 255 * inv) / 255
                out[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        return out
    }

    /**
     * Should this crop be rotated CCW before OCR?
     *
     * Japanese dialogue is vertical even in multi-column bubbles whose box is
     * only slightly taller than wide, so for JA rotate unless the crop is
     * clearly horizontal (wider than 1.5x its height). Chinese manhua text is
     * usually horizontal; rotate only clearly vertical crops. Korean webtoon
     * and English text are horizontal.
     */
    fun shouldRotate(box: BoxF, lang: Lang): Boolean = when (lang) {
        Lang.JA -> box.w <= box.h * 1.5f
        Lang.ZH -> box.h > box.w * 1.4f
        Lang.KO, Lang.EN -> false
    }

    /**
     * CTC greedy decode for PP-OCR recognizers.
     * Class 0 = blank, class i+1 = charset[i], last class = space
     * (PaddleOCR convention).
     */
    fun ctcDecode(logits: Array<FloatArray>, charset: List<String>): String {
        val sb = StringBuilder()
        var prev = -1
        for (row in logits) {
            if (row.isEmpty()) continue
            var best = 0
            var bestV = row[0]
            for (i in 1 until row.size) {
                if (row[i] > bestV) {
                    bestV = row[i]
                    best = i
                }
            }
            if (best != prev && best != 0) {
                when {
                    best - 1 < charset.size -> sb.append(charset[best - 1])
                    best == charset.size + 1 -> sb.append(' ')
                }
            }
            prev = best
        }
        return sb.toString()
    }

    /**
     * DBNet probability map -> line boxes: threshold, connected components,
     * drop specks, merge boxes sharing a text row, sort top-to-bottom.
     * (Simplified post-processing: no polygon unclip; the caller pads boxes.)
     */
    fun lineBoxesFromMask(mask: BooleanArray, w: Int, h: Int): List<BoxF> {
        val seen = BooleanArray(w * h)
        val boxes = ArrayList<BoxF>()
        val stack = ArrayDeque<Int>()
        for (start in mask.indices) {
            if (!mask[start] || seen[start]) continue
            var minX = w
            var minY = h
            var maxX = 0
            var maxY = 0
            var count = 0
            stack.addLast(start)
            seen[start] = true
            while (stack.isNotEmpty()) {
                val i = stack.removeLast()
                val x = i % w
                val y = i / w
                count++
                if (x < minX) minX = x
                if (x > maxX) maxX = x
                if (y < minY) minY = y
                if (y > maxY) maxY = y
                for ((dx, dy) in arrayOf(1 to 0, -1 to 0, 0 to 1, 0 to -1)) {
                    val nx = x + dx
                    val ny = y + dy
                    if (nx in 0 until w && ny in 0 until h) {
                        val ni = ny * w + nx
                        if (mask[ni] && !seen[ni]) {
                            seen[ni] = true
                            stack.addLast(ni)
                        }
                    }
                }
            }
            if (count >= 12 && maxX - minX >= 6 && maxY - minY >= 5) {
                boxes.add(
                    BoxF(minX.toFloat(), minY.toFloat(), (maxX + 1).toFloat(), (maxY + 1).toFloat())
                )
            }
        }
        return mergeRowBoxes(boxes)
    }

    /** Merge boxes that overlap vertically by more than half the smaller height. */
    fun mergeRowBoxes(boxes: List<BoxF>): List<BoxF> {
        val merged = ArrayList<BoxF>()
        for (b in boxes.sortedBy { it.cy }) {
            val last = merged.lastOrNull()
            if (last != null &&
                min(b.y2, last.y2) - max(b.y1, last.y1) > 0.5f * min(b.h, last.h)
            ) {
                merged[merged.lastIndex] = last.union(b)
            } else {
                merged.add(b)
            }
        }
        return merged.sortedWith(compareBy({ it.cy }, { it.cx }))
    }
}
