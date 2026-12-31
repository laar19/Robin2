package com.robin.app.audio

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.coroutines.coroutineContext

/**
 * Result data class for decoded audio.
 */
data class DecodedAudioInfo(
    val wavFile: File,
    val durationUs: Long,
    val sampleRate: Int = 16000,
    val channels: Int = 1,
    val mimeType: String
)

/**
 * Custom exception with descriptive format info when audio format cannot be decoded.
 */
class UnsupportedAudioFormatException(
    val detectedFormat: String,
    message: String
) : Exception(message)

/**
 * AudioDecoder:
 * Uses Android MediaExtractor + MediaCodec to decode any audio/video container
 * (mp3, m4a, aac, ogg/opus, wav, mp4, webm, flac, 3gp, etc.) to 16 kHz 16-bit Mono PCM WAV.
 *
 * Requirements fulfilled:
 * 1. Block-based chunk processing (never loads entire file into RAM).
 * 2. Detailed error message if the format is unsupported, showing the detected mimeType/format.
 * 3. Real progress callback (presentationTimeUs / durationUs).
 * 4. Supports splitting long audios (>10 minutes) into ~5 minute chunks with small overlap.
 * 5. Full cooperative cancellation support.
 */
object AudioDecoder {

    private const val TAG = "AudioDecoder"
    const val TARGET_SAMPLE_RATE = 16000
    const val TARGET_CHANNELS = 1
    private const val TIMEOUT_US = 10000L

