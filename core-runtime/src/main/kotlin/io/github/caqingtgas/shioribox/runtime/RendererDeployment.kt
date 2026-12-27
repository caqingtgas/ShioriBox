package io.github.caqingtgas.shioribox.runtime

import android.os.Build
import io.github.caqingtgas.shioribox.core.dll.DirectX9DllValidator
import io.github.caqingtgas.shioribox.core.dll.HookDllScanner
import io.github.caqingtgas.shioribox.core.locale.RegValueType
import io.github.caqingtgas.shioribox.core.locale.WineRegistryEntry
import io.github.caqingtgas.shioribox.core.locale.WineRegistryPatcher
import io.github.caqingtgas.shioribox.core.manifest.Sha256Verifier
import io.github.caqingtgas.shioribox.core.model.AdrenoGeneration
import io.github.caqingtgas.shioribox.core.model.HookDllCandidate
import io.github.caqingtgas.shioribox.core.model.PeArchitecture
import io.github.caqingtgas.shioribox.core.model.RendererBackend
import io.github.caqingtgas.shioribox.core.model.VulkanDriverMode
import io.github.caqingtgas.shioribox.core.pe.PeInspector
import io.github.caqingtgas.shioribox.core.rules.HotfixRulesBundle
import io.github.caqingtgas.shioribox.core.rules.HotfixRulesVerifier
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.Locale

internal val DXVK_REQUIRED_DLLS = setOf("d3d11.dll", "dxgi.dll")

internal data class DxvkStageSummary(
    val stagedX64Dlls: Set<String> = emptySet(),
    val stagedX32Dlls: Set<String> = emptySet(),
) {
    val commonStagedDlls: Set<String> get() = stagedX64Dlls intersect stagedX32Dlls
    val asymmetricStagedDlls: Set<String> get() = (stagedX64Dlls + stagedX32Dlls) - commonStagedDlls

    val hasD3d9x86: Boolean get() = "d3d9.dll" in stagedX32Dlls
    val complete: Boolean get() = hasCompleteDxgiPair && hasD3d9x86
    val hasCompleteDxgiPair: Boolean get() = commonStagedDlls.containsAll(DXVK_REQUIRED_DLLS)
}

internal data class RendererDllOverrides(
    val wineDllOverrides: String,
    val registryPatches: List<WineRegistryEntry>,
)

internal data class DetectedNativeDx9Dll(
    val dllBaseName: String,
    val file: File,
)

private data class DxvkFiles(val x64: Map<String, File> = emptyMap(), val x32: Map<String, File> = emptyMap()) {
    val summary get() = DxvkStageSummary(x64.keys, x32.keys)
}

internal fun normalizedDllBase(value: String): String =
    value.trim().lowercase(Locale.ROOT).removePrefix("*").removeSuffix(".dll")

internal fun isDxvk(renderer: RendererBackend): Boolean =
    renderer == RendererBackend.DXVK_MODERN || renderer == RendererBackend.DXVK_SAREK

