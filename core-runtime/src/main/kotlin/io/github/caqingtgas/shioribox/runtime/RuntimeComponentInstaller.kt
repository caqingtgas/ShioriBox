package io.github.caqingtgas.shioribox.runtime

import android.net.Uri
import io.github.caqingtgas.shioribox.core.dll.DirectX9DllValidator
import io.github.caqingtgas.shioribox.core.locale.CjkProfileGenerator
import io.github.caqingtgas.shioribox.core.manifest.RuntimeCatalog
import io.github.caqingtgas.shioribox.core.manifest.RuntimeComponentSpec
import io.github.caqingtgas.shioribox.core.manifest.RuntimeComponentType
import io.github.caqingtgas.shioribox.core.manifest.Sha256Verifier
import io.github.caqingtgas.shioribox.runtime.DirectX9Installer.Companion.MAX_DX9_UPLOAD_BYTES
import io.github.caqingtgas.shioribox.runtime.ShioriRuntimeManager.Companion.DIRECTX9_COMPONENT_ID
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

@Serializable
private data class ShioriPackManifest(
    val schemaVersion: Int,
    val packName: String = "",
    val entries: List<ShioriPackEntry> = emptyList(),
)

@Serializable
private data class ShioriPackEntry(
    val id: String,
    val fileName: String,
    val sizeBytes: Long,
    val sha256: String? = null,
)

