package com.mangatranslator.pipeline

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class CharSpotPrepTest {

    @Test
    fun planRespectsCellBudgetAndMultipleOf16() {
        for ((w, h) in listOf(200 to 300, 716 to 366, 60 to 60, 1000 to 200, 40 to 900)) {
            val plan = CharSpotPrep.plan(w, h)
            assertEquals(0, plan.canvasW % 16)
            assertEquals(0, plan.canvasH % 16)
            assertTrue(
                "cells ${(plan.canvasW / 16) * (plan.canvasH / 16)} over budget for ${w}x$h",
                (plan.canvasW / 16) * (plan.canvasH / 16) <= CharSpotPrep.BUDGET_CELLS
            )
            assertTrue(plan.resizedW in 1..plan.canvasW)
            assertTrue(plan.resizedH in 1..plan.canvasH)
        }
    }

    @Test
    fun planKeepsAspectRoughly() {
        val plan = CharSpotPrep.plan(200, 400) // tall vertical bubble
        val ratio = plan.resizedH.toFloat() / plan.resizedW
        assertTrue(ratio in 1.8f..2.2f, "ratio $ratio")
        val wide = CharSpotPrep.plan(400, 100)
        val wideRatio = wide.resizedW.toFloat() / wide.resizedH
        assertTrue(wideRatio in 3.6f..4.4f, "ratio $wideRatio")
    }

    @Test
    fun smallCropIsUpscaledIntoBudget() {
        val plan = CharSpotPrep.plan(50, 50)
        assertTrue(plan.resizedW > 50)
    }

    @Test
    fun decodeFollowsOrderAndCombos() {
        val characters = List(6817) { "x" }.toMutableList()
        characters[0] = "あ"
        characters[1] = "い"
        val out = CharSpotPrep.outStrings(characters)
        assertEquals(6830, out.size)
        assertEquals("", out[6817])          // EOS/empty slot
        assertEquals("!!", out[6818])
        assertEquals("???", out[6829])
        // ids out of order, order array fixes reading order; combo id included
        val text = CharSpotPrep.decode(
            ids = longArrayOf(6818, 1, 0),
            order = longArrayOf(2, 1, 0),
            outStrings = out
        )
        assertEquals("あい!!", text)
    }

    @Test
    fun decodeSkipsOutOfRangeNeverGuesses() {
        val out = CharSpotPrep.outStrings(listOf("あ", "い"))
        assertEquals(
            "あ",
            CharSpotPrep.decode(longArrayOf(0, 99999, -1), longArrayOf(0, 1, 2, 7), out)
        )
        assertEquals("", CharSpotPrep.decode(longArrayOf(), longArrayOf(), out))
    }

    @Test
    fun borderMedianIgnoresInteriorArt() {
        val w = 10
        val h = 10
        val pixels = IntArray(w * h) { 0xFF000000.toInt() } // black interior
        for (x in 0 until w) {
            pixels[x] = 0xFFFFFFFF.toInt()
            pixels[(h - 1) * w + x] = 0xFFFFFFFF.toInt()
        }
        for (y in 0 until h) {
            pixels[y * w] = 0xFFFFFFFF.toInt()
            pixels[y * w + w - 1] = 0xFFFFFFFF.toInt()
        }
        assertEquals(0xFFFFFFFF.toInt(), CharSpotPrep.borderMedianColor(pixels, w, h))
    }

    @Test
    fun japanesePackIsCharSpotNotPpOcr() {
        val ja = ModelStore.packFor(Lang.JA).map { it.key }
        assertEquals(listOf("detector", "charspot_ja", "charspot_vocab"), ja)
        assertEquals(
            listOf("detector", "line_det", "rec_ko"),
            ModelStore.packFor(Lang.KO).map { it.key }
        )
        assertEquals(
            listOf("detector", "line_det", "rec_cjk"),
            ModelStore.packFor(Lang.ZH).map { it.key }
        )
        assertEquals(ModelStore.packFor(Lang.ZH), ModelStore.packFor(Lang.EN))
    }

    @Test
    fun langFromAppCodes() {
        assertEquals(Lang.JA, Lang.fromCode("ja"))
        assertEquals(Lang.ZH, Lang.fromCode("zh-Hans"))
        assertEquals(Lang.ZH, Lang.fromCode("zh-Hant"))
        assertEquals(Lang.KO, Lang.fromCode("ko"))
        assertEquals(Lang.EN, Lang.fromCode("en"))
    }
}
