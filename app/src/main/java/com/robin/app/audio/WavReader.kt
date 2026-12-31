package com.robin.app.audio

import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

data class WavHeader(
    val sampleRate: Int,
    val numChannels: Int,
    val bitsPerSample: Int,
    val audioFormat: Int, // 1 = PCM, 3 = IEEE float
    val dataOffset: Long,
    val dataSizeBytes: Long
) {
    val bytesPerSample: Int get() = bitsPerSample / 8
    val frameSizeBytes: Int get() = bytesPerSample * numChannels
    val totalFrames: Long get() = if (frameSizeBytes > 0) dataSizeBytes / frameSizeBytes else 0L
}

/**
 * Chunk-aware RIFF/WAVE reader that locates "fmt " and "data" chunks regardless of
 * non-standard metadata chunks (LIST, INFO, JUNK, fact, bext, etc.) and supports
 * bounded streaming reads without loading long files into memory.
 */
object WavReader {
    private const val FORMAT_PCM = 1
    private const val FORMAT_IEEE_FLOAT = 3
    private const val FORMAT_EXTENSIBLE = 0xFFFE

    fun parseWavHeader(file: File, uiLanguage: String = "es"): WavHeader {
        val isEn = uiLanguage.equals("en", ignoreCase = true)
        if (!file.exists() || !file.isFile || file.length() < 12L) {
            throw IllegalArgumentException(
                if (isEn) "WAV file does not exist or is too short: ${file.name}"
                else "Archivo WAV inexistente o demasiado corto: ${file.name}"
            )
        }

        val fileLength = file.length()
        RandomAccessFile(file, "r").use { raf ->
            val riffHeader = ByteArray(12)
            raf.readFully(riffHeader)

            val riffTag = String(riffHeader, 0, 4, Charsets.US_ASCII)
            val waveTag = String(riffHeader, 8, 4, Charsets.US_ASCII)
            if (riffTag != "RIFF" || waveTag != "WAVE") {
                throw IllegalArgumentException(
                    if (isEn) "Invalid WAV header (expected RIFF/WAVE): ${file.name}"
                    else "Cabecera WAV inválida (esperado RIFF/WAVE): ${file.name}"
                )
            }

            var foundFmt = false
            var audioFormat = 0
            var numChannels = 0
            var sampleRate = 0
            var bitsPerSample = 0

            var foundData = false
            var dataOffset = -1L
            var dataSizeBytes = 0L

            val chunkHeader = ByteArray(8)
            var pos = 12L

            while (pos + 8L <= fileLength) {
                raf.seek(pos)
                val read = raf.read(chunkHeader)
                if (read < 8) break

                val chunkId = String(chunkHeader, 0, 4, Charsets.US_ASCII)
                val rawChunkSize = ByteBuffer.wrap(chunkHeader, 4, 4)
                    .order(ByteOrder.LITTLE_ENDIAN)
                    .int
                    .toLong() and 0xFFFFFFFFL

                val chunkDataStart = pos + 8L
                val remainingInFile = (fileLength - chunkDataStart).coerceAtLeast(0L)
                // Handle streaming writers that leave chunkSize as 0xFFFFFFFF
                val actualChunkSize = if (rawChunkSize == 0xFFFFFFFFL || rawChunkSize > remainingInFile) {
                    remainingInFile
                } else {
                    rawChunkSize
                }

                when (chunkId) {
                    "fmt " -> {
                        if (actualChunkSize < 16L) {
                            throw IllegalArgumentException(
                                if (isEn) "Truncated 'fmt ' chunk in WAV: ${file.name}"
                                else "Chunk 'fmt ' truncado en WAV: ${file.name}"
                            )
                        }
                        val fmtBytes = ByteArray(actualChunkSize.coerceAtMost(40L).toInt())
                        raf.readFully(fmtBytes)
                        val bb = ByteBuffer.wrap(fmtBytes).order(ByteOrder.LITTLE_ENDIAN)
                        var fmt = bb.getShort(0).toInt() and 0xFFFF
                        numChannels = bb.getShort(2).toInt() and 0xFFFF
                        sampleRate = bb.getInt(4)
                        bitsPerSample = bb.getShort(14).toInt() and 0xFFFF
                        if (fmt == FORMAT_EXTENSIBLE && fmtBytes.size >= 26) {
                            fmt = bb.getShort(24).toInt() and 0xFFFF
                        }
                        audioFormat = fmt
                        foundFmt = true
                    }
                    "data" -> {
                        dataOffset = chunkDataStart
                        dataSizeBytes = actualChunkSize
                        foundData = true
                    }
                }

                if (foundFmt && foundData) break

                // Chunks in RIFF are word-aligned (padded to an even byte length)
                val paddedSize = rawChunkSize + (rawChunkSize and 1L)
                if (rawChunkSize == 0xFFFFFFFFL || paddedSize < 0L || chunkDataStart + paddedSize > fileLength) {
                    break
                }
                pos = chunkDataStart + paddedSize
            }

            if (!foundFmt) {
                throw IllegalArgumentException(
                    if (isEn) "WAV missing 'fmt ' chunk: ${file.name}"
                    else "WAV sin chunk 'fmt ': ${file.name}"
                )
            }
            if (!foundData || dataOffset < 0L) {
                throw IllegalArgumentException(
                    if (isEn) "WAV missing 'data' chunk: ${file.name}"
                    else "WAV sin chunk 'data': ${file.name}"
                )
            }
            if (numChannels <= 0 || sampleRate <= 0) {
                throw IllegalArgumentException(
                    if (isEn) "Invalid WAV parameters (channels=$numChannels, sampleRate=$sampleRate)"
                    else "Parámetros WAV inválidos (canales=$numChannels, sampleRate=$sampleRate)"
                )
            }
            val validPcm = audioFormat == FORMAT_PCM && (bitsPerSample == 8 || bitsPerSample == 16 || bitsPerSample == 24 || bitsPerSample == 32)
            val validFloat = audioFormat == FORMAT_IEEE_FLOAT && bitsPerSample == 32
            if (!validPcm && !validFloat) {
                throw IllegalArgumentException(
                    if (isEn) "Unsupported WAV format (format=$audioFormat, bits=$bitsPerSample)"
                    else "Formato WAV no soportado (format=$audioFormat, bits=$bitsPerSample)"
                )
            }

            return WavHeader(
                sampleRate = sampleRate,
                numChannels = numChannels,
                bitsPerSample = bitsPerSample,
                audioFormat = audioFormat,
                dataOffset = dataOffset,
                dataSizeBytes = dataSizeBytes
            )
        }
    }

