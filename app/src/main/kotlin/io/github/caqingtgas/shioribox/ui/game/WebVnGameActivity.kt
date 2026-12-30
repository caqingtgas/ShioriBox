package io.github.caqingtgas.shioribox.ui.game

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color as AndroidColor
import android.os.Bundle
import android.os.SystemClock
import android.text.InputType
import android.view.MotionEvent
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.webkit.ConsoleMessage
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import io.github.caqingtgas.shioribox.MainActivity
import io.github.caqingtgas.shioribox.ShioriBoxApplication
import io.github.caqingtgas.shioribox.core.model.FastForwardMode
import io.github.caqingtgas.shioribox.core.model.LaunchTrack
import io.github.caqingtgas.shioribox.core.model.ViewportBounds
import io.github.caqingtgas.shioribox.core.model.VirtualMouseAction
import io.github.caqingtgas.shioribox.core.model.VirtualPcKey
import io.github.caqingtgas.shioribox.data.GameEntryEntity
import io.github.caqingtgas.shioribox.diag.ReportPhenomenonTag
import io.github.caqingtgas.shioribox.diag.SessionTelemetryAnchor
import io.github.caqingtgas.shioribox.runtime.ActiveVnSession
import io.github.caqingtgas.shioribox.runtime.CanvasFrameSnapshot
import io.github.caqingtgas.shioribox.runtime.LiveSessionSnapshot
import io.github.caqingtgas.shioribox.runtime.TouchGestureConfig
import io.github.caqingtgas.shioribox.runtime.VnSessionOutcome
import io.github.caqingtgas.shioribox.runtime.web.WebVnAssetServer
import io.github.caqingtgas.shioribox.runtime.web.WebVnRuntimeEvent
import io.github.caqingtgas.shioribox.runtime.web.WebVnSaveBridge
import io.github.caqingtgas.shioribox.ui.TopDestination
import io.github.caqingtgas.shioribox.ui.theme.ShioriBoxTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * 内置原生 Android WebView 轻运行舱：
 * 面向 TyranoScript、RPG Maker MV/MZ、HTML5 与非加密 Electron (app.asar) 视觉小说，
 * 共享同一高速空间会话占用/回写生命周期、贴边「栞」悬浮条、触控手势与跨设备存档/遥测体系。
 */
class WebVnGameActivity : ComponentActivity() {

    private val app by lazy { application as ShioriBoxApplication }
    private val sessionId: String = UUID.randomUUID().toString()
    private val occupancyTracker = SessionOccupancyTracker()
    private var currentGame: GameEntryEntity? = null
    private var webView: GestureAwareVnWebView? = null
    private var assetServer: WebVnAssetServer? = null
    private var saveBridge: WebVnSaveBridge? = null
    @Volatile
    private var sessionAnchor: SessionTelemetryAnchor? = null
    @Volatile
    private var sessionStartUptimeMs: Long = 0L
    private val activityClosed = AtomicBoolean(false)
    private val cleanedUp = AtomicBoolean(false)
    private val switchTrackInFlight = AtomicBoolean(false)
    private val manualReportInFlight = AtomicBoolean(false)
    private val bestCoverJpeg = AtomicReference<ByteArray?>(null)
    private val lastUsableCanvas = AtomicReference<CanvasFrameSnapshot?>(null)
    private val finalizeJobRef = AtomicReference<Job?>(null)
    private val inputDispatcher by lazy {
        WebVnInputDispatcher { js ->
            webView?.evaluateJavascript(js, null)
        }
    }

    @Volatile
    private var pageLoadedOnce: Boolean = false
    @Volatile
    private var pageLoadedUptimeMs: Long = 0L
    @Volatile
    private var loadFailureCode: Int? = null
    @Volatile
    private var runtimeFailureMessage: String? = null
    @Volatile
    private var fatalScriptError: String? = null
    @Volatile
    private var userRequestedExit: Boolean = false
    @Volatile
    private var switchTrackExit: Boolean = false
    private val webEventLog = ConcurrentLinkedQueue<String>()

    private val isLoadingState = mutableStateOf(true)
    private val statusTextState = mutableStateOf("正在启动内置轻运行舱…")
    private val errorMessageState = mutableStateOf<String?>(null)
    private val canFallbackToWindowsState = mutableStateOf(false)
    private val ctrlLockedState = mutableStateOf(false)
    private val fastForwardModeState = mutableStateOf(FastForwardMode.CTRL)
    private val lockedModifiersState = mutableStateOf<Set<VirtualPcKey>>(emptySet())
    private val readyForWebViewState = mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        enterImmersiveMode()

        val gameId = intent.getStringExtra(EXTRA_GAME_ID)
        if (gameId.isNullOrBlank()) {
            finish()
            return
        }

        inputDispatcher.setOnFastForwardStateChangedListener { active ->
            ctrlLockedState.value = active
        }
        inputDispatcher.setOnLockedModifiersChangedListener { mods ->
            lockedModifiersState.value = mods
        }

        val initialSettings = app.preferences.settings.value
        prepareWebSession(gameId)

