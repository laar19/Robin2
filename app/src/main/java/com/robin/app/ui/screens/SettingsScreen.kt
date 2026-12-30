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

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(RobinTranslations.get("settings_title", uiLanguage)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.Default.ArrowBack, contentDescription = "Atrás")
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
                            Text("Guardar historial desde teclado y widget")
                            Text("Registra lo dictado en la base de datos de Robin", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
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
                            Text("Límite de historial (Auto-limpieza)")
                            Text("Elementos máximos conservados en la BD", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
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
                    Text("Credenciales Cifradas (Android Keystore)", style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold))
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
                                Icon(imageVector = if (showWhisperKey) Icons.Default.VisibilityOff else Icons.Default.Visibility, contentDescription = null)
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
                        Text(if (isTesting) "Probando..." else "Probar conexión Whisper")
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
                                Icon(imageVector = if (showGeminiKey) Icons.Default.VisibilityOff else Icons.Default.Visibility, contentDescription = null)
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
                    Text("Modelos On-Demand (Almacenamiento: %.1f MB)".format(totalMb), style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold))
                    Spacer(modifier = Modifier.height(8.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Descargar solo por Wi-Fi", fontSize = 13.sp)
                        Switch(
                            checked = settings.downloadWifiOnly,
                            onCheckedChange = { viewModel.setDownloadWifiOnly(it) }
                        )
                    }

                    Spacer(modifier = Modifier.height(12.dp))

                    models.forEach { model ->
                        val isDownloaded = ModelDownloadManager.isModelDownloaded(viewModel.getApplication(), model.id)
                        val downloadStatus = modelStatesMap[model.id]?.status
                        val statusText = when {
                            isDownloaded -> if (uiLanguage == "en") "Installed" else "Instalado"
                            downloadStatus == DownloadStatus.WAITING_FOR_WIFI -> if (uiLanguage == "en") "Waiting for Wi-Fi" else "Esperando Wi-Fi"
                            downloadStatus == DownloadStatus.DOWNLOADING -> if (uiLanguage == "en") "Downloading..." else "Descargando..."
                            downloadStatus == DownloadStatus.ENQUEUED -> if (uiLanguage == "en") "Queued" else "En cola"
                            downloadStatus == DownloadStatus.FAILED -> if (uiLanguage == "en") "Failed" else "Falló"
                            else -> if (uiLanguage == "en") "Not downloaded" else "No descargado"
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
                                    Text(if (uiLanguage == "en") "Delete" else "Borrar", color = MaterialTheme.colorScheme.error, fontSize = 11.sp)
                                }
                            } else {
                                val btnLabel = when (downloadStatus) {
                                    DownloadStatus.WAITING_FOR_WIFI -> if (uiLanguage == "en") "Waiting for Wi-Fi" else "Esperando Wi-Fi"
                                    DownloadStatus.DOWNLOADING -> if (uiLanguage == "en") "Downloading..." else "Descargando..."
                                    else -> if (uiLanguage == "en") "Download" else "Descargar"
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
