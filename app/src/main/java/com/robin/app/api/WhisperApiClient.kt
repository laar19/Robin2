package com.robin.app.api

import android.net.Uri
import com.squareup.moshi.Json
import com.squareup.moshi.JsonClass
import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit

@JsonClass(generateAdapter = true)
data class WhisperApiResponse(
    @Json(name = "text") val text: String? = null
)

sealed class WhisperApiException(
    val errorType: ErrorType,
    val messageEs: String,
    val messageEn: String,
    val httpCode: Int? = null,
    cause: Throwable? = null
) : Exception(messageEs, cause) {

    enum class ErrorType {
        NO_NETWORK,
        INVALID_KEY,
        FILE_TOO_LARGE,
        RATE_LIMIT,
        SERVER_ERROR,
        TIMEOUT,
        INSECURE_ENDPOINT,
        EMPTY_RESPONSE,
        UNKNOWN
    }

    class NoNetwork(cause: Throwable? = null) : WhisperApiException(
        ErrorType.NO_NETWORK,
        "Sin conexión a Internet para contactar con Whisper API.",
        "No Internet connection to reach Whisper API.",
        cause = cause
    )

    class InvalidKey(code: Int = 401, @Suppress("UNUSED_PARAMETER") details: String = "") : WhisperApiException(
        ErrorType.INVALID_KEY,
        "Clave de API inválida o expirada (HTTP 401). Verifica tu OpenAI API Key en Ajustes.",
        "Invalid or expired API Key (HTTP 401). Check your OpenAI API Key in Settings.",
        httpCode = code
    )

    class FileTooLarge(code: Int = 413, @Suppress("UNUSED_PARAMETER") details: String = "") : WhisperApiException(
        ErrorType.FILE_TOO_LARGE,
        "El archivo de audio excede el límite permitido por OpenAI (máximo 25 MB).",
        "The audio file exceeds OpenAI's 25 MB limit.",
        httpCode = code
    )

    class RateLimit(code: Int = 429, @Suppress("UNUSED_PARAMETER") details: String = "") : WhisperApiException(
        ErrorType.RATE_LIMIT,
        "Límite de cuota o peticiones excedido (HTTP 429). Revisa tu plan en OpenAI.",
        "Rate or quota limit exceeded (HTTP 429). Check your OpenAI billing or usage limits.",
        httpCode = code
    )

    class ServerError(code: Int, @Suppress("UNUSED_PARAMETER") details: String = "") : WhisperApiException(
        ErrorType.SERVER_ERROR,
        "Error en el servidor de Whisper (HTTP $code). Intenta nuevamente más tarde.",
        "Whisper server error (HTTP $code). Please try again later.",
        httpCode = code
    )

    class Timeout(cause: Throwable? = null) : WhisperApiException(
        ErrorType.TIMEOUT,
        "Tiempo de espera agotado esperando la transcripción de Whisper.",
        "Request timed out while waiting for Whisper transcription.",
        cause = cause
    )

    class InsecureEndpoint(@Suppress("UNUSED_PARAMETER") url: String) : WhisperApiException(
        ErrorType.INSECURE_ENDPOINT,
        "El endpoint de Whisper no es válido o no usa HTTPS. Solo se permite HTTP en localhost o red local privada.",
        "The Whisper endpoint is invalid or does not use HTTPS. HTTP is only permitted for localhost or private local IPs."
    )

    class EmptyResponse(code: Int? = 200) : WhisperApiException(
        ErrorType.EMPTY_RESPONSE,
        "No se detectó voz en el audio o Whisper devolvió una respuesta vacía.",
        "No speech was detected in the audio or Whisper returned an empty response.",
        httpCode = code
    )

    class Unknown(code: Int?, @Suppress("UNUSED_PARAMETER") details: String = "", cause: Throwable? = null) : WhisperApiException(
        ErrorType.UNKNOWN,
        "Error al transcribir con Whisper API${if (code != null) " (HTTP $code)" else ""}.",
        "Error transcribing with Whisper API${if (code != null) " (HTTP $code)" else ""}.",
        httpCode = code,
        cause = cause
    )
}

object WhisperApiClient {