        setContent {
            val telemetryCfg by app.preferences.telemetryConfig.collectAsState()
            val liveSettings by app.preferences.settings.collectAsState()
            ShioriBoxTheme(themeMode = liveSettings.themeMode) {
                WebVnGameScreen(
                    gameTitle = currentGame?.title ?: "轻运行舱",
                    isLoading = isLoadingState.value,
                    statusText = statusTextState.value,
                    errorMessage = errorMessageState.value,
                    canFallbackToWindows = canFallbackToWindowsState.value,
                    readyForWebView = readyForWebViewState.value,
                    ctrlLocked = ctrlLockedState.value,
                    fastForwardMode = fastForwardModeState.value,
                    lockedModifiers = lockedModifiersState.value,
                    sideBarsVisible = liveSettings.showSideQuickBars,
                    gestureConfig = liveSettings.gestureConfig,
                    initialCapsuleExpanded = initialSettings.showCapsuleOnLaunch,
                    telemetryActive = telemetryCfg.isActive,
                    onWebViewCreated = { view -> attachPreparedWebView(view) },
                    onEsc = { inputDispatcher.sendVirtualKeyTap(VirtualPcKey.ESC) },
                    onRightClick = { inputDispatcher.sendVirtualMouseAction(VirtualMouseAction.RIGHT_CLICK) },
                    onToggleCtrlLock = { inputDispatcher.setFastForwardActive(!ctrlLockedState.value) },
                    onSelectFastForwardMode = { mode ->
                        fastForwardModeState.value = mode
                        inputDispatcher.setFastForwardMode(mode)
                        currentGame?.let { g ->
                            app.repository.persistFastForwardModeAsync(g.gameDirPath, mode)
                        }
                    },
                    onToggleSideBars = {
                        app.preferences.updateShowSideQuickBars(!app.preferences.settings.value.showSideQuickBars)
                    },
                    onVirtualKeyTap = { key -> inputDispatcher.sendVirtualKeyTap(key) },
                    onToggleVirtualModifier = { key -> inputDispatcher.toggleVirtualModifier(key) },
                    onVirtualMouseAction = { action -> inputDispatcher.sendVirtualMouseAction(action) },
                    onReleaseVirtualInputs = { inputDispatcher.releaseAll() },
                    onBacklog = { triggerWebBacklog() },
                    onToggleSoftKeyboard = { showSoftKeyboard() },
                    onSwitchToWindows = { switchToWindowsTrack(gameId) },
                    onCaptureCover = { captureManualCover() },
                    onExportSaves = { exportCurrentSaves() },
                    onSubmitManualReport = { tags, note -> submitManualReport(tags, note) },
                    onReportCardClosed = { enterImmersiveMode() },
                    onExportDiagnostic = { exportDiagnostic() },
                    onSafeExit = { closeAndFinish() },
                )
            }
        }
    }

    private fun appendWebLog(line: String) {
        if (line.isBlank()) return
        webEventLog.add(line.take(400))
        while (webEventLog.size > MAX_WEB_LOG_LINES) {
            webEventLog.poll()
        }
    }

    private fun buildWebLogSnippet(): String = webEventLog.joinToString("\n")

    private fun prepareWebSession(gameId: String) {
        lifecycleScope.launch {
            val appRef = app
            var createdBridge: WebVnSaveBridge? = null
            try {
                val game = appRef.repository.getGame(gameId)
                if (game == null) {
                    Toast.makeText(this@WebVnGameActivity, "未找到作品记录", Toast.LENGTH_SHORT).show()
                    finish()
                    return@launch
                }
                currentGame = game
                val savedFfMode = game.parsedFastForwardMode()
                fastForwardModeState.value = savedFfMode
                inputDispatcher.setFastForwardMode(savedFfMode)
                statusTextState.value = "正在载入《${game.title}》…"
                appendWebLog("# WebVnSession $sessionId | title=${game.title} | entry=${game.executableName}")

                val setup = withContext(Dispatchers.IO) {
                    val gameDir = File(game.gameDirPath).canonicalFile
                    val hasWinExe = (game.executableName.endsWith(".exe", ignoreCase = true) &&
                        File(gameDir, game.executableName).isFile) ||
                        findRunnableWindowsExecutable(gameDir) != null
                    runOnUiThread { canFallbackToWindowsState.value = hasWinExe }

                    val frozenAnchor = appRef.telemetryCoordinator.captureSessionAnchor(game)
                    sessionAnchor = frozenAnchor

                    if (activityClosed.get()) return@withContext null

                    val acquired = appRef.repository.acquireSessionOccupancy(game.gameDirPath, sessionId)
                    if (!acquired) {
                        val errMsg = appRef.fastGameStorageManager.getStateForDir(game.gameDirPath)?.lastSyncErrorZh
                        error(errMsg ?: "该作品正在同步或存在待处理的存档冲突，请先返回详情页处理")
                    }
                    check(occupancyTracker.markAcquired(game.gameDirPath, sessionId)) { "轻运行舱会话状态异常" }

                    if (activityClosed.get()) {
                        occupancyTracker.abortIfPrelaunchAndJoin(appRef.appIoScope) { token ->
                            appRef.repository.abortSessionOccupancy(token.dirPath, token.sessionId)
                        }
                        return@withContext null
                    }

                    val config = appRef.repository.buildWebLaunchConfig(game, activeSessionId = sessionId)
                    val server = WebVnAssetServer(config)
                    val bridge = WebVnSaveBridge(config) { event ->
                        if (event is WebVnRuntimeEvent.SaveFailed) {
                            appendWebLog("ERROR SaveFailed: ${event.message}")
                            runOnUiThread {
                                Toast.makeText(this@WebVnGameActivity, event.message, Toast.LENGTH_LONG).show()
                            }
                        }
                    }
                    createdBridge = bridge
                    server to bridge
                }

                if (setup == null || activityClosed.get()) {
                    withContext(NonCancellable + Dispatchers.IO) {
                        runCatching { createdBridge?.close() }
                        occupancyTracker.abortIfPrelaunchAndJoin(appRef.appIoScope) { token ->
                            appRef.repository.abortSessionOccupancy(token.dirPath, token.sessionId)
                        }
                    }
                    return@launch
                }

                assetServer = setup.first
                saveBridge = setup.second
                readyForWebViewState.value = true
                webView?.let { attachPreparedWebView(it) }
            } catch (ce: CancellationException) {
                withContext(NonCancellable + Dispatchers.IO) {
                    runCatching { createdBridge?.close() }
                    occupancyTracker.abortIfPrelaunchAndJoin(appRef.appIoScope) { token ->
                        appRef.repository.abortSessionOccupancy(token.dirPath, token.sessionId)
                    }
                }
                throw ce
            } catch (err: Throwable) {
                val message = err.message ?: "内置轻运行舱无法载入此作品"
                runtimeFailureMessage = message
                appendWebLog("ERROR PrepareFailed: $message")
                withContext(NonCancellable + Dispatchers.IO) {
                    runCatching { createdBridge?.close() }
                    occupancyTracker.abortIfPrelaunchAndJoin(appRef.appIoScope) { token ->
                        appRef.repository.abortSessionOccupancy(token.dirPath, token.sessionId)
                    }
                }
                isLoadingState.value = false
                errorMessageState.value = message
            } finally {
                occupancyTracker.completeLaunchHandover()
            }
        }
    }

    private fun attachPreparedWebView(view: GestureAwareVnWebView) {
        if (webView === view && view.url != null) return
        webView = view
        val server = assetServer ?: return
        val bridge = saveBridge ?: return
        if (activityClosed.get() || occupancyTracker.stage == SessionOccupancyStage.CLEANING_OR_CLEANED) return

        view.updateGestureConfig(app.preferences.settings.value.gestureConfig)
        view.setBackgroundColor(AndroidColor.parseColor("#0A0B0F"))
        view.isFocusable = true
        view.isFocusableInTouchMode = true
        var imeWasVisible = false
        ViewCompat.setOnApplyWindowInsetsListener(view) { _, insets ->
            val visible = insets.isVisible(WindowInsetsCompat.Type.ime())
            if (imeWasVisible && !visible) {
                view.onImeDismissed()
                enterImmersiveMode()
            }
            imeWasVisible = visible
            insets
        }
        view.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                if (consoleMessage != null) {
                    val level = consoleMessage.messageLevel()
                    if (level == ConsoleMessage.MessageLevel.ERROR || level == ConsoleMessage.MessageLevel.WARNING) {
                        val line = "[${level.name}] ${consoleMessage.sourceId()}:${consoleMessage.lineNumber()} ${consoleMessage.message()}"
                        appendWebLog(line)
                        if (level == ConsoleMessage.MessageLevel.ERROR && fatalScriptError == null) {
                            val msg = consoleMessage.message()
                            val withinStartupWindow = !pageLoadedOnce ||
                                (pageLoadedUptimeMs > 0L && (SystemClock.elapsedRealtime() - pageLoadedUptimeMs) <= 5_000L)
                            if (!pageLoadedOnce || (withinStartupWindow && isCriticalStartupScriptError(msg))) {
                                fatalScriptError = msg
                            }
                        }
                    }
                }
                return super.onConsoleMessage(consoleMessage)
            }
        }
        server.attachTo(view, bridge) { event ->
            runOnUiThread {
                when (event) {
                    is WebVnRuntimeEvent.PageLoaded -> {
                        pageLoadedOnce = true
                        if (pageLoadedUptimeMs == 0L) {
                            pageLoadedUptimeMs = SystemClock.elapsedRealtime()
                        }
                        appendWebLog("INFO PageLoaded: ${event.url}")
                        isLoadingState.value = false
                        scheduleSettledCoverCapture()
                    }
                    is WebVnRuntimeEvent.LoadFailed -> {
                        loadFailureCode = event.statusCode
                        val msg = "网页资源载入失败（状态码 ${event.statusCode}），可尝试改用 Windows 兼容层启动"
                        runtimeFailureMessage = msg
                        appendWebLog("ERROR LoadFailed: statusCode=${event.statusCode}")
                        captureWebViewCanvasSnapshot(view)?.let { lastUsableCanvas.set(it) }
                        isLoadingState.value = false
                        errorMessageState.value = msg
                    }
                    is WebVnRuntimeEvent.SaveFailed -> {
                        appendWebLog("ERROR SaveFailed: ${event.message}")
                        Toast.makeText(this@WebVnGameActivity, event.message, Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
        view.settings.setSupportZoom(false)
        view.settings.builtInZoomControls = false
        view.settings.displayZoomControls = false

        if (occupancyTracker.markStarted()) {
            sessionStartUptimeMs = SystemClock.elapsedRealtime()
            appendWebLog("INFO LoadEntry: ${server.entryUrl}")
            view.loadUrl(server.entryUrl)
        }
    }

    private fun scheduleSettledCoverCapture() {
        lifecycleScope.launch {
            delay(2_200L)
            if (cleanedUp.get() || isFinishing || isDestroyed) return@launch
            val snap = captureWebViewCanvasSnapshot(webView)
            if (snap != null) {
                lastUsableCanvas.set(snap)
                if (isUsableCoverSnapshot(snap)) {
                    bestCoverJpeg.set(snap.jpegBytes)
                }
            }
        }
    }

    private fun triggerWebBacklog() {
        val js = """
            (function() {
              var target = document.querySelector('canvas') || document.body || window;
              target.dispatchEvent(new WheelEvent('wheel', { deltaY: -120, deltaMode: 0, bubbles: true, cancelable: true }));
              window.dispatchEvent(new KeyboardEvent('keydown', { key: 'PageUp', code: 'PageUp', keyCode: 33, bubbles: true }));
              window.dispatchEvent(new KeyboardEvent('keyup', { key: 'PageUp', code: 'PageUp', keyCode: 33, bubbles: true }));
            })();
        """.trimIndent()
        webView?.evaluateJavascript(js, null)
    }

    private fun showSoftKeyboard() {
        val v = webView ?: window.decorView
        v.requestFocus()
        WindowInsetsControllerCompat(window, v).show(WindowInsetsCompat.Type.ime())
    }

    private fun captureManualCover() {
        val game = currentGame ?: return
        val snap = captureWebViewCanvasSnapshot(webView)
        val jpeg = snap?.takeIf(::isUsableCoverSnapshot)?.jpegBytes
        if (jpeg == null) {
            Toast.makeText(this, "当前画面为空，暂无法截取封面", Toast.LENGTH_SHORT).show()
            return
        }
        lifecycleScope.launch(Dispatchers.IO) {
            val ok = runCatching { app.repository.saveCustomCover(game.gameDirPath, jpeg) }.getOrDefault(false)
            withContext(Dispatchers.Main) {
                Toast.makeText(
                    this@WebVnGameActivity,
                    if (ok) "已将当前画面设为作品封面" else "封面保存失败",
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
    }

    private fun exportCurrentSaves() {
        val game = currentGame ?: return
        lifecycleScope.launch {
            val flushError = withContext(Dispatchers.IO) {
                runCatching { saveBridge?.flush() }.exceptionOrNull()
            }
            if (flushError != null) {
                val reason = flushError.message?.takeIf { it.isNotBlank() } ?: "写入失败"
                appendWebLog("ERROR SaveFlushFailed: $reason")
                Toast.makeText(
                    this@WebVnGameActivity,
                    "网页存档尚未成功落盘，已中止导出，请释放空间后重试：$reason",
                    Toast.LENGTH_LONG,
                ).show()
                return@launch
            }
            val result = withContext(Dispatchers.IO) {
                app.repository.exportSaves(game)
            }
            result.onSuccess { (zipFile, manifest) ->
                val uri = FileProvider.getUriForFile(this@WebVnGameActivity, "${packageName}.fileprovider", zipFile)
                val shareIntent = Intent(Intent.ACTION_SEND).apply {
                    type = "application/zip"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                Toast.makeText(this@WebVnGameActivity, "已打包 ${manifest.entries.size} 个存档文件", Toast.LENGTH_SHORT).show()
                startActivity(Intent.createChooser(shareIntent, "导出作品存档"))
            }.onFailure { err ->
                Toast.makeText(this@WebVnGameActivity, "导出存档失败：${err.message}", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun submitManualReport(tags: Set<ReportPhenomenonTag>, note: String) {
        if (!app.preferences.telemetryConfig.value.isActive) return
        enterImmersiveMode()
        if (!manualReportInFlight.compareAndSet(false, true)) {
            Toast.makeText(this, "正在上报当前现场，请稍候", Toast.LENGTH_SHORT).show()
            return
        }
        val appRef = app
        val appCtx = applicationContext
        val gameSnap = currentGame
        val anchorSnap = sessionAnchor
        val tagsSnap = tags.toSet()
        val cleanNote = note.trim()
        val liveCanvas = captureWebViewCanvasSnapshot(webView) ?: lastUsableCanvas.get()
        val elapsedMs = if (sessionStartUptimeMs > 0L) {
            (SystemClock.elapsedRealtime() - sessionStartUptimeMs).coerceAtLeast(0L)
        } else {
            0L
        }
        val currentUrl = webView?.url.orEmpty()
        val webSummary = buildString {
            appendLine("# WebView Live Session")
            appendLine("sessionId=$sessionId")
            appendLine("url=$currentUrl")
            appendLine("pageLoaded=$pageLoadedOnce loadFailureCode=${loadFailureCode ?: "none"}")
            val logTail = buildWebLogSnippet()
            if (logTail.isNotBlank()) {
                appendLine("# Recent Web Events")
                appendLine(logTail)
            }
        }
        val webReportSession = WebManualReportSession(
            sessionId = sessionId,
            durationMs = elapsedMs,
            webSummary = webSummary,
            canvasSnapshot = liveCanvas,
        )

        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                runCatching { saveBridge?.flush() }
                val res = runCatching {
                    appRef.telemetryCoordinator.submitManualCapsuleReport(
                        game = gameSnap,
                        session = webReportSession,
                        tags = tagsSnap,
                        note = cleanNote,
                        anchor = anchorSnap,
                    )
                }.fold(onSuccess = { it }, onFailure = { Result.failure(it) })
                val msg = res.fold(
                    onSuccess = { it.ifBlank { "现场已上报" } },
                    onFailure = { "上报失败：${it.message ?: "请稍后重试"}" },
                )
                withContext(Dispatchers.Main) {
                    Toast.makeText(appCtx, msg, Toast.LENGTH_SHORT).show()
                }
            } finally {
                manualReportInFlight.set(false)
            }
        }
    }

    private fun exportDiagnostic() {
        lifecycleScope.launch {
            val rawDebug = app.preferences.settings.value.verboseDiagnostics
            val extra = buildMap {
                errorMessageState.value?.let { put("webview-error.txt", it) }
                val logText = buildWebLogSnippet()
                if (logText.isNotBlank()) put("webview-session.log", logText)
            }
            app.repository.exportDiagnosticBundle(sessionId, currentGame, extra, rawDebug)
                .onSuccess { zip ->
                    val uri = FileProvider.getUriForFile(this@WebVnGameActivity, "${packageName}.fileprovider", zip)
                    val intent = Intent(Intent.ACTION_SEND).apply {
                        type = "application/zip"
                        putExtra(Intent.EXTRA_STREAM, uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    startActivity(Intent.createChooser(intent, "分享诊断包"))
                }
                .onFailure {
                    Toast.makeText(this@WebVnGameActivity, "导出失败：${it.message}", Toast.LENGTH_SHORT).show()
                }
        }
    }

    private fun switchToWindowsTrack(gameId: String) {
        if (!switchTrackInFlight.compareAndSet(false, true)) return
        lifecycleScope.launch {
            try {
                val game = currentGame ?: withContext(Dispatchers.IO) { app.repository.getGame(gameId) }
                if (game == null) {
                    Toast.makeText(this@WebVnGameActivity, "未找到作品记录", Toast.LENGTH_SHORT).show()
                    switchTrackInFlight.set(false)
                    return@launch
                }
                val resolvedWinEntry = withContext(Dispatchers.IO) {
                    val gameDir = File(game.gameDirPath).canonicalFile
                    if (game.executableName.endsWith(".exe", ignoreCase = true) &&
                        File(gameDir, game.executableName).isFile
                    ) {
                        app.repository.updateLaunchTrack(game.id, LaunchTrack.WINDOWS_WINE)
                        game
                    } else {
                        val mainExe = findRunnableWindowsExecutable(gameDir) ?: return@withContext null
                        val defaultAutoFit = app.preferences.settings.value.gestureConfig.autoFitActiveWindow
                        val imported = app.repository.importGame(
                            gameDir = gameDir,
                            executableFile = mainExe,
                            makePrimary = true,
                            defaultAutoFit = defaultAutoFit,
                        )
                        app.repository.updateLaunchTrack(imported.id, LaunchTrack.WINDOWS_WINE)
                        imported
                    }
                }
                if (resolvedWinEntry == null) {
                    Toast.makeText(
                        this@WebVnGameActivity,
                        "该作品目录内未找到可运行的 Windows 主程序（.exe），无法改用兼容层启动",
                        Toast.LENGTH_LONG,
                    ).show()
                    switchTrackInFlight.set(false)
                    return@launch
                }
                val runtimeReady = withContext(Dispatchers.IO) {
                    app.runtimeManager.getStatus().isReadyToLaunch
                }
                val nextIntent = if (runtimeReady) {
                    VnGameActivity.createIntent(this@WebVnGameActivity, resolvedWinEntry.id)
                } else {
                    Toast.makeText(
                        this@WebVnGameActivity,
                        "已切换至 Windows 主程序「${resolvedWinEntry.executableName}」，请先在底座页安装运行环境",
                        Toast.LENGTH_LONG,
                    ).show()
                    MainActivity.createIntent(this@WebVnGameActivity, TopDestination.RUNTIME)
                }
                switchTrackExit = true
                closeAndFinish(launchAfter = nextIntent)
            } catch (err: Throwable) {
                if (err is CancellationException) throw err
                switchTrackInFlight.set(false)
                Toast.makeText(
                    this@WebVnGameActivity,
                    "切换至 Windows 兼容层失败：${err.message ?: "请检查作品目录"}",
                    Toast.LENGTH_LONG,
                ).show()
            }
        }
    }

    private fun closeAndFinish(launchAfter: Intent? = null) {
        userRequestedExit = true
        activityClosed.set(true)
        val cleanupJob = finalizeWebSessionAsync()
        if (launchAfter != null) {
            app.appIoScope.launch {
                withContext(NonCancellable) {
                    occupancyTracker.awaitLaunchHandover()
                    cleanupJob?.join()
                    occupancyTracker.awaitCleanup()
                }
                withContext(Dispatchers.Main) {
                    if (!isDestroyed) {
                        runCatching { startActivity(launchAfter) }
                        finish()
                    }
                }
            }
        } else {
            finish()
        }
    }

    private fun finalizeWebSessionAsync(): Job? {
        if (!cleanedUp.compareAndSet(false, true)) {
            return finalizeJobRef.get()
        }
        activityClosed.set(true)
        inputDispatcher.releaseAll()
        inputDispatcher.setOnFastForwardStateChangedListener(null)
        inputDispatcher.setOnLockedModifiersChangedListener(null)

        val viewToDestroy = webView
        webView = null
        val exitCanvas = captureWebViewCanvasSnapshot(viewToDestroy) ?: lastUsableCanvas.get()
        if (isUsableCoverSnapshot(exitCanvas)) {
            bestCoverJpeg.set(exitCanvas?.jpegBytes)
        }
        if (viewToDestroy != null) {
            runCatching {
                viewToDestroy.stopLoading()
                viewToDestroy.removeJavascriptInterface(WebVnSaveBridge.INTERFACE_NAME)
                viewToDestroy.destroy()
            }
        }

        val game = currentGame
        val bridge = saveBridge
        saveBridge = null
        val anchorSnap = sessionAnchor
        val durationMs = if (sessionStartUptimeMs > 0L) {
            (SystemClock.elapsedRealtime() - sessionStartUptimeMs).coerceAtLeast(0L)
        } else {
            0L
        }
        val coverBytes = bestCoverJpeg.get()
        val appRef = app
        val appCtx = applicationContext
        val stageAtExit = occupancyTracker.stage

        val job: Job? = when (stageAtExit) {
            SessionOccupancyStage.STARTED -> {
                occupancyTracker.beginStartedExitCleanup(
                    scope = appRef.appIoScope,
                    markPendingSync = { token ->
                        appRef.fastGameStorageManager.markSessionPendingSync(token.dirPath, token.sessionId)
                    },
                    syncAndReleaseAction = { token ->
                        try {
                            val bridgeCloseErr = runCatching { bridge?.close() }.exceptionOrNull()
                            if (bridgeCloseErr != null) {
                                val errMsg = "网页存档落盘失败：${bridgeCloseErr.message ?: "请检查可用空间"}"
                                if (runtimeFailureMessage == null) runtimeFailureMessage = errMsg
                                appendWebLog("ERROR BridgeCloseFailed: ${bridgeCloseErr.message}")
                                appRef.emitFastStorageNotice("《${game?.title ?: "网页作品"}》$errMsg")
                                withContext(Dispatchers.Main) {
                                    Toast.makeText(appCtx, errMsg, Toast.LENGTH_LONG).show()
                                }
                            }
                            recordAndEnqueueExitTelemetry(
                                appRef = appRef,
                                game = game,
                                anchor = anchorSnap,
                                durationMs = durationMs,
                                exitCanvas = exitCanvas,
                            )
                            if (game != null && coverBytes != null) {
                                runCatching { appRef.repository.saveAutoExitCover(game.gameDirPath, coverBytes) }
                            }
                            val syncRes = runCatching {
                                appRef.fastGameStorageManager.syncModifiedFilesBackToExternal(
                                    externalDirPath = token.dirPath,
                                    sessionId = token.sessionId,
                                )
                            }.getOrElse { Result.failure(it) }
                            syncRes.onSuccess { sync ->
                                val notice = when {
                                    sync.conflicts.isNotEmpty() ->
                                        "《${game?.title ?: "作品"}》检测到 ${sync.conflicts.size} 处双端存档冲突，已保留双份，请前往详情页选择保留版本"
                                    sync.skippedLargeFiles.isNotEmpty() ->
                                        "《${game?.title ?: "作品"}》有 ${sync.skippedLargeFiles.size} 个大存档未自动回写，请前往详情页处理"
                                    else -> null
                                }
                                if (notice != null) {
                                    appRef.emitFastStorageNotice(notice)
                                    withContext(Dispatchers.Main) {
                                        Toast.makeText(appCtx, notice, Toast.LENGTH_LONG).show()
                                    }
                                }
                            }.onFailure { err ->
                                val notice = "《${game?.title ?: "作品"}》存档回写失败，已保留高速副本：${err.message ?: "请前往详情页重试"}"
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
            }

            SessionOccupancyStage.ACQUIRED_PRELAUNCH -> {
                occupancyTracker.abortIfPrelaunchAsync(appRef.appIoScope) { token ->
                    runCatching { bridge?.close() }
                    recordAndEnqueueExitTelemetry(
                        appRef = appRef,
                        game = game,
                        anchor = anchorSnap,
                        durationMs = durationMs,
                        exitCanvas = exitCanvas,
                    )
                    appRef.repository.abortSessionOccupancy(token.dirPath, token.sessionId)
                }
            }

            SessionOccupancyStage.UNOCCUPIED,
            SessionOccupancyStage.CLEANING_OR_CLEANED,
            -> {
                appRef.appIoScope.launch {
                    withContext(NonCancellable) {
                        runCatching { bridge?.close() }
                        if (game != null && (loadFailureCode != null || runtimeFailureMessage != null || durationMs > 0L)) {
                            recordAndEnqueueExitTelemetry(
                                appRef = appRef,
                                game = game,
                                anchor = anchorSnap,
                                durationMs = durationMs,
                                exitCanvas = exitCanvas,
                            )
                        }
                    }
                }
            }
        }
        finalizeJobRef.set(job)
        return job
    }

    private suspend fun recordAndEnqueueExitTelemetry(
        appRef: ShioriBoxApplication,
        game: GameEntryEntity?,
        anchor: SessionTelemetryAnchor?,
        durationMs: Long,
        exitCanvas: CanvasFrameSnapshot?,
    ) {
        val exitInfo = classifyWebSessionExit(
            loadFailureCode = loadFailureCode,
            runtimeFailureMessage = runtimeFailureMessage,
            fatalScriptError = fatalScriptError,
            pageLoadedOnce = pageLoadedOnce,
            userRequestedExit = userRequestedExit,
            switchTrackExit = switchTrackExit,
        )
        if (game != null && (durationMs > 0L || exitInfo.exitCode != 0)) {
            runCatching {
                appRef.repository.recordSession(
                    gameId = game.id,
                    durationMs = durationMs,
                    exitCode = exitInfo.exitCode,
                    diagnosisTitle = exitInfo.diagnosisTitle,
                )
            }
        }
        val outcome = VnSessionOutcome(
            sessionId = sessionId,
            exitCode = exitInfo.exitCode,
            durationMs = durationMs,
            logFile = null,
            rawLogSnippet = buildWebLogSnippet(),
            findings = emptyList(),
            stopReason = exitInfo.stopReason,
            lastCanvasSnapshot = exitCanvas,
            userStopped = exitInfo.userStopped,
        )
        appRef.telemetryCoordinator.enqueueSessionExitAsync(
            game = game,
            outcome = outcome,
            anchor = anchor,
        )
    }

    override fun onResume() {
        super.onResume()
        enterImmersiveMode()
        webView?.updateGestureConfig(app.preferences.settings.value.gestureConfig)
        webView?.onResume()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        inputDispatcher.onWindowFocusChanged(hasFocus)
    }

    override fun onPause() {
        inputDispatcher.releaseAll()
        webView?.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        finalizeWebSessionAsync()
        super.onDestroy()
    }

    private fun enterImmersiveMode() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.hide(WindowInsetsCompat.Type.systemBars())
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }

    private class WebManualReportSession(
        override val sessionId: String,
        private val durationMs: Long,
        private val webSummary: String,
        private val canvasSnapshot: CanvasFrameSnapshot?,
    ) : ActiveVnSession {
        override fun sendMouseClick(x: Int, y: Int, rightButton: Boolean) = Unit
        override fun sendMouseScroll(up: Boolean) = Unit
        override fun setCtrlHeld(held: Boolean) = Unit
        override fun sendKeyTap(xKeySym: Int) = Unit
        override fun stopGracefully(reason: String) = Unit
        override fun captureLiveSnapshotReadOnly(includeCanvas: Boolean): LiveSessionSnapshot =
            LiveSessionSnapshot(
                sessionId = sessionId,
                capturedAtEpochMs = System.currentTimeMillis(),
                durationMs = durationMs,
                x11WindowTree = webSummary,
                threadSnapshot = "",
                canvasSnapshot = if (includeCanvas) canvasSnapshot else null,
            )
    }

    companion object {
        private const val EXTRA_GAME_ID = "extra_game_id"
        private const val MAX_WEB_LOG_LINES = 60

        fun createIntent(context: Context, gameId: String): Intent =
            Intent(context, WebVnGameActivity::class.java).putExtra(EXTRA_GAME_ID, gameId)

        internal fun isUsableCoverSnapshot(snap: CanvasFrameSnapshot?): Boolean {
            if (snap == null || snap.jpegBytes?.isNotEmpty() != true) return false
            if (snap.blackRatio >= 0f && snap.blackRatio >= 0.85f) return false
            if (snap.meanLuma >= 0f && snap.meanLuma <= 10f) return false
            return true
        }

        private fun captureWebViewCanvasSnapshot(view: WebView?): CanvasFrameSnapshot? {
            if (view == null || view.width <= 0 || view.height <= 0) return null
            val startNs = System.nanoTime()
            return runCatching {
                val targetW = 640
                val targetH = 400
                val bmp = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
                try {
                    val canvas = Canvas(bmp)
                    val scaleX = targetW.toFloat() / view.width.toFloat()
                    val scaleY = targetH.toFloat() / view.height.toFloat()
                    val scale = maxOf(scaleX, scaleY)
                    val dx = (targetW - view.width * scale) * 0.5f
                    val dy = (targetH - view.height * scale) * 0.5f
                    canvas.translate(dx, dy)
                    canvas.scale(scale, scale)
                    view.draw(canvas)

                    var darkSamples = 0
                    var totalSamples = 0
                    var lumaSum = 0L
                    val stepX = targetW / 16
                    val stepY = targetH / 10
                    for (y in stepY / 2 until targetH step stepY) {
                        for (x in stepX / 2 until targetW step stepX) {
                            val px = bmp.getPixel(x, y)
                            val luma = (AndroidColor.red(px) * 299 + AndroidColor.green(px) * 587 + AndroidColor.blue(px) * 114) / 1000
                            if (luma <= 14) darkSamples++
                            lumaSum += luma
                            totalSamples++
                        }
                    }
                    val blackRatio = if (totalSamples > 0) darkSamples.toFloat() / totalSamples else -1f
                    val meanLuma = if (totalSamples > 0) lumaSum.toFloat() / totalSamples else -1f
                    val jpegBytes = ByteArrayOutputStream().use { out ->
                        bmp.compress(Bitmap.CompressFormat.JPEG, 86, out)
                        out.toByteArray()
                    }
                    val captureMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(0L)
                    CanvasFrameSnapshot(
                        jpegBytes = jpegBytes,
                        width = targetW,
                        height = targetH,
                        source = "webview",
                        blackRatio = blackRatio,
                        meanLuma = meanLuma,
                        captureMs = captureMs,
                    )
                } finally {
                    bmp.recycle()
                }
            }.getOrNull()
        }
    }
}

/**
 * WebView wrapper applying [TouchGestureConfig] (two-finger right-click/Escape menu,
 * two-finger vertical wheel backlog scroll, single-finger tap debounce) while leaving
 * single-finger slider drags and native HTML `<input>` / `<textarea>` typing completely intact.
 */
@SuppressLint("ViewConstructor")
internal class GestureAwareVnWebView(context: Context) : WebView(context) {
    private val density = resources.displayMetrics.density.takeIf { it > 0f } ?: 1f
    private val gestureFilter = WebVnTouchGestureFilter(density)
    @Volatile
    private var editableInputActive: Boolean = false

    fun updateGestureConfig(config: TouchGestureConfig) {
        gestureFilter.updateConfig(config)
    }

    fun onImeDismissed() {
        editableInputActive = false
    }

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
        val conn = super.onCreateInputConnection(outAttrs)
        editableInputActive = conn != null && outAttrs.inputType != InputType.TYPE_NULL
        return conn
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        return when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                when (gestureFilter.onDown(event.x, event.y, event.eventTime, editableInputActive)) {
                    WebVnTouchGestureFilter.Action.ForwardToWebView -> super.onTouchEvent(event)
                    else -> true
                }
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                val midX = if (event.pointerCount >= 2) WebVnTouchGestureFilter.midX(event) else event.x
                val midY = if (event.pointerCount >= 2) WebVnTouchGestureFilter.midY(event) else event.y
                when (gestureFilter.onPointerDown(event.pointerCount, midX, midY)) {
                    WebVnTouchGestureFilter.Action.CancelWebViewAndConsume -> {
                        val cancel = MotionEvent.obtain(event).apply { action = MotionEvent.ACTION_CANCEL }
                        try {
                            super.onTouchEvent(cancel)
                        } finally {
                            cancel.recycle()
                        }
                        true
                    }
                    else -> true
                }
            }

            MotionEvent.ACTION_MOVE -> {
                if (event.pointerCount == 2) {
                    val actions = gestureFilter.onMoveTwoFinger(
                        WebVnTouchGestureFilter.midX(event),
                        WebVnTouchGestureFilter.midY(event),
                    )
                    actions.forEach { action ->
                        if (action is WebVnTouchGestureFilter.Action.TriggerWheelScroll) {
                            evaluateJavascript(
                                WebVnTouchGestureFilter.buildWheelScrollJs(
                                    scrollUp = action.scrollUp,
                                    viewX = action.viewX,
                                    viewY = action.viewY,
                                    density = density,
                                ),
                                null,
                            )
                        }
                    }
                    true
                } else if (event.pointerCount == 1) {
                    when (gestureFilter.onMoveSingle(event.x, event.y)) {
                        WebVnTouchGestureFilter.Action.ForwardToWebView -> super.onTouchEvent(event)
                        else -> true
                    }
                } else {
                    true
                }
            }

            MotionEvent.ACTION_POINTER_UP -> {
                when (gestureFilter.onPointerUp(event.pointerCount)) {
                    WebVnTouchGestureFilter.Action.ForwardToWebView -> super.onTouchEvent(event)
                    else -> true
                }
            }

            MotionEvent.ACTION_UP -> {
                when (val action = gestureFilter.onUp(event.x, event.y, event.eventTime)) {
                    WebVnTouchGestureFilter.Action.ForwardToWebView -> super.onTouchEvent(event)
                    is WebVnTouchGestureFilter.Action.TriggerContextMenuOrEscape -> {
                        evaluateJavascript(
                            WebVnTouchGestureFilter.buildContextMenuOrEscapeJs(
                                viewX = action.viewX,
                                viewY = action.viewY,
                                density = density,
                            ),
                            null,
                        )
                        true
                    }
                    else -> true
                }
            }

            MotionEvent.ACTION_CANCEL -> {
                when (gestureFilter.onCancel()) {
                    WebVnTouchGestureFilter.Action.ForwardToWebView -> super.onTouchEvent(event)
                    else -> true
                }
            }

            else -> super.onTouchEvent(event)
        }
    }
}

@Composable
private fun WebVnGameScreen(
    gameTitle: String,
    isLoading: Boolean,
    statusText: String,
    errorMessage: String?,
    canFallbackToWindows: Boolean,
    readyForWebView: Boolean,
    ctrlLocked: Boolean,
    fastForwardMode: FastForwardMode,
    lockedModifiers: Set<VirtualPcKey>,
    sideBarsVisible: Boolean,
    gestureConfig: TouchGestureConfig,
    initialCapsuleExpanded: Boolean,
    telemetryActive: Boolean,
    onWebViewCreated: (GestureAwareVnWebView) -> Unit,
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
    onToggleSoftKeyboard: () -> Unit,
    onSwitchToWindows: () -> Unit,
    onCaptureCover: () -> Unit,
    onExportSaves: () -> Unit,
    onSubmitManualReport: (Set<ReportPhenomenonTag>, String) -> Unit,
    onReportCardClosed: () -> Unit,
    onExportDiagnostic: () -> Unit,
    onSafeExit: () -> Unit,
) {
    var capsuleExpanded by remember { mutableStateOf(initialCapsuleExpanded) }
    var moreMenuExpanded by remember { mutableStateOf(false) }
    var fastForwardPickerExpanded by remember { mutableStateOf(false) }
    var keypadVisible by remember { mutableStateOf(false) }
    var showReportSheet by remember { mutableStateOf(false) }
    var showExitConfirm by remember { mutableStateOf(false) }

    LaunchedEffect(errorMessage) {
        if (errorMessage != null) {
            onReleaseVirtualInputs()
            showReportSheet = false
            moreMenuExpanded = false
            fastForwardPickerExpanded = false
            keypadVisible = false
            showExitConfirm = false
        }
    }

    BackHandler(enabled = errorMessage == null) {
        when {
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
        if (readyForWebView && errorMessage == null) {
            AndroidView(
                factory = { ctx ->
                    GestureAwareVnWebView(ctx).apply {
                        layoutParams = ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT,
                        )
                        updateGestureConfig(gestureConfig)
                    }.also(onWebViewCreated)
                },
                update = { view ->
                    view.updateGestureConfig(gestureConfig)
                },
                modifier = Modifier.fillMaxSize(),
            )
        }

        AnimatedVisibility(
            visible = isLoading && errorMessage == null,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.align(Alignment.Center),
        ) {
            Surface(
                color = Color(0xCC161820),
                shape = RoundedCornerShape(20.dp),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 22.dp, vertical = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(22.dp),
                        strokeWidth = 2.5.dp,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Text(
                        text = statusText,
                        style = MaterialTheme.typography.bodyLarge,
                        color = Color(0xFFF2EEE7),
                    )
                }
            }
        }

        // 可选左右拇指快捷栏（WebView 轨自动隐去「悬停」无死键）
        SideQuickBars(
            visible = sideBarsVisible && errorMessage == null,
            viewportBounds = ViewportBounds(),
            isWebTrack = true,
            ctrlLocked = ctrlLocked,
            fastForwardMode = fastForwardMode,
            precisionMode = false,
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
            onToggleKeypad = {
                val next = !keypadVisible
                if (next) {
                    moreMenuExpanded = false
                    fastForwardPickerExpanded = false
                }
                keypadVisible = next
            },
        )

        // 折叠式 PC 功能小键盘（全键位与鼠标补充接入 WebView JS 派发）
        PcFunctionKeypad(
            visible = keypadVisible && errorMessage == null,
            lockedModifiers = lockedModifiers,
            onKeyTap = onVirtualKeyTap,
            onToggleModifier = onToggleVirtualModifier,
            onMouseAction = onVirtualMouseAction,
            onDismiss = { keypadVisible = false },
        )

        // 共享贴边「栞」悬浮控制条
        if (errorMessage == null) {
            GameControlOverlay(
                expanded = capsuleExpanded,
                onExpandedChange = { capsuleExpanded = it },
                moreMenuExpanded = moreMenuExpanded,
                onMoreMenuExpandedChange = { moreMenuExpanded = it },
                ctrlLocked = ctrlLocked,
                isWebTrack = true,
                telemetryActive = telemetryActive,
                showReportSheet = showReportSheet,
                switchTrackLabel = if (canFallbackToWindows) "切兼容层" else null,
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
                onRightClick = onRightClick,
                onToggleCtrlLock = onToggleCtrlLock,
                onBacklog = onBacklog,
                onToggleSoftKeyboard = {
                    onReleaseVirtualInputs()
                    keypadVisible = false
                    onToggleSoftKeyboard()
                },
                onSwitchTrack = onSwitchToWindows,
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
        }

        // 手动诊断上报浮卡
        if (telemetryActive && errorMessage == null) {
            AnimatedVisibility(
                visible = showReportSheet,
                enter = fadeIn(),
                exit = fadeOut(),
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .safeDrawingPadding()
                    .padding(top = if (capsuleExpanded) 64.dp else 12.dp, start = 16.dp, end = 16.dp),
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

        // 异常回退卡片（支持一键改用 Windows 兼容层启动）
        if (errorMessage != null) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .safeDrawingPadding()
                    .padding(20.dp),
                contentAlignment = Alignment.Center,
            ) {
                Surface(
                    color = Color(0xFF171A23),
                    shape = RoundedCornerShape(20.dp),
                    border = BorderStroke(1.dp, Color(0xFF353B4E)),
                    modifier = Modifier
                        .widthIn(max = 520.dp)
                        .fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(20.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                Icons.Rounded.WarningAmber,
                                contentDescription = null,
                                tint = Color(0xFFE5A96D),
                                modifier = Modifier.size(22.dp),
                            )
                            Text(
                                text = "《$gameTitle》轻运行舱加载异常",
                                style = MaterialTheme.typography.titleMedium,
                                color = Color(0xFFF2EEE7),
                            )
                        }
                        Text(
                            text = errorMessage,
                            style = MaterialTheme.typography.bodyMedium,
                            color = Color(0xFFB8B2A7),
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (canFallbackToWindows) {
                                Button(
                                    onClick = onSwitchToWindows,
                                    shape = MaterialTheme.shapes.small,
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = Color(0xFFE5A96D),
                                        contentColor = Color(0xFF241507),
                                    ),
                                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                                    modifier = Modifier
                                        .weight(1f)
                                        .heightIn(min = 48.dp),
                                ) {
                                    Icon(Icons.Rounded.SwapHoriz, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(5.dp))
                                    Text("改用 Windows 兼容层启动", maxLines = 1, softWrap = false)
                                }
                            }
                            OutlinedButton(
                                onClick = onExportDiagnostic,
                                border = BorderStroke(1.dp, Color(0xFF353B4E)),
                                shape = MaterialTheme.shapes.small,
                                modifier = Modifier.heightIn(min = 48.dp),
                            ) {
                                Icon(Icons.Rounded.BugReport, contentDescription = null, tint = Color(0xFFF2EEE7), modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(5.dp))
                                Text("导出诊断包", color = Color(0xFFF2EEE7), maxLines = 1, softWrap = false)
                            }
                            TextButton(
                                onClick = onSafeExit,
                                modifier = Modifier.heightIn(min = 48.dp),
                            ) {
                                Text("返回书架", color = Color(0xFFE5A96D), maxLines = 1, softWrap = false)
                            }
                        }
                    }
                }
            }
        }
    }
}
