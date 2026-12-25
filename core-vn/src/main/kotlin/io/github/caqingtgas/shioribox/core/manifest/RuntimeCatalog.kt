package io.github.caqingtgas.shioribox.core.manifest

import io.github.caqingtgas.shioribox.core.rules.HotfixRulesBundle
import io.github.caqingtgas.shioribox.core.rules.HotfixRulesHolder
import io.github.caqingtgas.shioribox.core.rules.HotfixRulesVerifier

/** Pinned runtime catalog: 13 open-source artifacts plus optional on-demand Microsoft DirectX 9.0c direct download (zero bundled proprietary files). */
object RuntimeCatalog {
    @JvmOverloads
    fun effectiveComponents(
        hotfixRules: HotfixRulesBundle? = HotfixRulesHolder.current(),
    ): List<RuntimeComponentSpec> {
        val defaults = defaultComponents()
        val overrides = hotfixRules?.runtimeCatalogOverrides.orEmpty()
        if (overrides.isEmpty()) return defaults

        val merged = LinkedHashMap<String, RuntimeComponentSpec>(defaults.size + overrides.size)
        for (component in defaults) {
            merged[component.id] = component
        }
        for (override in overrides) {
            val existing = merged[override.id]
            if (HotfixRulesVerifier.validateRuntimeComponentOverride(override, existing) != null) {
                continue
            }
            if (existing != null) {
                val mergedType = override.type ?: existing.type
                val mergedRequired = if (mergedType == RuntimeComponentType.DIRECTX9) {
                    false
                } else {
                    override.requiredForMvp ?: existing.requiredForMvp
                }
                merged[override.id] = existing.copy(
                    type = mergedType,
                    displayNameZh = override.displayNameZh ?: existing.displayNameZh,
                    version = override.version ?: existing.version,
                    requiredForMvp = mergedRequired,
                    urls = override.urls ?: existing.urls,
                    expectedSha256 = override.expectedSha256 ?: existing.expectedSha256,
                    approxSizeBytes = override.approxSizeBytes ?: existing.approxSizeBytes,
                    licenseSpdx = override.licenseSpdx ?: existing.licenseSpdx,
                    archiveFormat = override.archiveFormat ?: existing.archiveFormat,
                )
            } else {
                val type = override.type ?: continue
                if (type == RuntimeComponentType.DIRECTX9) continue
                val displayNameZh = override.displayNameZh ?: continue
                val version = override.version ?: continue
                val urls = override.urls ?: continue
                val expectedSha256 = override.expectedSha256 ?: continue
                val approxSizeBytes = override.approxSizeBytes ?: continue
                val licenseSpdx = override.licenseSpdx ?: continue
                val archiveFormat = override.archiveFormat ?: continue
                merged[override.id] = RuntimeComponentSpec(
                    id = override.id,
                    type = type,
                    displayNameZh = displayNameZh,
                    version = version,
                    requiredForMvp = override.requiredForMvp ?: false,
                    urls = urls,
                    expectedSha256 = expectedSha256,
                    approxSizeBytes = approxSizeBytes,
                    licenseSpdx = licenseSpdx,
                    archiveFormat = archiveFormat,
                )
            }
        }
        return merged.values.toList()
    }

    @JvmOverloads
    fun buildHotfixNoticesAppendix(
        hotfixRules: HotfixRulesBundle? = HotfixRulesHolder.current(),
    ): String {
        if (hotfixRules == null || hotfixRules.runtimeCatalogOverrides.isEmpty()) return ""
        val defaultById = defaultComponents().associateBy { it.id }
        val effective = effectiveComponents(hotfixRules)
        val changed = effective.filter { spec -> defaultById[spec.id] != spec }
        if (changed.isEmpty()) return ""

        return buildString {
            appendLine("=== 云端兼容规则动态组件归属补充（规则版本 ${hotfixRules.rulesVersion}）===")
            if (hotfixRules.publishedAtUtc.isNotBlank()) {
                appendLine("发布时间：${hotfixRules.publishedAtUtc}")
            }
            for (spec in changed) {
                val tag = if (spec.id in defaultById) "热更覆盖" else "新增组件"
                appendLine()
                appendLine("[$tag] ${spec.displayNameZh} (${spec.id}) ${spec.version}")
                appendLine("  开源许可：${spec.licenseSpdx}")
                appendLine("  下载源：${spec.urls.joinToString(" | ")}")
                appendLine("  SHA-256：${spec.expectedSha256.orEmpty()}")
            }
        }.trimEnd()
    }

