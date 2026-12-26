package io.github.caqingtgas.shioribox.runtime

import android.content.Context
import android.os.Environment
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
import com.winlator.cmod.xserver.Window
import com.winlator.cmod.xserver.WindowManager
import com.winlator.cmod.xserver.XKeycode
import com.winlator.cmod.xserver.XServer
import io.github.caqingtgas.shioribox.core.dll.DirectX9DllValidator
import io.github.caqingtgas.shioribox.core.dll.HookDllScanner
import io.github.caqingtgas.shioribox.core.doctor.CrashContext
import io.github.caqingtgas.shioribox.core.doctor.CrashDoctorEngine
import io.github.caqingtgas.shioribox.core.doctor.DiagnosticBundleBuilder
import io.github.caqingtgas.shioribox.core.engine.AdrenoPresetRouter
import io.github.caqingtgas.shioribox.core.engine.EngineFingerprinter
import io.github.caqingtgas.shioribox.core.engine.GameDirectoryScanner
import io.github.caqingtgas.shioribox.core.locale.CjkProfileGenerator
import io.github.caqingtgas.shioribox.core.locale.FontConfigGenerator
import io.github.caqingtgas.shioribox.core.locale.RegValueType
import io.github.caqingtgas.shioribox.core.locale.WineRegistryEntry
import io.github.caqingtgas.shioribox.core.locale.WineRegistryPatcher
import io.github.caqingtgas.shioribox.core.manifest.Sha256Verifier
import io.github.caqingtgas.shioribox.core.model.AdrenoGeneration
import io.github.caqingtgas.shioribox.core.model.GameLocale
import io.github.caqingtgas.shioribox.core.model.HookDllCandidate
import io.github.caqingtgas.shioribox.core.model.PeArchitecture
import io.github.caqingtgas.shioribox.core.model.RendererBackend
import io.github.caqingtgas.shioribox.core.model.TranslatorPreset
import io.github.caqingtgas.shioribox.core.model.VulkanDriverMode
import io.github.caqingtgas.shioribox.core.model.WineRuntimeMode
import io.github.caqingtgas.shioribox.core.pe.PeInspector
import io.github.caqingtgas.shioribox.core.rules.HotfixLaunchEnvPolicy
import io.github.caqingtgas.shioribox.core.rules.HotfixRulesHolder
import io.github.caqingtgas.shioribox.core.rules.HotfixRulesVerifier
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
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

internal data class DetectedNativeDx9Dll(
    val dllBaseName: String,
    val file: File,
)

private data class DxvkFiles(val x64: Map<String, File> = emptyMap(), val x32: Map<String, File> = emptyMap()) {
    val summary get() = DxvkStageSummary(x64.keys, x32.keys)
}

private data class WarmWineServer(
    val signature: WarmServerSignature,
    val container: WineContainer,
    val identity: WineProcessIdentity,
    val expiresAtNanos: Long,
)

sealed class WarmServerResetResult {
    data object ResetOk : WarmServerResetResult()
    data object DeferredSessionActive : WarmServerResetResult()
    data class CleanupFailed(val detail: String) : WarmServerResetResult()
}

private data class ActiveWineContainer(val container: WineContainer, val scope: WineProcessScope)

internal class LauncherHandoff(private val quietNanos: Long = TimeUnit.MILLISECONDS.toNanos(650)) {
    private var quietSince: Long? = null

    fun shouldWait(nowNanos: Long, launcherExitCode: Int, stopRequested: Boolean, hasGame: Boolean): Boolean {
        if (launcherExitCode != 0 || stopRequested) return false
        if (hasGame) {
            quietSince = null
            return true
        }
        val quietStart = quietSince ?: nowNanos.also { quietSince = it }
        return nowNanos - quietStart < quietNanos
    }
}

internal data class Box64NoDynarecPlan(
    val rangeSpec: String,
    val reason: String,
    val targetNames: List<String>,
)

