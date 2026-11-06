package com.robin.app.speech

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

data class SpeechModelInfo(
    val id: String,
    val name: String,
    val size: String,
    val description: String,
    val targetFileName: String
)

/**
 * ModelDownloadManager:
 * - Model downloads are disabled until Phase 5.
 * - Does not create fake/mock files.
 * - Real check whether model files exist on disk.
 */
object ModelDownloadManager {
    const val VOSK = "vosk"
    const val WHISPER = "whisper"
    const val PIPER = "piper"

    val models = listOf(
        SpeechModelInfo(
            id = VOSK,
            name = "Vosk STT Mini (es-0.22)",
            size = "45 MB",
            description = "Modelo acústico de vocabulario general optimizado para teléfonos móviles.",
            targetFileName = "vosk-model-small-es-0.22"
        ),
        SpeechModelInfo(
            id = WHISPER,
            name = "Whisper.cpp GGML-Tiny",
            size = "75 MB",
            description = "Modelo transformador de OpenAI optimizado en formato GGML C++.",
            targetFileName = "ggml-tiny-es.bin"
        ),
        SpeechModelInfo(
            id = PIPER,
            name = "Piper TTS (es_ES-gidis)",
            size = "14 MB",
            description = "Modelo de voz local de alta fidelidad entrenado con redes neuronales.",
            targetFileName = "es_ES-gidis-medium.onnx"
        )
    )

    private val _downloadProgressMap = MutableStateFlow<Map<String, Float>>(emptyMap())
    val downloadProgressMap = _downloadProgressMap.asStateFlow()

    private val _downloadStatusMap = MutableStateFlow<Map<String, String>>(emptyMap())
    val downloadStatusMap = _downloadStatusMap.asStateFlow()

    private fun getModelsDir(context: Context): File {
        val dir = File(context.filesDir, "speech_models")
        if (!dir.exists()) {
            dir.mkdirs()
        }
        return dir
    }

    fun getModelFile(context: Context, modelId: String): File {
        val modelInfo = models.firstOrNull { it.id == modelId }
            ?: throw IllegalArgumentException("Modelo no reconocido: $modelId")
        return File(getModelsDir(context), "${modelInfo.id}/${modelInfo.targetFileName}")
    }

    fun isModelDownloaded(context: Context, modelId: String): Boolean {
        return try {
            val file = getModelFile(context, modelId)
            // Real check: file exists and is not empty
            file.exists() && file.length() > 1024L
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Downloads are strictly disabled until Phase 5.
     * Never writes mock bytes or fakes download progress.
     */
    fun downloadModel(context: Context, modelId: String, onComplete: (Boolean) -> Unit = {}) {
        val current = _downloadStatusMap.value.toMutableMap()
        current[modelId] = "Descarga desactivada hasta Fase 5"
        _downloadStatusMap.value = current
        onComplete(false)
    }

    fun deleteModel(context: Context, modelId: String): Boolean {
        return try {
            val file = getModelFile(context, modelId)
            val parentDir = file.parentFile
            if (parentDir != null && parentDir.exists()) {
                parentDir.deleteRecursively()
            }
            val current = _downloadStatusMap.value.toMutableMap()
            current[modelId] = "No descargado"
            _downloadStatusMap.value = current
            true
        } catch (_: Exception) {
            false
        }
    }
}
