package com.robin.app

import com.robin.app.audio.AudioRecorder
import org.junit.Assert.assertEquals
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class AudioRecorderWavHeaderTest {

    @Test
    fun testWavHeaderSizeAndFields() {
        val sampleRate = 16000
        val channels = 1
        val bitsPerSample = 16
        val numSamples = 16000 // 1 second of audio
        val audioBytes = (numSamples * channels * (bitsPerSample / 8)).toLong() // 32000 bytes

        val header = AudioRecorder.buildWavHeader(
            audioLength = audioBytes,
            sampleRate = sampleRate,
            channels = channels,
            bitsPerSample = bitsPerSample
        )

        assertEquals("Header must be exactly 44 bytes", 44, header.size)

        // RIFF magic
        assertEquals('R'.code.toByte(), header[0])
        assertEquals('I'.code.toByte(), header[1])
        assertEquals('F'.code.toByte(), header[2])
        assertEquals('F'.code.toByte(), header[3])

        val buffer = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)

        // ChunkSize at offset 4: audioLength + 36
        val chunkSize = buffer.getInt(4)
        assertEquals(audioBytes.toInt() + 36, chunkSize)

        // WAVE magic at offset 8
        assertEquals('W'.code.toByte(), header[8])
        assertEquals('A'.code.toByte(), header[9])
        assertEquals('V'.code.toByte(), header[10])
        assertEquals('E'.code.toByte(), header[11])

        // "fmt " at offset 12
        assertEquals('f'.code.toByte(), header[12])
        assertEquals('m'.code.toByte(), header[13])
        assertEquals('t'.code.toByte(), header[14])
        assertEquals(' '.code.toByte(), header[15])

        // Subchunk1Size at offset 16 (16 for PCM)
        assertEquals(16, buffer.getInt(16))

        // AudioFormat at offset 20 (1 for PCM)
        assertEquals(1.toShort(), buffer.getShort(20))

        // Channels at offset 22
        assertEquals(channels.toShort(), buffer.getShort(22))

        // SampleRate at offset 24
        assertEquals(sampleRate, buffer.getInt(24))

        // ByteRate at offset 28 (sampleRate * channels * bitsPerSample / 8)
        val expectedByteRate = sampleRate * channels * (bitsPerSample / 8)
        assertEquals(expectedByteRate, buffer.getInt(28))

        // BlockAlign at offset 32 (channels * bitsPerSample / 8)
        val expectedBlockAlign = (channels * (bitsPerSample / 8)).toShort()
        assertEquals(expectedBlockAlign, buffer.getShort(32))

        // BitsPerSample at offset 34
        assertEquals(bitsPerSample.toShort(), buffer.getShort(34))

        // "data" marker at offset 36
        assertEquals('d'.code.toByte(), header[36])
        assertEquals('a'.code.toByte(), header[37])
        assertEquals('t'.code.toByte(), header[38])
        assertEquals('a'.code.toByte(), header[39])

        // Subchunk2Size at offset 40 (audioLength)
        assertEquals(audioBytes.toInt(), buffer.getInt(40))
    }

    @Test
    fun testWavHeaderZeroSamples() {
        val header = AudioRecorder.buildWavHeader(audioLength = 0L)
        assertEquals(44, header.size)
        val buffer = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(36, buffer.getInt(4))
        assertEquals(0, buffer.getInt(40))
    }
}
