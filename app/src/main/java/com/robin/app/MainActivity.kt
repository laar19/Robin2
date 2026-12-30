package com.robin.app

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.robin.app.ui.navigation.Screen
import com.robin.app.ui.screens.*
import com.robin.app.ui.theme.MyApplicationTheme
import com.robin.app.viewmodel.*

class MainActivity : ComponentActivity() {

    private val sttViewModel: SttViewModel by viewModels()
    private val ttsViewModel: TtsViewModel by viewModels()
    private val historyViewModel: HistoryViewModel by viewModels()
    private val settingsViewModel: SettingsViewModel by viewModels()

    private val pendingOpenScreen = mutableStateOf<String?>(null)
    private val pendingRequestMic = mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        handleIncomingIntent(intent)

        setContent {
            val userSettings by settingsViewModel.userSettings.collectAsStateWithLifecycle()
            MyApplicationTheme(darkTheme = userSettings.isDarkMode) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    RobinAppNavigation(
                        sttViewModel = sttViewModel,
                        ttsViewModel = ttsViewModel,
                        historyViewModel = historyViewModel,
                        settingsViewModel = settingsViewModel,
                        initialRouteRequest = pendingOpenScreen.value,
                        autoRequestMic = pendingRequestMic.value,
                        onRouteRequestConsumed = {
                            pendingOpenScreen.value = null
                        },
                        onAutoRequestMicConsumed = {
                            pendingRequestMic.value = false
                        }
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent == null) return
        intent.getStringExtra(EXTRA_OPEN_SCREEN)?.let { route ->
            pendingOpenScreen.value = route
        }
        if (intent.getBooleanExtra(EXTRA_REQUEST_MIC, false)) {
            pendingRequestMic.value = true
        }
        if (intent.action == Intent.ACTION_SEND) {
            val uri = intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
            if (uri != null) {
                try {
                    contentResolver.openInputStream(uri)?.let { stream ->
                        val filename = com.robin.app.audio.RecordingsCleanup.sanitizeFilename(
                            uri.lastPathSegment,
                            fallbackBaseName = "shared_media_${System.currentTimeMillis()}"
                        )
                        sttViewModel.processImportedFile(stream, filename)
                    }
                } catch (e: Exception) {
                    Log.e("MainActivity", "Error handling shared media intent")
                }
            }
        }
    }

    // Localization strings helper
    object RobinTranslations {
        fun get(key: String, lang: String): String {
            val strings = mapOf(
                "app_subtitle" to Pair("Offline & cloud voice assistant", "Asistente de voz local y en nube"),
                "stt_tab" to Pair("STT (Voice)", "STT (Voz)"),
                "tts_tab" to Pair("TTS (Text)", "TTS (Texto)"),
                "quick_access_tab" to Pair("OS Voice", "Acceso SO"),
                "history_tab" to Pair("History", "Historial"),
                "title_stt" to Pair("Local STT Voice Processor", "Procesador de Voz STT Local"),
                "desc_stt" to Pair("Speak and let Robin transcribe offline or via custom API configurations.", "Habla y deja que Robin transcriba en modo offline o mediante APIs configuradas."),
                "choose_engine" to Pair("Select Voice Engine", "Selección de Motor de Voz"),
                "title_tts" to Pair("Text-to-Speech Synthesis", "Síntesis de Voz (Text-to-Speech)"),
                "desc_tts" to Pair("Write plain text to convert it into high-fidelity offline voice.", "Escribe texto plano para convertirlo en voz offline con alta calidad de entonación."),
                "choose_tts_engine" to Pair("Select TTS Engine", "Selección de Motor TTS"),
                "speech_rate" to Pair("Speed Rate", "Velocidad de Voz"),
                "pitch" to Pair("Vocal Pitch", "Tono de Voz"),
                "speak_btn" to Pair("Synthesize Speech", "Sintetizar Voz"),
                "history_title" to Pair("Processing History", "Historial de Procesamientos"),
                "history_desc" to Pair("Your audio recordings and processing logs are securely saved on local SQLite disk storage.", "Registros guardados de manera segura en la base de datos local SQLite del dispositivo."),
                "search_hist" to Pair("Search in history...", "Buscar en transcripciones..."),
                "empty_hist" to Pair("History is empty", "Historial vacío"),
                "clear_all" to Pair("Clear All History", "Limpiar Todo el Historial"),
                "stats_trans" to Pair("Transcripts", "Transcr."),
                "stats_secs" to Pair("Duration", "Duración"),
                "stats_cost" to Pair("Cost (est.)", "Costo (est.)"),
                "settings_title" to Pair("Robin AI Preferences", "Configuraciones Robin AI"),
                "theme_label" to Pair("Dark Aesthetic Theme", "Tema Estético Oscuro"),
                "lang_label" to Pair("Interface Language", "Idioma de la interfaz"),
                "retry_btn" to Pair("Retry", "Reintentar"),
                "discard_audio" to Pair("Discard Audio", "Descartar Audio"),
                "pending_retry_msg" to Pair("Saved audio ready to retry transcription", "Audio guardado listo para reintentar")
            )
            val value = strings[key] ?: return key
            return if (lang == "en") value.first else value.second
        }
    }

