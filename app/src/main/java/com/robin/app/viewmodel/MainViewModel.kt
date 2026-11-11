package com.robin.app.viewmodel

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.speech.tts.TextToSpeech
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.robin.app.api.GeminiClient
import com.robin.app.api.WhisperApiClient
import com.robin.app.api.WhisperApiException
import com.robin.app.audio.AudioRecorder
import com.robin.app.speech.engines.AndroidSttEngine
import com.robin.app.speech.engines.GeminiSttEngine
import com.robin.app.speech.engines.SttEngine
import com.robin.app.speech.engines.VoskEngine
import com.robin.app.speech.engines.WhisperApiEngine
import com.robin.app.data.AppDatabase
import com.robin.app.data.TranscriptionItem
import com.robin.app.data.TranscriptionRepository
import com.robin.app.speech.SpeechManager
import com.robin.app.speech.ModelDownloadManager
import com.robin.app.speech.SpeechModel
import com.robin.app.speech.ModelState
import com.robin.app.speech.DownloadStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.io.File
import java.io.InputStream
import java.util.Locale

data class PendingAudioRetry(
    val file: File,
    val durationSecs: Long,
    val language: String
)

class MainViewModel(application: Application) : AndroidViewModel(application) {
    private val TAG = "MainViewModel"

    // Database & Repository
    private val repository: TranscriptionRepository
    val historyItems: StateFlow<List<TranscriptionItem>>

    // Speech Managers & State
    private val speechManager: SpeechManager
    val isListening: StateFlow<Boolean>
    val liveTranscript: StateFlow<String>
    val matchError: StateFlow<String?>

    // Reusable AudioRecorder for real hardware audio capture
    val audioRecorder: AudioRecorder = AudioRecorder(application)
    val rmsLevel: StateFlow<Float> = audioRecorder.rmsLevel

    // Text to import into TTS Tab
    private val _importedTtsText = MutableSharedFlow<String>(extraBufferCapacity = 1)
    val importedTtsText: SharedFlow<String> = _importedTtsText.asSharedFlow()

    // Native TTS Engine
    private var tts: TextToSpeech? = null
    private val _ttsInitialized = MutableStateFlow(false)
    val ttsInitialized = _ttsInitialized.asStateFlow()

    // Config & Preferences States
    val currentLanguage = MutableStateFlow("es") // "es", "en", "pt", "fr", "de"
    val chosenEngine = MutableStateFlow("android_stt") // "android_stt", "whisper_api", "gemini_cloud", "vosk", "whisper_cpp"
    val chosenTtsEngine = MutableStateFlow("android") // "android", "piper"
    val isDarkMode = MutableStateFlow(false)

    // Persistent Bilingual & API configs
    val uiLanguage = MutableStateFlow("es")
    val whisperApiKey = MutableStateFlow("")
    val geminiApiKey = MutableStateFlow("")
    val whisperApiEndpoint = MutableStateFlow("https://api.openai.com/v1/audio/transcriptions")
    val sttModelName = MutableStateFlow("whisper-1")
    val ttsModelName = MutableStateFlow("tts-1")
    val saveImeFloatingHistory = MutableStateFlow(true)

    // SecureStorage instance for AES-256-GCM Keystore encrypted storage
    private val secureStorage = com.robin.app.data.SecureStorage(application)

    // Speech-to-Text Engines (Polymorphic SttEngine architecture)
    val voskEngine: VoskEngine = VoskEngine(application)
    val whisperLocalEngine: com.robin.app.speech.engines.WhisperLocalEngine = com.robin.app.speech.engines.WhisperLocalEngine(application)
    val androidSttEngine: AndroidSttEngine by lazy { AndroidSttEngine(speechManager) }
    val whisperApiEngine: WhisperApiEngine by lazy {
        WhisperApiEngine(
            apiKeyProvider = { whisperApiKey.value },
            endpointProvider = { whisperApiEndpoint.value },
            modelNameProvider = { sttModelName.value },
            isNetworkAvailableProvider = { isNetworkAvailable() }
        )
    }
    val geminiSttEngine: GeminiSttEngine by lazy {
        GeminiSttEngine(
            apiKeyProvider = { geminiApiKey.value },
            isNetworkAvailableProvider = { isNetworkAvailable() }
        )
    }

