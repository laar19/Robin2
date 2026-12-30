package com.robin.app

import android.app.Application
import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import com.robin.app.speech.ModelDownloadManager
import com.robin.app.ui.screens.SettingsScreen
import com.robin.app.ui.screens.SttScreen
import com.robin.app.ui.screens.SystemAccessScreen
import com.robin.app.ui.theme.MyApplicationTheme
import com.robin.app.viewmodel.HistoryViewModel
import com.robin.app.viewmodel.SettingsViewModel
import com.robin.app.viewmodel.SttViewModel
import com.robin.app.viewmodel.TtsViewModel
import org.junit.After
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class RobinComposeUiTest {

    @get:Rule
    val testTimeout = MainThreadTimeoutRule(60, TimeUnit.SECONDS)

    @get:Rule
    val composeTestRule = createComposeRule()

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
        shadowOf(android.os.Looper.getMainLooper()).idle()
        app.replaceContainerForTest(previousContainer)
        testDataStore.close()
    }

    private fun <T : ViewModel> track(vm: T): T {
        vmStore.put("vm_${nextVmKey++}", vm)
        return vm
    }

    @Test
    fun testUninstalledEngineShowsDownloadButton() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        // Ensure vosk_es is deleted so it is not installed
        ModelDownloadManager.deleteModel(app, "vosk_es")
        ModelDownloadManager.deleteModel(app, "vosk_en")
        ModelDownloadManager.deleteModel(app, ModelDownloadManager.WHISPER_TINY)
        ModelDownloadManager.deleteModel(app, ModelDownloadManager.PIPER_ES)
        ModelDownloadManager.deleteModel(app, ModelDownloadManager.PIPER_EN)

        val sttViewModel = track(SttViewModel(app))

        composeTestRule.setContent {
            MyApplicationTheme {
                SttScreen(
                    viewModel = sttViewModel,
                    onNavigateToSettings = {}
                )
            }
        }

        composeTestRule.waitForIdle()

        // Verify that the download button for Vosk is shown with tag and text "Descargar"
        composeTestRule.onNodeWithTag("download_vosk_button")
            .performScrollTo()
            .assertIsDisplayed()
        composeTestRule.onNodeWithText("Descargar Vosk (es)", substring = true)
            .assertIsDisplayed()

        // Ready Offline badge should NOT appear when no local model is installed
        composeTestRule.onNodeWithText("Ready Offline").assertDoesNotExist()
        composeTestRule.onNodeWithText("Listo Offline").assertDoesNotExist()
    }

    @Test
    fun testApiKeyFieldHiddenByDefaultAndToggled() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val settingsViewModel = track(SettingsViewModel(app))

        composeTestRule.setContent {
            MyApplicationTheme {
                SettingsScreen(
                    viewModel = settingsViewModel,
                    onBack = {}
                )
            }
        }

        composeTestRule.waitForIdle()

        // 1. Scroll to and verify API Key field is displayed and masked as password by default
        val apiKeyNode = composeTestRule.onNodeWithTag("whisper_api_key_input")
        apiKeyNode.performScrollTo()
        apiKeyNode.assertIsDisplayed()
        apiKeyNode.assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Password))

        // 2. Verify Whisper Model field is also visible in Settings
        val whisperModelNode = composeTestRule.onNodeWithTag("whisper_model_input")
        whisperModelNode.performScrollTo()
        whisperModelNode.assertIsDisplayed()

        // 3. Click visibility toggle and verify password masking is removed
        val toggleButton = composeTestRule.onNodeWithTag("toggle_whisper_key_visibility")
        toggleButton.performScrollTo()
        toggleButton.assertIsDisplayed()
        toggleButton.performClick()
        composeTestRule.waitForIdle()

        apiKeyNode.assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.Password))
    }

    @Test
    fun testSettingsButtonAccessibleAt320dpWithLargeFontAndNavigatesToSettings() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val sttViewModel = track(SttViewModel(app))
        val ttsViewModel = track(TtsViewModel(app))
        val historyViewModel = track(HistoryViewModel(app))
        val settingsViewModel = track(SettingsViewModel(app))

        composeTestRule.setContent {
            val baseDensity = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(density = baseDensity.density, fontScale = 1.6f)
            ) {
                MyApplicationTheme {
                    Box(modifier = Modifier.width(320.dp)) {
                        RobinAppNavigation(
                            sttViewModel = sttViewModel,
                            ttsViewModel = ttsViewModel,
                            historyViewModel = historyViewModel,
                            settingsViewModel = settingsViewModel
                        )
                    }
                }
            }
        }

        composeTestRule.waitForIdle()

        val settingsButton = composeTestRule.onNodeWithTag("settings_button")
        settingsButton.assertIsDisplayed()

        val bounds = settingsButton.getBoundsInRoot()
        assertTrue(
            "Settings button width must be >= 48.dp at 320dp screen & 1.6x fontScale, was ${bounds.width}",
            bounds.width >= 47.9.dp
        )
        assertTrue(
            "Settings button height must be >= 48.dp at 320dp screen & 1.6x fontScale, was ${bounds.height}",
            bounds.height >= 47.9.dp
        )

        settingsButton.performClick()
        composeTestRule.waitForIdle()

        // Confirm navigation to SettingsScreen succeeded
        composeTestRule.onNodeWithTag("whisper_api_key_input")
            .performScrollTo()
            .assertIsDisplayed()
    }

    @Test
    fun testReadyOfflineBadgeShownWhenLocalModelInstalled() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val whisperDir = ModelDownloadManager.getModelDirectory(app, ModelDownloadManager.WHISPER_TINY).apply { mkdirs() }
        val marker = File(whisperDir, "installed.json").apply {
            writeText("""{"id":"${ModelDownloadManager.WHISPER_TINY}","installedAt":1700000000000}""")
        }

        try {
            val sttViewModel = track(SttViewModel(app))
            composeTestRule.setContent {
                MyApplicationTheme {
                    SttScreen(viewModel = sttViewModel, onNavigateToSettings = {})
                }
            }
            composeTestRule.waitForIdle()

            composeTestRule.onNodeWithText("Listo Offline")
                .assertIsDisplayed()
        } finally {
            marker.delete()
            whisperDir.deleteRecursively()
        }
    }

    @Test
    fun testAccessibilityConsentDialogCancelDoesNotLaunchSettings() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val settingsViewModel = track(SettingsViewModel(app))
        shadowOf(app).clearNextStartedActivities()

        composeTestRule.setContent {
            MyApplicationTheme {
                SystemAccessScreen(
                    settingsViewModel = settingsViewModel,
                    onNavigateToSettings = {}
                )
            }
        }

        composeTestRule.waitForIdle()

        composeTestRule.onNodeWithTag("accessibility_settings_button")
            .performScrollTo()
            .performClick()
        composeTestRule.waitForIdle()

        // Consent dialog appears
        composeTestRule.onNodeWithTag("accessibility_consent_cancel")
            .assertIsDisplayed()
            .performClick()
        composeTestRule.waitForIdle()

        // Dialog dismissed and no accessibility settings intent was launched
        composeTestRule.onNodeWithTag("accessibility_consent_cancel").assertDoesNotExist()
        val started: Intent? = shadowOf(app).nextStartedActivity
        assertNull("Canceling consent dialog must not open ${Settings.ACTION_ACCESSIBILITY_SETTINGS}", started)
    }

    @Test
    fun testImportMediaButtonReachableAndAboveBottomBarAt320x568dp() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val sttViewModel = track(SttViewModel(app))
        val ttsViewModel = track(TtsViewModel(app))
        val historyViewModel = track(HistoryViewModel(app))
        val settingsViewModel = track(SettingsViewModel(app))

        composeTestRule.setContent {
            MyApplicationTheme {
                Box(modifier = Modifier.size(width = 320.dp, height = 568.dp)) {
                    RobinAppNavigation(
                        sttViewModel = sttViewModel,
                        ttsViewModel = ttsViewModel,
                        historyViewModel = historyViewModel,
                        settingsViewModel = settingsViewModel
                    )
                }
            }
        }

        composeTestRule.waitForIdle()

        val importButton = composeTestRule.onNodeWithTag("import_media_button")
        importButton.performScrollTo()
        importButton.assertIsDisplayed()

        val importBounds = importButton.getBoundsInRoot()
        val navBarBounds = composeTestRule.onNodeWithTag("bottom_nav_bar").getBoundsInRoot()
        assertTrue(
            "Import Media button bottom (${importBounds.bottom}) must be above Bottom NavigationBar top (${navBarBounds.top})",
            importBounds.bottom <= navBarBounds.top + 0.5.dp
        )
    }
}
