package io.github.caqingtgas.shioribox.ui.game

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.KeyEvent
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.MenuOpen
import androidx.compose.material.icons.rounded.AspectRatio
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.FastForward
import androidx.compose.material.icons.rounded.FitScreen
import androidx.compose.material.icons.rounded.Keyboard
import androidx.compose.material.icons.rounded.Mouse
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.TouchApp
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.FileProvider
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import io.github.caqingtgas.shioribox.BuildConfig
import io.github.caqingtgas.shioribox.ShioriBoxApplication
import io.github.caqingtgas.shioribox.core.doctor.RepairActionType
import io.github.caqingtgas.shioribox.data.GameEntryEntity
import io.github.caqingtgas.shioribox.diag.RegistryBaselineSnapshot
import io.github.caqingtgas.shioribox.diag.ReportPhenomenonTag
import io.github.caqingtgas.shioribox.runtime.ActiveVnSession
import io.github.caqingtgas.shioribox.runtime.VnDirectTouchView
import io.github.caqingtgas.shioribox.runtime.VnSessionOutcome
import io.github.caqingtgas.shioribox.ui.theme.ShioriBoxTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class VnGameActivity : ComponentActivity() {

    private val app by lazy { application as ShioriBoxApplication }
    private val activeSessionRef = AtomicReference<ActiveVnSession?>(null)
    private val activityClosed = AtomicBoolean(false)
    private var touchView: VnDirectTouchView? = null
    private var currentGame: GameEntryEntity? = null
    @Volatile
    private var sessionRegBaseline: RegistryBaselineSnapshot? = null
    private val launchInProgress = AtomicBoolean(false)
    private val manualReportInFlight = AtomicBoolean(false)

    private val isLaunchingState = mutableStateOf(true)
    private val launchBannerState = mutableStateOf("正在装配 CJK 字体、区域与兼容环境…")
    private val launchErrorState = mutableStateOf<String?>(null)
    private val crashOutcomeState = mutableStateOf<VnSessionOutcome?>(null)
    private val ctrlLockedState = mutableStateOf(false)
    private val precisionModeState = mutableStateOf(false)
    private val autoFitWindowState = mutableStateOf(true)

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
            ShioriBoxTheme(themeMode = initialSettings.themeMode) {
                VnGameScreen(
                    isLaunching = isLaunchingState.value,
                    launchBanner = launchBannerState.value,
                    launchError = launchErrorState.value,
                    ctrlLocked = ctrlLockedState.value,
                    precisionMode = precisionModeState.value,
                    autoFitWindow = autoFitWindowState.value,
                    initialCapsuleExpanded = initialSettings.showCapsuleOnLaunch,
                    telemetryActive = telemetryCfg.isActive,
                    crashOutcome = crashOutcomeState.value,
                    gameTitle = currentGame?.title ?: "视觉小说",
                    onTouchViewReady = { view ->
                        touchView = view
                        view.updateGestureConfig(initialSettings.gestureConfig)
                        view.setOnCtrlStateChangedListener { held ->
                            runOnUiThread { ctrlLockedState.value = held }
                        }
                        view.setOnFirstWindowMappedListener {
                            runOnUiThread { isLaunchingState.value = false }
                        }
                        if (activeSessionRef.get() == null &&
                            crashOutcomeState.value == null &&
                            launchErrorState.value == null &&
                            !activityClosed.get()
                        ) {
                            launchGameById(gameId, view)
                        }
                    },
                    onRightClick = { touchView?.triggerRightClickCenter() },
                    onToggleCtrlLock = {
                        val next = !ctrlLockedState.value
                        ctrlLockedState.value = next
                        touchView?.setCtrlSkipLocked(next)
                    },
                    onSendSpace = { touchView?.triggerKeyPress(KeyEvent.KEYCODE_SPACE) },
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
            try {
                isLaunchingState.value = true
                launchErrorState.value = null
                crashOutcomeState.value = null
                launchBannerState.value = "正在校验运行时与 CJK 字体环境…"

                val game = app.repository.getGame(gameId)
                if (game == null) {
                    Toast.makeText(this@VnGameActivity, "未找到游戏记录", Toast.LENGTH_SHORT).show()
                    finish()
                    return@launch
                }
                currentGame = game
                autoFitWindowState.value = game.autoFitWindow
                view.setAutoFitActiveWindow(game.autoFitWindow)
                launchBannerState.value = "正在启动《${game.title}》…"

                val launchRulesVersion = io.github.caqingtgas.shioribox.core.rules.HotfixRulesHolder.current()?.rulesVersion
                val session = withContext(Dispatchers.IO) {
                    runCatching {
                        if (activityClosed.get()) return@runCatching null
                        val verbose = app.preferences.settings.value.verboseDiagnostics
                        val telemetryActive = app.preferences.telemetryConfig.value.isActive
                        val request = app.repository.buildLaunchRequest(game, verboseDiagnostics = verbose)
                        val fastRootPath = runCatching {
                            app.runtimeManager.getFastGamesDir().canonicalFile.path
                        }.getOrNull()
                        val launchedFromFastStorage = fastRootPath != null &&
                            request.gameDir.canonicalPath.startsWith(fastRootPath + File.separator)
                        val appRef = app
                        val appCtx = applicationContext
                        sessionRegBaseline = if (telemetryActive) {
                            runCatching { app.telemetryCoordinator.captureRegistryBaseline() }.getOrNull()
                        } else {
                            null
                        }
                        val started = app.launchOrchestrator.startSession(
                            request = request,
                            surfaceHost = view,
                            onLogLine = { line ->
                                val nextStage = when {
                                    line.contains("wineboot", ignoreCase = true) ->
                                        "正在初始化 Wine 容器…"
                                    line.contains("DXVK:", ignoreCase = true) ||
                                        line.contains("winevulkan", ignoreCase = true) ->
                                        "正在初始化图形驱动（DXVK / Vulkan）…"
                                    line.contains("UnityMemory", ignoreCase = true) ||
                                        line.contains("UnityPlayer", ignoreCase = true) ->
                                        "正在加载 Unity 引擎与脚本（首次加载约需 15–25 秒）…"
                                    line.contains("Assembly-CSharp", ignoreCase = true) ->
                                        "即将进入游戏画面…"
                                    line.contains("zink", ignoreCase = true) ->
                                        "正在初始化 Mesa Zink 图形层…"
                                    line.contains("--type=renderer", ignoreCase = true) ||
                                        line.contains("--type=gpu-process", ignoreCase = true) ->
                                        "正在拉起前端渲染进程，请稍候…"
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
                                if (launchedFromFastStorage) {
                                    appRef.appIoScope.launch {
                                        val syncResult = runCatching {
                                            appRef.fastGameStorageManager.syncModifiedFilesBackToExternal(game.gameDirPath)
                                        }.getOrElse { Result.failure(it) }
                                        syncResult.onFailure { err ->
                                            val notice = "《${game.title}》内部高速存档回写失败，已保留内部副本：${err.message ?: "请前往详情页重试或导出存档"}"
                                            appRef.emitFastStorageNotice(notice)
                                            withContext(Dispatchers.Main) {
                                                Toast.makeText(appCtx, notice, Toast.LENGTH_LONG).show()
                                            }
                                        }
                                    }
                                }
                                runOnUiThread {
                                    activeSessionRef.set(null)
                                    view.attachSession(null)
                                    ctrlLockedState.value = false
                                    isLaunchingState.value = false

                                    app.repository.recordSessionAsync(
                                        gameId = game.id,
                                        durationMs = outcome.durationMs,
                                        exitCode = outcome.exitCode,
                                        diagnosisTitle = outcome.findings.firstOrNull()?.titleZh,
                                    )
                                    if (app.preferences.telemetryConfig.value.isActive) {
                                        app.telemetryCoordinator.enqueueSessionExitAsync(
                                            game = game,
                                            outcome = outcome,
                                            regBaseline = sessionRegBaseline,
                                        )
                                    }

                                    val userStopped = outcome.stopReason != "PROCESS_EXITED"
                                    val abnormal = outcome.exitCode != 0 || outcome.findings.isNotEmpty()
                                    if (!userStopped && abnormal && outcome.findings.isNotEmpty()) {
                                        crashOutcomeState.value = outcome
                                    } else if (!isFinishing && !isDestroyed) {
                                        finish()
                                    }
                                }
                            },
                        )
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
                        runCatching { app.hotfixRulesSyncer.markGamePrepareHealthy(launchRulesVersion) }
                        started
                    }
                }.getOrElse { err ->
                    runCatching { app.hotfixRulesSyncer.recordGamePrepareCrash(launchRulesVersion) }
                    if (!activityClosed.get()) {
                        isLaunchingState.value = false
                        launchErrorState.value = err.message ?: "启动过程中出现未知异常，请导出诊断包排查"
                    }
                    return@launch
                }

                if (session == null || activityClosed.get()) {
                    return@launch
                }

                view.attachSession(session)
                view.setAutoFitActiveWindow(autoFitWindowState.value)
                view.postDelayed({ isLaunchingState.value = false }, 45_000L)
            } finally {
                launchInProgress.set(false)
            }
        }
    }

    private fun handleRepairAction(gameId: String, action: RepairActionType) {
        if (action == RepairActionType.EXPORT_DIAGNOSTIC_BUNDLE) {
            exportDiagnostic(crashOutcomeState.value?.sessionId ?: "repair")
            return
        }
        if (action == RepairActionType.INSTALL_VC_REDIST) {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://aka.ms/vs/17/release/vc_redist.x86.exe"))
            runCatching { startActivity(intent) }
            return
        }
        lifecycleScope.launch {
            app.repository.applyRepairAction(gameId, action)
            val view = touchView ?: return@launch
            crashOutcomeState.value = null
            launchGameById(gameId, view)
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
                    val shareTitle = if (rawDebug) "分享调试诊断包（完整原始日志）" else "分享脱敏诊断包"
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
        val baselineSnapshot = sessionRegBaseline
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
                        regBaseline = baselineSnapshot,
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

    private fun stopAndFinish() {
        activityClosed.set(true)
        val s = activeSessionRef.getAndSet(null)
        if (s != null && app.preferences.settings.value.verboseDiagnostics) {
            runCatching { s.prepareExitCanvasBeforeSurfaceDetach(140L) }
        }
        touchView?.attachSession(null)
        stopSessionAsync(s, "USER_SAFE_EXIT")
        finish()
    }

    override fun onResume() {
        super.onResume()
        enterImmersiveMode()
        touchView?.onHostResume()
    }

    override fun onPause() {
        touchView?.onHostPause()
        super.onPause()
    }

    override fun onDestroy() {
        activityClosed.set(true)
        val s = activeSessionRef.getAndSet(null)
        touchView?.setOnCtrlStateChangedListener(null)
        touchView?.setOnFirstWindowMappedListener(null)
        stopSessionAsync(s, "ACTIVITY_DESTROY")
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
    }
}

@Composable
private fun VnGameScreen(
    isLaunching: Boolean,
    launchBanner: String,
    launchError: String?,
    ctrlLocked: Boolean,
    precisionMode: Boolean,
    autoFitWindow: Boolean,
    initialCapsuleExpanded: Boolean,
    telemetryActive: Boolean,
    crashOutcome: VnSessionOutcome?,
    gameTitle: String,
    onTouchViewReady: (VnDirectTouchView) -> Unit,
    onRightClick: () -> Unit,
    onToggleCtrlLock: () -> Unit,
    onSendSpace: () -> Unit,
    onToggleAutoFit: () -> Unit,
    onTogglePrecision: () -> Unit,
    onToggleSoftKeyboard: () -> Unit,
    onSubmitManualReport: (Set<ReportPhenomenonTag>, String) -> Unit,
    onReportCardClosed: () -> Unit,
    onDismissLaunchBanner: () -> Unit,
    onSafeExit: () -> Unit,
    onApplyRepairAndRetry: (RepairActionType) -> Unit,
    onExportDiagnostic: () -> Unit,
    onDismissCrash: () -> Unit,
) {
    var capsuleExpanded by remember { mutableStateOf(initialCapsuleExpanded) }
    var showReportSheet by remember { mutableStateOf(false) }

    LaunchedEffect(crashOutcome, launchError) {
        if (crashOutcome != null || launchError != null) {
            showReportSheet = false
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
                                text = "仍在后台加载中 · 已耗时 ${elapsedSec}s（点此可隐藏提示）",
                                style = MaterialTheme.typography.labelMedium,
                                color = Color(0xFFA9A39A),
                            )
                        }
                    }
                }
            }
        }

        // 右上侧低干扰半透明可折叠悬浮胶囊
        Box(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .safeDrawingPadding()
                .padding(12.dp),
        ) {
            if (!capsuleExpanded) {
                Surface(
                    onClick = { capsuleExpanded = true },
                    color = Color(0x881A1C24),
                    shape = CircleShape,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Tune,
                        contentDescription = "展开快捷胶囊",
                        tint = Color(0xFFE5A96D),
                        modifier = Modifier.padding(10.dp).size(20.dp),
                    )
                }
            } else {
                Surface(
                    color = Color(0xC8181A22),
                    shape = RoundedCornerShape(24.dp),
                ) {
                    Row(
                        modifier = Modifier
                            .horizontalScroll(rememberScrollState())
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        CapsuleAction(
                            icon = Icons.AutoMirrored.Rounded.MenuOpen,
                            label = "菜单",
                            highlighted = false,
                            onClick = onRightClick,
                        )
                        CapsuleAction(
                            icon = Icons.Rounded.FastForward,
                            label = "快进",
                            highlighted = ctrlLocked,
                            onClick = onToggleCtrlLock,
                        )
                        CapsuleAction(
                            icon = Icons.Rounded.PlayArrow,
                            label = "推进",
                            highlighted = false,
                            onClick = onSendSpace,
                        )
                        CapsuleAction(
                            icon = if (autoFitWindow) Icons.Rounded.FitScreen else Icons.Rounded.AspectRatio,
                            label = if (autoFitWindow) "满屏" else "原窗",
                            highlighted = autoFitWindow,
                            onClick = onToggleAutoFit,
                        )
                        CapsuleAction(
                            icon = if (precisionMode) Icons.Rounded.Mouse else Icons.Rounded.TouchApp,
                            label = if (precisionMode) "触控板" else "直触",
                            highlighted = precisionMode,
                            onClick = onTogglePrecision,
                        )
                        CapsuleAction(
                            icon = Icons.Rounded.Keyboard,
                            label = "键盘",
                            highlighted = false,
                            onClick = onToggleSoftKeyboard,
                        )
                        if (telemetryActive) {
                            CapsuleAction(
                                icon = Icons.Rounded.BugReport,
                                label = "上报",
                                highlighted = showReportSheet,
                                onClick = {
                                    val next = !showReportSheet
                                    showReportSheet = next
                                    if (!next) onReportCardClosed()
                                },
                            )
                        }
                        IconButton(onClick = { capsuleExpanded = false }) {
                            Icon(
                                Icons.Rounded.Tune,
                                contentDescription = "收起胶囊",
                                tint = Color(0xFFA9A39A),
                                modifier = Modifier.size(18.dp),
                            )
                        }
                        IconButton(onClick = onSafeExit) {
                            Icon(
                                Icons.Rounded.Close,
                                contentDescription = "安全退出",
                                tint = Color(0xFFF28B82),
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                }
            }
        }

        // 悬浮胶囊快捷现象上报浮卡（靠上居中，不遮挡底部字幕区，仅已配对并启用回传时可用）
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

        // 启动前异常明确弹窗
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

        // 闪退自动诊断弹窗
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

@Composable
private fun CapsuleAction(
    icon: ImageVector,
    label: String,
    highlighted: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        color = if (highlighted) Color(0x66E5A96D) else Color.Transparent,
        shape = RoundedCornerShape(16.dp),
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 6.dp),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = label,
                tint = if (highlighted) Color(0xFFFFDFC0) else Color(0xFFF1EDE6),
                modifier = Modifier.size(18.dp),
            )
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = if (highlighted) Color(0xFFFFDFC0) else Color(0xFFC8C2B8),
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun QuickReportCard(
    onDismiss: () -> Unit,
    onSubmit: (Set<ReportPhenomenonTag>, String) -> Unit,
) {
    var selectedTags by remember { mutableStateOf(emptySet<ReportPhenomenonTag>()) }
    var note by remember { mutableStateOf("") }

    Surface(
        color = Color(0xEB181A22),
        shape = RoundedCornerShape(18.dp),
        border = BorderStroke(1.dp, Color(0x44E5A96D)),
        shadowElevation = 8.dp,
        modifier = Modifier
            .widthIn(max = 460.dp)
            .fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = "上报当前现场",
                style = MaterialTheme.typography.titleMedium,
                color = Color(0xFFF1EDE6),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                ReportPhenomenonTag.entries.forEach { tag ->
                    val selected = tag in selectedTags
                    FilterChip(
                        selected = selected,
                        onClick = {
                            selectedTags = if (selected) selectedTags - tag else selectedTags + tag
                        },
                        label = {
                            Text(
                                text = tag.labelZh,
                                style = MaterialTheme.typography.labelLarge,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
                        colors = FilterChipDefaults.filterChipColors(
                            containerColor = Color(0xFF242733),
                            labelColor = Color(0xFFD8D3CA),
                            selectedContainerColor = Color(0x66E5A96D),
                            selectedLabelColor = Color(0xFFFFDFC0),
                        ),
                        border = FilterChipDefaults.filterChipBorder(
                            enabled = true,
                            selected = selected,
                            borderColor = Color(0xFF3A3E4E),
                            selectedBorderColor = Color(0xFFE5A96D),
                        ),
                    )
                }
            }
            OutlinedTextField(
                value = note,
                onValueChange = { if (it.length <= 160) note = it },
                placeholder = {
                    Text(
                        text = "可选：简短补充现象",
                        style = MaterialTheme.typography.bodyMedium,
                        color = Color(0xFF8F8A82),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                textStyle = MaterialTheme.typography.bodyMedium.copy(color = Color(0xFFF1EDE6)),
                shape = RoundedCornerShape(12.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = Color(0xFFE5A96D),
                    unfocusedBorderColor = Color(0xFF3F4352),
                    cursorColor = Color(0xFFE5A96D),
                    focusedContainerColor = Color(0xFF1F222C),
                    unfocusedContainerColor = Color(0xFF1F222C),
                ),
                modifier = Modifier.fillMaxWidth(),
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(
                    onClick = {
                        selectedTags = emptySet()
                        note = ""
                        onDismiss()
                    },
                ) {
                    Text(
                        text = "取消",
                        color = Color(0xFFC8C2B8),
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Button(
                    onClick = {
                        val submittedTags = selectedTags
                        val submittedNote = note
                        selectedTags = emptySet()
                        note = ""
                        onSubmit(submittedTags, submittedNote)
                    },
                    shape = RoundedCornerShape(12.dp),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Color(0xFFE5A96D),
                        contentColor = Color(0xFF28190A),
                    ),
                ) {
                    Text(
                        text = "立即上报",
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}
