package com.mangatranslator.pipeline

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class MarkerCodecTest {

    @Test
    fun buildNumbersEveryBubbleIncludingEmpty() {
        val body = MarkerCodec.build(listOf("こんにちは", "", "ありがとう"))
        assertEquals("[001] こんにちは\n[002] \n[003] ありがとう", body)
        assertEquals(3, MarkerCodec.expectedMarkers(listOf("a", "", "c")))
    }

    @Test
    fun buildWithTitleShiftsBubbleMarkers() {
        val body = MarkerCodec.build(listOf("行く"), title = "第一話")
        assertEquals("[001] 第一話\n[002] 行く", body)
        assertEquals(2, MarkerCodec.expectedMarkers(listOf("行く"), "第一話"))
    }

    @Test
    fun buildCollapsesNewlinesInsideBubble() {
        val body = MarkerCodec.build(listOf("line one\n\nline two"))
        assertEquals("[001] line one line two", body)
    }

    @Test
    fun alignPlacesByMarkerNumber() {
        val placed = MarkerCodec.align("[001] হ্যালো\n[002] ধন্যবাদ", 2)
        assertEquals(listOf("হ্যালো", "ধন্যবাদ"), placed)
    }

    @Test
    fun alignAcceptsTwoCharacterReply() {
        // The regression this guards: a 2-character answer must be captured
        // whole, not dropped by any minimum-length rule.
        val placed = MarkerCodec.align("[001] হ্যাঁ", 1)
        assertEquals("হ্যাঁ", placed[0])
        val placedEn = MarkerCodec.align("[001] ok", 1)
        assertEquals("ok", placedEn[0])
    }

    @Test
    fun alignReplyAcceptsMarkerlessTwoCharacterReplyForSingleBubble() {
        assertEquals("হ্যাঁ", MarkerCodec.alignReply("হ্যাঁ", 1)[0])
        assertEquals("না", MarkerCodec.alignReply("না", 1)[0])
    }

    @Test
    fun alignSkipsDuplicateAndOutOfRangeButPlacesRest() {
        val skips = mutableListOf<Pair<Int, String>>()
        val placed = MarkerCodec.align(
            "[001] প্রথম\n[001] ডুপ্লিকেট\n[009] বাইরের\n[002] দ্বিতীয়", 2
        ) { no, reason -> skips.add(no to reason) }
        assertEquals(listOf("প্রথম", "দ্বিতীয়"), placed)
        assertEquals(2, skips.size)
    }

    @Test
    fun alignEmptyAndTildeBodiesAreNotPlaced() {
        val placed = MarkerCodec.align("[001] ~\n[002]\n[003] ঠিক আছে", 3)
        assertNull(placed[0])
        assertNull(placed[1])
        assertEquals("ঠিক আছে", placed[2])
        assertEquals(listOf(0, 1), MarkerCodec.missing(placed))
    }

    @Test
    fun alignToleratesMarkdownAndFullWidthBrackets() {
        val placed = MarkerCodec.align("**[001]** হ্যালো\n【002】 ধন্যবাদ", 2)
        assertEquals(listOf("হ্যালো", "ধন্যবাদ"), placed)
    }

    @Test
    fun alignWithTitleOffset() {
        val placed = MarkerCodec.align("[001] প্রথম অধ্যায়\n[002] চলো যাই", 1, titleOffset = 1)
        assertEquals(listOf("চলো যাই"), placed)
    }

    @Test
    fun markerlessParagraphsOnlyWhenCountMatchesExactly() {
        val ok = MarkerCodec.alignReply("এক\n\nদুই", 2)
        assertEquals(listOf("এক", "দুই"), ok)
        val mismatch = MarkerCodec.alignReply("শুধু একটা", 3)
        assertTrue(mismatch.all { it == null })
    }

    @Test
    fun lastMarkerAndNumbers() {
        assertEquals(listOf(1, 2, 2), MarkerCodec.numbers("[001] a [002] b [002] c"))
        assertEquals(2, MarkerCodec.lastMarker("[001] a [002] b"))
        assertEquals(0, MarkerCodec.lastMarker("no markers"))
    }
}
