package com.robin.app.viewmodel

import android.app.Application
import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.robin.app.RobinApplication
import com.robin.app.data.SettingsRepository
import com.robin.app.data.normalizeAudioLanguage
import com.robin.app.speech.DownloadStatus
import com.robin.app.speech.ModelDownloadManager
import com.robin.app.speech.ModelState
import com.robin.app.tts.PiperEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

class TtsViewModel @JvmOverloads constructor(
    application: Application,
    settingsRepoOverride: SettingsRepository? = null,
    piperEngineOverride: PiperEngine? = null,
    initializeSystemTts: Boolean = true,
    private val observeCatalogUpdates: Boolean = true,
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate
) : AndroidViewModel(application) {
    private val TAG = "TtsViewModel"

    private val container = (application as RobinApplication).container
    val piperEngine: PiperEngine = piperEngineOverride ?: container.piperEngine
    private val settingsRepo: SettingsRepository = settingsRepoOverride ?: container.settingsRepository

    private var tts: TextToSpeech? = null
    private val _ttsInitialized = MutableStateFlow(false)
    val ttsInitialized: StateFlow<Boolean> = _ttsInitialized.asStateFlow()

    val chosenTtsEngine = MutableStateFlow("android")
    val currentLanguage = MutableStateFlow("es")
    val uiLanguage = MutableStateFlow("es")
    private var latestWifiOnly = false
    private val audioLanguageLock = Any()
    private var pendingAudioLanguage: String? = null

    val isPiperGenerating: StateFlow<Boolean> = piperEngine.isGenerating
    val isPiperPlaying: StateFlow<Boolean> = piperEngine.isPlaying
    val lastGeneratedPiperFile: StateFlow<File?> = piperEngine.lastGeneratedAudioFile

    private val _isSpeaking = MutableStateFlow(false)
    val isSpeaking: StateFlow<Boolean> = _isSpeaking.asStateFlow()

    private val utteranceCounter = AtomicLong(0L)
    @Volatile
    private var activeUtteranceId: String? = null
    private val piperRequestCounter = AtomicLong(0L)
    @Volatile
    private var activePiperRequestId: Long = 0L
    private var piperJob: Job? = null

    private val _currentTtsSpeechRate = MutableStateFlow(1.0f)
    val currentTtsSpeechRate: StateFlow<Float> = _currentTtsSpeechRate.asStateFlow()

    private val _currentTtsPitch = MutableStateFlow(1.0f)
    val currentTtsPitch: StateFlow<Float> = _currentTtsPitch.asStateFlow()

    private val _statusLabel = MutableStateFlow("Inactivo")
    val statusLabel: StateFlow<String> = _statusLabel.asStateFlow()
    private var hasCustomStatus = false

    private val _errorMessage = MutableStateFlow<String?>(null)
    val errorMessage: StateFlow<String?> = _errorMessage.asStateFlow()

    private val _importedTtsText = MutableSharedFlow<String>(extraBufferCapacity = 1)
    val importedTtsText: SharedFlow<String> = _importedTtsText.asSharedFlow()

    val isPiperDownloaded = MutableStateFlow(false)
    val modelStatesMap = MutableStateFlow<Map<String, ModelState>>(emptyMap())

    private fun idleLabel(lang: String = uiLanguage.value): String =
        if (lang.equals("en", ignoreCase = true)) "Idle" else "Inactivo"

    private fun speakingLabel(lang: String = uiLanguage.value): String =
        if (lang.equals("en", ignoreCase = true)) "Speaking..." else "Hablando..."

    private fun playingLabel(lang: String = uiLanguage.value): String =
        if (lang.equals("en", ignoreCase = true)) "Playing..." else "Reproduciendo..."

    private fun isEnUi(): Boolean = uiLanguage.value.equals("en", ignoreCase = true)

    private fun postOnMain(block: () -> Unit) {
        viewModelScope.launch(mainDispatcher) {
            block()
        }
    }

    internal fun createUtteranceProgressListener(): UtteranceProgressListener {
        return object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {
                postOnMain {
                    if (utteranceId == null || utteranceId != activeUtteranceId) return@postOnMain
                    _errorMessage.value = null
                    _isSpeaking.value = true
                    hasCustomStatus = true
                    _statusLabel.value = speakingLabel()
                }
            }

            override fun onDone(utteranceId: String?) {
                postOnMain {
                    if (utteranceId == null || utteranceId != activeUtteranceId) return@postOnMain
                    activeUtteranceId = null
                    _isSpeaking.value = false
                    hasCustomStatus = false
                    _statusLabel.value = idleLabel()
                }
            }

            override fun onStop(utteranceId: String?, interrupted: Boolean) {
                postOnMain {
                    if (utteranceId == null || utteranceId != activeUtteranceId) return@postOnMain
                    activeUtteranceId = null
                    _isSpeaking.value = false
                    hasCustomStatus = false
                    _statusLabel.value = idleLabel()
                }
            }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                handleUtteranceError(utteranceId, null)
            }

            override fun onError(utteranceId: String?, errorCode: Int) {
                handleUtteranceError(utteranceId, errorCode)
            }
        }
    }

    private fun handleUtteranceError(utteranceId: String?, errorCode: Int?) {
        postOnMain {
            if (utteranceId == null || utteranceId != activeUtteranceId) return@postOnMain
            activeUtteranceId = null
            _isSpeaking.value = false
            hasCustomStatus = true
            _statusLabel.value = if (isEnUi()) "TTS Error" else "Error TTS"
            val suffix = if (errorCode != null) " ($errorCode)" else ""
            _errorMessage.value = if (isEnUi()) {
                "Android TTS playback error$suffix."
            } else {
                "Error de reproducción en Android TTS$suffix."
            }
        }
    }

    internal fun attachSystemTtsForTest(testTts: TextToSpeech?, initialized: Boolean = true): UtteranceProgressListener {
        val listener = createUtteranceProgressListener()
        tts = testTts
        _ttsInitialized.value = initialized
        try {
            testTts?.setOnUtteranceProgressListener(listener)
        } catch (_: Exception) {
        }
        return listener
    }

    init {
        if (initializeSystemTts) {
            try {
                tts = TextToSpeech(application) { status ->
                    if (status == TextToSpeech.SUCCESS) {
                        tts?.setOnUtteranceProgressListener(createUtteranceProgressListener())
                        _ttsInitialized.value = true
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed initializing TextToSpeech", e)
            }
        }

        viewModelScope.launch {
            settingsRepo.userSettingsFlow.collect { settings ->
                uiLanguage.value = settings.uiLanguage
                val incomingAudio = normalizeAudioLanguage(settings.audioLanguage)
                val audioToApply = synchronized(audioLanguageLock) {
                    when (val pending = pendingAudioLanguage) {
                        null -> incomingAudio
                        incomingAudio -> {
                            pendingAudioLanguage = null
                            incomingAudio
                        }
                        else -> pending
                    }
                }
                val audioChanged = currentLanguage.value != audioToApply
                currentLanguage.value = audioToApply
                chosenTtsEngine.value = settings.defaultTtsEngine
                latestWifiOnly = settings.downloadWifiOnly
                if (!hasCustomStatus) {
                    _statusLabel.value = idleLabel(settings.uiLanguage)
                }
                if (audioChanged) {
                    checkPiperStatus()
                }
            }
        }

        viewModelScope.launch(mainDispatcher) {
            piperEngine.isPlaying.collect { playing ->
                if (playing) {
                    hasCustomStatus = true
                    _statusLabel.value = playingLabel()
                } else if (hasCustomStatus &&
                    (_statusLabel.value == "Playing..." || _statusLabel.value == "Reproduciendo..." ||
                        _statusLabel.value == "Playing Piper..." || _statusLabel.value == "Reproduciendo Piper...")
                ) {
                    hasCustomStatus = false
                    _statusLabel.value = idleLabel()
                }
            }
        }

        if (observeCatalogUpdates) {
            checkPiperStatus()
            initPiperObservers()
        }
    }

    fun setAudioLanguage(lang: String) {
        val normalized = normalizeAudioLanguage(lang)
        synchronized(audioLanguageLock) {
            pendingAudioLanguage = normalized
        }
        currentLanguage.value = normalized
        checkPiperStatus()
        viewModelScope.launch {
            settingsRepo.setAudioLanguage(normalized)
        }
    }

    fun refreshModelStates() {
        val app = getApplication<Application>()
        val updated = modelStatesMap.value.toMutableMap()
        listOf(ModelDownloadManager.PIPER_ES, ModelDownloadManager.PIPER_EN).forEach { modelId ->
            updated[modelId] = ModelDownloadManager.getSnapshotState(app, modelId, latestWifiOnly)
        }
        modelStatesMap.value = updated
        checkPiperStatus()
    }

    private fun initPiperObservers() {
        val app = getApplication<Application>()
        listOf(ModelDownloadManager.PIPER_ES, ModelDownloadManager.PIPER_EN).forEach { modelId ->
            viewModelScope.launch {
                ModelDownloadManager.getModelStateFlow(app, modelId, settingsRepo).collect { state ->
                    val updated = modelStatesMap.value.toMutableMap()
                    updated[modelId] = state
                    modelStatesMap.value = updated
                    checkPiperStatus()
                    when (state.status) {
                        DownloadStatus.WAITING_FOR_WIFI,
                        DownloadStatus.RETRYING,
                        DownloadStatus.DOWNLOADING,
                        DownloadStatus.INSTALLING -> {
                            hasCustomStatus = true
                            _statusLabel.value = ModelDownloadManager.formatDownloadProgressLabel(state, uiLanguage.value)
                        }
                        DownloadStatus.INSTALLED -> {
                            if (hasCustomStatus && (
                                    _statusLabel.value.startsWith("Downloading") ||
                                    _statusLabel.value.startsWith("Descargando") ||
                                    _statusLabel.value.startsWith("Installing") ||
                                    _statusLabel.value.startsWith("Instalando") ||
                                    _statusLabel.value.startsWith("Retrying") ||
                                    _statusLabel.value.startsWith("Reintentando") ||
                                    _statusLabel.value.startsWith("Waiting") ||
                                    _statusLabel.value.startsWith("Esperando")
                                )
                            ) {
                                hasCustomStatus = false
                                _statusLabel.value = idleLabel()
                            }
                        }
                        else -> Unit
                    }
                }
            }
        }
    }

    fun checkPiperStatus() {
        val app = getApplication<Application>()
        val modelId = piperEngine.getModelIdForLanguage(currentLanguage.value)
        isPiperDownloaded.value = ModelDownloadManager.isModelDownloaded(app, modelId)
    }

    fun setSpeechRate(rate: Float) {
        _currentTtsSpeechRate.value = rate
    }

    fun setPitch(pitch: Float) {
        _currentTtsPitch.value = pitch
    }

    fun setChosenTtsEngine(engine: String) {
        chosenTtsEngine.value = engine
        viewModelScope.launch {
            settingsRepo.setDefaultTtsEngine(engine)
        }
    }

    fun downloadPiperModel(modelId: String) {
        val app = getApplication<Application>()
        viewModelScope.launch {
            val wifiOnly = ModelDownloadManager.enqueueDownloadRespectingSettings(app, modelId, settingsRepo)
            _statusLabel.value = if (wifiOnly && ModelDownloadManager.isMeteredOrNonWifi(app)) {
                if (isEnUi()) "Waiting for Wi-Fi" else "Esperando Wi-Fi"
            } else {
                if (isEnUi()) "Downloading..." else "Descargando..."
            }
        }
    }

    fun speakText(text: String) {
        if (text.isBlank()) return

        _errorMessage.value = null

        if (chosenTtsEngine.value == "piper") {
            val lang = normalizeAudioLanguage(currentLanguage.value)
            val isAvail = piperEngine.isAvailable(lang)
            if (!isAvail) {
                val modelId = piperEngine.getModelIdForLanguage(lang)
                val langTag = lang.uppercase()
                val msg = if (isEnUi())
                    "Piper voice for $langTag ($modelId) is not installed. Please download it."
                else
                    "La voz de Piper para $langTag ($modelId) no está instalada. Por favor descárgala."
                hasCustomStatus = true
                _statusLabel.value = if (isEnUi()) "Model missing" else "Falta modelo"
                _errorMessage.value = msg
                return
            }

            // Cancel any previous Piper or Android TTS playback cleanly
            activeUtteranceId = null
            _isSpeaking.value = false
            try { tts?.stop() } catch (_: Exception) {}
            val myPiperRequestId = piperRequestCounter.incrementAndGet()
            activePiperRequestId = myPiperRequestId
            piperJob?.cancel()

            piperJob = viewModelScope.launch(mainDispatcher) {
                hasCustomStatus = true
                _statusLabel.value = if (isEnUi()) "Generating..." else "Generando..."
                try {
                    val result = piperEngine.speak(text, lang, _currentTtsSpeechRate.value)
                    if (activePiperRequestId != myPiperRequestId) return@launch
                    result.onSuccess {
                        activePiperRequestId = 0L
                        hasCustomStatus = false
                        _statusLabel.value = idleLabel()
                    }.onFailure { ex ->
                        activePiperRequestId = 0L
                        hasCustomStatus = true
                        _statusLabel.value = if (isEnUi()) "Piper Error" else "Error Piper"
                        _errorMessage.value = ex.localizedMessage ?: if (isEnUi()) {
                            "Error synthesizing with Piper"
                        } else {
                            "Error al sintetizar con Piper"
                        }
                    }
                } catch (_: CancellationException) {
                    if (activePiperRequestId == myPiperRequestId) {
                        activePiperRequestId = 0L
                        hasCustomStatus = false
                        _statusLabel.value = idleLabel()
                    }
                }
            }
            return
        }

        val systemTts = tts
        if (systemTts == null || !_ttsInitialized.value) {
            hasCustomStatus = true
            _statusLabel.value = if (isEnUi()) "TTS not ready" else "TTS no listo"
            _errorMessage.value = if (isEnUi()) {
                "Native TTS engine is not ready."
            } else {
                "El motor TTS nativo no está listo."
            }
            return
        }

        // Stop any running Piper audio before starting Android TTS
        activePiperRequestId = 0L
        piperJob?.cancel()
        piperJob = null
        piperEngine.stopPlayback()

        val audioLang = normalizeAudioLanguage(currentLanguage.value)
        val locale = if (audioLang == "en") Locale.US else Locale("es", "ES")
        val langTag = audioLang.uppercase()

        try {
            val langResult = systemTts.setLanguage(locale)
            if (langResult == TextToSpeech.LANG_MISSING_DATA) {
                activeUtteranceId = null
                _isSpeaking.value = false
                hasCustomStatus = true
                _statusLabel.value = if (isEnUi()) "Language data missing" else "Faltan datos de idioma"
                _errorMessage.value = if (isEnUi()) {
                    "Android TTS voice data for $langTag is missing. Install it in system voice settings or use Piper."
                } else {
                    "Faltan los datos de voz de Android TTS para $langTag. Instálalos en los ajustes de voz del sistema o usa Piper."
                }
                return
            }
            if (langResult == TextToSpeech.LANG_NOT_SUPPORTED) {
                activeUtteranceId = null
                _isSpeaking.value = false
                hasCustomStatus = true
                _statusLabel.value = if (isEnUi()) "Language not supported" else "Idioma no compatible"
                _errorMessage.value = if (isEnUi()) {
                    "Language $langTag is not supported by Android TTS. Use Piper instead."
                } else {
                    "El idioma $langTag no es compatible con Android TTS. Usa Piper."
                }
                return
            }

            systemTts.setSpeechRate(_currentTtsSpeechRate.value)
            systemTts.setPitch(_currentTtsPitch.value)

            val utteranceId = "robin_tts_${utteranceCounter.incrementAndGet()}"
            activeUtteranceId = utteranceId
            val speakResult = systemTts.speak(text, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
            if (speakResult == TextToSpeech.ERROR) {
                activeUtteranceId = null
                _isSpeaking.value = false
                hasCustomStatus = true
                _statusLabel.value = if (isEnUi()) "TTS Error" else "Error TTS"
                _errorMessage.value = if (isEnUi()) {
                    "Android TTS could not start speaking."
                } else {
                    "Android TTS no pudo iniciar la lectura."
                }
            } else {
                _isSpeaking.value = true
                hasCustomStatus = true
                _statusLabel.value = speakingLabel()
            }
        } catch (e: Exception) {
            activeUtteranceId = null
            _isSpeaking.value = false
            hasCustomStatus = true
            _statusLabel.value = if (isEnUi()) "TTS Error" else "Error TTS"
            _errorMessage.value = e.localizedMessage ?: if (isEnUi()) "Android TTS error." else "Error de Android TTS."
        }
    }

    fun stopSpeaking() {
        activeUtteranceId = null
        activePiperRequestId = 0L
        piperJob?.cancel()
        piperJob = null
        piperEngine.stopPlayback()
        try {
            tts?.stop()
        } catch (_: Exception) {
        }
        _isSpeaking.value = false
        _errorMessage.value = null
        hasCustomStatus = false
        _statusLabel.value = idleLabel()
    }

    fun shareExportedPiperAudio(context: Context) {
        val file = lastGeneratedPiperFile.value
        if (file != null && file.exists()) {
            piperEngine.shareAudio(context, file)
        } else {
            _errorMessage.value = if (isEnUi())
                "No generated Piper audio available to export. Synthesize speech first."
            else
                "No hay audio de Piper generado para exportar. Sintetiza primero."
        }
    }

    fun loadText(text: String) {
        _importedTtsText.tryEmit(text)
    }

    override fun onCleared() {
        super.onCleared()
        activeUtteranceId = null
        activePiperRequestId = 0L
        piperJob?.cancel()
        piperJob = null
        piperEngine.release()
        try {
            tts?.stop()
            tts?.shutdown()
        } catch (_: Exception) {}
    }
}
