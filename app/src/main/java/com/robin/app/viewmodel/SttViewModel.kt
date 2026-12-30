package com.robin.app.viewmodel

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.robin.app.RobinApplication
import com.robin.app.api.GeminiApiException
import com.robin.app.api.WhisperApiException
import com.robin.app.audio.AudioDecoder
import com.robin.app.audio.AudioRecorder
import com.robin.app.audio.UnsupportedAudioFormatException
import com.robin.app.data.TranscriptionItem
import com.robin.app.data.TranscriptionRepository
import com.robin.app.speech.MemoryUtils
import com.robin.app.speech.ModelDownloadManager
import com.robin.app.speech.ModelState
import com.robin.app.speech.SpeechManager
import com.robin.app.speech.engines.AndroidSttEngine
import com.robin.app.speech.engines.GeminiSttEngine
import com.robin.app.speech.engines.SttEngine
import com.robin.app.speech.engines.VoskEngine
import com.robin.app.speech.engines.WhisperApiEngine
import com.robin.app.speech.engines.WhisperLocalEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.io.InputStream

data class PendingAudioRetry(
    val file: File,
    val durationSecs: Long,
    val language: String,
    val engineId: String = "whisper_api"
)

class SttViewModel(application: Application) : AndroidViewModel(application) {
    private val TAG = "SttViewModel"

    private val container = (application as RobinApplication).container
    private val repository: TranscriptionRepository = container.transcriptionRepository
    private val speechManager: SpeechManager = container.speechManager
    private val settingsRepo = container.settingsRepository
    private val secureStorage = container.secureStorage

    // Engines
    val voskEngine: VoskEngine = container.voskEngine
    val whisperLocalEngine: WhisperLocalEngine = container.whisperLocalEngine
    val androidSttEngine: AndroidSttEngine = container.androidSttEngine
    val whisperApiEngine: WhisperApiEngine = container.whisperApiEngine
    val geminiSttEngine: GeminiSttEngine = container.geminiSttEngine

    val audioRecorder: AudioRecorder = AudioRecorder(application)
    val rmsLevel: StateFlow<Float> = audioRecorder.rmsLevel

    val isListening: StateFlow<Boolean> = speechManager.isListening
    val liveTranscript: StateFlow<String> = speechManager.textState
    val matchError: StateFlow<String?> = speechManager.errorState

    // Config states
    val currentLanguage = MutableStateFlow("es")
    val chosenEngine = MutableStateFlow("android_stt")
    val uiLanguage = MutableStateFlow("es")

    // Model statuses
    val isVoskDownloaded = MutableStateFlow(false)
    val isWhisperDownloaded = MutableStateFlow(false)
    val isPiperDownloaded = MutableStateFlow(false)

    val modelStatesMap = MutableStateFlow<Map<String, ModelState>>(emptyMap())
    val totalModelsStorageBytes = MutableStateFlow(0L)

    // Progress
    private val _progressBar = MutableStateFlow<Float?>(null)
    val progressBar: StateFlow<Float?> = _progressBar.asStateFlow()

    private val _statusLabel = MutableStateFlow("Inactivo")
    val statusLabel: StateFlow<String> = _statusLabel.asStateFlow()

    private val _isFileTranscribing = MutableStateFlow(false)
    val isFileTranscribing: StateFlow<Boolean> = _isFileTranscribing.asStateFlow()

    private val _pendingRetry = MutableStateFlow<PendingAudioRetry?>(null)
    val pendingRetry: StateFlow<PendingAudioRetry?> = _pendingRetry.asStateFlow()

    private var fileTranscriptionJob: Job? = null
    private var recordStartTime: Long = 0L

    private val enginesMap: Map<String, SttEngine> by lazy {
        mapOf(
            "android_stt" to androidSttEngine,
            "vosk" to voskEngine,
            "whisper_cpp" to whisperLocalEngine,
            "whisper_api" to whisperApiEngine,
            "gemini_cloud" to geminiSttEngine
        )
    }

    init {
        // Collect user settings from DataStore
        viewModelScope.launch {
            settingsRepo.userSettingsFlow.collect { settings ->
                uiLanguage.value = settings.uiLanguage
                currentLanguage.value = settings.audioLanguage
                chosenEngine.value = settings.defaultSttEngine
            }
        }

        // Collect speechManager final results
        viewModelScope.launch {
            speechManager.finalResultFlow.collect { finalText ->
                if (chosenEngine.value == "android_stt" && finalText.isNotBlank() &&
                    finalText != "Listo para hablar..." && finalText != "Escuchando...") {
                    saveTranscription(finalText, androidSttEngine.displayName, getCalculatedDurationSecs(), source = "app")
                }
            }
        }

        checkModelStatuses()
        initModelObservers()
    }

