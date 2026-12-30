package com.robin.app.speech.engines

import android.content.Context
import com.robin.app.api.WhisperApiClient
import com.robin.app.api.WhisperApiException
import java.io.File

class WhisperApiEngine(
    private val apiKeyProvider: () -> String,
    private val endpointProvider: suspend () -> String,
    private val modelNameProvider: suspend () -> String,
    private val isNetworkAvailableProvider: () -> Boolean
) : SttEngine {

    override val id: String = "whisper_api"
    override val displayName: String = "Whisper API"

    override fun supportsStreaming(): Boolean = false

    override fun isAvailable(context: Context, lang: String): Boolean {
        val key = apiKeyProvider().trim()
        return key.isNotBlank() && key != "YOUR_API_KEY"
    }

    override suspend fun transcribe(file: File, lang: String): Result<String> {
        val key = apiKeyProvider().trim()
        if (key.isBlank() || key == "YOUR_API_KEY") {
            return Result.failure(WhisperApiException.InvalidKey(401))
        }

        val endpoint = endpointProvider().trim()
        if (!WhisperApiClient.validateEndpoint(endpoint)) {
            return Result.failure(WhisperApiException.InsecureEndpoint(endpoint))
        }

        if (!isNetworkAvailableProvider()) {
            return Result.failure(WhisperApiException.NoNetwork())
        }

        val model = modelNameProvider().trim().ifBlank { "whisper-1" }

        return WhisperApiClient.transcribeAudio(
            file = file,
            apiKey = key,
            endpointUrl = endpoint,
            model = model,
            language = lang
        )
    }
}
