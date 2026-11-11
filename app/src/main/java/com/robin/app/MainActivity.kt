package com.robin.app

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import android.Manifest
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.foundation.Image
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.layout.ContentScale
import com.robin.app.data.TranscriptionItem
import com.robin.app.ui.components.CleanPulsatingSoundwaves
import com.robin.app.ui.components.GeometricRobinBirdCanvas
import com.robin.app.ui.theme.MyApplicationTheme
import com.robin.app.viewmodel.MainViewModel
import com.robin.app.speech.ModelDownloadManager
import com.robin.app.speech.SpeechModel
import com.robin.app.speech.ModelState
import com.robin.app.speech.DownloadStatus

class MainActivity : ComponentActivity() {
    private val viewModel: MainViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val darkModeState by viewModel.isDarkMode.collectAsStateWithLifecycle()
            MyApplicationTheme(darkTheme = darkModeState) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    RobinMainScreen(viewModel = viewModel)
                }
            }
        }
    }
}

@Composable
fun RobinMainScreen(viewModel: MainViewModel) {
    val context = LocalContext.current
    var currentTab by remember { mutableStateOf(0) } // 0: STT, 1: TTS, 2: System Dictation, 3: History/Settings
    var showSettings by remember { mutableStateOf(false) }
    
    val uiLanguage by viewModel.uiLanguage.collectAsStateWithLifecycle()
    val statusLabel by viewModel.statusLabel.collectAsStateWithLifecycle()
    val isListening by viewModel.isListening.collectAsStateWithLifecycle()
    val liveTranscript by viewModel.liveTranscript.collectAsStateWithLifecycle()
    val matchError by viewModel.matchError.collectAsStateWithLifecycle()
    val progressBar by viewModel.progressBar.collectAsStateWithLifecycle()

    // File Pick launcher to import files
    val filePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        uri?.let {
            try {
                context.contentResolver.openInputStream(it)?.use { stream ->
                    val filename = it.path?.substringAfterLast("/") ?: "audio_archivo.m4a"
                    viewModel.processImportedFile(stream, filename)
                }
            } catch (e: Exception) {
                Toast.makeText(context, "Error cargando archivo: ${e.message}", Toast.LENGTH_SHORT).show()
            }
        }
    }

    if (showSettings) {
        SettingsDialog(viewModel = viewModel, onDismiss = { showSettings = false })
    }

    Scaffold(
        bottomBar = {
            NavigationBar(
                containerColor = MaterialTheme.colorScheme.surface,
                tonalElevation = 8.dp
            ) {
                NavigationBarItem(
                    selected = currentTab == 0,
                    onClick = { currentTab = 0 },
                    icon = { Icon(if (currentTab == 0) Icons.Filled.Mic else Icons.Outlined.Mic, contentDescription = "Transcripción") },
                    label = { Text(RobinTranslations.get("stt_tab", uiLanguage), style = TextStyleWithSafeSize()) }
                )
                NavigationBarItem(
                    selected = currentTab == 1,
                    onClick = { currentTab = 1 },
                    icon = { Icon(if (currentTab == 1) Icons.Filled.VolumeUp else Icons.Outlined.VolumeUp, contentDescription = "Síntesis") },
                    label = { Text(RobinTranslations.get("tts_tab", uiLanguage), style = TextStyleWithSafeSize()) }
                )
                NavigationBarItem(
                    selected = currentTab == 2,
                    onClick = { currentTab = 2 },
                    icon = { Icon(if (currentTab == 2) Icons.Filled.Widgets else Icons.Outlined.Widgets, contentDescription = "Acceso SO") },
                    label = { Text(RobinTranslations.get("quick_access_tab", uiLanguage), style = TextStyleWithSafeSize()) }
                )
                NavigationBarItem(
                    selected = currentTab == 3,
                    onClick = { currentTab = 3 },
                    icon = { Icon(if (currentTab == 3) Icons.Filled.History else Icons.Outlined.History, contentDescription = "Historial") },
                    label = { Text(RobinTranslations.get("history_tab", uiLanguage), style = TextStyleWithSafeSize()) }
                )
            }
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(horizontal = 16.dp)
        ) {
            // Elegant top branding Header
            RobinHeaderSection(
                viewModel = viewModel, 
                statusText = statusLabel,
                onSettingsClick = { showSettings = true }
            )

            AnimatedVisibility(
                visible = progressBar != null,
                enter = fadeIn(),
                exit = fadeOut()
            ) {
                progressBar?.let {
                    LinearProgressIndicator(
                        progress = { it },
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 8.dp)
                            .clip(RoundedCornerShape(4.dp)),
                        color = MaterialTheme.colorScheme.primary,
                        trackColor = MaterialTheme.colorScheme.surfaceVariant
                    )
                }
            }

            val pendingRetry by viewModel.pendingRetry.collectAsStateWithLifecycle()

            if (matchError != null || pendingRetry != null) {
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 8.dp),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                imageVector = Icons.Default.Warning,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.error,
                                modifier = Modifier.size(20.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = matchError ?: RobinTranslations.get("pending_retry_msg", uiLanguage),
                                color = MaterialTheme.colorScheme.onErrorContainer,
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.weight(1f)
                            )
                        }

                        if (pendingRetry != null) {
                            Spacer(modifier = Modifier.height(10.dp))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.End
                            ) {
                                TextButton(
                                    onClick = { viewModel.discardPendingAudio() }
                                ) {
                                    Text(
                                        RobinTranslations.get("discard_audio", uiLanguage),
                                        color = MaterialTheme.colorScheme.onErrorContainer
                                    )
                                }
                                Spacer(modifier = Modifier.width(8.dp))
                                Button(
                                    onClick = { viewModel.retryPendingWhisperApi() },
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = MaterialTheme.colorScheme.error,
                                        contentColor = MaterialTheme.colorScheme.onError
                                    )
                                ) {
                                    Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text(RobinTranslations.get("retry_btn", uiLanguage))
                                }
                            }
                        }
                    }
                }
            }

            // Tab shifting
            when (currentTab) {
                0 -> SpeechToTextTab(
                    viewModel = viewModel,
                    isListening = isListening,
                    liveTranscript = liveTranscript,
                    onImportClick = {
                        // Open picker search
                        filePickerLauncher.launch(arrayOf("*/*"))
                    }
                )
                1 -> TextToSpeechTab(viewModel = viewModel)
                2 -> com.robin.app.ui.components.QuickAccessSystemScreen(uiLanguage = uiLanguage)
                3 -> ActivityAndSettingsTab(viewModel = viewModel)
            }
        }
    }
}

@Composable
fun RobinHeaderSection(viewModel: MainViewModel, statusText: String, onSettingsClick: () -> Unit) {
    val darkMode by viewModel.isDarkMode.collectAsStateWithLifecycle()
    val context = LocalContext.current

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .statusBarsPadding()
            .padding(vertical = 14.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            // Premium app logo box customized with the newly uploaded branding
            Box(
                modifier = Modifier
                    .size(42.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color.White)
                    .clickable {
                        Toast.makeText(context, "Robin Smart Voice Assistant", Toast.LENGTH_SHORT).show()
                    },
                contentAlignment = Alignment.Center
            ) {
                Image(
                    painter = painterResource(id = R.drawable.app_logo),
                    contentDescription = "Robin App Logo",
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Crop
                )
            }
            Spacer(modifier = Modifier.width(12.dp))
            Column {
                Text(
                    text = "Robin",
                    style = MaterialTheme.typography.titleLarge.copy(
                        fontWeight = FontWeight.Bold,
                        letterSpacing = (-0.5).sp,
                        color = MaterialTheme.colorScheme.onBackground
                    )
                )
                Text(
                    text = "v2.3.1-debug",
                    style = MaterialTheme.typography.labelSmall.copy(
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                        letterSpacing = 1.sp
                    )
                )
            }
        }

        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            // Display motor active tag
            Surface(
                color = MaterialTheme.colorScheme.primary.copy(alpha = 0.15f),
                shape = RoundedCornerShape(8.dp),
                modifier = Modifier.padding(end = 4.dp)
            ) {
                Text(
                    text = statusText,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                )
            }

            IconButton(
                onClick = onSettingsClick,
                modifier = Modifier
                    .size(40.dp)
                    .background(MaterialTheme.colorScheme.surface, CircleShape)
            ) {
                Icon(
                    imageVector = Icons.Default.Settings,
                    contentDescription = "Configuraciones",
                    tint = MaterialTheme.colorScheme.primary
                )
            }
        }
    }
}

