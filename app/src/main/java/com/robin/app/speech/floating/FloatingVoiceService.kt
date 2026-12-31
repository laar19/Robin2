package com.robin.app.speech.floating

import android.Manifest
import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.IBinder
import android.os.PersistableBundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.provider.Settings
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.robin.app.MainActivity
import com.robin.app.RobinApplication
import com.robin.app.data.SettingsRepository
import com.robin.app.data.TranscriptionItem
import com.robin.app.data.TranscriptionRepository
import com.robin.app.speech.OnDeviceSpeechRecognizerHelper
import com.robin.app.speech.accessibility.VoiceAccessibilityService
import com.robin.app.speech.tile.QuickTileVoiceService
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
import java.util.Locale
import kotlin.math.abs

/**
 * Foreground Service that manages an overlay draggable floating bubble (SYSTEM_ALERT_WINDOW)
 * for rapid offline voice dictation from any active app.
 */
class FloatingVoiceService : Service(), OnDeviceSpeechRecognizerHelper.Listener {

    companion object {
        private const val TAG = "FloatingVoiceService"
        private const val CHANNEL_ID = "robin_floating_voice_channel"
        private const val NOTIFICATION_ID = 2001
        const val ACTION_STOP = "com.robin.app.speech.floating.STOP"
        internal const val SENSITIVE_PREVIEW_MASK = "Campo sensible (oculto)"

        internal fun passwordBlockedMessage(uiLanguage: String): String =
            if (uiLanguage == "en") {
                "Password field: not saved or copied"
            } else {
                "Campo de contraseña: no se guardó ni se copió"
            }

        internal fun micPermissionRequiredMessage(uiLanguage: String): String =
            if (uiLanguage == "en") {
                "Microphone permission is required for the floating widget"
            } else {
                "Se requiere permiso de micrófono para la burbuja flotante"
            }

        internal fun foregroundStartFailedMessage(uiLanguage: String): String =
            if (uiLanguage == "en") {
                "Could not start the floating widget right now. Check microphone permission and try again."
            } else {
                "No se pudo iniciar la burbuja flotante. Revisa el permiso de micrófono e inténtalo de nuevo."
            }

        private fun defaultUiLang(): String =
            if (Locale.getDefault().language == "en") "en" else "es"

        fun hasRecordAudioPermission(context: Context): Boolean =
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED

        @Volatile
        var isServiceRunning: Boolean = false
            internal set

        @Volatile
        internal var foregroundServiceStarterOverride: ((Context, Intent) -> Unit)? = null

        @Volatile
        internal var foregroundStartNotificationOverride: (() -> Unit)? = null

        fun start(context: Context, uiLanguage: String = defaultUiLang()): Boolean {
            if (!Settings.canDrawOverlays(context)) {
                Log.w(TAG, "Cannot start FloatingVoiceService: Overlay permission not granted")
                isServiceRunning = false
                QuickTileVoiceService.requestRefresh(context)
                return false
            }
            if (!hasRecordAudioPermission(context)) {
                Log.w(TAG, "Cannot start FloatingVoiceService: RECORD_AUDIO permission not granted")
                isServiceRunning = false
                Toast.makeText(context, micPermissionRequiredMessage(uiLanguage), Toast.LENGTH_LONG).show()
                QuickTileVoiceService.requestRefresh(context)
                return false
            }
            val intent = Intent(context, FloatingVoiceService::class.java)
            return try {
                val override = foregroundServiceStarterOverride
                if (override != null) {
                    override(context, intent)
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
                true
            } catch (e: SecurityException) {
                Log.e(TAG, "SecurityException starting FloatingVoiceService", e)
                isServiceRunning = false
                Toast.makeText(context, foregroundStartFailedMessage(uiLanguage), Toast.LENGTH_LONG).show()
                QuickTileVoiceService.requestRefresh(context)
                false
            } catch (e: Exception) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && e is ForegroundServiceStartNotAllowedException) {
                    Log.e(TAG, "ForegroundServiceStartNotAllowedException starting FloatingVoiceService", e)
                    isServiceRunning = false
                    Toast.makeText(context, foregroundStartFailedMessage(uiLanguage), Toast.LENGTH_LONG).show()
                    QuickTileVoiceService.requestRefresh(context)
                    false
                } else if (e is IllegalStateException) {
                    Log.e(TAG, "IllegalStateException starting FloatingVoiceService", e)
                    isServiceRunning = false
                    Toast.makeText(context, foregroundStartFailedMessage(uiLanguage), Toast.LENGTH_LONG).show()
                    QuickTileVoiceService.requestRefresh(context)
                    false
                } else {
                    throw e
                }
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, FloatingVoiceService::class.java)
            context.stopService(intent)
        }
    }

    private var windowManager: WindowManager? = null
    private var floatingView: View? = null
    private var speechHelper: OnDeviceSpeechRecognizerHelper? = null

    private var isListening = false
    private var speechStartTime: Long = 0
    private var isSensitiveSession = false
    @Volatile
    private var cachedUiLanguage: String = "es"

    // Views
    private lateinit var bubbleLayout: FrameLayout
    private lateinit var bubbleIcon: ImageView
    private lateinit var cardLayout: LinearLayout
    private lateinit var liveText: TextView
    private lateinit var statusText: TextView

    internal var serviceScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    internal var historyScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    internal var mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate
    internal var settingsRepoOverride: SettingsRepository? = null
    internal var transcriptionRepoOverride: TranscriptionRepository? = null
    internal var startListeningOverride: ((String) -> Unit)? = null

    @Volatile
    private var cachedAudioLanguage: String = "es"
    @Volatile
    private var isServiceDestroyed: Boolean = false
    private var hasVisibleError: Boolean = false
    private var hasCompletedResult: Boolean = false
    private var startListeningJob: Job? = null
    @Volatile
    private var listeningSessionId: Long = 0L

    internal fun getStatusTextForTest(): String =
        if (::statusText.isInitialized) statusText.text.toString() else ""

    internal fun getLiveTextForTest(): String =
        if (::liveText.isInitialized) liveText.text.toString() else ""

    internal fun setUiLanguageForTest(lang: String) {
        cachedUiLanguage = lang
        speechHelper?.uiLanguage = lang
        applyUiLanguageToViews()
    }

    private fun isEnUi(): Boolean = cachedUiLanguage.equals("en", ignoreCase = true)

    private fun cancelPendingStartListening() {
        listeningSessionId++
        startListeningJob?.cancel()
        startListeningJob = null
    }

    private fun applyUiLanguageToViews() {
        val en = isEnUi()
        if (!isListening && !hasVisibleError && !hasCompletedResult) {
            if (::statusText.isInitialized) {
                statusText.text = if (en) "Listening..." else "Escuchando..."
            }
            if (::liveText.isInitialized) {
                liveText.text = if (en) "Speak now to dictate..." else "Habla ahora para dictar..."
            }
        }
        if (isServiceRunning) {
            try {
                updateForegroundNotification()
            } catch (_: Exception) {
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
                // Keep previous cached language
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        isServiceRunning = false
        cachedUiLanguage = defaultUiLang()
        if (!hasRecordAudioPermission(this)) {
            Log.w(TAG, "FloatingVoiceService created without RECORD_AUDIO; stopping safely")
            Toast.makeText(this, micPermissionRequiredMessage(cachedUiLanguage), Toast.LENGTH_LONG).show()
            QuickTileVoiceService.requestRefresh(this)
            stopSelf()
            return
        }
        refreshUiLanguageAsync()
        try {
            val override = foregroundStartNotificationOverride
            if (override != null) {
                override()
            } else {
                startForegroundNotification()
            }
        } catch (e: SecurityException) {
            Log.e(TAG, "SecurityException calling startForeground in FloatingVoiceService", e)
            isServiceRunning = false
            Toast.makeText(this, foregroundStartFailedMessage(cachedUiLanguage), Toast.LENGTH_LONG).show()
            QuickTileVoiceService.requestRefresh(this)
            stopSelf()
            return
        } catch (e: Exception) {
            val isNotAllowed = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                e is ForegroundServiceStartNotAllowedException
            if (isNotAllowed || e is IllegalStateException) {
                Log.e(TAG, "Failed to enter foreground in FloatingVoiceService", e)
                isServiceRunning = false
                Toast.makeText(this, foregroundStartFailedMessage(cachedUiLanguage), Toast.LENGTH_LONG).show()
                QuickTileVoiceService.requestRefresh(this)
                stopSelf()
                return
            }
            throw e
        }
        speechHelper = OnDeviceSpeechRecognizerHelper(this, this)
        setupFloatingWindow()
        isServiceRunning = true
        QuickTileVoiceService.requestRefresh(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    private fun buildForegroundNotification(): Notification {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                if (isEnUi()) "Robin Floating Widget" else "Robin Widget Flotante",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = if (isEnUi()) {
                    "Shows the floating voice dictation bubble"
                } else {
                    "Muestra la burbuja flotante de dictado por voz"
                }
                setShowBadge(false)
            }
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }

        val openAppIntent = Intent(this, MainActivity::class.java)
        val pOpenIntent = PendingIntent.getActivity(
            this, 0, openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, FloatingVoiceService::class.java).apply {
            action = ACTION_STOP
        }
        val pStopIntent = PendingIntent.getService(
            this, 1, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(if (isEnUi()) "Dictation Bubble Active" else "Burbuja de Dictado Activa")
            .setContentText(if (isEnUi()) "Tap the bubble on screen to transcribe" else "Toca la burbuja en pantalla para transcribir")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(pOpenIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, if (isEnUi()) "Close" else "Cerrar", pStopIntent)
            .setOngoing(true)
            .build()
    }

    private fun updateForegroundNotification() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        manager.notify(NOTIFICATION_ID, buildForegroundNotification())
    }

    private fun startForegroundNotification() {
        val notification = buildForegroundNotification()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun setupFloatingWindow() {
        if (!Settings.canDrawOverlays(this)) return

        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager

        val layoutParamsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            layoutParamsType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 30
            y = 350
        }

        // Build composite UI: Bubble + Expandable Card
        val rootLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }

        // Expanded text preview card (initially hidden)
        cardLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = createCardDrawable(Color.parseColor("#1E222D"), dpToPx(14))
            setPadding(dpToPx(12), dpToPx(8), dpToPx(12), dpToPx(8))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(dpToPx(240), LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                setMargins(0, 0, 0, dpToPx(8))
            }
        }

        val cardHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        statusText = TextView(this).apply {
            text = if (isEnUi()) "Listening..." else "Escuchando..."
            setTextColor(Color.parseColor("#60A5FA"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val closeCardBtn = ImageButton(this).apply {
            setImageResource(android.R.drawable.ic_menu_close_clear_cancel)
            setColorFilter(Color.parseColor("#9CA3AF"))
            background = null
            layoutParams = LinearLayout.LayoutParams(dpToPx(24), dpToPx(24))
            setOnClickListener {
                cancelPendingStartListening()
                if (isListening) {
                    speechHelper?.stopListening()
                    updateBubbleState(false)
                }
                cardLayout.visibility = View.GONE
            }
        }

        cardHeader.addView(statusText)
        cardHeader.addView(closeCardBtn)
        cardLayout.addView(cardHeader)

        liveText = TextView(this).apply {
            text = if (isEnUi()) "Speak now to dictate..." else "Habla ahora para dictar..."
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            maxLines = 4
            setPadding(0, dpToPx(4), 0, dpToPx(2))
        }
        cardLayout.addView(liveText)
        rootLayout.addView(cardLayout)

        // Floating draggable circular bubble
        bubbleLayout = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(dpToPx(58), dpToPx(58))
            background = createCircleDrawable(Color.parseColor("#2563EB"), Color.WHITE, dpToPx(2))
            elevation = dpToPx(6).toFloat()
        }

        bubbleIcon = ImageView(this).apply {
            setImageResource(android.R.drawable.ic_btn_speak_now)
            setColorFilter(Color.WHITE)
            layoutParams = FrameLayout.LayoutParams(dpToPx(32), dpToPx(32), Gravity.CENTER)
        }
        bubbleLayout.addView(bubbleIcon)
        rootLayout.addView(bubbleLayout)

        // Touch listener for dragging and tapping
        var initialX = 0
        var initialY = 0
        var touchStartX = 0f
        var touchStartY = 0f
        var isClick = false

        bubbleLayout.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    touchStartX = event.rawX
                    touchStartY = event.rawY
                    isClick = true
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - touchStartX).toInt()
                    val dy = (event.rawY - touchStartY).toInt()
                    if (abs(dx) > 12 || abs(dy) > 12) {
                        isClick = false
                    }
                    params.x = initialX + dx
                    params.y = initialY + dy
                    windowManager?.updateViewLayout(rootLayout, params)
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (isClick) {
                        vibrateTap()
                        onBubbleClicked()
                    }
                    true
                }
                else -> false
            }
        }

        floatingView = rootLayout
        try {
            windowManager?.addView(rootLayout, params)
        } catch (e: Exception) {
            Log.e(TAG, "Error adding floating view", e)
        }
    }

    internal fun onBubbleClicked() {
        if (isListening) {
            cancelPendingStartListening()
            speechHelper?.stopListening()
            updateBubbleState(false)
        } else {
            cancelPendingStartListening()
            val mySessionId = listeningSessionId
            hasVisibleError = false
            hasCompletedResult = false
            isSensitiveSession = VoiceAccessibilityService.isFocusedNodePassword()
            speechStartTime = System.currentTimeMillis()
            updateBubbleState(true)
            if (::cardLayout.isInitialized) cardLayout.visibility = View.VISIBLE
            if (::liveText.isInitialized) {
                liveText.text = if (isSensitiveSession) {
                    SENSITIVE_PREVIEW_MASK
                } else {
                    if (isEnUi()) "Listening..." else "Escuchando..."
                }
            }
            if (::statusText.isInitialized) {
                statusText.text = if (isEnUi()) "Microphone active" else "Micrófono activo"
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
                    if (isServiceDestroyed || mySessionId != listeningSessionId || !isListening) {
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

    private fun updateBubbleState(listening: Boolean) {
        isListening = listening
        if (!::bubbleLayout.isInitialized) return
        if (listening) {
            // Glowing red / pulsing state
            bubbleLayout.background = createCircleDrawable(Color.parseColor("#DC2626"), Color.parseColor("#FCA5A5"), dpToPx(3))
        } else {
            // Indigo / blue normal state
            bubbleLayout.background = createCircleDrawable(Color.parseColor("#2563EB"), Color.WHITE, dpToPx(2))
        }
    }

    // OnDeviceSpeechRecognizerHelper.Listener
    override fun onReadyForSpeech() {
        if (::statusText.isInitialized) {
            statusText.text = if (isEnUi()) "Ready to listen" else "Listo para escuchar"
            statusText.setTextColor(Color.parseColor("#4ADE80"))
        }
    }

    override fun onBeginningOfSpeech() {
        if (::statusText.isInitialized) {
            statusText.text = if (isEnUi()) "Recording audio..." else "Grabando audio..."
        }
    }

    override fun onRmsChanged(rmsdB: Float) {
        // Can be used for audio reactivity if needed
    }

    override fun onPartialResult(fullText: String, diffText: String) {
        val sensitive = isSensitiveSession || VoiceAccessibilityService.isFocusedNodePassword()
        if (::cardLayout.isInitialized) cardLayout.visibility = View.VISIBLE
        if (::liveText.isInitialized) {
            liveText.text = if (sensitive) SENSITIVE_PREVIEW_MASK else fullText
        }
    }

    override fun onFinalResult(finalText: String) {
        updateBubbleState(false)
        val startedSensitive = isSensitiveSession
        isSensitiveSession = false
        if (finalText.isNotBlank()) {
            hasCompletedResult = true
            val isPassword = startedSensitive || VoiceAccessibilityService.isFocusedNodePassword()
            if (::liveText.isInitialized) {
                liveText.text = if (isPassword) SENSITIVE_PREVIEW_MASK else finalText
            }
            if (::statusText.isInitialized) {
                if (isPassword) {
                    hasVisibleError = true
                    statusText.text = passwordBlockedMessage(cachedUiLanguage)
                    statusText.setTextColor(Color.parseColor("#F59E0B"))
                } else {
                    statusText.text = if (isEnUi()) "Transcription completed!" else "¡Transcripción completada!"
                    statusText.setTextColor(Color.parseColor("#4ADE80"))
                }
            }
            handleCompletedTranscription(finalText, isPassword)
        }
    }

    override fun onError(errorCode: Int, errorMsg: String, fallbackText: String) {
        updateBubbleState(false)
        hasVisibleError = true
        val startedSensitive = isSensitiveSession
        isSensitiveSession = false
        if (::statusText.isInitialized) {
            statusText.text = errorMsg
            statusText.setTextColor(Color.parseColor("#EF4444"))
        }

        if (fallbackText.isNotBlank()) {
            val isPassword = startedSensitive || VoiceAccessibilityService.isFocusedNodePassword()
            if (::liveText.isInitialized) {
                liveText.text = if (isPassword) SENSITIVE_PREVIEW_MASK else fallbackText
            }
            handleCompletedTranscription(fallbackText, isPassword)
        }
    }

    override fun onEndOfSpeech() {
        if (::statusText.isInitialized) {
            statusText.text = if (isEnUi()) "Processing..." else "Procesando..."
        }
    }

    internal fun handleCompletedTranscription(
        text: String,
        isPasswordFieldOverride: Boolean = isSensitiveSession || VoiceAccessibilityService.isFocusedNodePassword()
    ) {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return

        if (isPasswordFieldOverride) {
            if (::liveText.isInitialized) {
                liveText.text = SENSITIVE_PREVIEW_MASK
            }
            if (::statusText.isInitialized) {
                statusText.text = passwordBlockedMessage(cachedUiLanguage)
                statusText.setTextColor(Color.parseColor("#F59E0B"))
            }
            Log.d(TAG, "Skipping clipboard copy, toast text, and history save: focused field is password")
            return
        }

        // 1. Copy text to system clipboard (marked sensitive on Android 13+)
        try {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clipLabel = if (isEnUi()) "Robin Dictation" else "Robin Dictado"
            val clip = ClipData.newPlainText(clipLabel, trimmed)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                clip.description.extras = PersistableBundle().apply {
                    putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
                }
            }
            clipboard.setPrimaryClip(clip)
            Toast.makeText(this, if (isEnUi()) "Copied" else "Copiado", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Log.e(TAG, "Error copying to clipboard", e)
        }

        // 2. Direct injection via AccessibilityService if active
        val injected = VoiceAccessibilityService.injectTextIntoFocusedView(trimmed)
        if (injected) {
            Toast.makeText(
                this,
                if (isEnUi()) "✓ Inserted into active field" else "✓ Inyectado en campo activo",
                Toast.LENGTH_SHORT
            ).show()
        }

        // 3. Persist to Room Database reading live DataStore preference (fail closed).
        // Uses historyScope so destroying the widget does not abort saving an already-finished dictation.
        val durationSecs = ((System.currentTimeMillis() - speechStartTime) / 1000).coerceAtLeast(1)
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
                Log.d(TAG, "Skipping saving floating transcription: saveImeFloatingHistory disabled or unavailable")
                return@launch
            }

            try {
                val repo = transcriptionRepoOverride
                    ?: (application as? RobinApplication)?.container?.transcriptionRepository
                    ?: return@launch
                repo.insert(
                    TranscriptionItem(
                        text = trimmed,
                        timestamp = System.currentTimeMillis(),
                        engine = "Widget Flotante",
                        durationSecs = durationSecs,
                        isFavorite = false,
                        source = "widget"
                    )
                )
                Log.d(TAG, "Saved floating transcription to Room DB via container")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Error saving floating transcription to DB", e)
            }
        }
    }

    override fun onDestroy() {
        isServiceDestroyed = true
        cancelPendingStartListening()
        serviceScope.cancel()
        super.onDestroy()
        isServiceRunning = false
        QuickTileVoiceService.requestRefresh(this)
        speechHelper?.destroy()
        speechHelper = null

        floatingView?.let {
            try {
                windowManager?.removeView(it)
            } catch (e: Exception) {
                Log.e(TAG, "Error removing floating view", e)
            }
        }
        floatingView = null
    }

    private fun dpToPx(dp: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            dp.toFloat(),
            resources.displayMetrics
        ).toInt()
    }

    private fun createCardDrawable(bgColor: Int, cornerRadiusPx: Int): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(bgColor)
            cornerRadius = cornerRadiusPx.toFloat()
            setStroke(dpToPx(1), Color.parseColor("#3B4252"))
        }
    }

    private fun createCircleDrawable(bgColor: Int, strokeColor: Int, strokeWidthPx: Int): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(bgColor)
            setStroke(strokeWidthPx, strokeColor)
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
