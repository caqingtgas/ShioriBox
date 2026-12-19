package io.github.caqingtgas.shioribox.data

import android.content.Context
import android.os.Build
import android.os.Process as AndroidProcess
import com.winlator.cmod.core.XServerTelemetry
import io.github.caqingtgas.shioribox.BuildConfig
import io.github.caqingtgas.shioribox.core.doctor.DiagnosticBundleBuilder
import io.github.caqingtgas.shioribox.core.doctor.RepairActionType
import io.github.caqingtgas.shioribox.core.engine.GameDirectoryScanner
import io.github.caqingtgas.shioribox.core.model.GameLocale
import io.github.caqingtgas.shioribox.core.model.RendererBackend
import io.github.caqingtgas.shioribox.core.model.TranslatorPreset
import io.github.caqingtgas.shioribox.core.model.VulkanDriverMode
import io.github.caqingtgas.shioribox.core.model.WineRuntimeMode
import io.github.caqingtgas.shioribox.core.saves.SaveArchiveManager
import io.github.caqingtgas.shioribox.core.saves.SaveArchiveManifest
import io.github.caqingtgas.shioribox.core.saves.SaveLocationSummary
import io.github.caqingtgas.shioribox.core.saves.SaveLocator
import io.github.caqingtgas.shioribox.core.saves.SaveRootType
import io.github.caqingtgas.shioribox.runtime.LauncherLogger
import io.github.caqingtgas.shioribox.runtime.ShioriRuntimeManager
import io.github.caqingtgas.shioribox.runtime.VnLaunchRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.TimeUnit

