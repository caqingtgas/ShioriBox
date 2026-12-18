package io.github.caqingtgas.shioribox.data

import androidx.room.Entity
import androidx.room.PrimaryKey
import io.github.caqingtgas.shioribox.core.model.GameLocale
import io.github.caqingtgas.shioribox.core.model.HookDllCandidate
import io.github.caqingtgas.shioribox.core.model.PeArchitecture
import io.github.caqingtgas.shioribox.core.model.RendererBackend
import io.github.caqingtgas.shioribox.core.model.TranslatorPreset
import io.github.caqingtgas.shioribox.core.model.VulkanDriverMode
import io.github.caqingtgas.shioribox.core.model.WineRuntimeMode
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
) {
    fun parsedLocale(): GameLocale =
        runCatching { GameLocale.valueOf(selectedLocale) }.getOrDefault(GameLocale.AUTO)

    fun parsedRecommendedLocale(): GameLocale =
        runCatching { GameLocale.valueOf(recommendedLocale) }.getOrDefault(GameLocale.JA_JP)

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
}
