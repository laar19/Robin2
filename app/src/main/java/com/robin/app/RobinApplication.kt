package com.robin.app

import android.app.Application
import com.robin.app.audio.RecordingsCleanup
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * RobinApplication:
 * Application class exposing the single AppContainer for the entire app,
 * accessible from ViewModels, Activities, and background Services (IME, Widget, Tile).
 */
class RobinApplication : Application() {

    lateinit var container: AppContainer
        private set

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        instance = this
        container = AppContainer(this)
        appScope.launch {
            RecordingsCleanup.cleanupOldRecordings(cacheDir)
        }
    }

    internal fun replaceContainerForTest(newContainer: AppContainer): AppContainer {
        val previous = container
        container = newContainer
        return previous
    }

    companion object {
        lateinit var instance: RobinApplication
            private set
    }
}
