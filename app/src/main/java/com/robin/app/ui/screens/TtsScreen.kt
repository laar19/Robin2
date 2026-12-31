package com.robin.app.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.robin.app.MainActivity.RobinTranslations
import com.robin.app.speech.DownloadStatus
import com.robin.app.speech.ModelDownloadManager
import com.robin.app.ui.components.BackgroundDownloadNoticeCard
import com.robin.app.ui.components.OnResumeEffect
import com.robin.app.ui.components.RobinHeaderSection
import com.robin.app.ui.components.TextStyleWithSafeSize
import com.robin.app.ui.components.VoiceLanguageSelector
import com.robin.app.ui.components.rememberRunAfterOptionalNotificationPermission
import com.robin.app.ui.components.verticalScrollAndCompactLayout
import com.robin.app.viewmodel.TtsViewModel

@Composable
fun TtsScreen(
    viewModel: TtsViewModel,
    onNavigateToSettings: () -> Unit
) {
    val context = LocalContext.current
    var textToSpeak by remember { mutableStateOf("") }
    val currentTtsEngine by viewModel.chosenTtsEngine.collectAsStateWithLifecycle()
    val currentLanguage by viewModel.currentLanguage.collectAsStateWithLifecycle()
    val voiceLangTag = currentLanguage.uppercase()
    val piperModelId = if (currentLanguage.equals("en", ignoreCase = true)) {
        ModelDownloadManager.PIPER_EN
    } else {
        ModelDownloadManager.PIPER_ES
    }
    val speechRate by viewModel.currentTtsSpeechRate.collectAsStateWithLifecycle()
    val pitch by viewModel.currentTtsPitch.collectAsStateWithLifecycle()
    val isPiperDownloaded by viewModel.isPiperDownloaded.collectAsStateWithLifecycle()
    val modelStatesMap by viewModel.modelStatesMap.collectAsStateWithLifecycle()
    val piperModelState = modelStatesMap[piperModelId]
    val piperState = piperModelState?.status
    val uiLanguage by viewModel.uiLanguage.collectAsStateWithLifecycle()
    val statusLabel by viewModel.statusLabel.collectAsStateWithLifecycle()
    val errorMessage by viewModel.errorMessage.collectAsStateWithLifecycle()

    val isSpeaking by viewModel.isSpeaking.collectAsStateWithLifecycle()
    val isPiperGenerating by viewModel.isPiperGenerating.collectAsStateWithLifecycle()
    val isPiperPlaying by viewModel.isPiperPlaying.collectAsStateWithLifecycle()
    val lastPiperFile by viewModel.lastGeneratedPiperFile.collectAsStateWithLifecycle()
    val isActiveSpeech = isSpeaking || isPiperGenerating || isPiperPlaying

    OnResumeEffect {
        viewModel.refreshModelStates()
    }

    LaunchedEffect(Unit) {
        viewModel.importedTtsText.collect { loadedText ->
            if (loadedText.isNotBlank()) {
                textToSpeak = loadedText
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp)
    ) {
        RobinHeaderSection(
            uiLanguage = uiLanguage,
            statusText = statusLabel,
            onSettingsClick = onNavigateToSettings
        )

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

            Spacer(modifier = Modifier.height(12.dp))

            if (errorMessage != null) {
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 12.dp),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Row(
                        modifier = Modifier.padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Default.Warning,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = errorMessage.orEmpty(),
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
            }

            VoiceLanguageSelector(
                selectedLanguage = currentLanguage,
                uiLanguage = uiLanguage,
                enabled = !isActiveSpeech,
                onLanguageSelected = { viewModel.setAudioLanguage(it) }
            )

            Spacer(modifier = Modifier.height(16.dp))

            // TTS Engine selector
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
                        Button(
                            onClick = { viewModel.setChosenTtsEngine("android") },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = if (currentTtsEngine == "android") MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant,
                                contentColor = if (currentTtsEngine == "android") MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant
                            ),
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Android TTS (Offline)", style = TextStyleWithSafeSize())
                        }

                        Button(
                            onClick = { viewModel.setChosenTtsEngine("piper") },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = if (currentTtsEngine == "piper") MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant,
                                contentColor = if (currentTtsEngine == "piper") MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant
                            ),
                            modifier = Modifier.weight(1f)
                        ) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Text("Piper TTS ($voiceLangTag)", style = TextStyleWithSafeSize())
                                if (!isPiperDownloaded) {
                                    val subLabel = when (piperState) {
                                        DownloadStatus.WAITING_FOR_WIFI,
                                        DownloadStatus.RETRYING,
                                        DownloadStatus.DOWNLOADING,
                                        DownloadStatus.INSTALLING -> ModelDownloadManager.formatDownloadProgressLabel(piperModelState, uiLanguage)
                                        else -> if (uiLanguage == "en") "not downloaded" else "sin descargar"
                                    }
                                    Text(subLabel, fontSize = 10.sp)
                                }
                            }
                        }
                    }
                }
            }

            if (currentTtsEngine == "piper" && !isPiperDownloaded) {
                Spacer(modifier = Modifier.height(12.dp))
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.3f))
                ) {
                    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Icon(imageVector = Icons.Default.Warning, contentDescription = null, tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(24.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    if (uiLanguage == "en") "Piper model missing ($voiceLangTag)" else "Falta modelo de Piper ($voiceLangTag)",
                                    style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold)
                                )
                                Text(
                                    when (piperState) {
                                        DownloadStatus.WAITING_FOR_WIFI -> if (uiLanguage == "en") "Waiting for Wi-Fi to start download." else "Esperando Wi-Fi para iniciar la descarga."
                                        DownloadStatus.RETRYING,
                                        DownloadStatus.DOWNLOADING,
                                        DownloadStatus.INSTALLING -> ModelDownloadManager.formatDownloadProgressLabel(piperModelState, uiLanguage)
                                        else -> if (uiLanguage == "en") "Download the $voiceLangTag neural voice to use Piper offline." else "Descarga la voz neuronal $voiceLangTag para usar Piper sin conexión."
                                    },
                                    style = MaterialTheme.typography.bodySmall
                                )
                            }
                            val btnLabel = when (piperState) {
                                DownloadStatus.WAITING_FOR_WIFI,
                                DownloadStatus.RETRYING,
                                DownloadStatus.DOWNLOADING,
                                DownloadStatus.INSTALLING -> ModelDownloadManager.formatDownloadProgressLabel(piperModelState, uiLanguage)
                                else -> if (uiLanguage == "en") "Download Piper ($voiceLangTag)" else "Descargar Piper ($voiceLangTag)"
                            }
                            val runAfterNotifPermission = rememberRunAfterOptionalNotificationPermission()
                            Button(
                                onClick = { runAfterNotifPermission { viewModel.downloadPiperModel(piperModelId) } },
                                modifier = Modifier.testTag("download_piper_button")
                            ) {
                                Text(btnLabel, fontSize = 10.sp)
                            }
                        }
                        if (ModelDownloadManager.isActiveDownloadOrInstall(piperModelState)) {
                            BackgroundDownloadNoticeCard(uiLanguage = uiLanguage)
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(16.dp))

            OutlinedTextField(
                value = textToSpeak,
                onValueChange = { textToSpeak = it },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(130.dp),
                placeholder = { Text(if (uiLanguage == "en") "Write custom text here..." else "Escribe el texto aquí...") },
                shape = RoundedCornerShape(12.dp)
            )

            Spacer(modifier = Modifier.height(16.dp))

            // Prosody controls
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

                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text(RobinTranslations.get("speech_rate", uiLanguage), fontSize = 13.sp)
                        Text(text = "%.1fx".format(speechRate), fontSize = 13.sp, fontWeight = FontWeight.Bold)
                    }
                    Slider(
                        value = speechRate,
                        onValueChange = { viewModel.setSpeechRate(it) },
                        valueRange = 0.5f..2.0f,
                        modifier = Modifier.fillMaxWidth()
                    )

                    Spacer(modifier = Modifier.height(8.dp))

                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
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
                        CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                        Text(
                            if (uiLanguage == "en") "Generating neural audio with Piper..." else "Generando audio neuronal con Piper...",
                            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Bold)
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(20.dp))

            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = { viewModel.speakText(textToSpeak) },
                    enabled = textToSpeak.isNotBlank() && !isPiperGenerating,
                    modifier = Modifier.weight(1f).height(54.dp),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Icon(imageVector = Icons.Filled.VolumeUp, contentDescription = null)
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        if (isPiperGenerating) {
                            if (uiLanguage == "en") "Generating..." else "Generando..."
                        } else {
                            RobinTranslations.get("speak_btn", uiLanguage)
                        }
                    )
                }

                if (isActiveSpeech) {
                    Button(
                        onClick = { viewModel.stopSpeaking() },
                        modifier = Modifier
                            .height(54.dp)
                            .testTag("tts_stop_button"),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.error,
                            contentColor = MaterialTheme.colorScheme.onError
                        ),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Icon(imageVector = Icons.Filled.Stop, contentDescription = null)
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(if (uiLanguage == "en") "Stop" else "Detener")
                    }
                }

                if (currentTtsEngine == "piper" && lastPiperFile != null && lastPiperFile!!.exists()) {
                    FilledTonalButton(
                        onClick = { viewModel.shareExportedPiperAudio(context) },
                        modifier = Modifier.height(54.dp),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Icon(Icons.Default.Share, contentDescription = null)
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(if (uiLanguage == "en") "Export WAV" else "Exportar WAV")
                    }
                }
            }
        }
    }
}
