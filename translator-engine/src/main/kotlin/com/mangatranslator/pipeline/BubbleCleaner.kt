package com.mangatranslator.pipeline

import kotlin.math.max
import kotlin.math.sqrt

/**
 * Bubble cleaning: erase the original writing, keep everything else.
 *
 * The black-background bug (a white bubble turning into a black box) is made
 * structurally impossible here:
 *  1. The background colour is sampled **only from inside the bubble**, with
 *     the text area excluded — never from a ring outside the bubble (that
 *     ring touches the dark panel and poisons the sample), never a default.
 *     No sample -> no fill, original pixels untouched.
 *  2. Writes are **mask-restricted**: only stroke pixels (far from the
 *     background colour, dilated twice) change. Every other pixel is copied
 *     verbatim, so a whole bubble can never turn black.
 *  3. Filled pixels are forced opaque.
 *  4. When a bubble box exists, writes are further restricted to the
 *     bubble **ellipse** (axes at 98.5% of the box): the text-box corners
 *     stick out of a round bubble, and filling them paints white rectangles
 *     onto the dark panel around it (seen on a Korean webtoon page,
 *     research/e2e-proof.md).
 *  5. After cleaning, the cleaned stroke area's mean luminance is checked
 *     against the sampled background; a mismatch falls back to solid fill
 *     with the sampled colour.
 *
 * Method: solid/near-solid bubble -> mode-colour solid fill (instant);
 * artwork/gradient under the text -> diffusion inpaint over the stroke mask
 * (pure Kotlin, no OpenCV; thin strokes only — large SFX stays approximate).
 *
 * This file is pure pixel logic (ARGB IntArrays), JVM-tested.
 * [AndroidBubbleCleaner] is the Bitmap shell.
 */
object BubbleCleaner {

    data class BgSample(
        val r: Int, val g: Int, val b: Int,
        /** Fraction of sampled pixels in the winning colour bucket (0..1). */
        val coverage: Float,
        /** Luminance std-dev of pixels near the mode colour. */
        val std: Float,
    ) {
        val luminance: Float get() = (r + g + b) / 3f
        val isSolid: Boolean get() = coverage >= 0.45f && std <= 16f
        val argb: Int get() = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }

    data class CleanPixels(
        val pixels: IntArray,
        val method: String,
        val maskCount: Int,
    )

    /**
     * Background colour from interior pixels: mode colour via 4-bit-per-
     * channel quantization, then the median of the winning bucket.
     * Transparent pixels are ignored. Returns null for no usable sample.
     */
    fun sampleBackground(pixels: IntArray): BgSample? {
        val usable = pixels.filter { ((it ushr 24) and 0xFF) >= 128 }
        if (usable.isEmpty()) return null
        fun key(p: Int): Int =
            ((((p shr 16) and 0xFF) shr 4) shl 8) or
                ((((p shr 8) and 0xFF) shr 4) shl 4) or
                ((p and 0xFF) shr 4)
        val counts = HashMap<Int, Int>()
        for (p in usable) counts[key(p)] = (counts[key(p)] ?: 0) + 1
        val (modeKey, modeCount) = counts.maxByOrNull { it.value } ?: return null

        val rs = ArrayList<Int>()
        val gs = ArrayList<Int>()
        val bs = ArrayList<Int>()
        for (p in usable) {
            if (key(p) == modeKey) {
                rs.add((p shr 16) and 0xFF)
                gs.add((p shr 8) and 0xFF)
                bs.add(p and 0xFF)
            }
        }
        fun median(v: List<Int>): Int = v.sorted()[v.size / 2]
        val r = median(rs)
        val g = median(gs)
        val b = median(bs)

        var n = 0
        var sum = 0.0
        var sum2 = 0.0
        for (p in usable) {
            if (colorDistance(p, r, g, b) < 28.0) {
                val lum = (((p shr 16) and 0xFF) + ((p shr 8) and 0xFF) + (p and 0xFF)) / 3.0
                n++
                sum += lum
                sum2 += lum * lum
            }
        }
        val std = if (n > 10) {
            val mean = sum / n
            sqrt(max(0.0, sum2 / n - mean * mean)).toFloat()
        } else 99f
        return BgSample(r, g, b, modeCount.toFloat() / usable.size, std)
    }

