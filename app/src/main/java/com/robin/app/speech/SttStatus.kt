package com.robin.app.speech

import kotlinx.coroutines.flow.SharedFlow

/**
 * Typed state of an STT session, strictly separated from recognized text
 * and localized in the UI layer.
 */
enum class SttStatus {
    IDLE,
    READY_TO_SPEAK,
    LISTENING,
    PROCESSING,
    TRANSCRIBING,
    DOWNLOADING,
    INSTALLING,
    WAITING_FOR_WIFI,
    RETRYING,
    DECODING,
    CANCELLED,
    NO_SPEECH,
    ERROR
}

sealed interface SpeechEvent {
    data class StatusChanged(val status: SttStatus) : SpeechEvent
    data class PartialResult(val text: String) : SpeechEvent
    data class FinalResult(val text: String) : SpeechEvent
    data class Error(
        val errorCode: Int,
        val message: String,
        val fallbackText: String = ""
    ) : SpeechEvent
}

interface SpeechRecognitionPort {
    val isOnDevice: Boolean
    val events: SharedFlow<SpeechEvent>

    fun startListening(languageCode: String = "es")
    fun stopListening()
    fun cancel()
    fun destroy()
}
