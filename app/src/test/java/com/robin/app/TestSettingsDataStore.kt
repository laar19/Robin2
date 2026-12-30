package com.robin.app

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import com.robin.app.data.SettingsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import java.util.UUID

/**
 * Isolated per-test DataStore backed by a unique temporary file and its own CoroutineScope.
 * Always call [close] in @After (after clearing ViewModels/services) so the scope is
 * cancelled and joined BEFORE deleting the temporary file.
 */
class TestSettingsDataStore {
    private val tempDir: File = Files.createTempDirectory("robin-test-ds-").toFile()
    private val dsFile: File = File(tempDir, "settings_${UUID.randomUUID()}.preferences_pb")
    val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val dataStore: DataStore<Preferences> = PreferenceDataStoreFactory.create(
        scope = scope,
        produceFile = { dsFile }
    )

    val repository: SettingsRepository = SettingsRepository(dataStore)

    @Volatile
    private var closed = false

    fun close() {
        if (closed) return
        closed = true
        runBlocking {
            scope.coroutineContext[Job]?.cancelAndJoin()
        }
        tempDir.deleteRecursively()
    }
}
