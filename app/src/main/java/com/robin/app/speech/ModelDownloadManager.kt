package com.robin.app.speech

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.workDataOf
import java.util.concurrent.TimeUnit
import com.robin.app.RobinApplication
import com.robin.app.data.SettingsRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class SpeechModel(
    val id: String,
    val name: String,
    val category: String, // "STT" or "TTS"
    val url: String,
    val sizeBytes: Long,
    val sha256: String,
    val type: String, // "zip" or "file"
    val description: String,
    val available: Boolean = true
) {
    val formattedSize: String
        get() {
            val mb = sizeBytes.toDouble() / (1024.0 * 1024.0)
            return "%.1f MB".format(mb)
        }
}

enum class DownloadStatus {
    NOT_DOWNLOADED,
    ENQUEUED,
    WAITING_FOR_WIFI,
    RETRYING,
    DOWNLOADING,
    INSTALLING,
    INSTALLED,
    FAILED
}

data class ModelState(
    val status: DownloadStatus,
    val progress: Float = 0f,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val errorMessage: String? = null
)

object ModelDownloadManager {
    const val VOSK = "vosk_es"
    const val VOSK_EN = "vosk_en"
    const val WHISPER_TINY = "whisper_tiny"
    const val PIPER_ES = "piper_es"
    const val PIPER_EN = "piper_en"

    // Backward-compatible aliases
    const val WHISPER = "whisper_tiny"
    const val PIPER = "piper_es"

    private var cachedCatalog: List<SpeechModel>? = null

    /**
     * Loads models catalog from assets/models_catalog.json
     */
    @Synchronized
    fun loadCatalog(context: Context): List<SpeechModel> {
        cachedCatalog?.let { return it }

        return try {
            val jsonString = context.assets.open("models_catalog.json").bufferedReader().use { it.readText() }
            val jsonArray = JSONArray(jsonString)
            val list = mutableListOf<SpeechModel>()
            for (i in 0 until jsonArray.length()) {
                val obj = jsonArray.getJSONObject(i)
                list.add(
                    SpeechModel(
                        id = obj.getString("id"),
                        name = obj.getString("name"),
                        category = obj.optString("category", "STT"),
                        url = obj.optString("url", ""),
                        sizeBytes = obj.optLong("sizeBytes", 0L),
                        sha256 = obj.optString("sha256", ""),
                        type = obj.optString("type", "zip"),
                        description = obj.optString("description", ""),
                        available = obj.optBoolean("available", true)
                    )
                )
            }
            cachedCatalog = list
            list
        } catch (e: Exception) {
            emptyList()
        }
    }

    /**
     * Returns true only if installed.json marker file exists and is valid.
     */
    fun isModelDownloaded(context: Context, modelId: String): Boolean {
        return try {
            val markerFile = File(context.filesDir, "speech_models/$modelId/installed.json")
            if (!markerFile.exists() || markerFile.length() < 10) return false
            val json = JSONObject(markerFile.readText())
            json.has("installedAt") && json.optString("id") == modelId
        } catch (_: Exception) {
            false
        }
    }

    fun getModelDirectory(context: Context, modelId: String): File {
        return File(context.filesDir, "speech_models/$modelId")
    }

    /**
     * Returns true when the active network is cellular/metered rather than unmetered Wi-Fi/Ethernet.
     */
    fun isMeteredOrNonWifi(context: Context): Boolean {
        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return false
            val activeNetwork = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(activeNetwork) ?: return false
            val isWifiOrEthernet = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
            if (isWifiOrEthernet) {
                cm.isActiveNetworkMetered
            } else {
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) || cm.isActiveNetworkMetered
            }
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Single entry point for app downloads: reads the live downloadWifiOnly preference from
     * SettingsRepository before enqueueing WorkManager with the matching network constraint.
     */
    suspend fun enqueueDownloadRespectingSettings(
        context: Context,
        modelId: String,
        settingsRepository: SettingsRepository? = null
    ): Boolean {
        val repo = settingsRepository
            ?: (context.applicationContext as? RobinApplication)?.container?.settingsRepository
        val wifiOnly = try {
            repo?.userSettingsFlow?.first()?.downloadWifiOnly ?: true
        } catch (_: Exception) {
            true
        }
        downloadModel(context, modelId, wifiOnly)
        return wifiOnly
    }

