package com.mangatranslator.pipeline

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ChatbotBridgeTest {

    @Test
    fun setInputJsVerifiesReadBackAndEscapesText() {
        val js = ChatbotBridge.jsSetInput("[001] \"উদ্ধৃতি\" \\ পথ\n[002] দ্বিতীয়")
        assertTrue(js.contains("verify-failed"))
        assertTrue(js.contains("input-not-found"))
        // Text is embedded escaped, never raw-interpolated.
        assertTrue(js.contains("\\\"উদ্ধৃতি\\\""))
        assertTrue(js.contains("\\\\ পথ"))
    }

    @Test
    fun clickSendJsHasDoubleSendGuard() {
        val js = ChatbotBridge.jsClickSend("token-123")
        assertTrue(js.contains("__mtSentToken"))
        assertTrue(js.contains("already-sent"))
        assertTrue(js.contains("send-disabled"))
        // Token recorded before the click.
        assertTrue(js.indexOf("window.__mtSentToken=token") < js.indexOf("btn.click()"))
    }

    @Test
    fun hasInputAndPressEnterJs() {
        val hasInput = ChatbotBridge.jsHasInput()
        assertTrue(hasInput.contains("input-not-found"))
        assertEquals(
            true to "ok",
            ChatbotBridge.parseOk("{\"ok\":true,\"stage\":\"ok\"}"),
        )
        val enter = ChatbotBridge.jsPressEnter()
        assertTrue(enter.contains("KeyboardEvent"))
        assertTrue(enter.contains("enter-sent"))
        assertTrue(enter.contains("input-not-found"))
    }

    @Test
    fun pollJsReadsLastAssistantAndMarker() {
        val js = ChatbotBridge.jsPoll(7)
        assertTrue(js.contains("[007]"))
        assertTrue(js.contains("hasLastMarker"))
        assertTrue(js.contains("streaming"))
        // Assistant-message count lets the driver spot a new reply whose
        // text happens to equal the previous reply's.
        assertTrue(js.contains("count:a.count"))
    }

    @Test
    fun parsePollUnwrapsEvaluateJavascriptString() {
        // evaluateJavascript returns the JSON string quoted + escaped.
        val raw = "\"{\\\"text\\\":\\\"[001] হ্যাঁ\\\",\\\"streaming\\\":false," +
            "\\\"hasLastMarker\\\":true,\\\"length\\\":9,\\\"count\\\":3}\""
        val poll = ChatbotBridge.parsePoll(raw)
        assertEquals("[001] হ্যাঁ", poll.text)
        assertFalse(poll.streaming)
        assertTrue(poll.hasLastMarker)
        assertEquals(3, poll.count)
    }

    @Test
    fun parseOkAndSent() {
        assertEquals(true to "ok", ChatbotBridge.parseOk("{\"ok\":true,\"stage\":\"ok\"}"))
        assertEquals(
            false to "already-sent",
            ChatbotBridge.parseOk("{\"ok\":false,\"stage\":\"already-sent\"}"),
        )
        assertTrue(ChatbotBridge.parseSent("{\"sent\":true,\"inputLength\":0}"))
        assertFalse(ChatbotBridge.parseSent("{\"sent\":false,\"inputLength\":12}"))
    }

    @Test
    fun completionNeedsLastMarkerStabilityAndNoStreaming() {
        val tracker = ChatbotBridge.CompletionTracker(expectedMarkers = 2, stableMs = 1500)
        fun poll(text: String, streaming: Boolean) = ChatbotBridge.PollResult(
            text,
            streaming,
            MarkerCodec.lastMarker(text) >= 2,
        )
        // Last marker missing.
        assertFalse(tracker.onPoll(poll("[001] এক", false), 0))
        // Streaming.
        assertFalse(tracker.onPoll(poll("[001] এক [002] দুই", true), 500))
        // First stable sighting.
        assertFalse(tracker.onPoll(poll("[001] এক [002] দুই", false), 1000))
        // 1000ms < 1500ms.
        assertFalse(tracker.onPoll(poll("[001] এক [002] দুই", false), 2000))
        // Stable long enough.
        assertTrue(tracker.onPoll(poll("[001] এক [002] দুই", false), 2600))
    }

    @Test
    fun completionResetsWhenTextChanges() {
        val tracker = ChatbotBridge.CompletionTracker(expectedMarkers = 1, stableMs = 1000)
        fun poll(text: String) = ChatbotBridge.PollResult(text, false, true)
        assertFalse(tracker.onPoll(poll("[001] হ্যাঁ"), 0))
        assertFalse(tracker.onPoll(poll("[001] হ্যাঁ, অবশ্যই"), 900)) // changed: clock resets
        assertFalse(tracker.onPoll(poll("[001] হ্যাঁ, অবশ্যই"), 1500))
        assertTrue(tracker.onPoll(poll("[001] হ্যাঁ, অবশ্যই"), 2000))
    }

    @Test
    fun twoCharacterReplyCompletesWithoutLengthBarrier() {
        val tracker = ChatbotBridge.CompletionTracker(expectedMarkers = 1, stableMs = 1000)
        val poll = ChatbotBridge.PollResult("[001] হ্যাঁ", false, true)
        assertFalse(tracker.onPoll(poll, 0))
        assertTrue(tracker.onPoll(poll, 1100))

        // Even marker-less, single bubble, 2 characters.
        val tracker2 = ChatbotBridge.CompletionTracker(expectedMarkers = 1, stableMs = 1000)
        val poll2 = ChatbotBridge.PollResult("না", false, false)
        assertFalse(tracker2.onPoll(poll2, 0))
        assertTrue(tracker2.onPoll(poll2, 1100))
    }

    @Test
    fun emptyOrStreamingNeverCompletes() {
        val tracker = ChatbotBridge.CompletionTracker(expectedMarkers = 1, stableMs = 0)
        assertFalse(tracker.onPoll(ChatbotBridge.PollResult("", false, false), 0))
        assertFalse(tracker.onPoll(ChatbotBridge.PollResult("", false, false), 5000))
        assertFalse(tracker.onPoll(ChatbotBridge.PollResult("[001] হ্যাঁ", true, true), 6000))
    }
}
