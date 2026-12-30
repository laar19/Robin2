package com.robin.app.viewmodel

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.robin.app.RobinApplication
import com.robin.app.api.WhisperApiClient
import com.robin.app.api.WhisperApiException
import com.robin.app.data.RobinUserSettings
import com.robin.app.data.SecureStorage
import com.robin.app.data.SettingsRepository
import com.robin.app.speech.DownloadStatus
import com.robin.app.speech.ModelDownloadManager
import com.robin.app.speech.ModelState
import com.robin.app.speech.SpeechModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class SettingsViewModel(application: Application) : AndroidViewModel(application) {

    private val container = (application as RobinApplication).container
    private val settingsRepo: SettingsRepository = container.settingsRepository
    private val secureStorage: SecureStorage = container.secureStorage

    val userSettings: StateFlow<RobinUserSettings> = settingsRepo.userSettingsFlow
        .stateIn(viewModelScope, kotlinx.coroutines.flow.SharingStarted.Eagerly, RobinUserSettings())

    // API Keys (Encrypted in Keystore)
    val whisperApiKey = MutableStateFlow("")
    val geminiApiKey = MutableStateFlow("")

    // Testing connection state
    private val _testConnectionResult = MutableStateFlow<String?>(null)
    val testConnectionResult: StateFlow<String?> = _testConnectionResult.asStateFlow()

    private val _isTestingConnection = MutableStateFlow(false)
    val isTestingConnection: StateFlow<Boolean> = _isTestingConnection.asStateFlow()

    // Models catalog
    val speechModels = MutableStateFlow<List<SpeechModel>>(emptyList())
    val modelStatesMap = MutableStateFlow<Map<String, ModelState>>(emptyMap())
    val totalModelsStorageBytes = MutableStateFlow(0L)

    init {
        // Load API keys from Keystore
        whisperApiKey.value = secureStorage.getDecrypted("whisper_api_key", "")
        geminiApiKey.value = secureStorage.getDecrypted("gemini_api_key", "")

        speechModels.value = ModelDownloadManager.loadCatalog(application)
        totalModelsStorageBytes.value = ModelDownloadManager.getTotalModelsStorageBytes(application)
        initModelObservers()
    }

    private fun initModelObservers() {
        val app = getApplication<Application>()
        speechModels.value.forEach { model ->
            viewModelScope.launch {
                ModelDownloadManager.getModelStateFlow(app, model.id, settingsRepo).collect { state ->
                    val updated = modelStatesMap.value.toMutableMap()
                    updated[model.id] = state
                    modelStatesMap.value = updated
                    totalModelsStorageBytes.value = ModelDownloadManager.getTotalModelsStorageBytes(app)
                }
            }
        }
    }

    fun setUiLanguage(lang: String) {
        viewModelScope.launch {
            settingsRepo.setUiLanguage(lang)
        }
    }

    fun setDarkMode(enabled: Boolean) {
        viewModelScope.launch {
            settingsRepo.setDarkMode(enabled)
        }
    }

    fun setWhisperApiKey(key: String) {
        val trimmed = key.trim()
        whisperApiKey.value = trimmed
        secureStorage.putEncrypted("whisper_api_key", trimmed)
    }

    fun setGeminiApiKey(key: String) {
        val trimmed = key.trim()
        geminiApiKey.value = trimmed
        secureStorage.putEncrypted("gemini_api_key", trimmed)
    }

    fun setWhisperApiEndpoint(endpoint: String) {
        viewModelScope.launch {
            settingsRepo.setWhisperApiEndpoint(endpoint.trim())
        }
    }

    fun setSttModelName(name: String) {
        viewModelScope.launch {
            settingsRepo.setSttModelName(name.trim())
        }
    }

    fun setTtsModelName(name: String) {
        viewModelScope.launch {
            settingsRepo.setTtsModelName(name.trim())
        }
    }

    fun setGeminiModelName(name: String) {
        viewModelScope.launch {
            settingsRepo.setGeminiModelName(name.trim())
        }
    }

    fun setSaveImeFloatingHistory(enabled: Boolean) {
        viewModelScope.launch {
            settingsRepo.setSaveImeFloatingHistory(enabled)
        }
    }

    fun setDownloadWifiOnly(enabled: Boolean) {
        viewModelScope.launch {
            settingsRepo.setDownloadWifiOnly(enabled)
            val app = getApplication<Application>()
            // If any model is currently queued/waiting (not RUNNING), re-enqueue with the updated
            // network constraint so resolveWorkPolicy replaces only waiting work and keeps RUNNING work.
            speechModels.value.forEach { model ->
                val state = ModelDownloadManager.getSnapshotState(app, model.id, enabled)
                if (state.status == DownloadStatus.WAITING_FOR_WIFI || state.status == DownloadStatus.ENQUEUED) {
                    ModelDownloadManager.downloadModel(app, model.id, wifiOnly = enabled)
                }
            }
            refreshModelStates()
        }
    }

    fun refreshModelStates() {
        val app = getApplication<Application>()
        val wifiOnly = userSettings.value.downloadWifiOnly
        val updated = modelStatesMap.value.toMutableMap()
        speechModels.value.forEach { model ->
            updated[model.id] = ModelDownloadManager.getSnapshotState(app, model.id, wifiOnly)
        }
        modelStatesMap.value = updated
        totalModelsStorageBytes.value = ModelDownloadManager.getTotalModelsStorageBytes(app)
    }

    fun setMaxHistoryItemsLimit(limit: Int) {
        viewModelScope.launch {
            settingsRepo.setMaxHistoryItemsLimit(limit)
            container.transcriptionRepository.enforceLimit(limit)
        }
    }

    fun downloadModel(modelId: String) {
        viewModelScope.launch {
            ModelDownloadManager.enqueueDownloadRespectingSettings(getApplication(), modelId, settingsRepo)
        }
    }

    fun cancelDownload(modelId: String) {
        ModelDownloadManager.cancelDownload(getApplication(), modelId)
    }

    fun deleteModel(modelId: String) {
        ModelDownloadManager.deleteModel(getApplication(), modelId)
        totalModelsStorageBytes.value = ModelDownloadManager.getTotalModelsStorageBytes(getApplication())
    }

    fun isNetworkAvailable(): Boolean {
        val cm = getApplication<Application>().getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
    }

    fun testWhisperApiConnection() {
        val key = whisperApiKey.value
        val uiLang = userSettings.value.uiLanguage
        if (key.isBlank()) {
            _testConnectionResult.value = if (uiLang == "en")
                "Error: Please configure your API Key first."
            else
                "Error: Configura tu clave de API primero."
            return
        }

        val endpoint = userSettings.value.whisperApiEndpoint
        if (!WhisperApiClient.validateEndpoint(endpoint)) {
            _testConnectionResult.value = if (uiLang == "en")
                "Error: ${WhisperApiException.InsecureEndpoint(endpoint).messageEn}"
            else
                "Error: ${WhisperApiException.InsecureEndpoint(endpoint).messageEs}"
            return
        }

        if (!isNetworkAvailable()) {
            _testConnectionResult.value = if (uiLang == "en") "Error: No Internet connection." else "Error: Sin conexión a Internet."
            return
        }

        _isTestingConnection.value = true
        _testConnectionResult.value = null

        viewModelScope.launch {
            val result = WhisperApiClient.testConnection(
                apiKey = key,
                endpointUrl = endpoint,
                model = userSettings.value.sttModelName
            )
            _isTestingConnection.value = false
            result.onSuccess { (code, _) ->
                _testConnectionResult.value = if (code in 200..299) {
                    if (uiLang == "en") "Success (HTTP $code): Connection verified!" else "Éxito (HTTP $code): ¡Conexión verificada!"
                } else {
                    if (uiLang == "en") "Error: Server returned HTTP $code" else "Error: El servidor devolvió HTTP $code"
                }
            }.onFailure { ex ->
                val msg = if (ex is WhisperApiException) {
                    if (uiLang == "en") ex.messageEn else ex.messageEs
                } else {
                    ex.localizedMessage ?: if (uiLang == "en") "Connection error" else "Error de conexión"
                }
                _testConnectionResult.value = "Error: $msg"
            }
        }
    }
}