    @Volatile
    internal var workEnqueuerOverride: ((Context, String, androidx.work.OneTimeWorkRequest) -> Unit)? = null

    internal data class ExistingWorkSnapshot(
        val state: WorkInfo.State,
        val requiredNetworkType: NetworkType?
    )

    /**
     * Decides how to handle a new download request for the same model:
     * - If work is already RUNNING -> KEEP (never kill/duplicate an active download or install).
     * - If work is ENQUEUED/BLOCKED with the same network constraint -> KEEP.
     * - If work is ENQUEUED/BLOCKED and the network constraint changed -> REPLACE.
     * - Otherwise (empty or terminal states) -> REPLACE.
     */
    internal fun resolveWorkPolicy(
        existing: List<ExistingWorkSnapshot>,
        desiredNetworkType: NetworkType
    ): ExistingWorkPolicy {
        if (existing.any { it.state == WorkInfo.State.RUNNING }) {
            return ExistingWorkPolicy.KEEP
        }
        val pending = existing.firstOrNull {
            it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.BLOCKED
        }
        if (pending != null) {
            return if (pending.requiredNetworkType == desiredNetworkType) {
                ExistingWorkPolicy.KEEP
            } else {
                ExistingWorkPolicy.REPLACE
            }
        }
        return ExistingWorkPolicy.REPLACE
    }