    /**
     * Reads all samples from a small WAV file into a normalized mono FloatArray (-1..1).
     * Do NOT use for very long files; use [openFloatSampleStream] instead.
     */
    fun readWavSamples(file: File, uiLanguage: String = "es"): Pair<FloatArray, Int> {
        val isEn = uiLanguage.equals("en", ignoreCase = true)
        openFloatSampleStream(file, uiLanguage).use { stream ->
            val totalFrames = stream.header.totalFrames
            if (totalFrames > Int.MAX_VALUE) {
                throw IllegalArgumentException(
                    if (isEn) "WAV file is too large to load completely into memory"
                    else "Archivo WAV demasiado grande para cargarlo completo en memoria"
                )
            }
            val out = FloatArray(totalFrames.toInt())
            var offset = 0
            while (offset < out.size) {
                val read = stream.readMonoSamples(out, offset, out.size - offset)
                if (read <= 0) break
                offset += read
            }
            val result = if (offset == out.size) out else out.copyOf(offset)
            return result to stream.header.sampleRate
        }
    }

    fun openFloatSampleStream(file: File, uiLanguage: String = "es"): WavFloatSampleStream {
        val header = parseWavHeader(file, uiLanguage)
        return WavFloatSampleStream(file, header)
    }

    fun openDataByteStream(file: File, uiLanguage: String = "es"): WavDataByteStream {
        val header = parseWavHeader(file, uiLanguage)
        return WavDataByteStream(file, header)
    }

    /**
     * Bounded streaming reader over the raw bytes of the WAV "data" chunk.
     */
    class WavDataByteStream(file: File, val header: WavHeader) : Closeable {
        private val fis = FileInputStream(file)
        private var remainingBytes: Long = header.dataSizeBytes

        init {
            skipFully(fis, header.dataOffset)
        }

