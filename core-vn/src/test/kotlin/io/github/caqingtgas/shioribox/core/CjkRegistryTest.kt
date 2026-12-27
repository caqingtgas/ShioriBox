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
import org.w3c.dom.Document
import org.xml.sax.InputSource

class CjkRegistryTest {
    @TempDir lateinit var temp: Path

    @Test
    fun arm64EcFexPatchesSetAndReplaceBothWow64DefaultValues() {
        val amd64 = """[Software\\Microsoft\\Wow64\\amd64]"""
        val x86 = """[Software\\Microsoft\\Wow64\\x86]"""
        val armValue = "@=\"libarm64ecfex.dll\""
        val wowValue = "@=\"libwow64fex.dll\""
        val existing = """
            WINE REGISTRY Version 2

            $amd64 123
            @="old-amd64.dll"
            "untouched"="keep"

            $x86 123
            @="old-x86.dll"
        """.trimIndent() + "\n"
        val patches = CjkProfileGenerator.buildArm64EcFexPatches()
        for (input in listOf("", existing)) {
            val patched = WineRegistryPatcher.patchContent(input, patches)
            val lines = patched.lineSequence().toList()
            fun sectionDefault(section: String): String {
                val header = lines.indexOfFirst { it == section || it.startsWith("$section ") }
                assertTrue(header >= 0, "Missing $section")
                return lines.drop(header + 1).takeWhile { !it.startsWith("[") }.single { it.startsWith("@=") }
            }
            assertEquals(armValue, sectionDefault(amd64))
            assertEquals(wowValue, sectionDefault(x86))
            if (input.isNotEmpty()) assertTrue("\"untouched\"=\"keep\"" in lines)
            assertEquals(patched, WineRegistryPatcher.patchContent(patched, patches))

            val restored = WineRegistryPatcher.patchContent(patched, CjkProfileGenerator.buildWow64DefaultPatches())
            val restoredLines = restored.lineSequence().toList()
            val amd64Idx = restoredLines.indexOfFirst { it == amd64 || it.startsWith("$amd64 ") }
            val amd64Defaults = if (amd64Idx >= 0) {
                restoredLines.drop(amd64Idx + 1).takeWhile { !it.startsWith("[") }.filter { it.startsWith("@=") }
            } else emptyList()
            assertTrue(amd64Defaults.isEmpty(), "WoW64 restore must delete amd64 default FEX entry")
            val x86Idx = restoredLines.indexOfFirst { it == x86 || it.startsWith("$x86 ") }
            val x86Default = restoredLines.drop(x86Idx + 1).takeWhile { !it.startsWith("[") }.single { it.startsWith("@=") }
            assertEquals("@=\"wow64cpu.dll\"", x86Default)
            if (input.isNotEmpty()) assertTrue("\"untouched\"=\"keep\"" in restoredLines)
        }
    }

    @Test
    fun virtualCdRomPatchAddsAndRemovesOnlyTheEEntry() {
        val enabled = CjkProfileGenerator.buildVirtualCdRomPatches(true)
        val disabled = CjkProfileGenerator.buildVirtualCdRomPatches(false)
        assertEquals(listOf(WineRegistryEntry("Software\\Wine\\Drives", "e:", "cdrom")), enabled)
        assertEquals(listOf(WineRegistryEntry("Software\\Wine\\Drives", "e:", "", RegValueType.DELETE)), disabled)
        val existing = WineRegistryPatcher.patchContent("", listOf(WineRegistryEntry("Software\\Wine\\Drives", "d:", "hd")))
        val mounted = WineRegistryPatcher.patchContent(existing, enabled)
        assertTrue(mounted.contains("\"e:\"=\"cdrom\""))
        val removed = WineRegistryPatcher.patchContent(mounted, disabled)
        assertFalse(removed.contains("\"e:\""))
        assertTrue(removed.contains("\"d:\"=\"hd\""))
    }

