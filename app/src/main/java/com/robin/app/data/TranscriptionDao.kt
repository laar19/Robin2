package com.robin.app.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface TranscriptionDao {
    @Query("SELECT * FROM transcriptions ORDER BY timestamp DESC")
    fun getAllTranscriptions(): Flow<List<TranscriptionItem>>

    @Query("""
        SELECT * FROM transcriptions 
        WHERE (:query = '' OR text LIKE '%' || :query || '%')
          AND (:engineFilter = '' OR engine = :engineFilter)
          AND (:sourceFilter = '' OR source = :sourceFilter)
          AND (:favoritesOnly = 0 OR isFavorite = 1)
        ORDER BY timestamp DESC
    """)
    fun getFilteredTranscriptions(
        query: String = "",
        engineFilter: String = "",
        sourceFilter: String = "",
        favoritesOnly: Boolean = false
    ): Flow<List<TranscriptionItem>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertTranscription(item: TranscriptionItem)

    @Update
    suspend fun updateTranscription(item: TranscriptionItem)

    @Query("DELETE FROM transcriptions WHERE id = :id")
    suspend fun deleteTranscriptionById(id: Int)

    @Query("DELETE FROM transcriptions")
    suspend fun clearAll()

    @Query("SELECT COUNT(*) FROM transcriptions")
    suspend fun count(): Int

    @Query("""
        DELETE FROM transcriptions 
        WHERE id IN (
            SELECT id FROM transcriptions 
            ORDER BY timestamp ASC 
            LIMIT :excessCount
        )
    """)
    suspend fun trimOldest(excessCount: Int)
}
