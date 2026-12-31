package com.robin.app.speech.engines

import android.content.Context
import android.util.Log
import com.robin.app.speech.ModelDownloadManager
import com.robin.app.speech.SttStatus
import com.squareup.moshi.Json
import com.squareup.moshi.JsonClass
import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import com.robin.app.audio.WavReader
import java.io.File

@JsonClass(generateAdapter = true)
data class VoskTextResult(
    @Json(name = "text") val text: String? = null
)

@JsonClass(generateAdapter = true)
data class VoskPartialResult(
    @Json(name = "partial") val partial: String? = null
)

/**
 * Abstraction over Vosk's native Recognizer so streaming buffer queueing, closing safety,
 * and PCM replay can be verified in unit tests without native .so libs.
 */
interface VoskSession {
    val isClosed: Boolean
    fun acceptWaveForm(data: ShortArray, length: Int): Boolean
    fun acceptWaveFormBytes(data: ByteArray, length: Int): Boolean
    fun getResultJson(): String
    fun getPartialResultJson(): String
    fun getFinalResultJson(): String
    fun close()
}

private class RealVoskSession(private val recognizer: Recognizer) : VoskSession {
    @Volatile
    override var isClosed: Boolean = false
        private set

    override fun acceptWaveForm(data: ShortArray, length: Int): Boolean {
        if (isClosed) return false
        return recognizer.acceptWaveForm(data, length)
    }

    override fun acceptWaveFormBytes(data: ByteArray, length: Int): Boolean {
        if (isClosed) return false
        return recognizer.acceptWaveForm(data, length)
    }

    override fun getResultJson(): String = if (isClosed) "" else recognizer.result.orEmpty()

    override fun getPartialResultJson(): String = if (isClosed) "" else recognizer.partialResult.orEmpty()

    override fun getFinalResultJson(): String = if (isClosed) "" else recognizer.finalResult.orEmpty()

    override fun close() {
        if (!isClosed) {
            isClosed = true
            try {
                recognizer.close()
            } catch (_: Exception) {}
        }
    }
}

/**
 * VoskEngine:
 * Full offline on-device Speech-to-Text engine powered by Vosk (Kaldi-based neural acoustic models).
 * - Loads model once on Dispatchers.IO, cached until engine switch or ViewModel release.
 * - Queues PCM buffers while the model/Recognizer loads so early speech is never dropped.
 * - Thread-safe locking prevents onPcmBuffer from accessing a closed Recognizer.
 * - Single-file transcription via transcribe(file, lang) and transcribeFile(wav, lang).
 * - Moshi JSON parsing.
 */
