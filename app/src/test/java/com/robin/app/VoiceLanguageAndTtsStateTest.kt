package com.robin.app

import android.app.Application
import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.view.inputmethod.EditorInfo
import androidx.test.core.app.ApplicationProvider
import com.robin.app.data.RobinUserSettings
import com.robin.app.data.SettingsRepository
import com.robin.app.data.TranscriptionRepository
import com.robin.app.data.audioLanguageToBcp47
import com.robin.app.data.normalizeAudioLanguage
import com.robin.app.speech.ModelDownloadManager
import com.robin.app.speech.OnDeviceSpeechRecognizerHelper
import com.robin.app.speech.SttStatus
import com.robin.app.speech.engines.SttEngine
import com.robin.app.speech.floating.FloatingVoiceService
import com.robin.app.speech.ime.VoiceInputMethodService
import com.robin.app.tts.PiperEngine
import com.robin.app.viewmodel.SttViewModel
import com.robin.app.viewmodel.TtsViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.util.Locale

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class VoiceLanguageAndTtsStateTest {

    private lateinit var app: RobinApplication
    private lateinit var testDispatcher: kotlinx.coroutines.test.TestDispatcher
    private lateinit var settingsFlow: MutableStateFlow<RobinUserSettings>
    private lateinit var fakeSettingsRepo: SettingsRepository
    private val createdModelDirs = mutableListOf<File>()

    private class RecordingSettingsRepository(
        context: Context,
        val state: MutableStateFlow<RobinUserSettings>
    ) : SettingsRepository(context) {
        val savedAudioLanguages = mutableListOf<String>()

        override val userSettingsFlow: Flow<RobinUserSettings> = state

        override suspend fun setAudioLanguage(lang: String) {
            val normalized = normalizeAudioLanguage(lang)
            savedAudioLanguages.add(normalized)
            state.value = state.value.copy(audioLanguage = normalized)
        }
    }

    private class FakeStreamingSttEngine(
        override val id: String = "android_stt",
        override val displayName: String = "Android STT"
    ) : SttEngine {
        var lastStartedLang: String? = null
        override fun supportsStreaming(): Boolean = true
        override fun supportsFileTranscription(): Boolean = false
        override fun requiresAudioRecorder(): Boolean = false
        override fun isAvailable(context: Context, lang: String): Boolean = true
        override fun startStreaming(
            context: Context,
            lang: String,
            onPartialResult: (String) -> Unit,
            onFinalResult: (String) -> Unit,
            onError: (String) -> Unit,
            onStatusChanged: (SttStatus) -> Unit
        ) {
            lastStartedLang = lang
        }
        override fun stopStreaming() {}
        override suspend fun transcribe(file: File, lang: String): Result<String> = Result.success("")
        override fun release() {}
    }

    private class FakeTextToSpeech(context: Context) : TextToSpeech(context, {}) {
        var setLanguageResult: Int = LANG_AVAILABLE
        var speakResult: Int = SUCCESS
        var stopCalls: Int = 0
        var lastLocale: Locale? = null
        val utteranceIds = mutableListOf<String>()
        var registeredListener: UtteranceProgressListener? = null

        override fun setLanguage(loc: Locale?): Int {
            lastLocale = loc
            return setLanguageResult
        }

        override fun setSpeechRate(speechRate: Float): Int = SUCCESS
        override fun setPitch(pitch: Float): Int = SUCCESS

        override fun speak(
            text: CharSequence?,
            queueMode: Int,
            params: android.os.Bundle?,
            utteranceId: String?
        ): Int {
            if (utteranceId != null) utteranceIds.add(utteranceId)
            return speakResult
        }

        override fun stop(): Int {
            stopCalls++
            return SUCCESS
        }

        override fun setOnUtteranceProgressListener(listener: UtteranceProgressListener?): Int {
            registeredListener = listener
            return SUCCESS
        }
    }

    @Before
    fun setUp() {
        testDispatcher = UnconfinedTestDispatcher()
        Dispatchers.setMain(testDispatcher)
        app = ApplicationProvider.getApplicationContext<Application>() as RobinApplication
        settingsFlow = MutableStateFlow(RobinUserSettings(uiLanguage = "es", audioLanguage = "es"))
        fakeSettingsRepo = RecordingSettingsRepository(app, settingsFlow)
        ModelDownloadManager.getModelDirectory(app, ModelDownloadManager.VOSK).deleteRecursively()
        ModelDownloadManager.getModelDirectory(app, ModelDownloadManager.VOSK_EN).deleteRecursively()
        ModelDownloadManager.getModelDirectory(app, ModelDownloadManager.PIPER_ES).deleteRecursively()
        ModelDownloadManager.getModelDirectory(app, ModelDownloadManager.PIPER_EN).deleteRecursively()
    }

    @After
    fun tearDown() {
        createdModelDirs.forEach { it.deleteRecursively() }
        createdModelDirs.clear()
        shadowOf(android.os.Looper.getMainLooper()).idle()
        Dispatchers.resetMain()
    }

    private fun markModelInstalled(modelId: String) {
        val dir = ModelDownloadManager.getModelDirectory(app, modelId)
        dir.mkdirs()
        File(dir, "installed.json").writeText(
            JSONObject().apply {
                put("id", modelId)
                put("installedAt", System.currentTimeMillis())
            }.toString()
        )
        createdModelDirs.add(dir)
    }

    @Test
    fun audioLanguageHelpersNormalizeAndFormatBcp47() {
        assertEquals("es", normalizeAudioLanguage("es"))
        assertEquals("es", normalizeAudioLanguage("es-ES"))
        assertEquals("en", normalizeAudioLanguage("en"))
        assertEquals("en", normalizeAudioLanguage("en-US"))
        assertEquals("es-ES", audioLanguageToBcp47("es"))
        assertEquals("en-US", audioLanguageToBcp47("en"))
    }

    @Test
    fun sttAndTtsPersistAndApplyVoiceLanguageIndependentlyOfUiLanguage() {
        val repo = fakeSettingsRepo as RecordingSettingsRepository
        val fakeAndroidStt = FakeStreamingSttEngine()
        val sttVm = SttViewModel(
            application = app,
            androidSttEngineOverride = fakeAndroidStt,
            ioDispatcher = testDispatcher,
            observeCatalogUpdates = false,
            settingsRepoOverride = repo
        )
        val ttsVm = TtsViewModel(
            application = app,
            settingsRepoOverride = repo,
            initializeSystemTts = false,
            observeCatalogUpdates = false,
            mainDispatcher = testDispatcher
        )
        try {
            // UI stays ES while voice language switches to EN
            sttVm.setAudioLanguage("en")
            assertEquals("en", sttVm.currentLanguage.value)
            assertEquals("en", ttsVm.currentLanguage.value)
            assertEquals("es", sttVm.uiLanguage.value)
            assertEquals("es", ttsVm.uiLanguage.value)
            assertEquals(listOf("en"), repo.savedAudioLanguages)

            sttVm.startRecording()
            assertEquals("en", fakeAndroidStt.lastStartedLang)
            sttVm.stopRecordingIfActive()

            // Switch from TTS back to ES and verify STT follows
            ttsVm.setAudioLanguage("es")
            assertEquals("es", ttsVm.currentLanguage.value)
            assertEquals("es", sttVm.currentLanguage.value)
            assertEquals(listOf("en", "es"), repo.savedAudioLanguages)
        } finally {
            sttVm.onCleared()
        }
    }

    @Test
    fun voskAndPiperStatusesOnlyReflectModelForSelectedVoiceLanguage() {
        // Install ONLY the Spanish models
        markModelInstalled(ModelDownloadManager.VOSK)
        markModelInstalled(ModelDownloadManager.PIPER_ES)

        val sttVm = SttViewModel(
            application = app,
            ioDispatcher = testDispatcher,
            observeCatalogUpdates = false,
            settingsRepoOverride = fakeSettingsRepo
        )
        val ttsVm = TtsViewModel(
            application = app,
            settingsRepoOverride = fakeSettingsRepo,
            initializeSystemTts = false,
            observeCatalogUpdates = false,
            mainDispatcher = testDispatcher
        )
        try {
            sttVm.checkModelStatuses()
            ttsVm.checkPiperStatus()
            assertTrue("Vosk ES should be marked installed", sttVm.isVoskDownloaded.value)
            assertTrue("Piper ES should be marked installed", sttVm.isPiperDownloaded.value)

            // Switch voice language to EN -> must NOT report ES models as installed for EN
            sttVm.setAudioLanguage("en")
            ttsVm.checkPiperStatus()
            assertFalse("Vosk EN must be false when only vosk_es is installed", sttVm.isVoskDownloaded.value)
            assertFalse("Piper EN must be false when only piper_es is installed", sttVm.isPiperDownloaded.value)
            assertFalse("Piper TTS isAvailable(en) must be false", ttsVm.piperEngine.isAvailable("en"))
            assertTrue("Piper TTS isAvailable(es) must still be true", ttsVm.piperEngine.isAvailable("es"))
        } finally {
            sttVm.onCleared()
        }
    }

    @Test
    fun imeAndWidgetPassSelectedAudioLanguageAsBcp47ToStartListening() {
        settingsFlow.value = RobinUserSettings(uiLanguage = "en", audioLanguage = "en")

        val imeController = Robolectric.buildService(VoiceInputMethodService::class.java)
        val ime = imeController.get()
        val imeScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val imeCapturedLangs = mutableListOf<String>()
        ime.settingsRepoOverride = fakeSettingsRepo
        ime.serviceScope = imeScope
        ime.recordAudioPermissionOverride = { true }
        ime.editorInfoOverride = { EditorInfo() }
        ime.startListeningOverride = { imeCapturedLangs.add(it) }

        val floatController = Robolectric.buildService(FloatingVoiceService::class.java)
        val widget = floatController.get()
        val widgetScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val widgetCapturedLangs = mutableListOf<String>()
        widget.settingsRepoOverride = fakeSettingsRepo
        widget.serviceScope = widgetScope
        widget.startListeningOverride = { widgetCapturedLangs.add(it) }

        try {
            imeController.create()
            ime.onCreateInputView()
            assertEquals("Tap the microphone to dictate", ime.getStatusTextForTest())
            assertEquals("Recognized text will appear here...", ime.getPreviewTextForTest())

            ime.toggleSpeechRecognition()
            assertEquals(listOf("en-US"), imeCapturedLangs)
            assertEquals("Listening...", ime.getPreviewTextForTest())
            ime.onReadyForSpeech()
            assertEquals("Speak now!", ime.getStatusTextForTest())
            ime.onBeginningOfSpeech()
            assertEquals("Detecting audio...", ime.getStatusTextForTest())
            ime.onEndOfSpeech()
            assertEquals("Processing transcription...", ime.getStatusTextForTest())

            // Switch voice language to ES and verify next listen uses es-ES
            settingsFlow.value = settingsFlow.value.copy(audioLanguage = "es")
            ime.toggleSpeechRecognition() // stop
            ime.toggleSpeechRecognition() // start again
            assertEquals(listOf("en-US", "es-ES"), imeCapturedLangs)

            // Widget checks
            widget.setUiLanguageForTest("en")
            settingsFlow.value = RobinUserSettings(uiLanguage = "en", audioLanguage = "en")
            widget.onBubbleClicked()
            assertEquals(listOf("en-US"), widgetCapturedLangs)
            widget.onReadyForSpeech()
            widget.onBeginningOfSpeech()
            widget.onEndOfSpeech()

            settingsFlow.value = settingsFlow.value.copy(audioLanguage = "es")
            widget.onBubbleClicked() // stop
            widget.onBubbleClicked() // start again
            assertEquals(listOf("en-US", "es-ES"), widgetCapturedLangs)
        } finally {
            imeScope.cancel()
            widgetScope.cancel()
            imeController.destroy()
            floatController.destroy()
        }
    }

    @Test
    fun ttsHandlesDoneErrorStopAndIgnoresStaleUtteranceCallbacks() {
        settingsFlow.value = RobinUserSettings(uiLanguage = "es", audioLanguage = "es")
        val ttsVm = TtsViewModel(
            application = app,
            settingsRepoOverride = fakeSettingsRepo,
            initializeSystemTts = false,
            observeCatalogUpdates = false,
            mainDispatcher = testDispatcher
        )
        val fakeTts = FakeTextToSpeech(app)
        val listener = ttsVm.attachSystemTtsForTest(fakeTts, initialized = true)

        // 1. First utterance starts and finishes normally
        ttsVm.speakText("Hola mundo")
        val id1 = fakeTts.utteranceIds.last()
        assertTrue(ttsVm.isSpeaking.value)
        assertEquals("Hablando...", ttsVm.statusLabel.value)

        listener.onDone(id1)
        assertFalse(ttsVm.isSpeaking.value)
        assertEquals("Inactivo", ttsVm.statusLabel.value)
        assertNull(ttsVm.errorMessage.value)

        // 2. Second utterance starts; stale onDone/onError from id1 MUST be ignored
        ttsVm.speakText("Segundo texto")
        val id2 = fakeTts.utteranceIds.last()
        assertTrue(id2 != id1)
        assertTrue(ttsVm.isSpeaking.value)

        listener.onDone(id1)
        assertTrue("Stale onDone(id1) must not clear active id2", ttsVm.isSpeaking.value)
        assertEquals("Hablando...", ttsVm.statusLabel.value)

        listener.onError(id1, -1)
        assertTrue("Stale onError(id1) must not clear active id2", ttsVm.isSpeaking.value)
        assertNull(ttsVm.errorMessage.value)

        // 3. Error on active utterance reports error and clears speaking state
        listener.onError(id2, -4)
        assertFalse(ttsVm.isSpeaking.value)
        assertEquals("Error TTS", ttsVm.statusLabel.value)
        assertNotNull(ttsVm.errorMessage.value)

        // 4. Stop clears speaking state, status, and error without leaving stale state
        ttsVm.speakText("Tercer texto")
        assertTrue(ttsVm.isSpeaking.value)
        ttsVm.stopSpeaking()
        assertFalse(ttsVm.isSpeaking.value)
        assertEquals("Inactivo", ttsVm.statusLabel.value)
        assertNull(ttsVm.errorMessage.value)
        assertTrue(fakeTts.stopCalls >= 1)

        // 5. LANG_MISSING_DATA, LANG_NOT_SUPPORTED, and speak ERROR surface clear messages
        fakeTts.setLanguageResult = TextToSpeech.LANG_MISSING_DATA
        ttsVm.speakText("Sin datos")
        assertFalse(ttsVm.isSpeaking.value)
        assertTrue(ttsVm.errorMessage.value.orEmpty().contains("datos", ignoreCase = true))

        fakeTts.setLanguageResult = TextToSpeech.LANG_NOT_SUPPORTED
        ttsVm.speakText("No soportado")
        assertFalse(ttsVm.isSpeaking.value)
        assertTrue(ttsVm.errorMessage.value.orEmpty().contains("compatible", ignoreCase = true))

        fakeTts.setLanguageResult = TextToSpeech.LANG_AVAILABLE
        fakeTts.speakResult = TextToSpeech.ERROR
        ttsVm.speakText("Error al hablar")
        assertFalse(ttsVm.isSpeaking.value)
        assertEquals("Error TTS", ttsVm.statusLabel.value)
        assertNotNull(ttsVm.errorMessage.value)
    }

    @Test
    fun speechRecognizerErrors12And13AreClearInSpanishAndEnglish() {
        val es12 = OnDeviceSpeechRecognizerHelper.mapErrorCode(12, "es")
        val en12 = OnDeviceSpeechRecognizerHelper.mapErrorCode(12, "en")
        val es13 = OnDeviceSpeechRecognizerHelper.mapErrorCode(13, "es")
        val en13 = OnDeviceSpeechRecognizerHelper.mapErrorCode(13, "en")

        assertTrue(es12.contains("Vosk") && es12.contains("Whisper"))
        assertTrue(en12.contains("Vosk") && en12.contains("Whisper"))
        assertTrue(es12.contains("compatible", ignoreCase = true))
        assertTrue(en12.contains("supported", ignoreCase = true))

        assertTrue(es13.contains("Vosk") && es13.contains("Whisper"))
        assertTrue(en13.contains("Vosk") && en13.contains("Whisper"))
        assertTrue(es13.contains("descargado", ignoreCase = true))
        assertTrue(en13.contains("downloaded", ignoreCase = true))
    }
}
