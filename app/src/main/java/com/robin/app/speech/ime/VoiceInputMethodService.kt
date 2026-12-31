package com.robin.app.speech.ime

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.inputmethodservice.InputMethodService
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.text.InputType
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.robin.app.MainActivity
import com.robin.app.RobinApplication
import com.robin.app.data.SettingsRepository
import com.robin.app.data.TranscriptionItem
import com.robin.app.data.TranscriptionRepository
import com.robin.app.speech.OnDeviceSpeechRecognizerHelper
import com.robin.app.ui.navigation.Screen
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Custom InputMethodService (IME) that brings offline on-device voice dictation
 * to any app across the Android system.
 */
class VoiceInputMethodService : InputMethodService(), OnDeviceSpeechRecognizerHelper.Listener {

    companion object {
        internal const val SENSITIVE_PREVIEW_MASK = "Campo sensible (oculto)"
        internal const val FIELD_CHANGED_WARNING = "Cambiaste de campo: texto no insertado"

        internal fun fieldChangedWarning(uiLanguage: String): String =
            if (uiLanguage == "en") {
                "Field changed: text not inserted"
            } else {
                FIELD_CHANGED_WARNING
            }

        internal fun micPermissionRequiredMessage(uiLanguage: String): String =
            if (uiLanguage == "en") {
                "Microphone permission is required to dictate. Open Robin to grant it."
            } else {
                "Se requiere permiso de micrófono para dictar. Abre Robin para concederlo."
            }

        internal fun micPermissionButtonLabel(uiLanguage: String): String =
            if (uiLanguage == "en") "Open Robin to grant permission" else "Abrir Robin para conceder permiso"

        fun isSensitiveEditorInfo(editorInfo: EditorInfo?): Boolean {
            if (editorInfo == null) return false
            val inputType = editorInfo.inputType
            val variation = inputType and InputType.TYPE_MASK_VARIATION
            val isPassword = (inputType and InputType.TYPE_MASK_CLASS) == InputType.TYPE_CLASS_TEXT &&
                (variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                    variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD ||
                    variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD)
            val isNumberPassword = (inputType and InputType.TYPE_MASK_CLASS) == InputType.TYPE_CLASS_NUMBER &&
                variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD
            val noPersonalizedLearning =
                (editorInfo.imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING) != 0
            return isPassword || isNumberPassword || noPersonalizedLearning
        }

        internal fun isSameField(start: EditorInfo?, current: EditorInfo?): Boolean {
            if (start == null && current == null) return true
            if (start == null || current == null) return false
            return start.packageName == current.packageName &&
                start.fieldId == current.fieldId &&
                start.fieldName == current.fieldName &&
                start.inputType == current.inputType
        }
    }

    private val TAG = "VoiceIME"
    private var speechHelper: OnDeviceSpeechRecognizerHelper? = null
    private var isListening = false
    private var speechStartTime: Long = 0
    private var isSensitiveSession: Boolean = false
    private var hasActiveSession: Boolean = false
    private var sessionFieldChanged: Boolean = false
    private var hasActiveComposingText: Boolean = false
    private var lastPartialText: String = ""
    private var restartedWithPartial: String? = null
    private var sessionInputConnection: InputConnection? = null
    private var sessionEditorInfo: EditorInfo? = null
    @Volatile
    private var cachedUiLanguage: String = "es"

    // UI elements
    private lateinit var statusText: TextView
    private lateinit var previewText: TextView
    private lateinit var permissionButton: Button
    private lateinit var micButton: FrameLayout
    private lateinit var micIcon: ImageView
    private lateinit var waveContainer: LinearLayout
    private val waveBars = mutableListOf<View>()

    internal var serviceScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    internal var historyScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    internal var mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate
    internal var settingsRepoOverride: SettingsRepository? = null
    internal var transcriptionRepoOverride: TranscriptionRepository? = null
    internal var editorInfoOverride: (() -> EditorInfo?)? = null
    internal var inputConnectionOverride: (() -> InputConnection?)? = null
    internal var recordAudioPermissionOverride: (() -> Boolean)? = null
    internal var openAppIntentOverride: ((Intent) -> Unit)? = null
    internal var startListeningOverride: ((String) -> Unit)? = null