    // Text-to-Speech Engines
    val piperEngine: com.robin.app.tts.PiperEngine = com.robin.app.tts.PiperEngine(application)
    val isPiperGenerating: StateFlow<Boolean> = piperEngine.isGenerating
    val isPiperPlaying: StateFlow<Boolean> = piperEngine.isPlaying
    val lastGeneratedPiperFile: StateFlow<File?> = piperEngine.lastGeneratedAudioFile

    private val enginesMap: Map<String, SttEngine> by lazy {
        mapOf(
            "android_stt" to androidSttEngine,
            "vosk" to voskEngine,
            "whisper_cpp" to whisperLocalEngine,
            "whisper_api" to whisperApiEngine,
            "gemini_cloud" to geminiSttEngine
        )
    }

    fun getActiveSttEngine(): SttEngine {
        return enginesMap[chosenEngine.value] ?: androidSttEngine
    }

    fun setChosenEngine(newEngineKey: String) {
        if (chosenEngine.value == "vosk" && newEngineKey != "vosk") {
            voskEngine.release()
        }
        if (chosenEngine.value == "whisper_cpp" && newEngineKey != "whisper_cpp") {
            whisperLocalEngine.release()
        }
        chosenEngine.value = newEngineKey
    }

    // On-demand Models Download Status Flow
    val isVoskDownloaded = MutableStateFlow(false)
    val isWhisperDownloaded = MutableStateFlow(false)
    val isPiperDownloaded = MutableStateFlow(false)

    // Speech Models Catalog & Download States (Phase 5)
    val downloadWifiOnly = MutableStateFlow(false)
    val speechModels = MutableStateFlow<List<SpeechModel>>(emptyList())
    private val _modelStatesMap = MutableStateFlow<Map<String, ModelState>>(emptyMap())
    val modelStatesMap: StateFlow<Map<String, ModelState>> = _modelStatesMap.asStateFlow()
    val totalModelsStorageBytes = MutableStateFlow(0L)

    // UI Loading & feedback transitions
    private val _progressBar = MutableStateFlow<Float?>(null)
    val progressBar = _progressBar.asStateFlow()

    private val _statusLabel = MutableStateFlow("Inactivo")
    val statusLabel = _statusLabel.asStateFlow()

    private val _currentTtsSpeechRate = MutableStateFlow(1.0f)
    val currentTtsSpeechRate = _currentTtsSpeechRate.asStateFlow()

    private val _currentTtsPitch = MutableStateFlow(1.0f)
    val currentTtsPitch = _currentTtsPitch.asStateFlow()

    // Connection test status
    private val _testConnectionResult = MutableStateFlow<String?>(null)
    val testConnectionResult = _testConnectionResult.asStateFlow()

    private val _isTestingConnection = MutableStateFlow(false)
    val isTestingConnection = _isTestingConnection.asStateFlow()

    // Pending audio retry state for failed Whisper API calls
    private val _pendingRetry = MutableStateFlow<PendingAudioRetry?>(null)
    val pendingRetry: StateFlow<PendingAudioRetry?> = _pendingRetry.asStateFlow()

    // App Statistics Tracker
    val totalTranscriptions = MutableStateFlow(0)
    val totalSecondsProcessed = MutableStateFlow(0L)
    val totalCloudCost = MutableStateFlow(0.0)

    // Timestamp when recording began for exact real duration
    private var recordStartTime: Long = 0L

    fun getCalculatedDurationSecs(): Long {
        return if (recordStartTime > 0L) {
            ((System.currentTimeMillis() - recordStartTime) / 1000).coerceAtLeast(1)
        } else {
            1L
        }
    }

