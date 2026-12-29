package io.github.caqingtgas.shioribox.core.engine

import io.github.caqingtgas.shioribox.core.model.AdrenoGeneration
import io.github.caqingtgas.shioribox.core.model.EngineMatch
import io.github.caqingtgas.shioribox.core.model.GameLocale
import io.github.caqingtgas.shioribox.core.model.LaunchPreset
import io.github.caqingtgas.shioribox.core.model.LaunchTrack
import io.github.caqingtgas.shioribox.core.model.PeArchitecture
import io.github.caqingtgas.shioribox.core.model.PeInspectionResult
import io.github.caqingtgas.shioribox.core.model.RendererBackend
import io.github.caqingtgas.shioribox.core.model.TranslatorPreset
import io.github.caqingtgas.shioribox.core.model.VulkanDriverMode
import io.github.caqingtgas.shioribox.core.model.WebGameProbeResult
import io.github.caqingtgas.shioribox.core.model.WineRuntimeMode
import io.github.caqingtgas.shioribox.core.rules.HotfixRulesBundle
import io.github.caqingtgas.shioribox.core.rules.HotfixRulesHolder

object AdrenoPresetRouter {
    private val gpuModel = Regex("""\bAdreno\s*(?:(?:\(\s*TM\s*\)|™)\s*)?[- ]?([678]\d{2})(?=\D|$)""", RegexOption.IGNORE_CASE)

    fun detectAdrenoGeneration(gpuRenderer: String?): AdrenoGeneration {
        val model = gpuRenderer?.let { gpuModel.find(it)?.groupValues?.get(1)?.toIntOrNull() }
            ?: return AdrenoGeneration.OTHER_GPU
        return when (model) {
            in 600..699 -> AdrenoGeneration.ADRENO_6XX
            710, 720, 732 -> AdrenoGeneration.ADRENO_710_720_732
            in 700..799 -> AdrenoGeneration.ADRENO_7XX_TURNIP
            in 800..899 -> AdrenoGeneration.ADRENO_8XX
            else -> AdrenoGeneration.OTHER_GPU
        }
    }

