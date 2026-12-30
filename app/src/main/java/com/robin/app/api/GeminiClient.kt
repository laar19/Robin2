package com.robin.app.api

import android.util.Log
import com.squareup.moshi.Json
import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okio.ByteString
import java.io.File
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.Locale
import java.util.concurrent.TimeUnit

data class GeminiInlineData(
    @Json(name = "mime_type") val mimeType: String,
    @Json(name = "data") val data: String
)

data class GeminiPart(
    @Json(name = "inline_data") val inlineData: GeminiInlineData? = null,
    @Json(name = "text") val text: String? = null
)

data class GeminiContent(
    @Json(name = "parts") val parts: List<GeminiPart> = emptyList()
)

data class GeminiGenerateRequest(
    @Json(name = "contents") val contents: List<GeminiContent>
)

data class GeminiCandidate(
    @Json(name = "content") val content: GeminiContent? = null
)

data class GeminiGenerateResponse(
    @Json(name = "candidates") val candidates: List<GeminiCandidate>? = null
)

sealed class GeminiApiException(
    val errorType: ErrorType,
    val messageEs: String,
    val messageEn: String,
    val httpCode: Int? = null,
    cause: Throwable? = null
) : Exception(messageEs, cause) {

    enum class ErrorType {
        NO_NETWORK,
        INVALID_KEY,
        MODEL_NOT_FOUND,
        RATE_LIMIT,
        SERVER_ERROR,
        TIMEOUT,
        FILE_TOO_LARGE,
        EMPTY_RESPONSE,
        UNKNOWN
    }

    fun localizedMessage(uiLang: String): String {
        return if (uiLang.equals("en", ignoreCase = true)) messageEn else messageEs
    }

    class NoNetwork(cause: Throwable? = null) : GeminiApiException(
        errorType = ErrorType.NO_NETWORK,
        messageEs = "Sin conexión a Internet para contactar con Gemini.",
        messageEn = "No Internet connection to reach Gemini.",
        cause = cause
    )

    class InvalidKey(code: Int? = 401) : GeminiApiException(
        errorType = ErrorType.INVALID_KEY,
        messageEs = if (code != null) {
            "Clave de API de Gemini inválida o sin permisos (HTTP $code). Verifica tu API Key en Ajustes."
        } else {
            "Clave de API de Gemini no configurada. Ve a Ajustes para configurarla."
        },
        messageEn = if (code != null) {
            "Invalid or unauthorized Gemini API Key (HTTP $code). Check your API Key in Settings."
        } else {
            "Gemini API Key is not configured. Go to Settings to configure it."
        },
        httpCode = code
    )

    class ModelNotFound(model: String, code: Int = 404) : GeminiApiException(
        errorType = ErrorType.MODEL_NOT_FOUND,
        messageEs = "Modelo de Gemini no encontrado ('$model', HTTP $code). Revisa el nombre del modelo en Ajustes.",
        messageEn = "Gemini model not found ('$model', HTTP $code). Check the model name in Settings.",
        httpCode = code
    )

    class RateLimit(code: Int = 429) : GeminiApiException(
        errorType = ErrorType.RATE_LIMIT,
        messageEs = "Límite de uso o cuota de Gemini excedido (HTTP $code). Intenta nuevamente más tarde.",
        messageEn = "Gemini API rate or quota limit exceeded (HTTP $code). Please try again later.",
        httpCode = code
    )

    class ServerError(code: Int) : GeminiApiException(
        errorType = ErrorType.SERVER_ERROR,
        messageEs = "Error en el servidor de Gemini (HTTP $code). Intenta nuevamente más tarde.",
        messageEn = "Gemini server error (HTTP $code). Please try again later.",
        httpCode = code
    )

    class Timeout(cause: Throwable? = null) : GeminiApiException(
        errorType = ErrorType.TIMEOUT,
        messageEs = "Tiempo de espera agotado esperando la respuesta de Gemini.",
        messageEn = "Request timed out while waiting for Gemini response.",
        cause = cause
    )

    class FileTooLarge(fileBytes: Long, maxBytes: Long = GeminiClient.MAX_AUDIO_BYTES) : GeminiApiException(
        errorType = ErrorType.FILE_TOO_LARGE,
        messageEs = "El archivo WAV supera el límite de ${maxBytes / (1024 * 1024)} MB para Gemini (${String.format(Locale.US, "%.1f", fileBytes / (1024.0 * 1024.0))} MB).",
        messageEn = "The WAV file exceeds the ${maxBytes / (1024 * 1024)} MB limit for Gemini (${String.format(Locale.US, "%.1f", fileBytes / (1024.0 * 1024.0))} MB)."
    )

    class EmptyResponse : GeminiApiException(
        errorType = ErrorType.EMPTY_RESPONSE,
        messageEs = "No se detectó voz en el audio o Gemini devolvió una respuesta vacía.",
        messageEn = "No speech was detected in the audio or Gemini returned an empty response."
    )

    class Unknown(code: Int? = null, cause: Throwable? = null) : GeminiApiException(
        errorType = ErrorType.UNKNOWN,
        messageEs = "Error inesperado al comunicarse con Gemini${if (code != null) " (HTTP $code)" else ""}.",
        messageEn = "Unexpected error communicating with Gemini${if (code != null) " (HTTP $code)" else ""}.",
        httpCode = code,
        cause = cause
    )
}

