package com.robin.app.data

/**
 * Centralized, single-source-of-truth pricing table for estimated cloud STT/refinement costs (USD).
 * Values are approximate estimates and can be edited here in one place.
 */
object EnginePricing {

    data class EngineRate(
        val engineKeyword: String,
        val usdPerAudioMinute: Double = 0.0,
        val usdPer1kChars: Double = 0.0,
        val minUsdPerRequest: Double = 0.0
    )

    /**
     * Editable pricing table (USD estimates):
     * - Whisper API (OpenAI whisper-1): ~$0.006 / minute of audio.
     * - Gemini Speech Cloud (gemini-2.5-flash audio input ~32 tok/s @ ~$1.00/1M audio tok + text output): ~$0.002 / minute.
     * - Gemini (refinado) (text-only refinement): ~$0.0005 / 1,000 chars (min ~$0.0001 / request).
     * - Offline / system engines (Android STT, Vosk, Whisper Local): $0.00.
     */
    val rates: List<EngineRate> = listOf(
        EngineRate(
            engineKeyword = "Whisper API",
            usdPerAudioMinute = 0.006
        ),
        EngineRate(
            engineKeyword = "Gemini (refinado)",
            usdPerAudioMinute = 0.0,
            usdPer1kChars = 0.0005,
            minUsdPerRequest = 0.0001
        ),
        EngineRate(
            engineKeyword = "Gemini",
            usdPerAudioMinute = 0.002
        ),
        EngineRate(
            engineKeyword = "Vosk",
            usdPerAudioMinute = 0.0
        ),
        EngineRate(
            engineKeyword = "Whisper Local",
            usdPerAudioMinute = 0.0
        ),
        EngineRate(
            engineKeyword = "Android",
            usdPerAudioMinute = 0.0
        )
    )

    fun estimateItemCostUsd(item: TranscriptionItem): Double {
        val matchedRate = rates.firstOrNull { rate ->
            item.engine.contains(rate.engineKeyword, ignoreCase = true)
        } ?: return 0.0

        val audioCost = if (matchedRate.usdPerAudioMinute > 0.0 && item.durationSecs > 0L) {
            (item.durationSecs / 60.0) * matchedRate.usdPerAudioMinute
        } else {
            0.0
        }

        val textCost = if (matchedRate.usdPer1kChars > 0.0 && item.text.isNotEmpty()) {
            val calculated = (item.text.length / 1000.0) * matchedRate.usdPer1kChars
            maxOf(calculated, matchedRate.minUsdPerRequest)
        } else {
            0.0
        }

        return audioCost + textCost
    }

    fun estimateTotalCostUsd(items: List<TranscriptionItem>): Double {
        return items.sumOf { estimateItemCostUsd(it) }
    }
}
