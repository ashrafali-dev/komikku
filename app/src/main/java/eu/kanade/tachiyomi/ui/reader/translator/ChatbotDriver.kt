package eu.kanade.tachiyomi.ui.reader.translator

import android.webkit.WebView
import com.mangatranslator.pipeline.ChatbotBridge
import com.mangatranslator.pipeline.MarkerCodec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume

/**
 * Drives one chatbot conversation inside the pane WebView: fills the input,
 * clicks send, waits for the reply to finish streaming, returns its text.
 *
 * Ownership (gate 1): this class only runs JavaScript in the WebView and
 * polls. All page JS, the generic selectors, the verify-before-send /
 * never-double-send rules and the completion state machine belong to the
 * engine's [ChatbotBridge]; marker rules belong to [MarkerCodec]. Per-site
 * selector data comes from [ChatbotProfile] and is converted to
 * [ChatbotBridge.SiteSelectors] here — the one conversion point.
 *
 * Honesty note: the per-site selectors in [ChatbotProfile] are unverified
 * against the live sites. The controller opens the pane for manual assist
 * when a step fails (the user can press send / tap "Use visible reply"
 * instead of the page being lost).
 */
class ChatbotDriver(
    private val holder: ChatWebViewHolder,
    private val log: (String) -> Unit = {},
) {
    sealed interface Result {
        data class Reply(val text: String) : Result
        data class Failed(val stage: PageTranslationState.Stage, val message: String) : Result
    }

    /**
     * Sends [message] and waits for the reply. [timeoutMillis] is a ceiling
     * only (default 5 minutes); a normal reply returns as soon as streaming
     * stops and the text is stable.
     *
     * [expectedMarkers] is how many [NNN] lines were requested and
     * [expectedLastMarker] the highest marker number among them; they differ
     * for repair requests, which re-send a subset (e.g. ids 3 and 7:
     * expectedMarkers = 2, expectedLastMarker = 7).
     */
    suspend fun sendAndWaitReply(
        profile: ChatbotProfile,
        message: String,
        expectedMarkers: Int = 0,
        expectedLastMarker: Int = expectedMarkers,
        timeoutMillis: Long = DEFAULT_TIMEOUT_MILLIS,
        onStage: (PageTranslationState) -> Unit = {},
    ): Result {
        val webView = holder.mainWebView
        val selectors = profile.toSiteSelectors()

        if (!waitForInput(selectors, INPUT_WAIT_MILLIS)) {
            return Result.Failed(
                PageTranslationState.Stage.Send,
                "Chat input not found on ${profile.name}. Log in / open the chat, then retry.",
            )
        }

        // Baseline so we can tell the new reply from previous ones, even
        // when the new reply's text is identical to the last one.
        val baseline = pollReply(selectors, expectedLastMarker)

        onStage(PageTranslationState.Sending)
        val (filled, fillStage) = evalOk(webView, ChatbotBridge.jsSetInput(message, selectors))
        if (!filled) {
            // Verify-before-send (ChatbotBridge rule): if the text did not
            // land in the input, Send is never clicked.
            return Result.Failed(
                PageTranslationState.Stage.Send,
                "Could not fill the ${profile.name} input box ($fillStage).",
            )
        }
        delay(SETTLE_MILLIS)
        val token = "reader-${sendCounter.incrementAndGet()}"
        val (clicked, clickStage) = evalOk(
            webView,
            ChatbotBridge.jsClickSend(token, selectors),
        )
        if (!clicked && (clickStage == "send-not-found" || clickStage == "send-disabled")) {
            // Fallback: Enter key in the input (most chat UIs send on Enter).
            // Only when the click provably did not happen; after an uncertain
            // result a second send attempt could double-send the request.
            evalOk(webView, ChatbotBridge.jsPressEnter(selectors))
        }
        delay(SETTLE_MILLIS)
        if (!waitForSent(selectors)) {
            return Result.Failed(
                PageTranslationState.Stage.Send,
                "Message was filled but not sent on ${profile.name}. " +
                    "Pane opened: press send manually, then tap \"Use visible reply\".",
            )
        }

        onStage(PageTranslationState.WaitingReply)
        val reply = withTimeoutOrNull(timeoutMillis) {
            waitForReply(selectors, baseline, expectedMarkers, expectedLastMarker)
        }
        return if (reply.isNullOrBlank()) {
            Result.Failed(
                PageTranslationState.Stage.Receive,
                "No finished reply from ${profile.name} within ${timeoutMillis / 1000}s. " +
                    "If the reply is visible, tap \"Use visible reply\".",
            )
        } else {
            Result.Reply(reply)
        }
    }

    /** Manual-assist path: grab the newest visible assistant reply as-is. */
    suspend fun readVisibleReply(profile: ChatbotProfile): String? {
        val poll = pollReply(profile.toSiteSelectors(), expectedLastMarker = 1)
        return poll.text.takeIf { it.isNotBlank() }
    }

    /** Loads the profile's new-chat URL (fresh conversation) if it has one. */
    suspend fun startNewConversation(profile: ChatbotProfile) {
        val url = profile.newChatUrl ?: profile.url
        withContext(Dispatchers.Main) { holder.load(url) }
        waitForInput(profile.toSiteSelectors(), INPUT_WAIT_MILLIS)
    }

    suspend fun ensureProfileLoaded(profile: ChatbotProfile) {
        val current = withContext(Dispatchers.Main) { holder.mainWebView.url }
        val host = runCatching { java.net.URI(profile.url).host }.getOrNull()
        if (current.isNullOrEmpty() || (host != null && !current.contains(host))) {
            withContext(Dispatchers.Main) { holder.load(profile.url) }
        }
        waitForInput(profile.toSiteSelectors(), INPUT_WAIT_MILLIS)
    }

    // --- selector conversion (the one conversion point) ------------------

    /**
     * Profile selector strings are comma-separated lists in priority order;
     * [ChatbotBridge.SiteSelectors] wants them as lists so each selector is
     * tried in order. A profile with no stop selector gets an empty
     * streaming list (completion then rests on text stability alone, as
     * before) rather than the generic streaming selectors, which could
     * false-positive on an unrelated aria-busy element.
     */
    private fun ChatbotProfile.toSiteSelectors(): ChatbotBridge.SiteSelectors =
        ChatbotBridge.SiteSelectors(
            input = splitSelectors(inputSelector),
            sendButton = splitSelectors(sendButtonSelector),
            assistantMessage = splitSelectors(responseSelector),
            streaming = stopButtonSelector?.let { splitSelectors(it) } ?: emptyList(),
        )

    /** Splits on commas that are not inside `[...]` or quotes. */
    private fun splitSelectors(selector: String): List<String> {
        val parts = mutableListOf<String>()
        val current = StringBuilder()
        var bracketDepth = 0
        var quote: Char? = null
        for (ch in selector) {
            when {
                quote != null -> {
                    current.append(ch)
                    if (ch == quote) quote = null
                }
                ch == '\'' || ch == '"' -> {
                    quote = ch
                    current.append(ch)
                }
                ch == '[' -> {
                    bracketDepth++
                    current.append(ch)
                }
                ch == ']' -> {
                    bracketDepth--
                    current.append(ch)
                }
                ch == ',' && bracketDepth == 0 -> {
                    parts += current.toString().trim()
                    current.clear()
                }
                else -> current.append(ch)
            }
        }
        parts += current.toString().trim()
        return parts.filter { it.isNotEmpty() }
    }

    // --- waiting helpers -------------------------------------------------

    private suspend fun waitForInput(
        selectors: ChatbotBridge.SiteSelectors,
        timeoutMillis: Long,
    ): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMillis
        while (System.currentTimeMillis() < deadline) {
            val (found, _) = evalOk(holder.mainWebView, ChatbotBridge.jsHasInput(selectors))
            if (found) return true
            delay(POLL_MILLIS)
        }
        return false
    }

    private suspend fun waitForSent(selectors: ChatbotBridge.SiteSelectors): Boolean {
        val deadline = System.currentTimeMillis() + SENT_WAIT_MILLIS
        while (System.currentTimeMillis() < deadline) {
            val raw = evalRaw(holder.mainWebView, ChatbotBridge.jsVerifySent(selectors))
            if (raw != null && ChatbotBridge.parseSent(raw)) return true
            delay(POLL_MILLIS)
        }
        return false
    }

    private suspend fun waitForReply(
        selectors: ChatbotBridge.SiteSelectors,
        baseline: ChatbotBridge.PollResult,
        expectedMarkers: Int,
        expectedLastMarker: Int,
    ): String? {
        val tracker = ChatbotBridge.CompletionTracker(
            expectedMarkers = expectedMarkers.coerceAtLeast(1),
        )
        var lastText: String? = null
        var stableSinceMs = -1L
        while (true) {
            delay(POLL_MILLIS)
            val poll = pollReply(selectors, expectedLastMarker)
            val isNew = poll.text.isNotBlank() &&
                (poll.count > baseline.count || poll.text != baseline.text)
            if (!isNew) {
                lastText = null
                stableSinceMs = -1L
                continue
            }
            val now = System.currentTimeMillis()
            if (tracker.onPoll(poll, now)) return poll.text
            // The tracker only completes a structurally whole reply. A reply
            // that stopped changing long ago but is missing its last marker
            // (the model dropped a line) must still come back so the
            // controller can ask again for just the missing ids, instead of
            // sitting out the whole timeout ceiling.
            if (poll.text == lastText && !poll.streaming) {
                if (stableSinceMs < 0L) stableSinceMs = now
                if (now - stableSinceMs >= INCOMPLETE_STABLE_MILLIS) {
                    log(
                        "Reply stable but incomplete " +
                            "(markers: ${MarkerCodec.numbers(poll.text)}); " +
                            "accepting for repair check.",
                    )
                    return poll.text
                }
            } else {
                lastText = poll.text
                stableSinceMs = -1L
            }
        }
    }

    private suspend fun pollReply(
        selectors: ChatbotBridge.SiteSelectors,
        expectedLastMarker: Int,
    ): ChatbotBridge.PollResult {
        val raw = evalRaw(
            holder.mainWebView,
            ChatbotBridge.jsPoll(expectedLastMarker.coerceAtLeast(1), selectors),
        ) ?: return ChatbotBridge.PollResult(text = "", streaming = false, hasLastMarker = false)
        return ChatbotBridge.parsePoll(raw)
    }

    // --- JS plumbing -----------------------------------------------------

    /** Runs [js] and returns evaluateJavascript's raw JSON-encoded result. */
    private suspend fun evalRaw(webView: WebView, js: String): String? =
        withContext(Dispatchers.Main) {
            suspendCancellableCoroutine { cont ->
                webView.evaluateJavascript(js) { raw ->
                    if (cont.isActive) cont.resume(raw?.takeIf { it != "null" })
                }
            }
        }

    /** Runs a ChatbotBridge script returning {"ok":...,"stage":...}. */
    private suspend fun evalOk(webView: WebView, js: String): Pair<Boolean, String> {
        val raw = evalRaw(webView, js) ?: return false to "no-result"
        return ChatbotBridge.parseOk(raw)
    }

    companion object {
        /** Ceiling only; normal replies return when streaming stops. */
        const val DEFAULT_TIMEOUT_MILLIS = 5 * 60 * 1000L
        private const val INPUT_WAIT_MILLIS = 20_000L
        private const val SENT_WAIT_MILLIS = 10_000L
        private const val POLL_MILLIS = 800L
        private const val SETTLE_MILLIS = 350L

        /**
         * How long a non-streaming reply may sit unchanged without its last
         * marker before it is accepted as partial (for the repair round).
         * Far above the tracker's 1.5s stability window, so a slow stream
         * with pauses is not cut off early.
         */
        private const val INCOMPLETE_STABLE_MILLIS = 15_000L

        /** Unique send token per request, for the bridge double-send guard. */
        private val sendCounter = AtomicLong(0)
    }
}
