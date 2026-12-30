package com.robin.app.viewmodel

import android.app.Application
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.robin.app.RobinApplication
import com.robin.app.api.GeminiApiException
import com.robin.app.api.WhisperApiException
import com.robin.app.audio.AudioCaptureController
import com.robin.app.audio.AudioDecoder
import com.robin.app.audio.AudioRecorder
import com.robin.app.audio.UnsupportedAudioFormatException
import com.robin.app.data.TranscriptionItem
import com.robin.app.data.TranscriptionRepository
import com.robin.app.speech.ModelDownloadManager
import com.robin.app.speech.ModelState
import com.robin.app.speech.SpeechManager
import com.robin.app.speech.SttStatus
import com.robin.app.speech.engines.AndroidSttEngine
import com.robin.app.speech.engines.GeminiSttEngine
import com.robin.app.speech.engines.SttEngine
import com.robin.app.speech.engines.VoskEngine
import com.robin.app.speech.engines.WhisperApiEngine
import com.robin.app.speech.engines.WhisperLocalEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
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

class SttViewModel @JvmOverloads constructor(
    application: Application,
    audioCaptureOverride: AudioCaptureController? = null,
    androidSttEngineOverride: SttEngine? = null,
    voskEngineOverride: SttEngine? = null,
    private val repositoryOverride: TranscriptionRepository? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val clock: () -> Long = { System.currentTimeMillis() },
    observeCatalogUpdates: Boolean = true
) : AndroidViewModel(application) {

    private val TAG = "SttViewModel"

    private val container = (application as RobinApplication).container
    private val repository: TranscriptionRepository = repositoryOverride ?: container.transcriptionRepository
    private val speechManager: SpeechManager = container.speechManager
    private val settingsRepo = container.settingsRepository
    private val secureStorage = container.secureStorage

    // Engines
    val voskEngine: SttEngine = voskEngineOverride ?: container.voskEngine
    val whisperLocalEngine: WhisperLocalEngine = container.whisperLocalEngine
    val androidSttEngine: SttEngine = androidSttEngineOverride ?: container.androidSttEngine
    val whisperApiEngine: WhisperApiEngine = container.whisperApiEngine
    val geminiSttEngine: GeminiSttEngine = container.geminiSttEngine

    val audioRecorder: AudioCaptureController = audioCaptureOverride ?: AudioRecorder(application)
    val rmsLevel: StateFlow<Float> = audioRecorder.rmsLevel

    private val _isListening = MutableStateFlow(false)
    val isListening: StateFlow<Boolean> = _isListening.asStateFlow()

    private val _liveTranscript = MutableStateFlow("")
    val liveTranscript: StateFlow<String> = _liveTranscript.asStateFlow()

    private val _matchError = MutableStateFlow<String?>(null)
    val matchError: StateFlow<String?> = _matchError.asStateFlow()

    private val _sttStatus = MutableStateFlow(SttStatus.IDLE)
    val sttStatus: StateFlow<SttStatus> = _sttStatus.asStateFlow()

    private val _statusDetail = MutableStateFlow<String?>(null)
    val statusDetail: StateFlow<String?> = _statusDetail.asStateFlow()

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

    private val _isFileTranscribing = MutableStateFlow(false)
    val isFileTranscribing: StateFlow<Boolean> = _isFileTranscribing.asStateFlow()

    private val _pendingRetry = MutableStateFlow<PendingAudioRetry?>(null)
    val pendingRetry: StateFlow<PendingAudioRetry?> = _pendingRetry.asStateFlow()

    private var fileTranscriptionJob: Job? = null

    private val sessionLock = Any()
    private var activeSessionId: Long = 0L
    private var activeSessionStartMs: Long = 0L
    private var stoppedSessionDurationSecs: Long? = null
    private var sessionResultSaved: Boolean = false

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
        viewModelScope.launch {
            settingsRepo.userSettingsFlow.collect { settings ->
                uiLanguage.value = settings.uiLanguage
                currentLanguage.value = settings.audioLanguage
                chosenEngine.value = settings.defaultSttEngine
            }
        }

        if (observeCatalogUpdates) {
            checkModelStatuses()
            initModelObservers()
        }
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
        if (chosenEngine.value == "android_stt" && newEngineKey != "android_stt") {
            androidSttEngine.release()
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
        _statusDetail.value = null
        _sttStatus.value = SttStatus.DOWNLOADING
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
            _matchError.value = msg
            _sttStatus.value = SttStatus.ERROR
            _isListening.value = false
            return
        }

        val mySessionId = synchronized(sessionLock) {
            activeSessionId++
            activeSessionStartMs = clock()
            stoppedSessionDurationSecs = null
            sessionResultSaved = false
            activeSessionId
        }

        // Clear any text/error from prior sessions before subscribing or listening
        _matchError.value = null
        _liveTranscript.value = ""
        _statusDetail.value = null
        _sttStatus.value = SttStatus.LISTENING
        _isListening.value = true

        if (engine.supportsStreaming()) {
            engine.startStreaming(
                context = app,
                lang = lang,
                onPartialResult = { partial ->
                    if (isActiveSession(mySessionId) && partial.isNotBlank()) {
                        _liveTranscript.value = partial
                    }
                },
                onFinalResult = { text ->
                    handleStreamingFinalResult(mySessionId, engine, text)
                },
                onError = { errorMsg ->
                    handleStreamingError(mySessionId, errorMsg)
                },
                onStatusChanged = { newStatus ->
                    handleStreamingStatus(mySessionId, newStatus)
                }
            )
        }

        // Only open AudioRecorder when the selected engine needs raw PCM or a WAV file (e.g. Vosk, Whisper, Gemini).
        // Android STT opens its own SpeechRecognizer audio stream and MUST NOT compete with AudioRecorder.
        if (engine.requiresAudioRecorder()) {
            audioRecorder.pcmCallback = if (engine.supportsStreaming()) {
                { buf, read -> engine.onPcmBuffer(buf, read) }
            } else {
                null
            }
            val startRes = audioRecorder.start()
            if (startRes.isFailure) {
                if (engine.supportsStreaming()) {
                    engine.release()
                }
                audioRecorder.pcmCallback = null
                _isListening.value = false
                _sttStatus.value = SttStatus.ERROR
                _matchError.value = startRes.exceptionOrNull()?.localizedMessage
                    ?: if (uiLanguage.value == "en") "Could not start microphone." else "No se pudo iniciar el micrófono."
            }
        } else {
            audioRecorder.pcmCallback = null
        }
    }

    fun stopRecording() {
        val engine = getActiveSttEngine()
        val lang = currentLanguage.value
        val capturedDurationSecs = synchronized(sessionLock) {
            val computed = if (activeSessionStartMs > 0L) {
                ((clock() - activeSessionStartMs) / 1000L).coerceAtLeast(1L)
            } else {
                1L
            }
            stoppedSessionDurationSecs = computed
            computed
        }
        val mySessionId = synchronized(sessionLock) { activeSessionId }

        _isListening.value = false

        if (engine.supportsStreaming()) {
            if (engine.requiresAudioRecorder()) {
                audioRecorder.stop()
                audioRecorder.pcmCallback = null
            }
            _statusDetail.value = null
            _sttStatus.value = SttStatus.PROCESSING
            engine.stopStreaming()
        } else {
            val recordedFile = audioRecorder.stop()
            audioRecorder.pcmCallback = null
            if (recordedFile == null || !recordedFile.exists()) {
                _sttStatus.value = SttStatus.ERROR
                _matchError.value = if (uiLanguage.value == "en") {
                    "Could not obtain recorded audio file."
                } else {
                    "No se pudo obtener archivo de grabación."
                }
                return
            }
            _statusDetail.value = null
            _sttStatus.value = SttStatus.TRANSCRIBING
            viewModelScope.launch(ioDispatcher) {
                val result = engine.transcribe(recordedFile, lang)
                result.onSuccess { text ->
                    val cleaned = text.trim()
                    if (cleaned.isNotEmpty()) {
                        val canSave = synchronized(sessionLock) {
                            if (mySessionId == activeSessionId && !sessionResultSaved) {
                                sessionResultSaved = true
                                true
                            } else {
                                false
                            }
                        }
                        if (canSave) {
                            saveTranscription(cleaned, engine.displayName, capturedDurationSecs, source = "app")
                        }
                        _liveTranscript.value = cleaned
                        _matchError.value = null
                        _pendingRetry.value = null
                        _sttStatus.value = SttStatus.IDLE
                    } else {
                        _matchError.value = GeminiApiException.EmptyResponse().localizedMessage(uiLanguage.value)
                        _sttStatus.value = SttStatus.NO_SPEECH
                    }
                }.onFailure { ex ->
                    _matchError.value = formatEngineError(ex)
                    _sttStatus.value = SttStatus.ERROR
                    if (engine.id == "whisper_api" || engine.id == "gemini_cloud") {
                        _pendingRetry.value = PendingAudioRetry(
                            file = recordedFile,
                            durationSecs = capturedDurationSecs,
                            language = lang,
                            engineId = engine.id
                        )
                    }
                }
            }
        }
    }

    private fun isActiveSession(sessionId: Long): Boolean {
        return synchronized(sessionLock) { sessionId == activeSessionId }
    }

    private fun handleStreamingFinalResult(sessionId: Long, engine: SttEngine, rawText: String) {
        val cleaned = rawText.trim()
        var durationToSave: Long? = null

        synchronized(sessionLock) {
            if (sessionId != activeSessionId) return
            if (cleaned.isNotEmpty() && !sessionResultSaved) {
                sessionResultSaved = true
                durationToSave = stoppedSessionDurationSecs ?: if (activeSessionStartMs > 0L) {
                    ((clock() - activeSessionStartMs) / 1000L).coerceAtLeast(1L)
                } else {
                    1L
                }
            }
        }

        _isListening.value = false
        _statusDetail.value = null

        if (cleaned.isNotEmpty()) {
            _liveTranscript.value = cleaned
            _matchError.value = null
            _sttStatus.value = SttStatus.IDLE
            durationToSave?.let { secs ->
                saveTranscription(cleaned, engine.displayName, secs, source = "app")
            }
        } else {
            _sttStatus.value = SttStatus.IDLE
        }
    }

    private fun handleStreamingError(sessionId: Long, errorMsg: String) {
        if (!isActiveSession(sessionId)) return
        _isListening.value = false
        _statusDetail.value = null
        _sttStatus.value = SttStatus.ERROR
        _matchError.value = errorMsg
    }

    private fun handleStreamingStatus(sessionId: Long, newStatus: SttStatus) {
        if (!isActiveSession(sessionId)) return
        _sttStatus.value = newStatus
        when (newStatus) {
            SttStatus.READY_TO_SPEAK, SttStatus.LISTENING -> _isListening.value = true
            SttStatus.IDLE, SttStatus.NO_SPEECH, SttStatus.CANCELLED, SttStatus.ERROR -> {
                _isListening.value = false
                _statusDetail.value = null
            }
            SttStatus.PROCESSING, SttStatus.TRANSCRIBING, SttStatus.DOWNLOADING, SttStatus.DECODING -> {
                _isListening.value = false
            }
        }
    }

    fun retryPendingAudio() {
        val pending = _pendingRetry.value ?: return
        val engine = enginesMap[pending.engineId] ?: whisperApiEngine
        _pendingRetry.value = null
        _matchError.value = null
        _statusDetail.value = null
        _sttStatus.value = SttStatus.TRANSCRIBING
        viewModelScope.launch(ioDispatcher) {
            val result = engine.transcribe(pending.file, pending.language)
            result.onSuccess { text ->
                val cleaned = text.trim()
                if (cleaned.isNotEmpty()) {
                    saveTranscription(cleaned, engine.displayName, pending.durationSecs, source = "app")
                    _liveTranscript.value = cleaned
                    _matchError.value = null
                    _sttStatus.value = SttStatus.IDLE
                } else {
                    _matchError.value = GeminiApiException.EmptyResponse().localizedMessage(uiLanguage.value)
                    _sttStatus.value = SttStatus.NO_SPEECH
                }
            }.onFailure { ex ->
                _matchError.value = formatEngineError(ex)
                _sttStatus.value = SttStatus.ERROR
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
        _matchError.value = null
        if (_sttStatus.value == SttStatus.ERROR || _sttStatus.value == SttStatus.NO_SPEECH) {
            _sttStatus.value = SttStatus.IDLE
        }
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

        fileTranscriptionJob = viewModelScope.launch(ioDispatcher) {
            _isFileTranscribing.value = true
            _progressBar.value = 0f
            _matchError.value = null
            _statusDetail.value = null
            _sttStatus.value = SttStatus.DECODING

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
                        _statusDetail.value = "$pct%"
                        _sttStatus.value = SttStatus.DECODING
                    },
                    isCancelled = { !isActive }
                )

                val segments = AudioDecoder.splitWavIfNecessary(decodedInfo.wavFile, 300, 3)
                val fullTranscription = StringBuilder()
                val totalDurationSecs = (decodedInfo.durationUs / 1_000_000L).coerceAtLeast(1L)

                for ((idx, segment) in segments.withIndex()) {
                    ensureActive()
                    _statusDetail.value = if (segments.size > 1) "${idx + 1}/${segments.size}" else null
                    _sttStatus.value = SttStatus.TRANSCRIBING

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
                    _liveTranscript.value = finalText
                    _statusDetail.value = null
                    _sttStatus.value = SttStatus.IDLE
                } else {
                    _statusDetail.value = null
                    _sttStatus.value = SttStatus.NO_SPEECH
                }
            } catch (_: CancellationException) {
                _statusDetail.value = null
                _sttStatus.value = SttStatus.CANCELLED
            } catch (ex: UnsupportedAudioFormatException) {
                _statusDetail.value = null
                _sttStatus.value = SttStatus.ERROR
                _matchError.value = "Formato no soportado: ${ex.detectedFormat}. ${ex.message}"
            } catch (e: Exception) {
                _statusDetail.value = null
                _sttStatus.value = SttStatus.ERROR
                _matchError.value = formatEngineError(e)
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
        _statusDetail.value = null
        _sttStatus.value = SttStatus.CANCELLED
    }

    private fun saveTranscription(text: String, engineStr: String, durationSecs: Long, source: String) {
        val cleaned = text.trim()
        if (cleaned.isEmpty()) return
        viewModelScope.launch(ioDispatcher) {
            val item = TranscriptionItem(
                text = cleaned,
                engine = engineStr,
                durationSecs = durationSecs,
                timestamp = clock(),
                source = source,
                language = currentLanguage.value
            )
            repository.insert(item)
        }
    }

    fun isSpeechOnDevice(): Boolean = speechManager.isOnDevice

    override fun onCleared() {
        super.onCleared()
        voskEngine.release()
        whisperLocalEngine.release()
        androidSttEngine.release()
        speechManager.destroy()
        audioRecorder.cancel()
    }
}
