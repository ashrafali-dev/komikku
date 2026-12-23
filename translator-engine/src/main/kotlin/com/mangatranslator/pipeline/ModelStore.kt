package com.mangatranslator.pipeline

import android.content.Context
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Model registry + on-demand download.
 *
 * Models are **never bundled in the APK**. Each language pack downloads into
 * app-private storage when first needed and is SHA-256 verified before use;
 * a file that fails size or hash check is deleted, never loaded.
 *
 * Chosen models (measured on raw JP/ZH/KO pages, 2026-12-21):
 *  - Bubble + text detector: ogkalu RT-DETR-v2 int8, 11.1 MB, Apache-2.0.
 *    Classes: bubble / text_bubble / text_free.
 *  - Line detector inside a crop: PP-OCRv6 det small, 9.9 MB, Apache-2.0.
 *  - Japanese OCR: CharSpot small, 44.0 MB + 62 KB vocab, Apache-2.0
 *    (97.8% char accuracy on raw JP crops vs PP-OCRv6's 89.3% — see
 *    research/charspot-bench.md; replaces PP-OCR for Japanese entirely).
 *  - ZH/EN recognizer: PP-OCRv6 rec small, 21.2 MB, Apache-2.0.
 *  - Korean recognizer: PP-OCRv5 korean mobile rec, 13.4 MB, Apache-2.0
 *    (PP-OCRv6 has no Korean, hence the separate model).
 *
 * Runtime: onnxruntime-android, pinned at 1.21.1 in build.gradle.kts — that
 * AAR still ships armeabi-v7a; do not bump without re-checking the ABIs.
 *
 * The detection/OCR stage sits behind interfaces ([TextDetector],
 * [OcrReader]) so an open-source-based engine can replace these ONNX models
 * without touching the rest of the pipeline; this store only serves the
 * default ONNX implementation.
 */
object ModelStore {

    data class ModelFile(
        val key: String,
        val fileName: String,
        val url: String,
        val sizeBytes: Long,
        val sha256: String,
    )

    val DETECTOR = ModelFile(
        key = "detector",
        fileName = "ogkalu_detector_v4s_int8.onnx",
        url = "https://huggingface.co/ogkalu/comic-text-and-bubble-detector/resolve/main/detector-v4-s_int8.onnx",
        sizeBytes = 11_120_765L,
        sha256 = "5fe9e4f576e49d4e7e8b0e029d6d3cdc252abd4694113e1cae120e62c931ea79",
    )

    val LINE_DET = ModelFile(
        key = "line_det",
        fileName = "ppocr_v6_det_small.onnx",
        // Official PaddlePaddle ONNX export; downloaded and verified
        // 2026-12-21 (OCR output identical to the offline-tested file on
        // 84 raw JP/ZH bubble crops).
        url = "https://huggingface.co/PaddlePaddle/PP-OCRv6_small_det_onnx/resolve/main/inference.onnx",
        sizeBytes = 9_880_512L,
        sha256 = "d73e0058b7a8086bbd57f3d10b8bcd4ff95363f67e06e2762b5e814fe9c9410e",
    )

    val REC_CJK = ModelFile(
        key = "rec_cjk",
        fileName = "ppocr_v6_rec_small.onnx",
        url = "https://huggingface.co/PaddlePaddle/PP-OCRv6_small_rec_onnx/resolve/main/inference.onnx",
        sizeBytes = 21_159_378L,
        sha256 = "5435fd747c9e0efe15a96d0b378d5bd157e9492ed8fd80edf08f30d02fa24634",
    )

    val REC_KOREAN = ModelFile(
        key = "rec_ko",
        fileName = "ppocr_v5_korean_rec.onnx",
        url = "https://huggingface.co/monkt/paddleocr-onnx/resolve/main/languages/korean/rec.onnx",
        sizeBytes = 13_401_252L,
        sha256 = "322f140154c820fcb83c3d24cfe42c9ec70dd1a1834163306a7338136e4f1eaa",
    )

    val CHARSPOT = ModelFile(
        key = "charspot_ja",
        fileName = "charspot_small.onnx",
        url = "https://huggingface.co/muscgab/manga-ocr-charspot/resolve/main/small/model.onnx",
        sizeBytes = 43_970_554L,
        sha256 = "14972b161001aa49eaa4923b611c298f57fb079eee031e1c28db2960d732a4f4",
    )

    val CHARSPOT_VOCAB = ModelFile(
        key = "charspot_vocab",
        fileName = "charspot_vocab.json",
        url = "https://huggingface.co/muscgab/manga-ocr-charspot/resolve/main/small/vocab.json",
        sizeBytes = 62_244L,
        sha256 = "9f72fc7852b1432bcb61b3b94b2e4cd8abef52b01e9051550a6a3070e2b314d5",
    )