    private val moshi = Moshi.Builder()
        .addLast(KotlinJsonAdapterFactory())
        .build()

    private val adapter = moshi.adapter(WhisperApiResponse::class.java)

    // Connect 15s, Write 60s, Read 120s (longer audio takes time)
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .build()

    /**
     * Validates whether an endpoint URL is accepted.
     * Must have a non-blank host and use https:// unless localhost/10.0.2.2/private local IPs (RFC 1918).
     */
    fun validateEndpoint(endpointUrl: String): Boolean {
        val trimmed = endpointUrl.trim()
        if (trimmed.isEmpty()) return false
        val (scheme, host) = try {
            val parsed = java.net.URI(trimmed)
            Pair(parsed.scheme?.lowercase(), parsed.host?.lowercase())
        } catch (_: Exception) {
            try {
                val uri = Uri.parse(trimmed)
                Pair(uri.scheme?.lowercase(), uri.host?.lowercase())
            } catch (_: Exception) {
                return false
            }
        }

        if (host.isNullOrBlank()) return false
        if (scheme == "https") return true
        if (scheme == "http") {
            return isLocalOrPrivateHost(host)
        }
        return false
    }

    /**
     * Checks if URL uses https (for UI warning purpose).
     */
    fun isHttps(endpointUrl: String): Boolean {
        return endpointUrl.trim().startsWith("https://", ignoreCase = true)
    }

    private fun isLocalOrPrivateHost(host: String): Boolean {
        if (host == "localhost" || host == "127.0.0.1" || host == "10.0.2.2" || host == "::1") {
            return true
        }
        // Check private IPv4 ranges: 10.x.x.x, 172.16-31.x.x, 192.168.x.x
        val parts = host.split(".")
        if (parts.size == 4 && parts.all { it.toIntOrNull() != null }) {
            val p0 = parts[0].toInt()
            val p1 = parts[1].toInt()
            if (p0 == 10) return true
            if (p0 == 192 && p1 == 168) return true
            if (p0 == 172 && p1 in 16..31) return true
        }
        return false
    }

    /**
     * Performs Whisper STT transcription of a WAV file.
     */
    suspend fun transcribeAudio(
        file: File,
        apiKey: String,
        endpointUrl: String,
        model: String = "whisper-1",
        language: String = "es"
    ): Result<String> = withContext(Dispatchers.IO) {
        val trimmedKey = apiKey.trim()
        val trimmedEndpoint = endpointUrl.trim()

        if (!validateEndpoint(trimmedEndpoint)) {
            return@withContext Result.failure(WhisperApiException.InsecureEndpoint(trimmedEndpoint))
        }

        if (trimmedKey.isEmpty()) {
            return@withContext Result.failure(WhisperApiException.InvalidKey(401))
        }

        if (!file.exists() || file.length() == 0L) {
            return@withContext Result.failure(WhisperApiException.Unknown(null))
        }

        if (file.length() > 25 * 1024 * 1024L) {
            return@withContext Result.failure(WhisperApiException.FileTooLarge(413))
        }

        val requestFile = file.asRequestBody("audio/wav".toMediaType())
        val multipartBody = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("file", file.name, requestFile)
            .addFormDataPart("model", model.trim().ifBlank { "whisper-1" })
            .addFormDataPart("language", mapLanguageCode(language))
            .addFormDataPart("response_format", "json")
            .build()

        val request = Request.Builder()
            .url(trimmedEndpoint)
            .header("Authorization", "Bearer $trimmedKey")
            .post(multipartBody)
            .build()

        try {
            client.newCall(request).execute().use { response ->
                val code = response.code
                val bodyString = response.body?.string() ?: ""

                if (!response.isSuccessful) {
                    val ex = when (code) {
                        401 -> WhisperApiException.InvalidKey(code)
                        413 -> WhisperApiException.FileTooLarge(code)
                        429 -> WhisperApiException.RateLimit(code)
                        in 500..599 -> WhisperApiException.ServerError(code)
                        else -> WhisperApiException.Unknown(code)
                    }
                    return@withContext Result.failure(ex)
                }

                val parsed = try {
                    adapter.fromJson(bodyString)
                } catch (_: Exception) {
                    null
                }

                val rawText = parsed?.text
                when {
                    rawText == null -> Result.failure(WhisperApiException.Unknown(code))
                    rawText.trim().isEmpty() -> Result.failure(WhisperApiException.EmptyResponse(code))
                    else -> Result.success(rawText.trim())
                }
            }
        } catch (e: SocketTimeoutException) {
            Result.failure(WhisperApiException.Timeout(e))
        } catch (e: IOException) {
            Result.failure(WhisperApiException.NoNetwork(e))
        } catch (e: Exception) {
            Result.failure(WhisperApiException.Unknown(null, cause = e))
        }
    }