    fun getActiveSttEngine(): SttEngine {
        return enginesMap[chosenEngine.value] ?: androidSttEngine
    }

    fun getFileTranscriptionEngine(): SttEngine {
        val current = getActiveSttEngine()
        if (current.supportsFileTranscription()) {
            return current
        }
        val app = getApplication<Application>()
        val lang = currentLanguage.value
        return when {
            whisperLocalEngine.isAvailable(app, lang) -> whisperLocalEngine
            voskEngine.isAvailable(app, lang) -> voskEngine
            whisperApiEngine.isAvailable(app, lang) -> whisperApiEngine
            geminiSttEngine.isAvailable(app, lang) -> geminiSttEngine
            else -> whisperLocalEngine
        }
    }

    fun setChosenEngine(newEngineKey: String) {
        if (chosenEngine.value == "vosk" && newEngineKey != "vosk") {
            voskEngine.release()
        }
        if (chosenEngine.value == "whisper_cpp" && newEngineKey != "whisper_cpp") {
            whisperLocalEngine.release()
        }
        chosenEngine.value = newEngineKey
        viewModelScope.launch {
            settingsRepo.setDefaultSttEngine(newEngineKey)
        }
    }

    fun checkModelStatuses() {
        val app = getApplication<Application>()
        isVoskDownloaded.value = ModelDownloadManager.isModelDownloaded(app, "vosk_es") || ModelDownloadManager.isModelDownloaded(app, "vosk_en")
        isWhisperDownloaded.value = ModelDownloadManager.isModelDownloaded(app, ModelDownloadManager.WHISPER_TINY)
        isPiperDownloaded.value = ModelDownloadManager.isModelDownloaded(app, ModelDownloadManager.PIPER_ES) || ModelDownloadManager.isModelDownloaded(app, ModelDownloadManager.PIPER_EN)
        totalModelsStorageBytes.value = ModelDownloadManager.getTotalModelsStorageBytes(app)
    }

    private fun initModelObservers() {
        val catalog = ModelDownloadManager.loadCatalog(getApplication())
        catalog.forEach { model ->
            viewModelScope.launch {
                ModelDownloadManager.getModelStateFlow(getApplication(), model.id).collect { state ->
                    val current = modelStatesMap.value.toMutableMap()
                    current[model.id] = state
                    modelStatesMap.value = current
                    checkModelStatuses()
                }
            }
        }
    }

    fun downloadModel(modelId: String) {
        val app = getApplication<Application>()
        ModelDownloadManager.downloadModel(app, modelId, false)
        _statusLabel.value = if (uiLanguage.value == "en") "Downloading..." else "Descargando..."
    }

    fun startRecording() {
        val engine = getActiveSttEngine()
        val lang = currentLanguage.value
        val app = getApplication<Application>()

        if (!engine.isAvailable(app, lang)) {
            val msg = when (engine.id) {
                "whisper_cpp" -> if (uiLanguage.value == "en") "Whisper Tiny is not installed." else "Whisper Tiny no está instalado."
                "vosk" -> if (uiLanguage.value == "en") "Vosk model for '$lang' is not installed." else "El modelo de Vosk para '$lang' no está instalado."
                "gemini_cloud" -> {
                    val key = secureStorage.getDecrypted("gemini_api_key", "").trim()
                    if (key.isBlank() || key == "MY_GEMINI_API_KEY") {
                        GeminiApiException.InvalidKey(null).localizedMessage(uiLanguage.value)
                    } else {
                        GeminiApiException.NoNetwork().localizedMessage(uiLanguage.value)
                    }
                }
                "whisper_api" -> {
                    val key = secureStorage.getDecrypted("whisper_api_key", "").trim()
                    if (key.isBlank()) {
                        if (uiLanguage.value == "en") WhisperApiException.InvalidKey(401).messageEn else WhisperApiException.InvalidKey(401).messageEs
                    } else {
                        if (uiLanguage.value == "en") WhisperApiException.NoNetwork().messageEn else WhisperApiException.NoNetwork().messageEs
                    }
                }
                else -> if (uiLanguage.value == "en") "Engine unavailable." else "Motor no disponible."
            }
            speechManager.setError(msg)
            return
        }

        speechManager.setError(null)
        recordStartTime = System.currentTimeMillis()
        _statusLabel.value = if (uiLanguage.value == "en") "Listening..." else "Escuchando..."

        if (engine.supportsStreaming()) {
            engine.startStreaming(
                context = app,
                lang = lang,
                onPartialResult = { speechManager.setLiveTranscript(it) },
                onFinalResult = { text ->
                    saveTranscription(text, engine.displayName, getCalculatedDurationSecs(), source = "app")
                    speechManager.setLiveTranscript(text)
                },
                onError = { speechManager.setError(it) }
            )
            audioRecorder.pcmCallback = { buf, read -> engine.onPcmBuffer(buf, read) }
            audioRecorder.start()
        } else {
            audioRecorder.pcmCallback = null
            audioRecorder.start()
        }
    }

