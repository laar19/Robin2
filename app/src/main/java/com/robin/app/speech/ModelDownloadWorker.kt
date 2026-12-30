package com.robin.app.speech

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.StatFs
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.robin.app.R
import com.robin.app.RobinApplication
import com.robin.app.speech.engines.WhisperLocalEngine
import com.robin.app.tts.PiperEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream
import kotlin.coroutines.coroutineContext

class ModelDownloadWorker(
    private val context: Context,
    params: WorkerParameters
) : CoroutineWorker(context, params) {

    companion object {
        private const val TAG = "ModelDownloadWorker"
        const val CHANNEL_ID = "model_download_channel"
        private const val NOTIFICATION_ID_BASE = 5000

        const val KEY_MODEL_ID = "model_id"
        const val KEY_PROGRESS = "progress"
        const val KEY_DOWNLOADED_BYTES = "downloaded_bytes"
        const val KEY_TOTAL_BYTES = "total_bytes"
        const val KEY_ERROR = "error"
        const val KEY_PHASE = "phase"

        const val PHASE_DOWNLOADING = "downloading"
        const val PHASE_INSTALLING = "installing"

        private const val EXTRACT_TMP_PREFIX = "extract_tmp_"
        private const val BACKUP_TMP_PREFIX = "old_backup_"
        private const val MARKER_FILENAME = "installed.json"
        private const val MARKER_TMP_FILENAME = "installed.json.tmp"
        private const val SWAP_SUFFIX = ".robin_swap"
        private const val RETRY_STATE_SUFFIX = ".retry.json"

        const val MAX_NO_PROGRESS_RETRIES = 5
        const val RETRY_BACKOFF_SECONDS = 10L

        private val modelLocks = ConcurrentHashMap<String, Mutex>()

        @Volatile
        internal var catalogOverride: List<SpeechModel>? = null

        @Volatile
        internal var httpClientOverride: OkHttpClient? = null

        @Volatile
        internal var storageCheckOverride: ((File, Long) -> Boolean)? = null

        @Volatile
        internal var lastRetryReason: String? = null

        private class NetworkIoFailure(cause: java.io.IOException) :
            java.io.IOException(cause.message ?: cause::class.java.simpleName, cause)

        private class DiskIoFailure(cause: java.io.IOException) :
            java.io.IOException(cause.message ?: cause::class.java.simpleName, cause)

        internal sealed interface ArchiveInstallResult {
            data object AlreadyInstalled : ArchiveInstallResult
            data object Installed : ArchiveInstallResult
            data object ShaMismatch : ArchiveInstallResult
        }

        internal data class RetryState(
            val lastBytes: Long = 0L,
            val noProgressAttempts: Int = 0
        )

        internal fun retryStateFile(destDir: File, modelId: String): File {
            return File(destDir, "$modelId$RETRY_STATE_SUFFIX")
        }

        internal fun readRetryState(destDir: File, modelId: String): RetryState {
            val file = retryStateFile(destDir, modelId)
            if (!file.exists()) return RetryState()
            return try {
                val json = JSONObject(file.readText(Charsets.UTF_8))
                RetryState(
                    lastBytes = json.optLong("lastBytes", 0L).coerceAtLeast(0L),
                    noProgressAttempts = json.optInt("noProgressAttempts", 0).coerceAtLeast(0)
                )
            } catch (_: Exception) {
                RetryState()
            }
        }

        internal fun writeRetryState(destDir: File, modelId: String, state: RetryState) {
            try {
                if (!destDir.exists()) destDir.mkdirs()
                val json = JSONObject().apply {
                    put("lastBytes", state.lastBytes.coerceAtLeast(0L))
                    put("noProgressAttempts", state.noProgressAttempts.coerceAtLeast(0))
                }
                retryStateFile(destDir, modelId).writeText(json.toString(), Charsets.UTF_8)
            } catch (e: Exception) {
                Log.w(TAG, "No se pudo guardar estado de reintento para $modelId: ${e.message}")
            }
        }

        internal fun clearRetryState(destDir: File, modelId: String) {
            try {
                val file = retryStateFile(destDir, modelId)
                if (file.exists()) {
                    file.delete()
                }
            } catch (_: Exception) {
            }
        }

        /**
         * Updates the persisted retry state for [modelId] and returns true if WorkManager should
         * return Result.retry(), or false if MAX_NO_PROGRESS_RETRIES consecutive retries without
         * forward progress have already been exhausted.
         */
        internal fun recordRetryAndShouldRetry(
            destDir: File,
            modelId: String,
            currentPartBytes: Long
        ): Boolean {
            val previous = readRetryState(destDir, modelId)
            return if (currentPartBytes > previous.lastBytes) {
                writeRetryState(
                    destDir,
                    modelId,
                    RetryState(lastBytes = currentPartBytes, noProgressAttempts = 0)
                )
                true
            } else {
                val nextAttempts = previous.noProgressAttempts + 1
                if (nextAttempts <= MAX_NO_PROGRESS_RETRIES) {
                    writeRetryState(
                        destDir,
                        modelId,
                        RetryState(lastBytes = maxOf(previous.lastBytes, currentPartBytes), noProgressAttempts = nextAttempts)
                    )
                    true
                } else {
                    clearRetryState(destDir, modelId)
                    false
                }
            }
        }

        internal fun isDiskIoException(error: Throwable): Boolean {
            var current: Throwable? = error
            var depth = 0
            while (current != null && depth < 8) {
                if (current is DiskIoFailure) return true
                val msg = current.message?.lowercase().orEmpty()
                if (msg.contains("no space left") ||
                    msg.contains("enospc") ||
                    msg.contains("disk full") ||
                    msg.contains("read-only file system") ||
                    msg.contains("erofs") ||
                    msg.contains("permission denied") ||
                    msg.contains("eacces") ||
                    msg.contains("quota exceeded") ||
                    msg.contains("file too large")
                ) {
                    return true
                }
                current = current.cause
                depth++
            }
            return false
        }

        internal fun isNetworkIoException(error: Throwable): Boolean {
            if (isDiskIoException(error)) return false
            var current: Throwable? = error
            var depth = 0
            while (current != null && depth < 8) {
                if (current is NetworkIoFailure ||
                    current is java.net.UnknownHostException ||
                    current is java.net.SocketTimeoutException ||
                    current is java.net.ConnectException ||
                    current is java.net.SocketException ||
                    current is java.io.EOFException ||
                    current is java.io.InterruptedIOException ||
                    current is javax.net.ssl.SSLException ||
                    current is java.net.ProtocolException
                ) {
                    return true
                }
                current = current.cause
                depth++
            }
            return false
        }

        internal fun isRetryableHttpCode(code: Int): Boolean {
            return code == 408 || code == 429 || code in 500..599
        }

        internal fun lockForModel(modelId: String): Mutex {
            return modelLocks.computeIfAbsent(modelId) { Mutex() }
        }

        internal fun copyStreamWithCancellation(
            input: InputStream,
            output: OutputStream,
            bufferSize: Int = 32768,
            isCancelled: () -> Boolean = { false },
            onBytesCopied: ((Long) -> Unit)? = null
        ): Long {
            val buffer = ByteArray(bufferSize)
            var totalCopied = 0L
            while (true) {
                if (isCancelled()) {
                    throw CancellationException("Model download/install operation cancelled")
                }
                val bytesRead = input.read(buffer)
                if (bytesRead == -1) break
                if (isCancelled()) {
                    throw CancellationException("Model download/install operation cancelled")
                }
                output.write(buffer, 0, bytesRead)
                totalCopied += bytesRead
                onBytesCopied?.invoke(totalCopied)
            }
            return totalCopied
        }

        fun calculateSha256(
            file: File,
            isCancelled: () -> Boolean = { false }
        ): String {
            val digest = MessageDigest.getInstance("SHA-256")
            FileInputStream(file).use { fis ->
                val buffer = ByteArray(65536)
                while (true) {
                    if (isCancelled()) {
                        throw CancellationException("SHA-256 verification cancelled")
                    }
                    val n = fis.read(buffer)
                    if (n == -1) break
                    digest.update(buffer, 0, n)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }

        fun unzipSafely(
            zipFile: File,
            destinationDir: File,
            isCancelled: () -> Boolean = { false }
        ): String? {
            val canonicalDestDirPath = destinationDir.canonicalPath
            var rootDirName: String? = null
            ZipInputStream(FileInputStream(zipFile)).use { zis ->
                var entry = zis.nextEntry
                while (entry != null) {
                    if (isCancelled()) {
                        throw CancellationException("ZIP extraction cancelled")
                    }
                    val entryName = entry.name
                    val entryFile = File(destinationDir, entryName)
                    val canonicalEntryPath = entryFile.canonicalPath

                    // Zip slip vulnerability protection
                    if (!canonicalEntryPath.startsWith(canonicalDestDirPath + File.separator) &&
                        canonicalEntryPath != canonicalDestDirPath
                    ) {
                        throw SecurityException("Entrada ZIP maliciosa detectada (zip-slip): $entryName")
                    }

                    if (entryName.contains("..")) {
                        throw SecurityException("Ruta relativa prohibida en entrada ZIP: $entryName")
                    }

                    if (rootDirName == null && entry.isDirectory) {
                        rootDirName = entryName.trimEnd('/')
                    }

                    if (entry.isDirectory) {
                        entryFile.mkdirs()
                    } else {
                        entryFile.parentFile?.mkdirs()
                        FileOutputStream(entryFile).use { fos ->
                            copyStreamWithCancellation(zis, fos, isCancelled = isCancelled)
                        }
                    }
                    zis.closeEntry()
                    entry = zis.nextEntry
                }
            }
            return rootDirName
        }

        internal fun untarBz2Safely(
            tarBz2File: File,
            destinationDir: File,
            isCancelled: () -> Boolean = { false }
        ): String? {
            val canonicalDestDirPath = destinationDir.canonicalPath
            var rootDirName: String? = null
            FileInputStream(tarBz2File).use { fis ->
                BZip2CompressorInputStream(BufferedInputStream(fis)).use { bzIn ->
                    TarArchiveInputStream(bzIn).use { tarIn ->
                        var entry = tarIn.nextTarEntry
                        while (entry != null) {
                            if (isCancelled()) {
                                throw CancellationException("tar.bz2 extraction cancelled")
                            }
                            val entryName = entry.name
                            val entryFile = File(destinationDir, entryName)
                            val canonicalEntryPath = entryFile.canonicalPath

                            // Zip slip vulnerability protection
                            if (!canonicalEntryPath.startsWith(canonicalDestDirPath + File.separator) &&
                                canonicalEntryPath != canonicalDestDirPath
                            ) {
                                throw SecurityException("Entrada tar.bz2 maliciosa detectada (zip-slip): $entryName")
                            }

                            if (entryName.contains("..")) {
                                throw SecurityException("Ruta relativa prohibida en entrada tar.bz2: $entryName")
                            }

                            if (rootDirName == null && entry.isDirectory) {
                                rootDirName = entryName.trimEnd('/')
                            } else if (rootDirName == null && entryName.contains("/")) {
                                rootDirName = entryName.substringBefore("/")
                            }

                            if (entry.isDirectory) {
                                entryFile.mkdirs()
                            } else {
                                entryFile.parentFile?.mkdirs()
                                FileOutputStream(entryFile).use { fos ->
                                    copyStreamWithCancellation(tarIn, fos, isCancelled = isCancelled)
                                }
                            }
                            entry = tarIn.nextTarEntry
                        }
                    }
                }
            }
            return rootDirName
        }

        internal fun validateExtractedModel(modelId: String, modelDir: File) {
            when (modelId) {
                ModelDownloadManager.WHISPER_TINY -> {
                    WhisperLocalEngine.validateModelFiles(modelDir)
                }
                ModelDownloadManager.PIPER_ES, ModelDownloadManager.PIPER_EN -> {
                    PiperEngine.validateModelFiles(modelDir)
                }
                ModelDownloadManager.VOSK, ModelDownloadManager.VOSK_EN -> {
                    val amDir = File(modelDir, "am")
                    val confDir = File(modelDir, "conf")
                    val hasValidAm = amDir.exists() && amDir.isDirectory && hasNonEmptyFile(amDir)
                    val hasValidConf = confDir.exists() && confDir.isDirectory && hasNonEmptyFile(confDir)
                    if (!hasValidAm && !hasValidConf) {
                        throw IllegalStateException(
                            "Modelo Vosk incompleto en ${modelDir.absolutePath}: faltan archivos válidos en am/ o conf/"
                        )
                    }
                }
                else -> {
                    if (!modelDir.exists() || !hasNonEmptyFile(modelDir)) {
                        throw IllegalStateException(
                            "Carpeta de modelo vacía tras la descompresión: ${modelDir.absolutePath}"
                        )
                    }
                }
            }
        }

        private fun hasNonEmptyFile(dir: File): Boolean {
            val entries = dir.listFiles() ?: return false
            for (entry in entries) {
                if (entry.isFile && entry.length() > 0L) return true
                if (entry.isDirectory && hasNonEmptyFile(entry)) return true
            }
            return false
        }

        internal fun cleanupStaleTempArtifacts(destDir: File) {
            val children = destDir.listFiles() ?: return
            for (child in children) {
                val name = child.name
                if (name.startsWith(EXTRACT_TMP_PREFIX) ||
                    name.startsWith(BACKUP_TMP_PREFIX) ||
                    name == MARKER_TMP_FILENAME ||
                    name.endsWith(SWAP_SUFFIX)
                ) {
                    try {
                        child.deleteRecursively()
                    } catch (_: Exception) {
                    }
                }
            }
        }

        internal fun writeMarkerAtomically(destDir: File, markerJson: JSONObject) {
            val tmpFile = File(destDir, MARKER_TMP_FILENAME)
            val targetFile = File(destDir, MARKER_FILENAME)
            try {
                FileOutputStream(tmpFile).use { fos ->
                    fos.write(markerJson.toString(2).toByteArray(Charsets.UTF_8))
                    fos.flush()
                    try {
                        fos.fd.sync()
                    } catch (_: Exception) {
                    }
                }
                if (!tmpFile.renameTo(targetFile)) {
                    if (targetFile.exists()) {
                        targetFile.delete()
                    }
                    if (!tmpFile.renameTo(targetFile)) {
                        tmpFile.copyTo(targetFile, overwrite = true)
                        tmpFile.delete()
                    }
                }
            } catch (e: Exception) {
                tmpFile.delete()
                throw e
            }
        }

        private fun moveDirectoryReplacing(sourceDir: File, targetDir: File) {
            var backupDir: File? = null
            try {
                if (targetDir.exists()) {
                    val candidateBackup = File(targetDir.parentFile, "$BACKUP_TMP_PREFIX${System.nanoTime()}")
                    if (targetDir.renameTo(candidateBackup)) {
                        backupDir = candidateBackup
                    } else {
                        targetDir.deleteRecursively()
                    }
                }
                if (!sourceDir.renameTo(targetDir)) {
                    sourceDir.copyRecursively(targetDir, overwrite = true)
                    sourceDir.deleteRecursively()
                }
                backupDir?.deleteRecursively()
            } catch (e: Exception) {
                // Restore previous valid directory if commit failed mid-way
                if (!targetDir.exists() && backupDir != null && backupDir.exists()) {
                    backupDir.renameTo(targetDir)
                }
                throw e
            }
        }

        private fun moveFileReplacing(sourceFile: File, targetFile: File) {
            val swapFile = File(targetFile.parentFile, "${targetFile.name}$SWAP_SUFFIX")
            try {
                if (targetFile.exists()) {
                    if (sourceFile.renameTo(swapFile)) {
                        targetFile.delete()
                        if (!swapFile.renameTo(targetFile)) {
                            swapFile.copyTo(targetFile, overwrite = true)
                            swapFile.delete()
                        }
                        return
                    }
                } else if (sourceFile.renameTo(targetFile)) {
                    return
                }
                sourceFile.copyTo(swapFile, overwrite = true)
                if (targetFile.exists()) {
                    targetFile.delete()
                }
                if (!swapFile.renameTo(targetFile)) {
                    swapFile.copyTo(targetFile, overwrite = true)
                    swapFile.delete()
                }
                sourceFile.delete()
            } catch (e: Exception) {
                swapFile.delete()
                throw e
            }
        }

        internal fun commitStagedDirectory(stagedRoot: File, destDir: File, extractedDirName: String?) {
            val candidateSubdir = if (!extractedDirName.isNullOrBlank()) {
                File(stagedRoot, extractedDirName)
            } else {
                null
            }

            if (candidateSubdir != null && candidateSubdir.exists() && candidateSubdir.isDirectory) {
                val targetSubdir = File(destDir, extractedDirName!!)
                moveDirectoryReplacing(candidateSubdir, targetSubdir)
            } else {
                val children = stagedRoot.listFiles().orEmpty()
                for (child in children) {
                    val target = File(destDir, child.name)
                    if (child.isDirectory) {
                        moveDirectoryReplacing(child, target)
                    } else {
                        moveFileReplacing(child, target)
                    }
                }
            }
        }

        /**
         * Single shared installation implementation (caller MUST already hold [lockForModel]).
         * Verifies SHA-256, extracts into a temp directory inside destDir, validates required files,
         * commits them atomically into destDir, writes installed.json atomically, clears retry state,
         * and only then deletes the .part archive.
         */
        internal suspend fun installFromArchiveUnlocked(
            model: SpeechModel,
            partFile: File,
            destDir: File,
            isAlreadyInstalled: () -> Boolean,
            isCancelled: () -> Boolean = { false },
            onShaMismatch: (() -> Unit)? = null,
            onPhaseInstalling: (suspend () -> Unit)? = null
        ): ArchiveInstallResult {
            if (isAlreadyInstalled()) {
                Log.i(TAG, "Modelo ${model.id} ya instalado al obtener cerrojo. Omitiendo instalación.")
                clearRetryState(destDir, model.id)
                return ArchiveInstallResult.AlreadyInstalled
            }

            if (!destDir.exists()) {
                destDir.mkdirs()
            }
            cleanupStaleTempArtifacts(destDir)
            onPhaseInstalling?.invoke()

            val computedSha256 = try {
                calculateSha256(partFile, isCancelled = isCancelled)
            } catch (e: java.io.IOException) {
                throw DiskIoFailure(e)
            }
            if (!computedSha256.equals(model.sha256, ignoreCase = true)) {
                Log.e(TAG, "SHA-256 mismatch! Esperado: ${model.sha256}, Calculado: $computedSha256")
                partFile.delete()
                clearRetryState(destDir, model.id)
                onShaMismatch?.invoke()
                return ArchiveInstallResult.ShaMismatch
            }

            val stagedDir = File(destDir, "$EXTRACT_TMP_PREFIX${System.nanoTime()}")
            if (!stagedDir.mkdirs() && !stagedDir.isDirectory) {
                throw IllegalStateException("No se pudo crear carpeta temporal: ${stagedDir.absolutePath}")
            }

            try {
                val extractedDir: String? = try {
                    when {
                        model.type.equals("zip", ignoreCase = true) -> {
                            unzipSafely(partFile, stagedDir, isCancelled = isCancelled)
                        }
                        model.type.equals("tar.bz2", ignoreCase = true) ||
                            model.url.endsWith(".tar.bz2", ignoreCase = true) -> {
                            untarBz2Safely(partFile, stagedDir, isCancelled = isCancelled)
                        }
                        else -> {
                            val stagedSingle = File(stagedDir, "${model.id}.model")
                            FileInputStream(partFile).use { input ->
                                FileOutputStream(stagedSingle).use { output ->
                                    copyStreamWithCancellation(input, output, isCancelled = isCancelled)
                                }
                            }
                            null
                        }
                    }
                } catch (e: java.io.IOException) {
                    throw DiskIoFailure(e)
                }

                if (isCancelled()) {
                    throw CancellationException("Installation cancelled after extraction")
                }

                val validationRoot = if (!extractedDir.isNullOrBlank()) {
                    val sub = File(stagedDir, extractedDir)
                    if (sub.exists() && sub.isDirectory) sub else stagedDir
                } else {
                    stagedDir.listFiles()?.singleOrNull { it.isDirectory } ?: stagedDir
                }

                validateExtractedModel(model.id, validationRoot)

                if (isCancelled()) {
                    throw CancellationException("Installation cancelled before commit")
                }

                try {
                    commitStagedDirectory(stagedDir, destDir, extractedDir)

                    val markerJson = JSONObject().apply {
                        put("id", model.id)
                        put("name", model.name)
                        put("category", model.category)
                        put("sha256", computedSha256)
                        put("sizeBytes", model.sizeBytes)
                        put("installedAt", System.currentTimeMillis())
                        put("type", model.type)
                        if (!extractedDir.isNullOrBlank()) {
                            put("extractedDir", extractedDir)
                        }
                    }
                    writeMarkerAtomically(destDir, markerJson)
                } catch (e: java.io.IOException) {
                    throw DiskIoFailure(e)
                }

                // Clear retry marker and delete .part only after installed.json is atomically committed.
                clearRetryState(destDir, model.id)
                partFile.delete()
                Log.i(TAG, "Modelo ${model.id} instalado satisfactoriamente con marcador installed.json")
                return ArchiveInstallResult.Installed
            } finally {
                try {
                    if (stagedDir.exists()) {
                        stagedDir.deleteRecursively()
                    }
                } catch (_: Exception) {
                }
            }
        }

        /**
         * Locked entry point delegating to [installFromArchiveUnlocked] for tests that directly
         * verify mutex serialization and extraction behaviour.
         */
        internal suspend fun installFromArchiveLocked(
            model: SpeechModel,
            partFile: File,
            destDir: File,
            isAlreadyInstalled: () -> Boolean,
            isCancelled: () -> Boolean = { false },
            onShaMismatch: (() -> Unit)? = null,
            onPhaseInstalling: (suspend () -> Unit)? = null
        ): Boolean {
            return lockForModel(model.id).withLock {
                when (
                    installFromArchiveUnlocked(
                        model = model,
                        partFile = partFile,
                        destDir = destDir,
                        isAlreadyInstalled = isAlreadyInstalled,
                        isCancelled = isCancelled,
                        onShaMismatch = onShaMismatch,
                        onPhaseInstalling = onPhaseInstalling
                    )
                ) {
                    ArchiveInstallResult.AlreadyInstalled,
                    ArchiveInstallResult.Installed -> true
                    ArchiveInstallResult.ShaMismatch -> false
                }
            }
        }
    }

    private val defaultHttpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    private fun activeHttpClient(): OkHttpClient = httpClientOverride ?: defaultHttpClient

    private suspend fun isEnglishUi(): Boolean {
        return try {
            val repo = (context.applicationContext as? RobinApplication)?.container?.settingsRepository
            repo?.userSettingsFlow?.first()?.uiLanguage.equals("en", ignoreCase = true)
        } catch (_: Exception) {
            false
        }
    }

    private fun handleRetryableFailure(
        destDir: File,
        modelId: String,
        partFile: File,
        reason: String,
        isEn: Boolean
    ): Result {
        val currentBytes = if (partFile.exists()) partFile.length() else 0L
        lastRetryReason = "$reason (partBytes=$currentBytes)"
        return if (recordRetryAndShouldRetry(destDir, modelId, currentBytes)) {
            Log.w(TAG, "Error temporal descargando $modelId ($reason). Reintentando con .part ($currentBytes bytes).")
            Result.retry()
        } else {
            val errorMsg = if (isEn) {
                "Network error after $MAX_NO_PROGRESS_RETRIES retries without progress: $reason"
            } else {
                "Error de red tras $MAX_NO_PROGRESS_RETRIES reintentos sin avance: $reason"
            }
            Log.e(TAG, errorMsg)
            Result.failure(workDataOf(KEY_ERROR to errorMsg))
        }
    }

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val modelId = inputData.getString(KEY_MODEL_ID)
            ?: return@withContext Result.failure(workDataOf(KEY_ERROR to "Model ID not provided"))

        val isEn = isEnglishUi()
        val catalog = catalogOverride ?: ModelDownloadManager.loadCatalog(context)
        val model = catalog.firstOrNull { it.id == modelId }
            ?: return@withContext Result.failure(
                workDataOf(
                    KEY_ERROR to if (isEn) "Model '$modelId' not found in catalog"
                    else "Modelo '$modelId' no encontrado en el catálogo"
                )
            )

        if (!model.available || model.url.isBlank()) {
            return@withContext Result.failure(
                workDataOf(
                    KEY_ERROR to if (isEn) "Model '${model.name}' is not available for download yet"
                    else "El modelo '${model.name}' no está disponible para descarga todavía"
                )
            )
        }

        val isCancelled: () -> Boolean = { isStopped || !coroutineContext.isActive }
        val notifId = NOTIFICATION_ID_BASE + Math.abs(model.id.hashCode() % 1000)
        val destDir = ModelDownloadManager.getModelDirectory(context, model.id)
        val partFile = File(destDir, "${model.id}.download.part")

        try {
            // Re-check before doing any heavy work or claiming the network.
            if (ModelDownloadManager.isModelDownloaded(context, modelId)) {
                Log.i(TAG, "Modelo $modelId ya está instalado.")
                return@withContext Result.success()
            }

            // Lock per model in-process so two workers can never write the same files simultaneously.
            lockForModel(modelId).withLock {
                if (ModelDownloadManager.isModelDownloaded(context, modelId)) {
                    Log.i(TAG, "Modelo $modelId ya está instalado tras obtener cerrojo.")
                    clearRetryState(destDir, modelId)
                    return@withLock Result.success()
                }

                // 1. Storage check: StatFs >= 2x model size
                if (!destDir.exists()) {
                    destDir.mkdirs()
                }
                cleanupStaleTempArtifacts(destDir)

                val requiredBytes = model.sizeBytes * 2
                val customStorageCheck = storageCheckOverride
                val hasEnoughSpace = if (customStorageCheck != null) {
                    customStorageCheck(context.filesDir, requiredBytes)
                } else {
                    val statFs = StatFs(context.filesDir.absolutePath)
                    statFs.availableBlocksLong * statFs.blockSizeLong >= requiredBytes
                }
                if (!hasEnoughSpace) {
                    clearRetryState(destDir, modelId)
                    val reqMb = requiredBytes / (1024 * 1024)
                    val errorMsg = if (customStorageCheck != null) {
                        if (isEn) {
                            "Insufficient disk space: at least ${reqMb}MB required (2x model size)."
                        } else {
                            "Espacio insuficiente en disco: se requieren al menos ${reqMb}MB (2x tamaño del modelo)."
                        }
                    } else {
                        val statFs = StatFs(context.filesDir.absolutePath)
                        val availMb = (statFs.availableBlocksLong * statFs.blockSizeLong) / (1024 * 1024)
                        if (isEn) {
                            "Insufficient disk space: ${availMb}MB available, at least ${reqMb}MB required (2x model size)."
                        } else {
                            "Espacio insuficiente en disco: ${availMb}MB disponibles, se requieren al menos ${reqMb}MB (2x tamaño del modelo)."
                        }
                    }
                    Log.e(TAG, errorMsg)
                    return@withLock Result.failure(workDataOf(KEY_ERROR to errorMsg))
                }

                // 2. Foreground Worker Notification setup
                createNotificationChannel(isEn)
                try {
                    setForeground(createForegroundInfo(notifId, model.name, 0, isInstalling = false, isEn = isEn))
                } catch (e: Exception) {
                    Log.w(TAG, "No se pudo establecer ForegroundInfo: ${e.message}")
                }

                // 3. Check existing .part and download with Range resume support
                var needDownload = true
                var forceFullDownload = false

                val initialPartBytes = if (partFile.exists()) partFile.length() else 0L
                if (initialPartBytes == model.sizeBytes && model.sizeBytes > 0L) {
                    val existingSha = try {
                        calculateSha256(partFile, isCancelled = isCancelled)
                    } catch (e: java.io.IOException) {
                        throw DiskIoFailure(e)
                    }
                    if (existingSha.equals(model.sha256, ignoreCase = true)) {
                        Log.i(TAG, "Archivo .part existente ya completado con SHA-256 válido. Omitiendo descarga de red.")
                        needDownload = false
                    } else {
                        Log.w(TAG, "Archivo .part de tamaño completo pero SHA-256 corrupto. Reiniciando descarga.")
                        partFile.delete()
                        clearRetryState(destDir, modelId)
                        forceFullDownload = true
                    }
                } else if (initialPartBytes > model.sizeBytes && model.sizeBytes > 0L) {
                    Log.w(TAG, "Archivo .part mayor al tamaño esperado ($initialPartBytes > ${model.sizeBytes}). Reiniciando.")
                    partFile.delete()
                    clearRetryState(destDir, modelId)
                    forceFullDownload = true
                }

                if (needDownload) {
                    for (rangeAttempt in 0..1) {
                        val existingBytes = if (!forceFullDownload && partFile.exists()) partFile.length() else 0L
                        val isResuming = existingBytes > 0L && (model.sizeBytes <= 0L || existingBytes < model.sizeBytes)

                        val requestBuilder = Request.Builder().url(model.url)
                        if (isResuming) {
                            requestBuilder.header("Range", "bytes=$existingBytes-")
                            Log.d(TAG, "Reanudando descarga de ${model.id} desde byte $existingBytes")
                        }

                        setProgress(
                            workDataOf(
                                KEY_PHASE to PHASE_DOWNLOADING,
                                KEY_PROGRESS to if (isResuming && model.sizeBytes > 0) {
                                    (existingBytes.toFloat() / model.sizeBytes.toFloat()).coerceIn(0f, 1f)
                                } else 0f,
                                KEY_DOWNLOADED_BYTES to if (isResuming) existingBytes else 0L,
                                KEY_TOTAL_BYTES to model.sizeBytes
                            )
                        )

                        val response = try {
                            activeHttpClient().newCall(requestBuilder.build()).execute()
                        } catch (e: java.io.IOException) {
                            if (isDiskIoException(e)) throw DiskIoFailure(e) else throw NetworkIoFailure(e)
                        }

                        var restartWithoutRange = false
                        response.use { resp ->
                            val responseCode = resp.code
                            when {
                                responseCode == 416 -> {
                                    if (partFile.exists() && partFile.length() == model.sizeBytes && model.sizeBytes > 0L) {
                                        val existingSha = try {
                                            calculateSha256(partFile, isCancelled = isCancelled)
                                        } catch (e: java.io.IOException) {
                                            throw DiskIoFailure(e)
                                        }
                                        if (existingSha.equals(model.sha256, ignoreCase = true)) {
                                            needDownload = false
                                            return@use
                                        }
                                    }
                                    Log.w(TAG, "Servidor respondió HTTP 416 para ${model.id}. Reiniciando .part desde byte 0.")
                                    partFile.delete()
                                    clearRetryState(destDir, modelId)
                                    forceFullDownload = true
                                    if (rangeAttempt == 0) {
                                        restartWithoutRange = true
                                    } else {
                                        return@withLock handleRetryableFailure(
                                            destDir = destDir,
                                            modelId = modelId,
                                            partFile = partFile,
                                            reason = "HTTP 416",
                                            isEn = isEn
                                        )
                                    }
                                }
                                isRetryableHttpCode(responseCode) -> {
                                    return@withLock handleRetryableFailure(
                                        destDir = destDir,
                                        modelId = modelId,
                                        partFile = partFile,
                                        reason = "HTTP $responseCode",
                                        isEn = isEn
                                    )
                                }
                                responseCode != 200 && responseCode != 206 -> {
                                    clearRetryState(destDir, modelId)
                                    val errMsg = if (isEn) {
                                        "HTTP error $responseCode downloading ${model.name}"
                                    } else {
                                        "Error HTTP $responseCode al descargar ${model.name}"
                                    }
                                    Log.e(TAG, errMsg)
                                    return@withLock Result.failure(workDataOf(KEY_ERROR to errMsg))
                                }
                                else -> {
                                    val responseBody = resp.body
                                        ?: return@withLock handleRetryableFailure(
                                            destDir = destDir,
                                            modelId = modelId,
                                            partFile = partFile,
                                            reason = if (isEn) "Empty response body" else "Cuerpo de respuesta vacío",
                                            isEn = isEn
                                        )

                                    val isPartial = responseCode == 206
                                    val append = isPartial && isResuming
                                    val initialBytes = if (append) existingBytes else 0L

                                    if (!append && isResuming) {
                                        Log.i(TAG, "Servidor ignoró Range (HTTP 200). Reiniciando .part desde byte 0.")
                                        clearRetryState(destDir, modelId)
                                    }

                                    val fileOut = try {
                                        FileOutputStream(partFile, append)
                                    } catch (e: java.io.IOException) {
                                        throw DiskIoFailure(e)
                                    }

                                    fileOut.use { out ->
                                        responseBody.byteStream().use { streamIn ->
                                            var lastProgressUpdate = System.currentTimeMillis()
                                            val buffer = ByteArray(32768)
                                            var totalDownloaded = initialBytes

                                            while (true) {
                                                if (isCancelled()) {
                                                    Log.i(TAG, "Descarga detenida/cancelada. Se conserva .part para reanudar.")
                                                    throw CancellationException("Download cancelled")
                                                }
                                                val bytesRead = try {
                                                    streamIn.read(buffer)
                                                } catch (e: java.io.IOException) {
                                                    if (isDiskIoException(e)) throw DiskIoFailure(e) else throw NetworkIoFailure(e)
                                                }
                                                if (bytesRead == -1) break
                                                if (isCancelled()) {
                                                    Log.i(TAG, "Descarga detenida/cancelada. Se conserva .part para reanudar.")
                                                    throw CancellationException("Download cancelled")
                                                }

                                                try {
                                                    out.write(buffer, 0, bytesRead)
                                                } catch (e: java.io.IOException) {
                                                    throw DiskIoFailure(e)
                                                }
                                                totalDownloaded += bytesRead

                                                val now = System.currentTimeMillis()
                                                if (now - lastProgressUpdate > 300 || totalDownloaded == model.sizeBytes) {
                                                    lastProgressUpdate = now
                                                    val progressRatio = if (model.sizeBytes > 0L) {
                                                        (totalDownloaded.toFloat() / model.sizeBytes.toFloat()).coerceIn(0f, 1f)
                                                    } else 0f
                                                    setProgress(
                                                        workDataOf(
                                                            KEY_PHASE to PHASE_DOWNLOADING,
                                                            KEY_PROGRESS to progressRatio,
                                                            KEY_DOWNLOADED_BYTES to totalDownloaded,
                                                            KEY_TOTAL_BYTES to model.sizeBytes
                                                        )
                                                    )
                                                    try {
                                                        val percent = (progressRatio * 100).toInt()
                                                        setForeground(
                                                            createForegroundInfo(
                                                                notifId,
                                                                model.name,
                                                                percent,
                                                                isInstalling = false,
                                                                isEn = isEn
                                                            )
                                                        )
                                                    } catch (_: Exception) {
                                                    }
                                                }
                                            }
                                            try {
                                                out.flush()
                                            } catch (e: java.io.IOException) {
                                                throw DiskIoFailure(e)
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        if (!restartWithoutRange) {
                            break
                        }
                    }
                }

                // 4. Shared unlocked installation path (mutex already held above).
                val installResult = installFromArchiveUnlocked(
                    model = model,
                    partFile = partFile,
                    destDir = destDir,
                    isAlreadyInstalled = { ModelDownloadManager.isModelDownloaded(context, modelId) },
                    isCancelled = isCancelled,
                    onPhaseInstalling = {
                        setProgress(
                            workDataOf(
                                KEY_PHASE to PHASE_INSTALLING,
                                KEY_PROGRESS to 1f,
                                KEY_DOWNLOADED_BYTES to model.sizeBytes,
                                KEY_TOTAL_BYTES to model.sizeBytes
                            )
                        )
                        try {
                            setForeground(createForegroundInfo(notifId, model.name, 100, isInstalling = true, isEn = isEn))
                        } catch (_: Exception) {
                        }
                    }
                )

                when (installResult) {
                    ArchiveInstallResult.ShaMismatch -> {
                        Result.failure(
                            workDataOf(
                                KEY_ERROR to if (isEn) {
                                    "Integrity error: SHA-256 checksum does not match."
                                } else {
                                    "Error de integridad: el checksum SHA-256 no coincide."
                                }
                            )
                        )
                    }
                    ArchiveInstallResult.AlreadyInstalled,
                    ArchiveInstallResult.Installed -> {
                        if (installResult is ArchiveInstallResult.Installed) {
                            showCompletionNotification(notifId, model.name, isEn)
                        }
                        Result.success()
                    }
                }
            }
        } catch (e: CancellationException) {
            Log.i(TAG, "Descarga/instalación cancelada para ${model.id}. Se conserva .part para reanudar.")
            throw e
        } catch (e: NetworkIoFailure) {
            val detail = e.cause?.localizedMessage ?: e.localizedMessage ?: "Network error"
            handleRetryableFailure(destDir, model.id, partFile, detail, isEn)
        } catch (e: DiskIoFailure) {
            clearRetryState(destDir, model.id)
            val detail = e.cause?.localizedMessage ?: e.localizedMessage
                ?: if (isEn) "Disk write error" else "Error de escritura en disco"
            Log.e(TAG, "Error de disco descargando o instalando ${model.id}: $detail", e)
            Result.failure(workDataOf(KEY_ERROR to detail))
        } catch (e: Exception) {
            if (isNetworkIoException(e)) {
                val detail = e.localizedMessage ?: "Network error"
                handleRetryableFailure(destDir, model.id, partFile, detail, isEn)
            } else {
                clearRetryState(destDir, model.id)
                Log.e(TAG, "Error durante la descarga o procesamiento del modelo ${model.id}", e)
                Result.failure(
                    workDataOf(
                        KEY_ERROR to (e.localizedMessage ?: if (isEn) "Unknown error" else "Error desconocido")
                    )
                )
            }
        }
    }

    private fun createNotificationChannel(isEn: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val name = if (isEn) "Model Downloads" else "Descargas de Modelos"
            val descriptionText = if (isEn) {
                "Progress notifications for voice model downloads"
            } else {
                "Notificaciones de progreso para descarga de modelos de voz"
            }
            val importance = NotificationManager.IMPORTANCE_LOW
            val channel = NotificationChannel(CHANNEL_ID, name, importance).apply {
                description = descriptionText
            }
            val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            notificationManager.createNotificationChannel(channel)
        }
    }

    private fun createForegroundInfo(
        notificationId: Int,
        modelName: String,
        progressPercent: Int,
        isInstalling: Boolean,
        isEn: Boolean
    ): ForegroundInfo {
        val title = if (isInstalling) {
            if (isEn) "Installing $modelName" else "Instalando $modelName"
        } else {
            if (isEn) "Downloading $modelName" else "Descargando $modelName"
        }
        val text = if (isInstalling) {
            if (isEn) "Verifying and extracting model..." else "Verificando y extrayendo modelo..."
        } else if (progressPercent > 0) {
            if (isEn) "$progressPercent% completed" else "$progressPercent% completado"
        } else {
            if (isEn) "Starting download..." else "Iniciando descarga..."
        }

        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(R.drawable.app_logo)
            .setProgress(100, progressPercent, isInstalling || progressPercent == 0)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(notificationId, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(notificationId, notification)
        }
    }

    private fun showCompletionNotification(notificationId: Int, modelName: String, isEn: Boolean) {
        val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setContentTitle(if (isEn) "Download complete" else "Descarga completada")
            .setContentText(
                if (isEn) "Model $modelName is ready for offline use."
                else "El modelo $modelName está listo para usar offline."
            )
            .setSmallIcon(R.drawable.app_logo)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setAutoCancel(true)
            .build()
        notificationManager.notify(notificationId, notification)
    }
}