class GameLibraryRepository(
    private val context: Context,
    private val gameDao: GameEntryDao,
    private val runtimeManager: ShioriRuntimeManager,
) {
    private val json = Json { prettyPrint = true; ignoreUnknownKeys = true }

    fun observeGames(): Flow<List<GameEntryEntity>> = gameDao.observeAll()

    suspend fun getGame(id: String): GameEntryEntity? = withContext(Dispatchers.IO) {
        gameDao.getById(id)
    }

    suspend fun discoverExecutables(gameDir: File): List<File> = withContext(Dispatchers.IO) {
        GameDirectoryScanner.discoverExecutables(gameDir)
    }

    suspend fun importGame(gameDir: File, executableFile: File): GameEntryEntity =
        withContext(Dispatchers.IO) {
            val canonDir = gameDir.canonicalFile
            val canonExe = executableFile.canonicalFile
            require(canonDir.isDirectory) { "游戏目录无效：${gameDir.absolutePath}" }
            require(canonExe.isFile) { "可执行文件无效：${executableFile.absolutePath}" }
            require(canonExe.path == canonDir.path || canonExe.path.startsWith(canonDir.path + File.separator)) {
                "主程序文件必须位于所选游戏目录内"
            }

            val gpuRenderer = runtimeManager.getGpuRendererString()
            val report = GameDirectoryScanner.inspectGame(canonDir, canonExe, gpuRenderer)
            val relExePath = canonExe.relativeTo(canonDir).invariantSeparatorsPath
            // Canonical relative EXE path is the sole unique key inside a game directory
            val existing = gameDao.findByPath(canonDir.absolutePath, relExePath)

            val title = existing?.title ?: canonDir.name.ifBlank {
                canonExe.nameWithoutExtension
            }
            val safeVulkanDefault = if (report.recommendedPreset.vulkanDriver == VulkanDriverMode.TURNIP) {
                VulkanDriverMode.AUTO
            } else {
                report.recommendedPreset.vulkanDriver
            }
            val entity = GameEntryEntity(
                id = existing?.id ?: UUID.randomUUID().toString(),
                title = title,
                gameDirPath = canonDir.absolutePath,
                executableName = relExePath,
                engineId = report.engine.engineId,
                engineDisplayName = report.engine.displayName,
                peArchitecture = report.pe.architecture.name,
                requiresVcRedist = report.pe.requiresVcRedist,
                selectedLocale = existing?.selectedLocale ?: GameLocale.AUTO.name,
                recommendedLocale = report.recommendedPreset.recommendedLocale.name,
                wineRuntimeMode = existing?.wineRuntimeMode ?: report.recommendedPreset.wineRuntime.name,
                rendererBackend = existing?.rendererBackend ?: report.recommendedPreset.renderer.name,
                vulkanDriverMode = existing?.vulkanDriverMode ?: safeVulkanDefault.name,
                translatorPreset = existing?.translatorPreset ?: report.recommendedPreset.translatorPreset.name,
                videoSafeMode = existing?.videoSafeMode ?: false,
                virtualDesktop = existing?.virtualDesktop ?: report.recommendedPreset.virtualDesktop,
                resolution = existing?.resolution ?: report.recommendedPreset.resolution,
                detectedHookDllsJson = json.encodeToString(report.hookDlls),
                disabledHookDllsJson = existing?.disabledHookDllsJson ?: "[]",
                coverRelativePath = report.detectedCoverRelativePath ?: existing?.coverRelativePath,
                playTimeSeconds = existing?.playTimeSeconds ?: 0L,
                lastPlayedEpochMs = existing?.lastPlayedEpochMs ?: 0L,
                addedAtEpochMs = existing?.addedAtEpochMs ?: System.currentTimeMillis(),
                lastExitCode = existing?.lastExitCode,
                lastDiagnosisTitle = existing?.lastDiagnosisTitle,
            )
            gameDao.upsert(entity)
            entity
        }

    suspend fun rescanGame(entity: GameEntryEntity): GameEntryEntity? = withContext(Dispatchers.IO) {
        val canonDir = File(entity.gameDirPath).canonicalFile
        val canonExe = File(canonDir, entity.executableName).canonicalFile
        if (!canonDir.isDirectory || !canonExe.isFile) return@withContext null
        if (canonExe.path != canonDir.path && !canonExe.path.startsWith(canonDir.path + File.separator)) {
            return@withContext null
        }
        val gpuRenderer = runtimeManager.getGpuRendererString()
        val report = GameDirectoryScanner.inspectGame(canonDir, canonExe, gpuRenderer)
        // Update ONLY scan-derived metadata columns so concurrent user settings / playtime are never clobbered
        gameDao.updateScanMetadata(
            id = entity.id,
            engineId = report.engine.engineId,
            engineDisplayName = report.engine.displayName,
            peArchitecture = report.pe.architecture.name,
            requiresVcRedist = report.pe.requiresVcRedist,
            recommendedLocale = report.recommendedPreset.recommendedLocale.name,
            detectedHookDllsJson = json.encodeToString(report.hookDlls),
            coverRelativePath = report.detectedCoverRelativePath,
        )
        gameDao.getById(entity.id)
    }

    suspend fun updateLocale(gameId: String, locale: GameLocale) = withContext(Dispatchers.IO) {
        gameDao.updateLocale(gameId, locale.name)
    }

    suspend fun updateVideoSafeMode(gameId: String, enabled: Boolean) = withContext(Dispatchers.IO) {
        gameDao.updateVideoSafeMode(gameId, enabled)
    }

    suspend fun updateDisabledHookDlls(gameId: String, disabled: Set<String>) = withContext(Dispatchers.IO) {
        gameDao.updateDisabledHookDlls(gameId, json.encodeToString(disabled.sorted()))
    }

    suspend fun updateRenderer(gameId: String, renderer: RendererBackend) = withContext(Dispatchers.IO) {
        gameDao.updateRenderer(gameId, renderer.name)
    }

    suspend fun updateVulkanDriver(gameId: String, driver: VulkanDriverMode) = withContext(Dispatchers.IO) {
        gameDao.updateVulkanDriver(gameId, driver.name)
    }

    suspend fun updateWineRuntime(gameId: String, runtime: WineRuntimeMode) = withContext(Dispatchers.IO) {
        gameDao.updateWineRuntime(gameId, runtime.name)
    }

    suspend fun updateTranslatorPreset(gameId: String, preset: TranslatorPreset) = withContext(Dispatchers.IO) {
        gameDao.updateTranslatorPreset(gameId, preset.name)
    }

    suspend fun updateResolution(gameId: String, resolution: String) = withContext(Dispatchers.IO) {
        gameDao.updateResolution(gameId, resolution)
    }

    suspend fun updateVirtualDesktop(gameId: String, virtualDesktop: Boolean) = withContext(Dispatchers.IO) {
        gameDao.updateVirtualDesktop(gameId, virtualDesktop)
    }

    suspend fun deleteGame(id: String) = withContext(Dispatchers.IO) {
        gameDao.deleteById(id)
    }

    suspend fun recordSession(
        gameId: String,
        durationMs: Long,
        exitCode: Int,
        diagnosisTitle: String?,
    ) = withContext(Dispatchers.IO) {
        val deltaSec = (durationMs / 1000L).coerceAtLeast(0L)
        gameDao.recordSessionResult(
            id = gameId,
            deltaSeconds = deltaSec,
            playedAtMs = System.currentTimeMillis(),
            exitCode = exitCode,
            diagnosisTitle = diagnosisTitle,
        )
    }

    suspend fun applyRepairAction(gameId: String, action: RepairActionType): GameEntryEntity? =
        withContext(Dispatchers.IO) {
            when (action) {
                RepairActionType.SWITCH_LOCALE_JP -> gameDao.updateLocale(gameId, GameLocale.JA_JP.name)
                RepairActionType.SWITCH_LOCALE_ZH_CN -> gameDao.updateLocale(gameId, GameLocale.ZH_CN.name)
                RepairActionType.ENABLE_HOOK_DLLS -> gameDao.updateDisabledHookDlls(gameId, "[]")
                RepairActionType.ENABLE_VIDEO_SAFE_MODE -> gameDao.updateVideoSafeMode(gameId, true)
                RepairActionType.SWITCH_RENDERER_WINED3D -> gameDao.updateRenderer(gameId, RendererBackend.WINED3D.name)
                RepairActionType.SWITCH_DRIVER_SYSTEM -> gameDao.updateVulkanDriver(gameId, VulkanDriverMode.SYSTEM.name)
                RepairActionType.SWITCH_WINE_WOW64_BOX64 -> gameDao.updateWineRuntime(gameId, WineRuntimeMode.WOW64_BOX64.name)
                RepairActionType.INSTALL_VC_REDIST,
                RepairActionType.EXPORT_DIAGNOSTIC_BUNDLE -> Unit
            }
            gameDao.getById(gameId)
        }

    fun buildLaunchRequest(entity: GameEntryEntity, verboseDiagnostics: Boolean = BuildConfig.DEBUG): VnLaunchRequest {
        val requested = entity.parsedLocale()
        val effectiveLocale = if (requested == GameLocale.AUTO) {
            entity.parsedRecommendedLocale()
        } else {
            requested
        }
        val gameDir = File(entity.gameDirPath).canonicalFile
        val exeFile = File(gameDir, entity.executableName).canonicalFile
        if (exeFile.path != gameDir.path && !exeFile.path.startsWith(gameDir.path + File.separator)) {
            throw SecurityException("游戏主程序路径越界：${entity.executableName}")
        }
        return VnLaunchRequest(
            gameId = entity.id,
            gameTitle = entity.title,
            gameDir = gameDir,
            executableFile = exeFile,
            locale = effectiveLocale,
            wineRuntime = entity.parsedWineRuntime(),
            renderer = entity.parsedRenderer(),
            vulkanDriver = entity.parsedVulkanDriver(),
            translatorPreset = entity.parsedTranslatorPreset(),
            hookDllCandidates = entity.parsedHookDlls(),
            disabledHookDlls = entity.parsedDisabledHookDlls(),
            videoSafeMode = entity.videoSafeMode,
            resolution = entity.resolution,
            virtualDesktop = entity.virtualDesktop,
            verboseDiagnostics = verboseDiagnostics,
        )
    }

    private fun buildSaveRootDirs(gameDir: File): Map<SaveRootType, File> {
        val driveC = File(runtimeManager.getPrefixDir(), ".wine/drive_c")
        val userDir = File(driveC, "users/xuser")
        return mapOf(
            SaveRootType.GAME_DIR to gameDir,
            SaveRootType.APPDATA_ROAMING to File(userDir, "AppData/Roaming"),
            SaveRootType.APPDATA_LOCAL to File(userDir, "AppData/Local"),
            SaveRootType.DOCUMENTS to File(userDir, "Documents"),
            SaveRootType.SAVED_GAMES to File(userDir, "Saved Games"),
        )
    }

    suspend fun locateSaves(entity: GameEntryEntity): List<SaveLocationSummary> =
        withContext(Dispatchers.IO) {
            val gameDir = File(entity.gameDirPath)
            val driveC = File(runtimeManager.getPrefixDir(), ".wine/drive_c")
            SaveLocator.locateSaves(
                gameDir = gameDir,
                winePrefixDriveC = driveC,
                extraHints = listOf(entity.title, gameDir.name),
            )
        }

    suspend fun exportSaves(entity: GameEntryEntity): Result<Pair<File, SaveArchiveManifest>> =
        withContext(Dispatchers.IO) {
            runCatching {
                val gameDir = File(entity.gameDirPath)
                val locations = locateSaves(entity)
                require(locations.isNotEmpty()) { "未在游戏目录或容器用户目录中发现可导出的存档文件" }
                val exportsDir = File(context.filesDir, "exports").apply { mkdirs() }
                val safeName = entity.title.replace(Regex("[^a-zA-Z0-9\\u4e00-\\u9fa5_-]"), "_").take(36)
                val outFile = File(exportsDir, "${safeName}_${System.currentTimeMillis()}.vnsave.zip")
                val deviceLabel = "${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE})"
                val manifest = SaveArchiveManager.exportZip(
                    outputZip = outFile,
                    gameId = entity.id,
                    gameTitle = entity.title,
                    sourceDevice = deviceLabel,
                    locations = locations,
                    rootDirs = buildSaveRootDirs(gameDir),
                )
                outFile to manifest
            }
        }

    suspend fun importSaves(entity: GameEntryEntity, inputZip: File): Result<SaveArchiveManifest> =
        withContext(Dispatchers.IO) {
            runCatching {
                val gameDir = File(entity.gameDirPath)
                val backupDir = File(runtimeManager.getBackupsDir(), "${entity.id}_${System.currentTimeMillis()}")
                SaveArchiveManager.importZip(
                    inputZip = inputZip,
                    targetRootDirs = buildSaveRootDirs(gameDir),
                    backupDir = backupDir,
                )
            }
        }

    suspend fun exportDiagnosticBundle(
        sessionId: String,
        game: GameEntryEntity?,
        extraLogs: Map<String, String> = emptyMap(),
        rawDebugMode: Boolean = BuildConfig.DEBUG,
    ): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val logsDir = runtimeManager.getLogsDir()
            DiagnosticBundleBuilder.enforceLogQuota(logsDir)
            val exportsDir = File(context.filesDir, "exports").apply { mkdirs() }
            val outZip = File(exportsDir, "shioribox-diag-${sessionId.take(12)}.zip")
            val collected = linkedMapOf<String, String>()
            collected.putAll(extraLogs)

            val pinnedLogNames = listOf(
                LauncherLogger.LOG_FILENAME,
                XServerTelemetry.LOG_FILENAME,
                "vulkan_wrapper.log",
            )
            for (name in pinnedLogNames) {
                val f = File(logsDir, name)
                if (f.isFile && f.length() > 0L) {
                    collected[name] = runCatching { f.readText() }.getOrDefault("")
                }
            }

            // Prioritize the requested session's logs first, then include recent per-session logs across
            // all three streams (session / xserver / vulkan_wrapper) so multi-game exports stay complete.
            val allLogFiles = logsDir.listFiles { f ->
                f.isFile && f.extension == "log" && f.length() > 0L && f.name !in pinnedLogNames
            }?.sortedByDescending { it.lastModified() }.orEmpty()

            val shortReqId = sessionId.take(8).replace(Regex("[^A-Za-z0-9]"), "_")
            val selectedPerSession = linkedSetOf<File>()
            if (shortReqId.isNotBlank()) {
                selectedPerSession.addAll(allLogFiles.filter { it.name.contains(shortReqId, ignoreCase = true) })
            }
            selectedPerSession.addAll(allLogFiles.filter { it.name.startsWith("session_") }.take(8))
            selectedPerSession.addAll(allLogFiles.filter { it.name.startsWith("xserver_") }.take(8))
            selectedPerSession.addAll(allLogFiles.filter { it.name.startsWith("vulkan_wrapper_") }.take(8))
            selectedPerSession.addAll(allLogFiles.filterNot { it in selectedPerSession }.take(2))

            for (f in selectedPerSession) {
                collected[f.name] = runCatching { f.readText() }.getOrDefault("")
            }

            if (rawDebugMode) {
                collected["logcat.log"] = captureProcessLogcat()
                collected["env_snapshot.txt"] = buildEnvironmentSnapshot()
            }

            val status = runtimeManager.getStatus()
            val meta = buildString {
                appendLine("{")
                appendLine("""  "app": "ShioriBox",""")
                appendLine("""  "appVersionName": "${BuildConfig.VERSION_NAME}",""")
                appendLine("""  "sessionId": "$sessionId",""")
                appendLine("""  "device": "${Build.MANUFACTURER} ${Build.MODEL}",""")
                appendLine("""  "androidSdk": ${Build.VERSION.SDK_INT},""")
                appendLine("""  "gpuRenderer": "${runtimeManager.getGpuRendererString().replace("\"", "'")}",""")
                appendLine("""  "engine": "${game?.engineId ?: "none"}",""")
                appendLine("""  "locale": "${game?.selectedLocale ?: "none"}",""")
                appendLine("""  "renderer": "${game?.rendererBackend ?: "none"}",""")
                appendLine("""  "runtimeReady": ${status.isReadyToLaunch}""")
                appendLine("}")
            }
            DiagnosticBundleBuilder.createSanitizedZip(
                outputZip = outZip,
                sessionId = sessionId,
                metadataJson = meta,
                rawLogs = collected,
                gameDirPath = game?.gameDirPath,
                sanitizePaths = !rawDebugMode,
            )
            outZip
        }
    }

    private fun captureProcessLogcat(): String = runCatching {
        val pid = AndroidProcess.myPid().toString()
        val pb = ProcessBuilder("logcat", "-d", "-v", "threadtime", "--pid=$pid", "-t", "1500")
            .redirectErrorStream(true)
        val proc = pb.start()
        val output = proc.inputStream.bufferedReader().use { it.readText() }
        if (!proc.waitFor(3, TimeUnit.SECONDS)) proc.destroyForcibly()
        output.ifBlank { "(logcat empty for pid=$pid)" }
    }.getOrElse { err ->
        "logcat capture failed: ${err.message}"
    }

    private suspend fun buildEnvironmentSnapshot(): String = buildString {
        val status = runtimeManager.getStatus()
        val imageFs = runtimeManager.getImageFsRoot()
        val prefixRoot = runtimeManager.getPrefixDir()
        val winePrefix = File(prefixRoot, ".wine")
        appendLine("=== Runtime Status ===")
        appendLine("ready=${status.isReadyToLaunch} prefixInit=${status.prefixInitialized} installed=${status.installedIds.sorted()}")
        appendLine("missing=${status.missingRequiredIds} wine=${status.wineBinaryPath} box64=${status.box64BinaryPath}")
        appendLine("nativeLibraryDir=${context.applicationInfo.nativeLibraryDir}")
        appendLine("filesDir=${context.filesDir.absolutePath}")

        appendLine("\n=== Games DB ===")
        runCatching { gameDao.listAll() }.getOrDefault(emptyList()).forEach { g ->
            appendLine(
                "- title=${g.title} | engine=${g.engineId}(${g.peArchitecture}) | locale=${g.selectedLocale}/${g.recommendedLocale} " +
                    "| runtime=${g.wineRuntimeMode} | renderer=${g.rendererBackend} | vk=${g.vulkanDriverMode} " +
                    "| vd=${g.virtualDesktop}:${g.resolution} | lastExit=${g.lastExitCode} | path=${g.gameDirPath}/${g.executableName}",
            )
        }

        appendLine("\n=== Dosdevices ===")
        File(winePrefix, "dosdevices").listFiles()?.sortedBy { it.name }?.forEach { f ->
            val target = runCatching { Files.readSymbolicLink(f.toPath()).toString() }.getOrElse { "(not symlink)" }
            appendLine("  ${f.name} -> $target")
        }

        appendLine("\n=== Key Prefix Files ===")
        listOf(
            File(winePrefix, "drive_c/windows/system32/kernel32.dll"),
            File(winePrefix, "drive_c/windows/system32/wow64.dll"),
            File(winePrefix, "drive_c/windows/syswow64/kernel32.dll"),
            File(winePrefix, "drive_c/windows/system32/locale.nls"),
            File(winePrefix, ".update-timestamp"),
            File(winePrefix, ".shiori_dll_links"),
            File(winePrefix, "system.reg"),
            File(winePrefix, "user.reg"),
        ).forEach { f ->
            val sym = runCatching {
                if (Files.isSymbolicLink(f.toPath())) " -> ${Files.readSymbolicLink(f.toPath())}" else ""
            }.getOrDefault("")
            appendLine("  ${f.relativeTo(winePrefix).path}: exists=${f.exists()} len=${f.length()}$sym")
        }

        appendLine("\n=== Key ImageFS Graphics/Audio Libs ===")
        listOf(
            "usr/lib/libvulkan_wrapper.so",
            "usr/lib/libvulkan.so.1",
            "usr/lib/libGL.so.1",
            "usr/lib/libGL.so.1.5.0",
            "usr/lib/libglapi.so.0",
            "usr/lib/libandroid-sysvshm.so",
            "usr/lib/libasound.so.2",
            "usr/lib/alsa-lib/libasound_module_pcm_android_aserver.so",
            "usr/bin/box64",
        ).forEach { rel ->
            val f = File(imageFs, rel)
            val sym = runCatching {
                if (Files.isSymbolicLink(f.toPath())) " -> ${Files.readSymbolicLink(f.toPath())}" else ""
            }.getOrDefault("")
            appendLine("  $rel: exists=${f.exists()} len=${f.length()} exec=${f.canExecute()}$sym")
        }

        appendLine("\n=== wrapper_icd.aarch64.json ===")
        val icd = File(imageFs, "usr/share/vulkan/icd.d/wrapper_icd.aarch64.json")
        appendLine(if (icd.isFile) runCatching { icd.readText() }.getOrDefault("(read err)") else "(missing)")

        appendLine("=== fonts.conf ===")
        val fc = File(imageFs, "usr/etc/fonts/fonts.conf")
        appendLine(if (fc.isFile) runCatching { fc.readText() }.getOrDefault("(read err)") else "(missing)")

        appendLine("=== user.reg [Software\\\\Wine\\\\Explorer|Drivers|Fonts] ===")
        val userReg = File(winePrefix, "user.reg")
        if (userReg.isFile) {
            runCatching {
                var capture = false
                userReg.useLines { seq ->
                    for (line in seq) {
                        if (line.startsWith("[")) {
                            capture = line.contains("Software\\\\Wine\\\\Explorer", ignoreCase = true) ||
                                line.contains("Software\\\\Wine\\\\Drivers", ignoreCase = true) ||
                                line.contains("Software\\\\Wine\\\\Fonts]", ignoreCase = true)
                        }
                        if (capture) appendLine("  $line")
                    }
                }
            }
        }
    }
}