@Composable
fun SpeechToTextTab(
    viewModel: MainViewModel,
    isListening: Boolean,
    liveTranscript: String,
    onImportClick: () -> Unit
) {
    val currentEngine by viewModel.chosenEngine.collectAsStateWithLifecycle()
    val currentLanguage by viewModel.currentLanguage.collectAsStateWithLifecycle()
    val uiLanguage by viewModel.uiLanguage.collectAsStateWithLifecycle()
    val context = LocalContext.current

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { isGranted: Boolean ->
        if (isGranted) {
            viewModel.startRecording()
        } else {
            Toast.makeText(
                context, 
                if (uiLanguage == "en") "Microphone permission is required to process voice." else "Se requiere permiso de micrófono para procesar voz.", 
                Toast.LENGTH_LONG
            ).show()
        }
    }

    val isVoskDownloaded by viewModel.isVoskDownloaded.collectAsStateWithLifecycle()
    val isWhisperDownloaded by viewModel.isWhisperDownloaded.collectAsStateWithLifecycle()
    val isPiperDownloaded by viewModel.isPiperDownloaded.collectAsStateWithLifecycle()
    val modelStatesMap by viewModel.modelStatesMap.collectAsStateWithLifecycle()

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScrollAndCompactLayout(),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        // 1. Native Engines Status Card (Geometric Balance Theme Style)
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(
                containerColor = Color(0xFFD4E8E0) // Soft Pastel Mint Green (#D4E8E0)
            ),
            shape = RoundedCornerShape(24.dp), // rounded-3xl
            elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Native Engines",
                        style = MaterialTheme.typography.labelLarge.copy(
                            fontWeight = FontWeight.Bold,
                            color = Color(0xFF334155), // slate-700
                            letterSpacing = (-0.3).sp
                        )
                    )
                    Surface(
                        color = Color.White.copy(alpha = 0.6f),
                        shape = RoundedCornerShape(10.dp)
                    ) {
                        Text(
                            text = "Ready Offline",
                            fontSize = 9.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color(0xFF047857), // emerald-700
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                        )
                    }
                }
                
                Spacer(modifier = Modifier.height(12.dp))
                
                // Grid of 4 native processes (Vosk STT, Whisper.cpp, Piper TTS, Android TTS)
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        EngineListItem(name = "Vosk STT", downloaded = isVoskDownloaded, modifier = Modifier.weight(1f))
                        EngineListItem(name = "Whisper.cpp", downloaded = isWhisperDownloaded, modifier = Modifier.weight(1f))
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        EngineListItem(name = "Piper TTS", downloaded = isPiperDownloaded, modifier = Modifier.weight(1f))
                        EngineListItem(name = "Android TTS", downloaded = true, modifier = Modifier.weight(1f))
                    }
                }
            }
        }

        // 2. STT Engine configuration
        val uiLanguage by viewModel.uiLanguage.collectAsStateWithLifecycle()
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            shape = RoundedCornerShape(16.dp),
            elevation = CardDefaults.cardElevation(2.dp)
        ) {
            Column(modifier = Modifier.padding(14.dp)) {
                Text(
                    text = RobinTranslations.get("choose_engine", uiLanguage),
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                    color = MaterialTheme.colorScheme.onSurface
                )
                Spacer(modifier = Modifier.height(10.dp))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    val notAvailableText = RobinTranslations.get("not_available_yet", uiLanguage)
                    val androidSttLabel = if (viewModel.isSpeechOnDevice()) {
                        if (uiLanguage == "en") "Android STT (Offline)" else "Android STT (Offline)"
                    } else {
                        if (uiLanguage == "en") "Android STT (Google network)" else "Android STT (red de Google)"
                    }

                    val voskModelId = if (currentLanguage == "en") "vosk_en" else "vosk_es"
                    val isVoskInstalledForLang = modelStatesMap[voskModelId]?.status == com.robin.app.speech.DownloadStatus.INSTALLED ||
                            com.robin.app.speech.ModelDownloadManager.isModelDownloaded(context, voskModelId)

                    // 1. Android STT
                    Button(
                        onClick = { viewModel.setChosenEngine("android_stt") },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (currentEngine == "android_stt") MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant,
                            contentColor = if (currentEngine == "android_stt") MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant
                        ),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                    ) {
                        Text(androidSttLabel, style = TextStyleWithSafeSize().copy(fontSize = 11.sp, fontWeight = FontWeight.Bold))
                    }

                    // 2. Vosk STT (Offline) - Enabled only if model is installed; otherwise shows "Descargar" button
                    if (isVoskInstalledForLang) {
                        Button(
                            onClick = { viewModel.setChosenEngine("vosk") },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = if (currentEngine == "vosk") MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant,
                                contentColor = if (currentEngine == "vosk") MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant
                            ),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                        ) {
                            Text("Vosk STT (Offline)", style = TextStyleWithSafeSize().copy(fontSize = 11.sp, fontWeight = FontWeight.Bold))
                        }
                    } else {
                        FilledTonalButton(
                            onClick = { viewModel.downloadModel(voskModelId) },
                            colors = ButtonDefaults.filledTonalButtonColors(
                                containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                                contentColor = MaterialTheme.colorScheme.onTertiaryContainer
                            ),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                        ) {
                            Icon(Icons.Default.Download, contentDescription = null, modifier = Modifier.size(13.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(
                                text = if (uiLanguage == "en") "Download Vosk ($currentLanguage)" else "Descargar Vosk ($currentLanguage)",
                                style = TextStyleWithSafeSize().copy(fontSize = 11.sp, fontWeight = FontWeight.Bold)
                            )
                        }
                    }

                    // 3. Whisper Local (Offline) powered by sherpa-onnx
                    val isWhisperInstalled = isWhisperDownloaded ||
                            modelStatesMap[com.robin.app.speech.ModelDownloadManager.WHISPER_TINY]?.status == com.robin.app.speech.DownloadStatus.INSTALLED ||
                            com.robin.app.speech.ModelDownloadManager.isModelDownloaded(context, com.robin.app.speech.ModelDownloadManager.WHISPER_TINY)

                    if (isWhisperInstalled) {
                        Button(
                            onClick = { viewModel.setChosenEngine("whisper_cpp") },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = if (currentEngine == "whisper_cpp") MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant,
                                contentColor = if (currentEngine == "whisper_cpp") MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant
                            ),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                        ) {
                            Text("Whisper Local (Offline)", style = TextStyleWithSafeSize().copy(fontSize = 11.sp, fontWeight = FontWeight.Bold))
                        }
                    } else {
                        FilledTonalButton(
                            onClick = { viewModel.downloadModel(com.robin.app.speech.ModelDownloadManager.WHISPER_TINY) },
                            colors = ButtonDefaults.filledTonalButtonColors(
                                containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                                contentColor = MaterialTheme.colorScheme.onTertiaryContainer
                            ),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                        ) {
                            Icon(Icons.Default.Download, contentDescription = null, modifier = Modifier.size(13.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(
                                text = if (uiLanguage == "en") "Download Whisper Tiny" else "Descargar Whisper Tiny",
                                style = TextStyleWithSafeSize().copy(fontSize = 11.sp, fontWeight = FontWeight.Bold)
                            )
                        }
                    }

                    // 4. Whisper API
                    Button(
                        onClick = { viewModel.setChosenEngine("whisper_api") },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (currentEngine == "whisper_api") MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant,
                            contentColor = if (currentEngine == "whisper_api") MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant
                        ),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                    ) {
                        Text("Whisper API", style = TextStyleWithSafeSize().copy(fontSize = 11.sp, fontWeight = FontWeight.Bold))
                    }

                    // 5. Gemini Cloud
                    Button(
                        onClick = { viewModel.setChosenEngine("gemini_cloud") },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (currentEngine == "gemini_cloud") MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant,
                            contentColor = if (currentEngine == "gemini_cloud") MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant
                        ),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                    ) {
                        Text("Gemini Cloud", style = TextStyleWithSafeSize().copy(fontSize = 11.sp, fontWeight = FontWeight.Bold))
                    }
                }

                // 2.5 Model Missing Banner warn context (Geometric theme aligned)
                val currentVoskModelId = if (currentLanguage == "en") "vosk_en" else "vosk_es"
                val isCurrentVoskInstalled = modelStatesMap[currentVoskModelId]?.status == com.robin.app.speech.DownloadStatus.INSTALLED ||
                        com.robin.app.speech.ModelDownloadManager.isModelDownloaded(context, currentVoskModelId)

                if (currentEngine == "vosk" && !isCurrentVoskInstalled) {
                    val missingModelId = currentVoskModelId
                    val missingModelName = if (currentVoskModelId == "vosk_es") "Vosk Español" else "Vosk English"
                    Spacer(modifier = Modifier.height(12.dp))
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.3f))
                    ) {
                        Row(
                            modifier = Modifier.padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Warning,
                                contentDescription = "Alerta",
                                tint = MaterialTheme.colorScheme.error,
                                modifier = Modifier.size(24.dp)
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = RobinTranslations.get("warn_missing_model", uiLanguage) + " ($missingModelName)",
                                    style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onErrorContainer)
                                )
                                Text(
                                    text = RobinTranslations.get("warn_missing_desc", uiLanguage),
                                    style = MaterialTheme.typography.bodySmall.copy(color = MaterialTheme.colorScheme.onErrorContainer.copy(alpha = 0.8f))
                                )
                            }
                            Button(
                                onClick = { viewModel.downloadModel(missingModelId) },
                                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                shape = RoundedCornerShape(8.dp)
                            ) {
                                Text(RobinTranslations.get("btn_down", uiLanguage), fontSize = 10.sp, fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(10.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = if (uiLanguage == "en") "Audio speech language:" else "Idioma local:",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        val langs = listOf("es" to "ES", "en" to "EN", "pt" to "PT")
                        langs.forEach { (code, label) ->
                            FilterChip(
                                selected = currentLanguage == code,
                                onClick = { viewModel.currentLanguage.value = code },
                                label = { Text(label, style = TextStyleWithSafeSize().copy(fontWeight = FontWeight.Bold)) }
                            )
                        }
                    }
                }
            }
        }

        // 3. Central Recording Sphere Centerpiece with Concentric Circles (Geometric Balance Theme)
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 12.dp),
            contentAlignment = Alignment.Center
        ) {
            // Ambient outer rings
            Box(
                modifier = Modifier
                    .size(230.dp)
                    .background(Color.Transparent)
                    .align(Alignment.Center),
                contentAlignment = Alignment.Center
            ) {
                // Ring 2 border-[#FF8F50]/10
                Box(
                    modifier = Modifier
                        .size(210.dp)
                        .clip(CircleShape)
                        .background(Color.Transparent)
                        .padding(2.dp)
                        .align(Alignment.Center)
                ) {
                    Surface(
                        modifier = Modifier.fillMaxSize(),
                        color = Color.Transparent,
                        shape = CircleShape,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.1f))
                    ) {}
                }
                
                // Ring 1 border-[#FF8F50]/20
                Box(
                    modifier = Modifier
                        .size(160.dp)
                        .clip(CircleShape)
                        .background(Color.Transparent)
                        .padding(2.dp)
                        .align(Alignment.Center)
                ) {
                    Surface(
                        modifier = Modifier.fillMaxSize(),
                        color = Color.Transparent,
                        shape = CircleShape,
                        border = BorderStroke(2.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.2f))
                    ) {}
                }

                // Active big centerpiece button (120dp diameter)
                Box(
                    modifier = Modifier
                        .size(116.dp)
                        .align(Alignment.Center)
                        .clickable {
                            if (isListening) {
                                viewModel.stopRecording()
                            } else {
                                val hasPermission = ContextCompat.checkSelfPermission(
                                    context,
                                    Manifest.permission.RECORD_AUDIO
                                ) == PackageManager.PERMISSION_GRANTED
                                if (hasPermission) {
                                    viewModel.startRecording()
                                } else {
                                    permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                                }
                            }
                        }
                        .background(
                            color = if (isListening) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                            shape = CircleShape
                        )
                        .padding(4.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Surface(
                        modifier = Modifier.fillMaxSize(),
                        color = Color.Transparent,
                        shape = CircleShape,
                        border = BorderStroke(4.dp, Color.White)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = if (isListening) Icons.Default.Stop else Icons.Default.Mic,
                                contentDescription = "Interacción Grabador",
                                tint = Color.White,
                                modifier = Modifier.size(38.dp)
                            )
                        }
                    }
                }
            }
        }

        // Subtitle indicators below button
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text = if (isListening) "Grabando... Toca para finalizar" else "Toca el micrófono para grabar",
                style = MaterialTheme.typography.bodyMedium.copy(
                    fontWeight = FontWeight.Medium,
                    fontStyle = androidx.compose.ui.text.font.FontStyle.Italic,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            )
            val totalModelsBytes by viewModel.totalModelsStorageBytes.collectAsStateWithLifecycle()
            val modelsMb = totalModelsBytes.toDouble() / (1024.0 * 1024.0)
            Text(
                text = if (uiLanguage == "en")
                    "Local Models Storage: %.1f MB used".format(modelsMb)
                else
                    "Almacenamiento de Modelos: %.1f MB usados".format(modelsMb),
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                modifier = Modifier.padding(top = 2.dp)
            )
        }

        val rmsLevel by viewModel.rmsLevel.collectAsStateWithLifecycle()

        // Animated soundwave
        CleanPulsatingSoundwaves(isPulsing = isListening, rmsLevel = rmsLevel)

        // 4. Input / Output text result container with subtle clip line clamp (latest result snippet style)
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 100.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            shape = RoundedCornerShape(20.dp),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.12f))
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text(
                    text = "LATEST RESULT • OFFLINE ENGINE",
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary,
                    letterSpacing = 1.sp
                )
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = liveTranscript.ifBlank { "Presiona grabar o ingresa archivos de audio para transcribir localmente." },
                    style = MaterialTheme.typography.bodyMedium.copy(
                        lineHeight = 20.sp,
                        color = if (liveTranscript.isBlank()) MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f) else MaterialTheme.colorScheme.onSurface
                    )
                )
            }
        }

        // 5. Secondary Quick-Action Row buttons (Upload file, copy, share, etc.)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            // Load file local trigger
            OutlinedButton(
                onClick = onImportClick,
                modifier = Modifier
                    .weight(1f)
                    .height(50.dp),
                shape = RoundedCornerShape(12.dp),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.4f))
            ) {
                Icon(Icons.Default.CloudUpload, contentDescription = "Subir", modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text("Cargar Archivo", style = TextStyleWithSafeSize().copy(fontWeight = FontWeight.Bold))
            }

            if (liveTranscript.isNotBlank() && liveTranscript != "Listo para hablar..." && liveTranscript != "Escuchando...") {
                // Copy selection
                Button(
                    onClick = {
                        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        clipboard.setPrimaryClip(ClipData.newPlainText("Robin Transcript", liveTranscript))
                        Toast.makeText(context, "Copiado al portapapeles", Toast.LENGTH_SHORT).show()
                    },
                    modifier = Modifier.weight(1f).height(50.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.surfaceVariant,
                        contentColor = MaterialTheme.colorScheme.onSurfaceVariant
                    ),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Icon(Icons.Default.ContentCopy, contentDescription = "Copiar", modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Copiar", style = TextStyleWithSafeSize().copy(fontWeight = FontWeight.Bold))
                }

                // Share element
                Button(
                    onClick = {
                        val intent = Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(Intent.EXTRA_TEXT, liveTranscript)
                        }
                        context.startActivity(Intent.createChooser(intent, "Compartir transcripción"))
                    },
                    modifier = Modifier.weight(1f).height(50.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.surfaceVariant,
                        contentColor = MaterialTheme.colorScheme.onSurfaceVariant
                    ),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Icon(Icons.Default.Share, contentDescription = "Compartir", modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Compartir", style = TextStyleWithSafeSize().copy(fontWeight = FontWeight.Bold))
                }
            }
        }
    }
}

