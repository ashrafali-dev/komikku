package com.mangatranslator.pipeline

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import org.json.JSONObject
import java.nio.FloatBuffer

/**
 * Japanese OCR: CharSpot small (muscgab/manga-ocr-charspot, Apache-2.0,
 * 44 MB fp32, downloaded on demand via [ModelStore]).
 *
 * Verified on the raw Japanese detector crops (research/charspot-bench.md):
 * 97.8% char accuracy / 87.5% exact-match, vs PP-OCRv6's 89.3% / 48.2% on
 * the same crops — so Japanese no longer goes through PP-OCR at all: no
 * line detector, no vertical-column rotation hack; the ONNX graph does
 * heatmap decode, NMS, furigana removal and reading order internally.
 *
 * Input: `img` float32 [1,3,H,W], raw 0-255 RGB (no normalization), H/W
 * multiples of 16. Outputs: boxes/scores/ids/order; text is the vocab
 * mapping of ids taken in `order`. Phone speed (armv7) is unmeasured.
 */
class CharSpotOcr(
    private val context: Context,
    private val logger: (String) -> Unit = {},
    private val sessions: ModelSessions,
    private val ownSessions: Boolean = false,
) : OcrReader {

    /** Standalone use: own session manager + file log. */
    constructor(
        context: Context,
        logger: (String) -> Unit = {},
    ) : this(context, logger, ModelSessions(context, EngineLog(context)), ownSessions = true)

    private val env: OrtEnvironment = OrtEnvironment.getEnvironment()

    // KMK: no eager load in init. The 44 MB session is created by
    // ModelSessions on first read — serialized, breadcrumbed, and with
    // the light plan if it killed the app while loading before.
    private val outStrings: List<String> by lazy {
        val vocabFile = ModelStore.file(context, ModelStore.CHARSPOT_VOCAB)
        require(vocabFile.exists()) {
            "Japanese OCR vocab not downloaded yet — call ModelStore.downloadPack first"
        }
        val characters = JSONObject(vocabFile.readText(Charsets.UTF_8))
            .getJSONArray("characters")
        CharSpotPrep.outStrings(
            List(characters.length()) { characters.getString(it) }
        )
    }

    override fun readRegion(page: Bitmap, region: Region, lang: Lang): String {
        val box = OcrPrep.cropBoxWithMargin(region.textBox, page.width, page.height)
        val x1 = box.x1.toInt().coerceIn(0, page.width - 1)
        val y1 = box.y1.toInt().coerceIn(0, page.height - 1)
        val w = (box.x2.toInt() - x1).coerceIn(1, page.width - x1)
        val h = (box.y2.toInt() - y1).coerceIn(1, page.height - y1)
        return readCrop(Bitmap.createBitmap(page, x1, y1, w, h))
    }

    /** Read one detector crop. No rotation, no line split — CharSpot reads
     *  vertical columns and multi-column bubbles as they are. */
    fun readCrop(cropIn: Bitmap): String {
        // Alpha-flatten onto white so transparent pixels never read as black.
        val flat = Bitmap.createBitmap(cropIn.width, cropIn.height, Bitmap.Config.ARGB_8888)
        Canvas(flat).apply {
            drawColor(Color.WHITE)
            drawBitmap(cropIn, 0f, 0f, null)
        }
        val plan = CharSpotPrep.plan(flat.width, flat.height)
        // Android resize is bilinear; the official recipe is PIL bicubic.
        // Whether that costs accuracy is a phone-test item (bench notes).
        val resized = Bitmap.createScaledBitmap(flat, plan.resizedW, plan.resizedH, true)
        val resizedPixels = IntArray(plan.resizedW * plan.resizedH)
        resized.getPixels(resizedPixels, 0, plan.resizedW, 0, 0, plan.resizedW, plan.resizedH)
        val fill = CharSpotPrep.borderMedianColor(resizedPixels, plan.resizedW, plan.resizedH)

        val canvas = Bitmap.createBitmap(plan.canvasW, plan.canvasH, Bitmap.Config.ARGB_8888)
        Canvas(canvas).apply {
            drawColor(fill)
            drawBitmap(resized, 0f, 0f, null)
        }
        val pixels = IntArray(plan.canvasW * plan.canvasH)
        canvas.getPixels(pixels, 0, plan.canvasW, 0, 0, plan.canvasW, plan.canvasH)
        val plane = plan.canvasW * plan.canvasH
        val chw = FloatArray(3 * plane)
        for (i in pixels.indices) {
            val p = pixels[i]
            chw[i] = ((p shr 16) and 0xFF).toFloat() // raw 0-255 RGB
            chw[plane + i] = ((p shr 8) and 0xFF).toFloat()
            chw[2 * plane + i] = (p and 0xFF).toFloat()
        }
        val tensor = OnnxTensor.createTensor(
            env, FloatBuffer.wrap(chw),
            longArrayOf(1, 3, plan.canvasH.toLong(), plan.canvasW.toLong())
        )
        try {
            // Result is read inside withSession: the session cannot be
            // closed by a fallback swap while its output is being read.
            return sessions.withSession(ModelStore.CHARSPOT) { session ->
                session.run(mapOf("img" to tensor)).use { result ->
                    @Suppress("UNCHECKED_CAST")
                    val ids = (result.get("ids").get().value as LongArray)
                    @Suppress("UNCHECKED_CAST")
                    val order = (result.get("order").get().value as LongArray)
                    val text = CharSpotPrep.decode(ids, order, outStrings)
                    if (text.isBlank()) {
                        logger(
                            "[EXTRACT] CharSpot returned empty: crop ${cropIn.width}x${cropIn.height}, " +
                                "ids=${ids.size}, order=${order.size}"
                        )
                    }
                    text
                }
            }
        } finally {
            tensor.close()
        }
    }

    override fun close() {
        sessions.closeModel(ModelStore.CHARSPOT.key)
        if (ownSessions) sessions.close()
    }
}

