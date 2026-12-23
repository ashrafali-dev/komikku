// KMK -->
package com.mangatranslator.pipeline

import android.content.Context
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.file.Files

class EngineLogTest {

    private fun contextWith(filesDir: File): Context {
        val context = mockk<Context>()
        every { context.applicationContext } returns context
        every { context.filesDir } returns filesDir
        return context
    }

    @Test
    fun stepLogIsCopyableWithCounts() {
        val dir = Files.createTempDirectory("engine-log-test").toFile()
        val log = EngineLog(contextWith(dir))
        log.log(EngineLog.Step.EXTRACT, "12 bubbles, 11 lines read, 1 blank")
        log.log(EngineLog.Step.PLACE, "placed 11/12 translations, 1 missing")
        val text = log.copyableText()
        assertTrue(text.contains("[EXTRACT] 12 bubbles, 11 lines read, 1 blank"), text)
        assertTrue(text.contains("[PLACE] placed 11/12 translations, 1 missing"), text)
    }

    @Test
    fun breadcrumbSurvivesProcessDeathUntilConsumed() {
        val dir = Files.createTempDirectory("engine-log-test").toFile()
        val context = contextWith(dir)
        // Process "dies" during a model load: marker written, never cleared.
        EngineLog(context).beginRisky("load:charspot_ja")
        val nextStart = EngineLog(context)
        assertEquals("load:charspot_ja", nextStart.diedDuring)
        nextStart.consumeBreadcrumb()
        assertNull(EngineLog(context).diedDuring)
        assertTrue(nextStart.copyableText().contains("previous process died during: load:charspot_ja"))
    }

    @Test
    fun completedRiskyOperationLeavesNoBreadcrumb() {
        val dir = Files.createTempDirectory("engine-log-test").toFile()
        val context = contextWith(dir)
        val log = EngineLog(context)
        log.beginRisky("load:detector")
        log.endRisky("load:detector")
        assertNull(EngineLog(context).diedDuring)
    }
}
// KMK <--
