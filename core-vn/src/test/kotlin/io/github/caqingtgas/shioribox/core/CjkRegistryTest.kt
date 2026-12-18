package io.github.caqingtgas.shioribox.core

import io.github.caqingtgas.shioribox.core.locale.*
import io.github.caqingtgas.shioribox.core.model.GameLocale
import java.io.StringReader
import java.nio.file.Path
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.xml.sax.InputSource

class CjkRegistryTest {
    @TempDir lateinit var temp: Path

    @Test
    fun switchesCodePageAndCjkFallbackInPlaceWithoutTouchingOtherKeys() {
        val keep = """
            [Software\\Unrelated] 123456789
            #time=1dad4f1932
            "Quoted\\\"Name"="C:\\Program Files\\Keep"
            "Binary"=hex:00,01,\
              0a,ff
        """.trimIndent()
        val user = "WINE REGISTRY Version 2\n\n#arch=win64\n\n$keep\n"
        var userReg = user
        var systemReg = "WINE REGISTRY Version 2\n\n#arch=win64\n"
        for (locale in listOf(GameLocale.JA_JP, GameLocale.ZH_CN, GameLocale.ZH_TW, GameLocale.EN_US, GameLocale.JA_JP)) {
            val working = CjkProfileGenerator.buildUserRegPatches(locale)
            val system = CjkProfileGenerator.buildSystemRegPatches(locale)
            assertTrue(CjkProfileGenerator.buildFontReplacements(locale).size >= 38)
            for (alias in listOf("ＭＳ Ｐゴシック", "MS UI Gothic", "UD Digi KyoKasho N-R", "Microsoft YaHei UI", "PMingLiU", "微軟正黑體")) {
                assertEquals(locale.notoFamily, CjkProfileGenerator.buildFontReplacements(locale)[alias])
            }
            userReg = WineRegistryPatcher.patchContent(userReg, working)
            systemReg = WineRegistryPatcher.patchContent(systemReg, system)
            assertTrue(keep in userReg)
            assertTrue("\"Codepages\"=\"${locale.codePage},${locale.oemCodePage}\"" in userReg)
            assertTrue("\"Meiryo\"=\"${locale.notoFamily}\"" in userReg)
            assertTrue("\"Noto Sans CJK JP (TrueType)\"=\"NotoSansCJK-Regular.ttc\"" in systemReg)
            val link = systemReg.lineSequence().single { it.startsWith("\"Tahoma\"=hex(7):") }.substringAfter(':')
            val decoded = link.split(',').map { it.toInt(16).toByte() }.toByteArray().toString(Charsets.UTF_16LE)
            assertEquals("NotoSansCJK-Regular.ttc,${locale.notoFamily}\u0000\u0000", decoded)
            assertEquals(1, userReg.lineSequence().count { it.startsWith("\"Codepages\"=") })
            assertEquals(userReg, WineRegistryPatcher.patchContent(userReg, working))
            assertEquals(systemReg, WineRegistryPatcher.patchContent(systemReg, system))
        }
        assertEquals(GameLocale.JA_JP, CjkProfileGenerator.resolveEffectiveLocale(GameLocale.AUTO, GameLocale.JA_JP))
        assertEquals(GameLocale.ZH_CN, CjkProfileGenerator.resolveEffectiveLocale(GameLocale.AUTO))
        assertEquals(setOf("ja_JP.UTF-8"), CjkProfileGenerator.buildLocaleEnvVars(GameLocale.JA_JP).values.toSet())
    }

