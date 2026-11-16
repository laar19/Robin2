package com.robin.app.ui.screens

import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.robin.app.speech.accessibility.VoiceAccessibilityService
import com.robin.app.speech.floating.FloatingVoiceService
import com.robin.app.ui.components.RobinHeaderSection
import com.robin.app.ui.components.verticalScrollAndCompactLayout
import com.robin.app.viewmodel.SettingsViewModel

@Composable
fun SystemAccessScreen(
    settingsViewModel: SettingsViewModel,
    onNavigateToSettings: () -> Unit
) {
    val context = LocalContext.current
    val userSettings by settingsViewModel.userSettings.collectAsStateWithLifecycle()
    val uiLanguage = userSettings.uiLanguage

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp)
    ) {
        RobinHeaderSection(
            uiLanguage = uiLanguage,
            statusText = "Acceso SO",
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
                buttonText = if (uiLanguage == "en") "Launch Floating Widget" else "Lanzar Widget Flotante",
                onClick = {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(context)) {
                        Toast.makeText(context, "Requiere permiso para mostrar sobre otras apps", Toast.LENGTH_LONG).show()
                        val intent = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION)
                        context.startActivity(intent)
                    } else {
                        FloatingVoiceService.start(context)
                        Toast.makeText(context, "Widget activado", Toast.LENGTH_SHORT).show()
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
                buttonText = if (isA11yActive) "✓ Activo" else "Habilitar Accesibilidad",
                onClick = {
                    try {
                        context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                    } catch (e: Exception) {
                        Toast.makeText(context, e.message, Toast.LENGTH_SHORT).show()
                    }
                }
            )
        }
    }
}

@Composable
fun SystemCard(
    icon: ImageVector,
    title: String,
    description: String,
    buttonText: String,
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
            Spacer(modifier = Modifier.height(12.dp))
            Button(
                onClick = onClick,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(10.dp)
            ) {
                Text(buttonText)
            }
        }
    }
}
