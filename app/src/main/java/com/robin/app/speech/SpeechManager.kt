package com.robin.app.speech

import android.content.Context
import android.os.Build
import android.speech.SpeechRecognizer
import android.util.Log
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * SpeechManager wrapper that leverages OnDeviceSpeechRecognizerHelper:
 * - Detects hardware-accelerated On-Device SpeechRecognizer (API 31+).
 * - Distinguishes between 100% offline and network-assisted Google recognition.
 * - Emits final recognized results via SharedFlow immediately upon onResults callback.
 * - No fake delays or synthetic transcriptions.
 */
class SpeechManager(private val context: Context) : OnDeviceSpeechRecognizerHelper.Listener {
    private val TAG = "SpeechManager"

    private val speechHelper = OnDeviceSpeechRecognizerHelper(context, this)

    private val _textState = MutableStateFlow("")
    val textState: StateFlow<String> = _textState.asStateFlow()

    private val _isListening = MutableStateFlow(false)
    val isListening: StateFlow<Boolean> = _isListening.asStateFlow()

    private val _errorState = MutableStateFlow<String?>(null)
    val errorState: StateFlow<String?> = _errorState.asStateFlow()

    // SharedFlow that emits the final recognized text string
    private val _finalResultFlow = MutableSharedFlow<String>(extraBufferCapacity = 5)
    val finalResultFlow: SharedFlow<String> = _finalResultFlow.asSharedFlow()

    val isOnDevice: Boolean
        get() = OnDeviceSpeechRecognizerHelper.isOnDeviceAvailable(context)

    /**
     * Engine display label depending on actual hardware support.
     */
    fun getEngineDisplayName(lang: String): String {
        return if (isOnDevice) {
            if (lang == "en") "Android STT (Offline On-Device)" else "Android STT (Offline En Dispositivo)"
        } else {
            if (lang == "en") "Android STT (may use Google network)" else "Android STT (puede usar red de Google)"
        }
    }

    override fun onReadyForSpeech() {
        _textState.value = "Listo para hablar..."
        _isListening.value = true
        _errorState.value = null
    }

    override fun onBeginningOfSpeech() {
        _textState.value = "Escuchando..."
    }

    override fun onPartialResult(fullText: String, diffText: String) {
        if (fullText.isNotBlank()) {
            _textState.value = fullText
        }
    }

    override fun onFinalResult(finalText: String) {
        _isListening.value = false
        if (finalText.isNotBlank()) {
            _textState.value = finalText
            _finalResultFlow.tryEmit(finalText)
        }
    }

    override fun onError(errorCode: Int, errorMsg: String, fallbackText: String) {
        _isListening.value = false
        _errorState.value = errorMsg
        if (fallbackText.isNotBlank()) {
            _textState.value = fallbackText
            _finalResultFlow.tryEmit(fallbackText)
        }
    }

    override fun onEndOfSpeech() {
        _isListening.value = false
    }

    fun setError(message: String?) {
        _errorState.value = message
    }

    fun setLiveTranscript(text: String) {
        _textState.value = text
    }

    fun startListening(languageCode: String = "es") {
        _errorState.value = null
        _textState.value = ""
        speechHelper.startListening(languageCode)
    }

    fun stopListening() {
        speechHelper.stopListening()
        _isListening.value = false
    }

    fun cancel() {
        speechHelper.cancel()
        _isListening.value = false
    }

    fun destroy() {
        speechHelper.destroy()
        _isListening.value = false
    }
}
