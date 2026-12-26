package io.github.caqingtgas.shioribox.data

import android.content.Context
import android.os.Build
import android.os.Process as AndroidProcess
import com.winlator.cmod.core.XServerTelemetry
import io.github.caqingtgas.shioribox.BuildConfig
import io.github.caqingtgas.shioribox.core.doctor.CrashDoctorEngine
import io.github.caqingtgas.shioribox.core.doctor.DiagnosticBundleBuilder
import io.github.caqingtgas.shioribox.core.doctor.RepairActionType
import io.github.caqingtgas.shioribox.core.engine.AdrenoPresetRouter
import io.github.caqingtgas.shioribox.core.engine.EngineFingerprinter
import io.github.caqingtgas.shioribox.core.engine.GameDirectoryScanner
import io.github.caqingtgas.shioribox.core.locale.CjkLocaleDetector
import io.github.caqingtgas.shioribox.core.model.EngineMatch
import io.github.caqingtgas.shioribox.core.model.GameLocale
import io.github.caqingtgas.shioribox.core.model.PeArchitecture
import io.github.caqingtgas.shioribox.core.model.PeInspectionResult
import io.github.caqingtgas.shioribox.core.model.RendererBackend
import io.github.caqingtgas.shioribox.core.model.TranslatorPreset
import io.github.caqingtgas.shioribox.core.model.VulkanDriverMode
import io.github.caqingtgas.shioribox.core.model.WineRuntimeMode
import io.github.caqingtgas.shioribox.core.pe.PeIconExtractor
import io.github.caqingtgas.shioribox.core.pe.PeInspector
import io.github.caqingtgas.shioribox.core.rules.HotfixRulesConstants
import io.github.caqingtgas.shioribox.core.rules.HotfixRulesHolder
import io.github.caqingtgas.shioribox.core.rules.HotfixRulesStore
import io.github.caqingtgas.shioribox.core.saves.SaveArchiveManager
import io.github.caqingtgas.shioribox.core.saves.SaveArchiveManifest
import io.github.caqingtgas.shioribox.core.saves.SaveLocationSummary
import io.github.caqingtgas.shioribox.core.saves.SaveLocator
import io.github.caqingtgas.shioribox.core.saves.SaveRootType
import io.github.caqingtgas.shioribox.diag.MultiEngineLogCollector
import io.github.caqingtgas.shioribox.runtime.FastGameStorageManager
import io.github.caqingtgas.shioribox.runtime.LauncherLogger
import io.github.caqingtgas.shioribox.runtime.RuntimeInstallStatus
import io.github.caqingtgas.shioribox.runtime.ShioriRuntimeManager
import io.github.caqingtgas.shioribox.runtime.VnLaunchRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.BufferedReader
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class GameLibraryRepository(
    private val context: Context,
    private val gameDao: GameEntryDao,
    private val runtimeManager: ShioriRuntimeManager,
    private val hotfixRulesStore: HotfixRulesStore? = null,
    private val fastGameStorageManager: FastGameStorageManager? = null,
) {
    private val json = Json { prettyPrint = true; ignoreUnknownKeys = true }
    private val persistScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val autoFitMutexes = ConcurrentHashMap<String, Mutex>()
    private val pendingAutoFit = ConcurrentHashMap<String, Boolean>()
    private val virtualDesktopMutex = Mutex()
    private val rendererMigrationMutex = Mutex()
    private val wineRuntimeMigrationMutex = Mutex()
    private val legacyMigrationLock = Any()

    fun observeGames(): Flow<List<GameEntryEntity>> = gameDao.observeAll()

    suspend fun getGame(id: String): GameEntryEntity? = withContext(Dispatchers.IO) {
        gameDao.getById(id)
    }

    suspend fun discoverExecutables(gameDir: File): List<File> = withContext(Dispatchers.IO) {
        GameDirectoryScanner.discoverExecutables(gameDir)
    }

    suspend fun discoverPrimaryExecutables(gameDir: File): List<File> = withContext(Dispatchers.IO) {
        GameDirectoryScanner.discoverPrimaryExecutables(gameDir)
    }

    suspend fun classifyExecutableLabel(exeFile: File, gameDir: File): String = withContext(Dispatchers.IO) {
        GameDirectoryScanner.classifyExecutableLabel(exeFile, gameDir)
    }

    private fun prepareEntity(
        canonDir: File,
        canonExe: File,
        gpuRenderer: String?,
        existingByRelPath: Map<String, GameEntryEntity>,
        workTitle: String,
        defaultAutoFit: Boolean,
        isPrimaryLaunch: Boolean,
    ): GameEntryEntity {
        val report = GameDirectoryScanner.inspectGame(canonDir, canonExe, gpuRenderer)
        val relExePath = canonExe.relativeTo(canonDir).invariantSeparatorsPath
        val existing = existingByRelPath[relExePath]
        val extractedIconRel = extractAndCacheIcon(canonExe) ?: existing?.extractedIconPath
        val variantLabel = GameDirectoryScanner.classifyExecutableLabel(canonExe, canonDir)
        val safeVulkanDefault = if (report.recommendedPreset.vulkanDriver == VulkanDriverMode.TURNIP) {
            VulkanDriverMode.AUTO
        } else {
            report.recommendedPreset.vulkanDriver
        }
        return GameEntryEntity(
            id = existing?.id ?: UUID.randomUUID().toString(),
            title = existing?.title ?: workTitle,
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
            autoFitWindow = existing?.autoFitWindow ?: defaultAutoFit,
            extractedIconPath = extractedIconRel,
            variantLabel = variantLabel,
            isPrimaryLaunch = isPrimaryLaunch,
            mountVirtualCdRom = existing?.mountVirtualCdRom ?: false,
        )
    }

    suspend fun importGame(
        gameDir: File,
        executableFile: File,
        makePrimary: Boolean = true,
        defaultAutoFit: Boolean = true,
    ): GameEntryEntity = withContext(Dispatchers.IO) {
        val canonDir = gameDir.canonicalFile
        val canonExe = executableFile.canonicalFile
        require(canonDir.isDirectory) { "游戏目录无效：${gameDir.absolutePath}" }
        require(canonExe.isFile) { "可执行文件无效：${executableFile.absolutePath}" }
        require(canonExe.path == canonDir.path || canonExe.path.startsWith(canonDir.path + File.separator)) {
            "主程序文件必须位于所选游戏目录内"
        }

        val gpuRenderer = runtimeManager.getGpuRendererString()
        val existingDirEntries = gameDao.findByDirPath(canonDir.absolutePath)
        val existingByRelPath = existingDirEntries.associateBy { it.executableName }
        val existingPrimaryId = existingDirEntries.firstOrNull { it.isPrimaryLaunch }?.id
        val workTitle = existingDirEntries.firstOrNull()?.title
            ?: GameDirectoryScanner.deriveDisplayTitle(canonDir, canonExe)
        val relExePath = canonExe.relativeTo(canonDir).invariantSeparatorsPath
        val existingId = existingByRelPath[relExePath]?.id
        val shouldReplacePrimary = makePrimary || existingPrimaryId == null
        val isPrimary = shouldReplacePrimary || (existingId != null && existingId == existingPrimaryId)
        val entity = prepareEntity(
            canonDir = canonDir,
            canonExe = canonExe,
            gpuRenderer = gpuRenderer,
            existingByRelPath = existingByRelPath,
            workTitle = workTitle,
            defaultAutoFit = defaultAutoFit,
            isPrimaryLaunch = isPrimary,
        )
        gameDao.upsertBatch(
            gameDirPath = canonDir.absolutePath,
            entries = listOf(entity),
            replacePrimaryId = if (shouldReplacePrimary) entity.id else null,
        )
        entity
    }

    suspend fun importAllExecutables(
        gameDir: File,
        executables: List<File>,
        defaultAutoFit: Boolean = true,
    ): List<GameEntryEntity> = withContext(Dispatchers.IO) {
        require(executables.isNotEmpty()) { "未找到可导入的可执行文件" }
        val canonDir = gameDir.canonicalFile
        require(canonDir.isDirectory) { "游戏目录无效：${gameDir.absolutePath}" }
        val canonExes = executables.map { exe ->
            val canonExe = exe.canonicalFile
            require(canonExe.isFile) { "可执行文件无效：${exe.absolutePath}" }
            require(canonExe.path == canonDir.path || canonExe.path.startsWith(canonDir.path + File.separator)) {
                "主程序文件必须位于所选游戏目录内"
            }
            canonExe
        }.distinctBy { it.absolutePath }

        val gpuRenderer = runtimeManager.getGpuRendererString()
        val existingDirEntries = gameDao.findByDirPath(canonDir.absolutePath)
        val existingByRelPath = existingDirEntries.associateBy { it.executableName }
        val existingPrimaryId = existingDirEntries.firstOrNull { it.isPrimaryLaunch }?.id
        val workTitle = existingDirEntries.firstOrNull()?.title
            ?: GameDirectoryScanner.deriveDisplayTitle(canonDir, canonExes.first())

        // Keep user's already-selected primary variant intact when scanning more executables in the same directory.
        val prepared = canonExes.mapIndexed { idx, canonExe ->
            val relPath = canonExe.relativeTo(canonDir).invariantSeparatorsPath
            val existingId = existingByRelPath[relPath]?.id
            val isPrimary = if (existingPrimaryId != null) {
                existingId == existingPrimaryId
            } else {
                idx == 0
            }
            prepareEntity(
                canonDir = canonDir,
                canonExe = canonExe,
                gpuRenderer = gpuRenderer,
                existingByRelPath = existingByRelPath,
                workTitle = workTitle,
                defaultAutoFit = defaultAutoFit,
                isPrimaryLaunch = isPrimary,
            )
        }
        val replacePrimaryId = if (existingPrimaryId == null) prepared.first().id else null
        gameDao.upsertBatch(
            gameDirPath = canonDir.absolutePath,
            entries = prepared,
            replacePrimaryId = replacePrimaryId,
        )
        prepared
    }

    /**
     * 无损刷新既有记录的元数据：补齐缺失的 `.exe` PNG 图标缓存、刷新最新识别出的
     * 汉化区域 / 引擎指纹 / PE 架构 / 启动项中文标签，并将纯泛用子目录标题（如「本篇」）
     * 自动补全为「父目录 · 子目录」，绝不覆盖用户手动设定的区域、渲染或主启动项选择。
     */
    suspend fun refreshLegacyEntriesOnStartup() = withContext(Dispatchers.IO) {
        val all = runCatching { gameDao.listAll() }.getOrDefault(emptyList())
        val gpuRenderer = runtimeManager.getGpuRendererString()
        val arm64EcReady = runtimeManager.getStatus().arm64EcInstalled && runtimeManager.findFexCoreDlls() != null
        for (entry in all) {
            val canonDir = runCatching { File(entry.gameDirPath).canonicalFile }.getOrNull() ?: continue
            val canonExe = runCatching { File(canonDir, entry.executableName).canonicalFile }.getOrNull() ?: continue
            if (!canonDir.isDirectory || !canonExe.isFile) continue
            if (canonExe.path != canonDir.path && !canonExe.path.startsWith(canonDir.path + File.separator)) continue

            val derivedTitle = GameDirectoryScanner.deriveDisplayTitle(canonDir, canonExe)
            val newTitle = if (entry.title == canonDir.name && derivedTitle != entry.title) derivedTitle else entry.title
            val iconExists = entry.extractedIconPath?.let { File(context.filesDir, it).isFile } == true
            val detectedLocale = CjkLocaleDetector.detectFromExecutableName(canonExe.name)
            val newRecLocale = detectedLocale?.name ?: entry.recommendedLocale
            val freshLabel = GameDirectoryScanner.classifyExecutableLabel(canonExe, canonDir)
            val newLabel = if (entry.variantLabel.isBlank() || freshLabel != entry.variantLabel) freshLabel else entry.variantLabel

            var newEngineId = entry.engineId
            var newEngineDisplayName = entry.engineDisplayName
            var newPeArch = entry.peArchitecture
            var inspectedPe: PeInspectionResult? = null
            if (entry.engineId == "generic-win32" || entry.peArchitecture == PeArchitecture.UNKNOWN.name) {
                val pe = PeInspector.inspect(canonExe).also { inspectedPe = it }
                if (entry.peArchitecture == PeArchitecture.UNKNOWN.name && pe.architecture != PeArchitecture.UNKNOWN) {
                    newPeArch = pe.architecture.name
                }
                if (entry.engineId == "generic-win32") {
                    val exeDir = canonExe.parentFile ?: canonDir
                    val rootMatch = EngineFingerprinter.identify(canonDir, pe)
                    val bestMatch = if (exeDir != canonDir) {
                        val nested = EngineFingerprinter.identify(exeDir, pe)
                        if (nested.confidence > rootMatch.confidence) nested else rootMatch
                    } else rootMatch
                    if (bestMatch.engineId != "generic-win32") {
                        newEngineId = bestMatch.engineId
                        newEngineDisplayName = bestMatch.displayName
                    }
                }
            }

            val needsUpdate = !iconExists ||
                newTitle != entry.title ||
                newRecLocale != entry.recommendedLocale ||
                newLabel != entry.variantLabel ||
                newEngineId != entry.engineId ||
                newEngineDisplayName != entry.engineDisplayName ||
                newPeArch != entry.peArchitecture
            if (needsUpdate) {
                val newIcon = if (!iconExists) extractAndCacheIcon(canonExe) else entry.extractedIconPath
                runCatching {
                    gameDao.updateEnrichedMetadata(
                        id = entry.id,
                        expectedTitle = entry.title,
                        title = newTitle,
                        engineId = newEngineId,
                        engineDisplayName = newEngineDisplayName,
                        peArchitecture = newPeArch,
                        extractedIconPath = newIcon,
                        recommendedLocale = newRecLocale,
                        variantLabel = newLabel,
                    )
                }
            }

            virtualDesktopMutex.withLock {
                val latestVirtualDesktop = runCatching { gameDao.getById(entry.id)?.virtualDesktop }.getOrNull()
                    ?: entry.virtualDesktop
                if (shouldBackfillUnityVirtualDesktop(
                        engineId = newEngineId,
                        currentVirtualDesktop = latestVirtualDesktop,
                        alreadyMigratedIds = readUnityVdBackfilledIds(),
                        entryId = entry.id,
                    )
                ) {
                    val updated = runCatching {
                        gameDao.updateVirtualDesktop(entry.id, true)
                    }.isSuccess
                    if (updated) {
                        markUnityVdBackfilled(entry.id)
                    }
                }
            }

            rendererMigrationMutex.withLock {
                val latestRenderer = runCatching { gameDao.getById(entry.id)?.rendererBackend }.getOrNull()
                    ?: entry.rendererBackend
                val d3d9Migrated = readD3d9DxvkBackfilledIds()
                val systemNnnMigrated = readSystemNnnCncBackfilledIds()
                val d3d9SarekMigrated = readD3d9SarekBackfilledIds()
                val isRegHelper = GameDirectoryScanner.isRegistryHelper(canonExe)
                val eligibleForWineD3dMigration = latestRenderer.equals(RendererBackend.WINED3D.name, ignoreCase = true) &&
                    (entry.id !in d3d9Migrated || entry.id !in systemNnnMigrated)
                val eligibleForSarekMigration = latestRenderer.equals(RendererBackend.DXVK_MODERN.name, ignoreCase = true) &&
                    entry.id !in d3d9SarekMigrated &&
                    entry.id !in d3d9Migrated
                if (!isRegHelper && (eligibleForWineD3dMigration || eligibleForSarekMigration)) {
                    val peForRouting = inspectedPe ?: PeInspector.inspect(canonExe)
                    val exeDir = canonExe.parentFile ?: canonDir
                    val isChromium = EngineFingerprinter.isChromiumBasedEngine(newEngineId, canonDir, peForRouting) ||
                        (exeDir != canonDir && EngineFingerprinter.isChromiumBasedEngine(newEngineId, exeDir, peForRouting))
                    if (eligibleForWineD3dMigration) {
                        val d3d9Target = resolveD3d9DxvkBackfillTarget(
                            engineId = newEngineId,
                            currentRenderer = latestRenderer,
                            pe = peForRouting,
                            isRegistryHelper = false,
                            isChromium = isChromium,
                            gpuRenderer = gpuRenderer,
                            alreadyMigratedIds = d3d9Migrated,
                            entryId = entry.id,
                        )
                        if (d3d9Target != null) {
                            val updated = runCatching {
                                gameDao.updateRenderer(entry.id, d3d9Target.name)
                            }.isSuccess
                            if (updated) {
                                markD3d9DxvkBackfilled(entry.id)
                                if (d3d9Target == RendererBackend.DXVK_SAREK) {
                                    markD3d9SarekBackfilled(entry.id)
                                }
                            }
                        } else {
                            val systemNnnTarget = resolveSystemNnnCncBackfillTarget(
                                engineId = newEngineId,
                                currentRenderer = latestRenderer,
                                pe = peForRouting,
                                isRegistryHelper = false,
                                isChromium = isChromium,
                                alreadyMigratedIds = systemNnnMigrated,
                                priorManualOrBackfilledIds = d3d9Migrated,
                                entryId = entry.id,
                            )
                            if (systemNnnTarget != null) {
                                val updated = runCatching {
                                    gameDao.updateRenderer(entry.id, systemNnnTarget.name)
                                }.isSuccess
                                if (updated) {
                                    markSystemNnnCncBackfilled(entry.id)
                                }
                            }
                        }
                    } else if (eligibleForSarekMigration) {
                        val sarekTarget = resolveD3d9SarekBackfillTarget(
                            engineId = newEngineId,
                            currentRenderer = latestRenderer,
                            pe = peForRouting,
                            isRegistryHelper = false,
                            isChromium = isChromium,
                            gpuRenderer = gpuRenderer,
                            alreadyMigratedIds = d3d9SarekMigrated,
                            priorManualOrBackfilledIds = d3d9Migrated,
                            entryId = entry.id,
                        )
                        if (sarekTarget != null) {
                            val updated = runCatching {
                                gameDao.updateRenderer(entry.id, sarekTarget.name)
                            }.isSuccess
                            if (updated) {
                                markD3d9SarekBackfilled(entry.id)
                            }
                        }
                    }
                }
            }

            if (arm64EcReady) {
                wineRuntimeMigrationMutex.withLock {
                    val latestRuntime = runCatching { gameDao.getById(entry.id)?.wineRuntimeMode }.getOrNull()
                        ?: entry.wineRuntimeMode
                    val migratedIds = readCrossProcLauncherArm64EcBackfilledIds()
                    val isRegHelper = GameDirectoryScanner.isRegistryHelper(canonExe)
                    if (!isRegHelper &&
                        latestRuntime.equals(WineRuntimeMode.WOW64_BOX64.name, ignoreCase = true) &&
                        entry.id !in migratedIds
                    ) {
                        val peForRuntime = inspectedPe ?: PeInspector.inspect(canonExe).also { inspectedPe = it }
                        val isCrossProcLauncher = GameDirectoryScanner.isCrossProcessLauncher(
                            executableFile = canonExe,
                            gameDir = canonDir,
                            pe = peForRuntime,
                        )
                        val targetRuntime = resolveCrossProcessLauncherArm64EcBackfillTarget(
                            currentWineRuntime = latestRuntime,
                            isCrossProcessLauncher = isCrossProcLauncher,
                            isRegistryHelper = false,
                            arm64EcReady = true,
                            alreadyMigratedIds = migratedIds,
                            entryId = entry.id,
                        )
                        if (targetRuntime != null) {
                            val updated = runCatching {
                                gameDao.updateWineRuntime(entry.id, targetRuntime.name)
                            }.isSuccess
                            if (updated) {
                                markCrossProcLauncherArm64EcBackfilled(entry.id)
                            }
                        }
                    }
                }
            }
        }
    }

    private fun readUnityVdBackfilledIds(): Set<String> = synchronized(legacyMigrationLock) {
        val prefs = context.getSharedPreferences(PREFS_LEGACY_MIGRATIONS, Context.MODE_PRIVATE)
        prefs.getStringSet(KEY_UNITY_VD_BACKFILLED_IDS, emptySet())?.toSet().orEmpty()
    }

    private fun markUnityVdBackfilled(gameId: String) = synchronized(legacyMigrationLock) {
        val prefs = context.getSharedPreferences(PREFS_LEGACY_MIGRATIONS, Context.MODE_PRIVATE)
        val next = HashSet(prefs.getStringSet(KEY_UNITY_VD_BACKFILLED_IDS, emptySet()).orEmpty())
        if (next.add(gameId)) {
            prefs.edit().putStringSet(KEY_UNITY_VD_BACKFILLED_IDS, next).apply()
        }
    }

    private fun readD3d9DxvkBackfilledIds(): Set<String> = readMigrationIdSet(KEY_D3D9_DXVK_BACKFILLED_IDS)

    private fun markD3d9DxvkBackfilled(gameId: String) = markMigrationId(KEY_D3D9_DXVK_BACKFILLED_IDS, gameId)

    private fun readSystemNnnCncBackfilledIds(): Set<String> = readMigrationIdSet(KEY_SYSTEMNNN_CNC_BACKFILLED_IDS)

    private fun markSystemNnnCncBackfilled(gameId: String) = markMigrationId(KEY_SYSTEMNNN_CNC_BACKFILLED_IDS, gameId)

    private fun readD3d9SarekBackfilledIds(): Set<String> = readMigrationIdSet(KEY_D3D9_SAREK_BACKFILLED_IDS)

    private fun markD3d9SarekBackfilled(gameId: String) = markMigrationId(KEY_D3D9_SAREK_BACKFILLED_IDS, gameId)

    private fun readCrossProcLauncherArm64EcBackfilledIds(): Set<String> =
        readMigrationIdSet(KEY_CROSS_PROC_LAUNCHER_ARM64EC_BACKFILLED_IDS)

    private fun markCrossProcLauncherArm64EcBackfilled(gameId: String) =
        markMigrationId(KEY_CROSS_PROC_LAUNCHER_ARM64EC_BACKFILLED_IDS, gameId)

    private fun markAllRendererMigrationsDone(gameId: String) = synchronized(legacyMigrationLock) {
        val prefs = context.getSharedPreferences(PREFS_LEGACY_MIGRATIONS, Context.MODE_PRIVATE)
        val editor = prefs.edit()
        var dirty = false
        for (key in ALL_RENDERER_MIGRATION_KEYS) {
            val next = HashSet(prefs.getStringSet(key, emptySet()).orEmpty())
            if (next.add(gameId)) {
                editor.putStringSet(key, next)
                dirty = true
            }
        }
        if (dirty) editor.apply()
    }

    private fun readMigrationIdSet(key: String): Set<String> = synchronized(legacyMigrationLock) {
        val prefs = context.getSharedPreferences(PREFS_LEGACY_MIGRATIONS, Context.MODE_PRIVATE)
        prefs.getStringSet(key, emptySet())?.toSet().orEmpty()
    }

    private fun markMigrationId(key: String, gameId: String) = synchronized(legacyMigrationLock) {
        val prefs = context.getSharedPreferences(PREFS_LEGACY_MIGRATIONS, Context.MODE_PRIVATE)
        val next = HashSet(prefs.getStringSet(key, emptySet()).orEmpty())
        if (next.add(gameId)) {
            prefs.edit().putStringSet(key, next).apply()
        }
    }

    suspend fun setPrimaryVariant(gameDirPath: String, entryId: String) = withContext(Dispatchers.IO) {
        gameDao.setPrimaryVariant(gameDirPath, entryId)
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
        val iconRel = extractAndCacheIcon(canonExe)
        val label = GameDirectoryScanner.classifyExecutableLabel(canonExe, canonDir)
        gameDao.updateScanMetadata(
            id = entity.id,
            engineId = report.engine.engineId,
            engineDisplayName = report.engine.displayName,
            peArchitecture = report.pe.architecture.name,
            requiresVcRedist = report.pe.requiresVcRedist,
            recommendedLocale = report.recommendedPreset.recommendedLocale.name,
            detectedHookDllsJson = json.encodeToString(report.hookDlls),
            coverRelativePath = report.detectedCoverRelativePath,
            extractedIconPath = iconRel,
            variantLabel = label,
        )
        gameDao.getById(entity.id)
    }

    suspend fun updateLocale(gameId: String, locale: GameLocale) = withContext(Dispatchers.IO) {
        gameDao.updateLocale(gameId, locale.name)
    }

    suspend fun updateVideoSafeMode(gameId: String, enabled: Boolean) = withContext(Dispatchers.IO) {
        gameDao.updateVideoSafeMode(gameId, enabled)
    }

    suspend fun updateAutoFitWindow(gameId: String, enabled: Boolean) = withContext(Dispatchers.IO) {
        gameDao.updateAutoFitWindow(gameId, enabled)
    }

    /**
     * Application-scoped, per-game serialized persistence so toggling 「满屏 / 原窗」
     * immediately before exiting VnGameActivity never loses the last user choice.
     */
    fun persistAutoFitWindowAsync(gameId: String, enabled: Boolean) {
        pendingAutoFit[gameId] = enabled
        val mutex = autoFitMutexes.computeIfAbsent(gameId) { Mutex() }
        persistScope.launch {
            mutex.withLock {
                while (true) {
                    val nextValue = pendingAutoFit.remove(gameId) ?: break
                    runCatching { gameDao.updateAutoFitWindow(gameId, nextValue) }
                }
            }
        }
    }

    suspend fun updateDisabledHookDlls(gameId: String, disabled: Set<String>) = withContext(Dispatchers.IO) {
        gameDao.updateDisabledHookDlls(gameId, json.encodeToString(disabled.sorted()))
    }

    suspend fun updateRenderer(gameId: String, renderer: RendererBackend) = withContext(Dispatchers.IO) {
        rendererMigrationMutex.withLock {
            markAllRendererMigrationsDone(gameId)
            gameDao.updateRenderer(gameId, renderer.name)
        }
    }

    suspend fun updateVulkanDriver(gameId: String, driver: VulkanDriverMode) = withContext(Dispatchers.IO) {
        gameDao.updateVulkanDriver(gameId, driver.name)
    }

    suspend fun updateWineRuntime(gameId: String, runtime: WineRuntimeMode) = withContext(Dispatchers.IO) {
        wineRuntimeMigrationMutex.withLock {
            markCrossProcLauncherArm64EcBackfilled(gameId)
            gameDao.updateWineRuntime(gameId, runtime.name)
        }
    }

    suspend fun updateTranslatorPreset(gameId: String, preset: TranslatorPreset) = withContext(Dispatchers.IO) {
        gameDao.updateTranslatorPreset(gameId, preset.name)
    }

    suspend fun updateResolution(gameId: String, resolution: String) = withContext(Dispatchers.IO) {
        gameDao.updateResolution(gameId, resolution)
    }

    suspend fun updateVirtualDesktop(gameId: String, virtualDesktop: Boolean) = withContext(Dispatchers.IO) {
        virtualDesktopMutex.withLock {
            markUnityVdBackfilled(gameId)
            gameDao.updateVirtualDesktop(gameId, virtualDesktop)
        }
    }

    suspend fun updateMountVirtualCdRom(gameId: String, enabled: Boolean) = withContext(Dispatchers.IO) {
        gameDao.updateMountVirtualCdRom(gameId, enabled)
    }

    suspend fun deleteGame(id: String) = withContext(Dispatchers.IO) {
        gameDao.deleteAndPromotePrimary(id)
    }

    suspend fun deleteWorkGroup(gameDirPath: String) = withContext(Dispatchers.IO) {
        gameDao.deleteByDirPath(gameDirPath)
    }

    suspend fun recordSession(
        gameId: String,
        durationMs: Long,
        exitCode: Int,
        diagnosisTitle: String?,
        playedAtMs: Long = System.currentTimeMillis(),
    ) = withContext(Dispatchers.IO) {
        val deltaSec = (durationMs / 1000L).coerceAtLeast(0L)
        gameDao.recordSessionResult(
            id = gameId,
            deltaSeconds = deltaSec,
            playedAtMs = playedAtMs,
            exitCode = exitCode,
            diagnosisTitle = diagnosisTitle,
        )
    }

    /**
     * Application-scoped session result persistence so immediately finishing VnGameActivity
     * never cancels the Room DB write of lastExitCode and playTimeSeconds.
     */
    fun recordSessionAsync(
        gameId: String,
        durationMs: Long,
        exitCode: Int,
        diagnosisTitle: String?,
    ) {
        val playedAtMs = System.currentTimeMillis()
        persistScope.launch {
            runCatching { recordSession(gameId, durationMs, exitCode, diagnosisTitle, playedAtMs) }
        }
    }

    suspend fun applyRepairAction(gameId: String, action: RepairActionType): GameEntryEntity? =
        withContext(Dispatchers.IO) {
            when (action) {
                RepairActionType.SWITCH_LOCALE_JP -> gameDao.updateLocale(gameId, GameLocale.JA_JP.name)
                RepairActionType.SWITCH_LOCALE_ZH_CN -> gameDao.updateLocale(gameId, GameLocale.ZH_CN.name)
                RepairActionType.ENABLE_HOOK_DLLS -> gameDao.updateDisabledHookDlls(gameId, "[]")
                RepairActionType.ENABLE_VIDEO_SAFE_MODE -> gameDao.updateVideoSafeMode(gameId, true)
                RepairActionType.SWITCH_RENDERER_WINED3D -> rendererMigrationMutex.withLock {
                    markAllRendererMigrationsDone(gameId)
                    gameDao.updateRenderer(gameId, RendererBackend.WINED3D.name)
                }
                RepairActionType.SWITCH_DRIVER_SYSTEM -> gameDao.updateVulkanDriver(gameId, VulkanDriverMode.SYSTEM.name)
                RepairActionType.SWITCH_WINE_WOW64_BOX64 -> wineRuntimeMigrationMutex.withLock {
                    markCrossProcLauncherArm64EcBackfilled(gameId)
                    gameDao.updateWineRuntime(gameId, WineRuntimeMode.WOW64_BOX64.name)
                }
                RepairActionType.INSTALL_VC_REDIST,
                RepairActionType.EXPORT_DIAGNOSTIC_BUNDLE -> Unit
            }
            gameDao.getById(gameId)
        }

    /**
     * Resolves the effective game directory for launching, save management, and engine log collection:
     * returns the ready internal fast copy (`filesDir/fast_games/<dirKey>/`) when intact and the
     * target executable passes non-empty + baseline size verification, otherwise safely falls back
     * to the original external directory without deleting the fast copy or its saves.
     */
    fun resolveEffectiveGameDir(entity: GameEntryEntity): File {
        val verified = fastGameStorageManager?.resolveReadyExecutable(entity.gameDirPath, entity.executableName)
        if (verified != null) {
            return verified.first
        }
        return File(entity.gameDirPath).canonicalFile
    }

    fun isUsingFastInternalStorage(entity: GameEntryEntity): Boolean =
        fastGameStorageManager?.resolveReadyExecutable(entity.gameDirPath, entity.executableName) != null

    fun buildLaunchRequest(entity: GameEntryEntity, verboseDiagnostics: Boolean = false): VnLaunchRequest {
        if (fastGameStorageManager?.isBusyForDir(entity.gameDirPath) == true) {
            throw IllegalStateException("该作品正在导入或释放内部高速空间，请稍候完成后再启动")
        }
        val gameDir = resolveEffectiveGameDir(entity)
        val exeFile = File(gameDir, entity.executableName).canonicalFile
        if (exeFile.path != gameDir.path && !exeFile.path.startsWith(gameDir.path + File.separator)) {
            throw SecurityException("游戏主程序路径越界：${entity.executableName}")
        }
        val requested = entity.parsedLocale()
        val effectiveLocale = if (requested == GameLocale.AUTO) {
            CjkLocaleDetector.detectFromExecutableName(exeFile.name) ?: entity.parsedRecommendedLocale()
        } else {
            requested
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
            engineId = entity.engineId,
            chromiumSoftwareMode = true,
            mountVirtualCdRom = entity.mountVirtualCdRom,
        )
    }

    private fun extractAndCacheIcon(canonExe: File): String? = runCatching {
        val diag = PeIconExtractor.extractBestIconWithDiagnostic(canonExe)
        val pngBytes = diag.pngBytes
        if (pngBytes == null) {
            LauncherLogger.info(
                runtimeManager.getLogsDir(),
                "IconExtract",
                "${canonExe.name} (${canonExe.length()}B): ${diag.reason}",
            )
            return@runCatching null
        }
        val iconsDir = File(context.filesDir, "icons").apply { mkdirs() }
        val key = sha256Hex("${canonExe.absolutePath}|${canonExe.length()}|${canonExe.lastModified()}").take(24)
        val outFile = File(iconsDir, "$key.png")
        val tmpFile = File(iconsDir, ".$key.tmp")
        tmpFile.writeBytes(pngBytes)
        if (!tmpFile.renameTo(outFile)) {
            outFile.writeBytes(pngBytes)
            tmpFile.delete()
        }
        "icons/$key.png"
    }.getOrNull()

    suspend fun getDiagnosticLogStats(): Pair<Int, Long> = withContext(Dispatchers.IO) {
        val logsDir = runtimeManager.getLogsDir()
        if (!Files.isDirectory(logsDir.toPath(), LinkOption.NOFOLLOW_LINKS)) return@withContext 0 to 0L
        var count = 0
        var bytes = 0L
        logsDir.listFiles().orEmpty().forEach { f ->
            if (Files.isRegularFile(f.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                count++
                bytes += f.length()
            }
        }
        count to bytes
    }

    suspend fun clearDiagnosticLogs(): Int = withContext(Dispatchers.IO) {
        val logsDir = runtimeManager.getLogsDir()
        if (!Files.isDirectory(logsDir.toPath(), LinkOption.NOFOLLOW_LINKS)) return@withContext 0
        var removed = 0
        logsDir.listFiles().orEmpty().forEach { f ->
            val p = f.toPath()
            if (Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS) &&
                (f.extension.equals("log", true) || f.extension.equals("txt", true))
            ) {
                if (runCatching { Files.deleteIfExists(p) }.getOrDefault(false)) {
                    removed++
                }
            }
        }
        removed
    }

    private fun sha256Hex(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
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
            val gameDir = resolveEffectiveGameDir(entity)
            val externalDirName = File(entity.gameDirPath).name
            val driveC = File(runtimeManager.getPrefixDir(), ".wine/drive_c")
            val siblings = gameDao.findByDirPath(entity.gameDirPath).ifEmpty { listOf(entity) }
            val hints = linkedSetOf<String>()
            if (entity.title.isNotBlank()) hints.add(entity.title)
            if (externalDirName.isNotBlank()) hints.add(externalDirName)
            if (gameDir.name.isNotBlank()) hints.add(gameDir.name)

            val genericStems = setOf("game", "main", "start", "launcher", "setup", "unins000", "dxsetup", "config")
            val saveDirNames = setOf("save", "saves", "savedata", "save_data", "save data", "userdata", "user_data", "saved games")
            for (variant in siblings) {
                val exeStem = File(variant.executableName).nameWithoutExtension
                val lowerStem = exeStem.lowercase(Locale.ROOT)
                if (exeStem.length >= 3 && lowerStem !in genericStems) {
                    hints.add(exeStem)
                }
                // Include nested variant save folders (e.g. bin/save, chs/savedata) while staying inside gameDir.
                val relParent = File(variant.executableName).parent ?: continue
                val nestedDir = runCatching { File(gameDir, relParent).canonicalFile }.getOrNull() ?: continue
                if (!nestedDir.path.startsWith(gameDir.path + File.separator)) continue
                if (!Files.isDirectory(nestedDir.toPath(), LinkOption.NOFOLLOW_LINKS)) continue
                nestedDir.listFiles().orEmpty().forEach { child ->
                    if (Files.isDirectory(child.toPath(), LinkOption.NOFOLLOW_LINKS) &&
                        child.name.lowercase(Locale.ROOT) in saveDirNames
                    ) {
                        val rel = child.relativeTo(gameDir).invariantSeparatorsPath
                        hints.add("GAME_DIR:$rel")
                    }
                }
            }
            SaveLocator.locateSaves(
                gameDir = gameDir,
                winePrefixDriveC = driveC,
                extraHints = hints.toList(),
            )
        }

    suspend fun exportSaves(entity: GameEntryEntity): Result<Pair<File, SaveArchiveManifest>> =
        withContext(Dispatchers.IO) {
            runCatching {
                val gameDir = resolveEffectiveGameDir(entity)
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
                val storage = fastGameStorageManager
                if (storage != null) {
                    storage.withDirLockAndOptionalSync(entity.gameDirPath) { fastDir ->
                        val gameDir = fastDir ?: File(entity.gameDirPath).canonicalFile
                        val backupDir = File(runtimeManager.getBackupsDir(), "${entity.id}_${System.currentTimeMillis()}")
                        SaveArchiveManager.importZip(
                            inputZip = inputZip,
                            targetRootDirs = buildSaveRootDirs(gameDir),
                            backupDir = backupDir,
                        )
                    }
                } else {
                    val gameDir = File(entity.gameDirPath).canonicalFile
                    val backupDir = File(runtimeManager.getBackupsDir(), "${entity.id}_${System.currentTimeMillis()}")
                    SaveArchiveManager.importZip(
                        inputZip = inputZip,
                        targetRootDirs = buildSaveRootDirs(gameDir),
                        backupDir = backupDir,
                    )
                }
            }
        }

    suspend fun exportDiagnosticBundle(
        sessionId: String,
        game: GameEntryEntity?,
        extraLogs: Map<String, String> = emptyMap(),
        rawDebugMode: Boolean = false,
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

            val allLogFiles = logsDir.listFiles { f ->
                f.isFile && f.extension == "log" && f.length() > 0L && f.name !in pinnedLogNames
            }?.sortedByDescending { it.lastModified() }.orEmpty()

            val shortReqId = sessionId.take(8).replace(Regex("[^A-Za-z0-9]"), "_")
            val selectedPerSession = linkedSetOf<File>()
            if (shortReqId.isNotBlank()) {
                selectedPerSession.addAll(allLogFiles.filter { it.name.contains(shortReqId, ignoreCase = true) })
            }
            // Keep main session logs separate from *_wineserver.log so tiny wineserver startup logs never crowd out game sessions.
            selectedPerSession.addAll(
                allLogFiles.filter { it.name.startsWith("session_") && !it.name.endsWith("_wineserver.log") }.take(10),
            )
            selectedPerSession.addAll(allLogFiles.filter { it.name.startsWith("xserver_") }.take(10))
            selectedPerSession.addAll(allLogFiles.filter { it.name.startsWith("vulkan_wrapper_") }.take(10))
            selectedPerSession.addAll(
                allLogFiles.filter { it.name.startsWith("session_") && it.name.endsWith("_wineserver.log") }.take(4),
            )
            selectedPerSession.addAll(allLogFiles.filterNot { it in selectedPerSession }.take(4))

            val status = runtimeManager.getStatus()
            if (rawDebugMode) {
                // Insert snapshot and logcat early so they always stay pinned ahead of older per-session logs.
                collected["env_snapshot.txt"] = buildEnvironmentSnapshot(statusOverride = status)
                collected["logcat.log"] = captureProcessLogcat()
                collectLatestUnityPlayerLog()?.let { (label, content) ->
                    collected[label] = content
                }
                val gameDir = game?.let { resolveEffectiveGameDir(it) }
                val engineLogs = runCatching {
                    MultiEngineLogCollector.collectEngineLogs(
                        gameDir = gameDir,
                        prefixDir = runtimeManager.getPrefixDir(),
                        sessionStartEpochMs = 0L,
                    )
                }.getOrDefault(emptyMap())
                for ((relPath, content) in engineLogs) {
                    val flatKey = flattenEngineLogKeyForExport(relPath)
                    if (flatKey !in collected && content.isNotBlank()) {
                        collected[flatKey] = content
                    }
                }
            }

            for (f in selectedPerSession) {
                collected[f.name] = runCatching { f.readText() }.getOrDefault("")
            }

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

    internal suspend fun buildEnvironmentSnapshotForTelemetry(
        statusOverride: RuntimeInstallStatus? = null,
        includeLivePrefixInspection: Boolean = true,
        prefixInspectionSkippedNote: String? = null,
    ): String = withContext(Dispatchers.IO) {
        buildEnvironmentSnapshot(
            statusOverride = statusOverride,
            includeLivePrefixInspection = includeLivePrefixInspection,
            prefixInspectionSkippedNote = prefixInspectionSkippedNote,
        )
    }

    internal fun captureProcessLogcatForTelemetry(): String = captureProcessLogcat()

    private fun flattenEngineLogKeyForExport(relPath: String): String {
        val cleaned = relPath.replace(Regex("[^A-Za-z0-9._-]"), "_").trim('_').ifBlank { "engine.log" }
        val ext = when {
            cleaned.endsWith(".txt", ignoreCase = true) -> ".txt"
            else -> ".log"
        }
        val rawStem = if (cleaned.endsWith(".txt", ignoreCase = true) || cleaned.endsWith(".log", ignoreCase = true)) {
            cleaned.dropLast(4)
        } else {
            cleaned
        }
        val stem = rawStem.trim('_').ifBlank { "log" }
        val prefix = "engine_"
        val maxStem = (63 - prefix.length - ext.length).coerceAtLeast(8)
        return "$prefix${stem.take(maxStem)}$ext"
    }

    internal data class LogcatCaptureResult(
        val output: String,
        val exitCode: Int,
        val timedOut: Boolean,
    )

    private fun runBoundedLogcatCommand(
        command: List<String>,
        timeoutMs: Long,
        maxLines: Int,
        maxBytes: Int,
    ): LogcatCaptureResult {
        val proc = ProcessBuilder(command)
            .redirectErrorStream(true)
            .start()
        runCatching { proc.outputStream.close() }
        val outputRef = AtomicReference("")
        val readerThread = Thread({
            runCatching {
                proc.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                    outputRef.set(readBoundedTail(reader, maxLines = maxLines, maxBytes = maxBytes))
                }
            }
        }, "shioribox-logcat-reader").apply {
            isDaemon = true
            start()
        }
        val finished = proc.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        val exitCode = if (finished) {
            proc.exitValue()
        } else {
            proc.destroyForcibly()
            runCatching { proc.waitFor(200, TimeUnit.MILLISECONDS) }
            runCatching { proc.inputStream.close() }
            -1
        }
        runCatching { readerThread.join(if (finished) 1_000L else 200L) }
        return LogcatCaptureResult(
            output = outputRef.get().orEmpty(),
            exitCode = exitCode,
            timedOut = !finished,
        )
    }

    private fun captureProcessLogcat(): String = runCatching {
        val pid = AndroidProcess.myPid().toString()
        val main = runBoundedLogcatCommand(
            command = listOf("logcat", "-d", "-b", "main,system,crash", "-v", "threadtime", "--pid=$pid"),
            timeoutMs = 3_000L,
            maxLines = 1500,
            maxBytes = 256 * 1024,
        )
        formatLogcatCapture(pid = pid, main = main) {
            runBoundedLogcatCommand(
                command = listOf("logcat", "-d", "-b", "crash", "-v", "threadtime", "-t", "80"),
                timeoutMs = 2_000L,
                maxLines = 80,
                maxBytes = 64 * 1024,
            )
        }
    }.getOrElse { err ->
        "logcat capture failed: ${err.message}"
    }

    private suspend fun buildEnvironmentSnapshot(
        statusOverride: RuntimeInstallStatus? = null,
        includeLivePrefixInspection: Boolean = true,
        prefixInspectionSkippedNote: String? = null,
    ): String = buildString {
        val status = statusOverride ?: runtimeManager.getStatus()
        val imageFs = runtimeManager.getImageFsRoot()
        val prefixRoot = runtimeManager.getPrefixDir()
        val winePrefix = File(prefixRoot, ".wine")
        appendLine("=== Runtime Status ===")
        appendLine("ready=${status.isReadyToLaunch} prefixInit=${status.prefixInitialized} installed=${status.installedIds.sorted()}")
        appendLine("missing=${status.missingRequiredIds} wine=${status.wineBinaryPath} box64=${status.box64BinaryPath}")
        appendLine(
            formatHotfixRulesStatusLine(
                activeVersion = HotfixRulesHolder.current()?.rulesVersion,
                builtinBaseline = HotfixRulesConstants.BUILTIN_RULES_VERSION,
                quarantinedVersion = runCatching { hotfixRulesStore?.loadState()?.quarantinedVersion }.getOrNull(),
            ),
        )
        appendLine("userDx9Dlls=${status.userDirectX9Dlls.size} files=${status.userDirectX9FileCount}")
        appendLine("nativeLibraryDir=${context.applicationInfo.nativeLibraryDir}")
        appendLine("filesDir=${context.filesDir.absolutePath}")

        appendLine("\n=== Games DB ===")
        runCatching { gameDao.listAll() }.getOrDefault(emptyList()).forEach { g ->
            val storageLocation = if (isUsingFastInternalStorage(g)) "FAST_INTERNAL" else "EXTERNAL"
            appendLine(
                "- title=${g.title} [${g.variantLabel}] primary=${g.isPrimaryLaunch} autoFit=${g.autoFitWindow} " +
                    "| engine=${g.engineId}(${g.peArchitecture}) | locale=${g.selectedLocale}/${g.recommendedLocale} " +
                    "| runtime=${g.wineRuntimeMode} | renderer=${g.rendererBackend} | vk=${g.vulkanDriverMode} " +
                    "| vd=${g.virtualDesktop}:${g.resolution} | cdrom=${g.mountVirtualCdRom} | storage=$storageLocation | icon=${g.extractedIconPath != null} | lastExit=${g.lastExitCode} " +
                    "| path=${g.gameDirPath}/${g.executableName}",
            )
        }

        val fastStates = fastGameStorageManager?.states?.value.orEmpty()
        appendLine("\n=== Fast Internal Storage ===")
        if (fastStates.isEmpty()) {
            appendLine("  (none)")
        } else {
            fastStates.values.sortedBy { it.dirKey }.forEach { st ->
                appendLine(
                    "  key=${st.dirKey} phase=${st.phase} bytes=${st.totalBytes} files=${st.fileCount} " +
                        "lastSyncErr=${st.lastSyncErrorZh ?: "none"}",
                )
            }
        }

        if (!includeLivePrefixInspection) {
            appendLine("\n=== Prefix Inspection Skipped ===")
            appendLine("  ${prefixInspectionSkippedNote ?: "shared Wine prefix mutated by a newer session"}")
            return@buildString
        }

        appendLine("\n=== Dosdevices ===")
        File(winePrefix, "dosdevices").listFiles()?.sortedBy { it.name }?.forEach { f ->
            val target = runCatching { Files.readSymbolicLink(f.toPath()).toString() }.getOrElse { "(not symlink)" }
            appendLine("  ${f.name} -> $target")
        }

        appendLine("\n=== Key Prefix & Renderer DLLs ===")
        listOf(
            File(winePrefix, "drive_c/windows/system32/kernel32.dll"),
            File(winePrefix, "drive_c/windows/system32/wow64.dll"),
            File(winePrefix, "drive_c/windows/system32/dxgi.dll"),
            File(winePrefix, "drive_c/windows/system32/d3d11.dll"),
            File(winePrefix, "drive_c/windows/system32/d3d9.dll"),
            File(winePrefix, "drive_c/windows/system32/libarm64ecfex.dll"),
            File(winePrefix, "drive_c/windows/system32/libwow64fex.dll"),
            File(winePrefix, "drive_c/windows/system32/drivers/mountmgr.sys"),
            File(winePrefix, "drive_c/windows/system32/drivers/sharedgpures.sys"),
            File(winePrefix, "drive_c/windows/syswow64/kernel32.dll"),
            File(winePrefix, "drive_c/windows/syswow64/dxgi.dll"),
            File(winePrefix, "drive_c/windows/syswow64/d3d11.dll"),
            File(winePrefix, "drive_c/windows/syswow64/d3d9.dll"),
            File(winePrefix, "drive_c/windows/syswow64/ddraw.dll"),
            File(winePrefix, "drive_c/windows/system32/locale.nls"),
            File(winePrefix, ".update-timestamp"),
            File(winePrefix, ".shiori_dll_links"),
            File(winePrefix, "system.reg"),
            File(winePrefix, "user.reg"),
        ).forEach { f ->
            val sym = runCatching {
                if (Files.isSymbolicLink(f.toPath())) " -> ${Files.readSymbolicLink(f.toPath())}" else ""
            }.getOrDefault("")
            val mtime = if (f.name.endsWith(".reg")) " mtime=${f.lastModified()}" else ""
            appendLine("  ${f.relativeTo(winePrefix).path}: exists=${f.exists()} len=${f.length()}$mtime$sym")
        }

        appendLine("\n=== User DirectX 9.0c Native DLLs ===")
        val userDx9Files = runCatching { runtimeManager.listUserDirectX9InstalledFiles() }
            .getOrDefault(emptyList())
        if (userDx9Files.isEmpty()) {
            appendLine("  (none)")
        } else {
            userDx9Files.forEach { rel ->
                appendLine("  $rel")
            }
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

        appendLine("=== user.reg [Software\\\\Wine\\\\Explorer|Drivers|X11 Driver|Fonts|DllOverrides] ===")
        val userReg = File(winePrefix, "user.reg")
        if (userReg.isFile) {
            runCatching {
                var capture = false
                userReg.useLines { seq ->
                    for (line in seq) {
                        if (line.startsWith("[")) {
                            capture = line.contains("Software\\\\Wine\\\\Explorer", ignoreCase = true) ||
                                line.contains("Software\\\\Wine\\\\Drivers", ignoreCase = true) ||
                                line.contains("Software\\\\Wine\\\\X11 Driver]", ignoreCase = true) ||
                                line.contains("Software\\\\Wine\\\\Fonts]", ignoreCase = true) ||
                                line.contains("Software\\\\Wine\\\\DllOverrides]", ignoreCase = true)
                        }
                        if (capture) appendLine("  $line")
                    }
                }
            }
        }

        appendLine("=== system.reg [Software\\\\Wine\\\\Drives & Wow64] ===")
        val systemReg = File(winePrefix, "system.reg")
        if (systemReg.isFile) {
            runCatching {
                var capture = false
                systemReg.useLines { seq ->
                    for (line in seq) {
                        if (line.startsWith("[")) {
                            capture = line.contains("Software\\\\Wine\\\\Drives]", ignoreCase = true) ||
                                line.contains("Software\\\\Microsoft\\\\Wow64\\\\amd64]", ignoreCase = true) ||
                                line.contains("Software\\\\Microsoft\\\\Wow64\\\\x86]", ignoreCase = true)
                        }
                        if (capture) appendLine("  $line")
                    }
                }
            }
        }

        appendLine("=== user.reg [Third-Party Software Sections (names only)] ===")
        val userThirdPartySections = extractThirdPartySoftwareSections(userReg)
        if (userThirdPartySections.isEmpty()) {
            appendLine("  (none)")
        } else {
            for (sec in userThirdPartySections) {
                appendLine("  $sec")
            }
        }

        appendLine("=== system.reg [Third-Party Software Sections (names only)] ===")
        val systemThirdPartySections = extractThirdPartySoftwareSections(systemReg)
        if (systemThirdPartySections.isEmpty()) {
            appendLine("  (none)")
        } else {
            for (sec in systemThirdPartySections) {
                appendLine("  $sec")
            }
        }
    }

    private fun collectLatestUnityPlayerLog(): Pair<String, String>? = runCatching {
        val usersDir = File(runtimeManager.getPrefixDir(), ".wine/drive_c/users")
        if (!usersDir.isDirectory) return@runCatching null
        val candidates = mutableListOf<File>()
        usersDir.listFiles()?.forEach { userDir ->
            val localLow = File(userDir, "AppData/LocalLow")
            if (!localLow.isDirectory) return@forEach
            localLow.listFiles()?.forEach { vendorDir ->
                if (!vendorDir.isDirectory) return@forEach
                vendorDir.listFiles()?.forEach { productDir ->
                    if (!productDir.isDirectory) return@forEach
                    val playerLog = File(productDir, "Player.log")
                    if (Files.isRegularFile(playerLog.toPath(), LinkOption.NOFOLLOW_LINKS) && playerLog.length() > 0L) {
                        candidates.add(playerLog)
                    }
                }
            }
        }
        val latest = candidates.maxByOrNull { it.lastModified() } ?: return@runCatching null
        val maxBytes = 256 * 1024
        val content = java.io.RandomAccessFile(latest, "r").use { raf ->
            val len = raf.length()
            val toRead = minOf(len, maxBytes.toLong()).toInt()
            if (len > toRead) raf.seek(len - toRead)
            val buf = ByteArray(toRead)
            raf.readFully(buf)
            val prefix = "# Unity Player.log: ${latest.parentFile?.parentFile?.name}/${latest.parentFile?.name}/Player.log (${len}B)\n"
            prefix + buf.toString(Charsets.UTF_8)
        }
        "unity_player.log" to content
    }.getOrNull()

    companion object {
        private const val PREFS_LEGACY_MIGRATIONS = "shioribox_legacy_migrations"
        private const val KEY_UNITY_VD_BACKFILLED_IDS = "unity_vd_backfilled_ids"
        private const val KEY_D3D9_DXVK_BACKFILLED_IDS = "d3d9_dxvk_backfilled_ids"
        private const val KEY_SYSTEMNNN_CNC_BACKFILLED_IDS = "systemnnn_cnc_backfilled_ids"
        private const val KEY_D3D9_SAREK_BACKFILLED_IDS = "d3d9_sarek_backfilled_ids"
        private const val KEY_CROSS_PROC_LAUNCHER_ARM64EC_BACKFILLED_IDS = "cross_proc_launcher_arm64ec_backfilled_ids"
        private val ALL_RENDERER_MIGRATION_KEYS = listOf(
            KEY_D3D9_DXVK_BACKFILLED_IDS,
            KEY_SYSTEMNNN_CNC_BACKFILLED_IDS,
            KEY_D3D9_SAREK_BACKFILLED_IDS,
        )

        internal fun formatHotfixRulesStatusLine(
            activeVersion: Long?,
            builtinBaseline: Long = HotfixRulesConstants.BUILTIN_RULES_VERSION,
            quarantinedVersion: Long? = null,
        ): String =
            "hotfixRulesVersion=${activeVersion ?: "builtin"} " +
                "builtinBaseline=$builtinBaseline " +
                "quarantinedVersion=${quarantinedVersion ?: "none"}"

        internal fun shouldBackfillUnityVirtualDesktop(
            engineId: String,
            currentVirtualDesktop: Boolean,
            alreadyMigratedIds: Set<String>,
            entryId: String,
        ): Boolean = engineId.equals("unity", ignoreCase = true) &&
            !currentVirtualDesktop &&
            entryId !in alreadyMigratedIds

        internal fun resolveCrossProcessLauncherArm64EcBackfillTarget(
            currentWineRuntime: String,
            isCrossProcessLauncher: Boolean,
            isRegistryHelper: Boolean,
            arm64EcReady: Boolean,
            alreadyMigratedIds: Set<String>,
            entryId: String,
        ): WineRuntimeMode? {
            if (!arm64EcReady || isRegistryHelper || !isCrossProcessLauncher) return null
            if (!currentWineRuntime.equals(WineRuntimeMode.WOW64_BOX64.name, ignoreCase = true)) return null
            if (entryId in alreadyMigratedIds) return null
            return WineRuntimeMode.ARM64EC_FEX
        }

        internal fun resolveD3d9DxvkBackfillTarget(
            engineId: String,
            currentRenderer: String,
            pe: PeInspectionResult,
            isRegistryHelper: Boolean,
            isChromium: Boolean = false,
            gpuRenderer: String?,
            alreadyMigratedIds: Set<String>,
            entryId: String,
        ): RendererBackend? {
            if (isRegistryHelper || isChromium) return null
            if (!currentRenderer.equals(RendererBackend.WINED3D.name, ignoreCase = true)) return null
            if (entryId in alreadyMigratedIds) return null
            // 64-bit Unity/Unreal already defaulted to DXVK prior to v0.2.13, so a WINED3D
            // value here reflects an explicit pre-upgrade user choice that must never be overwritten.
            val wasLegacyModern64 = pe.architecture in setOf(PeArchitecture.X86_64, PeArchitecture.ARM64) &&
                engineId.lowercase(Locale.ROOT) in setOf("unity", "unreal")
            if (wasLegacyModern64) return null
            val recommended = AdrenoPresetRouter.recommendPreset(
                engine = EngineMatch(engineId = engineId, displayName = engineId, confidence = 100, matchedSignals = emptyList()),
                pe = pe,
                gpuRenderer = gpuRenderer,
            ).renderer
            return recommended.takeIf {
                it == RendererBackend.DXVK_MODERN || it == RendererBackend.DXVK_SAREK
            }
        }

        internal fun resolveSystemNnnCncBackfillTarget(
            engineId: String,
            currentRenderer: String,
            pe: PeInspectionResult,
            isRegistryHelper: Boolean,
            isChromium: Boolean = false,
            alreadyMigratedIds: Set<String>,
            priorManualOrBackfilledIds: Set<String> = emptySet(),
            entryId: String,
        ): RendererBackend? {
            if (isRegistryHelper || isChromium) return null
            if (!engineId.equals("systemnnn", ignoreCase = true)) return null
            if (!currentRenderer.equals(RendererBackend.WINED3D.name, ignoreCase = true)) return null
            if (entryId in alreadyMigratedIds || entryId in priorManualOrBackfilledIds) return null
            if (pe.usesDirect3d9 || pe.usesDirect3d11 || pe.requiresD3dx9) return null
            return RendererBackend.CNC_DDRAW
        }

        internal fun resolveD3d9SarekBackfillTarget(
            engineId: String,
            currentRenderer: String,
            pe: PeInspectionResult,
            isRegistryHelper: Boolean,
            isChromium: Boolean = false,
            gpuRenderer: String?,
            alreadyMigratedIds: Set<String>,
            priorManualOrBackfilledIds: Set<String> = emptySet(),
            entryId: String,
        ): RendererBackend? {
            if (isRegistryHelper || isChromium) return null
            if (!currentRenderer.equals(RendererBackend.DXVK_MODERN.name, ignoreCase = true)) return null
            if (entryId in alreadyMigratedIds || entryId in priorManualOrBackfilledIds) return null
            if (pe.architecture != PeArchitecture.X86_32 || pe.usesDirect3d11) return null
            val recommended = AdrenoPresetRouter.recommendPreset(
                engine = EngineMatch(engineId = engineId, displayName = engineId, confidence = 100, matchedSignals = emptyList()),
                pe = pe,
                gpuRenderer = gpuRenderer,
            ).renderer
            return recommended.takeIf { it == RendererBackend.DXVK_SAREK }
        }

        private val BUILTIN_SOFTWARE_ROOTS = setOf(
            "microsoft",
            "wine",
            "classes",
            "policies",
            "clients",
            "registeredapplications",
            "odbc",
            "khronos",
            "vulkan",
        )

        internal fun extractThirdPartySoftwareSections(
            regFile: File,
            maxSections: Int = 80,
        ): List<String> {
            if (maxSections <= 0) return emptyList()
            val path = regFile.toPath()
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) return emptyList()

            val discovered = linkedSetOf<String>()
            runCatching {
                regFile.bufferedReader(Charsets.UTF_8).use { reader ->
                    while (true) {
                        val rawLine = reader.readLine() ?: break
                        val trimmed = rawLine.trim()
                        if (!trimmed.startsWith("[")) continue
                        val closeIdx = findClosingBracket(trimmed)
                        if (closeIdx <= 1) continue
                        val rawHeader = trimmed.substring(1, closeIdx)
                        val normalizedPath = when {
                            rawHeader.startsWith("Software\\\\", ignoreCase = true) -> unescapeWineRegSection(rawHeader)
                            rawHeader.startsWith("Software\\", ignoreCase = true) -> rawHeader
                            else -> continue
                        }
                        val allSegments = normalizedPath.split('\\')
                            .map { it.trim() }
                            .filter { it.isNotEmpty() }
                        if (allSegments.size < 2 || !allSegments[0].equals("Software", ignoreCase = true)) continue
                        val underSoftware = allSegments.subList(1, allSegments.size)
                        val isWow64 = underSoftware[0].equals("Wow6432Node", ignoreCase = true)
                        val effectiveSegments = if (isWow64) {
                            if (underSoftware.size < 2) continue
                            underSoftware.subList(1, underSoftware.size)
                        } else {
                            underSoftware
                        }
                        val root = effectiveSegments[0].lowercase(Locale.ROOT)
                        if (root in BUILTIN_SOFTWARE_ROOTS) continue

                        val kept = effectiveSegments.take(2)
                        val candidate = if (isWow64) {
                            "Wow6432Node\\${kept.joinToString("\\")}"
                        } else {
                            kept.joinToString("\\")
                        }
                        val sanitized = sanitizeSectionName(candidate)
                        if (sanitized.isNotEmpty()) {
                            discovered.add(sanitized)
                        }
                    }
                }
            }
            return discovered
                .sorted()
                .distinctBy { it.lowercase(Locale.ROOT) }
                .take(maxSections)
        }

        internal fun readBoundedTail(
            reader: BufferedReader,
            maxLines: Int = 1500,
            maxBytes: Int = 256 * 1024,
        ): String {
            if (maxLines <= 0 || maxBytes <= 0) return ""
            val lines = ArrayDeque<String>(minOf(maxLines, 256))
            val lineByteSizes = ArrayDeque<Int>(minOf(maxLines, 256))
            var totalBytes = 0

            fun pushLine(line: String, lineBytes: Int) {
                if (lines.isNotEmpty()) totalBytes += 1
                lines.addLast(line)
                lineByteSizes.addLast(lineBytes)
                totalBytes += lineBytes
                while (lines.size > maxLines || (totalBytes > maxBytes && lines.size > 1)) {
                    lines.removeFirst()
                    val removedBytes = lineByteSizes.removeFirst()
                    totalBytes -= removedBytes
                    if (lines.isNotEmpty()) totalBytes -= 1
                }
            }

            val lineBuf = StringBuilder(256)
            var lineBytes = 0
            var lineClipped = false
            var pendingHighSurrogate = '\u0000'
            var hasPendingHigh = false
            var skipNextLf = false
            var sawAnyCharInLine = false

            fun flushPendingHighSurrogate() {
                if (!hasPendingHigh) return
                hasPendingHigh = false
                if (!lineClipped) {
                    if (lineBytes + 3 <= maxBytes) {
                        lineBuf.append(pendingHighSurrogate)
                        lineBytes += 3
                    } else {
                        lineClipped = true
                    }
                }
            }

            fun finishLine() {
                flushPendingHighSurrogate()
                pushLine(lineBuf.toString(), lineBytes)
                lineBuf.setLength(0)
                lineBytes = 0
                lineClipped = false
                sawAnyCharInLine = false
            }

            val charBuf = CharArray(4096)
            while (true) {
                val read = reader.read(charBuf)
                if (read == -1) break
                for (idx in 0 until read) {
                    val ch = charBuf[idx]
                    if (skipNextLf) {
                        skipNextLf = false
                        if (ch == '\n') continue
                    }
                    if (ch == '\r') {
                        finishLine()
                        skipNextLf = true
                        continue
                    }
                    if (ch == '\n') {
                        finishLine()
                        continue
                    }
                    sawAnyCharInLine = true
                    if (lineClipped) continue
                    if (hasPendingHigh) {
                        if (Character.isLowSurrogate(ch)) {
                            hasPendingHigh = false
                            if (lineBytes + 4 <= maxBytes) {
                                lineBuf.append(pendingHighSurrogate).append(ch)
                                lineBytes += 4
                            } else {
                                lineClipped = true
                            }
                            continue
                        } else {
                            flushPendingHighSurrogate()
                            if (lineClipped) continue
                        }
                    }
                    if (Character.isHighSurrogate(ch)) {
                        pendingHighSurrogate = ch
                        hasPendingHigh = true
                    } else {
                        val charBytes = when {
                            ch.code <= 0x7F -> 1
                            ch.code <= 0x7FF -> 2
                            else -> 3
                        }
                        if (lineBytes + charBytes <= maxBytes) {
                            lineBuf.append(ch)
                            lineBytes += charBytes
                        } else {
                            lineClipped = true
                        }
                    }
                }
            }
            if (sawAnyCharInLine || hasPendingHigh) {
                finishLine()
            }
            return lines.joinToString("\n")
        }

        private fun findClosingBracket(line: String): Int {
            val isWineEscaped = line.regionMatches(1, "Software\\\\", 0, 10, ignoreCase = true)
            if (!isWineEscaped) {
                return line.indexOf(']', startIndex = 1)
            }
            var i = 1
            while (i < line.length) {
                val ch = line[i]
                if (ch == '\\' && i + 1 < line.length) {
                    i += 2
                    continue
                }
                if (ch == ']') return i
                i += 1
            }
            return -1
        }

        private fun unescapeWineRegSection(raw: String): String {
            val out = StringBuilder(raw.length)
            var i = 0
            val len = raw.length
            while (i < len) {
                val ch = raw[i++]
                if (ch != '\\' || i >= len) {
                    out.append(ch)
                    continue
                }
                val next = raw[i++]
                when (next) {
                    '\\' -> out.append('\\')
                    '[' -> out.append('[')
                    ']' -> out.append(']')
                    'x' -> {
                        val start = i
                        while (i < len && i - start < 4 && isHexDigit(raw[i])) i++
                        if (i == start) {
                            out.append('x')
                        } else {
                            out.append(raw.substring(start, i).toInt(16).toChar())
                        }
                    }
                    in '0'..'7' -> {
                        val start = i - 1
                        while (i < len && i - start < 3 && raw[i] in '0'..'7') i++
                        out.append(raw.substring(start, i).toInt(8).toChar())
                    }
                    'a' -> out.append('\u0007')
                    'b' -> out.append('\b')
                    'e' -> out.append('\u001b')
                    'f' -> out.append('\u000c')
                    'n' -> out.append('\n')
                    'r' -> out.append('\r')
                    't' -> out.append('\t')
                    'v' -> out.append('\u000b')
                    else -> out.append(next)
                }
            }
            return out.toString()
        }

        private fun isHexDigit(ch: Char): Boolean =
            ch in '0'..'9' || ch in 'a'..'f' || ch in 'A'..'F'

        private fun stripControlChars(text: String): String = buildString(text.length) {
            for (ch in text) {
                if (ch >= ' ' && ch != '\u007F') {
                    append(ch)
                }
            }
        }

        private fun sanitizeSectionName(raw: String): String {
            val noControls = stripControlChars(raw)
            val scrubbed = CrashDoctorEngine.scrubSensitivePaths(noControls)
            return stripControlChars(scrubbed).trim().take(120).trimEnd()
        }

        internal fun formatLogcatCapture(
            pid: String,
            main: LogcatCaptureResult,
            fallbackCrash: () -> LogcatCaptureResult,
        ): String {
            if (main.exitCode == 0 && !main.timedOut && main.output.isNotBlank()) {
                return main.output
            }
            val crash = fallbackCrash()
            val statusSuffix = "exit=${main.exitCode}${if (main.timedOut) ", timedOut=true" else ""}"
            val mainHeader = if (main.output.isBlank()) {
                "(logcat empty for pid=$pid, $statusSuffix)"
            } else {
                "(logcat error/incomplete for pid=$pid, $statusSuffix)\n${main.output}"
            }
            val crashSection = if (crash.output.isNotBlank()) {
                "\n--- crash buffer (tail 80) ---\n${crash.output}"
            } else {
                "\n(crash buffer empty, exit=${crash.exitCode}${if (crash.timedOut) ", timedOut=true" else ""})"
            }
            return mainHeader + crashSection
        }
    }
}
