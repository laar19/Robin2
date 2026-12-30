package com.robin.app.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.robin.app.MainActivity.RobinTranslations
import com.robin.app.data.TranscriptionItem
import com.robin.app.ui.components.RobinHeaderSection
import com.robin.app.viewmodel.GeminiRefineAction
import com.robin.app.viewmodel.HistoryViewModel
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun HistoryScreen(
    viewModel: HistoryViewModel,
    onNavigateToSettings: () -> Unit
) {
    val context = LocalContext.current
    val history by viewModel.filteredHistory.collectAsStateWithLifecycle()
    val totalTrans by viewModel.totalTranscriptions.collectAsStateWithLifecycle()
    val totalSecs by viewModel.totalSecondsProcessed.collectAsStateWithLifecycle()
    val estimatedCost by viewModel.totalCloudCost.collectAsStateWithLifecycle()
    val uiLanguage by viewModel.uiLanguage.collectAsStateWithLifecycle()

    val searchQuery by viewModel.searchQuery.collectAsStateWithLifecycle()
    val sourceFilter by viewModel.selectedSourceFilter.collectAsStateWithLifecycle()
    val favoritesOnly by viewModel.favoritesOnlyFilter.collectAsStateWithLifecycle()
    val refiningItemId by viewModel.refiningItemId.collectAsStateWithLifecycle()
    val refineFeedback by viewModel.refineFeedback.collectAsStateWithLifecycle()

    var exportFormatToSave by remember { mutableStateOf<String?>(null) }
    var itemToRefine by remember { mutableStateOf<TranscriptionItem?>(null) }

    LaunchedEffect(refineFeedback) {
        refineFeedback?.let { msg ->
            Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
            viewModel.clearRefineFeedback()
        }
    }

    // SAF Document creator for exporting
    val createDocumentLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("text/plain")
    ) { uri: Uri? ->
        uri?.let { destUri ->
            try {
                context.contentResolver.openOutputStream(destUri)?.use { out ->
                    when (exportFormatToSave) {
                        "txt" -> viewModel.exportToTxt(out, history)
                        "srt" -> viewModel.exportToSrt(out, history)
                        "json" -> viewModel.exportToJson(out, history)
                    }
                }
                Toast.makeText(
                    context,
                    if (uiLanguage == "en") "File exported successfully" else "Archivo exportado exitosamente",
                    Toast.LENGTH_SHORT
                ).show()
            } catch (e: Exception) {
                Toast.makeText(
                    context,
                    if (uiLanguage == "en") "Export error: ${e.message}" else "Error exportando: ${e.message}",
                    Toast.LENGTH_LONG
                ).show()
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
            statusText = if (uiLanguage == "en") "History" else "Historial",
            onSettingsClick = onNavigateToSettings
        )

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item {
                // Header & Metrics
                Text(
                    text = RobinTranslations.get("history_title", uiLanguage),
                    style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold)
                )
                Text(
                    text = RobinTranslations.get("history_desc", uiLanguage),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(10.dp))

                // Analytics Cards
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(IntrinsicSize.Max),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    MetricMiniCard(
                        title = RobinTranslations.get("stats_trans", uiLanguage),
                        value = "$totalTrans",
                        modifier = Modifier.weight(1f).fillMaxHeight()
                    )
                    val hours = totalSecs / 3600
                    val mins = (totalSecs % 3600) / 60
                    val durStr = if (hours > 0) "${hours}h ${mins}m" else "${mins}m ${totalSecs % 60}s"
                    MetricMiniCard(
                        title = RobinTranslations.get("stats_secs", uiLanguage),
                        value = durStr,
                        modifier = Modifier.weight(1f).fillMaxHeight()
                    )
                    MetricMiniCard(
                        title = RobinTranslations.get("stats_cost", uiLanguage),
                        value = "$%.4f".format(estimatedCost),
                        modifier = Modifier.weight(1f).fillMaxHeight()
                    )
                }

                Spacer(modifier = Modifier.height(12.dp))

                // Search Bar
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { viewModel.searchQuery.value = it },
                    placeholder = { Text(RobinTranslations.get("search_hist", uiLanguage), fontSize = 13.sp) },
                    leadingIcon = { Icon(Icons.Default.Search, contentDescription = null, modifier = Modifier.size(18.dp)) },
                    trailingIcon = {
                        if (searchQuery.isNotBlank()) {
                            IconButton(onClick = { viewModel.searchQuery.value = "" }) {
                                Icon(
                                    Icons.Default.Clear,
                                    contentDescription = if (uiLanguage == "en") "Clear search" else "Limpiar búsqueda",
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    singleLine = true
                )

                Spacer(modifier = Modifier.height(8.dp))

                // Filters Row: Source & Engine & Favorites
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    // Favorites Toggle
                    FilterChip(
                        selected = favoritesOnly,
                        onClick = { viewModel.favoritesOnlyFilter.value = !favoritesOnly },
                        label = { Text(if (uiLanguage == "en") "Favorites" else "Favoritos", fontSize = 11.sp) },
                        leadingIcon = {
                            Icon(
                                imageVector = if (favoritesOnly) Icons.Default.Star else Icons.Default.StarBorder,
                                contentDescription = null,
                                modifier = Modifier.size(14.dp)
                            )
                        }
                    )

                    // Source Filters: App, IME, Widget, File
                    val isEn = uiLanguage.equals("en", ignoreCase = true)
                    listOf(
                        "" to if (isEn) "All sources" else "Todos los orígenes",
                        "app" to "App",
                        "ime" to if (isEn) "IME Keyboard" else "Teclado IME",
                        "widget" to "Widget",
                        "file" to if (isEn) "Files" else "Archivos"
                    ).forEach { (srcKey, label) ->
                        FilterChip(
                            selected = sourceFilter == srcKey,
                            onClick = { viewModel.selectedSourceFilter.value = srcKey },
                            label = { Text(label, fontSize = 11.sp) }
                        )
                    }
                }

                Spacer(modifier = Modifier.height(8.dp))

                // Export & Actions Row
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        if (uiLanguage == "en") "Export:" else "Exportar:",
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    FilledTonalButton(
                        onClick = {
                            exportFormatToSave = "txt"
                            createDocumentLauncher.launch("robin_transcripciones.txt")
                        },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                        shape = RoundedCornerShape(8.dp)
                    ) {
                        Text("TXT", fontSize = 11.sp)
                    }
                    FilledTonalButton(
                        onClick = {
                            exportFormatToSave = "srt"
                            createDocumentLauncher.launch("robin_subtitulos.srt")
                        },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                        shape = RoundedCornerShape(8.dp)
                    ) {
                        Text("SRT", fontSize = 11.sp)
                    }
                    FilledTonalButton(
                        onClick = {
                            exportFormatToSave = "json"
                            createDocumentLauncher.launch("robin_backup.json")
                        },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                        shape = RoundedCornerShape(8.dp)
                    ) {
                        Text("JSON", fontSize = 11.sp)
                    }

                    Spacer(modifier = Modifier.weight(1f))

                    if (history.isNotEmpty()) {
                        TextButton(onClick = { viewModel.clearAllHistory() }) {
                            Text(RobinTranslations.get("clear_all", uiLanguage), color = MaterialTheme.colorScheme.error, fontSize = 11.sp)
                        }
                    }
                }
            }

            if (history.isEmpty()) {
                item {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 40.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Icon(Icons.Default.History, contentDescription = null, modifier = Modifier.size(48.dp), tint = MaterialTheme.colorScheme.outline.copy(alpha = 0.5f))
                            Spacer(modifier = Modifier.height(8.dp))
                            Text(RobinTranslations.get("empty_hist", uiLanguage), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.outline)
                        }
                    }
                }
            } else {
                items(history, key = { it.id }) { item ->
                    HistoryItemCard(
                        item = item,
                        uiLanguage = uiLanguage,
                        isRefining = refiningItemId == item.id,
                        refineEnabled = refiningItemId == null,
                        onToggleFavorite = { viewModel.toggleFavorite(item) },
                        onDelete = { viewModel.deleteItem(item) },
                        onRefineClick = { itemToRefine = item }
                    )
                }
            }
        }
    }

    itemToRefine?.let { selectedItem ->
        AlertDialog(
            onDismissRequest = { itemToRefine = null },
            title = {
                Text(if (uiLanguage == "en") "Refine with Gemini" else "Mejorar con Gemini")
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = if (uiLanguage == "en") {
                            "Creates a new history entry with engine \"Gemini (refinado)\" without modifying the original."
                        } else {
                            "Crea un elemento nuevo con motor \"Gemini (refinado)\" sin modificar el original."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    OutlinedButton(
                        onClick = {
                            viewModel.refineWithGemini(selectedItem, GeminiRefineAction.FIX_PUNCTUATION)
                            itemToRefine = null
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(if (uiLanguage == "en") "Fix punctuation" else "Corregir puntuación")
                    }
                    OutlinedButton(
                        onClick = {
                            viewModel.refineWithGemini(selectedItem, GeminiRefineAction.TRANSLATE_ES)
                            itemToRefine = null
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(if (uiLanguage == "en") "Translate to Spanish" else "Traducir a Español")
                    }
                    OutlinedButton(
                        onClick = {
                            viewModel.refineWithGemini(selectedItem, GeminiRefineAction.TRANSLATE_EN)
                            itemToRefine = null
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(if (uiLanguage == "en") "Translate to English" else "Traducir a Inglés")
                    }
                    OutlinedButton(
                        onClick = {
                            viewModel.refineWithGemini(selectedItem, GeminiRefineAction.TRANSLATE_PT)
                            itemToRefine = null
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(if (uiLanguage == "en") "Translate to Portuguese" else "Traducir a Portugués")
                    }
                    OutlinedButton(
                        onClick = {
                            viewModel.refineWithGemini(selectedItem, GeminiRefineAction.TRANSLATE_FR)
                            itemToRefine = null
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(if (uiLanguage == "en") "Translate to French" else "Traducir a Francés")
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { itemToRefine = null }) {
                    Text(if (uiLanguage == "en") "Cancel" else "Cancelar")
                }
            }
        )
    }
}

@Composable
fun MetricMiniCard(title: String, value: String, modifier: Modifier = Modifier) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
        shape = RoundedCornerShape(12.dp),
        modifier = modifier
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 8.dp, vertical = 10.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Text(
                text = title,
                fontSize = 10.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = value,
                fontSize = 14.sp,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.primary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
fun HistoryItemCard(
    item: TranscriptionItem,
    uiLanguage: String = "es",
    isRefining: Boolean = false,
    refineEnabled: Boolean = true,
    onToggleFavorite: () -> Unit,
    onDelete: () -> Unit,
    onRefineClick: () -> Unit = {}
) {
    val context = LocalContext.current
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Surface(
                        color = MaterialTheme.colorScheme.primaryContainer,
                        shape = RoundedCornerShape(6.dp)
                    ) {
                        Text(
                            text = item.engine,
                            fontSize = 9.sp,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                        )
                    }

                    Surface(
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        shape = RoundedCornerShape(6.dp)
                    ) {
                        Text(
                            text = item.source.uppercase(),
                            fontSize = 9.sp,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                        )
                    }

                    Text(
                        text = SimpleDateFormat("dd MMM HH:mm", Locale.getDefault()).format(Date(item.timestamp)),
                        fontSize = 10.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
                    )
                }

                Row {
                    IconButton(onClick = onToggleFavorite, modifier = Modifier.size(28.dp)) {
                        Icon(
                            imageVector = if (item.isFavorite) Icons.Default.Star else Icons.Default.StarBorder,
                            contentDescription = if (uiLanguage == "en") "Favorite" else "Favorito",
                            tint = if (item.isFavorite) Color(0xFFF59E0B) else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                    IconButton(onClick = onDelete, modifier = Modifier.size(28.dp)) {
                        Icon(
                            imageVector = Icons.Default.DeleteOutline,
                            contentDescription = if (uiLanguage == "en") "Delete" else "Borrar",
                            tint = MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(6.dp))

            Text(
                text = item.text,
                style = MaterialTheme.typography.bodyMedium.copy(fontSize = 13.sp, lineHeight = 18.sp),
                color = MaterialTheme.colorScheme.onSurface
            )

            Spacer(modifier = Modifier.height(6.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(
                    onClick = onRefineClick,
                    enabled = refineEnabled && !isRefining,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                    modifier = Modifier.testTag("refine_gemini_button_${item.id}")
                ) {
                    if (isRefining) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(14.dp),
                            strokeWidth = 2.dp
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Default.AutoAwesome,
                            contentDescription = null,
                            modifier = Modifier.size(14.dp)
                        )
                    }
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = if (uiLanguage == "en") "Refine with Gemini" else "Mejorar con Gemini",
                        fontSize = 11.sp
                    )
                }

                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(
                        onClick = {
                            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            clipboard.setPrimaryClip(ClipData.newPlainText("Robin Transcript", item.text))
                            Toast.makeText(
                                context,
                                if (uiLanguage == "en") "Copied" else "Copiado",
                                Toast.LENGTH_SHORT
                            ).show()
                        },
                        modifier = Modifier.size(24.dp)
                    ) {
                        Icon(
                            Icons.Default.ContentCopy,
                            contentDescription = if (uiLanguage == "en") "Copy" else "Copiar",
                            modifier = Modifier.size(15.dp)
                        )
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                    IconButton(
                        onClick = {
                            val sendIntent = Intent().apply {
                                action = Intent.ACTION_SEND
                                putExtra(Intent.EXTRA_TEXT, item.text)
                                type = "text/plain"
                            }
                            context.startActivity(
                                Intent.createChooser(
                                    sendIntent,
                                    if (uiLanguage == "en") "Share transcript" else "Compartir transcripción"
                                )
                            )
                        },
                        modifier = Modifier.size(24.dp)
                    ) {
                        Icon(
                            Icons.Default.Share,
                            contentDescription = if (uiLanguage == "en") "Share" else "Compartir",
                            modifier = Modifier.size(15.dp)
                        )
                    }
                }
            }
        }
    }
}
