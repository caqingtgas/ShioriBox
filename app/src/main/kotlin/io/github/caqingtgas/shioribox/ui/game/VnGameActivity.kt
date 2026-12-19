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
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.MenuOpen
import androidx.compose.material.icons.rounded.AspectRatio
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
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.FileProvider
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import io.github.caqingtgas.shioribox.ShioriBoxApplication
import io.github.caqingtgas.shioribox.core.doctor.RepairActionType
import io.github.caqingtgas.shioribox.data.GameEntryEntity
import io.github.caqingtgas.shioribox.runtime.ActiveVnSession
import io.github.caqingtgas.shioribox.runtime.VnDirectTouchView
import io.github.caqingtgas.shioribox.runtime.VnSessionOutcome
import io.github.caqingtgas.shioribox.ui.theme.ShioriBoxTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class VnGameActivity : ComponentActivity() {

    private val app by lazy { application as ShioriBoxApplication }
    private val activeSessionRef = AtomicReference<ActiveVnSession?>(null)
    private val activityClosed = AtomicBoolean(false)
    private var touchView: VnDirectTouchView? = null
    private var currentGame: GameEntryEntity? = null
    private val launchInProgress = AtomicBoolean(false)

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
            ShioriBoxTheme(themeMode = initialSettings.themeMode) {
                VnGameScreen(
                    isLaunching = isLaunchingState.value,
                    launchBanner = launchBannerState.value,
                    launchError = launchErrorState.value,
                    ctrlLocked = ctrlLockedState.value,
                    precisionMode = precisionModeState.value,
                    autoFitWindow = autoFitWindowState.value,
                    initialCapsuleExpanded = initialSettings.showCapsuleOnLaunch,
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

                val session = withContext(Dispatchers.IO) {
                    runCatching {
                        if (activityClosed.get()) return@runCatching null
                        val verbose = app.preferences.settings.value.verboseDiagnostics
                        val request = app.repository.buildLaunchRequest(game, verboseDiagnostics = verbose)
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
                                runOnUiThread {
                                    activeSessionRef.set(null)
                                    view.attachSession(null)
                                    ctrlLockedState.value = false
                                    isLaunchingState.value = false

                                    lifecycleScope.launch {
                                        app.repository.recordSession(
                                            gameId = game.id,
                                            durationMs = outcome.durationMs,
                                            exitCode = outcome.exitCode,
                                            diagnosisTitle = outcome.findings.firstOrNull()?.titleZh,
                                        )
                                    }

                                    val abnormal = outcome.exitCode != 0 || outcome.findings.isNotEmpty()
                                    if (abnormal && outcome.findings.isNotEmpty()) {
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
                        started
                    }
                }.getOrElse { err ->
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
    crashOutcome: VnSessionOutcome?,
    gameTitle: String,
    onTouchViewReady: (VnDirectTouchView) -> Unit,
    onRightClick: () -> Unit,
    onToggleCtrlLock: () -> Unit,
    onSendSpace: () -> Unit,
    onToggleAutoFit: () -> Unit,
    onTogglePrecision: () -> Unit,
    onToggleSoftKeyboard: () -> Unit,
    onDismissLaunchBanner: () -> Unit,
    onSafeExit: () -> Unit,
    onApplyRepairAndRetry: (RepairActionType) -> Unit,
    onExportDiagnostic: () -> Unit,
    onDismissCrash: () -> Unit,
) {
    var capsuleExpanded by remember { mutableStateOf(initialCapsuleExpanded) }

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

        // 右上侧极简半透明可折叠悬浮胶囊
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
            )
        }
    }
}
