package com.robin.app

import android.Manifest
import android.content.Context
import android.os.Build
import android.os.ParcelFileDescriptor
import android.provider.Settings
import android.util.Log
import android.view.WindowManager
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.robin.app.audio.WavReader
import com.robin.app.speech.ModelDownloadManager
import com.robin.app.speech.SpeechModel
import com.robin.app.speech.engines.VoskEngine
import com.robin.app.speech.engines.WhisperLocalEngine
import com.robin.app.speech.floating.FloatingVoiceService
import com.robin.app.tts.PiperEngine
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.Normalizer
import kotlin.math.sqrt

/**
 * Instrumented tests executed on a real Android device with REAL catalog models
 * (no mocks, no API keys). Downloads any missing model via ModelDownloadManager
 * (up to 15 minutes per model) without deleting already-installed models.
 */
@RunWith(AndroidJUnit4::class)
class RealModelsInstrumentedTest {

    companion object {
        private const val TAG = "RobinRealTest"
        private const val MODEL_DOWNLOAD_TIMEOUT_MS = 15L * 60L * 1000L
        private const val POLL_INTERVAL_MS = 1_000L
        private const val SERVICE_TIMEOUT_MS = 8_000L
        private const val TARGET_SAMPLE_RATE = 16_000
        private const val MIN_AUDIO_RMS = 0.005

        private const val CYCLE_SENTENCE_ES =
            "Mañana vamos a revisar los resultados con calma. La ciudad tiene un puerto muy grande y antiguo."
    }

    private fun withMainActivityOpen(block: () -> Unit) {
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        try {
            scenario.onActivity { activity ->
                activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
            block()
        } finally {
            scenario.close()
        }
    }

    private fun logResult(
        testName: String,
        recognizedText: String,
        accuracyPercent: Int?,
        audioDurationSec: Double?,
        processingTimeMs: Long
    ) {
        val accText = if (accuracyPercent != null) "$accuracyPercent%" else "N/A"
        val durText = if (audioDurationSec != null) "%.2fs".format(audioDurationSec) else "N/A"
        Log.i(
            TAG,
            "[$testName] accuracy=$accText audioDuration=$durText processingTime=${processingTimeMs}ms text=\"$recognizedText\""
        )
    }

    private fun appContext(): Context =
        InstrumentationRegistry.getInstrumentation().targetContext.applicationContext

    private fun ensureModelInstalled(context: Context, model: SpeechModel): File {
        val baseDir = ModelDownloadManager.getModelDirectory(context, model.id)
        if (!ModelDownloadManager.isModelDownloaded(context, model.id)) {
            ModelDownloadManager.downloadModel(context, model.id, wifiOnly = false)
            val wm = WorkManager.getInstance(context)
            val deadline = System.currentTimeMillis() + MODEL_DOWNLOAD_TIMEOUT_MS
            while (System.currentTimeMillis() < deadline) {
                if (ModelDownloadManager.isModelDownloaded(context, model.id)) {
                    break
                }
                val infos = wm.getWorkInfosForUniqueWork("model_download_${model.id}").get()
                val latest = infos.firstOrNull()
                if (latest != null && latest.state == WorkInfo.State.FAILED) {
                    val err = latest.outputData.getString("error") ?: "unknown error"
                    throw AssertionError("Model '${model.id}' download failed: $err")
                }
                if (latest != null && latest.state == WorkInfo.State.CANCELLED) {
                    throw AssertionError("Model '${model.id}' download was cancelled")
                }
                Thread.sleep(POLL_INTERVAL_MS)
            }
            assertTrue(
                "Timed out waiting up to 15 min for model '${model.id}' to install",
                ModelDownloadManager.isModelDownloaded(context, model.id)
            )
        }

        val marker = File(baseDir, "installed.json")
        assertTrue("installed.json missing for '${model.id}'", marker.exists())
        val json = JSONObject(marker.readText())
        val storedSha = json.optString("sha256", "")
        assertTrue(
            "SHA-256 mismatch for '${model.id}': expected=${model.sha256}, installed=$storedSha",
            storedSha.equals(model.sha256, ignoreCase = true)
        )
        return baseDir
    }

    private fun ensureModelInstalledById(context: Context, modelId: String): File {
        val model = ModelDownloadManager.loadCatalog(context).firstOrNull { it.id == modelId }
            ?: throw AssertionError("Model '$modelId' not found in catalog")
        return ensureModelInstalled(context, model)
    }

    private fun computeRms(samples: FloatArray): Double {
        if (samples.isEmpty()) return 0.0
        var sumSq = 0.0
        for (s in samples) {
            val d = s.toDouble()
            sumSq += d * d
        }
        return sqrt(sumSq / samples.size)
    }

    private fun resampleLinear(samples: FloatArray, srcRate: Int, dstRate: Int): FloatArray {
        if (samples.isEmpty() || srcRate == dstRate) return samples
        val ratio = srcRate.toDouble() / dstRate.toDouble()
        val outLen = (samples.size / ratio).toInt().coerceAtLeast(1)
        val out = FloatArray(outLen)
        for (i in 0 until outLen) {
            val srcPos = i * ratio
            val idx0 = srcPos.toInt().coerceIn(0, samples.lastIndex)
            val idx1 = (idx0 + 1).coerceAtMost(samples.lastIndex)
            val frac = (srcPos - idx0).toFloat()
            out[i] = samples[idx0] + (samples[idx1] - samples[idx0]) * frac
        }
        return out
    }

    private fun writePcm16MonoWav(target: File, samples: FloatArray, sampleRate: Int) {
        val pcmBytes = ByteArray(samples.size * 2)
        val bb = ByteBuffer.wrap(pcmBytes).order(ByteOrder.LITTLE_ENDIAN)
        for (s in samples) {
            val clamped = s.coerceIn(-1f, 1f)
            bb.putShort((clamped * 32767f).toInt().toShort())
        }
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt(36 + pcmBytes.size)
            put("WAVE".toByteArray(Charsets.US_ASCII))
            put("fmt ".toByteArray(Charsets.US_ASCII))
            putInt(16) // PCM chunk size
            putShort(1) // PCM format
            putShort(1) // mono
            putInt(sampleRate)
            putInt(sampleRate * 2) // byte rate
            putShort(2) // block align
            putShort(16) // bits per sample
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(pcmBytes.size)
        }.array()

        FileOutputStream(target).use { fos ->
            fos.write(header)
            fos.write(pcmBytes)
        }
    }