    fun isNetworkAvailable(): Boolean {
        val connectivityManager = getApplication<Application>().getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        if (connectivityManager != null) {
            val capabilities = connectivityManager.getNetworkCapabilities(connectivityManager.activeNetwork)
            if (capabilities != null) {
                if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) return true
                if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return true
                if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) return true
            }
        }
        return false
    }

    private fun initModelObservers(catalog: List<SpeechModel>) {
        catalog.forEach { model ->
            viewModelScope.launch {
                ModelDownloadManager.getModelStateFlow(getApplication(), model.id).collect { state ->
                    val current = _modelStatesMap.value.toMutableMap()
                    current[model.id] = state
                    _modelStatesMap.value = current
                    checkModelStatuses()
                    totalModelsStorageBytes.value = ModelDownloadManager.getTotalModelsStorageBytes(getApplication())
                }
            }
        }
    }

    fun setDownloadWifiOnly(enabled: Boolean) {
        downloadWifiOnly.value = enabled
        val app = getApplication<Application>()
        app.getSharedPreferences("robin_settings", Context.MODE_PRIVATE)
            .edit().putBoolean("download_wifi_only", enabled).apply()
    }

    fun checkModelStatuses() {
        val app = getApplication<Application>()
        isVoskDownloaded.value = ModelDownloadManager.isModelDownloaded(app, "vosk_es") || ModelDownloadManager.isModelDownloaded(app, "vosk_en")
        isWhisperDownloaded.value = ModelDownloadManager.isModelDownloaded(app, ModelDownloadManager.WHISPER_TINY)
        isPiperDownloaded.value = ModelDownloadManager.isModelDownloaded(app, ModelDownloadManager.PIPER_ES) || ModelDownloadManager.isModelDownloaded(app, ModelDownloadManager.PIPER_EN)
    }

    fun downloadModel(modelId: String) {
        val app = getApplication<Application>()
        val catalog = speechModels.value
        val model = catalog.firstOrNull { it.id == modelId }
        if (model == null || !model.available || model.url.isBlank()) {
            val name = model?.name ?: modelId
            val msg = if (uiLanguage.value == "en")
                "Model '$name' is not available yet (scheduled for Phase 7)."
            else
                "El modelo '$name' no está disponible todavía (se definirá en la Fase 7)."
            speechManager.setError(msg)
            return
        }

        ModelDownloadManager.downloadModel(app, modelId, downloadWifiOnly.value)
        _statusLabel.value = if (uiLanguage.value == "en") "Downloading..." else "Descargando..."
    }

    fun cancelDownload(modelId: String) {
        val app = getApplication<Application>()
        ModelDownloadManager.cancelDownload(app, modelId)
        _statusLabel.value = if (uiLanguage.value == "en") "Cancelled" else "Cancelado"
    }

    fun deleteModel(modelId: String) {
        val app = getApplication<Application>()
        ModelDownloadManager.deleteModel(app, modelId)
        checkModelStatuses()
        totalModelsStorageBytes.value = ModelDownloadManager.getTotalModelsStorageBytes(app)
        _statusLabel.value = if (uiLanguage.value == "en") "Model deleted" else "Modelo borrado"
    }

    /**
     * Cleans up stale WAV files from cacheDir/recordings that are older than 24 hours.
     */
    private fun cleanupStaleRecordings() {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val recordingsDir = File(getApplication<Application>().cacheDir, "recordings")
                if (recordingsDir.exists() && recordingsDir.isDirectory) {
                    val oneDayAgo = System.currentTimeMillis() - (24 * 60 * 60 * 1000L)
                    recordingsDir.listFiles()?.forEach { file ->
                        if (file.isFile && file.name.endsWith(".wav", ignoreCase = true)) {
                            // Don't delete if currently waiting as pending retry
                            val isPending = _pendingRetry.value?.file?.absolutePath == file.absolutePath
                            if (!isPending && file.lastModified() < oneDayAgo) {
                                file.delete()
                                Log.d(TAG, "Deleted stale cached recording: ${file.name}")
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Error cleaning up stale recordings", e)
            }
        }
    }

    init {
        // AppDatabase initialization
        val db = AppDatabase.getDatabase(application)
        repository = TranscriptionRepository(db.transcriptionDao())

        // Load persisted preferences
        val prefs = application.getSharedPreferences("robin_settings", Context.MODE_PRIVATE)
        uiLanguage.value = prefs.getString("ui_language", "es") ?: "es"
        whisperApiEndpoint.value = prefs.getString("whisper_api_endpoint", "https://api.openai.com/v1/audio/transcriptions") ?: "https://api.openai.com/v1/audio/transcriptions"
        sttModelName.value = prefs.getString("stt_model_name", "whisper-1") ?: "whisper-1"
        ttsModelName.value = prefs.getString("tts_model_name", "tts-1") ?: "tts-1"
        isDarkMode.value = prefs.getBoolean("is_dark_mode", false)
        saveImeFloatingHistory.value = prefs.getBoolean("save_ime_floating_history", true)

        // Migrate and read whisper_api_key from SecureStorage
        val plainWhisperKey = prefs.getString("whisper_api_key", null)
        if (!plainWhisperKey.isNullOrBlank()) {
            secureStorage.putEncrypted("whisper_api_key", plainWhisperKey)
            prefs.edit().remove("whisper_api_key").apply() // wipe plaintext version
            Log.d(TAG, "Migrated whisper_api_key from robin_settings to SecureStorage")
        }
        whisperApiKey.value = secureStorage.getDecrypted("whisper_api_key", "")

        // Read gemini_api_key from SecureStorage
        geminiApiKey.value = secureStorage.getDecrypted("gemini_api_key", "")

        historyItems = repository.allTranscriptions.stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = emptyList()
        )

        // STT native manager
        speechManager = SpeechManager(application)
        isListening = speechManager.isListening
        liveTranscript = speechManager.textState
        matchError = speechManager.errorState

        // Listen for real SpeechManager results (RULE 6: Save directly on onResults callback)
        viewModelScope.launch {
            speechManager.finalResultFlow.collect { finalText ->
                if (chosenEngine.value == "android_stt" && finalText.isNotBlank() && finalText != "Listo para hablar..." && finalText != "Escuchando...") {
                    val durationSecs = getCalculatedDurationSecs()
                    val engineName = speechManager.getEngineDisplayName(uiLanguage.value)
                    saveTranscription(finalText, engineName, durationSecs)
                    _statusLabel.value = "Listo"
                }
            }
        }

        // TTS setup
        try {
            tts = TextToSpeech(application) { status ->
                if (status == TextToSpeech.SUCCESS) {
                    _ttsInitialized.value = true
                    Log.d(TAG, "Native TextToSpeech initialization success!")
                } else {
                    Log.e(TAG, "Native TextToSpeech initialization failed with status: $status")
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Exception initializing TTS", e)
        }

        // Live observations for stats calculation from history
        viewModelScope.launch {
            historyItems.collect { list ->
                totalTranscriptions.value = list.size
                totalSecondsProcessed.value = list.sumOf { it.durationSecs }
                totalCloudCost.value = list.filter { it.engine.contains("Cloud") || it.engine.contains("API") }
                    .sumOf { if (it.durationSecs > 0) it.durationSecs * 0.0006 else 0.005 }
            }
        }

        checkModelStatuses()
        downloadWifiOnly.value = prefs.getBoolean("download_wifi_only", false)
        val catalog = ModelDownloadManager.loadCatalog(application)
        speechModels.value = catalog
        initModelObservers(catalog)
        totalModelsStorageBytes.value = ModelDownloadManager.getTotalModelsStorageBytes(application)

        cleanupStaleRecordings()
    }

    fun getSpeechEngineDisplayName(): String {
        return speechManager.getEngineDisplayName(uiLanguage.value)
    }

    fun isSpeechOnDevice(): Boolean = speechManager.isOnDevice

    fun setSpeechRate(rate: Float) {
        _currentTtsSpeechRate.value = rate
    }

    fun setPitch(pitch: Float) {
        _currentTtsPitch.value = pitch
    }

    fun setUiLanguage(lang: String) {
        uiLanguage.value = lang
        val app = getApplication<Application>()
        app.getSharedPreferences("robin_settings", Context.MODE_PRIVATE)
            .edit().putString("ui_language", lang).apply()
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

    fun setSaveImeFloatingHistory(enabled: Boolean) {
        saveImeFloatingHistory.value = enabled
        val app = getApplication<Application>()
        app.getSharedPreferences("robin_settings", Context.MODE_PRIVATE)
            .edit().putBoolean("save_ime_floating_history", enabled).apply()
    }

    fun setWhisperApiEndpoint(endpoint: String) {
        val trimmed = endpoint.trim()
        whisperApiEndpoint.value = trimmed
        val app = getApplication<Application>()
        app.getSharedPreferences("robin_settings", Context.MODE_PRIVATE)
            .edit().putString("whisper_api_endpoint", trimmed).apply()
    }

    fun setSttModelName(modelName: String) {
        val trimmed = modelName.trim()
        sttModelName.value = trimmed
        val app = getApplication<Application>()
        app.getSharedPreferences("robin_settings", Context.MODE_PRIVATE)
            .edit().putString("stt_model_name", trimmed).apply()
    }

    fun setTtsModelName(modelName: String) {
        val trimmed = modelName.trim()
        ttsModelName.value = trimmed
        val app = getApplication<Application>()
        app.getSharedPreferences("robin_settings", Context.MODE_PRIVATE)
            .edit().putString("tts_model_name", trimmed).apply()
    }

    fun toggleDarkMode() {
        val newMode = !isDarkMode.value
        isDarkMode.value = newMode
        val app = getApplication<Application>()
        app.getSharedPreferences("robin_settings", Context.MODE_PRIVATE)
            .edit().putBoolean("is_dark_mode", newMode).apply()
    }

    fun toggleFavorite(item: TranscriptionItem) {
        viewModelScope.launch(Dispatchers.IO) {
            repository.update(item.copy(isFavorite = !item.isFavorite))
        }
    }

    fun deleteItem(item: TranscriptionItem) {
        viewModelScope.launch(Dispatchers.IO) {
            repository.deleteById(item.id)
        }
    }

    fun clearAllHistory() {
        viewModelScope.launch(Dispatchers.IO) {
            repository.clearAll()
        }
    }

    fun clearError() {
        speechManager.setError(null)
    }

    fun discardPendingAudio() {
        val pending = _pendingRetry.value
        if (pending != null) {
            try {
                if (pending.file.exists()) {
                    pending.file.delete()
                }
            } catch (_: Exception) {}
            _pendingRetry.value = null
            speechManager.setError(null)
            _statusLabel.value = "Inactivo"
        }
    }

    fun retryPendingWhisperApi() {
        val pending = _pendingRetry.value ?: return
        _statusLabel.value = if (uiLanguage.value == "en") "Calling Whisper API..." else "Llamando Whisper API..."
        viewModelScope.launch {
            val result = whisperApiEngine.transcribe(pending.file, pending.language)
            result.onSuccess { transcribedText ->
                _pendingRetry.value = null
                saveTranscription(transcribedText, whisperApiEngine.displayName, pending.durationSecs)
                _statusLabel.value = if (uiLanguage.value == "en") "Done" else "Listo"
                speechManager.setLiveTranscript(transcribedText)
                speechManager.setError(null)
                try {
                    if (pending.file.exists()) {
                        pending.file.delete()
                        Log.d(TAG, "Cleaned up transcribed WAV: ${pending.file.name}")
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Could not delete audio file", e)
                }
            }.onFailure { ex ->
                val errorMsg = if (ex is WhisperApiException) {
                    if (uiLanguage.value == "en") ex.messageEn else ex.messageEs
                } else {
                    ex.localizedMessage ?: "Error Whisper API"
                }
                _statusLabel.value = "Error API"
                speechManager.setError(errorMsg)
            }
        }
    }

    /**
     * Tests the Whisper API connection by sending 1 second of silent audio.
     */
    fun testWhisperApiConnection() {
        val key = whisperApiKey.value
        if (key.isBlank()) {
            _testConnectionResult.value = if (uiLanguage.value == "en")
                "Error: Please configure your API Key first."
            else
                "Error: Configura tu clave de API primero."
            return
        }

        if (!WhisperApiClient.validateEndpoint(whisperApiEndpoint.value)) {
            _testConnectionResult.value = if (uiLanguage.value == "en")
                "Error: Endpoint must use HTTPS (HTTP only permitted for localhost/private IP)."
            else
                "Error: El endpoint debe usar HTTPS (HTTP solo permitido para localhost/IP privada)."
            return
        }

        if (!isNetworkAvailable()) {
            _testConnectionResult.value = if (uiLanguage.value == "en")
                "Error: No Internet connection."
            else
                "Error: Sin conexión a Internet."
            return
        }

        _isTestingConnection.value = true
        _testConnectionResult.value = null

        viewModelScope.launch {
            val result = WhisperApiClient.testConnection(
                apiKey = key,
                endpointUrl = whisperApiEndpoint.value,
                model = sttModelName.value
            )
            _isTestingConnection.value = false
            result.onSuccess { (code, body) ->
                _testConnectionResult.value = if (code in 200..299) {
                    if (uiLanguage.value == "en")
                        "Success (HTTP $code): Connection verified!"
                    else
                        "Éxito (HTTP $code): ¡Conexión verificada!"
                } else {
                    "HTTP $code: ${body.take(120)}"
                }
            }.onFailure { ex ->
                val msg = if (ex is WhisperApiException) {
                    if (uiLanguage.value == "en") ex.messageEn else ex.messageEs
                } else {
                    ex.localizedMessage ?: "Error de conexión"
                }
                _testConnectionResult.value = "Error: $msg"
            }
        }
    }

    // Start STT / Recording Voice
    fun startRecording() {
        pushedToLog("Iniciando grabación...")
        val engine = getActiveSttEngine()
        val lang = currentLanguage.value
        val app = getApplication<Application>()

        if (!engine.isAvailable(app, lang)) {
            val msg = when (engine.id) {
                "whisper_cpp" -> {
                    if (uiLanguage.value == "en")
                        "Whisper Tiny model is not installed. Please download it in Settings."
                    else
                        "El modelo Whisper Tiny no está instalado. Por favor descárgalo en Ajustes."
                }
                "vosk" -> {
                    val modelId = if (lang.equals("en", ignoreCase = true)) "vosk_en" else "vosk_es"
                    if (uiLanguage.value == "en")
                        "Vosk model for language '$lang' ($modelId) is not installed. Please download it."
                    else
                        "El modelo de Vosk para el idioma '$lang' ($modelId) no está instalado. Por favor descárgalo."
                }
                "whisper_api" -> {
                    if (whisperApiKey.value.isBlank() || whisperApiKey.value == "YOUR_API_KEY") {
                        if (uiLanguage.value == "en") "Please configure your OpenAI Whisper API key in Settings."
                        else "Configura tu clave de API de OpenAI Whisper en Ajustes."
                    } else {
                        if (uiLanguage.value == "en") "No Internet connection for Whisper API. Switch to Android STT or connect to network."
                        else "Sin conexión a Internet para Whisper API. Cambia a Android STT o conéctate a una red."
                    }
                }
                "gemini_cloud" -> {
                    if (geminiApiKey.value.isBlank() || geminiApiKey.value == "MY_GEMINI_API_KEY") {
                        if (uiLanguage.value == "en") "Please configure your Gemini API key in Settings."
                        else "Configura tu clave de API de Gemini en Ajustes."
                    } else {
                        if (uiLanguage.value == "en") "No Internet connection for Gemini Cloud."
                        else "Sin conexión a Internet para Gemini Cloud."
                    }
                }
                else -> {
                    if (uiLanguage.value == "en") "Engine '${engine.displayName}' is not available."
                    else "El motor '${engine.displayName}' no está disponible."
                }
            }
            _statusLabel.value = if (uiLanguage.value == "en") "Not available" else "No disponible"
            speechManager.setError(msg)
            return
        }

        recordStartTime = System.currentTimeMillis()
        speechManager.setError(null)

        if (engine.supportsStreaming()) {
            if (engine.id == "android_stt") {
                _statusLabel.value = if (uiLanguage.value == "en") "Listening..." else "Escuchando..."
                engine.startStreaming(
                    context = app,
                    lang = lang,
                    onPartialResult = { partial ->
                        speechManager.setLiveTranscript(partial)
                    },
                    onFinalResult = { finalText ->
                        saveTranscription(finalText, engine.displayName, getCalculatedDurationSecs())
                    },
                    onError = { err ->
                        _statusLabel.value = "Error STT"
                        speechManager.setError(err)
                    }
                )
            } else if (engine.id == "vosk") {
                audioRecorder.pcmCallback = { buffer, readSize ->
                    engine.onPcmBuffer(buffer, readSize)
                }
                val recordResult = audioRecorder.start()
                if (recordResult.isFailure) {
                    audioRecorder.pcmCallback = null
                    val err = recordResult.exceptionOrNull()?.message ?: "Error al acceder al micrófono"
                    _statusLabel.value = "Error micro"
                    speechManager.setError(err)
                    return
                }
                _statusLabel.value = if (uiLanguage.value == "en") "Listening (Vosk Offline)..." else "Escuchando (Vosk Offline)..."
                engine.startStreaming(
                    context = app,
                    lang = lang,
                    onPartialResult = { partial ->
                        speechManager.setLiveTranscript(partial)
                    },
                    onFinalResult = { finalText ->
                        if (finalText.isNotBlank()) {
                            saveTranscription(finalText, "Vosk (Offline)", getCalculatedDurationSecs())
                        }
                    },
                    onError = { err ->
                        _statusLabel.value = "Error Vosk"
                        speechManager.setError(err)
                    }
                )
            }
        } else {
            audioRecorder.pcmCallback = null
            val recordResult = audioRecorder.start()
            if (recordResult.isFailure) {
                val err = recordResult.exceptionOrNull()?.message ?: "Error al acceder al micrófono"
                _statusLabel.value = "Error micro"
                speechManager.setError(err)
                return
            }
            _statusLabel.value = if (uiLanguage.value == "en") "Recording audio..." else "Grabando audio..."
        }
    }

    // Stop STT / Finish voice recording
    fun stopRecording() {
        pushedToLog("Deteniendo grabación...")
        val engine = getActiveSttEngine()
        val durationSecs = getCalculatedDurationSecs()

        if (engine.supportsStreaming()) {
            _statusLabel.value = if (uiLanguage.value == "en") "Processing..." else "Procesando..."
            if (engine.id == "vosk") {
                val recordedWav = audioRecorder.stop()
                audioRecorder.pcmCallback = null
                engine.stopStreaming()
                try {
                    if (recordedWav != null && recordedWav.exists()) {
                        recordedWav.delete()
                    }
                } catch (_: Exception) {}
                _statusLabel.value = if (uiLanguage.value == "en") "Done" else "Listo"
            } else {
                engine.stopStreaming()
            }
        } else {
            val recordedFile = audioRecorder.stop()
            audioRecorder.pcmCallback = null

            if (recordedFile == null || !recordedFile.exists() || recordedFile.length() <= 44) {
                _statusLabel.value = if (uiLanguage.value == "en") "Empty audio" else "Audio vacío"
                speechManager.setError(if (uiLanguage.value == "en") "No audio captured." else "No se capturó audio suficiente.")
                return
            }

            val lang = currentLanguage.value
            _statusLabel.value = if (uiLanguage.value == "en") "Transcribing with ${engine.displayName}..." else "Transcribiendo con ${engine.displayName}..."

            viewModelScope.launch {
                val result = engine.transcribe(recordedFile, lang)
                result.onSuccess { transcribedText ->
                    _pendingRetry.value = null
                    saveTranscription(transcribedText, engine.displayName, durationSecs)
                    _statusLabel.value = if (uiLanguage.value == "en") "Done" else "Listo"
                    speechManager.setLiveTranscript(transcribedText)
                    speechManager.setError(null)
                    try {
                        if (recordedFile.exists()) {
                            recordedFile.delete()
                            Log.d(TAG, "Cleaned up transcribed WAV: ${recordedFile.name}")
                        }
                    } catch (e: Exception) {
                        Log.w(TAG, "Could not delete transcribed audio file", e)
                    }
                }.onFailure { ex ->
                    val errorMsg = if (ex is WhisperApiException) {
                        if (uiLanguage.value == "en") ex.messageEn else ex.messageEs
                    } else {
                        ex.localizedMessage ?: "Error en transcripción"
                    }
                    _statusLabel.value = "Error STT"
                    speechManager.setError(errorMsg)
                    if (engine.id == "whisper_api") {
                        _pendingRetry.value = PendingAudioRetry(recordedFile, durationSecs, lang)
                    }
                }
            }
        }
    }

    // Text to Speech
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
                speechManager.setError(msg)
                return
            }

            viewModelScope.launch {
                _statusLabel.value = if (uiLanguage.value == "en") "Generating..." else "Generando..."
                val result = piperEngine.speak(text, lang, _currentTtsSpeechRate.value)
                result.onSuccess {
                    _statusLabel.value = if (uiLanguage.value == "en") "Playing Piper..." else "Reproduciendo Piper..."
                }.onFailure { ex ->
                    Log.e(TAG, "Piper synthesis failed", ex)
                    _statusLabel.value = "Error Piper"
                    speechManager.setError(ex.localizedMessage ?: "Error al sintetizar con Piper")
                }
            }
            return
        }

        val systemTts = tts
        if (systemTts == null || !_ttsInitialized.value) {
            _statusLabel.value = "TTS no listo"
            speechManager.setError(
                if (uiLanguage.value == "en")
                    "Native TTS engine is not fully initialized. Please try again."
                else
                    "El motor TTS nativo no se ha inicializado todavía. Inténtalo de nuevo."
            )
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
            Log.e(TAG, "Native TTS failed", e)
            _statusLabel.value = "Error TTS"
            speechManager.setError(e.localizedMessage ?: "Error al reproducir audio")
        }
    }

    fun shareExportedPiperAudio(context: Context) {
        val file = lastGeneratedPiperFile.value
        if (file != null && file.exists()) {
            piperEngine.shareAudio(context, file)
        } else {
            val msg = if (uiLanguage.value == "en")
                "No generated Piper audio available to export. Synthesize speech first."
            else
                "No hay audio de Piper generado para exportar. Sintetiza primero."
            speechManager.setError(msg)
        }
    }

    fun processImportedFile(inputStream: InputStream, filename: String) {
        val lowerName = filename.lowercase()
        val isText = lowerName.endsWith(".txt")
        val isAudioOrVideo = lowerName.endsWith(".wav") || lowerName.endsWith(".mp3") ||
                lowerName.endsWith(".m4a") || lowerName.endsWith(".aac") ||
                lowerName.endsWith(".ogg") || lowerName.endsWith(".mp4") ||
                lowerName.endsWith(".flac")

        if (isAudioOrVideo) {
            val app = getApplication<Application>()
            val engine = getActiveSttEngine()
            val lang = currentLanguage.value
            _statusLabel.value = if (uiLanguage.value == "en") "Transcribing file..." else "Transcribiendo archivo..."

            viewModelScope.launch(Dispatchers.IO) {
                try {
                    val tempAudio = File(app.cacheDir, "recordings/imported_${System.currentTimeMillis()}_$filename")
                    tempAudio.parentFile?.mkdirs()
                    inputStream.use { input ->
                        tempAudio.outputStream().use { output ->
                            input.copyTo(output)
                        }
                    }
                    val result = engine.transcribe(tempAudio, lang)
                    result.onSuccess { text ->
                        saveTranscription(text, engine.displayName, 1L)
                        speechManager.setLiveTranscript(text)
                        _statusLabel.value = if (uiLanguage.value == "en") "File transcribed" else "Archivo transcrito"
                        try {
                            if (tempAudio.exists()) tempAudio.delete()
                        } catch (_: Exception) {}
                    }.onFailure { ex ->
                        speechManager.setError(ex.localizedMessage ?: "Error transcribiendo archivo")
                        _statusLabel.value = "Error"
                    }
                } catch (e: Exception) {
                    speechManager.setError("Error importando archivo: ${e.message}")
                    _statusLabel.value = "Error"
                }
            }
            return
        }

        if (isText) {
            try {
                val textContent = inputStream.bufferedReader().use { it.readText() }
                _importedTtsText.tryEmit(textContent)
                _statusLabel.value = if (uiLanguage.value == "en") "Text loaded to TTS" else "Texto cargado a TTS"
            } catch (e: Exception) {
                speechManager.setError("Error leyendo archivo de texto: ${e.message}")
            }
            return
        }

        val msg = if (uiLanguage.value == "en")
            "Unsupported file format. Please use .txt or audio."
        else
            "Formato de archivo no compatible. Usa .txt o audio."
        speechManager.setError(msg)
    }

    private fun saveTranscription(text: String, engineStr: String, durationSecs: Long) {
        if (text.isBlank() || text == "Listo para hablar..." || text == "Escuchando...") return
        viewModelScope.launch(Dispatchers.IO) {
            val item = TranscriptionItem(
                text = text,
                engine = engineStr,
                durationSecs = durationSecs,
                timestamp = System.currentTimeMillis()
            )
            repository.insert(item)
        }
    }

    private fun pushedToLog(message: String) {
        Log.d(TAG, "[RobinApp] $message")
    }

    override fun onCleared() {
        super.onCleared()
        voskEngine.release()
        whisperLocalEngine.release()
        piperEngine.release()
        speechManager.destroy()
        audioRecorder.cancel()
        try {
            tts?.stop()
            tts?.shutdown()
        } catch (e: Exception) {
            Log.e(TAG, "TTS shutdown failed", e)
        }
    }
}
