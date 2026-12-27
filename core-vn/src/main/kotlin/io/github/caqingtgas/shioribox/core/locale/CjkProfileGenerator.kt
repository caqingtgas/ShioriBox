package io.github.caqingtgas.shioribox.core.locale

import io.github.caqingtgas.shioribox.core.model.GameLocale
import java.nio.ByteBuffer
import java.nio.ByteOrder

object CjkProfileGenerator {
    const val NOTO_CJK_FILENAME: String = "NotoSansCJK-Regular.ttc"

    private const val WINE_FONTS = "Software\\Wine\\Fonts"
    private const val NT_CURRENT = "Software\\Microsoft\\Windows NT\\CurrentVersion"
    // CurrentControlSet is a registry link in Wine's system.reg; patch its actual on-disk branch.
    private const val NLS = "System\\ControlSet001\\Control\\Nls"
    private const val SERIF_FILENAME = "NotoSerifCJK-Regular.ttc"

    /** Component ID -> original filename in the single managed fonts directory. */
    val OPEN_SOURCE_FONT_FILES: Map<String, String> = mapOf(
        "noto-sans-cjk" to NOTO_CJK_FILENAME,
        "noto-serif-cjk" to SERIF_FILENAME,
        "biz-ud-gothic" to "BIZUDGothic-Regular.ttf",
        "biz-udp-gothic" to "BIZUDPGothic-Regular.ttf",
        "biz-ud-mincho" to "BIZUDMincho-Regular.ttf",
        "biz-udp-mincho" to "BIZUDPMincho-Regular.ttf",
    )

    val FORBIDDEN_PROPRIETARY_FONT_PREFIXES: Set<String> = setOf(
        "usr/share/fonts/truetype/ms/", "usr/share/fonts/truetype/msttcorefonts/", "usr/share/fonts/ms/",
    )

    private val proprietaryFontNames = setOf(
        "ntailu.ttf", "gadugi.ttf", "simsun.ttc", "yugothr.ttc", "malgun.ttf", "monbaiti.ttf",
        "leelawui.ttf", "mvboli.ttf", "seguihis.ttf", "msyi.ttf", "himalaya.ttf", "taile.ttf",
        "ebrima.ttf", "phagspa.ttf", "nirmala.ttf", "sylfaen.ttf", "javatext.ttf", "mmrtext.ttf",
        "msgothic.ttc", "msmincho.ttc", "meiryo.ttc", "msyh.ttc", "msjh.ttc", "mingliu.ttc", "simhei.ttf",
    )

    fun isForbiddenProprietaryFont(relativePath: String): Boolean {
        val path = relativePath.replace('\\', '/').split('/').filter { it.isNotEmpty() && it != "." }
            .joinToString("/").lowercase()
        return FORBIDDEN_PROPRIETARY_FONT_PREFIXES.any { path.startsWith(it) || path == it.dropLast(1) } ||
            path.substringAfterLast('/') in proprietaryFontNames
    }

    private val fontFilesByFamily = buildMap {
        for (region in listOf("JP", "KR", "SC", "TC", "HK")) {
            put("Noto Sans CJK $region", NOTO_CJK_FILENAME)
            put("Noto Sans Mono CJK $region", NOTO_CJK_FILENAME)
            put("Noto Serif CJK $region", SERIF_FILENAME)
        }
        put("BIZ UDGothic", OPEN_SOURCE_FONT_FILES.getValue("biz-ud-gothic"))
        put("BIZ UDPGothic", OPEN_SOURCE_FONT_FILES.getValue("biz-udp-gothic"))
        put("BIZ UDMincho", OPEN_SOURCE_FONT_FILES.getValue("biz-ud-mincho"))
        put("BIZ UDPMincho", OPEN_SOURCE_FONT_FILES.getValue("biz-udp-mincho"))
    }

    private enum class Style { SANS, MONO, SERIF, FIXED_SERIF }

