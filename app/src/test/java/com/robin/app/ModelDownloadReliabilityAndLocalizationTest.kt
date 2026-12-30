package com.robin.app

import android.app.Application
import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.WorkInfo
import com.robin.app.speech.DownloadStatus
import com.robin.app.speech.ModelDownloadManager
import com.robin.app.speech.ModelDownloadWorker
import com.robin.app.speech.ModelState
import com.robin.app.speech.SpeechModel
import com.robin.app.ui.screens.SettingsScreen
import com.robin.app.ui.theme.MyApplicationTheme
import com.robin.app.viewmodel.SettingsViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ModelDownloadReliabilityAndLocalizationTest {

    @get:Rule
    val testTimeout = MainThreadTimeoutRule(60, TimeUnit.SECONDS)

    @get:Rule
    val composeTestRule = createComposeRule()

    private lateinit var app: RobinApplication
    private lateinit var testDataStore: TestSettingsDataStore
    private lateinit var previousContainer: AppContainer
    private lateinit var vmStore: ViewModelStore

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext<Application>() as RobinApplication
        testDataStore = TestSettingsDataStore()
        previousContainer = app.replaceContainerForTest(
            AppContainer(app, settingsRepositoryOverride = testDataStore.repository)
        )
        vmStore = ViewModelStore()
    }

    @After
    fun tearDown() {
        vmStore.clear()
        shadowOf(android.os.Looper.getMainLooper()).idle()
        app.replaceContainerForTest(previousContainer)
        testDataStore.close()
    }

    private fun createLargeZipArchive(target: File, rootDir: String, entriesCount: Int, bytesPerEntry: Int): String {
        ZipOutputStream(BufferedOutputStream(FileOutputStream(target))).use { zos ->
            val payload = ByteArray(bytesPerEntry) { (it % 127).toByte() }
            zos.putNextEntry(ZipEntry("$rootDir/"))
            zos.closeEntry()
            for (i in 0 until entriesCount) {
                zos.putNextEntry(ZipEntry("$rootDir/am/chunk_$i.bin"))
                zos.write(payload)
                zos.closeEntry()
            }
        }
        return ModelDownloadWorker.calculateSha256(target)
    }

    private fun createTarBz2Archive(target: File, rootDir: String, entriesCount: Int, bytesPerEntry: Int): String {
        FileOutputStream(target).use { fos ->
            BZip2CompressorOutputStream(BufferedOutputStream(fos)).use { bzOut ->
                TarArchiveOutputStream(bzOut).use { tarOut ->
                    val payload = ByteArray(bytesPerEntry) { (it % 97).toByte() }
                    val putEntryMethod = org.apache.commons.compress.archivers.ArchiveOutputStream::class.java
                        .getMethod("putArchiveEntry", org.apache.commons.compress.archivers.ArchiveEntry::class.java)
                    for (i in 0 until entriesCount) {
                        val name = "$rootDir/part_$i.bin"
                        val entry = TarArchiveEntry(name).apply { size = payload.size.toLong() }
                        putEntryMethod.invoke(tarOut, entry)
                        tarOut.write(payload)
                        tarOut.closeArchiveEntry()
                    }
                    tarOut.finish()
                }
            }
        }
        return ModelDownloadWorker.calculateSha256(target)
    }

    @Test
    fun resolveWorkPolicyKeepsRunningAndReplacesWaitingOnlyWhenConstraintChanges() {
        // RUNNING -> ALWAYS KEEP, even if desired network constraint differs
        assertEquals(
            ExistingWorkPolicy.KEEP,
            ModelDownloadManager.resolveWorkPolicy(
                listOf(ModelDownloadManager.ExistingWorkSnapshot(WorkInfo.State.RUNNING, NetworkType.UNMETERED)),
                NetworkType.CONNECTED
            )
        )
        assertEquals(
            ExistingWorkPolicy.KEEP,
            ModelDownloadManager.resolveWorkPolicy(
                listOf(ModelDownloadManager.ExistingWorkSnapshot(WorkInfo.State.RUNNING, NetworkType.CONNECTED)),
                NetworkType.UNMETERED
            )
        )

        // ENQUEUED / BLOCKED with SAME constraint -> KEEP
        assertEquals(
            ExistingWorkPolicy.KEEP,
            ModelDownloadManager.resolveWorkPolicy(
                listOf(ModelDownloadManager.ExistingWorkSnapshot(WorkInfo.State.ENQUEUED, NetworkType.UNMETERED)),
                NetworkType.UNMETERED
            )
        )
        assertEquals(
            ExistingWorkPolicy.KEEP,
            ModelDownloadManager.resolveWorkPolicy(
                listOf(ModelDownloadManager.ExistingWorkSnapshot(WorkInfo.State.BLOCKED, NetworkType.CONNECTED)),
                NetworkType.CONNECTED
            )
        )

        // ENQUEUED / BLOCKED with CHANGED constraint (e.g., user turns off Wi-Fi only) -> REPLACE
        assertEquals(
            ExistingWorkPolicy.REPLACE,
            ModelDownloadManager.resolveWorkPolicy(
                listOf(ModelDownloadManager.ExistingWorkSnapshot(WorkInfo.State.ENQUEUED, NetworkType.UNMETERED)),
                NetworkType.CONNECTED
            )
        )
        assertEquals(
            ExistingWorkPolicy.REPLACE,
            ModelDownloadManager.resolveWorkPolicy(
                listOf(ModelDownloadManager.ExistingWorkSnapshot(WorkInfo.State.BLOCKED, NetworkType.CONNECTED)),
                NetworkType.UNMETERED
            )
        )

        // Terminal or empty -> REPLACE
        assertEquals(
            ExistingWorkPolicy.REPLACE,
            ModelDownloadManager.resolveWorkPolicy(emptyList(), NetworkType.UNMETERED)
        )
        assertEquals(
            ExistingWorkPolicy.REPLACE,
            ModelDownloadManager.resolveWorkPolicy(
                listOf(ModelDownloadManager.ExistingWorkSnapshot(WorkInfo.State.FAILED, NetworkType.UNMETERED)),
                NetworkType.UNMETERED
            )
        )
    }

    @Test
    fun twoConcurrentInstallRequestsForSameModelExecuteOnlyOnce() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val modelId = "vosk_es"
        val destDir = ModelDownloadManager.getModelDirectory(context, modelId)
        destDir.deleteRecursively()
        destDir.mkdirs()

        try {
            val partFile = File(destDir, "$modelId.download.part")
            val sha = createLargeZipArchive(partFile, "vosk-model-small-es-0.42", entriesCount = 4, bytesPerEntry = 4096)
            val model = SpeechModel(
                id = modelId,
                name = "Vosk Test",
                category = "STT",
                url = "https://example.com/vosk.zip",
                sizeBytes = partFile.length(),
                sha256 = sha,
                type = "zip",
                description = "test"
            )

            val installRuns = AtomicInteger(0)
            val first = async(Dispatchers.IO) {
                ModelDownloadWorker.installFromArchiveLocked(
                    model = model,
                    partFile = partFile,
                    destDir = destDir,
                    isAlreadyInstalled = { ModelDownloadManager.isModelDownloaded(context, modelId) },
                    onPhaseInstalling = {
                        installRuns.incrementAndGet()
                        delay(150)
                    }
                )
            }
            val second = async(Dispatchers.IO) {
                ModelDownloadWorker.installFromArchiveLocked(
                    model = model,
                    partFile = partFile,
                    destDir = destDir,
                    isAlreadyInstalled = { ModelDownloadManager.isModelDownloaded(context, modelId) },
                    onPhaseInstalling = {
                        installRuns.incrementAndGet()
                    }
                )
            }

            assertTrue(first.await())
            assertTrue(second.await())
            assertEquals("Only ONE installation must execute under per-model mutex", 1, installRuns.get())
            assertTrue(ModelDownloadManager.isModelDownloaded(context, modelId))
            assertFalse(".part file must be removed after atomic marker commit", partFile.exists())
        } finally {
            destDir.deleteRecursively()
        }
    }

    @Test
    fun cancellationDuringExtractionStopsPromptlyAndLeavesModelUninstalledThenResumesCleanly() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val modelId = "vosk_es"
        val destDir = ModelDownloadManager.getModelDirectory(context, modelId)
        destDir.deleteRecursively()
        destDir.mkdirs()

        try {
            val partFile = File(destDir, "$modelId.download.part")
            val sha = createLargeZipArchive(partFile, "vosk-model-small-es-0.42", entriesCount = 12, bytesPerEntry = 65536)
            val model = SpeechModel(
                id = modelId,
                name = "Vosk Test",
                category = "STT",
                url = "https://example.com/vosk.zip",
                sizeBytes = partFile.length(),
                sha256 = sha,
                type = "zip",
                description = "test"
            )

            // 1. Cancel mid-decompression
            val checks = AtomicInteger(0)
            var caughtCancellation = false
            try {
                ModelDownloadWorker.installFromArchiveLocked(
                    model = model,
                    partFile = partFile,
                    destDir = destDir,
                    isAlreadyInstalled = { ModelDownloadManager.isModelDownloaded(context, modelId) },
                    isCancelled = { checks.incrementAndGet() >= 5 }
                )
            } catch (_: CancellationException) {
                caughtCancellation = true
            }

            assertTrue("Cancellation during extraction must rethrow CancellationException", caughtCancellation)
            assertFalse("Cancelled model must NOT be marked installed", ModelDownloadManager.isModelDownloaded(context, modelId))
            assertTrue("Valid .part file must be preserved for clean resume", partFile.exists())
            assertTrue(
                "No extract_tmp_* folder should remain after cancelled install",
                destDir.listFiles().orEmpty().none { it.name.startsWith("extract_tmp_") }
            )

            // 2. Resume cleanly afterwards using preserved .part
            val resumedOk = ModelDownloadWorker.installFromArchiveLocked(
                model = model,
                partFile = partFile,
                destDir = destDir,
                isAlreadyInstalled = { ModelDownloadManager.isModelDownloaded(context, modelId) },
                isCancelled = { false }
            )
            assertTrue("Resumed install must succeed", resumedOk)
            assertTrue("Resumed model must be marked installed", ModelDownloadManager.isModelDownloaded(context, modelId))
            assertFalse("Resumed install must remove .part after commit", partFile.exists())
            assertTrue(File(destDir, "vosk-model-small-es-0.42/am/chunk_0.bin").exists())
        } finally {
            destDir.deleteRecursively()
        }
    }

    @Test
    fun tarBz2ExtractionChecksCancellationOnEveryChunk() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val tempRoot = File(context.cacheDir, "tar_cancel_test").apply {
            deleteRecursively()
            mkdirs()
        }
        try {
            val archive = File(tempRoot, "sample.tar.bz2")
            createTarBz2Archive(archive, "sample_model", entriesCount = 8, bytesPerEntry = 65536)
            val extractDir = File(tempRoot, "out").apply { mkdirs() }

            val checks = AtomicInteger(0)
            var cancelled = false
            try {
                ModelDownloadWorker.untarBz2Safely(
                    tarBz2File = archive,
                    destinationDir = extractDir,
                    isCancelled = { checks.incrementAndGet() >= 4 }
                )
            } catch (_: CancellationException) {
                cancelled = true
            }
            assertTrue("untarBz2Safely must throw CancellationException when cancelled mid-stream", cancelled)
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun alreadyInstalledLegacyModelRemainsValidAndIsNotReextracted() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val modelId = "vosk_en"
        val destDir = ModelDownloadManager.getModelDirectory(context, modelId)
        destDir.deleteRecursively()
        destDir.mkdirs()

        try {
            val legacyModelDir = File(destDir, "vosk-model-small-en-us-0.15/am").apply { mkdirs() }
            val legacyFile = File(legacyModelDir, "final.mdl").apply { writeText("existing-legacy-model") }
            val marker = File(destDir, "installed.json").apply {
                writeText(
                    JSONObject().apply {
                        put("id", modelId)
                        put("name", "Vosk Legacy")
                        put("category", "STT")
                        put("sha256", "legacy_sha")
                        put("sizeBytes", 1234L)
                        put("installedAt", 1700000000000L)
                        put("type", "zip")
                        put("extractedDir", "vosk-model-small-en-us-0.15")
                    }.toString()
                )
            }

            assertTrue(ModelDownloadManager.isModelDownloaded(context, modelId))

            val phaseCalled = AtomicInteger(0)
            val dummyPart = File(destDir, "$modelId.download.part").apply { writeText("unused") }
            val model = SpeechModel(
                id = modelId,
                name = "Vosk Legacy",
                category = "STT",
                url = "https://example.com/vosk_en.zip",
                sizeBytes = 1234L,
                sha256 = "different_sha",
                type = "zip",
                description = "legacy"
            )

            val result = ModelDownloadWorker.installFromArchiveLocked(
                model = model,
                partFile = dummyPart,
                destDir = destDir,
                isAlreadyInstalled = { ModelDownloadManager.isModelDownloaded(context, modelId) },
                onPhaseInstalling = { phaseCalled.incrementAndGet() }
            )

            assertTrue(result)
            assertEquals("Already-installed legacy model must NOT be re-extracted", 0, phaseCalled.get())
            assertTrue(marker.exists())
            assertEquals("existing-legacy-model", legacyFile.readText())
        } finally {
            destDir.deleteRecursively()
        }
    }

    @Test
    fun progressAndNoticeLabelsDistinguishDownloadingPercentFromInstalling() {
        val downloadingEs = ModelDownloadManager.formatDownloadProgressLabel(
            ModelState(DownloadStatus.DOWNLOADING, progress = 0.42f, downloadedBytes = 42, totalBytes = 100),
            "es"
        )
        val downloadingEn = ModelDownloadManager.formatDownloadProgressLabel(
            ModelState(DownloadStatus.DOWNLOADING, progress = 0.42f, downloadedBytes = 42, totalBytes = 100),
            "en"
        )
        val installingEs = ModelDownloadManager.formatDownloadProgressLabel(
            ModelState(DownloadStatus.INSTALLING, progress = 1f, downloadedBytes = 100, totalBytes = 100),
            "es"
        )
        val installingEn = ModelDownloadManager.formatDownloadProgressLabel(
            ModelState(DownloadStatus.INSTALLING, progress = 1f, downloadedBytes = 100, totalBytes = 100),
            "en"
        )

        assertEquals("Descargando... 42 %", downloadingEs)
        assertEquals("Downloading... 42%", downloadingEn)
        assertEquals("Instalando...", installingEs)
        assertEquals("Installing...", installingEn)
        assertEquals(
            "Mantén Robin abierta hasta que termine; algunos teléfonos pausan la descarga en segundo plano",
            ModelDownloadManager.backgroundDownloadNotice("es")
        )
        assertEquals(
            "Keep Robin open until it finishes; some phones pause downloads in the background",
            ModelDownloadManager.backgroundDownloadNotice("en")
        )
    }

    @Test
    fun settingsScreenInEnglishHasNoSpanishStrings() {
        runBlocking {
            testDataStore.repository.setUiLanguage("en")
        }
        val settingsViewModel = SettingsViewModel(app)
        vmStore.put("settings", settingsViewModel)

        composeTestRule.setContent {
            MyApplicationTheme {
                SettingsScreen(viewModel = settingsViewModel, onBack = {})
            }
        }
        composeTestRule.waitForIdle()

        // Confirm English strings are shown
        composeTestRule.onNodeWithText("Save history from keyboard & widget").assertIsDisplayed()
        composeTestRule.onNodeWithText("History limit (Auto-cleanup)").assertIsDisplayed()
        composeTestRule.onNodeWithText("Encrypted Credentials (Android Keystore)").performScrollTo().assertIsDisplayed()
        composeTestRule.onNodeWithText("Test Whisper connection").performScrollTo().assertIsDisplayed()
        composeTestRule.onNodeWithText("On-Demand Models (Storage:", substring = true).performScrollTo().assertIsDisplayed()
        composeTestRule.onNodeWithText("Download on Wi-Fi only").performScrollTo().assertIsDisplayed()

        // Confirm NO Spanish strings remain in Settings when uiLanguage == "en"
        val forbiddenSpanish = listOf(
            "Atrás",
            "Guardar historial desde teclado y widget",
            "Registra lo dictado",
            "Límite de historial",
            "Elementos máximos conservados",
            "Credenciales Cifradas",
            "Probando...",
            "Probar conexión Whisper",
            "Modelos On-Demand",
            "Almacenamiento:",
            "Descargar solo por Wi-Fi",
            "Descargando...",
            "Instalando...",
            "Esperando Wi-Fi",
            "En cola",
            "No descargado",
            "Instalado",
            "Borrar",
            "Descargar",
            "Language / Idioma"
        )
        forbiddenSpanish.forEach { spanishText ->
            val count = composeTestRule.onAllNodesWithText(spanishText, substring = true).fetchSemanticsNodes().size
            assertEquals(
                "Found leftover Spanish text '$spanishText' in SettingsScreen while uiLanguage='en'",
                0,
                count
            )
        }
    }
}
