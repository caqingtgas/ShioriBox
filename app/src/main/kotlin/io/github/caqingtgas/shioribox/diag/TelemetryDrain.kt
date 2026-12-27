package io.github.caqingtgas.shioribox.diag

import io.github.caqingtgas.shioribox.data.AppPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Single writer for upload results, retry scheduling and the observable queue status. */
internal class TelemetryDrain(
    private val scope: CoroutineScope,
    private val preferences: AppPreferences,
    private val queueStore: TelemetryQueueStore,
    private val uploader: TelemetryUploader,
) {
    private val drainMutex = Mutex()
    private val drainPendingAgain = AtomicBoolean(false)
    private val retryJobRef = AtomicReference<Job?>(null)
    private val _queueStatus = MutableStateFlow(
        if (preferences.telemetryConfig.value.isConfigured) queueStore.snapshotStatus() else TelemetryQueueStatus(),
    )
    val queueStatus: StateFlow<TelemetryQueueStatus> = _queueStatus.asStateFlow()

    fun stop() {
        retryJobRef.getAndSet(null)?.cancel()
        drainPendingAgain.set(false)
        uploader.cancelInFlightCalls()
        refreshStatus(isUploading = false)
    }

    suspend fun switchEndpoint(generation: Long) {
        stop()
        queueStore.invalidateOnEndpointSwitch(generation)
        drainMutex.withLock {
            refreshStatus(isUploading = false)
        }
    }

    suspend fun unpair(generation: Long): Int {
        val removed = queueStore.invalidateOnUnpair(generation)
        return drainMutex.withLock {
            val extra = queueStore.invalidateOnUnpair(generation)
            _queueStatus.value = TelemetryQueueStatus()
            removed + extra
        }
    }

    suspend fun drainAutomatically() {
        drainQueue(ignoreBackoff = false, requireAutoEnabled = true)
    }

    fun holdExistingQueueForManualOnly(): Int {
        val marked = queueStore.markAllPendingManualOnly()
        if (marked > 0) {
            scheduleNextRetryIfNeeded()
        }
        return marked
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

    suspend fun sendManualBundle(
        bundleId: String,
        anchor: SessionTelemetryAnchor,
        trigger: String? = queueStore.findPendingById(bundleId)?.trigger,
    ): String {
        val statusReport = trigger == TRIGGER_APP_STATUS
        fun failed(message: String): String {
            if (statusReport) error(message)
            return message
        }
        if (!anchor.matches(preferences.telemetryConfig.value, trigger)) {
            return failed("远程诊断通道已变更或暂停，本次诊断未发送")
        }
        val authCode = queueStore.snapshotStatus().authenticationErrorCode
        if (authCode != null) return failed("认证被拒绝（HTTP $authCode），诊断包已保留，请检查配对信息")
        return when (val outcome = uploadSingleBundle(bundleId, anchor, trigger)) {
            is UploadOutcome.Accepted -> when {
                statusReport -> "当前应用状态已上报"
                outcome.duplicate -> "现场诊断已确认送达（幂等去重）"
                else -> "现场诊断已上报完成"
            }
            is UploadOutcome.PermanentFailure -> failed("服务端拒绝本次诊断包（${outcome.messageZh}）")
            is UploadOutcome.RetryableFailure -> when {
                outcome.authenticationRejected -> failed(outcome.messageZh)
                !anchor.matches(preferences.telemetryConfig.value, trigger) -> failed("诊断通道已变更或暂停，本次诊断未发送")
                !preferences.telemetryConfig.value.enabled -> failed("应用状态已暂存队列，可手动补传（${outcome.messageZh}）")
                else -> {
                    scheduleNextRetryIfNeeded()
                    failed("现场诊断已暂存队列，将在稍后或恢复网络时补传（${outcome.messageZh}）")
                }
            }
        }
    }

    private suspend fun uploadSingleBundle(
        bundleId: String,
        anchor: SessionTelemetryAnchor,
        trigger: String?,
    ): UploadOutcome = drainMutex.withLock {
        val cfg = preferences.telemetryConfig.value
        if (!anchor.matches(cfg, trigger)) {
            return@withLock UploadOutcome.RetryableFailure(null, "远程诊断通道已变更或解除，已停止本次上传")
        }
        fun eligibleItem() = queueStore.findAutoSendEligibleById(bundleId, anchor.pairingGeneration, anchor.targetOrigin)
            ?.takeIf {
                it.trigger == trigger && it.pairingGeneration == anchor.pairingGeneration && it.targetOrigin == anchor.targetOrigin
            }
        val item = eligibleItem()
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
                    anchor.matches(preferences.telemetryConfig.value, trigger) && eligibleItem() != null
                },
            )
            val doneAt = System.currentTimeMillis()
            when (outcome) {
                is UploadOutcome.Accepted ->
                    queueStore.markUploaded(item.bundleId, outcome.messageZh, doneAt)
                is UploadOutcome.PermanentFailure ->
                    queueStore.dropUnretryable(item.bundleId, outcome.messageZh, doneAt)
                is UploadOutcome.RetryableFailure -> {
                    recordFailure(queueStore, item, outcome, anchor.pairingGeneration, doneAt)
                    if (outcome.authenticationRejected) retryJobRef.getAndSet(null)?.cancel()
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
        refreshStatus(isUploading = true)
        val result = try {
            drainQueueLockedCore(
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
            uploaded = result.uploaded,
            dropped = result.dropped,
            remaining = finalStatus.pendingCount,
            lastMessage = result.lastMessage ?: finalStatus.lastUploadStatus,
            hitRetryableFailure = result.hitRetryableFailure,
        )
    }

    fun refreshStatus(isUploading: Boolean = false) {
        _queueStatus.value = queueStore.snapshotStatus(isUploading = isUploading)
    }

    internal data class DrainCoreResult(
        val uploaded: Int,
        val dropped: Int,
        val lastMessage: String?,
        val hitRetryableFailure: Boolean,
    )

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
                            recordFailure(queueStore, authorizedItem, outcome, expectedGenForCall, doneAt)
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

        private fun recordFailure(
            store: TelemetryQueueStore,
            item: QueuedTelemetryItem,
            outcome: UploadOutcome.RetryableFailure,
            generation: Long,
            doneAt: Long,
        ) {
            if (outcome.authenticationRejected) {
                store.recordAuthenticationFailure(generation, checkNotNull(outcome.httpCode), outcome.messageZh, doneAt)
            } else {
                store.recordRetryableFailure(
                    item.bundleId, outcome.messageZh, doneAt + computeBackoffMs(item.attempts), doneAt,
                )
            }
        }

        internal fun computeBackoffMs(attempts: Int): Long {
            val clampedShift = attempts.coerceIn(0, 6)
            return minOf(300_000L, 5_000L * (1L shl clampedShift))
        }
    }
}
