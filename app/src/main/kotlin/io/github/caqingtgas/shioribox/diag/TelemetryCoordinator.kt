package io.github.caqingtgas.shioribox.diag

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import com.winlator.cmod.core.XServerTelemetry
import io.github.caqingtgas.shioribox.BuildConfig
import io.github.caqingtgas.shioribox.data.AppPreferences
import io.github.caqingtgas.shioribox.data.GameEntryEntity
import io.github.caqingtgas.shioribox.data.GameLibraryRepository
import io.github.caqingtgas.shioribox.runtime.ActiveVnSession
import io.github.caqingtgas.shioribox.runtime.CanvasFrameSnapshot
import io.github.caqingtgas.shioribox.runtime.LauncherLogger
import io.github.caqingtgas.shioribox.runtime.RuntimeInstallStatus
import io.github.caqingtgas.shioribox.runtime.ShioriLaunchOrchestrator
import io.github.caqingtgas.shioribox.runtime.ShioriRuntimeManager
import io.github.caqingtgas.shioribox.runtime.VnSessionOutcome
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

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
    private val drainMutex = Mutex()
    private val drainPendingAgain = AtomicBoolean(false)
    private val retryJobRef = AtomicReference<Job?>(null)
    private val networkCallbackLock = Any()
    private var activeNetworkCallback: ConnectivityManager.NetworkCallback? = null
    private val networkSubscriptionGate = NetworkSubscriptionGate(
        onRegister = {
            val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return@NetworkSubscriptionGate false
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    val cfg = preferences.telemetryConfig.value
                    if (!cfg.isActive) return
                    if (queueStore.snapshotStatus().pendingCount <= 0) return
                    scope.launch {
                        drainQueue(ignoreBackoff = false, requireAutoEnabled = true)
                    }
                }
            }
            val registered = runCatching {
                cm.registerDefaultNetworkCallback(callback)
                true
            }.getOrDefault(false)
            if (registered) {
                synchronized(networkCallbackLock) { activeNetworkCallback = callback }
            }
            registered
        },
        onUnregister = {
            val existing = synchronized(networkCallbackLock) {
                val cb = activeNetworkCallback
                activeNetworkCallback = null
                cb
            } ?: return@NetworkSubscriptionGate
            runCatching {
                val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return@runCatching
                cm.unregisterNetworkCallback(existing)
            }
        },
    )

    private val _queueStatus = MutableStateFlow(
        if (preferences.telemetryConfig.value.isConfigured) queueStore.snapshotStatus() else TelemetryQueueStatus(),
    )
    val queueStatus: StateFlow<TelemetryQueueStatus> = _queueStatus.asStateFlow()

    fun onAppStartup() {
        val cfg = preferences.telemetryConfig.value
        if (!cfg.isActive) {
            // Strict Three-Zeros when unpaired/disabled: zero network callbacks, zero crash reads, zero background traffic.
            unregisterNetworkRecoveryCallback()
            return
        }
        registerNetworkRecoveryCallbackOnce()
        val capturedGen = cfg.pairingGeneration
        val capturedOrigin = normalizedUrlOrigin(cfg.endpointUrl).orEmpty()
        scope.launch {
            refreshStatus(isUploading = false)
            val pendingCrash = runCatching {
                AppCrashTracker.peekPendingCrashReport(
                    context = appContext,
                    telemetryActive = true,
                    minAllowedTimestampMs = cfg.pairedAtEpochMs,
                )
            }.getOrNull()
            if (pendingCrash != null) {
                val enqueued = runCatching {
                    enqueueCrashBundle(pendingCrash, capturedGen, capturedOrigin)
                }.onFailure { err ->
                    LauncherLogger.error(
                        runtimeManager.getLogsDir(),
                        "Telemetry",
                        "Failed to pack pending crash bundle: ${err.message}",
                        err,
                    )
                }.getOrDefault(false)
                if (enqueued) {
                    AppCrashTracker.acknowledgePendingCrashReport(appContext, pendingCrash)
                }
            }
            drainQueue(ignoreBackoff = false, requireAutoEnabled = true)
        }
    }

    /**
     * Atomically commits a verified pairing transition (first pair, credential update, or cross-origin switch):
     * advances pairing generation, sets historical crash boundary, cancels in-flight sends, holds/invalidates
     * prior endpoint tasks, and updates network subscription.
     */
    suspend fun applyVerifiedPairing(
        endpointUrl: String,
        bearerToken: String,
        enableAfterApply: Boolean,
        nowEpochMs: Long = System.currentTimeMillis(),
    ): TelemetryConfig {
        val updated = preferences.pairTelemetry(
            endpointUrl = endpointUrl,
            bearerToken = bearerToken,
            enabled = enableAfterApply,
            nowEpochMs = nowEpochMs,
        )
        // Never retroactively pick up OS exit records from before this pairing authorization.
        AppCrashTracker.advanceExitCursor(appContext, nowEpochMs)

        // Every pairing generation transition (whether cross-origin or same-origin credential rotation)
        // revokes in-flight sends and holds prior-generation items as manual-only so they never cause
        // cross-endpoint delivery or automatic retry loops.
        retryJobRef.getAndSet(null)?.cancel()
        uploader.cancelInFlightCalls()
        withContext(Dispatchers.IO) {
            queueStore.invalidateOnEndpointSwitch(updated.pairingGeneration)
            drainMutex.withLock {
                queueStore.invalidateOnEndpointSwitch(updated.pairingGeneration)
                refreshStatus(isUploading = false)
            }
        }
        onAutoUploadPreferenceChanged()
        return updated
    }

    fun holdExistingQueueForManualOnly(): Int {
        val marked = queueStore.markAllPendingManualOnly()
        if (marked > 0) {
            scheduleNextRetryIfNeeded()
        }
        return marked
    }

    fun onAutoUploadPreferenceChanged() {
        val cfg = preferences.telemetryConfig.value
        if (cfg.isActive) {
            registerNetworkRecoveryCallbackOnce()
            scope.launch {
                refreshStatus(isUploading = false)
                drainQueue(ignoreBackoff = false, requireAutoEnabled = true)
            }
        } else {
            unregisterNetworkRecoveryCallback()
            retryJobRef.getAndSet(null)?.cancel()
            uploader.cancelInFlightCalls()
            refreshStatus(isUploading = false)
        }
    }

    suspend fun unpairAndClearAll(): Int {
        unregisterNetworkRecoveryCallback()
        retryJobRef.getAndSet(null)?.cancel()
        val unpairGeneration = preferences.unpairTelemetry()
        uploader.cancelInFlightCalls()
        // Immediately bump queue floor & wipe files under queueStore.lock so no late pack can enqueue.
        val immediateRemoved = withContext(Dispatchers.IO) {
            queueStore.invalidateOnUnpair(unpairGeneration)
        }
        return withContext(Dispatchers.IO) {
            drainMutex.withLock {
                val extraRemoved = queueStore.invalidateOnUnpair(unpairGeneration)
                AppCrashTracker.clearPendingCrashFiles(appContext)
                _queueStatus.value = TelemetryQueueStatus()
                immediateRemoved + extraRemoved
            }
        }
    }

    private fun registerNetworkRecoveryCallbackOnce() {
        networkSubscriptionGate.ensureRegistered()
    }

    private fun unregisterNetworkRecoveryCallback() {
        networkSubscriptionGate.ensureUnregistered()
    }

    fun captureRegistryBaseline(): RegistryBaselineSnapshot? {
        if (!preferences.telemetryConfig.value.isActive) return null
        return runCatching {
            RegistrySectionDiff.captureBaseline(runtimeManager.getPrefixDir())
        }.getOrNull()
    }

    fun enqueueSessionExitAsync(
        game: GameEntryEntity?,
        outcome: VnSessionOutcome,
        regBaseline: RegistryBaselineSnapshot?,
    ) {
        val cfg = preferences.telemetryConfig.value
        if (!cfg.isActive) return
        val capturedGeneration = cfg.pairingGeneration
        val capturedOrigin = normalizedUrlOrigin(cfg.endpointUrl).orEmpty()

        scope.launch {
            runCatching {
                if (!isPairingStillAuthorized(capturedGeneration, capturedOrigin, requireActive = true)) {
                    return@runCatching
                }
                val nowMs = System.currentTimeMillis()
                val sessionStartEpochMs = (nowMs - outcome.durationMs).coerceAtLeast(0L)
                val logsDir = runtimeManager.getLogsDir()
                val shortId = outcome.sessionId.take(8)
                val safeWrapperId = shortId.replace(Regex("[^a-zA-Z0-9_-]"), "_")

                val sessionLogFile = outcome.logFile?.takeIf { it.isFile }
                    ?: File(logsDir, "session_$shortId.log").takeIf { it.isFile }
                val wineserverLogFile = File(logsDir, "session_${shortId}_wineserver.log").takeIf { it.isFile }
                val xserverLogFile = File(logsDir, XServerTelemetry.fileNameForSession(shortId)).takeIf { it.isFile }
                val vulkanWrapperLogFile = File(logsDir, "vulkan_wrapper_$safeWrapperId.log").takeIf { it.isFile }
                val launcherLogFile = File(logsDir, LauncherLogger.LOG_FILENAME).takeIf { it.isFile }

                val gameDir = game?.let { repository.resolveEffectiveGameDir(it) }
                val expectedPrefixGen = outcome.prefixGenerationAtExit
                val statusSnapshot = outcome.runtimeStatusAtExit
                    ?: runCatching { runtimeManager.getStatus() }.getOrNull()
                val (regDiffText, envSnapshot) = capturePrefixBoundExitArtifacts(
                    expectedPrefixGen = expectedPrefixGen,
                    readCurrentPrefixGen = { ShioriLaunchOrchestrator.currentPrefixGeneration() },
                    computeRegDiff = {
                        regBaseline?.let {
                            runCatching { RegistrySectionDiff.computeDiff(it, runtimeManager.getPrefixDir()) }.getOrNull()
                        }
                    },
                    buildFullEnvSnapshot = {
                        runCatching {
                            repository.buildEnvironmentSnapshotForTelemetry(
                                statusOverride = statusSnapshot,
                                includeLivePrefixInspection = true,
                            )
                        }.getOrNull()
                    },
                    buildStaleEnvSnapshot = { note ->
                        runCatching {
                            repository.buildEnvironmentSnapshotForTelemetry(
                                statusOverride = statusSnapshot,
                                includeLivePrefixInspection = false,
                                prefixInspectionSkippedNote = note,
                            )
                        }.getOrNull()
                    },
                )
                val engineLogs = runCatching {
                    MultiEngineLogCollector.collectEngineLogs(
                        gameDir = gameDir,
                        prefixDir = runtimeManager.getPrefixDir(),
                        sessionStartEpochMs = sessionStartEpochMs,
                    )
                }.getOrDefault(emptyMap())
                val manifestText = runCatching {
                    MultiEngineLogCollector.collectShallowDirectoryManifest(gameDir)
                }.getOrNull()
                val logcatText = runCatching {
                    repository.captureProcessLogcatForTelemetry()
                }.getOrNull()

                val bundleId = IncrementalTelemetryPacker.generateBundleId(
                    trigger = TRIGGER_SESSION_EXIT,
                    sessionId = outcome.sessionId,
                    nowEpochMs = nowMs,
                )
                val canvas = outcome.lastCanvasSnapshot
                val metadataJson = buildMetadataJson(
                    bundleId = bundleId,
                    sessionId = outcome.sessionId,
                    trigger = TRIGGER_SESSION_EXIT,
                    capturedAtEpochMs = nowMs,
                    game = game,
                    canvas = canvas,
                    runtimeStatusOverride = statusSnapshot,
                    pairingGeneration = capturedGeneration,
                    targetOrigin = capturedOrigin,
                ) {
                    putJsonObject("outcome") {
                        put("exitCode", outcome.exitCode)
                        put("durationMs", outcome.durationMs)
                        put("stopReason", outcome.stopReason)
                        put("findingsCount", outcome.findings.size)
                        putJsonArray("findingIds") {
                            outcome.findings.forEach { add(it.ruleId) }
                        }
                        putJsonArray("findingTitles") {
                            outcome.findings.forEach { add(it.titleZh) }
                        }
                    }
                }

                val stagedZip = queueStore.allocateStagingZipFile(bundleId, capturedGeneration)
                val packed = IncrementalTelemetryPacker.pack(
                    input = TelemetryBundleInput(
                        bundleId = bundleId,
                        sessionId = outcome.sessionId,
                        trigger = TRIGGER_SESSION_EXIT,
                        metadataJson = metadataJson,
                        sessionLogFile = sessionLogFile,
                        sessionLogFallbackText = outcome.rawLogSnippet,
                        wineserverLogFile = wineserverLogFile,
                        xserverLogFile = xserverLogFile,
                        vulkanWrapperLogFile = vulkanWrapperLogFile,
                        launcherLogFile = launcherLogFile,
                        logcatText = logcatText,
                        x11WindowsText = outcome.lastX11WindowTree,
                        hangXrayText = outcome.lastThreadSnapshot,
                        regDiffText = regDiffText,
                        gameDirManifestText = manifestText,
                        envSnapshotText = envSnapshot,
                        engineLogs = engineLogs,
                        canvasSnapshotJpeg = canvas?.jpegBytes,
                    ),
                    outputZip = stagedZip,
                )

                val finalZipName = queueStore.allocateZipFile(packed.bundleId).name
                val enqueued = queueStore.enqueueStaged(
                    item = QueuedTelemetryItem(
                        bundleId = packed.bundleId,
                        sessionId = packed.sessionId,
                        trigger = packed.trigger,
                        zipFileName = finalZipName,
                        sizeBytes = packed.sizeBytes,
                        sha256Hex = packed.sha256Hex,
                        appVersion = BuildConfig.VERSION_NAME,
                        deviceLabel = deviceLabel(),
                        createdAtEpochMs = nowMs,
                        pairingGeneration = capturedGeneration,
                        targetOrigin = capturedOrigin,
                    ),
                    stagedFile = packed.zipFile,
                    isAuthorizedLocked = {
                        isPairingStillAuthorized(capturedGeneration, capturedOrigin, requireActive = true)
                    },
                )
                refreshStatus(isUploading = false)
                if (enqueued) {
                    drainQueue(ignoreBackoff = false, requireAutoEnabled = true)
                }
            }.onFailure { err ->
                LauncherLogger.error(
                    runtimeManager.getLogsDir(),
                    "Telemetry",
                    "Failed to enqueue session exit telemetry: ${err.message}",
                    err,
                )
            }
        }
    }

    suspend fun submitManualCapsuleReport(
        game: GameEntryEntity?,
        session: ActiveVnSession?,
        tags: Set<ReportPhenomenonTag>,
        note: String,
        regBaseline: RegistryBaselineSnapshot?,
    ): Result<String> {
        val activeCfg = preferences.telemetryConfig.value
        if (!activeCfg.isActive) {
            return Result.failure(IllegalStateException("请先在设置页完成远程诊断配对并开启回传"))
        }
        val capturedGeneration = activeCfg.pairingGeneration
        val capturedOrigin = normalizedUrlOrigin(activeCfg.endpointUrl).orEmpty()
        return withContext(Dispatchers.IO) {
            runCatching {
                val live = runCatching {
                    session?.captureLiveSnapshotReadOnly(includeCanvas = true)
                }.getOrNull()
                val nowMs = live?.capturedAtEpochMs ?: System.currentTimeMillis()
                val sessionId = live?.sessionId
                    ?: session?.sessionId
                    ?: "manual_$nowMs"
                val sessionStartEpochMs = live?.let { (it.capturedAtEpochMs - it.durationMs).coerceAtLeast(0L) }
                    ?: (nowMs - 600_000L).coerceAtLeast(0L)

                val logsDir = runtimeManager.getLogsDir()
                val shortId = sessionId.take(8)
                val safeWrapperId = shortId.replace(Regex("[^a-zA-Z0-9_-]"), "_")

                val sessionLogFile = File(logsDir, "session_$shortId.log").takeIf { it.isFile }
                val wineserverLogFile = File(logsDir, "session_${shortId}_wineserver.log").takeIf { it.isFile }
                val xserverLogFile = File(logsDir, XServerTelemetry.fileNameForSession(shortId)).takeIf { it.isFile }
                val vulkanWrapperLogFile = File(logsDir, "vulkan_wrapper_$safeWrapperId.log").takeIf { it.isFile }
                val launcherLogFile = File(logsDir, LauncherLogger.LOG_FILENAME).takeIf { it.isFile }

                val gameDir = game?.let { repository.resolveEffectiveGameDir(it) }
                val regDiffText = regBaseline?.let {
                    runCatching { RegistrySectionDiff.computeDiff(it, runtimeManager.getPrefixDir()) }.getOrNull()
                }
                val engineLogs = runCatching {
                    MultiEngineLogCollector.collectEngineLogs(
                        gameDir = gameDir,
                        prefixDir = runtimeManager.getPrefixDir(),
                        sessionStartEpochMs = sessionStartEpochMs,
                    )
                }.getOrDefault(emptyMap())
                val manifestText = runCatching {
                    MultiEngineLogCollector.collectShallowDirectoryManifest(gameDir)
                }.getOrNull()
                val statusSnapshot = runCatching { runtimeManager.getStatus() }.getOrNull()
                val envSnapshot = runCatching {
                    repository.buildEnvironmentSnapshotForTelemetry(statusOverride = statusSnapshot)
                }.getOrNull()
                val logcatText = runCatching {
                    repository.captureProcessLogcatForTelemetry()
                }.getOrNull()

                val bundleId = IncrementalTelemetryPacker.generateBundleId(
                    trigger = TRIGGER_MANUAL_CAPSULE,
                    sessionId = sessionId,
                    nowEpochMs = nowMs,
                )
                val cleanNote = note.trim().take(500)
                val canvas = live?.canvasSnapshot
                val metadataJson = buildMetadataJson(
                    bundleId = bundleId,
                    sessionId = sessionId,
                    trigger = TRIGGER_MANUAL_CAPSULE,
                    capturedAtEpochMs = nowMs,
                    game = game,
                    canvas = canvas,
                    runtimeStatusOverride = statusSnapshot,
                    pairingGeneration = capturedGeneration,
                    targetOrigin = capturedOrigin,
                ) {
                    putJsonObject("manualReport") {
                        putJsonArray("tags") {
                            tags.sortedBy { it.ordinal }.forEach { add(it.id) }
                        }
                        putJsonArray("tagLabelsZh") {
                            tags.sortedBy { it.ordinal }.forEach { add(it.labelZh) }
                        }
                        put("note", cleanNote)
                        if (live != null) {
                            put("sessionDurationMs", live.durationMs)
                        }
                    }
                }

                val stagedZip = queueStore.allocateStagingZipFile(bundleId, capturedGeneration)
                val packed = IncrementalTelemetryPacker.pack(
                    input = TelemetryBundleInput(
                        bundleId = bundleId,
                        sessionId = sessionId,
                        trigger = TRIGGER_MANUAL_CAPSULE,
                        metadataJson = metadataJson,
                        sessionLogFile = sessionLogFile,
                        wineserverLogFile = wineserverLogFile,
                        xserverLogFile = xserverLogFile,
                        vulkanWrapperLogFile = vulkanWrapperLogFile,
                        launcherLogFile = launcherLogFile,
                        logcatText = logcatText,
                        x11WindowsText = live?.x11WindowTree,
                        hangXrayText = live?.threadSnapshot,
                        regDiffText = regDiffText,
                        gameDirManifestText = manifestText,
                        envSnapshotText = envSnapshot,
                        engineLogs = engineLogs,
                        canvasSnapshotJpeg = canvas?.jpegBytes,
                    ),
                    outputZip = stagedZip,
                )

                val finalZipName = queueStore.allocateZipFile(packed.bundleId).name
                val enqueued = queueStore.enqueueStaged(
                    item = QueuedTelemetryItem(
                        bundleId = packed.bundleId,
                        sessionId = packed.sessionId,
                        trigger = packed.trigger,
                        zipFileName = finalZipName,
                        sizeBytes = packed.sizeBytes,
                        sha256Hex = packed.sha256Hex,
                        appVersion = BuildConfig.VERSION_NAME,
                        deviceLabel = deviceLabel(),
                        createdAtEpochMs = nowMs,
                        pairingGeneration = capturedGeneration,
                        targetOrigin = capturedOrigin,
                    ),
                    stagedFile = packed.zipFile,
                    isAuthorizedLocked = {
                        isPairingStillAuthorized(capturedGeneration, capturedOrigin, requireActive = false)
                    },
                )
                refreshStatus(isUploading = false)
                if (!enqueued) {
                    return@runCatching "远程诊断配对已变更或解除，本次上报已取消"
                }

                val cfg = preferences.telemetryConfig.value
                if (!cfg.isConfigured || cfg.pairingGeneration != capturedGeneration) {
                    return@runCatching "远程诊断通道已变更，本次诊断未自动发送"
                }

                // Upload ONLY this manually captured bundle; never piggyback unrelated historical queued bundles.
                when (val outcome = uploadSingleBundle(packed.bundleId, capturedGeneration, capturedOrigin)) {
                    is UploadOutcome.Accepted ->
                        if (outcome.duplicate) "现场诊断已确认送达（幂等去重）" else "现场诊断已上报完成"
                    is UploadOutcome.PermanentFailure ->
                        "服务端拒绝本次诊断包（${outcome.messageZh}）"
                    is UploadOutcome.RetryableFailure -> {
                        if (preferences.telemetryConfig.value.enabled) {
                            scheduleNextRetryIfNeeded()
                            "现场诊断已暂存队列，将在稍后或恢复网络时补传（${outcome.messageZh}）"
                        } else {
                            "现场诊断已暂存本地队列，可在设置中手动补传（${outcome.messageZh}）"
                        }
                    }
                }
            }
        }
    }

    suspend fun testConnection(endpointUrl: String): HealthCheckResult = withContext(Dispatchers.IO) {
        uploader.healthCheck(endpointUrl)
    }

    suspend fun flushQueueNow(): String {
        return withContext(Dispatchers.IO) {
            val cfg = preferences.telemetryConfig.value
            if (!cfg.isConfigured) {
                return@withContext "请先在设置页完成远程诊断配对"
            }
            val current = queueStore.snapshotStatus()
            if (current.pendingCount == 0) {
                return@withContext "当前没有待上传的诊断包"
            }
            val summary = drainQueue(
                ignoreBackoff = true,
                requireAutoEnabled = false,
                pinnedManualGeneration = cfg.pairingGeneration,
                pinnedManualOrigin = normalizedUrlOrigin(cfg.endpointUrl).orEmpty(),
            )
            when {
                summary.uploaded > 0 && summary.remaining == 0 ->
                    "已上传 ${summary.uploaded} 份诊断包"
                summary.uploaded > 0 ->
                    "已上传 ${summary.uploaded} 份，剩余 ${summary.remaining} 份待重试"
                summary.dropped > 0 && summary.remaining == 0 ->
                    summary.lastMessage ?: "已清理 ${summary.dropped} 份无法重传的诊断包"
                else ->
                    summary.lastMessage ?: "上传暂未完成，队列中仍有 ${summary.remaining} 份"
            }
        }
    }

    suspend fun clearQueue(): Int {
        return withContext(Dispatchers.IO) {
            drainMutex.withLock {
                val removed = queueStore.clearAll()
                refreshStatus(isUploading = false)
                removed
            }
        }
    }

    private suspend fun enqueueCrashBundle(
        report: PendingCrashReport,
        capturedGeneration: Long,
        capturedOrigin: String,
    ): Boolean {
        if (!isPairingStillAuthorized(capturedGeneration, capturedOrigin, requireActive = true)) {
            return false
        }
        val nowMs = System.currentTimeMillis()
        val sessionId = "crash_${report.crashTimestampEpochMs}"
        val bundleId = IncrementalTelemetryPacker.generateBundleId(
            trigger = TRIGGER_APP_CRASH,
            sessionId = sessionId,
            nowEpochMs = nowMs,
        )
        val logsDir = runtimeManager.getLogsDir()
        val launcherLogFile = File(logsDir, LauncherLogger.LOG_FILENAME).takeIf { it.isFile }
        val statusSnapshot = runCatching { runtimeManager.getStatus() }.getOrNull()
        val envSnapshot = runCatching {
            repository.buildEnvironmentSnapshotForTelemetry(statusOverride = statusSnapshot)
        }.getOrNull()
        val logcatText = runCatching { repository.captureProcessLogcatForTelemetry() }.getOrNull()

        val metadataJson = buildMetadataJson(
            bundleId = bundleId,
            sessionId = sessionId,
            trigger = TRIGGER_APP_CRASH,
            capturedAtEpochMs = nowMs,
            game = null,
            canvas = null,
            runtimeStatusOverride = statusSnapshot,
            pairingGeneration = capturedGeneration,
            targetOrigin = capturedOrigin,
        ) {
            putJsonObject("crash") {
                put("crashTimestampEpochMs", report.crashTimestampEpochMs)
                put("hasUncaughtStack", !report.crashReportText.isNullOrBlank())
                put("hasExitReasons", !report.exitReasonsText.isNullOrBlank())
            }
        }

        val stagedZip = queueStore.allocateStagingZipFile(bundleId, capturedGeneration)
        val packed = IncrementalTelemetryPacker.pack(
            input = TelemetryBundleInput(
                bundleId = bundleId,
                sessionId = sessionId,
                trigger = TRIGGER_APP_CRASH,
                metadataJson = metadataJson,
                launcherLogFile = launcherLogFile,
                logcatText = logcatText,
                envSnapshotText = envSnapshot,
                crashReportText = report.crashReportText,
                exitReasonsText = report.exitReasonsText,
            ),
            outputZip = stagedZip,
        )
        val finalZipName = queueStore.allocateZipFile(packed.bundleId).name
        val enqueued = queueStore.enqueueStaged(
            item = QueuedTelemetryItem(
                bundleId = packed.bundleId,
                sessionId = packed.sessionId,
                trigger = packed.trigger,
                zipFileName = finalZipName,
                sizeBytes = packed.sizeBytes,
                sha256Hex = packed.sha256Hex,
                appVersion = BuildConfig.VERSION_NAME,
                deviceLabel = deviceLabel(),
                createdAtEpochMs = nowMs,
                pairingGeneration = capturedGeneration,
                targetOrigin = capturedOrigin,
            ),
            stagedFile = packed.zipFile,
            isAuthorizedLocked = {
                isPairingStillAuthorized(capturedGeneration, capturedOrigin, requireActive = true)
            },
        )
        refreshStatus(isUploading = false)
        return enqueued
    }

    private suspend fun uploadSingleBundle(
        bundleId: String,
        expectedGeneration: Long,
        expectedOrigin: String,
    ): UploadOutcome = drainMutex.withLock {
        val cfg = preferences.telemetryConfig.value
        val liveOrigin = normalizedUrlOrigin(cfg.endpointUrl).orEmpty()
        if (!cfg.isConfigured || cfg.pairingGeneration != expectedGeneration || liveOrigin != expectedOrigin) {
            return@withLock UploadOutcome.RetryableFailure(null, "远程诊断通道已变更或解除，已停止本次上传")
        }
        val item = queueStore.findAutoSendEligibleById(bundleId, expectedGeneration, expectedOrigin)
            ?: return@withLock if (queueStore.isAlreadyUploaded(bundleId)) {
                UploadOutcome.Accepted(200, duplicate = true, messageZh = "已上传诊断包（$bundleId）")
            } else {
                UploadOutcome.RetryableFailure(null, "诊断包所属配对已变更或已移出队列")
            }
        val zipFile = runCatching { queueStore.resolveZipFile(item) }.getOrNull()
        if (zipFile == null || !zipFile.isFile) {
            queueStore.dropUnretryable(item.bundleId, "本地诊断包文件不存在，已移出队列")
            refreshStatus(isUploading = false)
            return@withLock UploadOutcome.PermanentFailure(0, "本地诊断包文件不存在")
        }

        refreshStatus(isUploading = true)
        try {
            val outcome = uploader.uploadBundle(
                endpointUrl = cfg.endpointUrl,
                bearerToken = cfg.bearerToken,
                item = item,
                zipFile = zipFile,
                preExecuteAuthorize = {
                    val live = preferences.telemetryConfig.value
                    live.isConfigured &&
                        live.pairingGeneration == expectedGeneration &&
                        normalizedUrlOrigin(live.endpointUrl).orEmpty() == expectedOrigin &&
                        queueStore.findAutoSendEligibleById(bundleId, expectedGeneration, expectedOrigin) != null
                },
            )
            val doneAt = System.currentTimeMillis()
            when (outcome) {
                is UploadOutcome.Accepted ->
                    queueStore.markUploaded(item.bundleId, outcome.messageZh, doneAt)
                is UploadOutcome.PermanentFailure ->
                    queueStore.dropUnretryable(item.bundleId, outcome.messageZh, doneAt)
                is UploadOutcome.RetryableFailure -> {
                    val backoffMs = computeBackoffMs(item.attempts)
                    queueStore.recordRetryableFailure(
                        bundleId = item.bundleId,
                        errorText = outcome.messageZh,
                        nextRetryAfterEpochMs = doneAt + backoffMs,
                        nowEpochMs = doneAt,
                    )
                }
            }
            outcome
        } finally {
            refreshStatus(isUploading = false)
        }
    }

    private fun scheduleNextRetryIfNeeded() {
        val cfg = preferences.telemetryConfig.value
        if (!cfg.isActive) {
            retryJobRef.getAndSet(null)?.cancel()
            return
        }
        val nextAt = queueStore.earliestNextRetryEpochMs(
            includeManualOnly = false,
            expectedGeneration = cfg.pairingGeneration,
        ) ?: run {
            retryJobRef.getAndSet(null)?.cancel()
            return
        }
        val waitMs = (nextAt - System.currentTimeMillis()).coerceAtLeast(1_000L)
        val newJob = scope.launch {
            delay(waitMs)
            if (preferences.telemetryConfig.value.isActive) {
                drainQueue(ignoreBackoff = false, requireAutoEnabled = true)
            }
        }
        retryJobRef.getAndSet(newJob)?.cancel()
    }

    private data class DrainSummary(
        val uploaded: Int,
        val dropped: Int,
        val remaining: Int,
        val lastMessage: String?,
        val hitRetryableFailure: Boolean = false,
    )

    private suspend fun drainQueue(
        ignoreBackoff: Boolean,
        requireAutoEnabled: Boolean,
        pinnedManualGeneration: Long? = null,
        pinnedManualOrigin: String? = null,
    ): DrainSummary {
        val cfg = preferences.telemetryConfig.value
        if (!cfg.isConfigured || (requireAutoEnabled && !cfg.enabled)) {
            return DrainSummary(0, 0, 0, null)
        }
        if (!ignoreBackoff) {
            if (!drainMutex.tryLock()) {
                drainPendingAgain.set(true)
                val st = queueStore.snapshotStatus(isUploading = true)
                return DrainSummary(0, 0, st.pendingCount, st.lastUploadStatus)
            }
            var summary: DrainSummary? = null
            try {
                summary = drainLocked(
                    ignoreBackoff = false,
                    requireAutoEnabled = requireAutoEnabled,
                    pinnedManualGeneration = pinnedManualGeneration,
                    pinnedManualOrigin = pinnedManualOrigin,
                )
                return summary
            } finally {
                drainMutex.unlock()
                if (summary?.hitRetryableFailure != true && drainPendingAgain.getAndSet(false)) {
                    scope.launch {
                        drainQueue(ignoreBackoff = false, requireAutoEnabled = true)
                    }
                } else if (summary?.hitRetryableFailure == true) {
                    drainPendingAgain.set(false)
                }
            }
        } else {
            return drainMutex.withLock {
                drainLocked(
                    ignoreBackoff = true,
                    requireAutoEnabled = requireAutoEnabled,
                    pinnedManualGeneration = pinnedManualGeneration,
                    pinnedManualOrigin = pinnedManualOrigin,
                )
            }
        }
    }

    private fun drainLocked(
        ignoreBackoff: Boolean,
        requireAutoEnabled: Boolean,
        pinnedManualGeneration: Long? = null,
        pinnedManualOrigin: String? = null,
    ): DrainSummary {
        var uploaded = 0
        var dropped = 0
        var lastMessage: String? = null
        var hitRetryableFailure = false
        refreshStatus(isUploading = true)
        try {
            val result = drainQueueLockedCore(
                queueStore = queueStore,
                uploader = uploader,
                readLiveConfig = { preferences.telemetryConfig.value },
                ignoreBackoff = ignoreBackoff,
                requireAutoEnabled = requireAutoEnabled,
                consumePendingAgain = { drainPendingAgain.getAndSet(false) },
                onProgress = { refreshStatus(isUploading = true) },
                pinnedManualGeneration = pinnedManualGeneration,
                pinnedManualOrigin = pinnedManualOrigin,
            )
            uploaded = result.uploaded
            dropped = result.dropped
            lastMessage = result.lastMessage
            hitRetryableFailure = result.hitRetryableFailure
        } finally {
            refreshStatus(isUploading = false)
        }
        val finalStatus = _queueStatus.value
        if (finalStatus.pendingCount > 0) {
            scheduleNextRetryIfNeeded()
        } else {
            retryJobRef.getAndSet(null)?.cancel()
        }
        return DrainSummary(
            uploaded = uploaded,
            dropped = dropped,
            remaining = finalStatus.pendingCount,
            lastMessage = lastMessage ?: finalStatus.lastUploadStatus,
            hitRetryableFailure = hitRetryableFailure,
        )
    }

    private fun isPairingStillAuthorized(
        expectedGeneration: Long,
        expectedOrigin: String,
        requireActive: Boolean,
    ): Boolean {
        val live = preferences.telemetryConfig.value
        val enabledOk = if (requireActive) live.isActive else live.isConfigured
        if (!enabledOk) return false
        if (live.pairingGeneration != expectedGeneration) return false
        return normalizedUrlOrigin(live.endpointUrl).orEmpty() == expectedOrigin
    }

    private fun refreshStatus(isUploading: Boolean) {
        _queueStatus.value = queueStore.snapshotStatus(isUploading = isUploading)
    }

    private fun buildMetadataJson(
        bundleId: String,
        sessionId: String,
        trigger: String,
        capturedAtEpochMs: Long,
        game: GameEntryEntity?,
        canvas: CanvasFrameSnapshot?,
        runtimeStatusOverride: RuntimeInstallStatus? = null,
        pairingGeneration: Long = 0L,
        targetOrigin: String = "",
        extra: JsonObjectBuilder.() -> Unit = {},
    ): String {
        val status = runtimeStatusOverride ?: runCatching { runtimeManager.getStatus() }.getOrNull()
        val gpuRenderer = runCatching { runtimeManager.getGpuRendererString() }.getOrDefault("unknown")
        val obj = buildJsonObject {
            put("schemaVersion", 2)
            put("app", "ShioriBox")
            put("appVersionName", BuildConfig.VERSION_NAME)
            put("appVersionCode", BuildConfig.VERSION_CODE)
            put("bundleId", bundleId)
            put("sessionId", sessionId)
            put("trigger", trigger)
            put("capturedAtEpochMs", capturedAtEpochMs)
            put("pairingGeneration", pairingGeneration)
            put("targetOrigin", targetOrigin)
            put("device", deviceLabel())
            put("androidRelease", Build.VERSION.RELEASE)
            put("androidSdk", Build.VERSION.SDK_INT)
            put("gpuRenderer", gpuRenderer)
            if (status != null) {
                put("runtimeReady", status.isReadyToLaunch)
                put("prefixInitialized", status.prefixInitialized)
            }
            if (game != null) {
                putJsonObject("game") {
                    put("id", game.id)
                    put("title", game.title)
                    put("executableName", game.executableName)
                    put("engineId", game.engineId)
                    put("engineDisplayName", game.engineDisplayName)
                    put("peArchitecture", game.peArchitecture)
                    put("selectedLocale", game.selectedLocale)
                    put("recommendedLocale", game.recommendedLocale)
                    put("wineRuntimeMode", game.wineRuntimeMode)
                    put("rendererBackend", game.rendererBackend)
                    put("vulkanDriverMode", game.vulkanDriverMode)
                    put("translatorPreset", game.translatorPreset)
                    put("videoSafeMode", game.videoSafeMode)
                    put("virtualDesktop", game.virtualDesktop)
                    put("resolution", game.resolution)
                    put("autoFitWindow", game.autoFitWindow)
                    put("mountVirtualCdRom", game.mountVirtualCdRom)
                }
            }
            if (canvas != null) {
                putJsonObject("canvas") {
                    put("width", canvas.width)
                    put("height", canvas.height)
                    put("source", canvas.source)
                    put("blackRatio", if (canvas.blackRatio.isFinite()) canvas.blackRatio.toDouble() else -1.0)
                    put("meanLuma", if (canvas.meanLuma.isFinite()) canvas.meanLuma.toDouble() else -1.0)
                    put("captureMs", canvas.captureMs)
                    put("hasJpeg", canvas.jpegBytes?.isNotEmpty() == true)
                    canvas.error?.takeIf { it.isNotBlank() }?.let { err ->
                        put("error", err)
                    }
                }
            }
            extra()
        }
        return obj.toString()
    }

    private fun deviceLabel(): String =
        "${Build.MANUFACTURER} ${Build.MODEL}".trim()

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

    internal data class DrainCoreResult(
        val uploaded: Int,
        val dropped: Int,
        val lastMessage: String?,
        val hitRetryableFailure: Boolean,
    )

    companion object {
        private const val TRIGGER_SESSION_EXIT = "session_exit"
        private const val TRIGGER_MANUAL_CAPSULE = "manual_capsule"
        private const val TRIGGER_APP_CRASH = "app_crash"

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
        ): DrainCoreResult {
            var uploaded = 0
            var dropped = 0
            var lastMessage: String? = null
            var hitRetryableFailure = false
            val initialCfg = readLiveConfig()
            val manualGen = if (!requireAutoEnabled) pinnedManualGeneration ?: initialCfg.pairingGeneration else null
            val manualOrigin = if (!requireAutoEnabled) {
                pinnedManualOrigin ?: normalizedUrlOrigin(initialCfg.endpointUrl).orEmpty()
            } else null

            while (true) {
                val cfg = readLiveConfig()
                if (!isConfigValid(cfg) || (requireAutoEnabled && !cfg.enabled)) {
                    break
                }
                if (!requireAutoEnabled &&
                    (cfg.pairingGeneration != manualGen || normalizedUrlOrigin(cfg.endpointUrl).orEmpty() != manualOrigin)
                ) {
                    break
                }
                val nowMs = System.currentTimeMillis()
                val eligible = queueStore.peekEligible(
                    nowEpochMs = nowMs,
                    ignoreBackoff = ignoreBackoff,
                    includeManualOnly = !requireAutoEnabled,
                    expectedGeneration = if (requireAutoEnabled) cfg.pairingGeneration else null,
                )
                if (eligible.isEmpty()) break

                hitRetryableFailure = false
                for (item in eligible) {
                    onBeforeItemRecheck(item)
                    val liveCfg = readLiveConfig()
                    if (!isConfigValid(liveCfg) || (requireAutoEnabled && !liveCfg.enabled)) {
                        hitRetryableFailure = true
                        break
                    }
                    val liveOrigin = normalizedUrlOrigin(liveCfg.endpointUrl).orEmpty()
                    if (!requireAutoEnabled && (liveCfg.pairingGeneration != manualGen || liveOrigin != manualOrigin)) {
                        hitRetryableFailure = true
                        break
                    }
                    // Re-verify live queue ownership & pairing generation immediately before HTTP send.
                    val authorizedItem = if (requireAutoEnabled) {
                        queueStore.findAutoSendEligibleById(
                            bundleId = item.bundleId,
                            expectedGeneration = liveCfg.pairingGeneration,
                            expectedOrigin = liveOrigin,
                        )
                    } else {
                        queueStore.findPendingById(item.bundleId)
                    } ?: continue

                    val zipFile = runCatching { queueStore.resolveZipFile(authorizedItem) }.getOrNull()
                    if (zipFile == null || !zipFile.isFile) {
                        queueStore.dropUnretryable(authorizedItem.bundleId, "本地诊断包文件不存在，已移出队列")
                        dropped++
                        continue
                    }

                    val expectedGenForCall = liveCfg.pairingGeneration
                    val expectedOriginForCall = liveOrigin
                    val outcome = uploader.uploadBundle(
                        endpointUrl = liveCfg.endpointUrl,
                        bearerToken = liveCfg.bearerToken,
                        item = authorizedItem,
                        zipFile = zipFile,
                        preExecuteAuthorize = {
                            val latest = readLiveConfig()
                            val latestOrigin = normalizedUrlOrigin(latest.endpointUrl).orEmpty()
                            if (!isConfigValid(latest) || latest.pairingGeneration != expectedGenForCall || latestOrigin != expectedOriginForCall) {
                                false
                            } else if (requireAutoEnabled) {
                                latest.enabled &&
                                    queueStore.findAutoSendEligibleById(
                                        bundleId = authorizedItem.bundleId,
                                        expectedGeneration = expectedGenForCall,
                                        expectedOrigin = expectedOriginForCall,
                                    ) != null
                            } else {
                                queueStore.findPendingById(authorizedItem.bundleId) != null
                            }
                        },
                    )
                    val doneAt = System.currentTimeMillis()
                    when (outcome) {
                        is UploadOutcome.Accepted -> {
                            queueStore.markUploaded(authorizedItem.bundleId, outcome.messageZh, doneAt)
                            uploaded++
                            lastMessage = outcome.messageZh
                        }
                        is UploadOutcome.PermanentFailure -> {
                            queueStore.dropUnretryable(authorizedItem.bundleId, outcome.messageZh, doneAt)
                            dropped++
                            lastMessage = outcome.messageZh
                        }
                        is UploadOutcome.RetryableFailure -> {
                            val backoffMs = computeBackoffMs(authorizedItem.attempts)
                            queueStore.recordRetryableFailure(
                                bundleId = authorizedItem.bundleId,
                                errorText = outcome.messageZh,
                                nextRetryAfterEpochMs = doneAt + backoffMs,
                                nowEpochMs = doneAt,
                            )
                            lastMessage = outcome.messageZh
                            hitRetryableFailure = true
                            break
                        }
                    }
                    onProgress()
                }
                if (hitRetryableFailure) break
                if (!consumePendingAgain()) break
            }
            return DrainCoreResult(
                uploaded = uploaded,
                dropped = dropped,
                lastMessage = lastMessage,
                hitRetryableFailure = hitRetryableFailure,
            )
        }

        internal fun computeBackoffMs(attempts: Int): Long {
            val clampedShift = attempts.coerceIn(0, 6)
            return minOf(300_000L, 5_000L * (1L shl clampedShift))
        }

        internal suspend fun capturePrefixBoundExitArtifacts(
            expectedPrefixGen: Long,
            readCurrentPrefixGen: () -> Long,
            computeRegDiff: () -> String?,
            buildFullEnvSnapshot: suspend () -> String?,
            buildStaleEnvSnapshot: suspend (String) -> String?,
        ): Pair<String?, String?> {
            fun staleGenOrNull(): Long? {
                if (expectedPrefixGen < 0L) return null
                val cur = readCurrentPrefixGen()
                return cur.takeIf { it != expectedPrefixGen }
            }

            fun staleNote(currentGen: Long): String =
                "shared Wine prefix mutated by a newer session (exitGen=$expectedPrefixGen, currentGen=$currentGen)"

            val staleBeforeReg = staleGenOrNull()
            val regDiffText = if (staleBeforeReg != null) {
                "# reg_diff skipped: ${staleNote(staleBeforeReg)}"
            } else {
                val computed = computeRegDiff()
                val staleAfterReg = staleGenOrNull()
                if (staleAfterReg != null) {
                    "# reg_diff skipped: ${staleNote(staleAfterReg)}"
                } else {
                    computed
                }
            }

            val staleBeforeEnv = staleGenOrNull()
            val envSnapshot = if (staleBeforeEnv != null) {
                buildStaleEnvSnapshot(staleNote(staleBeforeEnv))
            } else {
                val full = buildFullEnvSnapshot()
                val staleAfterEnv = staleGenOrNull()
                if (staleAfterEnv != null) {
                    buildStaleEnvSnapshot(staleNote(staleAfterEnv))
                } else {
                    full
                }
            }

            return regDiffText to envSnapshot
        }
    }
}
