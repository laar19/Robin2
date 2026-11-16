package com.robin.app

import com.robin.app.api.WhisperApiClient
import com.robin.app.api.WhisperApiException
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.File

class WhisperApiClientTest {

    private lateinit var mockWebServer: MockWebServer
    private lateinit var tempAudioFile: File

    @Before
    fun setup() {
        mockWebServer = MockWebServer()
        mockWebServer.start()
        tempAudioFile = File.createTempFile("test_audio", ".wav").apply {
            writeBytes(ByteArray(100))
        }
    }

    @After
    fun teardown() {
        mockWebServer.shutdown()
        if (tempAudioFile.exists()) tempAudioFile.delete()
    }

    @Test
    fun testWhisperSuccessResponseParsing() = runBlocking {
        val jsonBody = """{"text": "Hola Robin mundo de transcripción"}"""
        mockWebServer.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(jsonBody)
                .setHeader("Content-Type", "application/json")
        )

        val serverUrl = mockWebServer.url("/v1/audio/transcriptions").toString()
        val result = WhisperApiClient.transcribeAudio(
            file = tempAudioFile,
            apiKey = "sk-mock-valid-key-12345",
            endpointUrl = serverUrl,
            model = "whisper-1",
            language = "es"
        ).getOrThrow()

        assertEquals("Hola Robin mundo de transcripción", result)

        val recordedRequest = mockWebServer.takeRequest()
        assertEquals("Bearer sk-mock-valid-key-12345", recordedRequest.getHeader("Authorization"))
        assertTrue(recordedRequest.getHeader("Content-Type")?.contains("multipart/form-data") == true)
    }

    @Test
    fun testWhisperUnauthorized401() = runBlocking {
        mockWebServer.enqueue(
            MockResponse()
                .setResponseCode(401)
                .setBody("""{"error": {"message": "Incorrect API key provided"}}""")
        )

        val serverUrl = mockWebServer.url("/v1/audio/transcriptions").toString()
        val result = WhisperApiClient.transcribeAudio(
            file = tempAudioFile,
            apiKey = "sk-bad-key",
            endpointUrl = serverUrl,
            model = "whisper-1",
            language = "es"
        )

        assertTrue("Result should be failure", result.isFailure)
        val ex = result.exceptionOrNull()
        assertTrue("Exception must be WhisperApiException.InvalidKey but was $ex", ex is WhisperApiException.InvalidKey)
        assertEquals(401, (ex as WhisperApiException.InvalidKey).httpCode)
        assertEquals(WhisperApiException.ErrorType.INVALID_KEY, ex.errorType)
    }

    @Test
    fun testWhisperRateLimit429() = runBlocking {
        mockWebServer.enqueue(
            MockResponse()
                .setResponseCode(429)
                .setBody("""{"error": {"message": "You exceeded your current quota"}}""")
        )

        val serverUrl = mockWebServer.url("/v1/audio/transcriptions").toString()
        val result = WhisperApiClient.transcribeAudio(
            file = tempAudioFile,
            apiKey = "sk-valid-key",
            endpointUrl = serverUrl,
            model = "whisper-1",
            language = "es"
        )

        assertTrue("Result should be failure", result.isFailure)
        val ex = result.exceptionOrNull()
        assertTrue("Exception must be WhisperApiException.RateLimit but was $ex", ex is WhisperApiException.RateLimit)
        assertEquals(429, (ex as WhisperApiException.RateLimit).httpCode)
        assertEquals(WhisperApiException.ErrorType.RATE_LIMIT, ex.errorType)
    }

    @Test
    fun testWhisperInvalidJson() = runBlocking {
        mockWebServer.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("<html><body>Not JSON</body></html>")
                .setHeader("Content-Type", "text/html")
        )

        val serverUrl = mockWebServer.url("/v1/audio/transcriptions").toString()
        val result = WhisperApiClient.transcribeAudio(
            file = tempAudioFile,
            apiKey = "sk-valid-key",
            endpointUrl = serverUrl,
            model = "whisper-1",
            language = "es"
        )

        assertTrue("Result should be failure for malformed JSON", result.isFailure)
        val ex = result.exceptionOrNull()
        assertTrue("Exception must be WhisperApiException.Unknown but was $ex", ex is WhisperApiException.Unknown)
        assertEquals(WhisperApiException.ErrorType.UNKNOWN, (ex as WhisperApiException.Unknown).errorType)
    }
}
