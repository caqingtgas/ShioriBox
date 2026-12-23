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
    private val networkCallbackRegistered = AtomicBoolean(false)

    private val _queueStatus = MutableStateFlow(
        if (BuildConfig.TELEMETRY_CAPABLE) queueStore.snapshotStatus() else TelemetryQueueStatus(),
    )
    val queueStatus: StateFlow<TelemetryQueueStatus> = _queueStatus.asStateFlow()

    fun onAppStartup() {
        if (!BuildConfig.TELEMETRY_CAPABLE) return
        registerNetworkRecoveryCallbackOnce()
        scope.launch {
            refreshStatus(isUploading = false)
            val cfg = preferences.telemetryConfig.value
            if (cfg.enabled && cfg.isConfigured) {
                val pendingCrash = runCatching { AppCrashTracker.peekPendingCrashReport(appContext) }.getOrNull()
                if (pendingCrash != null) {
                    val enqueued = runCatching { enqueueCrashBundle(pendingCrash) }.onFailure { err ->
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
    }

    fun holdExistingQueueForManualOnly(): Int {
        if (!BuildConfig.TELEMETRY_CAPABLE) return 0
        val marked = queueStore.markAllPendingManualOnly()
        if (marked > 0) {
            scheduleNextRetryIfNeeded()
        }
        return marked
    }

    fun onAutoUploadPreferenceChanged() {
        if (!BuildConfig.TELEMETRY_CAPABLE) return
        val cfg = preferences.telemetryConfig.value
        if (cfg.enabled && cfg.isConfigured) {
            scope.launch {
                drainQueue(ignoreBackoff = false, requireAutoEnabled = true)
            }
        } else {
            retryJobRef.getAndSet(null)?.cancel()
        }
    }

    private fun registerNetworkRecoveryCallbackOnce() {
        if (!networkCallbackRegistered.compareAndSet(false, true)) return
        runCatching {
            val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
            cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    val cfg = preferences.telemetryConfig.value
                    if (!cfg.enabled || !cfg.isConfigured) return
                    if (queueStore.snapshotStatus().pendingCount <= 0) return
                    scope.launch {
                        drainQueue(ignoreBackoff = false, requireAutoEnabled = true)
                    }
                }
            })
        }
    }

    fun captureRegistryBaseline(): RegistryBaselineSnapshot? {
        if (!BuildConfig.TELEMETRY_CAPABLE) return null
        if (!preferences.telemetryConfig.value.enabled) return null
        return runCatching {
            RegistrySectionDiff.captureBaseline(runtimeManager.getPrefixDir())
        }.getOrNull()
    }

    fun enqueueSessionExitAsync(
        game: GameEntryEntity?,
        outcome: VnSessionOutcome,
        regBaseline: RegistryBaselineSnapshot?,
    ) {
        if (!BuildConfig.TELEMETRY_CAPABLE) return
        val cfg = preferences.telemetryConfig.value
        if (!cfg.enabled || !cfg.isConfigured) return

        scope.launch {
            runCatching {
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

                val gameDir = game?.gameDirPath?.let { File(it) }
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

                val outZip = queueStore.allocateZipFile(bundleId)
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
                    outputZip = outZip,
                )

                val enqueued = queueStore.enqueue(
                    QueuedTelemetryItem(
                        bundleId = packed.bundleId,
                        sessionId = packed.sessionId,
                        trigger = packed.trigger,
                        zipFileName = packed.zipFile.name,
                        sizeBytes = packed.sizeBytes,
                        sha256Hex = packed.sha256Hex,
                        appVersion = BuildConfig.VERSION_NAME,
                        deviceLabel = deviceLabel(),
                        createdAtEpochMs = nowMs,
                    ),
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
        if (!BuildConfig.TELEMETRY_CAPABLE) {
            return Result.failure(IllegalStateException("当前构建未启用远程诊断"))
        }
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

                val gameDir = game?.gameDirPath?.let { File(it) }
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

                val outZip = queueStore.allocateZipFile(bundleId)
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
                    outputZip = outZip,
                )

                queueStore.enqueue(
                    QueuedTelemetryItem(
                        bundleId = packed.bundleId,
                        sessionId = packed.sessionId,
                        trigger = packed.trigger,
                        zipFileName = packed.zipFile.name,
                        sizeBytes = packed.sizeBytes,
                        sha256Hex = packed.sha256Hex,
                        appVersion = BuildConfig.VERSION_NAME,
                        deviceLabel = deviceLabel(),
                        createdAtEpochMs = nowMs,
                    ),
                )
                refreshStatus(isUploading = false)

                val cfg = preferences.telemetryConfig.value
                if (!cfg.isConfigured) {
                    return@runCatching "现场诊断已暂存本地队列，请在设置中配置远程服务后上传"
                }

                // Upload ONLY this manually captured bundle; never piggyback unrelated historical queued bundles.
                when (val outcome = uploadSingleBundle(packed.bundleId)) {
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

    suspend fun testConnection(endpointUrl: String): HealthCheckResult {
        if (!BuildConfig.TELEMETRY_CAPABLE) {
            return HealthCheckResult(
                reachable = false,
                httpCode = null,
                latencyMs = 0L,
                messageZh = "当前构建未启用远程诊断",
            )
        }
        return withContext(Dispatchers.IO) {
            uploader.healthCheck(endpointUrl)
        }
    }

    suspend fun flushQueueNow(): String {
        if (!BuildConfig.TELEMETRY_CAPABLE) return "当前构建未启用远程诊断"
        return withContext(Dispatchers.IO) {
            val cfg = preferences.telemetryConfig.value
            if (!cfg.isConfigured) {
                return@withContext "请先填写有效的 HTTPS 诊断地址与访问令牌"
            }
            val current = queueStore.snapshotStatus()
            if (current.pendingCount == 0) {
                return@withContext "当前没有待上传的诊断包"
            }
            val summary = drainQueue(ignoreBackoff = true, requireAutoEnabled = false)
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
        if (!BuildConfig.TELEMETRY_CAPABLE) return 0
        return withContext(Dispatchers.IO) {
            drainMutex.withLock {
                val removed = queueStore.clearAll()
                refreshStatus(isUploading = false)
                removed
            }
        }
    }

    private suspend fun enqueueCrashBundle(report: PendingCrashReport): Boolean {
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
        ) {
            putJsonObject("crash") {
                put("crashTimestampEpochMs", report.crashTimestampEpochMs)
                put("hasUncaughtStack", !report.crashReportText.isNullOrBlank())
                put("hasExitReasons", !report.exitReasonsText.isNullOrBlank())
            }
        }

        val outZip = queueStore.allocateZipFile(bundleId)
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
            outputZip = outZip,
        )
        val enqueued = queueStore.enqueue(
            QueuedTelemetryItem(
                bundleId = packed.bundleId,
                sessionId = packed.sessionId,
                trigger = packed.trigger,
                zipFileName = packed.zipFile.name,
                sizeBytes = packed.sizeBytes,
                sha256Hex = packed.sha256Hex,
                appVersion = BuildConfig.VERSION_NAME,
                deviceLabel = deviceLabel(),
                createdAtEpochMs = nowMs,
            ),
        )
        refreshStatus(isUploading = false)
        return enqueued
    }

    private suspend fun uploadSingleBundle(bundleId: String): UploadOutcome = drainMutex.withLock {
        val cfg = preferences.telemetryConfig.value
        if (!cfg.isConfigured) {
            return@withLock UploadOutcome.RetryableFailure(null, "未配置有效的远程诊断通道")
        }
        val item = queueStore.findPendingById(bundleId)
            ?: return@withLock if (queueStore.isAlreadyUploaded(bundleId)) {
                UploadOutcome.Accepted(200, duplicate = true, messageZh = "已上传诊断包（$bundleId）")
            } else {
                UploadOutcome.PermanentFailure(0, "待上传诊断包不在本地队列")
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
        if (!BuildConfig.TELEMETRY_CAPABLE || !cfg.enabled || !cfg.isConfigured) {
            retryJobRef.getAndSet(null)?.cancel()
            return
        }
        val nextAt = queueStore.earliestNextRetryEpochMs(includeManualOnly = false) ?: run {
            retryJobRef.getAndSet(null)?.cancel()
            return
        }
        val waitMs = (nextAt - System.currentTimeMillis()).coerceAtLeast(1_000L)
        val newJob = scope.launch {
            delay(waitMs)
            val liveCfg = preferences.telemetryConfig.value
            if (liveCfg.enabled && liveCfg.isConfigured) {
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
    ): DrainSummary {
        if (!BuildConfig.TELEMETRY_CAPABLE) {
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
                summary = drainLocked(ignoreBackoff = false, requireAutoEnabled = requireAutoEnabled)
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
                drainLocked(ignoreBackoff = true, requireAutoEnabled = requireAutoEnabled)
            }
        }
    }

    private fun drainLocked(
        ignoreBackoff: Boolean,
        requireAutoEnabled: Boolean,
    ): DrainSummary {
        var uploaded = 0
        var dropped = 0
        var lastMessage: String? = null
        var hitRetryableFailure = false
        refreshStatus(isUploading = true)
        try {
            while (true) {
                val cfg = preferences.telemetryConfig.value
                if (!cfg.isConfigured || (requireAutoEnabled && !cfg.enabled)) {
                    break
                }
                val nowMs = System.currentTimeMillis()
                // Manual flush (`!requireAutoEnabled`) explicitly authorizes sending held cross-origin items;
                // automatic background drains strictly exclude held historical items across restarts.
                val eligible = queueStore.peekEligible(
                    nowEpochMs = nowMs,
                    ignoreBackoff = ignoreBackoff,
                    includeManualOnly = !requireAutoEnabled,
                )
                if (eligible.isEmpty()) break

                hitRetryableFailure = false
                for (item in eligible) {
                    val liveCfg = preferences.telemetryConfig.value
                    if (!liveCfg.isConfigured || (requireAutoEnabled && !liveCfg.enabled)) {
                        hitRetryableFailure = true
                        break
                    }
                    val zipFile = runCatching { queueStore.resolveZipFile(item) }.getOrNull()
                    if (zipFile == null || !zipFile.isFile) {
                        queueStore.dropUnretryable(item.bundleId, "本地诊断包文件不存在，已移出队列")
                        dropped++
                        continue
                    }

                    val outcome = uploader.uploadBundle(
                        endpointUrl = liveCfg.endpointUrl,
                        bearerToken = liveCfg.bearerToken,
                        item = item,
                        zipFile = zipFile,
                    )
                    val doneAt = System.currentTimeMillis()
                    when (outcome) {
                        is UploadOutcome.Accepted -> {
                            queueStore.markUploaded(item.bundleId, outcome.messageZh, doneAt)
                            uploaded++
                            lastMessage = outcome.messageZh
                        }
                        is UploadOutcome.PermanentFailure -> {
                            queueStore.dropUnretryable(item.bundleId, outcome.messageZh, doneAt)
                            dropped++
                            lastMessage = outcome.messageZh
                        }
                        is UploadOutcome.RetryableFailure -> {
                            val backoffMs = computeBackoffMs(item.attempts)
                            queueStore.recordRetryableFailure(
                                bundleId = item.bundleId,
                                errorText = outcome.messageZh,
                                nextRetryAfterEpochMs = doneAt + backoffMs,
                                nowEpochMs = doneAt,
                            )
                            lastMessage = outcome.messageZh
                            hitRetryableFailure = true
                            break
                        }
                    }
                    refreshStatus(isUploading = true)
                }
                if (hitRetryableFailure) break
                if (!drainPendingAgain.getAndSet(false)) break
            }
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

    companion object {
        private const val TRIGGER_SESSION_EXIT = "session_exit"
        private const val TRIGGER_MANUAL_CAPSULE = "manual_capsule"
        private const val TRIGGER_APP_CRASH = "app_crash"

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
