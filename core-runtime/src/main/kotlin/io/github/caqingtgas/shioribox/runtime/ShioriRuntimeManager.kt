package io.github.caqingtgas.shioribox.runtime

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.OpenableColumns
import android.system.Os
import com.winlator.cmod.core.GPUInformation
import io.github.caqingtgas.shioribox.core.dll.DirectX9DllValidator
import io.github.caqingtgas.shioribox.core.dll.DirectX9TargetArch
import io.github.caqingtgas.shioribox.core.dll.ValidatedDirectX9Dll
import io.github.caqingtgas.shioribox.core.locale.CjkProfileGenerator
import io.github.caqingtgas.shioribox.core.locale.FontConfigGenerator
import io.github.caqingtgas.shioribox.core.locale.RegValueType
import io.github.caqingtgas.shioribox.core.locale.WineRegistryEntry
import io.github.caqingtgas.shioribox.core.locale.WineRegistryPatcher
import io.github.caqingtgas.shioribox.core.manifest.RuntimeCatalog
import io.github.caqingtgas.shioribox.core.manifest.RuntimeComponentSpec
import io.github.caqingtgas.shioribox.core.manifest.RuntimeComponentType
import io.github.caqingtgas.shioribox.core.manifest.Sha256Verifier
import io.github.caqingtgas.shioribox.core.model.GameLocale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipFile
import kotlin.concurrent.thread

internal fun validateWineBinaryInRoot(root: File): File {
    val wineBin = File(root, "bin/wine")
    val resolved = runCatching {
        val rootPrefix = root.canonicalPath.trimEnd(File.separatorChar) + File.separator
        wineBin.canonicalFile.takeIf { target ->
            target.path.startsWith(rootPrefix) &&
                Files.isRegularFile(target.toPath(), LinkOption.NOFOLLOW_LINKS) &&
                (Files.isRegularFile(wineBin.toPath(), LinkOption.NOFOLLOW_LINKS) ||
                    Files.isSymbolicLink(wineBin.toPath()))
        }
    }.getOrNull()
    return requireNotNull(resolved) { "Wine/Proton 包校验失败：未找到 bin/wine 可执行文件" }
}

internal fun removeWineBuiltinLinks(prefixRoot: File, directory: File, imageFsOptDir: File) {
    ArchiveExtractor.assertNoSymlinkAncestors(prefixRoot, File(directory, "kernel32.dll"))
    val opt = imageFsOptDir.toPath().toAbsolutePath().normalize()
    for (file in directory.listFiles().orEmpty()) {
        val path = file.toPath().toAbsolutePath()
        if (!Files.isSymbolicLink(path)) continue
        // Match even dangling links after a Proton update or switch.
        val target = path.parent.resolve(Files.readSymbolicLink(path)).normalize()
        if (target != opt && target.startsWith(opt)) Files.deleteIfExists(path)
    }
}

internal fun linkWineBuiltinDrivers(
    prefixRoot: File,
    srcDir: File,
    driversDir: File,
    imageFsOptDir: File,
    symlinkCreator: (File, String) -> Unit,
): Int {
    if (!srcDir.isDirectory) return 0
    ArchiveExtractor.assertNoSymlinkAncestors(prefixRoot, driversDir)
    driversDir.mkdirs()
    removeWineBuiltinLinks(prefixRoot, driversDir, imageFsOptDir)
    ArchiveExtractor.assertNoSymlinkAncestors(prefixRoot, File(driversDir, "mountmgr.sys"))
    var count = 0
    for (src in srcDir.listFiles().orEmpty()) {
        val name = src.name
        if (!name.endsWith(".sys", ignoreCase = true)) continue
        if (!Files.isRegularFile(src.toPath(), LinkOption.NOFOLLOW_LINKS)) continue
        val dst = File(driversDir, name)
        val dstPath = dst.toPath()
        val desiredTarget = src.absolutePath
        if (Files.isSymbolicLink(dstPath) && Files.readSymbolicLink(dstPath).toString() == desiredTarget) {
            count++
            continue
        }
        // prefixPack extracts regular-file copies of Wine's kernel drivers (mountmgr.sys,
        // sharedgpures.sys, nsiproxy.sys, ndis.sys, winebus.sys); switching Proton x86_64 <-> ARM64EC
        // must replace those matching builtin .sys files so winedevice.exe doesn't fail with c0000142.
        symlinkCreator(dst, desiredTarget)
        count++
    }
    return count
}

@Serializable
private data class InstalledRuntimeState(
    val installedVersions: Map<String, String> = emptyMap(),
    val unverifiedCustomIds: Set<String> = emptySet(),
)

@Serializable
private data class UserDirectX9State(
    val syswow64Dlls: Set<String> = emptySet(),
    val system32Dlls: Set<String> = emptySet(),
    val updatedAtEpochMs: Long = 0L,
)

@Serializable
private data class ShioriPackManifest(
    val schemaVersion: Int = 1,
    val packName: String = "",
    val entries: List<ShioriPackEntry> = emptyList(),
)

@Serializable
private data class ShioriPackEntry(
    val id: String,
    val fileName: String,
    val sizeBytes: Long = 0L,
    val sha256: String? = null,
)

