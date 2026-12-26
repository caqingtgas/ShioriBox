package io.github.caqingtgas.shioribox.core.rules

import io.github.caqingtgas.shioribox.core.doctor.DiagnosisSeverity
import io.github.caqingtgas.shioribox.core.doctor.RepairActionType
import io.github.caqingtgas.shioribox.core.manifest.RuntimeComponentType
import io.github.caqingtgas.shioribox.core.model.AdrenoGeneration
import io.github.caqingtgas.shioribox.core.model.GameLocale
import io.github.caqingtgas.shioribox.core.model.PeArchitecture
import io.github.caqingtgas.shioribox.core.model.RendererBackend
import io.github.caqingtgas.shioribox.core.model.WineRuntimeMode
import java.util.concurrent.atomic.AtomicReference
import kotlinx.serialization.Serializable

object HotfixRulesConstants {
    const val SUPPORTED_SCHEMA_VERSION = 1
    const val BUILTIN_RULES_VERSION = 2026122602L
    const val MAX_BUNDLE_BYTES = 512 * 1024
    val TRUSTED_COMPONENT_HOSTS: Set<String> = setOf(
        "raw.githubusercontent.com", "github.com", "objects.githubusercontent.com", "downloads.gamenative.app",
    )
    const val PINNED_P256_PUBLIC_KEY_SPKI_B64 =
        "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEMi27ly7a3Y69Hc3SCU5QBHBEe3b1XdfDUkh+2D4ZskKYvCIEag61S69xRD6EUKR9iflQ0fMJGIjrVoZO6LwRIg=="

    val ALLOWED_ENV_PREFIXES = listOf(
        "ZINK_",
        "MESA_",
        "DXVK_",
        "WRAPPER_",
        "BOX64_DYNAREC_",
        "FEX_",
        "PROTON_",
    )
    val ALLOWED_ENV_EXACT = setOf(
        "WINE_D3D_CONFIG",
        "BOX64_MMAP32",
        "BOX64_NODYNAREC",
    )
    val FORBIDDEN_ENV_KEYS = setOf(
        "LD_PRELOAD",
        "PATH",
        "LD_LIBRARY_PATH",
        "WINELOADER",
        "WINESERVER",
        "WINEPREFIX",
        "WINEARCH",
        "WINEDLLPATH",
        "WINEDLLOVERRIDES",
        "WINE_NO_DUPLICATE_EXPLORER",
        "WRAPPER_DISABLE_PLACED",
        "WRAPPER_LOG_FILE",
        "BOX64_NODYNAREC_DELAY",
        "TMPDIR",
        "HOME",
        "PREFIX",
    )
    val VALID_WRAPPER_LOG_LEVEL_TOKENS = setOf(
        "info",
        "error",
        "shader",
        "validation",
        "bcn",
    )
}

@Serializable
data class HotfixRulesBundle(
    val schemaVersion: Int = HotfixRulesConstants.SUPPORTED_SCHEMA_VERSION,
    val rulesVersion: Long = 0L,
    val minAppVersionCode: Int = 1,
    val maxAppVersionCode: Int? = null,
    val publishedAtUtc: String = "",
    val notesZh: String = "",
    val runtimeCatalogOverrides: List<HotfixRuntimeComponentOverride> = emptyList(),
    val engineFingerprints: List<HotfixEngineFingerprint> = emptyList(),
    val chromiumEngineIds: List<String> = emptyList(),
    val packerSectionNames: List<String> = emptyList(),
    val presetRules: List<HotfixPresetRule> = emptyList(),
    val launchEnvPolicies: List<HotfixLaunchEnvPolicy> = emptyList(),
    val cncDdrawDefaults: Map<String, String> = emptyMap(),
    val cncDdrawSectionOverrides: Map<String, Map<String, String>> = emptyMap(),
    val crashDoctorRules: List<HotfixCrashDoctorRule> = emptyList(),
)

@Serializable
data class HotfixRuntimeComponentOverride(
    val id: String,
    val type: RuntimeComponentType? = null,
    val displayNameZh: String? = null,
    val version: String? = null,
    val requiredForMvp: Boolean? = null,
    val urls: List<String>? = null,
    val expectedSha256: String? = null,
    val approxSizeBytes: Long? = null,
    val licenseSpdx: String? = null,
    val archiveFormat: String? = null,
)

@Serializable
data class HotfixEngineFingerprint(
    val id: String,
    val title: String,
    val minimum: Int = 50,
    val locale: GameLocale? = GameLocale.JA_JP,
    val preferredRenderer: RendererBackend = RendererBackend.WINED3D,
    val files: List<String> = emptyList(),
    val dirs: List<String> = emptyList(),
    val suffixes: List<String> = emptyList(),
)

@Serializable
data class HotfixPresetRule(
    val ruleId: String,
    val engineIds: List<String> = emptyList(),
    val peArchitectures: List<PeArchitecture> = emptyList(),
    val gpuGenerations: List<AdrenoGeneration> = emptyList(),
    val requiresPacked: Boolean? = null,
    val requiresD3d9: Boolean? = null,
    val requiresD3d11: Boolean? = null,
    val requiresDirectDraw: Boolean? = null,
    val renderer: RendererBackend? = null,
    val wineRuntime: WineRuntimeMode? = null,
    val virtualDesktop: Boolean? = null,
    val noteZh: String? = null,
)

@Serializable
data class HotfixLaunchEnvPolicy(
    val policyId: String,
    val renderers: List<RendererBackend> = emptyList(),
    val useArm64Ec: Boolean? = null,
    val engineIds: List<String> = emptyList(),
    val gpuGenerations: List<AdrenoGeneration> = emptyList(),
    val setEnv: Map<String, String> = emptyMap(),
    val unsetEnv: List<String> = emptyList(),
    val peArchitectures: List<PeArchitecture> = emptyList(),
    val minAppVersionCode: Int? = null,
    val maxAppVersionCode: Int? = null,
) {
    internal fun matchesAppVersion(appVersionCode: Int): Boolean =
        (minAppVersionCode == null || appVersionCode >= minAppVersionCode) &&
            (maxAppVersionCode == null || appVersionCode <= maxAppVersionCode)

    fun matchesPeArchitecture(peArchitecture: PeArchitecture): Boolean =
        peArchitectures.isEmpty() || peArchitecture in peArchitectures

    fun matchesTarget(peArchitecture: PeArchitecture, appVersionCode: Int): Boolean =
        matchesPeArchitecture(peArchitecture) && matchesAppVersion(appVersionCode)
}

@Serializable
data class HotfixCrashDoctorRule(
    val ruleId: String,
    val severity: DiagnosisSeverity = DiagnosisSeverity.MEDIUM,
    val titleZh: String,
    val explanationZh: String,
    val actionLabelZh: String,
    val actionType: RepairActionType,
    val containsAll: List<String> = emptyList(),
    val containsAny: List<String> = emptyList(),
    val exitCodeNonZeroOnly: Boolean = true,
    val suppressRuleIds: List<String> = emptyList(),
)

sealed class RulesVerifyResult {
    data class Valid(val bundle: HotfixRulesBundle) : RulesVerifyResult()
    data class Rejected(val reason: String) : RulesVerifyResult()
}

enum class HotfixHealthPhase {
    APP_BOOT,
    GAME_PREPARE,
}

object HotfixRulesHolder {
    private val activeRef = AtomicReference<HotfixRulesBundle?>(null)

    fun current(): HotfixRulesBundle? = activeRef.get()

    fun update(bundle: HotfixRulesBundle?) {
        activeRef.set(bundle)
    }
}