    /**
     * Decodes the audio track from the given file or Uri to a 16kHz 16-bit mono WAV.
     *
     * @param context Android context for resolving ContentResolver Uris if needed.
     * @param sourceFile File to extract audio from (can be audio or video container).
     * @param outputFile Target .wav file to create.
     * @param onProgress Callback with progress from 0.0f to 1.0f based on presentationTimeUs / durationUs.
     * @param isCancelled Optional cancellation check lambda.
     */
    suspend fun decodeTo16kHzMonoWav(
        context: Context,
        sourceFile: File,
        outputFile: File,
        onProgress: (Float) -> Unit = {},
        isCancelled: () -> Boolean = { false },
        uiLanguage: String = "es"
    ): DecodedAudioInfo = withContext(Dispatchers.IO) {
        val isEn = uiLanguage.equals("en", ignoreCase = true)
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null

        try {
            extractor.setDataSource(sourceFile.absolutePath)

            val trackIndex = selectAudioTrack(extractor)
            if (trackIndex < 0) {
                val containerFormat = detectContainerFormat(sourceFile, uiLanguage)
                throw UnsupportedAudioFormatException(
                    detectedFormat = containerFormat,
                    message = if (isEn) {
                        "No valid audio track found in file (Detected format: $containerFormat)."
                    } else {
                        "No se encontró pista de audio válida en el archivo (Formato detectado: $containerFormat)."
                    }
                )
            }

            extractor.selectTrack(trackIndex)
            val format = extractor.getTrackFormat(trackIndex)
            val mimeType = format.getString(MediaFormat.KEY_MIME) ?: "unknown"
            val durationUs = if (format.containsKey(MediaFormat.KEY_DURATION)) {
                format.getLong(MediaFormat.KEY_DURATION)
            } else {
                0L
            }

            Log.i(TAG, "Iniciando decodificación de track: $trackIndex, mime: $mimeType, duración: ${durationUs / 1000} ms")

            try {
                codec = MediaCodec.createDecoderByType(mimeType)
            } catch (e: Exception) {
                throw UnsupportedAudioFormatException(
                    detectedFormat = mimeType,
                    message = if (isEn) {
                        "Audio codec not supported on this device for format: $mimeType"
                    } else {
                        "Códec de audio no soportado en este dispositivo para el formato detectado: $mimeType"
                    }
                )
            }

            codec.configure(format, null, null, 0)
            codec.start()

            outputFile.parentFile?.mkdirs()
            if (outputFile.exists()) outputFile.delete()

            // Temporary raw PCM file
            val rawPcmFile = File(outputFile.parentFile, "${outputFile.nameWithoutExtension}_temp.raw")
            if (rawPcmFile.exists()) rawPcmFile.delete()

            var totalPcmBytes = 0L

            FileOutputStream(rawPcmFile).buffered().use { rawOutput ->
                val bufferInfo = MediaCodec.BufferInfo()
                var inputEof = false
                var outputEof = false

                var inputSampleRate = if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) format.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 44100
                var inputChannels = if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 2
                var resampler: SimpleAudioResampler? = null

                while (!outputEof) {
                    coroutineContext.ensureActive()
                    if (isCancelled()) {
                        throw CancellationException(
                            if (isEn) "Audio decoding cancelled by user."
                            else "Decodificación de audio cancelada por el usuario."
                        )
                    }

                    // 1. Feed input to decoder
                    if (!inputEof) {
                        val inputBufferId = codec.dequeueInputBuffer(TIMEOUT_US)
                        if (inputBufferId >= 0) {
                            val inputBuffer = codec.getInputBuffer(inputBufferId)
                            if (inputBuffer != null) {
                                inputBuffer.clear()
                                val sampleSize = extractor.readSampleData(inputBuffer, 0)
                                if (sampleSize < 0) {
                                    codec.queueInputBuffer(inputBufferId, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                    inputEof = true
                                } else {
                                    val presentationTimeUs = extractor.sampleTime
                                    codec.queueInputBuffer(inputBufferId, 0, sampleSize, presentationTimeUs, 0)
                                    extractor.advance()
                                }
                            }
                        }
                    }

                    // 2. Read decoded PCM output
                    val outputBufferId = codec.dequeueOutputBuffer(bufferInfo, TIMEOUT_US)
                    when {
                        outputBufferId >= 0 -> {
                            val outputBuffer = codec.getOutputBuffer(outputBufferId)
                            if (outputBuffer != null && bufferInfo.size > 0) {
                                outputBuffer.position(bufferInfo.offset)
                                outputBuffer.limit(bufferInfo.offset + bufferInfo.size)

                                if (resampler == null) {
                                    resampler = SimpleAudioResampler(
                                        inputSampleRate = inputSampleRate,
                                        outputSampleRate = TARGET_SAMPLE_RATE,
                                        inputChannels = inputChannels
                                    )
                                }

                                val chunk16kHzMono = resampler.processPcmChunk(outputBuffer)
                                if (chunk16kHzMono.isNotEmpty()) {
                                    rawOutput.write(chunk16kHzMono)
                                    totalPcmBytes += chunk16kHzMono.size
                                }

                                if (durationUs > 0) {
                                    val progress = (bufferInfo.presentationTimeUs.toFloat() / durationUs.toFloat()).coerceIn(0.0f, 1.0f)
                                    onProgress(progress)
                                }
                            }

                            codec.releaseOutputBuffer(outputBufferId, false)

                            if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                outputEof = true
                            }
                        }
                        outputBufferId == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            val newFormat = codec.outputFormat
                            if (newFormat.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                                inputSampleRate = newFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                            }
                            if (newFormat.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                                inputChannels = newFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                            }
                            Log.d(TAG, "Nuevo formato de salida MediaCodec: sampleRate=$inputSampleRate, channels=$inputChannels")
                            resampler = SimpleAudioResampler(
                                inputSampleRate = inputSampleRate,
                                outputSampleRate = TARGET_SAMPLE_RATE,
                                inputChannels = inputChannels
                            )
                        }
                        outputBufferId == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                            // Wait next cycle
                        }
                    }
                }
            }

            onProgress(1.0f)

            // Convert raw PCM to valid WAV with RIFF header
            writeWavHeader(rawPcmFile, outputFile, totalPcmBytes, TARGET_SAMPLE_RATE, TARGET_CHANNELS)
            rawPcmFile.delete()

            Log.i(TAG, "Decodificación completada: ${outputFile.name} (${outputFile.length()} bytes)")

            DecodedAudioInfo(
                wavFile = outputFile,
                durationUs = durationUs,
                sampleRate = TARGET_SAMPLE_RATE,
                channels = TARGET_CHANNELS,
                mimeType = mimeType
            )
        } finally {
            try {
                codec?.stop()
                codec?.release()
            } catch (e: Exception) {
                Log.w(TAG, "Error liberando MediaCodec", e)
            }
            try {
                extractor.release()
            } catch (e: Exception) {
                Log.w(TAG, "Error liberando MediaExtractor", e)
            }
        }
    }

    /**
     * Splits a long 16kHz mono WAV file (> 10 minutes) into smaller segments of targetDurationSecs
     * (default 5 minutes = 300s) with an overlapSecs (default 3s).
     *
     * Whisper API and HTTP endpoints enforce 25 MB file size limit; 5 minutes of 16kHz 16-bit mono
     * PCM is only ~9.6 MB, safely within any API limit.
     */
    suspend fun splitWavIfNecessary(
        wavFile: File,
        targetDurationSecs: Int = 300, // 5 min
        overlapSecs: Int = 3
    ): List<File> = withContext(Dispatchers.IO) {
        if (!wavFile.exists() || wavFile.length() <= 44L) {
            return@withContext listOf(wavFile)
        }

        val totalPcmBytes = wavFile.length() - 44L
        val bytesPerSecond = TARGET_SAMPLE_RATE * TARGET_CHANNELS * 2 // 16000 * 1 * 2 = 32000 bytes/sec
        val totalDurationSecs = totalPcmBytes / bytesPerSecond

        // Only split if longer than 10 minutes (600 seconds)
        if (totalDurationSecs <= 600L) {
            return@withContext listOf(wavFile)
        }

        Log.i(TAG, "Audio largo detectado ($totalDurationSecs seg). Dividiendo en segmentos de $targetDurationSecs s...")

        val segmentBytes = targetDurationSecs * bytesPerSecond
        val overlapBytes = overlapSecs * bytesPerSecond
        val stepBytes = (segmentBytes - overlapBytes).coerceAtLeast(bytesPerSecond * 10)

        val segments = mutableListOf<File>()
        val raf = RandomAccessFile(wavFile, "r")

        try {
            var currentOffset = 44L
            var segmentIndex = 0

            while (currentOffset < wavFile.length()) {
                val remainingBytes = wavFile.length() - currentOffset
                val currentSegmentSize = remainingBytes.coerceAtMost(segmentBytes.toLong())

                val segmentFile = File(wavFile.parentFile, "${wavFile.nameWithoutExtension}_part${segmentIndex}.wav")
                if (segmentFile.exists()) segmentFile.delete()

                val rawChunk = ByteArray(currentSegmentSize.toInt())
                raf.seek(currentOffset)
                raf.readFully(rawChunk)

                // Write segment with WAV header
                FileOutputStream(segmentFile).use { fos ->
                    val header = buildWavHeader(currentSegmentSize, TARGET_SAMPLE_RATE, TARGET_CHANNELS)
                    fos.write(header)
                    fos.write(rawChunk)
                }

                segments.add(segmentFile)
                segmentIndex++

                currentOffset += stepBytes
            }
        } finally {
            raf.close()
        }

        Log.i(TAG, "Audio dividido en ${segments.size} segmentos exitosamente.")
        segments
    }

    private fun selectAudioTrack(extractor: MediaExtractor): Int {
        val numTracks = extractor.trackCount
        for (i in 0 until numTracks) {
            val format = extractor.getTrackFormat(i)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: ""
            if (mime.startsWith("audio/")) {
                return i
            }
        }
        return -1
    }

    private fun detectContainerFormat(file: File, uiLanguage: String = "es"): String {
        val isEn = uiLanguage.equals("en", ignoreCase = true)
        val ext = file.extension.lowercase()
        return when (ext) {
            "mp4", "m4v" -> if (isEn) "MP4 Video (no audio track)" else "Video MP4 (sin pista de audio)"
            "m4a", "aac" -> if (isEn) "AAC/M4A Audio" else "Audio AAC/M4A"
            "mp3" -> if (isEn) "MP3 Audio" else "Audio MP3"
            "ogg", "opus" -> if (isEn) "OGG/Opus Audio" else "Audio OGG/Opus"
            "wav" -> if (isEn) "WAV Audio" else "Audio WAV"
            "webm", "mkv" -> if (isEn) "WebM/Matroska Container" else "Contenedor WebM/Matroska"
            "3gp", "3gpp" -> if (isEn) "3GP Container" else "Contenedor 3GP"
            "flac" -> if (isEn) "FLAC Audio" else "Audio FLAC"
            else -> if (isEn) "Unsupported format: $ext" else "Formato $ext no soportado"
        }
    }

    private fun writeWavHeader(
        rawPcmFile: File,
        wavOutputFile: File,
        totalAudioLen: Long,
        sampleRate: Int,
        channels: Int
    ) {
        val header = buildWavHeader(totalAudioLen, sampleRate, channels)
        FileOutputStream(wavOutputFile).use { out ->
            out.write(header)
            rawPcmFile.inputStream().use { input ->
                input.copyTo(out)
            }
        }
    }

    fun buildWavHeader(totalAudioLen: Long, sampleRate: Int, channels: Int): ByteArray {
        val totalDataLen = totalAudioLen + 36
        val byteRate = sampleRate * channels * 2
        val header = ByteArray(44)
        val buf = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)

        buf.put("RIFF".toByteArray())
        buf.putInt(totalDataLen.toInt())
        buf.put("WAVE".toByteArray())
        buf.put("fmt ".toByteArray())
        buf.putInt(16) // Subchunk1Size (16 for PCM)
        buf.putShort(1.toShort()) // AudioFormat (1 for PCM)
        buf.putShort(channels.toShort())
        buf.putInt(sampleRate)
        buf.putInt(byteRate)
        buf.putShort((channels * 2).toShort()) // BlockAlign
        buf.putShort(16.toShort()) // BitsPerSample
        buf.put("data".toByteArray())
        buf.putInt(totalAudioLen.toInt())

        return header
    }

    /**
     * Resamples multi-channel / arbitrary sample rate PCM to 16 kHz Mono 16-bit PCM.
     */
    private class SimpleAudioResampler(
        val inputSampleRate: Int,
        val outputSampleRate: Int,
        val inputChannels: Int
    ) {
        fun processPcmChunk(inputBuffer: ByteBuffer): ByteArray {
            val byteCount = inputBuffer.remaining()
            val shortCount = byteCount / 2
            val shortBuffer = inputBuffer.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            val samples = ShortArray(shortCount)
            shortBuffer.get(samples)

            // 1. Downmix to Mono if multi-channel
            val monoSamples = if (inputChannels > 1) {
                val frameCount = shortCount / inputChannels
                val mono = ShortArray(frameCount)
                for (i in 0 until frameCount) {
                    var sum = 0
                    for (ch in 0 until inputChannels) {
                        sum += samples[i * inputChannels + ch]
                    }
                    mono[i] = (sum / inputChannels).coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
                }
                mono
            } else {
                samples
            }

            // 2. Resample to 16 kHz if different
            val resampled = if (inputSampleRate != outputSampleRate && inputSampleRate > 0) {
                resampleLinear(monoSamples, inputSampleRate, outputSampleRate)
            } else {
                monoSamples
            }

            // 3. Convert ShortArray back to ByteArray (Little-Endian 16-bit PCM)
            val outputBytes = ByteArray(resampled.size * 2)
            val outBuf = ByteBuffer.wrap(outputBytes).order(ByteOrder.LITTLE_ENDIAN)
            for (s in resampled) {
                outBuf.putShort(s)
            }

            return outputBytes
        }

        private fun resampleLinear(input: ShortArray, inRate: Int, outRate: Int): ShortArray {
            val ratio = inRate.toDouble() / outRate.toDouble()
            val outLength = (input.size / ratio).toInt()
            val output = ShortArray(outLength)

            for (i in 0 until outLength) {
                val inPos = i * ratio
                val inIndex = inPos.toInt()
                val frac = (inPos - inIndex).toFloat()

                val sample0 = input[inIndex.coerceAtMost(input.size - 1)]
                val sample1 = input[(inIndex + 1).coerceAtMost(input.size - 1)]

                val interpolated = (sample0 * (1f - frac) + sample1 * frac).toInt()
                output[i] = interpolated.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
            }
            return output
        }
    }
}
