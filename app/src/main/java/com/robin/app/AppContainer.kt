package com.robin.app

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.robin.app.data.AppDatabase
import com.robin.app.data.SecureStorage
import com.robin.app.data.SettingsRepository
import com.robin.app.data.TranscriptionRepository
import com.robin.app.speech.SpeechManager
import com.robin.app.speech.engines.AndroidSttEngine
import com.robin.app.speech.engines.GeminiSttEngine
import com.robin.app.speech.engines.VoskEngine
import com.robin.app.speech.engines.WhisperApiEngine
import com.robin.app.speech.engines.WhisperLocalEngine
import com.robin.app.tts.PiperEngine
import kotlinx.coroutines.flow.first

/**
 * AppContainer:
 * Clean dependency injection container providing single, shared instances of database,
 * repositories, secure storage, and speech engines across ViewModels and background services.
 */
class AppContainer(
    val application: Application,
    private val secureStorageOverride: SecureStorage? = null,
    private val settingsRepositoryOverride: SettingsRepository? = null
) {

    // Database & Repositories
    val database: AppDatabase by lazy {
        AppDatabase.getDatabase(application)
    }

    val transcriptionRepository: TranscriptionRepository by lazy {
        TranscriptionRepository(database.transcriptionDao())
    }

    val settingsRepository: SettingsRepository by lazy {
        settingsRepositoryOverride ?: SettingsRepository(application)
    }

    val secureStorage: SecureStorage by lazy {
        secureStorageOverride ?: SecureStorage(application)
    }

    // Speech Managers & Engines
    val speechManager: SpeechManager by lazy {
        SpeechManager(application)
    }

    val voskEngine: VoskEngine by lazy {
        VoskEngine(application)
    }

    val whisperLocalEngine: WhisperLocalEngine by lazy {
        WhisperLocalEngine(application)
    }

    val androidSttEngine: AndroidSttEngine by lazy {
        AndroidSttEngine(speechManager)
    }

    val whisperApiEngine: WhisperApiEngine by lazy {
        WhisperApiEngine(
            apiKeyProvider = { secureStorage.getDecrypted("whisper_api_key", "") },
            endpointProvider = { settingsRepository.userSettingsFlow.first().whisperApiEndpoint },
            modelNameProvider = { settingsRepository.userSettingsFlow.first().sttModelName },
            isNetworkAvailableProvider = { isNetworkAvailable() }
        )
    }

    val geminiSttEngine: GeminiSttEngine by lazy {
        GeminiSttEngine(
            apiKeyProvider = { secureStorage.getDecrypted("gemini_api_key", "") },
            isNetworkAvailableProvider = { isNetworkAvailable() },
            modelNameProvider = { settingsRepository.userSettingsFlow.first().geminiModelName }
        )
    }

    val piperEngine: PiperEngine by lazy {
        PiperEngine(application)
    }

    fun isNetworkAvailable(): Boolean {
        val cm = application.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
    }
}