@Composable
fun EngineListItem(name: String, downloaded: Boolean? = null, modifier: Modifier = Modifier) {
    val statusColor = when (downloaded) {
        true -> Color(0xFF10B981) // emerald-500
        false -> Color(0xFFEF4444) // red-500
        null -> Color(0xFF10B981)
    }
    val statusLabel = when (downloaded) {
        true -> " (Ok)"
        false -> " (Falta)"
        null -> ""
    }
    Surface(
        color = Color.White.copy(alpha = 0.4f),
        shape = RoundedCornerShape(16.dp),
        modifier = modifier
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .background(statusColor, CircleShape)
            )
            Text(
                text = "$name$statusLabel",
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
                color = Color(0xFF1E293B) // slate-800
            )
        }
    }
}

@Composable
fun TextToSpeechTab(viewModel: MainViewModel) {
    var textToSpeak by remember { mutableStateOf("") }
    val currentTtsEngine by viewModel.chosenTtsEngine.collectAsStateWithLifecycle()
    val currentLanguage by viewModel.currentLanguage.collectAsStateWithLifecycle()
    val speechRate by viewModel.currentTtsSpeechRate.collectAsStateWithLifecycle()
    val pitch by viewModel.currentTtsPitch.collectAsStateWithLifecycle()
    val isPiperDownloaded by viewModel.isPiperDownloaded.collectAsStateWithLifecycle()
    val modelStatesMap by viewModel.modelStatesMap.collectAsStateWithLifecycle()
    val uiLanguage by viewModel.uiLanguage.collectAsStateWithLifecycle()
    val context = LocalContext.current

    LaunchedEffect(Unit) {
        viewModel.importedTtsText.collect { loadedText ->
            if (loadedText.isNotBlank()) {
                textToSpeak = loadedText
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScrollAndCompactLayout()
    ) {
        Text(
            text = RobinTranslations.get("title_tts", uiLanguage),
            style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
            color = MaterialTheme.colorScheme.onBackground
        )
        Text(
            text = RobinTranslations.get("desc_tts", uiLanguage),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        Spacer(modifier = Modifier.height(16.dp))

        // TTS Engine selection
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            shape = RoundedCornerShape(16.dp),
            elevation = CardDefaults.cardElevation(2.dp)
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text(
                    text = RobinTranslations.get("choose_tts_engine", uiLanguage),
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold)
                )
                Spacer(modifier = Modifier.height(12.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    val notAvailableText = RobinTranslations.get("not_available_yet", uiLanguage)
                    Button(
                        onClick = { viewModel.chosenTtsEngine.value = "android" },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (currentTtsEngine == "android") MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant,
                            contentColor = if (currentTtsEngine == "android") MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant
                        ),
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Android TTS (Offline)", style = TextStyleWithSafeSize())
                    }

                    Button(
                        onClick = { viewModel.chosenTtsEngine.value = "piper" },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (currentTtsEngine == "piper") MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant,
                            contentColor = if (currentTtsEngine == "piper") MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant
                        ),
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Piper TTS (Neural)", style = TextStyleWithSafeSize())
                    }
                }
            }
        }

        val piperModelId = if (currentLanguage == "en") com.robin.app.speech.ModelDownloadManager.PIPER_EN else com.robin.app.speech.ModelDownloadManager.PIPER_ES
        val isPiperModelInstalledForLang = modelStatesMap[piperModelId]?.status == com.robin.app.speech.DownloadStatus.INSTALLED ||
                com.robin.app.speech.ModelDownloadManager.isModelDownloaded(context, piperModelId)

        if (currentTtsEngine == "piper" && !isPiperModelInstalledForLang) {
            Spacer(modifier = Modifier.height(12.dp))
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
                shape = RoundedCornerShape(12.dp),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.3f))
            ) {
                Row(
                    modifier = Modifier.padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Warning,
                        contentDescription = "Alerta",
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(24.dp)
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        val voiceLabel = if (piperModelId == com.robin.app.speech.ModelDownloadManager.PIPER_ES) "Piper Español (Davefx)" else "Piper English (Amy)"
                        Text(
                            text = RobinTranslations.get("warn_missing_model", uiLanguage) + " ($voiceLabel)",
                            style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onErrorContainer)
                        )
                        Text(
                            text = RobinTranslations.get("warn_missing_desc", uiLanguage),
                            style = MaterialTheme.typography.bodySmall.copy(color = MaterialTheme.colorScheme.onErrorContainer.copy(alpha = 0.8f))
                        )
                    }
                    Button(
                        onClick = { viewModel.downloadModel(piperModelId) },
                        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        shape = RoundedCornerShape(8.dp)
                    ) {
                        Text(RobinTranslations.get("btn_down", uiLanguage), fontSize = 10.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(16.dp))

        // Input Box
        OutlinedTextField(
            value = textToSpeak,
            onValueChange = { textToSpeak = it },
            modifier = Modifier
                .fillMaxWidth()
                .height(130.dp),
            placeholder = { 
                Text(
                    text = if (uiLanguage == "en") 
                        "Write custom text here... e.g., Hello Robin, this is synthesized locally and securely inside my device." 
                    else 
                        "Escribe el texto aquí... Ej: Hola Robin, esto se procesa de manera segura y confidencial en mi dispositivo."
                ) 
            },
            shape = RoundedCornerShape(12.dp),
            colors = OutlinedTextFieldDefaults.colors(
                focusedContainerColor = MaterialTheme.colorScheme.surface,
                unfocusedContainerColor = MaterialTheme.colorScheme.surface
            )
        )

        Spacer(modifier = Modifier.height(16.dp))

        // Speech Tuning Parameters
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            shape = RoundedCornerShape(16.dp),
            elevation = CardDefaults.cardElevation(2.dp)
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text(
                    text = if (uiLanguage == "en") "Prosody & Pitch Controls" else "Ajustes de Prosodia y Tono",
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold)
                )
                Spacer(modifier = Modifier.height(12.dp))

                // Rate slider
                Column {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(RobinTranslations.get("speech_rate", uiLanguage), fontSize = 13.sp)
                        Text(text = "%.1fx".format(speechRate), fontSize = 13.sp, fontWeight = FontWeight.Bold)
                    }
                    Slider(
                        value = speechRate,
                        onValueChange = { viewModel.setSpeechRate(it) },
                        valueRange = 0.5f..2.0f,
                        modifier = Modifier.fillMaxWidth()
                    )
                }

                Spacer(modifier = Modifier.height(8.dp))

                // Pitch slider
                Column {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(RobinTranslations.get("pitch", uiLanguage), fontSize = 13.sp)
                        Text(text = "%.1fx".format(pitch), fontSize = 13.sp, fontWeight = FontWeight.Bold)
                    }
                    Slider(
                        value = pitch,
                        onValueChange = { viewModel.setPitch(it) },
                        valueRange = 0.5f..1.5f,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        }

        val isPiperGenerating by viewModel.isPiperGenerating.collectAsStateWithLifecycle()
        val isPiperPlaying by viewModel.isPiperPlaying.collectAsStateWithLifecycle()
        val lastPiperFile by viewModel.lastGeneratedPiperFile.collectAsStateWithLifecycle()

        if (isPiperGenerating) {
            Spacer(modifier = Modifier.height(12.dp))
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
                shape = RoundedCornerShape(12.dp)
            ) {
                Row(
                    modifier = Modifier.padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(20.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Text(
                        text = if (uiLanguage == "en") "Generating neural audio with Piper..." else "Generando audio neuronal con Piper...",
                        style = MaterialTheme.typography.bodyMedium.copy(
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onPrimaryContainer
                        )
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(20.dp))

        // Action Trigger Button & Export/Share Button
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Button(
                onClick = { viewModel.speakText(textToSpeak) },
                enabled = textToSpeak.isNotBlank() && !isPiperGenerating,
                modifier = Modifier
                    .weight(1f)
                    .height(54.dp),
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary)
            ) {
                Icon(
                    imageVector = if (isPiperPlaying) Icons.Filled.Stop else Icons.Filled.VolumeUp,
                    contentDescription = "Hablar"
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = if (isPiperGenerating)
                        (if (uiLanguage == "en") "Generating..." else "Generando...")
                    else
                        RobinTranslations.get("speak_btn", uiLanguage),
                    style = TextStyleWithSafeSize()
                )
            }

            if (currentTtsEngine == "piper" && lastPiperFile != null && lastPiperFile!!.exists()) {
                FilledTonalButton(
                    onClick = { viewModel.shareExportedPiperAudio(context) },
                    modifier = Modifier.height(54.dp),
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = MaterialTheme.colorScheme.secondaryContainer,
                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer
                    )
                ) {
                    Icon(Icons.Default.Share, contentDescription = "Exportar audio")
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = if (uiLanguage == "en") "Export WAV" else "Exportar WAV",
                        style = TextStyleWithSafeSize().copy(fontWeight = FontWeight.Bold)
                    )
                }
            }
        }
    }
}

