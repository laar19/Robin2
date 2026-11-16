package com.robin.app.data

import kotlinx.coroutines.flow.Flow

/**
 * TranscriptionRepository:
 * Single data access layer for ViewModels and background services.
 * Supports insert with automatic cleanup when history count exceeds maxLimit.
 */
class TranscriptionRepository(private val transcriptionDao: TranscriptionDao) {
    val allTranscriptions: Flow<List<TranscriptionItem>> = transcriptionDao.getAllTranscriptions()

    fun getFiltered(
        query: String = "",
        engineFilter: String = "",
        sourceFilter: String = "",
        favoritesOnly: Boolean = false
    ): Flow<List<TranscriptionItem>> {
        return transcriptionDao.getFilteredTranscriptions(
            query = query.trim(),
            engineFilter = engineFilter.trim(),
            sourceFilter = sourceFilter.trim(),
            favoritesOnly = favoritesOnly
        )
    }

    suspend fun insert(item: TranscriptionItem, maxHistoryLimit: Int = 500) {
        transcriptionDao.insertTranscription(item)
        if (maxHistoryLimit > 0) {
            val total = transcriptionDao.count()
            if (total > maxHistoryLimit) {
                val excess = total - maxHistoryLimit
                transcriptionDao.trimOldest(excess)
            }
        }
    }

    suspend fun update(item: TranscriptionItem) = transcriptionDao.updateTranscription(item)

    suspend fun deleteById(id: Int) = transcriptionDao.deleteTranscriptionById(id)

    suspend fun clearAll() = transcriptionDao.clearAll()

    suspend fun enforceLimit(maxLimit: Int) {
        if (maxLimit > 0) {
            val total = transcriptionDao.count()
            if (total > maxLimit) {
                transcriptionDao.trimOldest(total - maxLimit)
            }
        }
    }
}
