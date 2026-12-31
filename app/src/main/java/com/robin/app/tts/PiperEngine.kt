package com.robin.app.tts

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.net.Uri
import android.util.Log
import androidx.core.content.FileProvider
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig
import com.robin.app.audio.WavReader
import com.robin.app.speech.MemoryUtils
import com.robin.app.speech.ModelDownloadManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/**
 * PiperEngine:
 * Real on-device neural Text-to-Speech powered by sherpa-onnx 1.13.8 (with espeak-ng built in).
 *
 * Requirements fulfilled:
 * - Passes assetManager = null because models live in filesDir with absolute paths.
 * - Validates model .onnx, tokens.txt, and non-empty espeak-ng-data before native init.
 * - Treats 0 samples or sampleRate <= 0 as an error without writing empty cache files.
 * - Chunk-aware WAV parsing via WavReader.
 * - LRU disk cache in cacheDir/piper_cache/ (max 50 MB), key = hash(text + voice + speed).
 */
class PiperEngine(
    private val context: Context
) {

    data class SynthesisResult(
        val samples: FloatArray,
        val sampleRate: Int,
        val saveTo: (File) -> Boolean
    )

    companion object {
        private const val TAG = "PiperEngine"
        private const val MAX_CACHE_SIZE_BYTES = 50L * 1024L * 1024L // 50 MB LRU Limit

        /**
         * Verifies all required Piper model files exist and are non-empty.
         */
        internal fun validateModelFiles(dir: File): Triple<File, File, File> {
            if (!dir.exists() || !dir.isDirectory) {
                throw IllegalStateException("Carpeta de modelo Piper inválida: ${dir.absolutePath}")
            }

            val onnxFile = dir.listFiles()?.firstOrNull { it.isFile && it.name.endsWith(".onnx") }
                ?: throw IllegalStateException("No se encontró archivo .onnx en ${dir.absolutePath}")
            if (onnxFile.length() <= 0L) {
                throw IllegalStateException("Archivo .onnx está vacío: ${onnxFile.absolutePath}")
            }

            val tokensFile = File(dir, "tokens.txt")
            if (!tokensFile.exists() || !tokensFile.isFile || tokensFile.length() <= 0L) {
                throw IllegalStateException("No se encontró tokens.txt válido en ${dir.absolutePath}")
            }

            val dataDir = File(dir, "espeak-ng-data")
            if (!dataDir.exists() || !dataDir.isDirectory || !hasNonEmptyFile(dataDir)) {
                throw IllegalStateException("No se encontró carpeta espeak-ng-data válida en ${dir.absolutePath}")
            }

            return Triple(onnxFile, tokensFile, dataDir)
        }

        private fun hasNonEmptyFile(dir: File): Boolean {
            val entries = dir.listFiles() ?: return false
            for (entry in entries) {
                if (entry.isFile && entry.length() > 0L) return true
                if (entry.isDirectory && hasNonEmptyFile(entry)) return true
            }
            return false
        }

        internal fun validateGeneratedAudio(samples: FloatArray, sampleRate: Int) {
            if (samples.isEmpty() || sampleRate <= 0) {
                throw IllegalStateException(
                    "Piper no generó audio válido (muestras=${samples.size}, sampleRate=$sampleRate)."
                )
            }
        }
    }

    internal var synthesizerOverride: (suspend (text: String, voiceId: String, speed: Float) -> SynthesisResult)? = null
    internal var audioPlayerOverride: (suspend (samples: FloatArray, sampleRate: Int) -> Unit)? = null

    private val mutex = Mutex()
    private var cachedTts: OfflineTts? = null
    private var cachedVoiceId: String? = null

    // Playback state
    private var currentAudioTrack: AudioTrack? = null
    private val playbackMutex = Any()

    // State flows for UI observing
    private val _isGenerating = MutableStateFlow(false)
    val isGenerating: StateFlow<Boolean> = _isGenerating.asStateFlow()

    private val _isPlaying = MutableStateFlow(false)
    val isPlaying: StateFlow<Boolean> = _isPlaying.asStateFlow()

    private val _lastGeneratedAudioFile = MutableStateFlow<File?>(null)
    val lastGeneratedAudioFile: StateFlow<File?> = _lastGeneratedAudioFile.asStateFlow()

    private val cacheDir: File by lazy {
        File(context.cacheDir, "piper_cache").apply { mkdirs() }
    }

    fun isAvailable(language: String): Boolean {
        val modelId = getModelIdForLanguage(language)
        return ModelDownloadManager.isModelDownloaded(context, modelId)
    }

    fun getModelIdForLanguage(language: String): String {
        return when (com.robin.app.data.normalizeAudioLanguage(language)) {
            "en" -> ModelDownloadManager.PIPER_EN
            else -> ModelDownloadManager.PIPER_ES
        }
    }

    fun resolveModelDir(modelId: String): File? {
        val baseDir = File(context.filesDir, "speech_models/$modelId")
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

        baseDir.listFiles()?.forEach { file ->
            if (file.isFile && file.name.endsWith(".onnx")) return baseDir
        }

        baseDir.listFiles()?.forEach { sub ->
            if (sub.isDirectory) {
                sub.listFiles()?.forEach { f ->
                    if (f.isFile && f.name.endsWith(".onnx")) return sub
                }
            }
        }

        return baseDir
    }

    private suspend fun getOrCreateTts(voiceId: String): OfflineTts = mutex.withLock {
        val mem = MemoryUtils.checkMemory(context)
        if (mem.isLowMemory) {
            Log.w(TAG, "Inicializando Piper con memoria baja: ${mem.availableRamMb} MB libres.")
        }

        if (cachedTts != null && cachedVoiceId == voiceId) {
            return cachedTts!!
        }

        cachedTts?.release()
        cachedTts = null

        val dir = resolveModelDir(voiceId)
            ?: throw IllegalStateException("Modelo Piper '$voiceId' no está instalado. Por favor descárgalo en Ajustes.")

        val (onnxFile, tokensFile, dataDir) = validateModelFiles(dir)

        Log.i(TAG, "Inicializando Piper TTS con modelo: ${onnxFile.name}, dataDir: ${dataDir.absolutePath}")

        val vitsConfig = OfflineTtsVitsModelConfig(
            model = onnxFile.absolutePath,
            lexicon = "",
            tokens = tokensFile.absolutePath,
            dataDir = dataDir.absolutePath,
            dictDir = "",
            noiseScale = 0.667f,
            noiseScaleW = 0.8f,
            lengthScale = 1.0f
        )

        val modelConfig = OfflineTtsModelConfig().apply {
            this.vits = vitsConfig
            this.numThreads = 2
            this.debug = false
            this.provider = "cpu"
        }

        val ttsConfig = OfflineTtsConfig(
            model = modelConfig,
            ruleFsts = "",
            ruleFars = "",
            maxNumSentences = 1,
            silenceScale = 0.2f
        )

        // MUST pass assetManager = null for absolute filesystem paths under filesDir.
        // Passing context.assets causes sherpa-onnx to exit(-1) when opening absolute paths as assets.
        val tts = OfflineTts(assetManager = null, config = ttsConfig)
        cachedTts = tts
        cachedVoiceId = voiceId
        tts
    }

    private suspend fun synthesize(text: String, voiceId: String, speed: Float): SynthesisResult {
        synthesizerOverride?.let { return it(text, voiceId, speed) }
        val tts = getOrCreateTts(voiceId)
        val generatedAudio = tts.generate(text, 0, speed.coerceIn(0.5f, 2.0f))
        return SynthesisResult(
            samples = generatedAudio.samples,
            sampleRate = generatedAudio.sampleRate,
            saveTo = { target -> generatedAudio.save(target.absolutePath) }
        )
    }

    private fun persistSynthesisToCache(synthesis: SynthesisResult, tempWav: File, cachedWav: File) {
        validateGeneratedAudio(synthesis.samples, synthesis.sampleRate)
        if (tempWav.exists()) tempWav.delete()
        val saved = synthesis.saveTo(tempWav)
        if (!saved || !tempWav.exists() || tempWav.length() <= 44L) {
            tempWav.delete()
            throw IllegalStateException("No se pudo guardar el audio WAV generado por Piper.")
        }
        // Sanity check that the saved file is actually a readable non-empty WAV
        val header = WavReader.parseWavHeader(tempWav)
        if (header.sampleRate <= 0 || header.dataSizeBytes <= 0L) {
            tempWav.delete()
            throw IllegalStateException("El archivo WAV guardado por Piper está vacío o es inválido.")
        }
        if (!tempWav.renameTo(cachedWav)) {
            tempWav.copyTo(cachedWav, overwrite = true)
            tempWav.delete()
        }
    }

    suspend fun speak(
        text: String,
        language: String,
        speechRate: Float = 1.0f
    ): Result<File> = withContext(Dispatchers.Default) {
        val trimmed = text.trim()
        if (trimmed.isBlank()) {
            return@withContext Result.failure(IllegalArgumentException("El texto para sintetizar está vacío"))
        }

        val voiceId = getModelIdForLanguage(language)
        val cacheKey = calculateCacheKey(trimmed, voiceId, speechRate)
        val cachedWav = File(cacheDir, "$cacheKey.wav")
        val tempWav = File(cacheDir, "$cacheKey.part")

        stopPlayback()

        try {
            _isGenerating.value = true

            val targetFile: File
            val sampleRate: Int
            val samples: FloatArray

            val validCache = if (cachedWav.exists() && cachedWav.length() > 44L) {
                try {
                    val wavData = WavReader.readWavSamples(cachedWav)
                    if (wavData.first.isNotEmpty() && wavData.second > 0) wavData else null
                } catch (_: Exception) {
                    cachedWav.delete()
                    null
                }
            } else {
                null
            }

            if (validCache != null) {
                Log.d(TAG, "Piper cache hit para clave $cacheKey")
                cachedWav.setLastModified(System.currentTimeMillis())
                targetFile = cachedWav
                samples = validCache.first
                sampleRate = validCache.second
            } else {
                Log.d(TAG, "Piper cache miss. Generando audio con sherpa-onnx en Dispatchers.Default...")
                val synthesis = synthesize(trimmed, voiceId, speechRate)
                validateGeneratedAudio(synthesis.samples, synthesis.sampleRate)
                persistSynthesisToCache(synthesis, tempWav, cachedWav)
                samples = synthesis.samples
                sampleRate = synthesis.sampleRate
                targetFile = cachedWav
                enforceLruCacheLimit()
            }

            _lastGeneratedAudioFile.value = targetFile
            _isGenerating.value = false

            // Do not start playback if the coroutine was cancelled while generating.
            kotlinx.coroutines.currentCoroutineContext().ensureActive()

            val player = audioPlayerOverride
            if (player != null) {
                _isPlaying.value = true
                try {
                    player(samples, sampleRate)
                } finally {
                    _isPlaying.value = false
                }
            } else {
                playFloatSamples(samples, sampleRate)
            }

            Result.success(targetFile)
        } catch (e: CancellationException) {
            tempWav.delete()
            _isGenerating.value = false
            _isPlaying.value = false
            throw e
        } catch (e: Exception) {
            tempWav.delete()
            _isGenerating.value = false
            _isPlaying.value = false
            Log.e(TAG, "Error sintetizando con Piper", e)
            Result.failure(e)
        }
    }

    suspend fun generateWav(
        text: String,
        language: String,
        speechRate: Float = 1.0f
    ): Result<File> = withContext(Dispatchers.Default) {
        val trimmed = text.trim()
        if (trimmed.isBlank()) {
            return@withContext Result.failure(IllegalArgumentException("Texto vacío"))
        }

        val voiceId = getModelIdForLanguage(language)
        val cacheKey = calculateCacheKey(trimmed, voiceId, speechRate)
        val cachedWav = File(cacheDir, "$cacheKey.wav")
        val tempWav = File(cacheDir, "$cacheKey.part")

        if (cachedWav.exists() && cachedWav.length() > 44L) {
            val validHeader = try {
                val h = WavReader.parseWavHeader(cachedWav)
                h.sampleRate > 0 && h.dataSizeBytes > 0L
            } catch (_: Exception) {
                false
            }
            if (validHeader) {
                cachedWav.setLastModified(System.currentTimeMillis())
                _lastGeneratedAudioFile.value = cachedWav
                return@withContext Result.success(cachedWav)
            } else {
                cachedWav.delete()
            }
        }

        try {
            _isGenerating.value = true
            val synthesis = synthesize(trimmed, voiceId, speechRate)
            validateGeneratedAudio(synthesis.samples, synthesis.sampleRate)
            persistSynthesisToCache(synthesis, tempWav, cachedWav)
            enforceLruCacheLimit()

            _lastGeneratedAudioFile.value = cachedWav
            _isGenerating.value = false
            Result.success(cachedWav)
        } catch (e: CancellationException) {
            tempWav.delete()
            _isGenerating.value = false
            throw e
        } catch (e: Exception) {
            tempWav.delete()
            _isGenerating.value = false
            Log.e(TAG, "Error en generateWav", e)
            Result.failure(e)
        }
    }

    private suspend fun playFloatSamples(samples: FloatArray, sampleRate: Int) = withContext(Dispatchers.IO) {
        stopPlayback()

        val minBufferSize = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_FLOAT
        )

        val bufferSize = (samples.size * 4).coerceAtLeast(minBufferSize)

        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                    .build()
            )
            .setBufferSizeInBytes(bufferSize)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()

        synchronized(playbackMutex) {
            currentAudioTrack = track
        }

        try {
            _isPlaying.value = true
            track.play()

            var offset = 0
            val chunkSize = 2048
            while (offset < samples.size && _isPlaying.value) {
                val toWrite = (samples.size - offset).coerceAtMost(chunkSize)
                val written = track.write(samples, offset, toWrite, AudioTrack.WRITE_BLOCKING)
                if (written < 0) {
                    Log.w(TAG, "Error escribiendo en AudioTrack: $written")
                    break
                }
                offset += toWrite
            }

            Thread.sleep(150)
        } catch (e: Exception) {
            Log.w(TAG, "Error durante reproducción AudioTrack", e)
        } finally {
            synchronized(playbackMutex) {
                try {
                    track.stop()
                    track.release()
                } catch (_: Exception) {}
                if (currentAudioTrack === track) {
                    currentAudioTrack = null
                }
            }
            _isPlaying.value = false
        }
    }

    fun stopPlayback() {
        synchronized(playbackMutex) {
            try {
                currentAudioTrack?.pause()
                currentAudioTrack?.flush()
                currentAudioTrack?.stop()
                currentAudioTrack?.release()
            } catch (_: Exception) {}
            currentAudioTrack = null
        }
        _isPlaying.value = false
    }

    fun calculateCacheKey(text: String, voice: String, speed: Float): String {
        val input = "${voice.lowercase().trim()}_${"%.2f".format(speed)}_${text.trim()}"
        val digest = MessageDigest.getInstance("SHA-256")
        val hash = digest.digest(input.toByteArray(Charsets.UTF_8))
        return hash.joinToString("") { "%02x".format(it) }
    }

    fun enforceLruCacheLimit(maxBytes: Long = MAX_CACHE_SIZE_BYTES) {
        try {
            val files = cacheDir.listFiles()?.filter { it.isFile } ?: return
            var totalBytes = files.sumOf { it.length() }

            if (totalBytes <= maxBytes) return

            val sorted = files.sortedBy { it.lastModified() }
            for (f in sorted) {
                val len = f.length()
                if (f.delete()) {
                    totalBytes -= len
                    Log.d(TAG, "Cache LRU Piper desalojó: ${f.name} ($len bytes)")
                }
                if (totalBytes <= maxBytes) break
            }
        } catch (e: Exception) {
            Log.w(TAG, "Error limpiando cache LRU de Piper", e)
        }
    }

    fun shareAudio(context: Context, wavFile: File, title: String = "Compartir audio sintetizado") {
        if (!wavFile.exists()) return

        val uri: Uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            wavFile
        )

        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "audio/wav"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }

        val chooser = Intent.createChooser(intent, title).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(chooser)
    }

    fun release() {
        stopPlayback()
        try {
            cachedTts?.release()
        } catch (e: Exception) {
            Log.w(TAG, "Error liberando OfflineTts", e)
        }
        cachedTts = null
        cachedVoiceId = null
    }
}