@Composable
fun ActivityAndSettingsTab(viewModel: MainViewModel) {
    val history by viewModel.historyItems.collectAsStateWithLifecycle()
    val totalTrans by viewModel.totalTranscriptions.collectAsStateWithLifecycle()
    val totalSecs by viewModel.totalSecondsProcessed.collectAsStateWithLifecycle()
    val estimatedCost by viewModel.totalCloudCost.collectAsStateWithLifecycle()
    val uiLanguage by viewModel.uiLanguage.collectAsStateWithLifecycle()
    
    var searchQuery by remember { mutableStateOf("") }
    val context = LocalContext.current

    val filteredHistory = remember(history, searchQuery) {
        if (searchQuery.isBlank()) {
            history
        } else {
            history.filter { it.text.contains(searchQuery, ignoreCase = true) }
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = RobinTranslations.get("history_title", uiLanguage),
                        style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                        color = MaterialTheme.colorScheme.onBackground
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = RobinTranslations.get("history_desc", uiLanguage),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(modifier = Modifier.width(16.dp))
                Image(
                    painter = painterResource(id = R.drawable.app_logo),
                    contentDescription = "Logo",
                    modifier = Modifier
                        .size(56.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color.White),
                    contentScale = ContentScale.Crop
                )
            }
        }

        // Stats Row widget
        item {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                shape = RoundedCornerShape(16.dp),
                elevation = CardDefaults.cardElevation(2.dp)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.weight(1f)) {
                        Text(RobinTranslations.get("stats_trans", uiLanguage), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text("$totalTrans", style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold))
                    }
                    Box(modifier = Modifier.width(1.dp).height(40.dp).background(MaterialTheme.colorScheme.surfaceVariant))
                    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.weight(1f)) {
                        Text(RobinTranslations.get("stats_secs", uiLanguage), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text("${totalSecs}s", style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold))
                    }
                    Box(modifier = Modifier.width(1.dp).height(40.dp).background(MaterialTheme.colorScheme.surfaceVariant))
                    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.weight(1f)) {
                        Text(RobinTranslations.get("stats_cost", uiLanguage), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text("$%.4f".format(estimatedCost), style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold), color = MaterialTheme.colorScheme.primary)
                    }
                }
            }
        }

        item {
            OutlinedTextField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                placeholder = { Text(RobinTranslations.get("search_hist", uiLanguage)) },
                leadingIcon = { Icon(Icons.Default.Search, contentDescription = "Buscar") },
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp)
            )
        }

        if (filteredHistory.isEmpty()) {
            item {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 40.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(
                            imageVector = Icons.Default.Inbox,
                            contentDescription = "Vacio",
                            modifier = Modifier.size(48.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            text = RobinTranslations.get("empty_hist", uiLanguage),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        } else {
            items(filteredHistory) { item ->
                TranscriptionItemRow(
                    item = item,
                    onFavoriteToggle = { viewModel.toggleFavorite(item) },
                    onDelete = { viewModel.deleteItem(item) },
                    onSpeak = { viewModel.speakText(item.text) }
                )
            }
        }

        item {
            HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
        }

        item {
            Button(
                onClick = { viewModel.clearAllHistory() },
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.errorContainer, contentColor = MaterialTheme.colorScheme.onErrorContainer),
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp)
            ) {
                Icon(Icons.Default.DeleteSweep, contentDescription = "Limpiar Todo")
                Spacer(modifier = Modifier.width(8.dp))
                Text(RobinTranslations.get("clear_all", uiLanguage), style = TextStyleWithSafeSize())
            }
        }
    }
}

