package com.robin.app

import android.app.Application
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

/**
 * AppContainer:
 * Clean dependency injection container providing single, shared instances of database,
 * repositories, secure storage, and speech engines across ViewModels and background services.
 */
class AppContainer(val application: Application) {

    // Database & Repositories
    val database: AppDatabase by lazy {
        AppDatabase.getDatabase(application)
    }

    val transcriptionRepository: TranscriptionRepository by lazy {
        TranscriptionRepository(database.transcriptionDao())
    }

    val settingsRepository: SettingsRepository by lazy {
        SettingsRepository(application)
    }

    val secureStorage: SecureStorage by lazy {
        SecureStorage(application)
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
            endpointProvider = { "https://api.openai.com/v1/audio/transcriptions" }, // overridable dynamically
            modelNameProvider = { "whisper-1" },
            isNetworkAvailableProvider = { true }
        )
    }

    val geminiSttEngine: GeminiSttEngine by lazy {
        GeminiSttEngine(
            apiKeyProvider = { secureStorage.getDecrypted("gemini_api_key", "") },
            isNetworkAvailableProvider = { true }
        )
    }

    val piperEngine: PiperEngine by lazy {
        PiperEngine(application)
    }
}