    private data class AliasGroup(val family: String, val charset: Int, val style: Style, val names: List<String>)

    private val systemFaces = listOf(
        "MS Shell Dlg", "MS Shell Dlg 2", "System", "Tahoma", "Segoe UI", "MS Sans Serif", "Microsoft Sans Serif",
    )

    private val aliases = listOf(
        AliasGroup("BIZ UDGothic", 128, Style.MONO, listOf("MS Gothic", "ＭＳ ゴシック", "MS ゴシック")),
        AliasGroup("BIZ UDPGothic", 128, Style.SANS, listOf("MS PGothic", "ＭＳ Ｐゴシック", "MS Pゴシック",
            "MS UI Gothic", "ＭＳ ＵＩ ゴシック", "UD Digi KyoKasho N-R")),
        AliasGroup("BIZ UDMincho", 128, Style.FIXED_SERIF, listOf("MS Mincho", "ＭＳ 明朝", "MS 明朝")),
        AliasGroup("BIZ UDPMincho", 128, Style.SERIF, listOf("MS PMincho", "ＭＳ Ｐ明朝", "MS P明朝")),
        AliasGroup("Noto Sans CJK JP", 128, Style.SANS, listOf("Meiryo", "Meiryo UI", "メイリオ",
            "Yu Gothic", "Yu Gothic UI", "游ゴシック")),
        AliasGroup("Noto Serif CJK JP", 128, Style.SERIF, listOf("Yu Mincho", "游明朝")),
        AliasGroup("Noto Serif CJK SC", 134, Style.SERIF, listOf("SimSun", "宋体", "FangSong", "仿宋",
            "KaiTi", "SimKai", "楷体")),
        AliasGroup("Noto Sans Mono CJK SC", 134, Style.MONO, listOf("NSimSun", "新宋体")),
        AliasGroup("Noto Sans CJK SC", 134, Style.SANS, listOf("SimHei", "黑体", "Microsoft YaHei",
            "Microsoft YaHei UI", "微软雅黑", "DengXian", "等线")),
        AliasGroup("Noto Serif CJK TC", 136, Style.FIXED_SERIF, listOf("MingLiU", "細明體", "MingLiU-ExtB")),
        AliasGroup("Noto Serif CJK TC", 136, Style.SERIF, listOf("PMingLiU", "新細明體", "PMingLiU-ExtB",
            "新細明體-ExtB", "DFKai-SB", "標楷體")),
        AliasGroup("Noto Serif CJK HK", 136, Style.SERIF, listOf("MingLiU_HKSCS")),
        AliasGroup("Noto Sans CJK TC", 136, Style.SANS, listOf("Microsoft JhengHei", "Microsoft JhengHei UI", "微軟正黑體")),
    )

    fun resolveEffectiveLocale(requested: GameLocale, engineSuggested: GameLocale? = null): GameLocale =
        if (requested != GameLocale.AUTO) requested else engineSuggested?.takeUnless { it == GameLocale.AUTO } ?: GameLocale.ZH_CN

    private fun noto(style: Style, locale: GameLocale): String {
        val region = resolveEffectiveLocale(locale).notoFamily.substringAfterLast(' ')
        return when (style) {
            Style.SANS -> "Noto Sans CJK $region"
            Style.MONO -> "Noto Sans Mono CJK $region"
            Style.SERIF, Style.FIXED_SERIF -> "Noto Serif CJK $region"
        }
    }

    internal fun genericFamilies(locale: GameLocale): Map<String, List<String>> = mapOf(
        "sans-serif" to listOf(noto(Style.SANS, locale), "BIZ UDPGothic"),
        "serif" to listOf(noto(Style.SERIF, locale), "BIZ UDPMincho"),
        "monospace" to listOf(noto(Style.MONO, locale), "BIZ UDGothic"),
    )

