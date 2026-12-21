package io.github.caqingtgas.shioribox.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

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

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entry: GameEntryEntity)

    @Update
    suspend fun update(entry: GameEntryEntity)

    @Query("UPDATE games SET selectedLocale = :locale WHERE id = :id")
    suspend fun updateLocale(id: String, locale: String)

    @Query("UPDATE games SET videoSafeMode = :enabled WHERE id = :id")
    suspend fun updateVideoSafeMode(id: String, enabled: Boolean)

    @Query("UPDATE games SET disabledHookDllsJson = :disabledJson WHERE id = :id")
    suspend fun updateDisabledHookDlls(id: String, disabledJson: String)

    @Query("UPDATE games SET rendererBackend = :renderer WHERE id = :id")
    suspend fun updateRenderer(id: String, renderer: String)

    @Query("UPDATE games SET vulkanDriverMode = :driver WHERE id = :id")
    suspend fun updateVulkanDriver(id: String, driver: String)

    @Query("UPDATE games SET wineRuntimeMode = :runtime WHERE id = :id")
    suspend fun updateWineRuntime(id: String, runtime: String)

    @Query("UPDATE games SET translatorPreset = :preset WHERE id = :id")
    suspend fun updateTranslatorPreset(id: String, preset: String)

    @Query("UPDATE games SET resolution = :resolution WHERE id = :id")
    suspend fun updateResolution(id: String, resolution: String)

    @Query("UPDATE games SET virtualDesktop = :virtualDesktop WHERE id = :id")
    suspend fun updateVirtualDesktop(id: String, virtualDesktop: Boolean)

    @Query("UPDATE games SET autoFitWindow = :autoFitWindow WHERE id = :id")
    suspend fun updateAutoFitWindow(id: String, autoFitWindow: Boolean)

    @Query("UPDATE games SET mountVirtualCdRom = :enabled WHERE id = :id")
    suspend fun updateMountVirtualCdRom(id: String, enabled: Boolean)

    @Query("UPDATE games SET isPrimaryLaunch = 0 WHERE gameDirPath = :gameDirPath")
    suspend fun clearPrimaryInDir(gameDirPath: String)

    @Query("UPDATE games SET isPrimaryLaunch = 1 WHERE id = :id")
    suspend fun markPrimary(id: String)

    @Transaction
    suspend fun setPrimaryVariant(gameDirPath: String, entryId: String) {
        clearPrimaryInDir(gameDirPath)
        markPrimary(entryId)
    }

    @Transaction
    suspend fun upsertBatch(
        gameDirPath: String,
        entries: List<GameEntryEntity>,
        replacePrimaryId: String?,
    ) {
        if (replacePrimaryId != null) {
            clearPrimaryInDir(gameDirPath)
        }
        for (entry in entries) {
            upsert(entry)
        }
        if (replacePrimaryId != null) {
            markPrimary(replacePrimaryId)
        }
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
        "UPDATE games SET engineId = :engineId, engineDisplayName = :engineDisplayName, " +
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
    )

    @Query(
        "UPDATE games SET title = CASE WHEN title = :expectedTitle THEN :title ELSE title END, " +
            "engineId = :engineId, engineDisplayName = :engineDisplayName, " +
            "peArchitecture = :peArchitecture, " +
            "extractedIconPath = COALESCE(:extractedIconPath, extractedIconPath), " +
            "recommendedLocale = :recommendedLocale, " +
            "variantLabel = CASE WHEN :variantLabel != '' THEN :variantLabel ELSE variantLabel END " +
            "WHERE id = :id"
    )
    suspend fun updateEnrichedMetadata(
        id: String,
        expectedTitle: String,
        title: String,
        engineId: String,
        engineDisplayName: String,
        peArchitecture: String,
        extractedIconPath: String?,
        recommendedLocale: String,
        variantLabel: String,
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