    /**
     * Tests connection by sending 1 second of silent WAV audio.
     * Returns Pair<Int, String> (HTTP Status Code, sanitized status summary).
     */
    suspend fun testConnection(
        apiKey: String,
        endpointUrl: String,
        model: String = "whisper-1"
    ): Result<Pair<Int, String>> = withContext(Dispatchers.IO) {
        val trimmedKey = apiKey.trim()
        val trimmedEndpoint = endpointUrl.trim()

        if (!validateEndpoint(trimmedEndpoint)) {
            return@withContext Result.failure(WhisperApiException.InsecureEndpoint(trimmedEndpoint))
        }

        // Generate 1-second 16kHz mono silent WAV bytes
        val silentWav = generateSilentWav1Sec()
        val requestBody = silentWav.toRequestBody("audio/wav".toMediaType())

        val multipartBody = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("file", "test_silent.wav", requestBody)
            .addFormDataPart("model", model.ifBlank { "whisper-1" })
            .addFormDataPart("response_format", "json")
            .build()

        val request = Request.Builder()
            .url(trimmedEndpoint)
            .header("Authorization", "Bearer $trimmedKey")
            .post(multipartBody)
            .build()

        try {
            client.newCall(request).execute().use { response ->
                val code = response.code
                Result.success(Pair(code, "HTTP $code"))
            }
        } catch (e: SocketTimeoutException) {
            Result.failure(WhisperApiException.Timeout(e))
        } catch (e: IOException) {
            Result.failure(WhisperApiException.NoNetwork(e))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun mapLanguageCode(code: String): String {
        return when (code.lowercase()) {
            "en" -> "en"
            "pt" -> "pt"
            "fr" -> "fr"
            "de" -> "de"
            "it" -> "it"
            else -> "es"
        }
    }

    private fun generateSilentWav1Sec(): ByteArray {
        val sampleRate = 16000
        val channels = 1
        val bitsPerSample = 16
        val dataSize = sampleRate * channels * (bitsPerSample / 8) // 32000 bytes
        val totalSize = dataSize + 36

        val buffer = java.nio.ByteBuffer.allocate(44 + dataSize)
        buffer.order(java.nio.ByteOrder.LITTLE_ENDIAN)

        // RIFF
        buffer.put('R'.code.toByte())
        buffer.put('I'.code.toByte())
        buffer.put('F'.code.toByte())
        buffer.put('F'.code.toByte())
        buffer.putInt(totalSize)
        buffer.put('W'.code.toByte())
        buffer.put('A'.code.toByte())
        buffer.put('V'.code.toByte())
        buffer.put('E'.code.toByte())
        // fmt
        buffer.put('f'.code.toByte())
        buffer.put('m'.code.toByte())
        buffer.put('t'.code.toByte())
        buffer.put(' '.code.toByte())
        buffer.putInt(16) // subchunk1size
        buffer.putShort(1) // PCM format
        buffer.putShort(channels.toShort())
        buffer.putInt(sampleRate)
        buffer.putInt(sampleRate * channels * bitsPerSample / 8) // byte rate
        buffer.putShort((channels * bitsPerSample / 8).toShort()) // block align
        buffer.putShort(bitsPerSample.toShort())
        // data
        buffer.put('d'.code.toByte())
        buffer.put('a'.code.toByte())
        buffer.put('t'.code.toByte())
        buffer.put('a'.code.toByte())
        buffer.putInt(dataSize)

        // 32000 bytes of zeros (silence)
        buffer.put(ByteArray(dataSize))

        return buffer.array()
    }
}
