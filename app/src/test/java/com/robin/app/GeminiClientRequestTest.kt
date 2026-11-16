package com.robin.app

import com.robin.app.api.GeminiClient
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class GeminiClientRequestTest {

    @Test
    fun testBuildRequestHasKeyInHeaderAndNotUrl() {
        val apiKey = "AIzaSyTestApiKeySecret123"
        val url = "https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:generateContent"
        val prompt = "Transcribe este audio con exactitud"

        val request = GeminiClient.buildRequest(url, apiKey, prompt)

        // 1. Verify URL has NO apiKey query parameter
        assertFalse("API key must NOT appear in request URL", request.url.toString().contains(apiKey))
        assertFalse("URL must not contain key query parameter", request.url.queryParameterNames.contains("key"))
        assertEquals(url, request.url.toString())

        // 2. Verify x-goog-api-key header contains the apiKey
        assertEquals(apiKey, request.header("x-goog-api-key"))

        // 3. Verify POST method and JSON body
        assertEquals("POST", request.method)
        val body = request.body
        assertNotNull("Request body must not be null", body)

        val buffer = Buffer()
        body?.writeTo(buffer)
        val bodyString = buffer.readUtf8()

        assertTrue("Body must contain contents JSON structure", bodyString.contains("contents"))
        assertTrue("Body must contain prompt text", bodyString.contains("Transcribe este audio con exactitud"))
    }
}