    /**
     * Starts download via WorkManager CoroutineWorker with Wi-Fi constraint support
     * and safe KEEP/REPLACE deduplication.
     */
    fun downloadModel(context: Context, modelId: String, wifiOnly: Boolean = false) {
        val desiredNetworkType = if (wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(desiredNetworkType)
            .build()

        val workRequest = OneTimeWorkRequestBuilder<ModelDownloadWorker>()
            .setConstraints(constraints)
            .setBackoffCriteria(
                BackoffPolicy.LINEAR,
                ModelDownloadWorker.RETRY_BACKOFF_SECONDS,
                TimeUnit.SECONDS
            )
            .setInputData(workDataOf(ModelDownloadWorker.KEY_MODEL_ID to modelId))
            .addTag("model_download_$modelId")
            .build()

        val override = workEnqueuerOverride
        if (override != null) {
            override(context, modelId, workRequest)
            return
        }

        val wm = WorkManager.getInstance(context)
        val uniqueWorkName = "model_download_$modelId"
        val policy = try {
            val infos = wm.getWorkInfosForUniqueWork(uniqueWorkName).get()
            val snapshots = infos.map { info ->
                ExistingWorkSnapshot(
                    state = info.state,
                    requiredNetworkType = info.constraints.requiredNetworkType
                )
            }
            resolveWorkPolicy(snapshots, desiredNetworkType)
        } catch (_: Exception) {
            // Fail safe: never interrupt an unknown potentially running worker.
            ExistingWorkPolicy.KEEP
        }

        wm.enqueueUniqueWork(uniqueWorkName, policy, workRequest)
    }

    fun cancelDownload(context: Context, modelId: String) {
        try {
            WorkManager.getInstance(context).cancelUniqueWork("model_download_$modelId")
        } catch (_: Exception) {}
    }

    fun deleteModel(context: Context, modelId: String): Boolean {
        cancelDownload(context, modelId)
        return try {
            val dir = getModelDirectory(context, modelId)
            if (dir.exists()) {
                dir.deleteRecursively()
            } else {
                true
            }
        } catch (_: Exception) {
            false
        }
    }

    internal fun mapWorkInfoToModelState(
        context: Context,
        modelId: String,
        latest: WorkInfo?,
        wifiOnly: Boolean
    ): ModelState {
        if (isModelDownloaded(context, modelId)) {
            val catalog = loadCatalog(context)
            val size = catalog.firstOrNull { it.id == modelId }?.sizeBytes ?: 0L
            return ModelState(
                status = DownloadStatus.INSTALLED,
                progress = 1.0f,
                downloadedBytes = size,
                totalBytes = size
            )
        }

        if (latest == null) {
            return ModelState(status = DownloadStatus.NOT_DOWNLOADED)
        }

        return when (latest.state) {
            WorkInfo.State.RUNNING -> {
                val phase = latest.progress.getString(ModelDownloadWorker.KEY_PHASE)
                val progress = latest.progress.getFloat(ModelDownloadWorker.KEY_PROGRESS, 0f)
                val downloaded = latest.progress.getLong(ModelDownloadWorker.KEY_DOWNLOADED_BYTES, 0L)
                val total = latest.progress.getLong(ModelDownloadWorker.KEY_TOTAL_BYTES, 0L)
                val status = if (phase == ModelDownloadWorker.PHASE_INSTALLING) {
                    DownloadStatus.INSTALLING
                } else {
                    DownloadStatus.DOWNLOADING
                }
                ModelState(
                    status = status,
                    progress = progress,
                    downloadedBytes = downloaded,
                    totalBytes = total
                )
            }
            WorkInfo.State.ENQUEUED, WorkInfo.State.BLOCKED -> {
                val requiresUnmetered = latest.constraints.requiredNetworkType == NetworkType.UNMETERED
                when {
                    requiresUnmetered && isMeteredOrNonWifi(context) ->
                        ModelState(status = DownloadStatus.WAITING_FOR_WIFI, progress = 0f)
                    latest.runAttemptCount > 0 ->
                        ModelState(status = DownloadStatus.RETRYING, progress = 0f)
                    else ->
                        ModelState(status = DownloadStatus.ENQUEUED, progress = 0f)
                }
            }
            WorkInfo.State.SUCCEEDED -> {
                if (isModelDownloaded(context, modelId)) {
                    ModelState(status = DownloadStatus.INSTALLED, progress = 1f)
                } else {
                    ModelState(status = DownloadStatus.NOT_DOWNLOADED)
                }
            }
            WorkInfo.State.FAILED -> {
                val error = latest.outputData.getString(ModelDownloadWorker.KEY_ERROR)
                ModelState(status = DownloadStatus.FAILED, errorMessage = error)
            }
            WorkInfo.State.CANCELLED -> {
                ModelState(status = DownloadStatus.NOT_DOWNLOADED)
            }
        }
    }

    /**
     * Synchronous snapshot used on Activity ON_RESUME to refresh UI immediately after returning
     * from background (e.g., when OEM battery managers paused or resumed WorkManager).
     */
    fun getSnapshotState(context: Context, modelId: String, wifiOnly: Boolean): ModelState {
        if (isModelDownloaded(context, modelId)) {
            val catalog = loadCatalog(context)
            val size = catalog.firstOrNull { it.id == modelId }?.sizeBytes ?: 0L
            return ModelState(
                status = DownloadStatus.INSTALLED,
                progress = 1.0f,
                downloadedBytes = size,
                totalBytes = size
            )
        }
        val wm = try {
            WorkManager.getInstance(context)
        } catch (_: Exception) {
            null
        } ?: return ModelState(status = DownloadStatus.NOT_DOWNLOADED)

        val latest = try {
            val infos = wm.getWorkInfosForUniqueWork("model_download_$modelId").get()
            infos.firstOrNull { it.state == WorkInfo.State.RUNNING }
                ?: infos.firstOrNull { it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.BLOCKED }
                ?: infos.firstOrNull()
        } catch (_: Exception) {
            null
        }
        return mapWorkInfoToModelState(context, modelId, latest, wifiOnly)
    }

    /**
     * Returns reactive Flow with status and progress from WorkInfo and disk marker.
     */
    fun getModelStateFlow(
        context: Context,
        modelId: String,
        settingsRepository: SettingsRepository? = null
    ): Flow<ModelState> {
        val wm = try {
            WorkManager.getInstance(context)
        } catch (_: Exception) {
            null
        }

        if (wm == null) {
            return flowOf(
                if (isModelDownloaded(context, modelId)) {
                    val catalog = loadCatalog(context)
                    val size = catalog.firstOrNull { it.id == modelId }?.sizeBytes ?: 0L
                    ModelState(
                        status = DownloadStatus.INSTALLED,
                        progress = 1.0f,
                        downloadedBytes = size,
                        totalBytes = size
                    )
                } else {
                    ModelState(status = DownloadStatus.NOT_DOWNLOADED)
                }
            )
        }

        val repo = settingsRepository
            ?: (context.applicationContext as? RobinApplication)?.container?.settingsRepository
        val wifiOnlyFlow = repo?.userSettingsFlow
            ?.map { it.downloadWifiOnly }
            ?.distinctUntilChanged()
            ?: flowOf(false)

        return combine(
            wm.getWorkInfosForUniqueWorkFlow("model_download_$modelId"),
            wifiOnlyFlow
        ) { workInfos, wifiOnly ->
            val latest = workInfos.firstOrNull { it.state == WorkInfo.State.RUNNING }
                ?: workInfos.firstOrNull { it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.BLOCKED }
                ?: workInfos.firstOrNull()
            mapWorkInfoToModelState(context, modelId, latest, wifiOnly)
        }
    }

    fun isActiveDownloadOrInstall(state: ModelState?): Boolean {
        val status = state?.status ?: return false
        return status == DownloadStatus.DOWNLOADING ||
            status == DownloadStatus.INSTALLING ||
            status == DownloadStatus.RETRYING
    }

    fun backgroundDownloadNotice(uiLanguage: String): String {
        return if (uiLanguage.equals("en", ignoreCase = true)) {
            "Keep Robin open until it finishes; some phones pause downloads in the background"
        } else {
            "Mantén Robin abierta hasta que termine; algunos teléfonos pausan la descarga en segundo plano"
        }
    }

    fun formatDownloadProgressLabel(state: ModelState?, uiLanguage: String): String {
        val isEn = uiLanguage.equals("en", ignoreCase = true)
        return when (state?.status) {
            DownloadStatus.INSTALLING -> if (isEn) "Installing..." else "Instalando..."
            DownloadStatus.RETRYING -> if (isEn) "Retrying..." else "Reintentando..."
            DownloadStatus.DOWNLOADING -> {
                val pct = (state.progress * 100f).toInt().coerceIn(0, 100)
                if (pct > 0 || state.totalBytes > 0L) {
                    if (isEn) "Downloading... $pct%" else "Descargando... $pct %"
                } else {
                    if (isEn) "Downloading..." else "Descargando..."
                }
            }
            DownloadStatus.WAITING_FOR_WIFI -> if (isEn) "Waiting for Wi-Fi" else "Esperando Wi-Fi"
            DownloadStatus.ENQUEUED -> if (isEn) "Queued" else "En cola"
            DownloadStatus.FAILED -> if (isEn) "Failed" else "Falló"
            DownloadStatus.INSTALLED -> if (isEn) "Installed" else "Instalado"
            else -> if (isEn) "Not downloaded" else "No descargado"
        }
    }

    /**
     * Calculates total storage used by all downloaded models in bytes.
     */
    fun getTotalModelsStorageBytes(context: Context): Long {
        val rootDir = File(context.filesDir, "speech_models")
        if (!rootDir.exists() || !rootDir.isDirectory) return 0L

        fun calculateDirSize(dir: File): Long {
            var size = 0L
            dir.listFiles()?.forEach { file ->
                size += if (file.isDirectory) calculateDirSize(file) else file.length()
            }
            return size
        }

        return calculateDirSize(rootDir)
    }
}
