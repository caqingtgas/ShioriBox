package io.github.caqingtgas.shioribox.data

import android.os.Build
import io.github.caqingtgas.shioribox.core.model.WebGameProbeResult
import io.github.caqingtgas.shioribox.core.model.WineRuntimeMode
import io.github.caqingtgas.shioribox.core.saves.SaveArchiveManager
import io.github.caqingtgas.shioribox.core.saves.SaveArchiveManifest
import io.github.caqingtgas.shioribox.core.saves.SaveLocationSummary
import io.github.caqingtgas.shioribox.core.saves.SaveLocator
import io.github.caqingtgas.shioribox.core.saves.SaveRootType
import io.github.caqingtgas.shioribox.runtime.FastGameStorageManager
import io.github.caqingtgas.shioribox.runtime.RuntimeInstallStatus
import io.github.caqingtgas.shioribox.runtime.ShioriRuntimeManager
import io.github.caqingtgas.shioribox.runtime.web.WebVnLaunchConfig
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal fun GameEntryEntity.workKey(): String =
    ShioriRuntimeManager.workKeyForDirectory(File(gameDirPath))

/** Match ShioriLaunchOrchestrator.resolveWineContainer when only the alternate stack is installed. */
internal fun ShioriRuntimeManager.prefixFor(
    game: GameEntryEntity,
    status: RuntimeInstallStatus = getStatus(),
): File {
    val preferArm = game.parsedWineRuntime() == WineRuntimeMode.ARM64EC_FEX
    val useArm64Ec = if (status.hasArm64EcStack == status.hasWow64Stack) preferArm else status.hasArm64EcStack
    return getPrefixDir(game.workKey(), useArm64Ec)
}

internal fun GameEntryEntity.webConfig(filesDir: File, gameDir: File, probe: WebGameProbeResult) =
    WebVnLaunchConfig.forWork(filesDir, id, workKey(), title, gameDir, probe)

internal class GameSaveRepository(
    private val filesDir: File,
    private val gameDao: GameEntryDao,
    private val runtimeManager: ShioriRuntimeManager,
    private val fastGameStorageManager: FastGameStorageManager?,
    private val resolveSaveSourceDir: (GameEntryEntity) -> File,
) {
    private fun roots(entity: GameEntryEntity, gameDir: File): SaveRoots {
        // Save management must still work when the web files are temporarily unavailable.
        val web = entity.webConfig(filesDir, gameDir, WebGameProbeResult())
        return saveRoots(gameDir, runtimeManager.prefixFor(entity), web.saveDataDir)
    }

    suspend fun locateSaves(entity: GameEntryEntity) = withContext(Dispatchers.IO) {
        locate(entity, roots(entity, resolveSaveSourceDir(entity)))
    }

    private suspend fun locate(entity: GameEntryEntity, roots: SaveRoots): List<SaveLocationSummary> {
        val gameDir = roots.dirs.getValue(SaveRootType.GAME_DIR)
        val externalDirName = File(entity.gameDirPath).name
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
        return SaveLocator.locateSaves(
            gameDir = gameDir,
            winePrefixDriveC = roots.driveC,
            extraHints = hints.toList(),
            webViewDataDir = roots.dirs.getValue(SaveRootType.WEBVIEW_DATA),
        )
    }

    suspend fun exportSaves(entity: GameEntryEntity): Result<Pair<File, SaveArchiveManifest>> =
        withContext(Dispatchers.IO) {
            runCatching {
                val gameDir = resolveSaveSourceDir(entity)
                val roots = roots(entity, gameDir)
                val locations = locate(entity, roots)
                require(locations.isNotEmpty()) { "未发现可导出的存档文件" }
                val exportsDir = File(filesDir, "exports").apply { mkdirs() }
                val safeName = entity.title.replace(Regex("[^a-zA-Z0-9\\u4e00-\\u9fa5_-]"), "_").take(36)
                val outFile = File(exportsDir, "${safeName}_${System.currentTimeMillis()}.vnsave.zip")
                val deviceLabel = "${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE})"
                val manifest = SaveArchiveManager.exportZip(
                    outputZip = outFile,
                    gameId = entity.id,
                    gameTitle = entity.title,
                    sourceDevice = if (gameDir == File(entity.gameDirPath).canonicalFile) deviceLabel else "$deviceLabel · 高速副本",
                    locations = locations,
                    rootDirs = roots.dirs,
                )
                outFile to manifest
            }
        }

    suspend fun importSaves(entity: GameEntryEntity, inputZip: File): Result<SaveArchiveManifest> =
        withContext(Dispatchers.IO) {
            runCatching {
                fun restore(fastDir: File?): SaveArchiveManifest {
                    val gameDir = fastDir ?: File(entity.gameDirPath).canonicalFile
                    return SaveArchiveManager.importZip(
                        inputZip = inputZip,
                        targetRootDirs = roots(entity, gameDir).dirs,
                        backupDir = File(runtimeManager.getBackupsDir(), entity.id),
                    )
                }
                fastGameStorageManager?.withDirLockAndOptionalSync(entity.gameDirPath) { restore(it) }
                    ?: restore(null)
            }
        }

    internal data class SaveRoots(val driveC: File, val dirs: Map<SaveRootType, File>)

    companion object {
        internal fun saveRoots(gameDir: File, prefix: File, webDataDir: File): SaveRoots {
            val driveC = File(prefix, ".wine/drive_c")
            val user = File(driveC, "users/xuser")
            val dirs = mapOf(
                SaveRootType.GAME_DIR to gameDir,
                SaveRootType.APPDATA_ROAMING to File(user, "AppData/Roaming"),
                SaveRootType.APPDATA_LOCAL to File(user, "AppData/Local"),
                SaveRootType.APPDATA_LOCALLOW to File(user, "AppData/LocalLow"),
                SaveRootType.DOCUMENTS to File(user, "Documents"),
                SaveRootType.SAVED_GAMES to File(user, "Saved Games"),
                SaveRootType.WEBVIEW_DATA to webDataDir,
            )
            return SaveRoots(driveC, dirs)
        }
    }
}
