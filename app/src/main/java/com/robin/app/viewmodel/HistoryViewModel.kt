package com.robin.app.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.robin.app.RobinApplication
import com.robin.app.api.GeminiApiException
import com.robin.app.api.GeminiClient
import com.robin.app.data.EnginePricing
import com.robin.app.data.TranscriptionItem
import com.robin.app.data.TranscriptionRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStream

enum class GeminiRefineAction(val targetLangCode: String?, val targetLangEs: String) {
    FIX_PUNCTUATION(null, ""),
    TRANSLATE_ES("es", "español"),
    TRANSLATE_EN("en", "inglés"),
    TRANSLATE_PT("pt", "portugués"),
    TRANSLATE_FR("fr", "francés")
}

class HistoryViewModel(application: Application) : AndroidViewModel(application) {

    private val container = (application as RobinApplication).container
    private val repository: TranscriptionRepository = container.transcriptionRepository
    private val settingsRepo = container.settingsRepository
    private val secureStorage = container.secureStorage

    val uiLanguage = MutableStateFlow("es")

    // Filters
    val searchQuery = MutableStateFlow("")
    val selectedEngineFilter = MutableStateFlow("") // "" means all
    val selectedSourceFilter = MutableStateFlow("") // "" means all ("app", "ime", "widget", "file")
    val favoritesOnlyFilter = MutableStateFlow(false)

    // Gemini refine UI states
    private val _refiningItemId = MutableStateFlow<Int?>(null)
    val refiningItemId: StateFlow<Int?> = _refiningItemId.asStateFlow()

    private val _refineFeedback = MutableStateFlow<String?>(null)
    val refineFeedback: StateFlow<String?> = _refineFeedback.asStateFlow()

    // Filtered Items Flow
    val filteredHistory: StateFlow<List<TranscriptionItem>> = combine(
        searchQuery,
        selectedEngineFilter,
        selectedSourceFilter,
        favoritesOnlyFilter
    ) { query, engine, source, favOnly ->
        FilterParams(query, engine, source, favOnly)
    }.flatMapLatest { params ->
        repository.getFiltered(
            query = params.query,
            engineFilter = params.engine,
            sourceFilter = params.source,
            favoritesOnly = params.favOnly
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = emptyList()
    )

    // Statistics
    val totalTranscriptions: StateFlow<Int> = repository.allTranscriptions.map { it.size }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0)

    val totalSecondsProcessed: StateFlow<Long> = repository.allTranscriptions.map { items ->
        items.sumOf { it.durationSecs }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0L)

    // Centralized editable pricing table (includes Whisper API + Gemini estimates)
    val totalCloudCost: StateFlow<Double> = repository.allTranscriptions.map { items ->
        EnginePricing.estimateTotalCostUsd(items)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0.0)

    init {
        viewModelScope.launch {
            settingsRepo.userSettingsFlow.collect { settings ->
                uiLanguage.value = settings.uiLanguage
                repository.enforceLimit(settings.maxHistoryItemsLimit)
            }
        }
    }

    fun clearRefineFeedback() {
        _refineFeedback.value = null
    }

