package io.github.caqingtgas.shioribox.runtime

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.OpenableColumns
import android.system.Os
import com.winlator.cmod.core.GPUInformation
import io.github.caqingtgas.shioribox.core.locale.CjkProfileGenerator
import io.github.caqingtgas.shioribox.core.locale.FontConfigGenerator
import io.github.caqingtgas.shioribox.core.locale.WineRegistryPatcher
import io.github.caqingtgas.shioribox.core.manifest.RuntimeCatalog
import io.github.caqingtgas.shioribox.core.manifest.RuntimeComponentSpec
import io.github.caqingtgas.shioribox.core.manifest.RuntimeComponentType
import io.github.caqingtgas.shioribox.core.manifest.Sha256Verifier
import io.github.caqingtgas.shioribox.core.model.GameLocale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream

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

class ShioriRuntimeManager(private val context: Context) {

    private val appContext = context.applicationContext
    private val installMutex = Mutex()
    private val prefixSyncLock = Any()
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true }
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(25, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    fun getImageFsRoot(): File = File(appContext.filesDir, "imagefs")
    fun getPrefixDir(): File = File(appContext.filesDir, "prefix/default")
    fun getLogsDir(): File = File(appContext.filesDir, "logs").apply { mkdirs() }
    fun getBackupsDir(): File = File(appContext.filesDir, "backups").apply { mkdirs() }
    fun getComponentsDir(): File = File(appContext.filesDir, "components").apply { mkdirs() }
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

    private fun stateFile(): File = File(appContext.filesDir, "runtime_state.json")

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
            rootDir = appContext.filesDir,
            target = stateFile(),
            content = json.encodeToString(updated),
        )
    }

    fun getGpuRendererString(): String {
        val detected = runCatching { GPUInformation.getRenderer(null, appContext) }.getOrNull()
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

        val catalog = RuntimeCatalog.defaultComponents()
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
            unverifiedCustomIds = state.unverifiedCustomIds.intersect(installed),
        )
    }

    suspend fun installComponentOnline(
        spec: RuntimeComponentSpec,
        onProgress: (RuntimeProgress) -> Unit,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        installMutex.withLock {
            runCatching {
                val cacheDir = File(appContext.cacheDir, "runtime_dl").apply { mkdirs() }
                val partFile = File.createTempFile("dl_${spec.id}_", ".part", cacheDir)
                try {
                    if (spec.archiveFormat == "split-tar-zst" && spec.urls.size > 1) {
                        downloadSplitParts(spec, partFile, onProgress)
                    } else {
                        downloadWithMirrors(spec, partFile, onProgress)
                    }

                    val expectedSha = spec.expectedSha256
                    require(!expectedSha.isNullOrBlank()) {
                        "官方组件 ${spec.id} 缺少固定 SHA-256 校验值，已拒绝安装"
                    }
                    onProgress(RuntimeProgress(spec.id, "校验 ${spec.displayNameZh} 完整性…", 75))
                    val ok = Sha256Verifier.verify(partFile, expectedSha)
                    require(ok) { "SHA-256 校验失败，已中止并清理临时文件" }

                    onProgress(RuntimeProgress(spec.id, "正在校验并部署 ${spec.displayNameZh}…", 82))
                    deployArtifactForSpec(spec, partFile)
                    recordInstalled(spec.id, spec.version, verifiedOfficial = true)
                    onProgress(RuntimeProgress(spec.id, "${spec.displayNameZh} 已就绪", 100))
                } finally {
                    partFile.delete()
                }
            }
        }
    }

    suspend fun importLocalPackage(
        uri: Uri,
        onProgress: (RuntimeProgress) -> Unit,
    ): Result<String> = withContext(Dispatchers.IO) {
        installMutex.withLock {
            runCatching {
                val displayName = ArchiveExtractor.sanitizeDisplayName(resolveDisplayName(uri))
                val cacheDir = File(appContext.cacheDir, "runtime_import").apply { mkdirs() }
                // Never use untrusted ContentProvider DISPLAY_NAME in filesystem paths!
                val tmpFile = File.createTempFile("shiori_import_", ".bin", cacheDir)
                try {
                    onProgress(RuntimeProgress("local", "读取离线包 $displayName…", 10))
                    appContext.contentResolver.openInputStream(uri)?.use { input ->
                        FileOutputStream(tmpFile).use { output -> input.copyTo(output) }
                    } ?: error("无法打开所选文件")

                    val catalogById = RuntimeCatalog.defaultComponents().associateBy { it.id }
                    val lower = displayName.lowercase()
                    when {
                        lower.endsWith(".shioripack") || isShioriPackZip(tmpFile) -> {
                            importShioriPackBundle(tmpFile, onProgress)
                            "AVG 黄金离线底座包 ($displayName)"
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
                            if (matchedOfficial) "Noto Sans CJK ($displayName · 官方校验通过)"
                            else "自定义开源字体 ($displayName · 本地未匹配官方摘要)"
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
                            if (matchedOfficial) "LAV Filters ($displayName · 官方校验通过)"
                            else "LAV Filters ($displayName · 本地自定义包)"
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
                            if (matchedOfficial) "Bionic 基础环境 ($displayName · 官方校验通过)"
                            else "Bionic 基础环境 ($displayName · 本地自定义包)"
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
                            if (matchedOfficial) "Vulkan Wrapper ($displayName · 官方校验通过)"
                            else "Vulkan Wrapper ($displayName · 本地自定义包)"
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
                            if (matchedOfficial) "Mesa Zink OpenGL ($displayName · 官方校验通过)"
                            else "Mesa Zink OpenGL ($displayName · 本地自定义包)"
                        }

                        lower.contains("fexcore") -> {
                            val spec = catalogById.getValue("fexcore-2605")
                            val matchedOfficial = spec.expectedSha256?.let { Sha256Verifier.verify(tmpFile, it) } == true
                            deployArtifactForSpec(spec, tmpFile)
                            recordInstalled(
                                id = spec.id,
                                version = if (matchedOfficial) spec.version else "local-custom",
                                verifiedOfficial = matchedOfficial,
                            )
                            onProgress(RuntimeProgress(spec.id, "FEXCore 转译库导入完成", 100))
                            if (matchedOfficial) "FEXCore ($displayName · 官方校验通过)"
                            else "FEXCore ($displayName · 本地自定义包)"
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
                            if (matchedOfficial) "Box64 ($displayName · 官方校验通过)"
                            else "Box64 ($displayName · 本地自定义包)"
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
                            if (matchedOfficial) "Wine/Proton ($displayName · 官方校验通过)"
                            else "Wine/Proton ($displayName · 本地自定义包)"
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
                            if (matchedOfficial) "图形组件 ($displayName · 官方校验通过)"
                            else "图形组件 ($displayName · 本地自定义包)"
                        }

                        else -> error("无法识别的组件包格式：$displayName")
                    }
                } finally {
                    tmpFile.delete()
                }
            }
        }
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

    private fun downloadSplitParts(
        spec: RuntimeComponentSpec,
        target: File,
        onProgress: (RuntimeProgress) -> Unit,
    ) {
        FileOutputStream(target).use { out ->
            val totalParts = spec.urls.size
            spec.urls.forEachIndexed { idx, url ->
                val req = Request.Builder().url(url).header("User-Agent", "ShioriBox/0.1").build()
                httpClient.newCall(req).execute().use { resp ->
                    require(resp.isSuccessful) { "HTTP ${resp.code} ($url)" }
                    val body = resp.body ?: error("空响应 ($url)")
                    val len = body.contentLength().coerceAtLeast(1L)
                    body.byteStream().use { input ->
                        val buf = ByteArray(64 * 1024)
                        var readTotal = 0L
                        while (true) {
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
            }
        }
    }

    private fun downloadWithMirrors(
        spec: RuntimeComponentSpec,
        target: File,
        onProgress: (RuntimeProgress) -> Unit,
    ) {
        var lastError: Throwable? = null
        for (url in spec.urls) {
            try {
                val req = Request.Builder().url(url).header("User-Agent", "ShioriBox/0.1").build()
                httpClient.newCall(req).execute().use { resp ->
                    require(resp.isSuccessful) { "HTTP ${resp.code}" }
                    val body = resp.body ?: error("空响应")
                    val len = body.contentLength().coerceAtLeast(spec.approxSizeBytes.coerceAtLeast(1L))
                    FileOutputStream(target).use { out ->
                        body.byteStream().use { input ->
                            val buf = ByteArray(64 * 1024)
                            var copied = 0L
                            while (true) {
                                val n = input.read(buf)
                                if (n <= 0) break
                                out.write(buf, 0, n)
                                copied += n
                                val pct = ((copied * 70L) / len).toInt().coerceIn(0, 70)
                                onProgress(RuntimeProgress(spec.id, "下载 ${spec.displayNameZh}…", pct))
                            }
                        }
                    }
                }
                return
            } catch (t: Throwable) {
                lastError = t
                target.delete()
            }
        }
        throw lastError ?: IllegalStateException("所有下载地址均失败：${spec.displayNameZh}")
    }

    private fun deployArtifactForSpec(spec: RuntimeComponentSpec, file: File) {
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
        }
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
        File(appContext.cacheDir, "${prefix}_stage_${UUID.randomUUID().toString().take(8)}").apply { mkdirs() }

    private fun isShioriPackZip(file: File): Boolean = runCatching {
        ZipInputStream(BufferedInputStream(FileInputStream(file))).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                if (entry.name == "shioripack.json") return@runCatching true
                entry = zis.nextEntry
            }
            false
        }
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
            val catalogById = RuntimeCatalog.defaultComponents().associateBy { it.id }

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
                    deployArtifactForSpec(spec, file)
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
        Os.symlink(target, linkFile.absolutePath)
    }

    private fun resolveDisplayName(uri: Uri): String {
        appContext.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val name = c.getString(0)
                if (!name.isNullOrBlank()) return name
            }
        }
        return uri.lastPathSegment?.substringAfterLast('/') ?: "runtime_package.bin"
    }
}