object GeminiClient {
    private const val TAG = "GeminiClient"

    const val DEFAULT_BASE_URL = "https://generativelanguage.googleapis.com"
    const val DEFAULT_MODEL = "gemini-2.5-flash"
    const val MAX_AUDIO_BYTES = 14L * 1024L * 1024L // 14 MB

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    private val moshi: Moshi = Moshi.Builder()
        .addLast(KotlinJsonAdapterFactory())
        .build()

    private val requestAdapter = moshi.adapter(GeminiGenerateRequest::class.java)
    private val responseAdapter = moshi.adapter(GeminiGenerateResponse::class.java)

    // Required timeouts: connect 15s, write 60s, read 120s
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .build()

    /**
     * Transcribes a real WAV audio file using Gemini generateContent with inline_data (audio/wav base64).
     * API key is strictly sent in the "x-goog-api-key" HTTP header, never in URL or logs.
     */
    suspend fun transcribeAudio(
        wav: File,
        language: String,
        apiKey: String,
        model: String = DEFAULT_MODEL,
        baseUrl: String = DEFAULT_BASE_URL
    ): Result<String> = withContext(Dispatchers.IO) {
        val trimmedKey = apiKey.trim()
        if (trimmedKey.isEmpty() || trimmedKey == "MY_GEMINI_API_KEY") {
            return@withContext Result.failure(GeminiApiException.InvalidKey(null))
        }

        if (!wav.exists() || wav.length() <= 0L) {
            return@withContext Result.failure(GeminiApiException.EmptyResponse())
        }

        val fileSize = wav.length()
        if (fileSize > MAX_AUDIO_BYTES) {
            return@withContext Result.failure(GeminiApiException.FileTooLarge(fileSize, MAX_AUDIO_BYTES))
        }

        val effectiveModel = sanitizeModelName(model)
        val url = buildGenerateContentUrl(baseUrl, effectiveModel)

        val base64Audio = try {
            val bytes = wav.readBytes()
            ByteString.of(*bytes).base64() // RFC 4648 base64 with no line breaks
        } catch (e: IOException) {
            Log.e(TAG, "Failed to read WAV file for Gemini transcription")
            return@withContext Result.failure(GeminiApiException.Unknown(null, e))
        }

        val languageName = resolveLanguageDisplayName(language)
        val instruction =
            "Transcribe literalmente este audio en $languageName. Devuelve solo la transcripción, sin comentarios. Si no hay voz, devuelve una respuesta vacía."

        val payload = GeminiGenerateRequest(
            contents = listOf(
                GeminiContent(
                    parts = listOf(
                        GeminiPart(
                            inlineData = GeminiInlineData(
                                mimeType = "audio/wav",
                                data = base64Audio
                            )
                        ),
                        GeminiPart(text = instruction)
                    )
                )
            )
        )

        val request = buildJsonPostRequest(url, trimmedKey, payload)
        executeGenerateContent(request, effectiveModel)
    }

