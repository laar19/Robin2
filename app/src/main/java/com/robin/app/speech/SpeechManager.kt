package com.robin.app.speech

import android.content.Context
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/**
 * SpeechManager wrapper around OnDeviceSpeechRecognizerHelper.
 * Emits session events via a zero-replay SharedFlow (no stale StateFlow replay across sessions)
 * and keeps recognizer status strictly separated from recognized transcript text.
 */
class SpeechManager(private val context: Context) :
    OnDeviceSpeechRecognizerHelper.Listener,
    SpeechRecognitionPort {

    private val speechHelper = OnDeviceSpeechRecognizerHelper(context, this)

    private val _events = MutableSharedFlow<SpeechEvent>(
        replay = 0,
        extraBufferCapacity = 32
    )
    override val events: SharedFlow<SpeechEvent> = _events.asSharedFlow()

    override val isOnDevice: Boolean
        get() = OnDeviceSpeechRecognizerHelper.isOnDeviceAvailable(context)

    override fun onReadyForSpeech() {
        _events.tryEmit(SpeechEvent.StatusChanged(SttStatus.READY_TO_SPEAK))
    }

    override fun onBeginningOfSpeech() {
        _events.tryEmit(SpeechEvent.StatusChanged(SttStatus.LISTENING))
    }

    override fun onPartialResult(fullText: String, diffText: String) {
        if (fullText.isNotBlank()) {
            _events.tryEmit(SpeechEvent.PartialResult(fullText))
        }
    }

    override fun onFinalResult(finalText: String) {
        _events.tryEmit(SpeechEvent.FinalResult(finalText))
    }

    override fun onError(errorCode: Int, errorMsg: String, fallbackText: String) {
        _events.tryEmit(SpeechEvent.Error(errorCode, errorMsg, fallbackText))
    }

    override fun onEndOfSpeech() {
        _events.tryEmit(SpeechEvent.StatusChanged(SttStatus.PROCESSING))
    }

    override fun startListening(languageCode: String) {
        speechHelper.startListening(com.robin.app.data.audioLanguageToBcp47(languageCode))
    }

    fun setUiLanguage(lang: String) {
        speechHelper.uiLanguage = lang
    }

    override fun stopListening() {
        speechHelper.stopListening()
    }

    override fun cancel() {
        speechHelper.cancel()
    }

    override fun destroy() {
        speechHelper.destroy()
    }
}
