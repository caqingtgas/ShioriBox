package io.github.caqingtgas.shioribox.core.locale

import io.github.caqingtgas.shioribox.core.model.GameLocale
import java.util.Locale

/** Explicit filename markers only; unmarked titles leave the engine's locale recommendation intact. */
object CjkLocaleDetector {
    private val delimiterBoundaries = Regex("""[\p{sc=Han}\p{sc=Hiragana}\p{sc=Katakana}\p{sc=Hangul}]+|[^\p{L}\p{M}\p{N}]+""")
    private val boundaries = Regex(
        """[\p{sc=Han}\p{sc=Hiragana}\p{sc=Katakana}\p{sc=Hangul}]+|[^\p{L}\p{M}\p{N}]+|(?<=[a-z])(?=[A-Z])|(?<=[A-Z])(?=[A-Z][a-z])"""
    )
    private val simplified = listOf("汉化", "简中", "简体", "中文", "中译", "官中", "机翻")
    private val traditional = listOf("繁中", "繁体", "正體", "繁體", "台灣")
    private val japanese = listOf("原版", "日文", "日语", "生肉")
    private val simplifiedTokens = setOf("chs", "chn", "cn", "sc", "gbk", "zhcn", "chinese", "schinese")
    private val traditionalTokens = setOf("cht", "tc", "big5", "zhtw", "tchinese")
    private val japaneseTokens = setOf("jp", "jpn", "ja", "jajp", "japanese")
    // Weak English word "raw" must only match when explicitly delimited (e.g. game_raw / [RAW]), not CamelCase like RawStory.
    private val delimitedJapaneseTokens = setOf("raw")
    private val englishTokens = setOf("en", "eng", "enus", "english")

    fun detectFromExecutableName(executableName: String): GameLocale? {
        val name = executableName.substringAfterLast('/').substringAfterLast('\\')
        val base = if (name.endsWith(".exe", ignoreCase = true)) name.dropLast(4) else name
        val delimitedTokens = delimiterBoundaries.split(base).map { it.lowercase(Locale.ROOT) }.toSet()
        val words = boundaries.split(base).map { it.lowercase(Locale.ROOT) }
        val tokens = words.toMutableSet()
        for ((word, next) in words.zipWithNext()) {
            if (word == "zh" && (next == "cn" || next == "tw")) tokens.add(word + next)
            if (word == "ja" && next == "jp") tokens.add("jajp")
            if (word == "en" && next == "us") tokens.add("enus")
        }
        return when {
            // Traditional markers must win over the shared term 中文 in names like 繁體中文.
            traditional.any(base::contains) || tokens.any(traditionalTokens::contains) -> GameLocale.ZH_TW
            simplified.any(base::contains) || tokens.any(simplifiedTokens::contains) -> GameLocale.ZH_CN
            japanese.any(base::contains) || tokens.any(japaneseTokens::contains) ||
                delimitedTokens.any(delimitedJapaneseTokens::contains) -> GameLocale.JA_JP
            tokens.any(englishTokens::contains) -> GameLocale.EN_US
            else -> null
        }
    }
}
