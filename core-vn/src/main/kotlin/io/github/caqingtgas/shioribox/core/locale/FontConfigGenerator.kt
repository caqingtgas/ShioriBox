package io.github.caqingtgas.shioribox.core.locale

import io.github.caqingtgas.shioribox.core.model.GameLocale

object FontConfigGenerator {
    private const val SYSTEM_FONTS_DIR = "/system/fonts"

    @JvmOverloads
    fun generateFontsConf(
        wineFontsDir: String,
        extraFontDirs: List<String>,
        cacheDir: String,
        locale: GameLocale,
        includeSystemFonts: Boolean = false,
    ): String {
        val effective = CjkProfileGenerator.resolveEffectiveLocale(locale)
        require(wineFontsDir.isNotBlank() && cacheDir.isNotBlank()) { "font and cache directories must not be empty" }
        val dirs = buildList {
            add(wineFontsDir)
            addAll(extraFontDirs)
            if (includeSystemFonts) add(SYSTEM_FONTS_DIR)
        }.filter { dir ->
            val path = java.io.File(dir).normalize().invariantSeparatorsPath
            dir.isNotBlank() && (includeSystemFonts || (path != SYSTEM_FONTS_DIR && !path.startsWith("$SYSTEM_FONTS_DIR/")))
        }.distinct()
        return buildString {
            appendLine("""<?xml version="1.0" encoding="UTF-8"?>""")
            appendLine("<fontconfig>")
            dirs.forEach { appendLine("  <dir>${xml(it)}</dir>") }
            appendLine("  <cachedir>${xml(cacheDir)}</cachedir>")
            appendLine("""  <match target="pattern">""")
            appendLine("""    <edit name="lang" mode="append">""")
            appendLine("      <string>${xml(effective.fontconfigLang)}</string>")
            appendLine("    </edit>")
            appendLine("  </match>")
            fun alias(name: String, families: List<String>) {
                appendLine("""  <alias binding="strong">""")
                appendLine("    <family>" + xml(name) + "</family>")
                appendLine("    <prefer>")
                for (family in families) appendLine("      <family>" + xml(family) + "</family>")
                appendLine("    </prefer>")
                appendLine("  </alias>")
            }
            CjkProfileGenerator.genericFamilies(effective).forEach { (name, families) -> alias(name, families) }
            CjkProfileGenerator.buildFontReplacements(effective).forEach { (name, family) -> alias(name, listOf(family)) }
            appendLine("""  <match target="pattern">""")
            appendLine("""    <test name="lang" compare="contains">""")
            appendLine("      <string>${xml(effective.fontconfigLang)}</string>")
            appendLine("    </test>")
            // Keep explicit family choices; prefer the locale-specific TTC face over generic fallbacks.
            appendLine("""    <edit name="family" mode="append" binding="strong">""")
            appendLine("      <string>${xml(effective.notoFamily)}</string>")
            appendLine("    </edit>")
            appendLine("  </match>")
            appendLine("</fontconfig>")
        }
    }

    private fun xml(value: String): String = buildString {
        for (ch in value) when (ch) {
            '&' -> append("&amp;")
            '<' -> append("&lt;")
            '>' -> append("&gt;")
            '"' -> append("&quot;")
            '\'' -> append("&apos;")
            else -> {
                require(ch >= ' ' || ch in "\t\r\n") { "invalid character in fontconfig path" }
                require(ch != '\ufffe' && ch != '\uffff') { "invalid character in fontconfig path" }
                append(ch)
            }
        }
    }
}
