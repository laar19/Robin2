package com.robin.app

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.robin.app.speech.MemoryUtils
import com.robin.app.tts.PiperEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class PiperEngineTest {

    @Test
    fun testCacheKeyDeterministic() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val engine = PiperEngine(context)

        val key1 = engine.calculateCacheKey("Hola Robin", "piper_es", 1.0f)
        val key2 = engine.calculateCacheKey("Hola Robin", "piper_es", 1.0f)
        val keyDiffSpeed = engine.calculateCacheKey("Hola Robin", "piper_es", 1.2f)
        val keyDiffVoice = engine.calculateCacheKey("Hola Robin", "piper_en", 1.0f)
        val keyDiffText = engine.calculateCacheKey("Adiós Robin", "piper_es", 1.0f)

        assertEquals("Same parameters must produce identical cache key", key1, key2)
        assertEquals(64, key1.length) // SHA-256 hex string is 64 chars
        assertNotEquals("Different speed must produce different key", key1, keyDiffSpeed)
        assertNotEquals("Different voice must produce different key", key1, keyDiffVoice)
        assertNotEquals("Different text must produce different key", key1, keyDiffText)
    }

    @Test
    fun testLruCacheEviction() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val engine = PiperEngine(context)
        val cacheDir = File(context.cacheDir, "piper_cache").apply { mkdirs() }

        // Clean cache dir first
        cacheDir.listFiles()?.forEach { it.delete() }

        // Create 3 dummy files: oldest, middle, newest
        val fOld = File(cacheDir, "old.wav").apply {
            writeBytes(ByteArray(1024))
            setLastModified(1000L)
        }
        val fMid = File(cacheDir, "mid.wav").apply {
            writeBytes(ByteArray(1024))
            setLastModified(2000L)
        }
        val fNew = File(cacheDir, "new.wav").apply {
            writeBytes(ByteArray(1024))
            setLastModified(3000L)
        }

        // Limit to 2048 bytes (fOld should be deleted)
        engine.enforceLruCacheLimit(2048L)

        assertFalse("Oldest file must be evicted", fOld.exists())
        assertTrue("Middle file should remain", fMid.exists())
        assertTrue("Newest file should remain", fNew.exists())

        // Cleanup
        cacheDir.deleteRecursively()
    }

    @Test
    fun testMemoryUtilsCheck() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val mem = MemoryUtils.checkMemory(context)

        assertNotNull(mem)
        assertTrue("Available RAM should be > 0", mem.availableRamMb > 0)
        assertTrue("Total RAM should be > 0", mem.totalRamMb > 0)
    }

    @Test
    fun testModelIdResolutionForLanguages() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val engine = PiperEngine(context)

        assertEquals("piper_es", engine.getModelIdForLanguage("es"))
        assertEquals("piper_es", engine.getModelIdForLanguage("ES"))
        assertEquals("piper_en", engine.getModelIdForLanguage("en"))
        assertEquals("piper_en", engine.getModelIdForLanguage("EN"))
        assertEquals("piper_es", engine.getModelIdForLanguage("pt")) // defaults to es
    }
}
