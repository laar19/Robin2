package com.robin.app

import com.robin.app.audio.AudioDecoder
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AudioDecoderTest {

    @Test
    fun testWavHeaderGeneration() {
        val audioBytes = 32000L // 1 second of 16kHz 16-bit mono
        val sampleRate = 16000
        val channels = 1

        val header = AudioDecoder.buildWavHeader(audioBytes, sampleRate, channels)
        assertEquals(44, header.size)

        val buf = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        val riffTag = ByteArray(4)
        buf.get(riffTag)
        assertEquals("RIFF", String(riffTag))

        val totalLen = buf.getInt()
        assertEquals((audioBytes + 36).toInt(), totalLen)

        val waveTag = ByteArray(4)
        buf.get(waveTag)
        assertEquals("WAVE", String(waveTag))

        val fmtTag = ByteArray(4)
        buf.get(fmtTag)
        assertEquals("fmt ", String(fmtTag))

        val subchunk1Size = buf.getInt()
        assertEquals(16, subchunk1Size)

        val audioFormat = buf.getShort()
        assertEquals(1.toShort(), audioFormat) // PCM

        val numChannels = buf.getShort()
        assertEquals(1.toShort(), numChannels)

        val readSampleRate = buf.getInt()
        assertEquals(sampleRate, readSampleRate)

        val byteRate = buf.getInt()
        assertEquals(32000, byteRate)

        val blockAlign = buf.getShort()
        assertEquals(2.toShort(), blockAlign)

        val bitsPerSample = buf.getShort()
        assertEquals(16.toShort(), bitsPerSample)

        val dataTag = ByteArray(4)
        buf.get(dataTag)
        assertEquals("data", String(dataTag))

        val dataLen = buf.getInt()
        assertEquals(audioBytes.toInt(), dataLen)
    }

    @Test
    fun testSplitWavShortFileNotSplit() {
        runBlocking {
            val tempDir = File.createTempFile("test_split", "").apply { delete(); mkdirs() }
            val shortWav = File(tempDir, "short.wav")

            // 5 seconds of 16kHz mono = 16000 * 2 * 5 = 160,000 bytes
            val pcmSize = 160000L
            val header = AudioDecoder.buildWavHeader(pcmSize, 16000, 1)
            FileOutputStream(shortWav).use { fos ->
                fos.write(header)
                fos.write(ByteArray(pcmSize.toInt()))
            }

            val segments = AudioDecoder.splitWavIfNecessary(shortWav, targetDurationSecs = 300)
            assertEquals("Audios under 10 minutes should not be split", 1, segments.size)
            assertEquals(shortWav.absolutePath, segments[0].absolutePath)

            tempDir.deleteRecursively()
        }
    }

    @Test
    fun testSplitWavLongFile() {
        runBlocking {
            val tempDir = File.createTempFile("test_long_split", "").apply { delete(); mkdirs() }
            val longWav = File(tempDir, "long.wav")

            // 12 minutes (720 seconds) of 16kHz mono = 720 * 32000 = 23,040,000 bytes
            // For testing split logic, let's write 700 seconds of PCM
            val durationSecs = 700
            val pcmSize = durationSecs * 32000L
            val header = AudioDecoder.buildWavHeader(pcmSize, 16000, 1)

            FileOutputStream(longWav).use { fos ->
                fos.write(header)
                // Write in chunks to avoid high RAM in test
                val chunk = ByteArray(32000)
                for (i in 0 until durationSecs) {
                    fos.write(chunk)
                }
            }

            // Split with 300s segments and 3s overlap
            val segments = AudioDecoder.splitWavIfNecessary(longWav, targetDurationSecs = 300, overlapSecs = 3)
            assertTrue("Long audio (>10 min) must be split into multiple segments", segments.size >= 2)

            segments.forEach { seg ->
                assertTrue(seg.exists())
                assertTrue("Segment file must be valid WAV with header", seg.length() > 44L)
            }

            tempDir.deleteRecursively()
        }
    }
}
