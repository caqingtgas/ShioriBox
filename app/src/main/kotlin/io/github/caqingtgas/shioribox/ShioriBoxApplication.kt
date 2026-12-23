package io.github.caqingtgas.shioribox

import android.app.Application
import io.github.caqingtgas.shioribox.data.AppPreferences
import io.github.caqingtgas.shioribox.data.GameLibraryRepository
import io.github.caqingtgas.shioribox.data.ShioriDatabase
import io.github.caqingtgas.shioribox.diag.AppCrashTracker
import io.github.caqingtgas.shioribox.diag.TelemetryCoordinator
import io.github.caqingtgas.shioribox.runtime.ShioriLaunchOrchestrator
import io.github.caqingtgas.shioribox.runtime.ShioriRuntimeManager

class ShioriBoxApplication : Application() {
    lateinit var database: ShioriDatabase
        private set
    lateinit var preferences: AppPreferences
        private set
    lateinit var runtimeManager: ShioriRuntimeManager
        private set
    lateinit var launchOrchestrator: ShioriLaunchOrchestrator
        private set
    lateinit var repository: GameLibraryRepository
        private set
    lateinit var telemetryCoordinator: TelemetryCoordinator
        private set

    override fun onCreate() {
        super.onCreate()
        AppCrashTracker.install(this)
        database = ShioriDatabase.getInstance(this)
        preferences = AppPreferences(this)
        runtimeManager = ShioriRuntimeManager(this)
        launchOrchestrator = ShioriLaunchOrchestrator(this, runtimeManager)
        repository = GameLibraryRepository(this, database.gameDao(), runtimeManager)
        telemetryCoordinator = TelemetryCoordinator(this, preferences, runtimeManager, repository)
        telemetryCoordinator.onAppStartup()
    }
}