    fun defaultComponents(): List<RuntimeComponentSpec> = listOf(
        // Parts are concatenated in order, then verified against the full imagefs digest.
        RuntimeComponentSpec(
            "bionic-imagefs", RuntimeComponentType.IMAGEFS, "Bionic 容器底座", "imagefs-v2", true,
            listOf(
                "https://raw.githubusercontent.com/Other-backup/winlator-imagefs-v2/main/imagefs.tar.zst.00",
                "https://raw.githubusercontent.com/Other-backup/winlator-imagefs-v2/main/imagefs.tar.zst.01",
            ),
            "7838756e6a05c91afff68f4bf12aa2780f815877753f8dd354e203e99b9caf8a", 193_425_249L, "LicenseRef-ImageFS-Open-Source-Aggregate", "split-tar-zst"
        ),
        RuntimeComponentSpec(
            "proton-10.0-4-x86_64", RuntimeComponentType.WINE_PROTON, "Proton 10.0-4 x86_64 WoW64", "10.0-4", true,
            listOf(
                "https://downloads.gamenative.app/proton-10.0-4-x86_64.wcp",
            ),
            "36a21542e053cf035b5d87aeeef4fb27a207a850d49001ea29e74ea41da97a1b", 200_296_768L, "LGPL-2.1-or-later", "wcp"
        ),
        // Upstream Zstandard repackage of the 11.0-7 .wcp.xz, preserving its TAR payload.
        RuntimeComponentSpec(
            "proton-wine-11.0-7-arm64ec", RuntimeComponentType.WINE_PROTON, "Proton Wine 11.0-7 ARM64EC", "11.0-7", false,
            listOf(
                "https://github.com/stevenmx2/winlator-imagefs-v2/releases/download/proton11-zstd22-58ce04c/proton-11.0-7-arm64ec.tar.zst",
            ),
            "0f53fcbc0517a106b37c243eae68648c292932b5c540611ac02dcc0fff4673fb", 108_041_859L, "LGPL-2.1-or-later", "tar-zst"
        ),
        RuntimeComponentSpec(
            id = "fexcore-2605",
            type = RuntimeComponentType.FEXCORE,
            displayNameZh = "FEXCore 2605 ARM64EC 转译库",
            version = "2605",
            requiredForMvp = false,
            urls = listOf("https://raw.githubusercontent.com/utkarshdalal/GameNative/2ff40e1829e9002b90af8fc2a211ec580a62446d/app/src/main/assets/fexcore/fexcore-2605.tzst"),
            expectedSha256 = "2de0a0502190bfc96e62f1f9a252dec9cd81b59c3fbda763dfc5bea812afd437",
            approxSizeBytes = 1_544_380L,
            licenseSpdx = "MIT",
            archiveFormat = "tar-zst",
        ),
        RuntimeComponentSpec(
            "box64-0.4.4", RuntimeComponentType.BOX64, "Box64 0.4.4 Bionic", "0.4.4", true,
            listOf(
                "https://downloads.gamenative.app/box64-0.4.4.wcp",
            ),
            "2114616740833aebe8cf36a8406a3086db973b2fd389a25102f6ff5c4281d653", 3_653_712L, "MIT", "wcp"
        ),
        RuntimeComponentSpec(
            "noto-sans-cjk", RuntimeComponentType.FONT_CJK, "Noto Sans CJK 全字形字体", "Sans 2.004", true,
            listOf(
                "https://github.com/notofonts/noto-cjk/raw/main/Sans/OTC/NotoSansCJK-Regular.ttc",
            ),
            "b76b0433203017ca80401b2ee0dd69350349871c4b19d504c34dbdd80541690a", 19_484_784L, "OFL-1.1", "ttc"
        ),
        RuntimeComponentSpec(
            "lavfilters-0.79.2-x86", RuntimeComponentType.LAV_FILTERS, "LAV Filters 0.79.2 x86", "0.79.2", true,
            listOf(
                "https://github.com/Nevcairiel/LAVFilters/releases/download/0.79.2/LAVFilters-0.79.2-x86.zip",
            ),
            "489fa876fd160f7ebaf7f0f3d776bac37e510ca8db1a051ce604eea08b2cebae", 10_900_989L, "GPL-2.0-or-later", "zip"
        ),
        RuntimeComponentSpec(
            "vulkan-wrapper", RuntimeComponentType.GRAPHICS_WRAPPER, "Adreno Vulkan 桥接层", "cmod-26f65e9", true,
            listOf(
                "https://raw.githubusercontent.com/Stredohori/Winlator-CMOD/26f65e9f82cc314a4c1f2656f2c76786c59bf68f/app/src/main/assets/graphics_driver/wrapper.tzst",
            ),
            "2005169d30ab7558b0c404ff8a3d781cddfde2f012531e097ccc95c423a706a5", 3_795_109L, "MIT", "tar-zst"
        ),
        RuntimeComponentSpec(
            "mesa-zink-gl", RuntimeComponentType.GRAPHICS_WRAPPER, "Mesa Zink OpenGL 运行库", "cmod-26f65e9", true,
            listOf(
                "https://raw.githubusercontent.com/Stredohori/Winlator-CMOD/26f65e9f82cc314a4c1f2656f2c76786c59bf68f/app/src/main/assets/graphics_driver/extra_libs.tzst",
            ),
            "e27859423f4f151ef48bb2f076043cda45fd46de1df5eea2ceed30bcf0ebd38a", 21_117_082L, "MIT", "tar-zst"
        ),
        RuntimeComponentSpec(
            "cnc-ddraw", RuntimeComponentType.CNC_DDRAW, "cnc-ddraw 经典 2D 兼容", "7.1.0.0", false,
            listOf(
                "https://github.com/FunkyFr3sh/cnc-ddraw/releases/download/v7.1.0.0/cnc-ddraw.zip",
            ),
            "0b13ab89a64c9918189b1dadd449ef6ed3cb3b7b19cabd96d8adbd95505bb908", 2_688_079L, "MIT", "zip"
        ),
        RuntimeComponentSpec(
            "dxvk-1.11.1-sarek", RuntimeComponentType.DXVK, "DXVK 1.11.1 Sarek", "1.11.1-sarek", false,
            listOf(
                "https://raw.githubusercontent.com/utkarshdalal/GameNative/master/app/src/main/assets/dxwrapper/dxvk-1.11.1-sarek.tzst",
            ),
            "ce37f7d779e1f9ec51bc01997a7bedc31ad5e5c16f96c26840f9389f034fe3f2", 3_645_431L, "Zlib", "tar-zst"
        ),
        RuntimeComponentSpec(
            "dxvk-2.4.1", RuntimeComponentType.DXVK, "DXVK 2.4.1", "2.4.1", false,
            listOf(
                "https://github.com/doitsujin/dxvk/releases/download/v2.4.1/dxvk-2.4.1.tar.gz",
            ),
            "7b23db4e1386b5d9a3ec0d83daa8b06096b758639185c11a673373a5ae478d54", 9_276_868L, "Zlib", "tar-gz"
        ),
        RuntimeComponentSpec(
            "turnip", RuntimeComponentType.TURNIP, "Mesa Turnip Vulkan 驱动", "26.08.28", false,
            listOf(
                "https://github.com/The412Banner/winlator-contents/releases/download/rutabaga-drivers-v1/Rutabaga-26.08.28.zip",
            ),
            "1a24b144cec7eef905060599b4e0db34a64c1ecafcfb5e75c6d2f22dca0ab3b7", 3_078_142L, "MIT", "zip"
        ),
        // Optional user-triggered direct fetch from Microsoft CDN (zero bundling/redistribution in APK or .shioripack).
        RuntimeComponentSpec(
            id = "directx9-jun2010",
            type = RuntimeComponentType.DIRECTX9,
            displayNameZh = "Microsoft DirectX 9.0c (D3DX9)",
            version = "Jun2010",
            requiredForMvp = false,
            urls = listOf(
                "https://download.microsoft.com/download/8/4/A/84A35BF1-DAFE-4AE8-82AF-AD2AE20B6B14/directx_Jun2010_redist.exe",
            ),
            expectedSha256 = "053f76dcbb28802e23341b6a787e3b0791c0fa5c8d4d011b1044172dbf89c73b",
            approxSizeBytes = 100_275_120L,
            licenseSpdx = "Proprietary (Microsoft)",
            archiveFormat = "dx9-redist-exe",
        ),
    )
}