    /**
     * Sample a region's background from page pixels: inside the bubble box
     * (or the text box for free text), excluding the text box itself.
     * Pixels outside the bubble are never looked at.
     */
    fun sampleRegionBackground(
        pagePixels: IntArray, pageW: Int, pageH: Int, region: Region,
    ): BgSample? {
        val bb = (region.bubbleBox ?: region.textBox).clamp(pageW.toFloat(), pageH.toFloat())
        val x1 = bb.x1.toInt()
        val y1 = bb.y1.toInt()
        val x2 = bb.x2.toInt()
        val y2 = bb.y2.toInt()
        if (x2 <= x1 || y2 <= y1) return null
        val tb = region.textBox.expand(4f)
        val area = (x2 - x1) * (y2 - y1)
        val step = max(1, area / 20000)
        val sample = ArrayList<Int>()
        var i = 0
        for (y in y1 until y2) {
            for (x in x1 until x2) {
                if (i % step == 0 && (x < tb.x1 || x > tb.x2 || y < tb.y1 || y > tb.y2)) {
                    sample.add(pagePixels[y * pageW + x])
                }
                i++
            }
        }
        if (sample.size >= 50) return sampleBackground(sample.toIntArray())
        // Bubble barely bigger than its text: fall back to the whole interior
        // (still inside the bubble — the mode colour wins over the strokes).
        val interior = ArrayList<Int>()
        var j = 0
        for (y in y1 until y2) for (x in x1 until x2) {
            if (j % step == 0) interior.add(pagePixels[y * pageW + x])
            j++
        }
        return sampleBackground(interior.toIntArray())
    }

    /** Stroke mask: pixels far from the background colour, dilated twice. */
    fun strokeMask(pixels: IntArray, w: Int, h: Int, bg: BgSample): BooleanArray {
        var mask = BooleanArray(w * h)
        for (i in pixels.indices) {
            mask[i] = colorDistance(pixels[i], bg.r, bg.g, bg.b) > 42.0
        }
        mask = dilate(mask, w, h)
        mask = dilate(mask, w, h)
        return mask
    }

    /**
     * Ellipse inscribed in [bubbleBox] (axes scaled by 0.985, as in the
     * e2e proof), as an allowed-write mask over a patch whose top-left
     * corner sits at ([patchX], [patchY]) in page pixels.
     */
    fun ellipseMask(
        patchW: Int, patchH: Int, bubbleBox: BoxF, patchX: Int, patchY: Int,
    ): BooleanArray {
        val cx = (bubbleBox.x1 + bubbleBox.x2) / 2f - patchX
        val cy = (bubbleBox.y1 + bubbleBox.y2) / 2f - patchY
        val a = max(1f, (bubbleBox.x2 - bubbleBox.x1) / 2f * 0.985f)
        val b = max(1f, (bubbleBox.y2 - bubbleBox.y1) / 2f * 0.985f)
        val out = BooleanArray(patchW * patchH)
        for (y in 0 until patchH) for (x in 0 until patchW) {
            val dx = (x - cx) / a
            val dy = (y - cy) / b
            out[y * patchW + x] = dx * dx + dy * dy <= 1f
        }
        return out
    }

    /**
     * Clean one patch (the text box area). Only mask pixels change; the rest
     * of [pixels] is returned verbatim. [allowed] (the bubble ellipse) can
     * only shrink the write mask, never grow it.
     */
    fun cleanPixels(
        pixels: IntArray, w: Int, h: Int, bg: BgSample,
        allowed: BooleanArray? = null,
    ): CleanPixels {
        var mask = strokeMask(pixels, w, h, bg)
        if (allowed != null && allowed.size == mask.size) {
            mask = BooleanArray(mask.size) { mask[it] && allowed[it] }
        }
        val out = pixels.copyOf()
        var method: String
        if (bg.isSolid) {
            solidFill(out, mask, bg)
            method = if (allowed != null) "solid-fill(ellipse-mask)" else "solid-fill"
        } else {
            diffusionInpaint(out, mask, w, h)
            method = "diffusion-inpaint"
        }
        // Sanity: cleaned stroke area must sit near the sampled background
        // luminance. A white bubble cleaned toward black fails this.
        var sum = 0.0
        var n = 0
        for (i in out.indices) {
            if (mask[i]) {
                val p = out[i]
                sum += (((p shr 16) and 0xFF) + ((p shr 8) and 0xFF) + (p and 0xFF)) / 3.0
                n++
            }
        }
        if (n > 20 && method != "solid-fill" && !cleanLooksRight((sum / n).toFloat(), bg)) {
            solidFill(out, mask, bg)
            method = "solid-fill(fallback)"
        }
        for (i in out.indices) if (mask[i]) out[i] = out[i] or 0xFF000000.toInt()
        return CleanPixels(out, method, n)
    }