    val ALL = listOf(DETECTOR, LINE_DET, REC_CJK, REC_KOREAN, CHARSPOT, CHARSPOT_VOCAB)

    /**
     * Files needed to read one language. Japanese needs no PP-OCR line
     * detector/recognizer (CharSpot reads the whole crop); the detector is
     * shared by every pack, so later languages download less.
     * Pack sizes: JA ~55.2 MB, ZH/EN ~42.2 MB, KO ~34.4 MB.
     */
    fun packFor(lang: Lang): List<ModelFile> = when (lang) {
        Lang.JA -> listOf(DETECTOR, CHARSPOT, CHARSPOT_VOCAB)
        Lang.KO -> listOf(DETECTOR, LINE_DET, REC_KOREAN)
        Lang.ZH, Lang.EN -> listOf(DETECTOR, LINE_DET, REC_CJK)
    }

    fun packSizeBytes(lang: Lang): Long = packFor(lang).sumOf { it.sizeBytes }

    fun dir(context: Context): File =
        File(context.applicationContext.filesDir, "models/pipeline").apply { mkdirs() }

    fun file(context: Context, model: ModelFile): File = File(dir(context), model.fileName)

    // KMK: SHA-256 of a 44 MB model on every readiness check is real work
    // on an armv7 phone (the OCR router checks the fallback pack per
    // bubble). Cache per file identity; a changed file re-verifies.
    private val verifiedCache = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** True only when the file exists with the exact size and SHA-256. */
    fun isReady(context: Context, model: ModelFile): Boolean {
        val f = file(context, model)
        if (!f.exists() || f.length() != model.sizeBytes) return false
        val identity = "${f.absolutePath}:${f.length()}:${f.lastModified()}"
        if (verifiedCache[model.key] == identity) return true
        val ok = sha256(f) == model.sha256
        if (ok) verifiedCache[model.key] = identity else verifiedCache.remove(model.key)
        return ok
    }

    fun isPackReady(context: Context, lang: Lang): Boolean =
        packFor(lang).all { isReady(context, it) }

    /**
     * Blocking download of one model with progress (0..100). Call from a
     * background thread. Downloads to a `.part` file, verifies size +
     * SHA-256, then renames into place; any failure deletes the partial.
     */
    fun download(context: Context, model: ModelFile, onProgress: (Int) -> Unit = {}): Boolean {
        val log = EngineLog(context)
        if (isReady(context, model)) {
            onProgress(100)
            return true
        }
        log.log(
            EngineLog.Step.MODEL,
            "downloading '${model.key}' (${model.sizeBytes / 1024} KB) from ${model.url}",
        )
        val target = file(context, model)
        val tmp = File(target.parentFile, model.fileName + ".part")
        return try {
            val conn = URL(model.url).openConnection() as HttpURLConnection
            conn.connectTimeout = 20_000
            conn.readTimeout = 60_000
            conn.instanceFollowRedirects = true
            conn.inputStream.use { input ->
                tmp.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    var done = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        if (model.sizeBytes > 0) {
                            onProgress((done * 100 / model.sizeBytes).toInt().coerceIn(0, 100))
                        }
                    }
                }
            }
            if (tmp.length() != model.sizeBytes || sha256(tmp) != model.sha256) {
                log.log(
                    EngineLog.Step.MODEL,
                    "download of '${model.key}' FAILED size/SHA check " +
                        "(${tmp.length()}/${model.sizeBytes} bytes), partial deleted",
                )
                tmp.delete()
                false
            } else {
                if (target.exists()) target.delete()
                val renamed = tmp.renameTo(target)
                log.log(
                    EngineLog.Step.MODEL,
                    "download of '${model.key}' ${if (renamed) "ok, SHA-256 verified" else "FAILED to move into place"}",
                )
                renamed
            }
        } catch (e: Exception) {
            log.log(
                EngineLog.Step.MODEL,
                "download of '${model.key}' FAILED: ${e.javaClass.simpleName}: ${e.message}",
            )
            tmp.delete()
            false
        }
    }

    /** Download a whole language pack; progress is overall 0..100. */
    fun downloadPack(context: Context, lang: Lang, onProgress: (Int) -> Unit = {}): Boolean {
        val pack = packFor(lang)
        val total = pack.sumOf { it.sizeBytes }.coerceAtLeast(1L)
        var finishedBytes = 0L
        for (model in pack) {
            val ok = download(context, model) { pct ->
                val overall = ((finishedBytes + model.sizeBytes * pct / 100) * 100 / total).toInt()
                onProgress(overall.coerceIn(0, 100))
            }
            if (!ok) return false
            finishedBytes += model.sizeBytes
        }
        onProgress(100)
        return true
    }

    fun sha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}