    private fun normalizeWords(text: String): List<String> {
        val nfd = Normalizer.normalize(text.lowercase(), Normalizer.Form.NFD)
        val noAccents = nfd.replace(Regex("\\p{InCombiningDiacriticalMarks}+"), "")
        return noAccents
            .replace(Regex("[^a-z0-9\\s]"), " ")
            .split(Regex("\\s+"))
            .filter { it.isNotBlank() }
    }

    private fun wordRecall(expected: String, actual: String): Double {
        val expectedWords = normalizeWords(expected)
        if (expectedWords.isEmpty()) return 1.0
        val actualSet = normalizeWords(actual).toMutableList()
        var matched = 0
        for (w in expectedWords) {
            if (actualSet.remove(w)) matched++
        }
        return matched.toDouble() / expectedWords.size.toDouble()
    }

    private fun runShellCommand(command: String): String {
        val uiAutomation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val pfd: ParcelFileDescriptor = uiAutomation.executeShellCommand(command)
        ParcelFileDescriptor.AutoCloseInputStream(pfd).use { input ->
            val out = ByteArrayOutputStream()
            input.copyTo(out)
            return out.toString("UTF-8")
        }
    }

    private fun grantRecordAudioPermission(context: Context) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            instrumentation.uiAutomation.grantRuntimePermission(
                context.packageName,
                Manifest.permission.RECORD_AUDIO
            )
        } else {
            runShellCommand("pm grant ${context.packageName} ${Manifest.permission.RECORD_AUDIO}")
        }
    }

    @Test
    fun allCatalogModelsInstallWithMatchingSha256() = withMainActivityOpen {
        val startMs = System.currentTimeMillis()
        val context = appContext()
        val catalog = ModelDownloadManager.loadCatalog(context)
        assertTrue("Catalog must not be empty", catalog.isNotEmpty())

        val piperEngine = PiperEngine(context)
        val whisperEngine = WhisperLocalEngine(context)
        val voskEngine = VoskEngine(context)

        for (model in catalog) {
            ensureModelInstalled(context, model)
            when (model.id) {
                ModelDownloadManager.WHISPER_TINY -> {
                    val dir = whisperEngine.resolveModelDir()
                    assertNotNull("Whisper model directory must resolve", dir)
                    WhisperLocalEngine.validateModelFiles(dir!!)
                }
                ModelDownloadManager.PIPER_ES, ModelDownloadManager.PIPER_EN -> {
                    val dir = piperEngine.resolveModelDir(model.id)
                    assertNotNull("Piper model directory '${model.id}' must resolve", dir)
                    PiperEngine.validateModelFiles(dir!!)
                }
                ModelDownloadManager.VOSK, ModelDownloadManager.VOSK_EN -> {
                    val dir = voskEngine.resolveVoskModelDir(context, model.id)
                    assertNotNull("Vosk model directory '${model.id}' must resolve", dir)
                    assertTrue(
                        "Vosk directory '${dir!!.absolutePath}' must contain am/ or conf/",
                        File(dir, "am").exists() || File(dir, "conf").exists()
                    )
                }
            }
        }
        logResult(
            testName = "allCatalogModelsInstallWithMatchingSha256",
            recognizedText = "N/A (${catalog.size} models verified)",
            accuracyPercent = 100,
            audioDurationSec = null,
            processingTimeMs = System.currentTimeMillis() - startMs
        )
    }

    @Test
    fun piperEsAndEnGenerateNonSilentAudioOverOneSecond() = withMainActivityOpen {
        runBlocking {
            val context = appContext()
            ensureModelInstalledById(context, ModelDownloadManager.PIPER_ES)
            ensureModelInstalledById(context, ModelDownloadManager.PIPER_EN)

            val piper = PiperEngine(context)
            try {
                val esStart = System.currentTimeMillis()
                val esWav = piper.generateWav(
                    text = "Hola, esta es una prueba real de síntesis de voz en español.",
                    language = "es",
                    speechRate = 1.0f
                ).getOrThrow()
                val esElapsed = System.currentTimeMillis() - esStart
                val (esSamples, esRate) = WavReader.readWavSamples(esWav)
                val esDurationSec = esSamples.size.toDouble() / esRate.toDouble()
                val esRms = computeRms(esSamples)
                logResult(
                    testName = "piperEs",
                    recognizedText = "N/A (TTS synthesis rms=%.4f)".format(esRms),
                    accuracyPercent = null,
                    audioDurationSec = esDurationSec,
                    processingTimeMs = esElapsed
                )
                assertTrue("Piper ES duration must be > 1 s (was $esDurationSec s)", esDurationSec > 1.0)
                assertTrue("Piper ES audio must not be silence (rms=$esRms)", esRms > MIN_AUDIO_RMS)

                val enStart = System.currentTimeMillis()
                val enWav = piper.generateWav(
                    text = "Hello, this is a real speech synthesis test in English.",
                    language = "en",
                    speechRate = 1.0f
                ).getOrThrow()
                val enElapsed = System.currentTimeMillis() - enStart
                val (enSamples, enRate) = WavReader.readWavSamples(enWav)
                val enDurationSec = enSamples.size.toDouble() / enRate.toDouble()
                val enRms = computeRms(enSamples)
                logResult(
                    testName = "piperEn",
                    recognizedText = "N/A (TTS synthesis rms=%.4f)".format(enRms),
                    accuracyPercent = null,
                    audioDurationSec = enDurationSec,
                    processingTimeMs = enElapsed
                )
                assertTrue("Piper EN duration must be > 1 s (was $enDurationSec s)", enDurationSec > 1.0)
                assertTrue("Piper EN audio must not be silence (rms=$enRms)", enRms > MIN_AUDIO_RMS)
            } finally {
                piper.release()
            }
        }
    }

    @Test
    fun fullCyclePiperEsToWhisperAndVoskRecognizesAtLeast60Percent() = withMainActivityOpen {
        runBlocking {
            val context = appContext()
            ensureModelInstalledById(context, ModelDownloadManager.PIPER_ES)
            ensureModelInstalledById(context, ModelDownloadManager.WHISPER_TINY)
            ensureModelInstalledById(context, ModelDownloadManager.VOSK)

            val piper = PiperEngine(context)
            val whisper = WhisperLocalEngine(context)
            val vosk = VoskEngine(context)
            val wav16k = File(context.cacheDir, "real_cycle_16k.wav")
            try {
                val piperWav = piper.generateWav(CYCLE_SENTENCE_ES, "es", 1.0f).getOrThrow()
                val (rawSamples, rawRate) = WavReader.readWavSamples(piperWav)
                val resampled = resampleLinear(rawSamples, rawRate, TARGET_SAMPLE_RATE)
                val audioDurationSec = resampled.size.toDouble() / TARGET_SAMPLE_RATE.toDouble()
                writePcm16MonoWav(wav16k, resampled, TARGET_SAMPLE_RATE)

                val whisperStart = System.currentTimeMillis()
                val whisperText = whisper.transcribe(wav16k, "es").getOrThrow()
                val whisperElapsed = System.currentTimeMillis() - whisperStart
                val whisperRecall = wordRecall(CYCLE_SENTENCE_ES, whisperText)
                val whisperPct = (whisperRecall * 100).toInt()
                logResult(
                    testName = "fullCycle_whisperLocal",
                    recognizedText = whisperText,
                    accuracyPercent = whisperPct,
                    audioDurationSec = audioDurationSec,
                    processingTimeMs = whisperElapsed
                )
                assertTrue(
                    "Whisper local recall must be >= 60% (got $whisperPct%). Text='$whisperText'",
                    whisperRecall >= 0.60
                )

                val voskStart = System.currentTimeMillis()
                val voskText = vosk.transcribe(wav16k, "es").getOrThrow()
                val voskElapsed = System.currentTimeMillis() - voskStart
                val voskRecall = wordRecall(CYCLE_SENTENCE_ES, voskText)
                val voskPct = (voskRecall * 100).toInt()
                logResult(
                    testName = "fullCycle_voskEs",
                    recognizedText = voskText,
                    accuracyPercent = voskPct,
                    audioDurationSec = audioDurationSec,
                    processingTimeMs = voskElapsed
                )
                assertTrue(
                    "Vosk ES recall must be >= 60% (got $voskPct%). Text='$voskText'",
                    voskRecall >= 0.60
                )
            } finally {
                wav16k.delete()
                vosk.release()
                whisper.release()
                piper.release()
            }
        }
    }

    @Test
    fun whisperLocalRecognizesBeginningMiddleAndEndOf70SecondPiperAudio() = withMainActivityOpen {
        runBlocking {
            val context = appContext()
            ensureModelInstalledById(context, ModelDownloadManager.PIPER_ES)
            ensureModelInstalledById(context, ModelDownloadManager.WHISPER_TINY)

            val piper = PiperEngine(context)
            val whisper = WhisperLocalEngine(context)
            val longWav = File(context.cacheDir, "real_long_70s_16k.wav")
            try {
                val beginSentence = "Inicio de la prueba: el telescopio observa una estrella brillante en la montaña."
                val middleSentence = "Punto intermedio: el carpintero construye una mesa redonda de madera."
                val endSentence = "Final de la prueba: el pescador regresa al muelle con su barco azul."
                val fillers = listOf(
                    "El viento suave cruza el valle verde durante toda la tarde tranquila.",
                    "Las bibliotecas guardan libros antiguos llenos de mapas y relatos.",
                    "Cada mañana la panadería abre temprano con aroma de pan reciente.",
                    "El tren recorre la costa norte pasando por túneles y puentes largos.",
                    "Los estudiantes preparan sus apuntes antes de comenzar la conferencia."
                )

                fun synth16k(sentence: String): FloatArray {
                    val wav = runBlocking { piper.generateWav(sentence, "es", 1.0f).getOrThrow() }
                    val (s, r) = WavReader.readWavSamples(wav)
                    return resampleLinear(s, r, TARGET_SAMPLE_RATE)
                }

                val beginAudio = synth16k(beginSentence)
                val middleAudio = synth16k(middleSentence)
                val endAudio = synth16k(endSentence)
                val fillerAudios = fillers.map { synth16k(it) }
                val pause = FloatArray(TARGET_SAMPLE_RATE / 2) // 0.5 s pause

                val halfTargetSamples = TARGET_SAMPLE_RATE * 30
                val parts = mutableListOf<FloatArray>()
                parts.add(beginAudio)
                parts.add(pause)

                var firstHalfCount = beginAudio.size + pause.size
                var idx = 0
                while (firstHalfCount < halfTargetSamples) {
                    val f = fillerAudios[idx % fillerAudios.size]
                    parts.add(f)
                    parts.add(pause)
                    firstHalfCount += f.size + pause.size
                    idx++
                }

                parts.add(middleAudio)
                parts.add(pause)

                var secondHalfCount = middleAudio.size + pause.size
                while (secondHalfCount < halfTargetSamples) {
                    val f = fillerAudios[idx % fillerAudios.size]
                    parts.add(f)
                    parts.add(pause)
                    secondHalfCount += f.size + pause.size
                    idx++
                }

                parts.add(endAudio)

                val totalSamples = parts.sumOf { it.size }
                val combined = FloatArray(totalSamples)
                var offset = 0
                for (p in parts) {
                    System.arraycopy(p, 0, combined, offset, p.size)
                    offset += p.size
                }
                val durationSec = totalSamples.toDouble() / TARGET_SAMPLE_RATE.toDouble()
                assertTrue("Long audio must be at least 65 seconds (got $durationSec s)", durationSec >= 65.0)

                writePcm16MonoWav(longWav, combined, TARGET_SAMPLE_RATE)
                val startMs = System.currentTimeMillis()
                val text = whisper.transcribe(longWav, "es").getOrThrow()
                val elapsedMs = System.currentTimeMillis() - startMs
                val words = normalizeWords(text).toSet()

                val hasBegin = listOf("telescopio", "estrella", "montana").any { it in words }
                val hasMiddle = listOf("carpintero", "mesa", "madera").any { it in words }
                val hasEnd = listOf("pescador", "muelle", "barco").any { it in words }
                val markersPct = (listOf(hasBegin, hasMiddle, hasEnd).count { it } * 100) / 3

                logResult(
                    testName = "whisperLocal_70sLongAudio",
                    recognizedText = text,
                    accuracyPercent = markersPct,
                    audioDurationSec = durationSec,
                    processingTimeMs = elapsedMs
                )

                assertTrue(
                    "Whisper must recognize words from beginning (telescopio/estrella/montana). Text='$text'",
                    hasBegin
                )
                assertTrue(
                    "Whisper must recognize words from middle (carpintero/mesa/madera). Text='$text'",
                    hasMiddle
                )
                assertTrue(
                    "Whisper must recognize words from end (pescador/muelle/barco). Text='$text'",
                    hasEnd
                )
            } finally {
                longWav.delete()
                whisper.release()
                piper.release()
            }
        }
    }

    @Test
    fun floatingVoiceServiceStartsAndStopsWithoutCrashWhenPermissionGranted() = withMainActivityOpen {
        val startMs = System.currentTimeMillis()
        val context = appContext()
        grantRecordAudioPermission(context)
        if (!Settings.canDrawOverlays(context)) {
            runShellCommand("appops set ${context.packageName} SYSTEM_ALERT_WINDOW allow")
        }
        assertTrue(
            "Overlay permission must be granted on the test device for FloatingVoiceService",
            Settings.canDrawOverlays(context)
        )
        assertTrue(
            "RECORD_AUDIO permission must be granted",
            FloatingVoiceService.hasRecordAudioPermission(context)
        )

        val instrumentation = InstrumentationRegistry.getInstrumentation()
        var started = false
        try {
            instrumentation.runOnMainSync {
                started = FloatingVoiceService.start(context, "es")
            }
            assertTrue("FloatingVoiceService.start() must return true", started)

            val startDeadline = System.currentTimeMillis() + SERVICE_TIMEOUT_MS
            while (!FloatingVoiceService.isServiceRunning && System.currentTimeMillis() < startDeadline) {
                Thread.sleep(100)
            }
            assertTrue(
                "FloatingVoiceService must report isServiceRunning=true after start",
                FloatingVoiceService.isServiceRunning
            )
        } finally {
            instrumentation.runOnMainSync {
                FloatingVoiceService.stop(context)
            }
        }

        val stopDeadline = System.currentTimeMillis() + SERVICE_TIMEOUT_MS
        while (FloatingVoiceService.isServiceRunning && System.currentTimeMillis() < stopDeadline) {
            Thread.sleep(100)
        }
        assertFalse(
            "FloatingVoiceService must report isServiceRunning=false after stop",
            FloatingVoiceService.isServiceRunning
        )
        assertEquals(false, FloatingVoiceService.isServiceRunning)
        logResult(
            testName = "floatingVoiceServiceStartsAndStopsWithoutCrashWhenPermissionGranted",
            recognizedText = "N/A (service lifecycle OK)",
            accuracyPercent = null,
            audioDurationSec = null,
            processingTimeMs = System.currentTimeMillis() - startMs
        )
    }
}
