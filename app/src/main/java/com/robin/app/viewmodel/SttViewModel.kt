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
import com.robin.app.audio.RecordingsCleanup
import com.robin.app.audio.UnsupportedAudioFormatException
import com.robin.app.data.TranscriptionItem
import com.robin.app.data.TranscriptionRepository
import com.robin.app.speech.DownloadStatus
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
    observeCatalogUpdates: Boolean = true,
    containerOverride: com.robin.app.AppContainer? = null,
    whisperLocalEngineOverride: SttEngine? = null,
    whisperApiEngineOverride: SttEngine? = null,
    geminiSttEngineOverride: SttEngine? = null,
    settingsRepoOverride: com.robin.app.data.SettingsRepository? = null
) : AndroidViewModel(application) {

    private val TAG = "SttViewModel"

    private val container = containerOverride ?: (application as RobinApplication).container
    private val repository: TranscriptionRepository = repositoryOverride ?: container.transcriptionRepository
    private val speechManager: SpeechManager = container.speechManager
    private val settingsRepo = settingsRepoOverride ?: container.settingsRepository
    private val secureStorage = container.secureStorage

    // Engines
    val voskEngine: SttEngine = voskEngineOverride ?: container.voskEngine
    val whisperLocalEngine: SttEngine = whisperLocalEngineOverride ?: container.whisperLocalEngine
    val androidSttEngine: SttEngine = androidSttEngineOverride ?: container.androidSttEngine
    val whisperApiEngine: SttEngine = whisperApiEngineOverride ?: container.whisperApiEngine
    val geminiSttEngine: SttEngine = geminiSttEngineOverride ?: container.geminiSttEngine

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
    private var latestWifiOnly = false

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

    private val _lastResultEngineName = MutableStateFlow<String?>(null)
    val lastResultEngineName: StateFlow<String?> = _lastResultEngineName.asStateFlow()

    private var fileTranscriptionJob: Job? = null

    private data class RecordingSession(
        val id: Long,
        val engine: SttEngine,
        val language: String,
        val startMs: Long,
        var isRecording: Boolean = true,
        var hasStartedListening: Boolean = false,
        var isFinished: Boolean = false,
        var stoppedDurationSecs: Long? = null,
        var resultSaved: Boolean = false,
        var releaseOnFinish: Boolean = false,
        var streamingWavFile: File? = null
    )

    private val sessionLock = Any()
    private var activeSessionId: Long = 0L
    private var activeSession: RecordingSession? = null

    private val enginesMap: Map<String, SttEngine> by lazy {
        mapOf(
            "android_stt" to androidSttEngine,
            "vosk" to voskEngine,
            "whisper_cpp" to whisperLocalEngine,
            "whisper_api" to whisperApiEngine,
            "gemini_cloud" to geminiSttEngine
        )
    }

    private val engineSelectionLock = Any()
    private var pendingEngineSelection: String? = null
    private var pendingAudioLanguage: String? = null

    init {
        viewModelScope.launch {
            settingsRepo.userSettingsFlow.collect { settings ->
                val resolvedUiLang = settings.uiLanguage
                uiLanguage.value = resolvedUiLang
                speechManager.setUiLanguage(resolvedUiLang)
                (androidSttEngine as? AndroidSttEngine)?.uiLanguage = resolvedUiLang
                (voskEngine as? VoskEngine)?.uiLanguage = resolvedUiLang
                (whisperLocalEngine as? WhisperLocalEngine)?.uiLanguage = resolvedUiLang
                (audioRecorder as? AudioRecorder)?.uiLanguage = resolvedUiLang

                val normalizedIncomingAudio = com.robin.app.data.normalizeAudioLanguage(settings.audioLanguage)
                val (audioToApply, engineToApply) = synchronized(engineSelectionLock) {
                    val audio = when (val pendingAudio = pendingAudioLanguage) {
                        null -> normalizedIncomingAudio
                        normalizedIncomingAudio -> {
                            pendingAudioLanguage = null
                            normalizedIncomingAudio
                        }
                        else -> pendingAudio
                    }
                    val engine = when (val pending = pendingEngineSelection) {
                        null -> settings.defaultSttEngine
                        settings.defaultSttEngine -> {
                            pendingEngineSelection = null
                            settings.defaultSttEngine
                        }
                        else -> pending
                    }
                    audio to engine
                }
                val audioChanged = currentLanguage.value != audioToApply
                currentLanguage.value = audioToApply
                latestWifiOnly = settings.downloadWifiOnly
                chosenEngine.value = engineToApply
                if (audioChanged && observeCatalogUpdates) {
                    checkModelStatuses()
                }
            }
        }

        if (observeCatalogUpdates) {
            checkModelStatuses()
            initModelObservers()
        }
    }

    fun setAudioLanguage(lang: String) {
        val normalized = com.robin.app.data.normalizeAudioLanguage(lang)
        synchronized(engineSelectionLock) {
            pendingAudioLanguage = normalized
        }
        currentLanguage.value = normalized
        checkModelStatuses()
        viewModelScope.launch {
            settingsRepo.setAudioLanguage(normalized)
        }
    }

    fun getActiveSttEngine(): SttEngine {
        return enginesMap[chosenEngine.value] ?: androidSttEngine
    }

    fun getFileTranscriptionEngine(): SttEngine? {
        val app = getApplication<Application>()
        val lang = currentLanguage.value
        val current = getActiveSttEngine()
        if (current.supportsFileTranscription() && current.isAvailable(app, lang)) {
            return current
        }
        return when {
            whisperLocalEngine.isAvailable(app, lang) -> whisperLocalEngine
            voskEngine.isAvailable(app, lang) -> voskEngine
            whisperApiEngine.isAvailable(app, lang) -> whisperApiEngine
            geminiSttEngine.isAvailable(app, lang) -> geminiSttEngine
            else -> null
        }
    }

    fun setChosenEngine(newEngineKey: String) {
        val previousKey = chosenEngine.value
        if (previousKey != newEngineKey) {
            val sessionToStop = synchronized(sessionLock) {
                val s = activeSession
                if (s != null && !s.isFinished && s.engine.id != newEngineKey) {
                    s.releaseOnFinish = true
                    if (s.isRecording) s else null
                } else {
                    null
                }
            }
            if (sessionToStop != null) {
                stopRecording()
            }
            releaseEngineIfUnused(previousKey)
        }
        synchronized(engineSelectionLock) {
            pendingEngineSelection = newEngineKey
        }
        chosenEngine.value = newEngineKey
        viewModelScope.launch {
            settingsRepo.setDefaultSttEngine(newEngineKey)
        }
    }

    private fun releaseEngineIfUnused(engineKey: String) {
        val inUse = synchronized(sessionLock) {
            val s = activeSession
            s != null && !s.isFinished && s.engine.id == engineKey
        }
        if (inUse) return
        when (engineKey) {
            "vosk" -> voskEngine.release()
            "whisper_cpp" -> whisperLocalEngine.release()
            "android_stt" -> androidSttEngine.release()
        }
    }

    fun checkModelStatuses() {
        val app = getApplication<Application>()
        val lang = com.robin.app.data.normalizeAudioLanguage(currentLanguage.value)
        val voskModelId = if (lang == "en") ModelDownloadManager.VOSK_EN else ModelDownloadManager.VOSK
        val piperModelId = if (lang == "en") ModelDownloadManager.PIPER_EN else ModelDownloadManager.PIPER_ES
        isVoskDownloaded.value = ModelDownloadManager.isModelDownloaded(app, voskModelId)
        isWhisperDownloaded.value = ModelDownloadManager.isModelDownloaded(app, ModelDownloadManager.WHISPER_TINY)
        isPiperDownloaded.value = ModelDownloadManager.isModelDownloaded(app, piperModelId)
        totalModelsStorageBytes.value = ModelDownloadManager.getTotalModelsStorageBytes(app)
    }

    fun refreshModelStates() {
        val app = getApplication<Application>()
        val updated = modelStatesMap.value.toMutableMap()
        ModelDownloadManager.loadCatalog(app).forEach { model ->
            updated[model.id] = ModelDownloadManager.getSnapshotState(app, model.id, latestWifiOnly)
        }
        modelStatesMap.value = updated
        checkModelStatuses()
    }

    private fun initModelObservers() {
        val app = getApplication<Application>()
        val catalog = ModelDownloadManager.loadCatalog(app)
        catalog.forEach { model ->
            viewModelScope.launch {
                ModelDownloadManager.getModelStateFlow(app, model.id, settingsRepo).collect { state ->
                    val current = modelStatesMap.value.toMutableMap()
                    current[model.id] = state
                    modelStatesMap.value = current
                    checkModelStatuses()
                    when (state.status) {
                        DownloadStatus.WAITING_FOR_WIFI -> {
                            if (_sttStatus.value == SttStatus.DOWNLOADING ||
                                _sttStatus.value == SttStatus.INSTALLING ||
                                _sttStatus.value == SttStatus.RETRYING ||
                                _sttStatus.value == SttStatus.IDLE
                            ) {
                                _statusDetail.value = null
                                _sttStatus.value = SttStatus.WAITING_FOR_WIFI
                            }
                        }
                        DownloadStatus.RETRYING -> {
                            if (_sttStatus.value == SttStatus.WAITING_FOR_WIFI ||
                                _sttStatus.value == SttStatus.DOWNLOADING ||
                                _sttStatus.value == SttStatus.INSTALLING ||
                                _sttStatus.value == SttStatus.RETRYING ||
                                _sttStatus.value == SttStatus.IDLE
                            ) {
                                _statusDetail.value = null
                                _sttStatus.value = SttStatus.RETRYING
                            }
                        }
                        DownloadStatus.DOWNLOADING -> {
                            if (_sttStatus.value == SttStatus.WAITING_FOR_WIFI ||
                                _sttStatus.value == SttStatus.RETRYING ||
                                _sttStatus.value == SttStatus.IDLE ||
                                _sttStatus.value == SttStatus.DOWNLOADING
                            ) {
                                val pct = (state.progress * 100f).toInt().coerceIn(0, 100)
                                _statusDetail.value = if (pct > 0 || state.totalBytes > 0L) "$pct" else null
                                _sttStatus.value = SttStatus.DOWNLOADING
                            }
                        }
                        DownloadStatus.INSTALLING -> {
                            if (_sttStatus.value == SttStatus.WAITING_FOR_WIFI ||
                                _sttStatus.value == SttStatus.RETRYING ||
                                _sttStatus.value == SttStatus.IDLE ||
                                _sttStatus.value == SttStatus.DOWNLOADING ||
                                _sttStatus.value == SttStatus.INSTALLING
                            ) {
                                _statusDetail.value = null
                                _sttStatus.value = SttStatus.INSTALLING
                            }
                        }
                        DownloadStatus.INSTALLED -> {
                            if (_sttStatus.value == SttStatus.DOWNLOADING ||
                                _sttStatus.value == SttStatus.INSTALLING ||
                                _sttStatus.value == SttStatus.RETRYING ||
                                _sttStatus.value == SttStatus.WAITING_FOR_WIFI
                            ) {
                                _statusDetail.value = null
                                _sttStatus.value = SttStatus.IDLE
                            }
                        }
                        else -> Unit
                    }
                }
            }
        }
    }

    fun downloadModel(modelId: String) {
        val app = getApplication<Application>()
        viewModelScope.launch {
            val wifiOnly = ModelDownloadManager.enqueueDownloadRespectingSettings(app, modelId, settingsRepo)
            _statusDetail.value = null
            _sttStatus.value = if (wifiOnly && ModelDownloadManager.isMeteredOrNonWifi(app)) {
                SttStatus.WAITING_FOR_WIFI
            } else {
                SttStatus.DOWNLOADING
            }
        }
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

        val session = synchronized(sessionLock) {
            val prev = activeSession
            if (prev != null && !prev.isFinished && prev.isRecording) {
                // Should not normally happen from UI, but never leak an open microphone
                prev.isRecording = false
                prev.isFinished = true
                prev.releaseOnFinish = prev.engine.id != engine.id
                audioRecorder.pcmCallback = null
                audioRecorder.cancel()
            }
            val newSession = RecordingSession(
                id = ++activeSessionId,
                engine = engine,
                language = lang,
                startMs = clock(),
                isRecording = true
            )
            activeSession = newSession
            newSession
        }

        // Clear any text/error from prior sessions before subscribing or listening
        _matchError.value = null
        _liveTranscript.value = ""
        _statusDetail.value = null
        _sttStatus.value = SttStatus.LISTENING
        _isListening.value = true

        if (session.engine.supportsStreaming()) {
            session.engine.startStreaming(
                context = app,
                lang = session.language,
                onPartialResult = { partial ->
                    if (isActiveSession(session.id) && partial.isNotBlank()) {
                        _liveTranscript.value = partial
                    }
                },
                onFinalResult = { text ->
                    handleStreamingFinalResult(session, text)
                },
                onError = { errorMsg ->
                    handleStreamingError(session, errorMsg)
                },
                onStatusChanged = { newStatus ->
                    handleStreamingStatus(session, newStatus)
                }
            )
        }

        // Only open AudioRecorder when the selected engine needs raw PCM or a WAV file (e.g. Vosk, Whisper, Gemini).
        // Android STT opens its own SpeechRecognizer audio stream and MUST NOT compete with AudioRecorder.
        if (session.engine.requiresAudioRecorder()) {
            audioRecorder.pcmCallback = if (session.engine.supportsStreaming()) {
                { buf, read -> session.engine.onPcmBuffer(buf, read) }
            } else {
                null
            }
            val startRes = audioRecorder.start()
            if (startRes.isSuccess) {
                if (session.engine.supportsStreaming()) {
                    synchronized(sessionLock) {
                        session.streamingWavFile = startRes.getOrNull()
                    }
                }
            } else {
                audioRecorder.pcmCallback = null
                finishSession(session, releaseIfDeferred = false)
                if (session.engine.supportsStreaming()) {
                    session.engine.release()
                }
                _isListening.value = false
                _sttStatus.value = SttStatus.ERROR
                _matchError.value = startRes.exceptionOrNull()?.localizedMessage
                    ?: if (uiLanguage.value == "en") "Could not start microphone." else "No se pudo iniciar el micrófono."
            }
        } else {
            audioRecorder.pcmCallback = null
        }
    }

    fun stopRecordingIfActive() {
        val hasRecording = synchronized(sessionLock) {
            activeSession?.isRecording == true
        }
        if (hasRecording) {
            stopRecording()
        }
    }

    fun stopRecording() {
        val (session, capturedDurationSecs) = synchronized(sessionLock) {
            val s = activeSession
            if (s == null || !s.isRecording) return
            s.isRecording = false
            s.hasStartedListening = true
            val computed = if (s.startMs > 0L) {
                ((clock() - s.startMs) / 1000L).coerceAtLeast(1L)
            } else {
                1L
            }
            s.stoppedDurationSecs = computed
            s to computed
        }

        val engine = session.engine
        val lang = session.language

        _isListening.value = false

        if (engine.supportsStreaming()) {
            if (engine.requiresAudioRecorder()) {
                val stoppedFile = audioRecorder.stop()
                if (stoppedFile != null) {
                    synchronized(sessionLock) {
                        session.streamingWavFile = stoppedFile
                    }
                }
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
                finishSession(session)
                return
            }
            val app = getApplication<Application>()
            _statusDetail.value = null
            _sttStatus.value = SttStatus.TRANSCRIBING
            viewModelScope.launch(ioDispatcher) {
                try {
                    val result = engine.transcribe(recordedFile, lang)
                    result.onSuccess { text ->
                        val cleaned = text.trim()
                        if (cleaned.isNotEmpty()) {
                            val canSave = synchronized(sessionLock) {
                                if (!session.resultSaved) {
                                    session.resultSaved = true
                                    true
                                } else {
                                    false
                                }
                            }
                            if (canSave) {
                                saveTranscription(
                                    cleaned,
                                    engine.displayName,
                                    capturedDurationSecs,
                                    source = "app",
                                    language = lang
                                )
                            }
                            _liveTranscript.value = cleaned
                            _lastResultEngineName.value = engine.displayName
                            _matchError.value = null
                            val previousPending = _pendingRetry.value?.file
                            RecordingsCleanup.deleteTranscribedWavIfManaged(app.cacheDir, recordedFile, previousPending)
                            _sttStatus.value = SttStatus.IDLE
                        } else {
                            _matchError.value = formatEmptyResponseError(engine.id)
                            _sttStatus.value = SttStatus.NO_SPEECH
                            RecordingsCleanup.deleteTranscribedWavIfManaged(app.cacheDir, recordedFile, _pendingRetry.value?.file)
                        }
                    }.onFailure { ex ->
                        _matchError.value = formatEngineError(ex)
                        _sttStatus.value = if (ex is WhisperApiException.EmptyResponse || ex is GeminiApiException.EmptyResponse) {
                            SttStatus.NO_SPEECH
                        } else {
                            SttStatus.ERROR
                        }
                        if (engine.id == "whisper_api" || engine.id == "gemini_cloud") {
                            _pendingRetry.value = PendingAudioRetry(
                                file = recordedFile,
                                durationSecs = capturedDurationSecs,
                                language = lang,
                                engineId = engine.id
                            )
                        } else {
                            RecordingsCleanup.deleteTranscribedWavIfManaged(app.cacheDir, recordedFile, _pendingRetry.value?.file)
                        }
                    }
                } finally {
                    finishSession(session)
                }
            }
        }
    }

    private fun finishSession(session: RecordingSession, releaseIfDeferred: Boolean = true) {
        val shouldRelease = synchronized(sessionLock) {
            if (session.isFinished) return
            session.isFinished = true
            session.isRecording = false
            if (activeSession === session) {
                activeSession = null
            }
            releaseIfDeferred && session.releaseOnFinish
        }
        if (shouldRelease) {
            session.engine.release()
        }
    }

    private fun isActiveSession(sessionId: Long): Boolean {
        return synchronized(sessionLock) { activeSession?.id == sessionId }
    }

    private fun handleStreamingFinalResult(session: RecordingSession, rawText: String) {
        val cleaned = rawText.trim()
        var durationToSave: Long? = null
        val streamingFile: File?

        synchronized(sessionLock) {
            if (session.isFinished) return
            if (cleaned.isNotEmpty() && !session.resultSaved) {
                session.resultSaved = true
                durationToSave = session.stoppedDurationSecs ?: if (session.startMs > 0L) {
                    ((clock() - session.startMs) / 1000L).coerceAtLeast(1L)
                } else {
                    1L
                }
            }
            streamingFile = session.streamingWavFile
            session.streamingWavFile = null
        }

        _isListening.value = false
        _statusDetail.value = null

        if (streamingFile != null) {
            RecordingsCleanup.deleteTranscribedWavIfManaged(
                getApplication<Application>().cacheDir,
                streamingFile,
                _pendingRetry.value?.file
            )
        }

        if (cleaned.isNotEmpty()) {
            _liveTranscript.value = cleaned
            _lastResultEngineName.value = session.engine.displayName
            _matchError.value = null
            _sttStatus.value = SttStatus.IDLE
            durationToSave?.let { secs ->
                saveTranscription(
                    cleaned,
                    session.engine.displayName,
                    secs,
                    source = "app",
                    language = session.language
                )
            }
        } else {
            _sttStatus.value = SttStatus.IDLE
        }

        finishSession(session)
    }

    private fun handleStreamingError(session: RecordingSession, errorMsg: String) {
        val streamingFile = synchronized(sessionLock) {
            if (session.isFinished) return
            val f = session.streamingWavFile
            session.streamingWavFile = null
            f
        }
        if (streamingFile != null) {
            RecordingsCleanup.deleteTranscribedWavIfManaged(
                getApplication<Application>().cacheDir,
                streamingFile,
                _pendingRetry.value?.file
            )
        }
        _isListening.value = false
        _statusDetail.value = null
        _sttStatus.value = SttStatus.ERROR
        _matchError.value = errorMsg
        finishSession(session)
    }

    private fun closeStreamingSession(session: RecordingSession) {
        val (needsRecorderClose, streamingFile) = synchronized(sessionLock) {
            if (session.isFinished) return
            val closeRecorder = session.isRecording && session.engine.requiresAudioRecorder()
            session.isRecording = false
            val file = session.streamingWavFile
            session.streamingWavFile = null
            closeRecorder to file
        }

        val finalWav = if (needsRecorderClose) {
            val stopped = try {
                audioRecorder.stop()
            } catch (_: Exception) {
                null
            }
            audioRecorder.pcmCallback = null
            stopped ?: streamingFile
        } else {
            streamingFile
        }

        if (finalWav != null) {
            RecordingsCleanup.deleteTranscribedWavIfManaged(
                getApplication<Application>().cacheDir,
                finalWav,
                _pendingRetry.value?.file
            )
        }

        _isListening.value = false
        _statusDetail.value = null
        finishSession(session)
    }

    private fun handleStreamingStatus(session: RecordingSession, newStatus: SttStatus) {
        if (!isActiveSession(session.id)) return
        when (newStatus) {
            SttStatus.READY_TO_SPEAK, SttStatus.LISTENING -> {
                synchronized(sessionLock) {
                    if (session.isFinished) return
                    session.hasStartedListening = true
                }
                _sttStatus.value = newStatus
                _isListening.value = true
            }
            SttStatus.PROCESSING, SttStatus.TRANSCRIBING -> {
                synchronized(sessionLock) {
                    if (session.isFinished) return
                    session.hasStartedListening = true
                }
                _sttStatus.value = newStatus
                _isListening.value = false
            }
            SttStatus.IDLE -> {
                val shouldClose = synchronized(sessionLock) {
                    !session.isFinished && session.hasStartedListening
                }
                if (!shouldClose) return
                _sttStatus.value = SttStatus.IDLE
                closeStreamingSession(session)
            }
            SttStatus.NO_SPEECH, SttStatus.CANCELLED, SttStatus.ERROR -> {
                _sttStatus.value = newStatus
                closeStreamingSession(session)
            }
            SttStatus.DOWNLOADING, SttStatus.INSTALLING, SttStatus.WAITING_FOR_WIFI, SttStatus.RETRYING, SttStatus.DECODING -> {
                _sttStatus.value = newStatus
                _isListening.value = false
            }
        }
    }

    fun retryPendingAudio() {
        val pending = _pendingRetry.value ?: return
        val engine = enginesMap[pending.engineId] ?: whisperApiEngine
        val app = getApplication<Application>()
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
                    _lastResultEngineName.value = engine.displayName
                    _matchError.value = null
                    _sttStatus.value = SttStatus.IDLE
                    RecordingsCleanup.deleteTranscribedWavIfManaged(app.cacheDir, pending.file, null)
                } else {
                    _matchError.value = formatEmptyResponseError(engine.id)
                    _sttStatus.value = SttStatus.NO_SPEECH
                    RecordingsCleanup.deleteTranscribedWavIfManaged(app.cacheDir, pending.file, null)
                }
            }.onFailure { ex ->
                _matchError.value = formatEngineError(ex)
                _sttStatus.value = if (ex is WhisperApiException.EmptyResponse || ex is GeminiApiException.EmptyResponse) {
                    SttStatus.NO_SPEECH
                } else {
                    SttStatus.ERROR
                }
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
            RecordingsCleanup.deleteTranscribedWavIfManaged(
                getApplication<Application>().cacheDir,
                pending.file,
                null
            )
        }
    }

    private fun formatEmptyResponseError(engineId: String): String {
        val lang = uiLanguage.value
        val isEn = lang.equals("en", ignoreCase = true)
        return when (engineId) {
            "whisper_api" -> {
                val ex = WhisperApiException.EmptyResponse()
                if (isEn) ex.messageEn else ex.messageEs
            }
            "whisper_cpp" -> {
                if (isEn) "No speech was detected in the audio or Whisper returned an empty response."
                else "No se detectó voz en el audio o Whisper devolvió una respuesta vacía."
            }
            "gemini_cloud" -> GeminiApiException.EmptyResponse().localizedMessage(lang)
            else -> if (isEn) "No speech detected in the audio." else "No se detectó voz en el audio."
        }
    }

    private fun formatEngineError(ex: Throwable): String {
        val lang = uiLanguage.value
        return when (ex) {
            is GeminiApiException -> ex.localizedMessage(lang)
            is WhisperApiException -> if (lang.equals("en", ignoreCase = true)) ex.messageEn else ex.messageEs
            else -> ex.localizedMessage ?: if (lang.equals("en", ignoreCase = true)) "STT Error" else "Error STT"
        }
    }

    fun processImportedFile(inputStream: InputStream, filename: String) {
        val app = getApplication<Application>()
        val engine = getFileTranscriptionEngine()
        if (engine == null) {
            try {
                inputStream.close()
            } catch (_: Exception) {}
            _matchError.value = if (uiLanguage.value == "en") {
                "No engine available for file transcription. Download Vosk or Whisper Tiny, or configure an API Key."
            } else {
                "No hay ningún motor disponible para transcribir archivos. Descarga Vosk o Whisper Tiny, o configura una API Key."
            }
            _statusDetail.value = null
            _sttStatus.value = SttStatus.ERROR
            return
        }
        val lang = currentLanguage.value

        fileTranscriptionJob?.cancel()

        fileTranscriptionJob = viewModelScope.launch(ioDispatcher) {
            _isFileTranscribing.value = true
            _progressBar.value = 0f
            _matchError.value = null
            _statusDetail.value = null
            _sttStatus.value = SttStatus.DECODING

            val tempSourceFile = RecordingsCleanup.createSafeTempImportFile(
                cacheDir = app.cacheDir,
                prefix = "imported_source_${System.currentTimeMillis()}_",
                rawFilename = filename
            )
            val targetWavFile = RecordingsCleanup.createSafeTempImportFile(
                cacheDir = app.cacheDir,
                prefix = "decoded_",
                rawFilename = "${System.currentTimeMillis()}.wav"
            )
            var generatedSegments: List<File> = emptyList()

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
                    isCancelled = { !isActive },
                    uiLanguage = uiLanguage.value
                )

                val segments = AudioDecoder.splitWavIfNecessary(decodedInfo.wavFile, 300, 3)
                generatedSegments = segments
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
                    _lastResultEngineName.value = engine.displayName
                    _statusDetail.value = null
                    _sttStatus.value = SttStatus.IDLE
                } else {
                    _statusDetail.value = null
                    _matchError.value = formatEmptyResponseError(engine.id)
                    _sttStatus.value = SttStatus.NO_SPEECH
                }
            } catch (_: CancellationException) {
                _statusDetail.value = null
                _sttStatus.value = SttStatus.CANCELLED
            } catch (ex: UnsupportedAudioFormatException) {
                _statusDetail.value = null
                _sttStatus.value = SttStatus.ERROR
                _matchError.value = if (uiLanguage.value.equals("en", ignoreCase = true)) {
                    "Unsupported format: ${ex.detectedFormat}. ${ex.message}"
                } else {
                    "Formato no soportado: ${ex.detectedFormat}. ${ex.message}"
                }
            } catch (e: Exception) {
                _statusDetail.value = null
                _sttStatus.value = if (e is WhisperApiException.EmptyResponse || e is GeminiApiException.EmptyResponse) {
                    SttStatus.NO_SPEECH
                } else {
                    SttStatus.ERROR
                }
                _matchError.value = formatEngineError(e)
            } finally {
                _progressBar.value = null
                _isFileTranscribing.value = false
                val pendingFile = _pendingRetry.value?.file
                RecordingsCleanup.deleteTranscribedWavIfManaged(app.cacheDir, tempSourceFile, pendingFile)
                RecordingsCleanup.deleteTranscribedWavIfManaged(app.cacheDir, targetWavFile, pendingFile)
                generatedSegments.forEach { seg ->
                    RecordingsCleanup.deleteTranscribedWavIfManaged(app.cacheDir, seg, pendingFile)
                }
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

    private fun saveTranscription(
        text: String,
        engineStr: String,
        durationSecs: Long,
        source: String,
        language: String = currentLanguage.value
    ) {
        val cleaned = text.trim()
        if (cleaned.isEmpty()) return
        viewModelScope.launch(ioDispatcher) {
            val item = TranscriptionItem(
                text = cleaned,
                engine = engineStr,
                durationSecs = durationSecs,
                timestamp = clock(),
                source = source,
                language = language
            )
            repository.insert(item)
        }
    }

    fun isSpeechOnDevice(): Boolean = speechManager.isOnDevice

    public override fun onCleared() {
        super.onCleared()
        synchronized(sessionLock) {
            activeSession?.isRecording = false
            activeSession?.isFinished = true
            activeSession = null
        }
        audioRecorder.pcmCallback = null
        audioRecorder.cancel()
        voskEngine.release()
        whisperLocalEngine.release()
        androidSttEngine.release()
        speechManager.destroy()
    }
}
