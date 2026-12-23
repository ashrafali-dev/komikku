package com.mangatranslator.pipeline

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Typeface

/**
 * Pipeline facade:
 *
 *   page -> detect bubbles/text -> pair -> clean bubbles -> OCR crops
 *        -> [001]-marked prompt -> chatbot website (ChatbotBridge)
 *        -> align reply -> draw translations into the cleaned bubbles
 *
 * Detection and OCR sit behind [TextDetector] / [OcrReader] interfaces.
 * The defaults are the ONNX implementations ([OnnxBubbleDetector],
 * [PpOcrEngine], models downloaded on demand via [ModelStore]); an
 * open-source-based engine can be injected instead without changing the
 * marker, cleaning, placement or chatbot stages — the app shell (half/full
 * view, Google login, settings) only talks to this facade.
 */
class MangaPipeline(
    private val detector: TextDetector,
    private val ocr: OcrReader,
    /** Step log sink (EXTRACT/CLEAN/SEND/RECEIVE/PLACE counts). */
    private val logger: (String) -> Unit = {},
    /** File step/breadcrumb log, when created via [createDefault]. */
    val engineLog: EngineLog? = null,
    private val sessions: ModelSessions? = null,
) : AutoCloseable {

    /** One bubble ready for translation. [index] is 0-based; marker = index+1. */
    data class BubbleResult(
        val index: Int,
        val region: Region,
        val sourceText: String,
        /** Sampled bubble background (null = no sample, bubble untouched). */
        val bg: BubbleCleaner.BgSample?,
        val fgColor: Int,
        val haloColor: Int,
        /** Safe rect to write the translation into, page pixels. */
        val safeRect: BoxF,
        val cleanMethod: String,
        val score: Float,
    )

    data class PageResult(
        val bubbles: List<BubbleResult>,
        /** Page with original writing erased, ready to draw translations on. */
        val cleanedPage: Bitmap,
        val pageWidth: Int,
        val pageHeight: Int,
    )

    data class ApplyResult(
        val bitmap: Bitmap,
        /** Translation placed per bubble index (null = nothing placed). */
        val placed: List<String?>,
        /** Bubble indices still empty, for a targeted retry. */
        val missing: List<Int>,
        val fits: List<Boolean>,
    )

    /**
     * Detect, clean and OCR one page. OCR reads from the flattened original
     * (not the cleaned page — the writing is gone there). Blocking; call
     * from a background thread.
     */
    fun processPage(
        pageIn: Bitmap,
        lang: Lang,
        scoreThr: Float = 0.35f,
        onProgress: (String) -> Unit = {},
    ): PageResult {
        val page = AndroidBubbleCleaner.flattenPage(pageIn)
        logger("[EXTRACT] page ${page.width}x${page.height}, language=$lang, score threshold=$scoreThr")
        onProgress("Detecting bubbles…")
        val detections = detector.detect(page, scoreThr)
        val topScores = detections.sortedByDescending { it.score }.take(5)
            .joinToString(", ") { "%.2f".format(it.score) }
        logger("[EXTRACT] detector: ${detections.size} detections (top scores: $topScores)")
        val regions = DetectorLogic.pairRegions(detections)
        logger("[EXTRACT] paired into ${regions.size} bubbles/text regions")
        if (regions.isEmpty()) {
            logger("[EXTRACT] FAIL: no bubbles found on this page")
        }
        onProgress("Cleaning ${regions.size} bubbles…")
        val (cleaned, cleanResults) = AndroidBubbleCleaner.cleanPage(page, regions)
        val cleanSummary = cleanResults.groupingBy { it.method }.eachCount()
            .entries.joinToString(", ") { "${it.key} x${it.value}" }
        logger("[CLEAN] original lettering covered: ${cleanResults.size} bubbles ($cleanSummary)")
        val bubbles = regions.mapIndexed { i, region ->
            onProgress("Reading text ${i + 1}/${regions.size}")
            val bg = cleanResults[i].bg
            val (fg, halo) = if (bg != null) {
                BubbleCleaner.textColors(bg)
            } else {
                0xFF141414.toInt() to 0xFFF5F5F5.toInt()
            }
            val text = ocr.readRegion(page, region, lang)
            val marker = "[%03d]".format(i + 1)
            if (text.isBlank()) {
                logger(
                    "[EXTRACT] FAIL: $marker score=%.2f box=%s OCR returned EMPTY text"
                        .format(region.score, boxText(region.textBox))
                )
            } else {
                logger(
                    "[EXTRACT] OK: $marker score=%.2f box=%s read %d chars: \"%s\""
                        .format(region.score, boxText(region.textBox), text.length, preview(text))
                )
            }
            BubbleResult(
                index = i,
                region = region,
                sourceText = text,
                bg = bg,
                fgColor = fg,
                haloColor = halo,
                safeRect = Placement.safeRect(region, page.width, page.height),
                cleanMethod = cleanResults[i].method,
                score = region.score,
            )
        }
        val readable = bubbles.count { it.sourceText.isNotBlank() }
        logger(
            "[EXTRACT] summary: ${bubbles.size} bubbles, $readable lines read, " +
                "${bubbles.size - readable} blank"
        )
        if (bubbles.isNotEmpty() && readable == 0) {
            logger("[EXTRACT] FAIL: bubbles found but NO text could be read from any of them")
        }
        return PageResult(bubbles, cleaned, page.width, page.height)
    }

    private fun boxText(b: BoxF): String =
        "(%.0f,%.0f)-(%.0f,%.0f)".format(b.x1, b.y1, b.x2, b.y2)

    private fun preview(text: String): String =
        text.replace(Regex("\\s+"), " ").take(60)

    /**
     * Marked prompt for the chatbot: the user's editable [instruction] plus
     * one `[NNN]` line per bubble. Every bubble is included, even with empty
     * OCR text, so numbering can never shift.
     */
    fun buildPrompt(result: PageResult, instruction: String, title: String = ""): String {
        val prompt = MarkerCodec.buildPrompt(instruction, result.bubbles.map { it.sourceText }, title)
        logger(
            "[SEND] prompt ready: ${result.bubbles.size} bubbles, " +
                "${result.bubbles.count { it.sourceText.isNotBlank() }} with text, " +
                "markers 1..${expectedLastMarker(result, title)}, ${prompt.length} chars"
        )
        return prompt
    }

    /** Shell calls this when the prompt actually goes to the chatbot. */
    fun logSend(promptChars: Int, bubbleCount: Int) =
        logger("[SEND] sent to chatbot: $bubbleCount bubbles, $promptChars chars")

    /** Shell calls this when a chatbot reply is accepted as complete. */
    fun logReceive(replyChars: Int, markersFound: Int, bubbleCount: Int) =
        logger("[RECEIVE] reply complete: $markersFound/$bubbleCount markers, $replyChars chars")

    /** Whole file log as one copyable block (View/Copy log in the UI). */
    fun copyableLog(): String =
        engineLog?.copyableText() ?: "(no file log — pipeline was not created via createDefault)"

    /** Last marker number the reply must contain for [result]. */
    fun expectedLastMarker(result: PageResult, title: String = ""): Int =
        result.bubbles.size + MarkerCodec.titleOffset(title)

    /**
     * Align a chatbot reply and draw each translation into its bubble.
     * Short replies are fine — a 2-character translation is placed like any
     * other. Unplaced bubbles are reported in [ApplyResult.missing].
     */
    fun applyReply(
        result: PageResult,
        reply: String,
        typeface: Typeface,
        title: String = "",
    ): ApplyResult {
        val placed = MarkerCodec.alignReply(
            reply, result.bubbles.size, MarkerCodec.titleOffset(title)
        )
        logger(
            "[RECEIVE] reply ${reply.length} chars aligned: " +
                "${placed.count { !it.isNullOrBlank() }}/${result.bubbles.size} bubbles have a translation"
        )
        var bitmap = result.cleanedPage
        val fits = MutableList(result.bubbles.size) { true }
        for (bubble in result.bubbles) {
            val text = placed.getOrNull(bubble.index) ?: continue
            if (text.isBlank()) continue
            val (next, fit) = AndroidPlacement.drawTranslation(
                bitmap, bubble.safeRect, text, typeface, bubble.fgColor, bubble.haloColor
            )
            bitmap = next
            fits[bubble.index] = fit.fits
        }
        val missing = MarkerCodec.missing(placed)
        logger(
            "[PLACE] placed ${result.bubbles.size - missing.size}/${result.bubbles.size} translations, " +
                "${missing.size} missing, ${fits.count { !it }} did not fit their bubble"
        )
        return ApplyResult(bitmap, placed, missing, fits)
    }

    override fun close() {
        // Close every stage even if one throws; sessions last.
        runCatching { detector.close() }
        runCatching { ocr.close() }
        sessions?.close()
    }

    companion object {
        /**
         * Default ONNX-backed pipeline. Models for [languages] must already
         * be downloaded ([ModelStore.downloadPack]); this throws with a
         * clear message otherwise instead of failing inside ONNX Runtime.
         */
        fun createDefault(
            context: Context,
            languages: Set<Lang> = setOf(Lang.JA, Lang.ZH, Lang.EN, Lang.KO),
            logger: (String) -> Unit = {},
        ): MangaPipeline {
            // KMK: one file log + one session manager for the whole
            // engine. Constructing this loads NO model; sessions load
            // lazily, one at a time, breadcrumbed (see ModelSessions).
            val engineLog = EngineLog(context)
            val mergedLogger: (String) -> Unit = { line ->
                engineLog.logRaw(line)
                logger(line)
            }
            val sessions = ModelSessions(context, engineLog)
            engineLog.log(
                EngineLog.Step.MODEL,
                "pipeline created for $languages (no model loaded yet)",
            )
            return MangaPipeline(
                detector = OnnxBubbleDetector(context, mergedLogger, sessions),
                ocr = LangOcrRouter(context, languages, mergedLogger, sessions),
                logger = mergedLogger,
                engineLog = engineLog,
                sessions = sessions,
            )
        }
    }
}
