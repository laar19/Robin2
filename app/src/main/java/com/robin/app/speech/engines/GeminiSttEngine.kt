package com.robin.app.speech.engines

import android.content.Context
import com.robin.app.api.GeminiClient
import java.io.File

class GeminiSttEngine(
    private val apiKeyProvider: () -> String,
    private val isNetworkAvailableProvider: () -> Boolean
) : SttEngine {

    override val id: String = "gemini_cloud"
    override val displayName: String = "Gemini Speech Cloud"

    override fun supportsStreaming(): Boolean = false

    override fun isAvailable(context: Context, lang: String): Boolean {
        return apiKeyProvider().isNotBlank() && isNetworkAvailableProvider()
    }

    override suspend fun transcribe(file: File, lang: String): Result<String> {
        val key = apiKeyProvider().trim()
        if (key.isBlank() || key == "MY_GEMINI_API_KEY") {
            return Result.failure(IllegalStateException("API Key de Gemini no configurada"))
        }

        if (!isNetworkAvailableProvider()) {
            return Result.failure(IllegalStateException("Sin conexión a Internet para Gemini Cloud"))
        }

        return GeminiClient.processTextWithGemini(
            prompt = "Procesa esta solicitud de audio y devuelve la transcripción concisa en idioma $lang.",
            apiKey = key
        )
    }
}