/**
 * Routes each language to its engine: Japanese -> CharSpot small,
 * Korean -> PP-OCRv5, Chinese/English -> PP-OCRv6.
 *
 * KMK crash/memory rules: engine objects are created lazily and load no
 * session until first read (ModelSessions serializes loads). The PP-OCR
 * fallback for an empty CharSpot read first CLOSES the CharSpot session,
 * then loads PP-OCR — the two recognizers are never resident together
 * during the swap — and the router stays on PP-OCR for Japanese for the
 * rest of its life instead of reloading the 44 MB model per bubble. If
 * CharSpot is degraded (it killed the app while loading before) and the
 * smaller PP-OCR pack is downloaded, Japanese goes straight to PP-OCR;
 * otherwise CharSpot loads with ModelSessions' light plan.
 */
class LangOcrRouter(
    private val context: Context,
    private val languages: Set<Lang>,
    private val logger: (String) -> Unit = {},
    private val sessions: ModelSessions,
    private val ownSessions: Boolean = false,
) : OcrReader {

    /** Standalone use: own session manager + file log. */
    constructor(
        context: Context,
        languages: Set<Lang>,
        logger: (String) -> Unit = {},
    ) : this(context, languages, logger, ModelSessions(context, EngineLog(context)), ownSessions = true)

    private var charSpot: CharSpotOcr? = null
    private var ppOcr: PpOcrEngine? = null

    /** Once the fallback fires, Japanese stays on PP-OCR (no reload loop). */
    private var jaOnPpOcr = false

    private fun ppOcrEngine(): PpOcrEngine =
        ppOcr ?: PpOcrEngine(
            context,
            languages.filter { it != Lang.JA }.toSet().ifEmpty { setOf(Lang.JA) },
            logger,
            sessions,
        ).also { ppOcr = it }

    /** PP-OCR fallback is only real when its pack is actually downloaded. */
    private fun ppOcrPackReady(): Boolean =
        ModelStore.isReady(context, ModelStore.LINE_DET) &&
            ModelStore.isReady(context, ModelStore.REC_CJK)

    override fun readRegion(page: Bitmap, region: Region, lang: Lang): String {
        if (lang != Lang.JA) {
            return ppOcrEngine().readRegion(page, region, lang)
        }
        if (jaOnPpOcr) {
            return ppOcrEngine().readRegion(page, region, lang)
        }
        if (sessions.isDegraded(ModelStore.CHARSPOT.key) && ppOcrPackReady()) {
            logger(
                "[EXTRACT] CharSpot is degraded (died while loading before) — " +
                    "Japanese routed to smaller PP-OCR pack"
            )
            jaOnPpOcr = true
            return ppOcrEngine().readRegion(page, region, lang)
        }
        val engine = charSpot ?: CharSpotOcr(context, logger, sessions).also { charSpot = it }
        val text = engine.readRegion(page, region, lang)
        if (text.isNotBlank()) return text
        // CharSpot read nothing. If the PP-OCR pack is on the phone, read
        // the same crop with PP-OCRv6 instead of sending a blank line.
        if (!ppOcrPackReady()) {
            logger("[EXTRACT] FAIL: CharSpot empty and PP-OCR fallback pack not downloaded")
            return text
        }
        logger("[EXTRACT] CharSpot empty — closing CharSpot, then PP-OCR fallback")
        engine.close()
        charSpot = null
        jaOnPpOcr = true
        val retry = ppOcrEngine().readRegion(page, region, lang)
        logger(
            if (retry.isBlank()) "[EXTRACT] FAIL: PP-OCR fallback also returned empty"
            else "[EXTRACT] OK: PP-OCR fallback read ${retry.length} chars"
        )
        return retry
    }

    override fun close() {
        charSpot?.close()
        charSpot = null
        ppOcr?.close()
        ppOcr = null
        if (ownSessions) sessions.close()
    }
}
