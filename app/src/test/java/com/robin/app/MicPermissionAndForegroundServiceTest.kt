package com.robin.app

import android.Manifest
import android.app.Application
import android.app.ForegroundServiceStartNotAllowedException
import android.content.Intent
import android.service.quicksettings.Tile
import android.view.inputmethod.EditorInfo
import androidx.test.core.app.ApplicationProvider
import com.robin.app.data.RobinUserSettings
import com.robin.app.data.SettingsRepository
import com.robin.app.speech.floating.FloatingVoiceService
import com.robin.app.speech.ime.VoiceInputMethodService
import com.robin.app.speech.tile.QuickTileVoiceService
import com.robin.app.ui.navigation.Screen
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSettings
import org.robolectric.shadows.ShadowToast

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class MicPermissionAndForegroundServiceTest {

    private lateinit var app: Application

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        FloatingVoiceService.isServiceRunning = false
        FloatingVoiceService.foregroundServiceStarterOverride = null
        FloatingVoiceService.foregroundStartNotificationOverride = null
        ShadowSettings.setCanDrawOverlays(true)
        ShadowToast.reset()
        shadowOf(app).denyPermissions(Manifest.permission.RECORD_AUDIO)
    }

    @After
    fun tearDown() {
        FloatingVoiceService.isServiceRunning = false
        FloatingVoiceService.foregroundServiceStarterOverride = null
        FloatingVoiceService.foregroundStartNotificationOverride = null
        ShadowSettings.setCanDrawOverlays(false)
        ShadowToast.reset()
        shadowOf(app).denyPermissions(Manifest.permission.RECORD_AUDIO)
    }

    @Test
    fun floatingServiceStartWithoutMicPermissionReturnsFalseAndShowsMessage() {
        var starterCalled = false
        FloatingVoiceService.foregroundServiceStarterOverride = { _, _ -> starterCalled = true }

        val startedEs = FloatingVoiceService.start(app, "es")
        assertFalse(startedEs)
        assertFalse(starterCalled)
        assertFalse(FloatingVoiceService.isServiceRunning)
        assertEquals(FloatingVoiceService.micPermissionRequiredMessage("es"), ShadowToast.getTextOfLatestToast())

        ShadowToast.reset()
        val startedEn = FloatingVoiceService.start(app, "en")
        assertFalse(startedEn)
        assertFalse(starterCalled)
        assertFalse(FloatingVoiceService.isServiceRunning)
        assertEquals(FloatingVoiceService.micPermissionRequiredMessage("en"), ShadowToast.getTextOfLatestToast())
    }

    @Test
    fun floatingServiceStartCatchesSecurityAndForegroundStartNotAllowedExceptions() {
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)

        // SecurityException
        FloatingVoiceService.foregroundServiceStarterOverride = { _, _ ->
            throw SecurityException("Mic foreground service denied")
        }
        assertFalse(FloatingVoiceService.start(app, "es"))
        assertFalse(FloatingVoiceService.isServiceRunning)
        assertEquals(FloatingVoiceService.foregroundStartFailedMessage("es"), ShadowToast.getTextOfLatestToast())

        // ForegroundServiceStartNotAllowedException (API 31+)
        ShadowToast.reset()
        FloatingVoiceService.foregroundServiceStarterOverride = { _, _ ->
            throw ForegroundServiceStartNotAllowedException("Background start blocked")
        }
        assertFalse(FloatingVoiceService.start(app, "en"))
        assertFalse(FloatingVoiceService.isServiceRunning)
        assertEquals(FloatingVoiceService.foregroundStartFailedMessage("en"), ShadowToast.getTextOfLatestToast())
    }

    @Test
    fun floatingServiceOnCreateHandlesMissingMicAndStartForegroundExceptionsSafely() {
        // 1. Missing RECORD_AUDIO in onCreate
        val noPermController = Robolectric.buildService(FloatingVoiceService::class.java).create()
        try {
            assertFalse(FloatingVoiceService.isServiceRunning)
            assertNotNull(ShadowToast.getTextOfLatestToast())
        } finally {
            noPermController.get().serviceScope.cancel()
            noPermController.destroy()
        }

        // 2. SecurityException from startForeground in onCreate
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        ShadowToast.reset()
        FloatingVoiceService.foregroundStartNotificationOverride = {
            throw SecurityException("Cannot start mic FGS")
        }
        val secController = Robolectric.buildService(FloatingVoiceService::class.java).create()
        try {
            assertFalse(FloatingVoiceService.isServiceRunning)
            assertNotNull(ShadowToast.getTextOfLatestToast())
        } finally {
            secController.get().serviceScope.cancel()
            secController.destroy()
        }

        // 3. ForegroundServiceStartNotAllowedException from startForeground in onCreate
        ShadowToast.reset()
        FloatingVoiceService.foregroundStartNotificationOverride = {
            throw ForegroundServiceStartNotAllowedException("FGS start not allowed")
        }
        val fgsController = Robolectric.buildService(FloatingVoiceService::class.java).create()
        try {
            assertFalse(FloatingVoiceService.isServiceRunning)
            assertNotNull(ShadowToast.getTextOfLatestToast())
        } finally {
            fgsController.get().serviceScope.cancel()
            fgsController.destroy()
        }
    }

    @Test
    fun quickTileWithoutMicPermissionStaysInactiveAndOpensSystemAccessToRequestMic() {
        val controller = Robolectric.buildService(QuickTileVoiceService::class.java).create()
        val tileService = controller.get()
        var launchedIntent: Intent? = null
        tileService.overlayPermissionOverride = { true }
        tileService.launchIntentOverride = { launchedIntent = it }

        tileService.onClick()
        assertFalse(FloatingVoiceService.isServiceRunning)
        assertNotNull("QuickTile must open Robin when RECORD_AUDIO is missing", launchedIntent)
        assertEquals(Screen.SystemAccess.route, launchedIntent?.getStringExtra(MainActivity.EXTRA_OPEN_SCREEN))
        assertTrue(launchedIntent?.getBooleanExtra(MainActivity.EXTRA_REQUEST_MIC, false) == true)
        assertNotNull(ShadowToast.getTextOfLatestToast())
        // Note: Robolectric 4.16.1 ShadowTileService throws ClassCastException in Service.onDestroy()
    }

    @Test
    fun quickTileDoesNotMarkActiveIfServiceStartFailsOrIsNotYetRunning() {
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        val controller = Robolectric.buildService(QuickTileVoiceService::class.java).create()
        val tileService = controller.get()
        tileService.overlayPermissionOverride = { true }
        val mockTile = tileService.qsTile

        // Starter succeeds asynchronously WITHOUT setting isServiceRunning = true yet
        FloatingVoiceService.foregroundServiceStarterOverride = { _, _ -> }
        tileService.onClick()
        assertFalse(FloatingVoiceService.isServiceRunning)
        if (mockTile != null) {
            assertEquals(Tile.STATE_INACTIVE, mockTile.state)
        }

        // Starter throws SecurityException
        FloatingVoiceService.foregroundServiceStarterOverride = { _, _ ->
            throw SecurityException("Denied")
        }
        tileService.onClick()
        assertFalse(FloatingVoiceService.isServiceRunning)
        if (mockTile != null) {
            assertEquals(Tile.STATE_INACTIVE, mockTile.state)
        }
        // Note: Robolectric 4.16.1 ShadowTileService throws ClassCastException in Service.onDestroy()
    }

    @Test
    fun imeWithoutMicPermissionShowsEsEnMessageAndOpenRobinButton() {
        val controller = Robolectric.buildService(VoiceInputMethodService::class.java)
        val ime = controller.get()
        val settingsFlow = MutableStateFlow(RobinUserSettings(uiLanguage = "es"))
        val fakeSettingsRepo = object : SettingsRepository(app) {
            override val userSettingsFlow: Flow<RobinUserSettings> = settingsFlow
        }
        val testScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        var openedIntent: Intent? = null
        ime.settingsRepoOverride = fakeSettingsRepo
        ime.serviceScope = testScope
        ime.recordAudioPermissionOverride = { false }
        ime.editorInfoOverride = { EditorInfo() }
        ime.openAppIntentOverride = { openedIntent = it }

        try {
            controller.create()
            ime.onCreateInputView()

            // ES
            settingsFlow.value = settingsFlow.value.copy(uiLanguage = "es")
            ime.setUiLanguageForTest("es")
            ime.toggleSpeechRecognition()
            assertEquals(VoiceInputMethodService.micPermissionRequiredMessage("es"), ime.getStatusTextForTest())
            assertEquals(VoiceInputMethodService.micPermissionRequiredMessage("es"), ime.getPreviewTextForTest())
            assertTrue(ime.isPermissionButtonVisibleForTest())

            // Clicking button opens Robin SystemAccess with EXTRA_REQUEST_MIC
            ime.clickPermissionButtonForTest()
            assertNotNull(openedIntent)
            assertEquals(Screen.SystemAccess.route, openedIntent?.getStringExtra(MainActivity.EXTRA_OPEN_SCREEN))
            assertTrue(openedIntent?.getBooleanExtra(MainActivity.EXTRA_REQUEST_MIC, false) == true)

            // EN
            settingsFlow.value = settingsFlow.value.copy(uiLanguage = "en")
            ime.setUiLanguageForTest("en")
            ime.toggleSpeechRecognition()
            assertEquals(VoiceInputMethodService.micPermissionRequiredMessage("en"), ime.getStatusTextForTest())
            assertEquals(VoiceInputMethodService.micPermissionRequiredMessage("en"), ime.getPreviewTextForTest())
            assertTrue(ime.isPermissionButtonVisibleForTest())

            // Once permission granted, button hides on onStartInput
            ime.recordAudioPermissionOverride = { true }
            ime.onStartInput(EditorInfo(), restarting = false)
            assertFalse(ime.isPermissionButtonVisibleForTest())
        } finally {
            testScope.cancel()
            controller.destroy()
        }
    }
}
