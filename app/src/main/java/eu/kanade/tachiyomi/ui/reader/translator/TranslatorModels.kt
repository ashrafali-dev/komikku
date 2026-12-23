package eu.kanade.tachiyomi.ui.reader.translator

import com.mangatranslator.pipeline.MarkerCodec
import java.io.File

/**
 * Core types for the reader translator (Komikku fork).
 *
 * The bubble detection / OCR / typesetting engine lives in the separate
 * `translator-engine` module (package `com.mangatranslator.pipeline`). The
 * reader talks to it through [TranslatorEngine]; an adapter implementing that
 * contract on top of `com.mangatranslator.pipeline` is registered in
 * [TranslatorEngineProvider] by the wiring diff (which must also add
 * `implementation(projects.translatorEngine)` to app/build.gradle.kts — this
 * package now imports the engine directly, see below).
 *
 * Ownership, decided at gate 1 so the rules cannot drift in two places:
 * - Marker rules ([NNN] format/parse) belong to the engine's [MarkerCodec].
 *   [formatLinesForChatbot] / [parseChatbotReply] below are thin id-mapping
 *   wrappers over it and contain no marker logic of their own.
 * - Chatbot page JS and the generic selectors belong to the engine's
 *   `ChatbotBridge`. [ChatbotDriver] only runs that JS in the WebView;
 *   [ChatbotProfile] holds per-site selector data, converted to
 *   `ChatbotBridge.SiteSelectors` by the driver.
 */

/** Chat pane size. The WebView is never destroyed on resize, only re-measured. */
enum class PaneMode(val heightFraction: Float) {
    Closed(0f),
    Half(0.5f),
    Full(1f),
    ;

    fun next(): PaneMode = when (this) {
        Closed -> Half
        Half -> Full
        Full -> Closed
    }
}

/**
 * Translation modes. Ahead (pre-translating the next pages) runs in every mode.
 *
 * - [Realtime]: the current page is translated automatically on page change;
 *   the pane may stay closed and the translation appears in place.
 * - [Scanning]: every remaining page of the chapter is queued (lowest
 *   priority) so the whole chapter gets translated while reading. Unlike
 *   ToonSensei's overlay scanning, no auto-scroll is needed here: page images
 *   are forced through the chapter's PageLoader instead of the screen.
 * - [Link]: the pane stays linked open (half) and the current page is sent
 *   only when the user taps Translate, into the same chatbot conversation, so
 *   the user watches/edits each request. Ahead still runs in the background.
 *   NOTE: this definition of "Link" is an assumption to confirm with Ashraf.
 */
enum class TranslateMode {
    Realtime,
    Scanning,
    Link,
}

/** Stable identity of one page across viewer rebinds and chapter reloads. */
data class PageKey(val chapterId: Long, val index: Int) {
    override fun toString(): String = "$chapterId/$index"
}

/** One extracted bubble line. [id] is the 1-based number sent as [NNN]. */
data class BubbleLine(val id: Int, val text: String)

/**
 * Contract with the translator-engine module. File-based on purpose: tall
 * webtoon pages must not be held as one Bitmap in the reader layer.
 *
 * Adapter mapping to the engine facade as it exists in the clone
 * (com.mangatranslator.pipeline.MangaPipeline):
 * - extract(file) = decode file -> processPage(bitmap, lang); lines are
 *   PageResult.bubbles (id = index + 1, text = sourceText). The adapter must
 *   cache the PageResult (it holds the cleaned-page Bitmap) keyed by file
 *   until render() is called; the queue is serial, so one cached result at a
 *   time is enough. Source language (engine Lang) is not in this contract yet:
 *   the adapter needs a default/setting for it.
 * - render(file, translations, out) = rebuild a [NNN] reply from the map
 *   (markers via [MarkerCodec.marker], never a local format),
 *   applyReply(cachedResult, reply, typeface), save ApplyResult.bitmap to out.
 */
