package io.github.caqingtgas.shioribox.diag

import android.content.Context
import io.github.caqingtgas.shioribox.data.AppPreferences
import io.github.caqingtgas.shioribox.data.GameEntryEntity
import io.github.caqingtgas.shioribox.data.GameLibraryRepository
import io.github.caqingtgas.shioribox.data.prefixFor
import io.github.caqingtgas.shioribox.runtime.ActiveVnSession
import io.github.caqingtgas.shioribox.runtime.LauncherLogger
import io.github.caqingtgas.shioribox.runtime.ShioriRuntimeManager
import io.github.caqingtgas.shioribox.runtime.VnSessionOutcome
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class TelemetryCoordinator(
    context: Context,
    private val preferences: AppPreferences,
    private val runtimeManager: ShioriRuntimeManager,
    private val repository: GameLibraryRepository,
) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val queueStore = TelemetryQueueStore(File(appContext.filesDir, "telemetry_queue"))
    private val uploader = TelemetryUploader()
    private val drain = TelemetryDrain(scope, preferences, queueStore, uploader)
    private val pairing = TelemetryPairing(appContext, scope, preferences, queueStore, drain)
    private val collector = TelemetryCollector(preferences, runtimeManager, repository, queueStore)
    val queueStatus: StateFlow<TelemetryQueueStatus> = drain.queueStatus

    fun onAppStartup() {
        val cfg = preferences.telemetryConfig.value
        if (!pairing.subscribeIfActive()) return
        val anchor = SessionTelemetryAnchor.capture(cfg, prefixDir = null)
        scope.launch {
            if (!anchor.matches(preferences.telemetryConfig.value)) return@launch
            val report = runCatching {
                AppCrashTracker.peekPendingCrashReport(
                    context = appContext,
                    telemetryActive = true,
                    minAllowedTimestampMs = cfg.pairedAtEpochMs,
                )
            }.getOrNull()
            if (report != null) {
                runCatching {
                    if (collector.enqueueCrashBundle(report, anchor)) {
                        AppCrashTracker.acknowledgePendingCrashReport(appContext, report)
                    }
                }.onFailure { logFailure("pending crash", it) }
            }
            drain.drainAutomatically()
        }
    }

    suspend fun applyVerifiedPairing(
        endpointUrl: String,
        bearerToken: String,
        enableAfterApply: Boolean,
        nowEpochMs: Long = System.currentTimeMillis(),
    ) = pairing.applyVerifiedPairing(endpointUrl, bearerToken, enableAfterApply, nowEpochMs)

    fun holdExistingQueueForManualOnly() = drain.holdExistingQueueForManualOnly()
    fun setTelemetryEnabled(enabled: Boolean) {
        try {
            preferences.setTelemetryEnabled(enabled)
        } finally {
            onAutoUploadPreferenceChanged()
        }
    }

    fun onAutoUploadPreferenceChanged() = pairing.onAutoUploadPreferenceChanged()
    suspend fun unpairAndClearAll() = pairing.unpairAndClearAll()

    /** Capture once on IO, before starting either runtime. Retain even an inactive anchor. */
    fun captureSessionAnchor(game: GameEntryEntity, prefixDir: File? = null): SessionTelemetryAnchor {
        val config = preferences.telemetryConfig.value
        if (!config.isActive) return SessionTelemetryAnchor.capture(config, null)
        val home = prefixDir ?: if (game.isWebEntry()) null else runtimeManager.prefixFor(game)
        return SessionTelemetryAnchor.capture(config, home, repository.resolveEffectiveGameDir(game))
    }

    /** The old activity passes only a registry baseline. Bind it to the same launch authorization. */
    fun captureRegistryBaseline(): RegistryBaselineSnapshot? {
        val game = repository.lastWindowsLaunch ?: return null
        val config = preferences.telemetryConfig.value
        if (!config.isActive) return null
        val anchor = SessionTelemetryAnchor.capture(config, runtimeManager.prefixFor(game))
        return anchor.regBaseline?.copy(
            pairingGeneration = anchor.pairingGeneration,
            targetOrigin = anchor.targetOrigin,
            prefixDir = anchor.prefixDir,
        )
    }

    fun enqueueSessionExitAsync(
        game: GameEntryEntity?,
        outcome: VnSessionOutcome,
        regBaseline: RegistryBaselineSnapshot? = null,
        anchor: SessionTelemetryAnchor? = SessionTelemetryAnchor.fromBaseline(regBaseline),
    ) {
        if (anchor == null || !anchor.matches(preferences.telemetryConfig.value)) return
        scope.launch {
            runCatching {
                if (collector.collectExit(game, outcome, anchor) != null) {
                    drain.refreshStatus()
                    drain.drainAutomatically()
                }
            }.onFailure { logFailure("session exit", it) }
        }
    }

    suspend fun submitManualCapsuleReport(
        game: GameEntryEntity?,
        session: ActiveVnSession?,
        tags: Set<ReportPhenomenonTag>,
        note: String,
        regBaseline: RegistryBaselineSnapshot? = null,
        anchor: SessionTelemetryAnchor? = SessionTelemetryAnchor.fromBaseline(regBaseline),
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            check(preferences.telemetryConfig.value.isActive) { "请先在设置页完成远程诊断配对并开启回传" }
            check(anchor != null && anchor.matches(preferences.telemetryConfig.value)) {
                "本局开始时的诊断授权与当前配对不一致，请重新进入游戏"
            }
            val bundleId = collector.collectManual(game, session, tags, note, anchor)
                ?: error("诊断配对已变更或暂停，本次上报已取消")
            drain.refreshStatus()
            drain.sendManualBundle(bundleId, anchor)
        }
    }

    suspend fun submitAppStatusReport(
        selectedGame: GameEntryEntity? = null,
        note: String = "",
    ): Result<String> {
        // Pin the destination at the click, before dispatching collection to IO.
        val config = preferences.telemetryConfig.value
        if (!config.isConfigured) return Result.failure(IllegalStateException("请先在设置页完成远程诊断配对"))
        val anchor = SessionTelemetryAnchor.captureAppStatus(config)
        return withContext(Dispatchers.IO) {
            runCatching {
                val bundleId = collector.collectAppStatus(selectedGame, note, anchor)
                    ?: error("诊断配对已变更或解除，本次上报已取消")
                drain.refreshStatus()
                val result = drain.sendManualBundle(bundleId, anchor, TRIGGER_APP_STATUS)
                check(anchor.matches(preferences.telemetryConfig.value, TRIGGER_APP_STATUS)) {
                    "诊断配对已变更或解除，本次上报已取消"
                }
                result
            }
        }
    }

    suspend fun testConnection(endpointUrl: String): HealthCheckResult = withContext(Dispatchers.IO) {
        uploader.healthCheck(endpointUrl)
    }

    suspend fun flushQueueNow(): String = drain.flushQueueNow()
    suspend fun clearQueue(): Int = drain.clearQueue()

    private fun logFailure(trigger: String, error: Throwable) {
        LauncherLogger.error(runtimeManager.getLogsDir(), "Telemetry", "Failed to collect $trigger diagnostics", error)
    }

    internal class NetworkSubscriptionGate(
        private val onRegister: () -> Boolean,
        private val onUnregister: () -> Unit,
    ) {
        private val lock = Any()
        private var registered = false

        val isRegistered: Boolean
            get() = synchronized(lock) { registered }

        fun ensureRegistered(): Boolean = synchronized(lock) {
            if (registered) return@synchronized false
            val ok = onRegister()
            if (ok) {
                registered = true
            }
            ok
        }

        fun ensureUnregistered(): Boolean = synchronized(lock) {
            if (!registered) return@synchronized false
            registered = false
            onUnregister()
            true
        }
    }

    companion object {
        internal fun drainQueueLockedCore(
            queueStore: TelemetryQueueStore,
            uploader: TelemetryUploader,
            readLiveConfig: () -> TelemetryConfig,
            ignoreBackoff: Boolean,
            requireAutoEnabled: Boolean,
            consumePendingAgain: () -> Boolean = { false },
            onProgress: () -> Unit = {},
            onBeforeItemRecheck: (QueuedTelemetryItem) -> Unit = {},
            isConfigValid: (TelemetryConfig) -> Boolean = { it.isConfigured },
            pinnedManualGeneration: Long? = null,
            pinnedManualOrigin: String? = null,
        ) = TelemetryDrain.drainQueueLockedCore(
            queueStore, uploader, readLiveConfig, ignoreBackoff, requireAutoEnabled,
            consumePendingAgain, onProgress, onBeforeItemRecheck, isConfigValid, pinnedManualGeneration, pinnedManualOrigin,
        )

        internal fun computeBackoffMs(attempts: Int) = TelemetryDrain.computeBackoffMs(attempts)

        internal suspend fun capturePrefixBoundExitArtifacts(
            expectedPrefixGen: Long,
            readCurrentPrefixGen: () -> Long,
            computeRegDiff: () -> String?,
            buildFullEnvSnapshot: suspend () -> String?,
            buildStaleEnvSnapshot: suspend (String) -> String?,
        ) = TelemetryCollector.capturePrefixBoundExitArtifacts(
            expectedPrefixGen, readCurrentPrefixGen, computeRegDiff, buildFullEnvSnapshot, buildStaleEnvSnapshot,
        )
    }
}
