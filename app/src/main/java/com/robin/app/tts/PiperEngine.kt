package com.robin.app.tts

import android.app.Application
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.net.Uri
import android.util.Log
import androidx.core.content.FileProvider
import com.k2fsa.sherpa.onnx.GeneratedAudio
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig
import com.robin.app.speech.MemoryUtils
import com.robin.app.speech.ModelDownloadManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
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
 * Real on-device neural Text-to-Speech powered by sherpa-onnx (VITS/Piper architecture).
 *
 * Requirements fulfilled:
 * - Piper generates PCM; plays with AudioTrack with speed support.
 * - Runs synthesis on Dispatchers.Default and exposes isGenerating state ("Generando...").
 * - LRU disk cache in cacheDir/piper_cache/ (max 50 MB), key = hash(text + voice + speed).
 * - "Exportar audio" (WAV) and Android Share support via FileProvider.
 * - Memory check before loading models with MemoryUtils.
 */
class PiperEngine(
    private val context: Context
) {

    companion object {
        private const val TAG = "PiperEngine"
        private const val MAX_CACHE_SIZE_BYTES = 50L * 1024L * 1024L // 50 MB LRU Limit
    }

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

    /**
     * Cache directory for Piper synthesized audio files.
     */
    private val cacheDir: File by lazy {
        File(context.cacheDir, "piper_cache").apply { mkdirs() }
    }

    /**
     * Determines whether the Piper model for the specified language is installed.
     */
    fun isAvailable(language: String): Boolean {
        val modelId = getModelIdForLanguage(language)
        return ModelDownloadManager.isModelDownloaded(context, modelId)
    }

    fun getModelIdForLanguage(language: String): String {
        return when (language.lowercase()) {
            "en" -> ModelDownloadManager.PIPER_EN
            else -> ModelDownloadManager.PIPER_ES
        }
    }

    /**
     * Resolves the extracted directory for the downloaded Piper model.
     */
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

        // Direct search for .onnx file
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

    /**
     * Initializes or retrieves cached OfflineTts for the given voice.
     */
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

        // Find .onnx model
        val onnxFile = dir.listFiles()?.firstOrNull { it.isFile && it.name.endsWith(".onnx") }
            ?: throw IllegalStateException("No se encontró archivo .onnx en ${dir.absolutePath}")

        // Find tokens.txt
        val tokensFile = File(dir, "tokens.txt").takeIf { it.exists() }
            ?: throw IllegalStateException("No se encontró tokens.txt en ${dir.absolutePath}")

        // Find espeak-ng-data directory
        val dataDir = File(dir, "espeak-ng-data").takeIf { it.exists() && it.isDirectory }
            ?: throw IllegalStateException("No se encontró carpeta espeak-ng-data en ${dir.absolutePath}")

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

        val tts = OfflineTts(context.assets, ttsConfig)
        cachedTts = tts
        cachedVoiceId = voiceId
        tts
    }

    /**
     * Synthesizes text with Piper, caching result to LRU disk storage and playing via AudioTrack.
     */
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

        stopPlayback()

        try {
            _isGenerating.value = true

            val targetFile: File
            val sampleRate: Int
            val samples: FloatArray

            if (cachedWav.exists() && cachedWav.length() > 44L) {
                Log.d(TAG, "Piper cache hit para clave $cacheKey")
                cachedWav.setLastModified(System.currentTimeMillis())
                targetFile = cachedWav
                // Read WAV to play
                val wavData = readWavSamples(cachedWav)
                samples = wavData.first
                sampleRate = wavData.second
            } else {
                Log.d(TAG, "Piper cache miss. Generando audio con sherpa-onnx en Dispatchers.Default...")
                val tts = getOrCreateTts(voiceId)

                // Synthesize (sid = 0, speed = speechRate)
                val generatedAudio = tts.generate(trimmed, 0, speechRate.coerceIn(0.5f, 2.0f))
                samples = generatedAudio.samples
                sampleRate = generatedAudio.sampleRate

                if (samples.isEmpty()) {
                    throw IllegalStateException("Piper no generó muestras de audio.")
                }

                // Save to cache file
                val tempWav = File(cacheDir, "$cacheKey.part")
                generatedAudio.save(tempWav.absolutePath)
                if (tempWav.exists() && tempWav.length() > 44L) {
                    tempWav.renameTo(cachedWav)
                }

                targetFile = cachedWav
                enforceLruCacheLimit()
            }

            _lastGeneratedAudioFile.value = targetFile
            _isGenerating.value = false

            // Play generated PCM via AudioTrack
            playFloatSamples(samples, sampleRate)

            Result.success(targetFile)
        } catch (e: CancellationException) {
            _isGenerating.value = false
            _isPlaying.value = false
            throw e
        } catch (e: Exception) {
            _isGenerating.value = false
            _isPlaying.value = false
            Log.e(TAG, "Error sintetizando con Piper", e)
            Result.failure(e)
        }
    }

    /**
     * Generates or retrieves the cached WAV without auto-playing.
     */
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

        if (cachedWav.exists() && cachedWav.length() > 44L) {
            cachedWav.setLastModified(System.currentTimeMillis())
            _lastGeneratedAudioFile.value = cachedWav
            return@withContext Result.success(cachedWav)
        }

        try {
            _isGenerating.value = true
            val tts = getOrCreateTts(voiceId)
            val audio = tts.generate(trimmed, 0, speechRate.coerceIn(0.5f, 2.0f))
            if (audio.samples.isEmpty()) {
                throw IllegalStateException("Audio vacío generado por Piper")
            }

            val temp = File(cacheDir, "$cacheKey.part")
            audio.save(temp.absolutePath)
            if (temp.exists() && temp.length() > 44L) {
                temp.renameTo(cachedWav)
            }
            enforceLruCacheLimit()

            _lastGeneratedAudioFile.value = cachedWav
            _isGenerating.value = false
            Result.success(cachedWav)
        } catch (e: Exception) {
            _isGenerating.value = false
            Log.e(TAG, "Error en generateWav", e)
            Result.failure(e)
        }
    }

    /**
     * Plays normalized float samples via Android AudioTrack.
     */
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

            // Wait until remaining samples drain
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

    /**
     * Reads a WAV file and returns FloatArray and sampleRate.
     */
    private fun readWavSamples(wavFile: File): Pair<FloatArray, Int> {
        java.io.FileInputStream(wavFile).use { fis ->
            val header = ByteArray(44)
            fis.read(header)
            val byteBuffer = java.nio.ByteBuffer.wrap(header).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            val sampleRate = byteBuffer.getInt(24).coerceAtLeast(8000)

            val pcmBytes = fis.readBytes()
            val shortCount = pcmBytes.size / 2
            val shortBuffer = java.nio.ByteBuffer.wrap(pcmBytes).order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            val floatSamples = FloatArray(shortCount)

            for (i in 0 until shortCount) {
                floatSamples[i] = shortBuffer.get(i) / 32768.0f
            }

            return Pair(floatSamples, sampleRate)
        }
    }

    /**
     * Calculates deterministic cache key: SHA-256 of text + voice + speed.
     */
    fun calculateCacheKey(text: String, voice: String, speed: Float): String {
        val input = "${voice.lowercase().trim()}_${"%.2f".format(speed)}_${text.trim()}"
        val digest = MessageDigest.getInstance("SHA-256")
        val hash = digest.digest(input.toByteArray(Charsets.UTF_8))
        return hash.joinToString("") { "%02x".format(it) }
    }

    /**
     * Enforces the 50 MB LRU disk cache limit by removing oldest files.
     */
    fun enforceLruCacheLimit(maxBytes: Long = MAX_CACHE_SIZE_BYTES) {
        try {
            val files = cacheDir.listFiles()?.filter { it.isFile } ?: return
            var totalBytes = files.sumOf { it.length() }

            if (totalBytes <= maxBytes) return

            // Sort oldest accessed/modified first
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

    /**
     * Exports and shares the provided WAV file via Android Intent.
     */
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

    /**
     * Releases native Piper TTS resources.
     */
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
