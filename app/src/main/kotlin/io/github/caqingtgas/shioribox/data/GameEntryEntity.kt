package io.github.caqingtgas.shioribox.data

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey
import io.github.caqingtgas.shioribox.core.model.ConfigValueSource
import io.github.caqingtgas.shioribox.core.model.FastForwardMode
import io.github.caqingtgas.shioribox.core.model.GameLocale
import io.github.caqingtgas.shioribox.core.model.HookDllCandidate
import io.github.caqingtgas.shioribox.core.model.LaunchTrack
import io.github.caqingtgas.shioribox.core.model.PeArchitecture
import io.github.caqingtgas.shioribox.core.model.RendererBackend
import io.github.caqingtgas.shioribox.core.model.TranslatorPreset
import io.github.caqingtgas.shioribox.core.model.VulkanDriverMode
import io.github.caqingtgas.shioribox.core.model.WineRuntimeMode
import java.io.File
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Entity(tableName = "games")
data class GameEntryEntity(
    @PrimaryKey val id: String,
    val title: String,
    val gameDirPath: String,
    val executableName: String,
    val engineId: String,
    val engineDisplayName: String,
    val peArchitecture: String = PeArchitecture.X86_32.name,
    val requiresVcRedist: Boolean = false,
    val selectedLocale: String = GameLocale.AUTO.name,
    val recommendedLocale: String = GameLocale.JA_JP.name,
    val wineRuntimeMode: String = WineRuntimeMode.WOW64_BOX64.name,
    val rendererBackend: String = RendererBackend.WINED3D.name,
    val vulkanDriverMode: String = VulkanDriverMode.AUTO.name,
    val translatorPreset: String = TranslatorPreset.COMPATIBILITY.name,
    val videoSafeMode: Boolean = false,
    val virtualDesktop: Boolean = false,
    val resolution: String = "1280x720",
    val detectedHookDllsJson: String = "[]",
    val disabledHookDllsJson: String = "[]",
    val coverRelativePath: String? = null,
    val playTimeSeconds: Long = 0L,
    val lastPlayedEpochMs: Long = 0L,
    val addedAtEpochMs: Long = System.currentTimeMillis(),
    val lastExitCode: Int? = null,
    val lastDiagnosisTitle: String? = null,
    val autoFitWindow: Boolean = true,
    val extractedIconPath: String? = null,
    val variantLabel: String = "",
    val isPrimaryLaunch: Boolean = false,
    @ColumnInfo(defaultValue = "0")
    val mountVirtualCdRom: Boolean = false,
    val rendererSource: String? = ConfigValueSource.AUTO.name,
    val wineRuntimeSource: String? = ConfigValueSource.AUTO.name,
    val virtualDesktopSource: String? = ConfigValueSource.AUTO.name,
    @ColumnInfo(defaultValue = "'AUTO'")
    val launchTrack: String = LaunchTrack.AUTO.name,
    @ColumnInfo(defaultValue = "'AUTO'")
    val launchTrackSource: String = ConfigValueSource.AUTO.name,
    /** Relative to the application's filesDir. Scanned covers are relative to gameDirPath. */
    val customCoverPath: String? = null,
    @ColumnInfo(defaultValue = "'CTRL'")
    val fastForwardMode: String = FastForwardMode.CTRL.name,
) {
    fun parsedFastForwardMode(): FastForwardMode = FastForwardMode.fromRaw(fastForwardMode)

    fun parsedLaunchTrack(): LaunchTrack =
        LaunchTrack.entries.firstOrNull { it.name == launchTrack } ?: LaunchTrack.AUTO

    private fun source(raw: String?): ConfigValueSource =
        if (raw == ConfigValueSource.AUTO.name) ConfigValueSource.AUTO else ConfigValueSource.MANUAL

    fun parsedRendererSource() = source(rendererSource)
    fun parsedWineRuntimeSource() = source(wineRuntimeSource)
    fun parsedVirtualDesktopSource() = source(virtualDesktopSource)
    fun parsedLaunchTrackSource() = source(launchTrackSource)

    fun isWebEntry(): Boolean = when (parsedLaunchTrack()) {
        LaunchTrack.NATIVE_WEBVIEW -> true
        LaunchTrack.WINDOWS_WINE -> false
        LaunchTrack.AUTO -> executableName.substringAfterLast('/').let {
            it.equals("index.html", true) || it.equals("app.asar", true)
        }
    }

    fun parsedLocale(): GameLocale =
        runCatching { GameLocale.valueOf(selectedLocale) }.getOrDefault(GameLocale.AUTO)

    fun parsedRecommendedLocale(): GameLocale =
        runCatching { GameLocale.valueOf(recommendedLocale) }.getOrDefault(GameLocale.JA_JP)

    fun effectiveLocale(): GameLocale {
        val selected = parsedLocale()
        return if (selected == GameLocale.AUTO) parsedRecommendedLocale() else selected
    }

    fun parsedArchitecture(): PeArchitecture =
        runCatching { PeArchitecture.valueOf(peArchitecture) }.getOrDefault(PeArchitecture.UNKNOWN)

    fun parsedWineRuntime(): WineRuntimeMode =
        runCatching { WineRuntimeMode.valueOf(wineRuntimeMode) }.getOrDefault(WineRuntimeMode.WOW64_BOX64)

    fun parsedRenderer(): RendererBackend =
        runCatching { RendererBackend.valueOf(rendererBackend) }.getOrDefault(RendererBackend.WINED3D)

    fun parsedVulkanDriver(): VulkanDriverMode =
        runCatching { VulkanDriverMode.valueOf(vulkanDriverMode) }.getOrDefault(VulkanDriverMode.AUTO)

    fun parsedTranslatorPreset(): TranslatorPreset =
        runCatching { TranslatorPreset.valueOf(translatorPreset) }.getOrDefault(TranslatorPreset.COMPATIBILITY)

    fun parsedHookDlls(): List<HookDllCandidate> =
        runCatching { Json.decodeFromString<List<HookDllCandidate>>(detectedHookDllsJson) }.getOrDefault(emptyList())

    fun parsedDisabledHookDlls(): Set<String> =
        runCatching { Json.decodeFromString<Set<String>>(disabledHookDllsJson) }.getOrDefault(emptySet())

    fun withDisabledHookDlls(disabled: Set<String>): GameEntryEntity =
        copy(disabledHookDllsJson = Json.encodeToString(disabled))

    fun displayVariantTitle(): String {
        val base = executableName.substringAfterLast('/')
        return if (variantLabel.isNotBlank()) "$variantLabel · $base" else base
    }
}

