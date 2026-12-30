package com.robin.app

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.robin.app.audio.RecordingsCleanup
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class RecordingsCleanupTest {

    private lateinit var cacheDir: File
    private lateinit var recordingsDir: File
    private lateinit var filesDir: File

    @Before
    fun setup() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        cacheDir = File(app.cacheDir, "cleanup_test_cache").apply {
            deleteRecursively()
            mkdirs()
        }
        recordingsDir = RecordingsCleanup.recordingsDir(cacheDir).apply { mkdirs() }
        filesDir = File(app.filesDir, "cleanup_test_files").apply {
            deleteRecursively()
            mkdirs()
        }
    }

    @After
    fun teardown() {
        cacheDir.deleteRecursively()
        filesDir.deleteRecursively()
    }

    @Test
    fun testCleanupDeletesOldWavsPreservesRecentPendingAndOutsideFiles() {
        val now = 1_700_000_000_000L
        val olderThan24h = now - (25L * 60L * 60L * 1000L)
        val newerThan24h = now - (2L * 60L * 60L * 1000L)

        val oldWav = File(recordingsDir, "old.wav").apply {
            writeBytes(ByteArray(64))
            setLastModified(olderThan24h)
        }
        val oldPendingWav = File(recordingsDir, "pending_old.wav").apply {
            writeBytes(ByteArray(64))
            setLastModified(olderThan24h)
        }
        val recentWav = File(recordingsDir, "recent.wav").apply {
            writeBytes(ByteArray(64))
            setLastModified(newerThan24h)
        }
        val outsideCacheWav = File(cacheDir, "outside_cache.wav").apply {
            writeBytes(ByteArray(64))
            setLastModified(olderThan24h)
        }
        val outsideFilesWav = File(filesDir, "outside_files.wav").apply {
            writeBytes(ByteArray(64))
            setLastModified(olderThan24h)
        }

        val deletedCount = RecordingsCleanup.cleanupOldRecordings(
            cacheDir = cacheDir,
            nowMs = now,
            protectedFiles = setOf(oldPendingWav)
        )

        assertEquals(1, deletedCount)
        assertFalse("Old unprotected WAV inside recordings must be deleted", oldWav.exists())
        assertTrue("Protected pending WAV must be preserved even if >24h", oldPendingWav.exists())
        assertTrue("Recent (<24h) WAV must be preserved", recentWav.exists())
        assertTrue("WAV directly in cacheDir outside recordings must NOT be deleted", outsideCacheWav.exists())
        assertTrue("WAV in filesDir must NOT be deleted", outsideFilesWav.exists())
    }

    @Test
    fun testDeleteTranscribedWavStrictlyScopedToRecordingsAndPreservesPending() {
        val managedWav = File(recordingsDir, "done.wav").apply { writeBytes(ByteArray(32)) }
        val pendingWav = File(recordingsDir, "retry.wav").apply { writeBytes(ByteArray(32)) }
        val outsideWav = File(cacheDir, "outside.wav").apply { writeBytes(ByteArray(32)) }
        val traversalOutside = File(recordingsDir, "../outside.wav")

        // Pending file is never deleted
        assertFalse(RecordingsCleanup.deleteTranscribedWavIfManaged(cacheDir, pendingWav, pendingWav))
        assertTrue(pendingWav.exists())

        // Files outside cacheDir/recordings are never deleted (even via ../)
        assertFalse(RecordingsCleanup.deleteTranscribedWavIfManaged(cacheDir, outsideWav, null))
        assertFalse(RecordingsCleanup.deleteTranscribedWavIfManaged(cacheDir, traversalOutside, null))
        assertTrue(outsideWav.exists())

        // Transcribed WAV inside cacheDir/recordings is deleted
        assertTrue(RecordingsCleanup.deleteTranscribedWavIfManaged(cacheDir, managedWav, pendingWav))
        assertFalse(managedWav.exists())
    }

    @Test
    fun testMaliciousAndLongFilenamesSanitizedInsideRecordingsDir() {
        val maliciousNames = listOf(
            "primary:Download/../../evil/secret.mp4",
            "../../../etc/passwd",
            "..\\..\\windows\\system32\\very_long_${"x".repeat(250)}.opus",
            "////",
            ""
        )

        for (raw in maliciousNames) {
            val resolved = RecordingsCleanup.createSafeTempImportFile(
                cacheDir = cacheDir,
                prefix = "imported_source_12345_",
                rawFilename = raw
            )

            assertEquals(recordingsDir.canonicalFile, resolved.canonicalFile.parentFile)
            assertFalse("Filename must not contain '/'", resolved.name.contains('/'))
            assertFalse("Filename must not contain '\\'", resolved.name.contains('\\'))
            assertFalse("Filename must not contain '..'", resolved.name.contains(".."))
            assertTrue("Filename length must be bounded (was ${resolved.name.length})", resolved.name.length <= 80)
        }
    }
}
