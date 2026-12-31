package com.robin.app.speech.tile

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast
import com.robin.app.MainActivity
import com.robin.app.RobinApplication
import com.robin.app.speech.floating.FloatingVoiceService
import com.robin.app.ui.navigation.Screen
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

/**
 * Quick Settings Tile service that allows enabling/disabling the floating voice
 * dictation bubble directly from the Android Quick Settings panel.
 */
class QuickTileVoiceService : TileService() {

    companion object {
        fun requestRefresh(context: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                try {
                    requestListeningState(
                        context.applicationContext,
                        ComponentName(context.applicationContext, QuickTileVoiceService::class.java)
                    )
                } catch (_: Exception) {
                    // Safe no-op in tests or environments without QS service
                }
            }
        }
    }

    internal var overlayPermissionOverride: (() -> Boolean)? = null
    internal var launchIntentOverride: ((Intent) -> Unit)? = null
    internal var ioDispatcher: CoroutineDispatcher = Dispatchers.IO
    internal var mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate
    private val tileScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var cachedUiLanguage: String =
        if (Locale.getDefault().language == "en") "en" else "es"

    private fun uiLang(): String = cachedUiLanguage

    private fun refreshUiLanguageAsync() {
        val repo = (application as? RobinApplication)?.container?.settingsRepository ?: return
        tileScope.launch(ioDispatcher) {
            val loaded = try {
                repo.userSettingsFlow.first().uiLanguage
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                return@launch
            }
            withContext(mainDispatcher) {
                cachedUiLanguage = loaded
                updateTileState()
            }
        }
    }

    private fun canDrawOverlaysCompat(): Boolean =
        overlayPermissionOverride?.invoke() ?: Settings.canDrawOverlays(this)

    override fun onStartListening() {
        super.onStartListening()
        updateTileState()
        refreshUiLanguageAsync()
    }

    override fun onDestroy() {
        tileScope.cancel()
        super.onDestroy()
    }

    override fun onClick() {
        super.onClick()
        val lang = uiLang()

        if (!FloatingVoiceService.hasRecordAudioPermission(this)) {
            setTileInactive()
            Toast.makeText(
                this,
                FloatingVoiceService.micPermissionRequiredMessage(lang),
                Toast.LENGTH_LONG
            ).show()
            val openAppIntent = Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                putExtra(MainActivity.EXTRA_OPEN_SCREEN, Screen.SystemAccess.route)
                putExtra(MainActivity.EXTRA_REQUEST_MIC, true)
            }
            openIntentAndCollapse(openAppIntent)
            return
        }

        if (!canDrawOverlaysCompat()) {
            setTileInactive()
            Toast.makeText(
                this,
                if (lang == "en") "Overlay permission is required for the floating bubble"
                else "Se requiere permiso de superposición para la burbuja",
                Toast.LENGTH_LONG
            ).show()
            val overlayIntent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            openIntentAndCollapse(overlayIntent)
            return
        }

        if (FloatingVoiceService.isServiceRunning) {
            FloatingVoiceService.stop(this)
            setTileInactive()
            Toast.makeText(
                this,
                if (lang == "en") "Floating dictation bubble disabled"
                else "Burbuja de dictado desactivada",
                Toast.LENGTH_SHORT
            ).show()
        } else {
            val started = FloatingVoiceService.start(this, lang)
            // Only mark tile active when the service is actually running; otherwise
            // FloatingVoiceService.onCreate() triggers requestRefresh() once foreground starts.
            if (started && FloatingVoiceService.isServiceRunning) {
                setTileActive()
                Toast.makeText(
                    this,
                    if (lang == "en") "Floating dictation bubble active"
                    else "Burbuja de dictado activada sobre la pantalla",
                    Toast.LENGTH_SHORT
                ).show()
            } else {
                setTileInactive()
            }
        }
    }

    private fun openIntentAndCollapse(intent: Intent) {
        val override = launchIntentOverride
        if (override != null) {
            override(intent)
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pendingIntent = PendingIntent.getActivity(
                this,
                0,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            startActivityAndCollapse(pendingIntent)
        } else {
            startActivityAndCollapseLegacy(intent)
        }
    }

    private fun updateTileState() {
        val tile = qsTile ?: return
        val isEn = uiLang().equals("en", ignoreCase = true)
        if (FloatingVoiceService.isServiceRunning) {
            tile.state = Tile.STATE_ACTIVE
            tile.label = if (isEn) "Robin Dictation" else "Dictado Robin"
            tile.contentDescription = if (isEn) "Voice dictation active" else "Dictado por voz activo"
        } else {
            tile.state = Tile.STATE_INACTIVE
            tile.label = if (isEn) "Robin Dictation" else "Dictado Robin"
            tile.contentDescription = if (isEn) "Voice dictation inactive" else "Dictado por voz inactivo"
        }
        tile.updateTile()
    }

    private fun setTileActive() {
        val tile = qsTile ?: return
        val isEn = uiLang().equals("en", ignoreCase = true)
        tile.state = Tile.STATE_ACTIVE
        tile.label = if (isEn) "Robin Dictation" else "Dictado Robin"
        tile.contentDescription = if (isEn) "Voice dictation active" else "Dictado por voz activo"
        tile.updateTile()
    }

    private fun setTileInactive() {
        val tile = qsTile ?: return
        val isEn = uiLang().equals("en", ignoreCase = true)
        tile.state = Tile.STATE_INACTIVE
        tile.label = if (isEn) "Robin Dictation" else "Dictado Robin"
        tile.contentDescription = if (isEn) "Voice dictation inactive" else "Dictado por voz inactivo"
        tile.updateTile()
    }

    @Suppress("DEPRECATION")
    @android.annotation.SuppressLint("StartActivityAndCollapseDeprecated")
    private fun startActivityAndCollapseLegacy(intent: Intent) {
        startActivityAndCollapse(intent)
    }
}