        fun read(buffer: ByteArray, offset: Int = 0, length: Int = buffer.size - offset): Int {
            if (remainingBytes <= 0L || length <= 0) return -1
            val toRead = length.toLong().coerceAtMost(remainingBytes).toInt()
            val read = fis.read(buffer, offset, toRead)
            if (read <= 0) {
                remainingBytes = 0L
                return -1
            }
            remainingBytes -= read
            return read
        }

        override fun close() {
            fis.close()
        }
    }

    /**
     * Bounded streaming reader decoding WAV frames into normalized mono floats (-1..1).
     */
    class WavFloatSampleStream(file: File, val header: WavHeader) : Closeable {
        private val dataStream = WavDataByteStream(file, header)
        private val frameSize = header.frameSizeBytes
        private val rawBuffer = ByteArray((frameSize * 2048).coerceAtLeast(frameSize))
        private var leftover = 0

        fun readMonoSamples(dest: FloatArray, destOffset: Int = 0, maxFrames: Int = dest.size - destOffset): Int {
            if (maxFrames <= 0) return 0
            var framesWritten = 0
            val bytesPerSample = header.bytesPerSample
            val channels = header.numChannels

            while (framesWritten < maxFrames) {
                val framesNeeded = maxFrames - framesWritten
                val bytesWanted = (framesNeeded.toLong() * frameSize)
                    .coerceAtMost((rawBuffer.size - leftover).toLong())
                    .toInt()
                if (bytesWanted <= 0 && leftover < frameSize) break

                val bytesRead = if (bytesWanted > 0) dataStream.read(rawBuffer, leftover, bytesWanted) else -1
                if (bytesRead > 0) {
                    leftover += bytesRead
                }

                val availableFrames = leftover / frameSize
                if (availableFrames == 0) break

                val framesToDecode = availableFrames.coerceAtMost(framesNeeded)
                var pos = 0
                for (f in 0 until framesToDecode) {
                    var sum = 0f
                    for (c in 0 until channels) {
                        sum += decodeSample(rawBuffer, pos, header.audioFormat, header.bitsPerSample)
                        pos += bytesPerSample
                    }
                    dest[destOffset + framesWritten] = sum / channels
                    framesWritten++
                }

                val consumedBytes = framesToDecode * frameSize
                leftover -= consumedBytes
                if (leftover > 0) {
                    System.arraycopy(rawBuffer, consumedBytes, rawBuffer, 0, leftover)
                }

                if (bytesRead <= 0 && leftover < frameSize) break
            }

            return if (framesWritten == 0) -1 else framesWritten
        }

        private fun decodeSample(buf: ByteArray, pos: Int, audioFormat: Int, bitsPerSample: Int): Float {
            return when {
                audioFormat == FORMAT_IEEE_FLOAT && bitsPerSample == 32 -> {
                    val bits = (buf[pos].toInt() and 0xFF) or
                        ((buf[pos + 1].toInt() and 0xFF) shl 8) or
                        ((buf[pos + 2].toInt() and 0xFF) shl 16) or
                        ((buf[pos + 3].toInt() and 0xFF) shl 24)
                    Float.fromBits(bits).coerceIn(-1f, 1f)
                }
                bitsPerSample == 8 -> {
                    ((buf[pos].toInt() and 0xFF) - 128) / 128.0f
                }
                bitsPerSample == 16 -> {
                    val sample = ((buf[pos + 1].toInt() shl 8) or (buf[pos].toInt() and 0xFF)).toShort()
                    sample / 32768.0f
                }
                bitsPerSample == 24 -> {
                    var sample = (buf[pos].toInt() and 0xFF) or
                        ((buf[pos + 1].toInt() and 0xFF) shl 8) or
                        ((buf[pos + 2].toInt() and 0xFF) shl 16)
                    if (sample and 0x800000 != 0) sample = sample or 0xFF000000.toInt()
                    sample / 8388608.0f
                }
                bitsPerSample == 32 -> {
                    val sample = (buf[pos].toInt() and 0xFF) or
                        ((buf[pos + 1].toInt() and 0xFF) shl 8) or
                        ((buf[pos + 2].toInt() and 0xFF) shl 16) or
                        ((buf[pos + 3].toInt() and 0xFF) shl 24)
                    sample / 2147483648.0f
                }
                else -> 0f
            }
        }