internal class RuntimeComponentInstaller(
    private val files: RuntimeInstallState,
    private val directX: DirectX9Installer,
    private val prefixes: WinePrefixManager,
) {
    private companion object {
        private const val MAX_LOCAL_RUNTIME_PACKAGE_BYTES = 1024L * 1024 * 1024
    }

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(25, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    suspend fun installComponentOnline(
        spec: RuntimeComponentSpec,
        onProgress: (RuntimeProgress) -> Unit,
    ) {
        val expectedSha = spec.expectedSha256
        require(!expectedSha.isNullOrBlank()) {
            "官方组件 ${spec.id} 缺少固定 SHA-256 校验值，已拒绝安装"
        }
        if (spec.type == RuntimeComponentType.DIRECTX9) {
            assertDirectX9OnlinePrerequisites()
        }
        val cacheDir = File(files.cacheRootDir, "runtime_dl").apply { mkdirs() }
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
            files.recordInstalled(spec.id, spec.version, verifiedOfficial = allSlotsVerifiedOfficial, sha256 = expectedSha)
            onProgress(RuntimeProgress(spec.id, "${spec.displayNameZh} 已就绪", 100))
        } finally {
            partFile.delete()
        }
    }

    private fun assertDirectX9OnlinePrerequisites() {
        val imageFsRoot = files.getImageFsRoot()
        val cabextractBin = File(imageFsRoot, "usr/bin/cabextract")
        val cabextractOk = runCatching {
            ArchiveExtractor.assertNoSymlinkAncestors(imageFsRoot, cabextractBin)
            Files.isRegularFile(cabextractBin.toPath(), LinkOption.NOFOLLOW_LINKS)
        }.getOrDefault(false)
        require(cabextractOk) {
            "安装 DirectX 9.0c 需要先安装 Bionic 容器底座（提供 cabextract 解包工具），请先完成必装核心组件安装"
        }
        require(prefixes.initialized() || prefixes.hasCompatibilityPrefix()) {
            "安装 DirectX 9.0c 需要先完成 Wine 容器初始化，请先完成必装核心组件安装与容器初始化"
        }
    }

    fun importLocalPackage(
        uri: Uri,
        onProgress: (RuntimeProgress) -> Unit,
    ): String {
        val resolver = requireNotNull(files.appContext) { "缺少应用上下文，无法读取本地文件" }.contentResolver
        val displayName = ArchiveExtractor.sanitizeDisplayName(files.resolveDisplayName(uri))
        val cacheDir = File(files.cacheRootDir, "runtime_import").apply { mkdirs() }
        // Never use untrusted ContentProvider DISPLAY_NAME in filesystem paths!
        val tmpFile = File.createTempFile("shiori_import_", ".bin", cacheDir)
        try {
            val (maxCopyBytes, limitLabel) = maxLocalImportCopyBytes(displayName)
            onProgress(RuntimeProgress("local", "读取离线包 $displayName…", 10))
            resolver.openInputStream(uri)?.use { input ->
                copyLimited(input, tmpFile, maxCopyBytes, limitLabel)
            } ?: error("无法打开所选文件")

            return importLocalPackageFileBlocking(tmpFile, displayName, onProgress)
        } finally {
            tmpFile.delete()
        }
    }

    internal fun importLocalPackageFileBlocking(
        tmpFile: File,
        displayName: String,
        onProgress: (RuntimeProgress) -> Unit = {},
    ): String {
        val name = ArchiveExtractor.sanitizeDisplayName(displayName)
        val lower = name.lowercase(Locale.ROOT)
        if (lower.endsWith(".shioripack") || isShioriPackZip(tmpFile)) {
            importShioriPackBundle(tmpFile, onProgress)
            return "AVG 黄金离线底座包 ($name)"
        }
        val catalog = RuntimeCatalog.effectiveComponents().associateBy { it.id }
        val digest = Sha256Verifier.sha256Hex(tmpFile)
        // Only a pinned OFL payload can occupy one of the six managed Windows font slots.
        val id = when {
            lower.endsWith(".ttc") || lower.endsWith(".ttf") || lower.endsWith(".otf") ->
                CjkProfileGenerator.OPEN_SOURCE_FONT_FILES.keys.firstOrNull { key ->
                    RuntimeCatalog.matchesOfflineDigest(catalog.getValue(key), name, digest)
                } ?: error("所选字体与受管的开源字体摘要不符，已保留现有字体")
            "lavfilter" in lower && lower.endsWith(".zip") -> "lavfilters-0.79.2-x86"
            "imagefs" in lower -> "bionic-imagefs"
            "turnip" in lower -> "turnip"
            "wrapper" in lower -> "vulkan-wrapper"
            "extra_libs" in lower || "mesa-zink" in lower -> "mesa-zink-gl"
            "fexcore" in lower -> "fexcore-2605"
            "box64" in lower -> "box64-0.4.4"
            "proton" in lower || "wine" in lower || lower.endsWith(".wcp") ->
                if ("arm64ec" in lower) "proton-wine-11.0-7-arm64ec" else "proton-10.0-4-x86_64"
            "cnc-ddraw" in lower -> "cnc-ddraw"
            "dxvk" in lower -> if ("sarek" in lower) "dxvk-1.11.1-sarek" else "dxvk-2.4.1"
            DirectX9DllValidator.isWhitelistedDllName(name) || lower.endsWith(".cab") || lower.endsWith(".exe") ||
                (lower.endsWith(".zip") && directX.isDirectX9DllZip(tmpFile)) -> {
                val spec = catalog.getValue(DIRECTX9_COMPONENT_ID)
                directX.ensurePrefixDirsForDx9Import()
                val (summary, slots) = directX.importUserDirectX9FileDetailed(tmpFile, name, onProgress)
                val verified = digest.equals(spec.expectedSha256, true) && directX.allSlotsVerified(slots)
                files.recordInstalled(spec.id, if (verified) spec.version else "local-custom", verified, digest)
                val origin = if (verified) "官方校验通过" else "本地自定义"
                return "DirectX 9.0c 兼容组件 (${summary.importedDllNames.size} 种组件 / ${summary.installedFileCount} 个文件 · $origin)"
            }
            else -> error("无法识别的组件包格式：$name")
        }
        val spec = catalog.getValue(id)
        val verified = RuntimeCatalog.matchesOfflineDigest(spec, name, digest)
        if (name == RuntimeCatalog.CLEAN_IMAGEFS_FILENAME) require(verified) { "洁净镜像 SHA-256 校验失败" }
        val format = if (lower.endsWith(".zip")) "zip" else spec.archiveFormat
        deployArtifactForSpec(spec.copy(archiveFormat = format), tmpFile, onProgress)
        files.recordInstalled(id, if (verified) spec.version else "local-custom", verified, digest)
        onProgress(RuntimeProgress(id, "${spec.displayNameZh} 已就绪", 100))
        return "${spec.displayNameZh} ($name · ${if (verified) "官方校验通过" else "本地自定义包"})"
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
                target = File(files.getComponentsDir(), "wowbox64"),
                extract = { staging -> ArchiveExtractor.extractTarSafely(file, staging, ::ensureSymlink) },
                validate = { staging -> require(staging.listFiles()?.isNotEmpty() == true) { "WoWBox64 包内容为空" } },
            )
            RuntimeComponentType.FEXCORE -> deployStagedDirectory(
                target = File(files.runtimes, "fexcore"),
                extract = { staging -> ArchiveExtractor.extractTarSafely(file, staging, ::ensureSymlink) },
                validate = { staging ->
                    require(files.findFexCoreDlls(staging) != null) {
                        "FEXCore 包校验失败：需要 libarm64ecfex.dll 和 libwow64fex.dll 两个普通文件"
                    }
                },
            )
            RuntimeComponentType.FONT_CJK -> deployCjkFontFile(spec.id, file)
            RuntimeComponentType.LAV_FILTERS -> deployLavFiltersZip(file)
            RuntimeComponentType.GRAPHICS_WRAPPER -> deployGraphicsWrapperOverlay(spec.id, file)
            RuntimeComponentType.CNC_DDRAW -> deployCncDdrawArchive(file, spec.archiveFormat == "zip")
            RuntimeComponentType.DXVK -> deployDxvkArchive(file, spec.id, spec.archiveFormat == "zip")
            RuntimeComponentType.TURNIP -> deployStagedDirectory(
                target = files.turnip,
                extract = { staging ->
                    if (spec.archiveFormat == "zip") ArchiveExtractor.extractZipSafely(file, staging)
                    else ArchiveExtractor.extractTarSafely(file, staging, ::ensureSymlink)
                },
                validate = { staging -> require(files.readTurnip(staging) != null) { "Turnip 驱动缺少有效 meta.json 或 HAL 库" } },
            )
            RuntimeComponentType.DIRECTX9 -> {
                val (_, installedSlotKeys) = directX.importUserDirectX9FileDetailed(
                    sourceFile = file,
                    displayName = "directx_Jun2010_redist.exe",
                    onProgress = { sub ->
                        val scaled = 80 + ((sub.percent.coerceIn(0, 100) * 18) / 100)
                        onProgress(RuntimeProgress(spec.id, sub.stageZh, scaled))
                    },
                )
                return directX.allSlotsVerified(installedSlotKeys)
            }
        }
        return true
    }

    private fun deployGraphicsWrapperOverlay(specId: String, archive: File) {
        val target = File(files.runtimes, "graphics/$specId")
        deployStagedDirectory(
            target = target,
            extract = { staging -> ArchiveExtractor.extractTarSafely(archive, staging, ::ensureSymlink,
                entryPathFilter = { !CjkProfileGenerator.isForbiddenProprietaryFont(it) }) },
            validate = { staging ->
                val library = if (specId == "vulkan-wrapper") "libvulkan_wrapper.so" else "libGL.so.1.5.0"
                require(File(staging, "usr/lib/$library").isRegular()) { "图形组件缺少 $library" }
            },
        )
        val image = files.getImageFsRoot().apply { mkdirs() }
        overlayGraphics(target, image)
        prefixes.writeDynamicVulkanWrapperIcd(image)
    }

    private fun overlayGraphics(source: File, target: File) {
        ArchiveExtractor.copyTreeSafelyNoFollow(source, target, target, overwriteExisting = true, symlinkCreator = ::ensureSymlink)
    }

    private fun deployImageFsArchive(archive: File) {
        deployStagedDirectory(
            target = files.getImageFsRoot(),
            extract = { staging ->
                ArchiveExtractor.extractTarSafely(
                    archive, staging, ::ensureSymlink,
                    entryPathFilter = { !CjkProfileGenerator.isForbiddenProprietaryFont(it) },
                )
                require(File(staging, "usr/lib").isRealDirectory()) { "Bionic imagefs 校验失败：缺少 usr/lib 目录" }
                // Restore the entire overlay, including AdrenoTools hooks, after replacing the base.
                val state = files.readState()
                for (id in listOf("vulkan-wrapper", "mesa-zink-gl")) {
                    val source = File(files.runtimes, "graphics/$id")
                    if (source.isRealDirectory()) overlayGraphics(source, staging)
                    else if (state.isCustom(id)) preserveLegacyGraphics(id, staging)
                }
            },
            validate = { staging -> ArchiveExtractor.verifyAllSymlinksStayInsideRoot(staging.toPath()) },
        )
        prefixes.writeDynamicVulkanWrapperIcd(files.getImageFsRoot())
    }

    // v0.3.3 unpacked custom graphics libraries directly into imagefs, without a separate overlay.
    private fun preserveLegacyGraphics(id: String, staging: File) {
        val names = if (id == "vulkan-wrapper") {
            listOf("libvulkan_wrapper.so", "libadrenotools.so", "libmain_hook.so", "libhook_impl.so",
                "libfile_redirect_hook.so", "libgsl_alloc_hook.so")
        } else listOf("libGL.so.1.5.0", "libglapi.so.0.0.0")
        for (name in names) {
            val path = "usr/lib/$name"
            val source = File(files.getImageFsRoot(), path)
            ArchiveExtractor.assertNoSymlinkAncestors(files.filesRootDir, source)
            if (source.isRegular()) ArchiveExtractor.safeCopyFileNoFollow(source, staging, File(staging, path))
        }
    }

    private fun deployWineArchive(archive: File, isArm64Ec: Boolean) {
        val target = files.getWineRoot(isArm64Ec)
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
        val staging = files.createStagingDir("box64")
        try {
            ArchiveExtractor.extractTarSafely(archive, staging, ::ensureSymlink)
            val source = findFileInDir(staging, "box64") ?: error("压缩包内未找到 box64 可执行文件")
            ArchiveExtractor.safeCopyFileNoFollow(source, files.filesRootDir, files.box64)
            check(files.box64.setExecutable(true, false)) { "无法设置 Box64 执行权限" }
        } finally {
            ArchiveExtractor.deleteRecursivelyNoFollow(staging)
        }
    }

    private fun deployCjkFontFile(id: String, fontFile: File) {
        val name = CjkProfileGenerator.OPEN_SOURCE_FONT_FILES.getValue(id)
        ArchiveExtractor.createDirectoriesNoFollow(files.filesRootDir, files.fonts)
        val target = File(files.fonts, name)
        ArchiveExtractor.safeCopyFileNoFollow(fontFile, files.filesRootDir, target)
        check(target.setReadOnly()) { "无法保护受管字体：$name" }
    }

    private fun deployLavFiltersZip(zipFile: File) {
        deployStagedDirectory(
            target = files.lav,
            extract = { staging -> ArchiveExtractor.extractZipSafely(zipFile, staging) },
            validate = { staging ->
                require(files.hasLav(staging)) {
                    "LAV Filters 校验失败：需要 LAVSplitter.ax、LAVVideo.ax 和 LAVAudio.ax"
                }
            },
        )
    }

    private fun deployCncDdrawArchive(archive: File, isZip: Boolean) {
        deployStagedDirectory(
            target = File(files.getComponentsDir(), "cnc-ddraw"),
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
            target = File(files.getComponentsDir(), "dxvk/$id"),
            extract = { staging ->
                if (isZip) ArchiveExtractor.extractZipSafely(archive, staging)
                else ArchiveExtractor.extractTarSafely(archive, staging, ::ensureSymlink)
            },
            validate = { staging ->
                require(RendererDeployment.isDxvkReady(staging)) {
                    "DXVK 包校验失败：缺少完整的 d3d11 / dxgi 或 32 位 d3d9.dll"
                }
            },
        )
    }

    private fun deployStagedDirectory(
        target: File,
        extract: (File) -> Unit,
        validate: (File) -> Unit,
    ) {
        ArchiveExtractor.createDirectoriesNoFollow(files.filesRootDir, requireNotNull(target.parentFile))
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

    private fun isShioriPackZip(file: File): Boolean = runCatching {
        ZipFile(file).use { it.getEntry("shioripack.json") != null }
    }.getOrDefault(false)

    private fun importShioriPackBundle(packZip: File, onProgress: (RuntimeProgress) -> Unit) {
        val staging = files.createStagingDir("shioripack")
        try {
            onProgress(RuntimeProgress("pack", "解包离线底座清单…", 15))
            val paths = hashSetOf<String>()
            ArchiveExtractor.extractZipSafely(
                packZip, staging,
                entryPathFilter = { path ->
                    require(paths.add(path.lowercase(Locale.ROOT))) { "离线包存在重复路径：$path" }
                    true
                },
                maxExtractedBytes = MAX_LOCAL_RUNTIME_PACKAGE_BYTES, maxEntries = 256,
            )
            val manifestFile = File(staging, "shioripack.json")
            require(Files.isRegularFile(manifestFile.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                "离线包缺少 shioripack.json 清单"
            }
            require(manifestFile.length() in 1..(256L * 1024)) { "离线包清单过大或为空" }
            val manifest = files.json.decodeFromString<ShioriPackManifest>(manifestFile.readText())
            require(manifest.schemaVersion == 1) { "不支持的离线包清单版本" }
            require(manifest.entries.isNotEmpty()) { "离线包清单为空" }
            val catalog = RuntimeCatalog.effectiveComponents().associateBy { it.id }
            val ids = mutableSetOf<String>()
            val names = mutableSetOf("shioripack.json")
            val entries = manifest.entries.map { entry ->
                require(ids.add(entry.id)) { "离线包组件 ID 重复：${entry.id}" }
                val spec = requireNotNull(catalog[entry.id]) { "离线包包含未识别的组件条目：${entry.id}" }
                require(spec.type != RuntimeComponentType.DIRECTX9 && spec.id != DIRECTX9_COMPONENT_ID) {
                    "开源离线底座包不支持打包专有 DirectX 9.0c 组件，请在组件清单直接下载或单独导入"
                }
                val name = ArchiveExtractor.validateFlatFileName(entry.fileName)
                require(names.add(name.lowercase(Locale.ROOT))) { "离线包文件名重复：$name" }
                val file = File(staging, name)
                require(file.isRegular() && entry.sizeBytes > 0 && file.length() == entry.sizeBytes) {
                    "离线包声明大小与实际文件不符：$name"
                }
                Triple(spec, file, entry.sha256)
            }
            entries.forEachIndexed { index, (spec, file, expected) ->
                onProgress(RuntimeProgress(spec.id, "校验 ${file.name}…", 20 + index * 30 / entries.size))
                val actual = Sha256Verifier.sha256Hex(file)
                require(actual.equals(expected, ignoreCase = true) && RuntimeCatalog.matchesOfflineDigest(spec, file.name, actual)) {
                    "离线包条目 ${file.name} SHA-256 校验失败"
                }
            }
            entries.sortedBy { if (it.first.type == RuntimeComponentType.IMAGEFS) 0 else 1 }
                .forEachIndexed { index, (spec, file, digest) ->
                    onProgress(RuntimeProgress(spec.id, "安装 ${file.name}…", 50 + index * 45 / entries.size))
                    deployArtifactForSpec(spec, file, onProgress)
                    files.recordInstalled(spec.id, spec.version, verifiedOfficial = true, sha256 = digest)
                }
        } finally {
            ArchiveExtractor.deleteRecursivelyNoFollow(staging)
        }
    }
}
