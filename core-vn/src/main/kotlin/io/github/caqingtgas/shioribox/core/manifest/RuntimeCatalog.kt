package io.github.caqingtgas.shioribox.core.manifest

import io.github.caqingtgas.shioribox.core.rules.HotfixRulesBundle
import io.github.caqingtgas.shioribox.core.rules.HotfixRulesHolder
import io.github.caqingtgas.shioribox.core.rules.HotfixRulesVerifier

/** Pinned downloads. The shared base and either complete Wine stack are required for Windows games. */
object RuntimeCatalog {
    val REQUIRED_BASE_IDS: Set<String> = defaultComponents().filter { it.requiredForMvp }.map { it.id }.toSet()
    val ARM64EC_STACK_IDS: Set<String> = setOf("proton-wine-11.0-7-arm64ec", "fexcore-2605")
    val WOW64_STACK_IDS: Set<String> = setOf("proton-10.0-4-x86_64", "box64-0.4.4")
    const val CLEAN_IMAGEFS_FILENAME = "imagefs-clean.tar.zst"
    const val CLEAN_IMAGEFS_SHA256 = "e8f4bcdbd357cfb4b75c4afbd9d43510ea23c945bf521f45149db7c9af832439"

    fun isWindowsRuntimeReady(installedIds: Set<String>): Boolean =
        installedIds.containsAll(REQUIRED_BASE_IDS) &&
            (installedIds.containsAll(ARM64EC_STACK_IDS) || installedIds.containsAll(WOW64_STACK_IDS))

