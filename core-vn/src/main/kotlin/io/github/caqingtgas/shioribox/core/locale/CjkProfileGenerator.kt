package io.github.caqingtgas.shioribox.core.locale

import io.github.caqingtgas.shioribox.core.model.GameLocale

object CjkProfileGenerator {
    const val NOTO_CJK_FILENAME: String = "NotoSansCJK-Regular.ttc"

    private const val WINE_FONTS = "Software\\Wine\\Fonts"
    private const val NT_CURRENT = "Software\\Microsoft\\Windows NT\\CurrentVersion"
    // CurrentControlSet is a registry link in Wine's system.reg; patch its actual on-disk branch.
    private const val NLS = "System\\ControlSet001\\Control\\Nls"
    private val families = listOf("JP", "SC", "TC", "HK", "KR").map { "Noto Sans CJK $it" }
    private val aliases = listOf(
        "ＭＳ ゴシック", "ＭＳ Ｐゴシック", "ＭＳ 明朝", "ＭＳ Ｐ明朝", "メイリオ",
        "MS Gothic", "MS PGothic", "MS Mincho", "MS PMincho", "MS UI Gothic",
        "Meiryo", "Meiryo UI", "Yu Gothic", "Yu Gothic UI", "Yu Mincho", "UD Digi KyoKasho N-R",
        "游ゴシック", "游明朝", "ＭＳ ＵＩ ゴシック",
        "SimSun", "NSimSun", "SimHei", "FangSong", "KaiTi", "SimKai", "Microsoft YaHei",
        "Microsoft YaHei UI", "DengXian", "宋体", "新宋体", "黑体", "仿宋", "楷体", "微软雅黑", "等线",
        "MingLiU", "PMingLiU", "Microsoft JhengHei", "Microsoft JhengHei UI", "DFKai-SB",
        "細明體", "新細明體", "微軟正黑體", "標楷體", "MingLiU-ExtB", "PMingLiU-ExtB",
        "MingLiU_HKSCS", "新細明體-ExtB"
    )

    fun resolveEffectiveLocale(requested: GameLocale, engineSuggested: GameLocale? = null): GameLocale =
        if (requested != GameLocale.AUTO) requested else engineSuggested?.takeUnless { it == GameLocale.AUTO } ?: GameLocale.ZH_CN

    fun buildFontReplacements(locale: GameLocale): Map<String, String> {
        val family = resolveEffectiveLocale(locale).notoFamily
        return aliases.associateWith { family }
    }

    fun buildSystemLinkEntries(locale: GameLocale): Map<String, List<String>> {
        val family = resolveEffectiveLocale(locale).notoFamily
        val fallback = listOf("$NOTO_CJK_FILENAME,$family")
        return (listOf("Arial", "Tahoma", "Segoe UI", "MS Sans Serif", "Microsoft Sans Serif", "Times New Roman",
            "Courier New", "MS Shell Dlg", "MS Shell Dlg 2", "System", "SimSun") + aliases).distinct()
            .associateWith { fallback }
    }

    fun buildUserRegPatches(locale: GameLocale): List<WineRegistryEntry> {
        val effective = resolveEffectiveLocale(locale)
        return buildList {
            // Wine's update_codepage reads the Codepages value under this key, not a subkey.
            add(WineRegistryEntry(WINE_FONTS, "Codepages", "${effective.codePage},${effective.oemCodePage}"))
            buildFontReplacements(effective).forEach { (alias, family) ->
                add(WineRegistryEntry("$WINE_FONTS\\Replacements", alias, family))
            }
            add(WineRegistryEntry("Control Panel\\International", "Locale", effective.lcidHex.padStart(8, '0')))
            add(WineRegistryEntry("Control Panel\\International", "LocaleName", effective.unixLocale.substringBefore('.').replace('_', '-')))
        }
    }

    fun buildSystemRegPatches(locale: GameLocale): List<WineRegistryEntry> {
        val effective = resolveEffectiveLocale(locale)
        return buildList {
            add(WineRegistryEntry("$NLS\\CodePage", "ACP", effective.codePage.toString()))
            add(WineRegistryEntry("$NLS\\CodePage", "OEMCP", effective.oemCodePage.toString()))
            add(WineRegistryEntry("$NLS\\Language", "Default", effective.lcidHex))
            buildSystemLinkEntries(effective).forEach { (alias, links) ->
                add(WineRegistryEntry("$NT_CURRENT\\FontLink\\SystemLink", alias, links.joinToString("\u0000"), RegValueType.MULTI_SZ))
            }
            families.forEach { family ->
                add(WineRegistryEntry("$NT_CURRENT\\Fonts", "$family (TrueType)", NOTO_CJK_FILENAME))
            }
        }
    }

    fun buildArm64EcFexPatches(): List<WineRegistryEntry> = listOf(
        WineRegistryEntry("Software\\Microsoft\\Wow64\\amd64", "", "libarm64ecfex.dll"),
        WineRegistryEntry("Software\\Microsoft\\Wow64\\x86", "", "libwow64fex.dll"),
    )

    fun buildWow64DefaultPatches(): List<WineRegistryEntry> = listOf(
        WineRegistryEntry("Software\\Microsoft\\Wow64\\amd64", "", "", RegValueType.DELETE),
        WineRegistryEntry("Software\\Microsoft\\Wow64\\x86", "", "wow64cpu.dll"),
    )

    fun buildVirtualCdRomPatches(mountCdRom: Boolean): List<WineRegistryEntry> = listOf(
        if (mountCdRom) WineRegistryEntry("Software\\Wine\\Drives", "e:", "cdrom")
        else WineRegistryEntry("Software\\Wine\\Drives", "e:", "", RegValueType.DELETE),
    )

    fun buildOfflineServiceTrimPatches(): List<WineRegistryEntry> =
        listOf("Spooler", "W32Time", "FontCache", "LanmanServer", "LanmanWorkstation", "TermService").map { service ->
            WineRegistryEntry("System\\ControlSet001\\Services\\$service", "Start", "dword:00000003", RegValueType.DWORD)
        }

    fun buildLocaleEnvVars(locale: GameLocale): Map<String, String> {
        val unixLocale = resolveEffectiveLocale(locale).unixLocale
        return linkedMapOf("VN_WINE_LOCALE" to unixLocale, "LC_ALL" to unixLocale, "LANG" to unixLocale)
    }
}