private data class PreparedRuntimeLaunch(
    val plan: PreparedLaunchPlan,
    val signature: WarmServerSignature,
    val safeResolution: String,
    val reusedIdentity: WineProcessIdentity?,
    val windowsExePath: String,
    val box64NoDynarecHeader: String? = null,
    val storageMode: String = "OTHER(Z:)",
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
        private var maintenanceActive = false
        private var lastActiveContainer: ActiveWineContainer? = null
        private const val MAINTENANCE_IN_PROGRESS = "底座正在维护，请稍候完成后再启动"
        private const val MAINTENANCE_SESSION_ACTIVE = "当前有游戏正在运行，请先退出后再维护底座"
        private const val CLEANUP_NOT_CONFIRMED = "无法确认旧 Wine 进程和服务端锁已释放，未清理套接字或离线修改注册表"
        private const val CDROM_MARKER = ".shiori_virtual_cdrom_e"
        private const val FAST_GAMES_DRIVE_MARKER = ".shiori_fast_games_f"
        internal const val MANAGED_DX9_OVERRIDES_MARKER = ".shiori_managed_dx9_overrides"
        private const val MAX_MANAGED_DX9_MARKER_BYTES = 16 * 1024L
        private const val MAX_UPSTREAM_CNC_DDRAW_INI_BYTES = 512 * 1024L
        internal const val WINED3D_GL_CONFIG =
            "csmt=0x3,strict_shader_math=0x1,VideoMemorySize=2048,VideoPciVendorID=0x10de,VideoPciDeviceID=0x06c0,renderer=gl"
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
        private var resetWarmOnExit = false
        private var warmServer: WarmWineServer? = null
        private var warmExpiry: ScheduledFuture<*>? = null
        private const val WARM_IDLE_SECONDS = 180L
        private const val WARM_READY_TIMEOUT_MS = 1_200L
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
        private val warmExpiryExecutor = ScheduledThreadPoolExecutor(1) { work ->
            Thread(work, "shioribox-wine-expiry").apply { isDaemon = true }
        }.apply { removeOnCancelPolicy = true }
        private val activeSessionHolder = AtomicReference<ActiveVnSession?>(null)
        private val RENDERER_OVERRIDE_DLLS = listOf(
            "ddraw.dll", "d3d8.dll", "d3d9.dll", "d3d10.dll", "d3d10_1.dll", "d3d10core.dll", "d3d11.dll", "dxgi.dll",
        )
        private val DXVK_DLLS = RENDERER_OVERRIDE_DLLS.filterNot { it == "ddraw.dll" }
        private const val DLL_OVERRIDE_SECTION = "Software\\Wine\\DllOverrides"
        private const val SESSION_ACQUIRE_TIMEOUT_MS = 4_000L
        private const val SESSION_TAP_HOLD_MS = 50L
        private val inFlightCanvasCaptures = AtomicInteger(0)
        private val prefixMutationGeneration = AtomicLong(0L)
        private const val MAX_INFLIGHT_CANVAS_CAPTURES = 2

        /** Monotonic counter incremented whenever a session cold-prepares or maintains the shared Wine prefix. */
        fun currentPrefixGeneration(): Long = prefixMutationGeneration.get()

        internal fun recordPrefixMutation(): Long = prefixMutationGeneration.incrementAndGet()
        private val sessionTapExecutor = ScheduledThreadPoolExecutor(1) { work ->
            Thread(work, "shioribox-input-release").apply { isDaemon = true }
        }.apply { removeOnCancelPolicy = true }

        /**
         * Hard caller-side deadline wrapper around [VnDisplaySurfaceHost.captureCanvasSnapshot] so
         * even an uninterruptible monitor lock (e.g. `Drawable.renderLock`) or slow JPEG compression
         * can NEVER delay session teardown, HangXRay, or starting the next game.
         */
        internal fun runBoundedCanvasCapture(
            totalTimeoutMs: Long,
            capture: () -> CanvasFrameSnapshot?,
        ): CanvasFrameSnapshot? {
            val budgetMs = totalTimeoutMs.coerceIn(30L, 500L)
            if (inFlightCanvasCaptures.incrementAndGet() > MAX_INFLIGHT_CANVAS_CAPTURES) {
                inFlightCanvasCaptures.decrementAndGet()
                return CanvasFrameSnapshot(
                    jpegBytes = null,
                    width = 0,
                    height = 0,
                    source = "timeout",
                    blackRatio = -1f,
                    meanLuma = -1f,
                    captureMs = 0L,
                    error = "capture_worker_busy",
                )
            }
            val startNs = System.nanoTime()
            val latch = CountDownLatch(1)
            val resultRef = AtomicReference<CanvasFrameSnapshot?>(null)
            val worker = Thread({
                try {
                    resultRef.set(runCatching(capture).getOrNull())
                } finally {
                    latch.countDown()
                    inFlightCanvasCaptures.decrementAndGet()
                }
            }, "shioribox-canvas-snap").apply { isDaemon = true }
            worker.start()
            val completed = try {
                latch.await(budgetMs, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                false
            }
            if (!completed) {
                worker.interrupt()
                val elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs).coerceAtLeast(0L)
                return CanvasFrameSnapshot(
                    jpegBytes = null,
                    width = 0,
                    height = 0,
                    source = "timeout",
                    blackRatio = -1f,
                    meanLuma = -1f,
                    captureMs = elapsed,
                    error = "capture_caller_timeout",
                )
            }
            return resultRef.get()
        }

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

        private data class CdRomMapping(val link: File, val marker: File, val markerTarget: String?, val target: String?) {
            val linkExists get() = Files.exists(link.toPath(), LinkOption.NOFOLLOW_LINKS)
            val owned get() = markerTarget != null && (!linkExists || target == markerTarget)
        }

        private fun readCdRomMapping(winePrefix: File): CdRomMapping {
            val link = File(winePrefix, "dosdevices/e:")
            val marker = File(winePrefix, CDROM_MARKER)
            val markerTarget = if (Files.isRegularFile(marker.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                marker.readText().takeIf { it.isNotEmpty() && File(it).isAbsolute }
            } else null
            val linkTarget = if (Files.isSymbolicLink(link.toPath())) Files.readSymbolicLink(link.toPath()).toString() else null
            return CdRomMapping(link, marker, markerTarget, linkTarget)
        }

        internal fun setVirtualCdRom(
            prefixRoot: File,
            winePrefix: File,
            canonicalGameDir: File?,
            onExternalMapping: () -> Unit = {},
            patchDrive: (Boolean?) -> Unit = {},
        ) {
            if (canonicalGameDir != null) {
                require(canonicalGameDir == canonicalGameDir.canonicalFile && canonicalGameDir.isDirectory) {
                    "虚拟光驱必须指向已校验的游戏目录"
                }
            }
            val dosdevices = File(winePrefix, "dosdevices")
            ArchiveExtractor.createDirectoriesNoFollow(prefixRoot, dosdevices)
            val mapping = readCdRomMapping(winePrefix)
            val link = mapping.link.toPath()
            if (mapping.linkExists && !mapping.owned) {
                if (canonicalGameDir != null) onExternalMapping()
                patchDrive(null)
                return
            }
            if (canonicalGameDir == null) {
                if (!mapping.owned) {
                    patchDrive(null)
                    return
                }
                Files.deleteIfExists(link)
                // Leave the marker on a failed registry write so the next launch retries it.
                patchDrive(false)
                Files.deleteIfExists(mapping.marker.toPath())
                return
            }

            if (!mapping.linkExists || mapping.target != canonicalGameDir.path) {
                Files.deleteIfExists(link)
                Files.createSymbolicLink(link, canonicalGameDir.toPath())
                try {
                    ArchiveExtractor.writeTextIfChangedNoFollow(prefixRoot, mapping.marker, canonicalGameDir.path)
                } catch (err: Throwable) {
                    runCatching {
                        Files.deleteIfExists(link)
                        mapping.target?.let { Files.createSymbolicLink(link, File(it).toPath()) }
                    }
                    throw err
                }
            }
            patchDrive(true)
        }

        internal fun ensureFastGamesDriveLink(
            prefixRoot: File,
            winePrefix: File,
            fastGamesDir: File,
            symlinkCreator: (File, String) -> Unit = { linkFile, target ->
                Files.deleteIfExists(linkFile.toPath())
                Files.createSymbolicLink(linkFile.toPath(), File(target).toPath())
            },
            onExternalMapping: () -> Unit = {},
        ): Boolean {
            fastGamesDir.mkdirs()
            val fastCanon = fastGamesDir.canonicalFile
            require(fastCanon.isDirectory) { "内部高速目录无效：${fastGamesDir.absolutePath}" }
            val dosdevices = File(winePrefix, "dosdevices")
            ArchiveExtractor.createDirectoriesNoFollow(prefixRoot, dosdevices)
            val linkFile = File(dosdevices, "f:")
            val link = linkFile.toPath()
            val marker = File(winePrefix, FAST_GAMES_DRIVE_MARKER)
            val markerTarget = if (Files.isRegularFile(marker.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                marker.readText().takeIf { it.isNotEmpty() && File(it).isAbsolute }
            } else null
            val linkExists = Files.exists(link, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(link)
            val linkTarget = if (Files.isSymbolicLink(link)) Files.readSymbolicLink(link).toString() else null

            if (linkExists && Files.isSymbolicLink(link) && linkTarget == fastCanon.path) {
                ArchiveExtractor.writeTextIfChangedNoFollow(prefixRoot, marker, fastCanon.path)
                return true
            }
            val owned = markerTarget != null && (!linkExists || (Files.isSymbolicLink(link) && linkTarget == markerTarget))
            if (linkExists && !owned) {
                onExternalMapping()
                return false
            }

            symlinkCreator(linkFile, fastCanon.path)
            try {
                ArchiveExtractor.writeTextIfChangedNoFollow(prefixRoot, marker, fastCanon.path)
            } catch (err: Throwable) {
                runCatching {
                    Files.deleteIfExists(link)
                    linkTarget?.let { symlinkCreator(linkFile, it) }
                }
                throw err
            }
            return true
        }

        internal fun storageModeLabelForDosPath(windowsDosPath: String): String = when {
            windowsDosPath.startsWith("F:\\", ignoreCase = true) -> "FAST_INTERNAL(F:)"
            windowsDosPath.startsWith("D:\\", ignoreCase = true) -> "EXTERNAL_FUSE(D:)"
            else -> "OTHER(Z:)"
        }

        internal fun withMenuBuilderDisabled(overrides: String): String {
            val configured = overrides.split(';').any { entry ->
                '=' in entry && entry.substringBefore('=').split(',').any {
                    it.trim().trimStart('*').equals("winemenubuilder.exe", ignoreCase = true)
                }
            }
            return if (configured) overrides else listOf(overrides, "winemenubuilder.exe=d")
                .filter(String::isNotBlank).joinToString(";")
        }

        private fun normalizedDllBase(value: String): String =
            value.trim().lowercase(Locale.ROOT).removePrefix("*").removeSuffix(".dll")

        private fun isDxvk(renderer: RendererBackend): Boolean =
            renderer == RendererBackend.DXVK_MODERN || renderer == RendererBackend.DXVK_SAREK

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
            if (videoSafeMode) {
                modes["winegstreamer"] = ""
                modes["mfplat"] = ""
            }
            // Disable the game-local hook, not the builtin mode selected in its place.
            val activeCandidates = candidates.filterNot { normalizedDllBase(it.dllBaseName) in disabled }
            val overrides = HookDllScanner.buildWineDllOverrides(candidates = activeCandidates, extraOverrides = modes)
            return RendererDllOverrides(overrides, patches)
        }

        internal fun readManagedDirectX9Overrides(prefixRoot: File, winePrefix: File): Set<String> {
            val marker = File(winePrefix, MANAGED_DX9_OVERRIDES_MARKER)
            if (runCatching { ArchiveExtractor.assertNoSymlinkAncestors(prefixRoot, marker) }.isFailure) {
                return emptySet()
            }
            val path = marker.toPath()
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || marker.length() > MAX_MANAGED_DX9_MARKER_BYTES) {
                return emptySet()
            }
            return runCatching {
                marker.readText(Charsets.UTF_8)
                    .lineSequence()
                    .map(::normalizedDllBase)
                    .filter { DirectX9DllValidator.isWhitelistedDllName("$it.dll") }
                    .toSortedSet()
            }.getOrDefault(emptySet())
        }

        internal fun writeManagedDirectX9Overrides(prefixRoot: File, winePrefix: File, activeBaseNames: Set<String>) {
            val marker = File(winePrefix, MANAGED_DX9_OVERRIDES_MARKER)
            ArchiveExtractor.assertNoSymlinkAncestors(prefixRoot, marker)
            val normalized = activeBaseNames
                .asSequence()
                .map(::normalizedDllBase)
                .filter { DirectX9DllValidator.isWhitelistedDllName("$it.dll") }
                .toSortedSet()
            if (normalized.isEmpty()) {
                if (Files.exists(marker.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                    Files.deleteIfExists(marker.toPath())
                }
            } else {
                ArchiveExtractor.writeTextIfChangedNoFollow(
                    rootDir = prefixRoot,
                    target = marker,
                    content = normalized.joinToString("\n") + "\n",
                )
            }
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

        internal fun applyProcessEnvironment(target: MutableMap<String, String>, planned: Map<String, String>) {
            target.putAll(planned)
            if ("WINE_NO_DUPLICATE_EXPLORER" !in planned) {
                target.remove("WINE_NO_DUPLICATE_EXPLORER")
            }
            if ("WINE_D3D_CONFIG" !in planned) {
                target.remove("WINE_D3D_CONFIG")
            }
            if ("BOX64_NODYNAREC" !in planned) {
                target.remove("BOX64_NODYNAREC")
            }
            target.remove("BOX64_NODYNAREC_DELAY")
        }

        internal fun applyFexCoreEnv(env: MutableMap<String, String>, request: VnLaunchRequest) {
            val performance = request.translatorPreset == TranslatorPreset.PERFORMANCE
            val tso = if (performance) "0" else "1"
            env["HODLL"] = "libwow64fex.dll"
            env["FEX_MONOHACKS"] = "1"
            env["FEX_SMC_CHECKS"] = "mtrack"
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

        private val HOTFIX_FORBIDDEN_RUNTIME_ENV_KEYS = setOf(
            "LD_PRELOAD",
            "LD_LIBRARY_PATH",
            "PATH",
            "WINESERVER",
            "WINEPREFIX",
            "WINELOADER",
            "WINEDLLPATH",
            "WINEDLLOVERRIDES",
            "WINE_NO_DUPLICATE_EXPLORER",
            "WRAPPER_DISABLE_PLACED",
            "BOX64_NODYNAREC_DELAY",
            "HOME",
            "USER",
            "TMPDIR",
            "PREFIX",
            "DISPLAY",
            "VK_ICD_FILENAMES",
            "CNC_DDRAW_CONFIG_FILE",
        )
        private val ALLOWED_WRAPPER_LOG_LEVEL_TOKENS = setOf("info", "error", "shader", "validation", "bcn")
        private val REQUIRED_DXVK_BLACKLIST_TOKENS = setOf("VK_EXT_swapchain_maintenance1", "VK_KHR_present_id")

        private fun isSafeHotfixEnvMutation(
            key: String,
            value: String?,
            renderer: RendererBackend,
        ): Boolean {
            if (!HotfixRulesVerifier.isAllowedHotfixEnvMutation(key, value)) return false
            val upperKey = key.uppercase(Locale.ROOT)
            if (upperKey in HOTFIX_FORBIDDEN_RUNTIME_ENV_KEYS) return false
            if (upperKey == "WRAPPER_LOG_LEVEL" && value != null) {
                val tokens = value.split(',').map { it.trim().lowercase(Locale.ROOT) }.filter { it.isNotEmpty() }
                if (tokens.isEmpty() || tokens.any { it !in ALLOWED_WRAPPER_LOG_LEVEL_TOKENS }) return false
            }
            if (upperKey == "WRAPPER_EXTENSION_BLACKLIST") {
                if (value == null) {
                    if (isDxvk(renderer)) return false
                } else {
                    if (',' in value) return false
                    if (isDxvk(renderer)) {
                        val tokens = value.split(';').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
                        if (!tokens.containsAll(REQUIRED_DXVK_BLACKLIST_TOKENS)) return false
                    }
                }
            }
            return true
        }

        internal fun applyHotfixLaunchEnvPolicies(
            env: MutableMap<String, String>,
            renderer: RendererBackend,
            useArm64Ec: Boolean,
            engineId: String,
            gpuGeneration: AdrenoGeneration,
            policies: List<HotfixLaunchEnvPolicy>,
        ): List<String> {
            if (policies.isEmpty()) return emptyList()
            val appliedPolicyIds = mutableListOf<String>()
            var anyBox64Mmap32Mutated = false
            for (policy in policies) {
                val rendererMatch = policy.renderers.isEmpty() || renderer in policy.renderers
                val arm64Match = policy.useArm64Ec == null || policy.useArm64Ec == useArm64Ec
                val engineMatch = policy.engineIds.isEmpty() || policy.engineIds.any { it.equals(engineId, ignoreCase = true) }
                val gpuMatch = policy.gpuGenerations.isEmpty() || gpuGeneration in policy.gpuGenerations
                if (!rendererMatch || !arm64Match || !engineMatch || !gpuMatch) continue

                var mutated = false

                for (key in policy.unsetEnv) {
                    if (isSafeHotfixEnvMutation(key, null, renderer)) {
                        env.remove(key)
                        mutated = true
                        if (key == "BOX64_MMAP32") anyBox64Mmap32Mutated = true
                    }
                }
                for ((key, value) in policy.setEnv) {
                    if (isSafeHotfixEnvMutation(key, value, renderer)) {
                        env[key] = value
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
                env["DXVK_ASYNC"] = "1"
                env["DXVK_GPLASYNCCACHE"] = "1"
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

        internal fun shouldRetainWarmServer(
            forceCold: Boolean,
            isRegistryHelper: Boolean,
            userStopped: Boolean,
            exitCode: Int,
        ): Boolean = !forceCold && !isRegistryHelper && (userStopped || exitCode == 0)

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
        ): WarmServerSignature = WarmServerSignature(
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

        private const val BOX64_LAUNCHER_MAX_BYTES = 512L * 1024L
        private const val BOX64_NODYNAREC_PAGE_BYTES = 0x1000L
        private const val BOX64_NODYNAREC_MAX_ENVELOPE_BYTES = 64L * 1024L
        private const val BOX64_NODYNAREC_MIN_VA = 0x10000L
        private const val BOX64_NODYNAREC_MAX_VA = 0xFFFF_F000L
        internal const val BOX64_NODYNAREC_FALLBACK_RANGE = "0x400000-0x410000"
        private const val MAX_SIBLING_SCAN_ENTRIES = 512
        private val LAUNCHER_STEM_SUFFIX_REGEX = Regex(
            "(?:[_-]|\\s)*(?:cn|chs|cht|sc|tc|zh|en|jp|patch|loader|launcher|hook|mod|inject|injector)$",
            RegexOption.IGNORE_CASE,
        )

        /**
         * Detects a generic 32-bit non-graphics cross-process launcher (such as a translation or
         * compatibility DLL injector that traps a sibling executable's OEP with `EB FE` and patches
         * it via `WriteProcessMemory` / `process_vm_writev`) and computes a tight `BOX64_NODYNAREC`
         * interpreter window covering the sibling target's OEP page(s).
         *
         * Must NEVER emit `BOX64_NODYNAREC_DELAY` (Box64 0.4.4 clears the range on the 2nd pthread,
         * which Wine's DLL initialization creates before the child executable reaches its OEP).
         */
        internal fun resolveBox64NoDynarecPlan(
            executableFile: File,
            workingDir: File,
            useArm64Ec: Boolean,
        ): Box64NoDynarecPlan? {
            if (useArm64Ec) return null
            val exePath = executableFile.toPath()
            if (!Files.isRegularFile(exePath, LinkOption.NOFOLLOW_LINKS)) return null
            if (GameDirectoryScanner.isRegistryHelper(executableFile)) return null
            val dirPath = workingDir.toPath()
            if (!Files.isDirectory(dirPath, LinkOption.NOFOLLOW_LINKS)) return null

            val launcherPe = PeInspector.inspect(executableFile)
            if (!launcherPe.isValidPe || launcherPe.architecture != PeArchitecture.X86_32) return null
            val hasGraphicsImport = launcherPe.usesDirect3d9 ||
                launcherPe.usesDirect3d11 ||
                launcherPe.usesDirectDraw ||
                launcherPe.requiresD3dx9 ||
                "opengl32.dll" in launcherPe.importedDlls
            if (hasGraphicsImport) return null

            val importsPsapi = "psapi.dll" in launcherPe.importedDlls
            val exeSize = executableFile.length()
            val isSmallLauncher = exeSize in 1L until BOX64_LAUNCHER_MAX_BYTES
            if (!importsPsapi && !isSmallLauncher) return null

            val selfCanon = runCatching { executableFile.canonicalPath }.getOrDefault(executableFile.absolutePath)
            var hasCompanionDll = false
            val siblingExes = mutableListOf<File>()
            val entries = workingDir.listFiles().orEmpty()
            var scanned = 0
            for (child in entries) {
                if (scanned >= MAX_SIBLING_SCAN_ENTRIES) break
                scanned++
                if (!Files.isRegularFile(child.toPath(), LinkOption.NOFOLLOW_LINKS)) continue
                val ext = child.extension.lowercase(Locale.ROOT)
                if (ext == "dll") {
                    hasCompanionDll = true
                } else if (ext == "exe") {
                    val childCanon = runCatching { child.canonicalPath }.getOrDefault(child.absolutePath)
                    if (childCanon == selfCanon || child.name.equals(executableFile.name, ignoreCase = true)) continue
                    if (GameDirectoryScanner.isRegistryHelper(child)) continue
                    siblingExes.add(child)
                }
            }
            if (!hasCompanionDll || siblingExes.isEmpty()) return null

            data class SiblingCandidate(val file: File, val entryPointVa: Long?)
            val x86Siblings = siblingExes.mapNotNull { sib ->
                val pe = PeInspector.inspect(sib)
                if (pe.architecture == PeArchitecture.X86_32) {
                    val validVa = pe.entryPointVa?.takeIf { it in BOX64_NODYNAREC_MIN_VA..BOX64_NODYNAREC_MAX_VA }
                    SiblingCandidate(sib, validVa)
                } else null
            }
            if (x86Siblings.isEmpty()) return null

            val primaryCanonSet = runCatching {
                GameDirectoryScanner.discoverPrimaryExecutables(workingDir)
                    .mapTo(hashSetOf()) { runCatching { it.canonicalPath }.getOrDefault(it.absolutePath) }
            }.getOrDefault(emptySet())
            val prioritized = x86Siblings.filter {
                runCatching { it.file.canonicalPath }.getOrDefault(it.file.absolutePath) in primaryCanonSet
            }.ifEmpty { x86Siblings }

            val pagesWithTarget = prioritized.mapNotNull { cand ->
                val va = cand.entryPointVa ?: return@mapNotNull null
                val start = va and -BOX64_NODYNAREC_PAGE_BYTES
                val end = start + BOX64_NODYNAREC_PAGE_BYTES
                if (start > 0L && end > start) Triple(cand, start, end) else null
            }

            fun formatRange(start: Long, end: Long): String =
                "0x${start.toString(16)}-0x${end.toString(16)}"

            val (rangeSpec, selectedNames, reasonSuffix) = if (pagesWithTarget.isEmpty()) {
                Triple(
                    BOX64_NODYNAREC_FALLBACK_RANGE,
                    prioritized.map { it.file.name }.sorted(),
                    "fallback_no_oep",
                )
            } else {
                val minStart = pagesWithTarget.minOf { it.second }
                val maxEnd = pagesWithTarget.maxOf { it.third }
                if (maxEnd - minStart <= BOX64_NODYNAREC_MAX_ENVELOPE_BYTES) {
                    Triple(
                        formatRange(minStart, maxEnd),
                        pagesWithTarget.map { it.first.file.name }.sorted(),
                        "oep_envelope",
                    )
                } else {
                    val strippedStem = LAUNCHER_STEM_SUFFIX_REGEX
                        .replace(executableFile.nameWithoutExtension, "")
                        .trim()
                    val stemMatches = if (strippedStem.isNotEmpty()) {
                        pagesWithTarget.filter {
                            it.first.file.nameWithoutExtension.equals(strippedStem, ignoreCase = true)
                        }
                    } else emptyList()
                    if (stemMatches.size == 1) {
                        val hit = stemMatches.first()
                        Triple(
                            formatRange(hit.second, hit.third),
                            listOf(hit.first.file.name),
                            "oep_stem_match",
                        )
                    } else {
                        Triple(
                            BOX64_NODYNAREC_FALLBACK_RANGE,
                            prioritized.map { it.file.name }.sorted(),
                            "fallback_envelope_exceeded",
                        )
                    }
                }
            }
            if (!HotfixRulesVerifier.isValidBox64NoDynarecRange(rangeSpec)) return null
            val trigger = if (importsPsapi) "psapi_launcher" else "small_launcher"
            return Box64NoDynarecPlan(
                rangeSpec = rangeSpec,
                reason = "$trigger:$reasonSuffix",
                targetNames = selectedNames,
            )
        }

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

        internal fun findRegularFile(dir: File, exactName: String): File? {
            if (!Files.isDirectory(dir.toPath(), LinkOption.NOFOLLOW_LINKS)) return null
            return dir.walkTopDown()
                .onEnter { Files.isDirectory(it.toPath(), LinkOption.NOFOLLOW_LINKS) }
                .firstOrNull {
                    it.name.equals(exactName, ignoreCase = true) &&
                        Files.isRegularFile(it.toPath(), LinkOption.NOFOLLOW_LINKS)
                }
        }

        // Warm-state transitions and expiry use the same lock as session-slot transitions.
        private fun forgetWarmServerLocked() {
            warmExpiry?.cancel(false)
            warmExpiry = null
            warmServer = null
        }

        internal val HEARTBEAT_MILESTONES_MS = longArrayOf(5_000L, 15_000L, 30_000L, 60_000L)

        internal fun isVisibleGameWindow(className: String, title: String, width: Int, height: Int): Boolean {
            if (width < 48 || height < 32) return false
            val windowClasses = className.lowercase(Locale.ROOT).split('\u0000', ' ', '\t', '\r', '\n')
            val shellClasses = setOf("explorer.exe", "desktop", "progman", "workerw", "shell_traywnd", "shell_secondarytraywnd")
            return windowClasses.none { it in shellClasses } &&
                !title.trim().endsWith("Wine desktop", ignoreCase = true)
        }

        internal fun isEligibleFirstWindow(
            window: Window,
            rootWindow: Window?,
            screenWidth: Int = Int.MAX_VALUE,
            screenHeight: Int = Int.MAX_VALUE,
        ): Boolean {
            if (window === rootWindow || !window.isInputOutput) return false
            if (window.attributes?.isMapped != true) return false
            val chain = ArrayList<Window>(8)
            var cursor: Window? = window
            var depth = 0
            while (cursor != null && cursor !== rootWindow && depth < 64) {
                if (cursor.attributes?.isMapped != true) return false
                chain.add(cursor)
                cursor = cursor.parent
                depth++
            }
            if (rootWindow != null && cursor !== rootWindow) return false
            var parentX = 0
            var parentY = 0
            var clipX1 = 0
            var clipY1 = 0
            var clipX2 = screenWidth.coerceAtLeast(0)
            var clipY2 = screenHeight.coerceAtLeast(0)
            for (i in chain.size - 1 downTo 0) {
                val node = chain[i]
                val x = parentX + node.x.toInt()
                val y = parentY + node.y.toInt()
                val nx2 = (x.toLong() + node.width.toInt().toLong()).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                val ny2 = (y.toLong() + node.height.toInt().toLong()).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                clipX1 = maxOf(clipX1, x)
                clipY1 = maxOf(clipY1, y)
                clipX2 = minOf(clipX2, nx2)
                clipY2 = minOf(clipY2, ny2)
                if (clipX2 <= clipX1 || clipY2 <= clipY1) return false
                parentX = x
                parentY = y
            }
            val title = window.netWmName.orEmpty().ifBlank { window.name.orEmpty() }
            return isVisibleGameWindow(window.className.orEmpty(), title, clipX2 - clipX1, clipY2 - clipY1)
        }

        internal fun shouldReuseRecentGlCanvas(
            snapshot: CanvasFrameSnapshot?,
            capturedAtNanos: Long,
            nowNanos: Long,
            maxAgeMs: Long = 3_000L,
        ): Boolean {
            if (snapshot == null || snapshot.source != "gl" || snapshot.jpegBytes?.isNotEmpty() != true) return false
            if (capturedAtNanos <= 0L || maxAgeMs < 0L) return false
            val ageNanos = nowNanos - capturedAtNanos
            if (ageNanos < 0L) return false
            return TimeUnit.NANOSECONDS.toMillis(ageNanos) in 0L..maxAgeMs
        }

        private fun releaseMaintenanceSlot() {
            synchronized(sessionStateLock) {
                maintenanceActive = false
                sessionStateLock.notifyAll()
            }
        }

        private fun releaseSessionSlot() {
            synchronized(sessionStateLock) {
                sessionActive = false
                resetWarmOnExit = false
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
        val container = resolveWineContainer(request)
        val logsDir = runtimeManager.getLogsDir()
        synchronized(sessionStateLock) {
            check(!maintenanceActive) { MAINTENANCE_IN_PROGRESS }
            check(!sessionActive) { "当前游戏会话仍在运行或清理" }
            sessionActive = true
        }
        var prepared = false
        try {
            return prepareLaunch(request, onStage, sessionId, container).plan.also { prepared = true }
        } finally {
            // Reserve the slot until any deferred reset has finished, but don't block a caller
            // from checking the slot while a wineserver command or process scan runs.
            val cleanup = synchronized(sessionStateLock) {
                (!prepared || resetWarmOnExit).also { if (!it) releaseSessionSlot() }
            }
            if (cleanup) {
                try {
                    discardWarmServer(container, logsDir)
                } finally {
                    releaseSessionSlot()
                }
            }
        }
    }

    private fun resolveWineContainer(request: VnLaunchRequest): WineContainer {
        val useArm64Ec = request.wineRuntime == WineRuntimeMode.ARM64EC_FEX &&
            runtimeManager.hasArm64EcWine() && runtimeManager.findFexCoreDlls() != null
        return wineContainer(useArm64Ec)
    }

    private fun wineContainer(useArm64Ec: Boolean) = WineContainer(
        useArm64Ec, runtimeManager.getWineRoot(useArm64Ec), runtimeManager.getImageFsRoot(), runtimeManager.getPrefixDir(),
    )

    private fun prepareLaunch(
        request: VnLaunchRequest,
        onStage: (String) -> Unit,
        sessionId: String,
        container: WineContainer,
    ): PreparedRuntimeLaunch {
        val logsDir = runtimeManager.getLogsDir()
        val t0 = System.currentTimeMillis()
        val activeHotfix = HotfixRulesHolder.current()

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
        val useArm64Ec = container.useArm64Ec
        val wineRoot = container.wineRoot
        val wineBin = container.wineBin
        val imageFsRoot = container.imageFsRoot
        val box64Bin = container.box64Bin
        if (request.wineRuntime == WineRuntimeMode.ARM64EC_FEX && !useArm64Ec) {
            val reason = if (!runtimeManager.hasArm64EcWine()) "Proton ARM64EC not installed" else "FEXCore not installed"
            fallbackNotes.add("ARM64EC_FEX -> WOW64_BOX64 ($reason)")
            LauncherLogger.info(logsDir, "Fallback", "${request.gameTitle}: $reason, falling back to WOW64_BOX64")
        }
        require(wineBin.isFile) { "缺少 Proton 引擎二进制：${wineBin.absolutePath}" }
        if (!useArm64Ec) require(box64Bin.isFile) { "缺少 Box64 转译器二进制：${box64Bin.absolutePath}" }
        val fexDlls = if (useArm64Ec) {
            checkNotNull(runtimeManager.findFexCoreDlls()) { "FEXCore not installed" }
        } else null

        val prefixRoot = container.prefixRoot
        val winePrefix = container.winePrefix
        val userReg = File(winePrefix, "user.reg")
        val systemReg = File(winePrefix, "system.reg")
        val driveC = File(winePrefix, "drive_c")
        val wineFontsDir = File(driveC, "windows/Fonts")
        val syswow64Dir = File(driveC, "windows/syswow64")
        val system32Dir = File(driveC, "windows/system32")
        val etcFontsDir = File(imageFsRoot, "usr/etc/fonts")
        val fontCacheDir = File(imageFsRoot, "usr/var/cache/fontconfig")
        val wrapperCacheDir = File(imageFsRoot, "usr/var/cache")
        val effectiveLocale = CjkProfileGenerator.resolveEffectiveLocale(request.locale)
        val safeResolution = safeLaunchResolution(request.resolution)
        val cdRomDir = gameDirCanon.takeIf { request.mountVirtualCdRom }

        onStage("校验容器与 Wine 系统运行库…")
        val userRegPatches = buildRuntimeUserRegPatches(effectiveLocale, request.virtualDesktop, safeResolution)

        // 5. Auto-fallback Vulkan driver & renderer if optional components aren't installed yet
        if (request.vulkanDriver == VulkanDriverMode.TURNIP) {
            fallbackNotes.add("VulkanDriver TURNIP -> SYSTEM")
            LauncherLogger.info(logsDir, "Fallback", "${request.gameTitle}: TURNIP not wired yet, falling back to SYSTEM Adreno driver")
        }

        // 6. Resolve/stage the renderer before writing the registry and environment overrides.
        var effectiveRenderer = request.renderer
        var dxvkFiles = DxvkFiles()
        var dxvkId: String? = null
        var cncDll: File? = null
        var cncConfig: File? = null

        fun fallbackToWineD3d(reason: String) {
            effectiveRenderer = RendererBackend.WINED3D
            fallbackNotes.add("Renderer ${request.renderer} -> WINED3D ($reason)")
            LauncherLogger.info(logsDir, "Fallback", "${request.gameTitle}: $reason, falling back to WINED3D")
        }

        when (request.renderer) {
            RendererBackend.WINED3D -> Unit
            RendererBackend.CNC_DDRAW -> {
                val cncDir = File(runtimeManager.getComponentsDir(), "cnc-ddraw")
                cncDll = findRegularFile(cncDir, "ddraw.dll")
                if (cncDll == null) fallbackToWineD3d("cnc-ddraw not installed")
                else cncConfig = findRegularFile(cncDir, "ddraw.ini")
            }

            RendererBackend.DXVK_SAREK, RendererBackend.DXVK_MODERN -> {
                val id = if (request.renderer == RendererBackend.DXVK_SAREK) "dxvk-1.11.1-sarek" else "dxvk-2.4.1"
                val disabled = request.disabledHookDlls.mapTo(hashSetOf(), ::normalizedDllBase)
                if ("d3d11" in disabled || "dxgi" in disabled) {
                    fallbackToWineD3d("DXVK d3d11/dxgi pair disabled")
                } else {
                    dxvkId = id
                    dxvkFiles = findDxvkFiles(File(runtimeManager.getComponentsDir(), "dxvk/$id"))
                    if (!dxvkFiles.summary.hasCompleteDxgiPair) {
                        fallbackToWineD3d("$id lacks a complete d3d11/dxgi pair")
                    }
                }
            }
        }
        val detectedNativeDx9 = detectUserNativeDirectX9Dlls(gameDirCanon, workingDir, syswow64Dir, system32Dir)
        val nativeDx9BaseNames = detectedNativeDx9.mapTo(linkedSetOf()) { it.dllBaseName }
        val disabledNormalized = request.disabledHookDlls.mapTo(hashSetOf(), ::normalizedDllBase)
        val activeManagedDx9BaseNames = nativeDx9BaseNames
            .asSequence()
            .map(::normalizedDllBase)
            .filter { it.isNotBlank() && it !in disabledNormalized }
            .toSortedSet()
        val previouslyManagedDx9 = readManagedDirectX9Overrides(prefixRoot, winePrefix)
        if (detectedNativeDx9.isNotEmpty()) {
            LauncherLogger.info(
                logsDir,
                "DirectX9",
                "Detected user native DirectX 9.0c DLLs: ${nativeDx9BaseNames.sorted().joinToString(", ")} (${detectedNativeDx9.size} file(s))",
            )
        }
        val cncIniDest = File(syswow64Dir, "ddraw.ini")
        val cncIniBaseline = File(syswow64Dir, CNC_DDRAW_BASELINE_FILENAME)
        val cncIniTemplatePlan = if (effectiveRenderer == RendererBackend.CNC_DDRAW && cncDll != null) {
            resolveCncDdrawIniTemplatePlan(cncConfig, prefixRoot, cncIniDest, cncIniBaseline)
        } else null
        val patchedCncIni = if (cncIniTemplatePlan != null) {
            buildShioriCncDdrawIni(
                upstreamIniText = cncIniTemplatePlan.templateText,
                hotfixDefaults = activeHotfix?.cncDdrawDefaults.orEmpty(),
                hotfixSectionOverrides = activeHotfix?.cncDdrawSectionOverrides.orEmpty(),
            )
        } else null
        val patchedCncIniBytes = patchedCncIni?.toByteArray(Charsets.UTF_8)
        val rendererOverrides = buildRendererDllOverrides(
            effectiveRenderer, dxvkFiles.summary, request.hookDllCandidates,
            request.disabledHookDlls, request.videoSafeMode,
            nativeDirectX9BaseNames = nativeDx9BaseNames,
            previouslyManagedDirectX9BaseNames = previouslyManagedDx9,
        )
        val signature = buildWarmServerSignature(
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
                if (isDxvk(effectiveRenderer)) {
                    addAll(dxvkFiles.x64.toSortedMap().values.map(::warmRevision))
                    addAll(dxvkFiles.x32.toSortedMap().values.map(::warmRevision))
                }
                cncDll?.let { add(warmRevision(it)) }
                patchedCncIniBytes?.let {
                    add("cnc-ddraw-ini:${Sha256Verifier.sha256Hex(it)}")
                }
                addAll(detectedNativeDx9.map { warmRevision(it.file) })
                activeHotfix?.rulesVersion?.let { add("hotfix-rules:$it") }
            },
        )
        val saved = synchronized(sessionStateLock) { warmServer.takeUnless { resetWarmOnExit } }
        val expired = saved != null && saved.expiresAtNanos <= System.nanoTime()
        val live = if (saved != null && saved.container == container && !expired &&
            signature == saved.signature
        ) currentWineScope(container).findServer() else null
        val registryReady = signature.canReuse(saved?.signature, live != null && live == saved?.identity) &&
            Files.isRegularFile(userReg.toPath(), LinkOption.NOFOLLOW_LINKS) &&
            Files.isRegularFile(systemReg.toPath(), LinkOption.NOFOLLOW_LINKS)
        val cncIniReady = patchedCncIniBytes == null || runCatching {
            ArchiveExtractor.assertNoSymlinkAncestors(prefixRoot, cncIniDest)
            Files.isRegularFile(cncIniDest.toPath(), LinkOption.NOFOLLOW_LINKS) &&
                cncIniDest.length() == patchedCncIniBytes.size.toLong() &&
                cncIniDest.readBytes().contentEquals(patchedCncIniBytes)
        }.getOrDefault(false)
        val warmHit = registryReady && cncIniReady && cdRomMappingMatches(winePrefix, cdRomDir)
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
            check(discardWarmServer(container, logsDir)) { CLEANUP_NOT_CONFIRMED }
            recordPrefixMutation()
            runtimeManager.ensurePrefixBootstrappedBlocking(preferArm64Ec = useArm64Ec, patchDefaultLocale = false)
            onStage("写入 CJK 字体映射与区域注册表…")
            runtimeManager.restoreWineBuiltinDlls(useArm64Ec, RENDERER_OVERRIDE_DLLS)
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
            fexDlls?.let { (arm64, wow64) ->
                ArchiveExtractor.safeCopyFileNoFollow(arm64, prefixRoot, File(system32Dir, "libarm64ecfex.dll"))
                ArchiveExtractor.safeCopyFileNoFollow(wow64, prefixRoot, File(system32Dir, "libwow64fex.dll"))
            }

            ArchiveExtractor.assertNoSymlinkAncestors(prefixRoot, userReg)
            ArchiveExtractor.assertNoSymlinkAncestors(prefixRoot, systemReg)
            val tReg = System.currentTimeMillis()
            WineRegistryPatcher.patchFile(userReg, userRegPatches + rendererOverrides.registryPatches)
            writeManagedDirectX9Overrides(prefixRoot, winePrefix, activeManagedDx9BaseNames)
            val systemPatches = buildList {
                addAll(CjkProfileGenerator.buildSystemRegPatches(effectiveLocale))
                addAll(CjkProfileGenerator.buildOfflineServiceTrimPatches())
                addAll(
                    if (useArm64Ec) CjkProfileGenerator.buildArm64EcFexPatches()
                    else CjkProfileGenerator.buildWow64DefaultPatches(),
                )
            }
            setVirtualCdRom(prefixRoot, winePrefix, cdRomDir, onExternalMapping = {
                LauncherLogger.info(logsDir, "PrepareEnv", "保留外部 E: 映射，未覆盖 dosdevices/e: 或光驱注册表")
            }) { mount ->
                val drivePatches = mount?.let(CjkProfileGenerator::buildVirtualCdRomPatches).orEmpty()
                WineRegistryPatcher.patchFile(systemReg, systemPatches + drivePatches)
            }
            LauncherLogger.info(
                logsDir, "PrepareEnv",
                "Patched user.reg+system.reg (${effectiveLocale.unixLocale}, vd=${request.virtualDesktop}:$safeResolution, renderer=$effectiveRenderer) in ${System.currentTimeMillis() - tReg}ms",
            )
        } else {
            if (cdRomDir != null && hasExternalCdRomMapping(winePrefix)) {
                LauncherLogger.info(logsDir, "PrepareEnv", "保留外部 E: 映射，未覆盖 dosdevices/e: 或光驱注册表")
            }
            LauncherLogger.info(logsDir, "WarmServer",
                "Warm wineserver hit pid=${live?.pid} renderer=$effectiveRenderer locale=$effectiveLocale warmServerHit=true")
        }

        val fontsConfFile = File(etcFontsDir, "fonts.conf")
        ArchiveExtractor.writeTextIfChangedNoFollow(
            imageFsRoot, fontsConfFile,
            FontConfigGenerator.generateFontsConf(
                wineFontsDir = wineFontsDir.absolutePath,
                extraFontDirs = listOf(File(imageFsRoot, "usr/share/fonts").absolutePath),
                cacheDir = fontCacheDir.absolutePath,
                locale = effectiveLocale,
            ),
        )
        val wrapperIcdFile = runtimeManager.writeDynamicVulkanWrapperIcd(imageFsRoot)
        val dllOverrides = withMenuBuilderDisabled(rendererOverrides.wineDllOverrides)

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
        val box64Mmap32 = if (useArm64Ec) null else "0"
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
        if (patchedCncIni != null) {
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
        applyExplorerDesktopEnv(env, request.virtualDesktop)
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

        var autoBox64NoDynarecPlan: Box64NoDynarecPlan? = null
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
            autoBox64NoDynarecPlan = resolveBox64NoDynarecPlan(exeCanon, workingDir, useArm64Ec = false)
            autoBox64NoDynarecPlan?.let { noDyn ->
                env["BOX64_NODYNAREC"] = noDyn.rangeSpec
                LauncherLogger.info(
                    logsDir,
                    "Box64",
                    "Auto-enabled client-only BOX64_NODYNAREC=${noDyn.rangeSpec} (${noDyn.reason}; targets=${noDyn.targetNames.joinToString(",")})",
                )
            }
        }

        // Signed cloud hotfix launch environment overrides (applied after Box64/FEX/Zink/DXVK defaults
        // and before sealing WINEDLLOVERRIDES / LD_PRELOAD; wineserver prestart still enforces BOX64_WINESERVER_SAFE_ENV).
        val hotfixEnvPolicies = activeHotfix?.launchEnvPolicies.orEmpty()
        if (hotfixEnvPolicies.isNotEmpty()) {
            val gpuGeneration = AdrenoPresetRouter.detectAdrenoGeneration(runtimeManager.getGpuRendererString())
            val appliedPolicyIds = applyHotfixLaunchEnvPolicies(
                env = env,
                renderer = effectiveRenderer,
                useArm64Ec = useArm64Ec,
                engineId = request.engineId,
                gpuGeneration = gpuGeneration,
                policies = hotfixEnvPolicies,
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
        // Never allow BOX64_NODYNAREC_DELAY to cancel the OEP range prematurely on Wine helper threads.
        env.remove("BOX64_NODYNAREC_DELAY")
        val effectiveNoDynarec = env["BOX64_NODYNAREC"]
        val box64NoDynarecHeader = effectiveNoDynarec?.let { range ->
            val autoPlan = autoBox64NoDynarecPlan
            val detail = if (autoPlan != null && autoPlan.rangeSpec == range) {
                "source=auto reason=${autoPlan.reason} targets=${autoPlan.targetNames.joinToString(",")}"
            } else {
                "source=hotfix"
            }
            "# Box64NoDynarec=$range $detail"
        }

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

        // Assemble command: invoke `box64 wine <WindowsDOSPath>` directly.
        // Virtual desktop is driven via HKCU\Software\Wine\Explorer\Desktops so Wine spawns the
        // virtual desktop automatically while preserving the game's real exit code (never silently
        // failing inside `explorer.exe /desktop=... /storage/...` POSIX-path parsing!).
        val fastGamesDir = runtimeManager.getFastGamesDir().apply { mkdirs() }.canonicalFile
        val fastDriveMapped = runCatching {
            ensureFastGamesDriveLink(prefixRoot, winePrefix, fastGamesDir) {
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
            "Prepared launch in ${System.currentTimeMillis() - t0}ms (renderer=$effectiveRenderer, useArm64Ec=$useArm64Ec, preset=${request.translatorPreset}, storage=$storageMode, verbose=${request.verboseDiagnostics})",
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
            ),
            signature = signature,
            safeResolution = safeResolution,
            reusedIdentity = live.takeIf { warmHit },
            windowsExePath = windowsExePath,
            box64NoDynarecHeader = box64NoDynarecHeader,
            storageMode = storageMode,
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
        val container = resolveWineContainer(request)
        val imageFsRootFile = container.imageFsRoot
        val winePrefixDir = container.winePrefix

        acquireSessionSlotOrThrow(logsDir, onStage)
        var xServerRef: XServer? = null
        var xConnector: XConnectorEpoll? = null
        var shmConnector: XConnectorEpoll? = null
        var alsaConnector: XConnectorEpoll? = null
        var sysVSharedMemory: SysVSharedMemory? = null
        var surfaceAttached = false
        var startedProcess: Process? = null
        var launchedWineScope: WineProcessScope? = null

        fun releaseResources(keepSignature: WarmServerSignature?) {
            startedProcess?.let { terminateProcessBounded(it) }
            val mayKeep = keepSignature != null && synchronized(sessionStateLock) { !resetWarmOnExit } &&
                startedProcess?.isAlive == false &&
                runCatching { launchedWineScope?.stopClients(request.executableFile, logsDir) == true }.getOrDefault(false)
            if (!mayKeep) discardWarmServer(container, logsDir)

            if (surfaceAttached) {
                runCatching { surfaceHost.attachXServer(null) }
                surfaceAttached = false
            }
            runCatching { xServerRef?.shutdownInputDispatcher() }
            // Stop both X11 and SHM before unmapping memory shared by the two connectors.
            val alsaStopped = runCatching { alsaConnector?.stop() ?: true }.getOrDefault(false)
            val xStopped = runCatching { xConnector?.stop() ?: true }.getOrDefault(false)
            val shmStopped = runCatching { shmConnector?.stop() ?: true }.getOrDefault(false)
            if (alsaStopped && xStopped && shmStopped) {
                val shmClean = runCatching { sysVSharedMemory?.deleteAllAfterConsumersStopped() }.isSuccess
                val identity = if (mayKeep && shmClean) {
                    runCatching { launchedWineScope?.findServer() }.getOrNull()
                } else null
                val kept = synchronized(sessionStateLock) {
                    if (identity != null && keepSignature != null && !resetWarmOnExit) {
                        try {
                            rememberWarmServer(container, keepSignature, identity, logsDir)
                            true
                        } finally {
                            releaseSessionSlot()
                        }
                    } else false
                }
                if (!kept) {
                    try {
                        if (mayKeep) discardWarmServer(container, logsDir)
                    } finally {
                        releaseSessionSlot()
                    }
                }
                return
            }

            if (mayKeep) discardWarmServer(container, logsDir)
            LauncherLogger.error(logsDir, "Cleanup",
                "Connector stop timed out (X11=$xStopped SHM=$shmStopped ALSA=$alsaStopped); warm state invalidated")
            val xc = xConnector
            val sc = shmConnector
            val ac = alsaConnector
            val shm = sysVSharedMemory
            Thread({
                var xDone = xStopped
                var shmDone = shmStopped
                var alsaDone = alsaStopped
                // Don't let a later launch reuse sockets or unmap the old SHM while a connector is alive.
                while (!(xDone && shmDone && alsaDone)) {
                    xDone = xDone || runCatching { xc?.awaitStop(1_500L) ?: true }.getOrDefault(false)
                    shmDone = shmDone || runCatching { sc?.awaitStop(1_500L) ?: true }.getOrDefault(false)
                    alsaDone = alsaDone || runCatching { ac?.awaitStop(1_500L) ?: true }.getOrDefault(false)
                    if (!(xDone && shmDone && alsaDone)) Thread.sleep(250L)
                }
                runCatching { shm?.deleteAllAfterConsumersStopped() }
                releaseSessionSlot()
            }, "shioribox-deferred-reap").apply { isDaemon = true }.start()
        }

        val sessionId = UUID.randomUUID().toString()
        val shortId = sessionId.take(8)
        val xServer: XServer
        val logFile: File
        val prepared: PreparedRuntimeLaunch
        val plan: PreparedLaunchPlan
        val prepareMs: Long
        val firstStdoutMs = AtomicLong(-1)
        val firstWindowMapMs = AtomicLong(-1)
        val firstVisibleGameWindowNanos = AtomicLong(0L)
        val launchStartNanos = AtomicLong(0)

        fun msSince(nanos: Long) = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - nanos).coerceAtLeast(0L)

        try {
            onStage("校验黄金运行底座…")
            val status = runtimeManager.getStatus()
            require(status.missingRequiredIds.isEmpty() && status.wineBinaryPath != null) {
                "黄金运行底座尚未就绪（缺少：${status.missingRequiredIds.joinToString(", ")}）"
            }

            val prepareStarted = System.nanoTime()
            val initial = prepareLaunch(request, onStage, sessionId, container)
            prepared = if (initial.reusedIdentity != null &&
                currentWineScope(container).findServer() != initial.reusedIdentity
            ) {
                LauncherLogger.info(logsDir, "WarmServer", "Warm server exited before launch; rebuilding the cold plan")
                prepareLaunch(request, onStage, sessionId, container)
            } else initial
            plan = prepared.plan
            prepareMs = msSince(prepareStarted)
            synchronized(sessionStateLock) {
                check(!resetWarmOnExit) { "Wine 容器在准备期间请求重置，请重新启动游戏" }
                // The session takes ownership of the recorded PID; idle expiry cannot act during play.
                if (plan.warmServerReused) forgetWarmServerLocked()
            }
            val imageFsRoot = imageFsRootFile.absolutePath

            onStage("启动 X11 显示与音频服务…")
            val shortSessionId = sessionId.take(8)
            XServerTelemetry.startSession(
                File(logsDir, XServerTelemetry.fileNameForSession(shortSessionId)),
                shortSessionId,
                request.gameTitle,
            )
            val screenInfo = runCatching { ScreenInfo(prepared.safeResolution) }.getOrDefault(ScreenInfo(1280, 720))
            xServer = XServer(screenInfo)
            xServerRef = xServer
            fun maybeRecordFirstVisibleWindow(window: Window) {
                val started = launchStartNanos.get()
                if (started == 0L || firstWindowMapMs.get() >= 0L) return
                val root = xServer.windowManager.rootWindow
                val screenW = screenInfo.width.toInt()
                val screenH = screenInfo.height.toInt()
                val queue = ArrayDeque<Window>()
                queue.addLast(window)
                var visited = 0
                while (queue.isNotEmpty() && visited < 64 && firstWindowMapMs.get() < 0L) {
                    val candidate = queue.removeFirst()
                    visited++
                    if (candidate.attributes?.isMapped != true) continue
                    if (isEligibleFirstWindow(candidate, root, screenW, screenH)) {
                        if (firstWindowMapMs.compareAndSet(-1L, msSince(started))) {
                            firstVisibleGameWindowNanos.compareAndSet(0L, System.nanoTime())
                        }
                        return
                    }
                    candidate.children.forEach { queue.addLast(it) }
                }
            }
            xServer.windowManager.addOnWindowModificationListener(object : WindowManager.OnWindowModificationListener {
                override fun onMapWindow(window: Window) {
                    maybeRecordFirstVisibleWindow(window)
                }

                override fun onUpdateWindowGeometry(window: Window, resized: Boolean) {
                    if (firstWindowMapMs.get() < 0L) {
                        maybeRecordFirstVisibleWindow(window)
                    }
                }
            })
            XServerTelemetry.log("Init", "ScreenInfo=${screenInfo.width}x${screenInfo.height} vd=${request.virtualDesktop}")

            xConnector = XConnectorEpoll(
                UnixSocketConfig.createSocket(imageFsRoot, UnixSocketConfig.XSERVER_PATH),
                XClientConnectionHandler(xServer),
                XClientRequestHandler(),
            ).apply {
                initialInputBufferCapacity = 262_144
                isCanReceiveAncillaryMessages = true
            }
            checkNotNull(xConnector).start()

            sysVSharedMemory = SysVSharedMemory()
            shmConnector = XConnectorEpoll(
                UnixSocketConfig.createSocket(imageFsRoot, UnixSocketConfig.SYSVSHM_SERVER_PATH),
                SysVSHMConnectionHandler(sysVSharedMemory),
                SysVSHMRequestHandler(),
            )
            checkNotNull(shmConnector).start()
            xServer.setSHMSegmentManager(SHMSegmentManager(sysVSharedMemory))

            alsaConnector = XConnectorEpoll(
                UnixSocketConfig.createSocket(imageFsRoot, UnixSocketConfig.ALSA_SERVER_PATH),
                ALSAClientConnectionHandler(),
                ALSARequestHandler(),
            ).apply {
                isMultithreadedClients = true
            }
            checkNotNull(alsaConnector).start()

            surfaceHost.attachXServer(xServer)
            surfaceAttached = true

            DiagnosticBundleBuilder.enforceLogQuota(logsDir)
            logFile = File(logsDir, "session_$shortId.log")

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
            val scope = if (plan.warmServerReused) currentWineScope(container)
                else WineProcessScope(container, sessionStartTicks = WineProcessScope.sessionStartTicks())
            launchedWineScope = scope
            synchronized(sessionStateLock) { lastActiveContainer = ActiveWineContainer(container, scope) }
            if (!plan.warmServerReused) prestartWineServer(container, plan, logsDir, shortId)
            val pb = ProcessBuilder(plan.command)
                .directory(plan.workingDir)
                .redirectErrorStream(true)
            applyProcessEnvironment(pb.environment(), plan.environment)

            launchStartNanos.set(System.nanoTime())
            startedProcess = pb.start()
            LauncherLogger.info(
                logsDir,
                "Launch",
                "Started session ${sessionId.take(8)} (${request.gameTitle}) cmd=${plan.command.firstOrNull()} -> ${prepared.windowsExePath}",
            )
        } catch (t: Throwable) {
            LauncherLogger.error(logsDir, "Launch", "startSession failed for ${request.gameTitle}: ${t.message}", t)
            releaseResources(null)
            throw t
        }

        val process = checkNotNull(startedProcess)
        val wineScope = checkNotNull(launchedWineScope)
        val registryToolLaunch = GameDirectoryScanner.isRegistryHelper(request.executableFile)
        val terminalReason = AtomicReference<String?>(null)
        val hangSnapshot = AtomicReference<String?>(null)
        val lastX11WindowTree = AtomicReference<String?>(null)
        val lastCanvasSnapshot = AtomicReference<CanvasFrameSnapshot?>(null)
        val cachedX11WindowTree = AtomicReference<String?>(null)
        val cachedCanvasSnapshot = AtomicReference<CanvasFrameSnapshot?>(null)
        val cachedCanvasCapturedAtNanos = AtomicLong(0L)
        val preExitCanvasSnapshot = AtomicReference<CanvasFrameSnapshot?>(null)
        val runtimeStatusAtExit = AtomicReference<RuntimeInstallStatus?>(null)
        val prefixGenerationAtExit = AtomicLong(-1L)
        val sessionClosed = AtomicBoolean(false)
        val stopClaimed = AtomicBoolean(false)
        val stopRequested = AtomicBoolean(false)
        val logSnippet = StringBuilder()
        val mouseTap = SessionTap()
        val keyTap = SessionTap()

        data class CapturedLine(val atMillis: Long, val text: String)
        // Drain the OS pipe independently of disk flushes and UI log updates. Bound the backlog
        // to avoid growing memory without limit if the device cannot keep up with Wine logging.
        val lines = LinkedBlockingQueue<CapturedLine>(4_096)
        val inputDone = AtomicBoolean(false)
        val captureClosed = AtomicBoolean(false)
        val drainRequested = AtomicBoolean(false)
        val captureError = AtomicReference<Throwable?>(null)
        val readerThread = Thread({
            try {
                // A retained Windows service may keep the game's stdout write end open. Read only
                // available bytes so the reader can leave without waiting for that service's EOF.
                process.inputStream.use { input ->
                    val buffer = ByteArray(16 * 1024)
                    val partial = ByteArrayOutputStream()
                    var previousCr = false
                    var idleAfterExit = 0L
                    fun emitLine() {
                        val record = CapturedLine(System.currentTimeMillis(), partial.toString("UTF-8"))
                        partial.reset()
                        while (!captureClosed.get() && !lines.offer(record, 100, TimeUnit.MILLISECONDS)) Unit
                    }
                    while (!captureClosed.get()) {
                        val available = input.available()
                        if (available <= 0) {
                            if (drainRequested.get()) {
                                if (idleAfterExit == 0L) idleAfterExit = System.nanoTime()
                                if (msSince(idleAfterExit) >= 200L) break
                            }
                            Thread.sleep(10)
                            continue
                        }
                        val n = input.read(buffer, 0, minOf(buffer.size, available))
                        if (n < 0) break
                        if (n == 0) continue
                        idleAfterExit = 0L
                        firstStdoutMs.compareAndSet(-1L, msSince(launchStartNanos.get()))
                        for (i in 0 until n) {
                            when (val byte = buffer[i].toInt()) {
                                '\r'.code -> {
                                    emitLine()
                                    previousCr = true
                                }
                                '\n'.code -> {
                                    if (!previousCr) emitLine()
                                    previousCr = false
                                }
                                else -> {
                                    partial.write(byte)
                                    previousCr = false
                                }
                            }
                        }
                    }
                    if (partial.size() > 0) emitLine()
                }
            } catch (t: Throwable) {
                if (!captureClosed.get()) captureError.set(t)
            } finally {
                inputDone.set(true)
            }
        }, "shioribox-output-${sessionId.take(6)}").apply { isDaemon = true }

        val healthLine = "# Health: kernel32=${File(winePrefixDir, "drive_c/windows/system32/kernel32.dll").exists()} " +
            "fexArm64=${File(winePrefixDir, "drive_c/windows/system32/libarm64ecfex.dll").isFile} " +
            "fexWow=${File(winePrefixDir, "drive_c/windows/system32/libwow64fex.dll").isFile} " +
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
            var exitCode: Int? = null
            var durationMs = 0L
            var logDrainDeadline = Long.MAX_VALUE
            var resourcesReleased = false
            var logFailure = false
            val handoff = LauncherHandoff()
            var nextGameProbe = Long.MIN_VALUE
            var gameStillActive = false

            fun probeGame(nowNanos: Long): Boolean {
                if (nowNanos >= nextGameProbe) {
                    gameStillActive = hasVisibleGameWindow(xServer) ||
                        wineScope.gameClientState(request.executableFile) == WineStopState.RUNNING
                    nextGameProbe = nowNanos + TimeUnit.MILLISECONDS.toNanos(150)
                }
                return gameStillActive
            }

            fun finishProcess(forceCold: Boolean) {
                if (resourcesReleased) return
                resourcesReleased = true
                terminalReason.compareAndSet(null, "PROCESS_EXITED")
                val userStopped = terminalReason.get() != "PROCESS_EXITED"
                exitCode = runCatching { process.exitValue() }.getOrDefault(-1)
                durationMs = msSince(launchStartNanos.get())
                if (request.verboseDiagnostics && !userStopped) {
                    if (lastX11WindowTree.get() == null) {
                        val tree = runCatching { xServer.dumpWindowTreeAndFocusBounded(150L) }.getOrNull()
                            ?.takeIf { it.isNotBlank() && !it.startsWith("# x11_window_tree_timeout") }
                            ?: cachedX11WindowTree.get()
                        if (!tree.isNullOrBlank() && lastX11WindowTree.compareAndSet(null, tree)) {
                            XServerTelemetry.logForSession(shortId, "X11Tree", "\n$tree")
                        }
                    }
                    if (lastCanvasSnapshot.get() == null) {
                        val preExit = preExitCanvasSnapshot.get()?.takeIf { it.jpegBytes?.isNotEmpty() == true }
                        val chosen = if (preExit != null) {
                            preExit
                        } else {
                            val liveCanvas = runBoundedCanvasCapture(220L) {
                                surfaceHost.captureCanvasSnapshot(640, 200L)
                            }
                            val cached = cachedCanvasSnapshot.get()
                            when {
                                liveCanvas?.jpegBytes?.isNotEmpty() == true -> liveCanvas
                                cached?.jpegBytes?.isNotEmpty() == true -> cached.copy(
                                    error = listOfNotNull(liveCanvas?.error, "cached_at_heartbeat").joinToString("; "),
                                )
                                liveCanvas != null -> liveCanvas
                                else -> CanvasFrameSnapshot(
                                    jpegBytes = null,
                                    width = 0,
                                    height = 0,
                                    source = "none",
                                    blackRatio = -1f,
                                    meanLuma = -1f,
                                    captureMs = 0L,
                                    error = "process_exited_before_capture",
                                )
                            }
                        }
                        lastCanvasSnapshot.compareAndSet(null, chosen)
                    }
                    if (hangSnapshot.get() == null) {
                        val liveThreads = runCatching {
                            wineScope.captureLiveThreadSnapshot(sampleDeltaMs = 0L)
                        }.getOrNull().orEmpty()
                        val recordedThreads = liveThreads.ifBlank {
                            "# no live wine processes at natural exit (exitCode=$exitCode durationMs=$durationMs)"
                        }
                        hangSnapshot.compareAndSet(null, recordedThreads)
                    }
                }
                sessionClosed.set(true)
                runCatching { mouseTap.close() }
                runCatching { keyTap.close() }
                XServerTelemetry.logForSession(shortId, "Session",
                    "Ended session=$shortId exitCode=$exitCode durationMs=$durationMs stopReason=${terminalReason.get()} userStopped=$userStopped")
                val keep = shouldRetainWarmServer(
                    forceCold = forceCold,
                    isRegistryHelper = registryToolLaunch,
                    userStopped = userStopped,
                    exitCode = exitCode ?: -1,
                )
                runtimeStatusAtExit.compareAndSet(null, runCatching { runtimeManager.getStatus() }.getOrNull())
                prefixGenerationAtExit.compareAndSet(-1L, currentPrefixGeneration())
                releaseResources(prepared.signature.takeIf { keep })
                // Headless Wine services may inherit the pipe. Their silence must not stall
                // teardown; any queued output is still written before the timing footer.
                logDrainDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
                drainRequested.set(true)
            }

            fun addToSnippet(line: String) {
                if (logSnippet.length < 65_536) logSnippet.append(line).append('\n')
            }

            try {
                logFile.bufferedWriter(bufferSize = 65_536).use { writer ->
                    writer.write("# ShioriBox Session $sessionId | ${request.gameTitle}\n")
                    writer.write("# Command=${plan.command.joinToString(" ")}\n")
                    writer.write("# WorkDir=${plan.workingDir.absolutePath}\n")
                    writer.write("# StorageMode=${prepared.storageMode}\n")
                    writer.write("# Locale=${plan.effectiveLocale.unixLocale} Overrides=${plan.wineDllOverrides}\n")
                    writer.write("$healthLine\n")
                    prepared.box64NoDynarecHeader?.let { writer.write("$it\n") }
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
                    var nextHeartbeatIdx = 0
                    var postFirstWindowSnapshotDone = false
                    var lastFlushMs = System.currentTimeMillis()
                    var linesSinceFlush = 0
                    var finishedStreamWhileAliveAt = 0L
                    var callbackErrorLogged = false

                    fun updateCachedCanvasSnapshot(candidate: CanvasFrameSnapshot?) {
                        if (candidate == null || candidate.jpegBytes?.isNotEmpty() != true) return
                        val prev = cachedCanvasSnapshot.get()
                        val prevIsValidGl = prev != null && prev.source == "gl" && prev.jpegBytes?.isNotEmpty() == true
                        if (prevIsValidGl && candidate.source != "gl") return
                        cachedCanvasSnapshot.set(candidate)
                        cachedCanvasCapturedAtNanos.set(System.nanoTime())
                    }

                    while (true) {
                        val record = lines.poll(100, TimeUnit.MILLISECONDS)
                        if (record != null) {
                            writer.write("[${lineTimeFmt.format(Date(record.atMillis))}] ${record.text}")
                            writer.newLine()
                            linesSinceFlush++
                            addToSnippet(record.text)
                            runCatching { onLogLine(record.text) }.onFailure {
                                if (!callbackErrorLogged) {
                                    callbackErrorLogged = true
                                    LauncherLogger.error(logsDir, "Monitor", "Session $shortId log callback failed", it)
                                }
                            }
                        }
                        val nowMs = System.currentTimeMillis()
                        if (linesSinceFlush >= 128 || (linesSinceFlush > 0 && nowMs - lastFlushMs >= 250L)) {
                            writer.flush()
                            lastFlushMs = nowMs
                            linesSinceFlush = 0
                        }

                        if (!resourcesReleased) {
                            if (request.verboseDiagnostics && !postFirstWindowSnapshotDone) {
                                val firstWinNanos = firstVisibleGameWindowNanos.get()
                                if (firstWinNanos != 0L && msSince(firstWinNanos) >= 2_000L) {
                                    postFirstWindowSnapshotDone = true
                                    val started = launchStartNanos.get()
                                    val elapsedMs = if (started != 0L) msSince(started) else 0L
                                    val (focusWinId, mappedWindows) = readX11HeartbeatSummary(xServer)
                                    val visibleGame = runCatching { hasVisibleGameWindowBounded(xServer, 80L) }.getOrDefault(false)
                                    val heartbeat = "session=$shortId t=firstWin+2s elapsedMs=$elapsedMs procAlive=${process.isAlive} " +
                                        "firstStdoutMs=${firstStdoutMs.get()} firstWindowMapMs=${firstWindowMapMs.get()} " +
                                        "hasVisibleGame=$visibleGame focusWinId=$focusWinId mappedWindows=$mappedWindows"
                                    XServerTelemetry.logForSession(shortId, "Heartbeat", heartbeat)
                                    LauncherLogger.info(logsDir, "Heartbeat", heartbeat)
                                    if (visibleGame) {
                                        runCatching { xServer.dumpWindowTreeAndFocusBounded(80L) }
                                            .getOrNull()
                                            ?.takeIf { it.isNotBlank() && !it.startsWith("# x11_window_tree_timeout") }
                                            ?.let { cachedX11WindowTree.set(it) }
                                        updateCachedCanvasSnapshot(
                                            runBoundedCanvasCapture(220L) {
                                                surfaceHost.captureCanvasSnapshot(640, 200L)
                                            },
                                        )
                                    }
                                }
                            }
                            if (request.verboseDiagnostics && nextHeartbeatIdx < HEARTBEAT_MILESTONES_MS.size) {
                                val started = launchStartNanos.get()
                                val elapsedMs = if (started != 0L) msSince(started) else 0L
                                if (elapsedMs >= HEARTBEAT_MILESTONES_MS[nextHeartbeatIdx]) {
                                    val sec = HEARTBEAT_MILESTONES_MS[nextHeartbeatIdx] / 1_000L
                                    nextHeartbeatIdx++
                                    val (focusWinId, mappedWindows) = readX11HeartbeatSummary(xServer)
                                    val visibleGame = runCatching { hasVisibleGameWindowBounded(xServer, 80L) }.getOrDefault(false)
                                    val heartbeat = "session=$shortId t=${sec}s procAlive=${process.isAlive} " +
                                        "firstStdoutMs=${firstStdoutMs.get()} firstWindowMapMs=${firstWindowMapMs.get()} " +
                                        "hasVisibleGame=$visibleGame focusWinId=$focusWinId mappedWindows=$mappedWindows"
                                    XServerTelemetry.logForSession(shortId, "Heartbeat", heartbeat)
                                    LauncherLogger.info(logsDir, "Heartbeat", heartbeat)
                                    if (sec >= 15L && visibleGame) {
                                        runCatching { xServer.dumpWindowTreeAndFocusBounded(80L) }
                                            .getOrNull()
                                            ?.takeIf { it.isNotBlank() && !it.startsWith("# x11_window_tree_timeout") }
                                            ?.let { cachedX11WindowTree.set(it) }
                                        updateCachedCanvasSnapshot(
                                            runBoundedCanvasCapture(220L) {
                                                surfaceHost.captureCanvasSnapshot(640, 200L)
                                            },
                                        )
                                    }
                                }
                            }
                            when {
                                !process.isAlive -> {
                                    val launcherExit = process.exitValue()
                                    val stopping = stopRequested.get() || terminalReason.get() != null
                                    val now = System.nanoTime()
                                    val gameActive = launcherExit == 0 && !stopping && probeGame(now)
                                    if (!handoff.shouldWait(now, launcherExit, stopping, gameActive)) {
                                        finishProcess(forceCold = captureError.get() != null && !stopping)
                                    }
                                }
                                inputDone.get() -> {
                                    if (finishedStreamWhileAliveAt == 0L) finishedStreamWhileAliveAt = System.nanoTime()
                                    if (msSince(finishedStreamWhileAliveAt) >= 2_000L && !probeGame(System.nanoTime())) {
                                        LauncherLogger.info(logsDir, "Monitor", "Session $shortId still alive 2s after stdout closed")
                                        terminateProcessBounded(process, logsDir, "monitor-eof-timeout:$shortId")
                                        finishProcess(forceCold = true)
                                    }
                                }
                            }
                        }
                        if (resourcesReleased && lines.isEmpty() && (inputDone.get() || System.nanoTime() >= logDrainDeadline)) {
                            captureClosed.set(true)
                            break
                        }
                    }
                }
            } catch (t: Throwable) {
                logFailure = true
                addToSnippet("ShioriBox launcher error: ${t.message}")
                LauncherLogger.error(logsDir, "Monitor", "Session $shortId log capture failed: ${t.message}", t)
            } finally {
                captureClosed.set(true)
                readerThread.interrupt()
                if (!resourcesReleased) {
                    terminateProcessBounded(process, logsDir, "monitor-finalize:$shortId")
                    finishProcess(forceCold = true)
                }
                val finalReason = terminalReason.get() ?: "PROCESS_EXITED"
                val userStopped = finalReason != "PROCESS_EXITED"
                val finalExit = exitCode ?: -1
                captureError.get()?.takeUnless { userStopped || logFailure }?.let {
                    addToSnippet("ShioriBox launcher error: ${it.message}")
                    LauncherLogger.error(logsDir, "Monitor", "Session $shortId output read failed: ${it.message}", it)
                }
                val timing = "# Timing: prepareMs=$prepareMs warmHit=${plan.warmServerReused} " +
                    "firstStdoutMs=${firstStdoutMs.get()} firstWindowMapMs=${firstWindowMapMs.get()} durationMs=$durationMs"
                LauncherLogger.info(
                    logsDir,
                    "Monitor",
                    "Session $shortId ended: exitCode=$finalExit durationMs=$durationMs stopReason=$finalReason userStopped=$userStopped",
                )
                LauncherLogger.info(logsDir, "Timing", "$shortId $timing")
                runCatching {
                    val snapshotBlock = hangSnapshot.get()?.takeIf { it.isNotBlank() }?.let {
                        "# --- Live Process/Thread Snapshot Before Exit ---\n" +
                            it.lineSequence().joinToString("\n") { line -> "# $line" } + "\n"
                    }.orEmpty()
                    logFile.appendText("${snapshotBlock}# --- Session Ended: stopReason=$finalReason userStopped=$userStopped exitCode=$finalExit durationMs=$durationMs ---\n$timing\n")
                }

                val registryHelper = if (registryToolLaunch) null else {
                    GameDirectoryScanner.findRegistryHelperName(plan.workingDir, request.gameDir.canonicalFile)
                        ?.takeUnless { it.equals(request.executableFile.name, ignoreCase = true) }
                }
                val findings = CrashDoctorEngine.diagnose(
                    logText = buildString {
                        append(logSnippet)
                        if (logFile.isFile) append('\n').append(readLogTail(logFile))
                        val wrapperLog = File(logsDir, "vulkan_wrapper_$shortId.log")
                        if (wrapperLog.isFile) append('\n').append(readLogTail(wrapperLog))
                        if (firstWindowMapMs.get() < 0L) append("\nNo X11 window was mapped\n")
                    },
                    context = CrashContext(
                        exitCode = finalExit,
                        runDurationMs = durationMs,
                        activeLocale = plan.effectiveLocale,
                        wineRuntime = if (container.useArm64Ec) WineRuntimeMode.ARM64EC_FEX else WineRuntimeMode.WOW64_BOX64,
                        renderer = prepared.signature.effectiveRenderer,
                        videoSafeMode = request.videoSafeMode,
                        detectedDisabledHookDlls = request.disabledHookDlls.toList(),
                        terminatedByUser = userStopped,
                        detectedRegistryTool = registryHelper,
                        isRegistryHelper = registryToolLaunch,
                        lastCanvasBlackRatio = lastCanvasSnapshot.get()?.blackRatio,
                    ),
                )
                onFinished(
                    VnSessionOutcome(
                        sessionId = sessionId,
                        exitCode = finalExit,
                        durationMs = durationMs,
                        logFile = logFile.takeIf { it.isFile },
                        rawLogSnippet = logSnippet.toString(),
                        findings = findings,
                        stopReason = finalReason,
                        lastCanvasSnapshot = lastCanvasSnapshot.get(),
                        lastX11WindowTree = lastX11WindowTree.get(),
                        lastThreadSnapshot = hangSnapshot.get(),
                        runtimeStatusAtExit = runtimeStatusAtExit.get(),
                        prefixGenerationAtExit = prefixGenerationAtExit.get(),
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
                // Claim shutdown once and capture the live diagnostics BEFORE signaling
                // terminalReason/stopRequested so monitorThread (e.g. during launcher handoff)
                // cannot race ahead, kill processes, and write the session footer without them.
                // Bail out immediately if the session already exited naturally (PROCESS_EXITED).
                if (terminalReason.get() != null || !stopClaimed.compareAndSet(false, true)) return
                if (request.verboseDiagnostics) {
                    // Preserve original HangXRay priority: collect /proc thread snapshot and bounded X11
                    // window tree first so a stuck render surface can never delay HangXRay or termination.
                    val captured = runCatching { wineScope.captureLiveThreadSnapshot() }.getOrNull()
                    if (!captured.isNullOrBlank()) {
                        hangSnapshot.set(captured)
                        XServerTelemetry.logForSession(shortId, "HangXRay", "\n$captured")
                    }
                    val tree = runCatching { xServer.dumpWindowTreeAndFocusBounded(150L) }.getOrNull()
                        ?.takeIf { it.isNotBlank() && !it.startsWith("# x11_window_tree_timeout") }
                        ?: cachedX11WindowTree.get()
                    if (!tree.isNullOrBlank()) {
                        lastX11WindowTree.compareAndSet(null, tree)
                        XServerTelemetry.logForSession(shortId, "X11Tree", "\n$tree")
                    }
                    val preExit = preExitCanvasSnapshot.get()?.takeIf { it.jpegBytes?.isNotEmpty() == true }
                    val chosenCanvas = if (preExit != null) {
                        preExit
                    } else {
                        val liveCanvas = runBoundedCanvasCapture(260L) {
                            surfaceHost.captureCanvasSnapshot(640, 240L)
                        }
                        val cached = cachedCanvasSnapshot.get()
                        when {
                            liveCanvas?.jpegBytes?.isNotEmpty() == true -> liveCanvas
                            cached?.jpegBytes?.isNotEmpty() == true -> cached.copy(
                                error = listOfNotNull(liveCanvas?.error, "cached_at_heartbeat").joinToString("; "),
                            )
                            else -> liveCanvas
                        }
                    }
                    if (chosenCanvas != null) {
                        lastCanvasSnapshot.compareAndSet(null, chosenCanvas)
                        XServerTelemetry.logForSession(
                            shortId,
                            "CanvasSnap",
                            "source=${chosenCanvas.source} size=${chosenCanvas.width}x${chosenCanvas.height} " +
                                "blackRatio=${"%.3f".format(Locale.ROOT, chosenCanvas.blackRatio)} " +
                                "meanLuma=${"%.1f".format(Locale.ROOT, chosenCanvas.meanLuma)} " +
                                "captureMs=${chosenCanvas.captureMs} err=${chosenCanvas.error ?: "none"}",
                        )
                    }
                }
                if (!terminalReason.compareAndSet(null, reason)) return
                stopRequested.set(true)
                runCatching { mouseTap.close() }
                runCatching { keyTap.close() }
                LauncherLogger.info(logsDir, "Session", "stopGracefully session=$shortId reason=$reason")
                XServerTelemetry.logForSession(shortId, "Session", "stopGracefully session=$shortId reason=$reason")
                terminateProcessBounded(process, logsDir, "stopGracefully:$reason:$shortId")
            }

            override fun prepareExitCanvasBeforeSurfaceDetach(timeoutMs: Long) {
                if (sessionClosed.get() || !request.verboseDiagnostics || preExitCanvasSnapshot.get() != null) return
                val cached = cachedCanvasSnapshot.get()
                if (shouldReuseRecentGlCanvas(cached, cachedCanvasCapturedAtNanos.get(), System.nanoTime())) {
                    preExitCanvasSnapshot.compareAndSet(null, cached)
                    return
                }
                val budgetMs = timeoutMs.coerceIn(30L, 150L)
                val innerBudgetMs = (budgetMs - 10L).coerceIn(30L, 140L)
                val snap = runBoundedCanvasCapture(budgetMs) {
                    surfaceHost.captureCanvasSnapshot(640, innerBudgetMs)
                }
                if (snap?.jpegBytes?.isNotEmpty() == true) {
                    preExitCanvasSnapshot.compareAndSet(null, snap)
                }
            }

            override fun captureLiveSnapshotReadOnly(includeCanvas: Boolean): LiveSessionSnapshot? {
                if (sessionClosed.get()) return null
                val started = launchStartNanos.get()
                val elapsedMs = if (started != 0L) msSince(started) else 0L
                val x11Tree = runCatching { xServer.dumpWindowTreeAndFocusBounded(200L) }.getOrDefault("")
                val threads = runCatching { wineScope.captureLiveThreadSnapshot(sampleDeltaMs = 80L) }.getOrDefault("")
                val canvas = if (includeCanvas) {
                    runBoundedCanvasCapture(420L) {
                        surfaceHost.captureCanvasSnapshot(640, 400L)
                    }
                } else null
                return LiveSessionSnapshot(
                    sessionId = sessionId,
                    capturedAtEpochMs = System.currentTimeMillis(),
                    durationMs = elapsedMs,
                    x11WindowTree = x11Tree,
                    threadSnapshot = threads,
                    canvasSnapshot = canvas,
                )
            }
        }
        activeSessionHolder.set(activeSession)
        readerThread.start()
        monitorThread.start()
        return activeSession
    }

    private fun hasVisibleGameWindow(xServer: XServer): Boolean =
        hasVisibleGameWindowBounded(xServer, timeoutMs = 150L)

    private fun hasVisibleGameWindowBounded(xServer: XServer, timeoutMs: Long): Boolean {
        data class Bounds(val x1: Int, val y1: Int, val x2: Int, val y2: Int)
        data class Descendant(val window: Window, val parentX: Int, val parentY: Int, val clip: Bounds)

        val lock = xServer.tryLock(timeoutMs, XServer.Lockable.WINDOW_MANAGER) ?: return false
        lock.use {
            val screen = Bounds(0, 0, xServer.screenInfo.width.toInt(), xServer.screenInfo.height.toInt())
            val pending = ArrayDeque<Descendant>()
            xServer.windowManager.rootWindow.children.forEach { pending.addLast(Descendant(it, 0, 0, screen)) }
            while (pending.isNotEmpty()) {
                val (window, parentX, parentY, clip) = pending.removeLast()
                if (!window.attributes.isMapped) continue
                val x = parentX + window.x
                val y = parentY + window.y
                val bounds = Bounds(maxOf(clip.x1, x), maxOf(clip.y1, y),
                    minOf(clip.x2, x + window.width), minOf(clip.y2, y + window.height))
                if (bounds.x2 <= bounds.x1 || bounds.y2 <= bounds.y1) continue
                val title = window.netWmName.ifBlank { window.name }
                if (window.isInputOutput && isVisibleGameWindow(window.className, title,
                        bounds.x2 - bounds.x1, bounds.y2 - bounds.y1)) return true
                // Wine's desktop window isn't a game; its mapped children can be.
                window.children.forEach { pending.addLast(Descendant(it, x, y, bounds)) }
            }
        }
        return false
    }

    private fun readX11HeartbeatSummary(xServer: XServer): Pair<Int, Int> {
        var focusWinId = 0
        var mappedWindows = 0
        runCatching {
            val lock = xServer.tryLock(80L, XServer.Lockable.WINDOW_MANAGER) ?: return -1 to -1
            lock.use {
                focusWinId = xServer.windowManager.focusWindowId
                val root = xServer.windowManager.rootWindow
                val stack = ArrayDeque<Window>()
                root.children.forEach { stack.addLast(it) }
                var visited = 0
                while (stack.isNotEmpty() && visited < 256) {
                    val win = stack.removeLast()
                    visited++
                    if (win.attributes.isMapped) mappedWindows++
                    win.children.forEach { stack.addLast(it) }
                }
            }
        }
        return focusWinId to mappedWindows
    }

    private fun acquireSessionSlotOrThrow(logsDir: File, onStage: (String) -> Unit) {
        val existingToStop: ActiveVnSession? = synchronized(sessionStateLock) {
            check(!maintenanceActive) { MAINTENANCE_IN_PROGRESS }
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
                check(!maintenanceActive) { MAINTENANCE_IN_PROGRESS }
                val remaining = deadline - System.currentTimeMillis()
                if (remaining <= 0L) {
                    LauncherLogger.error(logsDir, "Session", "Timed out waiting for previous session to exit")
                    error("上一场游戏会话仍在释放资源，请稍候 2 秒后再试")
                }
                sessionStateLock.wait(remaining)
            }
            check(!maintenanceActive) { MAINTENANCE_IN_PROGRESS }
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

    /** Returns whether a game session is currently running or winding down. */
    fun isSessionActive(): Boolean = synchronized(sessionStateLock) { sessionActive }

    /** Releases an idle warm container. An in-flight session performs the reset as it exits. */
    fun shutdownWarmWineServer(reason: String = "MANUAL_RESET"): WarmServerResetResult {
        var acquired = false
        return try {
            synchronized(sessionStateLock) {
                if (sessionActive) {
                    resetWarmOnExit = true
                    return WarmServerResetResult.DeferredSessionActive
                }
                if (maintenanceActive) return WarmServerResetResult.CleanupFailed(MAINTENANCE_IN_PROGRESS)
                maintenanceActive = true
                acquired = true
            }
            reclaimIdleWine(reason)
            WarmServerResetResult.ResetOk
        } catch (failure: Throwable) {
            if (failure is InterruptedException) Thread.currentThread().interrupt()
            WarmServerResetResult.CleanupFailed(failure.message ?: CLEANUP_NOT_CONFIRMED)
        } finally {
            if (acquired) releaseMaintenanceSlot()
        }
    }

    suspend fun <T> withMaintenanceLock(reason: String, block: suspend () -> T): T {
        synchronized(sessionStateLock) {
            check(!sessionActive) { MAINTENANCE_SESSION_ACTIVE }
            check(!maintenanceActive) { MAINTENANCE_IN_PROGRESS }
            maintenanceActive = true
        }
        try {
            withContext(Dispatchers.IO) { reclaimIdleWine(reason) }
            recordPrefixMutation()
            return block()
        } finally {
            releaseMaintenanceSlot()
        }
    }

    private fun reclaimIdleWine(reason: String) {
        val logsDir = runtimeManager.getLogsDir()
        LauncherLogger.info(logsDir, "WarmServer", "Full shutdown: $reason")
        check(discardWarmServer(null, logsDir)) { CLEANUP_NOT_CONFIRMED }
    }

    private fun currentWineScope(container: WineContainer): WineProcessScope =
        synchronized(sessionStateLock) { lastActiveContainer?.takeIf { it.container == container }?.scope } ?: WineProcessScope(container)

    private fun discardWarmServer(preferred: WineContainer?, logsDir: File): Boolean {
        val (active, warm) = synchronized(sessionStateLock) {
            (lastActiveContainer to warmServer).also { forgetWarmServerLocked() }
        }
        return try {
            val known = active?.container ?: warm?.container
            val primary = known ?: preferred ?: wineContainer(useArm64Ec = false)
            val candidates = listOfNotNull(primary, preferred, wineContainer(!primary.useArm64Ec)).distinct()
            val byPrefix = candidates.groupBy { it.winePrefix.canonicalPath }
            for (group in byPrefix.values) {
                val container = group.first()
                val scope = active?.takeIf { it.container == container }?.scope ?: WineProcessScope(container)
                val result = scope.stopAll(logsDir, group.drop(1))
                if (result != WineStopState.STOPPED) {
                    LauncherLogger.error(logsDir, "WarmServer", "Wine shutdown $result; leaving sockets and registry untouched")
                    return false
                }
            }
            val cleared = candidates.map(WineContainer::tmpDir).distinct().all(::clearStaleWineTmpSockets)
            if (!cleared) LauncherLogger.error(logsDir, "WarmServer", "Could not clear stale Wine sockets")
            if (cleared) synchronized(sessionStateLock) {
                if (lastActiveContainer === active) lastActiveContainer = null
            }
            cleared
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        } catch (failure: Exception) {
            LauncherLogger.error(logsDir, "WarmServer", "Could not prove Wine cleanup: ${failure.message}", failure)
            false
        }
    }

    private fun rememberWarmServer(container: WineContainer, signature: WarmServerSignature, identity: WineProcessIdentity, logsDir: File) {
        // Called with the session state lock held, immediately before releasing the session slot.
        forgetWarmServerLocked()
        val warm = WarmWineServer(signature, container, identity,
            System.nanoTime() + TimeUnit.SECONDS.toNanos(WARM_IDLE_SECONDS))
        warmServer = warm
        warmExpiry = warmExpiryExecutor.schedule({
            val shouldReset = synchronized(sessionStateLock) {
                (warmServer === warm && !sessionActive && !maintenanceActive).also {
                    if (it) maintenanceActive = true
                }
            }
            if (shouldReset) {
                try {
                    LauncherLogger.info(logsDir, "WarmServer", "Warm wineserver expired after ${WARM_IDLE_SECONDS}s idle")
                    discardWarmServer(container, logsDir)
                } finally {
                    releaseMaintenanceSlot()
                }
            }
        }, WARM_IDLE_SECONDS, TimeUnit.SECONDS)
        LauncherLogger.info(logsDir, "WarmServer", "Keeping warm wineserver pid=${identity.pid}")
    }

    private fun prestartWineServer(container: WineContainer, plan: PreparedLaunchPlan, logsDir: File, shortId: String) {
        val output = File(logsDir, "session_${shortId}_wineserver.log")
        runCatching {
            // The long form sets a finite timeout; Wine parses a numeric short option without "=".
            val process = ProcessBuilder(container.serverCommand("--persistent=$WARM_IDLE_SECONDS"))
                .directory(plan.workingDir)
                .redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.appendTo(output))
                .apply {
                    applyProcessEnvironment(
                        environment(),
                        wineServerPrestartEnvironment(plan.environment, container.useArm64Ec),
                    )
                }
                .start()
            if (process.waitFor(WARM_READY_TIMEOUT_MS, TimeUnit.MILLISECONDS) && process.exitValue() == 0) {
                LauncherLogger.info(logsDir, "WarmServer", "Prestarted wineserver (persistence ${WARM_IDLE_SECONDS}s)")
            } else {
                LauncherLogger.info(logsDir, "WarmServer", "Prestart not confirmed within ${WARM_READY_TIMEOUT_MS}ms; launching game normally")
            }
        }.onFailure {
            LauncherLogger.info(logsDir, "WarmServer", "Prestart unavailable; launching game normally: ${it.message}")
        }
    }

    private fun warmRevision(file: File): String = "${file.absolutePath}:${file.length()}:${file.lastModified()}"

    private fun hasExternalCdRomMapping(winePrefix: File): Boolean = runCatching {
        val mapping = readCdRomMapping(winePrefix)
        mapping.linkExists && !mapping.owned
    }.getOrDefault(false)

    private fun cdRomMappingMatches(winePrefix: File, game: File?): Boolean = runCatching {
        val mapping = readCdRomMapping(winePrefix)
        when {
            game == null -> !mapping.owned
            mapping.linkExists && !mapping.owned -> true
            else -> mapping.owned && mapping.target == game.path
        }
    }.getOrDefault(false)

    private fun clearStaleWineTmpSockets(tmpDir: File): Boolean = runCatching {
        val path = tmpDir.toPath()
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return true
        if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) return false
        Files.newDirectoryStream(path) { child ->
            val name = child.fileName.toString()
            name.startsWith(".wine-") || name.startsWith("wine-")
        }.use { paths ->
            paths.forEach { pathToRemove ->
                ArchiveExtractor.deleteRecursivelyNoFollow(pathToRemove.toFile())
                check(!Files.exists(pathToRemove, LinkOption.NOFOLLOW_LINKS))
            }
        }
        true
    }.getOrDefault(false)

    private fun readLogTail(file: File, limit: Int = 65_536): String = runCatching {
        java.io.RandomAccessFile(file, "r").use { input ->
            val size = minOf(limit.toLong(), input.length()).toInt()
            input.seek(input.length() - size)
            ByteArray(size).also(input::readFully).toString(Charsets.UTF_8)
        }
    }.getOrDefault("")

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
