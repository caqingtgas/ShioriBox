package io.github.caqingtgas.shioribox.runtime

import android.content.Context
import android.os.Environment
import android.os.Process as AndroidProcess
import com.winlator.cmod.alsaserver.ALSAClientConnectionHandler
import com.winlator.cmod.alsaserver.ALSARequestHandler
import com.winlator.cmod.core.XServerTelemetry
import com.winlator.cmod.sysvshm.SysVSHMConnectionHandler
import com.winlator.cmod.sysvshm.SysVSHMRequestHandler
import com.winlator.cmod.sysvshm.SysVSharedMemory
import com.winlator.cmod.xconnector.UnixSocketConfig
import com.winlator.cmod.xconnector.XConnectorEpoll
import com.winlator.cmod.xserver.Pointer
import com.winlator.cmod.xserver.ScreenInfo
import com.winlator.cmod.xserver.SHMSegmentManager
import com.winlator.cmod.xserver.XClientConnectionHandler
import com.winlator.cmod.xserver.XClientRequestHandler
import com.winlator.cmod.xserver.XKeycode
import com.winlator.cmod.xserver.XServer
import io.github.caqingtgas.shioribox.core.dll.HookDllScanner
import io.github.caqingtgas.shioribox.core.doctor.CrashContext
import io.github.caqingtgas.shioribox.core.doctor.CrashDoctorEngine
import io.github.caqingtgas.shioribox.core.doctor.DiagnosticBundleBuilder
import io.github.caqingtgas.shioribox.core.engine.EngineFingerprinter
import io.github.caqingtgas.shioribox.core.locale.CjkProfileGenerator
import io.github.caqingtgas.shioribox.core.locale.FontConfigGenerator
import io.github.caqingtgas.shioribox.core.locale.RegValueType
import io.github.caqingtgas.shioribox.core.locale.WineRegistryEntry
import io.github.caqingtgas.shioribox.core.locale.WineRegistryPatcher
import io.github.caqingtgas.shioribox.core.model.HookDllCandidate
import io.github.caqingtgas.shioribox.core.model.RendererBackend
import io.github.caqingtgas.shioribox.core.model.TranslatorPreset
import io.github.caqingtgas.shioribox.core.model.VulkanDriverMode
import io.github.caqingtgas.shioribox.core.model.WineRuntimeMode
import io.github.caqingtgas.shioribox.core.pe.PeInspector
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.nio.file.Files
import java.nio.file.LinkOption
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

private val DXVK_REQUIRED_DLLS = setOf("d3d11.dll", "dxgi.dll")

internal data class DxvkStageSummary(
    val stagedX64Dlls: Set<String> = emptySet(),
    val stagedX32Dlls: Set<String> = emptySet(),
) {
    val commonStagedDlls: Set<String> get() = stagedX64Dlls intersect stagedX32Dlls
    val asymmetricStagedDlls: Set<String> get() = (stagedX64Dlls + stagedX32Dlls) - commonStagedDlls

    // Only activate DXVK if both Wine architectures have a matching d3d11/dxgi pair.
    val hasCompleteDxgiPair: Boolean get() = commonStagedDlls.containsAll(DXVK_REQUIRED_DLLS)
}

internal data class RendererDllOverrides(
    val wineDllOverrides: String,
    val registryPatches: List<WineRegistryEntry>,
)

