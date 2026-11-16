package com.robin.app.speech.engines

import android.content.Context
import java.io.File

/**
 * Common polymorphic interface for all Speech-to-Text engines in Robin Assistant:
 * - Android STT (native on-device / network)
 * - Vosk (offline local neural acoustic model)
 * - OpenAI Whisper API (cloud REST)
 * - Google Gemini (cloud REST)
 */
interface SttEngine {
    val id: String
    val displayName: String

    fun supportsStreaming(): Boolean
    fun supportsFileTranscription(): Boolean = true

    fun isAvailable(context: Context, lang: String): Boolean

    suspend fun transcribe(file: File, lang: String): Result<String>

    fun startStreaming(
        context: Context,
        lang: String,
        onPartialResult: (String) -> Unit,
        onFinalResult: (String) -> Unit,
        onError: (String) -> Unit
    ) {}

    fun onPcmBuffer(buffer: ShortArray, readSize: Int) {}

    fun stopStreaming() {}

    fun release() {}
}
