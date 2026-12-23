package eu.kanade.tachiyomi.ui.reader.translator

import android.content.Context
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream

/**
 * Stores original + rendered page images and swaps what the reader displays.
 *
 * Display mechanism (verified against the holders):
 * - PagerPageHolder and WebtoonPageHolder read `page.stream` inside setImage()
 *   whenever `page.statusFlow` emits [Page.State.Ready].
 * - statusFlow is a StateFlow, so Ready -> Ready does not re-emit. The swap
 *   therefore pulses Ready -> LoadPage -> (short delay) -> Ready, which makes
 *   the holder re-read the new stream. The delay matters: without it the two
 *   changes can conflate and the holder never redraws. This pulse needs a
 *   phone check in both viewers.
 * - The original stream function is kept so Original/Translation can toggle
 *   without re-downloading.
 *
 * Known side effects of stream swapping (see report-reader.md for the optional
 * holder-diff hardening that avoids them):
 * - Save/share/cover actions read page.stream too, so they save the
 *   translated image while translation is shown.
 * - If HttpPageLoader finds the cached original evicted on rebind, it reloads
 *   and overwrites page.stream with the original; [reapplyIfNeeded] (called
 *   from the controller on page select) puts the translation back.
 * - InsertPage (dual-page split) copies parent.stream at creation time; a
 *   translation applied afterwards is not seen by an existing InsertPage.
 */
class TranslatedPageStore(context: Context) {
    private val root = File(context.applicationContext.cacheDir, "reader-translator")

    private class Entry(
        val originalFile: File,
        val translatedFile: File,
        var originalStream: (() -> InputStream)?,
        var showTranslation: Boolean = true,
        /** The exact lambda we last assigned to page.stream, for identity checks. */
        var appliedStream: (() -> InputStream)? = null,
    )

    private val entries = mutableMapOf<PageKey, Entry>()

    private fun dirFor(key: PageKey): File = File(root, key.chapterId.toString()).apply { mkdirs() }

    fun originalFile(key: PageKey): File = File(dirFor(key), "${key.index}-original.img")
    fun translatedFile(key: PageKey): File = File(dirFor(key), "${key.index}-translated.jpg")

    fun hasTranslation(key: PageKey): Boolean =
        entries[key]?.translatedFile?.exists() == true || translatedFile(key).exists()

    /**
     * True if the translation should be on screen. After an activity restart
     * there is no in-memory entry yet; an existing rendered file counts as
     * "show it" so the page comes back translated.
     */
    fun isShowingTranslation(key: PageKey): Boolean =
        entries[key]?.showTranslation ?: hasTranslation(key)

    /**
     * Writes the page's current (original) image to disk once, via
     * page.stream(). Returns the file the engine should read, or null if the
     * page image is not loaded yet (stream == null).
     */
    suspend fun captureOriginal(page: ReaderPage, key: PageKey): File? {
        val file = originalFile(key)
        if (file.exists() && file.length() > 0) {
            rememberOriginalStream(page, key)
            return file
        }
        val streamFn = page.stream ?: return null
        // If translation is currently shown, page.stream is the rendered file;
        // never capture that as the "original".
        if (isShowingTranslation(key)) return file.takeIf { it.exists() }
        rememberOriginalStream(page, key)
        withContext(Dispatchers.IO) {
            streamFn().use { input ->
                file.outputStream().use { output -> input.copyTo(output) }
            }
        }
        return file.takeIf { it.length() > 0 }
    }

    private fun rememberOriginalStream(page: ReaderPage, key: PageKey) {
        val entry = entries.getOrPut(key) {
            Entry(originalFile(key), translatedFile(key), null)
        }
        if (entry.originalStream == null && !isShowingTranslation(key)) {
            entry.originalStream = page.stream
        }
    }

    /** Points the page at the rendered file and forces the holder to redraw. */
    suspend fun showTranslation(page: ReaderPage, key: PageKey) {
        val entry = entries.getOrPut(key) {
            Entry(originalFile(key), translatedFile(key), page.stream)
        }
        if (entry.originalStream == null) entry.originalStream = page.stream
        entry.showTranslation = true
        val file = entry.translatedFile
        val stream: () -> InputStream = { file.inputStream() }
        entry.appliedStream = stream
        page.stream = stream
        pulseReady(page)
    }

    /** Restores the original stream and forces the holder to redraw. */
    suspend fun showOriginal(page: ReaderPage, key: PageKey) {
        val entry = entries[key]
        if (entry == null) {
            // Restart case: translation file exists but was never applied in
            // this session, so the original is already on screen.
            entries[key] = Entry(originalFile(key), translatedFile(key), page.stream).apply {
                showTranslation = false
            }
            return
        }
        entry.showTranslation = false
        val original = entry.originalStream
        if (original != null) {
            page.stream = original
        } else if (entry.originalFile.exists()) {
            val file = entry.originalFile
            page.stream = { file.inputStream() }
        }
        pulseReady(page)
    }

    /**
     * If this page should show its translation but page.stream was overwritten
     * (loader reload after cache eviction), put the translation back.
     */
    suspend fun reapplyIfNeeded(page: ReaderPage, key: PageKey) {
        val entry = entries[key]
        if (entry == null) {
            if (translatedFile(key).exists()) showTranslation(page, key)
            return
        }
        if (entry.showTranslation && entry.translatedFile.exists() &&
            page.stream !== entry.appliedStream
        ) {
            // Someone (the loader, after cache eviction) replaced our stream.
            val file = entry.translatedFile
            val stream: () -> InputStream = { file.inputStream() }
            entry.appliedStream = stream
            page.stream = stream
            pulseReady(page)
        }
    }

    private suspend fun pulseReady(page: ReaderPage) {
        if (page.status != Page.State.Ready) return
        withContext(Dispatchers.Main) {
            page.status = Page.State.LoadPage
        }
        delay(PULSE_MILLIS)
        withContext(Dispatchers.Main) {
            // Only complete the pulse if nobody else took over the status
            // (e.g. a real reload started meanwhile).
            if (page.status == Page.State.LoadPage) {
                page.status = Page.State.Ready
            }
        }
    }

    companion object {
        private const val PULSE_MILLIS = 120L
    }
}