class ShioriLaunchOrchestrator(
    private val context: Context,
    private val runtimeManager: ShioriRuntimeManager,
) {
    private val appContext = context.applicationContext

    companion object {
        // Fixed Unix sockets + shared default Wine prefix require single-session exclusivity,
        // coordinated via monitor lock so a newly launched game cleanly waits for any winding-down session.
        private val sessionStateLock = Object()
        private var sessionActive = false
        private val activeSessionHolder = AtomicReference<ActiveVnSession?>(null)
        private val RENDERER_OVERRIDE_DLLS = listOf(
            "ddraw.dll", "d3d8.dll", "d3d9.dll", "d3d10.dll", "d3d10_1.dll", "d3d10core.dll", "d3d11.dll", "dxgi.dll",
        )
        private val DXVK_DLLS = RENDERER_OVERRIDE_DLLS.filterNot { it == "ddraw.dll" }
        private const val DLL_OVERRIDE_SECTION = "Software\\Wine\\DllOverrides"
        private const val SESSION_ACQUIRE_TIMEOUT_MS = 4_000L
        private const val SESSION_TAP_HOLD_MS = 50L
        private val sessionTapExecutor = ScheduledThreadPoolExecutor(1) { work ->
            Thread(work, "shioribox-input-release").apply { isDaemon = true }
        }.apply { removeOnCancelPolicy = true }

        /** Installs the ordinary files for each architecture; safe copy replaces prefix symlinks. */
        internal fun stageDxvkFromDirectory(
            baseDir: File,
            prefixRoot: File,
            syswow64Dir: File,
            system32Dir: File,
        ): DxvkStageSummary {
            if (!Files.isDirectory(baseDir.toPath(), LinkOption.NOFOLLOW_LINKS)) return DxvkStageSummary()
            val dirsByName = baseDir.walkTopDown()
                .onEnter { Files.isDirectory(it.toPath(), LinkOption.NOFOLLOW_LINKS) }
                .filter { Files.isDirectory(it.toPath(), LinkOption.NOFOLLOW_LINKS) }
                .groupBy { it.name.lowercase(Locale.ROOT) }

            fun stage(primary: String, alternate: String, destination: File): Set<String> {
                val layouts = (dirsByName[primary].orEmpty() + dirsByName[alternate].orEmpty()).map { dir ->
                    dir.listFiles().orEmpty()
                        .filter { Files.isRegularFile(it.toPath(), LinkOption.NOFOLLOW_LINKS) }
                        .associateBy { it.name.lowercase(Locale.ROOT) }
                }
                // If both layout names appear, don't combine DLLs across versions.
                val files = layouts.firstOrNull { "d3d11.dll" in it && "dxgi.dll" in it }
                    ?: layouts.firstOrNull { it.keys.any(DXVK_DLLS::contains) }
                    ?: return emptySet()
                return DXVK_DLLS.mapNotNullTo(linkedSetOf()) { name ->
                    val source = files[name] ?: return@mapNotNullTo null
                    ArchiveExtractor.safeCopyFileNoFollow(source, prefixRoot, File(destination, name))
                    name
                }
            }

            return DxvkStageSummary(
                stagedX64Dlls = stage("x64", "system32", system32Dir),
                stagedX32Dlls = stage("x32", "syswow64", syswow64Dir),
            )
        }

        private fun normalizedDllBase(value: String): String =
            value.trim().lowercase(Locale.ROOT).removePrefix("*").removeSuffix(".dll")

        private fun isDxvk(renderer: RendererBackend): Boolean =
            renderer == RendererBackend.DXVK_MODERN || renderer == RendererBackend.DXVK_SAREK

        /** Generate registry and environment modes from one effective backend decision. */
        internal fun buildRendererDllOverrides(
            renderer: RendererBackend,
            stagedDxvk: DxvkStageSummary,
            candidates: List<HookDllCandidate>,
            disabledHookDlls: Set<String>,
            videoSafeMode: Boolean = false,
        ): RendererDllOverrides {
            val disabled = disabledHookDlls.mapTo(hashSetOf(), ::normalizedDllBase)
            val common = stagedDxvk.commonStagedDlls.mapTo(hashSetOf(), ::normalizedDllBase)
            val asymmetric = stagedDxvk.asymmetricStagedDlls.mapTo(hashSetOf(), ::normalizedDllBase)
            val useDxvk = isDxvk(renderer)
            val enabledHooks = candidates.asSequence().filter { it.safeToAutoOverride && !it.blockedAsCoreSystem }
                .map { normalizedDllBase(it.dllBaseName) }
                .filterNot(disabled::contains)
                .toSet()
            val modes = linkedMapOf<String, String>()
            val patches = mutableListOf<WineRegistryEntry>()
            for (dll in RENDERER_OVERRIDE_DLLS) {
                val name = normalizedDllBase(dll)
                val dxvkMode = when {
                    !useDxvk || name in disabled -> null
                    name in common -> "n"
                    name in asymmetric -> "n,b"
                    else -> null
                }
                val mode = dxvkMode ?: when {
                    renderer == RendererBackend.CNC_DDRAW && name == "ddraw" -> "n,b"
                    name in enabledHooks -> "n,b"
                    else -> "b"
                }
                modes[name] = mode
                val registryMode = when (mode) {
                    "n" -> "native"
                    "b" -> "builtin"
                    else -> "n,b"
                }
                patches += WineRegistryEntry(DLL_OVERRIDE_SECTION, name, registryMode)
                if (dxvkMode != null) {
                    modes["*$name"] = dxvkMode
                    patches += WineRegistryEntry(DLL_OVERRIDE_SECTION, "*$name", registryMode)
                } else {
                    patches += WineRegistryEntry(DLL_OVERRIDE_SECTION, "*$name", "", RegValueType.DELETE)
                }
            }
            if (videoSafeMode) {
                modes["winegstreamer"] = ""
                modes["mfplat"] = ""
            }
            // Disable the game-local hook, not the builtin mode selected in its place.
            val activeCandidates = candidates.filterNot { normalizedDllBase(it.dllBaseName) in disabled }
            val overrides = HookDllScanner.buildWineDllOverrides(candidates = activeCandidates, extraOverrides = modes)
            return RendererDllOverrides(overrides, patches)
        }

        internal fun chromiumSoftwareLaunchArgs(
            request: VnLaunchRequest,
            workingDir: File,
        ): List<String> {
            if (!request.chromiumSoftwareMode ||
                !EngineFingerprinter.isChromiumBasedEngine(request.engineId, workingDir)
            ) return emptyList()
            // Legacy Chromium games in this Wine runtime cannot start Chromium's helper sandboxes.
            return listOf("--no-sandbox", "--disable-gpu", "--disable-gpu-compositing", "--disable-gpu-sandbox")
        }

        /**
         * Converts a canonical host file path into a Wine DOS path (`D:\...` when under Android
         * external storage mapped to `dosdevices/d:`, otherwise `Z:\...`).
         */
        fun toWindowsDosPath(file: File, externalStorageRoot: File?): String {
            val filePath = file.absolutePath
            if (externalStorageRoot != null) {
                val extPath = externalStorageRoot.absolutePath.trimEnd('/')
                if (filePath == extPath) return "D:\\"
                if (filePath.startsWith("$extPath/")) {
                    val rel = filePath.substring(extPath.length + 1).replace('/', '\\')
                    return "D:\\$rel"
                }
            }
            val stripped = filePath.trimStart('/').replace('/', '\\')
            return "Z:\\$stripped"
        }

        internal fun prepareDxvkStateCachePath(imageFsRoot: File, extStorage: File?, logsDir: File): String? {
            val cacheDir = File(imageFsRoot, "usr/var/cache/dxvk")
            return runCatching {
                ArchiveExtractor.createDirectoriesNoFollow(imageFsRoot, cacheDir)
                check(Files.isWritable(cacheDir.toPath())) { "DXVK cache not writable: $cacheDir" }
                toWindowsDosPath(cacheDir, extStorage)
            }.onFailure {
                LauncherLogger.info(logsDir, "Renderer", "Skipping DXVK_STATE_CACHE_PATH: " + it.message)
            }.getOrNull()
        }

        internal fun findRegularFile(dir: File, exactName: String): File? {
            if (!Files.isDirectory(dir.toPath(), LinkOption.NOFOLLOW_LINKS)) return null
            return dir.walkTopDown()
                .onEnter { Files.isDirectory(it.toPath(), LinkOption.NOFOLLOW_LINKS) }
                .firstOrNull {
                    it.name.equals(exactName, ignoreCase = true) &&
                        Files.isRegularFile(it.toPath(), LinkOption.NOFOLLOW_LINKS)
                }
        }

        private fun releaseSessionSlot() {
            synchronized(sessionStateLock) {
                sessionActive = false
                activeSessionHolder.set(null)
                sessionStateLock.notifyAll()
            }
        }
    }

    fun prepareEnvironment(
        request: VnLaunchRequest,
        onStage: (String) -> Unit = {},
        sessionId: String = UUID.randomUUID().toString(),
    ): PreparedLaunchPlan {
        val logsDir = runtimeManager.getLogsDir()
        val t0 = System.currentTimeMillis()

        // 1. Validate canonical executable boundary & determine exact working directory
        val gameDirCanon = request.gameDir.canonicalFile
        val exeCanon = request.executableFile.canonicalFile
        require(gameDirCanon.isDirectory) { "游戏目录不存在：${request.gameDir.absolutePath}" }
        require(exeCanon.isFile) { "可执行文件不存在：${request.executableFile.absolutePath}" }
        if (exeCanon.path != gameDirCanon.path &&
            !exeCanon.path.startsWith(gameDirCanon.path + File.separator)
        ) {
            throw SecurityException("可执行文件越出所选游戏目录：${request.executableFile.name}")
        }
        val workingDir = exeCanon.parentFile?.takeIf { it.isDirectory } ?: gameDirCanon

        // 2. Validate Wine runtime with graceful auto-fallback when optional ARM64EC isn't installed
        val fallbackNotes = mutableListOf<String>()
        val arm64WineBin = File(runtimeManager.getWineRoot(true), "bin/wine")
        val useArm64Ec = if (request.wineRuntime == WineRuntimeMode.ARM64EC_FEX) {
            if (arm64WineBin.isFile) {
                true
            } else {
                fallbackNotes.add("ARM64EC_FEX -> WOW64_BOX64 (Proton ARM64EC not installed)")
                LauncherLogger.info(logsDir, "Fallback", "${request.gameTitle}: ARM64EC not installed, falling back to WOW64_BOX64")
                false
            }
        } else {
            false
        }
        val wineRoot = runtimeManager.getWineRoot(useArm64Ec)
        val wineBin = File(wineRoot, "bin/wine")
        require(wineBin.isFile) {
            "缺少 Proton x86_64 引擎二进制：${wineBin.absolutePath}"
        }
        val imageFsRoot = runtimeManager.getImageFsRoot()
        val box64Bin = File(imageFsRoot, "usr/bin/box64")
        if (!useArm64Ec) {
            require(box64Bin.isFile) { "缺少 Box64 转译器二进制：${box64Bin.absolutePath}" }
        }

        onStage("校验容器与 Wine 系统运行库…")
        // Self-healing bootstrap without redundant ZH_CN reg patch (we patch effectiveLocale once right below)
        runtimeManager.ensurePrefixBootstrappedBlocking(
            preferArm64Ec = useArm64Ec,
            patchDefaultLocale = false,
        )

        val prefixRoot = runtimeManager.getPrefixDir()
        val winePrefix = File(prefixRoot, ".wine").apply { mkdirs() }
        val driveC = File(winePrefix, "drive_c").apply { mkdirs() }
        val wineFontsDir = File(driveC, "windows/Fonts").apply { mkdirs() }
        val syswow64Dir = File(driveC, "windows/syswow64").apply { mkdirs() }
        val system32Dir = File(driveC, "windows/system32").apply { mkdirs() }
        val etcFontsDir = File(imageFsRoot, "usr/etc/fonts").apply { mkdirs() }
        val fontCacheDir = File(imageFsRoot, "usr/var/cache/fontconfig").apply { mkdirs() }
        val wrapperCacheDir = File(imageFsRoot, "usr/var/cache").apply { mkdirs() }

        // Ensure no leftover wineserver / explorer.exe from a previous crash holds old X11 sockets
        cleanupStaleWineProcesses(useArm64Ec, wineRoot, imageFsRoot, winePrefix, logsDir)
        clearStaleWineTmpSockets(File(imageFsRoot, "usr/tmp"))

        val effectiveLocale = CjkProfileGenerator.resolveEffectiveLocale(request.locale)

        // 3. Dynamic, package-independent fonts.conf & wrapper_icd.aarch64.json written via NOFOLLOW guard
        onStage("写入 CJK 字体映射与区域注册表…")
        val fontsConfFile = File(etcFontsDir, "fonts.conf")
        ArchiveExtractor.safeWriteTextNoFollow(
            rootDir = imageFsRoot,
            target = fontsConfFile,
            content = FontConfigGenerator.generateFontsConf(
                wineFontsDir = wineFontsDir.absolutePath,
                extraFontDirs = listOf(
                    File(imageFsRoot, "usr/share/fonts").absolutePath,
                ),
                cacheDir = fontCacheDir.absolutePath,
                locale = effectiveLocale,
            ),
        )
        val wrapperIcdFile = runtimeManager.writeDynamicVulkanWrapperIcd(imageFsRoot)

        // 4. Prepare registry patches; write once after resolving the renderer.
        //    - CJK Replacements + Codepages lock + SystemLink
        //    - Audio driver = alsa (matches our embedded ALSAServer)
        //    - Native Wine virtual desktop: write Desktop="Default" + Desktops\Default="<WxH>" when
        //      virtualDesktop=true, and cleanly DELETE both values when virtualDesktop=false (writing
        //      Desktop="" crashes wineserver with `get_desktop_window failed`).
        val userReg = File(winePrefix, "user.reg")
        val systemReg = File(winePrefix, "system.reg")
        ArchiveExtractor.assertNoSymlinkAncestors(prefixRoot, userReg)
        ArchiveExtractor.assertNoSymlinkAncestors(prefixRoot, systemReg)
        val safeResolution = request.resolution.takeIf { Regex("^\\d{3,4}x\\d{3,4}$").matches(it) } ?: "1280x720"
        val desktopPatches = if (request.virtualDesktop) {
            listOf(
                WineRegistryEntry("Software\\Wine\\Explorer", "Desktop", "Default"),
                WineRegistryEntry("Software\\Wine\\Explorer\\Desktops", "Default", safeResolution),
            )
        } else {
            listOf(
                WineRegistryEntry("Software\\Wine\\Explorer", "Desktop", "", RegValueType.DELETE),
                WineRegistryEntry("Software\\Wine\\Explorer\\Desktops", "Default", "", RegValueType.DELETE),
            )
        }
        val userRegPatches = CjkProfileGenerator.buildUserRegPatches(effectiveLocale) + listOf(
            WineRegistryEntry("Software\\Wine\\Drivers", "Audio", "alsa"),
        ) + desktopPatches

        // 5. Auto-fallback Vulkan driver & renderer if optional components aren't installed yet
        if (request.vulkanDriver == VulkanDriverMode.TURNIP) {
            fallbackNotes.add("VulkanDriver TURNIP -> SYSTEM")
            LauncherLogger.info(logsDir, "Fallback", "${request.gameTitle}: TURNIP not wired yet, falling back to SYSTEM Adreno driver")
        }

        // 6. Resolve/stage the renderer before writing the registry and environment overrides.
        var effectiveRenderer = request.renderer
        var stagedDxvk = DxvkStageSummary()
        var cncConfigStaged = false

        fun fallbackToWineD3d(reason: String) {
            effectiveRenderer = RendererBackend.WINED3D
            fallbackNotes.add("Renderer ${request.renderer} -> WINED3D ($reason)")
            LauncherLogger.info(logsDir, "Fallback", "${request.gameTitle}: $reason, falling back to WINED3D")
        }

        when (request.renderer) {
            RendererBackend.WINED3D -> Unit
            RendererBackend.CNC_DDRAW -> {
                val cncDir = File(runtimeManager.getComponentsDir(), "cnc-ddraw")
                val ddrawSrc = findRegularFile(cncDir, "ddraw.dll")
                if (ddrawSrc == null) {
                    fallbackToWineD3d("cnc-ddraw not installed")
                } else {
                    runtimeManager.restoreWineBuiltinDlls(useArm64Ec, RENDERER_OVERRIDE_DLLS)
                    ArchiveExtractor.safeCopyFileNoFollow(ddrawSrc, prefixRoot, File(syswow64Dir, "ddraw.dll"))
                    findRegularFile(cncDir, "ddraw.ini")?.let { source ->
                        ArchiveExtractor.safeCopyFileNoFollow(source, prefixRoot, File(syswow64Dir, "ddraw.ini"))
                        cncConfigStaged = true
                    }
                }
            }

            RendererBackend.DXVK_SAREK, RendererBackend.DXVK_MODERN -> {
                val dxvkId = if (request.renderer == RendererBackend.DXVK_SAREK) "dxvk-1.11.1-sarek" else "dxvk-2.4.1"
                val disabled = request.disabledHookDlls.mapTo(hashSetOf(), ::normalizedDllBase)
                if ("d3d11" in disabled || "dxgi" in disabled) {
                    fallbackToWineD3d("DXVK d3d11/dxgi pair disabled")
                } else {
                    // Files absent from this package must not leak from the previous renderer.
                    runtimeManager.restoreWineBuiltinDlls(useArm64Ec, RENDERER_OVERRIDE_DLLS)
                    stagedDxvk = tryStageDxvkComponent(dxvkId, prefixRoot, syswow64Dir, system32Dir)
                    LauncherLogger.info(
                        logsDir, "Renderer",
                        "$dxvkId staged system32=${stagedDxvk.stagedX64Dlls} syswow64=${stagedDxvk.stagedX32Dlls}",
                    )
                    if (!stagedDxvk.hasCompleteDxgiPair) fallbackToWineD3d("$dxvkId lacks a complete d3d11/dxgi pair")
                }
            }
        }
        if (effectiveRenderer == RendererBackend.WINED3D) {
            runtimeManager.restoreWineBuiltinDlls(useArm64Ec, RENDERER_OVERRIDE_DLLS)
        }

        val rendererOverrides = buildRendererDllOverrides(
            effectiveRenderer, stagedDxvk, request.hookDllCandidates,
            request.disabledHookDlls, request.videoSafeMode,
        )
        val tReg = System.currentTimeMillis()
        WineRegistryPatcher.patchFile(userReg, userRegPatches + rendererOverrides.registryPatches)
        WineRegistryPatcher.patchFile(systemReg, CjkProfileGenerator.buildSystemRegPatches(effectiveLocale))
        LauncherLogger.info(
            logsDir, "PrepareEnv",
            "Patched user.reg+system.reg (${effectiveLocale.unixLocale}, vd=${request.virtualDesktop}:$safeResolution, renderer=$effectiveRenderer) in ${System.currentTimeMillis() - tReg}ms",
        )
        val dllOverrides = rendererOverrides.wineDllOverrides

        val extStorage = runCatching { Environment.getExternalStorageDirectory()?.canonicalFile }.getOrNull()
        val env = linkedMapOf<String, String>()
        env["HOME"] = prefixRoot.absolutePath
        env["USER"] = "xuser"
        env["WINEPREFIX"] = winePrefix.absolutePath
        env["WINEARCH"] = "win64"
        env["WINEESYNC"] = "1"
        env["WINELOADER"] = wineBin.absolutePath
        env["WINESERVER"] = File(wineRoot, "bin/wineserver").absolutePath
        val wineNativeLibDir = if (useArm64Ec) "aarch64-windows" else "x86_64-windows"
        val wineUnixLibDir = if (useArm64Ec) "aarch64-unix" else "x86_64-unix"
        env["WINEDLLPATH"] = listOf(
            File(wineRoot, "lib/wine/$wineNativeLibDir").absolutePath,
            File(wineRoot, "lib/wine/i386-windows").absolutePath,
            File(wineRoot, "lib/wine/$wineUnixLibDir").absolutePath,
        ).joinToString(":")

        env["TMPDIR"] = File(imageFsRoot, "usr/tmp").apply { mkdirs() }.absolutePath
        env["PREFIX"] = File(imageFsRoot, "usr").absolutePath
        env["DISPLAY"] = ":0"
        env["PATH"] = "${File(wineRoot, "bin").absolutePath}:${File(imageFsRoot, "usr/bin").absolutePath}:/system/bin"
        env["LD_LIBRARY_PATH"] = "${File(imageFsRoot, "usr/lib").absolutePath}:/system/lib64"
        env["XDG_DATA_DIRS"] = File(imageFsRoot, "usr/share").absolutePath
        env["XDG_CONFIG_DIRS"] = File(imageFsRoot, "usr/etc/xdg").absolutePath
        env["FONTCONFIG_PATH"] = etcFontsDir.absolutePath
        env["FONTCONFIG_FILE"] = fontsConfFile.absolutePath

        // Graphics / Vulkan Wrapper / Mesa Zink OpenGL stack (aligned with Winlator-CMOD Bionic)
        env["VK_ICD_FILENAMES"] = wrapperIcdFile.absolutePath
        env["GALLIUM_DRIVER"] = "zink"
        env["VK_LAYER_PATH"] = "${File(imageFsRoot, "usr/share/vulkan/implicit_layer.d").absolutePath}:" +
            File(imageFsRoot, "usr/share/vulkan/explicit_layer.d").absolutePath
        env["WRAPPER_LAYER_PATH"] = File(imageFsRoot, "usr/lib").absolutePath
        env["WRAPPER_CACHE_PATH"] = wrapperCacheDir.absolutePath
        env["WRAPPER_VK_VERSION"] = "1.3.289"
        env["WRAPPER_RESOURCE_TYPE"] = "auto"
        env["WRAPPER_EMULATE_BCN"] = "3"
        env["WRAPPER_USE_BCN_CACHE"] = "0"
        env["WRAPPER_DISABLE_PLACED"] = "1"
        env["WRAPPER_DISABLE_PRESENT_WAIT"] = "1"
        env["MESA_VK_WSI_PRESENT_MODE"] = "fifo"
        if (effectiveRenderer == RendererBackend.DXVK_SAREK) {
            env["WRAPPER_NO_PATCH_OPCONSTCOMP"] = "1"
        }
        if (isDxvk(effectiveRenderer)) {
            val localProxies = workingDir.listFiles().orEmpty().filter {
                it.name.lowercase(Locale.ROOT) in DXVK_REQUIRED_DLLS && it.isFile
            }.joinToString { it.name }
            if (localProxies.isNotEmpty()) {
                LauncherLogger.info(
                    logsDir, "Renderer",
                    "Game-local d3d11/dxgi DLLs ($localProxies) may take precedence over the staged d3d11/dxgi pair; files left unchanged",
                )
            }
            prepareDxvkStateCachePath(imageFsRoot, extStorage, logsDir)?.let { env["DXVK_STATE_CACHE_PATH"] = it }
            env["DXVK_LOG_LEVEL"] = if (request.verboseDiagnostics) "info" else "warn"
        }
        if (cncConfigStaged) {
            env["CNC_DDRAW_CONFIG_FILE"] = "C:\\windows\\syswow64\\ddraw.ini"
        }

        // TLS / Network / X11 / Media / Audio (aligned with Winlator-CMOD Bionic Proton 10.0-4)
        env["OPENSSL_CONF"] = File(imageFsRoot, "usr/etc/tls/openssl.cnf").absolutePath
        env["SSL_CERT_FILE"] = File(imageFsRoot, "usr/etc/tls/cert.pem").absolutePath
        env["SSL_CERT_DIR"] = File(imageFsRoot, "usr/etc/tls/certs").absolutePath
        env["ANDROID_RESOLV_DNS"] = "8.8.4.4"
        env["GST_PLUGIN_PATH"] = File(imageFsRoot, "usr/lib/gstreamer-1.0").absolutePath
        env["GST_PLUGIN_FEATURE_RANK"] = "ximagesink:3000"
        env["WINE_X11FORCEGLX"] = "1"
        env["WINE_GST_NO_GL"] = "1"
        env["WINE_NO_DUPLICATE_EXPLORER"] = "1"
        env["WINE_DISABLE_FULLSCREEN_HACK"] = "1"
        env["WINE_NEW_NDIS"] = "1"
        env["SteamGameId"] = "0"
        env["PROTON_AUDIO_CONVERT"] = "0"
        env["PROTON_VIDEO_CONVERT"] = "0"
        env["PROTON_DEMUX"] = "0"
        env["ANDROID_SYSVSHM_SERVER"] = File(imageFsRoot, UnixSocketConfig.SYSVSHM_SERVER_PATH).absolutePath
        env["ANDROID_ALSA_SERVER"] = File(imageFsRoot, UnixSocketConfig.ALSA_SERVER_PATH).absolutePath
        env["ANDROID_ASERVER_USE_SHM"] = "true"
        env["ALSA_CONFIG_PATH"] = "${File(imageFsRoot, "usr/share/alsa/alsa.conf").absolutePath}:" +
            File(imageFsRoot, "usr/etc/alsa/conf.d/android_aserver.conf").absolutePath
        env["ALSA_PLUGIN_DIR"] = File(imageFsRoot, "usr/lib/alsa-lib").absolutePath

        if (request.verboseDiagnostics) {
            // Balanced X-Ray diagnostics: keep all error channels + X11/WGL/D3D/Vulkan/loaddll/media/font
            // while omitting ultra-spammy `warn+module` (1000+ Unity AOT probes) and `BOX64_LOG=1` (40 lines/spawn)
            // that previously added several seconds of boot latency.
            env["WINEDEBUG"] = "err+all,warn+x11drv,warn+wgl,warn+d3d,warn+vulkan,trace+loaddll,warn+dshow,warn+quartz,warn+font,fixme-all"
            val shortId = sessionId.take(8).replace(Regex("[^a-zA-Z0-9_-]"), "_")
            val wrapperLogFile = File(logsDir, "vulkan_wrapper_$shortId.log")
            env["WRAPPER_LOG_LEVEL"] = "info"
            env["WRAPPER_LOG_FILE"] = wrapperLogFile.absolutePath
            env["MESA_DEBUG"] = "1"
            env["LIBGL_DEBUG"] = "verbose"
            env["BOX64_LOG"] = "0"
            env["BOX64_DYNAREC_MISSING"] = "1"
        } else {
            env["WINEDEBUG"] = "err+module,err+dshow,err+seh,fixme-all"
        }
        if (fallbackNotes.isNotEmpty()) {
            env["SHIORIBOX_FALLBACKS"] = fallbackNotes.joinToString("; ")
        }

        // Locale variables for libvnlocale.so + Wine ntdll
        env.putAll(CjkProfileGenerator.buildLocaleEnvVars(effectiveLocale))

        if (dllOverrides.isNotBlank()) {
            env["WINEDLLOVERRIDES"] = dllOverrides
        }

        // LD_PRELOAD: libvnlocale.so (fixes Bionic C.UTF-8 trap for BOTH Box64 and ARM64EC)
        val preloads = mutableListOf<String>()
        val vnLocaleSo = File(appContext.applicationInfo.nativeLibraryDir, "libvnlocale.so")
        if (vnLocaleSo.isFile) preloads.add(vnLocaleSo.absolutePath)
        val sysvShmSo = File(imageFsRoot, "usr/lib/libandroid-sysvshm.so")
        if (sysvShmSo.isFile) preloads.add(sysvShmSo.absolutePath)
        if (preloads.isNotEmpty()) {
            env["LD_PRELOAD"] = preloads.joinToString(":")
        }

        // Box64 AVG-stability tuned presets (aligned with Winlator-CMOD Bionic defaults)
        env["BOX64_DYNAREC"] = "1"
        env["BOX64_NOBANNER"] = "1"
        env["BOX64_NORCFILES"] = "1"
        env["BOX64_X11GLX"] = "1"
        env["BOX64_AVX"] = "0"
        env["BOX64_UNITYPLAYER"] = "1"
        env["BOX64_MMAP32"] = "0"
        env["BOX64_DYNAREC_FORWARD"] = "128"
        when (request.translatorPreset) {
            TranslatorPreset.CONSERVATIVE -> {
                env["BOX64_DYNAREC_SAFEFLAGS"] = "2"
                env["BOX64_DYNAREC_STRONGMEM"] = "2"
                env["BOX64_DYNAREC_BIGBLOCK"] = "0"
                env["BOX64_DYNAREC_FASTNAN"] = "0"
                env["BOX64_DYNAREC_FASTROUND"] = "0"
                env["BOX64_DYNAREC_X87DOUBLE"] = "1"
                env["BOX64_DYNAREC_CALLRET"] = "0"
                env["BOX64_DYNAREC_WAIT"] = "0"
            }

            TranslatorPreset.COMPATIBILITY -> {
                env["BOX64_DYNAREC_SAFEFLAGS"] = "2"
                env["BOX64_DYNAREC_STRONGMEM"] = "1"
                env["BOX64_DYNAREC_BIGBLOCK"] = "0"
                env["BOX64_DYNAREC_FASTNAN"] = "0"
                env["BOX64_DYNAREC_FASTROUND"] = "0"
                env["BOX64_DYNAREC_X87DOUBLE"] = "1"
                env["BOX64_DYNAREC_CALLRET"] = "0"
                env["BOX64_DYNAREC_WAIT"] = "1"
            }

            TranslatorPreset.PERFORMANCE -> {
                env["BOX64_DYNAREC_SAFEFLAGS"] = "1"
                env["BOX64_DYNAREC_STRONGMEM"] = "0"
                env["BOX64_DYNAREC_BIGBLOCK"] = "2"
                env["BOX64_DYNAREC_FASTNAN"] = "1"
                env["BOX64_DYNAREC_FASTROUND"] = "1"
                env["BOX64_DYNAREC_X87DOUBLE"] = "0"
                env["BOX64_DYNAREC_CALLRET"] = "1"
                env["BOX64_DYNAREC_WAIT"] = "1"
            }
        }

        // Assemble command: invoke `box64 wine <WindowsDOSPath>` directly.
        // Virtual desktop is driven via HKCU\Software\Wine\Explorer\Desktops so Wine spawns the
        // virtual desktop automatically while preserving the game's real exit code (never silently
        // failing inside `explorer.exe /desktop=... /storage/...` POSIX-path parsing!).
        val windowsExePath = toWindowsDosPath(exeCanon, extStorage)
        val cmd = mutableListOf<String>()
        if (!useArm64Ec) {
            cmd.add(box64Bin.absolutePath)
        }
        cmd.add(wineBin.absolutePath)
        cmd.add(windowsExePath)
        val chromiumFlags = chromiumSoftwareLaunchArgs(request, workingDir)
        if (chromiumFlags.isNotEmpty()) {
            cmd.addAll(chromiumFlags)
            env["SHIORIBOX_CHROMIUM_SW"] = "1"
            LauncherLogger.info(logsDir, "Renderer", "Enabled Chromium software compositor for ${request.gameTitle}")
        }

        LauncherLogger.info(
            logsDir,
            "PrepareEnv",
            "Prepared launch in ${System.currentTimeMillis() - t0}ms (renderer=$effectiveRenderer, useArm64Ec=$useArm64Ec, preset=${request.translatorPreset}, verbose=${request.verboseDiagnostics})",
        )

        return PreparedLaunchPlan(
            command = cmd,
            workingDir = workingDir,
            environment = env,
            effectiveLocale = effectiveLocale,
            wineDllOverrides = dllOverrides,
            fontsConfPath = fontsConfFile,
        )
    }

    fun startSession(
        request: VnLaunchRequest,
        surfaceHost: VnDisplaySurfaceHost,
        onLogLine: (String) -> Unit,
        onFinished: (VnSessionOutcome) -> Unit,
        onStage: (String) -> Unit = {},
    ): ActiveVnSession {
        val logsDir = runtimeManager.getLogsDir()

        // Acquire single-session slot: if a previous session is still active or winding down,
        // proactively stop it and await clean teardown up to 4s instead of immediately rejecting!
        acquireSessionSlotOrThrow(logsDir, onStage)

        var xConnector: XConnectorEpoll? = null
        var shmConnector: XConnectorEpoll? = null
        var alsaConnector: XConnectorEpoll? = null
        var sysVSharedMemory: SysVSharedMemory? = null
        var surfaceAttached = false
        var startedProcess: Process? = null
        val useArm64Ec = request.wineRuntime == WineRuntimeMode.ARM64EC_FEX &&
            File(runtimeManager.getWineRoot(true), "bin/wine").isFile
        val wineRoot = runtimeManager.getWineRoot(useArm64Ec)
        val imageFsRootFile = runtimeManager.getImageFsRoot()
        val winePrefixDir = File(runtimeManager.getPrefixDir(), ".wine")

        fun rollbackAllResources() {
            startedProcess?.let { proc ->
                terminateProcessBounded(proc)
            }
            cleanupStaleWineProcesses(useArm64Ec, wineRoot, imageFsRootFile, winePrefixDir, logsDir)
            if (surfaceAttached) {
                runCatching { surfaceHost.attachXServer(null) }
                surfaceAttached = false
            }
            // Stop X11 consumer BEFORE deleting SysVSHM segments so XServer never reads unmapped SHM
            runCatching { alsaConnector?.stop() }
            val xStopped = runCatching { xConnector?.stop() ?: true }.getOrDefault(false)
            val shmStopped = runCatching { shmConnector?.stop() ?: true }.getOrDefault(false)
            if (xStopped && shmStopped) {
                runCatching { sysVSharedMemory?.deleteAllAfterConsumersStopped() }
                releaseSessionSlot()
            } else {
                val xc = xConnector
                val sc = shmConnector
                val shm = sysVSharedMemory
                Thread({
                    val xDone = runCatching { xc?.awaitStop(3_000L) ?: true }.getOrDefault(false)
                    val shmDone = runCatching { sc?.awaitStop(3_000L) ?: true }.getOrDefault(false)
                    if (xDone && shmDone) {
                        runCatching { shm?.deleteAllAfterConsumersStopped() }
                        releaseSessionSlot()
                    } else {
                        LauncherLogger.error(
                            logsDir,
                            "Cleanup",
                            "Deferred reap timed out (xDone=$xDone, shmDone=$shmDone); keeping SHM mapped until connectors stop",
                        )
                        // Retry briefly before releasing slot; avoid unmapping live SHM under active consumer threads
                        val xRetry = xDone || runCatching { xc?.awaitStop(4_000L) ?: true }.getOrDefault(false)
                        val shmRetry = shmDone || runCatching { sc?.awaitStop(4_000L) ?: true }.getOrDefault(false)
                        if (xRetry && shmRetry) {
                            runCatching { shm?.deleteAllAfterConsumersStopped() }
                        }
                        releaseSessionSlot()
                    }
                }, "shioribox-deferred-reap").apply { isDaemon = true }.start()
            }
        }

        val sessionId = UUID.randomUUID().toString()
        val plan: PreparedLaunchPlan
        val xServer: XServer
        val logFile: File
        val startedAtMs: Long

        try {
            onStage("校验黄金运行底座…")
            val status = runtimeManager.getStatus()
            require(status.missingRequiredIds.isEmpty() && status.wineBinaryPath != null) {
                "黄金运行底座尚未就绪（缺少：${status.missingRequiredIds.joinToString(", ")}）"
            }

            plan = prepareEnvironment(request, onStage, sessionId)
            val imageFsRoot = imageFsRootFile.absolutePath

            onStage("启动 X11 显示与音频服务…")
            val shortSessionId = sessionId.take(8)
            XServerTelemetry.startSession(
                File(logsDir, XServerTelemetry.fileNameForSession(shortSessionId)),
                shortSessionId,
                request.gameTitle,
            )
            val screenInfo = runCatching { ScreenInfo(request.resolution) }.getOrDefault(ScreenInfo(1280, 720))
            xServer = XServer(screenInfo)
            XServerTelemetry.log("Init", "ScreenInfo=${screenInfo.width}x${screenInfo.height} vd=${request.virtualDesktop}")

            xConnector = XConnectorEpoll(
                UnixSocketConfig.createSocket(imageFsRoot, UnixSocketConfig.XSERVER_PATH),
                XClientConnectionHandler(xServer),
                XClientRequestHandler(),
            ).apply {
                initialInputBufferCapacity = 262_144
                isCanReceiveAncillaryMessages = true
                start()
            }

            sysVSharedMemory = SysVSharedMemory()
            shmConnector = XConnectorEpoll(
                UnixSocketConfig.createSocket(imageFsRoot, UnixSocketConfig.SYSVSHM_SERVER_PATH),
                SysVSHMConnectionHandler(sysVSharedMemory),
                SysVSHMRequestHandler(),
            ).apply {
                start()
            }
            xServer.setSHMSegmentManager(SHMSegmentManager(sysVSharedMemory))

            alsaConnector = XConnectorEpoll(
                UnixSocketConfig.createSocket(imageFsRoot, UnixSocketConfig.ALSA_SERVER_PATH),
                ALSAClientConnectionHandler(),
                ALSARequestHandler(),
            ).apply {
                isMultithreadedClients = true
                start()
            }

            surfaceHost.attachXServer(xServer)
            surfaceAttached = true

            DiagnosticBundleBuilder.enforceLogQuota(logsDir)
            logFile = File(logsDir, "session_${sessionId.take(8)}.log")
            startedAtMs = System.currentTimeMillis()

            val isEvb = PeInspector.isEnigmaVirtualBox(request.executableFile.canonicalFile)
            if (isEvb) {
                LauncherLogger.info(
                    logsDir,
                    "Launch",
                    "Detected Enigma Virtual Box section in ${request.executableFile.name}; may hang under Wine WoW64",
                )
                onStage("检测到 Enigma 单文件封包（WoW64 下可能黑屏，建议用原版主程序或 evbunpack 解包）…")
            } else {
                onStage("正在拉起 Wine 与《${request.gameTitle}》…")
            }
            val pb = ProcessBuilder(plan.command)
                .directory(plan.workingDir)
                .redirectErrorStream(true)
            pb.environment().putAll(plan.environment)

            startedProcess = pb.start()
            LauncherLogger.info(
                logsDir,
                "Launch",
                "Started session ${sessionId.take(8)} (${request.gameTitle}) cmd=${plan.command.firstOrNull()} -> ${plan.command.lastOrNull { !it.startsWith("--") }}",
            )
        } catch (t: Throwable) {
            LauncherLogger.error(logsDir, "Launch", "startSession failed for ${request.gameTitle}: ${t.message}", t)
            rollbackAllResources()
            throw t
        }

        val process = startedProcess!!
        val shortId = sessionId.take(8)
        val stopped = AtomicBoolean(false)
        // Single atomic terminal state eliminates race between natural crash exit and late onDestroy() stopGracefully().
        val terminalReason = AtomicReference<String?>(null)
        val logSnippet = StringBuilder()
        val mouseTap = SessionTap()
        val keyTap = SessionTap()

        fun cleanupServicesOnce() {
            if (!stopped.compareAndSet(false, true)) return
            runCatching { mouseTap.close() }
            runCatching { keyTap.close() }
            rollbackAllResources()
        }

        val healthLine = "# Health: kernel32=${File(winePrefixDir, "drive_c/windows/system32/kernel32.dll").exists()} " +
            "wow64=${File(winePrefixDir, "drive_c/windows/system32/wow64.dll").exists()} " +
            "syswow64K32=${File(winePrefixDir, "drive_c/windows/syswow64/kernel32.dll").exists()} " +
            "sys32Dxgi=${describeDll(File(winePrefixDir, "drive_c/windows/system32/dxgi.dll"))} " +
            "sys32D3d11=${describeDll(File(winePrefixDir, "drive_c/windows/system32/d3d11.dll"))} " +
            "sys32D3d9=${describeDll(File(winePrefixDir, "drive_c/windows/system32/d3d9.dll"))} " +
            "syswowDxgi=${describeDll(File(winePrefixDir, "drive_c/windows/syswow64/dxgi.dll"))} " +
            "syswowD3d11=${describeDll(File(winePrefixDir, "drive_c/windows/syswow64/d3d11.dll"))} " +
            "libGL=${File(imageFsRootFile, "usr/lib/libGL.so.1.5.0").isFile} " +
            "vkWrapper=${File(imageFsRootFile, "usr/lib/libvulkan_wrapper.so").isFile}"

        val monitorThread = Thread({
            var exitCode = -1
            try {
                logFile.bufferedWriter().use { writer ->
                    writer.write("# ShioriBox Session $sessionId | ${request.gameTitle}\n")
                    writer.write("# Command=${plan.command.joinToString(" ")}\n")
                    writer.write("# WorkDir=${plan.workingDir.absolutePath}\n")
                    writer.write("# Locale=${plan.effectiveLocale.unixLocale} Overrides=${plan.wineDllOverrides}\n")
                    writer.write("$healthLine\n")
                    if (request.verboseDiagnostics) {
                        writer.write("# --- Environment (${plan.environment.size} vars) ---\n")
                        plan.environment.toSortedMap().forEach { (k, v) ->
                            writer.write("# ENV $k=$v\n")
                        }
                        val dirListing = runCatching {
                            plan.workingDir.listFiles()
                                ?.sortedBy { it.name.lowercase() }
                                ?.take(60)
                                ?.joinToString(", ") { f ->
                                    if (f.isDirectory) "${f.name}/" else "${f.name}(${f.length()}B)"
                                }
                                .orEmpty()
                        }.getOrDefault("")
                        writer.write("# --- WorkDir Files ---\n# $dirListing\n")
                        writer.write("# --- Process Output ---\n")
                    }
                    // Flush header immediately so diagnostic bundles NEVER miss a launched session
                    writer.flush()

                    val lineTimeFmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.ROOT)
                    var lastFlushMs = System.currentTimeMillis()
                    var linesSinceFlush = 0
                    BufferedReader(InputStreamReader(process.inputStream)).use { reader ->
                        while (true) {
                            val line = reader.readLine() ?: break
                            val nowMs = System.currentTimeMillis()
                            val ts = lineTimeFmt.format(Date(nowMs))
                            writer.write("[")
                            writer.write(ts)
                            writer.write("] ")
                            writer.write(line)
                            writer.newLine()
                            linesSinceFlush++
                            val urgent = line.contains(":err:") ||
                                line.contains("DXVK", ignoreCase = true) ||
                                line.contains("Vulkan", ignoreCase = true)
                            if (urgent || linesSinceFlush >= 16 || nowMs - lastFlushMs >= 250L) {
                                writer.flush()
                                lastFlushMs = nowMs
                                linesSinceFlush = 0
                            }
                            if (logSnippet.length < 65_536) {
                                logSnippet.append(line).append('\n')
                            }
                            onLogLine(line)
                        }
                    }
                    LauncherLogger.info(logsDir, "Monitor", "Session $shortId stdout EOF (alive=${process.isAlive})")
                }
            } catch (t: Throwable) {
                if (!stopped.get() && terminalReason.get() == null) {
                    logSnippet.append("ShioriBox launcher error: ").append(t.message).append('\n')
                    LauncherLogger.error(logsDir, "Monitor", "Session $shortId stream error: ${t.message}", t)
                } else {
                    LauncherLogger.info(
                        logsDir,
                        "Monitor",
                        "Session $shortId stream closed after stop (reason=${terminalReason.get() ?: "STOPPED"})",
                    )
                }
            } finally {
                // Claim PROCESS_EXITED atomically first so any late teardown call cannot rewrite a natural crash into a user stop.
                terminalReason.compareAndSet(null, "PROCESS_EXITED")
                val finalReason = terminalReason.get() ?: "PROCESS_EXITED"
                val userStopped = finalReason != "PROCESS_EXITED"

                exitCode = runCatching {
                    val exitedInTime = process.waitFor(2, TimeUnit.SECONDS)
                    if (!exitedInTime) {
                        LauncherLogger.info(
                            logsDir,
                            "Monitor",
                            "Session $shortId still alive 2s after EOF (reason=$finalReason); escalating termination",
                        )
                        terminateProcessBounded(process, logsDir, "monitor-eof-timeout:$shortId")
                    }
                    process.exitValue()
                }.getOrDefault(-1)

                val durationMs = (System.currentTimeMillis() - startedAtMs).coerceAtLeast(0L)
                LauncherLogger.info(
                    logsDir,
                    "Monitor",
                    "Session $shortId ended: exitCode=$exitCode durationMs=$durationMs stopReason=$finalReason userStopped=$userStopped",
                )
                XServerTelemetry.logForSession(
                    shortId,
                    "Session",
                    "Ended session=$shortId exitCode=$exitCode durationMs=$durationMs stopReason=$finalReason userStopped=$userStopped",
                )
                runCatching {
                    logFile.appendText("# --- Session Ended: stopReason=$finalReason userStopped=$userStopped exitCode=$exitCode durationMs=$durationMs ---\n")
                }
                cleanupServicesOnce()

                val findings = CrashDoctorEngine.diagnose(
                    logText = logSnippet.toString(),
                    context = CrashContext(
                        exitCode = exitCode,
                        runDurationMs = durationMs,
                        activeLocale = plan.effectiveLocale,
                        wineRuntime = request.wineRuntime,
                        renderer = request.renderer,
                        videoSafeMode = request.videoSafeMode,
                        detectedDisabledHookDlls = request.disabledHookDlls.toList(),
                        terminatedByUser = userStopped,
                    ),
                )
                onFinished(
                    VnSessionOutcome(
                        sessionId = sessionId,
                        exitCode = exitCode,
                        durationMs = durationMs,
                        logFile = logFile.takeIf { it.isFile },
                        rawLogSnippet = logSnippet.toString(),
                        findings = findings,
                    ),
                )
            }
        }, "shioribox-proc-${sessionId.take(6)}").apply { isDaemon = true }
        val activeSession = object : ActiveVnSession {
            override val sessionId: String = sessionId

            override fun sendMouseClick(x: Int, y: Int, rightButton: Boolean) {
                val btn = if (rightButton) Pointer.Button.BUTTON_RIGHT else Pointer.Button.BUTTON_LEFT
                mouseTap.start(
                    press = {
                        xServer.injectPointerMove(x, y)
                        xServer.injectPointerButtonPress(btn)
                    },
                    release = { xServer.injectPointerButtonRelease(btn) },
                )
            }

            override fun sendMouseScroll(up: Boolean) {
                val btn = if (up) Pointer.Button.BUTTON_SCROLL_UP else Pointer.Button.BUTTON_SCROLL_DOWN
                xServer.injectPointerButtonPress(btn)
                xServer.injectPointerButtonRelease(btn)
            }

            override fun setCtrlHeld(held: Boolean) {
                if (held) xServer.injectKeyPress(XKeycode.KEY_CTRL_L)
                else xServer.injectKeyRelease(XKeycode.KEY_CTRL_L)
            }

            override fun sendKeyTap(xKeySym: Int) {
                val keycode = when (xKeySym) {
                    android.view.KeyEvent.KEYCODE_SPACE -> XKeycode.KEY_SPACE
                    android.view.KeyEvent.KEYCODE_ENTER -> XKeycode.KEY_ENTER
                    android.view.KeyEvent.KEYCODE_ESCAPE -> XKeycode.KEY_ESC
                    else -> XKeycode.KEY_SPACE
                }
                keyTap.start(
                    press = { xServer.injectKeyPress(keycode) },
                    release = { xServer.injectKeyRelease(keycode) },
                )
            }

            override fun stopGracefully(reason: String) {
                terminalReason.compareAndSet(null, reason)
                runCatching { mouseTap.close() }
                runCatching { keyTap.close() }
                LauncherLogger.info(logsDir, "Session", "stopGracefully session=$shortId reason=$reason")
                XServerTelemetry.logForSession(shortId, "Session", "stopGracefully session=$shortId reason=$reason")
                terminateProcessBounded(process, logsDir, "stopGracefully:$reason:$shortId")
                cleanupServicesOnce()
            }
        }
        activeSessionHolder.set(activeSession)
        monitorThread.start()
        return activeSession
    }

    private fun acquireSessionSlotOrThrow(logsDir: File, onStage: (String) -> Unit) {
        val existingToStop: ActiveVnSession? = synchronized(sessionStateLock) {
            if (!sessionActive) {
                sessionActive = true
                return
            }
            activeSessionHolder.get()
        }

        if (existingToStop != null) {
            onStage("正在关闭上一场游戏会话…")
            LauncherLogger.info(logsDir, "Session", "Stopping previous session ${existingToStop.sessionId.take(8)} before new launch")
            Thread({ runCatching { existingToStop.stopGracefully("PRE_STOP_NEW_SESSION") } }, "shioribox-pre-stop").apply { isDaemon = true }.start()
        } else {
            onStage("等待上一场会话清理完成…")
        }

        val deadline = System.currentTimeMillis() + SESSION_ACQUIRE_TIMEOUT_MS
        synchronized(sessionStateLock) {
            while (sessionActive) {
                val remaining = deadline - System.currentTimeMillis()
                if (remaining <= 0L) {
                    LauncherLogger.error(logsDir, "Session", "Timed out waiting for previous session to exit")
                    error("上一场游戏会话仍在释放资源，请稍候 2 秒后再试")
                }
                runCatching { sessionStateLock.wait(remaining) }
            }
            sessionActive = true
        }
    }

    private fun terminateProcessBounded(
        process: Process,
        logsDir: File? = null,
        caller: String = "rollback",
    ) {
        runCatching {
            if (process.isAlive) {
                logsDir?.let { LauncherLogger.info(it, "Terminate", "Sending SIGTERM ($caller)") }
                process.destroy()
                if (!process.waitFor(1000, TimeUnit.MILLISECONDS)) {
                    logsDir?.let { LauncherLogger.info(it, "Terminate", "SIGTERM timed out after 1000ms; escalating to SIGKILL ($caller)") }
                    process.destroyForcibly()
                    process.waitFor(600, TimeUnit.MILLISECONDS)
                }
            }
        }
    }

    /**
     * Stops stray `wineserver` / `wine` / `box64` child processes belonging exclusively to our app's
     * UID and runtime paths so zombie background Wine daemons never hijack X11 sockets or lock the prefix.
     */
    private fun cleanupStaleWineProcesses(
        useArm64Ec: Boolean,
        wineRoot: File,
        imageFsRoot: File,
        winePrefix: File,
        logsDir: File,
    ) {
        runCatching {
            val wineserverBin = File(wineRoot, "bin/wineserver")
            val box64Bin = File(imageFsRoot, "usr/bin/box64")
            if (wineserverBin.isFile && (useArm64Ec || box64Bin.isFile)) {
                val cmd = if (useArm64Ec) {
                    listOf(wineserverBin.absolutePath, "-k")
                } else {
                    listOf(box64Bin.absolutePath, wineserverBin.absolutePath, "-k")
                }
                val pb = ProcessBuilder(cmd).redirectErrorStream(true)
                val env = pb.environment()
                env["WINEPREFIX"] = winePrefix.absolutePath
                env["TMPDIR"] = File(imageFsRoot, "usr/tmp").apply { mkdirs() }.absolutePath
                env["LD_LIBRARY_PATH"] = "${File(imageFsRoot, "usr/lib").absolutePath}:/system/lib64"
                env["BOX64_NOBANNER"] = "1"
                env["BOX64_NORCFILES"] = "1"
                val proc = pb.start()
                if (!proc.waitFor(700, TimeUnit.MILLISECONDS)) {
                    proc.destroyForcibly()
                }
            }
        }

        runCatching {
            val myPid = AndroidProcess.myPid()
            val myUid = AndroidProcess.myUid()
            val imageFsPath = imageFsRoot.absolutePath
            val procDir = File("/proc")
            val pids = procDir.list { _, name -> name.all(Char::isDigit) } ?: return
            val targetPids = mutableListOf<Int>()
            for (pidStr in pids) {
                val pid = pidStr.toIntOrNull() ?: continue
                if (pid == myPid || pid <= 1) continue
                val pidDir = File(procDir, pidStr)
                val ownerUid = runCatching { android.system.Os.stat(pidDir.absolutePath).st_uid }.getOrNull()
                if (ownerUid != null && ownerUid != myUid) continue
                val cmdline = runCatching {
                    File(pidDir, "cmdline").readBytes().toString(Charsets.UTF_8)
                }.getOrNull() ?: continue
                if (cmdline.contains(imageFsPath) ||
                    cmdline.contains("wineserver") ||
                    cmdline.contains("wine-preloader") ||
                    cmdline.contains("/box64") ||
                    cmdline.contains(".exe", ignoreCase = true)
                ) {
                    targetPids.add(pid)
                }
            }
            if (targetPids.isNotEmpty()) {
                targetPids.forEach { pid -> runCatching { AndroidProcess.sendSignal(pid, 15) } } // SIGTERM
                Thread.sleep(150)
                targetPids.forEach { pid ->
                    if (File(procDir, pid.toString()).exists()) {
                        runCatching { AndroidProcess.sendSignal(pid, 9) } // SIGKILL
                    }
                }
                LauncherLogger.info(logsDir, "Cleanup", "Terminated ${targetPids.size} stray Wine/Box64 process(es)")
            }
        }
    }

    private fun clearStaleWineTmpSockets(tmpDir: File) {
        if (!tmpDir.isDirectory) return
        runCatching {
            tmpDir.listFiles()?.forEach { entry ->
                val name = entry.name
                if (name.startsWith(".wine-") || name.startsWith("wine-")) {
                    ArchiveExtractor.deleteRecursivelyNoFollow(entry)
                }
            }
        }
    }

    private fun tryStageDxvkComponent(
        dxvkId: String,
        prefixRoot: File,
        syswow64Dir: File,
        system32Dir: File,
    ): DxvkStageSummary = stageDxvkFromDirectory(
        File(runtimeManager.getComponentsDir(), "dxvk/$dxvkId"), prefixRoot, syswow64Dir, system32Dir,
    )

    private fun describeDll(file: File): String =
        "(exists=${file.exists()},size=${file.length()},symlink=${Files.isSymbolicLink(file.toPath())})"

    private class SessionTap {
        private var heldRelease: Runnable? = null
        private var future: ScheduledFuture<*>? = null
        private var closed = false

        @Synchronized
        fun start(press: () -> Unit, release: () -> Unit) {
            if (closed) return
            releaseHeld()
            press()
            val callback = Runnable { release() }
            heldRelease = callback
            future = sessionTapExecutor.schedule({
                synchronized(this) {
                    if (heldRelease === callback) releaseHeld()
                }
            }, SESSION_TAP_HOLD_MS, TimeUnit.MILLISECONDS)
        }

        @Synchronized
        fun close() {
            closed = true
            releaseHeld()
        }

        private fun releaseHeld() {
            future?.cancel(false)
            future = null
            val release = heldRelease
            heldRelease = null
            release?.run()
        }
    }
}
