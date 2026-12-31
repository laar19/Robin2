package com.robin.app.speech

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import java.util.Locale

/**
 * Dedicated helper for On-Device and Native SpeechRecognizer.
 * Enforces strict Main Looper thread execution for all SpeechRecognizer interactions.
 */
class OnDeviceSpeechRecognizerHelper(
    private val context: Context,
    private val listener: Listener
) {
    interface Listener {
        fun onReadyForSpeech() {}
        fun onBeginningOfSpeech() {}
        fun onRmsChanged(rmsdB: Float) {}
        fun onPartialResult(fullText: String, diffText: String) {}
        fun onFinalResult(finalText: String) {}
        fun onError(errorCode: Int, errorMsg: String, fallbackText: String) {}
        fun onEndOfSpeech() {}
    }

    companion object {
        private const val TAG = "OnDeviceSpeechHelper"
        internal const val ERROR_LANGUAGE_NOT_SUPPORTED_CODE = 12
        internal const val ERROR_LANGUAGE_UNAVAILABLE_CODE = 13

        /**
         * Checks whether hardware-accelerated on-device speech recognition is available.
         */
        fun isOnDeviceAvailable(context: Context): Boolean {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                try {
                    SpeechRecognizer.isOnDeviceRecognitionAvailable(context)
                } catch (e: Exception) {
                    Log.w(TAG, "Error checking isOnDeviceRecognitionAvailable", e)
                    false
                }
            } else {
                false
            }
        }

        internal fun mapErrorCode(error: Int, uiLanguage: String = "es"): String {
            val isEn = uiLanguage.equals("en", ignoreCase = true)
            return when (error) {
                SpeechRecognizer.ERROR_AUDIO -> if (isEn) "Audio recording error" else "Error de grabación de audio"
                SpeechRecognizer.ERROR_CLIENT -> if (isEn) "Voice client error" else "Error del cliente de voz"
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> if (isEn) "Microphone permission not granted" else "Permiso de micrófono no concedido"
                SpeechRecognizer.ERROR_NETWORK -> if (isEn) "Network error" else "Error de red"
                SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> if (isEn) "Network timeout" else "Tiempo de espera de red agotado"
                SpeechRecognizer.ERROR_NO_MATCH -> if (isEn) "No speech recognized" else "No se reconoció ninguna palabra"
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> if (isEn) "Recognizer is busy" else "Reconocedor ocupado"
                SpeechRecognizer.ERROR_SERVER -> if (isEn) "Voice server error" else "Error en el servidor de voz"
                SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> if (isEn) "Extended silence detected" else "Silencio prolongado detectado"
                ERROR_LANGUAGE_NOT_SUPPORTED_CODE -> if (isEn) {
                    "Language not supported by Android voice recognition. Install it in Android voice settings or use Vosk or Whisper Local."
                } else {
                    "Idioma no compatible con el reconocimiento de voz de Android. Instálalo en los ajustes de voz de Android o usa Vosk o Whisper local."
                }
                ERROR_LANGUAGE_UNAVAILABLE_CODE -> if (isEn) {
                    "Language not downloaded for Android voice recognition. Install it in Android voice settings or use Vosk or Whisper Local."
                } else {
                    "Idioma no descargado para el reconocimiento de voz de Android. Instálalo en los ajustes de voz de Android o usa Vosk o Whisper local."
                }
                else -> if (isEn) "Recognition error ($error)" else "Error de reconocimiento ($error)"
            }
        }
    }

    internal var uiLanguage: String = "es"
    private val mainHandler = Handler(Looper.getMainLooper())
    private var speechRecognizer: SpeechRecognizer? = null
    private var isListening: Boolean = false
    private var lastPartialText: String = ""

    private fun runOnMainThread(action: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            action()
        } else {
            mainHandler.post(action)
        }
    }

    private fun ensureRecognizerInitialized() {
        if (speechRecognizer != null) return

        try {
            speechRecognizer = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                SpeechRecognizer.isOnDeviceRecognitionAvailable(context)
            ) {
                Log.d(TAG, "Instantiating On-Device SpeechRecognizer")
                SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
            } else {
                Log.d(TAG, "Instantiating standard SpeechRecognizer (On-device flag will be preferred)")
                SpeechRecognizer.createSpeechRecognizer(context)
            }

            speechRecognizer?.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    Log.d(TAG, "onReadyForSpeech")
                    listener.onReadyForSpeech()
                }

                override fun onBeginningOfSpeech() {
                    Log.d(TAG, "onBeginningOfSpeech")
                    listener.onBeginningOfSpeech()
                }

                override fun onRmsChanged(rmsdB: Float) {
                    listener.onRmsChanged(rmsdB)
                }

                override fun onBufferReceived(buffer: ByteArray?) {}

                override fun onEndOfSpeech() {
                    Log.d(TAG, "onEndOfSpeech")
                    isListening = false
                    listener.onEndOfSpeech()
                }

                override fun onError(error: Int) {
                    isListening = false
                    val errorMsg = mapErrorCode(error, uiLanguage)
                    val fallback = lastPartialText
                    lastPartialText = ""
                    Log.e(TAG, "Speech error code $error: $errorMsg (fallbackChars=${fallback.length})")
                    listener.onError(error, errorMsg, fallback)
                }

                override fun onResults(results: Bundle?) {
                    isListening = false
                    val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    val resultText = matches?.firstOrNull() ?: lastPartialText
                    Log.d(TAG, "onResults received (${resultText.length} chars)")
                    listener.onFinalResult(resultText)
                    lastPartialText = ""
                }

                override fun onPartialResults(partialResults: Bundle?) {
                    val matches = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    val currentText = matches?.firstOrNull() ?: return
                    
                    val diff = if (currentText.startsWith(lastPartialText)) {
                        currentText.substring(lastPartialText.length)
                    } else {
                        currentText
                    }
                    lastPartialText = currentText
                    Log.d(TAG, "onPartialResult updated (${currentText.length} chars, +${diff.length})")
                    listener.onPartialResult(currentText, diff)
                }

                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
        } catch (e: Exception) {
            Log.e(TAG, "Failed to initialize SpeechRecognizer", e)
        }
    }

    fun startListening(languageCode: String = Locale.getDefault().toLanguageTag()) {
        runOnMainThread {
            try {
                ensureRecognizerInitialized()
                lastPartialText = ""

                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, languageCode)
                    putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                    putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)

                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                    }
                }

                speechRecognizer?.startListening(intent)
                isListening = true
                Log.d(TAG, "Started listening with language: $languageCode")
            } catch (e: Exception) {
                Log.e(TAG, "Exception starting listening", e)
                isListening = false
                val fallbackMsg = if (uiLanguage.equals("en", ignoreCase = true)) {
                    "Error starting microphone"
                } else {
                    "Error iniciando micrófono"
                }
                listener.onError(-1, e.message ?: fallbackMsg, "")
            }
        }
    }

    fun stopListening() {
        runOnMainThread {
            try {
                if (isListening) {
                    speechRecognizer?.stopListening()
                    isListening = false
                }
            } catch (e: Exception) {
                Log.e(TAG, "Exception stopping listening", e)
            }
        }
    }

    fun cancel() {
        runOnMainThread {
            try {
                speechRecognizer?.cancel()
                isListening = false
                lastPartialText = ""
            } catch (e: Exception) {
                Log.e(TAG, "Exception canceling speech recognition", e)
            }
        }
    }

    fun destroy() {
        runOnMainThread {
            try {
                speechRecognizer?.destroy()
                speechRecognizer = null
                isListening = false
            } catch (e: Exception) {
                Log.e(TAG, "Exception destroying SpeechRecognizer", e)
            }
        }
    }
}
