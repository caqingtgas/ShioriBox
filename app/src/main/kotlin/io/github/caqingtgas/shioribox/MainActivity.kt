package io.github.caqingtgas.shioribox

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.Settings
import android.widget.Toast
import android.graphics.Color as AndroidColor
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
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import io.github.caqingtgas.shioribox.diag.DebugTelemetryDeepLinkParser
import io.github.caqingtgas.shioribox.diag.DeepLinkParseResult
import io.github.caqingtgas.shioribox.ui.MainViewModel
import io.github.caqingtgas.shioribox.ui.ShioriAppRoot
import io.github.caqingtgas.shioribox.ui.game.VnGameActivity
import io.github.caqingtgas.shioribox.ui.theme.ShioriBoxTheme
import io.github.caqingtgas.shioribox.ui.theme.ThemeMode
import java.io.File

class MainActivity : ComponentActivity() {

    private val viewModel: MainViewModel by viewModels()

    private val requestLegacyStoragePermission = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { granted ->
        if (granted.values.all { it }) {
            pickGameDirectoryLauncher.launch(null)
        } else {
            Toast.makeText(this, "需要存储读取权限以访问本地 PC 游戏目录", Toast.LENGTH_LONG).show()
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

    private val importDirectX9Launcher = registerForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            viewModel.importUserDirectX9LocalFile(uri)
        }
    }

    private val importSaveZipLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            viewModel.importSavesFromUri(uri)
        }
    }

    @OptIn(ExperimentalMaterial3WindowSizeClassApi::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null) {
            handleTelemetryDeepLink(intent)
        }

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
                    onPickGameDirectory = { ensureStorageAccessThenPickDirectory() },
                    onImportLocalRuntimePack = { importRuntimePackLauncher.launch(arrayOf("*/*")) },
                    onImportUserDirectX9 = { importDirectX9Launcher.launch(arrayOf("*/*")) },
                    onPickSaveImportFile = { importSaveZipLauncher.launch(arrayOf("application/zip", "*/*")) },
                    onLaunchGame = { game ->
                        startActivity(VnGameActivity.createIntent(this, game.id))
                    },
                    onOpenOfficialVcRedist = {
                        val intent = Intent(
                            Intent.ACTION_VIEW,
                            Uri.parse("https://aka.ms/vs/17/release/vc_redist.x86.exe"),
                        )
                        runCatching { startActivity(intent) }
                    },
                    onShareFile = { file, mime -> shareLocalFile(file, mime) },
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleTelemetryDeepLink(intent)
    }

    override fun onResume() {
        super.onResume()
        viewModel.refreshRuntimeStatus()
    }

    private fun handleTelemetryDeepLink(intent: Intent?) {
        if (!BuildConfig.TELEMETRY_CAPABLE) return
        when (val result = DebugTelemetryDeepLinkParser.parse(intent)) {
            DeepLinkParseResult.NotTelemetryLink -> Unit
            is DeepLinkParseResult.Valid -> viewModel.proposeTelemetryDeepLink(result.pending)
            is DeepLinkParseResult.Invalid -> {
                Toast.makeText(this, "诊断配置链接无效：${result.reasonZh}", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun ensureStorageAccessThenPickDirectory() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (!Environment.isExternalStorageManager()) {
                Toast.makeText(this, "请授予“所有文件访问权限”以便 Wine 容器读取本地游戏目录", Toast.LENGTH_LONG).show()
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

    /**
     * Strictly validates that the picked SAF tree belongs to Android's local external storage
     * provider and resolves canonically within the expected storage volume. Cloud / virtual
     * providers cannot be directly executed by Bionic Wine and return a clear Chinese error.
     */
    private fun resolveValidatedLocalTreeUri(treeUri: Uri): Result<File> = runCatching {
        if (treeUri.authority != EXTERNAL_STORAGE_DOCUMENTS_AUTHORITY) {
            error("暂不支持网盘或虚拟文档来源，请在本机「内部存储」或标准 SD 卡中选择游戏文件夹")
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
        private const val EXTERNAL_STORAGE_DOCUMENTS_AUTHORITY = "com.android.externalstorage.documents"
        private val REMOVABLE_VOLUME_REGEX = Regex("^[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}$")
    }
}
