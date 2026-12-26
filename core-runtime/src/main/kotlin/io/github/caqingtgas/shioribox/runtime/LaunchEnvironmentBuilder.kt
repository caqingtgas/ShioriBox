package io.github.caqingtgas.shioribox.runtime

import android.os.Build
import android.os.Environment
import com.winlator.cmod.xconnector.UnixSocketConfig
import io.github.caqingtgas.shioribox.core.engine.AdrenoPresetRouter
import io.github.caqingtgas.shioribox.core.engine.EngineFingerprinter
import io.github.caqingtgas.shioribox.core.locale.CjkProfileGenerator
import io.github.caqingtgas.shioribox.core.locale.RegValueType
import io.github.caqingtgas.shioribox.core.locale.WineRegistryEntry
import io.github.caqingtgas.shioribox.core.locale.WineRegistryPatcher
import io.github.caqingtgas.shioribox.core.model.AdrenoGeneration
import io.github.caqingtgas.shioribox.core.model.GameLocale
import io.github.caqingtgas.shioribox.core.model.PeArchitecture
import io.github.caqingtgas.shioribox.core.model.RendererBackend
import io.github.caqingtgas.shioribox.core.model.TranslatorPreset
import io.github.caqingtgas.shioribox.core.model.VulkanDriverMode
import io.github.caqingtgas.shioribox.core.model.WineRuntimeMode
import io.github.caqingtgas.shioribox.core.rules.HotfixLaunchEnvPolicy
import io.github.caqingtgas.shioribox.core.rules.HotfixRulesConstants
import io.github.caqingtgas.shioribox.core.rules.HotfixRulesHolder
import io.github.caqingtgas.shioribox.core.rules.HotfixRulesVerifier
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.Locale

internal data class PreparedRuntimeLaunch(
    val plan: PreparedLaunchPlan,
    val signature: WarmServerSignature,
    val safeResolution: String,
    val reusedIdentity: WineProcessIdentity?,
    val windowsExePath: String,
    val box64NoDynarecHeader: String? = null,
    val unsetEnv: Set<String> = emptySet(),
    val storageMode: String = "OTHER(Z:)",
)

