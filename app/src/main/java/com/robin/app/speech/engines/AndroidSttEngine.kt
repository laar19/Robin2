package com.robin.app.speech.engines

import android.content.Context
import android.speech.SpeechRecognizer
import com.robin.app.speech.SpeechEvent
import com.robin.app.speech.SpeechRecognitionPort
import com.robin.app.speech.SttStatus
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File

class AndroidSttEngine(
    private val speechPort: SpeechRecognitionPort,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val postStopTimeoutMs: Long = 5000L
) : SttEngine {

    internal var uiLanguage: String = "es"
    override val id: String = "android_stt"
    override val displayName: String
        get() = if (speechPort.isOnDevice) "Android STT (Offline)" else "Android STT (Google)"

    override fun supportsStreaming(): Boolean = true
    override fun supportsFileTranscription(): Boolean = false
    override fun requiresAudioRecorder(): Boolean = false

    override fun isAvailable(context: Context, lang: String): Boolean = true

    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private var streamingJob: Job? = null
    private var timeoutJob: Job? = null

    override fun startStreaming(
        context: Context,
        lang: String,
        onPartialResult: (String) -> Unit,
        onFinalResult: (String) -> Unit,
        onError: (String) -> Unit,
        onStatusChanged: (SttStatus) -> Unit
    ) {
        cancelActiveJobs()

        // UNDISPATCHED guarantees the SharedFlow collector subscribes before startListening emits events.
        streamingJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            speechPort.events.collect { event ->
                when (event) {
                    is SpeechEvent.StatusChanged -> {
                        onStatusChanged(event.status)
                        if (event.status == SttStatus.PROCESSING) {
                            schedulePostStopTimeout(onStatusChanged)
                        }
                    }

                    is SpeechEvent.PartialResult -> {
                        if (event.text.isNotBlank()) {
                            onPartialResult(event.text)
                        }
                    }

                    is SpeechEvent.FinalResult -> {
                        timeoutJob?.cancel()
                        val cleaned = event.text.trim()
                        if (cleaned.isNotEmpty()) {
                            onFinalResult(cleaned)
                        } else {
                            onStatusChanged(SttStatus.IDLE)
                        }
                        cancelActiveJobs()
                    }

                    is SpeechEvent.Error -> {
                        timeoutJob?.cancel()
                        val fallback = event.fallbackText.trim()
                        if (fallback.isNotEmpty()) {
                            onFinalResult(fallback)
                        } else if (
                            event.errorCode == SpeechRecognizer.ERROR_SPEECH_TIMEOUT ||
                            event.errorCode == SpeechRecognizer.ERROR_NO_MATCH
                        ) {
                            onStatusChanged(SttStatus.IDLE)
                        } else {
                            onError(event.message)
                        }
                        cancelActiveJobs()
                    }
                }
            }
        }

        speechPort.startListening(lang)
    }

    /**
     * Requests the native recognizer to stop listening, while KEEPING streamingJob alive
     * so delayed onResults() or onError() callbacks are still delivered and saved.
     */
    override fun stopStreaming() {
        speechPort.stopListening()
        if (streamingJob?.isActive == true) {
            schedulePostStopTimeout(null)
        }
    }

    private fun schedulePostStopTimeout(onStatusChanged: ((SttStatus) -> Unit)?) {
        timeoutJob?.cancel()
        if (postStopTimeoutMs <= 0L) return
        timeoutJob = scope.launch {
            delay(postStopTimeoutMs)
            if (streamingJob?.isActive == true) {
                onStatusChanged?.invoke(SttStatus.IDLE)
                cancelActiveJobs()
            }
        }
    }

    private fun cancelActiveJobs() {
        timeoutJob?.cancel()
        timeoutJob = null
        streamingJob?.cancel()
        streamingJob = null
    }

    override suspend fun transcribe(file: File, lang: String): Result<String> {
        val msg = if (uiLanguage.equals("en", ignoreCase = true)) {
            "Android STT does not support batch audio file transcription."
        } else {
            "Android STT no soporta transcripción por lotes de archivos de audio."
        }
        return Result.failure(UnsupportedOperationException(msg))
    }

    override fun release() {
        cancelActiveJobs()
        speechPort.cancel()
    }
}