    fun buildFontReplacements(locale: GameLocale): Map<String, String> = buildMap {
        for (group in aliases) group.names.forEach { put(it, group.family) }
        for (name in systemFaces) put(name, noto(Style.SANS, locale))
    }

    /** Explicit charsets also cover translated games that request a Japanese face with GB2312 or Big5. */
    fun buildFontSubstitutes(locale: GameLocale): Map<String, String> = buildMap {
        val replacements = buildFontReplacements(locale)
        putAll(replacements)
        val regions = mapOf(128 to GameLocale.JA_JP, 134 to GameLocale.ZH_CN, 136 to GameLocale.ZH_TW)
        val groups = aliases.flatMap { group -> group.names.map { it to group } }.toMap()
        for ((alias, family) in replacements) {
            val group = groups[alias]
            for ((charset, region) in regions) {
                val target = if (group?.charset == charset) family else noto(group?.style ?: Style.SANS, region)
                put("$alias,$charset", "$target,$charset")
            }
        }
    }

    fun buildSystemLinkEntries(locale: GameLocale): Map<String, List<String>> = buildMap {
        fun link(name: String, vararg families: String) {
            val targets = linkedSetOf(*families)
            // Some GDI paths cannot use CFF collections. Keep a TrueType fallback without linking a face to itself.
            if (targets.any { fontFilesByFamily.getValue(it) == NOTO_CJK_FILENAME }) targets.add("BIZ UDPGothic")
            targets.remove(name)
            put(name, targets.map { fontFilesByFamily.getValue(it) + "," + it })
        }
        val sans = noto(Style.SANS, locale)
        for (name in systemFaces + "Arial") link(name, sans)
        link("Times New Roman", noto(Style.SERIF, locale))
        link("Courier New", noto(Style.MONO, locale))
        for (group in aliases) {
            val fallback = noto(group.style, locale)
            for (alias in group.names) link(alias, group.family, fallback)
            // Proton rewrites some Windows FontLink values at startup. Also link the actual replacement faces.
            if (group.family.startsWith("BIZ ")) link(group.family, fallback)
        }
    }

    // Match prefixPack's LOGFONTW metrics. The zero-filled WCHAR[32] includes the terminating NUL.
    private fun windowFont(family: String, height: Int): String {
        val font = ByteBuffer.allocate(92).order(ByteOrder.LITTLE_ENDIAN)
        font.putInt(0, height)
        font.putInt(16, 400) // FW_NORMAL
        font.put(23, 1) // DEFAULT_CHARSET
        family.toByteArray(Charsets.UTF_16LE).copyInto(font.array(), destinationOffset = 28)
        return font.array().joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
    }

    fun buildUserRegPatches(locale: GameLocale): List<WineRegistryEntry> {
        val effective = resolveEffectiveLocale(locale)
        return buildList {
            // Wine's update_codepage reads the Codepages value under this key, not a subkey.
            add(WineRegistryEntry(WINE_FONTS, "Codepages", "${effective.codePage},${effective.oemCodePage}"))
            buildFontReplacements(effective).forEach { (alias, family) ->
                add(WineRegistryEntry("$WINE_FONTS\\Replacements", alias, family))
            }
            val metrics = "Control Panel\\Desktop\\WindowMetrics"
            val normal = windowFont(effective.notoFamily, 8)
            for (name in listOf("MenuFont", "IconFont", "MessageFont", "SmCaptionFont", "StatusFont")) {
                add(WineRegistryEntry(metrics, name, normal, RegValueType.BINARY))
            }
            add(WineRegistryEntry(metrics, "CaptionFont", windowFont(effective.notoFamily, 10), RegValueType.BINARY))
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
            fontFilesByFamily.forEach { (family, file) ->
                add(WineRegistryEntry("$NT_CURRENT\\Fonts", "$family (TrueType)", file))
            }
            buildFontSubstitutes(effective).forEach { (alias, family) ->
                add(WineRegistryEntry("$NT_CURRENT\\FontSubstitutes", alias, family))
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