interface TranslatorEngine {
    /** Detect bubbles + OCR. Returns lines in reading order, ids 1..n. */
    suspend fun extract(image: File): List<BubbleLine>

    /**
     * Cover the original text and typeset [translations] (bubble id -> text)
     * into the bubbles. Bubbles missing from the map keep their original text.
     * Writes the rendered page to [out] (same pixel dimensions as [image]) and
     * returns it.
     */
    suspend fun render(image: File, translations: Map<Int, String>, out: File): File
}

/** Wiring point filled by the engine adapter; null until the engine lands. */
object TranslatorEngineProvider {
    @Volatile
    var engine: TranslatorEngine? = null
}

/** Per-page translation lifecycle, shown in the pane header / progress chip. */
sealed interface PageTranslationState {
    data object Idle : PageTranslationState
    data object Queued : PageTranslationState
    data object LoadingImage : PageTranslationState
    data object Extracting : PageTranslationState
    data object Sending : PageTranslationState
    data object WaitingReply : PageTranslationState
    data object Rendering : PageTranslationState
    data object Done : PageTranslationState

    /** Rendered, but some bubble ids never came back; those keep original text. */
    data class Partial(val missingIds: List<Int>) : PageTranslationState
    data class Failed(val stage: Stage, val message: String) : PageTranslationState

    enum class Stage { LoadImage, Extract, Send, Receive, Render, Place }
}

/** Default prompt. Sent with every request; editable per profile in the pane. */
const val DEFAULT_TRANSLATION_PROMPT: String =
    "Translate the numbered lines below into natural, literary Bengali. " +
        "They are dialogue/narration from a manga/webtoon page, in reading order. " +
        "Keep the story context and character names consistent. " +
        "Reply with ONLY the translated lines, one per line, keeping the exact " +
        "[NNN] marker at the start of each line. Do not add explanations, " +
        "notes, or extra lines. If a line is a sound effect, transliterate it."

/**
 * Formats extracted lines as the [NNN] block appended after the prompt.
 *
 * Marker spelling and one-line collapsing are [MarkerCodec]'s rules; this
 * only preserves each line's own id. That matters for repair requests, which
 * re-send a subset (e.g. ids 3 and 7): [MarkerCodec.build] would renumber
 * them to [001]/[002] and the reply would land on the wrong bubbles.
 */
fun formatLinesForChatbot(lines: List<BubbleLine>): String =
    lines.joinToString("\n") { "${MarkerCodec.marker(it.id)} ${MarkerCodec.oneLine(it.text)}" }

/**
 * Parses a chatbot reply back into id -> translation for the requested
 * [lines]. All marker rules are [MarkerCodec]'s: duplicate/out-of-range/
 * empty markers are skipped per-marker, full-width brackets and markdown
 * wrapping are tolerated, and a marker-less reply is only placed when it is
 * unambiguous (single line, or paragraph count matching exactly) — so a
 * two-character answer is kept whole, never dropped for length.
 *
 * Returns only ids from [lines] that were actually present, so the caller
 * can detect missing ones and ask again for just those.
 */
fun parseChatbotReply(reply: String, lines: List<BubbleLine>): Map<Int, String> {
    if (lines.isEmpty() || reply.isBlank()) return emptyMap()
    if (!MarkerCodec.hasMarkers(reply)) {
        // Marker-less: positional mapping onto the requested lines, in order.
        // Zipping with lines (not id - 1) keeps a repair subset's ids intact.
        val placed = MarkerCodec.alignReply(reply, lines.size)
        return lines.indices
            .mapNotNull { i -> placed.getOrNull(i)?.let { lines[i].id to it } }
            .toMap()
    }
    // Marked: align against the highest requested id, then keep only the
    // ids that were asked for (a stray marker must not overwrite a line
    // that was already translated in an earlier round-trip).
    val placed = MarkerCodec.align(reply, lines.maxOf { it.id })
    return lines
        .mapNotNull { line -> placed.getOrNull(line.id - 1)?.let { line.id to it } }
        .toMap()
}
