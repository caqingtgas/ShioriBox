package io.github.caqingtgas.shioribox.core.engine

import io.github.caqingtgas.shioribox.core.model.AdrenoGeneration
import io.github.caqingtgas.shioribox.core.model.EngineMatch
import io.github.caqingtgas.shioribox.core.model.GameLocale
import io.github.caqingtgas.shioribox.core.model.LaunchPreset
import io.github.caqingtgas.shioribox.core.model.PeArchitecture
import io.github.caqingtgas.shioribox.core.model.PeInspectionResult
import io.github.caqingtgas.shioribox.core.model.RendererBackend
import io.github.caqingtgas.shioribox.core.model.TranslatorPreset
import io.github.caqingtgas.shioribox.core.model.VulkanDriverMode
import io.github.caqingtgas.shioribox.core.model.WineRuntimeMode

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
        localeOverride: GameLocale? = null
    ): LaunchPreset {
        val gpu = detectAdrenoGeneration(gpuRenderer)
        val modern64 = pe.architecture in setOf(PeArchitecture.X86_64, PeArchitecture.ARM64) &&
            engine.engineId in setOf("unity", "unreal")
        val legacyDraw = (pe.usesDirectDraw && !pe.usesDirect3d9 && !pe.usesDirect3d11) ||
            (engine.preferredRenderer == RendererBackend.CNC_DDRAW && !pe.usesDirect3d9 && !pe.usesDirect3d11)
        val renderer = when {
            modern64 && gpu == AdrenoGeneration.ADRENO_6XX -> RendererBackend.DXVK_SAREK
            modern64 && gpu != AdrenoGeneration.OTHER_GPU -> RendererBackend.DXVK_MODERN
            legacyDraw -> RendererBackend.CNC_DDRAW
            else -> RendererBackend.WINED3D
        }
        val driver = when (gpu) {
            AdrenoGeneration.ADRENO_6XX, AdrenoGeneration.ADRENO_7XX_TURNIP -> VulkanDriverMode.TURNIP
            AdrenoGeneration.ADRENO_710_720_732, AdrenoGeneration.ADRENO_8XX, AdrenoGeneration.OTHER_GPU -> VulkanDriverMode.SYSTEM
        }
        val wineRuntime = if (modern64 || pe.architecture == PeArchitecture.ARM64) {
            WineRuntimeMode.ARM64EC_FEX
        } else {
            WineRuntimeMode.WOW64_BOX64
        }
        return LaunchPreset(
            wineRuntime = wineRuntime,
            renderer = renderer,
            vulkanDriver = driver,
            translatorPreset = TranslatorPreset.COMPATIBILITY,
            recommendedLocale = localeOverride?.takeUnless { it == GameLocale.AUTO }
                ?: engine.suggestedLocale?.takeUnless { it == GameLocale.AUTO }
                ?: GameLocale.ZH_CN,
            virtualDesktop = engine.engineId.equals("unity", ignoreCase = true) ||
                wineRuntime == WineRuntimeMode.ARM64EC_FEX,
            notesZh = buildList {
                if (gpu == AdrenoGeneration.ADRENO_710_720_732) add("此型号默认使用设备原生 Vulkan 驱动。")
                if (modern64 && gpu == AdrenoGeneration.OTHER_GPU) add("未识别到支持的 Adreno 型号，默认使用 WineD3D。")
            }
        )
    }
}
