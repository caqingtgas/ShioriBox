package io.github.caqingtgas.shioribox.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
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

    @Query(
        "UPDATE games SET engineId = :engineId, engineDisplayName = :engineDisplayName, " +
            "peArchitecture = :peArchitecture, requiresVcRedist = :requiresVcRedist, " +
            "recommendedLocale = :recommendedLocale, detectedHookDllsJson = :detectedHookDllsJson, " +
            "coverRelativePath = COALESCE(:coverRelativePath, coverRelativePath) WHERE id = :id"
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
    )

    @Query("DELETE FROM games WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query(
        "UPDATE games SET playTimeSeconds = playTimeSeconds + :deltaSeconds, " +
            "lastPlayedEpochMs = :playedAtMs, lastExitCode = :exitCode, " +
            "lastDiagnosisTitle = :diagnosisTitle WHERE id = :id"
    )
    suspend fun recordSessionResult(
        id: String,
        deltaSeconds: Long,
        playedAtMs: Long,
        exitCode: Int,
        diagnosisTitle: String?,
    )
}
