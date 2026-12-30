package com.robin.app

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.robin.app.api.GeminiApiException
import com.robin.app.api.WhisperApiException
import com.robin.app.audio.AudioCaptureController
import com.robin.app.audio.RecordingsCleanup
import com.robin.app.data.SecureStorage
import com.robin.app.data.TranscriptionDao
import com.robin.app.data.TranscriptionItem
import com.robin.app.data.TranscriptionRepository
import com.robin.app.speech.SttStatus
import com.robin.app.speech.engines.GeminiSttEngine
import com.robin.app.speech.engines.WhisperApiEngine
import com.robin.app.viewmodel.SttViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkCapabilities
import java.io.File
import java.util.concurrent.TimeUnit
import javax.crypto.KeyGenerator

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class WhisperEngineSettingsTest {

    @get:Rule
    val testTimeout = MainThreadTimeoutRule(60, TimeUnit.SECONDS)

    private lateinit var app: RobinApplication
    private lateinit var testDataStore: TestSettingsDataStore
    private lateinit var container: AppContainer
    private lateinit var server1: MockWebServer
    private lateinit var server2: MockWebServer
    private lateinit var tempWav: File

    @Before
    fun setup() {
        app = ApplicationProvider.getApplicationContext<Application>() as RobinApplication
        val keyGen = KeyGenerator.getInstance("AES").apply { init(256) }
        val secretKey = keyGen.generateKey()
        testDataStore = TestSettingsDataStore()
        container = AppContainer(
            app,
            secureStorageOverride = SecureStorage(app) { secretKey },
            settingsRepositoryOverride = testDataStore.repository
        )

        server1 = MockWebServer().apply { start() }
        server2 = MockWebServer().apply { start() }
        val recDir = RecordingsCleanup.recordingsDir(app.cacheDir).apply { mkdirs() }
        tempWav = File(recDir, "engine_test_${System.currentTimeMillis()}.wav").apply {
            writeBytes(ByteArray(128))
        }
        setNetworkOnline(true)
    }

    @After
    fun teardown() {
        server1.shutdown()
        server2.shutdown()
        if (tempWav.exists()) tempWav.delete()
        RecordingsCleanup.recordingsDir(app.cacheDir).deleteRecursively()
        Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        testDataStore.close()
    }

    private fun setNetworkOnline(online: Boolean) {
        val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val shadowCm = Shadows.shadowOf(cm)
        val network = cm.activeNetwork ?: ShadowNetwork.newInstance(100).also {
            shadowCm.addNetwork(it, null)
        }
        val caps = ShadowNetworkCapabilities.newInstance()
        if (online) {
            Shadows.shadowOf(caps).addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        }
        shadowCm.setNetworkCapabilities(network, caps)
    }

    private suspend fun waitUntil(timeoutMs: Long = 5000L, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            if (condition()) return
            delay(25L)
        }
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun testAppContainerWhisperEngineUsesAndUpdatesSettingsEndpointAndModel(): Unit = runBlocking {
        container.secureStorage.putEncrypted("whisper_api_key", "sk-test-settings-key")

        // 1. Save custom endpoint #1 & model #1 in SettingsRepository
        val endpoint1 = server1.url("/v1/audio/transcriptions").toString()
        container.settingsRepository.setWhisperApiEndpoint(endpoint1)
        container.settingsRepository.setSttModelName("custom-whisper-v1")
        assertEquals(endpoint1, container.settingsRepository.userSettingsFlow.first().whisperApiEndpoint)

        server1.enqueue(MockResponse().setResponseCode(200).setBody("""{"text": "From server 1"}"""))
        val res1 = container.whisperApiEngine.transcribe(tempWav, "es")
        assertTrue("First call failed: ${res1.exceptionOrNull()}", res1.isSuccess)
        assertEquals("From server 1", res1.getOrNull())
        assertEquals(1, server1.requestCount)
        assertEquals(0, server2.requestCount)

        val req1Body = server1.takeRequest().body.readUtf8()
        assertTrue("Request 1 must contain custom-whisper-v1", req1Body.contains("custom-whisper-v1"))

        // 2. Update SettingsRepository dynamically without recreating AppContainer or WhisperApiEngine
        val endpoint2 = server2.url("/custom/stt").toString()
        container.settingsRepository.setWhisperApiEndpoint(endpoint2)
        container.settingsRepository.setSttModelName("whisper-large-v3-turbo")

        server2.enqueue(MockResponse().setResponseCode(200).setBody("""{"text": "From server 2"}"""))
        val res2 = container.whisperApiEngine.transcribe(tempWav, "en")
        assertTrue("Second call failed: ${res2.exceptionOrNull()}", res2.isSuccess)
        assertEquals("From server 2", res2.getOrNull())
        assertEquals(1, server1.requestCount)
        assertEquals(1, server2.requestCount)

        val req2Body = server2.takeRequest().body.readUtf8()
        assertTrue("Request 2 must contain whisper-large-v3-turbo", req2Body.contains("whisper-large-v3-turbo"))
    }

    @Test
    fun testWhisperEngineWithInvalidEndpointFailsWithoutSendingToAnyServer(): Unit = runBlocking {
        container.secureStorage.putEncrypted("whisper_api_key", "sk-test-key")
        container.settingsRepository.setWhisperApiEndpoint("https://")

        val result = container.whisperApiEngine.transcribe(tempWav, "es")
        assertTrue(result.isFailure)
        assertTrue("Expected InsecureEndpoint, got ${result.exceptionOrNull()}", result.exceptionOrNull() is WhisperApiException.InsecureEndpoint)
        assertEquals(0, server1.requestCount)
        assertEquals(0, server2.requestCount)
    }

    @Test
    fun testOfflineIsAvailableTrueForWhisperAndGeminiWhileTranscribeReturnsNoNetwork(): Unit = runBlocking {
        val whisperOffline = WhisperApiEngine(
            apiKeyProvider = { "sk-valid-key" },
            endpointProvider = { server1.url("/v1/audio/transcriptions").toString() },
            modelNameProvider = { "whisper-1" },
            isNetworkAvailableProvider = { false }
        )
        val geminiOffline = GeminiSttEngine(
            apiKeyProvider = { "AIzaValidTestKey" },
            isNetworkAvailableProvider = { false },
            modelNameProvider = { "gemini-2.5-flash" }
        )

        assertTrue("WhisperApiEngine must allow recording offline", whisperOffline.isAvailable(app, "es"))
        assertTrue("GeminiSttEngine must allow recording offline", geminiOffline.isAvailable(app, "es"))

        val whisperRes = whisperOffline.transcribe(tempWav, "es")
        assertTrue(whisperRes.isFailure)
        assertTrue(whisperRes.exceptionOrNull() is WhisperApiException.NoNetwork)

        val geminiRes = geminiOffline.transcribe(tempWav, "es")
        assertTrue(geminiRes.isFailure)
        assertTrue(geminiRes.exceptionOrNull() is GeminiApiException.NoNetwork)
        assertEquals(0, server1.requestCount)
    }

    @Test
    fun testSttViewModelDeletesSucceededWavAndPreservesPendingRetryWav(): Unit = runBlocking {
        val recDir = RecordingsCleanup.recordingsDir(app.cacheDir).apply { mkdirs() }
        val outsideFile = File(app.cacheDir, "do_not_touch.wav").apply { writeBytes(ByteArray(64)) }

        var nextWav: File? = null
        val fakeRecorder = object : AudioCaptureController {
            private val _rms = MutableStateFlow(0f)
            override val rmsLevel: StateFlow<Float> = _rms.asStateFlow()
            override var pcmCallback: ((ShortArray, Int) -> Unit)? = null
            override fun start(): Result<File> = Result.success(nextWav!!)
            override fun stop(): File? = nextWav
            override fun cancel() {}
        }

        val fakeDao = object : TranscriptionDao {
            private val items = MutableStateFlow<List<TranscriptionItem>>(emptyList())
            override fun getAllTranscriptions(): Flow<List<TranscriptionItem>> = items
            override fun getFilteredTranscriptions(
                query: String,
                engineFilter: String,
                sourceFilter: String,
                favoritesOnly: Boolean
            ): Flow<List<TranscriptionItem>> = items
            override suspend fun insertTranscription(item: TranscriptionItem) {
                items.value = items.value + item.copy(id = items.value.size + 1)
            }
            override suspend fun updateTranscription(item: TranscriptionItem) {}
            override suspend fun deleteTranscriptionById(id: Int) {}
            override suspend fun clearAll() {
                items.value = emptyList()
            }
            override suspend fun count(): Int = items.value.size
            override suspend fun trimOldest(excessCount: Int) {}
        }

        container.secureStorage.putEncrypted("whisper_api_key", "sk-valid")
        val endpoint = server1.url("/v1/audio/transcriptions").toString()
        container.settingsRepository.setWhisperApiEndpoint(endpoint)
        container.settingsRepository.setSttModelName("whisper-test")
        container.settingsRepository.setDefaultSttEngine("whisper_api")

        val vm = SttViewModel(
            application = app,
            audioCaptureOverride = fakeRecorder,
            repositoryOverride = TranscriptionRepository(fakeDao),
            ioDispatcher = Dispatchers.IO,
            observeCatalogUpdates = false,
            containerOverride = container
        )
        try {
            vm.setChosenEngine("whisper_api")
            waitUntil { vm.chosenEngine.value == "whisper_api" }

            // 1. Failing attempt -> preserves pending WAV for retry
            val pendingWav = File(recDir, "pending_retry.wav").apply { writeBytes(ByteArray(128)) }
            nextWav = pendingWav
            server1.enqueue(MockResponse().setResponseCode(500).setBody("internal error"))

            vm.startRecording()
            vm.stopRecording()
            waitUntil { vm.pendingRetry.value != null }

            assertNotNull("Pending retry must be set on failure", vm.pendingRetry.value)
            assertTrue("Pending retry WAV must NOT be deleted on failure", pendingWav.exists())
            assertTrue("Outside file must NOT be touched", outsideFile.exists())

            // 2. Retry succeeds -> deletes pending WAV and updates lastResultEngineName
            server1.enqueue(MockResponse().setResponseCode(200).setBody("""{"text": "Recovered successfully"}"""))
            vm.retryPendingAudio()
            waitUntil { vm.liveTranscript.value == "Recovered successfully" }

            assertNull("Pending retry should be cleared after success", vm.pendingRetry.value)
            assertFalse("Transcribed WAV in cacheDir/recordings must be deleted on success", pendingWav.exists())
            assertEquals("Recovered successfully", vm.liveTranscript.value)
            assertEquals("Whisper API", vm.lastResultEngineName.value)
            assertTrue("Outside file must remain untouched", outsideFile.exists())

            // 3. Empty Whisper response shows Whisper message, NOT Gemini
            val emptyWav = File(recDir, "empty_speech.wav").apply { writeBytes(ByteArray(128)) }
            nextWav = emptyWav
            server1.enqueue(MockResponse().setResponseCode(200).setBody("""{"text": ""}"""))
            vm.startRecording()
            vm.stopRecording()
            waitUntil { vm.sttStatus.value == SttStatus.NO_SPEECH }

            val errorMsg = vm.matchError.value.orEmpty()
            assertTrue("Empty error must mention Whisper, was: '$errorMsg'", errorMsg.contains("Whisper"))
            assertFalse("Empty error must NOT mention Gemini", errorMsg.contains("Gemini"))
            assertEquals(SttStatus.NO_SPEECH, vm.sttStatus.value)
        } finally {
            vm.onCleared()
            outsideFile.delete()
        }
    }
}
