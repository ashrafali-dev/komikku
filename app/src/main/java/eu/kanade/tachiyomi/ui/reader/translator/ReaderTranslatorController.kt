package eu.kanade.tachiyomi.ui.reader.translator

import android.content.Context
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.model.InsertPage
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat

/**
 * Orchestrates reader translation: page tracking, the Ahead queue, the
 * one-page round-trip (image -> engine extract -> chatbot [NNN] lines ->
 * engine render -> stream swap), and the pane UI state.
 *
 * Hook points (proposed diffs in report-reader.md, nothing here edits
 * existing files):
 * - ReaderActivity creates one controller per activity, calls
 *   [onPageSelected] from its existing onPageSelected, hosts
 *   TranslatorPane in the compose overlay, and calls [destroy] in onDestroy.
 * - The ReaderBottomBar Translate button calls [onTranslateButton].
 *
 * Clicking Translate never navigates away from the reader. The pane opens by
 * itself only when the user is needed (login / send failure / manual assist).
 */
class ReaderTranslatorController(
    context: Context,
    private val scope: CoroutineScope,
    /** Called when the pane size changes so the activity can resize the viewer. */
    private val onPaneModeChanged: (PaneMode) -> Unit = {},
) {
    data class UiState(
        val paneMode: PaneMode = PaneMode.Closed,
        val mode: TranslateMode = TranslateMode.Realtime,
        val profile: ChatbotProfile = BuiltInChatbots.Gemini,
        val profiles: List<ChatbotProfile> = BuiltInChatbots.all,
        val prompt: String = DEFAULT_TRANSLATION_PROMPT,
        val currentKey: PageKey? = null,
        val currentPageNumber: Int = 0,
        val totalPages: Int = 0,
        val pageStates: Map<PageKey, PageTranslationState> = emptyMap(),
        val queuedCount: Int = 0,
        val showingTranslation: Boolean = true,
        val hasPopup: Boolean = false,
        val log: List<String> = emptyList(),
    ) {
        val currentState: PageTranslationState
            get() = currentKey?.let { pageStates[it] } ?: PageTranslationState.Idle

        /** Plain progress text, e.g. "Page 12/40 · Waiting for reply · 3 queued". */
        val progressText: String
            get() {
                val stage = when (val s = currentState) {
                    PageTranslationState.Idle -> "Idle"
                    PageTranslationState.Queued -> "Queued"
                    PageTranslationState.LoadingImage -> "Loading image"
                    PageTranslationState.Extracting -> "Extracting text"
                    PageTranslationState.Sending -> "Sending"
                    PageTranslationState.WaitingReply -> "Waiting for reply"
                    PageTranslationState.Rendering -> "Placing translation"
                    PageTranslationState.Done -> "Translated"
                    is PageTranslationState.Partial -> "Translated (missing ${s.missingIds.size})"
                    is PageTranslationState.Failed -> "Failed: ${s.message}"
                }
                val queue = if (queuedCount > 0) " · $queuedCount queued" else ""
                return if (totalPages > 0) {
                    "Page $currentPageNumber/$totalPages · $stage$queue"
                } else {
                    stage + queue
                }
            }
    }

    private val preferences = TranslatorPreferences(context)
    private val store = TranslatedPageStore(context)

    val webViewHolder = ChatWebViewHolder(
        context = context,
        onRendererGone = { log("Chat WebView renderer died; reload the profile to continue.") },
        onPopupChanged = { hasPopup -> _state.update { it.copy(hasPopup = hasPopup) } },
    )
    private val driver = ChatbotDriver(webViewHolder) { log(it) }

    private val _state = MutableStateFlow(
        UiState(
            mode = preferences.mode,
            profile = preferences.selectedProfile(),
            profiles = preferences.allProfiles(),
            prompt = preferences.promptFor(preferences.selectedProfile()),
        ),
    )
    val state: StateFlow<UiState> = _state.asStateFlow()

    private val queue = TranslationQueue(
        scope = scope,
        execute = { job -> translatePage(job.page, job.key) },
        onQueueChanged = { jobs -> _state.update { it.copy(queuedCount = jobs.size) } },
    )

    private var currentPage: ReaderPage? = null
    private var currentChapterId: Long? = null

    /** Chapter whose conversation is open in the chatbot, for new-chat-per-chapter. */
    private var conversationChapterId: Long? = null

    /** Page waiting for the user to press send / use the visible reply. */
    private var manualAssist: Pair<ReaderPage, List<BubbleLine>>? = null

    init {
        scope.launch(Dispatchers.Main) {
            driver.ensureProfileLoaded(_state.value.profile)
        }
    }

    // --- reader hooks ----------------------------------------------------

    /**
     * Called from ReaderActivity.onPageSelected. [hasExtraPage] is the
     * double-page case: the next page is on screen too and counts as current.
     */
    fun onPageSelected(page: ReaderPage, hasExtraPage: Boolean = false) {
        if (page is InsertPage) return
        val key = page.translationKey() ?: return
        currentPage = page
        val pages = page.chapter.pages.orEmpty()
        _state.update {
            it.copy(
                currentKey = key,
                currentPageNumber = page.number,
                totalPages = pages.size,
                showingTranslation = store.isShowingTranslation(key) || !store.hasTranslation(key),
            )
        }

        scope.launch {
            if (currentChapterId != key.chapterId) {
                currentChapterId = key.chapterId
                queue.retainChapter(key.chapterId)
                if (preferences.newChatPerChapter && conversationChapterId != key.chapterId) {
                    conversationChapterId = key.chapterId
                    driver.startNewConversation(_state.value.profile)
                }
            }

            // Already translated before: just make sure it is displayed.
            if (store.hasTranslation(key) && store.isShowingTranslation(key)) {
                store.reapplyIfNeeded(page, key)
            }

            val mode = _state.value.mode
            val visibleIndexes = if (hasExtraPage) {
                listOf(page.index, page.index + 1)
            } else {
                listOf(page.index)
            }
            if (mode == TranslateMode.Realtime || mode == TranslateMode.Scanning) {
                visibleIndexes.forEach { index ->
                    pages.getOrNull(index)?.let { offerIfNeeded(it, TranslationQueue.Tier.Current, 0) }
                }
            }
            offerAhead(page, pages, visibleIndexes.last())
            if (mode == TranslateMode.Scanning) {
                pages.forEach { offerIfNeeded(it, TranslationQueue.Tier.Scanning, it.index) }
            }
        }
    }

    private suspend fun offerAhead(current: ReaderPage, pages: List<ReaderPage>, lastVisible: Int) {
        val ahead = preferences.aheadCount
        val keep = mutableSetOf<PageKey>()
        for (distance in 1..ahead) {
            val target = pages.getOrNull(lastVisible + distance) ?: break
            target.translationKey()?.let { keep += it }
            offerIfNeeded(target, TranslationQueue.Tier.Ahead, distance)
        }
        current.translationKey()?.let { keep += it }
        queue.prune(
            keepKeys = keep,
            dropScanning = _state.value.mode != TranslateMode.Scanning,
        )
    }

    private suspend fun offerIfNeeded(page: ReaderPage, tier: TranslationQueue.Tier, order: Int) {
        val key = page.translationKey() ?: return
        if (store.hasTranslation(key)) return
        if (_state.value.pageStates[key] is PageTranslationState.Failed && tier != TranslationQueue.Tier.Current) {
            return // do not retry failures in the background; manual tap retries
        }
        setPageState(key, PageTranslationState.Queued)
        queue.offer(page, tier, order)
    }

    // --- user actions ----------------------------------------------------

    /** Bottom-bar Translate button: translate the current page now. */
    fun onTranslateButton() {
        val page = currentPage ?: run {
            setPaneMode(PaneMode.Half)
            return
        }
        scope.launch {
            val key = page.translationKey() ?: return@launch
            if (store.hasTranslation(key)) {
                toggleOriginalTranslation()
                return@launch
            }
            // A failed page retries on tap; clear the failure first.
            setPageState(key, PageTranslationState.Queued)
            queue.offer(page, TranslationQueue.Tier.Current, 0)
            // Ahead follows the manual request too, in every mode.
            val pages = page.chapter.pages.orEmpty()
            offerAhead(page, pages, page.index)
        }
    }

    /** Long-press / pane header button: Closed -> Half -> Full -> Closed. */
    fun cyclePaneMode() = setPaneMode(_state.value.paneMode.next())

    fun setPaneMode(mode: PaneMode) {
        if (_state.value.paneMode == mode) return
        _state.update { it.copy(paneMode = mode) }
        onPaneModeChanged(mode)
    }

    /** Back press handling: Full -> Half -> Closed -> not handled. */
    fun onBackPressed(): Boolean = when (_state.value.paneMode) {
        PaneMode.Full -> {
            setPaneMode(PaneMode.Half)
            true
        }
        PaneMode.Half -> {
            if (webViewHolder.goBack()) {
                true
            } else {
                setPaneMode(PaneMode.Closed)
                true
            }
        }
        PaneMode.Closed -> false
    }

    fun setMode(mode: TranslateMode) {
        preferences.mode = mode
        _state.update { it.copy(mode = mode) }
        if (mode == TranslateMode.Link) setPaneMode(PaneMode.Half)
        // Re-offer current/ahead/scanning for the new mode; offerAhead prunes
        // scanning jobs when the mode is no longer Scanning. In Link mode the
        // current page is not auto-offered, but Ahead still runs.
        currentPage?.let { onPageSelected(it) }
    }

    fun selectProfile(profile: ChatbotProfile) {
        preferences.selectedProfileId = profile.id
        conversationChapterId = null
        _state.update {
            it.copy(profile = profile, prompt = preferences.promptFor(profile))
        }
        scope.launch(Dispatchers.Main) {
            webViewHolder.load(profile.url)
            driver.ensureProfileLoaded(profile)
        }
    }

    fun addCustomProfile(name: String, url: String) {
        val profile = preferences.addCustomProfile(name, url)
        _state.update { it.copy(profiles = preferences.allProfiles()) }
        selectProfile(profile)
    }

    fun setPrompt(prompt: String) {
        preferences.setPrompt(_state.value.profile.id, prompt)
        _state.update { it.copy(prompt = prompt) }
    }

    fun toggleOriginalTranslation() {
        val page = currentPage ?: return
        val key = page.translationKey() ?: return
        if (!store.hasTranslation(key)) return
        scope.launch {
            if (store.isShowingTranslation(key)) {
                store.showOriginal(page, key)
                _state.update { it.copy(showingTranslation = false) }
            } else {
                store.showTranslation(page, key)
                _state.update { it.copy(showingTranslation = true) }
            }
        }
    }

    /**
     * Manual assist: the reply is visible in the pane but automatic detection
     * failed (or the user pressed send themselves). Takes the newest visible
     * reply and finishes the page that was waiting.
     */
    fun useVisibleReply() {
        val (page, lines) = manualAssist ?: run {
            log("No page is waiting for a manual reply.")
            return
        }
        scope.launch {
            val reply = driver.readVisibleReply(_state.value.profile)
            if (reply.isNullOrBlank()) {
                log("No visible reply found in the pane.")
                return@launch
            }
            manualAssist = null
            finishWithReply(page, lines, reply)
        }
    }

    fun destroy() {
        scope.launch { queue.clear() }
        webViewHolder.destroy()
    }

    // --- one-page round-trip ---------------------------------------------

    private suspend fun translatePage(page: ReaderPage, key: PageKey) {
        val engine = TranslatorEngineProvider.engine
        if (engine == null) {
            fail(key, PageTranslationState.Stage.Extract, "Translator engine is not wired yet.")
            return
        }
        try {
            // 1. Original image via page.stream(), forcing the loader if needed.
            setPageState(key, PageTranslationState.LoadingImage)
            val image = ensureOriginalImage(page, key) ?: run {
                fail(key, PageTranslationState.Stage.LoadImage, "Page image did not load.")
                return
            }

            // 2. Bubble detection + OCR (engine module).
            setPageState(key, PageTranslationState.Extracting)
            val lines = engine.extract(image)
            if (lines.isEmpty()) {
                // Nothing to translate: page is done as-is, do not bother the chatbot.
                setPageState(key, PageTranslationState.Done)
                log("Page ${page.number}: no text found, skipped.")
                return
            }
            log("Page ${page.number}: extracted ${lines.size} lines.")

            // 3. Prompt (editable, sent every request) + [NNN] lines to chatbot.
            val profile = _state.value.profile
            driver.ensureProfileLoaded(profile)
            val message = _state.value.prompt.trim() + "\n\n" + formatLinesForChatbot(lines)
            val result = driver.sendAndWaitReply(
                profile = profile,
                message = message,
                expectedMarkers = lines.size,
                expectedLastMarker = lines.maxOf { it.id },
            ) { stage -> setPageState(key, stage) }
            when (result) {
                is ChatbotDriver.Result.Reply -> finishWithReply(page, lines, result.text)
                is ChatbotDriver.Result.Failed -> {
                    manualAssist = page to lines
                    fail(key, result.stage, result.message)
                    // The user is needed: open the pane (never navigate away).
                    if (_state.value.paneMode == PaneMode.Closed) setPaneMode(PaneMode.Half)
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Translator failed for page ${page.number}" }
            fail(key, PageTranslationState.Stage.Extract, e.message ?: "Unknown error")
        }
    }

    private suspend fun finishWithReply(page: ReaderPage, lines: List<BubbleLine>, reply: String) {
        val key = page.translationKey() ?: return
        val engine = TranslatorEngineProvider.engine ?: return
        var translations = parseChatbotReply(reply, lines)
        val expectedIds = lines.map { it.id }.toSet()
        var missing = expectedIds - translations.keys

        // One repair round-trip for missing ids only.
        if (missing.isNotEmpty() && translations.isNotEmpty()) {
            log("Page ${page.number}: ${missing.size} lines missing, asking again.")
            val missingLines = lines.filter { it.id in missing }
            val repairMessage = "Translate only these lines into Bengali, keeping the " +
                "[NNN] markers, nothing else:\n\n" + formatLinesForChatbot(missingLines)
            val repair = driver.sendAndWaitReply(
                profile = _state.value.profile,
                message = repairMessage,
                expectedMarkers = missingLines.size,
                expectedLastMarker = missingLines.maxOf { it.id },
            ) { stage -> setPageState(key, stage) }
            if (repair is ChatbotDriver.Result.Reply) {
                translations = translations + parseChatbotReply(repair.text, missingLines)
                missing = expectedIds - translations.keys
            }
        }

        if (translations.isEmpty()) {
            manualAssist = page to lines
            fail(
                key,
                PageTranslationState.Stage.Receive,
                "Reply had no [NNN] lines. Check the pane, then tap \"Use visible reply\".",
            )
            if (_state.value.paneMode == PaneMode.Closed) setPaneMode(PaneMode.Half)
            return
        }

        // 4. Cover original text + typeset translation (engine), then swap stream.
        setPageState(key, PageTranslationState.Rendering)
        val image = store.originalFile(key)
        val out = store.translatedFile(key)
        engine.render(image, translations, out)
        store.showTranslation(page, key)
        if (key == _state.value.currentKey) {
            _state.update { it.copy(showingTranslation = true) }
        }
        if (missing.isEmpty()) {
            setPageState(key, PageTranslationState.Done)
            log("Page ${page.number}: translated ${translations.size}/${lines.size} lines.")
        } else {
            setPageState(key, PageTranslationState.Partial(missing.sorted()))
            log("Page ${page.number}: partial, missing ids $missing kept original.")
        }
    }

    private suspend fun ensureOriginalImage(page: ReaderPage, key: PageKey): java.io.File? {
        store.captureOriginal(page, key)?.let { return it }
        // Not loaded yet: force this page through its loader and wait for Ready.
        val loader = page.chapter.pageLoader ?: return null
        // HttpPageLoader.loadPage never returns by design; cancel our waiter
        // once the page is ready (the queued download itself continues).
        val loadJob = scope.launch(Dispatchers.IO) { loader.loadPage(page) }
        val ready = withTimeoutOrNull(IMAGE_WAIT_MILLIS) {
            page.statusFlow.first { it == Page.State.Ready || it is Page.State.Error }
        }
        loadJob.cancel()
        if (ready != Page.State.Ready) return null
        return store.captureOriginal(page, key)
    }

    // --- state helpers ---------------------------------------------------

    private fun setPageState(key: PageKey, state: PageTranslationState) {
        _state.update { it.copy(pageStates = it.pageStates + (key to state)) }
    }

    private fun fail(key: PageKey, stage: PageTranslationState.Stage, message: String) {
        setPageState(key, PageTranslationState.Failed(stage, message))
        log("Page ${key.index + 1} failed at $stage: $message")
    }

    private fun log(message: String) {
        logcat { "ReaderTranslator: $message" }
        _state.update { it.copy(log = (it.log + message).takeLast(MAX_LOG_LINES)) }
    }

    companion object {
        private const val IMAGE_WAIT_MILLIS = 60_000L
        private const val MAX_LOG_LINES = 200
    }
}