    @JvmOverloads
    fun recommendPreset(
        engine: EngineMatch,
        pe: PeInspectionResult,
        gpuRenderer: String?,
        localeOverride: GameLocale? = null,
        hotfixRules: HotfixRulesBundle? = HotfixRulesHolder.current(),
        webProbe: WebGameProbeResult = WebGameProbeResult(),
        arm64EcReady: Boolean = true,
    ): LaunchPreset {
        val gpu = detectAdrenoGeneration(gpuRenderer)
        val isChromiumEngine = EngineFingerprinter.isChromiumEngineId(engine.engineId, hotfixRules)
        val modern64 = pe.architecture in setOf(PeArchitecture.X86_64, PeArchitecture.ARM64) &&
            engine.engineId in setOf("unity", "unreal")
        val usesDirect3d = pe.usesDirect3d9 || pe.usesDirect3d11 || pe.requiresD3dx9 ||
            ((!pe.isValidPe || pe.isPacked) && !pe.usesDirectDraw && engine.engineId.equals("ai6win", ignoreCase = true))
        // Windowed SystemNNN never sets a display mode. cnc-ddraw assumes 16 bpp for its 32-bit surface.
        val legacyDraw = !usesDirect3d && !engine.engineId.equals("systemnnn", ignoreCase = true) &&
            (pe.usesDirectDraw || engine.preferredRenderer == RendererBackend.CNC_DDRAW)
        val preferDxvk = !isChromiumEngine && (modern64 || usesDirect3d)
        val preferDxvkSarek = preferDxvk && (
            gpu == AdrenoGeneration.ADRENO_6XX ||
                (pe.architecture == PeArchitecture.X86_32 && !pe.usesDirect3d11)
            )
        val hasD3d9 = pe.usesDirect3d9 || pe.requiresD3dx9
        val renderer = when {
            isChromiumEngine -> RendererBackend.WINED3D
            preferDxvkSarek && (hasD3d9 || gpu != AdrenoGeneration.OTHER_GPU) -> RendererBackend.DXVK_SAREK
            preferDxvk && gpu != AdrenoGeneration.OTHER_GPU -> RendererBackend.DXVK_MODERN
            legacyDraw -> RendererBackend.CNC_DDRAW
            else -> RendererBackend.WINED3D
        }
        val driver = when (gpu) {
            AdrenoGeneration.ADRENO_6XX, AdrenoGeneration.ADRENO_7XX_TURNIP -> VulkanDriverMode.TURNIP
            AdrenoGeneration.ADRENO_710_720_732, AdrenoGeneration.ADRENO_8XX, AdrenoGeneration.OTHER_GPU -> VulkanDriverMode.SYSTEM
        }
        val wineRuntime = when {
            isChromiumEngine -> WineRuntimeMode.WOW64_BOX64
            modern64 || pe.architecture == PeArchitecture.ARM64 || arm64EcReady -> WineRuntimeMode.ARM64EC_FEX
            else -> WineRuntimeMode.WOW64_BOX64
        }
        var preset = LaunchPreset(
            launchTrack = if (webProbe.canRunInNativeWebView) LaunchTrack.NATIVE_WEBVIEW else LaunchTrack.WINDOWS_WINE,
            wineRuntime = wineRuntime,
            renderer = renderer,
            vulkanDriver = driver,
            translatorPreset = TranslatorPreset.COMPATIBILITY,
            recommendedLocale = localeOverride?.takeUnless { it == GameLocale.AUTO }
                ?: engine.suggestedLocale?.takeUnless { it == GameLocale.AUTO }
                ?: GameLocale.ZH_CN,
            virtualDesktop = engine.engineId.equals("unity", ignoreCase = true) ||
                modern64 || pe.architecture == PeArchitecture.ARM64,
            notesZh = buildList {
                webProbe.fallbackReasonZh?.let(::add)
                if (gpu == AdrenoGeneration.ADRENO_710_720_732) add("此型号默认使用设备原生 Vulkan 驱动。")
                if (preferDxvk && renderer == RendererBackend.WINED3D) add("未识别到支持的 Adreno 型号，默认使用 WineD3D。")
            }
        )
        for (rule in hotfixRules?.presetRules.orEmpty()) {
            val engineMatches = rule.engineIds.isEmpty() ||
                rule.engineIds.any { it.equals(engine.engineId, ignoreCase = true) }
            val archMatches = rule.peArchitectures.isEmpty() || pe.architecture in rule.peArchitectures
            val gpuMatches = rule.gpuGenerations.isEmpty() || gpu in rule.gpuGenerations
            val packedMatches = rule.requiresPacked == null || pe.isPacked == rule.requiresPacked
            val d3d9Matches = rule.requiresD3d9 == null || hasD3d9 == rule.requiresD3d9
            val d3d11Matches = rule.requiresD3d11 == null || pe.usesDirect3d11 == rule.requiresD3d11
            val ddrawMatches = rule.requiresDirectDraw == null || pe.usesDirectDraw == rule.requiresDirectDraw
            if (!engineMatches || !archMatches || !gpuMatches || !packedMatches ||
                !d3d9Matches || !d3d11Matches || !ddrawMatches
            ) {
                continue
            }
            val nextRenderer = if (isChromiumEngine) {
                RendererBackend.WINED3D
            } else {
                rule.renderer ?: preset.renderer
            }
            val nextNotes = if (!rule.noteZh.isNullOrBlank() && rule.noteZh !in preset.notesZh) {
                preset.notesZh + rule.noteZh
            } else {
                preset.notesZh
            }
            preset = preset.copy(
                renderer = nextRenderer,
                wineRuntime = if (isChromiumEngine) WineRuntimeMode.WOW64_BOX64 else rule.wineRuntime ?: preset.wineRuntime,
                virtualDesktop = rule.virtualDesktop ?: preset.virtualDesktop,
                notesZh = nextNotes,
            )
        }
        return preset
    }
}
