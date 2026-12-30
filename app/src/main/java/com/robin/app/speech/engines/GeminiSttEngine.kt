package com.robin.app.speech.engines

import android.content.Context
import com.robin.app.api.GeminiApiException
import com.robin.app.api.GeminiClient
import java.io.File

class GeminiSttEngine(
    private val apiKeyProvider: () -> String,
    private val isNetworkAvailableProvider: () -> Boolean,
    private val modelNameProvider: suspend () -> String = { GeminiClient.DEFAULT_MODEL }
) : SttEngine {

    override val id: String = "gemini_cloud"
    override val displayName: String = "Gemini Speech Cloud"

    override fun supportsStreaming(): Boolean = false

    override fun isAvailable(context: Context, lang: String): Boolean {
        val key = apiKeyProvider().trim()
        return key.isNotBlank() && key != "MY_GEMINI_API_KEY" && isNetworkAvailableProvider()
    }

    override suspend fun transcribe(file: File, lang: String): Result<String> {
        val key = apiKeyProvider().trim()
        if (key.isBlank() || key == "MY_GEMINI_API_KEY") {
            return Result.failure(GeminiApiException.InvalidKey(null))
        }

        if (!isNetworkAvailableProvider()) {
            return Result.failure(GeminiApiException.NoNetwork())
        }

        val configuredModel = modelNameProvider().trim().ifBlank { GeminiClient.DEFAULT_MODEL }
        return GeminiClient.transcribeAudio(
            wav = file,
            language = lang,
            apiKey = key,
            model = configuredModel
        )
    }
}