    /** True when a cleaned area's mean luminance is plausible for [bg]. */
    fun cleanLooksRight(cleanedMeanLuminance: Float, bg: BgSample): Boolean =
        kotlin.math.abs(cleanedMeanLuminance - bg.luminance) <= 70f

    /** Text colour + halo colour for writing on [bg]. */
    fun textColors(bg: BgSample): Pair<Int, Int> {
        val dark = 0xFF141414.toInt()
        val light = 0xFFF5F5F5.toInt()
        return if (bg.luminance > 140f) dark to light else light to dark
    }

    fun colorDistance(p: Int, r: Int, g: Int, b: Int): Double {
        val dr = ((p shr 16) and 0xFF) - r
        val dg = ((p shr 8) and 0xFF) - g
        val db = (p and 0xFF) - b
        return sqrt((dr * dr + dg * dg + db * db).toDouble())
    }

    private fun solidFill(pixels: IntArray, mask: BooleanArray, bg: BgSample) {
        for (i in pixels.indices) if (mask[i]) pixels[i] = bg.argb
    }

    fun dilate(mask: BooleanArray, w: Int, h: Int): BooleanArray {
        val out = mask.copyOf()
        for (y in 0 until h) for (x in 0 until w) {
            if (!mask[y * w + x]) continue
            for (dy in -1..1) for (dx in -1..1) {
                val nx = x + dx
                val ny = y + dy
                if (nx in 0 until w && ny in 0 until h) out[ny * w + nx] = true
            }
        }
        return out
    }

    /**
     * Multi-pass diffusion inpaint: repeatedly fill mask boundary pixels
     * with the average of their known neighbours. Fine for thin strokes.
     */
    private fun diffusionInpaint(pixels: IntArray, mask: BooleanArray, w: Int, h: Int) {
        val known = BooleanArray(w * h) { !mask[it] }
        var remaining = mask.count { it }
        var guard = 0
        while (remaining > 0 && guard < max(w, h) * 2) {
            guard++
            val filledNow = ArrayList<Int>()
            for (y in 0 until h) for (x in 0 until w) {
                val i = y * w + x
                if (known[i]) continue
                var sr = 0
                var sg = 0
                var sb = 0
                var n = 0
                for ((dx, dy) in arrayOf(1 to 0, -1 to 0, 0 to 1, 0 to -1)) {
                    val nx = x + dx
                    val ny = y + dy
                    if (nx in 0 until w && ny in 0 until h && known[ny * w + nx]) {
                        val p = pixels[ny * w + nx]
                        sr += (p shr 16) and 0xFF
                        sg += (p shr 8) and 0xFF
                        sb += p and 0xFF
                        n++
                    }
                }
                if (n > 0) {
                    pixels[i] = (0xFF shl 24) or ((sr / n) shl 16) or ((sg / n) shl 8) or (sb / n)
                    filledNow.add(i)
                }
            }
            if (filledNow.isEmpty()) break
            for (i in filledNow) known[i] = true
            remaining -= filledNow.size
        }
        if (remaining > 0) {
            var sr = 0L
            var sg = 0L
            var sb = 0L
            var n = 0L
            for (i in pixels.indices) if (known[i]) {
                val p = pixels[i]
                sr += (p shr 16) and 0xFF
                sg += (p shr 8) and 0xFF
                sb += p and 0xFF
                n++
            }
            if (n > 0) {
                val fill = (0xFF shl 24) or ((sr / n).toInt() shl 16) or
                    ((sg / n).toInt() shl 8) or (sb / n).toInt()
                for (i in pixels.indices) if (!known[i]) pixels[i] = fill
            }
        }
    }
}
