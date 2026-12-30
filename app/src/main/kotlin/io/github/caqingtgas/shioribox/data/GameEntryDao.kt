package io.github.caqingtgas.shioribox.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Transaction
import io.github.caqingtgas.shioribox.core.engine.GameDirectoryScanner
import io.github.caqingtgas.shioribox.core.model.ConfigValueSource
import io.github.caqingtgas.shioribox.core.model.WineRuntimeMode
import kotlinx.coroutines.flow.Flow
import java.io.File

@Dao
interface GameEntryDao {
    @Query("SELECT * FROM games ORDER BY lastPlayedEpochMs DESC, addedAtEpochMs DESC")
    fun observeAll(): Flow<List<GameEntryEntity>>

    @Query("SELECT * FROM games ORDER BY lastPlayedEpochMs DESC, addedAtEpochMs DESC")
    suspend fun listAll(): List<GameEntryEntity>

    @Query("SELECT * FROM games WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): GameEntryEntity?

    @Query("SELECT * FROM games WHERE gameDirPath = :gameDirPath ORDER BY isPrimaryLaunch DESC, lastPlayedEpochMs DESC, executableName ASC")
    suspend fun findByDirPath(gameDirPath: String): List<GameEntryEntity>

    @Query("SELECT * FROM games WHERE gameDirPath = :gameDirPath AND executableName = :executableName LIMIT 1")
    suspend fun findByPath(gameDirPath: String, executableName: String): GameEntryEntity?

    @Insert
    suspend fun insert(entry: GameEntryEntity)

    @Query("UPDATE games SET selectedLocale = :locale WHERE id = :id")
    suspend fun updateLocale(id: String, locale: String)

    @Query("UPDATE games SET videoSafeMode = :enabled WHERE id = :id")
    suspend fun updateVideoSafeMode(id: String, enabled: Boolean)

    @Query("UPDATE games SET disabledHookDllsJson = :disabledJson WHERE id = :id")
    suspend fun updateDisabledHookDlls(id: String, disabledJson: String)

    @Query("UPDATE games SET rendererBackend = :renderer, rendererSource = 'MANUAL' WHERE id = :id")
    suspend fun updateRenderer(id: String, renderer: String)

    @Query(
        "UPDATE games SET rendererBackend = :renderer WHERE id = :id AND rendererSource = 'AUTO'"
    )
    suspend fun updateRendererIfAuto(id: String, renderer: String)

    @Query("UPDATE games SET vulkanDriverMode = :driver WHERE id = :id")
    suspend fun updateVulkanDriver(id: String, driver: String)

    @Query("UPDATE games SET wineRuntimeMode = :runtime, wineRuntimeSource = 'MANUAL' WHERE id = :id")
    suspend fun updateWineRuntime(id: String, runtime: String)

    @Query(
        "UPDATE games SET wineRuntimeMode = :runtime WHERE id = :id AND wineRuntimeSource = 'AUTO'"
    )
    suspend fun updateWineRuntimeIfAuto(id: String, runtime: String)

    @Transaction
    suspend fun updateWineRuntimeWithTools(id: String, runtime: String) {
        val entry = getById(id) ?: return
        updateWineRuntime(id, runtime)
        if (entry.isWindowsProgram()) alignAuxiliaryRuntimes(entry.gameDirPath, runtime)
    }

    @Query("UPDATE games SET translatorPreset = :preset WHERE id = :id")
    suspend fun updateTranslatorPreset(id: String, preset: String)

    @Query("UPDATE games SET resolution = :resolution WHERE id = :id")
    suspend fun updateResolution(id: String, resolution: String)

    @Query("UPDATE games SET virtualDesktop = :virtualDesktop, virtualDesktopSource = 'MANUAL' WHERE id = :id")
    suspend fun updateVirtualDesktop(id: String, virtualDesktop: Boolean)

    @Query(
        "UPDATE games SET virtualDesktop = :virtualDesktop WHERE id = :id AND virtualDesktopSource = 'AUTO'"
    )
    suspend fun updateVirtualDesktopIfAuto(id: String, virtualDesktop: Boolean)

    @Query("UPDATE games SET launchTrack = :track, launchTrackSource = 'MANUAL' WHERE id = :id")
    suspend fun updateLaunchTrack(id: String, track: String)

    @Query(
        "UPDATE games SET launchTrack = :track WHERE id = :id AND launchTrackSource = 'AUTO'"
    )
    suspend fun updateLaunchTrackIfAuto(id: String, track: String)

    @Query("UPDATE games SET launchTrack = :track, launchTrackSource = 'AUTO' WHERE id = :id")
    suspend fun resetLaunchTrack(id: String, track: String)

    @Query("UPDATE games SET customCoverPath = :path WHERE id = :id")
    suspend fun updateCustomCoverPath(id: String, path: String?)

    @Query("UPDATE games SET customCoverPath = :path WHERE gameDirPath = :gameDirPath")
    suspend fun updateCustomCoverPathByDir(gameDirPath: String, path: String?)

    @Query("UPDATE games SET autoFitWindow = :autoFitWindow WHERE id = :id")
    suspend fun updateAutoFitWindow(id: String, autoFitWindow: Boolean)

    @Query("UPDATE games SET fastForwardMode = :mode WHERE gameDirPath = :gameDirPath")
    suspend fun updateFastForwardModeByDir(gameDirPath: String, mode: String)

    @Query("UPDATE games SET fastForwardMode = :mode WHERE id = :id")
    suspend fun updateFastForwardMode(id: String, mode: String)

    @Query("UPDATE games SET mountVirtualCdRom = :enabled WHERE id = :id")
    suspend fun updateMountVirtualCdRom(id: String, enabled: Boolean)

    @Query("UPDATE games SET isPrimaryLaunch = 0 WHERE gameDirPath = :gameDirPath")
    suspend fun clearPrimaryInDir(gameDirPath: String)

    @Query("UPDATE games SET isPrimaryLaunch = 1 WHERE id = :id")
    suspend fun markPrimary(id: String)

    @Transaction
    suspend fun setPrimaryVariant(gameDirPath: String, entryId: String) {
        val entry = getById(entryId)?.takeIf { it.gameDirPath == gameDirPath } ?: return
        selectPrimary(gameDirPath, entryId)
        if (entry.isWindowsProgram()) alignAuxiliaryRuntimes(gameDirPath, entry.wineRuntimeMode)
    }

    /** Look up the current row inside the transaction, after the potentially slow file scan. */
    @Transaction
    suspend fun importScans(
        scans: List<GameEntryEntity>,
        makePrimary: Boolean,
        hasWow64Prefix: Boolean = false,
        hasArm64EcPrefix: Boolean = false,
    ): List<GameEntryEntity> {
        val dir = scans.first().gameDirPath
        val siblings = findByDirPath(dir)
        val customCover = siblings.firstNotNullOfOrNull { it.customCoverPath }
        val ids = scans.map { scan ->
            require(scan.gameDirPath == dir)
            val current = findByPath(dir, scan.executableName)
            if (current == null) {
                val primary = siblings.firstOrNull()
                insert(
                    scan.copy(
                        title = primary?.title ?: scan.title,
                        customCoverPath = customCover,
                        fastForwardMode = primary?.fastForwardMode ?: scan.fastForwardMode,
                    ),
                )
                scan.id
            } else {
                mergeScan(current, scan, hasWow64Prefix, hasArm64EcPrefix)
                current.id
            }
        }
        if (makePrimary || siblings.none { it.isPrimaryLaunch }) selectPrimary(dir, ids.first())
        // Resolve after the whole batch, including any manual choices kept by mergeScan.
        alignAuxiliaryRuntimes(dir)
        return ids.map { checkNotNull(getById(it)) }
    }

    @Transaction
    suspend fun refreshScan(
        scan: GameEntryEntity,
        hasWow64Prefix: Boolean = false,
        hasArm64EcPrefix: Boolean = false,
    ): GameEntryEntity? {
        val current = getById(scan.id) ?: return null
        mergeScan(current, scan, hasWow64Prefix, hasArm64EcPrefix)
        alignAuxiliaryRuntimes(current.gameDirPath)
        return getById(scan.id)
    }

    @Transaction
    suspend fun deleteAndPromotePrimary(id: String) {
        val target = getById(id) ?: return
        deleteById(id)
        if (target.isPrimaryLaunch) {
            findByDirPath(target.gameDirPath).firstOrNull()?.let { next ->
                markPrimary(next.id)
            }
        }
    }

    @Query(
        "UPDATE games SET title = CASE WHEN title = :expectedTitle THEN :title ELSE title END, " +
            "engineId = :engineId, engineDisplayName = :engineDisplayName, " +
            "peArchitecture = :peArchitecture, requiresVcRedist = :requiresVcRedist, " +
            "recommendedLocale = :recommendedLocale, detectedHookDllsJson = :detectedHookDllsJson, " +
            "coverRelativePath = COALESCE(:coverRelativePath, coverRelativePath), " +
            "extractedIconPath = COALESCE(:extractedIconPath, extractedIconPath), " +
            "variantLabel = CASE WHEN :variantLabel != '' THEN :variantLabel ELSE variantLabel END " +
            "WHERE id = :id"
    )
    suspend fun updateScanMetadata(
        id: String,
        engineId: String,
        engineDisplayName: String,
        peArchitecture: String,
        requiresVcRedist: Boolean,
        recommendedLocale: String,
        detectedHookDllsJson: String,
        coverRelativePath: String?,
        extractedIconPath: String?,
        variantLabel: String,
        title: String,
        expectedTitle: String,
    )

    @Query("DELETE FROM games WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("DELETE FROM games WHERE gameDirPath = :gameDirPath")
    suspend fun deleteByDirPath(gameDirPath: String)

    @Query(
        "UPDATE games SET playTimeSeconds = playTimeSeconds + :deltaSeconds, " +
            "lastPlayedEpochMs = CASE WHEN :playedAtMs >= lastPlayedEpochMs THEN :playedAtMs ELSE lastPlayedEpochMs END, " +
            "lastExitCode = CASE WHEN :playedAtMs >= lastPlayedEpochMs THEN :exitCode ELSE lastExitCode END, " +
            "lastDiagnosisTitle = CASE WHEN :playedAtMs >= lastPlayedEpochMs THEN :diagnosisTitle ELSE lastDiagnosisTitle END " +
            "WHERE id = :id"
    )
    suspend fun recordSessionResult(
        id: String,
        deltaSeconds: Long,
        playedAtMs: Long,
        exitCode: Int,
        diagnosisTitle: String?,
    )
}

internal fun GameEntryEntity.isAuxiliaryTool() = GameDirectoryScanner.isAuxiliaryTool(File(executableName))

internal fun GameEntryEntity.isAutoAuxiliary() = wineRuntimeSource == ConfigValueSource.AUTO.name && isAuxiliaryTool()

private fun GameEntryEntity.isWindowsProgram() =
    executableName.endsWith(".exe", ignoreCase = true) && !isWebEntry() && !isAuxiliaryTool()

internal fun findReferencePrimaryWindowsEntry(siblings: List<GameEntryEntity>): GameEntryEntity? =
    siblings.asSequence().filter { it.isWindowsProgram() }.minWithOrNull(
        compareByDescending<GameEntryEntity> { it.isPrimaryLaunch }
            .thenByDescending { it.lastPlayedEpochMs }
            .thenBy { it.executableName },
    )

private suspend fun GameEntryDao.selectPrimary(dir: String, id: String) {
    clearPrimaryInDir(dir)
    markPrimary(id)
}

private suspend fun GameEntryDao.alignAuxiliaryRuntimes(dir: String, runtime: String? = null) {
    val siblings = findByDirPath(dir)
    val mode = runtime ?: findReferencePrimaryWindowsEntry(siblings)?.wineRuntimeMode ?: return
    for (entry in siblings) {
        if (entry.isAutoAuxiliary() && entry.wineRuntimeMode != mode) updateWineRuntimeIfAuto(entry.id, mode)
    }
}

/** Never write a scanned entity back wholesale. v3 had no provenance for these three fields.
 * Matching a recommendation does not prove a legacy value was automatic. */
internal suspend fun GameEntryDao.mergeScan(
    current: GameEntryEntity,
    scan: GameEntryEntity,
    hasWow64Prefix: Boolean = false,
    hasArm64EcPrefix: Boolean = false,
) {
    val id = current.id
    val dirName = File(current.gameDirPath).name
    if ((current.title == dirName && scan.title != current.title) ||
        scan.engineId != current.engineId || scan.engineDisplayName != current.engineDisplayName ||
        scan.peArchitecture != current.peArchitecture || scan.requiresVcRedist != current.requiresVcRedist ||
        scan.recommendedLocale != current.recommendedLocale || scan.detectedHookDllsJson != current.detectedHookDllsJson ||
        (scan.coverRelativePath != null && scan.coverRelativePath != current.coverRelativePath) ||
        (scan.extractedIconPath != null && scan.extractedIconPath != current.extractedIconPath) ||
        (scan.variantLabel.isNotEmpty() && scan.variantLabel != current.variantLabel)
    ) {
        updateScanMetadata(
            id, scan.engineId, scan.engineDisplayName, scan.peArchitecture, scan.requiresVcRedist,
            scan.recommendedLocale, scan.detectedHookDllsJson, scan.coverRelativePath, scan.extractedIconPath,
            scan.variantLabel, scan.title, dirName,
        )
    }
    if (current.rendererSource == null && current.rendererBackend != scan.rendererBackend) {
        updateRenderer(id, current.rendererBackend)
    } else if (current.parsedRendererSource() == ConfigValueSource.AUTO &&
        current.rendererBackend != scan.rendererBackend
    ) {
        updateRendererIfAuto(id, scan.rendererBackend)
    }
    // Preserve the program's existing prefix in either direction. Tools follow it after merging.
    val keepWow64 = hasWow64Prefix && current.wineRuntimeMode == WineRuntimeMode.WOW64_BOX64.name &&
        scan.wineRuntimeMode == WineRuntimeMode.ARM64EC_FEX.name
    val keepArm64Ec = hasArm64EcPrefix && current.wineRuntimeMode == WineRuntimeMode.ARM64EC_FEX.name &&
        scan.wineRuntimeMode == WineRuntimeMode.WOW64_BOX64.name
    if (current.wineRuntimeSource == null && current.wineRuntimeMode != scan.wineRuntimeMode) {
        updateWineRuntime(id, current.wineRuntimeMode)
    } else if (current.parsedWineRuntimeSource() == ConfigValueSource.AUTO && !current.isAuxiliaryTool() &&
        !keepWow64 && !keepArm64Ec && current.wineRuntimeMode != scan.wineRuntimeMode
    ) {
        updateWineRuntimeIfAuto(id, scan.wineRuntimeMode)
    }
    if (current.virtualDesktopSource == null && current.virtualDesktop != scan.virtualDesktop) {
        updateVirtualDesktop(id, current.virtualDesktop)
    } else if (current.parsedVirtualDesktopSource() == ConfigValueSource.AUTO &&
        current.virtualDesktop != scan.virtualDesktop
    ) {
        updateVirtualDesktopIfAuto(id, scan.virtualDesktop)
    }
    if (current.parsedLaunchTrackSource() == ConfigValueSource.AUTO && current.launchTrack != scan.launchTrack) {
        updateLaunchTrackIfAuto(id, scan.launchTrack)
    }
}
