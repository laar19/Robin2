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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.BufferedInputStream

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

        fun calculateSha256(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            FileInputStream(file).use { fis ->
                val buffer = ByteArray(65536)
                var n: Int
                while (fis.read(buffer).also { n = it } != -1) {
                    digest.update(buffer, 0, n)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }

        fun unzipSafely(zipFile: File, destinationDir: File): String? {
            val canonicalDestDirPath = destinationDir.canonicalPath
            var rootDirName: String? = null
            ZipInputStream(FileInputStream(zipFile)).use { zis ->
                var entry = zis.nextEntry
                while (entry != null) {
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
                            zis.copyTo(fos)
                        }
                    }
                    zis.closeEntry()
                    entry = zis.nextEntry
                }
            }
            return rootDirName
        }
    }

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val modelId = inputData.getString(KEY_MODEL_ID)
            ?: return@withContext Result.failure(workDataOf(KEY_ERROR to "ID de modelo no proporcionado"))

        val catalog = ModelDownloadManager.loadCatalog(context)
        val model = catalog.firstOrNull { it.id == modelId }
            ?: return@withContext Result.failure(workDataOf(KEY_ERROR to "Modelo '$modelId' no encontrado en el catálogo"))

        if (!model.available || model.url.isBlank()) {
            return@withContext Result.failure(workDataOf(KEY_ERROR to "El modelo '${model.name}' no está disponible para descarga todavía"))
        }

        // 1. Storage check: StatFs >= 2x model size
        val destDir = File(context.filesDir, "speech_models/${model.id}")
        if (!destDir.exists()) {
            destDir.mkdirs()
        }

        val statFs = StatFs(context.filesDir.absolutePath)
        val availableBytes = statFs.availableBlocksLong * statFs.blockSizeLong
        val requiredBytes = model.sizeBytes * 2
        if (availableBytes < requiredBytes) {
            val reqMb = requiredBytes / (1024 * 1024)
            val availMb = availableBytes / (1024 * 1024)
            val errorMsg = "Espacio insuficiente en disco: ${availMb}MB disponibles, se requieren al menos ${reqMb}MB (2x tamaño del modelo)."
            Log.e(TAG, errorMsg)
            return@withContext Result.failure(workDataOf(KEY_ERROR to errorMsg))
        }

        // 2. Foreground Worker Notification setup
        createNotificationChannel()
        val notifId = NOTIFICATION_ID_BASE + Math.abs(model.id.hashCode() % 1000)
        try {
            setForeground(createForegroundInfo(notifId, model.name, 0))
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo establecer ForegroundInfo: ${e.message}")
        }

        val partFile = File(destDir, "${model.id}.download.part")
        val existingBytes = if (partFile.exists()) partFile.length() else 0L

        // 3. Prepare HTTP Request with Range support for resumption
        val requestBuilder = Request.Builder().url(model.url)
        val isResuming = existingBytes in 1 until model.sizeBytes
        if (isResuming) {
            requestBuilder.header("Range", "bytes=$existingBytes-")
            Log.d(TAG, "Reanudando descarga de ${model.id} desde byte $existingBytes")
        } else if (existingBytes >= model.sizeBytes) {
            // Already has full size downloaded, check if checksum matches directly or re-download
            Log.d(TAG, "Archivo .part ya tiene tamaño completo (${partFile.length()})")
        }

        try {
            var needDownload = true
            if (existingBytes == model.sizeBytes) {
                val existingSha = calculateSha256(partFile)
                if (existingSha.equals(model.sha256, ignoreCase = true)) {
                    Log.i(TAG, "Archivo .part existente ya completado con SHA-256 válido. Omitiendo descarga de red.")
                    needDownload = false
                } else {
                    Log.w(TAG, "Archivo .part de tamaño completo pero SHA-256 corrupto. Reiniciando descarga.")
                    partFile.delete()
                }
            } else if (existingBytes > model.sizeBytes) {
                Log.w(TAG, "Archivo .part mayor al tamaño esperado ($existingBytes > ${model.sizeBytes}). Reiniciando.")
                partFile.delete()
            }

            if (needDownload) {
                val call = httpClient.newCall(requestBuilder.build())
                call.execute().use { response ->
                    val responseCode = response.code
                    val isPartial = responseCode == 206
                    val isSuccess = responseCode == 200 || isPartial

                    if (!isSuccess) {
                        val errMsg = "HTTP error $responseCode al descargar ${model.name}"
                        Log.e(TAG, errMsg)
                        return@withContext Result.failure(workDataOf(KEY_ERROR to errMsg))
                    }

                    val responseBody = response.body
                        ?: return@withContext Result.failure(workDataOf(KEY_ERROR to "Cuerpo de respuesta vacío"))

                    val append = isPartial && isResuming
                    val initialBytes = if (append) existingBytes else 0L

                    FileOutputStream(partFile, append).use { fileOut ->
                        responseBody.byteStream().use { streamIn ->
                            val buffer = ByteArray(32768)
                            var bytesRead: Int
                            var totalDownloaded = initialBytes
                            var lastProgressUpdate = System.currentTimeMillis()

                            while (streamIn.read(buffer).also { bytesRead = it } != -1) {
                                if (isStopped) {
                                    Log.i(TAG, "Descarga detenida/cancelada por WorkManager. Se conserva .part para reanudar.")
                                    return@withContext Result.failure(workDataOf(KEY_ERROR to "Descarga cancelada por el usuario"))
                                }

                                fileOut.write(buffer, 0, bytesRead)
                                totalDownloaded += bytesRead

                                val now = System.currentTimeMillis()
                                if (now - lastProgressUpdate > 300 || totalDownloaded == model.sizeBytes) {
                                    lastProgressUpdate = now
                                    val progressRatio = (totalDownloaded.toFloat() / model.sizeBytes.toFloat()).coerceIn(0f, 1f)
                                    setProgress(
                                        workDataOf(
                                            KEY_PROGRESS to progressRatio,
                                            KEY_DOWNLOADED_BYTES to totalDownloaded,
                                            KEY_TOTAL_BYTES to model.sizeBytes
                                        )
                                    )
                                    try {
                                        val percent = (progressRatio * 100).toInt()
                                        setForeground(createForegroundInfo(notifId, model.name, percent))
                                    } catch (_: Exception) {}
                                }
                            }
                        }
                    }
                }
            }

            // 4. Verify SHA-256 Checksum
            Log.d(TAG, "Verificando SHA-256 de ${partFile.name} (${partFile.length()} bytes)...")
            val computedSha256 = calculateSha256(partFile)
            if (!computedSha256.equals(model.sha256, ignoreCase = true)) {
                Log.e(TAG, "SHA-256 mismatch! Esperado: ${model.sha256}, Calculado: $computedSha256")
                partFile.delete()
                return@withContext Result.failure(
                    workDataOf(KEY_ERROR to "Error de integridad: el checksum SHA-256 no coincide.")
                )
            }
            Log.i(TAG, "SHA-256 verificado con éxito para ${model.id}")

            // 5. Unpack if ZIP or TAR.BZ2 (with zip-slip security check)
            var extractedDir: String? = null
            if (model.type.equals("zip", ignoreCase = true)) {
                Log.d(TAG, "Descomprimiendo archivo zip con protección contra zip-slip...")
                extractedDir = unzipSafely(partFile, destDir)
                partFile.delete()
                Log.d(TAG, "Extracción de zip completada y archivo .part eliminado.")
            } else if (model.type.equals("tar.bz2", ignoreCase = true) || model.url.endsWith(".tar.bz2", ignoreCase = true)) {
                Log.d(TAG, "Descomprimiendo archivo tar.bz2 con protección contra zip-slip...")
                extractedDir = untarBz2Safely(partFile, destDir)
                partFile.delete()
                Log.d(TAG, "Extracción de tar.bz2 completada y archivo .part eliminado.")
            } else {
                // If it's a single file
                val targetFile = File(destDir, "${model.id}.model")
                if (targetFile.exists()) targetFile.delete()
                partFile.renameTo(targetFile)
            }

            // 6. Write installed.json marker file
            val markerFile = File(destDir, "installed.json")
            val markerJson = JSONObject().apply {
                put("id", model.id)
                put("name", model.name)
                put("category", model.category)
                put("sha256", computedSha256)
                put("sizeBytes", model.sizeBytes)
                put("installedAt", System.currentTimeMillis())
                put("type", model.type)
                if (extractedDir != null) {
                    put("extractedDir", extractedDir)
                }
            }
            markerFile.writeText(markerJson.toString(2))
            Log.i(TAG, "Modelo ${model.id} instalado satisfactoriamente con marcador installed.json")

            // Update Notification to completed
            showCompletionNotification(notifId, model.name)

            Result.success()
        } catch (e: Exception) {
            Log.e(TAG, "Error durante la descarga o procesamiento del modelo ${model.id}", e)
            Result.failure(workDataOf(KEY_ERROR to (e.localizedMessage ?: "Error desconocido")))
        }
    }



    private fun untarBz2Safely(tarBz2File: File, destinationDir: File): String? {
        val canonicalDestDirPath = destinationDir.canonicalPath
        var rootDirName: String? = null
        FileInputStream(tarBz2File).use { fis ->
            BZip2CompressorInputStream(BufferedInputStream(fis)).use { bzIn ->
                TarArchiveInputStream(bzIn).use { tarIn ->
                    var entry = tarIn.nextTarEntry
                    while (entry != null) {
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
                                tarIn.copyTo(fos)
                            }
                        }
                        entry = tarIn.nextTarEntry
                    }
                }
            }
        }
        return rootDirName
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val name = "Descargas de Modelos"
            val descriptionText = "Notificaciones de progreso para descarga de modelos de voz"
            val importance = NotificationManager.IMPORTANCE_LOW
            val channel = NotificationChannel(CHANNEL_ID, name, importance).apply {
                description = descriptionText
            }
            val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            notificationManager.createNotificationChannel(channel)
        }
    }

    private fun createForegroundInfo(notificationId: Int, modelName: String, progressPercent: Int): ForegroundInfo {
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setContentTitle("Descargando $modelName")
            .setContentText(if (progressPercent > 0) "$progressPercent% completado" else "Iniciando descarga...")
            .setSmallIcon(R.drawable.app_logo)
            .setProgress(100, progressPercent, progressPercent == 0)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(notificationId, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(notificationId, notification)
        }
    }

    private fun showCompletionNotification(notificationId: Int, modelName: String) {
        val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setContentTitle("Descarga completada")
            .setContentText("El modelo $modelName está listo para usar offline.")
            .setSmallIcon(R.drawable.app_logo)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setAutoCancel(true)
            .build()
        notificationManager.notify(notificationId, notification)
    }
}