    private lateinit var appLabelView: TextView
    private lateinit var switchKeyboardBtn: ImageButton
    private lateinit var backspaceBtn: ImageButton
    private lateinit var spaceBtn: TextView

    @Volatile
    private var cachedAudioLanguage: String = "es"
    @Volatile
    private var isServiceDestroyed: Boolean = false
    private var hasVisibleError: Boolean = false
    private var startListeningJob: Job? = null
    @Volatile
    private var listeningSessionId: Long = 0L

    internal fun getPreviewTextForTest(): String =
        if (::previewText.isInitialized) previewText.text.toString() else ""

    internal fun getStatusTextForTest(): String =
        if (::statusText.isInitialized) statusText.text.toString() else ""

    internal fun getAppLabelForTest(): String =
        if (::appLabelView.isInitialized) appLabelView.text.toString() else ""

    internal fun getSpaceLabelForTest(): String =
        if (::spaceBtn.isInitialized) spaceBtn.text.toString() else ""

    internal fun isPermissionButtonVisibleForTest(): Boolean =
        ::permissionButton.isInitialized && permissionButton.visibility == View.VISIBLE

    internal fun clickPermissionButtonForTest() {
        if (::permissionButton.isInitialized) permissionButton.performClick()
    }

    internal fun setUiLanguageForTest(lang: String) {
        cachedUiLanguage = lang
        speechHelper?.uiLanguage = lang
        applyUiLanguageToViews()
    }

    private fun isEnUi(): Boolean = cachedUiLanguage.equals("en", ignoreCase = true)

    private fun applyUiLanguageToViews() {
        val en = isEnUi()
        if (::appLabelView.isInitialized) {
            appLabelView.text = if (en) "Robin Voice Offline" else "Robin Voz Offline"
        }
        if (::switchKeyboardBtn.isInitialized) {
            switchKeyboardBtn.contentDescription = if (en) "Switch keyboard" else "Cambiar de teclado"
        }
        if (::backspaceBtn.isInitialized) {
            backspaceBtn.contentDescription = if (en) "Delete" else "Borrar"
        }
        if (::spaceBtn.isInitialized) {
            spaceBtn.text = if (en) "SPACE" else "ESPACIO"
        }
        if (::permissionButton.isInitialized && permissionButton.visibility == View.VISIBLE) {
            permissionButton.text = micPermissionButtonLabel(cachedUiLanguage)
        }
        if (!isListening && !hasActiveSession && !hasVisibleError) {
            if (::statusText.isInitialized) {
                statusText.text = if (en) "Tap the microphone to dictate" else "Toca el micrófono para dictar"
            }
            if (::previewText.isInitialized) {
                previewText.text = if (en) "Recognized text will appear here..." else "El texto reconocido aparecerá aquí..."
            }
        }
    }

    private fun cancelPendingStartListening() {
        listeningSessionId++
        startListeningJob?.cancel()
        startListeningJob = null
    }

    private fun hasRecordAudioPermission(): Boolean =
        recordAudioPermissionOverride?.invoke()
            ?: (ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED)

