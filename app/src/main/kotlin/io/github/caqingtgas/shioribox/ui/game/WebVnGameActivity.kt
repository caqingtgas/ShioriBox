package io.github.caqingtgas.shioribox.ui.game

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color as AndroidColor
import android.os.Bundle
import android.os.SystemClock
import android.view.ViewGroup
import android.view.WindowManager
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
import io.github.caqingtgas.shioribox.ShioriBoxApplication
import io.github.caqingtgas.shioribox.core.model.LaunchTrack
import io.github.caqingtgas.shioribox.data.GameEntryEntity
import io.github.caqingtgas.shioribox.diag.ReportPhenomenonTag
import io.github.caqingtgas.shioribox.diag.SessionTelemetryAnchor
import io.github.caqingtgas.shioribox.runtime.web.WebVnAssetServer
import io.github.caqingtgas.shioribox.runtime.web.WebVnRuntimeEvent
import io.github.caqingtgas.shioribox.runtime.web.WebVnSaveBridge
import io.github.caqingtgas.shioribox.ui.theme.ShioriBoxTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * 内置原生 Android WebView 轻运行舱：
 * 面向 TyranoScript、RPG Maker MV/MZ、HTML5 与非加密 Electron (app.asar) 视觉小说，
 * 共享同一高速空间会话占用/回写生命周期、贴边「栞」悬浮条与跨设备存档体系。
 */
class WebVnGameActivity : ComponentActivity() {

    private val app by lazy { application as ShioriBoxApplication }
    private var currentGame: GameEntryEntity? = null
    private var webView: WebView? = null
    private var assetServer: WebVnAssetServer? = null
    private var saveBridge: WebVnSaveBridge? = null
    private var activeSessionId: String? = null
    private var occupancyHeld = AtomicBoolean(false)
    private var sessionAnchor: SessionTelemetryAnchor? = null
    private var sessionStartUptimeMs: Long = 0L
    private val cleanedUp = AtomicBoolean(false)
    private val manualReportInFlight = AtomicBoolean(false)
    private val bestCoverJpeg = AtomicReference<ByteArray?>(null)
    private var ctrlPulseJob: Job? = null

    private val isLoadingState = mutableStateOf(true)
    private val statusTextState = mutableStateOf("正在启动内置轻运行舱…")
    private val errorMessageState = mutableStateOf<String?>(null)
    private val canFallbackToWindowsState = mutableStateOf(false)
    private val ctrlLockedState = mutableStateOf(false)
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

        val initialSettings = app.preferences.settings.value
        prepareWebSession(gameId)