    fun stopRecording() {
        val durationSecs = getCalculatedDurationSecs()
        recordStartTime = 0L
        val recordedFile = audioRecorder.stop()
        val engine = getActiveSttEngine()
        val lang = currentLanguage.value

        if (engine.supportsStreaming()) {
            engine.stopStreaming()
            _statusLabel.value = "Inactivo"
        } else {
            if (recordedFile == null || !recordedFile.exists()) {
                speechManager.setError(
                    if (uiLanguage.value == "en") "Could not obtain recorded audio file." else "No se pudo obtener archivo de grabación."
                )
                return
            }
            _statusLabel.value = if (uiLanguage.value == "en") "Transcribing..." else "Transcribiendo..."
            viewModelScope.launch(Dispatchers.IO) {
                val result = engine.transcribe(recordedFile, lang)
                result.onSuccess { text ->
                    val cleaned = text.trim()
                    if (cleaned.isNotEmpty()) {
                        saveTranscription(cleaned, engine.displayName, durationSecs, source = "app")
                        speechManager.setLiveTranscript(cleaned)
                        speechManager.setError(null)
                        _pendingRetry.value = null
                        _statusLabel.value = "Inactivo"
                    } else {
                        // Do not save empty transcription to history
                        speechManager.setError(GeminiApiException.EmptyResponse().localizedMessage(uiLanguage.value))
                        _statusLabel.value = if (uiLanguage.value == "en") "No speech detected" else "Sin voz detectada"
                    }
                }.onFailure { ex ->
                    speechManager.setError(formatEngineError(ex))
                    _statusLabel.value = "Error STT"
                    if (engine.id == "whisper_api" || engine.id == "gemini_cloud") {
                        _pendingRetry.value = PendingAudioRetry(
                            file = recordedFile,
                            durationSecs = durationSecs,
                            language = lang,
                            engineId = engine.id
                        )
                    }
                }
            }
        }
    }

    fun retryPendingAudio() {
        val pending = _pendingRetry.value ?: return
        val engine = enginesMap[pending.engineId] ?: whisperApiEngine
        _pendingRetry.value = null
        speechManager.setError(null)
        _statusLabel.value = if (uiLanguage.value == "en") "Retrying..." else "Reintentando..."
        viewModelScope.launch(Dispatchers.IO) {
            val result = engine.transcribe(pending.file, pending.language)
            result.onSuccess { text ->
                val cleaned = text.trim()
                if (cleaned.isNotEmpty()) {
                    saveTranscription(cleaned, engine.displayName, pending.durationSecs, source = "app")
                    speechManager.setLiveTranscript(cleaned)
                    speechManager.setError(null)
                    _statusLabel.value = "Inactivo"
                } else {
                    speechManager.setError(GeminiApiException.EmptyResponse().localizedMessage(uiLanguage.value))
                    _statusLabel.value = if (uiLanguage.value == "en") "No speech detected" else "Sin voz detectada"
                }
            }.onFailure { ex ->
                speechManager.setError(formatEngineError(ex))
                _statusLabel.value = "Error STT"
                _pendingRetry.value = pending
            }
        }
    }

    fun retryPendingWhisperApi() {
        retryPendingAudio()
    }

    fun discardPendingAudio() {
        val pending = _pendingRetry.value
        _pendingRetry.value = null
        speechManager.setError(null)
        if (pending != null) {
            try {
                if (pending.file.exists()) pending.file.delete()
            } catch (_: Exception) {}
        }
    }

    private fun formatEngineError(ex: Throwable): String {
        val lang = uiLanguage.value
        return when (ex) {
            is GeminiApiException -> ex.localizedMessage(lang)
            is WhisperApiException -> if (lang == "en") ex.messageEn else ex.messageEs
            else -> ex.localizedMessage ?: if (lang == "en") "STT Error" else "Error STT"
        }
    }

