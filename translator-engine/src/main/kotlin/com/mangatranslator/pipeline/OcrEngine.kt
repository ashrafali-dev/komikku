package com.mangatranslator.pipeline

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import java.nio.FloatBuffer
import kotlin.math.max
import kotlin.math.min

/**
 * OCR stage interface: read the writing inside one detector crop. The
 * pipeline depends only on this, so an open-source-based OCR engine can
 * replace the default PP-OCR implementation without touching the rest.
 */
interface OcrReader : AutoCloseable {
    /**
     * Read [region]'s text from [page]. Implementations apply the crop
     * recipe (margin, alpha flatten, white border, vertical rotation) —
     * see [OcrPrep].
     */
    fun readRegion(page: Bitmap, region: Region, lang: Lang): String
    override fun close() {}
}

/**
 * Default OCR: PP-OCR via ONNX Runtime, reading only the detector's crop.
 *  - line detection inside the crop: PP-OCRv6 det small (DBNet);
 *  - ZH/EN recognition: PP-OCRv6 rec small (Japanese uses CharSpot, see
 *    CharSpotOcr — PP-OCR no longer reads Japanese);
 *  - KO recognition: PP-OCRv5 korean mobile rec (v6 has no Korean).
 *
 * Models download on demand ([ModelStore]), SHA-256 verified, not in the
 * APK. Only the recognizer for the requested languages is loaded.
 * Charsets ship as small asset text files under assets/pipeline/.
 *
 * Measured on raw pages (2026-12-21): ZH 98.5%,
 * KO ~98% on bubble crops, EN exact on test crops. Phone speed unmeasured.
 */