        setContent {
            val telemetryCfg by app.preferences.telemetryConfig.collectAsState()
            ShioriBoxTheme(themeMode = initialSettings.themeMode) {
                WebVnGameScreen(
                    gameTitle = currentGame?.title ?: "轻运行舱",
                    isLoading = isLoadingState.value,
                    statusText = statusTextState.value,
                    errorMessage = errorMessageState.value,
                    canFallbackToWindows = canFallbackToWindowsState.value,
                    readyForWebView = readyForWebViewState.value,
                    ctrlLocked = ctrlLockedState.value,
                    initialCapsuleExpanded = initialSettings.showCapsuleOnLaunch,
                    telemetryActive = telemetryCfg.isActive,
                    onWebViewCreated = { view -> attachPreparedWebView(view) },
                    onToggleCtrlLock = { toggleCtrlSkip() },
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

    private fun prepareWebSession(gameId: String) {
        lifecycleScope.launch {
            var ownedDir: String? = null
            var ownedId: String? = null
            try {
                val game = app.repository.getGame(gameId)
                if (game == null) {
                    Toast.makeText(this@WebVnGameActivity, "未找到作品记录", Toast.LENGTH_SHORT).show()
                    finish()
                    return@launch
                }
                currentGame = game
                statusTextState.value = "正在载入《${game.title}》…"

                val setup = withContext(Dispatchers.IO) {
                    val hasWinExe = game.executableName.endsWith(".exe", ignoreCase = true) ||
                        app.repository.discoverExecutables(File(game.gameDirPath))
                            .any { it.extension.equals("exe", ignoreCase = true) }
                    runOnUiThread { canFallbackToWindowsState.value = hasWinExe }

                    val sessionId = UUID.randomUUID().toString()
                    val acquired = app.repository.acquireSessionOccupancy(game.gameDirPath, sessionId)
                    if (!acquired) {
                        val errMsg = app.fastGameStorageManager.getStateForDir(game.gameDirPath)?.lastSyncErrorZh
                        error(errMsg ?: "该作品正在同步或存在待处理的存档冲突，请先返回详情页处理")
                    }
                    ownedDir = game.gameDirPath
                    ownedId = sessionId
                    activeSessionId = sessionId
                    occupancyHeld.set(true)

                    sessionAnchor = app.telemetryCoordinator.captureSessionAnchor(game)
                    val config = app.repository.buildWebLaunchConfig(game, activeSessionId = sessionId)
                    val server = WebVnAssetServer(config)
                    val bridge = WebVnSaveBridge(config) { event ->
                        if (event is WebVnRuntimeEvent.SaveFailed) {
                            runOnUiThread {
                                Toast.makeText(this@WebVnGameActivity, event.message, Toast.LENGTH_LONG).show()
                            }
                        }
                    }
                    server to bridge
                }

                assetServer = setup.first
                saveBridge = setup.second
                sessionStartUptimeMs = SystemClock.elapsedRealtime()
                readyForWebViewState.value = true
                webView?.let { attachPreparedWebView(it) }
            } catch (err: Throwable) {
                if (ownedDir != null && ownedId != null && occupancyHeld.compareAndSet(true, false)) {
                    withContext(Dispatchers.IO) {
                        app.repository.releaseSessionOccupancy(ownedDir!!, ownedId!!)
                    }
                }
                isLoadingState.value = false
                errorMessageState.value = err.message ?: "内置轻运行舱无法载入此作品"
            }
        }
    }

    private fun attachPreparedWebView(view: WebView) {
        if (webView === view && view.url != null) return
        webView = view
        val server = assetServer ?: return
        val bridge = saveBridge ?: return
        view.setBackgroundColor(AndroidColor.parseColor("#0A0B0F"))
        view.isFocusable = true
        view.isFocusableInTouchMode = true
        var imeWasVisible = false
        ViewCompat.setOnApplyWindowInsetsListener(view) { _, insets ->
            val visible = insets.isVisible(WindowInsetsCompat.Type.ime())
            if (imeWasVisible && !visible) enterImmersiveMode()
            imeWasVisible = visible
            insets
        }
        server.attachTo(view, bridge) { event ->
            runOnUiThread {
                when (event) {
                    is WebVnRuntimeEvent.PageLoaded -> {
                        isLoadingState.value = false
                        scheduleSettledCoverCapture()
                    }
                    is WebVnRuntimeEvent.LoadFailed -> {
                        isLoadingState.value = false
                        errorMessageState.value = "网页资源载入失败（状态码 ${event.statusCode}），可尝试改用 Windows 兼容层启动"
                    }
                    is WebVnRuntimeEvent.SaveFailed -> {
                        Toast.makeText(this@WebVnGameActivity, event.message, Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
        view.loadUrl(server.entryUrl)
    }

    private fun scheduleSettledCoverCapture() {
        lifecycleScope.launch {
            delay(2_200L)
            if (cleanedUp.get() || isFinishing || isDestroyed) return@launch
            val jpeg = captureWebViewCoverJpeg(webView)
            if (jpeg != null) {
                bestCoverJpeg.set(jpeg)
            }
        }
    }

    private fun toggleCtrlSkip() {
        val next = !ctrlLockedState.value
        ctrlLockedState.value = next
        ctrlPulseJob?.cancel()
        if (next) {
            dispatchWebCtrlEvent(down = true)
            ctrlPulseJob = lifecycleScope.launch {
                while (ctrlLockedState.value && !cleanedUp.get()) {
                    delay(140L)
                    dispatchWebCtrlEvent(down = true)
                }
            }
        } else {
            dispatchWebCtrlEvent(down = false)
        }
    }

    private fun dispatchWebCtrlEvent(down: Boolean) {
        val type = if (down) "keydown" else "keyup"
        val js = """
            (function() {
              var ev = new KeyboardEvent('$type', {
                key: 'Control', code: 'ControlLeft', keyCode: 17, which: 17, ctrlKey: $down, bubbles: true, cancelable: true
              });
              window.dispatchEvent(ev);
              document.dispatchEvent(ev);
            })();
        """.trimIndent()
        webView?.evaluateJavascript(js, null)
    }

    private fun triggerWebBacklog() {
        val js = """
            (function() {
              var target = document.querySelector('canvas') || document.body || window;
              target.dispatchEvent(new WheelEvent('wheel', { deltaY: -120, bubbles: true, cancelable: true }));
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
        val jpeg = captureWebViewCoverJpeg(webView)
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
            val result = withContext(Dispatchers.IO) {
                runCatching { saveBridge?.flush() }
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

        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                runCatching { saveBridge?.flush() }
                val res = runCatching {
                    appRef.telemetryCoordinator.submitManualCapsuleReport(
                        game = gameSnap,
                        session = null,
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
            val extra = errorMessageState.value?.let { mapOf("webview-error.txt" to it) } ?: emptyMap()
            app.repository.exportDiagnosticBundle("webview-${System.currentTimeMillis()}", currentGame, extra, rawDebug)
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
        lifecycleScope.launch {
            app.repository.updateLaunchTrack(gameId, LaunchTrack.WINDOWS_WINE)
            closeAndFinish(launchAfter = VnGameActivity.createIntent(this@WebVnGameActivity, gameId))
        }
    }

    private fun closeAndFinish(launchAfter: Intent? = null) {
        val coverNow = captureWebViewCoverJpeg(webView)
        if (coverNow != null) {
            bestCoverJpeg.set(coverNow)
        }
        val cleanupJob = finalizeWebSessionAsync()
        if (launchAfter != null) {
            lifecycleScope.launch {
                cleanupJob?.join()
                runCatching { startActivity(launchAfter) }
                finish()
            }
        } else {
            finish()
        }
    }

    private fun finalizeWebSessionAsync(): Job? {
        if (!cleanedUp.compareAndSet(false, true)) return null
        ctrlPulseJob?.cancel()
        ctrlLockedState.value = false

        val viewToDestroy = webView
        webView = null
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
        val sessionId = activeSessionId
        val shouldRelease = occupancyHeld.compareAndSet(true, false)
        val durationMs = if (sessionStartUptimeMs > 0L) {
            (SystemClock.elapsedRealtime() - sessionStartUptimeMs).coerceAtLeast(0L)
        } else {
            0L
        }
        val coverBytes = bestCoverJpeg.get()
        val appRef = app
        val appCtx = applicationContext

        if (shouldRelease && game != null && sessionId != null) {
            appRef.fastGameStorageManager.markSessionPendingSync(game.gameDirPath, sessionId)
        }

        return appRef.appIoScope.launch {
            try {
                runCatching { bridge?.close() }
                if (game != null && durationMs > 0L) {
                    runCatching {
                        appRef.repository.recordSession(
                            gameId = game.id,
                            durationMs = durationMs,
                            exitCode = 0,
                            diagnosisTitle = null,
                        )
                    }
                }
                if (game != null && coverBytes != null) {
                    runCatching { appRef.repository.saveAutoExitCover(game.gameDirPath, coverBytes) }
                }
                if (shouldRelease && game != null && sessionId != null) {
                    val syncRes = runCatching {
                        appRef.fastGameStorageManager.syncModifiedFilesBackToExternal(
                            externalDirPath = game.gameDirPath,
                            sessionId = sessionId,
                        )
                    }.getOrElse { Result.failure(it) }
                    syncRes.onSuccess { sync ->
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
                }
            } finally {
                if (shouldRelease && game != null && sessionId != null) {
                    appRef.repository.releaseSessionOccupancy(game.gameDirPath, sessionId)
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        enterImmersiveMode()
        webView?.onResume()
    }

    override fun onPause() {
        ctrlPulseJob?.cancel()
        if (ctrlLockedState.value) {
            ctrlLockedState.value = false
            dispatchWebCtrlEvent(down = false)
        }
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

    companion object {
        private const val EXTRA_GAME_ID = "extra_game_id"

        fun createIntent(context: Context, gameId: String): Intent =
            Intent(context, WebVnGameActivity::class.java).putExtra(EXTRA_GAME_ID, gameId)

        private fun captureWebViewCoverJpeg(view: WebView?): ByteArray? {
            if (view == null || view.width <= 0 || view.height <= 0) return null
            return runCatching {
                val targetW = 640
                val targetH = 400 // 16:10 装帧封面比例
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

                    // 采样检测非纯黑帧，避免把黑屏载入图存成封面
                    var brightSamples = 0
                    var totalSamples = 0
                    val stepX = targetW / 16
                    val stepY = targetH / 10
                    for (y in stepY / 2 until targetH step stepY) {
                        for (x in stepX / 2 until targetW step stepX) {
                            val px = bmp.getPixel(x, y)
                            val luma = (AndroidColor.red(px) * 299 + AndroidColor.green(px) * 587 + AndroidColor.blue(px) * 114) / 1000
                            if (luma > 14) brightSamples++
                            totalSamples++
                        }
                    }
                    if (totalSamples == 0 || brightSamples.toFloat() / totalSamples < 0.15f) {
                        return@runCatching null
                    }

                    ByteArrayOutputStream().use { out ->
                        bmp.compress(Bitmap.CompressFormat.JPEG, 86, out)
                        out.toByteArray()
                    }
                } finally {
                    bmp.recycle()
                }
            }.getOrNull()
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
    initialCapsuleExpanded: Boolean,
    telemetryActive: Boolean,
    onWebViewCreated: (WebView) -> Unit,
    onToggleCtrlLock: () -> Unit,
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
    var showReportSheet by remember { mutableStateOf(false) }
    var showExitConfirm by remember { mutableStateOf(false) }

    BackHandler(enabled = errorMessage == null) {
        when {
            showReportSheet -> {
                showReportSheet = false
                onReportCardClosed()
            }
            moreMenuExpanded -> moreMenuExpanded = false
            else -> showExitConfirm = true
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
                    WebView(ctx).apply {
                        layoutParams = ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT,
                        )
                    }.also(onWebViewCreated)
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
                onToggleCtrlLock = onToggleCtrlLock,
                onBacklog = onBacklog,
                onToggleSoftKeyboard = onToggleSoftKeyboard,
                onSwitchTrack = onSwitchToWindows,
                onCaptureCover = onCaptureCover,
                onExportSaves = onExportSaves,
                onToggleReportSheet = {
                    val next = !showReportSheet
                    showReportSheet = next
                    if (!next) onReportCardClosed()
                },
                onRequestExit = { showExitConfirm = true },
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
