package com.robin.app

import android.app.Application
import android.content.Context
import android.os.Looper
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.test.core.app.ApplicationProvider
import com.robin.app.audio.AudioCaptureController
import com.robin.app.data.RobinUserSettings
import com.robin.app.data.SettingsRepository
import com.robin.app.data.TranscriptionDao
import com.robin.app.data.TranscriptionItem
import com.robin.app.data.TranscriptionRepository
import com.robin.app.speech.SttStatus
import com.robin.app.speech.engines.SttEngine
import com.robin.app.viewmodel.SttViewModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class EngineSwitchRecordingTest {

    @get:Rule
    val testTimeout = MainThreadTimeoutRule(60, TimeUnit.SECONDS)

    private lateinit var testDataStore: TestSettingsDataStore

    @Before
    fun setUp() {
        testDataStore = TestSettingsDataStore()
    }

    @After
    fun tearDown() {
        testDataStore.close()
    }

    private class TrackingAudioCapture(
        private val wavDir: File? = null
    ) : AudioCaptureController {
        private val _rmsLevel = MutableStateFlow(0f)
        override val rmsLevel: StateFlow<Float> = _rmsLevel.asStateFlow()
        override var pcmCallback: ((ShortArray, Int) -> Unit)? = null

        var startCount = 0
        var stopCount = 0
        var cancelCount = 0
        var isOpen = false
        var lastFile: File? = null
            private set

        override fun start(): Result<File> {
            startCount++
            isOpen = true
            val f = if (wavDir != null) {
                wavDir.mkdirs()
                File.createTempFile("switch_test_", ".wav", wavDir)
            } else {
                File.createTempFile("switch_test_", ".wav")
            }.apply {
                writeBytes(ByteArray(128))
            }
            lastFile = f
            return Result.success(f)
        }

        override fun stop(): File? {
            stopCount++
            isOpen = false
            return lastFile
        }

        override fun cancel() {
            cancelCount++
            isOpen = false
            lastFile?.delete()
            lastFile = null
        }
    }

    private class RecordingSttEngine(
        override val id: String,
        override val displayName: String,
        private val streaming: Boolean,
        private val needsRecorder: Boolean,
        private val transcribeGate: CompletableDeferred<Result<String>>? = null
    ) : SttEngine {
        var startStreamingCount = 0
        var stopStreamingCount = 0
        var transcribeCount = 0
        var releaseCount = 0
        var lastLang: String? = null
        var pendingOnFinal: ((String) -> Unit)? = null
        var pendingOnStatus: ((SttStatus) -> Unit)? = null

        override fun isAvailable(context: Context, lang: String): Boolean = true
        override fun supportsStreaming(): Boolean = streaming
        override fun requiresAudioRecorder(): Boolean = needsRecorder
        override fun supportsFileTranscription(): Boolean = id != "android_stt"

        override fun startStreaming(
            context: Context,
            lang: String,
            onPartialResult: (String) -> Unit,
            onFinalResult: (String) -> Unit,
            onError: (String) -> Unit,
            onStatusChanged: (SttStatus) -> Unit
        ) {
            startStreamingCount++
            lastLang = lang
            pendingOnFinal = onFinalResult
            pendingOnStatus = onStatusChanged
        }

        override fun stopStreaming() {
            stopStreamingCount++
        }

        override suspend fun transcribe(wavFile: File, lang: String): Result<String> {
            transcribeCount++
            lastLang = lang
            return transcribeGate?.await() ?: Result.success("resultado de $id")
        }

        override fun release() {
            releaseCount++
        }
    }

    private class InMemoryDao : TranscriptionDao {
        val items = MutableStateFlow<List<TranscriptionItem>>(emptyList())
        private var nextId = 1

        override fun getAllTranscriptions(): Flow<List<TranscriptionItem>> = items
        override fun getFilteredTranscriptions(
            query: String,
            engineFilter: String,
            sourceFilter: String,
            favoritesOnly: Boolean
        ): Flow<List<TranscriptionItem>> = items.map { it }

        override suspend fun insertTranscription(item: TranscriptionItem) {
            items.value = items.value + item.copy(id = nextId++)
        }

        override suspend fun updateTranscription(item: TranscriptionItem) {
            items.value = items.value.map { if (it.id == item.id) item else it }
        }

        override suspend fun deleteTranscriptionById(id: Int) {
            items.value = items.value.filterNot { it.id == id }
        }

        override suspend fun clearAll() {
            items.value = emptyList()
        }

        override suspend fun count(): Int = items.value.size
        override suspend fun trimOldest(excessCount: Int) {}
    }

    private class InMemorySettingsRepository(
        dataStore: DataStore<Preferences>
    ) : SettingsRepository(dataStore) {
        private val state = MutableStateFlow(RobinUserSettings())
        override val userSettingsFlow: Flow<RobinUserSettings> = state
        override suspend fun setDefaultSttEngine(engine: String) {
            state.value = state.value.copy(defaultSttEngine = engine)
        }
    }

    private fun switchToAndroidWhileRecording(
        engineKey: String,
        displayName: String,
        streaming: Boolean
    ) {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val audio = TrackingAudioCapture()
        val dao = InMemoryDao()
        val gate = if (streaming) null else CompletableDeferred<Result<String>>()
        val originalEngine = RecordingSttEngine(
            id = engineKey,
            displayName = displayName,
            streaming = streaming,
            needsRecorder = true,
            transcribeGate = gate
        )
        val androidEngine = RecordingSttEngine(
            id = "android_stt",
            displayName = "Android STT",
            streaming = true,
            needsRecorder = false
        )

        val vm = SttViewModel(
            application = app,
            audioCaptureOverride = audio,
            androidSttEngineOverride = androidEngine,
            voskEngineOverride = if (engineKey == "vosk") originalEngine else null,
            whisperLocalEngineOverride = if (engineKey == "whisper_cpp") originalEngine else null,
            whisperApiEngineOverride = if (engineKey == "whisper_api") originalEngine else null,
            geminiSttEngineOverride = if (engineKey == "gemini_cloud") originalEngine else null,
            repositoryOverride = TranscriptionRepository(dao),
            ioDispatcher = Dispatchers.Main.immediate,
            observeCatalogUpdates = false,
            settingsRepoOverride = InMemorySettingsRepository(testDataStore.dataStore)
        )
        try {
            Shadows.shadowOf(Looper.getMainLooper()).idle()

            vm.setChosenEngine(engineKey)
            vm.currentLanguage.value = "es"
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertEquals("Active engine must be $engineKey before startRecording", engineKey, vm.chosenEngine.value)

            // 1. Start recording with original engine
            vm.startRecording()
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertTrue("AudioRecorder must be open for $engineKey", audio.isOpen)
            assertEquals(1, audio.startCount)
            assertEquals(0, audio.stopCount)

            // 2. Change language AND switch to android_stt BEFORE stopping
            vm.currentLanguage.value = "en"
            vm.setChosenEngine("android_stt")
            Shadows.shadowOf(Looper.getMainLooper()).idle()

            // Recorder MUST already be closed, android_stt MUST NOT have been touched,
            // and original engine MUST NOT be released while its session is still finishing.
            assertFalse("AudioRecorder must be closed when switching from $engineKey to android_stt", audio.isOpen)
            assertEquals("AudioRecorder.stop() must be called once for $engineKey", 1, audio.stopCount)
            assertNull("pcmCallback must be cleared for $engineKey", audio.pcmCallback)
            assertEquals(0, androidEngine.startStreamingCount)
            assertEquals(0, androidEngine.stopStreamingCount)
            assertEquals("Original engine $engineKey must NOT be released before session completes", 0, originalEngine.releaseCount)

            // 3. Subsequent stopRecording() after switch must be a safe no-op
            vm.stopRecording()
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertEquals("Second stopRecording() must not stop recorder again for $engineKey", 1, audio.stopCount)
            assertEquals(0, androidEngine.stopStreamingCount)

            // 4. Finish original engine's pending result
            if (streaming) {
                originalEngine.pendingOnFinal?.invoke("hola desde $engineKey")
            } else {
                gate?.complete(Result.success("hola desde $engineKey"))
            }
            Shadows.shadowOf(Looper.getMainLooper()).idle()

            // Now original engine release MUST have executed (deferred release)
            assertEquals("Original engine $engineKey must be released once its session finishes", 1, originalEngine.releaseCount)
            assertEquals("Original language 'es' must be preserved for $engineKey", "es", originalEngine.lastLang)

            // Exactly ONE item saved, with original engine displayName and original language
            assertEquals("Expected exactly 1 saved item for $engineKey", 1, dao.items.value.size)
            val saved = dao.items.value.single()
            assertEquals("hola desde $engineKey", saved.text)
            assertEquals(displayName, saved.engine)
            assertEquals("es", saved.language)
            assertEquals(displayName, vm.lastResultEngineName.value)
        } finally {
            vm.onCleared()
        }
    }

    @Test
    fun voskSwitchToAndroidSttClosesRecorderAndSavesOnceWithOriginalEngine() {
        switchToAndroidWhileRecording("vosk", "Vosk STT (Offline)", streaming = true)
    }

    @Test
    fun whisperLocalSwitchToAndroidSttClosesRecorderAndSavesOnceWithOriginalEngine() {
        switchToAndroidWhileRecording("whisper_cpp", "Whisper Local (Offline)", streaming = false)
    }

    @Test
    fun whisperApiSwitchToAndroidSttClosesRecorderAndSavesOnceWithOriginalEngine() {
        switchToAndroidWhileRecording("whisper_api", "Whisper API (Cloud)", streaming = false)
    }

    @Test
    fun geminiSwitchToAndroidSttClosesRecorderAndSavesOnceWithOriginalEngine() {
        switchToAndroidWhileRecording("gemini_cloud", "Gemini Cloud", streaming = false)
    }

    @Test
    fun onClearedClosesOpenAudioRecorderAlways() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val audio = TrackingAudioCapture()
        val dao = InMemoryDao()
        val vosk = RecordingSttEngine("vosk", "Vosk STT (Offline)", streaming = true, needsRecorder = true)

        val vm = SttViewModel(
            application = app,
            audioCaptureOverride = audio,
            voskEngineOverride = vosk,
            repositoryOverride = TranscriptionRepository(dao),
            ioDispatcher = Dispatchers.Main.immediate,
            observeCatalogUpdates = false,
            settingsRepoOverride = InMemorySettingsRepository(testDataStore.dataStore)
        )
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        vm.setChosenEngine("vosk")
        vm.startRecording()
        assertTrue(audio.isOpen)

        vm.onCleared()
        assertFalse("onCleared must close AudioRecorder", audio.isOpen)
        assertEquals(1, audio.cancelCount)
        assertNull(audio.pcmCallback)
        assertTrue(vosk.releaseCount >= 1)
    }

    @Test
    fun voskNoSpeechDeletesWavClosesRecorderAndReleasesModelOnSwitch() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val recordingsDir = File(app.cacheDir, "recordings")
        val audio = TrackingAudioCapture(wavDir = recordingsDir)
        val dao = InMemoryDao()
        val vosk = RecordingSttEngine("vosk", "Vosk (Offline)", streaming = true, needsRecorder = true)
        val androidEngine = RecordingSttEngine("android_stt", "Android STT", streaming = true, needsRecorder = false)

        val vm = SttViewModel(
            application = app,
            audioCaptureOverride = audio,
            androidSttEngineOverride = androidEngine,
            voskEngineOverride = vosk,
            repositoryOverride = TranscriptionRepository(dao),
            ioDispatcher = Dispatchers.Main.immediate,
            observeCatalogUpdates = false,
            settingsRepoOverride = InMemorySettingsRepository(testDataStore.dataStore)
        )
        try {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            vm.setChosenEngine("vosk")
            vm.startRecording()
            val wav = audio.lastFile!!
            assertTrue("WAV should exist while recording", wav.exists())

            // Pre-listening IDLE must NOT close the active session or delete the WAV
            vosk.pendingOnStatus?.invoke(SttStatus.IDLE)
            assertTrue("Pre-listening IDLE must keep recorder open", audio.isOpen)
            assertTrue("Pre-listening IDLE must keep WAV", wav.exists())

            // Now recognizer actually starts listening, then ends without speech via IDLE
            vosk.pendingOnStatus?.invoke(SttStatus.LISTENING)
            vosk.pendingOnStatus?.invoke(SttStatus.IDLE)
            Shadows.shadowOf(Looper.getMainLooper()).idle()

            assertFalse("Recorder must be closed on IDLE after listening", audio.isOpen)
            assertNull("pcmCallback must be cleared", audio.pcmCallback)
            assertFalse("Temporary WAV must be deleted immediately when no speech is detected", wav.exists())
            assertFalse(vm.isListening.value)
            assertEquals(SttStatus.IDLE, vm.sttStatus.value)
            assertTrue("No speech must save nothing", dao.items.value.isEmpty())

            // Switching engine after the no-speech session must release Vosk
            vm.setChosenEngine("android_stt")
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertEquals("Vosk must be released after switching engine", 1, vosk.releaseCount)
        } finally {
            vm.onCleared()
        }
    }

    @Test
    fun voskNoSpeechAfterEngineSwitchTriggersDeferredReleaseAndNormalResultStillSavesOnce() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val recordingsDir = File(app.cacheDir, "recordings")
        val audio = TrackingAudioCapture(wavDir = recordingsDir)
        val dao = InMemoryDao()
        val vosk = RecordingSttEngine("vosk", "Vosk (Offline)", streaming = true, needsRecorder = true)
        val androidEngine = RecordingSttEngine("android_stt", "Android STT", streaming = true, needsRecorder = false)

        val vm = SttViewModel(
            application = app,
            audioCaptureOverride = audio,
            androidSttEngineOverride = androidEngine,
            voskEngineOverride = vosk,
            repositoryOverride = TranscriptionRepository(dao),
            ioDispatcher = Dispatchers.Main.immediate,
            observeCatalogUpdates = false,
            settingsRepoOverride = InMemorySettingsRepository(testDataStore.dataStore)
        )
        try {
            Shadows.shadowOf(Looper.getMainLooper()).idle()

            // Part 1: Switch engine during recording, then Vosk ends with no speech (IDLE)
            vm.setChosenEngine("vosk")
            vm.startRecording()
            val wav1 = audio.lastFile!!
            vosk.pendingOnStatus?.invoke(SttStatus.LISTENING)
            vm.setChosenEngine("android_stt")
            assertEquals("Vosk release must be deferred until session finishes", 0, vosk.releaseCount)
            assertFalse(audio.isOpen)

            vosk.pendingOnStatus?.invoke(SttStatus.IDLE)
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertFalse("WAV must be deleted after deferred no-speech IDLE", wav1.exists())
            assertEquals("Deferred Vosk release must execute on IDLE", 1, vosk.releaseCount)
            assertTrue(dao.items.value.isEmpty())

            // Part 2: Normal Vosk session with speech still deletes WAV and saves ONCE
            vm.setChosenEngine("vosk")
            vm.startRecording()
            val wav2 = audio.lastFile!!
            vosk.pendingOnStatus?.invoke(SttStatus.LISTENING)
            vm.stopRecording()
            vosk.pendingOnFinal?.invoke("hola mundo vosk")
            // Stray IDLE after final result must be a safe no-op
            vosk.pendingOnStatus?.invoke(SttStatus.IDLE)
            Shadows.shadowOf(Looper.getMainLooper()).idle()

            assertFalse("WAV from normal session must be deleted", wav2.exists())
            assertEquals(1, dao.items.value.size)
            assertEquals("hola mundo vosk", dao.items.value.single().text)
        } finally {
            vm.onCleared()
        }
    }

    @Test
    fun voskNoSpeechCancelledAndErrorStatusesCloseSessionAndDeleteWav() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val recordingsDir = File(app.cacheDir, "recordings")
        val statuses = listOf(SttStatus.NO_SPEECH, SttStatus.CANCELLED, SttStatus.ERROR)

        for (terminalStatus in statuses) {
            val audio = TrackingAudioCapture(wavDir = recordingsDir)
            val dao = InMemoryDao()
            val vosk = RecordingSttEngine("vosk", "Vosk (Offline)", streaming = true, needsRecorder = true)
            val vm = SttViewModel(
                application = app,
                audioCaptureOverride = audio,
                voskEngineOverride = vosk,
                repositoryOverride = TranscriptionRepository(dao),
                ioDispatcher = Dispatchers.Main.immediate,
                observeCatalogUpdates = false,
                settingsRepoOverride = InMemorySettingsRepository(testDataStore.dataStore)
            )
            try {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                vm.setChosenEngine("vosk")
                vm.startRecording()
                val wav = audio.lastFile!!
                vosk.pendingOnStatus?.invoke(SttStatus.LISTENING)
                vosk.pendingOnStatus?.invoke(terminalStatus)
                Shadows.shadowOf(Looper.getMainLooper()).idle()

                assertFalse("Recorder must be closed on $terminalStatus", audio.isOpen)
                assertFalse("WAV must be deleted on $terminalStatus", wav.exists())
                assertFalse(vm.isListening.value)
                assertEquals(terminalStatus, vm.sttStatus.value)
                assertTrue(dao.items.value.isEmpty())
            } finally {
                vm.onCleared()
            }
        }
    }
}
