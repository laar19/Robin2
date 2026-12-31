package com.robin.app.ui.screens

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.robin.app.MainActivity.RobinTranslations
import com.robin.app.speech.DownloadStatus
import com.robin.app.speech.ModelDownloadManager
import com.robin.app.speech.SttStatus
import com.robin.app.ui.components.BackgroundDownloadNoticeCard
import com.robin.app.ui.components.CleanPulsatingSoundwaves
import com.robin.app.ui.components.EngineListItem
import com.robin.app.ui.components.OnResumeEffect
import com.robin.app.ui.components.RobinHeaderSection
import com.robin.app.ui.components.TextStyleWithSafeSize
import com.robin.app.ui.components.VoiceLanguageSelector
import com.robin.app.ui.components.rememberRunAfterOptionalNotificationPermission
import com.robin.app.ui.components.verticalScrollAndCompactLayout
import com.robin.app.viewmodel.SttViewModel

@Composable
fun SttScreen(
    viewModel: SttViewModel,
    onNavigateToSettings: () -> Unit
) {
    val context = LocalContext.current
    val uiLanguage by viewModel.uiLanguage.collectAsStateWithLifecycle()

    DisposableEffect(viewModel) {
        onDispose {
            viewModel.stopRecordingIfActive()
        }
    }

    OnResumeEffect {
        viewModel.refreshModelStates()
    }

    val sttStatus by viewModel.sttStatus.collectAsStateWithLifecycle()
    val statusDetail by viewModel.statusDetail.collectAsStateWithLifecycle()
    val statusLabel = remember(sttStatus, statusDetail, uiLanguage) {
        formatSttStatusLabel(sttStatus, statusDetail, uiLanguage)
    }
    val isListening by viewModel.isListening.collectAsStateWithLifecycle()
    val liveTranscript by viewModel.liveTranscript.collectAsStateWithLifecycle()
    val matchError by viewModel.matchError.collectAsStateWithLifecycle()
    val progressBar by viewModel.progressBar.collectAsStateWithLifecycle()
    val currentLanguage by viewModel.currentLanguage.collectAsStateWithLifecycle()
    val currentEngine by viewModel.chosenEngine.collectAsStateWithLifecycle()

    val filePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        uri?.let {
            try {
                context.contentResolver.openInputStream(it)?.use { stream ->
                    val filename = com.robin.app.audio.RecordingsCleanup.sanitizeFilename(
                        it.lastPathSegment,
                        fallbackBaseName = "media_file"
                    )
                    viewModel.processImportedFile(stream, filename)
                }
            } catch (e: Exception) {
                Toast.makeText(context, "Error: ${e.message}", Toast.LENGTH_SHORT).show()
            }
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { isGranted: Boolean ->
        if (isGranted) {
            viewModel.startRecording()
        } else {
            Toast.makeText(
                context,
                if (uiLanguage == "en") "Microphone permission is required." else "Se requiere permiso de micrófono.",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    val isVoskDownloaded by viewModel.isVoskDownloaded.collectAsStateWithLifecycle()
    val isWhisperDownloaded by viewModel.isWhisperDownloaded.collectAsStateWithLifecycle()
    val isPiperDownloaded by viewModel.isPiperDownloaded.collectAsStateWithLifecycle()
    val modelStatesMap by viewModel.modelStatesMap.collectAsStateWithLifecycle()
    val pendingRetry by viewModel.pendingRetry.collectAsStateWithLifecycle()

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

        AnimatedVisibility(visible = progressBar != null, enter = fadeIn(), exit = fadeOut()) {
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
                            TextButton(onClick = { viewModel.discardPendingAudio() }) {
                                Text(
                                    RobinTranslations.get("discard_audio", uiLanguage),
                                    color = MaterialTheme.colorScheme.onErrorContainer
                                )
                            }
                            Spacer(modifier = Modifier.width(8.dp))
                            Button(
                                onClick = { viewModel.retryPendingAudio() },
                                modifier = Modifier.testTag("retry_audio_button"),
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

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .verticalScrollAndCompactLayout(),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            val isFileTranscribing by viewModel.isFileTranscribing.collectAsStateWithLifecycle()
            val voiceLangTag = currentLanguage.uppercase()
            val isVoiceLanguageEnabled = !isListening && !isFileTranscribing &&
                sttStatus != SttStatus.PROCESSING &&
                sttStatus != SttStatus.TRANSCRIBING &&
                sttStatus != SttStatus.DECODING

            VoiceLanguageSelector(
                selectedLanguage = currentLanguage,
                uiLanguage = uiLanguage,
                enabled = isVoiceLanguageEnabled,
                onLanguageSelected = { viewModel.setAudioLanguage(it) }
            )

            // Native Engines Status Card
            val hasAnyLocalModel = isVoskDownloaded || isWhisperDownloaded || isPiperDownloaded
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = Color(0xFFD4E8E0)),
                shape = RoundedCornerShape(24.dp),
                elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = if (uiLanguage == "en") "Native Engines" else "Motores Nativos",
                            style = MaterialTheme.typography.labelLarge.copy(
                                fontWeight = FontWeight.Bold,
                                color = Color(0xFF334155),
                                letterSpacing = (-0.3).sp
                            )
                        )
                        if (hasAnyLocalModel) {
                            Surface(
                                color = Color.White.copy(alpha = 0.6f),
                                shape = RoundedCornerShape(10.dp)
                            ) {
                                Text(
                                    text = if (uiLanguage == "en") "Ready Offline" else "Listo Offline",
                                    fontSize = 9.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = Color(0xFF047857),
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                                )
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(12.dp))

                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            EngineListItem(name = "Vosk STT ($voiceLangTag)", downloaded = isVoskDownloaded, uiLanguage = uiLanguage, modifier = Modifier.weight(1f))
                            EngineListItem(name = "Whisper Tiny", downloaded = isWhisperDownloaded, uiLanguage = uiLanguage, modifier = Modifier.weight(1f))
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            EngineListItem(name = "Piper TTS ($voiceLangTag)", downloaded = isPiperDownloaded, uiLanguage = uiLanguage, modifier = Modifier.weight(1f))
                            EngineListItem(name = "Android STT", downloaded = true, uiLanguage = uiLanguage, modifier = Modifier.weight(1f))
                        }
                    }
                }
            }

            // Engine Selection
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                shape = RoundedCornerShape(16.dp),
                elevation = CardDefaults.cardElevation(2.dp)
            ) {
                Column(modifier = Modifier.padding(14.dp)) {
                    Text(
                        text = RobinTranslations.get("choose_engine", uiLanguage),
                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold)
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        val androidSttLabel = if (viewModel.isSpeechOnDevice()) "Android STT (Offline)" else "Android STT (Google)"
                        Button(
                            onClick = { viewModel.setChosenEngine("android_stt") },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = if (currentEngine == "android_stt") MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant,
                                contentColor = if (currentEngine == "android_stt") MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        ) {
                            Text(androidSttLabel, style = TextStyleWithSafeSize().copy(fontSize = 11.sp, fontWeight = FontWeight.Bold))
                        }

                        // Vosk
                        val voskModelId = if (currentLanguage == "en") "vosk_en" else "vosk_es"
                        val voskModelState = modelStatesMap[voskModelId]
                        val voskState = voskModelState?.status
                        val isVoskInstalled = isVoskDownloaded
                        if (isVoskInstalled) {
                            Button(
                                onClick = { viewModel.setChosenEngine("vosk") },
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = if (currentEngine == "vosk") MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant,
                                    contentColor = if (currentEngine == "vosk") MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            ) {
                                Text("Vosk STT ($voiceLangTag)", style = TextStyleWithSafeSize().copy(fontSize = 11.sp, fontWeight = FontWeight.Bold))
                            }
                        } else {
                            val voskBtnLabel = when (voskState) {
                                DownloadStatus.WAITING_FOR_WIFI,
                                DownloadStatus.RETRYING,
                                DownloadStatus.DOWNLOADING,
                                DownloadStatus.INSTALLING -> ModelDownloadManager.formatDownloadProgressLabel(voskModelState, uiLanguage)
                                else -> if (uiLanguage == "en") "Download Vosk ($voiceLangTag)" else "Descargar Vosk ($voiceLangTag)"
                            }
                            val runAfterNotifPermission = rememberRunAfterOptionalNotificationPermission()
                            FilledTonalButton(
                                onClick = { runAfterNotifPermission { viewModel.downloadModel(voskModelId) } },
                                modifier = Modifier.testTag("download_vosk_button")
                            ) {
                                Icon(
                                    imageVector = if (voskState == DownloadStatus.WAITING_FOR_WIFI) Icons.Default.WifiOff else Icons.Default.Download,
                                    contentDescription = null,
                                    modifier = Modifier.size(13.dp)
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                                Text(voskBtnLabel, style = TextStyleWithSafeSize().copy(fontSize = 11.sp))
                            }
                        }

                        // Whisper Local
                        val whisperModelState = modelStatesMap["whisper_tiny"]
                        val whisperState = whisperModelState?.status
                        if (isWhisperDownloaded) {
                            Button(
                                onClick = { viewModel.setChosenEngine("whisper_cpp") },
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = if (currentEngine == "whisper_cpp") MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant,
                                    contentColor = if (currentEngine == "whisper_cpp") MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            ) {
                                Text("Whisper Local (Offline)", style = TextStyleWithSafeSize().copy(fontSize = 11.sp, fontWeight = FontWeight.Bold))
                            }
                        } else {
                            val whisperBtnLabel = when (whisperState) {
                                DownloadStatus.WAITING_FOR_WIFI,
                                DownloadStatus.RETRYING,
                                DownloadStatus.DOWNLOADING,
                                DownloadStatus.INSTALLING -> ModelDownloadManager.formatDownloadProgressLabel(whisperModelState, uiLanguage)
                                else -> if (uiLanguage == "en") "Download Whisper Tiny" else "Descargar Whisper Tiny"
                            }
                            val runAfterNotifPermission = rememberRunAfterOptionalNotificationPermission()
                            FilledTonalButton(onClick = { runAfterNotifPermission { viewModel.downloadModel("whisper_tiny") } }) {
                                Icon(
                                    imageVector = if (whisperState == DownloadStatus.WAITING_FOR_WIFI) Icons.Default.WifiOff else Icons.Default.Download,
                                    contentDescription = null,
                                    modifier = Modifier.size(13.dp)
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                                Text(whisperBtnLabel, style = TextStyleWithSafeSize().copy(fontSize = 11.sp))
                            }
                        }

                        Button(
                            onClick = { viewModel.setChosenEngine("whisper_api") },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = if (currentEngine == "whisper_api") MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant,
                                contentColor = if (currentEngine == "whisper_api") MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        ) {
                            Text("Whisper API", style = TextStyleWithSafeSize().copy(fontSize = 11.sp, fontWeight = FontWeight.Bold))
                        }

                        Button(
                            onClick = { viewModel.setChosenEngine("gemini_cloud") },
                            modifier = Modifier.testTag("select_gemini_cloud_button"),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = if (currentEngine == "gemini_cloud") MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant,
                                contentColor = if (currentEngine == "gemini_cloud") MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        ) {
                            Text("Gemini Cloud", style = TextStyleWithSafeSize().copy(fontSize = 11.sp, fontWeight = FontWeight.Bold))
                        }
                    }

                    val hasActiveSttDownload = listOf("vosk_es", "vosk_en", "whisper_tiny").any {
                        ModelDownloadManager.isActiveDownloadOrInstall(modelStatesMap[it])
                    }
                    if (hasActiveSttDownload) {
                        Spacer(modifier = Modifier.height(10.dp))
                        BackgroundDownloadNoticeCard(uiLanguage = uiLanguage)
                    }
                }
            }

            // Big Record Button
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 12.dp),
                contentAlignment = Alignment.Center
            ) {
                Box(
                    modifier = Modifier
                        .size(92.dp)
                        .clip(CircleShape)
                        .clickable {
                            if (isListening) {
                                viewModel.stopRecording()
                            } else {
                                val hasPermission = ContextCompat.checkSelfPermission(
                                    context, Manifest.permission.RECORD_AUDIO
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
                    Icon(
                        imageVector = if (isListening) Icons.Default.Stop else Icons.Default.Mic,
                        contentDescription = if (isListening) {
                            if (uiLanguage == "en") "Stop" else "Detener"
                        } else {
                            if (uiLanguage == "en") "Record" else "Grabar"
                        },
                        tint = Color.White,
                        modifier = Modifier.size(38.dp)
                    )
                }
            }

            val rmsLevel by viewModel.rmsLevel.collectAsStateWithLifecycle()
            CleanPulsatingSoundwaves(isPulsing = isListening, rmsLevel = rmsLevel)

            // Results container
            val lastResultEngineName by viewModel.lastResultEngineName.collectAsStateWithLifecycle()
            val activeEngineDisplay = remember(currentEngine) { viewModel.getActiveSttEngine().displayName }
            val resultBannerEngine = (lastResultEngineName ?: activeEngineDisplay).uppercase()
            val resultPrefix = if (uiLanguage == "en") "LATEST RESULT" else "ÚLTIMO RESULTADO"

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
                        text = "$resultPrefix • $resultBannerEngine",
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.primary,
                        letterSpacing = 1.sp
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = liveTranscript.ifBlank {
                            if (uiLanguage == "en") {
                                "Tap record or import audio/video files to transcribe."
                            } else {
                                "Presiona grabar o importa archivos de audio para transcribir."
                            }
                        },
                        style = MaterialTheme.typography.bodyMedium.copy(
                            lineHeight = 20.sp,
                            color = if (liveTranscript.isBlank()) MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f) else MaterialTheme.colorScheme.onSurface
                        )
                    )
                }
            }

            val fileEngine = remember(currentEngine, currentLanguage, isWhisperDownloaded, isVoskDownloaded) {
                viewModel.getFileTranscriptionEngine()
            }

            Surface(
                color = if (fileEngine == null) {
                    MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.6f)
                } else {
                    MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
                },
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = if (fileEngine == null) Icons.Default.Warning else Icons.Default.Info,
                        contentDescription = null,
                        modifier = Modifier.size(14.dp),
                        tint = if (fileEngine == null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = if (fileEngine != null) {
                            if (uiLanguage == "en") {
                                "File transcriber: ${fileEngine.displayName} (MediaCodec 16 kHz Mono)"
                            } else {
                                "Transcriptor de archivos: ${fileEngine.displayName} (MediaCodec 16 kHz Mono)"
                            }
                        } else {
                            if (uiLanguage == "en") {
                                "No engine available for file transcription. Download Vosk or Whisper Tiny, or configure an API Key."
                            } else {
                                "Ningún motor disponible para transcribir archivos. Descarga Vosk o Whisper Tiny, o configura una API Key."
                            }
                        },
                        fontSize = 11.sp,
                        color = if (fileEngine == null) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            // File Actions
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedButton(
                    onClick = { filePickerLauncher.launch(arrayOf("*/*")) },
                    enabled = !isFileTranscribing && fileEngine != null,
                    modifier = Modifier
                        .weight(1f)
                        .height(50.dp)
                        .testTag("import_media_button"),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Icon(Icons.Default.CloudUpload, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(if (uiLanguage == "en") "Import Media" else "Importar Audio/Video", style = TextStyleWithSafeSize().copy(fontWeight = FontWeight.Bold))
                }

                if (isFileTranscribing) {
                    Button(
                        onClick = { viewModel.cancelFileTranscription() },
                        modifier = Modifier
                            .weight(1f)
                            .height(50.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Icon(Icons.Default.Cancel, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(if (uiLanguage == "en") "Cancel" else "Cancelar", style = TextStyleWithSafeSize().copy(fontWeight = FontWeight.Bold))
                    }
                }

                if (liveTranscript.isNotBlank()) {
                    Button(
                        onClick = {
                            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            clipboard.setPrimaryClip(ClipData.newPlainText("Robin Transcript", liveTranscript))
                            Toast.makeText(
                                context,
                                if (uiLanguage == "en") "Copied" else "Copiado",
                                Toast.LENGTH_SHORT
                            ).show()
                        },
                        modifier = Modifier
                            .weight(1f)
                            .height(50.dp),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Icon(Icons.Default.ContentCopy, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(if (uiLanguage == "en") "Copy" else "Copiar", style = TextStyleWithSafeSize().copy(fontWeight = FontWeight.Bold))
                    }
                }
            }

            Spacer(modifier = Modifier.height(16.dp))
        }
    }
}

fun formatSttStatusLabel(status: SttStatus, detail: String?, uiLanguage: String): String {
    val isEn = uiLanguage.equals("en", ignoreCase = true)
    return when (status) {
        SttStatus.IDLE -> if (isEn) "Idle" else "Inactivo"
        SttStatus.READY_TO_SPEAK -> if (isEn) "Ready to speak" else "Listo para hablar"
        SttStatus.LISTENING -> if (isEn) "Listening..." else "Escuchando..."
        SttStatus.PROCESSING -> if (isEn) "Processing..." else "Procesando..."
        SttStatus.TRANSCRIBING -> if (detail != null) {
            if (isEn) "Transcribing part $detail..." else "Transcribiendo parte $detail..."
        } else {
            if (isEn) "Transcribing..." else "Transcribiendo..."
        }
        SttStatus.DOWNLOADING -> if (detail != null) {
            if (isEn) "Downloading... $detail%" else "Descargando... $detail %"
        } else {
            if (isEn) "Downloading..." else "Descargando..."
        }
        SttStatus.INSTALLING -> if (isEn) "Installing..." else "Instalando..."
        SttStatus.WAITING_FOR_WIFI -> if (isEn) "Waiting for Wi-Fi" else "Esperando Wi-Fi"
        SttStatus.RETRYING -> if (isEn) "Retrying..." else "Reintentando..."
        SttStatus.DECODING -> if (detail != null) {
            if (isEn) "Decoding ($detail)..." else "Decodificando ($detail)..."
        } else {
            if (isEn) "Decoding media..." else "Decodificando archivo..."
        }
        SttStatus.CANCELLED -> if (isEn) "Cancelled" else "Cancelado"
        SttStatus.NO_SPEECH -> if (isEn) "No speech detected" else "Sin voz detectada"
        SttStatus.ERROR -> if (isEn) "STT Error" else "Error STT"
    }
}