/** Builds one immutable launch plan. The same effective renderer and driver feed staging, Wine and logs. */
internal class LaunchEnvironmentBuilder(
    private val runtimeManager: ShioriRuntimeManager,
    private val container: WineContainer,
    private val request: VnLaunchRequest,
    private val sessionId: String,
    private val onStage: (String) -> Unit,
    private val coldScope: WineProcessScope = WineProcessScope(container),
) {
    private val files = runtimeManager.files
    private val logsDir = files.getLogsDir()
    private val activeHotfix = HotfixRulesHolder.current()
    private val imageFsRoot = container.imageFsRoot
    private val prefixRoot = container.prefixRoot
    private val winePrefix = container.winePrefix
    private val wineRoot = container.wineRoot
    private val wineBin = container.wineBin
    private val box64Bin = container.box64Bin
    private val useArm64Ec = container.useArm64Ec
    private val runtime = if (useArm64Ec) WineRuntimeMode.ARM64EC_FEX else WineRuntimeMode.WOW64_BOX64
    private val userReg = File(winePrefix, "user.reg")
    private val systemReg = File(winePrefix, "system.reg")
    private val gameDirCanon = request.gameDir.canonicalFile
    private val exeCanon = request.executableFile.canonicalFile
    private val workingDir = exeCanon.parentFile?.takeIf { it.isDirectory } ?: gameDirCanon
    private val cdRomDir = gameDirCanon.takeIf { request.mountVirtualCdRom }
    private val effectiveLocale = CjkProfileGenerator.resolveEffectiveLocale(request.locale)
    private val safeResolution = safeLaunchResolution(request.resolution)
    private val gpuGeneration = AdrenoPresetRouter.detectAdrenoGeneration(runtimeManager.getGpuRendererString())
    private val fallbackNotes = mutableListOf<String>()
    private val unsetEnv = linkedSetOf<String>()
    private val renderer by lazy { RendererDeployment(runtimeManager, request, container, workingDir, activeHotfix, fallbackNotes) }
    private val effectiveRenderer get() = renderer.effectiveRenderer
    private val box64Mmap32 = if (useArm64Ec) null else "0"

    fun build(): PreparedRuntimeLaunch {
        val t0 = System.currentTimeMillis()
        validate()
        onStage("校验容器与 Wine 系统运行库…")
        val signature = signature()
        val live = warmIdentity(signature)
        val warmHit = live != null
        if (!warmHit) deploy()
        val fontsConfFile = runtimeManager.prefixes.writeFontConfig(prefixRoot, effectiveLocale)
        val env = container.baseEnvironment()
        val dllOverrides = renderer.rendererOverrides.wineDllOverrides
        val extStorage = runCatching { Environment.getExternalStorageDirectory()?.canonicalFile }.getOrNull()
        val driver = RendererDeployment.routeVulkan(env, request.vulkanDriver, gpuGeneration, files)
        if (request.vulkanDriver == VulkanDriverMode.TURNIP && driver == VulkanDriverMode.SYSTEM) {
            fallbackNotes += "VulkanDriver TURNIP -> SYSTEM ($gpuGeneration)"
        }
        graphics(env, extStorage)
        systemAndDiagnostics(env)
        translator(env)
        mergeHotfix(env)
        env.remove("DXVK_ASYNC")
        env.remove("DXVK_GPLASYNCCACHE")
        applyMediaCapabilities(env, wineRoot, useArm64Ec)
        applyExplorerDesktopEnv(env, request.virtualDesktop)
        // Never allow BOX64_NODYNAREC_DELAY to cancel a hotfix range prematurely on Wine helper threads.
        env.remove("BOX64_NODYNAREC_DELAY")
        val box64NoDynarecHeader = env["BOX64_NODYNAREC"]?.let { range ->
            "# Box64NoDynarec=$range source=hotfix"
        }

        if (dllOverrides.isNotBlank()) {
            env["WINEDLLOVERRIDES"] = dllOverrides
        }

        // LD_PRELOAD: libvnlocale.so (fixes Bionic C.UTF-8 trap for BOTH Box64 and ARM64EC)
        val preloads = mutableListOf<String>()
        val vnLocaleSo = files.appContext?.applicationInfo?.nativeLibraryDir?.let { File(it, "libvnlocale.so") }
        if (vnLocaleSo?.isFile == true) preloads.add(vnLocaleSo.absolutePath)
        val sysvShmSo = File(imageFsRoot, "usr/lib/libandroid-sysvshm.so")
        if (sysvShmSo.isFile) preloads.add(sysvShmSo.absolutePath)
        if (preloads.isNotEmpty()) {
            env["LD_PRELOAD"] = preloads.joinToString(":")
        }

        // Assemble command: invoke `box64 wine <WindowsDOSPath>` directly.
        // Virtual desktop is driven via HKCU\Software\Wine\Explorer\Desktops so Wine spawns the
        // virtual desktop automatically while preserving the game's real exit code (never silently
        // failing inside `explorer.exe /desktop=... /storage/...` POSIX-path parsing!).
        val fastGamesDir = runtimeManager.getFastGamesDir().apply { mkdirs() }.canonicalFile
        val fastDriveMapped = runCatching {
            WinePrefixManager.ensureFastGamesDriveLink(prefixRoot, winePrefix, fastGamesDir) {
                LauncherLogger.info(logsDir, "PrepareEnv", "保留外部 F: 映射，未覆盖 dosdevices/f:")
            }
        }.onFailure { err ->
            LauncherLogger.error(logsDir, "PrepareEnv", "Failed to ensure dosdevices/f: symlink: ${err.message}", err)
        }.getOrDefault(false)
        val windowsExePath = toWindowsDosPath(
            file = exeCanon,
            externalStorageRoot = extStorage,
            fastGamesRoot = fastGamesDir.takeIf { fastDriveMapped },
        )
        val storageMode = storageModeLabelForDosPath(windowsExePath)
        val cmd = mutableListOf<String>()
        if (!useArm64Ec) {
            cmd.add(box64Bin.absolutePath)
        }
        cmd.add(wineBin.absolutePath)
        cmd.add(windowsExePath)
        cmd.addAll(unityWindowSafeLaunchArgs(request))
        val chromiumFlags = chromiumSoftwareLaunchArgs(request, workingDir)
        if (chromiumFlags.isNotEmpty()) {
            cmd.addAll(chromiumFlags)
            env["SHIORIBOX_CHROMIUM_SW"] = "1"
            LauncherLogger.info(logsDir, "Renderer", "Enabled Chromium software compositor for ${request.gameTitle}")
        }

        LauncherLogger.info(
            logsDir,
            "PrepareEnv",
            "Prepared launch in ${System.currentTimeMillis() - t0}ms (renderer=$effectiveRenderer, driver=$driver, useArm64Ec=$useArm64Ec, preset=${request.translatorPreset}, storage=$storageMode, verbose=${request.verboseDiagnostics})",
        )

        return PreparedRuntimeLaunch(
            plan = PreparedLaunchPlan(
                command = cmd,
                workingDir = workingDir,
                environment = env,
                effectiveLocale = effectiveLocale,
                wineDllOverrides = dllOverrides,
                fontsConfPath = fontsConfFile,
                warmServerReused = warmHit,
                effectivePrefixDir = prefixRoot,
                effectiveWineRuntime = runtime,
                effectiveVulkanDriver = driver,
            ),
            signature = signature,
            unsetEnv = unsetEnv.toSet(),
            safeResolution = safeResolution,
            reusedIdentity = live.takeIf { warmHit },
            windowsExePath = windowsExePath,
            box64NoDynarecHeader = box64NoDynarecHeader,
            storageMode = storageMode,
        )
    }

    private fun validate() {
        require(gameDirCanon.isDirectory) { "游戏目录不存在：${request.gameDir.absolutePath}" }
        require(exeCanon.isFile) { "可执行文件不存在：${request.executableFile.absolutePath}" }
        if (exeCanon.path != gameDirCanon.path &&
            !exeCanon.path.startsWith(gameDirCanon.path + File.separator)
        ) {
            throw SecurityException("可执行文件越出所选游戏目录：${request.executableFile.name}")
        }
        ArchiveExtractor.assertNoSymlinkAncestors(files.filesRootDir, File(winePrefix, "user.reg"))
        if (runtime != request.wineRuntime) {
            val reason = "${request.wineRuntime} -> $runtime (requested stack unavailable)"
            fallbackNotes.add(reason)
            LauncherLogger.info(logsDir, "Fallback", "${request.gameTitle}: $reason")
        }
        require(wineBin.isFile) { "缺少 Proton 引擎二进制：${wineBin.absolutePath}" }
        if (!useArm64Ec) require(box64Bin.isFile) { "缺少 Box64 转译器二进制：${box64Bin.absolutePath}" }
        if (useArm64Ec) checkNotNull(runtimeManager.findFexCoreDlls()) { "FEXCore not installed" }
    }

    private fun signature(): WarmServerSignature {
        val rendererOverrides = renderer.rendererOverrides
        val fexDlls = if (useArm64Ec) runtimeManager.findFexCoreDlls() else null
        return buildWarmServerSignature(
            request, useArm64Ec, effectiveLocale, effectiveRenderer, safeResolution, cdRomDir,
            rendererRegistryPatches = rendererOverrides.registryPatches,
            runtimeRevision = buildList {
                add(warmRevision(wineBin))
                add(warmRevision(container.wineServerBin))
                if (!useArm64Ec) add(warmRevision(box64Bin))
                fexDlls?.let { (arm64, wow64) ->
                    add(warmRevision(arm64))
                    add(warmRevision(wow64))
                }
                addAll(renderer.revisions())
                add(warmRevision(files.turnip))
                add("vulkan=${request.vulkanDriver}")
                activeHotfix?.rulesVersion?.let { add("hotfix-rules:$it") }
            },
            prefixPath = winePrefix.absolutePath,
            fontRevision = files.fontRevision(),
            lavRevision = files.lavRevision(),
        )
    }

    private fun warmIdentity(signature: WarmServerSignature): WineProcessIdentity? {
        val saved = WineSessionResources.savedServer()
        val expired = saved != null && saved.expiresAtNanos <= System.nanoTime()
        val live = if (saved != null && saved.container == container && !expired &&
            signature == saved.signature
        ) WineSessionResources.currentWineScope(container).findServer() else null
        val registryReady = signature.canReuse(saved?.signature, live != null && live == saved?.identity) &&
            Files.isRegularFile(userReg.toPath(), LinkOption.NOFOLLOW_LINKS) &&
            Files.isRegularFile(systemReg.toPath(), LinkOption.NOFOLLOW_LINKS)
        val cncIniReady = renderer.configReady()
        val warmHit = registryReady && cncIniReady && WinePrefixManager.cdRomMappingMatches(winePrefix, cdRomDir)
        if (!warmHit) {
            if (saved != null) {
                val changedFields = signature.changedFields(saved.signature)
                val reason = when {
                    changedFields.isNotEmpty() -> "signature changed: ${changedFields.joinToString()}"
                    saved.container != container -> "container changed"
                    expired -> "expired"
                    live != saved.identity -> "process exited or changed"
                    !registryReady -> "prefix registry missing or invalid"
                    !cncIniReady -> "cnc-ddraw config missing or modified"
                    else -> "cdrom mismatch"
                }
                LauncherLogger.info(logsDir, "WarmServer", "Warm miss: $reason")
            }
            return null
        } else {
            if (cdRomDir != null && WinePrefixManager.hasExternalCdRomMapping(winePrefix)) {
                LauncherLogger.info(logsDir, "PrepareEnv", "保留外部 E: 映射，未覆盖 dosdevices/e: 或光驱注册表")
            }
            LauncherLogger.info(logsDir, "WarmServer",
                "Warm wineserver hit pid=${live?.pid} renderer=$effectiveRenderer locale=$effectiveLocale warmServerHit=true")
        }
        return live
    }

    private fun deploy() {
        WineSessionResources.requireDiscarded(container, files, coldScope)
        runtimeManager.prefixes.prepareGame(runtimeManager.resolveWorkKey(request), useArm64Ec, false) {
            onStage(it.stageZh)
        }
        onStage("写入 CJK 字体映射与区域注册表…")
        renderer.deploy()
        ArchiveExtractor.assertNoSymlinkAncestors(prefixRoot, systemReg)
        val tReg = System.currentTimeMillis()
        renderer.patchUserRegistry(buildRuntimeUserRegPatches(effectiveLocale, request.virtualDesktop, safeResolution))
        val systemPatches = buildList {
            addAll(CjkProfileGenerator.buildSystemRegPatches(effectiveLocale))
            addAll(CjkProfileGenerator.buildOfflineServiceTrimPatches())
            addAll(
                if (useArm64Ec) CjkProfileGenerator.buildArm64EcFexPatches()
                else CjkProfileGenerator.buildWow64DefaultPatches(),
            )
        }
        WinePrefixManager.setVirtualCdRom(prefixRoot, winePrefix, cdRomDir, onExternalMapping = {
            LauncherLogger.info(logsDir, "PrepareEnv", "保留外部 E: 映射，未覆盖 dosdevices/e: 或光驱注册表")
        }) { mount ->
            val drivePatches = mount?.let(CjkProfileGenerator::buildVirtualCdRomPatches).orEmpty()
            WineRegistryPatcher.patchFile(systemReg, systemPatches + drivePatches)
        }
        LauncherLogger.info(
            logsDir, "PrepareEnv",
            "Patched user.reg+system.reg (${effectiveLocale.unixLocale}, vd=${request.virtualDesktop}:$safeResolution, renderer=$effectiveRenderer) in ${System.currentTimeMillis() - tReg}ms",
        )
    }

    private fun graphics(env: MutableMap<String, String>, extStorage: File?) {
        val wrapperCacheDir = File(imageFsRoot, "usr/var/cache")
        val wrapperIcdFile = runtimeManager.writeDynamicVulkanWrapperIcd(imageFsRoot)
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
        env["WRAPPER_DISABLE_PLACED"] = resolveWrapperDisablePlaced(box64Mmap32, useArm64Ec)
        env["WRAPPER_DISABLE_PRESENT_WAIT"] = "1"
        env["MESA_VK_WSI_PRESENT_MODE"] = "fifo"
        applyZinkAndWineD3dEnv(env, effectiveRenderer, prepareMesaShaderCacheDir(imageFsRoot, logsDir))
        applyGraphicsDiagnosticsEnv(env, effectiveRenderer, request.verboseDiagnostics)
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
        if (renderer.usesCncConfig) {
            env["CNC_DDRAW_CONFIG_FILE"] = "C:\\windows\\syswow64\\ddraw.ini"
        }
    }

    private fun systemAndDiagnostics(env: MutableMap<String, String>) {
        // TLS / Network / X11 / Media / Audio (aligned with Winlator-CMOD Bionic Proton 10.0-4)
        env["OPENSSL_CONF"] = File(imageFsRoot, "usr/etc/tls/openssl.cnf").absolutePath
        env["SSL_CERT_FILE"] = File(imageFsRoot, "usr/etc/tls/cert.pem").absolutePath
        env["SSL_CERT_DIR"] = File(imageFsRoot, "usr/etc/tls/certs").absolutePath
        env["ANDROID_RESOLV_DNS"] = "8.8.4.4"
        env["GST_PLUGIN_PATH"] = File(imageFsRoot, "usr/lib/gstreamer-1.0").absolutePath
        env["GST_PLUGIN_FEATURE_RANK"] = "ximagesink:3000"
        env["WINE_X11FORCEGLX"] = "1"
        env["WINE_GST_NO_GL"] = "1"
        env["WINE_DISABLE_FULLSCREEN_HACK"] = "1"
        env["WINE_NEW_NDIS"] = "1"
        env["SteamGameId"] = "0"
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
            env["WRAPPER_LOG_FILE"] = wrapperLogFile.absolutePath
            env["MESA_DEBUG"] = "1"
            env["LIBGL_DEBUG"] = "verbose"
            if (!useArm64Ec) {
                env["BOX64_LOG"] = "0"
                env["BOX64_DYNAREC_MISSING"] = "1"
            }
        } else {
            env["WINEDEBUG"] = "err+module,err+dshow,err+seh,fixme-all"
        }
        if (fallbackNotes.isNotEmpty()) {
            env["SHIORIBOX_FALLBACKS"] = fallbackNotes.joinToString("; ")
        }

        // Locale variables for libvnlocale.so + Wine ntdll
        env.putAll(CjkProfileGenerator.buildLocaleEnvVars(effectiveLocale))
    }

    private fun translator(env: MutableMap<String, String>) {
        // Box64 AVG-stability tuned presets (aligned with Winlator-CMOD Bionic defaults)
        if (useArm64Ec) {
            applyFexCoreEnv(env, request)
        } else {
            env["BOX64_DYNAREC"] = "1"
            env["BOX64_NOBANNER"] = "1"
            env["BOX64_NORCFILES"] = "1"
            env["BOX64_X11GLX"] = "1"
            env["BOX64_AVX"] = "0"
            env["BOX64_UNITYPLAYER"] = "1"
            env["BOX64_MMAP32"] = box64Mmap32!!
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

                TranslatorPreset.COMPATIBILITY -> env.putAll(BOX64_COMPATIBILITY_DYNAREC_ENV)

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
            if (applyUnityBox64Overrides(env, request)) {
                LauncherLogger.info(logsDir, "Box64", "Applied Unity/Mono-safe DynaRec flags (BIGBLOCK=0, CALLRET=0, WEAKBARRIER=1)")
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun applicationVersion(): Int? = files.appContext?.let {
        runCatching {
            val info = it.packageManager.getPackageInfo(it.packageName, 0)
            if (Build.VERSION.SDK_INT >= 28) info.longVersionCode.toInt() else info.versionCode
        }.getOrNull()
    }

    private fun mergeHotfix(env: MutableMap<String, String>) {
        // Signed cloud hotfix launch environment overrides (applied after Box64/FEX/Zink/DXVK defaults
        // and before sealing WINEDLLOVERRIDES / LD_PRELOAD; wineserver prestart still enforces BOX64_WINESERVER_SAFE_ENV).
        val hotfixEnvPolicies = activeHotfix?.launchEnvPolicies.orEmpty()
        if (hotfixEnvPolicies.isNotEmpty()) {
            val appliedPolicyIds = applyHotfixLaunchEnvPolicies(
                env = env,
                renderer = effectiveRenderer,
                useArm64Ec = useArm64Ec,
                engineId = request.engineId,
                gpuGeneration = gpuGeneration,
                policies = hotfixEnvPolicies,
                peArchitecture = request.peArchitecture,
                appVersionCode = applicationVersion(),
                unsetEnv = unsetEnv,
            )
            if (appliedPolicyIds.isNotEmpty()) {
                LauncherLogger.info(
                    logsDir,
                    "Hotfix",
                    "Applied hotfix v${activeHotfix?.rulesVersion} launch env policies: ${appliedPolicyIds.joinToString(", ")} " +
                        "(renderer=$effectiveRenderer, useArm64Ec=$useArm64Ec, engine=${request.engineId.ifBlank { "unknown" }}, gpu=$gpuGeneration)",
                )
            }
        }
    }

    companion object {
        internal const val WINED3D_GL_CONFIG =
            "csmt=0x3,strict_shader_math=0x1,VideoMemorySize=2048,VideoPciVendorID=0x10de,VideoPciDeviceID=0x06c0,renderer=gl"
        private val BOX64_COMPATIBILITY_DYNAREC_ENV = mapOf(
            "BOX64_DYNAREC_SAFEFLAGS" to "2",
            "BOX64_DYNAREC_STRONGMEM" to "1",
            "BOX64_DYNAREC_BIGBLOCK" to "1",
            "BOX64_DYNAREC_FASTNAN" to "1",
            "BOX64_DYNAREC_FASTROUND" to "0",
            "BOX64_DYNAREC_X87DOUBLE" to "1",
            "BOX64_DYNAREC_CALLRET" to "1",
            "BOX64_DYNAREC_WAIT" to "1",
        )
        // Conservative DynaRec profile solely for Box64-emulated wineserver (never touches game FPS)
        // so registry serialization and multi-client teardown never hit aggressive-DynaRec SIGSEGV.
        private val BOX64_WINESERVER_SAFE_ENV = mapOf(
            "BOX64_DYNAREC_SAFEFLAGS" to "2",
            "BOX64_DYNAREC_STRONGMEM" to "2",
            "BOX64_DYNAREC_BIGBLOCK" to "0",
            "BOX64_DYNAREC_FASTNAN" to "0",
            "BOX64_DYNAREC_FASTROUND" to "0",
            "BOX64_DYNAREC_X87DOUBLE" to "1",
            "BOX64_DYNAREC_CALLRET" to "0",
            "BOX64_DYNAREC_WAIT" to "0",
        )
        internal fun storageModeLabelForDosPath(windowsDosPath: String): String = when {
            windowsDosPath.startsWith("F:\\", ignoreCase = true) -> "FAST_INTERNAL(F:)"
            windowsDosPath.startsWith("D:\\", ignoreCase = true) -> "EXTERNAL_FUSE(D:)"
            else -> "OTHER(Z:)"
        }

        internal fun unityWindowSafeLaunchArgs(request: VnLaunchRequest): List<String> {
            if (!request.engineId.equals("unity", ignoreCase = true)) return emptyList()
            // Single-threaded direct D3D11 avoids Unity's GfxDeviceWorker ring-buffer deadlock
            // right after "<RI> Initialized touch support." under Box64/Wine.
            return buildList {
                add("-force-gfx-direct")
                add("-force-d3d11-singlethread")
                if (!request.virtualDesktop) {
                    add("-popupwindow")
                    add("-screen-fullscreen")
                    add("0")
                }
            }
        }

        internal fun applyUnityBox64Overrides(
            env: MutableMap<String, String>,
            request: VnLaunchRequest,
        ): Boolean {
            if (!request.engineId.equals("unity", ignoreCase = true) ||
                request.translatorPreset == TranslatorPreset.PERFORMANCE
            ) return false
            // Unity MonoBleedingEdge JIT self-modifies code and uses signal-based safepoints;
            // BIGBLOCK=0 + CALLRET=0 + STRONGMEM=1 + WEAKBARRIER=1 avoids startup hangs under Box64.
            env["BOX64_DYNAREC_BIGBLOCK"] = "0"
            env["BOX64_DYNAREC_CALLRET"] = "0"
            env["BOX64_DYNAREC_STRONGMEM"] = "1"
            env["BOX64_DYNAREC_WEAKBARRIER"] = "1"
            env["BOX64_DYNAREC_WAIT"] = "0"
            return true
        }

        internal fun applyExplorerDesktopEnv(env: MutableMap<String, String>, virtualDesktop: Boolean) {
            // Proton 11 ARM64EC's explorer.exe checks WINE_NO_DUPLICATE_EXPLORER whenever desktop height == 0
            // (rootless mode) and immediately calls ExitProcess(0), leaving the app with nodrv_CreateWindow.
            if (virtualDesktop) {
                env["WINE_NO_DUPLICATE_EXPLORER"] = "1"
            } else {
                env.remove("WINE_NO_DUPLICATE_EXPLORER")
            }
        }

        private val mediaKeys = setOf("PROTON_AUDIO_CONVERT", "PROTON_VIDEO_CONVERT", "PROTON_DEMUX")

        /** The converter is built into some Proton winegstreamer.so builds. Do not override
         * their defaults. Only pass an explicit setting when that specific switch exists. */
        internal fun applyMediaCapabilities(env: MutableMap<String, String>, wineRoot: File, useArm64Ec: Boolean) {
            if (mediaKeys.none(env::containsKey)) return
            val arch = if (useArm64Ec) "aarch64-unix" else "x86_64-unix"
            val library = File(wineRoot, "lib/wine/$arch/winegstreamer.so")
            val strings = runCatching {
                if (!library.isRegular() || library.length() !in 1..8L * 1024 * 1024) return@runCatching ""
                library.readBytes().toString(Charsets.ISO_8859_1)
            }.getOrDefault("")
            for (key in mediaKeys) if ("$key\u0000" !in strings) env.remove(key)
        }

        internal fun applyProcessEnvironment(
            target: MutableMap<String, String>,
            planned: Map<String, String>,
            unsetEnv: Set<String> = emptySet(),
        ) {
            val managed = mediaKeys + RendererDeployment.DRIVER_ENV_KEYS + setOf(
                "WINE_NO_DUPLICATE_EXPLORER", "WINE_D3D_CONFIG", "BOX64_NODYNAREC",
                "WRAPPER_LOG_LEVEL", "WRAPPER_LOG_FILE", "WRAPPER_EXTENSION_BLACKLIST",
            )
            managed.forEach { if (it !in planned) target.remove(it) }
            // Clear inherited client settings first. The sealed server profile may explicitly
            // reintroduce its conservative DynaRec values even when a game policy unset them.
            unsetEnv.forEach { if (it !in protectedKeys) target.remove(it) }
            val inheritedDxvk = target["DXVK_CONFIG"]
            target.putAll(planned)
            if (inheritedDxvk != null && "DXVK_CONFIG" in planned) {
                target["DXVK_CONFIG"] = mergeDxvkConfig(inheritedDxvk, planned.getValue("DXVK_CONFIG"))
            }
            target.remove("BOX64_NODYNAREC_DELAY")
            target.remove("FEX_SMC_CHECKS")
            target.remove("DXVK_ASYNC")
            target.remove("DXVK_GPLASYNCCACHE")
        }

        internal fun applyFexCoreEnv(env: MutableMap<String, String>, request: VnLaunchRequest) {
            val performance = request.translatorPreset == TranslatorPreset.PERFORMANCE
            val tso = if (performance) "0" else "1"
            env["HODLL"] = "libwow64fex.dll"
            env["FEX_MONOHACKS"] = "1"
            env["FEX_SMCCHECKS"] = "mtrack"
            env["FEX_VOLATILEMETADATA"] = "1"
            env["FEX_SMALLTSCSCALE"] = "1"
            env["FEX_TSOENABLED"] = tso
            env["FEX_VECTORTSOENABLED"] = tso
            env["FEX_MEMCPYSETTSOENABLED"] = tso
            env["FEX_HALFBARRIERTSOENABLED"] = tso
            env["FEX_X87REDUCEDPRECISION"] = if (performance) "1" else "0"
            env["FEX_MULTIBLOCK"] = if (request.translatorPreset == TranslatorPreset.CONSERVATIVE) "0" else "1"
        }

        internal fun resolveWrapperDisablePlaced(box64Mmap32: String?, useArm64Ec: Boolean): String =
            // libvulkan_wrapper.so's VK_EXT_map_memory_placed is required for 32-bit WoW64 DXVK
            // unless Box64's own MMAP32 placement mode is active (Winlator-CMOD mutual-exclusion rule).
            if (!useArm64Ec && box64Mmap32 == "1") "1" else "0"

        private val protectedKeys = HotfixRulesConstants.FORBIDDEN_ENV_KEYS + setOf(
            "USER", "DISPLAY", "VK_ICD_FILENAMES", "CNC_DDRAW_CONFIG_FILE", "WRAPPER_LOG_LEVEL",
        )
        private val REQUIRED_DXVK_BLACKLIST_TOKENS = setOf("VK_EXT_swapchain_maintenance1", "VK_KHR_present_id")

        private fun isSafeHotfixEnvMutation(key: String, value: String?, renderer: RendererBackend): Boolean {
            if (!HotfixRulesVerifier.isAllowedHotfixEnvMutation(key, value)) return false
            if (key in protectedKeys && !(key == "WRAPPER_LOG_LEVEL" && value != null)) return false
            if (key == "FEX_SMC_CHECKS") return false
            if (key in setOf("DXVK_ASYNC", "DXVK_GPLASYNCCACHE") && value != null && value != "0") return false
            if (key == "WRAPPER_EXTENSION_BLACKLIST") {
                if (value == null) return !isDxvk(renderer)
                val tokens = value.split(';')
                if (tokens.any { !it.matches(Regex("VK_[A-Za-z0-9_]+")) }) return false
                if (isDxvk(renderer) && !tokens.containsAll(REQUIRED_DXVK_BLACKLIST_TOKENS)) return false
            }
            return true
        }

        internal fun mergeDxvkConfig(previous: String?, update: String): String {
            val settings = linkedMapOf<String, String>()
            for (source in listOfNotNull(previous, update)) {
                for (entry in source.split(';', '\n')) {
                    val key = entry.substringBefore('=').trim()
                    val value = entry.substringAfter('=', "").trim()
                    if (key.isNotEmpty() && value.isNotEmpty()) settings[key] = "$key = $value"
                }
            }
            return settings.values.joinToString("; ")
        }

        internal fun applyHotfixLaunchEnvPolicies(
            env: MutableMap<String, String>,
            renderer: RendererBackend,
            useArm64Ec: Boolean,
            engineId: String,
            gpuGeneration: AdrenoGeneration,
            policies: List<HotfixLaunchEnvPolicy>,
            peArchitecture: PeArchitecture = PeArchitecture.UNKNOWN,
            appVersionCode: Int? = null,
            unsetEnv: MutableSet<String> = linkedSetOf(),
        ): List<String> {
            if (policies.isEmpty()) return emptyList()
            val appliedPolicyIds = mutableListOf<String>()
            var anyBox64Mmap32Mutated = false
            for (policy in policies) {
                if (appVersionCode == null) {
                    if (policy.minAppVersionCode != null || policy.maxAppVersionCode != null ||
                        !policy.matchesPeArchitecture(peArchitecture)) continue
                } else if (!policy.matchesTarget(peArchitecture, appVersionCode)) continue
                if (policy.unsetEnv.any(policy.setEnv::containsKey)) continue
                val rendererMatch = policy.renderers.isEmpty() || renderer in policy.renderers
                val arm64Match = policy.useArm64Ec == null || policy.useArm64Ec == useArm64Ec
                val engineMatch = policy.engineIds.isEmpty() || policy.engineIds.any { it.equals(engineId, ignoreCase = true) }
                val gpuMatch = policy.gpuGenerations.isEmpty() || gpuGeneration in policy.gpuGenerations
                if (!rendererMatch || !arm64Match || !engineMatch || !gpuMatch) continue

                var mutated = false

                for (key in policy.unsetEnv) {
                    if (isSafeHotfixEnvMutation(key, null, renderer)) {
                        env.remove(key)
                        unsetEnv += key
                        mutated = true
                        if (key == "BOX64_MMAP32") anyBox64Mmap32Mutated = true
                    }
                }
                for ((key, value) in policy.setEnv) {
                    if (isSafeHotfixEnvMutation(key, value, renderer)) {
                        val merged = if (key == "DXVK_CONFIG") mergeDxvkConfig(env[key], value) else value
                        if (key == "DXVK_CONFIG" && merged.isEmpty()) continue
                        env[key] = merged
                        unsetEnv -= key
                        mutated = true
                        if (key == "BOX64_MMAP32") anyBox64Mmap32Mutated = true
                    }
                }
                if (mutated) {
                    appliedPolicyIds.add(policy.policyId)
                }
            }
            // Enforce D5 contract invariant unconditionally after all policies merge:
            // WRAPPER_DISABLE_PLACED is strictly derived from (!useArm64Ec && BOX64_MMAP32 == "1").
            if (anyBox64Mmap32Mutated || "WRAPPER_DISABLE_PLACED" in env) {
                env["WRAPPER_DISABLE_PLACED"] = resolveWrapperDisablePlaced(env["BOX64_MMAP32"], useArm64Ec)
            }
            return appliedPolicyIds
        }

        internal fun applyZinkAndWineD3dEnv(
            env: MutableMap<String, String>,
            renderer: RendererBackend,
            mesaShaderCacheDir: File?,
        ) {
            // Align with Winlator-CMOD Bionic defaults to prevent Qualcomm Adreno proprietary Vulkan
            // driver descriptor-set corruption/black frames under Mesa Zink OpenGL.
            env["ZINK_DESCRIPTORS"] = "lazy"
            env["ZINK_DEBUG"] = "compact"
            env["MESA_SHADER_CACHE_DISABLE"] = "false"
            env["MESA_SHADER_CACHE_MAX_SIZE"] = "512MB"
            mesaShaderCacheDir?.let { env["MESA_SHADER_CACHE_DIR"] = it.absolutePath }
            if (renderer == RendererBackend.WINED3D) {
                env["WINE_D3D_CONFIG"] = WINED3D_GL_CONFIG
            } else {
                env.remove("WINE_D3D_CONFIG")
            }
        }

        internal fun prepareMesaShaderCacheDir(imageFsRoot: File, logsDir: File): File? {
            val cacheDir = File(imageFsRoot, "usr/var/cache/mesa_shader_cache")
            return runCatching {
                ArchiveExtractor.createDirectoriesNoFollow(imageFsRoot, cacheDir)
                check(Files.isWritable(cacheDir.toPath())) { "Mesa shader cache not writable: $cacheDir" }
                cacheDir
            }.onFailure {
                LauncherLogger.info(logsDir, "Renderer", "Skipping MESA_SHADER_CACHE_DIR: " + it.message)
            }.getOrNull()
        }

        internal fun applyGraphicsDiagnosticsEnv(
            env: MutableMap<String, String>,
            renderer: RendererBackend,
            verboseDiagnostics: Boolean,
        ) {
            if (isDxvk(renderer)) {
                // Keep both names in a single token: the wrapper splits the live environment value on commas.
                env["WRAPPER_EXTENSION_BLACKLIST"] = "VK_EXT_swapchain_maintenance1;VK_KHR_present_id"
            }
            if (verboseDiagnostics) env["WRAPPER_LOG_LEVEL"] = "info,error"
        }

        internal fun buildRuntimeUserRegPatches(
            locale: GameLocale,
            virtualDesktop: Boolean,
            safeResolution: String,
        ): List<WineRegistryEntry> {
            val desktopPatches = if (virtualDesktop) {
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
            // Disable ICCCM WM_TAKE_FOCUS gating in winex11.drv so rootless Wine windows accept
            // direct XSetInputFocus / FocusIn activation cleanly without waiting on an external WM.
            return CjkProfileGenerator.buildUserRegPatches(locale) + listOf(
                WineRegistryEntry("Software\\Wine\\Drivers", "Audio", "alsa"),
                WineRegistryEntry("Software\\Wine\\X11 Driver", "UseTakeFocus", "N"),
            ) + desktopPatches
        }

        internal fun safeLaunchResolution(resolution: String): String =
            resolution.takeIf { Regex("^\\d{3,4}x\\d{3,4}$").matches(it) } ?: "1280x720"

        internal fun buildWarmServerSignature(
            request: VnLaunchRequest,
            useArm64Ec: Boolean,
            effectiveLocale: GameLocale,
            effectiveRenderer: RendererBackend,
            safeResolution: String,
            cdRomDir: File?,
            rendererRegistryPatches: List<WineRegistryEntry>,
            runtimeRevision: List<String>,
            prefixPath: String = "",
            lavRevision: String = "",
            fontRevision: String = "",
        ): WarmServerSignature = WarmServerSignature(
            prefixPath = prefixPath,
            videoSafeMode = request.videoSafeMode,
            lavRevision = lavRevision,
            fontRevision = fontRevision,
            useArm64Ec = useArm64Ec,
            locale = effectiveLocale,
            effectiveRenderer = effectiveRenderer,
            virtualDesktop = request.virtualDesktop,
            virtualDesktopResolution = safeResolution.takeIf { request.virtualDesktop },
            mountVirtualCdRom = request.mountVirtualCdRom,
            cdRomDirPath = cdRomDir?.path,
            rendererRegistryPatches = rendererRegistryPatches,
            runtimeRevision = runtimeRevision,
        )

        // Automatic Box64 BOX64_NODYNAREC injection was retired in v0.3.3 after real-device
        // telemetry proved 32-bit cross-process launchers should route to ARM64EC + FEXCore.
        // Signed cloud hotfix rules may still supply a validated client-only BOX64_NODYNAREC range.

        internal fun wineServerPrestartEnvironment(
            gameEnvironment: Map<String, String>,
            useArm64Ec: Boolean = false,
        ): Map<String, String> {
            val cleaned = gameEnvironment - "BOX64_NODYNAREC" - "BOX64_NODYNAREC_DELAY"
            return if (useArm64Ec) cleaned else cleaned + BOX64_WINESERVER_SAFE_ENV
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
         * Converts a canonical host file path into a Wine DOS path (`F:\...` when under internal
         * fast storage mapped to `dosdevices/f:`, `D:\...` when under Android external storage
         * mapped to `dosdevices/d:`, otherwise `Z:\...`).
         */
        fun toWindowsDosPath(
            file: File,
            externalStorageRoot: File?,
            fastGamesRoot: File? = null,
        ): String {
            val filePath = file.absolutePath
            if (fastGamesRoot != null) {
                val fastPath = fastGamesRoot.absolutePath.trimEnd('/')
                if (filePath == fastPath) return "F:\\"
                if (filePath.startsWith("$fastPath/")) {
                    val rel = filePath.substring(fastPath.length + 1).replace('/', '\\')
                    return "F:\\$rel"
                }
            }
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

    }
}
