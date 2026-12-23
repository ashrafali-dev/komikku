package com.mangatranslator.pipeline

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint

/**
 * Android Bitmap shells around the pure logic in [BubbleCleaner] and
 * [Placement]. All decisions (colour sampling, mask, safe rect, font fit)
 * live in the pure files and are JVM-tested; this file only moves pixels
 * and draws text.
 */
object AndroidBubbleCleaner {

    data class CleanResult(
        val bitmap: Bitmap,
        val method: String,
        val bg: BubbleCleaner.BgSample?,
    )

    /** Alpha-flatten a page onto white, opaque ARGB out. */
    fun flattenPage(page: Bitmap): Bitmap {
        val out = Bitmap.createBitmap(page.width, page.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        canvas.drawColor(Color.WHITE)
        canvas.drawBitmap(page, 0f, 0f, null)
        val pixels = IntArray(page.width * page.height)
        out.getPixels(pixels, 0, page.width, 0, 0, page.width, page.height)
        out.setPixels(
            OcrPrep.flattenOnWhite(pixels), 0, page.width, 0, 0, page.width, page.height
        )
        return out
    }

    /**
     * Clean every region on [page] (assumed already flattened). Returns the
     * cleaned page and one result per region, in order. A region with no
     * usable background sample is left untouched ("none(no-sample)").
     */
    fun cleanPage(page: Bitmap, regions: List<Region>): Pair<Bitmap, List<CleanResult>> {
        var current = page
        val results = ArrayList<CleanResult>(regions.size)
        for (region in regions) {
            val r = cleanRegion(current, region)
            current = r.bitmap
            results.add(r)
        }
        return current to results
    }

    fun cleanRegion(page: Bitmap, region: Region): CleanResult {
        val pagePixels = IntArray(page.width * page.height)
        page.getPixels(pagePixels, 0, page.width, 0, 0, page.width, page.height)
        val bg = BubbleCleaner.sampleRegionBackground(pagePixels, page.width, page.height, region)
            ?: return CleanResult(page, "none(no-sample)", null)

        val tb = region.textBox.expand(6f).clamp(page.width.toFloat(), page.height.toFloat())
        val x1 = tb.x1.toInt()
        val y1 = tb.y1.toInt()
        val w = tb.x2.toInt() - x1
        val h = tb.y2.toInt() - y1
        if (w <= 0 || h <= 0) return CleanResult(page, "none(empty)", bg)

        val patch = IntArray(w * h)
        page.getPixels(patch, 0, w, x1, y1, w, h)
        // Round bubble: never write outside its ellipse — the text-box
        // corners would paint white rectangles on the panel around it.
        val allowed = region.bubbleBox?.let {
            BubbleCleaner.ellipseMask(w, h, it, x1, y1)
        }
        val cleaned = BubbleCleaner.cleanPixels(patch, w, h, bg, allowed)

        val out = page.copy(Bitmap.Config.ARGB_8888, true)
        out.setPixels(cleaned.pixels, 0, w, x1, y1, w, h)
        return CleanResult(out, cleaned.method, bg)
    }
}

object AndroidPlacement {

    /** Real text measurer: StaticLayout, so Bengali shaping is exact. */
    fun measurer(typeface: Typeface): Placement.TextMeasurer =
        Placement.TextMeasurer { text, size, maxWidth ->
            val layout = buildLayout(text, size, maxWidth, typeface, Color.BLACK)
            var maxLine = 0f
            for (i in 0 until layout.lineCount) {
                maxLine = maxOf(maxLine, layout.getLineWidth(i))
            }
            Placement.Measured(layout.height.toFloat(), layout.lineCount, maxLine)
        }

    private fun buildLayout(
        text: String, sizePx: Float, maxWidthPx: Float, typeface: Typeface, color: Int,
    ): StaticLayout {
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            this.typeface = typeface
            textSize = sizePx
            this.color = color
        }
        return StaticLayout.Builder
            .obtain(text, 0, text.length, paint, maxWidthPx.toInt().coerceAtLeast(1))
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setLineSpacing(0f, 1.25f)
            .build()
    }

    /**
     * Draw [text] centred in [rect] on a copy of [target], at the largest
     * font size that fits ([Placement.fitFontSize]). A soft halo in
     * [haloColor] keeps text readable over artwork. Returns the new bitmap
     * and the fit result (fits=false means minimum size still overflowed).
     */
    fun drawTranslation(
        target: Bitmap,
        rect: BoxF,
        text: String,
        typeface: Typeface,
        fgColor: Int,
        haloColor: Int,
    ): Pair<Bitmap, Placement.FitResult> {
        val fit = Placement.fitFontSize(text, rect, measurer(typeface))
        val out = target.copy(Bitmap.Config.ARGB_8888, true)
        val canvas = Canvas(out)
        val layout = buildLayout(text, fit.fontSizePx, rect.w, typeface, fgColor)
        val left = rect.cx - rect.w / 2f
        val top = rect.cy - layout.height / 2f
        // Halo pass: same layout, halo colour, slight stroke.
        val halo = buildLayout(text, fit.fontSizePx, rect.w, typeface, haloColor)
        halo.paint.style = Paint.Style.STROKE
        halo.paint.strokeWidth = maxOf(2f, fit.fontSizePx / 8f)
        canvas.save()
        canvas.translate(left, top)
        halo.draw(canvas)
        layout.draw(canvas)
        canvas.restore()
        return out to fit
    }
}
