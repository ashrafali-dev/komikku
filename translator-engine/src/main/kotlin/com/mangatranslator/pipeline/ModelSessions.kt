// KMK -->
package com.mangatranslator.pipeline

import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Owns every ONNX session in the engine. This is the crash-fix layer for
 * model loading on Ashraf's armv7 phone:
 *
 * 1. **One model loads at a time.** All session creation (and inference,
 *    via [withSession]) is serialized on one lock. Engines no longer load
 *    their models eagerly in `init` — a session is created on first use,
 *    so constructing the pipeline loads nothing.
 * 2. **Breadcrumb before the risky call.** [EngineLog.beginRisky] fsyncs a
 *    marker before `createSession`; a native crash/OOM-kill during load
 *    leaves the marker behind for the next start.
 * 3. **Crash-loop breaker.** If the previous process died loading model X
 *    (marker found at startup), X is recorded as degraded in a persistent
 *    file and every later load of X uses the light plan: 1 intra-op
 *    thread, basic graph optimization, no memory-pattern planning, no CPU
 *    arena. There is no smaller "nano" file in the registry (no verified
 *    URL/SHA for one), so light = same weights, smallest runtime
 *    footprint; for Japanese the router additionally prefers the smaller
 *    PP-OCR pack over CharSpot when it is downloaded (see LangOcrRouter).
 *    A load that throws a catchable exception also marks the model
 *    degraded and retries once with the light plan in the same process.
 * 4. **Close before replace.** [closeModel] closes and forgets a session;
 *    fallback code closes the old model before the new one loads, so two
 *    big recognizers are never resident together during a swap.
 */
class ModelSessions(
    context: Context,
    private val log: EngineLog,
) : AutoCloseable {

    private val appContext = context.applicationContext
    private val env: OrtEnvironment = OrtEnvironment.getEnvironment()
    private val lock = ReentrantLock()
    private val sessions = HashMap<String, OrtSession>()
    private val degradedFile = File(
        File(appContext.filesDir, "translator-engine").apply { mkdirs() },
        "degraded-models.txt",
    )
    private val degraded: MutableSet<String> = loadDegraded()

    init {
        // Previous process died inside createSession: break the loop by
        // degrading that model before anything tries to load it again.
        val died = log.diedDuring
        if (died != null && died.startsWith(LOAD_PREFIX)) {
            val key = died.removePrefix(LOAD_PREFIX)
            if (degraded.add(key)) {
                saveDegraded()
                log.log(
                    EngineLog.Step.MODEL,
                    "crash-loop breaker: '$key' killed the app while loading; " +
                        "next loads use the light plan",
                )
            }
        }
        log.consumeBreadcrumb()
        if (degraded.isNotEmpty()) {
            log.log(EngineLog.Step.MODEL, "degraded (light-plan) models: ${degraded.sorted()}")
        }
    }

    /** True when [modelKey] died/threw on load before and loads light now. */
    fun isDegraded(modelKey: String): Boolean = lock.withLock { modelKey in degraded }

    fun isLoaded(modelKey: String): Boolean = lock.withLock { modelKey in sessions }

    /** Keys of sessions currently resident, for step-log counts. */
    fun loadedKeys(): List<String> = lock.withLock { sessions.keys.sorted() }

    /**
     * Run [block] with [model]'s session, loading it first if needed.
     * The lock is held for the whole block: one load and one inference at
     * a time across the whole engine, whatever the caller threads do.
     */
    fun <T> withSession(model: ModelStore.ModelFile, block: (OrtSession) -> T): T =
        lock.withLock { block(sessionLocked(model)) }

    /**
     * Close and forget one session (fallback swap: old model out before
     * the new one loads). No-op when it was never loaded.
     */
    fun closeModel(modelKey: String) {
        lock.withLock {
            val session = sessions.remove(modelKey) ?: return
            runCatching { session.close() }
            log.log(
                EngineLog.Step.MODEL,
                "closed '$modelKey' (resident now: ${sessions.keys.sorted()})",
            )
        }
    }

    override fun close() {
        lock.withLock {
            val keys = sessions.keys.sorted()
            sessions.values.forEach { runCatching { it.close() } }
            sessions.clear()
            if (keys.isNotEmpty()) {
                log.log(EngineLog.Step.MODEL, "closed all sessions: $keys")
            }
        }
    }

    private fun sessionLocked(model: ModelStore.ModelFile): OrtSession {
        sessions[model.key]?.let { return it }
        val file = ModelStore.file(appContext, model)
        require(file.exists()) {
            "Model ${model.key} not downloaded yet — call ModelStore.downloadPack first"
        }
        val light = model.key in degraded
        val session = try {
            create(model, file.absolutePath, light)
        } catch (e: Exception) {
            if (light) throw e
            // Catchable load failure: degrade + one light retry, same process.
            degraded.add(model.key)
            saveDegraded()
            log.log(
                EngineLog.Step.MODEL,
                "load of '${model.key}' failed (${e.javaClass.simpleName}: ${e.message}); " +
                    "retrying with light plan",
            )
            create(model, file.absolutePath, light = true)
        }
        sessions[model.key] = session
        log.log(
            EngineLog.Step.MODEL,
            "loaded '${model.key}' (${model.sizeBytes / 1024} KB file, " +
                "plan=${if (light) "light" else "normal"}, resident: ${sessions.keys.sorted()})",
        )
        return session
    }

    private fun create(model: ModelStore.ModelFile, path: String, light: Boolean): OrtSession {
        val operation = LOAD_PREFIX + model.key
        log.beginRisky(operation)
        var ok = false
        try {
            val opts = OrtSession.SessionOptions().apply {
                if (light) {
                    setIntraOpNumThreads(1)
                    setOptimizationLevel(OrtSession.SessionOptions.OptLevel.BASIC_OPT)
                    setMemoryPatternOptimization(false)
                    setCPUArenaAllocator(false)
                } else {
                    setIntraOpNumThreads(2)
                    setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                }
            }
            val session = env.createSession(path, opts)
            ok = true
            return session
        } finally {
            // A native death never reaches here, leaving the breadcrumb for
            // the next start; any Java-level outcome clears it.
            log.endRisky(operation, ok)
        }
    }

    private fun loadDegraded(): MutableSet<String> =
        if (degradedFile.exists()) {
            degradedFile.readLines(Charsets.UTF_8)
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .toMutableSet()
        } else {
            mutableSetOf()
        }

    private fun saveDegraded() {
        FileOutputStream(degradedFile).use { out ->
            out.write(degraded.sorted().joinToString("\n").toByteArray(Charsets.UTF_8))
            out.fd.sync()
        }
    }

    private companion object {
        const val LOAD_PREFIX = "load:"
    }
}
// KMK <--