    /**
     * Optional Gemini refinement on a saved history item (punctuation correction or translation).
     * Creates a NEW history entry with engine "Gemini (refinado)", leaving the original untouched.
     */
    fun refineWithGemini(item: TranscriptionItem, action: GeminiRefineAction) {
        if (_refiningItemId.value != null) return
        val lang = uiLanguage.value

        val apiKey = secureStorage.getDecrypted("gemini_api_key", "").trim()
        if (apiKey.isBlank() || apiKey == "MY_GEMINI_API_KEY") {
            _refineFeedback.value = GeminiApiException.InvalidKey(null).localizedMessage(lang)
            return
        }

        if (!container.isNetworkAvailable()) {
            _refineFeedback.value = GeminiApiException.NoNetwork().localizedMessage(lang)
            return
        }

        _refiningItemId.value = item.id
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val model = settingsRepo.userSettingsFlow.first().geminiModelName
                val prompt = when (action) {
                    GeminiRefineAction.FIX_PUNCTUATION ->
                        "Corrige únicamente la puntuación, mayúsculas y ortografía básica del siguiente texto manteniendo exactamente el mismo idioma y significado. Devuelve solo el texto corregido, sin comentarios:\n\n${item.text}"
                    else ->
                        "Traduce el siguiente texto al ${action.targetLangEs}. Devuelve solo la traducción, sin comentarios:\n\n${item.text}"
                }

                val result = GeminiClient.processTextWithGemini(
                    prompt = prompt,
                    apiKey = apiKey,
                    model = model
                )

                result.onSuccess { refinedText ->
                    val trimmed = refinedText.trim()
                    if (trimmed.isNotEmpty()) {
                        val refinedItem = TranscriptionItem(
                            text = trimmed,
                            timestamp = System.currentTimeMillis(),
                            engine = "Gemini (refinado)",
                            durationSecs = item.durationSecs,
                            isFavorite = false,
                            source = item.source,
                            language = action.targetLangCode ?: item.language,
                            audioPath = null
                        )
                        repository.insert(refinedItem)
                        _refineFeedback.value = if (lang == "en") {
                            "Saved refined entry with Gemini."
                        } else {
                            "Guardado nuevo elemento con Gemini (refinado)."
                        }
                    } else {
                        _refineFeedback.value = GeminiApiException.EmptyResponse().localizedMessage(lang)
                    }
                }.onFailure { ex ->
                    _refineFeedback.value = if (ex is GeminiApiException) {
                        ex.localizedMessage(lang)
                    } else {
                        ex.localizedMessage ?: if (lang == "en") "Error refining with Gemini." else "Error al mejorar con Gemini."
                    }
                }
            } finally {
                _refiningItemId.value = null
            }
        }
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

    /**
     * Exports selected items (or all filtered if none selected) to TXT format.
     */
    fun exportToTxt(outputStream: OutputStream, items: List<TranscriptionItem>) {
        outputStream.bufferedWriter().use { writer ->
            items.forEach { item ->
                writer.write("[${java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date(item.timestamp))}]")
                writer.write(" [${item.engine}] [${item.source}] (${item.durationSecs}s):\n")
                writer.write(item.text)
                writer.write("\n\n")
            }
        }
    }

    /**
     * Exports items to SRT subtitle format.
     */
    fun exportToSrt(outputStream: OutputStream, items: List<TranscriptionItem>) {
        outputStream.bufferedWriter().use { writer ->
            var currentSecs = 0L
            items.forEachIndexed { index, item ->
                val start = formatSrtTime(currentSecs)
                val end = formatSrtTime(currentSecs + item.durationSecs.coerceAtLeast(2L))
                writer.write("${index + 1}\n")
                writer.write("$start --> $end\n")
                writer.write("${item.text}\n\n")
                currentSecs += item.durationSecs.coerceAtLeast(2L) + 1L
            }
        }
    }

    /**
     * Exports items to JSON format.
     */
    fun exportToJson(outputStream: OutputStream, items: List<TranscriptionItem>) {
        val jsonArray = JSONArray()
        items.forEach { item ->
            val obj = JSONObject().apply {
                put("id", item.id)
                put("text", item.text)
                put("timestamp", item.timestamp)
                put("engine", item.engine)
                put("source", item.source)
                put("language", item.language)
                put("durationSecs", item.durationSecs)
                put("isFavorite", item.isFavorite)
                put("audioPath", item.audioPath ?: JSONObject.NULL)
            }
            jsonArray.put(obj)
        }
        outputStream.bufferedWriter().use { writer ->
            writer.write(jsonArray.toString(2))
        }
    }

    private fun formatSrtTime(totalSecs: Long): String {
        val hours = totalSecs / 3600
        val minutes = (totalSecs % 3600) / 60
        val seconds = totalSecs % 60
        return "%02d:%02d:%02d,000".format(hours, minutes, seconds)
    }

    private data class FilterParams(
        val query: String,
        val engine: String,
        val source: String,
        val favOnly: Boolean
    )
}
