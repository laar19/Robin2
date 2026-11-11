package com.robin.app.speech.engines

import android.content.Context
import android.util.Log
import com.robin.app.speech.ModelDownloadManager
import com.squareup.moshi.Json
import com.squareup.moshi.JsonClass
import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import java.io.File
import java.io.FileInputStream

@JsonClass(generateAdapter = true)
data class VoskTextResult(
    @Json(name = "text") val text: String? = null
)

@JsonClass(generateAdapter = true)
data class VoskPartialResult(
    @Json(name = "partial") val partial: String? = null
)

/**
 * VoskEngine:
 * Full offline on-device Speech-to-Text engine powered by Vosk (Kaldi-based neural acoustic models).
 * - Loads model once on Dispatchers.IO, cached until engine switch or ViewModel release.
 * - Live streaming speech recognition fed from AudioRecorder PCM buffers.
 * - Single-file transcription via transcribe(file, lang) and transcribeFile(wav, lang).
 * - Moshi JSON parsing.
 */
class VoskEngine(
    private val context: Context
) : SttEngine {

    companion object {
        private const val TAG = "VoskEngine"
        private const val SAMPLE_RATE = 16000.0f
    }

    override val id: String = "vosk"
    override val displayName: String = "Vosk (Offline)"

    override fun supportsStreaming(): Boolean = true

    private var loadedModel: Model? = null
    private var loadedModelPath: String? = null

    private var activeRecognizer: Recognizer? = null
    private var streamingPartialCallback: ((String) -> Unit)? = null
    private var streamingFinalCallback: ((String) -> Unit)? = null
    private val accumulatedText = StringBuilder()

    private val moshi: Moshi = Moshi.Builder()
        .addLast(KotlinJsonAdapterFactory())
        .build()

    private val textAdapter = moshi.adapter(VoskTextResult::class.java)
    private val partialAdapter = moshi.adapter(VoskPartialResult::class.java)

    fun resolveModelId(lang: String): String {
        return if (lang.equals("en", ignoreCase = true)) "vosk_en" else "vosk_es"
    }

    override fun isAvailable(context: Context, lang: String): Boolean {
        val modelId = resolveModelId(lang)
        return ModelDownloadManager.isModelDownloaded(context, modelId)
    }

    fun isAvailable(lang: String): Boolean {
        return isAvailable(context, lang)
    }

    /**
     * Resolves the actual directory containing Vosk model files (am, conf, etc.)
     */
    fun resolveVoskModelDir(context: Context, modelId: String): File? {
        val baseDir = File(context.filesDir, "speech_models/$modelId")
        if (!baseDir.exists()) return null

        val markerFile = File(baseDir, "installed.json")
        if (markerFile.exists()) {
            try {
                val json = JSONObject(markerFile.readText())
                val extracted = json.optString("extractedDir", "")
                if (extracted.isNotBlank()) {
                    val candidate = File(baseDir, extracted)
                    if (candidate.exists() && candidate.isDirectory) {
                        return candidate
                    }
                }
            } catch (_: Exception) {}
        }

        // Direct check: does baseDir contain acoustic model folders?
        if (File(baseDir, "am").exists() || File(baseDir, "conf").exists()) {
            return baseDir
        }

        // Search subdirectories
        baseDir.listFiles()?.forEach { sub ->
            if (sub.isDirectory && (File(sub, "am").exists() || File(sub, "conf").exists())) {
                return sub
            }
        }

        return baseDir
    }

    private val modelMutex = Mutex()

    suspend fun ensureModelLoaded(lang: String): Model = modelMutex.withLock {
        withContext(Dispatchers.IO) {
            val modelId = resolveModelId(lang)
            val dir = resolveVoskModelDir(context, modelId)
                ?: throw IllegalStateException("Modelo Vosk '$modelId' no está instalado. Ve a Ajustes para descargarlo.")

            val path = dir.absolutePath
            if (loadedModel != null && loadedModelPath == path) {
                return@withContext loadedModel!!
            }

            // Release old model if different
            try {
                loadedModel?.close()
            } catch (e: Exception) {
                Log.w(TAG, "Error cerrando modelo previo", e)
            }
            loadedModel = null
            loadedModelPath = null

            Log.i(TAG, "Cargando modelo Vosk para '$modelId' desde $path...")
            val model = Model(path)
            loadedModel = model
            loadedModelPath = path
            Log.i(TAG, "Modelo Vosk cargado exitosamente.")
            model
        }
    }

    suspend fun ensureModelLoaded(context: Context, lang: String): Model = ensureModelLoaded(lang)

    override fun startStreaming(
        context: Context,
        lang: String,
        onPartialResult: (String) -> Unit,
        onFinalResult: (String) -> Unit,
        onError: (String) -> Unit
    ) {
        streamingPartialCallback = onPartialResult
        streamingFinalCallback = onFinalResult
        accumulatedText.clear()

        CoroutineScope(Dispatchers.IO).launch {
            try {
                val model = ensureModelLoaded(lang)
                activeRecognizer = Recognizer(model, SAMPLE_RATE)
                Log.d(TAG, "Streaming Recognizer inicializado para $lang")
            } catch (e: Exception) {
                Log.e(TAG, "Fallo al inicializar streaming de Vosk", e)
                withContext(Dispatchers.Main) {
                    onError(e.localizedMessage ?: "Error al inicializar motor Vosk")
                }
            }
        }
    }

    override fun onPcmBuffer(buffer: ShortArray, readSize: Int) {
        val rec = activeRecognizer ?: return
        try {
            if (rec.acceptWaveForm(buffer, readSize)) {
                val json = rec.result
                val text = parseVoskText(json)
                if (text.isNotBlank()) {
                    if (accumulatedText.isNotEmpty()) accumulatedText.append(" ")
                    accumulatedText.append(text)
                    val total = accumulatedText.toString()
                    streamingPartialCallback?.invoke(total)
                }
            } else {
                val json = rec.partialResult
                val partial = parseVoskPartial(json)
                if (partial.isNotBlank()) {
                    val currentTotal = if (accumulatedText.isNotEmpty()) {
                        "${accumulatedText} $partial"
                    } else {
                        partial
                    }
                    streamingPartialCallback?.invoke(currentTotal)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error procesando buffer PCM en Vosk", e)
        }
    }

    override fun stopStreaming() {
        val rec = activeRecognizer
        if (rec != null) {
            try {
                val json = rec.finalResult
                val finalText = parseVoskText(json)
                if (finalText.isNotBlank()) {
                    if (accumulatedText.isNotEmpty()) accumulatedText.append(" ")
                    accumulatedText.append(finalText)
                }
                val total = accumulatedText.toString().trim()
                streamingFinalCallback?.invoke(total)
            } catch (e: Exception) {
                Log.e(TAG, "Error obteniendo resultado final de Vosk", e)
            } finally {
                try {
                    rec.close()
                } catch (_: Exception) {}
                activeRecognizer = null
            }
        }
    }

    /**
     * Public method to transcribe a WAV file specifically for Vosk.
     */
    suspend fun transcribeFile(wav: File, lang: String = "es"): Result<String> {
        return transcribe(wav, lang)
    }

    override suspend fun transcribe(file: File, lang: String): Result<String> = withContext(Dispatchers.IO) {
        if (!file.exists() || file.length() <= 44L) {
            return@withContext Result.failure(IllegalArgumentException("Archivo de audio vacío o inexistente"))
        }

        try {
            val model = ensureModelLoaded(lang)
            val recognizer = Recognizer(model, SAMPLE_RATE)
            val fullResult = StringBuilder()

            FileInputStream(file).use { fis ->
                // Skip 44-byte standard RIFF WAV header
                fis.skip(44)
                val byteBuffer = ByteArray(4096)
                var readBytes: Int
                while (fis.read(byteBuffer).also { readBytes = it } != -1) {
                    if (recognizer.acceptWaveForm(byteBuffer, readBytes)) {
                        val text = parseVoskText(recognizer.result)
                        if (text.isNotBlank()) {
                            if (fullResult.isNotEmpty()) fullResult.append(" ")
                            fullResult.append(text)
                        }
                    }
                }
                val finalText = parseVoskText(recognizer.finalResult)
                if (finalText.isNotBlank()) {
                    if (fullResult.isNotEmpty()) fullResult.append(" ")
                    fullResult.append(finalText)
                }
            }

            recognizer.close()
            Result.success(fullResult.toString().trim())
        } catch (e: Exception) {
            Log.e(TAG, "Error transcribiendo archivo con Vosk", e)
            Result.failure(e)
        }
    }

    fun parseVoskText(jsonStr: String?): String {
        if (jsonStr.isNullOrBlank()) return ""
        return try {
            textAdapter.fromJson(jsonStr)?.text?.trim().orEmpty()
        } catch (_: Exception) {
            try {
                JSONObject(jsonStr).optString("text", "").trim()
            } catch (_: Exception) {
                ""
            }
        }
    }

    fun parseVoskPartial(jsonStr: String?): String {
        if (jsonStr.isNullOrBlank()) return ""
        return try {
            partialAdapter.fromJson(jsonStr)?.partial?.trim().orEmpty()
        } catch (_: Exception) {
            try {
                JSONObject(jsonStr).optString("partial", "").trim()
            } catch (_: Exception) {
                ""
            }
        }
    }

    override fun release() {
        try {
            activeRecognizer?.close()
        } catch (_: Exception) {}
        activeRecognizer = null

        try {
            loadedModel?.close()
        } catch (_: Exception) {}
        loadedModel = null
        loadedModelPath = null
        Log.d(TAG, "VoskEngine liberado completamente.")
    }
}
