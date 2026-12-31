package com.robin.app

import android.app.Application
import android.content.Context
import android.view.inputmethod.EditorInfo
import androidx.test.core.app.ApplicationProvider
import com.robin.app.data.RobinUserSettings
import com.robin.app.data.SettingsRepository
import com.robin.app.speech.ModelDownloadManager
import com.robin.app.speech.floating.FloatingVoiceService
import com.robin.app.speech.ime.VoiceInputMethodService
import com.robin.app.tts.PiperEngine
import com.robin.app.viewmodel.TtsViewModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class VoiceSessionSafetyTest {

    private lateinit var app: RobinApplication
    private val createdModelDirs = mutableListOf<File>()

    private class DeferredSettingsRepository(
        context: Context,
        private val nextSettings: () -> CompletableDeferred<RobinUserSettings>
    ) : SettingsRepository(context) {
        override val userSettingsFlow: Flow<RobinUserSettings> = flow {
            emit(nextSettings().await())
        }
    }

    private class FlowSettingsRepository(
        context: Context,
        val state: MutableStateFlow<RobinUserSettings>
    ) : SettingsRepository(context) {
        override val userSettingsFlow: Flow<RobinUserSettings> = state
    }

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext<Application>() as RobinApplication
    }

    @After
    fun tearDown() {
        createdModelDirs.forEach { it.deleteRecursively() }
        createdModelDirs.clear()
        shadowOf(android.os.Looper.getMainLooper()).idle()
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
    fun imeStopBeforeSettingsArriveDoesNotOpenMicrophone() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val pending = CompletableDeferred<RobinUserSettings>()
        val controller = Robolectric.buildService(VoiceInputMethodService::class.java)
        val ime = controller.get()
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val started = mutableListOf<String>()

        ime.settingsRepoOverride = DeferredSettingsRepository(app) { pending }
        ime.serviceScope = scope
        ime.mainDispatcher = dispatcher
        ime.recordAudioPermissionOverride = { true }
        ime.editorInfoOverride = { EditorInfo() }
        ime.startListeningOverride = { started.add(it) }

        try {
            controller.create()
            ime.onCreateInputView()

            ime.toggleSpeechRecognition() // start (awaits settings)
            ime.toggleSpeechRecognition() // stop before settings arrive
            pending.complete(RobinUserSettings(uiLanguage = "en", audioLanguage = "en"))
            advanceUntilIdle()

            assertTrue("Microphone must NOT open after stop: $started", started.isEmpty())
        } finally {
            scope.cancel()
            controller.destroy()
        }
    }

    @Test
    fun imeHideBeforeSettingsArriveDoesNotOpenMicrophone() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val pending = CompletableDeferred<RobinUserSettings>()
        val controller = Robolectric.buildService(VoiceInputMethodService::class.java)
        val ime = controller.get()
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val started = mutableListOf<String>()

        ime.settingsRepoOverride = DeferredSettingsRepository(app) { pending }
        ime.serviceScope = scope
        ime.mainDispatcher = dispatcher
        ime.recordAudioPermissionOverride = { true }
        ime.editorInfoOverride = { EditorInfo() }
        ime.startListeningOverride = { started.add(it) }

        try {
            controller.create()
            ime.onCreateInputView()

            ime.toggleSpeechRecognition() // start (awaits settings)
            ime.onFinishInputView(finishingInput = true) // hide keyboard before settings arrive
            pending.complete(RobinUserSettings(uiLanguage = "en", audioLanguage = "en"))
            advanceUntilIdle()

            assertTrue("Microphone must NOT open after onFinishInputView: $started", started.isEmpty())
        } finally {
            scope.cancel()
            controller.destroy()
        }
    }

    @Test
    fun imeDestroyBeforeSettingsArriveDoesNotOpenMicrophone() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val pending = CompletableDeferred<RobinUserSettings>()
        val controller = Robolectric.buildService(VoiceInputMethodService::class.java)
        val ime = controller.get()
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val started = mutableListOf<String>()

        ime.settingsRepoOverride = DeferredSettingsRepository(app) { pending }
        ime.serviceScope = scope
        ime.mainDispatcher = dispatcher
        ime.recordAudioPermissionOverride = { true }
        ime.editorInfoOverride = { EditorInfo() }
        ime.startListeningOverride = { started.add(it) }

        controller.create()
        ime.onCreateInputView()
        ime.toggleSpeechRecognition()
        controller.destroy()

        pending.complete(RobinUserSettings(uiLanguage = "en", audioLanguage = "en"))
        advanceUntilIdle()

        assertTrue("Microphone must NOT open after onDestroy: $started", started.isEmpty())
    }

    @Test
    fun widgetStopAndDestroyBeforeSettingsArriveDoNotOpenMicrophone() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)

        // Case 1: Stop before settings arrive
        val pendingStop = CompletableDeferred<RobinUserSettings>()
        val stopController = Robolectric.buildService(FloatingVoiceService::class.java)
        val stopWidget = stopController.get()
        val stopScope = CoroutineScope(SupervisorJob() + dispatcher)
        val stopStarted = mutableListOf<String>()
        stopWidget.settingsRepoOverride = DeferredSettingsRepository(app) { pendingStop }
        stopWidget.serviceScope = stopScope
        stopWidget.mainDispatcher = dispatcher
        stopWidget.startListeningOverride = { stopStarted.add(it) }

        try {
            stopWidget.onBubbleClicked() // start
            stopWidget.onBubbleClicked() // stop before settings arrive
            pendingStop.complete(RobinUserSettings(uiLanguage = "en", audioLanguage = "en"))
            advanceUntilIdle()
            assertTrue("Widget must NOT open mic after stop: $stopStarted", stopStarted.isEmpty())
        } finally {
            stopScope.cancel()
            stopController.destroy()
        }

        // Case 2: Destroy before settings arrive
        val pendingDestroy = CompletableDeferred<RobinUserSettings>()
        val destroyController = Robolectric.buildService(FloatingVoiceService::class.java)
        val destroyWidget = destroyController.get()
        val destroyScope = CoroutineScope(SupervisorJob() + dispatcher)
        val destroyStarted = mutableListOf<String>()
        destroyWidget.settingsRepoOverride = DeferredSettingsRepository(app) { pendingDestroy }
        destroyWidget.serviceScope = destroyScope
        destroyWidget.mainDispatcher = dispatcher
        destroyWidget.startListeningOverride = { destroyStarted.add(it) }

        destroyWidget.onBubbleClicked() // start
        destroyController.destroy()
        pendingDestroy.complete(RobinUserSettings(uiLanguage = "en", audioLanguage = "en"))
        advanceUntilIdle()

        assertTrue("Widget must NOT open mic after onDestroy: $destroyStarted", destroyStarted.isEmpty())
    }

    @Test
    fun imeQuickStartStopStartOpensMicrophoneOnlyOnceWithLatestLanguage() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val queue = ArrayDeque<CompletableDeferred<RobinUserSettings>>()
        val dCreate = CompletableDeferred<RobinUserSettings>()
        val d1 = CompletableDeferred<RobinUserSettings>()
        val d2 = CompletableDeferred<RobinUserSettings>()
        queue.addAll(listOf(dCreate, d1, d2))

        val controller = Robolectric.buildService(VoiceInputMethodService::class.java)
        val ime = controller.get()
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val started = mutableListOf<String>()

        ime.settingsRepoOverride = DeferredSettingsRepository(app) {
            queue.removeFirstOrNull() ?: CompletableDeferred(RobinUserSettings(uiLanguage = "en", audioLanguage = "en"))
        }
        ime.serviceScope = scope
        ime.mainDispatcher = dispatcher
        ime.recordAudioPermissionOverride = { true }
        ime.editorInfoOverride = { EditorInfo() }
        ime.startListeningOverride = { started.add(it) }

        try {
            controller.create()
            ime.onCreateInputView()
            testScheduler.runCurrent() // onCreate claims dCreate
            dCreate.complete(RobinUserSettings(uiLanguage = "es", audioLanguage = "es"))
            testScheduler.runCurrent()

            ime.toggleSpeechRecognition() // start #1 (es)
            testScheduler.runCurrent() // start #1 claims d1
            ime.toggleSpeechRecognition() // stop (cancels start #1)
            ime.toggleSpeechRecognition() // start #2 (en)
            testScheduler.runCurrent() // start #2 claims d2

            d1.complete(RobinUserSettings(uiLanguage = "es", audioLanguage = "es"))
            d2.complete(RobinUserSettings(uiLanguage = "en", audioLanguage = "en"))
            advanceUntilIdle()

            assertEquals("Only the latest listen session must open the mic", listOf("en-US"), started)
        } finally {
            scope.cancel()
            controller.destroy()
        }
    }

    @Test
    fun imeCreatedBeforeSettingsLoadedUpdatesStaticLabelsAndSpaceButtonToEnglish() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val pending = CompletableDeferred<RobinUserSettings>()
        val controller = Robolectric.buildService(VoiceInputMethodService::class.java)
        val ime = controller.get()
        val scope = CoroutineScope(SupervisorJob() + dispatcher)

        ime.settingsRepoOverride = DeferredSettingsRepository(app) { pending }
        ime.serviceScope = scope
        ime.mainDispatcher = dispatcher

        try {
            controller.create()
            ime.onCreateInputView()

            // Before settings arrive, views exist with default cached language
            pending.complete(RobinUserSettings(uiLanguage = "en", audioLanguage = "en"))
            advanceUntilIdle()

            assertEquals("Robin Voice Offline", ime.getAppLabelForTest())
            assertEquals("SPACE", ime.getSpaceLabelForTest())
            assertEquals("Tap the microphone to dictate", ime.getStatusTextForTest())
            assertEquals("Recognized text will appear here...", ime.getPreviewTextForTest())
        } finally {
            scope.cancel()
            controller.destroy()
        }
    }

    @Test
    fun cancelledPiperReadingDoesNotAlterNewReadingStatus() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            markModelInstalled(ModelDownloadManager.PIPER_ES)

            val settingsFlow = MutableStateFlow(
                RobinUserSettings(uiLanguage = "es", audioLanguage = "es", defaultTtsEngine = "piper")
            )
            val settingsRepo = FlowSettingsRepository(app, settingsFlow)
            val piperEngine = PiperEngine(app)
            val firstSynthStarted = CompletableDeferred<Unit>()
            val secondSynthStarted = CompletableDeferred<Unit>()
            val firstSynthGate = CompletableDeferred<PiperEngine.SynthesisResult>()
            val secondSynthGate = CompletableDeferred<PiperEngine.SynthesisResult>()
            var callCount = 0

            piperEngine.synthesizerOverride = { _, _, _ ->
                callCount++
                if (callCount == 1) {
                    firstSynthStarted.complete(Unit)
                    firstSynthGate.await()
                } else {
                    secondSynthStarted.complete(Unit)
                    secondSynthGate.await()
                }
            }
            var playedCount = 0
            piperEngine.audioPlayerOverride = { _, _ -> playedCount++ }

            val ttsVm = TtsViewModel(
                application = app,
                settingsRepoOverride = settingsRepo,
                piperEngineOverride = piperEngine,
                initializeSystemTts = false,
                observeCatalogUpdates = false,
                mainDispatcher = dispatcher
            )

            // Start first Piper reading (suspends in synthesis)
            ttsVm.speakText("Primera lectura")
            firstSynthStarted.await()
            assertEquals("Generando...", ttsVm.statusLabel.value)

            // Start second Piper reading while first is still generating
            ttsVm.speakText("Segunda lectura")
            secondSynthStarted.await()
            advanceUntilIdle()

            // First reading cancellation MUST NOT reset status to Inactivo
            assertEquals("Generando...", ttsVm.statusLabel.value)
            assertFalse(playedCount > 0)

            // Stop while second is generating -> completing second must NOT play audio
            ttsVm.stopSpeaking()
            assertEquals("Inactivo", ttsVm.statusLabel.value)
            secondSynthGate.complete(
                PiperEngine.SynthesisResult(FloatArray(16) { 0.1f }, 16000) { false }
            )
            advanceUntilIdle()
            assertEquals(0, playedCount)
            assertEquals("Inactivo", ttsVm.statusLabel.value)
        } finally {
            Dispatchers.resetMain()
        }
    }
}