class ShioriRuntimeManager private constructor(
    private val appContext: Context?,
    private val filesRootDir: File,
    private val cacheRootDir: File,
) {
    constructor(context: Context) : this(
        appContext = context.applicationContext,
        filesRootDir = context.applicationContext.filesDir,
        cacheRootDir = context.applicationContext.cacheDir,
    )

    internal constructor(filesDir: File, cacheDir: File) : this(
        appContext = null,
        filesRootDir = filesDir,
        cacheRootDir = cacheDir,
    )

    companion object {
        const val DIRECTX9_COMPONENT_ID = "directx9-jun2010"
        private const val USER_DX9_STATE_FILENAME = ".shiori_user_dx9_dlls.json"
        private const val MAX_USER_DX9_STATE_BYTES = 64L * 1024
        private const val MAX_DX9_UPLOAD_BYTES = 256L * 1024 * 1024
        private const val MAX_LOCAL_RUNTIME_PACKAGE_BYTES = 1024L * 1024 * 1024
        private const val MAX_DX9_ZIP_ENTRIES = 2_000
        private const val MAX_DX9_TOTAL_EXTRACTED_BYTES = 384L * 1024 * 1024
        private const val CABEXTRACT_LIST_TIMEOUT_MS = 15_000L
        private const val CABEXTRACT_SINGLE_TIMEOUT_MS = 30_000L
        private const val CABEXTRACT_OUTER_EXE_TIMEOUT_MS = 90_000L
        private const val CABEXTRACT_INNER_CAB_TIMEOUT_MS = 20_000L
        private const val CABEXTRACT_INNER_TOTAL_BUDGET_MS = 180_000L
        private const val PROCESS_OUTPUT_CAP_CHARS = 128 * 1024
        private val CAB_LIST_LINE_REGEX = Regex("""^\s*(\d+)\s*\|[^|]+\|\s*(.+?)\s*$""")
        private const val DX9_MISSING_VALID_DLL_MESSAGE =
            "未在所选文件中找到合法的 DirectX 9.0c 原生 DLL（d3dx9_*.dll / d3dcompiler_*.dll），请确认文件来自微软官方 DirectX 9.0c 安装包或有效压缩包"
    }

    private val installMutex = Mutex()
    private val prefixSyncLock = Any()
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true }
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(25, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    fun getImageFsRoot(): File = File(filesRootDir, "imagefs")
    fun getPrefixDir(): File = File(filesRootDir, "prefix/default")
    fun getLogsDir(): File = File(filesRootDir, "logs").apply { mkdirs() }
    fun getBackupsDir(): File = File(filesRootDir, "backups").apply { mkdirs() }
    fun getComponentsDir(): File = File(filesRootDir, "components").apply { mkdirs() }
    fun getFastGamesDir(): File = File(filesRootDir, "fast_games")
    fun getWineRoot(isArm64Ec: Boolean): File =
        File(getImageFsRoot(), if (isArm64Ec) "opt/proton-arm64ec" else "opt/proton-x86_64")

    internal fun hasArm64EcWine(): Boolean =
        runCatching { validateWineBinaryInRoot(getWineRoot(true)) }.isSuccess

    fun findFexCoreDlls(): Pair<File, File>? = findFexCoreDlls(File(getComponentsDir(), "fexcore"))

    private fun findFexCoreDlls(dir: File): Pair<File, File>? {
        val arm64 = findFileInDir(dir, "libarm64ecfex.dll") ?: return null
        val wow64 = findFileInDir(dir, "libwow64fex.dll") ?: return null
        return arm64 to wow64
    }

    private fun stateFile(): File = File(filesRootDir, "runtime_state.json")

    private fun userDirectX9StateFile(): File = File(getPrefixDir(), ".wine/$USER_DX9_STATE_FILENAME")

    private data class InstalledUserDx9Entry(
        val archLabel: String,
        val normalizedFileName: String,
        val file: File,
    )

    private data class SubprocessResult(
        val exitCode: Int?,
        val timedOut: Boolean,
        val output: String,
    )

    private data class CabListEntry(
        val sizeBytes: Long,
        val path: String,
    )

    private fun readUserDirectX9State(): UserDirectX9State {
        val prefixRoot = getPrefixDir()
        val f = userDirectX9StateFile()
        if (runCatching { ArchiveExtractor.assertNoSymlinkAncestors(prefixRoot, f) }.isFailure) {
            return UserDirectX9State()
        }
        val path = f.toPath()
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || f.length() > MAX_USER_DX9_STATE_BYTES) {
            return UserDirectX9State()
        }
        return runCatching { json.decodeFromString<UserDirectX9State>(f.readText(Charsets.UTF_8)) }
            .getOrDefault(UserDirectX9State())
    }

    private fun discoverUserDirectX9Entries(): List<InstalledUserDx9Entry> {
        val prefixRoot = getPrefixDir()
        val winePrefix = File(prefixRoot, ".wine")
        val state = readUserDirectX9State()
        val results = linkedMapOf<String, InstalledUserDx9Entry>()

        fun collectDir(archLabel: String, dir: File, trackedNames: Set<String>) {
            if (runCatching { ArchiveExtractor.assertNoSymlinkAncestors(prefixRoot, dir) }.isFailure) return
            if (!Files.isDirectory(dir.toPath(), LinkOption.NOFOLLOW_LINKS)) return
            val candidates = linkedMapOf<String, File>()
            for (tracked in trackedNames) {
                if (!DirectX9DllValidator.isWhitelistedDllName(tracked)) continue
                val file = File(dir, tracked)
                if (runCatching { ArchiveExtractor.assertNoSymlinkAncestors(prefixRoot, file) }.isSuccess) {
                    candidates[tracked.lowercase(Locale.ROOT)] = file
                }
            }
            for (file in dir.listFiles().orEmpty()) {
                if (!DirectX9DllValidator.isWhitelistedDllName(file.name)) continue
                candidates.putIfAbsent(file.name.lowercase(Locale.ROOT), file)
            }
            for ((_, file) in candidates) {
                if (!Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)) continue
                val validated = DirectX9DllValidator.validateNativeDll(file, file.name) ?: continue
                val key = "$archLabel/${validated.normalizedFileName}"
                results[key] = InstalledUserDx9Entry(archLabel, validated.normalizedFileName, file)
            }
        }

        collectDir("system32", File(winePrefix, "drive_c/windows/system32"), state.system32Dlls)
        collectDir("syswow64", File(winePrefix, "drive_c/windows/syswow64"), state.syswow64Dlls)
        return results.entries.sortedBy { it.key }.map { it.value }
    }

    fun listUserDirectX9InstalledFiles(): List<String> =
        discoverUserDirectX9Entries().map { "${it.archLabel}/${it.normalizedFileName}" }

    private fun readState(): InstalledRuntimeState {
        val f = stateFile()
        if (!f.isFile) return InstalledRuntimeState()
        return runCatching { json.decodeFromString<InstalledRuntimeState>(f.readText()) }
            .getOrDefault(InstalledRuntimeState())
    }

    private fun recordInstalled(id: String, version: String, verifiedOfficial: Boolean) {
        val current = readState()
        val updatedUnverified = if (verifiedOfficial) {
            current.unverifiedCustomIds - id
        } else {
            current.unverifiedCustomIds + id
        }
        val updated = current.copy(
            installedVersions = current.installedVersions + (id to version),
            unverifiedCustomIds = updatedUnverified,
        )
        ArchiveExtractor.safeWriteTextNoFollow(
            rootDir = filesRootDir,
            target = stateFile(),
            content = json.encodeToString(updated),
        )
    }

    private fun clearInstalledRecord(id: String) {
        val current = readState()
        if (id !in current.installedVersions && id !in current.unverifiedCustomIds) return
        val updated = current.copy(
            installedVersions = current.installedVersions - id,
            unverifiedCustomIds = current.unverifiedCustomIds - id,
        )
        ArchiveExtractor.safeWriteTextNoFollow(
            rootDir = filesRootDir,
            target = stateFile(),
            content = json.encodeToString(updated),
        )
    }

    fun getGpuRendererString(): String {
        val detected = appContext?.let { ctx ->
            runCatching { GPUInformation.getRenderer(null, ctx) }.getOrNull()
        }
        if (!detected.isNullOrBlank() && !detected.equals("unknown", ignoreCase = true)) {
            return detected
        }
        return "${Build.HARDWARE} / ${Build.BOARD}"
    }

    fun getStatus(): RuntimeInstallStatus {
        val state = readState()
        val installed = mutableSetOf<String>()

        val imageFsRoot = getImageFsRoot()
        val imageFsUsrLib = File(imageFsRoot, "usr/lib")
        val wineX64Bin = File(getWineRoot(false), "bin/wine")
        val wineArm64Bin = File(getWineRoot(true), "bin/wine")
        val wineArm64Ready = hasArm64EcWine()
        val fexCoreInstalled = findFexCoreDlls() != null
        val box64Bin = File(imageFsRoot, "usr/bin/box64")
        val vulkanWrapperSo = File(imageFsRoot, "usr/lib/libvulkan_wrapper.so")
        val mesaGlSo = File(imageFsRoot, "usr/lib/libGL.so.1.5.0")
        val notoFontPrefix = File(getPrefixDir(), ".wine/drive_c/windows/Fonts/${CjkProfileGenerator.NOTO_CJK_FILENAME}")
        val notoFontSys = File(imageFsRoot, "usr/share/fonts/${CjkProfileGenerator.NOTO_CJK_FILENAME}")
        val lavSplitter = File(getComponentsDir(), "lavfilters/LAVSplitter.ax")
        val cncDdrawDll = findFileInDir(File(getComponentsDir(), "cnc-ddraw"), "ddraw.dll")
        val dxvkSarekDll = findFileInDir(File(getComponentsDir(), "dxvk/dxvk-1.11.1-sarek"), "d3d11.dll")
        val dxvkModernDll = findFileInDir(File(getComponentsDir(), "dxvk/dxvk-2.4.1"), "d3d11.dll")

        val fontsConfFile = File(imageFsRoot, "usr/etc/fonts/fonts.conf")
        val winePrefix = File(getPrefixDir(), ".wine")
        val prefixFontsDir = File(winePrefix, "drive_c/windows/Fonts")
        val prefixUserReg = File(winePrefix, "user.reg")
        val prefixSystemReg = File(winePrefix, "system.reg")
        val sys32Kernel32 = File(winePrefix, "drive_c/windows/system32/kernel32.dll")
        val wow64Kernel32 = File(winePrefix, "drive_c/windows/syswow64/kernel32.dll")
        val localeNls = File(winePrefix, "drive_c/windows/system32/locale.nls")
        val updateStamp = File(winePrefix, ".update-timestamp")

        val prefixReady = prefixFontsDir.isDirectory &&
            fontsConfFile.isFile &&
            prefixUserReg.isFile &&
            prefixSystemReg.isFile &&
            prefixSystemReg.length() >= 100_000L &&
            notoFontPrefix.isFile &&
            sys32Kernel32.exists() &&
            wow64Kernel32.exists() &&
            localeNls.isFile &&
            updateStamp.isFile

        val catalog = RuntimeCatalog.effectiveComponents()
        if (imageFsUsrLib.isDirectory) {
            catalog.filter { it.type == RuntimeComponentType.IMAGEFS }.forEach { installed.add(it.id) }
        }
        if (wineX64Bin.isFile) {
            catalog.filter { it.type == RuntimeComponentType.WINE_PROTON && it.id.contains("x86_64") }
                .forEach { installed.add(it.id) }
        }
        if (wineArm64Ready) {
            catalog.filter { it.type == RuntimeComponentType.WINE_PROTON && it.id.contains("arm64ec") }
                .forEach { installed.add(it.id) }
        }
        if (box64Bin.isFile) {
            catalog.filter { it.type == RuntimeComponentType.BOX64 }.forEach { installed.add(it.id) }
        }
        if (fexCoreInstalled) {
            catalog.filter { it.type == RuntimeComponentType.FEXCORE }.forEach { installed.add(it.id) }
        }
        if (notoFontPrefix.isFile || notoFontSys.isFile) {
            catalog.filter { it.type == RuntimeComponentType.FONT_CJK }.forEach { installed.add(it.id) }
        }
        if (lavSplitter.isFile) {
            catalog.filter { it.type == RuntimeComponentType.LAV_FILTERS }.forEach { installed.add(it.id) }
        }
        if (Files.isRegularFile(vulkanWrapperSo.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            installed.add("vulkan-wrapper")
        }
        if (Files.isRegularFile(mesaGlSo.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            installed.add("mesa-zink-gl")
        }
        if (cncDdrawDll != null) installed.add("cnc-ddraw")
        if (dxvkSarekDll != null) installed.add("dxvk-1.11.1-sarek")
        if (dxvkModernDll != null) installed.add("dxvk-2.4.1")

        val requiredIds = catalog.filter { it.requiredForMvp }.map { it.id }
        val missingRequired = requiredIds.filter { it !in installed }
        val winePath = when {
            wineX64Bin.isFile -> wineX64Bin.absolutePath
            wineArm64Ready -> wineArm64Bin.absolutePath
            else -> null
        }

        val hasRunnableX64Stack = wineX64Bin.isFile && box64Bin.isFile
        val hasRunnableArm64EcStack = wineArm64Ready && fexCoreInstalled
        val userDx9Files = listUserDirectX9InstalledFiles()
        val userDx9DllNames = userDx9Files
            .map { it.substringAfter('/') }
            .distinct()
            .sorted()
        if (userDx9Files.isNotEmpty()) {
            installed.add(DIRECTX9_COMPONENT_ID)
        }

        val effectiveUnverified = state.unverifiedCustomIds.intersect(installed).toMutableSet()
        if (DIRECTX9_COMPONENT_ID in installed && DIRECTX9_COMPONENT_ID !in state.installedVersions) {
            effectiveUnverified.add(DIRECTX9_COMPONENT_ID)
        }

        return RuntimeInstallStatus(
            isReadyToLaunch = missingRequired.isEmpty() &&
                prefixReady &&
                (hasRunnableX64Stack || hasRunnableArm64EcStack),
            installedIds = installed,
            missingRequiredIds = missingRequired,
            imageFsVersion = state.installedVersions.entries
                .firstOrNull { it.key.contains("imagefs") }?.value,
            wineBinaryPath = winePath,
            box64BinaryPath = box64Bin.takeIf { it.isFile }?.absolutePath,
            notoFontInstalled = notoFontPrefix.isFile || notoFontSys.isFile,
            lavFiltersInstalled = lavSplitter.isFile,
            prefixInitialized = prefixReady,
            arm64EcInstalled = wineArm64Ready,
            cncDdrawInstalled = cncDdrawDll != null,
            dxvkSarekInstalled = dxvkSarekDll != null,
            dxvkModernInstalled = dxvkModernDll != null,
            unverifiedCustomIds = effectiveUnverified,
            userDirectX9Dlls = userDx9DllNames,
            userDirectX9FileCount = userDx9Files.size,
        )
    }

    suspend fun installComponentOnline(
        spec: RuntimeComponentSpec,
        onProgress: (RuntimeProgress) -> Unit,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        installMutex.withLock {
            runCatching {
                val expectedSha = spec.expectedSha256
                require(!expectedSha.isNullOrBlank()) {
                    "官方组件 ${spec.id} 缺少固定 SHA-256 校验值，已拒绝安装"
                }
                if (spec.type == RuntimeComponentType.DIRECTX9) {
                    assertDirectX9OnlinePrerequisites()
                }
                val cacheDir = File(cacheRootDir, "runtime_dl").apply { mkdirs() }
                val partFile = File.createTempFile("dl_${spec.id}_", ".part", cacheDir)
                try {
                    if (spec.archiveFormat == "split-tar-zst" && spec.urls.size > 1) {
                        downloadSplitParts(spec, partFile, onProgress)
                    } else {
                        val maxBytes = if (spec.type == RuntimeComponentType.DIRECTX9) MAX_DX9_UPLOAD_BYTES else null
                        downloadWithMirrors(spec, partFile, onProgress, maxBytes = maxBytes)
                    }
                    currentCoroutineContext().ensureActive()

                    onProgress(RuntimeProgress(spec.id, "校验 ${spec.displayNameZh} 完整性…", 75))
                    val ok = Sha256Verifier.verify(partFile, expectedSha)
                    require(ok) { "SHA-256 校验失败，已中止并清理临时文件" }
                    currentCoroutineContext().ensureActive()

                    onProgress(RuntimeProgress(spec.id, "正在校验并部署 ${spec.displayNameZh}…", 80))
                    val allSlotsVerifiedOfficial = deployArtifactForSpec(spec, partFile, onProgress)
                    recordInstalled(spec.id, spec.version, verifiedOfficial = allSlotsVerifiedOfficial)
                    onProgress(RuntimeProgress(spec.id, "${spec.displayNameZh} 已就绪", 100))
                } finally {
                    partFile.delete()
                }
            }.onFailure { err ->
                if (err is CancellationException) throw err
            }
        }
    }

    private fun assertDirectX9OnlinePrerequisites() {
        val imageFsRoot = getImageFsRoot()
        val cabextractBin = File(imageFsRoot, "usr/bin/cabextract")
        val cabextractOk = runCatching {
            ArchiveExtractor.assertNoSymlinkAncestors(imageFsRoot, cabextractBin)
            Files.isRegularFile(cabextractBin.toPath(), LinkOption.NOFOLLOW_LINKS)
        }.getOrDefault(false)
        require(cabextractOk) {
            "安装 DirectX 9.0c 需要先安装 Bionic 容器底座（提供 cabextract 解包工具），请先完成必装核心组件安装"
        }
        val status = getStatus()
        require(status.prefixInitialized) {
            "安装 DirectX 9.0c 需要先完成 Wine 容器初始化，请先完成必装核心组件安装与容器初始化"
        }
    }

    suspend fun importLocalPackage(
        uri: Uri,
        onProgress: (RuntimeProgress) -> Unit,
    ): Result<String> = withContext(Dispatchers.IO) {
        installMutex.withLock {
            runCatching {
                val resolver = requireNotNull(appContext) { "缺少应用上下文，无法读取本地文件" }.contentResolver
                val displayName = ArchiveExtractor.sanitizeDisplayName(resolveDisplayName(uri))
                val cacheDir = File(cacheRootDir, "runtime_import").apply { mkdirs() }
                // Never use untrusted ContentProvider DISPLAY_NAME in filesystem paths!
                val tmpFile = File.createTempFile("shiori_import_", ".bin", cacheDir)
                try {
                    val (maxCopyBytes, limitLabel) = maxLocalImportCopyBytes(displayName)
                    onProgress(RuntimeProgress("local", "读取离线包 $displayName…", 10))
                    resolver.openInputStream(uri)?.use { input ->
                        copyStreamWithLimit(input, tmpFile, maxCopyBytes, limitLabel)
                    } ?: error("无法打开所选文件")

                    importLocalPackageFileBlocking(tmpFile, displayName, onProgress)
                } finally {
                    tmpFile.delete()
                }
            }
        }
    }

    internal fun importLocalPackageFileBlocking(
        tmpFile: File,
        displayName: String,
        onProgress: (RuntimeProgress) -> Unit = {},
    ): String {
        val safeDisplayName = ArchiveExtractor.sanitizeDisplayName(displayName)
        val catalogById = RuntimeCatalog.effectiveComponents().associateBy { it.id }
        val lower = safeDisplayName.lowercase(Locale.ROOT)
        return when {
            lower.endsWith(".shioripack") || isShioriPackZip(tmpFile) -> {
                importShioriPackBundle(tmpFile, onProgress)
                "AVG 黄金离线底座包 ($safeDisplayName)"
            }

            lower.endsWith(".ttc") || lower.endsWith(".ttf") || lower.endsWith(".otf") -> {
                val spec = catalogById["noto-sans-cjk"]
                val matchedOfficial = spec?.expectedSha256?.let { Sha256Verifier.verify(tmpFile, it) } == true
                deployCjkFontFile(tmpFile)
                recordInstalled(
                    id = "noto-sans-cjk",
                    version = if (matchedOfficial) spec!!.version else "local-custom",
                    verifiedOfficial = matchedOfficial,
                )
                onProgress(RuntimeProgress("noto-sans-cjk", "开源字体导入完成", 100))
                if (matchedOfficial) "Noto Sans CJK ($safeDisplayName · 官方校验通过)"
                else "自定义开源字体 ($safeDisplayName · 本地未匹配官方摘要)"
            }

            lower.contains("lavfilter") && lower.endsWith(".zip") -> {
                val spec = catalogById["lavfilters-0.79.2-x86"]
                val matchedOfficial = spec?.expectedSha256?.let { Sha256Verifier.verify(tmpFile, it) } == true
                deployLavFiltersZip(tmpFile)
                recordInstalled(
                    id = "lavfilters-0.79.2-x86",
                    version = if (matchedOfficial) spec!!.version else "local-custom",
                    verifiedOfficial = matchedOfficial,
                )
                onProgress(RuntimeProgress("lavfilters", "LAV 视频解码器导入完成", 100))
                if (matchedOfficial) "LAV Filters ($safeDisplayName · 官方校验通过)"
                else "LAV Filters ($safeDisplayName · 本地自定义包)"
            }

            lower.contains("imagefs") -> {
                val spec = catalogById["bionic-imagefs"]
                val matchedOfficial = spec?.expectedSha256?.let { Sha256Verifier.verify(tmpFile, it) } == true
                deployImageFsArchive(tmpFile)
                recordInstalled(
                    id = "bionic-imagefs",
                    version = if (matchedOfficial) spec!!.version else "local-custom",
                    verifiedOfficial = matchedOfficial,
                )
                onProgress(RuntimeProgress("imagefs", "Bionic 基础环境导入完成", 100))
                if (matchedOfficial) "Bionic 基础环境 ($safeDisplayName · 官方校验通过)"
                else "Bionic 基础环境 ($safeDisplayName · 本地自定义包)"
            }

            lower.contains("wrapper") -> {
                val spec = catalogById["vulkan-wrapper"]
                val matchedOfficial = spec?.expectedSha256?.let { Sha256Verifier.verify(tmpFile, it) } == true
                deployGraphicsWrapperOverlay("vulkan-wrapper", tmpFile)
                recordInstalled(
                    id = "vulkan-wrapper",
                    version = if (matchedOfficial) spec!!.version else "local-custom",
                    verifiedOfficial = matchedOfficial,
                )
                onProgress(RuntimeProgress("vulkan-wrapper", "Adreno Vulkan 桥接层导入完成", 100))
                if (matchedOfficial) "Vulkan Wrapper ($safeDisplayName · 官方校验通过)"
                else "Vulkan Wrapper ($safeDisplayName · 本地自定义包)"
            }

            lower.contains("extra_libs") || lower.contains("mesa-zink") -> {
                val spec = catalogById["mesa-zink-gl"]
                val matchedOfficial = spec?.expectedSha256?.let { Sha256Verifier.verify(tmpFile, it) } == true
                deployGraphicsWrapperOverlay("mesa-zink-gl", tmpFile)
                recordInstalled(
                    id = "mesa-zink-gl",
                    version = if (matchedOfficial) spec!!.version else "local-custom",
                    verifiedOfficial = matchedOfficial,
                )
                onProgress(RuntimeProgress("mesa-zink-gl", "Mesa Zink OpenGL 运行库导入完成", 100))
                if (matchedOfficial) "Mesa Zink OpenGL ($safeDisplayName · 官方校验通过)"
                else "Mesa Zink OpenGL ($safeDisplayName · 本地自定义包)"
            }

            lower.contains("fexcore") -> {
                val spec = catalogById.getValue("fexcore-2605")
                val matchedOfficial = spec.expectedSha256?.let { Sha256Verifier.verify(tmpFile, it) } == true
                deployArtifactForSpec(spec, tmpFile, onProgress)
                recordInstalled(
                    id = spec.id,
                    version = if (matchedOfficial) spec.version else "local-custom",
                    verifiedOfficial = matchedOfficial,
                )
                onProgress(RuntimeProgress(spec.id, "FEXCore 转译库导入完成", 100))
                if (matchedOfficial) "FEXCore ($safeDisplayName · 官方校验通过)"
                else "FEXCore ($safeDisplayName · 本地自定义包)"
            }

            lower.contains("box64") -> {
                val spec = catalogById["box64-0.4.4"]
                val matchedOfficial = spec?.expectedSha256?.let { Sha256Verifier.verify(tmpFile, it) } == true
                deployBox64Archive(tmpFile)
                recordInstalled(
                    id = "box64-0.4.4",
                    version = if (matchedOfficial) spec!!.version else "local-custom",
                    verifiedOfficial = matchedOfficial,
                )
                onProgress(RuntimeProgress("box64", "Box64 转译器导入完成", 100))
                if (matchedOfficial) "Box64 ($safeDisplayName · 官方校验通过)"
                else "Box64 ($safeDisplayName · 本地自定义包)"
            }

            lower.contains("proton") || lower.contains("wine") || lower.endsWith(".wcp") -> {
                val isArm64Ec = lower.contains("arm64ec")
                val id = if (isArm64Ec) "proton-wine-11.0-7-arm64ec" else "proton-10.0-4-x86_64"
                val spec = catalogById[id]
                val matchedOfficial = spec?.expectedSha256?.let { Sha256Verifier.verify(tmpFile, it) } == true
                deployWineArchive(tmpFile, isArm64Ec)
                recordInstalled(
                    id = id,
                    version = if (matchedOfficial) spec!!.version else "local-custom",
                    verifiedOfficial = matchedOfficial,
                )
                onProgress(RuntimeProgress(id, "Wine/Proton 引擎导入完成", 100))
                if (matchedOfficial) "Wine/Proton ($safeDisplayName · 官方校验通过)"
                else "Wine/Proton ($safeDisplayName · 本地自定义包)"
            }

            lower.contains("cnc-ddraw") || lower.contains("dxvk") -> {
                val id = when {
                    lower.contains("cnc-ddraw") -> "cnc-ddraw"
                    lower.contains("sarek") -> "dxvk-1.11.1-sarek"
                    else -> "dxvk-2.4.1"
                }
                val spec = catalogById[id]
                val matchedOfficial = spec?.expectedSha256?.let { Sha256Verifier.verify(tmpFile, it) } == true
                if (id == "cnc-ddraw") {
                    deployCncDdrawArchive(tmpFile, lower.endsWith(".zip"))
                } else {
                    deployDxvkArchive(tmpFile, id, lower.endsWith(".zip"))
                }
                recordInstalled(
                    id = id,
                    version = if (matchedOfficial) spec!!.version else "local-custom",
                    verifiedOfficial = matchedOfficial,
                )
                onProgress(RuntimeProgress(id, "图形组件导入完成", 100))
                if (matchedOfficial) "图形组件 ($safeDisplayName · 官方校验通过)"
                else "图形组件 ($safeDisplayName · 本地自定义包)"
            }

            DirectX9DllValidator.isWhitelistedDllName(safeDisplayName) ||
                lower.endsWith(".cab") ||
                lower.endsWith(".exe") ||
                (lower.endsWith(".zip") && isDirectX9DllZip(tmpFile)) -> {
                val spec = catalogById[DIRECTX9_COMPONENT_ID]
                val matchedOfficial = spec?.expectedSha256?.let { Sha256Verifier.verify(tmpFile, it) } == true
                ensurePrefixDirsForDx9Import(onProgress)
                val (summary, installedSlotKeys) = importUserDirectX9FileDetailed(tmpFile, safeDisplayName, onProgress)
                val allSlotsVerifiedOfficial = matchedOfficial &&
                    discoverUserDirectX9Entries().all { "${it.archLabel}/${it.normalizedFileName}" in installedSlotKeys }
                recordInstalled(
                    id = DIRECTX9_COMPONENT_ID,
                    version = if (allSlotsVerifiedOfficial) spec!!.version else "local-custom",
                    verifiedOfficial = allSlotsVerifiedOfficial,
                )
                if (allSlotsVerifiedOfficial) {
                    "Microsoft DirectX 9.0c (${summary.importedDllNames.size} 种组件 / ${summary.installedFileCount} 个文件 · 官方校验通过)"
                } else {
                    "DirectX 9.0c 兼容组件 (${summary.importedDllNames.size} 种组件 / ${summary.installedFileCount} 个文件 · 本地自定义)"
                }
            }

            else -> error("无法识别的组件包格式：$safeDisplayName")
        }
    }

    internal fun maxLocalImportCopyBytes(displayName: String): Pair<Long, String> {
        val safe = ArchiveExtractor.sanitizeDisplayName(displayName)
        val lower = safe.lowercase(Locale.ROOT)
        return when {
            lower.endsWith(".dll") ->
                DirectX9DllValidator.MAX_SINGLE_DLL_BYTES to "32 MiB"
            lower.endsWith(".cab") || lower.endsWith(".exe") ->
                MAX_DX9_UPLOAD_BYTES to "256 MiB"
            else ->
                MAX_LOCAL_RUNTIME_PACKAGE_BYTES to "1024 MiB"
        }
    }

    internal fun copyStreamWithLimit(
        input: InputStream,
        target: File,
        maxBytes: Long,
        limitLabel: String,
    ): Long {
        FileOutputStream(target).use { output ->
            val buf = ByteArray(64 * 1024)
            var copied = 0L
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                copied += n
                if (copied > maxBytes) {
                    throw IllegalArgumentException("所选文件超过 $limitLabel 上限，已中止导入")
                }
                output.write(buf, 0, n)
            }
            return copied
        }
    }

    private fun isDirectX9DllZip(file: File): Boolean = runCatching {
        ZipFile(file).use { zipFile ->
            var count = 0
            val entries = zipFile.entries()
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                count++
                if (count > MAX_DX9_ZIP_ENTRIES) return@runCatching false
                if (entry.isDirectory) continue
                val baseName = entry.name.replace('\\', '/').substringAfterLast('/')
                if (DirectX9DllValidator.isWhitelistedDllName(baseName)) {
                    return@runCatching true
                }
            }
            false
        }
    }.getOrDefault(false)

    suspend fun importUserDirectX9LocalFile(
        uri: Uri,
        onProgress: (RuntimeProgress) -> Unit = {},
    ): Result<DirectX9ImportSummary> = withContext(Dispatchers.IO) {
        installMutex.withLock {
            runCatching {
                val resolver = requireNotNull(appContext) { "缺少应用上下文，无法读取本地文件" }.contentResolver
                val displayName = ArchiveExtractor.sanitizeDisplayName(resolveDisplayName(uri))
                val cacheDir = File(cacheRootDir, "dx9_import").apply { mkdirs() }
                // Never use untrusted ContentProvider DISPLAY_NAME in filesystem paths.
                val tmpFile = File.createTempFile("dx9_import_", ".bin", cacheDir)
                try {
                    onProgress(RuntimeProgress("dx9", "读取所选文件 $displayName…", 10))
                    resolver.openInputStream(uri)?.use { input ->
                        copyStreamWithLimit(input, tmpFile, MAX_DX9_UPLOAD_BYTES, "256 MiB")
                    } ?: error("无法打开所选文件")

                    ensurePrefixDirsForDx9Import(onProgress)
                    val (summary, installedSlotKeys) = importUserDirectX9FileDetailed(tmpFile, displayName, onProgress)
                    val spec = RuntimeCatalog.effectiveComponents().firstOrNull { it.id == DIRECTX9_COMPONENT_ID }
                    val matchedOfficial = spec?.expectedSha256?.let { Sha256Verifier.verify(tmpFile, it) } == true
                    val allSlotsVerifiedOfficial = matchedOfficial &&
                        discoverUserDirectX9Entries().all { "${it.archLabel}/${it.normalizedFileName}" in installedSlotKeys }
                    recordInstalled(
                        id = DIRECTX9_COMPONENT_ID,
                        version = if (allSlotsVerifiedOfficial) spec!!.version else "local-custom",
                        verifiedOfficial = allSlotsVerifiedOfficial,
                    )
                    summary
                } finally {
                    tmpFile.delete()
                }
            }
        }
    }

    internal fun importUserDirectX9FileBlocking(
        sourceFile: File,
        displayName: String,
        onProgress: (RuntimeProgress) -> Unit = {},
    ): DirectX9ImportSummary = importUserDirectX9FileDetailed(sourceFile, displayName, onProgress).first

    private fun importUserDirectX9FileDetailed(
        sourceFile: File,
        displayName: String,
        onProgress: (RuntimeProgress) -> Unit = {},
    ): Pair<DirectX9ImportSummary, Set<String>> {
        require(Files.isRegularFile(sourceFile.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            "所选文件不存在或不是普通文件"
        }
        require(sourceFile.length() <= MAX_DX9_UPLOAD_BYTES) {
            "所选文件超过 256 MiB 上限，已中止导入"
        }

        val prefixRoot = getPrefixDir().apply { mkdirs() }
        val winePrefix = File(prefixRoot, ".wine")
        val syswow64Dir = File(winePrefix, "drive_c/windows/syswow64")
        val system32Dir = File(winePrefix, "drive_c/windows/system32")
        ArchiveExtractor.assertNoSymlinkAncestors(prefixRoot, syswow64Dir)
        ArchiveExtractor.assertNoSymlinkAncestors(prefixRoot, system32Dir)
        ArchiveExtractor.createDirectoriesNoFollow(prefixRoot, syswow64Dir)
        ArchiveExtractor.createDirectoriesNoFollow(prefixRoot, system32Dir)

        val safeDisplayName = ArchiveExtractor.sanitizeDisplayName(displayName)
        val lower = safeDisplayName.lowercase(Locale.ROOT)
        val stagingDir = createStagingDir("dx9_stage")
        val validatedByKey = linkedMapOf<Pair<DirectX9TargetArch, String>, Pair<ValidatedDirectX9Dll, File>>()
        var skippedCount = 0

        fun recordValidated(validated: ValidatedDirectX9Dll, stagedFile: File) {
            val key = validated.targetArch to validated.normalizedFileName
            val previous = validatedByKey.put(key, validated to stagedFile)
            if (previous != null) {
                skippedCount++
                val stagingPrefix = stagingDir.canonicalPath.trimEnd(File.separatorChar) + File.separator
                if (previous.second != stagedFile &&
                    runCatching { previous.second.canonicalPath.startsWith(stagingPrefix) }.getOrDefault(false)
                ) {
                    previous.second.delete()
                }
            }
        }

        fun harvestValidatedDllsFromDir(scanRoot: File, skipCabFiles: Boolean = false) {
            if (!Files.isDirectory(scanRoot.toPath(), LinkOption.NOFOLLOW_LINKS)) return
            val normRoot = scanRoot.toPath().toAbsolutePath().normalize()
            val canonRootPrefix = scanRoot.canonicalPath.trimEnd(File.separatorChar) + File.separator
            Files.walkFileTree(
                normRoot,
                object : SimpleFileVisitor<Path>() {
                    override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                        if (attrs.isSymbolicLink) return FileVisitResult.SKIP_SUBTREE
                        val normDir = dir.toAbsolutePath().normalize()
                        if (normDir != normRoot && !normDir.startsWith(normRoot)) {
                            return FileVisitResult.SKIP_SUBTREE
                        }
                        return FileVisitResult.CONTINUE
                    }

                    override fun visitFile(filePath: Path, attrs: BasicFileAttributes): FileVisitResult {
                        if (attrs.isSymbolicLink || !attrs.isRegularFile) return FileVisitResult.CONTINUE
                        val normFile = filePath.toAbsolutePath().normalize()
                        if (!normFile.startsWith(normRoot)) return FileVisitResult.CONTINUE
                        val file = normFile.toFile()
                        val canonPath = runCatching { file.canonicalPath }.getOrNull() ?: return FileVisitResult.CONTINUE
                        if (!canonPath.startsWith(canonRootPrefix)) return FileVisitResult.CONTINUE

                        val name = file.name
                        if (skipCabFiles && name.endsWith(".cab", ignoreCase = true)) {
                            return FileVisitResult.CONTINUE
                        }
                        if (!DirectX9DllValidator.isWhitelistedDllName(name)) {
                            skippedCount++
                            return FileVisitResult.CONTINUE
                        }
                        val validated = DirectX9DllValidator.validateNativeDll(file, name)
                        if (validated != null) {
                            recordValidated(validated, file)
                        } else {
                            skippedCount++
                        }
                        return FileVisitResult.CONTINUE
                    }
                },
            )
        }

        fun findMatchingInnerCabs(outerDir: File): List<File> {
            if (!Files.isDirectory(outerDir.toPath(), LinkOption.NOFOLLOW_LINKS)) return emptyList()
            val normRoot = outerDir.toPath().toAbsolutePath().normalize()
            val canonRootPrefix = outerDir.canonicalPath.trimEnd(File.separatorChar) + File.separator
            val cabs = mutableListOf<File>()
            Files.walkFileTree(
                normRoot,
                object : SimpleFileVisitor<Path>() {
                    override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                        if (attrs.isSymbolicLink) return FileVisitResult.SKIP_SUBTREE
                        return FileVisitResult.CONTINUE
                    }

                    override fun visitFile(filePath: Path, attrs: BasicFileAttributes): FileVisitResult {
                        if (attrs.isSymbolicLink || !attrs.isRegularFile) return FileVisitResult.CONTINUE
                        val file = filePath.toAbsolutePath().normalize().toFile()
                        val canonPath = runCatching { file.canonicalPath }.getOrNull() ?: return FileVisitResult.CONTINUE
                        if (!canonPath.startsWith(canonRootPrefix)) return FileVisitResult.CONTINUE
                        val lowerName = file.name.lowercase(Locale.ROOT)
                        if (lowerName.endsWith(".cab") &&
                            (lowerName.contains("d3dx9") ||
                                lowerName.contains("d3dcompiler") ||
                                lowerName.contains("d3dx10"))
                        ) {
                            cabs += file
                        }
                        return FileVisitResult.CONTINUE
                    }
                },
            )
            return cabs.sortedBy { it.name.lowercase(Locale.ROOT) }
        }

        try {
            when {
                lower.endsWith(".dll") -> {
                    onProgress(RuntimeProgress("dx9", "校验 $safeDisplayName PE 结构…", 35))
                    val validated = DirectX9DllValidator.validateNativeDll(sourceFile, safeDisplayName)
                    if (validated == null) {
                        val reason = when {
                            !DirectX9DllValidator.isWhitelistedDllName(safeDisplayName) ->
                                "仅允许导入 DirectX 9.0c 扩展库（d3dx9_*.dll / d3dcompiler_*.dll），已拒绝：$safeDisplayName"
                            sourceFile.length() > DirectX9DllValidator.MAX_SINGLE_DLL_BYTES ->
                                "DLL 文件超过 32 MiB 大小限制：$safeDisplayName"
                            DirectX9DllValidator.isWineBuiltinPe(sourceFile) ->
                                "拒绝导入 Wine 内置占位库，请使用微软官方原生 DLL：$safeDisplayName"
                            else ->
                                "DLL 文件校验失败（非合法 32/64 位原生 PE 文件）：$safeDisplayName"
                        }
                        throw IllegalArgumentException(reason)
                    }
                    val stagedCopy = File(stagingDir, "single_${validated.normalizedFileName}")
                    ArchiveExtractor.safeCopyFileNoFollow(sourceFile, stagingDir, stagedCopy)
                    recordValidated(validated, stagedCopy)
                }

                lower.endsWith(".zip") -> {
                    onProgress(RuntimeProgress("dx9", "安全扫描压缩包内的 DirectX 9.0c DLL…", 25))
                    var entryCount = 0
                    var totalExtractedBytes = 0L
                    ZipFile(sourceFile).use { zipFile ->
                        val buf = ByteArray(64 * 1024)
                        val entries = zipFile.entries()
                        while (entries.hasMoreElements()) {
                            val entry = entries.nextElement()
                            entryCount++
                            if (entryCount > MAX_DX9_ZIP_ENTRIES) {
                                throw SecurityException("ZIP 压缩包条目数量超过安全上限（$MAX_DX9_ZIP_ENTRIES）")
                            }
                            val baseName = validateDx9ZipEntryName(entry.name)
                            if (entry.isDirectory) continue
                            if (baseName.isBlank() || !DirectX9DllValidator.isWhitelistedDllName(baseName)) {
                                skippedCount++
                                continue
                            }
                            if (entry.size > DirectX9DllValidator.MAX_SINGLE_DLL_BYTES) {
                                throw SecurityException("ZIP 条目超过 32 MiB 单文件限制：$baseName")
                            }
                            val tmpDll = File(stagingDir, "zip_${entryCount}.dll")
                            var entryBytes = 0L
                            try {
                                zipFile.getInputStream(entry).use { zin ->
                                    FileOutputStream(tmpDll).use { out ->
                                        while (true) {
                                            val n = zin.read(buf)
                                            if (n <= 0) break
                                            entryBytes += n
                                            totalExtractedBytes += n
                                            if (entryBytes > DirectX9DllValidator.MAX_SINGLE_DLL_BYTES) {
                                                throw SecurityException("ZIP 条目超过 32 MiB 单文件限制：$baseName")
                                            }
                                            if (totalExtractedBytes > MAX_DX9_TOTAL_EXTRACTED_BYTES) {
                                                throw SecurityException("ZIP 解压总大小超过 384 MiB 安全上限")
                                            }
                                            out.write(buf, 0, n)
                                        }
                                    }
                                }
                            } catch (t: Throwable) {
                                tmpDll.delete()
                                throw t
                            }
                            val validated = DirectX9DllValidator.validateNativeDll(tmpDll, baseName)
                            if (validated != null) {
                                recordValidated(validated, tmpDll)
                            } else {
                                tmpDll.delete()
                                skippedCount++
                            }
                        }
                    }
                    require(validatedByKey.isNotEmpty()) { DX9_MISSING_VALID_DLL_MESSAGE }
                }

                lower.endsWith(".cab") -> {
                    onProgress(RuntimeProgress("dx9", "正在校验并被动解包 CAB 中的 DirectX 9.0c 运行库…", 30))
                    val cabOutDir = File(stagingDir, "cab_out").apply { mkdirs() }
                    val cabextractBin = File(getImageFsRoot(), "usr/bin/cabextract")
                    require(cabextractBin.isFile) { "缺少 cabextract 工具，请先完成基础运行底座安装" }
                    val listed = listCabEntriesChecked(cabextractBin, sourceFile, safeDisplayName)
                    val matchingDlls = listed.filter { entry ->
                        val base = entry.path.replace('\\', '/').substringAfterLast('/').lowercase(Locale.ROOT)
                        base.contains("d3d") && base.endsWith(".dll")
                    }
                    require(matchingDlls.any { DirectX9DllValidator.isWhitelistedDllName(it.path.replace('\\', '/').substringAfterLast('/')) }) {
                        DX9_MISSING_VALID_DLL_MESSAGE
                    }
                    val plannedBytes = matchingDlls.sumOf { it.sizeBytes }
                    if (plannedBytes > MAX_DX9_TOTAL_EXTRACTED_BYTES) {
                        throw SecurityException("CAB 解压体积超过 384 MiB 安全上限")
                    }
                    runCabextractChecked(
                        cabextractBin = cabextractBin,
                        archiveFile = sourceFile,
                        outDir = cabOutDir,
                        filterPattern = "*d3d*.dll",
                        timeoutMs = CABEXTRACT_SINGLE_TIMEOUT_MS,
                        label = safeDisplayName,
                    )
                    enforceStagingDiskBudget(cabOutDir, MAX_DX9_TOTAL_EXTRACTED_BYTES)
                    harvestValidatedDllsFromDir(cabOutDir)
                    require(validatedByKey.isNotEmpty()) { DX9_MISSING_VALID_DLL_MESSAGE }
                }

                lower.endsWith(".exe") -> {
                    onProgress(RuntimeProgress("dx9", "正在被动解包微软 DirectX 9.0c 安装包…", 20))
                    val outerDir = File(stagingDir, "exe_outer").apply { mkdirs() }
                    val cabBaseDir = File(stagingDir, "exe_cabs").apply { mkdirs() }
                    val cabextractBin = File(getImageFsRoot(), "usr/bin/cabextract")
                    require(cabextractBin.isFile) { "缺少 cabextract 工具，请先完成基础运行底座安装" }

                    // Strictly passive non-executing CAB extraction: never execute untrusted .exe under Wine.
                    val outerListed = listCabEntriesChecked(cabextractBin, sourceFile, safeDisplayName)
                    val matchedByFilter = outerListed.filter { entry ->
                        entry.path.replace('\\', '/').substringAfterLast('/').lowercase(Locale.ROOT).contains("d3d")
                    }
                    val matchingOuter = matchedByFilter.filter { entry ->
                        val base = entry.path.replace('\\', '/').substringAfterLast('/').lowercase(Locale.ROOT)
                        (base.endsWith(".cab") &&
                            (base.contains("d3dx9") || base.contains("d3dcompiler") || base.contains("d3dx10"))) ||
                            DirectX9DllValidator.isWhitelistedDllName(base)
                    }
                    require(matchingOuter.isNotEmpty()) { DX9_MISSING_VALID_DLL_MESSAGE }
                    val cumulativeBudgetBytes = matchedByFilter.sumOf { it.sizeBytes }
                    if (cumulativeBudgetBytes > MAX_DX9_TOTAL_EXTRACTED_BYTES) {
                        throw SecurityException("安装包内 DirectX 9.0c 组件体积超过 384 MiB 安全上限")
                    }

                    runCabextractChecked(
                        cabextractBin = cabextractBin,
                        archiveFile = sourceFile,
                        outDir = outerDir,
                        filterPattern = "*d3d*",
                        timeoutMs = CABEXTRACT_OUTER_EXE_TIMEOUT_MS,
                        label = safeDisplayName,
                    )
                    enforceStagingDiskBudget(outerDir, MAX_DX9_TOTAL_EXTRACTED_BYTES)
                    harvestValidatedDllsFromDir(outerDir, skipCabFiles = true)
                    val innerCabs = findMatchingInnerCabs(outerDir)
                    if (innerCabs.isNotEmpty()) {
                        extractInnerCabsWithCabextract(
                            cabextractBin = cabextractBin,
                            innerCabs = innerCabs,
                            cabBaseDir = cabBaseDir,
                            initialUsedBytes = cumulativeBudgetBytes,
                            onSubDirExtracted = { subDir -> harvestValidatedDllsFromDir(subDir) },
                            onProgress = onProgress,
                        )
                    }
                    enforceStagingDiskBudget(stagingDir, MAX_DX9_TOTAL_EXTRACTED_BYTES)
                    require(validatedByKey.isNotEmpty()) { DX9_MISSING_VALID_DLL_MESSAGE }
                }

                else -> throw IllegalArgumentException("不支持的 DirectX 9.0c 文件格式：$safeDisplayName（支持 .exe / .cab / .zip / .dll）")
            }

            onProgress(RuntimeProgress("dx9", "正在将原生 DirectX 9.0c DLL 原子写入系统目录…", 85))
            val existingState = readUserDirectX9State()
            val installedSyswow64 = linkedSetOf<String>()
            val installedSystem32 = linkedSetOf<String>()

            // Phase 1: register and copy all validated DLLs to sibling temporary files before touching live DLLs.
            val batchToken = UUID.randomUUID().toString().take(8)
            val createdTemps = mutableListOf<File>()
            val stagedMoves = mutableListOf<Triple<DirectX9TargetArch, String, Pair<File, File>>>()
            try {
                validatedByKey.entries.forEachIndexed { idx, (key, value) ->
                    val (targetArch, normalizedFileName) = key
                    val (_, stagedFile) = value
                    val destDir = if (targetArch == DirectX9TargetArch.X86_32) syswow64Dir else system32Dir
                    val destFile = File(destDir, normalizedFileName)
                    val tmpDestFile = File(destDir, ".shiori_dx9_${batchToken}_$idx.tmp")
                    ArchiveExtractor.assertNoSymlinkAncestors(prefixRoot, destFile)
                    ArchiveExtractor.assertNoSymlinkAncestors(prefixRoot, tmpDestFile)
                    createdTemps += tmpDestFile
                    ArchiveExtractor.safeCopyFileNoFollow(stagedFile, prefixRoot, tmpDestFile)
                    stagedMoves += Triple(targetArch, normalizedFileName, tmpDestFile to destFile)
                }

                // Phase 2: atomically replace target file or symlink in place without pre-deleting existing slot.
                for ((targetArch, normalizedFileName, pair) in stagedMoves) {
                    val (tmpDestFile, destFile) = pair
                    ArchiveExtractor.assertNoSymlinkAncestors(prefixRoot, destFile)
                    try {
                        Files.move(
                            tmpDestFile.toPath(),
                            destFile.toPath(),
                            StandardCopyOption.REPLACE_EXISTING,
                            StandardCopyOption.ATOMIC_MOVE,
                        )
                    } catch (_: AtomicMoveNotSupportedException) {
                        Files.move(
                            tmpDestFile.toPath(),
                            destFile.toPath(),
                            StandardCopyOption.REPLACE_EXISTING,
                        )
                    } catch (_: UnsupportedOperationException) {
                        Files.move(
                            tmpDestFile.toPath(),
                            destFile.toPath(),
                            StandardCopyOption.REPLACE_EXISTING,
                        )
                    }
                    if (targetArch == DirectX9TargetArch.X86_32) {
                        installedSyswow64 += normalizedFileName
                    } else {
                        installedSystem32 += normalizedFileName
                    }
                }
            } catch (t: Throwable) {
                // If any files already committed before a mid-batch failure, record them truthfully.
                if (installedSyswow64.isNotEmpty() || installedSystem32.isNotEmpty()) {
                    runCatching {
                        val partialState = UserDirectX9State(
                            syswow64Dlls = existingState.syswow64Dlls + installedSyswow64,
                            system32Dlls = existingState.system32Dlls + installedSystem32,
                            updatedAtEpochMs = System.currentTimeMillis(),
                        )
                        ArchiveExtractor.safeWriteTextNoFollow(
                            rootDir = prefixRoot,
                            target = userDirectX9StateFile(),
                            content = json.encodeToString(partialState),
                        )
                        ShioriLaunchOrchestrator.recordPrefixMutation()
                    }
                }
                throw t
            } finally {
                for (tmpFile in createdTemps) {
                    val tmpPath = tmpFile.toPath()
                    if (Files.isRegularFile(tmpPath, LinkOption.NOFOLLOW_LINKS)) {
                        runCatching { Files.deleteIfExists(tmpPath) }
                    }
                }
            }

            val updatedState = UserDirectX9State(
                syswow64Dlls = existingState.syswow64Dlls + installedSyswow64,
                system32Dlls = existingState.system32Dlls + installedSystem32,
                updatedAtEpochMs = System.currentTimeMillis(),
            )
            ArchiveExtractor.safeWriteTextNoFollow(
                rootDir = prefixRoot,
                target = userDirectX9StateFile(),
                content = json.encodeToString(updatedState),
            )
            ShioriLaunchOrchestrator.recordPrefixMutation()
            LauncherLogger.info(
                getLogsDir(),
                "DirectX9",
                "Imported ${validatedByKey.size} native DirectX 9.0c DLL file(s) from $safeDisplayName " +
                    "(syswow64=${installedSyswow64.size}, system32=${installedSystem32.size}, skipped=$skippedCount)",
            )
            onProgress(RuntimeProgress("dx9", "DirectX 9.0c 兼容库导入完成", 100))
            val summary = DirectX9ImportSummary(
                importedDllNames = validatedByKey.values.map { it.first.normalizedFileName }.distinct().sorted(),
                installedFileCount = validatedByKey.size,
                skippedCount = skippedCount,
            )
            val installedSlotKeys = buildSet {
                installedSyswow64.forEach { add("syswow64/$it") }
                installedSystem32.forEach { add("system32/$it") }
            }
            return summary to installedSlotKeys
        } finally {
            ArchiveExtractor.deleteRecursivelyNoFollow(stagingDir)
        }
    }

    suspend fun clearUserDirectX9Dlls(
        onProgress: (RuntimeProgress) -> Unit = {},
    ): Result<Int> = withContext(Dispatchers.IO) {
        installMutex.withLock {
            runCatching {
                clearUserDirectX9DllsBlocking(onProgress)
            }
        }
    }

    internal fun clearUserDirectX9DllsBlocking(
        onProgress: (RuntimeProgress) -> Unit = {},
    ): Int {
        onProgress(RuntimeProgress("dx9", "正在清理已导入的 DirectX 9.0c 运行库…", 20))
        val prefixRoot = getPrefixDir()
        val winePrefix = File(prefixRoot, ".wine")
        val state = readUserDirectX9State()
        val discovered = discoverUserDirectX9Entries()

        var removedCount = 0
        val clearedSyswow64 = linkedSetOf<String>()
        val clearedSystem32 = linkedSetOf<String>()
        for (entry in discovered) {
            ArchiveExtractor.assertNoSymlinkAncestors(prefixRoot, entry.file)
            if (Files.isRegularFile(entry.file.toPath(), LinkOption.NOFOLLOW_LINKS) &&
                Files.deleteIfExists(entry.file.toPath())
            ) {
                removedCount++
                if (entry.archLabel == "syswow64") {
                    clearedSyswow64 += entry.normalizedFileName
                } else {
                    clearedSystem32 += entry.normalizedFileName
                }
            }
        }

        val syswow64ToRestore = (clearedSyswow64 + state.syswow64Dlls)
            .map { it.lowercase(Locale.ROOT) }
            .filter { DirectX9DllValidator.isWhitelistedDllName(it) }
            .distinct()
            .sorted()
        val system32ToRestore = (clearedSystem32 + state.system32Dlls)
            .map { it.lowercase(Locale.ROOT) }
            .filter { DirectX9DllValidator.isWhitelistedDllName(it) }
            .distinct()
            .sorted()
        val dllNamesToRestore = (syswow64ToRestore + system32ToRestore).distinct().sorted()

        onProgress(RuntimeProgress("dx9", "正在恢复 Wine 内置 DirectX 9 链接…", 65))
        if (dllNamesToRestore.isNotEmpty()) {
            val activeArm64Ec = detectActivePrefixWineArch()
            if (activeArm64Ec != null) {
                val wineRoot = getWineRoot(activeArm64Ec)
                val nativeArchDir = if (activeArm64Ec) "aarch64-windows" else "x86_64-windows"
                val src64 = File(wineRoot, "lib/wine/$nativeArchDir")
                val src32 = File(wineRoot, "lib/wine/i386-windows")
                val system32Dir = File(winePrefix, "drive_c/windows/system32")
                val syswow64Dir = File(winePrefix, "drive_c/windows/syswow64")

                fun restoreSingleArchSlot(builtin: File, destination: File) {
                    ArchiveExtractor.assertNoSymlinkAncestors(prefixRoot, destination)
                    val path = destination.toPath()
                    // Never overwrite an untouched regular file in an arch slot that was not cleared.
                    if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) return
                    if (Files.isRegularFile(builtin.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                        if (Files.isSymbolicLink(path) && Files.readSymbolicLink(path) == builtin.toPath()) return
                        ensureSymlink(destination, builtin.absolutePath)
                    } else if (Files.isSymbolicLink(path)) {
                        Files.deleteIfExists(path)
                    }
                }

                for (dll in system32ToRestore) restoreSingleArchSlot(File(src64, dll), File(system32Dir, dll))
                for (dll in syswow64ToRestore) restoreSingleArchSlot(File(src32, dll), File(syswow64Dir, dll))
            } else {
                // Active prefix architecture is indeterminate; invalidate link stamp so next launch relinks accurately.
                val linkStamp = File(winePrefix, ".shiori_dll_links")
                if (runCatching { ArchiveExtractor.assertNoSymlinkAncestors(prefixRoot, linkStamp) }.isSuccess) {
                    Files.deleteIfExists(linkStamp.toPath())
                }
            }
        }

        val stateFile = userDirectX9StateFile()
        if (Files.exists(stateFile.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            ArchiveExtractor.assertNoSymlinkAncestors(prefixRoot, stateFile)
            Files.deleteIfExists(stateFile.toPath())
        }

        val managedOverrides = ShioriLaunchOrchestrator.readManagedDirectX9Overrides(prefixRoot, winePrefix)
        val userReg = File(winePrefix, "user.reg")
        if (managedOverrides.isNotEmpty() && Files.isRegularFile(userReg.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            ArchiveExtractor.assertNoSymlinkAncestors(prefixRoot, userReg)
            val deletePatches = managedOverrides.sorted().map { base ->
                WineRegistryEntry("Software\\Wine\\DllOverrides", base, "", RegValueType.DELETE)
            }
            WineRegistryPatcher.patchFile(userReg, deletePatches)
        }
        ShioriLaunchOrchestrator.writeManagedDirectX9Overrides(prefixRoot, winePrefix, emptySet())
        clearInstalledRecord(DIRECTX9_COMPONENT_ID)

        ShioriLaunchOrchestrator.recordPrefixMutation()
        LauncherLogger.info(
            getLogsDir(),
            "DirectX9",
            "Cleared $removedCount user DirectX 9.0c DLL file(s) and restored ${dllNamesToRestore.size} Wine builtin name(s)",
        )
        onProgress(RuntimeProgress("dx9", "已清理用户 DirectX 9.0c 兼容库", 100))
        return removedCount
    }

    private fun detectActivePrefixWineArch(): Boolean? {
        val prefixRoot = getPrefixDir()
        val winePrefix = File(prefixRoot, ".wine")
        val hasX64 = runCatching { validateWineBinaryInRoot(getWineRoot(false)) }.isSuccess ||
            File(getWineRoot(false), "lib/wine").isDirectory
        val hasArm64 = hasArm64EcWine() || File(getWineRoot(true), "lib/wine").isDirectory

        val linkStamp = File(winePrefix, ".shiori_dll_links")
        if (runCatching { ArchiveExtractor.assertNoSymlinkAncestors(prefixRoot, linkStamp) }.isSuccess &&
            Files.isRegularFile(linkStamp.toPath(), LinkOption.NOFOLLOW_LINKS) &&
            linkStamp.length() <= 4096L
        ) {
            val stampText = runCatching { linkStamp.readText(Charsets.UTF_8).trim() }.getOrDefault("")
            if (stampText.endsWith("|true")) return if (hasArm64) true else null
            if (stampText.endsWith("|false")) return if (hasX64) false else null
        }

        val kernel32Link = File(winePrefix, "drive_c/windows/system32/kernel32.dll").toPath()
        if (Files.isSymbolicLink(kernel32Link)) {
            val targetStr = runCatching { Files.readSymbolicLink(kernel32Link).toString() }.getOrDefault("")
            if (targetStr.contains("proton-arm64ec")) return if (hasArm64) true else null
            if (targetStr.contains("proton-x86_64")) return if (hasX64) false else null
        }

        return when {
            hasX64 && !hasArm64 -> false
            hasArm64 && !hasX64 -> true
            else -> null
        }
    }

    private fun ensurePrefixDirsForDx9Import(onProgress: (RuntimeProgress) -> Unit) {
        val prefixRoot = getPrefixDir().apply { mkdirs() }
        val winePrefix = File(prefixRoot, ".wine")
        val syswow64Dir = File(winePrefix, "drive_c/windows/syswow64")
        val system32Dir = File(winePrefix, "drive_c/windows/system32")
        val hasX64 = runCatching { validateWineBinaryInRoot(getWineRoot(false)) }.isSuccess
        val hasArm64 = hasArm64EcWine()
        if ((hasX64 || hasArm64) && (!syswow64Dir.isDirectory || !system32Dir.isDirectory)) {
            ensurePrefixBootstrappedBlocking(
                preferArm64Ec = !hasX64 && hasArm64,
                patchDefaultLocale = false,
                onProgress = onProgress,
            )
        }
        ArchiveExtractor.assertNoSymlinkAncestors(prefixRoot, syswow64Dir)
        ArchiveExtractor.assertNoSymlinkAncestors(prefixRoot, system32Dir)
        ArchiveExtractor.createDirectoriesNoFollow(prefixRoot, syswow64Dir)
        ArchiveExtractor.createDirectoriesNoFollow(prefixRoot, system32Dir)
    }

    private fun validateDx9ZipEntryName(rawName: String): String {
        if (rawName.isBlank() ||
            rawName.contains('\u0000') ||
            rawName.startsWith("/") ||
            rawName.startsWith("\\") ||
            (rawName.length >= 2 && rawName[0].isLetter() && rawName[1] == ':')
        ) {
            throw SecurityException("检测到非法 ZIP 路径穿越：$rawName")
        }
        val normalized = rawName.replace('\\', '/')
        val segments = normalized.split('/').filter { it.isNotEmpty() && it != "." }
        if (segments.any { it == ".." }) {
            throw SecurityException("检测到非法 ZIP 路径穿越：$rawName")
        }
        return segments.lastOrNull().orEmpty()
    }

    private fun cabextractEnv(): Map<String, String> = mapOf(
        "LD_LIBRARY_PATH" to "${File(getImageFsRoot(), "usr/lib").absolutePath}:/system/lib64",
    )

    private fun listCabEntriesChecked(
        cabextractBin: File,
        archiveFile: File,
        label: String,
        timeoutMs: Long = CABEXTRACT_LIST_TIMEOUT_MS,
    ): List<CabListEntry> {
        val cmd = listOf(cabextractBin.absolutePath, "-l", archiveFile.absolutePath)
        val result = runBoundedSubprocess(cmd, archiveFile.parentFile ?: cacheRootDir, cabextractEnv(), timeoutMs, "dx9-cablist")
        if (result.timedOut) {
            throw IllegalStateException("读取安装包清单超时，已中止导入：$label")
        }
        if (result.exitCode != 0) {
            throw IllegalArgumentException(
                "无法被动解析所选安装包（退出码 ${result.exitCode ?: -1}）：请确认是微软官方 DirectX 9.0c 安装包（directx_Jun2010_redist.exe）、.cab、.zip 或 .dll",
            )
        }
        if (result.output.length >= PROCESS_OUTPUT_CAP_CHARS) {
            throw SecurityException("安装包清单体积超过安全上限，已中止导入：$label")
        }
        val entries = mutableListOf<CabListEntry>()
        for (line in result.output.lineSequence()) {
            val match = CAB_LIST_LINE_REGEX.matchEntire(line) ?: continue
            val size = match.groupValues[1].toLongOrNull() ?: continue
            val path = match.groupValues[2].trim()
            if (path.isNotEmpty()) {
                entries += CabListEntry(sizeBytes = size, path = path)
                if (entries.size > MAX_DX9_ZIP_ENTRIES) {
                    throw SecurityException("安装包条目数量超过安全上限（$MAX_DX9_ZIP_ENTRIES）")
                }
            }
        }
        return entries
    }

    private fun runCabextractChecked(
        cabextractBin: File,
        archiveFile: File,
        outDir: File,
        filterPattern: String?,
        timeoutMs: Long,
        label: String,
    ) {
        val cmd = buildList {
            add(cabextractBin.absolutePath)
            add("-q")
            add("-L")
            add("-d")
            add(outDir.absolutePath)
            if (!filterPattern.isNullOrBlank()) {
                add("-F")
                add(filterPattern)
            }
            add(archiveFile.absolutePath)
        }
        val result = runBoundedSubprocess(cmd, outDir, cabextractEnv(), timeoutMs, "dx9-cabextract")
        if (result.timedOut) {
            throw IllegalStateException("解包 $label 超时，已中止导入")
        }
        if (result.exitCode != 0) {
            throw IllegalStateException("解包 $label 失败（退出码 ${result.exitCode ?: -1}），已中止导入")
        }
    }

    private fun enforceStagingDiskBudget(rootDir: File, maxBytes: Long) {
        if (!Files.isDirectory(rootDir.toPath(), LinkOption.NOFOLLOW_LINKS)) return
        var totalBytes = 0L
        var fileCount = 0
        Files.walkFileTree(
            rootDir.toPath().toAbsolutePath().normalize(),
            object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                    return if (attrs.isSymbolicLink) FileVisitResult.SKIP_SUBTREE else FileVisitResult.CONTINUE
                }

                override fun visitFile(filePath: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (attrs.isSymbolicLink || !attrs.isRegularFile) return FileVisitResult.CONTINUE
                    fileCount++
                    if (fileCount > MAX_DX9_ZIP_ENTRIES) {
                        throw SecurityException("解包产出文件数量超过安全上限（$MAX_DX9_ZIP_ENTRIES）")
                    }
                    totalBytes += attrs.size()
                    if (totalBytes > maxBytes) {
                        throw SecurityException("解包产出总大小超过 ${maxBytes / (1024 * 1024)} MiB 安全上限")
                    }
                    return FileVisitResult.CONTINUE
                }
            },
        )
    }

    private fun extractInnerCabsWithCabextract(
        cabextractBin: File,
        innerCabs: List<File>,
        cabBaseDir: File,
        initialUsedBytes: Long,
        onSubDirExtracted: (File) -> Unit,
        onProgress: (RuntimeProgress) -> Unit,
    ) {
        val totalDeadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(CABEXTRACT_INNER_TOTAL_BUDGET_MS)
        var plannedTotalBytes = initialUsedBytes
        innerCabs.forEachIndexed { idx, cabFile ->
            val remainingBeforeListMs = TimeUnit.NANOSECONDS.toMillis(totalDeadlineNs - System.nanoTime())
            if (remainingBeforeListMs <= 0L) {
                throw IllegalStateException("解包内层 DirectX 9.0c CAB 总耗时超时，已中止导入")
            }
            val pct = 30 + ((idx * 50) / innerCabs.size.coerceAtLeast(1))
            onProgress(RuntimeProgress("dx9", "解包 ${cabFile.name} (${idx + 1}/${innerCabs.size})…", pct))
            val innerListed = listCabEntriesChecked(
                cabextractBin = cabextractBin,
                archiveFile = cabFile,
                label = cabFile.name,
                timeoutMs = minOf(CABEXTRACT_LIST_TIMEOUT_MS, remainingBeforeListMs),
            )
            val cabLower = cabFile.name.lowercase(Locale.ROOT)
            val useCompilerOnlyFilter = cabLower.contains("d3dx10") || cabLower.contains("d3dcompiler")
            val innerFilterPattern = if (useCompilerOnlyFilter) "*d3dcompiler*.dll" else "*d3d*.dll"
            val matchingInner = innerListed.filter { entry ->
                val base = entry.path.replace('\\', '/').substringAfterLast('/').lowercase(Locale.ROOT)
                if (useCompilerOnlyFilter) {
                    base.contains("d3dcompiler") && base.endsWith(".dll")
                } else {
                    base.contains("d3d") && base.endsWith(".dll")
                }
            }
            if (matchingInner.none { DirectX9DllValidator.isWhitelistedDllName(it.path.replace('\\', '/').substringAfterLast('/')) }) {
                runCatching { Files.deleteIfExists(cabFile.toPath()) }
                return@forEachIndexed
            }
            plannedTotalBytes += matchingInner.sumOf { it.sizeBytes }
            if (plannedTotalBytes > MAX_DX9_TOTAL_EXTRACTED_BYTES) {
                throw SecurityException("内层 CAB 解压总大小超过 384 MiB 安全上限")
            }
            val remainingBeforeExtractMs = TimeUnit.NANOSECONDS.toMillis(totalDeadlineNs - System.nanoTime())
            if (remainingBeforeExtractMs <= 0L) {
                throw IllegalStateException("解包内层 DirectX 9.0c CAB 总耗时超时，已中止导入")
            }
            val subDir = File(cabBaseDir, "cab_$idx").apply { mkdirs() }
            runCabextractChecked(
                cabextractBin = cabextractBin,
                archiveFile = cabFile,
                outDir = subDir,
                filterPattern = innerFilterPattern,
                timeoutMs = minOf(CABEXTRACT_INNER_CAB_TIMEOUT_MS, remainingBeforeExtractMs),
                label = cabFile.name,
            )
            onSubDirExtracted(subDir)
            runCatching { Files.deleteIfExists(cabFile.toPath()) }
        }
        if (System.nanoTime() > totalDeadlineNs) {
            throw IllegalStateException("解包内层 DirectX 9.0c CAB 总耗时超时，已中止导入")
        }
    }

    private fun runBoundedSubprocess(
        command: List<String>,
        workingDir: File,
        env: Map<String, String>,
        timeoutMs: Long,
        threadTag: String,
    ): SubprocessResult {
        if (timeoutMs <= 0L) return SubprocessResult(exitCode = null, timedOut = true, output = "")
        val process = ProcessBuilder(command)
            .directory(workingDir)
            .redirectErrorStream(true)
            .apply { environment().putAll(env) }
            .start()
        val output = StringBuilder(256)
        val drain = thread(isDaemon = true, name = threadTag) {
            runCatching {
                process.inputStream.reader(Charsets.UTF_8).use { reader ->
                    val buf = CharArray(2048)
                    while (true) {
                        val count = reader.read(buf)
                        if (count < 0) break
                        synchronized(output) {
                            val keep = minOf(count, PROCESS_OUTPUT_CAP_CHARS - output.length)
                            if (keep > 0) output.append(buf, 0, keep)
                        }
                    }
                }
            }
        }
        var timedOut = false
        var exitCode: Int? = null
        try {
            if (process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
                exitCode = process.exitValue()
            } else {
                timedOut = true
            }
        } finally {
            if (process.isAlive) {
                process.destroyForcibly()
                process.waitFor(200, TimeUnit.MILLISECONDS)
            }
            drain.join(500)
        }
        val captured = synchronized(output) { output.toString() }
        return SubprocessResult(exitCode = exitCode, timedOut = timedOut, output = captured)
    }

    suspend fun initializePrefixIfNeeded(
        onProgress: (RuntimeProgress) -> Unit,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        installMutex.withLock {
            runCatching {
                ensurePrefixBootstrappedBlocking(
                    preferArm64Ec = false,
                    patchDefaultLocale = true,
                    onProgress = onProgress,
                )
            }.onFailure { err ->
                LauncherLogger.error(getLogsDir(), "PrefixInit", "initializePrefixIfNeeded failed: ${err.message}", err)
            }
        }
    }

    /**
     * Ensures the default Wine prefix has:
     * 1. Proton's bundled `prefixPack.txz` / `prefixPack.tzst` extracted (full 3.69 MiB system.reg,
     *    user.reg, userdef.reg, `.update-timestamp=disable`, and all Windows `.nls` codepage tables),
     *    while strictly preserving any existing user saves under `drive_c/users/xuser/`.
     * 2. All Wine builtin PE binaries symlinked into `drive_c/windows/system32/` and `syswow64/`
     *    (cached via stamp file so subsequent launches take < 1 ms).
     * 3. Clean `dosdevices` (`c:`, `z:`, `d:`), Noto Sans CJK, LAV Filters, dynamic `fonts.conf`,
     *    dynamic `wrapper_icd.aarch64.json`, ALSA audio driver, and 48 CJK font registry aliases.
     */
    fun ensurePrefixBootstrappedBlocking(
        preferArm64Ec: Boolean = false,
        patchDefaultLocale: Boolean = true,
        onProgress: (RuntimeProgress) -> Unit = {},
    ) {
        synchronized(prefixSyncLock) {
            val logsDir = getLogsDir()
            val tStart = System.currentTimeMillis()
            onProgress(RuntimeProgress("prefix", "装配标准 Wine 目录与系统运行库…", 82))
            val imageFs = getImageFsRoot().apply { mkdirs() }
            val prefixRoot = getPrefixDir().apply { mkdirs() }
            val winePrefix = File(prefixRoot, ".wine")
            val driveC = File(winePrefix, "drive_c")
            val system32Dir = File(driveC, "windows/system32")
            val syswow64Dir = File(driveC, "windows/syswow64")
            val driversDir = File(system32Dir, "drivers")
            ArchiveExtractor.assertNoSymlinkAncestors(prefixRoot, system32Dir)
            ArchiveExtractor.assertNoSymlinkAncestors(prefixRoot, syswow64Dir)
            ArchiveExtractor.assertNoSymlinkAncestors(prefixRoot, driversDir)
            system32Dir.mkdirs()
            syswow64Dir.mkdirs()
            driversDir.mkdirs()
            val fontsDir = File(driveC, "windows/Fonts").apply { mkdirs() }
            val userDir = File(driveC, "users/xuser")
            File(userDir, "AppData/Roaming").mkdirs()
            File(userDir, "AppData/Local").mkdirs()
            File(userDir, "Documents").mkdirs()
            File(userDir, "Saved Games").mkdirs()
            File(imageFs, "usr/tmp").mkdirs()
            File(imageFs, "usr/var/cache/fontconfig").mkdirs()

            // Locate active Wine/Proton root
            val preferredRoot = getWineRoot(preferArm64Ec)
            val fallbackRoot = getWineRoot(!preferArm64Ec)
            val (wineRoot, isArm64Ec) = when {
                runCatching { validateWineBinaryInRoot(preferredRoot) }.isSuccess -> preferredRoot to preferArm64Ec
                runCatching { validateWineBinaryInRoot(fallbackRoot) }.isSuccess -> fallbackRoot to !preferArm64Ec
                else -> preferredRoot to preferArm64Ec
            }

            // 1. Extract Proton's prefixPack.txz / prefixPack.tzst if base registry or NLS tables are missing
            val systemReg = File(winePrefix, "system.reg")
            val updateStamp = File(winePrefix, ".update-timestamp")
            val localeNls = File(system32Dir, "locale.nls")
            val needsPrefixPack = !localeNls.isFile || !updateStamp.isFile || systemReg.length() < 100_000L
            if (needsPrefixPack) {
                val prefixPack = File(wineRoot, "prefixPack.tzst").takeIf { it.isFile }
                    ?: File(wineRoot, "prefixPack.txz").takeIf { it.isFile }
                if (prefixPack != null) {
                    val tPack = System.currentTimeMillis()
                    onProgress(RuntimeProgress("prefix", "解包 Proton 标准 Windows 注册表与 NLS 编码表…", 86))
                    val staging = createStagingDir("prefixpack")
                    try {
                        ArchiveExtractor.extractTarSafely(
                            archiveFile = prefixPack,
                            destDir = staging,
                            symlinkCreator = ::ensureSymlink,
                            skipEntry = { name ->
                                name == ".wine/dosdevices" || name.startsWith(".wine/dosdevices/")
                            },
                        )
                        // Copy base prefix into prefixRoot while strictly preserving existing user saves
                        ArchiveExtractor.copyTreeSafelyNoFollow(
                            srcDir = staging,
                            destRootDir = prefixRoot,
                            destDir = prefixRoot,
                            overwriteExisting = true,
                            preserveExistingPredicate = { rel ->
                                rel.startsWith(".wine/drive_c/users/")
                            },
                            symlinkCreator = ::ensureSymlink,
                        )
                        // Re-extracting prefixPack overwrites drivers/*.sys with regular files; invalidate stamp.
                        Files.deleteIfExists(File(winePrefix, ".shiori_dll_links").toPath())
                        LauncherLogger.info(
                            logsDir,
                            "PrefixInit",
                            "Extracted ${prefixPack.name} in ${System.currentTimeMillis() - tPack}ms (system.reg=${systemReg.length()}B)",
                        )
                    } finally {
                        ArchiveExtractor.deleteRecursivelyNoFollow(staging)
                    }
                }
            }

            // 2. Link all Wine builtin PE binaries into system32, syswow64 & system32/drivers
            // (cached via versioned stamp file so subsequent launches take < 1 ms)
            val wineBin = File(wineRoot, "bin/wine")
            val linkStampFile = File(winePrefix, ".shiori_dll_links")
            val nativeArchDir = if (isArm64Ec) "aarch64-windows" else "x86_64-windows"
            val nativeSrcDir = File(wineRoot, "lib/wine/$nativeArchDir")
            val wineTarget = wineBin.canonicalFile
            val wineLinkMtime = runCatching {
                Files.getLastModifiedTime(wineBin.toPath(), LinkOption.NOFOLLOW_LINKS).toMillis()
            }.getOrDefault(0L)
            val expectedStamp = "v2|${wineRoot.absolutePath}|$wineLinkMtime|${wineTarget.absolutePath}|${wineTarget.lastModified()}|$isArm64Ec"
            fun driversProbeReady(): Boolean {
                if (!File(nativeSrcDir, "mountmgr.sys").isFile) return true
                val dst = File(driversDir, "mountmgr.sys")
                return Files.isSymbolicLink(dst.toPath()) && dst.exists()
            }
            val linksUpToDate = linkStampFile.isFile &&
                runCatching { linkStampFile.readText(Charsets.UTF_8).trim() == expectedStamp }.getOrDefault(false) &&
                File(system32Dir, "kernel32.dll").exists() &&
                File(syswow64Dir, "kernel32.dll").exists() &&
                driversProbeReady()

            if (!linksUpToDate) {
                val tLink = System.currentTimeMillis()
                onProgress(RuntimeProgress("prefix", "链接 Wine 核心 DLL 与驱动（kernel32 / wow64 / drivers）…", 91))
                val optDir = File(imageFs, "opt")
                removeWineBuiltinLinks(prefixRoot, system32Dir, optDir)
                removeWineBuiltinLinks(prefixRoot, syswow64Dir, optDir)
                val linked64 = linkWineBuiltinBinaries(nativeSrcDir, system32Dir)
                val linked32 = linkWineBuiltinBinaries(File(wineRoot, "lib/wine/i386-windows"), syswow64Dir)
                val linkedDrivers = linkWineBuiltinDrivers(prefixRoot, nativeSrcDir, driversDir, optDir, ::ensureSymlink)
                if (File(system32Dir, "kernel32.dll").exists() && File(syswow64Dir, "kernel32.dll").exists() && driversProbeReady()) {
                    ArchiveExtractor.safeWriteTextNoFollow(prefixRoot, linkStampFile, expectedStamp)
                }
                LauncherLogger.info(
                    logsDir,
                    "PrefixInit",
                    "Linked Wine builtins (64=$linked64, 32=$linked32, drivers=$linkedDrivers) in ${System.currentTimeMillis() - tLink}ms",
                )
            }

            // 3. Create dosdevices symlinks cleanly
            val dosdevices = File(winePrefix, "dosdevices").apply { mkdirs() }
            ensureSymlink(File(dosdevices, "c:"), "../drive_c")
            ensureSymlink(File(dosdevices, "z:"), "/")
            val extStorage = Environment.getExternalStorageDirectory()
            if (extStorage != null) {
                ensureSymlink(File(dosdevices, "d:"), extStorage.absolutePath)
            }
            val fastGamesDir = getFastGamesDir().apply { mkdirs() }
            ShioriLaunchOrchestrator.ensureFastGamesDriveLink(
                prefixRoot = prefixRoot,
                winePrefix = winePrefix,
                fastGamesDir = fastGamesDir,
                symlinkCreator = ::ensureSymlink,
                onExternalMapping = {
                    LauncherLogger.info(logsDir, "PrefixInit", "保留外部 F: 映射，未覆盖 dosdevices/f:")
                },
            )

            // 4. Ensure Noto Sans CJK is present in drive_c/windows/Fonts using NOFOLLOW copy
            val cachedFont = File(imageFs, "usr/share/fonts/${CjkProfileGenerator.NOTO_CJK_FILENAME}")
            val prefixFont = File(fontsDir, CjkProfileGenerator.NOTO_CJK_FILENAME)
            if (cachedFont.isFile && (!prefixFont.isFile || prefixFont.length() != cachedFont.length())) {
                ArchiveExtractor.safeCopyFileNoFollow(cachedFont, prefixRoot, prefixFont)
            }

            // 5. Stage LAV Filters into syswow64/LAVFilters if installed and missing/outdated
            val lavSrc = File(getComponentsDir(), "lavfilters")
            if (lavSrc.isDirectory) {
                val lavDst = File(driveC, "windows/syswow64/LAVFilters").apply { mkdirs() }
                lavSrc.listFiles()?.forEach { f ->
                    if (Files.isRegularFile(f.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                        val out = File(lavDst, f.name)
                        if (!out.isFile || out.length() != f.length()) {
                            ArchiveExtractor.safeCopyFileNoFollow(f, prefixRoot, out)
                        }
                    }
                }
            }

            // 6. Rewrite wrapper_icd.aarch64.json with our exact imagefs absolute path
            writeDynamicVulkanWrapperIcd(imageFs)

            if (patchDefaultLocale) {
                // 7. Generate clean fonts.conf safely with NOFOLLOW checks
                onProgress(RuntimeProgress("prefix", "写入 CJK 字体映射与区域注册表…", 96))
                val etcFonts = File(imageFs, "usr/etc/fonts").apply { mkdirs() }
                val fontsConf = File(etcFonts, "fonts.conf")
                ArchiveExtractor.writeTextIfChangedNoFollow(
                    rootDir = imageFs,
                    target = fontsConf,
                    content = FontConfigGenerator.generateFontsConf(
                        wineFontsDir = fontsDir.absolutePath,
                        extraFontDirs = listOf(
                            File(imageFs, "usr/share/fonts").absolutePath,
                        ),
                        cacheDir = File(imageFs, "usr/var/cache/fontconfig").absolutePath,
                        locale = GameLocale.ZH_CN,
                    ),
                )

                // 8. Patch user.reg & system.reg with CJK defaults + ALSA audio driver
                val tReg = System.currentTimeMillis()
                val userReg = File(winePrefix, "user.reg")
                ArchiveExtractor.assertNoSymlinkAncestors(prefixRoot, userReg)
                ArchiveExtractor.assertNoSymlinkAncestors(prefixRoot, systemReg)
                WineRegistryPatcher.patchFile(
                    userReg,
                    CjkProfileGenerator.buildUserRegPatches(GameLocale.ZH_CN) +
                        io.github.caqingtgas.shioribox.core.locale.WineRegistryEntry(
                            section = "Software\\Wine\\Drivers",
                            name = "Audio",
                            value = "alsa",
                        ),
                )
                WineRegistryPatcher.patchFile(
                    systemReg,
                    CjkProfileGenerator.buildSystemRegPatches(GameLocale.ZH_CN),
                )
                LauncherLogger.info(
                    logsDir,
                    "PrefixInit",
                    "Prefix ready in ${System.currentTimeMillis() - tStart}ms (regPatch=${System.currentTimeMillis() - tReg}ms)",
                )
            }
            onProgress(RuntimeProgress("prefix", "黄金底座初始化完成", 100))
        }
    }

    /**
     * Restores Wine's original builtin DLL symlinks in system32 & syswow64 for the specified DLLs
     * (used when switching back from DXVK or cnc-ddraw to WineD3D).
     */
    fun restoreWineBuiltinDlls(useArm64Ec: Boolean, dllNames: List<String>) {
        val wineRoot = getWineRoot(useArm64Ec)
        val prefixRoot = getPrefixDir()
        val winePrefix = File(prefixRoot, ".wine")
        val system32Dir = File(winePrefix, "drive_c/windows/system32")
        val syswow64Dir = File(winePrefix, "drive_c/windows/syswow64")
        val nativeArchDir = if (useArm64Ec) "aarch64-windows" else "x86_64-windows"
        val src64 = File(wineRoot, "lib/wine/$nativeArchDir")
        val src32 = File(wineRoot, "lib/wine/i386-windows")

        fun restore(builtin: File, destination: File) {
            ArchiveExtractor.assertNoSymlinkAncestors(prefixRoot, destination)
            if (Files.isRegularFile(builtin.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                val path = destination.toPath()
                if (Files.isSymbolicLink(path) && Files.readSymbolicLink(path) == builtin.toPath()) return
                ensureSymlink(destination, builtin.absolutePath)
            } else if (Files.isRegularFile(destination.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                // This Wine build has no builtin for the DLL; remove the previous renderer copy.
                Files.deleteIfExists(destination.toPath())
            }
        }

        for (dll in dllNames) {
            restore(File(src64, dll), File(system32Dir, dll))
            restore(File(src32, dll), File(syswow64Dir, dll))
        }
    }

    fun writeDynamicVulkanWrapperIcd(imageFs: File): File {
        val icdDir = File(imageFs, "usr/share/vulkan/icd.d").apply { mkdirs() }
        val icdFile = File(icdDir, "wrapper_icd.aarch64.json")
        val wrapperSo = File(imageFs, "usr/lib/libvulkan_wrapper.so").absolutePath
        val icdJson = """
            {
                "ICD": {
                    "api_version": "1.3.289",
                    "library_path": "$wrapperSo"
                },
                "file_format_version": "1.0.0"
            }
        """.trimIndent() + "\n"
        ArchiveExtractor.writeTextIfChangedNoFollow(imageFs, icdFile, icdJson)
        return icdFile
    }

    private fun linkWineBuiltinBinaries(srcDir: File, dstDir: File): Int {
        if (!srcDir.isDirectory) return 0
        dstDir.mkdirs()
        val files = srcDir.listFiles() ?: return 0
        var count = 0
        for (src in files) {
            val name = src.name
            if (name.endsWith(".a", ignoreCase = true) ||
                name.equals("tabtip.exe", ignoreCase = true) ||
                name.equals("icu.dll", ignoreCase = true)
            ) {
                continue
            }
            if (!Files.isRegularFile(src.toPath(), LinkOption.NOFOLLOW_LINKS)) continue
            val dst = File(dstDir, name)
            val dstPath = dst.toPath()
            val desiredTarget = src.absolutePath
            // Proton links were removed before relinking. Keep third-party files and links.
            if (Files.exists(dstPath, LinkOption.NOFOLLOW_LINKS)) {
                if (Files.isSymbolicLink(dstPath) && Files.readSymbolicLink(dstPath).toString() == desiredTarget) {
                    count++
                }
                continue
            }
            ensureSymlink(dst, desiredTarget)
            count++
        }
        return count
    }

    private suspend fun <T> executeCancellableCall(
        call: Call,
        block: suspend (Response) -> T,
    ): T = coroutineScope {
        val completed = AtomicBoolean(false)
        // Suspends in awaitCancellation() on the caller dispatcher so parent cancellation fires
        // call.cancel() immediately even while call.execute() or InputStream.read() is blocked.
        val cancelWatcher = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                if (!completed.get()) {
                    call.cancel()
                }
            }
        }
        try {
            call.execute().use { resp ->
                block(resp)
            }
        } finally {
            completed.set(true)
            cancelWatcher.cancel()
        }
    }

    private suspend fun downloadSplitParts(
        spec: RuntimeComponentSpec,
        target: File,
        onProgress: (RuntimeProgress) -> Unit,
    ) {
        FileOutputStream(target).use { out ->
            val totalParts = spec.urls.size
            spec.urls.forEachIndexed { idx, url ->
                currentCoroutineContext().ensureActive()
                val req = Request.Builder().url(url).header("User-Agent", "ShioriBox/0.1").build()
                val call = httpClient.newCall(req)
                try {
                    executeCancellableCall(call) { resp ->
                        require(resp.isSuccessful) { "HTTP ${resp.code} ($url)" }
                        val body = resp.body ?: error("空响应 ($url)")
                        val len = body.contentLength().coerceAtLeast(1L)
                        body.byteStream().use { input ->
                            val buf = ByteArray(64 * 1024)
                            var readTotal = 0L
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                val n = input.read(buf)
                                if (n <= 0) break
                                out.write(buf, 0, n)
                                readTotal += n
                                val partFrac = (readTotal.toDouble() / len).coerceIn(0.0, 1.0)
                                val pct = (((idx + partFrac) / totalParts) * 70.0).toInt()
                                onProgress(RuntimeProgress(spec.id, "下载 ${spec.displayNameZh} (${idx + 1}/$totalParts)…", pct))
                            }
                        }
                    }
                } catch (t: Throwable) {
                    currentCoroutineContext().ensureActive()
                    throw t
                }
            }
        }
    }

    private suspend fun downloadWithMirrors(
        spec: RuntimeComponentSpec,
        target: File,
        onProgress: (RuntimeProgress) -> Unit,
        maxBytes: Long? = null,
    ) {
        var lastError: Throwable? = null
        for (url in spec.urls) {
            currentCoroutineContext().ensureActive()
            val req = Request.Builder().url(url).header("User-Agent", "ShioriBox/0.1").build()
            val call = httpClient.newCall(req)
            try {
                executeCancellableCall(call) { resp ->
                    require(resp.isSuccessful) { "HTTP ${resp.code}" }
                    val body = resp.body ?: error("空响应")
                    val contentLength = body.contentLength()
                    if (maxBytes != null && contentLength > maxBytes) {
                        throw SecurityException("下载文件超过 ${maxBytes / (1024 * 1024)} MiB 安全上限")
                    }
                    val len = contentLength.coerceAtLeast(spec.approxSizeBytes.coerceAtLeast(1L))
                    FileOutputStream(target).use { out ->
                        body.byteStream().use { input ->
                            val buf = ByteArray(64 * 1024)
                            var copied = 0L
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                val n = input.read(buf)
                                if (n <= 0) break
                                copied += n
                                if (maxBytes != null && copied > maxBytes) {
                                    throw SecurityException("下载文件超过 ${maxBytes / (1024 * 1024)} MiB 安全上限")
                                }
                                out.write(buf, 0, n)
                                val pct = ((copied * 70L) / len).toInt().coerceIn(0, 70)
                                onProgress(RuntimeProgress(spec.id, "下载 ${spec.displayNameZh}…", pct))
                            }
                        }
                    }
                }
                return
            } catch (t: CancellationException) {
                target.delete()
                throw t
            } catch (t: Throwable) {
                target.delete()
                currentCoroutineContext().ensureActive()
                lastError = t
            }
        }
        throw lastError ?: IllegalStateException("所有下载地址均失败：${spec.displayNameZh}")
    }

    private fun deployArtifactForSpec(
        spec: RuntimeComponentSpec,
        file: File,
        onProgress: (RuntimeProgress) -> Unit = {},
    ): Boolean {
        when (spec.type) {
            RuntimeComponentType.IMAGEFS -> deployImageFsArchive(file)
            RuntimeComponentType.WINE_PROTON -> deployWineArchive(file, spec.id.contains("arm64ec"))
            RuntimeComponentType.BOX64 -> deployBox64Archive(file)
            RuntimeComponentType.WOWBOX64 -> deployStagedDirectory(
                target = File(getComponentsDir(), "wowbox64"),
                extract = { staging -> ArchiveExtractor.extractTarSafely(file, staging, ::ensureSymlink) },
                validate = { staging -> require(staging.listFiles()?.isNotEmpty() == true) { "WoWBox64 包内容为空" } },
            )
            RuntimeComponentType.FEXCORE -> deployStagedDirectory(
                target = File(getComponentsDir(), "fexcore"),
                extract = { staging -> ArchiveExtractor.extractTarSafely(file, staging, ::ensureSymlink) },
                validate = { staging ->
                    require(findFexCoreDlls(staging) != null) {
                        "FEXCore 包校验失败：需要 libarm64ecfex.dll 和 libwow64fex.dll 两个普通文件"
                    }
                },
            )
            RuntimeComponentType.FONT_CJK -> deployCjkFontFile(file)
            RuntimeComponentType.LAV_FILTERS -> deployLavFiltersZip(file)
            RuntimeComponentType.GRAPHICS_WRAPPER -> deployGraphicsWrapperOverlay(spec.id, file)
            RuntimeComponentType.CNC_DDRAW -> deployCncDdrawArchive(file, spec.archiveFormat == "zip")
            RuntimeComponentType.DXVK -> deployDxvkArchive(file, spec.id, spec.archiveFormat == "zip")
            RuntimeComponentType.TURNIP -> deployStagedDirectory(
                target = File(getComponentsDir(), "turnip/${spec.id}"),
                extract = { staging ->
                    if (spec.archiveFormat == "zip") ArchiveExtractor.extractZipSafely(file, staging)
                    else ArchiveExtractor.extractTarSafely(file, staging, ::ensureSymlink)
                },
                validate = { staging -> require(staging.listFiles()?.isNotEmpty() == true) { "驱动包内容为空" } },
            )
            RuntimeComponentType.DIRECTX9 -> {
                val (_, installedSlotKeys) = importUserDirectX9FileDetailed(
                    sourceFile = file,
                    displayName = "directx_Jun2010_redist.exe",
                    onProgress = { sub ->
                        val scaled = 80 + ((sub.percent.coerceIn(0, 100) * 18) / 100)
                        onProgress(RuntimeProgress(spec.id, sub.stageZh, scaled))
                    },
                )
                return discoverUserDirectX9Entries().all { "${it.archLabel}/${it.normalizedFileName}" in installedSlotKeys }
            }
        }
        return true
    }

    private fun deployGraphicsWrapperOverlay(specId: String, archive: File) {
        val staging = createStagingDir(specId)
        try {
            ArchiveExtractor.extractTarSafely(archive, staging, ::ensureSymlink)
            when (specId) {
                "vulkan-wrapper" -> require(
                    Files.isRegularFile(File(staging, "usr/lib/libvulkan_wrapper.so").toPath(), LinkOption.NOFOLLOW_LINKS),
                ) { "Vulkan 桥接包校验失败：缺少 usr/lib/libvulkan_wrapper.so" }

                "mesa-zink-gl" -> require(
                    Files.isRegularFile(File(staging, "usr/lib/libGL.so.1.5.0").toPath(), LinkOption.NOFOLLOW_LINKS),
                ) { "Mesa Zink OpenGL 包校验失败：缺少 usr/lib/libGL.so.1.5.0" }
            }
            val imageFs = getImageFsRoot().apply { mkdirs() }
            ArchiveExtractor.copyTreeSafelyNoFollow(
                srcDir = staging,
                destRootDir = imageFs,
                destDir = imageFs,
                overwriteExisting = true,
                symlinkCreator = ::ensureSymlink,
            )
            writeDynamicVulkanWrapperIcd(imageFs)
        } finally {
            ArchiveExtractor.deleteRecursivelyNoFollow(staging)
        }
    }

    private fun deployImageFsArchive(archive: File) {
        val target = getImageFsRoot()
        val existingOpt = File(target, "opt")
        val existingBox64 = File(target, "usr/bin/box64")
        val existingNoto = File(target, "usr/share/fonts/${CjkProfileGenerator.NOTO_CJK_FILENAME}")
        val existingWrapper = File(target, "usr/lib/libvulkan_wrapper.so")
        val existingGl = File(target, "usr/lib/libGL.so.1.5.0")
        val existingGlApi = File(target, "usr/lib/libglapi.so.0.0.0")

        deployStagedDirectory(
            target = target,
            extract = { staging ->
                ArchiveExtractor.extractTarSafely(archive, staging, ::ensureSymlink)
                // Preserve previously installed Wine/Box64/Noto/Graphics libs inside imagefs safely
                if (existingOpt.isDirectory && !File(staging, "opt").exists()) {
                    ArchiveExtractor.copyTreeSafelyNoFollow(
                        srcDir = existingOpt,
                        destRootDir = staging,
                        destDir = File(staging, "opt"),
                        symlinkCreator = ::ensureSymlink,
                    )
                }
                if (existingBox64.isFile && !File(staging, "usr/bin/box64").exists()) {
                    ArchiveExtractor.safeCopyFileNoFollow(existingBox64, staging, File(staging, "usr/bin/box64"))
                    File(staging, "usr/bin/box64").setExecutable(true, false)
                }
                if (existingNoto.isFile && !File(staging, "usr/share/fonts/${CjkProfileGenerator.NOTO_CJK_FILENAME}").exists()) {
                    ArchiveExtractor.safeCopyFileNoFollow(
                        existingNoto,
                        staging,
                        File(staging, "usr/share/fonts/${CjkProfileGenerator.NOTO_CJK_FILENAME}"),
                    )
                }
                listOf(
                    existingWrapper to "usr/lib/libvulkan_wrapper.so",
                    existingGl to "usr/lib/libGL.so.1.5.0",
                    existingGlApi to "usr/lib/libglapi.so.0.0.0",
                ).forEach { (src, rel) ->
                    if (Files.isRegularFile(src.toPath(), LinkOption.NOFOLLOW_LINKS) && !File(staging, rel).exists()) {
                        ArchiveExtractor.safeCopyFileNoFollow(src, staging, File(staging, rel))
                    }
                }
            },
            validate = { staging ->
                require(File(staging, "usr/lib").isDirectory) {
                    "Bionic imagefs 校验失败：缺少 usr/lib 目录"
                }
            },
        )
    }

    private fun deployWineArchive(archive: File, isArm64Ec: Boolean) {
        val target = getWineRoot(isArm64Ec)
        deployStagedDirectory(
            target = target,
            extract = { staging -> ArchiveExtractor.extractTarSafely(archive, staging, ::ensureSymlink) },
            validate = { staging ->
                val wineTarget = validateWineBinaryInRoot(staging)
                val root = staging.canonicalFile.toPath()
                for (path in listOf("bin", "lib/wine/aarch64-unix", "lib/wine/x86_64-unix")) {
                    val dir = File(staging, path).canonicalFile
                    val dirPath = dir.toPath()
                    if (dirPath == root || !dirPath.startsWith(root) ||
                        !Files.isDirectory(dirPath, LinkOption.NOFOLLOW_LINKS)
                    ) continue
                    dir.listFiles()?.forEach { file ->
                        if (Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                            file.setExecutable(true, false)
                        }
                    }
                }
                wineTarget.setExecutable(true, false)
            },
        )
    }

    private fun deployBox64Archive(archive: File) {
        val staging = createStagingDir("box64")
        try {
            ArchiveExtractor.extractTarSafely(archive, staging, ::ensureSymlink)
            val box64File = staging.walkTopDown().firstOrNull {
                it.name == "box64" && Files.isRegularFile(it.toPath(), LinkOption.NOFOLLOW_LINKS)
            } ?: error("压缩包内未找到 box64 可执行文件")
            val imageFs = getImageFsRoot().apply { mkdirs() }
            val dest = File(imageFs, "usr/bin/box64")
            ArchiveExtractor.safeCopyFileNoFollow(box64File, imageFs, dest)
            dest.setExecutable(true, false)
        } finally {
            ArchiveExtractor.deleteRecursivelyNoFollow(staging)
        }
    }

    private fun deployCjkFontFile(fontFile: File) {
        require(fontFile.length() >= 64 * 1024L) { "字体文件过小，可能已损坏" }
        val imageFs = getImageFsRoot().apply { mkdirs() }
        val prefixRoot = getPrefixDir().apply { mkdirs() }
        val targetName = CjkProfileGenerator.NOTO_CJK_FILENAME
        ArchiveExtractor.safeCopyFileNoFollow(fontFile, imageFs, File(imageFs, "usr/share/fonts/$targetName"))
        ArchiveExtractor.safeCopyFileNoFollow(
            fontFile,
            prefixRoot,
            File(prefixRoot, ".wine/drive_c/windows/Fonts/$targetName"),
        )
    }

    private fun deployLavFiltersZip(zipFile: File) {
        deployStagedDirectory(
            target = File(getComponentsDir(), "lavfilters"),
            extract = { staging -> ArchiveExtractor.extractZipSafely(zipFile, staging) },
            validate = { staging ->
                require(File(staging, "LAVSplitter.ax").isFile) {
                    "LAV Filters 校验失败：未找到 LAVSplitter.ax"
                }
            },
        )
    }

    private fun deployCncDdrawArchive(archive: File, isZip: Boolean) {
        deployStagedDirectory(
            target = File(getComponentsDir(), "cnc-ddraw"),
            extract = { staging ->
                if (isZip) ArchiveExtractor.extractZipSafely(archive, staging)
                else ArchiveExtractor.extractTarSafely(archive, staging, ::ensureSymlink)
            },
            validate = { staging ->
                require(findFileInDir(staging, "ddraw.dll") != null) {
                    "cnc-ddraw 包校验失败：未找到 ddraw.dll"
                }
            },
        )
    }

    private fun deployDxvkArchive(archive: File, id: String, isZip: Boolean) {
        deployStagedDirectory(
            target = File(getComponentsDir(), "dxvk/$id"),
            extract = { staging ->
                if (isZip) ArchiveExtractor.extractZipSafely(archive, staging)
                else ArchiveExtractor.extractTarSafely(archive, staging, ::ensureSymlink)
            },
            validate = { staging ->
                require(findFileInDir(staging, "d3d11.dll") != null || findFileInDir(staging, "d3d9.dll") != null) {
                    "DXVK 包校验失败：未找到 d3d11.dll / d3d9.dll"
                }
            },
        )
    }

    private fun deployStagedDirectory(
        target: File,
        extract: (File) -> Unit,
        validate: (File) -> Unit,
    ) {
        target.parentFile?.mkdirs()
        val staging = File(target.parentFile, ".${target.name}.staging_${UUID.randomUUID().toString().take(8)}")
        val backup = File(target.parentFile, ".${target.name}.bak_${UUID.randomUUID().toString().take(8)}")
        staging.mkdirs()
        try {
            extract(staging)
            validate(staging)

            val hadOld = target.exists()
            if (hadOld && !target.renameTo(backup)) {
                error("无法切换到新组件目录：${target.name}")
            }
            if (!staging.renameTo(target)) {
                if (hadOld) backup.renameTo(target)
                error("原子启用组件失败：${target.name}")
            }
            if (backup.exists()) {
                ArchiveExtractor.deleteRecursivelyNoFollow(backup)
            }
        } finally {
            if (staging.exists()) ArchiveExtractor.deleteRecursivelyNoFollow(staging)
        }
    }

    private fun createStagingDir(prefix: String): File =
        File(cacheRootDir, "${prefix}_stage_${UUID.randomUUID().toString().take(8)}").apply { mkdirs() }

    private fun isShioriPackZip(file: File): Boolean = runCatching {
        ZipFile(file).use { it.getEntry("shioripack.json") != null }
    }.getOrDefault(false)

    private fun importShioriPackBundle(packZip: File, onProgress: (RuntimeProgress) -> Unit) {
        val staging = createStagingDir("shioripack")
        try {
            onProgress(RuntimeProgress("pack", "解包离线底座清单…", 15))
            ArchiveExtractor.extractZipSafely(packZip, staging)
            val manifestFile = File(staging, "shioripack.json")
            require(Files.isRegularFile(manifestFile.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                "离线包缺少 shioripack.json 清单"
            }
            val manifest = json.decodeFromString<ShioriPackManifest>(manifestFile.readText())
            require(manifest.entries.isNotEmpty()) { "离线包清单为空" }

            val stagingRootPath = staging.toPath().toAbsolutePath().normalize()
            val catalogById = RuntimeCatalog.effectiveComponents().associateBy { it.id }

            // Phase 1: strictly validate ALL manifest entries & SHA-256 digests BEFORE modifying live runtime
            val validatedEntries = manifest.entries.mapIndexed { idx, entry ->
                val pct = 20 + ((idx * 30) / manifest.entries.size.coerceAtLeast(1))
                val flatName = ArchiveExtractor.validateFlatFileName(entry.fileName)
                val resolvedPath = stagingRootPath.resolve(flatName).normalize()
                if (resolvedPath.parent != stagingRootPath ||
                    !Files.isRegularFile(resolvedPath, LinkOption.NOFOLLOW_LINKS)
                ) {
                    throw SecurityException("离线包条目越界或不是普通文件：${entry.fileName}")
                }
                val file = resolvedPath.toFile()
                val manifestSha = entry.sha256?.trim().orEmpty()
                require(manifestSha.length == 64) { "离线包条目 ${entry.id} 缺少有效的 SHA-256 校验值" }
                onProgress(RuntimeProgress(entry.id, "校验 $flatName…", pct))
                require(Sha256Verifier.verify(file, manifestSha)) {
                    "条目 $flatName SHA-256 校验失败"
                }

                val spec = catalogById[entry.id]
                require(entry.id != DIRECTX9_COMPONENT_ID && spec?.type != RuntimeComponentType.DIRECTX9) {
                    "开源离线底座包不支持打包专有 DirectX 9.0c 组件，请在组件清单直接下载或单独导入"
                }
                val verifiedOfficial = if (spec != null && !spec.expectedSha256.isNullOrBlank()) {
                    require(manifestSha.equals(spec.expectedSha256, ignoreCase = true)) {
                        "官方组件 ${entry.id} 摘要与内置清单不一致，已拒绝导入"
                    }
                    true
                } else {
                    false
                }
                Triple(entry, file, verifiedOfficial)
            }

            // Phase 2: deploy validated entries via staged swaps (imagefs first so overlays stay intact)
            val ordered = validatedEntries.sortedBy { (entry, _, _) ->
                if (entry.id == "bionic-imagefs") 0 else 1
            }
            ordered.forEachIndexed { idx, (entry, file, verifiedOfficial) ->
                val pct = 50 + ((idx * 45) / ordered.size.coerceAtLeast(1))
                onProgress(RuntimeProgress(entry.id, "安装 ${entry.fileName}…", pct))
                val spec = catalogById[entry.id]
                if (spec != null) {
                    require(entry.id != DIRECTX9_COMPONENT_ID && spec.type != RuntimeComponentType.DIRECTX9) {
                        "开源离线底座包不支持打包专有 DirectX 9.0c 组件，请在组件清单直接下载或单独导入"
                    }
                    deployArtifactForSpec(spec, file, onProgress)
                    recordInstalled(spec.id, spec.version, verifiedOfficial = verifiedOfficial)
                } else {
                    error("离线包包含未识别的组件条目：${entry.id}")
                }
            }
        } finally {
            ArchiveExtractor.deleteRecursivelyNoFollow(staging)
        }
    }

    private fun findFileInDir(dir: File, exactName: String): File? {
        if (!Files.isDirectory(dir.toPath(), LinkOption.NOFOLLOW_LINKS)) return null
        return dir.walkTopDown()
            .onEnter { Files.isDirectory(it.toPath(), LinkOption.NOFOLLOW_LINKS) }
            .firstOrNull {
                it.name.equals(exactName, ignoreCase = true) &&
                    Files.isRegularFile(it.toPath(), LinkOption.NOFOLLOW_LINKS)
            }
    }

    private fun ensureSymlink(linkFile: File, target: String) {
        val path = linkFile.toPath()
        if (Files.exists(path, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(path)) {
            Files.delete(path)
        }
        linkFile.parentFile?.mkdirs()
        if (appContext != null) {
            // Android API 26–33 compatible native symlink creation (avoid Java 11 Path.of which requires API 34).
            Os.symlink(target, linkFile.absolutePath)
        } else {
            // Local JVM unit-test fallback using API-26-compatible Paths.get.
            try {
                Os.symlink(target, linkFile.absolutePath)
            } catch (_: LinkageError) {
                Files.createSymbolicLink(path, Paths.get(target))
            } catch (_: UnsupportedOperationException) {
                Files.createSymbolicLink(path, Paths.get(target))
            } catch (_: RuntimeException) {
                // Android unit-test stub Os.symlink is a no-op or throws; ensure symlink actually exists on JVM.
                if (!Files.isSymbolicLink(path)) {
                    Files.createSymbolicLink(path, Paths.get(target))
                }
            }
            if (!Files.isSymbolicLink(path)) {
                Files.createSymbolicLink(path, Paths.get(target))
            }
        }
    }

    private fun resolveDisplayName(uri: Uri): String {
        val resolver = appContext?.contentResolver
        resolver?.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val name = c.getString(0)
                if (!name.isNullOrBlank()) return name
            }
        }
        return uri.lastPathSegment?.substringAfterLast('/') ?: "runtime_package.bin"
    }
}
