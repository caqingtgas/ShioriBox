package io.github.caqingtgas.shioribox.diag

import android.os.Build
import com.winlator.cmod.core.XServerTelemetry
import io.github.caqingtgas.shioribox.BuildConfig
import io.github.caqingtgas.shioribox.data.AppPreferences
import io.github.caqingtgas.shioribox.data.GameEntryEntity
import io.github.caqingtgas.shioribox.data.GameLibraryRepository
import io.github.caqingtgas.shioribox.data.prefixFor
import io.github.caqingtgas.shioribox.runtime.ActiveVnSession
import io.github.caqingtgas.shioribox.runtime.CanvasFrameSnapshot
import io.github.caqingtgas.shioribox.runtime.LauncherLogger
import io.github.caqingtgas.shioribox.runtime.LiveSessionSnapshot
import io.github.caqingtgas.shioribox.runtime.RuntimeInstallStatus
import io.github.caqingtgas.shioribox.runtime.ShioriLaunchOrchestrator
import io.github.caqingtgas.shioribox.runtime.ShioriRuntimeManager
import io.github.caqingtgas.shioribox.runtime.VnSessionOutcome
import java.io.File
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

internal const val TRIGGER_APP_STATUS = "app_status"

/** Captures local evidence on IO threads. No HTTP calls and no reads from a different title. */
internal class TelemetryCollector(
    private val preferences: AppPreferences,
    private val runtimeManager: ShioriRuntimeManager,
    private val repository: GameLibraryRepository,
    private val queueStore: TelemetryQueueStore,
) {
    suspend fun collectExit(game: GameEntryEntity?, outcome: VnSessionOutcome, anchor: SessionTelemetryAnchor): String? =
        collectSession(game, outcome.sessionId, anchor, outcome = outcome)

    suspend fun collectManual(
        game: GameEntryEntity?,
        session: ActiveVnSession?,
        tags: Set<ReportPhenomenonTag>,
        note: String,
        anchor: SessionTelemetryAnchor,
    ): String? {
        if (!anchor.matches(preferences.telemetryConfig.value)) return null
        val live = runCatching { session?.captureLiveSnapshotReadOnly(includeCanvas = true) }.getOrNull()
        val sessionId = live?.sessionId ?: session?.sessionId ?: "manual_${System.currentTimeMillis()}"
        return collectSession(game, sessionId, anchor, live = live, tags = tags, note = note)
    }

    private suspend fun collectSession(
        game: GameEntryEntity?,
        sessionId: String,
        anchor: SessionTelemetryAnchor,
        outcome: VnSessionOutcome? = null,
        live: LiveSessionSnapshot? = null,
        tags: Set<ReportPhenomenonTag> = emptySet(),
        note: String = "",
    ): String? {
        if (!anchor.matches(preferences.telemetryConfig.value)) return null
        val trigger = if (outcome != null) TRIGGER_SESSION_EXIT else TRIGGER_MANUAL_CAPSULE
        val now = live?.capturedAtEpochMs ?: System.currentTimeMillis()
        val start = (now - (outcome?.durationMs ?: live?.durationMs ?: 600_000L)).coerceAtLeast(0L)
        val logsDir = runtimeManager.getLogsDir()
        fun log(name: String) = File(logsDir, name).takeIf { it.isFile }
        val shortId = sessionId.take(8).replace(Regex("[^a-zA-Z0-9_-]"), "_")
        val gameDir = anchor.gameDir ?: game?.let(repository::resolveEffectiveGameDir)
        val prefixDir = outcome?.effectivePrefixDir ?: anchor.prefixDir
        val status = outcome?.runtimeStatusAtExit ?: runCatching { runtimeManager.getStatus() }.getOrNull()
        val (regDiff, snapshot) = capturePrefixBoundExitArtifacts(
            expectedPrefixGen = outcome?.prefixGenerationAtExit ?: -1L,
            readCurrentPrefixGen = { ShioriLaunchOrchestrator.currentPrefixGeneration() },
            computeRegDiff = {
                if (prefixDir == null) null else anchor.baselineFor(prefixDir)?.let {
                    runCatching { RegistrySectionDiff.computeDiff(it, prefixDir) }.getOrNull()
                }
            },
            buildFullEnvSnapshot = {
                runCatching { repository.buildEnvironmentSnapshotForTelemetry(status, prefixDir = prefixDir) }.getOrNull()
            },
            buildStaleEnvSnapshot = { reason ->
                runCatching {
                    repository.buildEnvironmentSnapshotForTelemetry(
                        status, includeLivePrefixInspection = false, prefixInspectionSkippedNote = reason, prefixDir = prefixDir,
                    )
                }.getOrNull()
            },
        )
        val engineLogs = runCatching {
            MultiEngineLogCollector.collectEngineLogs(gameDir, prefixDir, start)
        }.getOrDefault(emptyMap())
        val manifest = runCatching { MultiEngineLogCollector.collectShallowDirectoryManifest(gameDir) }.getOrNull()
        val logcat = runCatching { repository.captureProcessLogcatForTelemetry() }.getOrNull()
        val bundleId = IncrementalTelemetryPacker.generateBundleId(trigger, sessionId, now)
        val canvas = outcome?.lastCanvasSnapshot ?: live?.canvasSnapshot
        val metadata = buildMetadataJson(
            bundleId, sessionId, trigger, now, game, canvas, status, anchor.pairingGeneration, anchor.targetOrigin,
        ) {
            if (outcome != null) {
                put("outcome", outcomeMetadata(outcome))
            } else {
                putJsonObject("manualReport") {
                    putJsonArray("tags") { tags.sortedBy { it.ordinal }.forEach { add(it.id) } }
                    putJsonArray("tagLabelsZh") { tags.sortedBy { it.ordinal }.forEach { add(it.labelZh) } }
                    put("note", note.trim().take(500))
                    live?.let { put("sessionDurationMs", it.durationMs) }
                }
            }
        }
        val input = TelemetryBundleInput(
            bundleId = bundleId,
            sessionId = sessionId,
            trigger = trigger,
            metadataJson = metadata,
            sessionLogFile = outcome?.logFile?.takeIf { it.isFile } ?: log("session_$shortId.log"),
            sessionLogFallbackText = outcome?.rawLogSnippet,
            wineserverLogFile = log("session_${shortId}_wineserver.log"),
            xserverLogFile = log(XServerTelemetry.fileNameForSession(shortId)),
            vulkanWrapperLogFile = log("vulkan_wrapper_$shortId.log"),
            launcherLogFile = log(LauncherLogger.LOG_FILENAME),
            lavRegisterWow64LogFile = log("lav-register-wow64.log"),
            lavRegisterArm64EcLogFile = log("lav-register-arm64ec.log"),
            logcatText = logcat,
            x11WindowsText = outcome?.lastX11WindowTree ?: live?.x11WindowTree,
            hangXrayText = outcome?.lastThreadSnapshot ?: live?.threadSnapshot,
            regDiffText = regDiff,
            gameDirManifestText = manifest,
            envSnapshotText = snapshot,
            engineLogs = engineLogs,
            canvasSnapshotJpeg = canvas?.jpegBytes,
        )
        return bundleId.takeIf { enqueue(input, anchor, now) }
    }

    suspend fun collectAppStatus(
        selectedGame: GameEntryEntity?,
        note: String,
        anchor: SessionTelemetryAnchor,
    ): String? {
        if (!anchor.matches(preferences.telemetryConfig.value, TRIGGER_APP_STATUS)) return null
        val now = System.currentTimeMillis()
        val sessionId = "status_$now"
        val bundleId = IncrementalTelemetryPacker.generateBundleId(TRIGGER_APP_STATUS, sessionId, now)
        val status = runCatching { runtimeManager.getStatus() }.getOrNull()
        val snapshot = runCatching {
            val home = if (selectedGame != null && !selectedGame.isWebEntry() && status != null) {
                runtimeManager.prefixFor(selectedGame, status)
            } else null
            repository.buildEnvironmentSnapshotForTelemetry(status, prefixDir = home)
        }.getOrElse { "Environment snapshot failed: ${it.javaClass.simpleName}" }
        if (!anchor.matches(preferences.telemetryConfig.value, TRIGGER_APP_STATUS)) return null
        val metadata = buildMetadataJson(
            bundleId, sessionId, TRIGGER_APP_STATUS, now, selectedGame, null, status,
            anchor.pairingGeneration, anchor.targetOrigin,
        ) {
            putJsonObject("manualReport") { put("note", note.trim().take(500)) }
        }
        val logsDir = runtimeManager.getLogsDir()
        val input = TelemetryBundleInput(
            bundleId = bundleId,
            sessionId = sessionId,
            trigger = TRIGGER_APP_STATUS,
            metadataJson = metadata,
            envSnapshotText = snapshot,
            launcherLogFile = File(logsDir, LauncherLogger.LOG_FILENAME),
            lavRegisterWow64LogFile = File(logsDir, "lav-register-wow64.log"),
            lavRegisterArm64EcLogFile = File(logsDir, "lav-register-arm64ec.log"),
            logcatText = repository.captureProcessLogcatForTelemetry(),
        )
        return bundleId.takeIf { enqueue(input, anchor, now) }
    }

    suspend fun enqueueCrashBundle(report: PendingCrashReport, anchor: SessionTelemetryAnchor): Boolean {
        if (!anchor.matches(preferences.telemetryConfig.value)) return false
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
            pairingGeneration = anchor.pairingGeneration,
            targetOrigin = anchor.targetOrigin,
        ) {
            putJsonObject("crash") {
                put("crashTimestampEpochMs", report.crashTimestampEpochMs)
                put("hasUncaughtStack", !report.crashReportText.isNullOrBlank())
                put("hasExitReasons", !report.exitReasonsText.isNullOrBlank())
            }
        }

        return enqueue(
            TelemetryBundleInput(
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
            anchor, nowMs,
        )
    }

    private fun enqueue(input: TelemetryBundleInput, anchor: SessionTelemetryAnchor, now: Long): Boolean {
        fun authorized() = anchor.matches(preferences.telemetryConfig.value, input.trigger)
        if (!authorized()) return false
        val staging = queueStore.allocateStagingZipFile(input.bundleId, anchor.pairingGeneration)
        try {
            val packed = IncrementalTelemetryPacker.pack(input, staging)
            val item = QueuedTelemetryItem(
                bundleId = packed.bundleId,
                sessionId = packed.sessionId,
                trigger = packed.trigger,
                zipFileName = queueStore.allocateZipFile(packed.bundleId).name,
                sizeBytes = packed.sizeBytes,
                sha256Hex = packed.sha256Hex,
                appVersion = BuildConfig.VERSION_NAME,
                deviceLabel = deviceLabel(),
                createdAtEpochMs = now,
                pairingGeneration = anchor.pairingGeneration,
                targetOrigin = anchor.targetOrigin,
            )
            return queueStore.enqueueStaged(item, packed.zipFile, ::authorized)
        } finally {
            staging.delete()
        }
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
                    put("launchTrack", game.launchTrack)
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

        internal fun outcomeMetadata(outcome: VnSessionOutcome) = buildJsonObject {
            put("exitCode", outcome.exitCode)
            put("launcherExitCode", outcome.launcherExitCode)
            put("presentationMetricsSummary", outcome.presentationMetricsSummary)
            put("audioMetricsSummary", outcome.audioMetricsSummary)
            put("durationMs", outcome.durationMs)
            put("stopReason", outcome.stopReason)
            put("userStopped", outcome.userStopped)
            put("findingsCount", outcome.findings.size)
            putJsonArray("findingIds") { outcome.findings.forEach { add(it.ruleId) } }
            putJsonArray("findingTitles") { outcome.findings.forEach { add(it.titleZh) } }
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
                "Wine prefix generation changed after exit (exitGen=$expectedPrefixGen, currentGen=$currentGen)"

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
