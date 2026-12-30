package com.robin.app

import com.robin.app.data.EnginePricing
import com.robin.app.data.TranscriptionItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EnginePricingTest {

    @Test
    fun testEstimatedCostIncludesWhisperAndGeminiAndExcludesOffline() {
        val items = listOf(
            TranscriptionItem(
                text = "Hola",
                timestamp = 1L,
                engine = "Whisper API",
                durationSecs = 60L
            ),
            TranscriptionItem(
                text = "Audio transcrito con Gemini",
                timestamp = 2L,
                engine = "Gemini Speech Cloud",
                durationSecs = 60L
            ),
            TranscriptionItem(
                text = "Texto refinado por Gemini.",
                timestamp = 3L,
                engine = "Gemini (refinado)",
                durationSecs = 60L
            ),
            TranscriptionItem(
                text = "Offline vosk",
                timestamp = 4L,
                engine = "Vosk STT (Offline)",
                durationSecs = 120L
            ),
            TranscriptionItem(
                text = "Offline whisper",
                timestamp = 5L,
                engine = "Whisper Local (Offline)",
                durationSecs = 120L
            )
        )

        val whisperCost = EnginePricing.estimateItemCostUsd(items[0])
        val geminiAudioCost = EnginePricing.estimateItemCostUsd(items[1])
        val geminiRefinedCost = EnginePricing.estimateItemCostUsd(items[2])
        val voskCost = EnginePricing.estimateItemCostUsd(items[3])
        val whisperLocalCost = EnginePricing.estimateItemCostUsd(items[4])

        assertEquals(0.006, whisperCost, 1e-6)
        assertEquals(0.002, geminiAudioCost, 1e-6)
        assertTrue("Gemini refined item should have small positive estimated cost", geminiRefinedCost > 0.0)
        assertEquals(0.0, voskCost, 1e-9)
        assertEquals(0.0, whisperLocalCost, 1e-9)

        val total = EnginePricing.estimateTotalCostUsd(items)
        assertEquals(whisperCost + geminiAudioCost + geminiRefinedCost, total, 1e-9)
    }
}
