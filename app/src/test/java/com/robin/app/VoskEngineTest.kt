package com.robin.app

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.robin.app.speech.ModelDownloadManager
import com.robin.app.speech.engines.VoskEngine
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class VoskEngineTest {

    @Test
    fun testParseVoskTextStandardJson() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val engine = VoskEngine(context)

        val json = """{"text": "hola mundo desde vosk"}"""
        val parsed = engine.parseVoskText(json)
        assertEquals("hola mundo desde vosk", parsed)
    }

    @Test
    fun testParseVoskTextWithExtraFields() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val engine = VoskEngine(context)

        val json = """{"result": [{"conf": 1.0, "end": 1.2, "start": 0.0, "word": "hola"}], "text": "hola"}"""
        val parsed = engine.parseVoskText(json)
        assertEquals("hola", parsed)
    }

    @Test
    fun testParseVoskPartialResult() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val engine = VoskEngine(context)

        val json = """{"partial": "reconociendo en vivo"}"""
        val parsed = engine.parseVoskPartial(json)
        assertEquals("reconociendo en vivo", parsed)
    }

    @Test
    fun testParseVoskEmptyOrNull() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val engine = VoskEngine(context)

        assertEquals("", engine.parseVoskText(null))
        assertEquals("", engine.parseVoskText(""))
        assertEquals("", engine.parseVoskPartial(null))
        assertEquals("", engine.parseVoskPartial(""))
    }

    @Test
    fun testResolveModelIdLanguageMapping() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val engine = VoskEngine(context)

        assertEquals("vosk_es", engine.resolveModelId("es"))
        assertEquals("vosk_es", engine.resolveModelId("ES"))
        assertEquals("vosk_en", engine.resolveModelId("en"))
        assertEquals("vosk_en", engine.resolveModelId("EN"))
        // Fallback for unsupported is currently Spanish
        assertEquals("vosk_es", engine.resolveModelId("pt"))
    }

    @Test
    fun testResolveVoskModelDirWithInstalledMarker() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val engine = VoskEngine(context)
        val modelId = "test_vosk_dir"

        val baseDir = File(context.filesDir, "speech_models/$modelId")
        baseDir.mkdirs()

        try {
            // Create subfolder representing unzipped model
            val extractedDir = File(baseDir, "vosk-model-small-es-0.42")
            extractedDir.mkdirs()
            File(extractedDir, "am").mkdirs()
            File(extractedDir, "conf").mkdirs()

            // Write installed.json
            val marker = File(baseDir, "installed.json")
            val json = JSONObject().apply {
                put("modelId", modelId)
                put("extractedDir", "vosk-model-small-es-0.42")
            }
            marker.writeText(json.toString())

            val resolved = engine.resolveVoskModelDir(context, modelId)
            assertNotNull(resolved)
            assertEquals(extractedDir.absolutePath, resolved?.absolutePath)
        } finally {
            baseDir.deleteRecursively()
        }
    }

    @Test
    fun testSttEngineContract() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val engine = VoskEngine(context)

        assertEquals("vosk", engine.id)
        assertEquals("Vosk (Offline)", engine.displayName)
        assertTrue("Vosk should support streaming", engine.supportsStreaming())
    }

    @Test
    fun testIsAvailableReflectsInstalledModel() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val engine = VoskEngine(context)

        // Model not installed yet
        val isAvail = engine.isAvailable("es")
        val isModelDownloaded = ModelDownloadManager.isModelDownloaded(context, "vosk_es")
        assertEquals(isModelDownloaded, isAvail)
    }

    @Test
    fun testOnPcmBufferBeforeModelReadyQueuesAndDrainsSafelyEvenIfCallerReusesArray() = kotlinx.coroutines.test.runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val loadGate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val acceptedChunks = mutableListOf<ShortArray>()
        var acceptedAfterClose = false
        var finalCalledWith = ""

        val fakeSession = object : com.robin.app.speech.engines.VoskSession {
            override var isClosed: Boolean = false
                private set

            override fun acceptWaveForm(data: ShortArray, length: Int): Boolean {
                if (isClosed) {
                    acceptedAfterClose = true
                    return false
                }
                acceptedChunks.add(data.copyOf(length))
                return false
            }

            override fun acceptWaveFormBytes(data: ByteArray, length: Int): Boolean = false
            override fun getResultJson(): String = """{"text": ""}"""
            override fun getPartialResultJson(): String = """{"partial": "hola"}"""
            override fun getFinalResultJson(): String = """{"text": "hola mundo vosk"}"""
            override fun close() {
                isClosed = true
            }
        }

        val dispatcher = kotlinx.coroutines.test.StandardTestDispatcher(testScheduler)
        val engine = VoskEngine(
            context = context,
            ioDispatcher = dispatcher,
            sessionFactory = {
                loadGate.await()
                fakeSession
            }
        )

        var partialReceived = ""
        engine.startStreaming(
            context = context,
            lang = "es",
            onPartialResult = { partialReceived = it },
            onFinalResult = { finalCalledWith = it },
            onError = {}
        )

        // Feed audio BEFORE model finishes loading, reusing the same caller ShortArray
        val sharedCallerBuffer = ShortArray(4) { (it + 10).toShort() }
        engine.onPcmBuffer(sharedCallerBuffer, 4)
        // Overwrite caller buffer immediately (like AudioRecorder does on next loop iteration)
        sharedCallerBuffer.fill(999)

        // Now allow model load to finish
        loadGate.complete(Unit)
        testScheduler.advanceUntilIdle()

        assertEquals("Buffered early PCM chunk must be drained once recognizer is ready", 1, acceptedChunks.size)
        assertEquals("Buffered chunk must be copied so caller mutation does not corrupt it", listOf<Short>(10, 11, 12, 13), acceptedChunks.first().toList())
        assertEquals("hola", partialReceived)

        // Stop streaming and verify recognizer closes cleanly and ignores subsequent onPcmBuffer
        engine.stopStreaming()
        assertEquals("hola mundo vosk", finalCalledWith)
        assertTrue(fakeSession.isClosed)

        engine.onPcmBuffer(shortArrayOf(1, 2, 3), 3)
        assertFalse("onPcmBuffer MUST NOT touch a closed Recognizer", acceptedAfterClose)
    }

    @Test
    fun testStopStreamingWhileModelStillLoadingDrainsBufferedAudioAndClosesCleanly() = kotlinx.coroutines.test.runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val loadGate = kotlinx.coroutines.CompletableDeferred<Unit>()
        var acceptedCount = 0
        var finalText = ""

        val fakeSession = object : com.robin.app.speech.engines.VoskSession {
            override var isClosed: Boolean = false
                private set

            override fun acceptWaveForm(data: ShortArray, length: Int): Boolean {
                acceptedCount++
                return false
            }

            override fun acceptWaveFormBytes(data: ByteArray, length: Int): Boolean = false
            override fun getResultJson(): String = """{"text": ""}"""
            override fun getPartialResultJson(): String = """{"partial": ""}"""
            override fun getFinalResultJson(): String = """{"text": "audio temprano"}"""
            override fun close() {
                isClosed = true
            }
        }

        val dispatcher = kotlinx.coroutines.test.StandardTestDispatcher(testScheduler)
        val engine = VoskEngine(
            context = context,
            ioDispatcher = dispatcher,
            sessionFactory = {
                loadGate.await()
                fakeSession
            }
        )

        engine.startStreaming(
            context = context,
            lang = "es",
            onPartialResult = {},
            onFinalResult = { finalText = it },
            onError = {}
        )

        engine.onPcmBuffer(shortArrayOf(5, 6, 7), 3)
        // User stops BEFORE model finished loading
        engine.stopStreaming()

        // Finish loading model
        loadGate.complete(Unit)
        testScheduler.advanceUntilIdle()

        assertEquals(1, acceptedCount)
        assertEquals("audio temprano", finalText)
        assertTrue(fakeSession.isClosed)
    }
}