    companion object {
        const val EXTRA_OPEN_SCREEN = "extra_open_screen"
        const val EXTRA_REQUEST_MIC = "extra_request_mic"

        @Composable
        fun TextStyleWithSafeSize() = MaterialTheme.typography.bodyMedium

        @Composable
        fun Modifier.verticalScrollAndCompactLayout(): Modifier {
            return this.padding(bottom = 12.dp)
        }
    }
}

@Composable
fun RobinAppNavigation(
    sttViewModel: SttViewModel,
    ttsViewModel: TtsViewModel,
    historyViewModel: HistoryViewModel,
    settingsViewModel: SettingsViewModel,
    initialRouteRequest: String? = null,
    autoRequestMic: Boolean = false,
    onRouteRequestConsumed: () -> Unit = {},
    onAutoRequestMicConsumed: () -> Unit = {}
) {
    val navController = rememberNavController()
    val navBackStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = navBackStackEntry?.destination?.route
    val userSettings by settingsViewModel.userSettings.collectAsStateWithLifecycle()
    val uiLanguage = userSettings.uiLanguage

    LaunchedEffect(initialRouteRequest) {
        if (initialRouteRequest == Screen.SystemAccess.route) {
            navController.navigate(Screen.SystemAccess.route) {
                popUpTo(Screen.Stt.route) { saveState = true }
                launchSingleTop = true
                restoreState = true
            }
            onRouteRequestConsumed()
        } else if (initialRouteRequest != null) {
            onRouteRequestConsumed()
        }
    }

    val showBottomBar = currentRoute in Screen.bottomNavScreens.map { it.route }

    Scaffold(
        bottomBar = {
            if (showBottomBar) {
                NavigationBar(
                    modifier = Modifier.testTag("bottom_nav_bar"),
                    containerColor = MaterialTheme.colorScheme.surface,
                    tonalElevation = 8.dp
                ) {
                    Screen.bottomNavScreens.forEach { screen ->
                        NavigationBarItem(
                            selected = currentRoute == screen.route,
                            onClick = {
                                if (currentRoute != screen.route) {
                                    navController.navigate(screen.route) {
                                        popUpTo(Screen.Stt.route) { saveState = true }
                                        launchSingleTop = true
                                        restoreState = true
                                    }
                                }
                            },
                            icon = { Icon(screen.icon, contentDescription = null) },
                            label = {
                                Text(
                                    text = MainActivity.RobinTranslations.get(screen.titleKey, uiLanguage),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        )
                    }
                }
            }
        }
    ) { innerPadding ->
        NavHost(
            navController = navController,
            startDestination = Screen.Stt.route,
            modifier = Modifier.padding(innerPadding)
        ) {
            composable(Screen.Stt.route) {
                SttScreen(
                    viewModel = sttViewModel,
                    onNavigateToSettings = { navController.navigate(Screen.Settings.route) }
                )
            }
            composable(Screen.Tts.route) {
                TtsScreen(
                    viewModel = ttsViewModel,
                    onNavigateToSettings = { navController.navigate(Screen.Settings.route) }
                )
            }
            composable(Screen.SystemAccess.route) {
                SystemAccessScreen(
                    settingsViewModel = settingsViewModel,
                    onNavigateToSettings = { navController.navigate(Screen.Settings.route) },
                    autoRequestMic = autoRequestMic,
                    onAutoRequestMicConsumed = onAutoRequestMicConsumed
                )
            }
            composable(Screen.History.route) {
                HistoryScreen(
                    viewModel = historyViewModel,
                    onNavigateToSettings = { navController.navigate(Screen.Settings.route) }
                )
            }
            composable(Screen.Settings.route) {
                SettingsScreen(
                    viewModel = settingsViewModel,
                    onBack = { navController.popBackStack() }
                )
            }
        }
    }
}