@Composable
fun TranscriptionItemRow(
    item: TranscriptionItem,
    onFavoriteToggle: () -> Unit,
    onDelete: () -> Unit,
    onSpeak: () -> Unit
) {
    var expanded by remember { mutableStateOf(false) }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { expanded = !expanded },
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(1.dp)
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(
                        imageVector = if (item.engine.contains("Nativo") || item.engine.contains("Offline")) Icons.Default.Lock else Icons.Default.Public,
                        contentDescription = "Modo",
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = item.engine,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary
                    )
                }

                Row {
                    IconButton(onClick = onFavoriteToggle, modifier = Modifier.size(34.dp)) {
                        Icon(
                            imageVector = if (item.isFavorite) Icons.Default.Star else Icons.Default.StarBorder,
                            contentDescription = "Favorito",
                            tint = if (item.isFavorite) Color(0xFFF9AB00) else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    IconButton(onClick = onDelete, modifier = Modifier.size(34.dp)) {
                        Icon(
                            imageVector = Icons.Default.Delete,
                            contentDescription = "Eliminar",
                            tint = MaterialTheme.colorScheme.error.copy(alpha = 0.8f)
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(4.dp))

            Text(
                text = item.text,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = if (expanded) Int.MAX_VALUE else 2,
                overflow = TextOverflow.Ellipsis
            )

            if (expanded) {
                Spacer(modifier = Modifier.height(12.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End
                ) {
                    Button(
                        onClick = onSpeak,
                        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.surfaceVariant, contentColor = MaterialTheme.colorScheme.onSurfaceVariant),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                        shape = RoundedCornerShape(8.dp)
                    ) {
                        Icon(Icons.Filled.VolumeUp, contentDescription = "Escuchar", modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Repetir Voz", style = TextStyleWithSafeSize().copy(fontSize = 12.sp))
                    }
                }
            }
        }
    }
}

// Elegant Dialog representing configurations panel with bilingual preferences
@Composable
fun SettingsDialog(viewModel: MainViewModel, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val uiLanguage by viewModel.uiLanguage.collectAsStateWithLifecycle()
    val darkModeState by viewModel.isDarkMode.collectAsStateWithLifecycle()
    val whisperApiKey by viewModel.whisperApiKey.collectAsStateWithLifecycle()
    val whisperApiEndpoint by viewModel.whisperApiEndpoint.collectAsStateWithLifecycle()
    val ttsModelName by viewModel.ttsModelName.collectAsStateWithLifecycle()

    val speechModels by viewModel.speechModels.collectAsStateWithLifecycle()
    val modelStates by viewModel.modelStatesMap.collectAsStateWithLifecycle()
    val totalStorageBytes by viewModel.totalModelsStorageBytes.collectAsStateWithLifecycle()
    val downloadWifiOnly by viewModel.downloadWifiOnly.collectAsStateWithLifecycle()

    Dialog(onDismissRequest = onDismiss) {
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.88f),
            shape = RoundedCornerShape(24.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            elevation = CardDefaults.cardElevation(defaultElevation = 8.dp)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(20.dp)
            ) {
                // Header Row
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Settings,
                            contentDescription = "Configuraciones",
                            tint = MaterialTheme.colorScheme.primary
                        )
                        Text(
                            text = RobinTranslations.get("settings_title", uiLanguage),
                            style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold)
                        )
                    }
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.Default.Close, contentDescription = "Cerrar")
                    }
                }

                Text(
                    text = RobinTranslations.get("settings_sub", uiLanguage),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 12.dp)
                )

                HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant)

                // Scrollable configs column
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    Spacer(modifier = Modifier.height(4.dp))

                    Text(
                        text = if (uiLanguage == "en") "Appearance & Locale" else "Apariencia e Idioma",
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
                    )

                    // Theme selector row
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f))
                            .padding(12.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Icon(if (darkModeState) Icons.Default.DarkMode else Icons.Default.LightMode, contentDescription = "Tema")
                            Text(
                                text = RobinTranslations.get("theme_label", uiLanguage),
                                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Bold)
                            )
                        }
                        Switch(
                            checked = darkModeState,
                            onCheckedChange = { viewModel.toggleDarkMode() }
                        )
                    }

                    // Language toggler
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f))
                            .padding(12.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Icon(Icons.Default.Language, contentDescription = "Idioma")
                            Text(
                                text = RobinTranslations.get("lang_label", uiLanguage),
                                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Bold)
                            )
                        }

                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            listOf("es" to "Español", "en" to "English").forEach { (code, name) ->
                                Button(
                                    onClick = { viewModel.setUiLanguage(code) },
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = if (uiLanguage == code) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant,
                                        contentColor = if (uiLanguage == code) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant
                                    ),
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                    shape = RoundedCornerShape(8.dp)
                                ) {
                                    Text(name, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                                }
                            }
                        }
                    }

                    HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant)

                    Text(
                        text = if (uiLanguage == "en") "OS-Wide Voice Integration" else "Integración de Dictado en el Sistema",
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = {
                                try {
                                    val intent = Intent(android.provider.Settings.ACTION_INPUT_METHOD_SETTINGS).apply {
                                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                    }
                                    context.startActivity(intent)
                                } catch (_: Exception) {}
                            },
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(10.dp)
                        ) {
                            Text(if (uiLanguage == "en") "Keyboards" else "Teclados", fontSize = 11.sp)
                        }

                        OutlinedButton(
                            onClick = {
                                try {
                                    val intent = Intent(
                                        android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                        Uri.parse("package:${context.packageName}")
                                    ).apply {
                                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                    }
                                    context.startActivity(intent)
                                } catch (_: Exception) {}
                            },
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(10.dp)
                        ) {
                            Text(if (uiLanguage == "en") "Overlay" else "Burbuja", fontSize = 11.sp)
                        }

                        OutlinedButton(
                            onClick = {
                                try {
                                    val intent = Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                    }
                                    context.startActivity(intent)
                                } catch (_: Exception) {}
                            },
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(10.dp)
                        ) {
                            Text(if (uiLanguage == "en") "Accessib." else "Accesib.", fontSize = 11.sp)
                        }
                    }

                    // Save IME & Floating widget history toggle
                    val saveImeFloatingHistory by viewModel.saveImeFloatingHistory.collectAsStateWithLifecycle()
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = if (uiLanguage == "en") "Save Keyboard/Widget to History" else "Guardar teclado/widget en el historial",
                                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium)
                            )
                            Text(
                                text = if (uiLanguage == "en") "Dictations from IME and Floating bubble will be saved to Room" else "Las transcripciones del teclado y la burbuja se guardarán en Room",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = saveImeFloatingHistory,
                            onCheckedChange = { viewModel.setSaveImeFloatingHistory(it) }
                        )
                    }

                    HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant)

                    Text(
                        text = if (uiLanguage == "en") "Cloud API Credentials & Customization" else "Credenciales de API Cloud y Configuración",
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
                    )

                    // Whisper API Key with password visual transformation and show/hide toggle
                    var showWhisperKey by remember { mutableStateOf(false) }
                    OutlinedTextField(
                        value = whisperApiKey,
                        onValueChange = { viewModel.setWhisperApiKey(it) },
                        label = { Text("OpenAI Whisper API Key") },
                        placeholder = { Text(RobinTranslations.get("whisper_key_placeholder", uiLanguage)) },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        singleLine = true,
                        visualTransformation = if (showWhisperKey) androidx.compose.ui.text.input.VisualTransformation.None else androidx.compose.ui.text.input.PasswordVisualTransformation(),
                        trailingIcon = {
                            IconButton(onClick = { showWhisperKey = !showWhisperKey }) {
                                Icon(
                                    imageVector = if (showWhisperKey) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                                    contentDescription = if (showWhisperKey) "Ocultar" else "Mostrar"
                                )
                            }
                        }
                    )

                    // Gemini API Key with password visual transformation and show/hide toggle
                    val geminiApiKey by viewModel.geminiApiKey.collectAsStateWithLifecycle()
                    var showGeminiKey by remember { mutableStateOf(false) }
                    OutlinedTextField(
                        value = geminiApiKey,
                        onValueChange = { viewModel.setGeminiApiKey(it) },
                        label = { Text("Google Gemini API Key") },
                        placeholder = { Text(if (uiLanguage == "en") "Enter Google Gemini API Key..." else "Introduce la clave API de Gemini...") },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        singleLine = true,
                        visualTransformation = if (showGeminiKey) androidx.compose.ui.text.input.VisualTransformation.None else androidx.compose.ui.text.input.PasswordVisualTransformation(),
                        trailingIcon = {
                            IconButton(onClick = { showGeminiKey = !showGeminiKey }) {
                                Icon(
                                    imageVector = if (showGeminiKey) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                                    contentDescription = if (showGeminiKey) "Ocultar" else "Mostrar"
                                )
                            }
                        }
                    )

                    val isEndpointHttps = remember(whisperApiEndpoint) {
                        com.robin.app.api.WhisperApiClient.isHttps(whisperApiEndpoint)
                    }

                    OutlinedTextField(
                        value = whisperApiEndpoint,
                        onValueChange = { viewModel.setWhisperApiEndpoint(it) },
                        label = { Text("Whisper Endpoint URL") },
                        placeholder = { Text(RobinTranslations.get("whisper_endpoint_placeholder", uiLanguage)) },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        singleLine = true
                    )

                    if (!isEndpointHttps && whisperApiEndpoint.isNotBlank()) {
                        Text(
                            text = "⚠ " + RobinTranslations.get("http_insecure_warn", uiLanguage),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp)
                        )
                    }

                    // STT Model configuration (e.g. whisper-1)
                    val sttModelName by viewModel.sttModelName.collectAsStateWithLifecycle()
                    OutlinedTextField(
                        value = sttModelName,
                        onValueChange = { viewModel.setSttModelName(it) },
                        label = { Text(RobinTranslations.get("stt_model_label", uiLanguage)) },
                        placeholder = { Text("whisper-1") },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        singleLine = true
                    )

                    // Test connection button
                    val isTestingConnection by viewModel.isTestingConnection.collectAsStateWithLifecycle()
                    val testResult by viewModel.testConnectionResult.collectAsStateWithLifecycle()

                    FilledTonalButton(
                        onClick = { viewModel.testWhisperApiConnection() },
                        enabled = !isTestingConnection,
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        if (isTestingConnection) {
                            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(RobinTranslations.get("testing_connection", uiLanguage))
                        } else {
                            Icon(Icons.Default.NetworkCheck, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(RobinTranslations.get("test_connection_btn", uiLanguage))
                        }
                    }

                    testResult?.let { resultText ->
                        Surface(
                            color = if (resultText.startsWith("Éxito") || resultText.startsWith("Success"))
                                Color(0xFF10B981).copy(alpha = 0.15f)
                            else
                                MaterialTheme.colorScheme.errorContainer,
                            shape = RoundedCornerShape(8.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = resultText,
                                style = MaterialTheme.typography.bodySmall,
                                color = if (resultText.startsWith("Éxito") || resultText.startsWith("Success"))
                                    Color(0xFF047857)
                                else
                                    MaterialTheme.colorScheme.onErrorContainer,
                                modifier = Modifier.padding(10.dp)
                            )
                        }
                    }

                    HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant)

                    // TTS Configuration section
                    Text(
                        text = if (uiLanguage == "en") "TTS Synthesis Model Configuration" else "Configuración del Modelo TTS",
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
                    )

                    OutlinedTextField(
                        value = ttsModelName,
                        onValueChange = { viewModel.setTtsModelName(it) },
                        label = { Text(RobinTranslations.get("tts_model_label", uiLanguage)) },
                        placeholder = { Text(RobinTranslations.get("tts_model_placeholder", uiLanguage)) },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        singleLine = true
                    )

                    HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant)

                    // Wi-Fi Only constraint toggle
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f))
                            .padding(12.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = RobinTranslations.get("wifi_only_label", uiLanguage),
                                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Bold)
                            )
                            Text(
                                text = RobinTranslations.get("wifi_only_desc", uiLanguage),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = downloadWifiOnly,
                            onCheckedChange = { viewModel.setDownloadWifiOnly(it) }
                        )
                    }

                    // Total Models Storage Used Card
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Icon(
                                    imageVector = Icons.Default.Storage,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(20.dp)
                                )
                                Text(
                                    text = RobinTranslations.get("models_total_storage", uiLanguage),
                                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium)
                                )
                            }
                            val mb = totalStorageBytes.toDouble() / (1024.0 * 1024.0)
                            Text(
                                text = "%.1f MB".format(mb),
                                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
                            )
                        }
                    }

                    HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant)

                    // STT Category Section
                    Text(
                        text = if (uiLanguage == "en") "Offline STT Models (Speech-to-Text)" else "Modelos STT Offline (Voz a Texto)",
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
                    )

                    val sttModels = speechModels.filter { it.category == "STT" }
                    sttModels.forEach { model ->
                        val state = modelStates[model.id] ?: ModelState(
                            status = if (ModelDownloadManager.isModelDownloaded(context, model.id)) DownloadStatus.INSTALLED
                            else DownloadStatus.NOT_DOWNLOADED
                        )
                        ModelDownloadCard(
                            model = model,
                            state = state,
                            onDownload = { viewModel.downloadModel(model.id) },
                            onCancel = { viewModel.cancelDownload(model.id) },
                            onDelete = { viewModel.deleteModel(model.id) },
                            uiLanguage = uiLanguage
                        )
                    }

                    Spacer(modifier = Modifier.height(6.dp))

                    // TTS Category Section
                    Text(
                        text = if (uiLanguage == "en") "Offline TTS Models (Text-to-Speech)" else "Modelos TTS Offline (Texto a Voz)",
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
                    )

                    val ttsModels = speechModels.filter { it.category == "TTS" }
                    ttsModels.forEach { model ->
                        val state = modelStates[model.id] ?: ModelState(
                            status = if (ModelDownloadManager.isModelDownloaded(context, model.id)) DownloadStatus.INSTALLED
                            else DownloadStatus.NOT_DOWNLOADED
                        )
                        ModelDownloadCard(
                            model = model,
                            state = state,
                            onDownload = { viewModel.downloadModel(model.id) },
                            onCancel = { viewModel.cancelDownload(model.id) },
                            onDelete = { viewModel.deleteModel(model.id) },
                            uiLanguage = uiLanguage
                        )
                    }

                    Spacer(modifier = Modifier.height(12.dp))
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.surfaceVariant, modifier = Modifier.padding(bottom = 8.dp))

                Button(
                    onClick = onDismiss,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Text(if (uiLanguage == "en") "Save & Apply" else "Guardar y Aplicar", fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}

@Composable
fun ModelDownloadCard(
    model: SpeechModel,
    state: ModelState,
    onDownload: () -> Unit,
    onCancel: () -> Unit,
    onDelete: () -> Unit,
    uiLanguage: String
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.25f))
            .padding(12.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = model.name,
                        style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Bold)
                    )
                    Surface(
                        color = MaterialTheme.colorScheme.primary.copy(alpha = 0.12f),
                        shape = RoundedCornerShape(4.dp)
                    ) {
                        Text(
                            text = model.formattedSize,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp)
                        )
                    }
                }
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = model.description,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Spacer(modifier = Modifier.width(8.dp))

            when (state.status) {
                DownloadStatus.INSTALLED -> {
                    Button(
                        onClick = onDelete,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.errorContainer,
                            contentColor = MaterialTheme.colorScheme.onErrorContainer
                        ),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                        shape = RoundedCornerShape(8.dp)
                    ) {
                        Icon(Icons.Default.Delete, contentDescription = null, modifier = Modifier.size(14.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(RobinTranslations.get("btn_del", uiLanguage), fontSize = 11.sp, fontWeight = FontWeight.Bold)
                    }
                }
                DownloadStatus.DOWNLOADING,
                DownloadStatus.ENQUEUED -> {
                    OutlinedButton(
                        onClick = onCancel,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                        shape = RoundedCornerShape(8.dp)
                    ) {
                        Icon(Icons.Default.Close, contentDescription = null, modifier = Modifier.size(14.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(RobinTranslations.get("btn_cancel", uiLanguage), fontSize = 11.sp, fontWeight = FontWeight.Bold)
                    }
                }
                DownloadStatus.NOT_DOWNLOADED,
                DownloadStatus.FAILED -> {
                    Button(
                        onClick = onDownload,
                        enabled = model.available,
                        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                        shape = RoundedCornerShape(8.dp)
                    ) {
                        if (model.available) {
                            Icon(Icons.Default.Download, contentDescription = null, modifier = Modifier.size(14.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(RobinTranslations.get("btn_down", uiLanguage), fontSize = 11.sp, fontWeight = FontWeight.Bold)
                        } else {
                            Text(RobinTranslations.get("not_available_yet", uiLanguage), fontSize = 10.sp)
                        }
                    }
                }
            }
        }

        if (state.status == DownloadStatus.DOWNLOADING) {
            LinearProgressIndicator(
                progress = { state.progress },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 8.dp)
                    .clip(RoundedCornerShape(4.dp)),
                color = MaterialTheme.colorScheme.primary,
                trackColor = MaterialTheme.colorScheme.surfaceVariant
            )
        } else if (state.status == DownloadStatus.ENQUEUED) {
            LinearProgressIndicator(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 8.dp)
                    .clip(RoundedCornerShape(4.dp)),
                color = MaterialTheme.colorScheme.primary,
                trackColor = MaterialTheme.colorScheme.surfaceVariant
            )
        }

        val statusColor = when (state.status) {
            DownloadStatus.INSTALLED -> Color(0xFF10B981)
            DownloadStatus.DOWNLOADING -> MaterialTheme.colorScheme.primary
            DownloadStatus.ENQUEUED -> MaterialTheme.colorScheme.secondary
            DownloadStatus.FAILED -> MaterialTheme.colorScheme.error
            DownloadStatus.NOT_DOWNLOADED -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
        }

        val statusText = when (state.status) {
            DownloadStatus.INSTALLED -> RobinTranslations.get("status_installed", uiLanguage)
            DownloadStatus.DOWNLOADING -> "${RobinTranslations.get("status_downloading", uiLanguage)} (${(state.progress * 100).toInt()}%)"
            DownloadStatus.ENQUEUED -> RobinTranslations.get("status_queued", uiLanguage)
            DownloadStatus.FAILED -> state.errorMessage ?: RobinTranslations.get("status_failed", uiLanguage)
            DownloadStatus.NOT_DOWNLOADED -> {
                if (model.available) RobinTranslations.get("status_not_downloaded", uiLanguage)
                else RobinTranslations.get("not_available_yet", uiLanguage)
            }
        }

        Text(
            text = statusText,
            fontSize = 11.sp,
            fontStyle = androidx.compose.ui.text.font.FontStyle.Italic,
            color = statusColor,
            modifier = Modifier.padding(top = 4.dp)
        )
    }
}

