package com.mangatranslator.pipeline

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import java.nio.FloatBuffer
import java.nio.LongBuffer

/**
 * Detection stage interface. The pipeline depends only on this, so an
 * open-source-based detector can be dropped in place of the default ONNX
 * implementation without changing OCR, markers, cleaning or placement.
 */
interface TextDetector : AutoCloseable {
    /** All bubble/text detections on the page, NMS-filtered. */
    fun detect(page: Bitmap, scoreThr: Float = 0.35f): List<Detection>
    override fun close() {}
}

/**
 * Default detector: ogkalu RT-DETR-v2 int8 (11.1 MB, Apache-2.0) via ONNX
 * Runtime. The model file is downloaded on demand ([ModelStore]) and
 * SHA-256 verified — it is not in the APK.
 *
 * Input is resized to 640x640 (as in training, not cropped). Tall webtoon
 * strips are sliced vertically with overlap, like its training data, then
 * merged with NMS ([DetectorLogic]).
 *
 * Measured on a 4-core x86 dev machine: 0.3-1.4 s/page including slicing,
 * confidence mostly 0.85-0.97 on real JP/ZH/KO pages. Phone speed is not
 * claimed here — measure it on the phone.
 */
class OnnxBubbleDetector(
    context: Context,
    private val logger: (String) -> Unit = {},
    private val sessions: ModelSessions,
    private val ownSessions: Boolean = false,
) : TextDetector {

    /** Standalone use: own session manager + file log. */
    constructor(
        context: Context,
        logger: (String) -> Unit = {},
    ) : this(context, logger, ModelSessions(context, EngineLog(context)), ownSessions = true)

    private val env: OrtEnvironment = OrtEnvironment.getEnvironment()

    // KMK: no eager load in init. The session is created by ModelSessions
    // on first detect() — serialized, breadcrumbed, crash-loop aware.

    override fun detect(page: Bitmap, scoreThr: Float): List<Detection> {
        val w = page.width
        val h = page.height
        val dets = ArrayList<Detection>()
        if (h > w * 1.6f) {
            val sliceH = (w * 1.6f).toInt()
            val step = (w * 1.2f).toInt().coerceAtLeast(1)
            var y = 0
            while (true) {
                val y2 = minOf(h, y + sliceH)
                val slice = Bitmap.createBitmap(page, 0, y, w, y2 - y)
                dets.addAll(sessions.withSession(ModelStore.DETECTOR) { detectSlice(it, slice, y.toFloat(), scoreThr) })
                if (y2 >= h) break
                y += step
            }
        } else {
            dets.addAll(sessions.withSession(ModelStore.DETECTOR) { detectSlice(it, page, 0f, scoreThr) })
        }
        val kept = DetectorLogic.nms(dets)
        logger("[EXTRACT] detector raw: ${dets.size} boxes above threshold, ${kept.size} after NMS")
        return kept
    }

    private fun detectSlice(session: OrtSession, slice: Bitmap, yOffset: Float, scoreThr: Float): List<Detection> {
        val resized = Bitmap.createScaledBitmap(slice, INPUT, INPUT, true)
        val pixels = IntArray(INPUT * INPUT)
        resized.getPixels(pixels, 0, INPUT, 0, 0, INPUT, INPUT)
        val chw = FloatArray(3 * INPUT * INPUT)
        for (i in pixels.indices) {
            val p = pixels[i]
            chw[i] = ((p shr 16) and 0xFF) / 255f
            chw[INPUT * INPUT + i] = ((p shr 8) and 0xFF) / 255f
            chw[2 * INPUT * INPUT + i] = (p and 0xFF) / 255f
        }
        val imageTensor = OnnxTensor.createTensor(
            env, FloatBuffer.wrap(chw), longArrayOf(1, 3, INPUT.toLong(), INPUT.toLong())
        )
        val sizeTensor = OnnxTensor.createTensor(
            env,
            LongBuffer.wrap(longArrayOf(slice.width.toLong(), slice.height.toLong())),
            longArrayOf(1, 2),
        )
        val out = ArrayList<Detection>()
        try {
            session.run(mapOf("images" to imageTensor, "orig_target_sizes" to sizeTensor))
                .use { result ->
                    @Suppress("UNCHECKED_CAST")
                    val labels = (result[0].value as Array<LongArray>)[0]
                    @Suppress("UNCHECKED_CAST")
                    val boxes = (result[1].value as Array<Array<FloatArray>>)[0]
                    @Suppress("UNCHECKED_CAST")
                    val scores = (result[2].value as Array<FloatArray>)[0]
                    for (i in scores.indices) {
                        if (scores[i] < scoreThr) continue
                        val cls = labels[i].toInt()
                        if (cls !in DetClass.BUBBLE..DetClass.TEXT_FREE) continue
                        val b = boxes[i]
                        out.add(
                            Detection(
                                cls, scores[i],
                                BoxF(b[0], b[1] + yOffset, b[2], b[3] + yOffset),
                            )
                        )
                    }
                }
        } finally {
            imageTensor.close()
            sizeTensor.close()
        }
        return out
    }

    override fun close() {
        sessions.closeModel(ModelStore.DETECTOR.key)
        if (ownSessions) sessions.close()
    }

    private companion object {
        const val INPUT = 640
    }
}
