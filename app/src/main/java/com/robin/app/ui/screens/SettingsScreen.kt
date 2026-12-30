package com.robin.app.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.robin.app.MainActivity.RobinTranslations
import com.robin.app.speech.DownloadStatus
import com.robin.app.speech.ModelDownloadManager
import com.robin.app.ui.components.BackgroundDownloadNoticeCard
import com.robin.app.ui.components.OnResumeEffect
import com.robin.app.ui.components.rememberRunAfterOptionalNotificationPermission
import com.robin.app.ui.components.verticalScrollAndCompactLayout
import com.robin.app.viewmodel.SettingsViewModel

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    viewModel: SettingsViewModel,
    onBack: () -> Unit
) {
    val settings by viewModel.userSettings.collectAsStateWithLifecycle()
    val uiLanguage = settings.uiLanguage
    val whisperApiKey by viewModel.whisperApiKey.collectAsStateWithLifecycle()
    val geminiApiKey by viewModel.geminiApiKey.collectAsStateWithLifecycle()
    val isTesting by viewModel.isTestingConnection.collectAsStateWithLifecycle()
    val testResult by viewModel.testConnectionResult.collectAsStateWithLifecycle()

    var showWhisperKey by remember { mutableStateOf(false) }
    var showGeminiKey by remember { mutableStateOf(false) }

    val models = viewModel.speechModels.collectAsStateWithLifecycle().value
    val modelStatesMap by viewModel.modelStatesMap.collectAsStateWithLifecycle()
    val totalStorageBytes by viewModel.totalModelsStorageBytes.collectAsStateWithLifecycle()
    val totalMb = totalStorageBytes.toDouble() / (1024.0 * 1024.0)
    val runAfterNotifPermission = rememberRunAfterOptionalNotificationPermission()
    val isEn = uiLanguage.equals("en", ignoreCase = true)

    OnResumeEffect {
        viewModel.refreshModelStates()
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(RobinTranslations.get("settings_title", uiLanguage)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.Default.ArrowBack, contentDescription = if (isEn) "Back" else "Atrás")
                    }
                }
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(horizontal = 16.dp)
                .verticalScrollAndCompactLayout(),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // 1. Language & Theme
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text("General", style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold))
                    Spacer(modifier = Modifier.height(12.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(RobinTranslations.get("lang_label", uiLanguage))
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            FilterChip(
                                selected = uiLanguage == "es",
                                onClick = { viewModel.setUiLanguage("es") },
                                label = { Text("ES") }
                            )
                            FilterChip(
                                selected = uiLanguage == "en",
                                onClick = { viewModel.setUiLanguage("en") },
                                label = { Text("EN") }
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(12.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(RobinTranslations.get("theme_label", uiLanguage))
                        Switch(
                            checked = settings.isDarkMode,
                            onCheckedChange = { viewModel.setDarkMode(it) }
                        )
                    }

                    Spacer(modifier = Modifier.height(12.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(if (isEn) "Save history from keyboard & widget" else "Guardar historial desde teclado y widget")
                            Text(
                                if (isEn) "Stores dictated text in Robin's local database"
                                else "Registra lo dictado en la base de datos de Robin",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = settings.saveImeFloatingHistory,
                            onCheckedChange = { viewModel.setSaveImeFloatingHistory(it) }
                        )
                    }

                    Spacer(modifier = Modifier.height(12.dp))

                    // History auto-cleanup limit
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(if (isEn) "History limit (Auto-cleanup)" else "Límite de historial (Auto-limpieza)")
                            Text(
                                if (isEn) "Maximum items kept in local database"
                                else "Elementos máximos conservados en la BD",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            listOf(100, 500, 1000).forEach { lim ->
                                FilterChip(
                                    selected = settings.maxHistoryItemsLimit == lim,
                                    onClick = { viewModel.setMaxHistoryItemsLimit(lim) },
                                    label = { Text("$lim", fontSize = 11.sp) }
                                )
                            }
                        }
                    }
                }
            }

            // 2. Whisper & Gemini API Keys (Encrypted in Keystore)
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        if (isEn) "Encrypted Credentials (Android Keystore)"
                        else "Credenciales Cifradas (Android Keystore)",
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold)
                    )
                    Spacer(modifier = Modifier.height(12.dp))

                    OutlinedTextField(
                        value = whisperApiKey,
                        onValueChange = { viewModel.setWhisperApiKey(it) },
                        label = { Text("OpenAI Whisper API Key") },
                        visualTransformation = if (showWhisperKey) VisualTransformation.None else PasswordVisualTransformation(),
                        trailingIcon = {
                            IconButton(
                                onClick = { showWhisperKey = !showWhisperKey },
                                modifier = Modifier.testTag("toggle_whisper_key_visibility")
                            ) {
                                Icon(
                                    imageVector = if (showWhisperKey) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                                    contentDescription = if (showWhisperKey) {
                                        if (isEn) "Hide Whisper API key" else "Ocultar clave API de Whisper"
                                    } else {
                                        if (isEn) "Show Whisper API key" else "Mostrar clave API de Whisper"
                                    }
                                )
                            }
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("whisper_api_key_input"),
                        shape = RoundedCornerShape(10.dp)
                    )

                    Spacer(modifier = Modifier.height(8.dp))

                    OutlinedTextField(
                        value = settings.whisperApiEndpoint,
                        onValueChange = { viewModel.setWhisperApiEndpoint(it) },
                        label = { Text("Whisper Endpoint") },
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("whisper_endpoint_input"),
                        shape = RoundedCornerShape(10.dp)
                    )

                    Spacer(modifier = Modifier.height(8.dp))

                    OutlinedTextField(
                        value = settings.sttModelName,
                        onValueChange = { viewModel.setSttModelName(it) },
                        label = { Text(if (uiLanguage == "en") "Whisper Model" else "Modelo Whisper") },
                        placeholder = { Text("whisper-1") },
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("whisper_model_input"),
                        shape = RoundedCornerShape(10.dp)
                    )

                    Spacer(modifier = Modifier.height(8.dp))

                    Button(
                        onClick = { viewModel.testWhisperApiConnection() },
                        enabled = !isTesting,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            if (isTesting) {
                                if (isEn) "Testing..." else "Probando..."
                            } else {
                                if (isEn) "Test Whisper connection" else "Probar conexión Whisper"
                            }
                        )
                    }

                    testResult?.let { res ->
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(res, style = MaterialTheme.typography.bodySmall, color = if (res.startsWith("Error")) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
                    }

                    Spacer(modifier = Modifier.height(16.dp))

                    OutlinedTextField(
                        value = geminiApiKey,
                        onValueChange = { viewModel.setGeminiApiKey(it) },
                        label = { Text("Gemini Cloud API Key") },
                        visualTransformation = if (showGeminiKey) VisualTransformation.None else PasswordVisualTransformation(),
                        trailingIcon = {
                            IconButton(
                                onClick = { showGeminiKey = !showGeminiKey },
                                modifier = Modifier.testTag("toggle_gemini_key_visibility")
                            ) {
                                Icon(
                                    imageVector = if (showGeminiKey) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                                    contentDescription = if (showGeminiKey) {
                                        if (isEn) "Hide Gemini API key" else "Ocultar clave API de Gemini"
                                    } else {
                                        if (isEn) "Show Gemini API key" else "Mostrar clave API de Gemini"
                                    }
                                )
                            }
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("gemini_api_key_input"),
                        shape = RoundedCornerShape(10.dp)
                    )

                    Spacer(modifier = Modifier.height(8.dp))

                    OutlinedTextField(
                        value = settings.geminiModelName,
                        onValueChange = { viewModel.setGeminiModelName(it) },
                        label = { Text(if (uiLanguage == "en") "Gemini Model" else "Modelo Gemini") },
                        placeholder = { Text("gemini-2.5-flash") },
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("gemini_model_input"),
                        shape = RoundedCornerShape(10.dp)
                    )
                }
            }

            // 3. Models Download Manager
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        if (isEn) "On-Demand Models (Storage: %.1f MB)".format(totalMb)
                        else "Modelos On-Demand (Almacenamiento: %.1f MB)".format(totalMb),
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold)
                    )
                    Spacer(modifier = Modifier.height(8.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            if (isEn) "Download on Wi-Fi only" else "Descargar solo por Wi-Fi",
                            fontSize = 13.sp
                        )
                        Switch(
                            checked = settings.downloadWifiOnly,
                            onCheckedChange = { viewModel.setDownloadWifiOnly(it) }
                        )
                    }

                    val hasActiveDownload = models.any {
                        ModelDownloadManager.isActiveDownloadOrInstall(modelStatesMap[it.id])
                    }
                    if (hasActiveDownload) {
                        Spacer(modifier = Modifier.height(8.dp))
                        BackgroundDownloadNoticeCard(uiLanguage = uiLanguage)
                    }

                    Spacer(modifier = Modifier.height(12.dp))

                    models.forEach { model ->
                        val modelState = modelStatesMap[model.id]
                        val isDownloaded = modelState?.status == DownloadStatus.INSTALLED ||
                            ModelDownloadManager.isModelDownloaded(viewModel.getApplication(), model.id)
                        val downloadStatus = modelState?.status
                        val statusText = when {
                            isDownloaded -> if (isEn) "Installed" else "Instalado"
                            else -> ModelDownloadManager.formatDownloadProgressLabel(modelState, uiLanguage)
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 6.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(model.name, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                                Text("${model.formattedSize} • $statusText", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            if (isDownloaded) {
                                TextButton(onClick = { viewModel.deleteModel(model.id) }) {
                                    Text(if (isEn) "Delete" else "Borrar", color = MaterialTheme.colorScheme.error, fontSize = 11.sp)
                                }
                            } else {
                                val btnLabel = when (downloadStatus) {
                                    DownloadStatus.INSTALLING -> ModelDownloadManager.formatDownloadProgressLabel(modelState, uiLanguage)
                                    DownloadStatus.DOWNLOADING -> ModelDownloadManager.formatDownloadProgressLabel(modelState, uiLanguage)
                                    DownloadStatus.WAITING_FOR_WIFI -> if (isEn) "Waiting for Wi-Fi" else "Esperando Wi-Fi"
                                    else -> if (isEn) "Download" else "Descargar"
                                }
                                Button(
                                    onClick = { runAfterNotifPermission { viewModel.downloadModel(model.id) } },
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                                ) {
                                    Text(btnLabel, fontSize = 11.sp)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
