package com.robin.app.data

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * TranscriptionItem (Version 2)
 *
 * Requirements fulfilled:
 * - source: "app", "ime", "widget", "file"
 * - language: language code used during transcription ("es", "en", etc.)
 * - audioPath: optional nullable local storage path if user opted to preserve the audio file
 */
@Entity(tableName = "transcriptions")
data class TranscriptionItem(
    @PrimaryKey(autoGenerate = true) val id: Int = 0,
    val text: String,
    val timestamp: Long = System.currentTimeMillis(),
    val engine: String, // "Vosk STT", "Whisper Local (Offline)", "Whisper API", "Gemini Cloud", etc.
    val durationSecs: Long,
    val isFavorite: Boolean = false,
    @ColumnInfo(defaultValue = "'app'")
    val source: String = "app", // "app", "ime", "widget", "file"
    @ColumnInfo(defaultValue = "'es'")
    val language: String = "es",
    val audioPath: String? = null
)
