// KMK -->
package com.mangatranslator.pipeline

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Step log + breadcrumb log for the translator engine, kept in a file in
 * app-private storage so it survives the app process dying (native ONNX
 * crashes kill the process before any in-memory log or logcat dump can be
 * copied out — that is exactly the failure this exists for).
 *
 * Every line is appended and fsynced before the call returns. That is slow
 * by design and fine here: lines are per-stage/per-bubble, not per-pixel.
 *
 * Stages (Ashraf's per-stage error log): [Step.EXTRACT] bubble detection +
 * OCR, [Step.CLEAN] covering the original lettering, [Step.SEND] prompt to
 * the chatbot, [Step.RECEIVE] reply back, [Step.PLACE] translation drawn
 * into bubbles, [Step.MODEL] model load/close. Lines carry counts so a
 * copied log shows where the numbers stopped matching.
 *
 * The UI copies [copyableText] to the clipboard (View/Copy log); this class
 * only owns the file.
 */
class EngineLog(context: Context) {

    enum class Step { MODEL, EXTRACT, CLEAN, SEND, RECEIVE, PLACE }

    private val dir: File =
        File(context.applicationContext.filesDir, "translator-engine").apply { mkdirs() }
    private val logFile = File(dir, "engine.log")
    private val breadcrumbFile = File(dir, "breadcrumb.txt")

    /**
     * If the previous process died inside a breadcrumb'd operation (model
     * load), the marker file is still here. Read once at startup; the
     * crash-loop breaker ([ModelSessions]) acts on it. Null = clean exit.
     */
    val diedDuring: String? = breadcrumbFile
        .takeIf { it.exists() }
        ?.readText(Charsets.UTF_8)
        ?.trim()
        ?.takeIf { it.isNotEmpty() }

    /**
     * Clear the breadcrumb after the crash-loop breaker has acted on it,
     * so a stale marker is not reported on every later start. Called by
     * [ModelSessions] only — other readers must not consume it first.
     */
    @Synchronized
    fun consumeBreadcrumb() {
        if (diedDuring != null) {
            append("[MODEL] previous process died during: $diedDuring")
        }
        breadcrumbFile.delete()
    }

    @Synchronized
    fun log(step: Step, message: String) = append("[$step] $message")

    /** Raw line, for the existing pipeline logger strings (already tagged). */
    @Synchronized
    fun logRaw(message: String) = append(message)

    /** `(String) -> Unit` sink matching the pipeline's existing logger type. */
    fun sink(): (String) -> Unit = { logRaw(it) }

    /**
     * Mark the start of an operation that can kill the process natively
     * (ONNX session creation). Written and fsynced BEFORE the risky call;
     * [endRisky] removes it after success. If the process dies in between,
     * the next start sees it in [diedDuring].
     */
    @Synchronized
    fun beginRisky(operation: String) {
        FileOutputStream(breadcrumbFile).use { out ->
            out.write(operation.toByteArray(Charsets.UTF_8))
            out.fd.sync()
        }
        append("[MODEL] begin: $operation")
    }

    @Synchronized
    fun endRisky(operation: String, ok: Boolean = true) {
        breadcrumbFile.delete()
        append("[MODEL] ${if (ok) "ok" else "failed (process alive)"}: $operation")
    }

    /** Whole log as one copyable block, oldest first. */
    @Synchronized
    fun copyableText(): String {
        val old = File(dir, "engine.log.1")
        val sb = StringBuilder()
        if (old.exists()) sb.append(old.readText(Charsets.UTF_8))
        if (logFile.exists()) sb.append(logFile.readText(Charsets.UTF_8))
        return sb.toString().ifEmpty { "(translator engine log is empty)" }
    }

    @Synchronized
    fun clear() {
        logFile.delete()
        File(dir, "engine.log.1").delete()
    }

    private fun append(message: String) {
        rotateIfNeeded()
        val stamp = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
        FileOutputStream(logFile, true).use { out ->
            out.write("$stamp $message\n".toByteArray(Charsets.UTF_8))
            out.flush()
            out.fd.sync()
        }
    }

    private fun rotateIfNeeded() {
        if (logFile.exists() && logFile.length() > MAX_LOG_BYTES) {
            val old = File(dir, "engine.log.1")
            old.delete()
            logFile.renameTo(old)
        }
    }

    private companion object {
        const val MAX_LOG_BYTES = 512L * 1024
    }
}
// KMK <--