    /**
     * Sends a text-only processing request (e.g., punctuation refinement or translation) to Gemini API.
     * The API key is passed strictly via "x-goog-api-key" HTTP header, never in URL or logs.
     */
    suspend fun processTextWithGemini(
        prompt: String,
        apiKey: String,
        model: String = DEFAULT_MODEL,
        baseUrl: String = DEFAULT_BASE_URL
    ): Result<String> = withContext(Dispatchers.IO) {
        val trimmedKey = apiKey.trim()
        if (trimmedKey.isEmpty() || trimmedKey == "MY_GEMINI_API_KEY") {
            return@withContext Result.failure(GeminiApiException.InvalidKey(null))
        }

        val effectiveModel = sanitizeModelName(model)
        val url = buildGenerateContentUrl(baseUrl, effectiveModel)
        val request = buildRequest(url, trimmedKey, prompt)
        executeGenerateContent(request, effectiveModel)
    }

    fun buildRequest(url: String, apiKey: String, prompt: String): Request {
        val payload = GeminiGenerateRequest(
            contents = listOf(
                GeminiContent(
                    parts = listOf(GeminiPart(text = prompt))
                )
            )
        )
        return buildJsonPostRequest(url, apiKey, payload)
    }

    private fun buildJsonPostRequest(
        url: String,
        apiKey: String,
        payload: GeminiGenerateRequest
    ): Request {
        val jsonBody = requestAdapter.toJson(payload)
        val requestBody = jsonBody.toRequestBody(jsonMediaType)
        return Request.Builder()
            .url(url)
            .addHeader("x-goog-api-key", apiKey.trim())
            .post(requestBody)
            .build()
    }

    private fun buildGenerateContentUrl(baseUrl: String, model: String): String {
        val normalizedBase = baseUrl.trim().trimEnd('/')
        return "$normalizedBase/v1beta/models/$model:generateContent"
    }

    private fun sanitizeModelName(model: String): String {
        val cleaned = model.trim()
            .removePrefix("models/")
            .substringBefore("?")
            .substringBefore("#")
            .trim()
        return cleaned.ifBlank { DEFAULT_MODEL }
    }

    private fun resolveLanguageDisplayName(language: String): String {
        return when (language.trim().lowercase(Locale.ROOT).substringBefore("-").substringBefore("_")) {
            "es" -> "español"
            "en" -> "inglés"
            "pt" -> "portugués"
            "fr" -> "francés"
            "de" -> "alemán"
            "it" -> "italiano"
            "" -> "español"
            else -> language.trim()
        }
    }

    private fun executeGenerateContent(request: Request, model: String): Result<String> {
        return try {
            client.newCall(request).execute().use { response ->
                val code = response.code
                if (!response.isSuccessful) {
                    // Never log response body or API key
                    Log.w(TAG, "Gemini generateContent failed with HTTP $code")
                    val exception = when (code) {
                        400, 401, 403 -> GeminiApiException.InvalidKey(code)
                        404 -> GeminiApiException.ModelNotFound(model, code)
                        429 -> GeminiApiException.RateLimit(code)
                        in 500..599 -> GeminiApiException.ServerError(code)
                        else -> GeminiApiException.Unknown(code)
                    }
                    return Result.failure(exception)
                }

                val responseBody = response.body?.string().orEmpty()
                if (responseBody.isBlank()) {
                    return Result.failure(GeminiApiException.EmptyResponse())
                }

                val parsed = try {
                    responseAdapter.fromJson(responseBody)
                } catch (_: Exception) {
                    Log.w(TAG, "Failed to parse Gemini JSON response")
                    null
                }

                val extractedText = parsed?.candidates
                    ?.firstOrNull()
                    ?.content
                    ?.parts
                    ?.mapNotNull { it.text?.trim() }
                    ?.filter { it.isNotEmpty() }
                    ?.joinToString(separator = " ")
                    ?.trim()
                    .orEmpty()

                if (extractedText.isBlank()) {
                    Result.failure(GeminiApiException.EmptyResponse())
                } else {
                    Result.success(extractedText)
                }
            }
        } catch (e: SocketTimeoutException) {
            Log.w(TAG, "Gemini request timed out")
            Result.failure(GeminiApiException.Timeout(e))
        } catch (e: IOException) {
            Log.w(TAG, "Gemini network error")
            Result.failure(GeminiApiException.NoNetwork(e))
        } catch (e: Exception) {
            Log.w(TAG, "Unexpected Gemini client error")
            Result.failure(GeminiApiException.Unknown(null, e))
        }
    }
}
