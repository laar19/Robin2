package com.robin.app

import android.app.Application
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import com.robin.app.speech.ModelDownloadManager
import com.robin.app.ui.screens.SettingsScreen
import com.robin.app.ui.screens.SttScreen
import com.robin.app.ui.theme.MyApplicationTheme
import com.robin.app.viewmodel.SettingsViewModel
import com.robin.app.viewmodel.SttViewModel
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class RobinComposeUiTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    @Test
    fun testUninstalledEngineShowsDownloadButton() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        // Ensure vosk_es is deleted so it is not installed
        ModelDownloadManager.deleteModel(app, "vosk_es")
        ModelDownloadManager.deleteModel(app, "vosk_en")

        val sttViewModel = SttViewModel(app)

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
    }

    @Test
    fun testApiKeyFieldHiddenByDefaultAndToggled() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val settingsViewModel = SettingsViewModel(app)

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

        // 2. Click visibility toggle and verify password masking is removed
        val toggleButton = composeTestRule.onNodeWithTag("toggle_whisper_key_visibility")
        toggleButton.performScrollTo()
        toggleButton.assertIsDisplayed()
        toggleButton.performClick()
        composeTestRule.waitForIdle()

        apiKeyNode.assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.Password))
    }
}
