package com.robin.app.audio

import java.io.File
import java.util.Locale

/**
 * Utilities for safely managing temporary WAV recordings and imported media filenames
 * strictly scoped inside `cacheDir/recordings`.
 */
object RecordingsCleanup {

    const val RECORDINGS_DIR_NAME = "recordings"
    const val DEFAULT_MAX_AGE_MS = 24L * 60L * 60L * 1000L // 24 hours
    const val MAX_FILENAME_LENGTH = 64

    fun recordingsDir(cacheDir: File): File {
        return File(cacheDir, RECORDINGS_DIR_NAME)
    }

    /**
     * Checks whether [file] resolves canonically as a descendant inside `cacheDir/recordings`.
     */
    fun isInsideRecordingsDir(cacheDir: File, file: File): Boolean {
        return try {
            val dirCanonical = recordingsDir(cacheDir).canonicalFile
            val fileCanonical = file.canonicalFile
            val dirPath = dirCanonical.path.trimEnd(File.separatorChar) + File.separatorChar
            fileCanonical.path.startsWith(dirPath)
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Deletes a WAV file strictly if it resides inside `cacheDir/recordings`
     * and is NOT the currently pending retry WAV file.
     */
    fun deleteTranscribedWavIfManaged(
        cacheDir: File,
        file: File?,
        pendingRetryFile: File? = null
    ): Boolean {
        if (file == null) return false
        if (!isInsideRecordingsDir(cacheDir, file)) return false

        val pendingCanonical = try {
            pendingRetryFile?.canonicalFile
        } catch (_: Exception) {
            null
        }
        val targetCanonical = try {
            file.canonicalFile
        } catch (_: Exception) {
            return false
        }

        if (pendingCanonical != null && targetCanonical == pendingCanonical) {
            return false
        }

        return try {
            targetCanonical.exists() && targetCanonical.isFile && targetCanonical.delete()
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Deletes `.wav` files in `cacheDir/recordings` older than [maxAgeMs],
     * skipping any files present in [protectedFiles] and never touching files outside `cacheDir/recordings`.
     */
    fun cleanupOldRecordings(
        cacheDir: File,
        nowMs: Long = System.currentTimeMillis(),
        maxAgeMs: Long = DEFAULT_MAX_AGE_MS,
        protectedFiles: Set<File> = emptySet()
    ): Int {
        val dir = recordingsDir(cacheDir)
        if (!dir.exists() || !dir.isDirectory) return 0

        val protectedCanonical = protectedFiles.mapNotNull {
            try {
                it.canonicalFile
            } catch (_: Exception) {
                null
            }
        }.toSet()

        var deletedCount = 0
        val children = dir.listFiles() ?: return 0
        for (child in children) {
            if (!child.isFile) continue
            if (!child.name.endsWith(".wav", ignoreCase = true)) continue
            if (!isInsideRecordingsDir(cacheDir, child)) continue

            val childCanonical = try {
                child.canonicalFile
            } catch (_: Exception) {
                continue
            }
            if (childCanonical in protectedCanonical) continue

            val ageMs = nowMs - child.lastModified()
            if (ageMs >= maxAgeMs) {
                if (try { child.delete() } catch (_: Exception) { false }) {
                    deletedCount++
                }
            }
        }
        return deletedCount
    }

    /**
     * Sanitizes any raw filename or URI path segment into a single safe filename
     * with no path separators, traversal sequences, or excessive length.
     */
    fun sanitizeFilename(
        rawFilename: String?,
        fallbackBaseName: String = "media_file",
        maxLength: Int = MAX_FILENAME_LENGTH
    ): String {
        val safeMax = maxLength.coerceAtLeast(16)
        val raw = rawFilename.orEmpty().trim()
        // Extract last segment across '/', '\', or document-provider ':' prefixes
        val lastSegment = raw
            .replace('\\', '/')
            .substringAfterLast('/')
            .substringAfterLast(':')
            .replace("..", "_")
            .trim()

        // Split extension if present
        val dotIdx = lastSegment.lastIndexOf('.')
        val rawBase = if (dotIdx > 0) lastSegment.substring(0, dotIdx) else lastSegment
        val rawExt = if (dotIdx > 0 && dotIdx < lastSegment.length - 1) {
            lastSegment.substring(dotIdx + 1)
        } else {
            ""
        }

        val cleanExt = rawExt
            .lowercase(Locale.ROOT)
            .replace(Regex("[^a-z0-9]"), "")
            .take(8)

        val cleanBase = rawBase
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
            .replace(Regex("_+"), "_")
            .trim('.', '_', '-')
            .ifBlank { fallbackBaseName }

        val extSuffix = if (cleanExt.isNotEmpty()) ".$cleanExt" else ""
        val maxBaseLen = (safeMax - extSuffix.length).coerceAtLeast(8)
        val boundedBase = cleanBase.take(maxBaseLen).trimEnd('.', '_', '-').ifBlank { "file" }

        return "$boundedBase$extSuffix"
    }

    /**
     * Creates a temp file reference strictly inside `cacheDir/recordings` using a sanitized filename.
     */
    fun createSafeTempImportFile(
        cacheDir: File,
        prefix: String,
        rawFilename: String?,
        maxTotalNameLength: Int = 80
    ): File {
        val dir = recordingsDir(cacheDir).apply {
            if (!exists()) mkdirs()
        }
        val cleanPrefix = prefix.replace(Regex("[^A-Za-z0-9_-]"), "_")
        val remainingForName = (maxTotalNameLength - cleanPrefix.length).coerceAtLeast(16)
        val safeName = sanitizeFilename(rawFilename, maxLength = remainingForName)
        val candidate = File(dir, "$cleanPrefix$safeName")

        check(isInsideRecordingsDir(cacheDir, candidate)) {
            "Unsafe resolved recording path outside recordings directory"
        }
        return candidate
    }
}