/**
 * 书架单张作品卡片的聚合模型：将同一游戏目录下的多个 `.exe` 启动项（如原版 / 汉化版）
 * 归并展示为一张作品卡片，同时为每个启动项独立保留区域、补丁、渲染与满屏配置。
 */
data class GameWorkGroup(
    val gameDirPath: String,
    val title: String,
    val activeEntry: GameEntryEntity,
    val variants: List<GameEntryEntity>,
    val totalPlayTimeSeconds: Long,
    val latestPlayedEpochMs: Long,
    val latestAddedEpochMs: Long,
    val coverRelativePath: String?,
    val extractedIconPath: String?,
    val customCoverPath: String? = null,
) {
    /** Resolve the two independent roots before choosing the cover to display. */
    fun coverFile(filesDir: File): File? {
        fun existing(root: File, relative: String?): File? {
            if (relative.isNullOrBlank()) return null
            return runCatching {
                val base = root.canonicalFile
                File(base, relative).canonicalFile.takeIf { it.toPath().startsWith(base.toPath()) && it.isFile }
            }.getOrNull()
        }
        return existing(filesDir, customCoverPath) ?: existing(File(gameDirPath), coverRelativePath)
    }

    companion object {
        fun groupEntries(entries: List<GameEntryEntity>): List<GameWorkGroup> {
            if (entries.isEmpty()) return emptyList()
            return entries.groupBy { it.gameDirPath }
                .values
                .map { dirEntries ->
                    val sortedVariants = dirEntries.sortedWith(
                        compareByDescending<GameEntryEntity> { it.isPrimaryLaunch }
                            .thenByDescending { it.lastPlayedEpochMs }
                            .thenBy { it.executableName.lowercase() },
                    )
                    val active = sortedVariants.first()
                    val bestCover = active.coverRelativePath
                        ?: sortedVariants.firstNotNullOfOrNull { it.coverRelativePath }
                    val bestIcon = active.extractedIconPath
                        ?: sortedVariants.firstNotNullOfOrNull { it.extractedIconPath }
                    GameWorkGroup(
                        gameDirPath = active.gameDirPath,
                        title = active.title,
                        activeEntry = active,
                        variants = sortedVariants,
                        totalPlayTimeSeconds = sortedVariants.sumOf { it.playTimeSeconds },
                        latestPlayedEpochMs = sortedVariants.maxOf { it.lastPlayedEpochMs },
                        latestAddedEpochMs = sortedVariants.maxOf { it.addedAtEpochMs },
                        coverRelativePath = bestCover,
                        extractedIconPath = bestIcon,
                        customCoverPath = sortedVariants.firstNotNullOfOrNull { it.customCoverPath?.takeIf(String::isNotBlank) },
                    )
                }
                .sortedWith(
                    compareByDescending<GameWorkGroup> { it.latestPlayedEpochMs }
                        .thenByDescending { it.latestAddedEpochMs },
                )
        }
    }
}