class VoskEngine @JvmOverloads constructor(
    private val context: Context,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val sessionFactory: (suspend (lang: String) -> VoskSession)? = null
) : SttEngine {

    companion object {
        private const val TAG = "VoskEngine"
        private const val SAMPLE_RATE = 16000.0f
        private const val MAX_PENDING_PCM_SAMPLES = 16000 * 30 // up to 30s buffered while model loads
    }

    override val id: String = "vosk"
    override val displayName: String = "Vosk (Offline)"

    override fun supportsStreaming(): Boolean = true
    override fun requiresAudioRecorder(): Boolean = true

    private var loadedModel: Model? = null
    private var loadedModelPath: String? = null

    private val engineScope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val streamingLock = Any()

    private var streamingSessionId: Long = 0L
    private var isStreamingSessionActive: Boolean = false
    private var isStoppingRequested: Boolean = false
    private var activeSession: VoskSession? = null
    private val pendingPcmBuffers = ArrayDeque<ShortArray>()
    private var pendingSampleCount: Int = 0

    private var streamingPartialCallback: ((String) -> Unit)? = null
    private var streamingFinalCallback: ((String) -> Unit)? = null
    private var streamingStatusCallback: ((SttStatus) -> Unit)? = null
    private var streamingErrorCallback: ((String) -> Unit)? = null
    private val accumulatedText = StringBuilder()

    private val moshi: Moshi = Moshi.Builder()
        .addLast(KotlinJsonAdapterFactory())
        .build()

    private val textAdapter = moshi.adapter(VoskTextResult::class.java)
    private val partialAdapter = moshi.adapter(VoskPartialResult::class.java)

    internal var uiLanguage: String = "es"

    fun resolveModelId(lang: String): String {
        return if (com.robin.app.data.normalizeAudioLanguage(lang) == "en") "vosk_en" else "vosk_es"
    }

    private fun isEnUi(): Boolean = uiLanguage.equals("en", ignoreCase = true)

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

        if (File(baseDir, "am").exists() || File(baseDir, "conf").exists()) {
            return baseDir
        }

        baseDir.listFiles()?.forEach { sub ->
            if (sub.isDirectory && (File(sub, "am").exists() || File(sub, "conf").exists())) {
                return sub
            }
        }

        return baseDir
    }

    private val modelMutex = Mutex()

    suspend fun ensureModelLoaded(lang: String): Model = modelMutex.withLock {
        withContext(ioDispatcher) {
            val modelId = resolveModelId(lang)
            val dir = resolveVoskModelDir(context, modelId)
                ?: throw IllegalStateException(
                    if (isEnUi()) "Vosk model '$modelId' is not installed. Go to Settings to download it."
                    else "Modelo Vosk '$modelId' no está instalado. Ve a Ajustes para descargarlo."
                )

            val path = dir.absolutePath
            if (loadedModel != null && loadedModelPath == path) {
                return@withContext loadedModel!!
            }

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

    private suspend fun createSession(lang: String): VoskSession {
        sessionFactory?.let { return it(lang) }
        val model = ensureModelLoaded(lang)
        return RealVoskSession(Recognizer(model, SAMPLE_RATE))
    }

    override fun startStreaming(
        context: Context,
        lang: String,
        onPartialResult: (String) -> Unit,
        onFinalResult: (String) -> Unit,
        onError: (String) -> Unit,
        onStatusChanged: (SttStatus) -> Unit
    ) {
        val mySessionId: Long
        synchronized(streamingLock) {
            closeActiveSessionLocked()
            streamingSessionId++
            mySessionId = streamingSessionId
            isStreamingSessionActive = true
            isStoppingRequested = false
            pendingPcmBuffers.clear()
            pendingSampleCount = 0
            accumulatedText.clear()
            streamingPartialCallback = onPartialResult
            streamingFinalCallback = onFinalResult
            streamingErrorCallback = onError
            streamingStatusCallback = onStatusChanged
        }

        onStatusChanged(SttStatus.LISTENING)

        engineScope.launch {
            try {
                val newSession = createSession(lang)
                var partialToEmit: String? = null
                var finalToEmit: String? = null
                var emitIdle = false

                synchronized(streamingLock) {
                    if (mySessionId != streamingSessionId || !isStreamingSessionActive) {
                        newSession.close()
                        return@launch
                    }

                    // Drain any PCM chunks captured while the model was loading
                    while (pendingPcmBuffers.isNotEmpty()) {
                        val queued = pendingPcmBuffers.removeFirst()
                        pendingSampleCount = (pendingSampleCount - queued.size).coerceAtLeast(0)
                        partialToEmit = processChunkLocked(newSession, queued, queued.size) ?: partialToEmit
                    }

                    if (isStoppingRequested) {
                        val resultText = extractFinalAndCloseLocked(newSession)
                        isStreamingSessionActive = false
                        isStoppingRequested = false
                        activeSession = null
                        if (resultText.isNotEmpty()) {
                            finalToEmit = resultText
                        } else {
                            emitIdle = true
                        }
                    } else {
                        activeSession = newSession
                    }
                }

                partialToEmit?.let { streamingPartialCallback?.invoke(it) }
                if (finalToEmit != null) {
                    streamingFinalCallback?.invoke(finalToEmit!!)
                } else if (emitIdle) {
                    streamingStatusCallback?.invoke(SttStatus.IDLE)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Fallo al inicializar streaming de Vosk", e)
                val shouldNotify = synchronized(streamingLock) {
                    if (mySessionId == streamingSessionId && isStreamingSessionActive) {
                        isStreamingSessionActive = false
                        isStoppingRequested = false
                        pendingPcmBuffers.clear()
                        pendingSampleCount = 0
                        true
                    } else {
                        false
                    }
                }
                if (shouldNotify) {
                    streamingErrorCallback?.invoke(e.localizedMessage ?: "Error al inicializar motor Vosk")
                }
            }
        }
    }

    override fun onPcmBuffer(buffer: ShortArray, readSize: Int) {
        if (readSize <= 0 || readSize > buffer.size) return

        var partialToEmit: String? = null
        synchronized(streamingLock) {
            if (!isStreamingSessionActive || isStoppingRequested) return

            val session = activeSession
            if (session == null) {
                // Model/Recognizer is still initializing: copy chunk so caller buffer reuse won't overwrite it
                val copy = buffer.copyOf(readSize)
                while (pendingSampleCount + copy.size > MAX_PENDING_PCM_SAMPLES && pendingPcmBuffers.isNotEmpty()) {
                    val dropped = pendingPcmBuffers.removeFirst()
                    pendingSampleCount = (pendingSampleCount - dropped.size).coerceAtLeast(0)
                }
                pendingPcmBuffers.addLast(copy)
                pendingSampleCount += copy.size
                return
            }

            if (session.isClosed) return

            try {
                partialToEmit = processChunkLocked(session, buffer, readSize)
            } catch (e: Exception) {
                Log.e(TAG, "Error procesando buffer PCM en Vosk", e)
            }
        }

        partialToEmit?.let { streamingPartialCallback?.invoke(it) }
    }

    private fun processChunkLocked(session: VoskSession, buffer: ShortArray, readSize: Int): String? {
        if (session.isClosed) return null
        return if (session.acceptWaveForm(buffer, readSize)) {
            val text = parseVoskText(session.getResultJson())
            if (text.isNotBlank()) {
                if (accumulatedText.isNotEmpty()) accumulatedText.append(" ")
                accumulatedText.append(text)
                accumulatedText.toString()
            } else {
                null
            }
        } else {
            val partial = parseVoskPartial(session.getPartialResultJson())
            if (partial.isNotBlank()) {
                if (accumulatedText.isNotEmpty()) "$accumulatedText $partial" else partial
            } else {
                null
            }
        }
    }

    override fun stopStreaming() {
        var finalToEmit: String? = null
        var emitIdle = false

        synchronized(streamingLock) {
            if (!isStreamingSessionActive) return
            isStoppingRequested = true

            val session = activeSession ?: run {
                // Recognizer still loading: init coroutine will drain queued PCM, emit final result, and close
                return
            }

            try {
                val total = extractFinalAndCloseLocked(session)
                if (total.isNotEmpty()) {
                    finalToEmit = total
                } else {
                    emitIdle = true
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error obteniendo resultado final de Vosk", e)
                emitIdle = true
            } finally {
                session.close()
                activeSession = null
                isStreamingSessionActive = false
                isStoppingRequested = false
                pendingPcmBuffers.clear()
                pendingSampleCount = 0
            }
        }

        if (finalToEmit != null) {
            streamingFinalCallback?.invoke(finalToEmit!!)
        } else if (emitIdle) {
            streamingStatusCallback?.invoke(SttStatus.IDLE)
        }
    }

    private fun extractFinalAndCloseLocked(session: VoskSession): String {
        if (!session.isClosed) {
            val finalText = parseVoskText(session.getFinalResultJson())
            if (finalText.isNotBlank()) {
                if (accumulatedText.isNotEmpty()) accumulatedText.append(" ")
                accumulatedText.append(finalText)
            }
            session.close()
        }
        return accumulatedText.toString().trim()
    }

    private fun closeActiveSessionLocked() {
        isStreamingSessionActive = false
        isStoppingRequested = false
        pendingPcmBuffers.clear()
        pendingSampleCount = 0
        try {
            activeSession?.close()
        } catch (_: Exception) {}
        activeSession = null
    }

    /**
     * Public method to transcribe a WAV file specifically for Vosk.
     */
    suspend fun transcribeFile(wav: File, lang: String = "es"): Result<String> {
        return transcribe(wav, lang)
    }

    override suspend fun transcribe(file: File, lang: String): Result<String> = withContext(ioDispatcher) {
        if (!file.exists() || file.length() <= 12L) {
            return@withContext Result.failure(
                IllegalArgumentException(
                    if (isEnUi()) "Audio file is empty or does not exist"
                    else "Archivo de audio vacío o inexistente"
                )
            )
        }

        var session: VoskSession? = null
        try {
            val fullResult = StringBuilder()
            WavReader.openDataByteStream(file, uiLanguage).use { dataStream ->
                if (dataStream.header.dataSizeBytes <= 0L) {
                    return@withContext Result.failure(
                        IllegalArgumentException(
                            if (isEnUi()) "The WAV file contains no audio samples"
                            else "El archivo WAV no contiene muestras de audio"
                        )
                    )
                }
                session = createSession(lang)
                val byteBuffer = ByteArray(4096)
                var readBytes: Int
                while (dataStream.read(byteBuffer).also { readBytes = it } != -1) {
                    if (session!!.acceptWaveFormBytes(byteBuffer, readBytes)) {
                        val text = parseVoskText(session!!.getResultJson())
                        if (text.isNotBlank()) {
                            if (fullResult.isNotEmpty()) fullResult.append(" ")
                            fullResult.append(text)
                        }
                    }
                }
                val finalText = parseVoskText(session!!.getFinalResultJson())
                if (finalText.isNotBlank()) {
                    if (fullResult.isNotEmpty()) fullResult.append(" ")
                    fullResult.append(finalText)
                }
            }

            session?.close()
            Result.success(fullResult.toString().trim())
        } catch (e: Exception) {
            try {
                session?.close()
            } catch (_: Exception) {}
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
        synchronized(streamingLock) {
            streamingSessionId++
            closeActiveSessionLocked()
            streamingPartialCallback = null
            streamingFinalCallback = null
            streamingStatusCallback = null
            streamingErrorCallback = null
        }

        try {
            loadedModel?.close()
        } catch (_: Exception) {}
        loadedModel = null
        loadedModelPath = null
        Log.d(TAG, "VoskEngine liberado completamente.")
    }
}
