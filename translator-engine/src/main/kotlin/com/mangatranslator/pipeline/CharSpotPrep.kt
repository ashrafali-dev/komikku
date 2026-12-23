package com.mangatranslator.pipeline

import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * Pure preprocessing / decoding math for the CharSpot Japanese OCR model
 * (muscgab/manga-ocr-charspot, small tier, Apache-2.0). The decode itself
 * (heatmap, box decode, NMS, furigana removal, reading-order chain) lives
 * inside the ONNX graph; Kotlin only prepares the input tensor and maps
 * output ids through the vocab. Recipe verified on the raw Japanese test
 * crops: research/charspot-bench.md (97.8% char accuracy, vs 89.3% for
 * PP-OCRv6 on the same crops).
 */
object CharSpotPrep {

    /** Input budget in 16x16 cells for the small tier. */
    const val BUDGET_CELLS = 256
    const val CELL = 16

    /**
     * Punctuation-combo output strings after the 6,817 vocab characters and
     * the empty/EOS slot (id 6817): ids 6818..6829. Order as listed in the
     * bench notes (`!!`, `!?`, `?!`, `??`, `!!!` … `???`).
     */
    val COMBOS = listOf(
        "!!", "!?", "?!", "??",
        "!!!", "!!?", "!?!", "!??", "?!!", "?!?", "??!", "???"
    )

    /** Full output-string table: vocab characters + empty slot + combos. */
    fun outStrings(characters: List<String>): List<String> =
        characters + "" + COMBOS

    data class Plan(
        /** Resized crop size fed into the canvas (aspect kept). */
        val resizedW: Int,
        val resizedH: Int,
        /** Canvas / tensor size: multiples of 16. */
        val canvasW: Int,
        val canvasH: Int,
    )

    /**
     * Official scale search: the largest s with
     * ceil(h*s/14) * ceil(w*s/14) <= budget; grid gh/gw from that s, final
     * resize scale s*16/14, resized size clamped inside the grid canvas.
     */
    fun plan(cropW: Int, cropH: Int, budget: Int = BUDGET_CELLS): Plan {
        require(cropW > 0 && cropH > 0) { "empty crop" }
        fun cells(s: Double): Double =
            ceil(cropH * s / 14.0) * ceil(cropW * s / 14.0)
        var lo = 0.0
        var hi = 1.0
        while (cells(hi) <= budget) hi *= 2.0
        repeat(60) {
            val mid = (lo + hi) / 2.0
            if (cells(mid) <= budget) lo = mid else hi = mid
        }
        val s = lo
        val gw = ceil(cropW * s / 14.0).toInt().coerceAtLeast(1)
        val gh = ceil(cropH * s / 14.0).toInt().coerceAtLeast(1)
        val scale = s * CELL / 14.0
        val rw = (cropW * scale).roundToInt().coerceIn(1, gw * CELL)
        val rh = (cropH * scale).roundToInt().coerceIn(1, gh * CELL)
        return Plan(rw, rh, gw * CELL, gh * CELL)
    }

    /** Median colour of the border pixels of an ARGB pixel array. */
    fun borderMedianColor(pixels: IntArray, w: Int, h: Int): Int {
        if (w <= 0 || h <= 0 || pixels.isEmpty()) return 0xFFFFFFFF.toInt()
        val border = ArrayList<Int>(2 * w + 2 * h)
        for (x in 0 until w) {
            border.add(pixels[x])
            border.add(pixels[(h - 1) * w + x])
        }
        for (y in 1 until h - 1) {
            border.add(pixels[y * w])
            border.add(pixels[y * w + (w - 1)])
        }
        fun medianChannel(shift: Int): Int {
            val values = border.map { (it shr shift) and 0xFF }.sorted()
            return values[values.size / 2]
        }
        return (0xFF shl 24) or (medianChannel(16) shl 16) or
            (medianChannel(8) shl 8) or medianChannel(0)
    }

    /**
     * Output ids in reading order -> text. [order] holds indices into [ids];
     * out-of-range ids/order entries are skipped, never guessed.
     */
    fun decode(ids: LongArray, order: LongArray, outStrings: List<String>): String {
        val sb = StringBuilder()
        for (k in order) {
            val id = ids.getOrNull(k.toInt()) ?: continue
            sb.append(outStrings.getOrElse(id.toInt()) { "" })
        }
        return sb.toString().trim()
    }
}
