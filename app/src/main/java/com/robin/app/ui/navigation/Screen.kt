package com.robin.app.ui.navigation

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.RecordVoiceOver
import androidx.compose.material.icons.filled.Settings
import androidx.compose.ui.graphics.vector.ImageVector

/**
 * Type-safe navigation destinations for Robin.
 */
sealed class Screen(val route: String, val titleKey: String, val icon: ImageVector) {
    object Stt : Screen("stt", "stt_tab", Icons.Default.Mic)
    object Tts : Screen("tts", "tts_tab", Icons.Default.RecordVoiceOver)
    object SystemAccess : Screen("system_access", "quick_access_tab", Icons.Default.GraphicEq)
    object History : Screen("history", "history_tab", Icons.Default.History)
    object Settings : Screen("settings", "settings_title", Icons.Default.Settings)

    companion object {
        // Computed property avoids sealed-class static init cycle where referencing
        // Screen.SystemAccess before Screen captures null in a cached list.
        val bottomNavScreens: List<Screen>
            get() = listOf(Stt, Tts, SystemAccess, History)
    }
}
