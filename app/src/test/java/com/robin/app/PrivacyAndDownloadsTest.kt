package com.robin.app

import android.app.Application
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.text.InputType
import android.view.inputmethod.EditorInfo
import androidx.lifecycle.ViewModelStore
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import com.robin.app.data.AppDatabase
import com.robin.app.data.SettingsRepository
import com.robin.app.data.TranscriptionRepository
import com.robin.app.speech.ModelDownloadManager
import com.robin.app.speech.accessibility.VoiceAccessibilityService
import com.robin.app.speech.floating.FloatingVoiceService
import com.robin.app.speech.ime.VoiceInputMethodService
import com.robin.app.viewmodel.SettingsViewModel
import com.robin.app.viewmodel.SttViewModel
import com.robin.app.viewmodel.TtsViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast
import java.util.concurrent.TimeUnit

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class PrivacyAndDownloadsTest {

    @get:Rule
    val testTimeout = MainThreadTimeoutRule(60, TimeUnit.SECONDS)

    private lateinit var app: RobinApplication
    private lateinit var db: AppDatabase
    private lateinit var transcriptionRepo: TranscriptionRepository
    private lateinit var testDataStore: TestSettingsDataStore
    private lateinit var previousContainer: AppContainer
    private lateinit var settingsRepo: SettingsRepository

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext<Application>() as RobinApplication
        db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        transcriptionRepo = TranscriptionRepository(db.transcriptionDao())
        testDataStore = TestSettingsDataStore()
        settingsRepo = testDataStore.repository
        previousContainer = app.replaceContainerForTest(
            AppContainer(app, settingsRepositoryOverride = settingsRepo)
        )
        runBlocking {
            settingsRepo.setSaveImeFloatingHistory(true)
            settingsRepo.setDownloadWifiOnly(false)
        }
        ShadowToast.reset()
        VoiceAccessibilityService.passwordCheckOverride = null
        ModelDownloadManager.workEnqueuerOverride = null
    }

    @After
    fun tearDown() {
        VoiceAccessibilityService.passwordCheckOverride = null
        ModelDownloadManager.workEnqueuerOverride = null
        shadowOf(android.os.Looper.getMainLooper()).idle()
        db.close()
        app.replaceContainerForTest(previousContainer)
        testDataStore.close()
    }

    private suspend fun awaitItems(expectedCount: Int, timeoutMs: Long = 3000L): Int {
        val start = System.currentTimeMillis()
        while (System.currentTimeMillis() - start < timeoutMs) {
            val count = transcriptionRepo.allTranscriptions.first().size
            if (count == expectedCount) return count
            kotlinx.coroutines.delay(50)
        }
        return transcriptionRepo.allTranscriptions.first().size
    }

    @Test
    fun imeAndFloatingRespectLiveSaveHistorySettingWithoutRecreatingService() = runBlocking {
        // Start with saveImeFloatingHistory = false
        settingsRepo.setSaveImeFloatingHistory(false)

        val imeController = Robolectric.buildService(VoiceInputMethodService::class.java).create()
        val imeService = imeController.get()
        val imeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        imeService.serviceScope = imeScope
        imeService.settingsRepoOverride = settingsRepo
        imeService.transcriptionRepoOverride = transcriptionRepo
        imeService.recordAudioPermissionOverride = { true }
        imeService.editorInfoOverride = {
            EditorInfo().apply { inputType = InputType.TYPE_CLASS_TEXT }
        }

        val floatController = Robolectric.buildService(FloatingVoiceService::class.java)
        val floatService = floatController.get()
        val floatScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        floatService.serviceScope = floatScope
        floatService.settingsRepoOverride = settingsRepo
        floatService.transcriptionRepoOverride = transcriptionRepo

        try {
            // Dictation while disabled -> 0 items saved
            imeService.toggleSpeechRecognition()
            imeService.onFinalResult("Texto IME bloqueado")
            assertEquals(0, awaitItems(expectedCount = 0, timeoutMs = 400))

            VoiceAccessibilityService.passwordCheckOverride = { false }
            floatService.handleCompletedTranscription("Texto widget bloqueado", isPasswordFieldOverride = false)
            assertEquals(0, awaitItems(expectedCount = 0, timeoutMs = 400))

            // Enable setting WITHOUT recreating either service
            settingsRepo.setSaveImeFloatingHistory(true)

            imeService.toggleSpeechRecognition()
            imeService.onFinalResult("Texto IME permitido")
            assertEquals(1, awaitItems(expectedCount = 1))

            floatService.handleCompletedTranscription("Texto widget permitido", isPasswordFieldOverride = false)
            assertEquals(2, awaitItems(expectedCount = 2))

            val saved = transcriptionRepo.allTranscriptions.first()
            assertTrue(saved.any { it.source == "ime" && it.text == "Texto IME permitido" })
            assertTrue(saved.any { it.source == "widget" && it.text == "Texto widget permitido" })
        } finally {
            imeScope.cancel()
            floatScope.cancel()
            imeController.destroy()
        }
    }

    @Test
    fun imePasswordAtStartRemainsProtectedEvenIfSwitchedToNormalFieldBeforeEnd() = runBlocking {
        settingsRepo.setSaveImeFloatingHistory(true)

        val imeController = Robolectric.buildService(VoiceInputMethodService::class.java).create()
        val imeService = imeController.get()
        val imeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        imeService.serviceScope = imeScope
        imeService.settingsRepoOverride = settingsRepo
        imeService.transcriptionRepoOverride = transcriptionRepo
        imeService.recordAudioPermissionOverride = { true }
        imeService.onCreateInputView()

        val passwordInfo = EditorInfo().apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val normalInfo = EditorInfo().apply {
            inputType = InputType.TYPE_CLASS_TEXT
        }

        try {
            var currentInfo: EditorInfo = passwordInfo
            imeService.editorInfoOverride = { currentInfo }

            // Start dictation while focused on password field
            imeService.toggleSpeechRecognition()
            imeService.onPartialResult("MiClaveSecreta123", "MiClaveSecreta123")
            assertFalse(
                "IME preview must not expose text during password session",
                imeService.getPreviewTextForTest().contains("MiClaveSecreta123")
            )

            // Switch focus to a normal text field BEFORE dictation ends
            currentInfo = normalInfo
            imeService.onFinalResult("MiClaveSecreta123")

            // Nothing saved and preview does not show password text
            assertEquals(0, awaitItems(expectedCount = 0, timeoutMs = 400))
            assertFalse(
                "IME preview must not expose final password text after switching fields",
                imeService.getPreviewTextForTest().contains("MiClaveSecreta123")
            )
            assertEquals(
                VoiceInputMethodService.SENSITIVE_PREVIEW_MASK,
                imeService.getPreviewTextForTest()
            )
        } finally {
            imeScope.cancel()
            imeController.destroy()
        }
    }

    @Test
    fun floatingWidgetProtectsPasswordFieldAndMarksNormalClipboardSensitiveWithPlainToast() = runBlocking {
        settingsRepo.setSaveImeFloatingHistory(true)
        val clipboard = app.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.clearPrimaryClip()

        val floatController = Robolectric.buildService(FloatingVoiceService::class.java)
        val floatService = floatController.get()
        val floatScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        floatService.serviceScope = floatScope
        floatService.settingsRepoOverride = settingsRepo
        floatService.transcriptionRepoOverride = transcriptionRepo

        try {
            // 1. Password field: no save, no clipboard, no toast text
            VoiceAccessibilityService.passwordCheckOverride = { true }
            ShadowToast.reset()
            floatService.handleCompletedTranscription("PasswordUltraSecreta")

            assertEquals(0, awaitItems(expectedCount = 0, timeoutMs = 400))
            assertNull("Clipboard must stay empty for password fields", clipboard.primaryClip)
            assertNull("No toast should be shown for password fields", ShadowToast.getTextOfLatestToast())

            // 2. Normal field: toast says ONLY "Copiado" and clipboard is marked sensitive on API 33+
            VoiceAccessibilityService.passwordCheckOverride = { false }
            ShadowToast.reset()
            val secretPhrase = "Hola mundo privado"
            floatService.handleCompletedTranscription(secretPhrase)

            assertEquals(1, awaitItems(expectedCount = 1))
            assertEquals("Copiado", ShadowToast.getTextOfLatestToast())
            val clip = clipboard.primaryClip
            assertEquals(secretPhrase, clip?.getItemAt(0)?.text?.toString())
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                assertTrue(
                    "Clipboard must be marked EXTRA_IS_SENSITIVE on Android 13+",
                    clip?.description?.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE, false) == true
                )
            }
        } finally {
            floatScope.cancel()
        }
    }

    @Test
    fun downloadsFromSttTtsAndSettingsAllRespectWifiOnlySetting() = runBlocking {
        val captured = mutableListOf<Pair<String, OneTimeWorkRequest>>()
        ModelDownloadManager.workEnqueuerOverride = { _, modelId, request ->
            captured.add(modelId to request)
        }

        val vmStore = ViewModelStore()
        val sttVm = SttViewModel(app, observeCatalogUpdates = false)
        val ttsVm = TtsViewModel(app)
        val settingsVm = SettingsViewModel(app)
        vmStore.put("stt", sttVm)
        vmStore.put("tts", ttsVm)
        vmStore.put("settings", settingsVm)

        try {
            suspend fun awaitCaptured(expected: Int) {
                val start = System.currentTimeMillis()
                while (captured.size < expected && System.currentTimeMillis() - start < 3000L) {
                    shadowOf(android.os.Looper.getMainLooper()).idle()
                    kotlinx.coroutines.delay(30)
                }
            }

            // Case 1: wifiOnly = true -> UNMETERED for all three entry points
            settingsRepo.setDownloadWifiOnly(true)
            captured.clear()

            sttVm.downloadModel("vosk_es")
            ttsVm.downloadPiperModel("piper_es")
            settingsVm.downloadModel("whisper_tiny")
            awaitCaptured(3)

            assertEquals(3, captured.size)
            captured.forEach { (modelId, req) ->
                assertEquals(
                    "Expected UNMETERED constraint for $modelId when downloadWifiOnly=true",
                    NetworkType.UNMETERED,
                    req.workSpec.constraints.requiredNetworkType
                )
            }

            // Case 2: wifiOnly = false -> CONNECTED for all three entry points
            settingsRepo.setDownloadWifiOnly(false)
            captured.clear()

            sttVm.downloadModel("vosk_es")
            ttsVm.downloadPiperModel("piper_es")
            settingsVm.downloadModel("whisper_tiny")
            awaitCaptured(3)

            assertEquals(3, captured.size)
            captured.forEach { (modelId, req) ->
                assertEquals(
                    "Expected CONNECTED constraint for $modelId when downloadWifiOnly=false",
                    NetworkType.CONNECTED,
                    req.workSpec.constraints.requiredNetworkType
                )
            }
        } finally {
            vmStore.clear()
        }
    }

    @Test
    fun downloadDefaultsToUnmeteredWhenSettingsRepositoryThrows() = runBlocking {
        var capturedRequest: OneTimeWorkRequest? = null
        ModelDownloadManager.workEnqueuerOverride = { _, _, request ->
            capturedRequest = request
        }

        val failingRepo = object : SettingsRepository(testDataStore.dataStore) {
            override val userSettingsFlow = kotlinx.coroutines.flow.flow<com.robin.app.data.RobinUserSettings> {
                throw IllegalStateException("Simulated DataStore read failure")
            }
        }

        val wifiOnlyUsed = ModelDownloadManager.enqueueDownloadRespectingSettings(
            context = app,
            modelId = "vosk_es",
            settingsRepository = failingRepo
        )

        assertTrue("Expected fail-closed wifiOnly=true when SettingsRepository throws", wifiOnlyUsed)
        assertEquals(
            "Expected UNMETERED constraint when SettingsRepository throws",
            NetworkType.UNMETERED,
            capturedRequest?.workSpec?.constraints?.requiredNetworkType
        )
    }
}
