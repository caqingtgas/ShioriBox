package io.github.caqingtgas.shioribox

import android.app.Application
import io.github.caqingtgas.shioribox.core.rules.HotfixRulesStore
import io.github.caqingtgas.shioribox.data.AppPreferences
import io.github.caqingtgas.shioribox.data.GameLibraryRepository
import io.github.caqingtgas.shioribox.data.ShioriDatabase
import io.github.caqingtgas.shioribox.diag.AppCrashTracker
import io.github.caqingtgas.shioribox.diag.TelemetryCoordinator
import io.github.caqingtgas.shioribox.rules.HotfixRulesSyncer
import io.github.caqingtgas.shioribox.runtime.ShioriLaunchOrchestrator
import io.github.caqingtgas.shioribox.runtime.ShioriRuntimeManager
import io.github.caqingtgas.shioribox.update.AppUpdateChecker
import io.github.caqingtgas.shioribox.update.AppUpdateDownloader
import io.github.caqingtgas.shioribox.update.AppUpdateInstaller
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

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
    lateinit var hotfixRulesStore: HotfixRulesStore
        private set
    lateinit var hotfixRulesSyncer: HotfixRulesSyncer
        private set
    lateinit var appUpdateChecker: AppUpdateChecker
        private set
    lateinit var appUpdateDownloader: AppUpdateDownloader
        private set

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val startupHealthy = AtomicBoolean(false)
    @Volatile
    private var bootRulesVersion: Long? = null

    override fun onCreate() {
        super.onCreate()
        hotfixRulesStore = HotfixRulesStore(File(filesDir, "rules"), BuildConfig.VERSION_CODE)
        hotfixRulesSyncer = HotfixRulesSyncer(hotfixRulesStore)
        AppCrashTracker.install(
            context = this,
            isTelemetryActive = { AppPreferences.isTelemetryPairedAndEnabled(this) },
            onUncaughtCrash = {
                if (!startupHealthy.get()) {
                    runCatching { hotfixRulesSyncer.recordBootCrash(bootRulesVersion) }
                }
            },
        )
        bootRulesVersion = runCatching {
            hotfixRulesSyncer.initializeFromDisk().activeBundle?.rulesVersion
        }.getOrNull()

        database = ShioriDatabase.getInstance(this)
        preferences = AppPreferences(this)
        runtimeManager = ShioriRuntimeManager(this)
        launchOrchestrator = ShioriLaunchOrchestrator(this, runtimeManager)
        repository = GameLibraryRepository(this, database.gameDao(), runtimeManager, hotfixRulesStore)
        telemetryCoordinator = TelemetryCoordinator(this, preferences, runtimeManager, repository)
        appUpdateChecker = AppUpdateChecker(this)
        appUpdateDownloader = AppUpdateDownloader()
        telemetryCoordinator.onAppStartup()

        appScope.launch {
            runCatching {
                appUpdateDownloader.cleanupStaleUpdates(
                    cacheDir = cacheDir,
                    currentVersionCode = BuildConfig.VERSION_CODE,
                    archiveVersionReader = { apk -> AppUpdateInstaller.readArchiveVersionCode(this@ShioriBoxApplication, apk) },
                )
            }
        }
    }

    fun markStartupHealthy() {
        if (startupHealthy.compareAndSet(false, true)) {
            val rulesVersion = bootRulesVersion
            appScope.launch {
                runCatching { hotfixRulesSyncer.markBootHealthy(rulesVersion) }
            }
        }
    }
}