// Bilingüal localization translations mapping
object RobinTranslations {
    fun get(key: String, lang: String): String {
        val strings = mapOf(
            "app_subtitle" to Pair("Robin Smart Assistant for voice text processing", "Asistente Inteligente Robin para procesamiento de voz y texto"),
            "stt_tab" to Pair("STT (Voice)", "STT (Voz)"),
            "tts_tab" to Pair("TTS (Text)", "TTS (Texto)"),
            "quick_access_tab" to Pair("OS Dictation", "Acceso SO"),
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
            "stats_trans" to Pair("Transcriptions", "Transcr."),
            "stats_secs" to Pair("Total Seconds", "Horas/Secs"),
            "stats_cost" to Pair("Cloud Cost Estim.", "Costo Cloud"),
            "models_title" to Pair("On-Demand Offline Models", "Modelos Offline On-Demand"),
            "models_desc" to Pair("Download or delete voice models to optimize your local device storage limit.", "Descarga o elimina los modelos para ajustar el almacenamiento de tu dispositivo."),
            "settings_title" to Pair("Robin AI Preferences", "Configuraciones Robin AI"),
            "settings_sub" to Pair("Manage theme, locale language, and network service parameters dynamically.", "Gestión de interfaz, idioma local y parámetros de red en tiempo real."),
            "theme_label" to Pair("Dark Aesthetic Theme", "Tema Estético Oscuro"),
            "lang_label" to Pair("Interface Language", "Language / Idioma"),
            "btn_down" to Pair("Download", "Descargar"),
            "btn_del" to Pair("Delete", "Borrar"),
            "warn_missing_model" to Pair("Missing Speech Model", "Falta modelo de procesamiento"),
            "warn_missing_desc" to Pair("Download the local model to utilize this offline selection without internet.", "Descarga el modelo local para usar este motor sin internet."),
            "whisper_config" to Pair("Whisper API & Endpoint Customization", "Personalización de OpenAI Whisper API"),
            "whisper_key_placeholder" to Pair("Enter custom Whisper API Key...", "Introduce la clave API de Whisper..."),
            "whisper_endpoint_placeholder" to Pair("Enter custom endpoint URL...", "Introduce la URL del endpoint de Whisper..."),
            "stt_model_label" to Pair("STT Model Name (e.g. whisper-1)", "Nombre de Modelo STT (ej. whisper-1)"),
            "tts_model_label" to Pair("TTS Model Name (e.g. tts-1)", "Nombre de Modelo TTS (ej. tts-1)"),
            "tts_model_placeholder" to Pair("Enter TTS Model Name...", "Introduce el nombre del modelo TTS..."),
            "test_connection_btn" to Pair("Test Connection", "Probar conexión"),
            "testing_connection" to Pair("Testing...", "Probando..."),
            "retry_btn" to Pair("Retry", "Reintentar"),
            "discard_audio" to Pair("Discard Audio", "Descartar Audio"),
            "pending_retry_msg" to Pair("Saved audio ready to retry transcription", "Audio guardado listo para reintentar"),
            "http_insecure_warn" to Pair("Warning: Endpoint does not use HTTPS. Ensure this is a private or local server.", "Advertencia: El endpoint no usa HTTPS. Asegúrate de que sea un servidor privado o local."),
            "not_available_yet" to Pair("Not available yet", "No disponible todavía"),
            "wifi_only_label" to Pair("Download only on Wi-Fi", "Descargar solo por Wi-Fi"),
            "wifi_only_desc" to Pair("Avoid mobile data consumption when downloading models", "Evita el consumo de datos móviles al descargar modelos"),
            "models_total_storage" to Pair("Total storage used by models:", "Espacio total usado por modelos:"),
            "status_installed" to Pair("Installed (Verified)", "Instalado (Verificado)"),
            "status_downloading" to Pair("Downloading", "Descargando"),
            "status_queued" to Pair("Queued / Waiting for network...", "En cola / Esperando red..."),
            "status_not_downloaded" to Pair("Not downloaded", "No descargado"),
            "status_failed" to Pair("Download failed", "Error en la descarga"),
            "btn_cancel" to Pair("Cancel", "Cancelar")
        )
        val value = strings[key] ?: return key
        return if (lang == "en") value.first else value.second
    }
}

// Layout optimization helpers supporting adaptive heights smoothly
@Composable
fun TextStyleWithSafeSize() = MaterialTheme.typography.bodyMedium.copy(
    fontSize = 14.sp
)

@Composable
fun Modifier.verticalScrollAndCompactLayout() = this
    .fillMaxSize()
    .verticalScroll(rememberScrollState())
    .padding(bottom = 12.dp)

fun Modifier.horizontalScrollContainer() = this
    .fillMaxWidth()