    private fun openRobinForMicPermission() {
        val intent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            putExtra(MainActivity.EXTRA_OPEN_SCREEN, Screen.SystemAccess.route)
            putExtra(MainActivity.EXTRA_REQUEST_MIC, true)
        }
        val override = openAppIntentOverride
        if (override != null) {
            override(intent)
        } else {
            try {
                startActivity(intent)
            } catch (e: Exception) {
                Log.e(TAG, "Error opening Robin for microphone permission", e)
            }
        }
    }

    private fun refreshUiLanguageAsync() {
        serviceScope.launch {
            try {
                val settingsRepo = settingsRepoOverride
                    ?: (application as? RobinApplication)?.container?.settingsRepository
                    ?: return@launch
                val settings = settingsRepo.userSettingsFlow.first()
                withContext(mainDispatcher) {
                    if (isServiceDestroyed) return@withContext
                    cachedUiLanguage = settings.uiLanguage
                    cachedAudioLanguage = com.robin.app.data.normalizeAudioLanguage(settings.audioLanguage)
                    speechHelper?.uiLanguage = settings.uiLanguage
                    applyUiLanguageToViews()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Keep cached language on read error
            }
        }
    }

    private fun activeEditorInfo(): EditorInfo? =
        editorInfoOverride?.invoke() ?: currentInputEditorInfo

    private fun activeInputConnection(): InputConnection? =
        inputConnectionOverride?.invoke() ?: currentInputConnection

    private fun hasFieldChanged(): Boolean {
        if (!hasActiveSession) return false
        if (sessionFieldChanged) return true
        val currentIc = activeInputConnection()
        val currentInfo = activeEditorInfo()
        if (sessionInputConnection != null && currentIc !== sessionInputConnection) return true
        if (!isSameField(sessionEditorInfo, currentInfo)) return true
        if (!isSensitiveSession && isSensitiveEditorInfo(currentInfo)) return true
        return false
    }

    private fun clearSessionState() {
        hasActiveSession = false
        sessionFieldChanged = false
        hasActiveComposingText = false
        lastPartialText = ""
        restartedWithPartial = null
        sessionInputConnection = null
        sessionEditorInfo = null
        isSensitiveSession = false
    }

    private fun clearComposingIfActive(ic: InputConnection?) {
        if (hasActiveComposingText) {
            ic?.setComposingText("", 1)
            ic?.finishComposingText()
            hasActiveComposingText = false
        }
    }

    private fun commitTextReconcilingRestart(ic: InputConnection?, trimmed: String) {
        if (ic == null) return
        val restartedPartial = restartedWithPartial
        restartedWithPartial = null
        if (!hasActiveComposingText && !restartedPartial.isNullOrEmpty()) {
            val beforeCursor = ic.getTextBeforeCursor(restartedPartial.length + 16, 0)?.toString().orEmpty()
            if (beforeCursor.endsWith(restartedPartial)) {
                if (trimmed.startsWith(restartedPartial)) {
                    val suffix = trimmed.substring(restartedPartial.length)
                    ic.commitText("$suffix ", 1)
                } else {
                    ic.deleteSurroundingText(restartedPartial.length, 0)
                    ic.commitText("$trimmed ", 1)
                }
                hasActiveComposingText = false
                return
            }
        }
        ic.commitText("$trimmed ", 1)
        hasActiveComposingText = false
    }

    override fun onCreate() {
        super.onCreate()
        speechHelper = OnDeviceSpeechRecognizerHelper(this, this)
        refreshUiLanguageAsync()
    }

    override fun onCreateInputView(): View {
        val rootLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dpToPx(270)
            )
            setBackgroundColor(Color.parseColor("#14171F"))
            setPadding(dpToPx(16), dpToPx(12), dpToPx(16), dpToPx(12))
        }

        // Top bar: IME Title + Switch Keyboard button
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            gravity = Gravity.CENTER_VERTICAL
        }

        appLabelView = TextView(this).apply {
            text = if (isEnUi()) "Robin Voice Offline" else "Robin Voz Offline"
            setTextColor(Color.parseColor("#9ECAFF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        switchKeyboardBtn = ImageButton(this).apply {
            contentDescription = if (isEnUi()) "Switch keyboard" else "Cambiar de teclado"
            layoutParams = LinearLayout.LayoutParams(dpToPx(38), dpToPx(38))
            background = createPillDrawable(Color.parseColor("#262E3D"), dpToPx(19))
            setImageResource(android.R.drawable.ic_menu_agenda)
            setColorFilter(Color.WHITE)
            setOnClickListener {
                vibrateTap()
                val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                imm?.showInputMethodPicker()
            }
        }

        topBar.addView(appLabelView)
        topBar.addView(switchKeyboardBtn)
        rootLayout.addView(topBar)

        // Status TextView
        statusText = TextView(this).apply {
            text = if (isEnUi()) "Tap the microphone to dictate" else "Toca el micrófono para dictar"
            setTextColor(Color.parseColor("#8E919A"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            gravity = Gravity.CENTER
            setPadding(0, dpToPx(4), 0, dpToPx(4))
        }
        rootLayout.addView(statusText)

        // Preview Box for live recognized text
        val previewCard = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dpToPx(52)
            ).apply {
                setMargins(0, dpToPx(4), 0, dpToPx(8))
            }
            background = createCardDrawable(Color.parseColor("#1F2430"), dpToPx(12))
            setPadding(dpToPx(12), dpToPx(8), dpToPx(12), dpToPx(8))
        }

        previewText = TextView(this).apply {
            text = if (isEnUi()) "Recognized text will appear here..." else "El texto reconocido aparecerá aquí..."
            setTextColor(Color.parseColor("#C3C7D2"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        previewCard.addView(previewText)
        rootLayout.addView(previewCard)

        permissionButton = Button(this).apply {
            text = micPermissionButtonLabel(cachedUiLanguage)
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            isAllCaps = false
            background = createPillDrawable(Color.parseColor("#2563EB"), dpToPx(10))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                setMargins(0, 0, 0, dpToPx(6))
            }
            visibility = View.GONE
            setOnClickListener {
                openRobinForMicPermission()
            }
        }
        rootLayout.addView(permissionButton)

        // Center Area: Audio wave visualizer + Big Mic FAB
        val centerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            gravity = Gravity.CENTER
        }

        // Sound wave visualizer bars
        waveContainer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(dpToPx(80), dpToPx(36))
            gravity = Gravity.CENTER
        }
        waveBars.clear()
        for (i in 0 until 5) {
            val bar = View(this).apply {
                layoutParams = LinearLayout.LayoutParams(dpToPx(4), dpToPx(10)).apply {
                    setMargins(dpToPx(2), 0, dpToPx(2), 0)
                }
                background = createPillDrawable(Color.parseColor("#3880FF"), dpToPx(2))
            }
            waveBars.add(bar)
            waveContainer.addView(bar)
        }
        centerRow.addView(waveContainer)

        // Big Mic FAB Button
        micButton = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(dpToPx(66), dpToPx(66)).apply {
                setMargins(dpToPx(16), 0, dpToPx(16), 0)
            }
            background = createCircleDrawable(Color.parseColor("#2563EB"))
            isClickable = true
            isFocusable = true
            setOnClickListener {
                vibrateTap()
                toggleSpeechRecognition()
            }
        }

        micIcon = ImageView(this).apply {
            setImageResource(android.R.drawable.ic_btn_speak_now)
            setColorFilter(Color.WHITE)
            layoutParams = FrameLayout.LayoutParams(dpToPx(34), dpToPx(34), Gravity.CENTER)
        }
        micButton.addView(micIcon)
        centerRow.addView(micButton)

        // Symmetrical spacer/wave on right
        val rightWave = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(dpToPx(80), dpToPx(36))
            gravity = Gravity.CENTER
        }
        for (i in 0 until 5) {
            val bar = View(this).apply {
                layoutParams = LinearLayout.LayoutParams(dpToPx(4), dpToPx(10)).apply {
                    setMargins(dpToPx(2), 0, dpToPx(2), 0)
                }
                background = createPillDrawable(Color.parseColor("#3880FF"), dpToPx(2))
            }
            waveBars.add(bar)
            rightWave.addView(bar)
        }
        centerRow.addView(rightWave)
        rootLayout.addView(centerRow)

        // Bottom Row: Quick keys: Space, Backspace, Enter, Clear
        val bottomKeysRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dpToPx(10)
            }
            gravity = Gravity.CENTER
        }

        // Backspace button
        backspaceBtn = ImageButton(this).apply {
            contentDescription = if (isEnUi()) "Delete" else "Borrar"
            layoutParams = LinearLayout.LayoutParams(dpToPx(52), dpToPx(44)).apply {
                setMargins(0, 0, dpToPx(8), 0)
            }
            background = createPillDrawable(Color.parseColor("#262E3D"), dpToPx(10))
            setImageResource(android.R.drawable.ic_input_delete)
            setColorFilter(Color.WHITE)
            setOnClickListener {
                vibrateTap()
                currentInputConnection?.deleteSurroundingText(1, 0)
            }
        }

        // Space button
        spaceBtn = TextView(this).apply {
            text = if (isEnUi()) "SPACE" else "ESPACIO"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, dpToPx(44), 1f)
            background = createPillDrawable(Color.parseColor("#2B3345"), dpToPx(10))
            setOnClickListener {
                vibrateTap()
                currentInputConnection?.commitText(" ", 1)
            }
        }

        // Enter / Line Break button
        val enterBtn = TextView(this).apply {
            text = "↵"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(dpToPx(56), dpToPx(44)).apply {
                setMargins(dpToPx(8), 0, 0, 0)
            }
            background = createPillDrawable(Color.parseColor("#2563EB"), dpToPx(10))
            setOnClickListener {
                vibrateTap()
                val ic = currentInputConnection
                if (ic != null) {
                    ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))
                    ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER))
                }
            }
        }

        bottomKeysRow.addView(backspaceBtn)
        bottomKeysRow.addView(spaceBtn)
        bottomKeysRow.addView(enterBtn)
        rootLayout.addView(bottomKeysRow)

        return rootLayout
    }

    internal fun toggleSpeechRecognition() {
        if (isListening) {
            cancelPendingStartListening()
            speechHelper?.stopListening()
            updateUiListening(false)
        } else {
            if (!hasRecordAudioPermission()) {
                refreshUiLanguageAsync()
                isListening = false
                hasVisibleError = true
                val msg = micPermissionRequiredMessage(cachedUiLanguage)
                if (::statusText.isInitialized) {
                    statusText.text = msg
                    statusText.setTextColor(Color.parseColor("#F59E0B"))
                }
                if (::previewText.isInitialized) {
                    previewText.text = msg
                }
                if (::permissionButton.isInitialized) {
                    permissionButton.text = micPermissionButtonLabel(cachedUiLanguage)
                    permissionButton.visibility = View.VISIBLE
                }
                return
            }
            if (::permissionButton.isInitialized) {
                permissionButton.visibility = View.GONE
            }
            cancelPendingStartListening()
            val mySessionId = listeningSessionId
            val activeInfo = activeEditorInfo()
            val activeIc = activeInputConnection()
            sessionEditorInfo = activeInfo
            sessionInputConnection = activeIc
            hasActiveSession = true
            sessionFieldChanged = false
            hasActiveComposingText = false
            hasVisibleError = false
            lastPartialText = ""
            restartedWithPartial = null
            isSensitiveSession = isSensitiveEditorInfo(activeInfo)
            speechStartTime = System.currentTimeMillis()
            updateUiListening(true)
            if (::statusText.isInitialized) {
                statusText.text = if (isEnUi()) "Starting listening..." else "Iniciando escucha..."
            }
            if (::previewText.isInitialized) {
                previewText.text = if (isSensitiveSession) {
                    SENSITIVE_PREVIEW_MASK
                } else {
                    if (isEnUi()) "Listening..." else "Escuchando..."
                }
            }
            startListeningJob = serviceScope.launch {
                val settingsRepo = settingsRepoOverride
                    ?: (application as? RobinApplication)?.container?.settingsRepository
                val settings = try {
                    settingsRepo?.userSettingsFlow?.first()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
                withContext(mainDispatcher) {
                    if (isServiceDestroyed || mySessionId != listeningSessionId || !isListening || sessionFieldChanged) {
                        return@withContext
                    }
                    if (settings != null) {
                        cachedUiLanguage = settings.uiLanguage
                        cachedAudioLanguage = com.robin.app.data.normalizeAudioLanguage(settings.audioLanguage)
                        speechHelper?.uiLanguage = settings.uiLanguage
                        applyUiLanguageToViews()
                    }
                    val bcp47 = com.robin.app.data.audioLanguageToBcp47(cachedAudioLanguage)
                    val override = startListeningOverride
                    if (override != null) {
                        override(bcp47)
                    } else {
                        speechHelper?.startListening(bcp47)
                    }
                }
            }
        }
    }

    override fun onStartInput(attribute: EditorInfo?, restarting: Boolean) {
        super.onStartInput(attribute, restarting)
        if (::permissionButton.isInitialized && hasRecordAudioPermission()) {
            permissionButton.visibility = View.GONE
        }
        if (!hasActiveSession) return
        if (restarting) {
            val sameField = isSameField(sessionEditorInfo, attribute)
            val becameSensitive = !isSensitiveSession && isSensitiveEditorInfo(attribute)
            if (sameField && !becameSensitive) {
                sessionEditorInfo = attribute
                sessionInputConnection = activeInputConnection()
                if (hasActiveComposingText) {
                    restartedWithPartial = lastPartialText
                    hasActiveComposingText = false
                }
            } else {
                sessionFieldChanged = true
            }
        } else {
            sessionFieldChanged = true
        }
    }

    private fun updateUiListening(listening: Boolean) {
        isListening = listening
        if (!::micButton.isInitialized || !::statusText.isInitialized) return
        if (listening) {
            micButton.background = createCircleDrawable(Color.parseColor("#EF4444")) // Red pulsing
            statusText.text = if (isEnUi()) "Listening..." else "Escuchando voz..."
            statusText.setTextColor(Color.parseColor("#F87171"))
        } else {
            micButton.background = createCircleDrawable(Color.parseColor("#2563EB")) // Blue normal
            statusText.text = if (isEnUi()) "Dictation paused" else "Dictado en pausa"
            statusText.setTextColor(Color.parseColor("#8E919A"))
            resetWaveBars()
        }
    }

    private fun resetWaveBars() {
        for (bar in waveBars) {
            bar.layoutParams.height = dpToPx(10)
            bar.requestLayout()
        }
    }

    // OnDeviceSpeechRecognizerHelper.Listener implementations
    override fun onReadyForSpeech() {
        if (::statusText.isInitialized) {
            statusText.text = if (isEnUi()) "Speak now!" else "¡Habla ahora!"
            statusText.setTextColor(Color.parseColor("#4ADE80"))
        }
    }

    override fun onBeginningOfSpeech() {
        if (::statusText.isInitialized) {
            statusText.text = if (isEnUi()) "Detecting audio..." else "Detectando audio..."
        }
    }

    override fun onRmsChanged(rmsdB: Float) {
        val normalized = ((rmsdB + 2f) / 12f).coerceIn(0.1f, 1.0f)
        for (i in waveBars.indices) {
            val factor = if (i % 2 == 0) normalized else (normalized * 0.7f)
            val heightDp = (10 + factor * 22).toInt()
            waveBars[i].layoutParams.height = dpToPx(heightDp)
            waveBars[i].requestLayout()
        }
    }

    override fun onPartialResult(fullText: String, diffText: String) {
        if (::previewText.isInitialized) {
            previewText.text = if (isSensitiveSession) SENSITIVE_PREVIEW_MASK else fullText
        }
        if (hasFieldChanged()) {
            return
        }
        val ic = activeInputConnection()
        if (ic != null) {
            val restartedPartial = restartedWithPartial
            if (!hasActiveComposingText && !restartedPartial.isNullOrEmpty()) {
                val beforeCursor = ic.getTextBeforeCursor(restartedPartial.length + 16, 0)?.toString().orEmpty()
                if (beforeCursor.endsWith(restartedPartial)) {
                    ic.deleteSurroundingText(restartedPartial.length, 0)
                }
                restartedWithPartial = null
            }
            ic.setComposingText(fullText, 1)
            lastPartialText = fullText
            hasActiveComposingText = true
        }
    }

    override fun onFinalResult(finalText: String) {
        updateUiListening(false)
        val sensitive = isSensitiveSession
        val fieldChanged = hasFieldChanged()
        val ic = activeInputConnection()
        val trimmed = finalText.trim()

        if (trimmed.isNotEmpty()) {
            if (::previewText.isInitialized) {
                previewText.text = if (sensitive) SENSITIVE_PREVIEW_MASK else trimmed
            }
            if (fieldChanged) {
                hasVisibleError = true
                if (::statusText.isInitialized) {
                    statusText.text = fieldChangedWarning(cachedUiLanguage)
                    statusText.setTextColor(Color.parseColor("#F59E0B"))
                }
            } else {
                commitTextReconcilingRestart(ic, trimmed)
            }

            val durationSecs = ((System.currentTimeMillis() - speechStartTime) / 1000).coerceAtLeast(1)
            saveTranscriptionToRoom(trimmed, durationSecs, sensitive)
        } else {
            if (!fieldChanged) {
                clearComposingIfActive(ic)
            }
        }
        clearSessionState()
    }

    override fun onError(errorCode: Int, errorMsg: String, fallbackText: String) {
        updateUiListening(false)
        hasVisibleError = true
        val sensitive = isSensitiveSession
        val fieldChanged = hasFieldChanged()
        val ic = activeInputConnection()
        val trimmed = fallbackText.trim()

        if (::statusText.isInitialized) {
            statusText.text = if (trimmed.isNotEmpty() && fieldChanged) {
                fieldChangedWarning(cachedUiLanguage)
            } else {
                errorMsg
            }
            statusText.setTextColor(
                if (trimmed.isNotEmpty() && fieldChanged) Color.parseColor("#F59E0B") else Color.parseColor("#EF4444")
            )
        }

        if (trimmed.isNotEmpty()) {
            if (::previewText.isInitialized) {
                previewText.text = if (sensitive) SENSITIVE_PREVIEW_MASK else trimmed
            }
            if (!fieldChanged) {
                commitTextReconcilingRestart(ic, trimmed)
            }
            val durationSecs = ((System.currentTimeMillis() - speechStartTime) / 1000).coerceAtLeast(1)
            saveTranscriptionToRoom(trimmed, durationSecs, sensitive)
        } else {
            if (!fieldChanged) {
                clearComposingIfActive(ic)
            }
        }
        clearSessionState()
    }

    override fun onEndOfSpeech() {
        if (::statusText.isInitialized) {
            statusText.text = if (isEnUi()) "Processing transcription..." else "Procesando transcripción..."
        }
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        applyUiLanguageToViews()
        refreshUiLanguageAsync()
    }

    private fun saveTranscriptionToRoom(text: String, durationSecs: Long, sensitive: Boolean) {
        // 1. Never save dictation started on a sensitive/password field
        if (sensitive) {
            Log.d(TAG, "Skipping saving IME transcription: field was sensitive at dictation start")
            return
        }

        // 2. Read live preference from DataStore SettingsRepository; fail closed on any error.
        // Uses historyScope so destroying the IME does not abort saving an already-finished dictation.
        historyScope.launch {
            val allowHistory = try {
                val settingsRepo = settingsRepoOverride
                    ?: (application as? RobinApplication)?.container?.settingsRepository
                if (settingsRepo == null) {
                    false
                } else {
                    settingsRepo.userSettingsFlow.first().saveImeFloatingHistory
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Unable to read saveImeFloatingHistory setting; skipping save")
                false
            }

            if (!allowHistory) {
                Log.d(TAG, "Skipping saving IME transcription: saveImeFloatingHistory disabled or unavailable")
                return@launch
            }

            try {
                val repo = transcriptionRepoOverride
                    ?: (application as? RobinApplication)?.container?.transcriptionRepository
                    ?: return@launch
                repo.insert(
                    TranscriptionItem(
                        text = text.trim(),
                        timestamp = System.currentTimeMillis(),
                        engine = "Teclado IME",
                        durationSecs = durationSecs,
                        isFavorite = false,
                        source = "ime"
                    )
                )
                Log.d(TAG, "Transcription saved successfully from IME Keyboard via container")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Failed saving transcription to Room", e)
            }
        }
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        super.onFinishInputView(finishingInput)
        cancelPendingStartListening()
        if (isListening) {
            speechHelper?.stopListening()
            updateUiListening(false)
        }
    }

    override fun onDestroy() {
        isServiceDestroyed = true
        cancelPendingStartListening()
        serviceScope.cancel()
        super.onDestroy()
        speechHelper?.destroy()
        speechHelper = null
    }

    private fun dpToPx(dp: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            dp.toFloat(),
            resources.displayMetrics
        ).toInt()
    }

    private fun createPillDrawable(color: Int, cornerRadiusPx: Int): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(color)
            cornerRadius = cornerRadiusPx.toFloat()
        }
    }

    private fun createCardDrawable(color: Int, cornerRadiusPx: Int): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(color)
            cornerRadius = cornerRadiusPx.toFloat()
            setStroke(dpToPx(1), Color.parseColor("#333A4A"))
        }
    }

    private fun createCircleDrawable(color: Int): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(color)
        }
    }

    private fun vibrateTap() {
        try {
            val vibrator = getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vibrator?.vibrate(VibrationEffect.createOneShot(30, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                vibrator?.vibrate(30)
            }
        } catch (_: Exception) {}
    }
}