/** Resolves the renderer once, before choosing warm reuse. Disk deployment is cold-only. */
internal class RendererDeployment(
    private val runtimeManager: ShioriRuntimeManager,
    private val request: VnLaunchRequest,
    private val container: WineContainer,
    private val workingDir: File,
    private val activeHotfix: HotfixRulesBundle?,
    private val fallbackNotes: MutableList<String>,
) {
    private val files = runtimeManager.files
    private val logsDir = files.getLogsDir()
    private val prefixRoot = container.prefixRoot
    private val winePrefix = container.winePrefix
    private val syswow64Dir = File(winePrefix, "drive_c/windows/syswow64")
    private val system32Dir = File(winePrefix, "drive_c/windows/system32")
    private val inspection = PeInspector.inspect(request.executableFile)
    private val imports = inspection.importedDlls + inspection.delayImportedDlls + request.delayImportedDlls
    private val isPureD3d9 = (request.peArchitecture.takeUnless { it == PeArchitecture.UNKNOWN } ?: inspection.architecture) ==
        PeArchitecture.X86_32 && imports.any { it.equals("d3d9.dll", true) } &&
        imports.none { it.lowercase(Locale.ROOT) in DXVK_REQUIRED_DLLS }
    private val disabled = request.disabledHookDlls.mapTo(hashSetOf(), ::normalizedDllBase)
    private val dxvkId = if (request.renderer == RendererBackend.DXVK_SAREK) "dxvk-1.11.1-sarek" else "dxvk-2.4.1"
    private val dxvkFiles = if (isDxvk(request.renderer)) {
        findDxvkFiles(File(files.getComponentsDir(), "dxvk/$dxvkId"))
    } else DxvkFiles()
    private val cncDir = File(files.getComponentsDir(), "cnc-ddraw")
    private val cncDll = if (request.renderer == RendererBackend.CNC_DDRAW) findFileInDir(cncDir, "ddraw.dll") else null
    private val cncConfig = if (cncDll != null) findFileInDir(cncDir, "ddraw.ini") else null
    val effectiveRenderer = resolveRenderer()

    private fun resolveRenderer(): RendererBackend {
        val reason = when {
            request.renderer == RendererBackend.CNC_DDRAW && cncDll == null -> "cnc-ddraw not installed"
            !isDxvk(request.renderer) -> return request.renderer
            isPureD3d9 && ("d3d9" in disabled || !dxvkFiles.summary.hasD3d9x86) -> "$dxvkId lacks enabled syswow64/d3d9.dll"
            !isPureD3d9 && ("d3d11" in disabled || "dxgi" in disabled) -> "DXVK d3d11/dxgi pair disabled"
            !dxvkFiles.summary.complete -> "$dxvkId lacks a complete d3d11/dxgi pair or 32-bit d3d9"
            else -> return request.renderer
        }
        fallbackNotes.add("Renderer ${request.renderer} -> WINED3D ($reason)")
        LauncherLogger.info(logsDir, "Fallback", "${request.gameTitle}: $reason, falling back to WINED3D")
        return RendererBackend.WINED3D
    }

    private val nativeSlots = runtimeManager.directX.nativeSlots()
    private val detectedNativeDx9 = detectUserNativeDirectX9Dlls(request.gameDir, workingDir, syswow64Dir, system32Dir) + nativeSlots
    private val nativeDx9BaseNames = detectedNativeDx9.mapTo(linkedSetOf()) { it.dllBaseName }
    private val activeManagedDx9BaseNames = nativeDx9BaseNames - disabled
    private val previouslyManagedDx9 = DirectX9Installer.readManagedDirectX9Overrides(prefixRoot, winePrefix)
    private val cncIniDest = File(syswow64Dir, "ddraw.ini")
    private val cncIniBaseline = File(syswow64Dir, CNC_DDRAW_BASELINE_FILENAME)
    private val cncIniTemplatePlan = if (effectiveRenderer == RendererBackend.CNC_DDRAW && cncDll != null) {
        resolveCncDdrawIniTemplatePlan(cncConfig, prefixRoot, cncIniDest, cncIniBaseline)
    } else null
    private val patchedCncIni = if (cncIniTemplatePlan != null) {
        buildShioriCncDdrawIni(
            upstreamIniText = cncIniTemplatePlan.templateText,
            hotfixDefaults = activeHotfix?.cncDdrawDefaults.orEmpty(),
            hotfixSectionOverrides = activeHotfix?.cncDdrawSectionOverrides.orEmpty(),
        )
    } else null
    private val patchedCncIniBytes = patchedCncIni?.toByteArray(Charsets.UTF_8)
    val rendererOverrides = buildRendererDllOverrides(
        effectiveRenderer, dxvkFiles.summary, request.hookDllCandidates,
        request.disabledHookDlls, request.videoSafeMode,
        nativeDirectX9BaseNames = nativeDx9BaseNames,
        previouslyManagedDirectX9BaseNames = previouslyManagedDx9,
        importedDlls = imports,
    )

    val usesCncConfig get() = patchedCncIni != null
    fun configReady(): Boolean {
        val expected = patchedCncIniBytes ?: return true
        return runCatching {
            ArchiveExtractor.assertNoSymlinkAncestors(prefixRoot, cncIniDest)
            cncIniDest.isRegular() && cncIniDest.length() == expected.size.toLong() &&
                cncIniDest.readBytes().contentEquals(expected)
        }.getOrDefault(false)
    }

    fun revisions(): List<String> = buildList {
        if (isDxvk(effectiveRenderer)) {
            addAll(dxvkFiles.x64.toSortedMap().values.map(::warmRevision))
            addAll(dxvkFiles.x32.toSortedMap().values.map(::warmRevision))
        }
        cncDll?.let { add(warmRevision(it)) }
        patchedCncIniBytes?.let {
            add("cnc-ddraw-ini:${Sha256Verifier.sha256Hex(it)}")
        }
        addAll(detectedNativeDx9.map { warmRevision(it.file) })
    }

    fun deploy() {
        runtimeManager.prefixes.restoreWineBuiltinDlls(container.useArm64Ec, RENDERER_OVERRIDE_DLLS, prefixRoot)
        runtimeManager.directX.linkSlots(prefixRoot, nativeSlots)
        if (detectedNativeDx9.isNotEmpty()) {
            LauncherLogger.info(
                logsDir,
                "DirectX9",
                "Detected user native DirectX 9.0c DLLs: ${nativeDx9BaseNames.sorted().joinToString(", ")} (${detectedNativeDx9.size} file(s))",
            )
        }
        if (isDxvk(effectiveRenderer)) {
            copyDxvkFiles(dxvkFiles, prefixRoot, syswow64Dir, system32Dir)
            LauncherLogger.info(logsDir, "Renderer",
                "$dxvkId staged system32=${dxvkFiles.summary.stagedX64Dlls} syswow64=${dxvkFiles.summary.stagedX32Dlls}")
        }
        cncDll?.let { ArchiveExtractor.safeCopyFileNoFollow(it, prefixRoot, File(syswow64Dir, "ddraw.dll")) }
        cncIniTemplatePlan?.baselineSnapshotToPersist?.let { snapshot ->
            ArchiveExtractor.writeTextIfChangedNoFollow(prefixRoot, cncIniBaseline, snapshot)
        }
        patchedCncIni?.let {
            ArchiveExtractor.writeTextIfChangedNoFollow(prefixRoot, cncIniDest, it)
        }
    }

    fun patchUserRegistry(patches: List<WineRegistryEntry>) {
        val userReg = File(winePrefix, "user.reg")
        ArchiveExtractor.assertNoSymlinkAncestors(prefixRoot, userReg)
        WineRegistryPatcher.patchFile(userReg, patches + rendererOverrides.registryPatches)
        DirectX9Installer.writeManagedDirectX9Overrides(prefixRoot, winePrefix, activeManagedDx9BaseNames)
    }

    companion object {
        private const val ADRENO_PREFIX = "ADRENOTOOLS_"
        internal val DRIVER_ENV_KEYS = setOf("DRIVER_PATH", "DRIVER_NAME", "HOOKS_PATH", "REDIRECT_DIR")
            .mapTo(linkedSetOf()) { ADRENO_PREFIX + it }

        fun routeVulkan(
            env: MutableMap<String, String>,
            requested: VulkanDriverMode,
            gpu: AdrenoGeneration,
            files: RuntimeInstallState,
            api: Int = Build.VERSION.SDK_INT,
        ): VulkanDriverMode {
            DRIVER_ENV_KEYS.forEach(env::remove)
            if (requested == VulkanDriverMode.SYSTEM ||
                gpu !in setOf(AdrenoGeneration.ADRENO_6XX, AdrenoGeneration.ADRENO_7XX_TURNIP)
            ) return VulkanDriverMode.SYSTEM
            val driver = files.readTurnip() ?: return VulkanDriverMode.SYSTEM
            val hooks = File(files.getImageFsRoot(), "usr/lib")
            val redirect = File(files.getImageFsRoot(), "usr/var/cache/adrenotools")
            if (api < driver.minApi || !hooks.isRealDirectory() ||
                listOf("libvulkan_wrapper.so", "libadrenotools.so", "libmain_hook.so", "libhook_impl.so",
                    "libfile_redirect_hook.so", "libgsl_alloc_hook.so").any { !File(hooks, it).isRegular() }
            ) return VulkanDriverMode.SYSTEM
            if (runCatching { ArchiveExtractor.createDirectoriesNoFollow(files.filesRootDir, redirect) }.isFailure) {
                return VulkanDriverMode.SYSTEM
            }
            env["ADRENOTOOLS_DRIVER_PATH"] = files.turnip.absolutePath + "/"
            env["ADRENOTOOLS_DRIVER_NAME"] = driver.libraryName
            env["ADRENOTOOLS_HOOKS_PATH"] = hooks.absolutePath + "/"
            env["ADRENOTOOLS_REDIRECT_DIR"] = redirect.absolutePath + "/"
            return VulkanDriverMode.TURNIP
        }

        fun isDxvkReady(dir: File): Boolean = findDxvkFiles(dir).summary.complete

        private const val MAX_UPSTREAM_CNC_DDRAW_INI_BYTES = 512 * 1024L
        private val SHIORI_CNC_DDRAW_DEFAULTS = linkedMapOf(
            "renderer" to "gdi",
            "savesettings" to "0",
            "devmode" to "true",
            "fullscreen" to "false",
            "windowed" to "true",
            "border" to "false",
            "width" to "0",
            "height" to "0",
            "maintas" to "true",
            "adjmouse" to "true",
            "center_window" to "1",
            "noactivateapp" to "true",
        )
        private val RENDERER_OVERRIDE_DLLS = listOf(
            "ddraw.dll", "d3d8.dll", "d3d9.dll", "d3d10.dll", "d3d10_1.dll", "d3d10core.dll", "d3d11.dll", "dxgi.dll",
        )
        private val DXVK_DLLS = RENDERER_OVERRIDE_DLLS.filterNot { it == "ddraw.dll" }
        private const val DLL_OVERRIDE_SECTION = "Software\\Wine\\DllOverrides"
        /** Installs the ordinary files for each architecture; safe copy replaces prefix symlinks. */
        internal fun stageDxvkFromDirectory(
            baseDir: File,
            prefixRoot: File,
            syswow64Dir: File,
            system32Dir: File,
        ): DxvkStageSummary {
            val files = findDxvkFiles(baseDir)
            copyDxvkFiles(files, prefixRoot, syswow64Dir, system32Dir)
            return files.summary
        }

        private fun findDxvkFiles(baseDir: File): DxvkFiles {
            if (!Files.isDirectory(baseDir.toPath(), LinkOption.NOFOLLOW_LINKS)) return DxvkFiles()
            val dirsByName = baseDir.walkTopDown()
                .onEnter { Files.isDirectory(it.toPath(), LinkOption.NOFOLLOW_LINKS) }
                .filter { Files.isDirectory(it.toPath(), LinkOption.NOFOLLOW_LINKS) }
                .groupBy { it.name.lowercase(Locale.ROOT) }

            fun locate(primary: String, alternate: String): Map<String, File> {
                val layouts = (dirsByName[primary].orEmpty() + dirsByName[alternate].orEmpty()).map { dir ->
                    dir.listFiles().orEmpty()
                        .filter { Files.isRegularFile(it.toPath(), LinkOption.NOFOLLOW_LINKS) }
                        .associateBy { it.name.lowercase(Locale.ROOT) }
                }
                // Don't mix DLLs from alternate layouts or different DXVK packages.
                return (layouts.firstOrNull { it.keys.containsAll(DXVK_REQUIRED_DLLS) }
                    ?: layouts.firstOrNull { it.keys.any(DXVK_DLLS::contains) }
                    ?: emptyMap()).filterKeys(DXVK_DLLS::contains)
            }
            return DxvkFiles(locate("x64", "system32"), locate("x32", "syswow64"))
        }

        private fun copyDxvkFiles(files: DxvkFiles, prefixRoot: File, syswow64: File, system32: File) {
            files.x64.forEach { (name, source) -> ArchiveExtractor.safeCopyFileNoFollow(source, prefixRoot, File(system32, name)) }
            files.x32.forEach { (name, source) -> ArchiveExtractor.safeCopyFileNoFollow(source, prefixRoot, File(syswow64, name)) }
        }

        internal fun detectUserNativeDirectX9Dlls(
            gameDir: File,
            workingDir: File,
            syswow64Dir: File,
            system32Dir: File,
        ): List<DetectedNativeDx9Dll> {
            val dirs = buildList {
                add(syswow64Dir)
                add(system32Dir)
                add(workingDir)
                val gameCanon = runCatching { gameDir.canonicalPath }.getOrDefault(gameDir.absolutePath)
                val workCanon = runCatching { workingDir.canonicalPath }.getOrDefault(workingDir.absolutePath)
                if (gameCanon != workCanon) {
                    add(gameDir)
                }
            }
            val seenPaths = hashSetOf<String>()
            val detected = mutableListOf<DetectedNativeDx9Dll>()
            for (dir in dirs) {
                if (!Files.isDirectory(dir.toPath(), LinkOption.NOFOLLOW_LINKS)) continue
                for (file in dir.listFiles().orEmpty()) {
                    if (!DirectX9DllValidator.isWhitelistedDllName(file.name)) continue
                    if (!Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)) continue
                    val validated = DirectX9DllValidator.validateNativeDll(file, file.name) ?: continue
                    val absPath = file.absolutePath
                    if (seenPaths.add(absPath)) {
                        detected += DetectedNativeDx9Dll(
                            dllBaseName = validated.dllBaseName,
                            file = file,
                        )
                    }
                }
            }
            return detected.sortedWith(compareBy({ it.dllBaseName }, { it.file.absolutePath }))
        }

        /** Generate registry and environment modes from one effective backend decision. */
        internal fun buildRendererDllOverrides(
            renderer: RendererBackend,
            stagedDxvk: DxvkStageSummary,
            candidates: List<HookDllCandidate>,
            disabledHookDlls: Set<String>,
            videoSafeMode: Boolean = false,
            nativeDirectX9BaseNames: Set<String> = emptySet(),
            previouslyManagedDirectX9BaseNames: Set<String> = emptySet(),
            importedDlls: Collection<String> = emptyList(),
        ): RendererDllOverrides {
            val disabled = disabledHookDlls.mapTo(hashSetOf(), ::normalizedDllBase)
            val common = stagedDxvk.commonStagedDlls.mapTo(hashSetOf(), ::normalizedDllBase)
            val asymmetric = stagedDxvk.asymmetricStagedDlls.mapTo(hashSetOf(), ::normalizedDllBase)
            val rendererDllBases = RENDERER_OVERRIDE_DLLS.mapTo(hashSetOf(), ::normalizedDllBase)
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
            val activeNativeDx9 = nativeDirectX9BaseNames
                .asSequence()
                .map(::normalizedDllBase)
                .filter { it.isNotBlank() && it !in disabled && it !in rendererDllBases }
                .toSortedSet()
            for (baseName in activeNativeDx9) {
                modes[baseName] = "n,b"
                patches += WineRegistryEntry(DLL_OVERRIDE_SECTION, baseName, "n,b")
            }
            val staleManagedDx9 = previouslyManagedDirectX9BaseNames
                .asSequence()
                .map(::normalizedDllBase)
                .filter { it.isNotBlank() && it !in activeNativeDx9 && it !in rendererDllBases }
                .toSortedSet()
            for (baseName in staleManagedDx9) {
                patches += WineRegistryEntry(DLL_OVERRIDE_SECTION, baseName, "", RegValueType.DELETE)
            }
            // qasf is an optional ASF source filter. Never disable its dependencies or a statically
            // imported module: Media Foundation / winegstreamer are also used by XAudio and XACT.
            if (videoSafeMode && importedDlls.none { normalizedDllBase(it) == "qasf" }) modes["qasf"] = ""
            modes["winedbg.exe"] = "d"
            modes["winemenubuilder.exe"] = "d"
            modes["tabtip.exe"] = "d"
            // Disable the game-local hook, not the builtin mode selected in its place.
            val activeCandidates = candidates.filterNot { normalizedDllBase(it.dllBaseName) in disabled }
            val overrides = HookDllScanner.buildWineDllOverrides(candidates = activeCandidates, extraOverrides = modes)
            return RendererDllOverrides(overrides, patches)
        }

        internal const val CNC_DDRAW_BASELINE_FILENAME = ".shiori_ddraw_ini.base"
        private const val CNC_DDRAW_EMPTY_BASELINE_SENTINEL = "; ShioriBox pristine cnc-ddraw baseline: none\n"

        internal data class CncDdrawTemplatePlan(
            val templateText: String?,
            val baselineSnapshotToPersist: String? = null,
        )

        internal fun resolveCncDdrawIniTemplate(
            componentIni: File?,
            prefixRoot: File,
            prefixIni: File,
        ): String? = resolveCncDdrawIniTemplatePlan(componentIni, prefixRoot, prefixIni).templateText

        internal fun resolveCncDdrawIniTemplatePlan(
            componentIni: File?,
            prefixRoot: File,
            prefixIni: File,
            baselineIni: File = File(prefixIni.parentFile, CNC_DDRAW_BASELINE_FILENAME),
        ): CncDdrawTemplatePlan {
            val fromComponent = componentIni?.takeIf {
                Files.isRegularFile(it.toPath(), LinkOption.NOFOLLOW_LINKS) &&
                    it.length() <= MAX_UPSTREAM_CNC_DDRAW_INI_BYTES
            }?.let { runCatching { it.readText(Charsets.UTF_8) }.getOrNull() }
            if (fromComponent != null) {
                return CncDdrawTemplatePlan(templateText = fromComponent, baselineSnapshotToPersist = null)
            }
            val fromBaseline = baselineIni.takeIf {
                runCatching { ArchiveExtractor.assertNoSymlinkAncestors(prefixRoot, it) }.isSuccess &&
                    Files.isRegularFile(it.toPath(), LinkOption.NOFOLLOW_LINKS) &&
                    it.length() <= MAX_UPSTREAM_CNC_DDRAW_INI_BYTES
            }?.let { runCatching { it.readText(Charsets.UTF_8) }.getOrNull() }
            if (fromBaseline != null) {
                val effectiveText = if (fromBaseline == CNC_DDRAW_EMPTY_BASELINE_SENTINEL || fromBaseline.isBlank()) {
                    null
                } else {
                    fromBaseline
                }
                return CncDdrawTemplatePlan(templateText = effectiveText, baselineSnapshotToPersist = null)
            }
            val fromPrefix = prefixIni.takeIf {
                runCatching { ArchiveExtractor.assertNoSymlinkAncestors(prefixRoot, it) }.isSuccess &&
                    Files.isRegularFile(it.toPath(), LinkOption.NOFOLLOW_LINKS) &&
                    it.length() <= MAX_UPSTREAM_CNC_DDRAW_INI_BYTES
            }?.let { runCatching { it.readText(Charsets.UTF_8) }.getOrNull() }
            return CncDdrawTemplatePlan(
                templateText = fromPrefix,
                baselineSnapshotToPersist = fromPrefix ?: CNC_DDRAW_EMPTY_BASELINE_SENTINEL,
            )
        }

        internal fun stageManagedCncDdrawIni(
            componentIni: File?,
            prefixRoot: File,
            prefixIni: File,
            hotfixDefaults: Map<String, String> = emptyMap(),
            hotfixSectionOverrides: Map<String, Map<String, String>> = emptyMap(),
            baselineIni: File = File(prefixIni.parentFile, CNC_DDRAW_BASELINE_FILENAME),
        ): String {
            val plan = resolveCncDdrawIniTemplatePlan(componentIni, prefixRoot, prefixIni, baselineIni)
            plan.baselineSnapshotToPersist?.let { snapshot ->
                ArchiveExtractor.writeTextIfChangedNoFollow(prefixRoot, baselineIni, snapshot)
            }
            val rendered = buildShioriCncDdrawIni(
                upstreamIniText = plan.templateText,
                hotfixDefaults = hotfixDefaults,
                hotfixSectionOverrides = hotfixSectionOverrides,
            )
            ArchiveExtractor.writeTextIfChangedNoFollow(prefixRoot, prefixIni, rendered)
            return rendered
        }

        private data class ValidatedCncDdrawSection(
            val displayName: String,
            val entries: LinkedHashMap<String, String>,
        )

        private fun isSafeCncDdrawSection(section: String): Boolean =
            section.none { it == '\r' || it == '\n' || it == '\u0000' || it == '[' || it == ']' } && !section.contains("..")

        private fun isSafeCncDdrawKey(key: String): Boolean =
            key.none { it == '\r' || it == '\n' || it == '\u0000' || it == '=' || it == '[' || it == ']' } && !key.contains("..")

        private fun isSafeCncDdrawValue(value: String): Boolean =
            value.none { it == '\r' || it == '\n' || it == '\u0000' } && !value.contains("..")

        internal fun buildShioriCncDdrawIni(
            upstreamIniText: String?,
            hotfixDefaults: Map<String, String> = emptyMap(),
            hotfixSectionOverrides: Map<String, Map<String, String>> = emptyMap(),
        ): String {
            val effectiveDefaults = LinkedHashMap(SHIORI_CNC_DDRAW_DEFAULTS)
            for ((rawKey, rawValue) in hotfixDefaults) {
                if (!isSafeCncDdrawKey(rawKey) || !isSafeCncDdrawValue(rawValue)) continue
                if (!HotfixRulesVerifier.isValidCncDdrawEntry(rawKey, rawValue)) continue
                val key = rawKey.trim().lowercase(Locale.ROOT)
                val value = rawValue.trim()
                if (key.isEmpty() || key == "savesettings") continue
                effectiveDefaults[key] = value
            }
            effectiveDefaults["savesettings"] = "0"
            val defaultRenderer = effectiveDefaults["renderer"] ?: "gdi"

            val validatedSections = LinkedHashMap<String, ValidatedCncDdrawSection>()
            for ((rawSection, rawEntries) in hotfixSectionOverrides) {
                if (!isSafeCncDdrawSection(rawSection)) continue
                if (!HotfixRulesVerifier.isValidCncDdrawSectionName(rawSection)) continue
                val trimmedSection = rawSection.trim()
                val sectionLower = trimmedSection.lowercase(Locale.ROOT)
                if (sectionLower.isEmpty() || sectionLower == "ddraw") continue
                val validEntries = LinkedHashMap<String, String>()
                for ((rawKey, rawValue) in rawEntries) {
                    if (!isSafeCncDdrawKey(rawKey) || !isSafeCncDdrawValue(rawValue)) continue
                    if (!HotfixRulesVerifier.isValidCncDdrawEntry(rawKey, rawValue)) continue
                    val key = rawKey.trim().lowercase(Locale.ROOT)
                    val value = rawValue.trim()
                    if (key.isEmpty() || key == "savesettings") continue
                    validEntries[key] = value
                }
                if (validEntries.isEmpty()) continue
                validatedSections.getOrPut(sectionLower) {
                    ValidatedCncDdrawSection(trimmedSection, LinkedHashMap())
                }.entries.putAll(validEntries)
            }

            fun appendBeforeTrailingBlanks(out: MutableList<String>, linesToAdd: List<String>) {
                if (linesToAdd.isEmpty()) return
                val trailingBlanks = mutableListOf<String>()
                while (out.isNotEmpty() && out.last().isEmpty()) {
                    trailingBlanks.add(out.removeAt(out.lastIndex))
                }
                out.addAll(linesToAdd)
                out.addAll(trailingBlanks)
            }

            fun appendDefaults(out: MutableList<String>, written: MutableSet<String>) {
                val pending = mutableListOf<String>()
                for ((k, v) in effectiveDefaults) {
                    if (written.add(k)) {
                        pending.add("$k=$v")
                    }
                }
                appendBeforeTrailingBlanks(out, pending)
            }

            fun appendRemainingSections(out: MutableList<String>, seenOverrideSections: Set<String>) {
                for ((sectionLower, override) in validatedSections) {
                    if (sectionLower in seenOverrideSections) continue
                    if (out.isNotEmpty() && out.last().isNotEmpty()) {
                        out.add("")
                    }
                    out.add("[${override.displayName}]")
                    for ((k, v) in override.entries) {
                        out.add("$k=$v")
                    }
                }
            }

            if (upstreamIniText.isNullOrBlank()) {
                val out = mutableListOf(
                    "; ShioriBox managed cnc-ddraw configuration",
                    "[ddraw]",
                )
                appendDefaults(out, linkedSetOf())
                appendRemainingSections(out, emptySet())
                return out.joinToString("\n") + "\n"
            }
            val normalized = upstreamIniText.removePrefix("\uFEFF")
                .replace("\r\n", "\n")
                .replace('\r', '\n')
            val lines = normalized.split('\n').let {
                if (it.isNotEmpty() && it.last().isEmpty()) it.dropLast(1) else it
            }
            val out = mutableListOf<String>()
            var currentSection: String? = null
            var seenDdrawSection = false
            val writtenDdrawKeys = linkedSetOf<String>()
            val seenOverrideSections = linkedSetOf<String>()
            val writtenSectionKeys = hashMapOf<String, MutableSet<String>>()

            fun flushCurrentSection() {
                val section = currentSection ?: return
                if (section == "ddraw") {
                    appendDefaults(out, writtenDdrawKeys)
                    return
                }
                val override = validatedSections[section] ?: return
                val written = writtenSectionKeys.getOrPut(section) { linkedSetOf() }
                val pending = mutableListOf<String>()
                for ((k, v) in override.entries) {
                    if (written.add(k)) {
                        pending.add("$k=$v")
                    }
                }
                appendBeforeTrailingBlanks(out, pending)
            }

            for (rawLine in lines) {
                val trimmed = rawLine.trim()
                val isComment = trimmed.isEmpty() || trimmed.startsWith(";") || trimmed.startsWith("#")
                val sectionHeaderName = if (!isComment && trimmed.startsWith("[")) {
                    val closeIdx = trimmed.indexOf(']')
                    if (closeIdx > 1) {
                        val trailing = trimmed.substring(closeIdx + 1).trim()
                        if (trailing.isEmpty() || trailing.startsWith(";") || trailing.startsWith("#")) {
                            trimmed.substring(1, closeIdx).trim().lowercase(Locale.ROOT)
                        } else null
                    } else null
                } else null
                if (sectionHeaderName != null) {
                    flushCurrentSection()
                    currentSection = sectionHeaderName
                    if (sectionHeaderName == "ddraw") {
                        seenDdrawSection = true
                    }
                    if (sectionHeaderName in validatedSections) {
                        seenOverrideSections.add(sectionHeaderName)
                    }
                    out.add(rawLine)
                    continue
                }
                if (!isComment) {
                    val eqIdx = rawLine.indexOf('=')
                    if (eqIdx > 0) {
                        val key = rawLine.substring(0, eqIdx).trim().lowercase(Locale.ROOT)
                        val section = currentSection
                        if (section == "ddraw" && key in effectiveDefaults) {
                            if (writtenDdrawKeys.add(key)) {
                                out.add("$key=${effectiveDefaults.getValue(key)}")
                            }
                            continue
                        }
                        if (section != null && section != "ddraw") {
                            if (key == "savesettings") {
                                val written = writtenSectionKeys.getOrPut(section) { linkedSetOf() }
                                if (written.add("savesettings")) {
                                    out.add("savesettings=0")
                                }
                                continue
                            }
                            val sectionOverride = validatedSections[section]
                            if (sectionOverride != null && key in sectionOverride.entries) {
                                val written = writtenSectionKeys.getOrPut(section) { linkedSetOf() }
                                if (written.add(key)) {
                                    out.add("$key=${sectionOverride.entries.getValue(key)}")
                                }
                                continue
                            }
                            if (key == "renderer") {
                                out.add("renderer=$defaultRenderer")
                                continue
                            }
                        }
                    }
                }
                out.add(rawLine)
            }
            flushCurrentSection()
            appendRemainingSections(out, seenOverrideSections)
            if (!seenDdrawSection) {
                val header = mutableListOf(
                    "; ShioriBox managed cnc-ddraw configuration",
                    "[ddraw]",
                )
                appendDefaults(header, linkedSetOf())
                header.add("")
                return (header + out).joinToString("\n") + "\n"
            }
            return out.joinToString("\n") + "\n"
        }

    }
}

internal fun warmRevision(file: File): String = "${file.absolutePath}:${file.length()}:${file.lastModified()}"