    /** Pass the SHA-256 computed from the actual offline file. Online downloads keep their original pin. */
    fun matchesOfflineDigest(spec: RuntimeComponentSpec, fileName: String, sha256: String): Boolean {
        if (spec.type == RuntimeComponentType.DIRECTX9) return false
        if (spec.id == "bionic-imagefs" && fileName == CLEAN_IMAGEFS_FILENAME) {
            return spec.expectedSha256 == defaultComponents().first { it.id == "bionic-imagefs" }.expectedSha256 &&
                sha256.equals(CLEAN_IMAGEFS_SHA256, ignoreCase = true)
        }
        return sha256.equals(spec.expectedSha256, ignoreCase = true)
    }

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
                merged[override.id] = existing.copy(
                    displayNameZh = override.displayNameZh ?: existing.displayNameZh,
                    version = override.version ?: existing.version,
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
                appendLine("  许可：${spec.licenseSpdx}")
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
                "https://raw.githubusercontent.com/Other-backup/winlator-imagefs-v2/6a08be6ea2d142c7739707a1aa5bbe1fac2c4c75/imagefs.tar.zst.00",
                "https://raw.githubusercontent.com/Other-backup/winlator-imagefs-v2/6a08be6ea2d142c7739707a1aa5bbe1fac2c4c75/imagefs.tar.zst.01",
            ),
            "7838756e6a05c91afff68f4bf12aa2780f815877753f8dd354e203e99b9caf8a", 193_425_249L, "LicenseRef-ImageFS-Open-Source-Aggregate", "split-tar-zst"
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
            "proton-10.0-4-x86_64", RuntimeComponentType.WINE_PROTON, "Proton 10.0-4 x86_64 WoW64", "10.0-4", false,
            listOf(
                "https://downloads.gamenative.app/proton-10.0-4-x86_64.wcp",
            ),
            "36a21542e053cf035b5d87aeeef4fb27a207a850d49001ea29e74ea41da97a1b", 200_296_768L, "LGPL-2.1-or-later", "wcp"
        ),
        RuntimeComponentSpec(
            "box64-0.4.4", RuntimeComponentType.BOX64, "Box64 0.4.4 Bionic", "0.4.4", false,
            listOf(
                "https://downloads.gamenative.app/box64-0.4.4.wcp",
            ),
            "2114616740833aebe8cf36a8406a3086db973b2fd389a25102f6ff5c4281d653", 3_653_712L, "MIT", "wcp"
        ),
        RuntimeComponentSpec(
            "noto-sans-cjk", RuntimeComponentType.FONT_CJK, "Noto Sans CJK", "Sans 2.004", true,
            listOf("https://raw.githubusercontent.com/notofonts/noto-cjk/165c01b46ea533872e002e0785ff17e44f6d97d8/Sans/OTC/NotoSansCJK-Regular.ttc"),
            "b76b0433203017ca80401b2ee0dd69350349871c4b19d504c34dbdd80541690a", 19_484_784L, "OFL-1.1", "ttc"
        ),
        RuntimeComponentSpec(
            "noto-serif-cjk", RuntimeComponentType.FONT_CJK, "Noto Serif CJK", "Serif 2.003", true,
            listOf("https://raw.githubusercontent.com/notofonts/noto-cjk/9b0f1436e455d902de067a2501422e5dc71ad16b/Serif/OTC/NotoSerifCJK-Regular.ttc"),
            "5d9c31a059600193c9d7968a998bde886ccdc77e934006ad243b41794c496a7d", 26_411_360L, "OFL-1.1", "ttc"
        ),
        RuntimeComponentSpec(
            "biz-ud-gothic", RuntimeComponentType.FONT_CJK, "BIZ UD Gothic", "1.051", true,
            listOf("https://raw.githubusercontent.com/googlefonts/morisawa-biz-ud-gothic/965d8bbf9bc04dbac008adce48ba801ec09c8ecb/fonts/ttf/BIZUDGothic-Regular.ttf"),
            "7d2b48d84ef4e65c9f85bcf65fb1fb41c92b134be641fab6a7141d597c9a92b0", 4_667_380L, "OFL-1.1", "ttf"
        ),
        RuntimeComponentSpec(
            "biz-udp-gothic", RuntimeComponentType.FONT_CJK, "BIZ UDP Gothic", "1.051", true,
            listOf("https://raw.githubusercontent.com/googlefonts/morisawa-biz-ud-gothic/965d8bbf9bc04dbac008adce48ba801ec09c8ecb/fonts/ttf/BIZUDPGothic-Regular.ttf"),
            "258d7156c165f2ff774b6efee637c22c3b950de0d8a10e501137061bc8085d01", 4_669_688L, "OFL-1.1", "ttf"
        ),
        RuntimeComponentSpec(
            "biz-ud-mincho", RuntimeComponentType.FONT_CJK, "BIZ UD Mincho", "1.06", true,
            listOf("https://raw.githubusercontent.com/googlefonts/morisawa-biz-ud-mincho/6d243f7e38a37e8fe5c44edda192b380fb43c8f5/fonts/ttf/BIZUDMincho-Regular.ttf"),
            "468ee6d9b149ca144809e03841bf18740ecf014e055a00da6ecaf1aaf4165af2", 6_153_932L, "OFL-1.1", "ttf"
        ),
        RuntimeComponentSpec(
            "biz-udp-mincho", RuntimeComponentType.FONT_CJK, "BIZ UDP Mincho", "1.06", true,
            listOf("https://raw.githubusercontent.com/googlefonts/morisawa-biz-ud-mincho/6d243f7e38a37e8fe5c44edda192b380fb43c8f5/fonts/ttf/BIZUDPMincho-Regular.ttf"),
            "dbcea04578ac1e9d3484525e870ce491bd04361768f4d2ba4b827d96e20f891d", 6_156_444L, "OFL-1.1", "ttf"
        ),
        RuntimeComponentSpec(
            "lavfilters-0.79.2-x86", RuntimeComponentType.LAV_FILTERS, "LAV Filters 0.79.2 x86", "0.79.2", true,
            listOf(
                "https://github.com/Nevcairiel/LAVFilters/releases/download/0.79.2/LAVFilters-0.79.2-x86.zip",
            ),
            "489fa876fd160f7ebaf7f0f3d776bac37e510ca8db1a051ce604eea08b2cebae", 10_900_989L, "GPL-2.0-or-later", "zip"
        ),
        RuntimeComponentSpec(
            "vulkan-wrapper", RuntimeComponentType.GRAPHICS_WRAPPER, "Adreno Vulkan 桥接层", "wrapper-gamenative-20261212", true,
            listOf("https://downloads.gamenative.app/graphics_driver/wrapper-gamenative-20261212.tzst"),
            "a6fb9e2948d4133cb603a9138ea2e422a6c462f834ef384a2a4fd2ab571e2557", 1_163_691L, "MIT", "tar-zst"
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
            "dxvk-1.11.1-sarek", RuntimeComponentType.DXVK, "DXVK 1.11.0 Sarek", "1.11.0-sarek", false,
            listOf(
                "https://raw.githubusercontent.com/utkarshdalal/GameNative/387824d30400261484c32c4266729e0d40fc32fd/app/src/main/assets/dxwrapper/dxvk-1.11.1-sarek.tzst",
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
            "turnip", RuntimeComponentType.TURNIP, "Mesa Turnip Vulkan 驱动", "26.0.0-R8", false,
            listOf("https://downloads.gamenative.app/graphics_driver/adrenotools-turnip26.0.0_R8.tzst"),
            "a79e67a397f94e8e809676c7753580db77b390b7f7631368256af33d0654cd11", 2_618_849L, "MIT", "tar-zst"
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