    @Test
    fun patchesEscapedNamesCrlfAndContinuedHexWhileKeepingTimesAndOptions() {
        val before = listOf(
            "WINE REGISTRY Version 2", "[Software\\\\Foo\\]Bar] 1234", "#time=1dad4f1932",
            "\"Escaped\\\"Name\"=hex(7):53,00,00,00,\\", "  00,00", "\"Keep\"=\"C:\\\\Path\"",
            "@=\"original\"", "[LeftAlone] 9999", "\"Value\"=\" unchanged \"", ""
        ).joinToString("\r\n")
        val section = "Software\\Foo]Bar"
        val patches = listOf(
            WineRegistryEntry(section, "escaped\"name", "value \"with\" \\ path"),
            WineRegistryEntry(section, "flag", "0x1234abcd", RegValueType.DWORD),
            WineRegistryEntry(section, "", "new default")
        )
        val file = temp.resolve("user.reg").toFile().apply { writeText(before) }
        WineRegistryPatcher.patchFile(file, patches)
        val after = file.readText()
        assertTrue("[Software\\\\Foo\\]Bar] 1234\r\n#time=1dad4f1932\r\n" in after)
        assertTrue("\"escaped\\\"name\"=\"value \\\"with\\\" \\\\ path\"" in after)
        assertFalse("  00,00" in after)
        assertTrue("\"flag\"=dword:1234abcd" in after)
        assertTrue("@=\"new default\"" in after)
        assertTrue("[LeftAlone] 9999\r\n\"Value\"=\" unchanged \"\r\n" in after)
        assertFalse(after.replace("\r\n", "").contains('\n'))
        assertEquals(after, WineRegistryPatcher.patchContent(after, patches))
    }

    @Test
    fun buildsValidFontconfigForActualFilesDirAndLocale() {
        val fontDir = "/data/user/0/io.github.caqingtgas.shioribox/files/Drive & Font"
        val cache = "/data/user/0/io.github.caqingtgas.shioribox/files/cache<1>"
        val text = FontConfigGenerator.generateFontsConf(fontDir, listOf("/custom/font", "/system/fonts"), cache, GameLocale.JA_JP)
        val factory = DocumentBuilderFactory.newInstance().apply {
            setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "")
            setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "")
        }
        val document = factory.newDocumentBuilder().parse(InputSource(StringReader(text)))
        val dirs = document.getElementsByTagName("dir")
        assertEquals(listOf(fontDir, "/custom/font", "/system/fonts"), (0 until dirs.length).map { dirs.item(it).textContent })
        assertEquals(cache, document.getElementsByTagName("cachedir").item(0).textContent)
        assertEquals("ja", document.getElementsByTagName("test").item(0).textContent.trim())
        assertTrue("Noto Sans CJK JP" in text)
        assertFalse("com.winlator.cmod" in text)
    }

    @Test
    fun patchesLarge85kLineSystemRegInLinearTimeWithoutRegexBacktracking() {
        val sb = StringBuilder(4_000_000)
        sb.append("WINE REGISTRY Version 2\n;; All keys relative to REGISTRY\\\\Machine\n\n#arch=win64\n\n")
        for (i in 0 until 21_000) {
            sb.append("[Software\\\\Classes\\\\CLSID\\\\{00000000-0000-0000-0000-").append(i.toString().padStart(12, '0')).append("}] 1751446768\n")
            sb.append("#time=1dbeb2f9e1bbf20\n")
            sb.append("@=\"Sample COM Class ").append(i).append("\"\n\n")
        }
        sb.append("[System\\\\ControlSet001\\\\Control\\\\Nls\\\\CodePage] 1751446768\n")
        sb.append("\"ACP\"=\"1252\"\n")
        sb.append("\"OEMCP\"=\"437\"\n")
        val hugeReg = sb.toString()

        val startNs = System.nanoTime()
        val patched = WineRegistryPatcher.patchContent(hugeReg, CjkProfileGenerator.buildSystemRegPatches(GameLocale.JA_JP))
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L

        assertTrue("\"ACP\"=\"932\"" in patched)
        assertTrue("\"OEMCP\"=\"932\"" in patched)
        assertTrue(elapsedMs < 2_000L, "Expected fast linear patching, took ${elapsedMs}ms")
        assertEquals(patched, WineRegistryPatcher.patchContent(patched, CjkProfileGenerator.buildSystemRegPatches(GameLocale.JA_JP)))
    }
}
