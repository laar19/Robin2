package com.robin.app.ui.screens

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.robin.app.speech.accessibility.VoiceAccessibilityService
import com.robin.app.speech.floating.FloatingVoiceService
import com.robin.app.ui.components.RobinHeaderSection
import com.robin.app.ui.components.hasNotificationPermission
import com.robin.app.ui.components.verticalScrollAndCompactLayout
import com.robin.app.viewmodel.SettingsViewModel

@Composable
fun SystemAccessScreen(
    settingsViewModel: SettingsViewModel,
    onNavigateToSettings: () -> Unit,
    autoRequestMic: Boolean = false,
    onAutoRequestMicConsumed: () -> Unit = {}
) {
    val context = LocalContext.current
    val userSettings by settingsViewModel.userSettings.collectAsStateWithLifecycle()
    val uiLanguage = userSettings.uiLanguage
    var showAccessibilityConsentDialog by remember { mutableStateOf(false) }
    var launchWidgetAfterPermission by remember { mutableStateOf(false) }
    var askedNotificationsOnce by rememberSaveable { mutableStateOf(false) }

    fun tryLaunchFloatingWidget() {
        val started = FloatingVoiceService.start(context, uiLanguage)
        if (started) {
            Toast.makeText(
                context,
                if (uiLanguage == "en") "Widget activated" else "Widget activado",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    val widgetPermissionsLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val micGranted = results[Manifest.permission.RECORD_AUDIO] == true ||
            FloatingVoiceService.hasRecordAudioPermission(context)
        val shouldLaunch = launchWidgetAfterPermission
        launchWidgetAfterPermission = false
        if (!micGranted) {
            Toast.makeText(
                context,
                FloatingVoiceService.micPermissionRequiredMessage(uiLanguage),
                Toast.LENGTH_LONG
            ).show()
        } else if (shouldLaunch) {
            tryLaunchFloatingWidget()
        }
    }

    LaunchedEffect(autoRequestMic) {
        if (autoRequestMic) {
            onAutoRequestMicConsumed()
            if (!FloatingVoiceService.hasRecordAudioPermission(context)) {
                launchWidgetAfterPermission = Settings.canDrawOverlays(context)
                val perms = buildList {
                    add(Manifest.permission.RECORD_AUDIO)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !hasNotificationPermission(context)) {
                        add(Manifest.permission.POST_NOTIFICATIONS)
                    }
                }.toTypedArray()
                widgetPermissionsLauncher.launch(perms)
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
            statusText = if (uiLanguage == "en") "OS Access" else "Acceso SO",
            onSettingsClick = onNavigateToSettings
        )

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScrollAndCompactLayout(),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Text(
                text = if (uiLanguage == "en") "OS Deep Voice Integration" else "Integración Profunda en el Sistema",
                style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold)
            )
            Text(
                text = if (uiLanguage == "en")
                    "Use Robin voice dictation globally across any app via 3 native system surfaces."
                else
                    "Usa el dictado de voz de Robin en cualquier app a través de 3 superficies del sistema.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            // 1. IME Keyboard
            SystemCard(
                icon = Icons.Default.Keyboard,
                title = if (uiLanguage == "en") "1. Native Voice Input Method (IME)" else "1. Teclado de Entrada de Voz (IME)",
                description = if (uiLanguage == "en")
                    "Dedicated microphone keyboard for WhatsApp, Telegram, Notes, Chrome, etc."
                else
                    "Teclado con micrófono dedicado para WhatsApp, Telegram, Notas, Chrome, etc.",
                buttonText = if (uiLanguage == "en") "Configure Keyboard" else "Activar Teclado",
                onClick = {
                    try {
                        context.startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS))
                    } catch (e: Exception) {
                        Toast.makeText(context, e.message, Toast.LENGTH_SHORT).show()
                    }
                }
            )

            // 2. Floating Dictation Bubble
            SystemCard(
                icon = Icons.Default.Layers,
                title = if (uiLanguage == "en") "2. Floating Overlay Widget" else "2. Widget Flotante en Pantalla",
                description = if (uiLanguage == "en")
                    "Persistent on-screen microphone bubble to record and inject text directly anywhere."
                else
                    "Burbuja flotante de micrófono persistente para grabar e inyectar texto donde sea.",
                note = if (uiLanguage == "en")
                    "Without the accessibility service, Robin cannot detect password fields and dictated text is copied to the clipboard."
                else
                    "Sin el servicio de accesibilidad, Robin no puede detectar los campos de contraseña y el texto dictado se copia al portapapeles.",
                buttonText = if (uiLanguage == "en") "Launch Floating Widget" else "Lanzar Widget Flotante",
                onClick = {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(context)) {
                        Toast.makeText(
                            context,
                            if (uiLanguage == "en") "Permission to display over other apps is required"
                            else "Requiere permiso para mostrar sobre otras apps",
                            Toast.LENGTH_LONG
                        ).show()
                        val intent = Intent(
                            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            Uri.parse("package:${context.packageName}")
                        )
                        context.startActivity(intent)
                    } else if (!FloatingVoiceService.hasRecordAudioPermission(context) ||
                        (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                            !askedNotificationsOnce &&
                            !hasNotificationPermission(context))
                    ) {
                        val missingPerms = buildList {
                            if (!FloatingVoiceService.hasRecordAudioPermission(context)) {
                                add(Manifest.permission.RECORD_AUDIO)
                            }
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                                !askedNotificationsOnce &&
                                !hasNotificationPermission(context)
                            ) {
                                askedNotificationsOnce = true
                                add(Manifest.permission.POST_NOTIFICATIONS)
                            }
                        }.toTypedArray()
                        launchWidgetAfterPermission = true
                        widgetPermissionsLauncher.launch(missingPerms)
                    } else {
                        tryLaunchFloatingWidget()
                    }
                }
            )

            // 3. Accessibility Text Injection
            val isA11yActive = VoiceAccessibilityService.isServiceRunning()
            SystemCard(
                icon = Icons.Default.AccessibilityNew,
                title = if (uiLanguage == "en") "3. Accessibility Auto-Paste Injection" else "3. Servicio de Inyección Directa",
                description = if (uiLanguage == "en")
                    "Allows Robin to inject transcribed text directly into focused text fields."
                else
                    "Permite a Robin inyectar el texto dictado directamente en el campo de texto enfocado.",
                buttonText = if (isA11yActive) {
                    if (uiLanguage == "en") "✓ Active" else "✓ Activo"
                } else {
                    if (uiLanguage == "en") "Enable Accessibility" else "Habilitar Accesibilidad"
                },
                buttonTestTag = "accessibility_settings_button",
                onClick = { showAccessibilityConsentDialog = true }
            )
        }
    }

    if (showAccessibilityConsentDialog) {
        AlertDialog(
            onDismissRequest = { showAccessibilityConsentDialog = false },
            icon = {
                Icon(
                    Icons.Default.AccessibilityNew,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary
                )
            },
            title = {
                Text(
                    text = if (uiLanguage == "en") "Accessibility Service Consent" else "Consentimiento de Accesibilidad",
                    fontWeight = FontWeight.Bold
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = if (uiLanguage == "en")
                            "Robin uses this optional service to find the currently focused text field, read its current text to append your dictation, and check whether it is a password field.\n\n" +
                                "• This accessibility service does not store or send the field's content anywhere by itself.\n" +
                                "• Depending on the engine you use, dictated audio may be sent to external servers: Google's servers if on-device speech recognition is unavailable, or Whisper API / Gemini if you select them.\n" +
                                "• This service is optional: without it, Robin copies the dictated text to your clipboard."
                        else
                            "Robin usa este servicio opcional para buscar el campo de texto enfocado, leer su texto actual para añadir el dictado y comprobar si es un campo de contraseña.\n\n" +
                                "• Este servicio de accesibilidad no guarda ni envía por sí mismo ese contenido.\n" +
                                "• El audio dictado puede enviarse a servidores externos según el motor: a Google si el reconocimiento del teléfono no es local, o a Whisper API / Gemini si los eliges.\n" +
                                "• Es opcional: si no lo activas, Robin copiará el texto dictado al portapapeles."
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        showAccessibilityConsentDialog = false
                        try {
                            val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                            context.startActivity(intent)
                        } catch (e: Exception) {
                            Toast.makeText(
                                context,
                                if (uiLanguage == "en") "Error opening accessibility settings" else "Error abriendo accesibilidad",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    },
                    modifier = Modifier.testTag("accessibility_consent_confirm")
                ) {
                    Text(if (uiLanguage == "en") "Proceed to Settings" else "Ir a Ajustes")
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { showAccessibilityConsentDialog = false },
                    modifier = Modifier.testTag("accessibility_consent_cancel")
                ) {
                    Text(if (uiLanguage == "en") "Cancel (Use Clipboard)" else "Cancelar (Usar Portapapeles)")
                }
            }
        )
    }
}

@Composable
fun SystemCard(
    icon: ImageVector,
    title: String,
    description: String,
    buttonText: String,
    note: String? = null,
    buttonTestTag: String? = null,
    onClick: () -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Surface(
                    color = MaterialTheme.colorScheme.primaryContainer,
                    shape = RoundedCornerShape(10.dp)
                ) {
                    Icon(imageVector = icon, contentDescription = null, modifier = Modifier.padding(8.dp).size(22.dp), tint = MaterialTheme.colorScheme.onPrimaryContainer)
                }
                Spacer(modifier = Modifier.width(10.dp))
                Text(title, style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold))
            }
            Spacer(modifier = Modifier.height(8.dp))
            Text(description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (note != null) {
                Spacer(modifier = Modifier.height(6.dp))
                Text(note, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Spacer(modifier = Modifier.height(12.dp))
            Button(
                onClick = onClick,
                modifier = Modifier
                    .fillMaxWidth()
                    .let { if (buttonTestTag != null) it.testTag(buttonTestTag) else it },
                shape = RoundedCornerShape(10.dp)
            ) {
                Text(buttonText)
            }
        }
    }
}
