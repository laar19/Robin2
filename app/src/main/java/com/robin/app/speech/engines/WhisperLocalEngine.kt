package com.robin.app.speech.engines

import android.content.Context
import android.util.Log
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineWhisperModelConfig
import com.robin.app.audio.WavReader
import com.robin.app.audio.WhisperAudioChunker
import com.robin.app.speech.MemoryUtils
import com.robin.app.speech.ModelDownloadManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

/**
 * WhisperLocalEngine:
 * Full offline, on-device Whisper Speech-to-Text powered by sherpa-onnx (1.13.8).
 * - Non-streaming: transcribes audio files in <= 28 s chunks cut at the quietest point
 *   in the last 5 s of each window, so long dictations and 5-minute imported segments
 *   are transcribed completely without loading the entire WAV into memory.
 * - Uses assetManager = null because models live in filesDir with absolute paths.
 * - Validates every model file exists and is non-empty before constructing native objects.
 */
class WhisperLocalEngine(
    private val context: Context
) : SttEngine {

    companion object {
        private const val TAG = "WhisperLocalEngine"
        const val MODEL_ID = "whisper_tiny"

        /**
         * Verifies all required Whisper model files exist, are regular files, and are non-empty.
         */
        internal fun validateModelFiles(dir: File, uiLanguage: String = "es"): Triple<File, File, File> {
            val isEn = uiLanguage.equals("en", ignoreCase = true)
            if (!dir.exists() || !dir.isDirectory) {
                throw IllegalStateException(
                    if (isEn) "Invalid Whisper model directory: ${dir.absolutePath}"
                    else "Carpeta de modelo Whisper inválida: ${dir.absolutePath}"
                )
            }

            fun requireNonEmpty(vararg candidates: File, label: String): File {
                val found = candidates.firstOrNull { it.exists() && it.isFile }
                    ?: throw IllegalStateException(
                        if (isEn) "Missing file $label in ${dir.absolutePath}"
                        else "No se encontró archivo $label en ${dir.absolutePath}"
                    )
                if (found.length() <= 0L) {
                    throw IllegalStateException(
                        if (isEn) "File $label is empty: ${found.absolutePath}"
                        else "Archivo $label está vacío: ${found.absolutePath}"
                    )
                }
                return found
            }

            val encoderFile = requireNonEmpty(
                File(dir, "tiny-encoder.int8.onnx"),
                File(dir, "tiny-encoder.onnx"),
                label = "encoder"
            )
            val decoderFile = requireNonEmpty(
                File(dir, "tiny-decoder.int8.onnx"),
                File(dir, "tiny-decoder.onnx"),
                label = "decoder"
            )
            val tokensFile = requireNonEmpty(
                File(dir, "tiny-tokens.txt"),
                label = "tiny-tokens.txt"
            )
            return Triple(encoderFile, decoderFile, tokensFile)
        }
    }

    internal var uiLanguage: String = "es"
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

        if (File(baseDir, "tiny-tokens.txt").exists()) return baseDir

        baseDir.listFiles()?.forEach { sub ->
            if (sub.isDirectory && File(sub, "tiny-tokens.txt").exists()) {
                return sub
            }
        }

        return baseDir
    }

    private suspend fun getOrCreateRecognizer(lang: String): OfflineRecognizer = mutex.withLock {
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
            ?: throw IllegalStateException(
                if (uiLanguage.equals("en", ignoreCase = true)) {
                    "Whisper Tiny model is not installed. Please download it in Settings."
                } else {
                    "Modelo Whisper Tiny no está instalado. Por favor descárgalo en Ajustes."
                }
            )

        val (encoderFile, decoderFile, tokensFile) = validateModelFiles(dir, uiLanguage)

        val whisperLang = when (com.robin.app.data.normalizeAudioLanguage(lang)) {
            "en" -> "en"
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

        // MUST pass assetManager = null for absolute filesystem paths under filesDir.
        // Passing context.assets causes sherpa-onnx to exit(-1) when opening absolute paths as assets.
        val recognizer = OfflineRecognizer(assetManager = null, config = recognizerConfig)
        cachedRecognizer = recognizer
        cachedLanguage = lang
        recognizer
    }

    override suspend fun transcribe(file: File, lang: String): Result<String> = withContext(Dispatchers.IO) {
        val isEn = uiLanguage.equals("en", ignoreCase = true)
        if (!file.exists() || file.length() <= 12L) {
            return@withContext Result.failure(
                IllegalArgumentException(
                    if (isEn) "Audio file is empty or does not exist"
                    else "Archivo de audio vacío o inexistente"
                )
            )
        }

        try {
            val recognizer = getOrCreateRecognizer(lang)
            val coroutineCtx = currentCoroutineContext()
            val transcriptParts = mutableListOf<String>()

            WavReader.openFloatSampleStream(file, uiLanguage).use { sampleStream ->
                val sampleRate = sampleStream.header.sampleRate
                if (sampleStream.header.dataSizeBytes <= 0L) {
                    return@withContext Result.failure(
                        IllegalArgumentException(
                            if (isEn) "The WAV file contains no audio samples"
                            else "El archivo WAV no contiene muestras de audio"
                        )
                    )
                }

                WhisperAudioChunker.forEachChunk(
                    sampleRate = sampleRate,
                    maxChunkSeconds = WhisperAudioChunker.MAX_CHUNK_SECONDS,
                    searchWindowSeconds = WhisperAudioChunker.SILENCE_SEARCH_SECONDS,
                    readSamples = { buf, off, max -> sampleStream.readMonoSamples(buf, off, max) },
                    isCancelled = { false }
                ) { chunkSamples ->
                    coroutineCtx.ensureActive()
                    val stream = recognizer.createStream()
                    try {
                        stream.acceptWaveform(chunkSamples, sampleRate)
                        coroutineCtx.ensureActive()
                        recognizer.decode(stream)
                        val chunkText = recognizer.getResult(stream).text.trim()
                        if (chunkText.isNotEmpty()) {
                            transcriptParts.add(chunkText)
                        }
                    } finally {
                        stream.release()
                    }
                }
            }

            Result.success(transcriptParts.joinToString(" "))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Error transcribiendo con Whisper Local", e)
            Result.failure(e)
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
