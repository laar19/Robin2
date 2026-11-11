package com.robin.app.speech.engines

import android.content.Context
import android.util.Log
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineWhisperModelConfig
import com.robin.app.speech.MemoryUtils
import com.robin.app.speech.ModelDownloadManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * WhisperLocalEngine:
 * Full offline, on-device Whisper Speech-to-Text powered by sherpa-onnx.
 * - Non-streaming: performs full-file transcription via transcribe(file, lang).
 * - Checks available device RAM using MemoryUtils before loading models.
 * - Caches OfflineRecognizer and cleans up native resources on release().
 */
class WhisperLocalEngine(
    private val context: Context
) : SttEngine {

    companion object {
        private const val TAG = "WhisperLocalEngine"
        const val MODEL_ID = "whisper_tiny"
    }

    override val id: String = "whisper_cpp" // Matches UI engine key
    override val displayName: String = "Whisper Local (Offline)"

    override fun supportsStreaming(): Boolean = false

    private val mutex = Mutex()
    private var cachedRecognizer: OfflineRecognizer? = null
    private var cachedLanguage: String? = null

    override fun isAvailable(context: Context, lang: String): Boolean {
        return ModelDownloadManager.isModelDownloaded(context, MODEL_ID)
    }

    fun isAvailable(lang: String): Boolean = isAvailable(context, lang)

    /**
     * Resolves directory containing tiny-encoder.onnx, tiny-decoder.onnx, and tiny-tokens.txt.
     */
    fun resolveModelDir(): File? {
        val baseDir = File(context.filesDir, "speech_models/$MODEL_ID")
        if (!baseDir.exists()) return null

        val marker = File(baseDir, "installed.json")
        if (marker.exists()) {
            try {
                val json = JSONObject(marker.readText())
                val extracted = json.optString("extractedDir", "")
                if (extracted.isNotBlank()) {
                    val candidate = File(baseDir, extracted)
                    if (candidate.exists() && candidate.isDirectory) {
                        return candidate
                    }
                }
            } catch (_: Exception) {}
        }

        // Direct search
        if (File(baseDir, "tiny-tokens.txt").exists()) return baseDir

        baseDir.listFiles()?.forEach { sub ->
            if (sub.isDirectory && File(sub, "tiny-tokens.txt").exists()) {
                return sub
            }
        }

        return baseDir
    }

    private suspend fun getOrCreateRecognizer(lang: String): OfflineRecognizer = mutex.withLock {
        // Inspect device RAM status
        val mem = MemoryUtils.checkMemory(context)
        if (mem.isLowMemory) {
            Log.w(TAG, "Cargando Whisper con memoria baja: ${mem.availableRamMb} MB libres.")
        }

        if (cachedRecognizer != null && cachedLanguage == lang) {
            return cachedRecognizer!!
        }

        cachedRecognizer?.release()
        cachedRecognizer = null

        val dir = resolveModelDir()
            ?: throw IllegalStateException("Modelo Whisper Tiny no está instalado. Por favor descárgalo en Ajustes.")

        val encoderFile = File(dir, "tiny-encoder.int8.onnx").takeIf { it.exists() }
            ?: File(dir, "tiny-encoder.onnx").takeIf { it.exists() }
            ?: throw IllegalStateException("No se encontró archivo encoder en ${dir.absolutePath}")

        val decoderFile = File(dir, "tiny-decoder.int8.onnx").takeIf { it.exists() }
            ?: File(dir, "tiny-decoder.onnx").takeIf { it.exists() }
            ?: throw IllegalStateException("No se encontró archivo decoder en ${dir.absolutePath}")

        val tokensFile = File(dir, "tiny-tokens.txt").takeIf { it.exists() }
            ?: throw IllegalStateException("No se encontró archivo tiny-tokens.txt en ${dir.absolutePath}")

        val whisperLang = when (lang.lowercase()) {
            "en" -> "en"
            "es" -> "es"
            "pt" -> "pt"
            "fr" -> "fr"
            "de" -> "de"
            else -> "es"
        }

        Log.i(TAG, "Inicializando OfflineRecognizer con encoder: ${encoderFile.name}, decoder: ${decoderFile.name}, idioma: $whisperLang")

        val whisperConfig = OfflineWhisperModelConfig(
            encoder = encoderFile.absolutePath,
            decoder = decoderFile.absolutePath,
            language = whisperLang,
            task = "transcribe",
            tailPaddings = -1
        )

        val modelConfig = OfflineModelConfig(
            whisper = whisperConfig,
            tokens = tokensFile.absolutePath,
            numThreads = 2,
            debug = false,
            provider = "cpu"
        )

        val recognizerConfig = OfflineRecognizerConfig(
            modelConfig = modelConfig,
            decodingMethod = "greedy_search"
        )

        val recognizer = OfflineRecognizer(context.assets, recognizerConfig)
        cachedRecognizer = recognizer
        cachedLanguage = lang
        recognizer
    }

    override suspend fun transcribe(file: File, lang: String): Result<String> = withContext(Dispatchers.IO) {
        if (!file.exists() || file.length() <= 44L) {
            return@withContext Result.failure(IllegalArgumentException("Archivo de audio vacío o inexistente"))
        }

        try {
            val recognizer = getOrCreateRecognizer(lang)

            // Read WAV samples
            val (samples, sampleRate) = readWavSamples(file)

            val stream = recognizer.createStream()
            stream.acceptWaveform(samples, sampleRate)
            recognizer.decode(stream)

            val result = recognizer.getResult(stream)
            val text = result.text.trim()

            stream.release()

            Result.success(text)
        } catch (e: Exception) {
            Log.e(TAG, "Error transcribiendo con Whisper Local", e)
            Result.failure(e)
        }
    }

    /**
     * Reads 16-bit PCM WAV file and converts samples to normalized FloatArray (-1.0f .. 1.0f).
     */
    private fun readWavSamples(wavFile: File): Pair<FloatArray, Int> {
        FileInputStream(wavFile).use { fis ->
            val header = ByteArray(44)
            fis.read(header)

            val byteBuffer = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
            val sampleRate = byteBuffer.getInt(24).coerceAtLeast(8000)

            val pcmBytes = fis.readBytes()
            val shortCount = pcmBytes.size / 2
            val shortBuffer = ByteBuffer.wrap(pcmBytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            val floatSamples = FloatArray(shortCount)

            for (i in 0 until shortCount) {
                floatSamples[i] = shortBuffer.get(i) / 32768.0f
            }

            return Pair(floatSamples, sampleRate)
        }
    }

    override fun release() {
        try {
            cachedRecognizer?.release()
        } catch (e: Exception) {
            Log.w(TAG, "Error liberando OfflineRecognizer", e)
        }
        cachedRecognizer = null
        cachedLanguage = null
    }
}
