package eu.kanade.tachiyomi.ui.reader.translator

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Typeface
import com.mangatranslator.pipeline.Lang
import com.mangatranslator.pipeline.MangaPipeline
import com.mangatranslator.pipeline.ModelStore
import java.io.File
import java.io.FileOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Adapter from the reader's [TranslatorEngine] contract to the
 * `translator-engine` module ([MangaPipeline]). Registered once in
 * [TranslatorEngineProvider] from ReaderActivity; process-lifetime, so the
 * ONNX sessions stay loaded across reader open/close and rotation.
 *
 * - extract = ensure the model pack is downloaded, decode the page file,
 *   [MangaPipeline.processPage]. The [MangaPipeline.PageResult] (which holds
 *   the cleaned-page Bitmap) is cached by file path until render, because
 *   render needs the cleaned page and the bubble geometry. The cache keeps a
 *   few pages: the queue is serial, but a page waiting for manual assist
 *   ("Use visible reply") must survive Ahead pages extracting meanwhile.
 * - render = rebuild a [NNN] reply from the id map, [MangaPipeline.applyReply]
 *   (marker alignment is the engine's MarkerCodec — the single owner of the
 *   marker rules), save as JPEG.
 *
 * Source language: there is no setting for it yet (TranslatorPreferences and
 * the pane have no language choice), so this defaults to Japanese. When a
 * setting lands, pass it in here instead of [sourceLang]'s default.
 */
class EngineAdapter(context: Context) : TranslatorEngine {

    private val appContext = context.applicationContext

    // No source-language setting exists yet; Japanese until one lands.
    private val sourceLang: Lang = Lang.JA

    /** Serializes extract/render; the engine's sessions are single-flight too. */
    private val mutex = Mutex()

    private var pipeline: MangaPipeline? = null

    /** Access-ordered, bounded: eldest page's cleaned Bitmap is dropped. */
    private val cache = object : LinkedHashMap<String, MangaPipeline.PageResult>(4, 0.75f, true) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<String, MangaPipeline.PageResult>,
        ): Boolean = size > MAX_CACHED_PAGES
    }

    private fun pipeline(): MangaPipeline =
        pipeline ?: MangaPipeline.createDefault(appContext, setOf(sourceLang))
            .also { pipeline = it }

    override suspend fun extract(image: File): List<BubbleLine> = withContext(Dispatchers.IO) {
        mutex.withLock {
            // First use downloads the language pack (~55 MB for Japanese);
            // blocking on IO, progress only in the engine file log for now.
            if (!ModelStore.isPackReady(appContext, sourceLang)) {
                check(ModelStore.downloadPack(appContext, sourceLang)) {
                    "Translator model download failed; check the connection and tap Translate again."
                }
            }
            val bitmap = BitmapFactory.decodeFile(image.absolutePath)
                ?: error("Could not decode page image ${image.name}.")
            val result = pipeline().processPage(bitmap, sourceLang)
            cache[image.absolutePath] = result
            // Blank OCR lines are not sent to the chatbot (nothing to
            // translate, and they would count as "missing" forever). Ids stay
            // the true bubble numbers, so render alignment is unaffected and
            // those bubbles keep their original text.
            result.bubbles
                .filter { it.sourceText.isNotBlank() }
                .map { BubbleLine(id = it.index + 1, text = it.sourceText) }
        }
    }

    override suspend fun render(
        image: File,
        translations: Map<Int, String>,
        out: File,
    ): File = withContext(Dispatchers.IO) {
        mutex.withLock {
            val result = cache.remove(image.absolutePath)
                ?: error(
                    "No cached extraction for ${image.name}; the page must be " +
                        "extracted again before it can be rendered.",
                )
            val reply = translations.entries
                .sortedBy { it.key }
                .joinToString("\n") { (id, text) ->
                    "[%03d] %s".format(id, text.replace("\n", " "))
                }
            // Typeface.DEFAULT: Bengali comes from the system font fallback.
            val applied = pipeline().applyReply(result, reply, Typeface.DEFAULT)
            out.parentFile?.mkdirs()
            FileOutputStream(out).use { stream ->
                check(applied.bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, stream)) {
                    "Could not save the translated page."
                }
            }
            out
        }
    }

    private companion object {
        const val MAX_CACHED_PAGES = 4
        const val JPEG_QUALITY = 92
    }
}
