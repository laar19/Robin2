package com.robin.app.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.*
import androidx.datastore.preferences.preferencesDataStore
import androidx.datastore.preferences.SharedPreferencesMigration
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import java.io.IOException

val Context.settingsDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "robin_settings_datastore",
    produceMigrations = { context ->
        listOf(
            SharedPreferencesMigration(
                context = context,
                sharedPreferencesName = "robin_settings"
            )
        )
    }
)

data class RobinUserSettings(
    val uiLanguage: String = "es",
    val isDarkMode: Boolean = false,
    val whisperApiEndpoint: String = "https://api.openai.com/v1/audio/transcriptions",
    val sttModelName: String = "whisper-1",
    val ttsModelName: String = "tts-1",
    val geminiModelName: String = "gemini-2.5-flash",
    val saveImeFloatingHistory: Boolean = true,
    val downloadWifiOnly: Boolean = false,
    val maxHistoryItemsLimit: Int = 500,
    val defaultSttEngine: String = "android_stt",
    val defaultTtsEngine: String = "android",
    val audioLanguage: String = "es"
)

open class SettingsRepository(
    private val dataStore: DataStore<Preferences>
) {
    constructor(context: Context) : this(context.settingsDataStore)

    companion object {
        val KEY_UI_LANGUAGE = stringPreferencesKey("ui_language")
        val KEY_IS_DARK_MODE = booleanPreferencesKey("is_dark_mode")
        val KEY_WHISPER_ENDPOINT = stringPreferencesKey("whisper_api_endpoint")
        val KEY_STT_MODEL_NAME = stringPreferencesKey("stt_model_name")
        val KEY_TTS_MODEL_NAME = stringPreferencesKey("tts_model_name")
        val KEY_GEMINI_MODEL_NAME = stringPreferencesKey("gemini_model_name")
        val KEY_SAVE_IME_FLOATING_HISTORY = booleanPreferencesKey("save_ime_floating_history")
        val KEY_DOWNLOAD_WIFI_ONLY = booleanPreferencesKey("download_wifi_only")
        val KEY_MAX_HISTORY_ITEMS = intPreferencesKey("max_history_items")
        val KEY_DEFAULT_STT_ENGINE = stringPreferencesKey("default_stt_engine")
        val KEY_DEFAULT_TTS_ENGINE = stringPreferencesKey("default_tts_engine")
        val KEY_AUDIO_LANGUAGE = stringPreferencesKey("audio_language")
    }

    open val userSettingsFlow: Flow<RobinUserSettings> = dataStore.data
        .catch { exception ->
            if (exception is IOException) {
                emit(emptyPreferences())
            } else {
                throw exception
            }
        }
        .map { prefs ->
            RobinUserSettings(
                uiLanguage = prefs[KEY_UI_LANGUAGE] ?: "es",
                isDarkMode = prefs[KEY_IS_DARK_MODE] ?: false,
                whisperApiEndpoint = prefs[KEY_WHISPER_ENDPOINT] ?: "https://api.openai.com/v1/audio/transcriptions",
                sttModelName = prefs[KEY_STT_MODEL_NAME] ?: "whisper-1",
                ttsModelName = prefs[KEY_TTS_MODEL_NAME] ?: "tts-1",
                geminiModelName = prefs[KEY_GEMINI_MODEL_NAME] ?: "gemini-2.5-flash",
                saveImeFloatingHistory = prefs[KEY_SAVE_IME_FLOATING_HISTORY] ?: true,
                downloadWifiOnly = prefs[KEY_DOWNLOAD_WIFI_ONLY] ?: false,
                maxHistoryItemsLimit = prefs[KEY_MAX_HISTORY_ITEMS] ?: 500,
                defaultSttEngine = prefs[KEY_DEFAULT_STT_ENGINE] ?: "android_stt",
                defaultTtsEngine = prefs[KEY_DEFAULT_TTS_ENGINE] ?: "android",
                audioLanguage = prefs[KEY_AUDIO_LANGUAGE] ?: "es"
            )
        }

    private suspend fun update(transform: (MutablePreferences) -> Unit) {
        withContext(Dispatchers.IO) {
            dataStore.edit(transform)
        }
    }

    suspend fun setUiLanguage(lang: String) {
        update { it[KEY_UI_LANGUAGE] = lang }
    }

    suspend fun setDarkMode(enabled: Boolean) {
        update { it[KEY_IS_DARK_MODE] = enabled }
    }

    suspend fun setWhisperApiEndpoint(endpoint: String) {
        update { it[KEY_WHISPER_ENDPOINT] = endpoint }
    }

    suspend fun setSttModelName(name: String) {
        update { it[KEY_STT_MODEL_NAME] = name }
    }

    suspend fun setTtsModelName(name: String) {
        update { it[KEY_TTS_MODEL_NAME] = name }
    }

    suspend fun setGeminiModelName(name: String) {
        update { it[KEY_GEMINI_MODEL_NAME] = name }
    }

    suspend fun setSaveImeFloatingHistory(enabled: Boolean) {
        update { it[KEY_SAVE_IME_FLOATING_HISTORY] = enabled }
    }

    suspend fun setDownloadWifiOnly(enabled: Boolean) {
        update { it[KEY_DOWNLOAD_WIFI_ONLY] = enabled }
    }

    suspend fun setMaxHistoryItemsLimit(limit: Int) {
        update { it[KEY_MAX_HISTORY_ITEMS] = limit }
    }

    open suspend fun setDefaultSttEngine(engine: String) {
        update { it[KEY_DEFAULT_STT_ENGINE] = engine }
    }

    suspend fun setDefaultTtsEngine(engine: String) {
        update { it[KEY_DEFAULT_TTS_ENGINE] = engine }
    }

    open suspend fun setAudioLanguage(lang: String) {
        update { it[KEY_AUDIO_LANGUAGE] = normalizeAudioLanguage(lang) }
    }
}

fun normalizeAudioLanguage(lang: String): String {
    return if (lang.trim().lowercase().startsWith("en")) "en" else "es"
}

fun audioLanguageToBcp47(lang: String): String {
    return if (normalizeAudioLanguage(lang) == "en") "en-US" else "es-ES"
}
