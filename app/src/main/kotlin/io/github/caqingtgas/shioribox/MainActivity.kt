package io.github.caqingtgas.shioribox

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color as AndroidColor
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.windowsizeclass.ExperimentalMaterial3WindowSizeClassApi
import androidx.compose.material3.windowsizeclass.calculateWindowSizeClass
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import io.github.caqingtgas.shioribox.core.model.ConfigValueSource
import io.github.caqingtgas.shioribox.core.model.LaunchTrack
import io.github.caqingtgas.shioribox.data.GameEntryEntity
import io.github.caqingtgas.shioribox.ui.MainViewModel
import io.github.caqingtgas.shioribox.ui.ShioriAppRoot
import io.github.caqingtgas.shioribox.ui.TopDestination
import io.github.caqingtgas.shioribox.ui.game.LaunchRouteDecision
import io.github.caqingtgas.shioribox.ui.game.VnGameActivity
import io.github.caqingtgas.shioribox.ui.game.WebVnGameActivity
import io.github.caqingtgas.shioribox.ui.game.findRunnableWindowsExecutable
import io.github.caqingtgas.shioribox.ui.game.resolveLaunchTrackDecision
import io.github.caqingtgas.shioribox.ui.theme.ShioriBoxTheme
import io.github.caqingtgas.shioribox.ui.theme.ThemeMode
import io.github.caqingtgas.shioribox.update.AppUpdateInstaller
import io.github.caqingtgas.shioribox.update.ReleaseManifest
import io.github.caqingtgas.shioribox.update.UpdateInstallPrecheckResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class MainActivity : ComponentActivity() {

    private val viewModel: MainViewModel by viewModels()
    private val requestedTabState = mutableStateOf<TopDestination?>(null)

    private val requestLegacyStoragePermission = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { granted ->
        if (granted.values.all { it }) {
            pickGameDirectoryLauncher.launch(null)
        } else {
            Toast.makeText(this, "需要存储读取权限以访问本地作品目录", Toast.LENGTH_LONG).show()
        }
    }

    private val requestUnknownSourcesLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) {
        if (!viewModel.hasPendingInstallAfterPermission()) return@registerForActivityResult
        val granted = AppUpdateInstaller.canRequestPackageInstalls(this)
        val pending = viewModel.consumePendingInstallAfterPermission(permissionGranted = granted)
        if (pending != null) {
            launchApkInstaller(pending.apkFile, pending.manifest)
        } else if (!granted) {
            Toast.makeText(this, "尚未授予安装未知应用权限，授权后可再次点击立即安装", Toast.LENGTH_LONG).show()
        }
    }

    private val pickGameDirectoryLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree(),
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        val resolved = resolveValidatedLocalTreeUri(uri)
        resolved.onSuccess { dir ->
            viewModel.inspectDirectoryForImport(dir)
        }.onFailure { err ->
            Toast.makeText(
                this,
                err.message ?: "暂仅支持本机内部存储或标准外置 SD 卡目录",
                Toast.LENGTH_LONG,
            ).show()
        }
    }

    private val importRuntimePackLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            viewModel.importLocalRuntimePackage(uri)
        }
    }

    private val importSaveZipLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            viewModel.importSavesFromUri(uri)
        }
    }

    private val createLargeSaveExportLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip"),
    ) { uri ->
        if (uri == null) {
            viewModel.cancelPendingLargeSaveExport()
        } else {
            viewModel.completeLargeSaveExportAndRelease(uri)
        }
    }

    @OptIn(ExperimentalMaterial3WindowSizeClassApi::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        consumeIntentTab(intent)

        setContent {
            val settings by viewModel.settings.collectAsState()
            val windowSizeClass = calculateWindowSizeClass(this)
            val systemDark = isSystemInDarkTheme()
            val useDark = when (settings.themeMode) {
                ThemeMode.DARK -> true
                ThemeMode.LIGHT -> false
                ThemeMode.SYSTEM -> systemDark
            }
            DisposableEffect(useDark) {
                enableEdgeToEdge(
                    statusBarStyle = if (useDark) {
                        SystemBarStyle.dark(AndroidColor.TRANSPARENT)
                    } else {
                        SystemBarStyle.light(AndroidColor.TRANSPARENT, AndroidColor.TRANSPARENT)
                    },
                    navigationBarStyle = if (useDark) {
                        SystemBarStyle.dark(AndroidColor.TRANSPARENT)
                    } else {
                        SystemBarStyle.light(AndroidColor.TRANSPARENT, AndroidColor.TRANSPARENT)
                    },
                )
                onDispose {}
            }

            ShioriBoxTheme(themeMode = settings.themeMode) {
                ShioriAppRoot(
                    viewModel = viewModel,
                    windowSizeClass = windowSizeClass,
                    requestedTab = requestedTabState.value,
                    onConsumeRequestedTab = { requestedTabState.value = null },
                    onPickGameDirectory = { ensureStorageAccessThenPickDirectory() },
                    onImportLocalRuntimePack = { importRuntimePackLauncher.launch(arrayOf("*/*")) },
                    onPickSaveImportFile = { importSaveZipLauncher.launch(arrayOf("application/zip", "*/*")) },
                    onRequestLargeSaveExport = { group ->
                        val suggestedName = viewModel.prepareLargeSaveExport(group)
                        if (suggestedName != null) {
                            runCatching { createLargeSaveExportLauncher.launch(suggestedName) }
                                .onFailure { err ->
                                    viewModel.cancelPendingLargeSaveExport(emitNotice = false)
                                    Toast.makeText(
                                        this,
                                        "无法打开系统文件选择器：${err.message ?: "请检查系统文档应用"}",
                                        Toast.LENGTH_LONG,
                                    ).show()
                                }
                        }
                    },
                    onLaunchGame = { game -> routeAndLaunchGame(game) },
                    onOpenOfficialVcRedist = {
                        val intent = Intent(
                            Intent.ACTION_VIEW,
                            Uri.parse("https://aka.ms/vs/17/release/vc_redist.x86.exe"),
                        )
                        runCatching { startActivity(intent) }
                    },
                    onShareFile = { file, mime -> shareLocalFile(file, mime) },
                    onInstallUpdateApk = { apk, manifest -> launchApkInstaller(apk, manifest) },
                )
            }
        }
        (application as ShioriBoxApplication).markStartupHealthy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        consumeIntentTab(intent)
    }

    override fun onResume() {
        super.onResume()
        viewModel.refreshRuntimeStatus()
        if (viewModel.hasPendingInstallAfterPermission() && AppUpdateInstaller.canRequestPackageInstalls(this)) {
            val pending = viewModel.consumePendingInstallAfterPermission(permissionGranted = true)
            if (pending != null) {
                launchApkInstaller(pending.apkFile, pending.manifest)
            }
        }
    }

    private fun consumeIntentTab(intent: Intent?) {
        val tabName = intent?.getStringExtra(EXTRA_OPEN_TAB) ?: return
        val dest = TopDestination.entries.firstOrNull { it.name.equals(tabName, ignoreCase = true) }
        if (dest != null) {
            requestedTabState.value = dest
        }
    }

    private fun routeAndLaunchGame(game: GameEntryEntity) {
        if (viewModel.isFastStorageBusy(game.gameDirPath)) {
            Toast.makeText(this, "正在处理高速空间，请稍候完成后再启动", Toast.LENGTH_SHORT).show()
            return
        }
        lifecycleScope.launch {
            val freshGame = withContext(Dispatchers.IO) {
                runCatching { viewModel.repository.getGame(game.id) }.getOrNull()
            } ?: game
            val trackSource = freshGame.parsedLaunchTrackSource()
            val track = freshGame.parsedLaunchTrack()
            val needsProbe = trackSource == ConfigValueSource.AUTO ||
                track == LaunchTrack.AUTO ||
                track == LaunchTrack.NATIVE_WEBVIEW
            val probe = if (needsProbe) {
                withContext(Dispatchers.IO) {
                    runCatching { viewModel.repository.probeWebGame(freshGame) }.getOrNull()
                }
            } else {
                null
            }
            when (val decision = resolveLaunchTrackDecision(freshGame, probe)) {
                LaunchRouteDecision.UseWebView -> {
                    startActivity(WebVnGameActivity.createIntent(this@MainActivity, freshGame.id))
                }

                is LaunchRouteDecision.UseWindowsWine -> {
                    decision.fallbackNoticeZh?.let { notice ->
                        Toast.makeText(this@MainActivity, notice, Toast.LENGTH_LONG).show()
                    }
                    if (!viewModel.runtimeStatus.value.isReadyToLaunch) {
                        Toast.makeText(this@MainActivity, "请先在底座页完成运行环境安装", Toast.LENGTH_SHORT).show()
                        requestedTabState.value = TopDestination.RUNTIME
                        return@launch
                    }
                    startActivity(VnGameActivity.createIntent(this@MainActivity, freshGame.id))
                }

                is LaunchRouteDecision.Blocked -> {
                    val runnableExe = withContext(Dispatchers.IO) {
                        findRunnableWindowsExecutable(File(freshGame.gameDirPath))
                    }
                    if (runnableExe != null) {
                        val importedWin = withContext(Dispatchers.IO) {
                            runCatching {
                                val defaultAutoFit = viewModel.settings.value.gestureConfig.autoFitActiveWindow
                                val entry = viewModel.repository.importGame(
                                    gameDir = File(freshGame.gameDirPath),
                                    executableFile = runnableExe,
                                    makePrimary = true,
                                    defaultAutoFit = defaultAutoFit,
                                )
                                viewModel.repository.updateLaunchTrack(entry.id, LaunchTrack.WINDOWS_WINE)
                                entry
                            }.getOrNull()
                        }
                        if (importedWin != null) {
                            if (!viewModel.runtimeStatus.value.isReadyToLaunch) {
                                Toast.makeText(
                                    this@MainActivity,
                                    "${decision.reasonZh}，已自动关联「${runnableExe.name}」，请先在底座页完成运行环境安装",
                                    Toast.LENGTH_LONG,
                                ).show()
                                requestedTabState.value = TopDestination.RUNTIME
                                return@launch
                            }
                            Toast.makeText(
                                this@MainActivity,
                                "${decision.reasonZh}，已自动改用 Windows 兼容层启动「${runnableExe.name}」",
                                Toast.LENGTH_LONG,
                            ).show()
                            startActivity(VnGameActivity.createIntent(this@MainActivity, importedWin.id))
                            return@launch
                        }
                    }
                    Toast.makeText(this@MainActivity, decision.reasonZh, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun launchApkInstaller(apkFile: File, manifest: ReleaseManifest) {
        if (!viewModel.isCurrentUpdateTarget(manifest)) {
            Toast.makeText(this, "更新清单已刷新，请安装最新版本", Toast.LENGTH_LONG).show()
            return
        }
        if (!apkFile.isFile) {
            Toast.makeText(this, "安装包文件不存在，请重新下载", Toast.LENGTH_LONG).show()
            return
        }
        val precheck = AppUpdateInstaller.precheckApkArchive(
            context = this,
            apkFile = apkFile,
            currentVersionCode = BuildConfig.VERSION_CODE.toLong(),
            manifestExpectedCertSha256 = manifest.signingCertSha256,
            expectedVersionCode = manifest.versionCode.toLong(),
            expectedApkSha256 = manifest.apkSha256,
        )
        if (precheck is UpdateInstallPrecheckResult.Rejected) {
            Toast.makeText(this, "安装包安全校验未通过：${precheck.reasonZh}", Toast.LENGTH_LONG).show()
            return
        }
        if (!AppUpdateInstaller.canRequestPackageInstalls(this)) {
            viewModel.markPendingInstallAfterPermission(apkFile, manifest)
            Toast.makeText(this, "请开启“允许安装未知应用”，授权后返回自动更新", Toast.LENGTH_LONG).show()
            runCatching {
                requestUnknownSourcesLauncher.launch(
                    AppUpdateInstaller.createUnknownSourcesSettingsIntent(packageName),
                )
            }.onFailure { err ->
                viewModel.consumePendingInstallAfterPermission(permissionGranted = false)
                Toast.makeText(this, "无法打开安装授权页面：${err.message}", Toast.LENGTH_LONG).show()
            }
            return
        }
        if (!viewModel.isCurrentUpdateTarget(manifest)) {
            Toast.makeText(this, "更新清单已刷新，请安装最新版本", Toast.LENGTH_LONG).show()
            return
        }
        runCatching {
            startActivity(AppUpdateInstaller.createInstallIntent(this, apkFile))
        }.onFailure { err ->
            Toast.makeText(this, "拉起系统安装器失败：${err.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun ensureStorageAccessThenPickDirectory() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (!Environment.isExternalStorageManager()) {
                Toast.makeText(this, "请授予“所有文件访问权限”以便读取本地作品目录", Toast.LENGTH_LONG).show()
                val intent = Intent(
                    Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                    Uri.parse("package:$packageName"),
                )
                runCatching { startActivity(intent) }.onFailure {
                    startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                }
                return
            }
            pickGameDirectoryLauncher.launch(null)
        } else {
            val readOk = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.READ_EXTERNAL_STORAGE,
            ) == PackageManager.PERMISSION_GRANTED
            val writeOk = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.WRITE_EXTERNAL_STORAGE,
            ) == PackageManager.PERMISSION_GRANTED
            if (readOk && writeOk) {
                pickGameDirectoryLauncher.launch(null)
            } else {
                requestLegacyStoragePermission.launch(
                    arrayOf(
                        Manifest.permission.READ_EXTERNAL_STORAGE,
                        Manifest.permission.WRITE_EXTERNAL_STORAGE,
                    ),
                )
            }
        }
    }

    private fun resolveValidatedLocalTreeUri(treeUri: Uri): Result<File> = runCatching {
        if (treeUri.authority != EXTERNAL_STORAGE_DOCUMENTS_AUTHORITY) {
            error("暂不支持网盘或虚拟文档来源，请在本机「内部存储」或标准 SD 卡中选择作品文件夹")
        }
        val docId = DocumentsContract.getTreeDocumentId(treeUri)
            ?: error("无法解析所选目录标识")
        val parts = docId.split(":", limit = 2)
        if (parts.isEmpty()) error("目录标识格式无效")
        val volume = parts[0]
        val rel = parts.getOrElse(1) { "" }

        if (rel.contains('\u0000') || rel.split('/').any { it == ".." }) {
            error("所选目录路径包含非法片段")
        }

        val volumeRoot: File = when {
            volume.equals("primary", ignoreCase = true) -> Environment.getExternalStorageDirectory()
            REMOVABLE_VOLUME_REGEX.matches(volume) -> File("/storage/$volume")
            else -> error("暂不支持此存储卷（$volume），请将作品放在本机内部存储或标准 SD 卡")
        }.canonicalFile

        val candidate = (if (rel.isBlank()) volumeRoot else File(volumeRoot, rel)).canonicalFile
        if (candidate.path != volumeRoot.path && !candidate.path.startsWith(volumeRoot.path + File.separator)) {
            error("所选路径越出存储卷边界")
        }
        if (!candidate.isDirectory || !candidate.canRead()) {
            error("无法读取本机目录，请确认已开启“所有文件访问权限”：${candidate.absolutePath}")
        }
        candidate
    }

    private fun shareLocalFile(file: File, mimeType: String) {
        val uri = FileProvider.getUriForFile(this, "${packageName}.fileprovider", file)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = mimeType
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(intent, "分享文件"))
    }

    companion object {
        private const val EXTRA_OPEN_TAB = "extra_open_tab"
        private const val EXTERNAL_STORAGE_DOCUMENTS_AUTHORITY = "com.android.externalstorage.documents"
        private val REMOVABLE_VOLUME_REGEX = Regex("^[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}$")

        fun createIntent(context: Context, openTab: TopDestination? = null): Intent =
            Intent(context, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                if (openTab != null) {
                    putExtra(EXTRA_OPEN_TAB, openTab.name)
                }
            }
    }
}
