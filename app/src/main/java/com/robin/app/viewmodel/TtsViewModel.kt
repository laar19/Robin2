package com.robin.app.viewmodel

import android.app.Application
import android.content.Context
import android.speech.tts.TextToSpeech
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.robin.app.RobinApplication
import com.robin.app.speech.DownloadStatus
import com.robin.app.speech.ModelDownloadManager
import com.robin.app.speech.ModelState
import com.robin.app.tts.PiperEngine
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale

class TtsViewModel(application: Application) : AndroidViewModel(application) {
    private val TAG = "TtsViewModel"

    private val container = (application as RobinApplication).container
    val piperEngine: PiperEngine = container.piperEngine
    private val settingsRepo = container.settingsRepository

    private var tts: TextToSpeech? = null
    private val _ttsInitialized = MutableStateFlow(false)
    val ttsInitialized: StateFlow<Boolean> = _ttsInitialized.asStateFlow()

    val chosenTtsEngine = MutableStateFlow("android")
    val currentLanguage = MutableStateFlow("es")
    val uiLanguage = MutableStateFlow("es")
    private var latestWifiOnly = false

    val isPiperGenerating: StateFlow<Boolean> = piperEngine.isGenerating
    val isPiperPlaying: StateFlow<Boolean> = piperEngine.isPlaying
    val lastGeneratedPiperFile: StateFlow<File?> = piperEngine.lastGeneratedAudioFile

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

    init {
        // Init Android native TTS
        try {
            tts = TextToSpeech(application) { status ->
                if (status == TextToSpeech.SUCCESS) {
                    _ttsInitialized.value = true
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed initializing TextToSpeech", e)
        }

        viewModelScope.launch {
            settingsRepo.userSettingsFlow.collect { settings ->
                uiLanguage.value = settings.uiLanguage
                currentLanguage.value = settings.audioLanguage
                chosenTtsEngine.value = settings.defaultTtsEngine
                latestWifiOnly = settings.downloadWifiOnly
                if (!hasCustomStatus) {
                    _statusLabel.value = if (settings.uiLanguage == "en") "Idle" else "Inactivo"
                }
            }
        }

        checkPiperStatus()
        initPiperObservers()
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
                                _statusLabel.value = if (uiLanguage.value == "en") "Idle" else "Inactivo"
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
        isPiperDownloaded.value = ModelDownloadManager.isModelDownloaded(app, ModelDownloadManager.PIPER_ES) ||
                ModelDownloadManager.isModelDownloaded(app, ModelDownloadManager.PIPER_EN)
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
                if (uiLanguage.value == "en") "Waiting for Wi-Fi" else "Esperando Wi-Fi"
            } else {
                if (uiLanguage.value == "en") "Downloading..." else "Descargando..."
            }
        }
    }

    fun speakText(text: String) {
        if (text.isBlank()) return

        if (chosenTtsEngine.value == "piper") {
            val lang = currentLanguage.value
            val isAvail = piperEngine.isAvailable(lang)
            if (!isAvail) {
                val modelId = piperEngine.getModelIdForLanguage(lang)
                val msg = if (uiLanguage.value == "en")
                    "Piper voice for '$lang' ($modelId) is not installed. Please download it."
                else
                    "La voz de Piper para '$lang' ($modelId) no está instalada. Por favor descárgala."
                _statusLabel.value = if (uiLanguage.value == "en") "Model missing" else "Falta modelo"
                _errorMessage.value = msg
                return
            }

            viewModelScope.launch {
                hasCustomStatus = true
                _statusLabel.value = if (uiLanguage.value == "en") "Generating..." else "Generando..."
                val result = piperEngine.speak(text, lang, _currentTtsSpeechRate.value)
                result.onSuccess {
                    _statusLabel.value = if (uiLanguage.value == "en") "Playing Piper..." else "Reproduciendo Piper..."
                }.onFailure { ex ->
                    _statusLabel.value = if (uiLanguage.value == "en") "Piper Error" else "Error Piper"
                    _errorMessage.value = ex.localizedMessage ?: if (uiLanguage.value == "en") {
                        "Error synthesizing with Piper"
                    } else {
                        "Error al sintetizar con Piper"
                    }
                }
            }
            return
        }

        val systemTts = tts
        if (systemTts == null || !_ttsInitialized.value) {
            hasCustomStatus = true
            _statusLabel.value = if (uiLanguage.value == "en") "TTS not ready" else "TTS no listo"
            _errorMessage.value = if (uiLanguage.value == "en") {
                "Native TTS engine is not ready."
            } else {
                "El motor TTS nativo no está listo."
            }
            return
        }

        val locale = when (currentLanguage.value) {
            "en" -> Locale.US
            "pt" -> Locale("pt", "BR")
            "fr" -> Locale.FRANCE
            "de" -> Locale.GERMANY
            else -> Locale("es", "ES")
        }

        try {
            systemTts.language = locale
            systemTts.setSpeechRate(_currentTtsSpeechRate.value)
            systemTts.setPitch(_currentTtsPitch.value)
            systemTts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "robin_tts")
            _statusLabel.value = if (uiLanguage.value == "en") "Speaking..." else "Hablando..."
        } catch (e: Exception) {
            _errorMessage.value = e.localizedMessage
        }
    }

    fun shareExportedPiperAudio(context: Context) {
        val file = lastGeneratedPiperFile.value
        if (file != null && file.exists()) {
            piperEngine.shareAudio(context, file)
        } else {
            _errorMessage.value = if (uiLanguage.value == "en")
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
        piperEngine.release()
        try {
            tts?.stop()
            tts?.shutdown()
        } catch (_: Exception) {}
    }
}
