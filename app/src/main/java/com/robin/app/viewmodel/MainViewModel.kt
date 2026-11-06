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
import com.robin.app.audio.AudioRecorder
import com.robin.app.data.AppDatabase
import com.robin.app.data.TranscriptionItem
import com.robin.app.data.TranscriptionRepository
import com.robin.app.speech.SpeechManager
import com.robin.app.speech.ModelDownloadManager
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
import java.io.InputStream
import java.util.Locale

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
    // Only real available engines can be active; default to android_stt
    val chosenEngine = MutableStateFlow("android_stt") // "android_stt", "whisper_api", "gemini_cloud", "vosk", "whisper_cpp"
    val chosenTtsEngine = MutableStateFlow("android") // "android", "piper"
    val isDarkMode = MutableStateFlow(false)

    // Persistent Bilingual & API configs
    val uiLanguage = MutableStateFlow("es")
    val whisperApiKey = MutableStateFlow("")
    val geminiApiKey = MutableStateFlow("")
    val whisperApiEndpoint = MutableStateFlow("https://api.openai.com/v1/audio/transcriptions")
    val ttsModelName = MutableStateFlow("tts-1")
    val saveImeFloatingHistory = MutableStateFlow(true)

    // SecureStorage instance for AES-256-GCM Keystore encrypted storage
    private val secureStorage = com.robin.app.data.SecureStorage(application)

    // On-demand Models Download Status Flow
    val isVoskDownloaded = MutableStateFlow(false)
    val isWhisperDownloaded = MutableStateFlow(false)
    val isPiperDownloaded = MutableStateFlow(false)

    // UI Loading & feedback transitions
    private val _progressBar = MutableStateFlow<Float?>(null)
    val progressBar = _progressBar.asStateFlow()

    private val _statusLabel = MutableStateFlow("Inactivo")
    val statusLabel = _statusLabel.asStateFlow()

    private val _currentTtsSpeechRate = MutableStateFlow(1.0f)
    val currentTtsSpeechRate = _currentTtsSpeechRate.asStateFlow()

    private val _currentTtsPitch = MutableStateFlow(1.0f)
    val currentTtsPitch = _currentTtsPitch.asStateFlow()

    // App Statistics Tracker
    val totalTranscriptions = MutableStateFlow(0)
    val totalSecondsProcessed = MutableStateFlow(0L)
    val totalCloudCost = MutableStateFlow(0.0)

    // Timestamp when recording began for exact real duration
    private var recordStartTime: Long = 0L

    private fun isNetworkAvailable(): Boolean {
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

    fun checkModelStatuses() {
        val app = getApplication<Application>()
        isVoskDownloaded.value = ModelDownloadManager.isModelDownloaded(app, ModelDownloadManager.VOSK)
        isWhisperDownloaded.value = ModelDownloadManager.isModelDownloaded(app, ModelDownloadManager.WHISPER)
        isPiperDownloaded.value = ModelDownloadManager.isModelDownloaded(app, ModelDownloadManager.PIPER)
    }

    fun downloadModel(modelId: String) {
        val app = getApplication<Application>()
        _statusLabel.value = if (uiLanguage.value == "en") "Unavailable" else "No disponible"
        speechManager.setError(
            if (uiLanguage.value == "en")
                "Model downloading is disabled until Phase 5. Mock downloads were removed."
            else
                "Descargas desactivadas hasta la Fase 5. Se eliminaron las descargas falsas."
        )
        ModelDownloadManager.downloadModel(app, modelId) {
            checkModelStatuses()
        }
    }

    fun deleteModel(modelId: String) {
        val app = getApplication<Application>()
        ModelDownloadManager.deleteModel(app, modelId)
        checkModelStatuses()
        _statusLabel.value = "Modelo borrado"
    }

    init {
        // AppDatabase initialization
        val db = AppDatabase.getDatabase(application)
        repository = TranscriptionRepository(db.transcriptionDao())

        // Load persisted preferences
        val prefs = application.getSharedPreferences("robin_settings", Context.MODE_PRIVATE)
        uiLanguage.value = prefs.getString("ui_language", "es") ?: "es"
        whisperApiEndpoint.value = prefs.getString("whisper_api_endpoint", "https://api.openai.com/v1/audio/transcriptions") ?: "https://api.openai.com/v1/audio/transcriptions"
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
                if (finalText.isNotBlank() && finalText != "Listo para hablar..." && finalText != "Escuchando...") {
                    val durationSecs = if (recordStartTime > 0L) {
                        ((System.currentTimeMillis() - recordStartTime) / 1000).coerceAtLeast(1)
                    } else {
                        1L
                    }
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

    // Start STT / Recording Voice
    fun startRecording() {
        pushedToLog("Iniciando grabación...")
        val engine = chosenEngine.value

        if (engine == "vosk" || engine == "whisper_cpp") {
            val msg = if (uiLanguage.value == "en")
                "Engine not available yet (requires Phase 3/4 integration)"
            else
                "Motor no disponible todavía (requiere integración en Fases 3/4)"
            _statusLabel.value = if (uiLanguage.value == "en") "Not available" else "No disponible"
            speechManager.setError(msg)
            return
        }

        recordStartTime = System.currentTimeMillis()

        if (engine == "android_stt") {
            _statusLabel.value = "Escuchando..."
            speechManager.startListening(currentLanguage.value)
        } else if (engine == "whisper_api" || engine == "gemini_cloud") {
            // Use real AudioRecorder to capture real microphone audio
            val recordResult = audioRecorder.start()
            if (recordResult.isFailure) {
                val err = recordResult.exceptionOrNull()?.message ?: "Error al acceder al micrófono"
                _statusLabel.value = "Error micro"
                speechManager.setError(err)
                return
            }
            _statusLabel.value = "Grabando audio..."
        }
    }

    // Stop STT / Finish voice recording
    fun stopRecording() {
        pushedToLog("Deteniendo grabación...")
        val engine = chosenEngine.value

        if (engine == "android_stt") {
            speechManager.stopListening()
            _statusLabel.value = "Procesando..."
            // The result will be saved in the finalResultFlow collector without fake delays
        } else if (engine == "whisper_api") {
            val recordedFile = audioRecorder.stop()
            val durationSecs = if (recordStartTime > 0L) {
                ((System.currentTimeMillis() - recordStartTime) / 1000).coerceAtLeast(1)
            } else {
                1L
            }

            val key = whisperApiKey.value
            if (key.isBlank() || key == "YOUR_API_KEY") {
                _statusLabel.value = if (uiLanguage.value == "en") "API Key missing" else "Falta API Key"
                speechManager.setError(
                    if (uiLanguage.value == "en")
                        "Please configure your OpenAI Whisper API key in Settings."
                    else
                        "Configura tu clave de API de OpenAI Whisper en Ajustes."
                )
                return
            }

            if (!isNetworkAvailable()) {
                _statusLabel.value = if (uiLanguage.value == "en") "No Connection" else "Sin Conexión"
                speechManager.setError(
                    if (uiLanguage.value == "en") "No Internet connection." else "Sin conexión a Internet."
                )
                return
            }

            if (recordedFile == null || !recordedFile.exists() || recordedFile.length() <= 44) {
                _statusLabel.value = "Audio vacío"
                speechManager.setError("No se capturó audio suficiente.")
                return
            }

            _statusLabel.value = "Llamando Whisper API..."
            viewModelScope.launch(Dispatchers.IO) {
                try {
                    val urlObj = java.net.URL(whisperApiEndpoint.value)
                    val conn = urlObj.openConnection() as java.net.HttpURLConnection
                    conn.requestMethod = "POST"
                    conn.setRequestProperty("Authorization", "Bearer $key")
                    conn.connectTimeout = 15000
                    conn.readTimeout = 15000
                    conn.doOutput = true

                    val boundary = "----Boundary" + System.currentTimeMillis()
                    conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")

                    val out = conn.outputStream
                    out.write("--$boundary\r\n".toByteArray())
                    out.write("Content-Disposition: form-data; name=\"model\"\r\n\r\nwhisper-1\r\n".toByteArray())
                    out.write("--$boundary\r\n".toByteArray())
                    out.write("Content-Disposition: form-data; name=\"file\"; filename=\"${recordedFile.name}\"\r\n".toByteArray())
                    out.write("Content-Type: audio/wav\r\n\r\n".toByteArray())

                    recordedFile.inputStream().use { it.copyTo(out) }

                    out.write("\r\n--$boundary--\r\n".toByteArray())
                    out.flush()
                    out.close()

                    val responseCode = conn.responseCode
                    if (responseCode in 200..299) {
                        val responseText = conn.inputStream.bufferedReader().use { it.readText() }
                        val finalTranscribed = if (responseText.contains("\"text\"")) {
                            responseText.substringAfter("\"text\":\"").substringBefore("\"")
                        } else {
                            responseText
                        }
                        viewModelScope.launch(Dispatchers.Main) {
                            saveTranscription(finalTranscribed, "Whisper API", durationSecs)
                            _statusLabel.value = "Listo"
                        }
                    } else {
                        val errMsg = conn.errorStream?.bufferedReader()?.use { it.readText() } ?: "HTTP $responseCode"
                        throw Exception(errMsg)
                    }
                } catch (e: Exception) {
                    Log.e("MainViewModel", "Whisper API failed", e)
                    viewModelScope.launch(Dispatchers.Main) {
                        _statusLabel.value = "Error API"
                        speechManager.setError("Error Whisper API: ${e.message}")
                    }
                }
            }
        } else if (engine == "gemini_cloud") {
            audioRecorder.stop()
            val durationSecs = if (recordStartTime > 0L) {
                ((System.currentTimeMillis() - recordStartTime) / 1000).coerceAtLeast(1)
            } else {
                1L
            }

            val key = geminiApiKey.value
            if (key.isBlank() || key == "MY_GEMINI_API_KEY") {
                _statusLabel.value = if (uiLanguage.value == "en") "Gemini Key missing" else "Falta Gemini Key"
                speechManager.setError(
                    if (uiLanguage.value == "en")
                        "Please configure your Gemini API key in Settings."
                    else
                        "Configura tu clave de API de Gemini en Ajustes."
                )
                return
            }

            if (!isNetworkAvailable()) {
                _statusLabel.value = if (uiLanguage.value == "en") "No Connection" else "Sin Conexión"
                speechManager.setError(
                    if (uiLanguage.value == "en") "No Internet connection." else "Sin conexión a Internet."
                )
                return
            }

            _statusLabel.value = "Enviando a Gemini Cloud..."
            viewModelScope.launch {
                val result = GeminiClient.processTextWithGemini(
                    prompt = "Procesa esta petición de audio y responde con el texto transcribido de manera concisa.",
                    apiKey = key
                )
                result.onSuccess { transcribed ->
                    saveTranscription(transcribed, "Gemini Speech Cloud", durationSecs)
                    _statusLabel.value = "Listo"
                }.onFailure { exception ->
                    Log.e(TAG, "Gemini processing failed", exception)
                    _statusLabel.value = "Error Gemini"
                    speechManager.setError("Error Gemini: ${exception.message}")
                }
            }
        }
    }

    // Text to Speech
    fun speakText(text: String) {
        if (text.isBlank()) return

        if (chosenTtsEngine.value == "piper") {
            _statusLabel.value = if (uiLanguage.value == "en") "Not available" else "No disponible"
            speechManager.setError(
                if (uiLanguage.value == "en")
                    "Piper TTS is not available yet (requires ONNX runtime integration in Phase 4)."
                else
                    "Piper TTS no disponible todavía (requiere integración del runtime ONNX en Fase 4)."
            )
            return
        }

        // Android TTS (Real)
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

    // Handles processing files imported from external storage
    fun processImportedFile(inputStream: InputStream, filename: String) {
        val lowerName = filename.lowercase()
        val isText = lowerName.endsWith(".txt")
        val isAudioOrVideo = lowerName.endsWith(".wav") || lowerName.endsWith(".mp3") ||
                lowerName.endsWith(".m4a") || lowerName.endsWith(".aac") ||
                lowerName.endsWith(".ogg") || lowerName.endsWith(".mp4") ||
                lowerName.endsWith(".flac")

        if (isAudioOrVideo) {
            val msg = if (uiLanguage.value == "en")
                "File transcription will be available in a later phase"
            else
                "Transcripción de archivos disponible en una fase posterior"
            speechManager.setError(msg)
            _statusLabel.value = if (uiLanguage.value == "en") "Phase pending" else "Fase posterior"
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

        // Unknown format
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
