package com.robin.app

import android.app.Application
import android.os.Looper
import android.speech.SpeechRecognizer
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import com.robin.app.audio.AudioCaptureController
import com.robin.app.data.TranscriptionDao
import com.robin.app.data.TranscriptionItem
import com.robin.app.data.TranscriptionRepository
import com.robin.app.speech.SpeechEvent
import com.robin.app.speech.SpeechRecognitionPort
import com.robin.app.speech.SttStatus
import com.robin.app.speech.engines.AndroidSttEngine
import com.robin.app.ui.screens.formatSttStatusLabel
import com.robin.app.viewmodel.SttViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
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
class SttDictationReliabilityTest {

    @get:Rule
    val testTimeout = MainThreadTimeoutRule(60, TimeUnit.SECONDS)

    private lateinit var app: RobinApplication
    private lateinit var testDataStore: TestSettingsDataStore
    private lateinit var previousContainer: AppContainer
    private lateinit var vmStore: ViewModelStore
    private var nextVmKey = 0

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext<Application>() as RobinApplication
        testDataStore = TestSettingsDataStore()
        previousContainer = app.replaceContainerForTest(
            AppContainer(app, settingsRepositoryOverride = testDataStore.repository)
        )
        vmStore = ViewModelStore()
        nextVmKey = 0
    }

    @After
    fun tearDown() {
        vmStore.clear()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        app.replaceContainerForTest(previousContainer)
        testDataStore.close()
    }

    private fun track(vm: SttViewModel): SttViewModel {
        vmStore.put("vm_${nextVmKey++}", vm)
        return vm
    }

    private class FakeSpeechRecognitionPort : SpeechRecognitionPort {
        override var isOnDevice: Boolean = true

        private val _events = MutableSharedFlow<SpeechEvent>(
            replay = 0,
            extraBufferCapacity = 32
        )
        override val events: SharedFlow<SpeechEvent> = _events.asSharedFlow()

        var startCount = 0
            private set
        var stopCount = 0
            private set
        var cancelCount = 0
            private set

        override fun startListening(languageCode: String) {
            startCount++
        }

        override fun stopListening() {
            stopCount++
        }

        override fun cancel() {
            cancelCount++
        }

        override fun destroy() {}

        fun emitStatus(status: SttStatus) {
            _events.tryEmit(SpeechEvent.StatusChanged(status))
        }

        fun emitPartial(text: String) {
            _events.tryEmit(SpeechEvent.PartialResult(text))
        }

        fun emitFinal(text: String) {
            _events.tryEmit(SpeechEvent.FinalResult(text))
        }

        fun emitError(errorCode: Int, message: String, fallbackText: String = "") {
            _events.tryEmit(SpeechEvent.Error(errorCode, message, fallbackText))
        }
    }

    private class FakeAudioCaptureController : AudioCaptureController {
        private val _rmsLevel = MutableStateFlow(0f)
        override val rmsLevel: StateFlow<Float> = _rmsLevel.asStateFlow()
        override var pcmCallback: ((ShortArray, Int) -> Unit)? = null

        var startCount = 0
            private set
        var stopCount = 0
            private set
        var cancelCount = 0
            private set

        override fun start(): Result<File> {
            startCount++
            return Result.success(File.createTempFile("fake_rec_", ".wav"))
        }

        override fun stop(): File? {
            stopCount++
            return null
        }

        override fun cancel() {
            cancelCount++
        }
    }

    private class FakeTranscriptionDao : TranscriptionDao {
        private val items = MutableStateFlow<List<TranscriptionItem>>(emptyList())
        private var nextId = 1

        val currentItems: List<TranscriptionItem>
            get() = items.value

        override fun getAllTranscriptions(): Flow<List<TranscriptionItem>> = items

        override fun getFilteredTranscriptions(
            query: String,
            engineFilter: String,
            sourceFilter: String,
            favoritesOnly: Boolean
        ): Flow<List<TranscriptionItem>> = items.map { list ->
            list.filter {
                (query.isBlank() || it.text.contains(query, ignoreCase = true)) &&
                    (engineFilter.isBlank() || it.engine == engineFilter) &&
                    (sourceFilter.isBlank() || it.source == sourceFilter) &&
                    (!favoritesOnly || it.isFavorite)
            }
        }

        override suspend fun insertTranscription(item: TranscriptionItem) {
            val saved = if (item.id == 0) item.copy(id = nextId++) else item
            items.value = listOf(saved) + items.value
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

        override suspend fun trimOldest(excessCount: Int) {
            if (excessCount > 0) {
                items.value = items.value.dropLast(excessCount)
            }
        }
    }

    private fun createHarness(initialTimeMs: Long = 10_000L): Triple<SttViewModel, FakeSpeechRecognitionPort, Pair<FakeAudioCaptureController, FakeTranscriptionDao>> {
        val app = ApplicationProvider.getApplicationContext<Application>()
        var currentTimeMs = initialTimeMs
        val fakePort = FakeSpeechRecognitionPort()
        val fakeAudio = FakeAudioCaptureController()
        val fakeDao = FakeTranscriptionDao()
        val engine = AndroidSttEngine(
            speechPort = fakePort,
            dispatcher = Dispatchers.Main.immediate,
            postStopTimeoutMs = 0L
        )
        val viewModel = track(
            SttViewModel(
                application = app,
                audioCaptureOverride = fakeAudio,
                androidSttEngineOverride = engine,
                repositoryOverride = TranscriptionRepository(fakeDao),
                ioDispatcher = Dispatchers.Main.immediate,
                clock = { currentTimeMs },
                observeCatalogUpdates = false,
                settingsRepoOverride = testDataStore.repository
            )
        )
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        return Triple(viewModel, fakePort, Pair(fakeAudio, fakeDao))
    }

    @Test
    fun androidSttSingleFinalResultSavesExactlyOneItem() {
        val (vm, fakePort, extras) = createHarness()
        val dao = extras.second

        vm.setChosenEngine("android_stt")
        vm.startRecording()
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        fakePort.emitStatus(SttStatus.READY_TO_SPEAK)
        fakePort.emitStatus(SttStatus.LISTENING)
        fakePort.emitPartial("hola")
        fakePort.emitFinal("hola mundo")
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        assertEquals("A single final result must save exactly ONE item", 1, dao.currentItems.size)
        assertEquals("hola mundo", dao.currentItems.first().text)
        assertEquals("android_stt", vm.chosenEngine.value)
        assertFalse(vm.isListening.value)
        assertEquals(SttStatus.IDLE, vm.sttStatus.value)
    }

    @Test
    fun androidSttResultArrivingAfterStopRecordingIsStillSavedWithRealDuration() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        var fakeClockMs = 10_000L
        val fakePort = FakeSpeechRecognitionPort()
        val fakeAudio = FakeAudioCaptureController()
        val fakeDao = FakeTranscriptionDao()
        val engine = AndroidSttEngine(
            speechPort = fakePort,
            dispatcher = Dispatchers.Main.immediate,
            postStopTimeoutMs = 0L
        )
        val vm = track(
            SttViewModel(
                application = app,
                audioCaptureOverride = fakeAudio,
                androidSttEngineOverride = engine,
                repositoryOverride = TranscriptionRepository(fakeDao),
                ioDispatcher = Dispatchers.Main.immediate,
                clock = { fakeClockMs },
                observeCatalogUpdates = false,
                settingsRepoOverride = testDataStore.repository
            )
        )
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        vm.setChosenEngine("android_stt")

        // t = 10s: start recording
        vm.startRecording()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        fakePort.emitStatus(SttStatus.LISTENING)
        fakePort.emitPartial("dictado largo")

        // t = 17s: user taps Stop BEFORE final onResults arrives
        fakeClockMs = 17_000L
        vm.stopRecording()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, fakePort.stopCount)
        assertEquals(SttStatus.PROCESSING, vm.sttStatus.value)

        // t = 17.4s: recognizer asynchronously delivers onResults AFTER stopRecording()
        fakeClockMs = 17_400L
        fakePort.emitFinal("dictado largo completado")
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        assertEquals("Result delivered after stopRecording() must still be saved", 1, fakeDao.currentItems.size)
        val saved = fakeDao.currentItems.first()
        assertEquals("dictado largo completado", saved.text)
        assertEquals("Saved duration must reflect real 7s session duration, not 1s", 7L, saved.durationSecs)
        assertEquals(SttStatus.IDLE, vm.sttStatus.value)
    }

    @Test
    fun androidSttErrorWithoutTextSavesNothing() {
        val (vm, fakePort, extras) = createHarness()
        val dao = extras.second

        vm.setChosenEngine("android_stt")
        vm.startRecording()
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        fakePort.emitStatus(SttStatus.LISTENING)
        fakePort.emitError(SpeechRecognizer.ERROR_NETWORK, "Error de red", fallbackText = "")
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        assertTrue("Error without fallback text must NOT save anything to history", dao.currentItems.isEmpty())
        assertFalse(vm.isListening.value)
        assertEquals("Error de red", vm.matchError.value)
        assertEquals(SttStatus.ERROR, vm.sttStatus.value)
    }

    @Test
    fun androidSttDoesNotOpenOrStopAudioRecorder() {
        val (vm, fakePort, extras) = createHarness()
        val fakeAudio = extras.first

        vm.setChosenEngine("android_stt")
        vm.startRecording()
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        fakePort.emitStatus(SttStatus.LISTENING)
        vm.stopRecording()
        fakePort.emitFinal("sin conflicto de microfono")
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        assertEquals("android_stt must NEVER start AudioRecorder", 0, fakeAudio.startCount)
        assertEquals("android_stt must NEVER stop AudioRecorder", 0, fakeAudio.stopCount)
    }

    @Test
    fun secondSessionDoesNotInheritTextOrErrorFromFirstSession() {
        val (vm, fakePort, extras) = createHarness()
        val dao = extras.second
        vm.setChosenEngine("android_stt")

        // Session 1 ends with text and an error
        vm.startRecording()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        fakePort.emitPartial("texto de sesion 1")
        fakePort.emitError(SpeechRecognizer.ERROR_AUDIO, "Error sesion 1", fallbackText = "")
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        assertEquals("texto de sesion 1", vm.liveTranscript.value)
        assertEquals("Error sesion 1", vm.matchError.value)

        // Start Session 2: must reset immediately and NOT replay old SharedFlow/StateFlow text or error
        vm.startRecording()
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        assertEquals("Second session must start with blank transcript", "", vm.liveTranscript.value)
        assertNull("Second session must NOT inherit error from first session", vm.matchError.value)

        fakePort.emitStatus(SttStatus.READY_TO_SPEAK)
        fakePort.emitStatus(SttStatus.LISTENING)
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        // Ready/Listening status must NOT pollute transcript with "Listo para hablar..." or "Escuchando..."
        assertEquals("", vm.liveTranscript.value)
        assertNull(vm.matchError.value)
        assertEquals(SttStatus.LISTENING, vm.sttStatus.value)
        assertTrue(dao.currentItems.isEmpty())
    }

    @Test
    fun silenceTimeoutReturnsUiToIdleAndStatusIsLocalizedInUiLayer() {
        val (vm, fakePort, extras) = createHarness()
        val dao = extras.second
        vm.setChosenEngine("android_stt")

        vm.startRecording()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        fakePort.emitStatus(SttStatus.READY_TO_SPEAK)
        assertEquals("Listo para hablar", formatSttStatusLabel(vm.sttStatus.value, null, "es"))
        assertEquals("Ready to speak", formatSttStatusLabel(vm.sttStatus.value, null, "en"))
        assertEquals("", vm.liveTranscript.value)

        fakePort.emitStatus(SttStatus.LISTENING)
        assertEquals("Escuchando...", formatSttStatusLabel(vm.sttStatus.value, null, "es"))
        assertEquals("Listening...", formatSttStatusLabel(vm.sttStatus.value, null, "en"))
        assertEquals("", vm.liveTranscript.value)

        // Silence ends recognition without user clicking stop
        fakePort.emitStatus(SttStatus.PROCESSING)
        fakePort.emitError(SpeechRecognizer.ERROR_SPEECH_TIMEOUT, "Silencio prolongado detectado", fallbackText = "")
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        assertFalse("Recognizer ending on silence must not stay listening", vm.isListening.value)
        assertEquals(SttStatus.IDLE, vm.sttStatus.value)
        assertEquals("Inactivo", formatSttStatusLabel(vm.sttStatus.value, null, "es"))
        assertEquals("Idle", formatSttStatusLabel(vm.sttStatus.value, null, "en"))
        assertTrue(dao.currentItems.isEmpty())
    }
}