    fun processImportedFile(inputStream: InputStream, filename: String) {
        val app = getApplication<Application>()
        val engine = getFileTranscriptionEngine()
        val lang = currentLanguage.value

        fileTranscriptionJob?.cancel()

        fileTranscriptionJob = viewModelScope.launch(Dispatchers.IO) {
            _isFileTranscribing.value = true
            _progressBar.value = 0f
            _statusLabel.value = if (uiLanguage.value == "en") "Decoding media..." else "Decodificando archivo..."

            val tempSourceFile = File(app.cacheDir, "recordings/imported_source_${System.currentTimeMillis()}_$filename")
            val targetWavFile = File(app.cacheDir, "recordings/decoded_${System.currentTimeMillis()}.wav")

            try {
                tempSourceFile.parentFile?.mkdirs()
                inputStream.use { input ->
                    tempSourceFile.outputStream().use { output ->
                        input.copyTo(output)
                    }
                }

                val decodedInfo = AudioDecoder.decodeTo16kHzMonoWav(
                    context = app,
                    sourceFile = tempSourceFile,
                    outputFile = targetWavFile,
                    onProgress = { progress ->
                        _progressBar.value = progress * 0.5f
                        val pct = (progress * 100).toInt()
                        _statusLabel.value = if (uiLanguage.value == "en") "Decoding media ($pct%)..." else "Decodificando ($pct%)..."
                    },
                    isCancelled = { !isActive }
                )

                val segments = AudioDecoder.splitWavIfNecessary(decodedInfo.wavFile, 300, 3)
                val fullTranscription = StringBuilder()
                val totalDurationSecs = (decodedInfo.durationUs / 1_000_000L).coerceAtLeast(1L)

                for ((idx, segment) in segments.withIndex()) {
                    ensureActive()
                    _statusLabel.value = if (segments.size > 1) {
                        if (uiLanguage.value == "en") "Transcribing part ${idx + 1}/${segments.size}..." else "Transcribiendo parte ${idx + 1}/${segments.size}..."
                    } else {
                        if (uiLanguage.value == "en") "Transcribing..." else "Transcribiendo..."
                    }

                    val segResult = engine.transcribe(segment, lang)
                    segResult.onSuccess { text ->
                        if (text.isNotBlank()) {
                            if (fullTranscription.isNotEmpty()) fullTranscription.append(" ")
                            fullTranscription.append(text.trim())
                        }
                    }.onFailure { throw it }

                    _progressBar.value = 0.5f + (0.5f * ((idx + 1).toFloat() / segments.size.toFloat()))
                }

                val finalText = fullTranscription.toString().trim()
                if (finalText.isNotBlank()) {
                    saveTranscription(finalText, engine.displayName, totalDurationSecs, source = "file")
                    speechManager.setLiveTranscript(finalText)
                    _statusLabel.value = if (uiLanguage.value == "en") "File transcribed" else "Archivo transcrito"
                }
            } catch (ce: CancellationException) {
                _statusLabel.value = if (uiLanguage.value == "en") "Cancelled" else "Cancelado"
            } catch (ex: UnsupportedAudioFormatException) {
                speechManager.setError("Formato no soportado: ${ex.detectedFormat}. ${ex.message}")
            } catch (e: Exception) {
                speechManager.setError(formatEngineError(e))
            } finally {
                _progressBar.value = null
                _isFileTranscribing.value = false
                try {
                    if (tempSourceFile.exists()) tempSourceFile.delete()
                    if (targetWavFile.exists()) targetWavFile.delete()
                } catch (_: Exception) {}
            }
        }
    }

    fun cancelFileTranscription() {
        fileTranscriptionJob?.cancel()
        fileTranscriptionJob = null
        _isFileTranscribing.value = false
        _progressBar.value = null
        _statusLabel.value = if (uiLanguage.value == "en") "Cancelled" else "Cancelado"
    }

    private fun saveTranscription(text: String, engineStr: String, durationSecs: Long, source: String) {
        if (text.isBlank() || text == "Listo para hablar..." || text == "Escuchando...") return
        viewModelScope.launch(Dispatchers.IO) {
            val item = TranscriptionItem(
                text = text,
                engine = engineStr,
                durationSecs = durationSecs,
                timestamp = System.currentTimeMillis(),
                source = source,
                language = currentLanguage.value
            )
            repository.insert(item)
        }
    }

    fun isSpeechOnDevice(): Boolean = speechManager.isOnDevice

    fun getCalculatedDurationSecs(): Long {
        return if (recordStartTime > 0L) {
            ((System.currentTimeMillis() - recordStartTime) / 1000).coerceAtLeast(1)
        } else {
            1L
        }
    }

    override fun onCleared() {
        super.onCleared()
        voskEngine.release()
        whisperLocalEngine.release()
        speechManager.destroy()
        audioRecorder.cancel()
    }
}
