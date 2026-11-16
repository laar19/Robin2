package com.robin.app.viewmodel

import android.app.Application
import android.content.Context
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.robin.app.RobinApplication
import com.robin.app.data.TranscriptionItem
import com.robin.app.data.TranscriptionRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStream

class HistoryViewModel(application: Application) : AndroidViewModel(application) {

    private val container = (application as RobinApplication).container
    private val repository: TranscriptionRepository = container.transcriptionRepository
    private val settingsRepo = container.settingsRepository

    val uiLanguage = MutableStateFlow("es")

    // Filters
    val searchQuery = MutableStateFlow("")
    val selectedEngineFilter = MutableStateFlow("") // "" means all
    val selectedSourceFilter = MutableStateFlow("") // "" means all ("app", "ime", "widget", "file")
    val favoritesOnlyFilter = MutableStateFlow(false)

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

    val totalCloudCost: StateFlow<Double> = repository.allTranscriptions.map { items ->
        items.filter { it.engine.contains("Whisper API", ignoreCase = true) }
            .sumOf { it.durationSecs } * (0.006 / 60.0)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0.0)

    init {
        viewModelScope.launch {
            settingsRepo.userSettingsFlow.collect { settings ->
                uiLanguage.value = settings.uiLanguage
                repository.enforceLimit(settings.maxHistoryItemsLimit)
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
