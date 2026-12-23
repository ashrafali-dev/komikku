package com.mangatranslator.pipeline

import kotlin.math.max
import kotlin.math.min

/**
 * Where the translation goes and how big it can be: safe-rectangle math and
 * font fitting. Pure Kotlin, JVM-tested; [AndroidPlacement] supplies the real
 * text measurer (StaticLayout, correct Bengali shaping) and draws.
 */
object Placement {

    /**
     * Safe rectangle for the translation: the bubble inset by 10% (so text
     * stays off the bubble border), but never smaller than the original text
     * box. Free text (no bubble) writes into its own text box.
     */
    fun safeRect(region: Region): BoxF {
        val bb = region.bubbleBox ?: return region.textBox
        return bb.inset(0.10f, 0.10f).union(region.textBox)
    }

    fun safeRect(region: Region, pageW: Int, pageH: Int): BoxF =
        safeRect(region).clamp(pageW.toFloat(), pageH.toFloat())

    /** Result of measuring [text] wrapped at [maxWidth] for one font size. */
    data class Measured(val heightPx: Float, val lineCount: Int, val maxLineWidthPx: Float)

    /** Measures wrapped text. Android implementation uses StaticLayout. */
    fun interface TextMeasurer {
        fun measure(text: String, fontSizePx: Float, maxWidthPx: Float): Measured
    }

    data class FitResult(
        val fontSizePx: Float,
        val lineCount: Int,
        val heightPx: Float,
        /** False when even the minimum size overflows the rect. */
        val fits: Boolean,
    )

    /**
     * Largest font size in [minSizePx]..[maxSizePx] whose wrapped layout fits
     * inside [rect] (height and line width). Binary search on the measurer,
     * so Bengali conjuncts/matra are measured by the real shaper on Android.
     * When nothing fits, returns [minSizePx] with fits=false — the caller
     * still draws (small overflow beats no translation) but knows about it.
     */
    fun fitFontSize(
        text: String,
        rect: BoxF,
        measurer: TextMeasurer,
        minSizePx: Float = 10f,
        maxSizePx: Float = 120f,
    ): FitResult {
        require(rect.w > 0f && rect.h > 0f) { "empty rect" }
        fun fitsAt(size: Float): Measured? {
            val m = measurer.measure(text, size, rect.w)
            return if (m.heightPx <= rect.h && m.maxLineWidthPx <= rect.w + 0.5f) m else null
        }
        val atMin = measurer.measure(text, minSizePx, rect.w)
        if (fitsAt(minSizePx) == null) {
            return FitResult(minSizePx, atMin.lineCount, atMin.heightPx, fits = false)
        }
        var lo = minSizePx
        var hi = maxSizePx
        var bestSize = minSizePx
        var best = atMin
        while (hi - lo > 0.5f) {
            val mid = (lo + hi) / 2f
            val m = fitsAt(mid)
            if (m != null) {
                bestSize = mid
                best = m
                lo = mid
            } else {
                hi = mid
            }
        }
        return FitResult(bestSize, best.lineCount, best.heightPx, fits = true)
    }

    /**
     * Rough width estimate for previews/tests where no real shaper exists.
     * Combining marks (Bengali vowel signs, virama, nukta...) add no advance;
     * everything else counts as one unit. The Android path never uses this —
     * StaticLayout measures the shaped text exactly.
     */
    fun estimateWidthUnits(text: String): Float {
        var units = 0f
        for (ch in text) {
            units += when {
                ch == ' ' -> 0.35f
                Character.getType(ch) == Character.NON_SPACING_MARK.toInt() -> 0f
                Character.getType(ch) == Character.COMBINING_SPACING_MARK.toInt() -> 0.55f
                ch.code in 0x1100..0x11FF || ch.code in 0x2E80..0x9FFF ||
                    ch.code in 0xAC00..0xD7AF -> 1.0f // CJK / Hangul wide
                else -> 0.58f
            }
        }
        return units
    }

    /** Greedy word-wrap line count using [estimateWidthUnits]. */
    fun estimateLines(text: String, fontSizePx: Float, maxWidthPx: Float): Int {
        if (text.isBlank()) return 0
        val words = text.split(Regex("""\s+""")).filter { it.isNotEmpty() }
        if (words.isEmpty()) return 0
        var lines = 1
        var lineUnits = 0f
        val maxUnits = maxWidthPx / fontSizePx
        for (word in words) {
            val w = estimateWidthUnits(word)
            val add = if (lineUnits == 0f) w else lineUnits + 0.35f + w
            if (add <= maxUnits || lineUnits == 0f) {
                lineUnits = add
            } else {
                lines++
                lineUnits = w
            }
        }
        return lines
    }

    /** [TextMeasurer] backed by the estimator above (line height 1.25em). */
    val estimatingMeasurer = TextMeasurer { text, size, maxWidth ->
        val lines = max(1, estimateLines(text, size, maxWidth))
        val longest = text.split(Regex("""\s+"""))
            .maxOfOrNull { estimateWidthUnits(it) * size } ?: 0f
        Measured(
            heightPx = lines * size * 1.25f,
            lineCount = lines,
            maxLineWidthPx = min(longest, maxWidth),
        )
    }
}
