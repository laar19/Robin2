package com.robin.app

import com.robin.app.api.GeminiApiException
import com.robin.app.api.GeminiClient
import com.robin.app.audio.AudioRecorder
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import okio.ByteString
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.RandomAccessFile

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class GeminiClientRequestTest {

    private lateinit var mockWebServer: MockWebServer
    private lateinit var tempFiles: MutableList<File>

    @Before
    fun setUp() {
        mockWebServer = MockWebServer()
        mockWebServer.start()
        tempFiles = mutableListOf()
    }

    @After
    fun tearDown() {
        mockWebServer.shutdown()
        tempFiles.forEach { if (it.exists()) it.delete() }
    }

    private fun createTempWavFile(pcmPayload: ByteArray = byteArrayOf(0x01, 0x02, 0x7F, 0x10, 0x20, 0x30)): File {
        val file = File.createTempFile("robin_gemini_test_", ".wav")
        tempFiles.add(file)
        val header = AudioRecorder.buildWavHeader(audioLength = pcmPayload.size.toLong())
        file.outputStream().use { out ->
            out.write(header)
            out.write(pcmPayload)
        }
        return file
    }

    @Test
    fun testBuildRequestHasKeyInHeaderAndNotUrl() {
        val apiKey = "AIzaSyTestApiKeySecret123"
        val url = "https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:generateContent"
        val prompt = "Transcribe este audio con exactitud"

        val request = GeminiClient.buildRequest(url, apiKey, prompt)

        assertFalse("API key must NOT appear in request URL", request.url.toString().contains(apiKey))
        assertFalse("URL must not contain key query parameter", request.url.queryParameterNames.contains("key"))
        assertEquals(url, request.url.toString())
        assertEquals(apiKey, request.header("x-goog-api-key"))
        assertEquals("POST", request.method)

        val body = request.body
        assertNotNull("Request body must not be null", body)
        val buffer = Buffer()
        body?.writeTo(buffer)
        val bodyString = buffer.readUtf8()

        assertTrue("Body must contain contents JSON structure", bodyString.contains("contents"))
        assertTrue("Body must contain prompt text", bodyString.contains("Transcribe este audio con exactitud"))
    }

    @Test
    fun testTranscribeAudio200SendsExactWavBase64AndKeyInHeaderOnly() = runTest {
        val testWav = createTempWavFile(ByteArray(320) { (it % 127).toByte() })
        val expectedBase64 = ByteString.of(*testWav.readBytes()).base64()
        assertFalse("Base64 must not contain LF", expectedBase64.contains("\n"))
        assertFalse("Base64 must not contain CR", expectedBase64.contains("\r"))

        val apiKey = "AIzaSyRealAudioTestKey987"
        val modelName = "gemini-2.5-flash"

        mockWebServer.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(
                    """
                    {
                      "candidates": [
                        {
                          "content": {
                            "parts": [
                              { "text": "Hola mundo desde audio real" }
                            ]
                          }
                        }
                      ]
                    }
                    """.trimIndent()
                )
        )

        val result = GeminiClient.transcribeAudio(
            wav = testWav,
            language = "es",
            apiKey = apiKey,
            model = modelName,
            baseUrl = mockWebServer.url("/").toString()
        )

        assertTrue("Expected success on HTTP 200", result.isSuccess)
        assertEquals("Hola mundo desde audio real", result.getOrNull())

        val recorded = mockWebServer.takeRequest()
        assertEquals("POST", recorded.method)
        assertEquals(apiKey, recorded.getHeader("x-goog-api-key"))
        assertEquals("/v1beta/models/$modelName:generateContent", recorded.path)
        assertFalse("API key must NOT appear in request path/URL", recorded.path.orEmpty().contains(apiKey))
        assertFalse("Query parameter 'key' must NOT be present", recorded.requestUrl?.queryParameterNames?.contains("key") == true)

        val bodyJson = JSONObject(recorded.body.readUtf8())
        val contents = bodyJson.getJSONArray("contents")
        assertEquals(1, contents.length())
        val parts = contents.getJSONObject(0).getJSONArray("parts")
        assertEquals(2, parts.length())

        val inlineDataPart = parts.getJSONObject(0).getJSONObject("inline_data")
        assertEquals("audio/wav", inlineDataPart.getString("mime_type"))
        assertEquals("Base64 in inline_data must match exact WAV bytes", expectedBase64, inlineDataPart.getString("data"))
        assertFalse("Serialized base64 must not contain newlines", inlineDataPart.getString("data").contains("\n"))

        val textPart = parts.getJSONObject(1).getString("text")
        assertTrue("Instruction must request literal transcription", textPart.contains("Transcribe literalmente este audio en español"))
        assertTrue("Instruction must mention empty response if no voice", textPart.contains("Si no hay voz, devuelve una respuesta vacía."))
    }

    @Test
    fun testTranscribeAudio401ReturnsInvalidKeyError() = runTest {
        val testWav = createTempWavFile()
        mockWebServer.enqueue(
            MockResponse()
                .setResponseCode(401)
                .setBody("""{"error":{"code":401,"message":"API key not valid"}}""")
        )

        val result = GeminiClient.transcribeAudio(
            wav = testWav,
            language = "es",
            apiKey = "AIzaInvalidKey",
            model = "gemini-2.5-flash",
            baseUrl = mockWebServer.url("/").toString()
        )

        assertTrue("Expected failure on HTTP 401", result.isFailure)
        val exception = result.exceptionOrNull()
        assertTrue("Expected GeminiApiException.InvalidKey", exception is GeminiApiException.InvalidKey)
        val apiEx = exception as GeminiApiException.InvalidKey
        assertEquals(401, apiEx.httpCode)
        assertTrue(apiEx.messageEs.isNotBlank())
        assertTrue(apiEx.messageEn.isNotBlank())
    }

    @Test
    fun testTranscribeAudio429ReturnsRateLimitError() = runTest {
        val testWav = createTempWavFile()
        mockWebServer.enqueue(
            MockResponse()
                .setResponseCode(429)
                .setBody("""{"error":{"code":429,"message":"Resource exhausted"}}""")
        )

        val result = GeminiClient.transcribeAudio(
            wav = testWav,
            language = "en",
            apiKey = "AIzaValidKey",
            model = "gemini-2.5-flash",
            baseUrl = mockWebServer.url("/").toString()
        )

        assertTrue("Expected failure on HTTP 429", result.isFailure)
        val exception = result.exceptionOrNull()
        assertTrue("Expected GeminiApiException.RateLimit", exception is GeminiApiException.RateLimit)
        val apiEx = exception as GeminiApiException.RateLimit
        assertEquals(429, apiEx.httpCode)
        assertTrue(apiEx.messageEs.contains("429"))
        assertTrue(apiEx.messageEn.contains("429"))
    }

    @Test
    fun testTranscribeAudio404ReturnsModelNotFoundError() = runTest {
        val testWav = createTempWavFile()
        mockWebServer.enqueue(
            MockResponse()
                .setResponseCode(404)
                .setBody("""{"error":{"code":404,"message":"Model not found"}}""")
        )

        val result = GeminiClient.transcribeAudio(
            wav = testWav,
            language = "es",
            apiKey = "AIzaValidKey",
            model = "gemini-nonexistent-model",
            baseUrl = mockWebServer.url("/").toString()
        )

        assertTrue("Expected failure on HTTP 404", result.isFailure)
        val exception = result.exceptionOrNull()
        assertTrue("Expected GeminiApiException.ModelNotFound", exception is GeminiApiException.ModelNotFound)
        val recorded = mockWebServer.takeRequest()
        assertEquals("/v1beta/models/gemini-nonexistent-model:generateContent", recorded.path)
    }

    @Test
    fun testTranscribeAudioEmptyResponseReturnsEmptyResponseError() = runTest {
        val testWav = createTempWavFile()
        mockWebServer.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """
                    {
                      "candidates": [
                        {
                          "content": {
                            "parts": [
                              { "text": "   " }
                            ]
                          }
                        }
                      ]
                    }
                    """.trimIndent()
                )
        )

        val result = GeminiClient.transcribeAudio(
            wav = testWav,
            language = "es",
            apiKey = "AIzaValidKey",
            model = "gemini-2.5-flash",
            baseUrl = mockWebServer.url("/").toString()
        )

        assertTrue("Expected failure on blank transcript response", result.isFailure)
        val exception = result.exceptionOrNull()
        assertTrue("Expected GeminiApiException.EmptyResponse", exception is GeminiApiException.EmptyResponse)
    }

    @Test
    fun testTranscribeAudioFileTooLargeRejectedBeforeSending() = runTest {
        val oversizedFile = File.createTempFile("robin_gemini_oversized_", ".wav")
        tempFiles.add(oversizedFile)
        // Create sparse file strictly larger than 14 MB (14 MB + 1 byte)
        RandomAccessFile(oversizedFile, "rw").use { raf ->
            raf.setLength(GeminiClient.MAX_AUDIO_BYTES + 1L)
        }

        val result = GeminiClient.transcribeAudio(
            wav = oversizedFile,
            language = "es",
            apiKey = "AIzaValidKey",
            model = "gemini-2.5-flash",
            baseUrl = mockWebServer.url("/").toString()
        )

        assertTrue("Expected failure for WAV > 14 MB", result.isFailure)
        val exception = result.exceptionOrNull()
        assertTrue("Expected GeminiApiException.FileTooLarge", exception is GeminiApiException.FileTooLarge)
        assertEquals("Oversized file must be rejected BEFORE any HTTP request", 0, mockWebServer.requestCount)
    }
}
