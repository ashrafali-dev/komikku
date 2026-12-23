package com.mangatranslator.pipeline

import kotlin.math.max
import kotlin.math.min

/**
 * Shared value types for the manga translator pipeline.
 *
 * Flow: page image -> bubble/text detection -> crop OCR -> numbered markers
 * sent to a chatbot website -> translated text placed back into the cleaned
 * bubble. This file is pure Kotlin (no Android types) so it runs in JVM tests.
 */

/** Axis-aligned box in page pixel coordinates. */
data class BoxF(val x1: Float, val y1: Float, val x2: Float, val y2: Float) {
    val w: Float get() = x2 - x1
    val h: Float get() = y2 - y1
    val area: Float get() = max(0f, w) * max(0f, h)
    val cx: Float get() = (x1 + x2) / 2f
    val cy: Float get() = (y1 + y2) / 2f

    fun iou(other: BoxF): Float {
        val ix = max(0f, min(x2, other.x2) - max(x1, other.x1))
        val iy = max(0f, min(y2, other.y2) - max(y1, other.y1))
        val inter = ix * iy
        val union = area + other.area - inter
        return if (union > 0f) inter / union else 0f
    }

    /** Fraction of this box covered by [other] (0..1). */
    fun coveredBy(other: BoxF): Float {
        val ix = max(0f, min(x2, other.x2) - max(x1, other.x1))
        val iy = max(0f, min(y2, other.y2) - max(y1, other.y1))
        return if (area > 0f) (ix * iy) / area else 0f
    }

    fun inset(fx: Float, fy: Float): BoxF =
        BoxF(x1 + w * fx, y1 + h * fy, x2 - w * fx, y2 - h * fy)

    fun expand(px: Float): BoxF = BoxF(x1 - px, y1 - px, x2 + px, y2 + px)

    fun expandBy(fracX: Float, fracY: Float): BoxF =
        BoxF(x1 - w * fracX, y1 - h * fracY, x2 + w * fracX, y2 + h * fracY)

    fun clamp(maxW: Float, maxH: Float): BoxF =
        BoxF(max(0f, x1), max(0f, y1), min(maxW, x2), min(maxH, y2))

    fun union(other: BoxF): BoxF =
        BoxF(min(x1, other.x1), min(y1, other.y1), max(x2, other.x2), max(y2, other.y2))
}

/** Classes emitted by the ogkalu RT-DETR-v2 bubble/text detector. */
object DetClass {
    const val BUBBLE = 0
    const val TEXT_BUBBLE = 1
    const val TEXT_FREE = 2
}

data class Detection(val cls: Int, val score: Float, val box: BoxF)

/**
 * One piece of writing on the page: where the text is, and the bubble around
 * it when the detector found one ([bubbleBox] is null for free text / SFX
 * sitting directly on artwork).
 */
data class Region(
    val textBox: BoxF,
    val bubbleBox: BoxF?,
    val label: Int,
    val score: Float,
)

/** Source languages the OCR stage can read. */
enum class Lang(val code: String) {
    JA("ja"),
    ZH("zh"),
    KO("ko"),
    EN("en"),
    ;

    companion object {
        /** Accepts app codes too: "zh-Hans"/"zh-Hant" both read as ZH. */
        fun fromCode(code: String): Lang {
            val c = code.lowercase()
            return entries.firstOrNull { c == it.code || c.startsWith(it.code + "-") } ?: EN
        }
    }
}
