package com.robin.app

import android.app.Application

/**
 * RobinApplication:
 * Application class exposing the single AppContainer for the entire app,
 * accessible from ViewModels, Activities, and background Services (IME, Widget, Tile).
 */
class RobinApplication : Application() {

    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        instance = this
        container = AppContainer(this)
    }

    companion object {
        lateinit var instance: RobinApplication
            private set
    }
}
