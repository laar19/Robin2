package com.robin.app

import android.app.Application
import android.content.ClipboardManager
import android.content.Context
import android.text.InputType
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.robin.app.data.AppDatabase
import com.robin.app.data.RobinUserSettings
import com.robin.app.data.SettingsRepository
import com.robin.app.data.TranscriptionRepository
import com.robin.app.speech.accessibility.VoiceAccessibilityService
import com.robin.app.speech.floating.FloatingVoiceService
import com.robin.app.speech.ime.VoiceInputMethodService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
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
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSettings
import org.robolectric.shadows.ShadowToast
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ImeAndAccessibilityFixesTest {

    @get:Rule
    val testTimeout = MainThreadTimeoutRule(60, TimeUnit.SECONDS)

    private lateinit var app: RobinApplication
    private lateinit var db: AppDatabase
    private lateinit var transcriptionRepo: TranscriptionRepository
    private lateinit var testDataStore: TestSettingsDataStore
    private lateinit var uiSettingsFlow: MutableStateFlow<RobinUserSettings>
    private lateinit var fakeSettingsRepo: SettingsRepository
    private lateinit var previousContainer: AppContainer

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext<Application>() as RobinApplication
        db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        transcriptionRepo = TranscriptionRepository(db.transcriptionDao())
        testDataStore = TestSettingsDataStore()
        uiSettingsFlow = MutableStateFlow(RobinUserSettings(uiLanguage = "es"))
        fakeSettingsRepo = object : SettingsRepository(app) {
            override val userSettingsFlow: Flow<RobinUserSettings> = uiSettingsFlow
        }
        previousContainer = app.replaceContainerForTest(
            AppContainer(app, settingsRepositoryOverride = testDataStore.repository)
        )
        VoiceAccessibilityService.passwordCheckOverride = null
        ShadowToast.reset()
    }

    @After
    fun tearDown() {
        VoiceAccessibilityService.passwordCheckOverride = null
        ShadowSettings.setCanDrawOverlays(false)
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        db.close()
        app.replaceContainerForTest(previousContainer)
        testDataStore.close()
    }

    /**
     * Minimal fake InputConnection backed by a real StringBuilder + composing range
     * matching Android's commitText / setComposingText / finishComposingText contract.
     */
    private class FakeInputConnection(
        initialText: String = "",
        context: Context
    ) : BaseInputConnection(EditText(context), true) {
        val buffer = StringBuilder(initialText)
        var cursor: Int = initialText.length
        var composingStart: Int = -1
        var composingEnd: Int = -1
        var setComposingCalls = 0
        var commitCalls = 0
        var finishComposingCalls = 0

        val text: String get() = buffer.toString()

        override fun setComposingText(text: CharSequence?, newCursorPosition: Int): Boolean {
            setComposingCalls++
            val t = text?.toString() ?: ""
            if (composingStart >= 0 && composingEnd >= composingStart) {
                buffer.replace(composingStart, composingEnd, t)
                composingEnd = composingStart + t.length
                cursor = composingEnd
            } else {
                composingStart = cursor
                buffer.insert(cursor, t)
                composingEnd = composingStart + t.length
                cursor = composingEnd
            }
            if (t.isEmpty()) {
                composingStart = -1
                composingEnd = -1
            }
            return true
        }

        override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
            commitCalls++
            val t = text?.toString() ?: ""
            if (composingStart >= 0 && composingEnd >= composingStart) {
                buffer.replace(composingStart, composingEnd, t)
                cursor = composingStart + t.length
                composingStart = -1
                composingEnd = -1
            } else {
                buffer.insert(cursor, t)
                cursor += t.length
            }
            return true
        }

        override fun finishComposingText(): Boolean {
            finishComposingCalls++
            composingStart = -1
            composingEnd = -1
            return true
        }

        override fun getTextBeforeCursor(n: Int, flags: Int): CharSequence {
            if (n <= 0 || cursor <= 0) return ""
            val start = (cursor - n).coerceAtLeast(0)
            return buffer.substring(start, cursor)
        }

        override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
            val delStart = (cursor - beforeLength.coerceAtLeast(0)).coerceAtLeast(0)
            val delEnd = (cursor + afterLength.coerceAtLeast(0)).coerceAtMost(buffer.length)
            buffer.delete(delStart, delEnd)
            cursor = delStart
            if (composingStart >= delStart) {
                composingStart = -1
                composingEnd = -1
            }
            return true
        }
    }

    private fun buildIme(
        editorInfoProvider: () -> EditorInfo?,
        icProvider: () -> FakeInputConnection?
    ): Pair<org.robolectric.android.controller.ServiceController<VoiceInputMethodService>, CoroutineScope> {
        val controller = Robolectric.buildService(VoiceInputMethodService::class.java)
        val ime = controller.get()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        ime.settingsRepoOverride = fakeSettingsRepo
        ime.serviceScope = scope
        ime.transcriptionRepoOverride = transcriptionRepo
        ime.recordAudioPermissionOverride = { true }
        ime.editorInfoOverride = editorInfoProvider
        ime.inputConnectionOverride = icProvider
        controller.create()
        ime.onCreateInputView()
        return controller to scope
    }

    @Test
    fun imePartialThenFinalReplacesComposingTextWithoutDuplication() {
        val field = EditorInfo().apply { fieldId = 1; inputType = InputType.TYPE_CLASS_TEXT }
        val ic = FakeInputConnection(context = app)
        val (controller, scope) = buildIme({ field }, { ic })
        val ime = controller.get()
        try {
            ime.toggleSpeechRecognition()
            ime.onPartialResult("hola mun", "hola mun")
            assertEquals("hola mun", ic.text)

            ime.onFinalResult("hola mundo")
            assertEquals("hola mundo ", ic.text)
            assertEquals(-1, ic.composingStart)
        } finally {
            scope.cancel()
            controller.destroy()
        }
    }

    @Test
    fun imeFinalWithoutPartialsCommitsFullText() {
        val field = EditorInfo().apply { fieldId = 2; inputType = InputType.TYPE_CLASS_TEXT }
        val ic = FakeInputConnection(context = app)
        val (controller, scope) = buildIme({ field }, { ic })
        val ime = controller.get()
        try {
            ime.toggleSpeechRecognition()
            ime.onFinalResult("hola mundo")
            assertEquals("hola mundo ", ic.text)
            assertEquals(0, ic.setComposingCalls)
            assertEquals(1, ic.commitCalls)
        } finally {
            scope.cancel()
            controller.destroy()
        }
    }

    @Test
    fun imeErrorWithFallbackTextReplacesPartialWithoutDuplication() {
        val field = EditorInfo().apply { fieldId = 3; inputType = InputType.TYPE_CLASS_TEXT }
        val ic = FakeInputConnection(context = app)
        val (controller, scope) = buildIme({ field }, { ic })
        val ime = controller.get()
        try {
            ime.toggleSpeechRecognition()
            ime.onPartialResult("hola mun", "hola mun")
            ime.onError(7, "No match", "hola mundo")
            assertEquals("hola mundo ", ic.text)
            assertEquals(-1, ic.composingStart)
        } finally {
            scope.cancel()
            controller.destroy()
        }
    }

    @Test
    fun imeEmptyFinalAndErrorClearOnlyOwnComposingWithoutErasingExistingText() {
        val field = EditorInfo().apply { fieldId = 4; inputType = InputType.TYPE_CLASS_TEXT }
        val ic = FakeInputConnection(initialText = "Previo ", context = app)
        val (controller, scope) = buildIme({ field }, { ic })
        val ime = controller.get()
        try {
            // Case 1: partial existed, then empty final -> partial removed, user text kept
            ime.toggleSpeechRecognition()
            ime.onPartialResult("medio dictado", "medio dictado")
            assertEquals("Previo medio dictado", ic.text)
            ime.onFinalResult("")
            assertEquals("Previo ", ic.text)
            assertEquals(-1, ic.composingStart)

            // Case 2: no partial, then empty error -> user text untouched
            ime.toggleSpeechRecognition()
            ime.onError(7, "Sin coincidencias", "")
            assertEquals("Previo ", ic.text)
            assertEquals(0, ic.commitCalls)
        } finally {
            scope.cancel()
            controller.destroy()
        }
    }

    @Test
    fun imeFieldChangeBlocksInsertionIntoNewNormalOrPasswordFieldAndWarns() {
        val fieldA = EditorInfo().apply { fieldId = 10; inputType = InputType.TYPE_CLASS_TEXT }
        val fieldB = EditorInfo().apply { fieldId = 20; inputType = InputType.TYPE_CLASS_TEXT }
        val passwordField = EditorInfo().apply {
            fieldId = 30
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val icA = FakeInputConnection(context = app)
        val icB = FakeInputConnection(context = app)
        val icPassword = FakeInputConnection(context = app)

        var currentField = fieldA
        var currentIc = icA
        val (controller, scope) = buildIme({ currentField }, { currentIc })
        val ime = controller.get()
        try {
            // Normal A -> Normal B
            ime.toggleSpeechRecognition()
            ime.onPartialResult("hola", "hola")
            currentField = fieldB
            currentIc = icB
            ime.onStartInput(fieldB, restarting = false)
            ime.onFinalResult("hola mundo")

            assertEquals("", icB.text)
            assertEquals(0, icB.commitCalls)
            assertEquals(VoiceInputMethodService.FIELD_CHANGED_WARNING, ime.getStatusTextForTest())

            // Normal A -> Password field (never inject into password field!)
            currentField = fieldA
            currentIc = icA
            uiSettingsFlow.value = uiSettingsFlow.value.copy(uiLanguage = "en")
            ime.setUiLanguageForTest("en")
            ime.toggleSpeechRecognition()
            currentField = passwordField
            currentIc = icPassword
            ime.onFinalResult("secreto accidental")

            assertEquals("", icPassword.text)
            assertEquals(0, icPassword.commitCalls)
            assertEquals("Field changed: text not inserted", ime.getStatusTextForTest())
        } finally {
            scope.cancel()
            controller.destroy()
        }
    }

    @Test
    fun imeRestartOnSameFieldInsertsFinalOnceWithoutDuplicationOrLoss() {
        val field = EditorInfo().apply {
            packageName = "com.example.chat"
            fieldId = 42
            inputType = InputType.TYPE_CLASS_TEXT
        }
        val restartedSameField = EditorInfo().apply {
            packageName = "com.example.chat"
            fieldId = 42
            inputType = InputType.TYPE_CLASS_TEXT
        }
        val ic1 = FakeInputConnection(context = app)
        var currentField = field
        var currentIc = ic1
        val (controller, scope) = buildIme({ currentField }, { currentIc })
        val ime = controller.get()
        try {
            // Case 1: App restarts same field and drops composing text -> final inserted once
            ime.toggleSpeechRecognition()
            ime.onPartialResult("hola mun", "hola mun")
            assertEquals("hola mun", ic1.text)

            val ic2Dropped = FakeInputConnection(initialText = "", context = app)
            currentField = restartedSameField
            currentIc = ic2Dropped
            ime.onStartInput(restartedSameField, restarting = true)
            ime.onFinalResult("hola mundo")
            assertEquals("hola mundo ", ic2Dropped.text)

            // Case 2: App restarts same field and confirms partial text -> suffix only, no duplication
            val ic3 = FakeInputConnection(context = app)
            currentField = field
            currentIc = ic3
            ime.toggleSpeechRecognition()
            ime.onPartialResult("hola mun", "hola mun")

            val ic4Confirmed = FakeInputConnection(initialText = "hola mun", context = app)
            currentField = restartedSameField
            currentIc = ic4Confirmed
            ime.onStartInput(restartedSameField, restarting = true)
            ime.onFinalResult("hola mundo")
            assertEquals("hola mundo ", ic4Confirmed.text)

            // Case 3: App restarts same field, confirms partial, final text corrects earlier word
            val ic5 = FakeInputConnection(context = app)
            currentField = field
            currentIc = ic5
            ime.toggleSpeechRecognition()
            ime.onPartialResult("hola mun", "hola mun")

            val ic6Confirmed = FakeInputConnection(initialText = "hola mun", context = app)
            currentField = restartedSameField
            currentIc = ic6Confirmed
            ime.onStartInput(restartedSameField, restarting = true)
            ime.onFinalResult("ola mundo")
            assertEquals("ola mundo ", ic6Confirmed.text)
        } finally {
            scope.cancel()
            controller.destroy()
        }
    }

    @Test
    fun imeRestartChangingFieldToPasswordOrDifferentFieldBlocksInsertion() {
        val normalField = EditorInfo().apply {
            packageName = "com.example.app"
            fieldId = 7
            inputType = InputType.TYPE_CLASS_TEXT
        }
        val passwordOnSameId = EditorInfo().apply {
            packageName = "com.example.app"
            fieldId = 7
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val otherField = EditorInfo().apply {
            packageName = "com.example.app"
            fieldId = 8
            inputType = InputType.TYPE_CLASS_TEXT
        }
        val ic1 = FakeInputConnection(context = app)
        val icPassword = FakeInputConnection(context = app)
        val icOther = FakeInputConnection(context = app)

        var currentField = normalField
        var currentIc = ic1
        val (controller, scope) = buildIme({ currentField }, { currentIc })
        val ime = controller.get()
        try {
            // Restart turning field into password -> must NOT insert and warns in ES
            uiSettingsFlow.value = uiSettingsFlow.value.copy(uiLanguage = "es")
            ime.setUiLanguageForTest("es")
            ime.toggleSpeechRecognition()
            currentField = passwordOnSameId
            currentIc = icPassword
            ime.onStartInput(passwordOnSameId, restarting = true)
            ime.onFinalResult("clave secreta")

            assertEquals("", icPassword.text)
            assertEquals(0, icPassword.commitCalls)
            assertEquals("Cambiaste de campo: texto no insertado", ime.getStatusTextForTest())

            // Restart with different fieldId -> must NOT insert and warns in EN
            currentField = normalField
            currentIc = ic1
            uiSettingsFlow.value = uiSettingsFlow.value.copy(uiLanguage = "en")
            ime.setUiLanguageForTest("en")
            ime.toggleSpeechRecognition()
            currentField = otherField
            currentIc = icOther
            ime.onStartInput(otherField, restarting = true)
            ime.onFinalResult("otro campo")

            assertEquals("", icOther.text)
            assertEquals(0, icOther.commitCalls)
            assertEquals("Field changed: text not inserted", ime.getStatusTextForTest())
        } finally {
            scope.cancel()
            controller.destroy()
        }
    }

    @Test
    fun imeSpeechCallbacksDoNotCrashBeforeViewCreated() {
        val controller = Robolectric.buildService(VoiceInputMethodService::class.java).create()
        val ime = controller.get()
        try {
            ime.onReadyForSpeech()
            ime.onBeginningOfSpeech()
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun accessibilityComputeInjectionResultHandlesHintCursorSelectionAndUnknownCursor() {
        // 1. Empty field with isShowingHintText = true
        val hintFlag = VoiceAccessibilityService.computeInjectionResult(
            rawText = "Escribe un mensaje",
            hintText = "Escribe un mensaje",
            isShowingHintText = true,
            selectionStart = 0,
            selectionEnd = 0,
            dictatedText = "Hola"
        )
        assertEquals("Hola", hintFlag.text)
        assertEquals(4, hintFlag.cursorPosition)

        // 2. Empty field where isShowingHintText = false (API < 26) and raw == hintText
        val hintEqual = VoiceAccessibilityService.computeInjectionResult(
            rawText = "Buscar...",
            hintText = "Buscar...",
            isShowingHintText = false,
            selectionStart = 0,
            selectionEnd = 0,
            dictatedText = "tiempo"
        )
        assertEquals("tiempo", hintEqual.text)
        assertEquals(6, hintEqual.cursorPosition)

        // 3. Cursor in the middle of existing text
        val midCursor = VoiceAccessibilityService.computeInjectionResult(
            rawText = "Hola mundo",
            hintText = "Mensaje",
            isShowingHintText = false,
            selectionStart = 4,
            selectionEnd = 4,
            dictatedText = "hermoso"
        )
        assertEquals("Hola hermoso mundo", midCursor.text)
        assertEquals(12, midCursor.cursorPosition)

        val midCursorAfterSpace = VoiceAccessibilityService.computeInjectionResult(
            rawText = "Hola mundo",
            hintText = "Mensaje",
            isShowingHintText = false,
            selectionStart = 5,
            selectionEnd = 5,
            dictatedText = "gran"
        )
        assertEquals("Hola gran mundo", midCursorAfterSpace.text)
        assertEquals(9, midCursorAfterSpace.cursorPosition)

        // 4. Replace active selection (forward and reversed)
        val replaceSel = VoiceAccessibilityService.computeInjectionResult(
            rawText = "Hola viejo mundo",
            hintText = null,
            isShowingHintText = false,
            selectionStart = 5,
            selectionEnd = 10,
            dictatedText = "nuevo"
        )
        assertEquals("Hola nuevo mundo", replaceSel.text)
        assertEquals(10, replaceSel.cursorPosition)

        val replaceReversed = VoiceAccessibilityService.computeInjectionResult(
            rawText = "Hola viejo mundo",
            hintText = null,
            isShowingHintText = false,
            selectionStart = 10,
            selectionEnd = 5,
            dictatedText = "nuevo"
        )
        assertEquals("Hola nuevo mundo", replaceReversed.text)
        assertEquals(10, replaceReversed.cursorPosition)

        // 5. Unknown cursor (-1, -1) appends at end
        val unknownCursor = VoiceAccessibilityService.computeInjectionResult(
            rawText = "Hola",
            hintText = "Mensaje",
            isShowingHintText = false,
            selectionStart = -1,
            selectionEnd = -1,
            dictatedText = "mundo"
        )
        assertEquals("Hola mundo", unknownCursor.text)
        assertEquals(10, unknownCursor.cursorPosition)
    }

    @Test
    fun floatingWidgetShowsPasswordBlockedMessageWithoutClipboardToastOrHistory() = runBlocking {
        org.robolectric.Shadows.shadowOf(app).grantPermissions(android.Manifest.permission.RECORD_AUDIO)
        ShadowSettings.setCanDrawOverlays(true)
        val clipboard = app.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.clearPrimaryClip()

        val controller = Robolectric.buildService(FloatingVoiceService::class.java)
        val service = controller.get()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        service.settingsRepoOverride = fakeSettingsRepo
        service.serviceScope = scope
        service.transcriptionRepoOverride = transcriptionRepo

        try {
            controller.create()
            VoiceAccessibilityService.passwordCheckOverride = { true }

            // ES message
            uiSettingsFlow.value = uiSettingsFlow.value.copy(uiLanguage = "es")
            service.setUiLanguageForTest("es")
            ShadowToast.reset()
            service.onFinalResult("ClaveUltraSecreta")

            assertEquals("Campo de contraseña: no se guardó ni se copió", service.getStatusTextForTest())
            assertFalse(service.getStatusTextForTest().contains("completada"))
            assertEquals(FloatingVoiceService.SENSITIVE_PREVIEW_MASK, service.getLiveTextForTest())
            assertNull(clipboard.primaryClip)
            assertNull(ShadowToast.getTextOfLatestToast())

            // EN message
            uiSettingsFlow.value = uiSettingsFlow.value.copy(uiLanguage = "en")
            service.setUiLanguageForTest("en")
            ShadowToast.reset()
            service.onFinalResult("AnotherSecret")

            assertEquals("Password field: not saved or copied", service.getStatusTextForTest())
            assertNull(clipboard.primaryClip)
            assertNull(ShadowToast.getTextOfLatestToast())

            delay(250)
            assertTrue(transcriptionRepo.allTranscriptions.first().isEmpty())
        } finally {
            scope.cancel()
            controller.destroy()
        }
    }

    @Test
    fun floatingWidgetSpeechCallbacksDoNotCrashWhenStatusTextUninitialized() {
        ShadowSettings.setCanDrawOverlays(false)
        val controller = Robolectric.buildService(FloatingVoiceService::class.java)
        val service = controller.get()
        service.onReadyForSpeech()
        service.onBeginningOfSpeech()
    }
}
