package com.robin.app.speech.engines

import android.content.Context
import com.robin.app.api.WhisperApiClient
import com.robin.app.api.WhisperApiException
import java.io.File

class WhisperApiEngine(
    private val apiKeyProvider: () -> String,
    private val endpointProvider: () -> String,
    private val modelNameProvider: () -> String,
    private val isNetworkAvailableProvider: () -> Boolean
) : SttEngine {

    override val id: String = "whisper_api"
    override val displayName: String = "Whisper API"

    override fun supportsStreaming(): Boolean = false

    override fun isAvailable(context: Context, lang: String): Boolean {
        return apiKeyProvider().isNotBlank() && isNetworkAvailableProvider()
    }

    override suspend fun transcribe(file: File, lang: String): Result<String> {
        val key = apiKeyProvider().trim()
        if (key.isBlank() || key == "YOUR_API_KEY") {
            return Result.failure(WhisperApiException.InvalidKey(401, "API Key de Whisper no configurada"))
        }

        if (!isNetworkAvailableProvider()) {
            return Result.failure(WhisperApiException.NoNetwork())
        }

        return WhisperApiClient.transcribeAudio(
            file = file,
            apiKey = key,
            endpointUrl = endpointProvider(),
            model = modelNameProvider(),
            language = lang
        )
    }
}
