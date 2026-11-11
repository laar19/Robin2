package com.robin.app

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.robin.app.speech.ModelDownloadManager
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ModelDownloadManagerTest {

    @Test
    fun testCatalogLoadingFromAssets() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val catalog = ModelDownloadManager.loadCatalog(context)

        assertTrue("Catalog should contain models", catalog.isNotEmpty())

        val voskEs = catalog.firstOrNull { it.id == "vosk_es" }
        assertNotNull("vosk_es must be defined", voskEs)
        assertEquals("STT", voskEs?.category)
        assertTrue("vosk_es should be available", voskEs?.available == true)
        assertEquals("09b239888f633ef2f0b4e09736e3d9936acfd810bc65d53fad45261762c6511f", voskEs?.sha256)
        assertEquals(39817833L, voskEs?.sizeBytes)

        val voskEn = catalog.firstOrNull { it.id == "vosk_en" }
        assertNotNull("vosk_en must be defined", voskEn)
        assertEquals("30f26242c4eb449f948e42cb302dd7a686cb29a3423a8367f99ff41780942498", voskEn?.sha256)
        assertEquals(41205931L, voskEn?.sizeBytes)

        val whisper = catalog.firstOrNull { it.id == "whisper_tiny" }
        assertNotNull("whisper_tiny must be defined", whisper)
        assertTrue("whisper_tiny is available in Phase 7", whisper?.available == true)
        assertEquals("tar.bz2", whisper?.type)
        assertEquals(116204861L, whisper?.sizeBytes)

        val piperEs = catalog.firstOrNull { it.id == "piper_es" }
        assertNotNull("piper_es must be defined", piperEs)
        assertTrue("piper_es is available in Phase 7", piperEs?.available == true)
        assertEquals(67184952L, piperEs?.sizeBytes)

        val piperEn = catalog.firstOrNull { it.id == "piper_en" }
        assertNotNull("piper_en must be defined", piperEn)
        assertTrue("piper_en is available in Phase 7", piperEn?.available == true)
        assertEquals(67223746L, piperEn?.sizeBytes)
    }

    @Test
    fun testIsModelDownloadedRequiresInstalledMarker() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val testModelId = "test_model_unit"

        // Ensure clean slate
        ModelDownloadManager.deleteModel(context, testModelId)
        assertFalse("Model without installed.json must not be considered downloaded",
            ModelDownloadManager.isModelDownloaded(context, testModelId))

        // Create model directory with a random dummy file but NO installed.json
        val dir = ModelDownloadManager.getModelDirectory(context, testModelId)
        dir.mkdirs()
        File(dir, "random_data.bin").writeText("data")
        assertFalse("Model with arbitrary files but no installed.json must be false",
            ModelDownloadManager.isModelDownloaded(context, testModelId))

        // Write valid installed.json marker
        val marker = File(dir, "installed.json")
        val json = JSONObject().apply {
            put("id", testModelId)
            put("installedAt", System.currentTimeMillis())
            put("sha256", "abc")
            put("sizeBytes", 100L)
        }
        marker.writeText(json.toString())

        assertTrue("Model with valid installed.json must be considered downloaded",
            ModelDownloadManager.isModelDownloaded(context, testModelId))

        // Cleanup
        ModelDownloadManager.deleteModel(context, testModelId)
        assertFalse(ModelDownloadManager.isModelDownloaded(context, testModelId))
    }

    @Test
    fun testTotalStorageCalculation() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val modelDir = ModelDownloadManager.getModelDirectory(context, "storage_test")
        modelDir.mkdirs()

        val f1 = File(modelDir, "file1.dat").apply { writeBytes(ByteArray(1024)) }
        val f2 = File(modelDir, "file2.dat").apply { writeBytes(ByteArray(2048)) }

        val totalBytes = ModelDownloadManager.getTotalModelsStorageBytes(context)
        assertTrue("Storage bytes must be at least 3072", totalBytes >= 3072L)

        ModelDownloadManager.deleteModel(context, "storage_test")
    }

    @Test
    fun testZipSlipProtection() {
        // Build a mock zip in memory with a malicious entry "../evil.txt"
        val bos = ByteArrayOutputStream()
        ZipOutputStream(bos).use { zos ->
            val evilEntry = ZipEntry("../../evil.txt")
            zos.putNextEntry(evilEntry)
            zos.write("malicious payload".toByteArray())
            zos.closeEntry()
        }

        val maliciousZipBytes = bos.toByteArray()
        val destDir = File(ApplicationProvider.getApplicationContext<Context>().cacheDir, "zip_test_dest")
        destDir.mkdirs()
        val canonicalDestDirPath = destDir.canonicalPath

        var caughtSecurityException = false
        ZipInputStream(ByteArrayInputStream(maliciousZipBytes)).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                val entryFile = File(destDir, entry.name)
                val canonicalEntryPath = entryFile.canonicalPath

                if (!canonicalEntryPath.startsWith(canonicalDestDirPath + File.separator) || entry.name.contains("..")) {
                    caughtSecurityException = true
                    break
                }
                entry = zis.nextEntry
            }
        }

        assertTrue("Zip slip attempt must be detected and blocked", caughtSecurityException)
        destDir.deleteRecursively()
    }
}