        override fun close() {
            dataStream.close()
        }
    }

    private fun skipFully(fis: FileInputStream, count: Long) {
        var remaining = count
        while (remaining > 0L) {
            val skipped = fis.skip(remaining)
            if (skipped > 0L) {
                remaining -= skipped
            } else {
                if (fis.read() == -1) break
                remaining--
            }
        }
    }
}

/**
 * Splits a stream of mono PCM samples into chunks of at most [maxChunkSeconds] (default 28 s),
 * cutting at the quietest point within the last [searchWindowSeconds] (default 5 s) of each chunk
 * whenever more audio follows. Uses constant memory (~1 chunk + 1 sample) and neither loses nor
 * duplicates any samples.
 */
object WhisperAudioChunker {
    const val MAX_CHUNK_SECONDS = 28
    const val SILENCE_SEARCH_SECONDS = 5
    private const val ENERGY_FRAME_MS = 50

    fun findQuietCutIndex(
        samples: FloatArray,
        sampleRate: Int,
        searchStart: Int,
        searchEnd: Int
    ): Int {
        val start = searchStart.coerceIn(1, samples.size)
        val end = searchEnd.coerceIn(start, samples.size)
        if (end <= start) return end

        val frameSize = (sampleRate * ENERGY_FRAME_MS / 1000).coerceAtLeast(1)
        val totalSearch = end - start
        if (totalSearch <= frameSize) {
            return start + totalSearch / 2
        }

        var bestMidpoint = end
        var bestEnergy = Double.MAX_VALUE
        var pos = start
        while (pos + frameSize <= end) {
            var energy = 0.0
            for (i in pos until pos + frameSize) {
                val s = samples[i].toDouble()
                energy += s * s
            }
            if (energy < bestEnergy) {
                bestEnergy = energy
                bestMidpoint = pos + frameSize / 2
            }
            pos += frameSize
        }
        return bestMidpoint.coerceIn(start, end)
    }

    /**
     * Streams chunks from [readSamples] into [onChunk]. [onChunk] receives a fresh copy
     * slice `[0, length)` so callers may safely retain or inspect chunks independently.
     */
    fun forEachChunk(
        sampleRate: Int,
        maxChunkSeconds: Int = MAX_CHUNK_SECONDS,
        searchWindowSeconds: Int = SILENCE_SEARCH_SECONDS,
        readSamples: (buffer: FloatArray, offset: Int, maxCount: Int) -> Int,
        isCancelled: () -> Boolean = { false },
        onChunk: (chunk: FloatArray) -> Unit
    ) {
        val maxSamples = (sampleRate.toLong() * maxChunkSeconds).coerceAtLeast(1L).toInt()
        val searchSamples = (sampleRate.toLong() * searchWindowSeconds)
            .coerceIn(1L, maxSamples.toLong())
            .toInt()
        // +1 lookahead sample lets us tell whether more audio follows an exact maxSamples boundary
        val rollingBuffer = FloatArray(maxSamples + 1)
        var buffered = 0
        var eof = false

        while (!eof || buffered > 0) {
            if (isCancelled()) return

            while (!eof && buffered < rollingBuffer.size) {
                val read = readSamples(rollingBuffer, buffered, rollingBuffer.size - buffered)
                if (read <= 0) {
                    eof = true
                } else {
                    buffered += read
                }
            }

            if (buffered == 0) break

            if (buffered <= maxSamples) {
                // Final chunk (fits entirely within maxSamples)
                val chunk = rollingBuffer.copyOf(buffered)
                buffered = 0
                onChunk(chunk)
            } else {
                // More audio follows: cut at quietest point in [maxSamples - searchSamples, maxSamples)
                val searchStart = (maxSamples - searchSamples).coerceAtLeast(1)
                val cutIndex = findQuietCutIndex(rollingBuffer, sampleRate, searchStart, maxSamples)
                val chunk = rollingBuffer.copyOf(cutIndex)
                val remaining = buffered - cutIndex
                System.arraycopy(rollingBuffer, cutIndex, rollingBuffer, 0, remaining)
                buffered = remaining
                onChunk(chunk)
            }
        }
    }
}
