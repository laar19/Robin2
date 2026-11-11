package com.robin.app.speech

import android.app.ActivityManager
import android.content.Context
import android.util.Log

data class MemoryStatus(
    val totalRamMb: Long,
    val availableRamMb: Long,
    val isLowMemory: Boolean,
    val warningMessage: String?
)

/**
 * Checks available device RAM using ActivityManager.MemoryInfo.
 * If available memory is low (< 400 MB or isLowMemory flag), issues a warning
 * recommending Whisper Tiny or Android STT.
 */
object MemoryUtils {
    private const val TAG = "MemoryUtils"
    private const val MIN_RECOMMENDED_RAM_MB = 400L

    fun checkMemory(context: Context): MemoryStatus {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val memoryInfo = ActivityManager.MemoryInfo()
        am?.getMemoryInfo(memoryInfo)

        var totalMb = memoryInfo.totalMem / (1024 * 1024)
        var availMb = memoryInfo.availMem / (1024 * 1024)

        // Fallback for Robolectric or JVM testing environments where shadow ActivityManager provides 0
        if (totalMb == 0L || availMb == 0L) {
            val rt = Runtime.getRuntime()
            totalMb = rt.totalMemory() / (1024 * 1024)
            availMb = (rt.freeMemory() + (rt.maxMemory() - rt.totalMemory())) / (1024 * 1024)
        }

        val isLow = memoryInfo.lowMemory || availMb < MIN_RECOMMENDED_RAM_MB

        val warning = if (isLow) {
            "Memoria RAM disponible baja (${availMb} MB disponibles de ${totalMb} MB). Se recomienda usar Whisper Tiny o Android STT para evitar problemas de memoria."
        } else {
            null
        }

        if (warning != null) {
            Log.w(TAG, warning)
        }

        return MemoryStatus(
            totalRamMb = totalMb,
            availableRamMb = availMb,
            isLowMemory = isLow,
            warningMessage = warning
        )
    }
}
