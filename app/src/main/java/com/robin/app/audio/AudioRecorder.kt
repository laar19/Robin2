package com.robin.app.audio

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt

/**
 * Robust audio recorder using AudioRecord:
 * - 16000 Hz, Mono, 16-bit PCM.
 * - AudioSource: VOICE_RECOGNITION.
 * - Writes valid RIFF/WAVE header (44 bytes).
 * - Exposes normalized RMS level (0..1) and real recorded duration in milliseconds.
 * - Handles AudioFocus and max recording duration limit (default 10 minutes).
 */
class AudioRecorder(
    private val context: Context,
    private val maxDurationMs: Long = 10 * 60 * 1000L // 10 minutes limit
) : AudioCaptureController {
        companion object {
            private const val TAG = "AudioRecorder"
            const val SAMPLE_RATE = 16000
            const val CHANNEL_CONFIG = AudioFormat.CHANNEL_IN_MONO
            const val AUDIO_FORMAT = AudioFormat.ENCODING_PCM_16BIT

            /**
             * Generates a 44-byte standard RIFF/WAVE PCM header.
             */
            fun buildWavHeader(
                audioLength: Long,
                sampleRate: Int = SAMPLE_RATE,
                channels: Int = 1,
                bitsPerSample: Int = 16
            ): ByteArray {
                val totalDataLen = audioLength + 36
                val byteRate = (sampleRate * channels * bitsPerSample / 8).toLong()
                val blockAlign = (channels * bitsPerSample / 8).toShort()

                val header = ByteArray(44)
                // RIFF chunk descriptor
                header[0] = 'R'.code.toByte()
                header[1] = 'I'.code.toByte()
                header[2] = 'F'.code.toByte()
                header[3] = 'F'.code.toByte()
                header[4] = (totalDataLen and 0xff).toByte()
                header[5] = ((totalDataLen shr 8) and 0xff).toByte()
                header[6] = ((totalDataLen shr 16) and 0xff).toByte()
                header[7] = ((totalDataLen shr 24) and 0xff).toByte()
                // WAVE header
                header[8] = 'W'.code.toByte()
                header[9] = 'A'.code.toByte()
                header[10] = 'V'.code.toByte()
                header[11] = 'E'.code.toByte()
                // 'fmt ' subchunk
                header[12] = 'f'.code.toByte()
                header[13] = 'm'.code.toByte()
                header[14] = 't'.code.toByte()
                header[15] = ' '.code.toByte()
                header[16] = 16 // 16 for PCM
                header[17] = 0
                header[18] = 0
                header[19] = 0
                header[20] = 1 // AudioFormat 1 = PCM
                header[21] = 0
                header[22] = channels.toByte()
                header[23] = 0
                header[24] = (sampleRate and 0xff).toByte()
                header[25] = ((sampleRate shr 8) and 0xff).toByte()
                header[26] = ((sampleRate shr 16) and 0xff).toByte()
                header[27] = ((sampleRate shr 24) and 0xff).toByte()
                header[28] = (byteRate and 0xff).toByte()
                header[29] = ((byteRate shr 8) and 0xff).toByte()
                header[30] = ((byteRate shr 16) and 0xff).toByte()
                header[31] = ((byteRate shr 24) and 0xff).toByte()
                header[32] = (blockAlign.toInt() and 0xff).toByte()
                header[33] = ((blockAlign.toInt() shr 8) and 0xff).toByte()
                header[34] = bitsPerSample.toByte()
                header[35] = 0
                // 'data' subchunk
                header[36] = 'd'.code.toByte()
                header[37] = 'a'.code.toByte()
                header[38] = 't'.code.toByte()
                header[39] = 'a'.code.toByte()
                header[40] = (audioLength and 0xff).toByte()
                header[41] = ((audioLength shr 8) and 0xff).toByte()
                header[42] = ((audioLength shr 16) and 0xff).toByte()
                header[43] = ((audioLength shr 24) and 0xff).toByte()
                return header
            }

            fun writeWavHeader(
                file: File,
                audioLength: Long,
                sampleRate: Int = SAMPLE_RATE,
                channels: Int = 1,
                bitsPerSample: Int = 16
            ) {
                val header = buildWavHeader(audioLength, sampleRate, channels, bitsPerSample)
                try {
                    RandomAccessFile(file, "rw").use { raf ->
                        raf.seek(0)
                        raf.write(header)
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Error writing WAV header", e)
                }
            }
        }

    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private var audioFocusRequest: AudioFocusRequest? = null

    private var audioRecord: AudioRecord? = null
    private var recordingJob: Job? = null
    private var recordScope = CoroutineScope(Dispatchers.IO)

    private val _rmsLevel = MutableStateFlow(0f)
    override val rmsLevel: StateFlow<Float> = _rmsLevel.asStateFlow()

    private val _isRecording = MutableStateFlow(false)
    val isRecording: StateFlow<Boolean> = _isRecording.asStateFlow()

    private val _durationMs = MutableStateFlow(0L)
    val durationMs: StateFlow<Long> = _durationMs.asStateFlow()

    private var currentOutputFile: File? = null
    private var startTimeMillis: Long = 0L

    /**
     * Optional callback invoked with real-time PCM buffers for live streaming speech recognition (Vosk).
     */
    override var pcmCallback: ((buffer: ShortArray, readSize: Int) -> Unit)? = null
    internal var uiLanguage: String = "es"

    private fun isEnUi(): Boolean = uiLanguage.equals("en", ignoreCase = true)

    /**
     * Starts recording audio to a WAV file in context.cacheDir/recordings/.
     * @return Result.success with output File, or Result.failure with descriptive exception.
     */
    @Synchronized
    override fun start(): Result<File> {
        if (_isRecording.value) {
            return Result.failure(
                IllegalStateException(
                    if (isEnUi()) "Recording is already in progress"
                    else "La grabación ya está en curso"
                )
            )
        }

        // 1. Verify RECORD_AUDIO permission
        val hasPermission = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasPermission) {
            val msg = if (isEnUi()) "Microphone permission not granted" else "Permiso de micrófono no concedido"
            Log.e(TAG, msg)
            return Result.failure(SecurityException(msg))
        }

        // 2. Request Audio Focus
        requestAudioFocus()

        // 3. Prepare buffer and AudioRecord instance
        val minBufferSize = AudioRecord.getMinBufferSize(SAMPLE_RATE, CHANNEL_CONFIG, AUDIO_FORMAT)
        if (minBufferSize == AudioRecord.ERROR || minBufferSize == AudioRecord.ERROR_BAD_VALUE) {
            abandonAudioFocus()
            val msg = if (isEnUi()) "Audio parameters not supported by device" else "Parámetros de audio no soportados por el hardware"
            Log.e(TAG, msg)
            return Result.failure(IllegalStateException(msg))
        }

        val bufferSize = (minBufferSize * 2).coerceAtLeast(4096)
        val recorder = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                SAMPLE_RATE,
                CHANNEL_CONFIG,
                AUDIO_FORMAT,
                bufferSize
            )
        } catch (e: Exception) {
            abandonAudioFocus()
            val msg = if (isEnUi()) {
                "Microphone occupied by another app or unavailable"
            } else {
                "Micrófono ocupado por otra app o no disponible"
            }
            Log.e(TAG, msg, e)
            return Result.failure(IllegalStateException(msg, e))
        }

        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            abandonAudioFocus()
            val msg = if (isEnUi()) {
                "Microphone not initialized or blocked by another app"
            } else {
                "Micrófono no disponible o bloqueado por otra aplicación"
            }
            Log.e(TAG, msg)
            return Result.failure(IllegalStateException(msg))
        }

        try {
            recorder.startRecording()
        } catch (e: Exception) {
            recorder.release()
            abandonAudioFocus()
            val msg = if (isEnUi()) {
                "Failed to start recording: ${e.message}"
            } else {
                "Error al iniciar captura de audio: ${e.message}"
            }
            Log.e(TAG, msg, e)
            return Result.failure(IllegalStateException(msg, e))
        }

        // 4. Prepare directory and output WAV file
        val recordingsDir = File(context.cacheDir, "recordings").apply {
            if (!exists()) mkdirs()
        }
        val outputFile = File(recordingsDir, "rec_${System.currentTimeMillis()}.wav")
        currentOutputFile = outputFile
        audioRecord = recorder
        _isRecording.value = true
        startTimeMillis = System.currentTimeMillis()
        _durationMs.value = 0L
        _rmsLevel.value = 0f

        // 5. Launch recording loop on Dispatchers.IO
        recordingJob = recordScope.launch {
            var rawDataSize = 0L
            val audioData = ShortArray(bufferSize / 2)

            FileOutputStream(outputFile).use { fos ->
                // Write blank 44-byte WAV header placeholder
                val emptyHeader = ByteArray(44)
                fos.write(emptyHeader)

                val byteBuffer = ByteBuffer.allocate(audioData.size * 2).order(ByteOrder.LITTLE_ENDIAN)

                while (isActive && _isRecording.value) {
                    val readSamples = recorder.read(audioData, 0, audioData.size)
                    if (readSamples > 0) {
                        pcmCallback?.invoke(audioData, readSamples)
                        byteBuffer.clear()
                        var sumSquares = 0.0
                        for (i in 0 until readSamples) {
                            val sample = audioData[i]
                            byteBuffer.putShort(sample)
                            sumSquares += (sample * sample).toDouble()
                        }
                        val bytesRead = readSamples * 2
                        fos.write(byteBuffer.array(), 0, bytesRead)
                        rawDataSize += bytesRead

                        // Compute RMS amplitude normalized to 0.0 .. 1.0
                        val meanSquare = sumSquares / readSamples
                        val rms = sqrt(meanSquare).toFloat()
                        // Peak is ~32767 for 16-bit PCM; normalize with soft logarithmic/linear curve
                        val normalizedRms = (rms / 32767f * 3.5f).coerceIn(0f, 1f)
                        _rmsLevel.value = normalizedRms

                        val elapsed = System.currentTimeMillis() - startTimeMillis
                        _durationMs.value = elapsed

                        if (elapsed >= maxDurationMs) {
                            Log.w(TAG, "Max recording duration limit reached ($maxDurationMs ms). Stopping.")
                            launch(Dispatchers.Main) {
                                stop()
                            }
                            break
                        }
                    } else if (readSamples == AudioRecord.ERROR_INVALID_OPERATION || readSamples == AudioRecord.ERROR_BAD_VALUE) {
                        Log.e(TAG, "AudioRecord read error: $readSamples")
                        break
                    }
                }
                fos.flush()
            }

            // Write final WAV header with correct sizes
            writeWavHeader(outputFile, rawDataSize, SAMPLE_RATE, 1, 16)
        }

        return Result.success(outputFile)
    }

    /**
     * Stops the ongoing recording and returns the final WAV File.
     */
    @Synchronized
    override fun stop(): File? {
        if (!_isRecording.value) return currentOutputFile

        _isRecording.value = false
        _durationMs.value = System.currentTimeMillis() - startTimeMillis
        _rmsLevel.value = 0f

        try {
            audioRecord?.stop()
        } catch (e: Exception) {
            Log.e(TAG, "Error stopping AudioRecord", e)
        } finally {
            try {
                audioRecord?.release()
            } catch (_: Exception) {}
            audioRecord = null
        }

        recordingJob?.cancel()
        recordingJob = null
        abandonAudioFocus()

        val file = currentOutputFile
        if (file != null && file.exists()) {
            val audioLength = (file.length() - 44).coerceAtLeast(0)
            writeWavHeader(file, audioLength, SAMPLE_RATE, 1, 16)
        }
        return file
    }

    /**
     * Cancels recording and deletes the partial file.
     */
    @Synchronized
    override fun cancel() {
        _isRecording.value = false
        _rmsLevel.value = 0f
        _durationMs.value = 0L

        try {
            audioRecord?.stop()
        } catch (_: Exception) {}
        try {
            audioRecord?.release()
        } catch (_: Exception) {}
        audioRecord = null

        recordingJob?.cancel()
        recordingJob = null
        abandonAudioFocus()

        currentOutputFile?.let {
            if (it.exists()) {
                it.delete()
            }
        }
        currentOutputFile = null
    }



    private fun requestAudioFocus() {
        val am = audioManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val playbackAttributes = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
            val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
                .setAudioAttributes(playbackAttributes)
                .setAcceptsDelayedFocusGain(false)
                .build()
            audioFocusRequest = request
            am.requestAudioFocus(request)
        } else {
            @Suppress("DEPRECATION")
            am.requestAudioFocus(null, AudioManager.STREAM_VOICE_CALL, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
        }
    }

    private fun abandonAudioFocus() {
        val am = audioManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            audioFocusRequest?.let {
                am.abandonAudioFocusRequest(it)
                audioFocusRequest = null
            }
        } else {
            @Suppress("DEPRECATION")
            am.abandonAudioFocus(null)
        }
    }
}
