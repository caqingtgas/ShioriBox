package io.github.caqingtgas.shioribox.core.saves

import kotlinx.serialization.Serializable

@Serializable
enum class SaveRootType { GAME_DIR, APPDATA_ROAMING, APPDATA_LOCAL, DOCUMENTS, SAVED_GAMES, APPDATA_LOCALLOW, WEBVIEW_DATA }

@Serializable
data class SaveLocationSummary(
    val rootType: SaveRootType,
    val relativePath: String,
    val absolutePath: String,
    val fileCount: Int,
    val totalBytes: Long,
    val lastModifiedMs: Long
)

@Serializable
data class SaveArchiveManifest(
    val schemaVersion: Int = 1,
    val gameId: String,
    val gameTitle: String,
    val exportedAtEpochMs: Long,
    val sourceDevice: String,
    val entries: List<SaveArchiveEntry>
)

@Serializable
data class SaveArchiveEntry(val rootType: SaveRootType, val relativePath: String, val sizeBytes: Long, val sha256: String)
