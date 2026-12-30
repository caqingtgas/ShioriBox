package io.github.caqingtgas.shioribox.ui.game

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.FileProvider
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import io.github.caqingtgas.shioribox.MainActivity
import io.github.caqingtgas.shioribox.ShioriBoxApplication
import io.github.caqingtgas.shioribox.core.doctor.RepairActionType
import io.github.caqingtgas.shioribox.core.engine.GameDirectoryScanner
import io.github.caqingtgas.shioribox.core.model.FastForwardMode
import io.github.caqingtgas.shioribox.core.model.LaunchTrack
import io.github.caqingtgas.shioribox.core.model.ViewportBounds
import io.github.caqingtgas.shioribox.core.model.VirtualMouseAction
import io.github.caqingtgas.shioribox.core.model.VirtualPcKey
import io.github.caqingtgas.shioribox.core.rules.HotfixRulesHolder
import io.github.caqingtgas.shioribox.data.GameEntryEntity
import io.github.caqingtgas.shioribox.diag.ReportPhenomenonTag
import io.github.caqingtgas.shioribox.diag.SessionTelemetryAnchor
import io.github.caqingtgas.shioribox.runtime.ActiveVnSession
import io.github.caqingtgas.shioribox.runtime.CanvasFrameSnapshot
import io.github.caqingtgas.shioribox.runtime.VnDirectTouchView
import io.github.caqingtgas.shioribox.runtime.VnSessionOutcome
import io.github.caqingtgas.shioribox.ui.TopDestination
import io.github.caqingtgas.shioribox.ui.theme.ShioriBoxTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class VnGameActivity : ComponentActivity() {

    private val app by lazy { application as ShioriBoxApplication }
    private val activeSessionRef = AtomicReference<ActiveVnSession?>(null)
    private val activityClosed = AtomicBoolean(false)
    private val exitingForSwitch = AtomicBoolean(false)
    private var touchView: VnDirectTouchView? = null
    private var currentGame: GameEntryEntity? = null
    @Volatile
    private var sessionAnchor: SessionTelemetryAnchor? = null
    private val occupancyTrackerRef = AtomicReference(SessionOccupancyTracker())
    private val bestCoverFrameJpeg = AtomicReference<ByteArray?>(null)
    private val launchInProgress = AtomicBoolean(false)
    private val repairInProgress = AtomicBoolean(false)
    private val manualReportInFlight = AtomicBoolean(false)

    private val isLaunchingState = mutableStateOf(true)
    private val launchBannerState = mutableStateOf("正在准备字体与运行环境…")
    private val launchErrorState = mutableStateOf<String?>(null)
    private val crashOutcomeState = mutableStateOf<VnSessionOutcome?>(null)
    private val ctrlLockedState = mutableStateOf(false)
    private val fastForwardModeState = mutableStateOf(FastForwardMode.CTRL)
    private val lockedModifiersState = mutableStateOf<Set<VirtualPcKey>>(emptySet())
    private val viewportBoundsState = mutableStateOf(ViewportBounds())
    private val precisionModeState = mutableStateOf(false)
    private val autoFitWindowState = mutableStateOf(true)
    private val canSwitchToWebState = mutableStateOf(false)
    private val chineseRelayTextState = mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        enterImmersiveMode()

        val gameId = intent.getStringExtra(EXTRA_GAME_ID)
        if (gameId.isNullOrBlank()) {
            finish()
            return
        }

        val initialSettings = app.preferences.settings.value
        precisionModeState.value = initialSettings.gestureConfig.precisionTrackpadMode
        autoFitWindowState.value = initialSettings.gestureConfig.autoFitActiveWindow

        setContent {
            val telemetryCfg by app.preferences.telemetryConfig.collectAsState()
            val liveSettings by app.preferences.settings.collectAsState()
            ShioriBoxTheme(themeMode = liveSettings.themeMode) {
                VnGameScreen(
                    isLaunching = isLaunchingState.value,
                    launchBanner = launchBannerState.value,
                    launchError = launchErrorState.value,
                    ctrlLocked = ctrlLockedState.value,
                    fastForwardMode = fastForwardModeState.value,
                    lockedModifiers = lockedModifiersState.value,
                    viewportBounds = viewportBoundsState.value,
                    sideBarsVisible = liveSettings.showSideQuickBars,
                    precisionMode = precisionModeState.value,
                    autoFitWindow = autoFitWindowState.value,
                    initialCapsuleExpanded = initialSettings.showCapsuleOnLaunch,
                    telemetryActive = telemetryCfg.isActive,
                    canSwitchToWeb = canSwitchToWebState.value,
                    chineseRelayText = chineseRelayTextState.value,
                    crashOutcome = crashOutcomeState.value,
                    gameTitle = currentGame?.title ?: "视觉小说",
                    onTouchViewReady = { view ->
                        touchView = view
                        view.updateGestureConfig(initialSettings.gestureConfig)
                        view.setFastForwardMode(fastForwardModeState.value)
                        view.setOnFastForwardStateChangedListener { held ->
                            runOnUiThread { ctrlLockedState.value = held }
                        }
                        view.setOnLockedModifiersChangedListener { mods ->
                            runOnUiThread { lockedModifiersState.value = mods }
                        }
                        view.setOnViewportBoundsChangedListener { bounds ->
                            runOnUiThread { viewportBoundsState.value = bounds }
                        }
                        view.setOnImeDismissedListener {
                            runOnUiThread { enterImmersiveMode() }
                        }
                        view.setOnNonAsciiTextListener { text ->
                            runOnUiThread { handleNonAsciiImeText(text) }
                        }
                        view.setOnFirstWindowMappedListener {
                            runOnUiThread { isLaunchingState.value = false }
                            scheduleSettledCoverCapture(view)
                        }
                        if (activeSessionRef.get() == null &&
                            crashOutcomeState.value == null &&
                            launchErrorState.value == null &&
                            !activityClosed.get()
                        ) {
                            launchGameById(gameId, view)
                        }
                    },
                    onEsc = { touchView?.sendVirtualKeyTap(VirtualPcKey.ESC) },
                    onRightClick = { touchView?.sendVirtualMouseAction(VirtualMouseAction.RIGHT_CLICK) },
                    onToggleCtrlLock = { touchView?.setFastForwardActive(!ctrlLockedState.value) },
                    onSelectFastForwardMode = { mode ->
                        fastForwardModeState.value = mode
                        touchView?.setFastForwardMode(mode)
                        currentGame?.let { g ->
                            app.repository.persistFastForwardModeAsync(g.gameDirPath, mode)
                        }
                    },
                    onToggleSideBars = {
                        app.preferences.updateShowSideQuickBars(!app.preferences.settings.value.showSideQuickBars)
                    },
                    onVirtualKeyTap = { key -> touchView?.sendVirtualKeyTap(key) },
                    onToggleVirtualModifier = { key -> touchView?.toggleVirtualModifier(key) },
                    onVirtualMouseAction = { action -> touchView?.sendVirtualMouseAction(action) },
                    onReleaseVirtualInputs = { touchView?.releaseAllVirtualInputs() },
                    onBacklog = {
                        val v = touchView
                        if (v != null) {
                            v.sendVirtualMouseAction(VirtualMouseAction.SCROLL_UP)
                        } else {
                            activeSessionRef.get()?.sendMouseScroll(up = true)
                        }
                    },
                    onSendSpace = { touchView?.sendVirtualKeyTap(VirtualPcKey.SPACE) },
                    onToggleAutoFit = {
                        val next = !autoFitWindowState.value
                        autoFitWindowState.value = next
                        touchView?.setAutoFitActiveWindow(next)
                        currentGame?.let { g ->
                            app.repository.persistAutoFitWindowAsync(g.id, next)
                        }
                    },
                    onTogglePrecision = {
                        val next = !precisionModeState.value
                        precisionModeState.value = next
                        val updated = app.preferences.settings.value.gestureConfig.copy(
                            directTouchEnabled = !next,
                            precisionTrackpadMode = next,
                            autoFitActiveWindow = autoFitWindowState.value,
                        )
                        touchView?.updateGestureConfig(updated)
                    },
                    onToggleSoftKeyboard = { showSoftKeyboard() },
                    onOpenChineseRelay = {
                        touchView?.releaseAllVirtualInputs()
                        chineseRelayTextState.value = ""
                    },
                    onCopyChineseRelay = { text ->
                        sendChineseRelayText(text)
                    },
                    onDismissChineseRelay = {
                        chineseRelayTextState.value = null
                        enterImmersiveMode()
                    },
                    onSwitchToWebTrack = { switchToWebTrack(gameId) },
                    onCaptureCover = { captureManualCover(touchView) },
                    onExportSaves = { exportCurrentSaves() },
                    onSubmitManualReport = { tags, note -> submitManualCapsuleReport(tags, note) },
                    onReportCardClosed = { enterImmersiveMode() },
                    onDismissLaunchBanner = { isLaunchingState.value = false },
                    onSafeExit = { stopAndFinish() },
                    onApplyRepairAndRetry = { action -> handleRepairAction(gameId, action) },
                    onExportDiagnostic = { exportDiagnostic(crashOutcomeState.value?.sessionId ?: "launch-err") },
                    onDismissCrash = { finish() },
                )
            }
        }
    }

    private fun launchGameById(gameId: String, view: VnDirectTouchView) {
        if (!launchInProgress.compareAndSet(false, true)) return
        lifecycleScope.launch {
            val tracker = SessionOccupancyTracker()
            occupancyTrackerRef.set(tracker)
            val appRef = app
            val appCtx = applicationContext
            try {
                isLaunchingState.value = true
                launchErrorState.value = null
                crashOutcomeState.value = null
                bestCoverFrameJpeg.set(null)
                launchBannerState.value = "正在校验运行环境…"

                val storedGame = appRef.repository.getGame(gameId)
                if (storedGame == null) {
                    Toast.makeText(this@VnGameActivity, "未找到作品记录", Toast.LENGTH_SHORT).show()
                    finish()
                    return@launch
                }
                val game = appRef.repository.resolveLaunchEntry(storedGame)
                currentGame = game
                autoFitWindowState.value = game.autoFitWindow
                view.setAutoFitActiveWindow(game.autoFitWindow)
                val savedFfMode = game.parsedFastForwardMode()
                fastForwardModeState.value = savedFfMode
                view.setFastForwardMode(savedFfMode)
                launchBannerState.value = "正在启动《${game.title}》…"

                val launchRulesVersion = HotfixRulesHolder.current()?.rulesVersion
                val session = withContext(Dispatchers.IO) {
                    runCatching {
                        if (activityClosed.get()) return@runCatching null
                        val sessionId = UUID.randomUUID().toString()
                        val acquired = appRef.repository.acquireSessionOccupancy(game.gameDirPath, sessionId)
                        if (!acquired) {
                            val stateErr = appRef.fastGameStorageManager.getStateForDir(game.gameDirPath)?.lastSyncErrorZh
                            error(stateErr ?: "该作品正在同步或存在待处理的存档冲突，请先返回详情页处理")
                        }
                        check(tracker.markAcquired(game.gameDirPath, sessionId)) { "会话状态异常" }

                        if (activityClosed.get()) {
                            tracker.abortIfPrelaunchAndJoin(appRef.appIoScope) { token ->
                                appRef.repository.abortSessionOccupancy(token.dirPath, token.sessionId)
                            }
                            return@runCatching null
                        }

                        val webCapable = runCatching {
                            appRef.repository.probeWebGame(game).canRunInNativeWebView
                        }.getOrDefault(false)
                        runOnUiThread { canSwitchToWebState.value = webCapable }

                        val frozenAnchor = appRef.telemetryCoordinator.captureSessionAnchor(game)
                        sessionAnchor = frozenAnchor

                        val verbose = appRef.preferences.settings.value.verboseDiagnostics
                        val request = appRef.repository.buildLaunchRequest(
                            entity = game,
                            verboseDiagnostics = verbose,
                            activeSessionId = sessionId,
                        )

                        val started = appRef.launchOrchestrator.startSession(
                            request = request,
                            surfaceHost = view,
                            onLogLine = { line ->
                                val nextStage = when {
                                    line.contains("wineboot", ignoreCase = true) ->
                                        "正在初始化运行容器…"
                                    line.contains("DXVK:", ignoreCase = true) ||
                                        line.contains("winevulkan", ignoreCase = true) ->
                                        "正在初始化图形渲染层…"
                                    line.contains("UnityMemory", ignoreCase = true) ||
                                        line.contains("UnityPlayer", ignoreCase = true) ->
                                        "正在加载引擎资源（首次约需 15–25 秒）…"
                                    line.contains("Assembly-CSharp", ignoreCase = true) ->
                                        "即将进入作品画面…"
                                    line.contains("--type=renderer", ignoreCase = true) ||
                                        line.contains("--type=gpu-process", ignoreCase = true) ->
                                        "正在拉起画面渲染进程…"
                                    else -> null
                                }
                                if (nextStage != null) {
                                    runOnUiThread {
                                        if (isLaunchingState.value) {
                                            launchBannerState.value = nextStage
                                        }
                                    }
                                }
                            },
                            onStage = { stage ->
                                runOnUiThread { launchBannerState.value = stage }
                            },
                            onFinished = { outcome ->
                                val coverAtExit = outcome.lastCanvasSnapshot
                                    ?.takeIf(::isUsableCoverFrame)
                                    ?.jpegBytes
                                    ?: bestCoverFrameJpeg.get()

                                tracker.beginStartedExitCleanup(
                                    scope = appRef.appIoScope,
                                    markPendingSync = { token ->
                                        appRef.fastGameStorageManager.markSessionPendingSync(token.dirPath, token.sessionId)
                                    },
                                    syncAndReleaseAction = { token ->
                                        try {
                                            if (coverAtExit != null) {
                                                runCatching {
                                                    appRef.repository.saveAutoExitCover(game.gameDirPath, coverAtExit)
                                                }
                                            }
                                            val syncResult = runCatching {
                                                appRef.fastGameStorageManager.syncModifiedFilesBackToExternal(
                                                    externalDirPath = token.dirPath,
                                                    sessionId = token.sessionId,
                                                )
                                            }.getOrElse { Result.failure(it) }
                                            syncResult.onSuccess { sync ->
                                                val notice = when {
                                                    sync.conflicts.isNotEmpty() ->
                                                        "《${game.title}》检测到 ${sync.conflicts.size} 处双端存档冲突，已保留双份，请前往详情页选择保留版本"
                                                    sync.skippedLargeFiles.isNotEmpty() ->
                                                        "《${game.title}》有 ${sync.skippedLargeFiles.size} 个大存档未自动回写，请前往详情页处理"
                                                    else -> null
                                                }
                                                if (notice != null) {
                                                    appRef.emitFastStorageNotice(notice)
                                                    withContext(Dispatchers.Main) {
                                                        Toast.makeText(appCtx, notice, Toast.LENGTH_LONG).show()
                                                    }
                                                }
                                            }.onFailure { err ->
                                                val notice = "《${game.title}》存档回写失败，已保留高速副本：${err.message ?: "请前往详情页重试"}"
                                                appRef.emitFastStorageNotice(notice)
                                                withContext(Dispatchers.Main) {
                                                    Toast.makeText(appCtx, notice, Toast.LENGTH_LONG).show()
                                                }
                                            }
                                        } finally {
                                            appRef.repository.releaseSessionOccupancy(token.dirPath, token.sessionId)
                                        }
                                    },
                                )

                                runOnUiThread {
                                    activeSessionRef.set(null)
                                    view.attachSession(null)
                                    ctrlLockedState.value = false
                                    isLaunchingState.value = false

                                    val isRegistryHelper = GameDirectoryScanner.isRegistryHelper(request.executableFile)
                                    val (recordedExitCode, recordedDiagnosisTitle) =
                                        resolveRecordedSessionExit(outcome, isRegistryHelper)
                                    appRef.repository.recordSessionAsync(
                                        gameId = game.id,
                                        durationMs = outcome.durationMs,
                                        exitCode = recordedExitCode,
                                        diagnosisTitle = recordedDiagnosisTitle,
                                    )
                                    appRef.telemetryCoordinator.enqueueSessionExitAsync(
                                        game = game,
                                        outcome = outcome,
                                        anchor = frozenAnchor,
                                    )

                                    if (shouldShowCrashDoctor(outcome)) {
                                        crashOutcomeState.value = outcome
                                    } else if (!exitingForSwitch.get() && !isFinishing && !isDestroyed) {
                                        if (isRegistryHelper && !outcome.userStopped &&
                                            outcome.findings.isEmpty() && recordedExitCode == 0
                                        ) {
                                            Toast.makeText(appCtx, "注册表工具已执行完毕", Toast.LENGTH_SHORT).show()
                                        }
                                        finish()
                                    }
                                }
                            },
                        )
                        tracker.markStarted()
                        if (activityClosed.get()) {
                            started.stopGracefully("ACTIVITY_CLOSED_EARLY")
                            return@runCatching null
                        }
                        val previous = activeSessionRef.getAndSet(started)
                        previous?.let { stopSessionAsync(it, "SUPERSEDED_BY_NEW_SESSION") }
                        if (activityClosed.get()) {
                            activeSessionRef.getAndSet(null)?.stopGracefully("ACTIVITY_CLOSED_EARLY")
                            return@runCatching null
                        }
                        runCatching { appRef.hotfixRulesSyncer.markGamePrepareHealthy(launchRulesVersion) }
                        started
                    }
                }.getOrElse { err ->
                    if (err is CancellationException) {
                        tracker.abortIfPrelaunchAndJoin(appRef.appIoScope) { token ->
                            appRef.repository.abortSessionOccupancy(token.dirPath, token.sessionId)
                        }
                        throw err
                    }
                    runCatching { appRef.hotfixRulesSyncer.recordGamePrepareCrash(launchRulesVersion) }
                    tracker.abortIfPrelaunchAndJoin(appRef.appIoScope) { token ->
                        appRef.repository.abortSessionOccupancy(token.dirPath, token.sessionId)
                    }
                    if (!activityClosed.get()) {
                        isLaunchingState.value = false
                        launchErrorState.value = err.message ?: "启动过程中出现未知异常，请导出诊断包排查"
                    }
                    return@launch
                }

                if (session == null || activityClosed.get()) {
                    tracker.abortIfPrelaunchAndJoin(appRef.appIoScope) { token ->
                        appRef.repository.abortSessionOccupancy(token.dirPath, token.sessionId)
                    }
                    return@launch
                }

                view.attachSession(session)
                view.setAutoFitActiveWindow(autoFitWindowState.value)
                view.postDelayed({ isLaunchingState.value = false }, 45_000L)
            } finally {
                if (tracker.stage == SessionOccupancyStage.ACQUIRED_PRELAUNCH) {
                    withContext(NonCancellable) {
                        tracker.abortIfPrelaunchAndJoin(appRef.appIoScope) { token ->
                            appRef.repository.abortSessionOccupancy(token.dirPath, token.sessionId)
                        }
                    }
                }
                launchInProgress.set(false)
                tracker.completeLaunchHandover()
            }
        }
    }

    private fun scheduleSettledCoverCapture(view: VnDirectTouchView) {
        lifecycleScope.launch(Dispatchers.IO) {
            delay(2_600L)
            if (activityClosed.get() || activeSessionRef.get() == null) return@launch
            val snap = runCatching { view.captureCanvasSnapshot(maxDimension = 640, timeoutMs = 260L) }.getOrNull()
            if (isUsableCoverFrame(snap)) {
                bestCoverFrameJpeg.set(snap?.jpegBytes)
            }
        }
    }

    private fun captureManualCover(view: VnDirectTouchView?) {
        val game = currentGame ?: return
        if (view == null) return
        lifecycleScope.launch(Dispatchers.IO) {
            val snap = runCatching { view.captureCanvasSnapshot(maxDimension = 640, timeoutMs = 400L) }.getOrNull()
            val bytes = snap?.jpegBytes?.takeIf { it.isNotEmpty() }
            val ok = if (bytes != null) {
                runCatching { app.repository.saveCustomCover(game.gameDirPath, bytes) }.getOrDefault(false)
            } else {
                false
            }
            withContext(Dispatchers.Main) {
                Toast.makeText(
                    this@VnGameActivity,
                    if (ok) "已将当前画面设为作品封面" else "未能截取有效画面，请稍后再试",
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
    }

    private fun exportCurrentSaves() {
        val game = currentGame ?: return
        lifecycleScope.launch {
            val result = app.repository.exportSaves(game)
            result.onSuccess { (zipFile, manifest) ->
                val uri = FileProvider.getUriForFile(this@VnGameActivity, "${packageName}.fileprovider", zipFile)
                val shareIntent = Intent(Intent.ACTION_SEND).apply {
                    type = "application/zip"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                Toast.makeText(this@VnGameActivity, "已打包 ${manifest.entries.size} 个存档文件", Toast.LENGTH_SHORT).show()
                startActivity(Intent.createChooser(shareIntent, "导出作品存档"))
            }.onFailure { err ->
                Toast.makeText(this@VnGameActivity, "导出存档失败：${err.message}", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun switchToWebTrack(gameId: String) {
        lifecycleScope.launch {
            app.repository.updateLaunchTrack(gameId, LaunchTrack.NATIVE_WEBVIEW)
            stopAndFinish(launchAfter = WebVnGameActivity.createIntent(this@VnGameActivity, gameId))
        }
    }

    private fun handleRepairAction(gameId: String, action: RepairActionType) {
        when (action) {
            RepairActionType.EXPORT_DIAGNOSTIC_BUNDLE -> {
                exportDiagnostic(crashOutcomeState.value?.sessionId ?: "repair")
                return
            }
            RepairActionType.INSTALL_VC_REDIST -> {
                val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://aka.ms/vs/17/release/vc_redist.x86.exe"))
                runCatching { startActivity(intent) }
                return
            }
            RepairActionType.OPEN_RUNTIME_DX9,
            RepairActionType.OPEN_RUNTIME_PREFIX -> {
                startActivity(MainActivity.createIntent(this, TopDestination.RUNTIME))
                finish()
                return
            }
            RepairActionType.SWITCH_TRACK_WEBVIEW -> {
                if (!repairInProgress.compareAndSet(false, true)) return
                lifecycleScope.launch {
                    try {
                        app.repository.applyRepairAction(gameId, action)
                        occupancyTrackerRef.get().awaitCleanup()
                        startActivity(WebVnGameActivity.createIntent(this@VnGameActivity, gameId))
                        finish()
                    } finally {
                        repairInProgress.set(false)
                    }
                }
                return
            }
            RepairActionType.SWITCH_TRACK_WINDOWS,
            RepairActionType.DISABLE_VIDEO_SAFE_MODE,
            RepairActionType.ENABLE_VIRTUAL_CDROM,
            RepairActionType.SWITCH_LOCALE_JP,
            RepairActionType.SWITCH_LOCALE_ZH_CN,
            RepairActionType.ENABLE_HOOK_DLLS,
            RepairActionType.ENABLE_VIDEO_SAFE_MODE,
            RepairActionType.SWITCH_RENDERER_WINED3D,
            RepairActionType.SWITCH_DRIVER_SYSTEM,
            RepairActionType.SWITCH_WINE_WOW64_BOX64 -> {
                if (!repairInProgress.compareAndSet(false, true)) return
                lifecycleScope.launch {
                    try {
                        app.repository.applyRepairAction(gameId, action)
                        occupancyTrackerRef.get().awaitCleanup()
                        val view = touchView ?: return@launch
                        crashOutcomeState.value = null
                        launchGameById(gameId, view)
                    } finally {
                        repairInProgress.set(false)
                    }
                }
            }
        }
    }

    private fun exportDiagnostic(sessionId: String) {
        lifecycleScope.launch {
            val extra = crashOutcomeState.value?.rawLogSnippet?.let { mapOf("last-session.log" to it) }
                ?: emptyMap()
            val rawDebug = app.preferences.settings.value.verboseDiagnostics
            app.repository.exportDiagnosticBundle(sessionId, currentGame, extra, rawDebugMode = rawDebug)
                .onSuccess { zip ->
                    val uri = FileProvider.getUriForFile(
                        this@VnGameActivity,
                        "${packageName}.fileprovider",
                        zip,
                    )
                    val shareIntent = Intent(Intent.ACTION_SEND).apply {
                        type = "application/zip"
                        putExtra(Intent.EXTRA_STREAM, uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    val shareTitle = if (rawDebug) "分享完整调试诊断包" else "分享脱敏诊断包"
                    startActivity(Intent.createChooser(shareIntent, shareTitle))
                }
                .onFailure {
                    Toast.makeText(this@VnGameActivity, "导出失败：${it.message}", Toast.LENGTH_SHORT).show()
                }
        }
    }

    private fun submitManualCapsuleReport(
        tags: Set<ReportPhenomenonTag>,
        note: String,
    ) {
        if (!app.preferences.telemetryConfig.value.isActive) return
        enterImmersiveMode()
        if (!manualReportInFlight.compareAndSet(false, true)) {
            Toast.makeText(this, "正在上报当前现场，请稍候", Toast.LENGTH_SHORT).show()
            return
        }
        val appRef = app
        val appContext = applicationContext
        val busyFlag = manualReportInFlight
        val gameSnapshot = currentGame
        val sessionSnapshot = activeSessionRef.get()
        val anchorSnapshot = sessionAnchor
        val tagsSnapshot = tags.toSet()
        val cleanNote = note.trim()

        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                val result = runCatching {
                    appRef.telemetryCoordinator.submitManualCapsuleReport(
                        game = gameSnapshot,
                        session = sessionSnapshot,
                        tags = tagsSnapshot,
                        note = cleanNote,
                        anchor = anchorSnapshot,
                    )
                }.fold(
                    onSuccess = { it },
                    onFailure = { Result.failure(it) },
                )
                val toastText = result.fold(
                    onSuccess = { msg -> msg.ifBlank { "现场已上报" } },
                    onFailure = { err -> "上报失败：${err.message ?: "请稍后重试"}" },
                )
                withContext(Dispatchers.Main) {
                    Toast.makeText(appContext, toastText, Toast.LENGTH_SHORT).show()
                }
            } finally {
                busyFlag.set(false)
            }
        }
    }

    private fun handleNonAsciiImeText(text: String) {
        if (text.isBlank()) return
        val delivered = runCatching { activeSessionRef.get()?.sendUnicodeText(text) == true }.getOrDefault(false)
        if (delivered) return
        copyTextToClipboard(text)
        chineseRelayTextState.value = text
        Toast.makeText(this, "直输暂未接受，已复制到剪贴板，可在作品输入框内粘贴", Toast.LENGTH_SHORT).show()
    }

    private fun sendChineseRelayText(text: String) {
        if (text.isBlank()) return
        val delivered = runCatching { activeSessionRef.get()?.sendUnicodeText(text) == true }.getOrDefault(false)
        chineseRelayTextState.value = null
        enterImmersiveMode()
        if (delivered) {
            Toast.makeText(this, "已发送中文文本到作品", Toast.LENGTH_SHORT).show()
        } else {
            copyTextToClipboard(text)
            Toast.makeText(this, "当前窗口暂未接受直输，已复制到剪贴板，可在输入框内粘贴", Toast.LENGTH_SHORT).show()
        }
    }

    private fun copyTextToClipboard(text: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        cm.setPrimaryClip(ClipData.newPlainText("ShioriBox", text))
    }

    private fun showSoftKeyboard() {
        val v = touchView ?: window.decorView
        v.requestFocus()
        WindowInsetsControllerCompat(window, v).show(WindowInsetsCompat.Type.ime())
    }

    private fun stopSessionAsync(sessionToStop: ActiveVnSession?, reason: String = "USER_STOP") {
        if (sessionToStop == null) return
        Thread({
            runCatching { sessionToStop.stopGracefully(reason) }
        }, "shioribox-stop").apply { isDaemon = true }.start()
    }

    private fun stopAndFinish(launchAfter: Intent? = null) {
        if (launchAfter != null && !exitingForSwitch.compareAndSet(false, true)) return
        activityClosed.set(true)
        val s = activeSessionRef.getAndSet(null)
        val tracker = occupancyTrackerRef.get()
        val v = touchView
        if (v != null && bestCoverFrameJpeg.get() == null) {
            val snap = runCatching { v.captureCanvasSnapshot(640, 120L) }.getOrNull()
            if (isUsableCoverFrame(snap)) {
                bestCoverFrameJpeg.set(snap?.jpegBytes)
            }
        }
        if (s != null && app.preferences.settings.value.verboseDiagnostics) {
            runCatching { s.prepareExitCanvasBeforeSurfaceDetach(140L) }
        }
        touchView?.releaseAllVirtualInputs()
        touchView?.attachSession(null)
        if (launchAfter != null) {
            val appRef = app
            appRef.appIoScope.launch {
                withContext(NonCancellable) {
                    if (s != null) {
                        runCatching { s.stopGracefully("SWITCH_TRACK_EXIT") }
                    } else if (launchInProgress.get()) {
                        // Let the in-flight launch coroutine own handover: it will either stop the newly
                        // started process (and run full exit sync) or cleanly abort prelaunch occupancy.
                        tracker.awaitLaunchHandover()
                    } else {
                        tracker.abortIfPrelaunchAsync(appRef.appIoScope) { token ->
                            appRef.repository.abortSessionOccupancy(token.dirPath, token.sessionId)
                        }
                    }
                    tracker.awaitCleanup()
                }
                withContext(Dispatchers.Main) {
                    if (!isDestroyed) {
                        runCatching { startActivity(launchAfter) }
                        finish()
                    }
                }
            }
        } else {
            if (s != null) {
                stopSessionAsync(s, "USER_SAFE_EXIT")
            } else if (!launchInProgress.get()) {
                tracker.abortIfPrelaunchAsync(app.appIoScope) { token ->
                    app.repository.abortSessionOccupancy(token.dirPath, token.sessionId)
                }
            }
            finish()
        }
    }

    override fun onResume() {
        super.onResume()
        enterImmersiveMode()
        touchView?.onHostResume()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) {
            touchView?.releaseAllVirtualInputs()
        }
    }

    override fun onPause() {
        touchView?.onHostPause()
        super.onPause()
    }

    override fun onDestroy() {
        activityClosed.set(true)
        val s = activeSessionRef.getAndSet(null)
        val tracker = occupancyTrackerRef.get()
        touchView?.releaseAllVirtualInputs()
        touchView?.setOnFastForwardStateChangedListener(null)
        touchView?.setOnLockedModifiersChangedListener(null)
        touchView?.setOnViewportBoundsChangedListener(null)
        touchView?.setOnFirstWindowMappedListener(null)
        touchView?.setOnImeDismissedListener(null)
        touchView?.setOnNonAsciiTextListener(null)
        if (s != null) {
            stopSessionAsync(s, "ACTIVITY_DESTROY")
        } else {
            tracker.abortIfPrelaunchAsync(app.appIoScope) { token ->
                app.repository.abortSessionOccupancy(token.dirPath, token.sessionId)
            }
        }
        super.onDestroy()
    }

    private fun enterImmersiveMode() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.hide(WindowInsetsCompat.Type.systemBars())
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }

    companion object {
        private const val EXTRA_GAME_ID = "extra_game_id"

        fun createIntent(context: Context, gameId: String): Intent =
            Intent(context, VnGameActivity::class.java).putExtra(EXTRA_GAME_ID, gameId)

        internal fun isUsableCoverFrame(snap: CanvasFrameSnapshot?): Boolean {
            if (snap == null || snap.jpegBytes?.isNotEmpty() != true) return false
            if (snap.blackRatio >= 0f && snap.blackRatio >= 0.85f) return false
            if (snap.meanLuma >= 0f && snap.meanLuma <= 10f) return false
            return true
        }
    }
}

@Composable
private fun VnGameScreen(
    isLaunching: Boolean,
    launchBanner: String,
    launchError: String?,
    ctrlLocked: Boolean,
    fastForwardMode: FastForwardMode,
    lockedModifiers: Set<VirtualPcKey>,
    viewportBounds: ViewportBounds,
    sideBarsVisible: Boolean,
    precisionMode: Boolean,
    autoFitWindow: Boolean,
    initialCapsuleExpanded: Boolean,
    telemetryActive: Boolean,
    canSwitchToWeb: Boolean,
    chineseRelayText: String?,
    crashOutcome: VnSessionOutcome?,
    gameTitle: String,
    onTouchViewReady: (VnDirectTouchView) -> Unit,
    onEsc: () -> Unit,
    onRightClick: () -> Unit,
    onToggleCtrlLock: () -> Unit,
    onSelectFastForwardMode: (FastForwardMode) -> Unit,
    onToggleSideBars: () -> Unit,
    onVirtualKeyTap: (VirtualPcKey) -> Unit,
    onToggleVirtualModifier: (VirtualPcKey) -> Unit,
    onVirtualMouseAction: (VirtualMouseAction) -> Unit,
    onReleaseVirtualInputs: () -> Unit,
    onBacklog: () -> Unit,
    onSendSpace: () -> Unit,
    onToggleAutoFit: () -> Unit,
    onTogglePrecision: () -> Unit,
    onToggleSoftKeyboard: () -> Unit,
    onOpenChineseRelay: () -> Unit,
    onCopyChineseRelay: (String) -> Unit,
    onDismissChineseRelay: () -> Unit,
    onSwitchToWebTrack: () -> Unit,
    onCaptureCover: () -> Unit,
    onExportSaves: () -> Unit,
    onSubmitManualReport: (Set<ReportPhenomenonTag>, String) -> Unit,
    onReportCardClosed: () -> Unit,
    onDismissLaunchBanner: () -> Unit,
    onSafeExit: () -> Unit,
    onApplyRepairAndRetry: (RepairActionType) -> Unit,
    onExportDiagnostic: () -> Unit,
    onDismissCrash: () -> Unit,
) {
    var capsuleExpanded by remember { mutableStateOf(initialCapsuleExpanded) }
    var moreMenuExpanded by remember { mutableStateOf(false) }
    var fastForwardPickerExpanded by remember { mutableStateOf(false) }
    var keypadVisible by remember { mutableStateOf(false) }
    var showReportSheet by remember { mutableStateOf(false) }
    var showExitConfirm by remember { mutableStateOf(false) }

    LaunchedEffect(crashOutcome, launchError) {
        if (crashOutcome != null || launchError != null) {
            onReleaseVirtualInputs()
            showReportSheet = false
            moreMenuExpanded = false
            fastForwardPickerExpanded = false
            keypadVisible = false
            showExitConfirm = false
        }
    }

    // 拦截系统侧滑返回，避免误触直接杀掉正在阅读的作品
    BackHandler(enabled = crashOutcome == null && launchError == null) {
        when {
            chineseRelayText != null -> onDismissChineseRelay()
            showReportSheet -> {
                showReportSheet = false
                onReportCardClosed()
            }
            keypadVisible -> keypadVisible = false
            fastForwardPickerExpanded -> fastForwardPickerExpanded = false
            moreMenuExpanded -> moreMenuExpanded = false
            else -> {
                onReleaseVirtualInputs()
                showExitConfirm = true
            }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF0A0B0F)),
    ) {
        AndroidView(
            factory = { ctx ->
                VnDirectTouchView(ctx).also(onTouchViewReady)
            },
            modifier = Modifier.fillMaxSize(),
        )

        // 启动过渡轻遮罩
        var elapsedSec by remember(isLaunching) { mutableIntStateOf(0) }
        LaunchedEffect(isLaunching) {
            if (isLaunching) {
                elapsedSec = 0
                while (true) {
                    delay(1_000L)
                    elapsedSec++
                }
            }
        }
        AnimatedVisibility(
            visible = isLaunching,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.align(Alignment.Center),
        ) {
            Surface(
                onClick = onDismissLaunchBanner,
                color = Color(0xCC161820),
                shape = RoundedCornerShape(20.dp),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 22.dp, vertical = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(22.dp),
                        strokeWidth = 2.5.dp,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = launchBanner,
                            style = MaterialTheme.typography.bodyLarge,
                            color = Color(0xFFF1EDE6),
                        )
                        if (elapsedSec >= 2) {
                            Text(
                                text = "后台加载中 · 已耗时 ${elapsedSec}s（点此可隐藏）",
                                style = MaterialTheme.typography.labelMedium,
                                color = Color(0xFFA9A39A),
                            )
                        }
                    }
                }
            }
        }

        // 可选左右黑边拇指快捷栏（4:3 黑边零遮挡，小键盘展开或出错时自动隐去）
        SideQuickBars(
            visible = sideBarsVisible && crashOutcome == null && launchError == null,
            viewportBounds = viewportBounds,
            isWebTrack = false,
            ctrlLocked = ctrlLocked,
            fastForwardMode = fastForwardMode,
            precisionMode = precisionMode,
            keypadVisible = keypadVisible,
            onEsc = onEsc,
            onRightClick = onRightClick,
            onBacklog = onBacklog,
            onToggleCtrlLock = onToggleCtrlLock,
            onOpenFastForwardPicker = {
                capsuleExpanded = true
                moreMenuExpanded = false
                keypadVisible = false
                fastForwardPickerExpanded = true
            },
            onTogglePrecision = onTogglePrecision,
            onToggleKeypad = {
                val next = !keypadVisible
                if (next) {
                    moreMenuExpanded = false
                    fastForwardPickerExpanded = false
                }
                keypadVisible = next
            },
        )

        // 折叠式 PC 功能小键盘（底置控高，不遮挡上半游戏菜单视野）
        PcFunctionKeypad(
            visible = keypadVisible && crashOutcome == null && launchError == null,
            lockedModifiers = lockedModifiers,
            onKeyTap = onVirtualKeyTap,
            onToggleModifier = onToggleVirtualModifier,
            onMouseAction = onVirtualMouseAction,
            onDismiss = { keypadVisible = false },
        )

        // 共享贴边「栞」悬浮控制条
        GameControlOverlay(
            expanded = capsuleExpanded,
            onExpandedChange = { capsuleExpanded = it },
            moreMenuExpanded = moreMenuExpanded,
            onMoreMenuExpandedChange = { moreMenuExpanded = it },
            ctrlLocked = ctrlLocked,
            isWebTrack = false,
            autoFitWindow = autoFitWindow,
            precisionMode = precisionMode,
            telemetryActive = telemetryActive,
            showReportSheet = showReportSheet,
            switchTrackLabel = if (canSwitchToWeb) "切轻运行舱" else null,
            fastForwardMode = fastForwardMode,
            fastForwardPickerExpanded = fastForwardPickerExpanded,
            onFastForwardPickerExpandedChange = { fastForwardPickerExpanded = it },
            onSelectFastForwardMode = onSelectFastForwardMode,
            sideBarsVisible = sideBarsVisible,
            onToggleSideBars = onToggleSideBars,
            keypadVisible = keypadVisible,
            onToggleKeypad = {
                val next = !keypadVisible
                if (next) {
                    moreMenuExpanded = false
                    fastForwardPickerExpanded = false
                }
                keypadVisible = next
            },
            onEsc = onEsc,
            onToggleCtrlLock = onToggleCtrlLock,
            onBacklog = onBacklog,
            onToggleSoftKeyboard = {
                onReleaseVirtualInputs()
                keypadVisible = false
                onToggleSoftKeyboard()
            },
            onRightClick = onRightClick,
            onSendSpace = onSendSpace,
            onToggleAutoFit = onToggleAutoFit,
            onTogglePrecision = onTogglePrecision,
            onOpenChineseRelay = {
                keypadVisible = false
                fastForwardPickerExpanded = false
                onOpenChineseRelay()
            },
            onSwitchTrack = onSwitchToWebTrack,
            onCaptureCover = onCaptureCover,
            onExportSaves = onExportSaves,
            onToggleReportSheet = {
                val next = !showReportSheet
                if (next) {
                    onReleaseVirtualInputs()
                    keypadVisible = false
                    fastForwardPickerExpanded = false
                }
                showReportSheet = next
                if (!next) onReportCardClosed()
            },
            onRequestExit = {
                onReleaseVirtualInputs()
                keypadVisible = false
                fastForwardPickerExpanded = false
                showExitConfirm = true
            },
        )

        // 中文输入中转条（顶部居中，不遮挡底部对话框）
        AnimatedVisibility(
            visible = chineseRelayText != null,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier
                .align(Alignment.TopCenter)
                .safeDrawingPadding()
                .padding(top = 64.dp, start = 16.dp, end = 16.dp),
        ) {
            ChineseTextRelayCard(
                initialText = chineseRelayText.orEmpty(),
                onCopyAndSend = onCopyChineseRelay,
                onDismiss = onDismissChineseRelay,
            )
        }

        // 悬浮胶囊快捷现象上报浮卡
        if (telemetryActive) {
            AnimatedVisibility(
                visible = showReportSheet,
                enter = fadeIn(),
                exit = fadeOut(),
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .safeDrawingPadding()
                    .padding(
                        top = if (capsuleExpanded) 64.dp else 12.dp,
                        start = 16.dp,
                        end = 16.dp,
                    ),
            ) {
                QuickReportCard(
                    onDismiss = {
                        showReportSheet = false
                        onReportCardClosed()
                    },
                    onSubmit = { tags, note ->
                        showReportSheet = false
                        onSubmitManualReport(tags, note)
                    },
                )
            }
        }

        // 退出二次确认弹窗
        if (showExitConfirm) {
            GameExitConfirmDialog(
                gameTitle = gameTitle,
                onConfirmExit = {
                    showExitConfirm = false
                    onSafeExit()
                },
                onDismiss = { showExitConfirm = false },
            )
        }

        // 启动前异常提示弹窗
        if (launchError != null) {
            AlertDialog(
                onDismissRequest = onDismissCrash,
                title = { Text("《$gameTitle》未能启动") },
                text = { Text(launchError) },
                confirmButton = {
                    Button(onClick = onExportDiagnostic) {
                        Text("导出诊断包")
                    }
                },
                dismissButton = {
                    TextButton(onClick = onDismissCrash) {
                        Text("返回书架")
                    }
                },
            )
        }

        // 闪退自动诊断弹窗（横屏自适应双栏）
        if (crashOutcome != null && crashOutcome.findings.isNotEmpty()) {
            CrashDoctorDialog(
                gameTitle = gameTitle,
                exitCode = crashOutcome.exitCode,
                findings = crashOutcome.findings,
                onApplyRepairAndRetry = onApplyRepairAndRetry,
                onExportDiagnostic = onExportDiagnostic,
                onDismiss = onDismissCrash,
            )
        }
    }
}
