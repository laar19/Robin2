package com.robin.app.speech.engines

import android.content.Context
import com.robin.app.speech.SpeechManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.io.File

class AndroidSttEngine(
    private val speechManager: SpeechManager
) : SttEngine {

    override val id: String = "android_stt"
    override val displayName: String
        get() = if (speechManager.isOnDevice) "Android STT (Offline)" else "Android STT (red de Google)"

    override fun supportsStreaming(): Boolean = true
    override fun supportsFileTranscription(): Boolean = false

    override fun isAvailable(context: Context, lang: String): Boolean = true

    private var streamingJob: Job? = null
    private val scope = CoroutineScope(Dispatchers.Main)

    override fun startStreaming(
        context: Context,
        lang: String,
        onPartialResult: (String) -> Unit,
        onFinalResult: (String) -> Unit,
        onError: (String) -> Unit
    ) {
        streamingJob?.cancel()
        streamingJob = scope.launch {
            launch {
                speechManager.textState.collect { text ->
                    if (text.isNotBlank() && text != "Listo para hablar..." && text != "Escuchando...") {
                        onPartialResult(text)
                    }
                }
            }
            launch {
                speechManager.finalResultFlow.collect { finalText ->
                    if (finalText.isNotBlank()) {
                        onFinalResult(finalText)
                    }
                }
            }
            launch {
                speechManager.errorState.collect { err ->
                    if (err != null) {
                        onError(err)
                    }
                }
            }
        }
        speechManager.startListening(lang)
    }

    override fun stopStreaming() {
        speechManager.stopListening()
        streamingJob?.cancel()
        streamingJob = null
    }

    override suspend fun transcribe(file: File, lang: String): Result<String> {
        return Result.failure(UnsupportedOperationException("Android STT no soporta transcripción por lotes de archivos de audio."))
    }

    override fun release() {
        stopStreaming()
    }
}