    @Test
    fun offlineServiceTrimDisablesOnlyTheNamedNonessentialServices() {
        val patches = CjkProfileGenerator.buildOfflineServiceTrimPatches()
        assertEquals(
            setOf("Spooler", "W32Time", "FontCache", "LanmanServer", "LanmanWorkstation", "TermService")
                .map { "System\\ControlSet001\\Services\\$it" }.toSet(),
            patches.map { it.section }.toSet(),
        )
        assertEquals(6, patches.size)
        assertTrue(patches.all { it.name == "Start" && it.type == RegValueType.DWORD })
        val reg = WineRegistryPatcher.patchContent("", patches)
        assertEquals(6, reg.lineSequence().count { it == "\"Start\"=dword:00000003" })
    }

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
            val replacements = CjkProfileGenerator.buildFontReplacements(locale)
            assertEquals(locale.notoFamily, replacements["MS Shell Dlg"])
            assertEquals("BIZ UDPGothic", replacements["ＭＳ Ｐゴシック"])
            assertEquals("BIZ UDPGothic", replacements["MS UI Gothic"])
            assertEquals("Noto Sans CJK SC", replacements["Microsoft YaHei UI"])
            assertEquals("Noto Serif CJK TC", replacements["PMingLiU"])
            assertEquals("Noto Sans CJK TC", replacements["微軟正黑體"])
            userReg = WineRegistryPatcher.patchContent(userReg, working)
            systemReg = WineRegistryPatcher.patchContent(systemReg, system)
            assertTrue(keep in userReg)
            assertTrue("\"Codepages\"=\"${locale.codePage},${locale.oemCodePage}\"" in userReg)
            assertTrue("\"Meiryo\"=\"Noto Sans CJK JP\"" in userReg)
            assertTrue("\"Noto Sans CJK JP (TrueType)\"=\"NotoSansCJK-Regular.ttc\"" in systemReg)
            val link = systemReg.lineSequence().single { it.startsWith("\"Tahoma\"=hex(7):") }.substringAfter(':')
            val decoded = link.split(',').map { it.toInt(16).toByte() }.toByteArray().toString(Charsets.UTF_16LE)
            assertEquals("NotoSansCJK-Regular.ttc,${locale.notoFamily}\u0000BIZUDPGothic-Regular.ttf,BIZ UDPGothic\u0000\u0000", decoded)
            assertEquals(1, userReg.lineSequence().count { it.startsWith("\"Codepages\"=") })
            assertEquals(userReg, WineRegistryPatcher.patchContent(userReg, working))
            assertEquals(systemReg, WineRegistryPatcher.patchContent(systemReg, system))
        }
        assertEquals(GameLocale.JA_JP, CjkProfileGenerator.resolveEffectiveLocale(GameLocale.AUTO, GameLocale.JA_JP))
        assertEquals(GameLocale.ZH_CN, CjkProfileGenerator.resolveEffectiveLocale(GameLocale.AUTO))
        assertEquals(setOf("ja_JP.UTF-8"), CjkProfileGenerator.buildLocaleEnvVars(GameLocale.JA_JP).values.toSet())
    }

    @Test
    fun replacesPrefixPackWindowMetricsAndSystemFacesForEachLocale() {
        var user = """
            WINE REGISTRY Version 2
            [Control Panel\\Desktop\\WindowMetrics] 42
            "MenuFont"=hex:08,00,00,00,\
              54,00,00,00
            "MenuHeight"="18"
            [Software\\Wine\\Fonts\\Replacements]
            "Segoe UI"="Times New Roman"
        """.trimIndent()
        for (locale in listOf(GameLocale.ZH_CN, GameLocale.JA_JP, GameLocale.ZH_TW)) {
            val patches = CjkProfileGenerator.buildUserRegPatches(locale)
            user = WineRegistryPatcher.patchContent(user, patches)
            assertEquals(user, WineRegistryPatcher.patchContent(user, patches))
            assertFalse("Times New Roman" in user || "  54,00" in user)
            assertTrue("\"MenuHeight\"=\"18\"" in user)
            val metrics = user.substringAfter("WindowMetrics] 42").substringBefore('[')
            for (name in listOf("MenuFont", "CaptionFont", "IconFont", "MessageFont", "SmCaptionFont", "StatusFont")) {
                val line = metrics.lineSequence().single { it.startsWith("\"$name\"=hex:") }
                val bytes = line.substringAfter(':').split(',').map { it.toInt(16).toByte() }.toByteArray()
                val expected = ByteArray(92)
                expected[0] = if (name == "CaptionFont") 10 else 8
                expected[16] = 0x90.toByte()
                expected[17] = 1
                expected[23] = 1
                locale.notoFamily.toByteArray(Charsets.UTF_16LE).copyInto(expected, 28)
                assertArrayEquals(expected, bytes, name)
            }
            val conf = FontConfigGenerator.generateFontsConf("/fonts", emptyList(), "/cache", locale)
            val substitutes = CjkProfileGenerator.buildFontSubstitutes(locale)
            for (face in listOf("Tahoma", "Segoe UI", "MS Sans Serif", "Microsoft Sans Serif")) {
                assertTrue("\"$face\"=\"${locale.notoFamily}\"" in user)
                assertEquals(locale.notoFamily, substitutes[face])
                for ((charset, region) in mapOf(128 to "JP", 134 to "SC", 136 to "TC")) {
                    assertEquals("Noto Sans CJK $region,$charset", substitutes["$face,$charset"])
                }
                val alias = conf.split("<alias binding=\"strong\">").single { it.trimStart().startsWith("<family>$face</family>") }
                assertTrue("<family>${locale.notoFamily}</family>" in alias.substringBefore("</alias>"))
            }
        }
    }

    @Test
    fun prunesOnlyStaleExternalFontValuesAndSkipsUnchangedFiles() {
        val file = temp.resolve("user.reg").toFile()
        val kept = listOf(
            "WINE REGISTRY Version 2", "[Software\\\\Wine\\\\Fonts\\\\External Fonts] 42", "#time=123",
            "\"Same\"=\"C:\\\\windows\\\\Fonts\\\\local.ttf\"", "\"com.termux\"=\"custom.ttf\"",
            "[Other]", "\"Keep\"=\"/system/fonts/other.ttf\"", "",
        )
        val stale = listOf(
            "\"Same\"=\"Z:\\\\system\\\\fonts\\\\legacy.ttf\"",
            "\"Stale\"=\"Z:\\\\data\\\\data\\\\com.termux\\\\fonts\\\\old.ttf\"",
            "\"System\"=\"/system/fonts/stale.ttf\"",
        )
        file.writeText((kept.take(3) + stale + kept.drop(3)).joinToString("\r\n"))
        assertEquals(3, WineRegistryPatcher.pruneStaleExternalFontEntries(file))
        assertEquals(kept.joinToString("\r\n"), file.readText())
        assertTrue(file.setLastModified(1_600_000_000_000L))
        assertEquals(0, WineRegistryPatcher.pruneStaleExternalFontEntries(file))
        assertEquals(1_600_000_000_000L, file.lastModified())
    }

    @Test
    fun registersNineteenFacesWithIndependentWindowsAndCharsetAliases() {
        val system = CjkProfileGenerator.buildSystemRegPatches(GameLocale.ZH_CN)
        val fonts = system.filter { it.section.endsWith("\\Fonts") }.associate { it.name to it.value }
        assertEquals(19, fonts.size)
        assertEquals(CjkProfileGenerator.OPEN_SOURCE_FONT_FILES.values.toSet(), fonts.values.toSet())
        for (region in listOf("SC", "TC", "JP", "HK", "KR")) {
            assertEquals("NotoSansCJK-Regular.ttc", fonts["Noto Sans CJK $region (TrueType)"])
            assertEquals("NotoSansCJK-Regular.ttc", fonts["Noto Sans Mono CJK $region (TrueType)"])
            assertEquals("NotoSerifCJK-Regular.ttc", fonts["Noto Serif CJK $region (TrueType)"])
        }
        val substitutes = system.filter { it.section.endsWith("\\FontSubstitutes") }.associate { it.name to it.value }
        assertEquals("BIZ UDGothic,128", substitutes["MS Gothic,128"])
        assertEquals("BIZ UDPGothic", substitutes["MS PGothic"])
        assertEquals("BIZ UDMincho", substitutes["MS Mincho"])
        assertEquals("BIZ UDPMincho", substitutes["MS PMincho"])
        assertEquals("Noto Sans Mono CJK SC,134", substitutes["MS Gothic,134"])
        assertEquals("Noto Serif CJK SC,134", substitutes["SimSun,134"])
        assertEquals("Noto Serif CJK TC,136", substitutes["MingLiU,136"])
        assertEquals("Noto Sans CJK TC,136", substitutes["Microsoft JhengHei,136"])
        assertTrue(system.any { it.name == "BIZ UDGothic" && it.type == RegValueType.MULTI_SZ &&
            it.value.contains("Noto Sans Mono CJK SC") })
        assertTrue(CjkProfileGenerator.isForbiddenProprietaryFont("./USR/share/fonts/truetype/ms/Other.TTF"))
        assertTrue(CjkProfileGenerator.isForbiddenProprietaryFont("windows\\Fonts\\SimSun.ttc"))
        for (name in fonts.values) assertFalse(CjkProfileGenerator.isForbiddenProprietaryFont(name))
    }

    @Test
    fun binaryRegistryValuesRoundTripAndRejectMalformedBytes() {
        fun patch(value: String) = listOf(WineRegistryEntry("Software\\Test", "Blob", value, RegValueType.BINARY))
        val first = WineRegistryPatcher.patchContent("", patch("hex:00,AF, ff"))
        assertTrue("\"Blob\"=hex:00,af,ff" in first)
        assertEquals(first, WineRegistryPatcher.patchContent(first, patch("00afff")))
        for (bad in listOf("GG", "0", "ff,,00", "ff\n\"Key\"=dword:0")) {
            assertThrows(IllegalArgumentException::class.java) { WineRegistryPatcher.patchContent(first, patch(bad)) }
        }
    }

    @Test
    fun fontconfigSeparatesSerifMonoAndExplicitWindowsNames() {
        val text = FontConfigGenerator.generateFontsConf("/fonts", listOf("/system/fonts/", "/system/fonts/extra"),
            "/cache", GameLocale.ZH_TW)
        assertFalse("/system/fonts" in text)
        fun firstFamily(alias: String) = text.substringAfter("<family>$alias</family>")
            .substringAfter("<prefer>").substringAfter("<family>").substringBefore("</family>")
        assertEquals("Noto Sans CJK TC", firstFamily("sans-serif"))
        assertEquals("Noto Serif CJK TC", firstFamily("serif"))
        assertEquals("Noto Sans Mono CJK TC", firstFamily("monospace"))
        assertEquals("BIZ UDGothic", firstFamily("MS Gothic"))
        assertEquals("BIZ UDPMincho", firstFamily("MS PMincho"))
        assertEquals("Noto Sans CJK SC", firstFamily("Microsoft YaHei"))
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
    fun deletesValuesAndTheirContinuationsWithoutChangingSiblingsOrCreatingKeys() {
        val head = listOf("WINE REGISTRY Version 2", "", "#arch=win64", "", "[Software\\\\Target] 42",
            "#time=1dad4f1932", "#class=\"Target class\"")
        val siblingValues = listOf("\"Keep\"=\"C:\\\\Keep\"", "\"KeepHex\"=hex:de,ad,\\", "  be,ef", "")
        val duplicateKey = listOf("[software\\\\TARGET] 43", "#time=1dad4f1933", "\"Other\"=dword:00000001")
        val unrelated = listOf("", "[Software\\\\Unrelated] 99", "\"Obsolete\"=\"unrelated\"", "")
        val before = (head + listOf(
            "\"Obsolete\"=\"old\"", "\"OldLink\"=hex(7):4f,00,\\", "  6c,00,\\", "  00,00,00,00",
        ) + siblingValues + duplicateKey + "\"OBSOLETE\"=\"duplicate\"" + unrelated).joinToString("\r\n")
        val expected = (head + siblingValues + duplicateKey + unrelated).joinToString("\r\n")
        val target = "Software\\target"
        val deletions = listOf(
            WineRegistryEntry(target, "obsolete", "", RegValueType.DELETE),
            WineRegistryEntry(target, "OLDLINK", "", RegValueType.DELETE),
            WineRegistryEntry(target, "MissingValue", "", RegValueType.DELETE),
            WineRegistryEntry("Software\\MissingKey", "MissingValue", "", RegValueType.DELETE),
        )

        assertEquals(expected, WineRegistryPatcher.patchContent(before, deletions))
        assertEquals(expected, WineRegistryPatcher.patchContent(expected, deletions))
        assertEquals("", WineRegistryPatcher.patchContent("", deletions))
        val missingFile = temp.resolve("missing.reg").toFile()
        WineRegistryPatcher.patchFile(missingFile, deletions)
        assertFalse(missingFile.exists())

        val mixed = deletions + listOf(
            WineRegistryEntry(target, "Other", "2", RegValueType.DWORD),
            WineRegistryEntry(target, "NewLink", "A\u0000B", RegValueType.MULTI_SZ),
            WineRegistryEntry("Software\\NewKey", "NewText", "added"),
        )
        val patched = WineRegistryPatcher.patchContent(before, mixed)
        assertTrue("\"Other\"=dword:00000002" in patched)
        assertTrue("\"NewLink\"=hex(7):41,00,00,00,42,00,00,00,00,00" in patched)
        assertTrue("[Software\\\\NewKey]\r\n\"NewText\"=\"added\"" in patched)
        assertFalse("MissingKey" in patched)
        assertEquals(patched, WineRegistryPatcher.patchContent(patched, mixed))
    }

    @Test
    fun buildsValidFontconfigForActualFilesDirAndLocale() {
        val fontDir = "/data/user/0/io.github.caqingtgas.shioribox/files/Drive & Font"
        val cache = "/data/user/0/io.github.caqingtgas.shioribox/files/cache<1>"
        val extras = listOf("/custom/font", fontDir, "/custom/font", "/system/fonts")
        val text = FontConfigGenerator.generateFontsConf(fontDir, extras, cache, GameLocale.JA_JP)
        val factory = DocumentBuilderFactory.newInstance().apply {
            setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "")
            setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "")
        }
        fun parse(config: String) = factory.newDocumentBuilder().parse(InputSource(StringReader(config)))
        fun dirs(document: Document) = document.getElementsByTagName("dir").let { nodes ->
            (0 until nodes.length).map { nodes.item(it).textContent }
        }
        val document = parse(text)
        assertEquals(listOf(fontDir, "/custom/font"), dirs(document))
        for (extraDirs in listOf(extras, extras - "/system/fonts")) {
            val optedIn = FontConfigGenerator.generateFontsConf(
                fontDir, extraDirs, cache, GameLocale.JA_JP, includeSystemFonts = true,
            )
            assertEquals(listOf(fontDir, "/custom/font", "/system/fonts"), dirs(parse(optedIn)))
        }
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
