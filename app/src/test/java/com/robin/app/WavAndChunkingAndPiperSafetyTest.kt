package com.robin.app

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.robin.app.audio.WavReader
import com.robin.app.audio.WhisperAudioChunker
import com.robin.app.speech.engines.VoskEngine
import com.robin.app.speech.engines.VoskSession
import com.robin.app.speech.engines.WhisperLocalEngine
import com.robin.app.tts.PiperEngine
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class WavAndChunkingAndPiperSafetyTest {

    private lateinit var context: Context
    private lateinit var tempDir: File

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        tempDir = File(context.cacheDir, "wav_chunk_piper_test_${System.nanoTime()}").apply { mkdirs() }
        File(context.cacheDir, "piper_cache").deleteRecursively()
    }

    @After
    fun tearDown() {
        tempDir.deleteRecursively()
        File(context.cacheDir, "piper_cache").deleteRecursively()
    }

    private fun writeChunk(out: ByteArrayOutputStream, id: String, payload: ByteArray) {
        out.write(id.toByteArray(Charsets.US_ASCII))
        out.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(payload.size).array())
        out.write(payload)
        if ((payload.size and 1) != 0) {
            out.write(0) // RIFF odd-length pad byte
        }
    }

    private fun buildNonStandardWav(
        sampleRate: Int,
        pcmData: ByteArray,
        bitsPerSample: Int = 16,
        audioFormat: Int = 1,
        extensible: Boolean = false
    ): File {
        val body = ByteArrayOutputStream()
        body.write("WAVE".toByteArray(Charsets.US_ASCII))

        // Odd-sized JUNK chunk before fmt (tests odd padding)
        writeChunk(body, "JUNK", byteArrayOf(0x11, 0x22, 0x33, 0x44, 0x55))
        // LIST/INFO chunk before fmt
        writeChunk(body, "LIST", "INFOINAM\u0004\u0000\u0000\u0000test".toByteArray(Charsets.US_ASCII))

        val byteRate = sampleRate * (bitsPerSample / 8)
        val blockAlign = bitsPerSample / 8
        val fmtPayload = if (extensible) {
            ByteBuffer.allocate(40).order(ByteOrder.LITTLE_ENDIAN).apply {
                putShort(0xFFFE.toShort()) // WAVE_FORMAT_EXTENSIBLE
                putShort(1) // mono
                putInt(sampleRate)
                putInt(byteRate)
                putShort(blockAlign.toShort())
                putShort(bitsPerSample.toShort())
                putShort(22) // cbSize
                putShort(bitsPerSample.toShort()) // validBitsPerSample
                putInt(4) // channel mask (front center)
                putShort(audioFormat.toShort()) // subformat code
                put(ByteArray(14))
            }.array()
        } else {
            ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN).apply {
                putShort(audioFormat.toShort())
                putShort(1) // mono
                putInt(sampleRate)
                putInt(byteRate)
                putShort(blockAlign.toShort())
                putShort(bitsPerSample.toShort())
            }.array()
        }
        writeChunk(body, "fmt ", fmtPayload)

        // Extra chunk between fmt and data
        writeChunk(body, "fact", byteArrayOf(1, 2, 3, 4))
        // Actual audio data chunk
        writeChunk(body, "data", pcmData)
        // Trailing metadata chunk after data (must NOT be fed to Vosk or WavReader)
        writeChunk(body, "LIST", "INFOICMT\u0008\u0000\u0000\u0000METADATA".toByteArray(Charsets.US_ASCII))

        val bodyBytes = body.toByteArray()
        val wavFile = File(tempDir, "non_standard_${System.nanoTime()}.wav")
        wavFile.outputStream().use { fos ->
            fos.write("RIFF".toByteArray(Charsets.US_ASCII))
            fos.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(bodyBytes.size).array())
            fos.write(bodyBytes)
        }
        return wavFile
    }

    @Test
    fun whisperAudioChunkerCutsAtSilenceInLast5sWithoutLosingOrDuplicatingSamples() {
        val sampleRate = 1_000 // fast & exact 28s = 28_000 samples, last 5s = [23_000, 28_000)
        val totalSamples = 65_000 // 65 s -> requires 3 chunks <= 28 s each
        val quietStart1 = 24_000
        val quietEnd1 = 25_000

        val original = FloatArray(totalSamples) { i ->
            if (i in quietStart1 until quietEnd1) {
                0.0f // intentional silence inside last 5s of first chunk
            } else {
                // unique deterministic non-silent marker per sample to detect any drop/dup
                val base = if ((i and 1) == 0) 0.5f else -0.5f
                base + (i % 1000) * 0.0001f
            }
        }

        val chunks = mutableListOf<FloatArray>()
        var readPos = 0
        WhisperAudioChunker.forEachChunk(
            sampleRate = sampleRate,
            maxChunkSeconds = 28,
            searchWindowSeconds = 5,
            readSamples = { buf, off, max ->
                if (readPos >= original.size) return@forEachChunk -1
                val count = max.coerceAtMost(original.size - readPos)
                System.arraycopy(original, readPos, buf, off, count)
                readPos += count
                count
            },
            isCancelled = { false },
            onChunk = { chunks.add(it) }
        )

        assertTrue("Expected at least 3 chunks for 65 s audio", chunks.size >= 3)
        chunks.forEachIndexed { idx, chunk ->
            assertTrue(
                "Chunk $idx exceeded 28 s max (${chunk.size} > ${28 * sampleRate})",
                chunk.size <= 28 * sampleRate
            )
            assertTrue("Chunk $idx must be non-empty", chunk.isNotEmpty())
        }

        // First chunk must cut inside the intentional silent gap [24_000, 25_000)
        assertTrue(
            "First chunk should cut inside silent window [$quietStart1, $quietEnd1), got ${chunks[0].size}",
            chunks[0].size in quietStart1..quietEnd1
        )

        // Concatenating all chunks must match original samples 1:1
        val reconstructed = FloatArray(chunks.sumOf { it.size })
        var dst = 0
        for (c in chunks) {
            System.arraycopy(c, 0, reconstructed, dst, c.size)
            dst += c.size
        }
        assertArrayEquals(original, reconstructed, 0f)
    }

    @Test
    fun whisperAudioChunkerRespectsExactBoundaryAndCancellation() {
        val sampleRate = 16_000
        val exact28s = FloatArray(sampleRate * 28) { 0.25f }
        val singleChunks = mutableListOf<FloatArray>()
        var pos1 = 0
        WhisperAudioChunker.forEachChunk(
            sampleRate = sampleRate,
            readSamples = { buf, off, max ->
                if (pos1 >= exact28s.size) return@forEachChunk -1
                val n = max.coerceAtMost(exact28s.size - pos1)
                System.arraycopy(exact28s, pos1, buf, off, n)
                pos1 += n
                n
            },
            onChunk = { singleChunks.add(it) }
        )
        assertEquals("Exact 28 s audio should emit 1 chunk", 1, singleChunks.size)
        assertEquals(exact28s.size, singleChunks[0].size)

        // Cancellation stops emitting further chunks
        val longAudio = FloatArray(sampleRate * 60) { 0.2f }
        var pos2 = 0
        var cancelled = false
        val emitted = mutableListOf<FloatArray>()
        WhisperAudioChunker.forEachChunk(
            sampleRate = sampleRate,
            readSamples = { buf, off, max ->
                if (pos2 >= longAudio.size) return@forEachChunk -1
                val n = max.coerceAtMost(longAudio.size - pos2)
                System.arraycopy(longAudio, pos2, buf, off, n)
                pos2 += n
                n
            },
            isCancelled = { cancelled },
            onChunk = {
                emitted.add(it)
                cancelled = true
            }
        )
        assertEquals("Should stop after first chunk once cancelled", 1, emitted.size)
    }

    @Test
    fun wavReaderAndVoskTranscribeHandleNonStandardMetadataChunksAndTrailingData() = runBlocking {
        val shorts = shortArrayOf(0, 8192, -8192, 16384, -16384, 3276, -3276, 1234)
        val pcmBytes = ByteArray(shorts.size * 2)
        ByteBuffer.wrap(pcmBytes).order(ByteOrder.LITTLE_ENDIAN).apply {
            shorts.forEach { putShort(it) }
        }

        val wavFile = buildNonStandardWav(sampleRate = 16_000, pcmData = pcmBytes)
        val header = WavReader.parseWavHeader(wavFile)
        assertEquals(16_000, header.sampleRate)
        assertEquals(1, header.numChannels)
        assertEquals(16, header.bitsPerSample)
        assertEquals(pcmBytes.size.toLong(), header.dataSizeBytes)
        assertTrue("dataOffset must be past 44 bytes because of JUNK/LIST/fact chunks", header.dataOffset > 44L)

        val (samples, rate) = WavReader.readWavSamples(wavFile)
        assertEquals(16_000, rate)
        assertEquals(shorts.size, samples.size)
        for (i in shorts.indices) {
            assertTrue(abs(samples[i] - (shorts[i] / 32768f)) < 0.0001f)
        }

        // Verify VoskEngine.transcribe sends ONLY the data chunk bytes, ignoring JUNK/LIST/fact/trailing LIST
        val receivedBytes = ByteArrayOutputStream()
        val fakeSession = object : VoskSession {
            override var isClosed = false
                private set
            override fun acceptWaveForm(data: ShortArray, length: Int): Boolean = false
            override fun acceptWaveFormBytes(data: ByteArray, length: Int): Boolean {
                receivedBytes.write(data, 0, length)
                return false
            }
            override fun getResultJson(): String = """{"text": ""}"""
            override fun getPartialResultJson(): String = """{"partial": ""}"""
            override fun getFinalResultJson(): String = """{"text": "audio limpio"}"""
            override fun close() { isClosed = true }
        }

        val vosk = VoskEngine(context = context, sessionFactory = { fakeSession })
        try {
            val result = vosk.transcribe(wavFile, "es")
            assertTrue(result.isSuccess)
            assertEquals("audio limpio", result.getOrNull())
            assertArrayEquals(pcmBytes, receivedBytes.toByteArray())
            assertTrue(fakeSession.isClosed)
        } finally {
            vosk.release()
        }
    }

    @Test
    fun wavReaderSupportsFloat32AndExtensiblePcmWav() {
        val floats = floatArrayOf(0f, 0.5f, -0.5f, 1.0f)
        val floatBytes = ByteArray(floats.size * 4)
        ByteBuffer.wrap(floatBytes).order(ByteOrder.LITTLE_ENDIAN).apply {
            floats.forEach { putFloat(it) }
        }
        val floatWav = buildNonStandardWav(
            sampleRate = 22_050,
            pcmData = floatBytes,
            bitsPerSample = 32,
            audioFormat = 3
        )
        val (decodedFloat, floatRate) = WavReader.readWavSamples(floatWav)
        assertEquals(22_050, floatRate)
        assertArrayEquals(floats, decodedFloat, 0.0001f)

        val pcmBytes = ByteArray(4)
        ByteBuffer.wrap(pcmBytes).order(ByteOrder.LITTLE_ENDIAN).putShort(16384).putShort(-16384)
        val extWav = buildNonStandardWav(
            sampleRate = 16_000,
            pcmData = pcmBytes,
            bitsPerSample = 16,
            audioFormat = 1,
            extensible = true
        )
        val (decodedExt, extRate) = WavReader.readWavSamples(extWav)
        assertEquals(16_000, extRate)
        assertEquals(2, decodedExt.size)
        assertTrue(abs(decodedExt[0] - 0.5f) < 0.001f)
        assertTrue(abs(decodedExt[1] + 0.5f) < 0.001f)
    }

    @Test
    fun piperZeroSamplesOrInvalidSampleRateFailsWithoutCacheOrPlayback() = runBlocking {
        val engine = PiperEngine(context)
        val cacheDir = File(context.cacheDir, "piper_cache")
        var playerCalled = false
        engine.audioPlayerOverride = { _, _ -> playerCalled = true }

        try {
            // Case 1: 0 samples
            engine.synthesizerOverride = { _, _, _ ->
                PiperEngine.SynthesisResult(
                    samples = FloatArray(0),
                    sampleRate = 22_050,
                    saveTo = { f -> f.writeBytes(ByteArray(44)); true }
                )
            }
            val speakZero = engine.speak("Hola mundo", "es", 1.0f)
            val genZero = engine.generateWav("Hola mundo", "es", 1.0f)
            assertTrue("speak() must fail on 0 samples", speakZero.isFailure)
            assertTrue("generateWav() must fail on 0 samples", genZero.isFailure)
            assertFalse("Player must never be called on 0 samples", playerCalled)
            assertNull(engine.lastGeneratedAudioFile.value)
            assertTrue(
                "No .wav or .part file may remain in piper_cache",
                cacheDir.listFiles().orEmpty().isEmpty()
            )

            // Case 2: sampleRate <= 0
            engine.synthesizerOverride = { _, _, _ ->
                PiperEngine.SynthesisResult(
                    samples = FloatArray(100) { 0.1f },
                    sampleRate = 0,
                    saveTo = { f -> f.writeBytes(ByteArray(44)); true }
                )
            }
            val speakBadRate = engine.speak("Hola mundo dos", "es", 1.0f)
            val genBadRate = engine.generateWav("Hola mundo dos", "es", 1.0f)
            assertTrue("speak() must fail on sampleRate <= 0", speakBadRate.isFailure)
            assertTrue("generateWav() must fail on sampleRate <= 0", genBadRate.isFailure)
            assertFalse("Player must never be called on sampleRate <= 0", playerCalled)
            assertNull(engine.lastGeneratedAudioFile.value)
            assertTrue(
                "No .wav or .part file may remain in piper_cache",
                cacheDir.listFiles().orEmpty().isEmpty()
            )
        } finally {
            engine.release()
        }
    }

    @Test
    fun whisperAndPiperValidateModelFilesCatchMissingAndEmptyFiles() {
        val whisperDir = File(tempDir, "whisper_model").apply { mkdirs() }
        val encoder = File(whisperDir, "tiny-encoder.int8.onnx").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val decoder = File(whisperDir, "tiny-decoder.int8.onnx").apply { writeBytes(byteArrayOf()) } // empty
        val tokens = File(whisperDir, "tiny-tokens.txt").apply { writeText("a 0\n") }

        val emptyDecoderError = runCatching { WhisperLocalEngine.validateModelFiles(whisperDir) }.exceptionOrNull()
        assertTrue(emptyDecoderError is IllegalStateException)
        assertTrue(emptyDecoderError!!.message!!.contains("vacío"))

        decoder.writeBytes(byteArrayOf(4, 5, 6))
        WhisperLocalEngine.validateModelFiles(whisperDir) // succeeds
        tokens.delete()
        val missingTokensError = runCatching { WhisperLocalEngine.validateModelFiles(whisperDir) }.exceptionOrNull()
        assertTrue(missingTokensError is IllegalStateException)
        encoder.delete()

        val piperDir = File(tempDir, "piper_model").apply { mkdirs() }
        File(piperDir, "es.onnx").writeBytes(byteArrayOf(1))
        File(piperDir, "tokens.txt").writeText("a 0\n")
        val espeakDir = File(piperDir, "espeak-ng-data").apply { mkdirs() }
        val emptyEspeakError = runCatching { PiperEngine.validateModelFiles(piperDir) }.exceptionOrNull()
        assertTrue(emptyEspeakError is IllegalStateException)

        File(espeakDir, "phontab").writeBytes(byteArrayOf(1, 2))
        PiperEngine.validateModelFiles(piperDir) // succeeds
    }
}