class PpOcrEngine(
    private val context: Context,
    private val languages: Set<Lang> = setOf(Lang.JA, Lang.ZH, Lang.EN, Lang.KO),
    private val logger: (String) -> Unit = {},
    private val sessions: ModelSessions,
    private val ownSessions: Boolean = false,
) : OcrReader {

    /** Standalone use: own session manager + file log. */
    constructor(
        context: Context,
        languages: Set<Lang> = setOf(Lang.JA, Lang.ZH, Lang.EN, Lang.KO),
        logger: (String) -> Unit = {},
    ) : this(context, languages, logger, ModelSessions(context, EngineLog(context)), ownSessions = true)

    private val env: OrtEnvironment = OrtEnvironment.getEnvironment()

    // KMK: nothing loads in init any more. Line-detector and recognizer
    // sessions are created lazily by ModelSessions (one load at a time,
    // breadcrumbed); charsets load on first use. Only one recognizer is
    // kept resident: switching language closes the other recognizer
    // before the needed one loads.
    private val charsetCjk: List<String> by lazy {
        if (languages.any { it != Lang.KO }) loadDict(context, "pipeline/ppocr_v6_dict.txt") else emptyList()
    }
    private val charsetKorean: List<String> by lazy {
        if (Lang.KO in languages) loadDict(context, "pipeline/ppocr_v5_korean_dict.txt") else emptyList()
    }

    private fun loadDict(context: Context, asset: String): List<String> =
        context.assets.open(asset).bufferedReader(Charsets.UTF_8).readLines()

    override fun readRegion(page: Bitmap, region: Region, lang: Lang): String {
        val box = OcrPrep.cropBoxWithMargin(region.textBox, page.width, page.height)
        val x1 = box.x1.toInt().coerceIn(0, page.width - 1)
        val y1 = box.y1.toInt().coerceIn(0, page.height - 1)
        val w = (box.x2.toInt() - x1).coerceIn(1, page.width - x1)
        val h = (box.y2.toInt() - y1).coerceIn(1, page.height - y1)
        val crop = Bitmap.createBitmap(page, x1, y1, w, h)
        return readCrop(crop, lang)
    }

    /** Read a pre-cut crop bitmap, applying the full [OcrPrep] recipe. */
    fun readCrop(cropIn: Bitmap, lang: Lang): String {
        var crop = flattenAndPad(cropIn)
        if (OcrPrep.shouldRotate(
                BoxF(0f, 0f, cropIn.width.toFloat(), cropIn.height.toFloat()), lang
            )
        ) {
            // Counter-clockwise: vertical columns then read top-to-bottom
            // left-to-right as horizontal lines. CW was measured as garbage.
            val m = Matrix().apply { postRotate(OcrPrep.VERTICAL_ROTATION_DEGREES) }
            crop = Bitmap.createBitmap(crop, 0, 0, crop.width, crop.height, m, true)
        }
        val lines = detectLines(crop)
        val recModel = if (lang == Lang.KO) ModelStore.REC_KOREAN else ModelStore.REC_CJK
        val otherRec = if (lang == Lang.KO) ModelStore.REC_CJK else ModelStore.REC_KOREAN
        val charset = if (lang == Lang.KO) charsetKorean else charsetCjk
        // Close the other recognizer before this one loads (never both).
        sessions.closeModel(otherRec.key)
        val read = sessions.withSession(recModel) { session ->
            lines.map { recognize(session, charset, it) }
        }
        val text = read.joinToString(" ")
            .replace(Regex("""\s{2,}"""), " ")
            .trim()
        if (text.isBlank()) {
            logger(
                "[EXTRACT] PP-OCR returned empty: crop ${cropIn.width}x${cropIn.height}, " +
                    "lang=$lang, ${lines.size} line(s) detected, " +
                    "per-line chars=${read.map { it.length }}"
            )
        }
        return text
    }

    /** Alpha-flatten onto white, then pad with a white border. */
    private fun flattenAndPad(src: Bitmap): Bitmap {
        val border = OcrPrep.whiteBorderPx(src.width, src.height)
        val out = Bitmap.createBitmap(
            src.width + border * 2, src.height + border * 2, Bitmap.Config.ARGB_8888
        )
        val canvas = Canvas(out)
        canvas.drawColor(Color.WHITE)
        canvas.drawBitmap(src, border.toFloat(), border.toFloat(), null)
        // The white canvas already flattened alpha visually; make it exact
        // in the pixels too so tensor conversion never sees transparency.
        val pixels = IntArray(out.width * out.height)
        out.getPixels(pixels, 0, out.width, 0, 0, out.width, out.height)
        out.setPixels(
            OcrPrep.flattenOnWhite(pixels), 0, out.width, 0, 0, out.width, out.height
        )
        return out
    }

    /** DBNet line detection inside the crop; line bitmaps top-to-bottom. */
    private fun detectLines(crop: Bitmap): List<Bitmap> {
        val limit = 960
        val scale = min(1f, limit.toFloat() / max(crop.width, crop.height))
        val w = max(32, (crop.width * scale).toInt() / 32 * 32)
        val h = max(32, (crop.height * scale).toInt() / 32 * 32)
        val resized = Bitmap.createScaledBitmap(crop, w, h, true)
        val pixels = IntArray(w * h)
        resized.getPixels(pixels, 0, w, 0, 0, w, h)
        val chw = FloatArray(3 * w * h)
        val mean = floatArrayOf(0.485f, 0.456f, 0.406f)
        val std = floatArrayOf(0.229f, 0.224f, 0.225f)
        for (i in pixels.indices) {
            val p = pixels[i]
            chw[i] = (((p shr 16) and 0xFF) / 255f - mean[0]) / std[0]
            chw[w * h + i] = (((p shr 8) and 0xFF) / 255f - mean[1]) / std[1]
            chw[2 * w * h + i] = ((p and 0xFF) / 255f - mean[2]) / std[2]
        }
        val tensor = OnnxTensor.createTensor(
            env, FloatBuffer.wrap(chw), longArrayOf(1, 3, h.toLong(), w.toLong())
        )
        val prob: Array<Array<FloatArray>>
        try {
            sessions.withSession(ModelStore.LINE_DET) { session ->
                session.run(mapOf("x" to tensor)).use { result ->
                    @Suppress("UNCHECKED_CAST")
                    prob = (result[0].value as Array<Array<Array<FloatArray>>>)[0]
                }
            }
        } finally {
            tensor.close()
        }
        val mask = BooleanArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            mask[y * w + x] = prob[0][y][x] > 0.3f
        }
        val boxes = OcrPrep.lineBoxesFromMask(mask, w, h)
        if (boxes.isEmpty()) return listOf(crop)
        val sx = crop.width.toFloat() / w
        val sy = crop.height.toFloat() / h
        return boxes.map { b ->
            val x1 = max(0, (b.x1 * sx).toInt() - 3)
            val y1 = max(0, (b.y1 * sy).toInt() - 3)
            val x2 = min(crop.width, (b.x2 * sx).toInt() + 3)
            val y2 = min(crop.height, (b.y2 * sy).toInt() + 3)
            Bitmap.createBitmap(crop, x1, y1, max(1, x2 - x1), max(1, y2 - y1))
        }
    }

    private fun recognize(session: OrtSession, charset: List<String>, line: Bitmap): String {
        val targetH = 48
        val targetW = max(16, line.width * targetH / max(1, line.height))
        val resized = Bitmap.createScaledBitmap(line, targetW, targetH, true)
        val pixels = IntArray(targetW * targetH)
        resized.getPixels(pixels, 0, targetW, 0, 0, targetW, targetH)
        val chw = FloatArray(3 * targetW * targetH)
        for (i in pixels.indices) {
            val p = pixels[i]
            chw[i] = (((p shr 16) and 0xFF) / 255f - 0.5f) / 0.5f
            chw[targetW * targetH + i] = (((p shr 8) and 0xFF) / 255f - 0.5f) / 0.5f
            chw[2 * targetW * targetH + i] = ((p and 0xFF) / 255f - 0.5f) / 0.5f
        }
        val tensor = OnnxTensor.createTensor(
            env, FloatBuffer.wrap(chw), longArrayOf(1, 3, targetH.toLong(), targetW.toLong())
        )
        val logits: Array<FloatArray>
        try {
            session.run(mapOf("x" to tensor)).use { result ->
                @Suppress("UNCHECKED_CAST")
                logits = (result[0].value as Array<Array<FloatArray>>)[0]
            }
        } finally {
            tensor.close()
        }
        return OcrPrep.ctcDecode(logits, charset)
    }

    override fun close() {
        sessions.closeModel(ModelStore.LINE_DET.key)
        sessions.closeModel(ModelStore.REC_CJK.key)
        sessions.closeModel(ModelStore.REC_KOREAN.key)
        if (ownSessions) sessions.close()
    }
}
