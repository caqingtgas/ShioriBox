package io.github.caqingtgas.shioribox.core

import io.github.caqingtgas.shioribox.core.dll.HookDllScanner
import io.github.caqingtgas.shioribox.core.doctor.CrashContext
import io.github.caqingtgas.shioribox.core.doctor.CrashDoctorEngine
import io.github.caqingtgas.shioribox.core.doctor.DiagnosisSeverity
import io.github.caqingtgas.shioribox.core.doctor.RepairActionType
import io.github.caqingtgas.shioribox.core.engine.AdrenoPresetRouter
import io.github.caqingtgas.shioribox.core.engine.EngineFingerprinter
import io.github.caqingtgas.shioribox.core.engine.GameDirectoryScanner
import io.github.caqingtgas.shioribox.core.locale.CjkLocaleDetector
import io.github.caqingtgas.shioribox.core.model.GameLocale
import io.github.caqingtgas.shioribox.core.model.PeInspectionResult
import io.github.caqingtgas.shioribox.core.model.RendererBackend
import io.github.caqingtgas.shioribox.core.model.WineRuntimeMode
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class ExperienceCompatibilityTest {
    @TempDir lateinit var temp: Path

    @Test
    fun detectsExplicitLocaleTokensAndCjkPhrases() {
        val examples = mapOf(
            GameLocale.ZH_CN to listOf("Story_CHS_release1.1.exe", "NovelChn.exe", "game_chn.exe", "game_cn.exe", "game-SC.exe", "游戏汉化版.exe",
                "game[GBK].exe", "game(zh_cn).exe", "game.zh-cn.exe", "GameZhCnPatch.exe", "game.chinese.exe",
                "原版游戏-SCHINESE.exe", "游戏CHS修订.exe", "简中.exe", "简体.exe", "中文化.exe", "中译.exe", "官中.exe", "机翻.exe"),
            GameLocale.ZH_TW to listOf("game_CHT.exe", "game tc.exe", "game[big5].exe", "game.zh_tw.exe", "game.zh-tw.exe",
                "GameZhTw.exe", "game.tchinese.exe", "繁體中文版.exe", "繁中.exe", "繁体.exe", "正體.exe", "台灣.exe"),
            GameLocale.JA_JP to listOf("game_JP.exe", "game-JPN.exe", "game[ja].exe", "game(ja_jp).exe", "gameJapanese.exe",
                "game raw.exe", "原版.exe", "日文.exe", "日语.exe", "生肉.exe"),
            GameLocale.EN_US to listOf("game(EN).EXE", "game_eng.exe", "game-en_us.exe", "GameEnglish.exe")
        )
        examples.forEach { (locale, files) ->
            files.forEach { assertEquals(locale, CjkLocaleDetector.detectFromExecutableName(it), it) }
        }
    }

    @Test
    fun doesNotInferLocaleFromOrdinaryWordsOrParentPaths() {
        listOf("machine.exe", "scene.exe", "school.exe", "desc.exe", "open.exe", "story.exe",
            "setup.exe", "start.exe", "onsPC.exe", "SampleUnity64.exe", "MyScene.exe", "Scène.exe", "game_chs2.exe",
            "RawStory.exe", "DrawBoard.exe", "C:\\CHS\\Story.exe", "/tmp/Story_JP/Story.exe").forEach {
            assertNull(CjkLocaleDetector.detectFromExecutableName(it), it)
        }
        assertEquals(GameLocale.JA_JP, CjkLocaleDetector.detectFromExecutableName("Game_raw.exe"))
        assertEquals(GameLocale.JA_JP, CjkLocaleDetector.detectFromExecutableName("[RAW] Story.exe"))
    }

    @Test
    fun selectedExecutableLocaleOverridesJapaneseEngineDefaultAndLabelsVariants() {
        val game = temp.resolve("SampleStory").toFile()
        val original = fixture(game, "SampleStory.exe")
        val translated = fixture(game, "SampleStory_CHS_release1.1.exe")
        val backup = fixture(game, "backup.exe")
        val setup = fixture(game, "setup.exe")
        fixture(game, "startup.tjs")
        assertEquals(listOf(original, backup, translated), GameDirectoryScanner.discoverPrimaryExecutables(game))
        assertTrue(setup in GameDirectoryScanner.discoverExecutables(game))
        val originalReport = GameDirectoryScanner.inspectGame(game, original)
        assertEquals("kirikiri", originalReport.engine.engineId)
        assertEquals(GameLocale.JA_JP, originalReport.recommendedPreset.recommendedLocale)
        assertEquals(GameLocale.ZH_CN, GameDirectoryScanner.inspectGame(game, translated).recommendedPreset.recommendedLocale)
        assertEquals("原版", GameDirectoryScanner.classifyExecutableLabel(original, game))
        assertEquals("汉化版", GameDirectoryScanner.classifyExecutableLabel(translated, game))
        assertEquals("备用启动", GameDirectoryScanner.classifyExecutableLabel(backup, game))
        assertEquals("繁中版", GameDirectoryScanner.classifyExecutableLabel(File("SampleStory_CHT.exe"), game))
        assertEquals("日文版", GameDirectoryScanner.classifyExecutableLabel(File("SampleStory_JP.exe"), game))
        assertEquals("英文版", GameDirectoryScanner.classifyExecutableLabel(File("SampleStory_EN.exe"), game))
        assertEquals(GameLocale.JA_JP, AdrenoPresetRouter.recommendPreset(
            originalReport.engine, originalReport.pe, null, GameLocale.AUTO).recommendedLocale)
        assertEquals(GameLocale.EN_US, AdrenoPresetRouter.recommendPreset(
            originalReport.engine, originalReport.pe, null, GameLocale.EN_US).recommendedLocale)
    }

    @Test
    fun nestedVariantIsNotASiblingAndAuxiliariesRemainWhenThereAreNoPrimaryCandidates() {
        val game = temp.resolve("SampleStory").toFile()
        val original = fixture(game, "SampleStory.exe")
        fixture(game, "bin/SampleStory_CHT.exe")
        assertEquals("主程序", GameDirectoryScanner.classifyExecutableLabel(original, game))
        val toolsDir = temp.resolve("tool-only").toFile()
        val config = fixture(toolsDir, "config.exe")
        val setup = fixture(toolsDir, "setup.exe")
        assertEquals(listOf(config, setup), GameDirectoryScanner.discoverPrimaryExecutables(toolsDir))
    }

    @Test
    fun findsNewCoverNamesWithoutChangingExistingPriority() {
        for (name in listOf("logo", "thumbnail", "thumb", "poster", "keyvisual", "boxart", "splash")) {
            val game = temp.resolve(name).toFile()
            val exe = fixture(game, "game.exe")
            fixture(game, name + ".png")
            assertEquals(name + ".png", GameDirectoryScanner.inspectGame(game, exe).detectedCoverRelativePath)
            fixture(game, "cover.jpg")
            assertEquals("cover.jpg", GameDirectoryScanner.inspectGame(game, exe).detectedCoverRelativePath)
        }
    }

    @Test
    fun identifiesChromiumIdsAndAllKnownFileMarkers() {
        val classic = temp.resolve("classic").toFile()
        fixture(classic, "game.exe")
        fixture(classic, "ddraw.dll")
        assertFalse(EngineFingerprinter.isChromiumBasedEngine("kirikiri", classic,
            PeInspectionResult(true, importedDlls = listOf("chrome_elf.dll"))))
        for (engine in listOf("tyrano", "rpg-maker-mv", "rpg-maker-mz")) {
            assertTrue(EngineFingerprinter.isChromiumBasedEngine(engine, classic), engine)
        }
        val paths = listOf("CHROME_ELF.DLL", "nw.dll", "electron.asar", "v8_context_snapshot.bin",
            "resources/app.asar", "resources/electron.asar", "resources/app/tyrano/tyrano.js")
        paths.forEachIndexed { i, path ->
            val game = temp.resolve("chromium-" + i).toFile()
            fixture(game, path)
            assertTrue(EngineFingerprinter.isChromiumBasedEngine("generic-win32", game), path)
        }
    }

    @Test
    fun doesNotFollowSymlinkedChromiumMarkersOrDirectories() {
        val outside = temp.resolve("outside").toFile()
        val chrome = fixture(outside, "chrome_elf.dll").toPath()
        fixture(outside, "electron.asar")
        val game = Files.createDirectory(temp.resolve("game"))
        Files.createDirectory(game.resolve("nw.dll"))
        assertFalse(EngineFingerprinter.isChromiumBasedEngine("generic-win32", game.toFile()))
        assumeTrue(runCatching {
            Files.createSymbolicLink(game.resolve("chrome_elf.dll"), chrome)
            Files.createSymbolicLink(game.resolve("resources"), outside.toPath())
            true
        }.getOrDefault(false), "host cannot create symbolic links")
        assertFalse(EngineFingerprinter.isChromiumBasedEngine("generic-win32", game.toFile()))
    }

    @Test
    fun allowsExactlyOneFullPathMarkerWithoutRelaxingCoreOrDisabledChecks() {
        val extras = linkedMapOf(
            "*dxgi" to "n", "*D3D11.dll" to "N", "*kernel32" to "n", "*NTDLL.dll" to "n",
            "*api-ms-win-core-file-l1-1-0" to "n", "**dxgi" to "n", "*unsafe;name" to "n"
        )
        assertEquals("*d3d11=n;*dxgi=n", HookDllScanner.buildWineDllOverrides(emptyList(), extraOverrides = extras))
        val game = temp.resolve("dxvk").toFile()
        fixture(game, "dxgi.dll")
        val detected = HookDllScanner.scanDirectory(game)
        assertEquals("*d3d11=n", HookDllScanner.buildWineDllOverrides(
            detected, disabledBaseNames = setOf("DXGI.dll"), extraOverrides = extras))
        assertEquals("*d3d11=n", HookDllScanner.buildWineDllOverrides(
            detected, disabledBaseNames = setOf("*DXGI.dll"), extraOverrides = extras))
    }

    @Test
    fun diagnosesBothDxgiMismatchSignaturesOnlyAfterFailure() {
        val context = crash()
        val logs = listOf(
            "DXVK: Adapter is not a DXVK adapter",
            "err:dxgi:dxgi_factory_CreateSwapChainForHwnd\nThis is not the device we're looking for"
        )
        for (log in logs) {
            val finding = CrashDoctorEngine.diagnose(log, context).single { it.ruleId == "dxgi-dxvk-mismatch" }
            assertEquals(DiagnosisSeverity.HIGH, finding.severity)
            assertEquals(RepairActionType.SWITCH_RENDERER_WINED3D, finding.actionType)
            assertTrue(finding.explanationZh.contains("WineD3D"))
            assertFalse(CrashDoctorEngine.diagnose(log, context.copy(exitCode = 0)).any { it.ruleId == finding.ruleId })
        }
        assertFalse(CrashDoctorEngine.diagnose("dxgi_factory_CreateSwapChainForHwnd", context)
            .any { it.ruleId == "dxgi-dxvk-mismatch" })
    }

    @Test
    fun diagnosesZinkDeviceLossButNotVulkanLossWithoutZink() {
        val context = crash()
        for (log in listOf("ZINK: vkQueueSubmit failed", "zink_screen_check_last_finished", "Mesa Zink\nVK_ERROR_DEVICE_LOST")) {
            val finding = CrashDoctorEngine.diagnose(log, context).single { it.ruleId == "zink-device-lost" }
            assertEquals(DiagnosisSeverity.HIGH, finding.severity)
            assertEquals(RepairActionType.EXPORT_DIAGNOSTIC_BUNDLE, finding.actionType)
            assertTrue(finding.explanationZh.contains("诊断包"))
            assertFalse(CrashDoctorEngine.diagnose(log, context.copy(exitCode = 0)).any { it.ruleId == finding.ruleId })
            assertTrue(CrashDoctorEngine.diagnose(log, context.copy(terminatedByUser = true)).isEmpty())
        }
        assertFalse(CrashDoctorEngine.diagnose("Vulkan: VK_ERROR_DEVICE_LOST", context).any { it.ruleId == "zink-device-lost" })
    }

    @Test
    fun derivesMeaningfulTitleForGenericSubfoldersAndDeprioritizesTools() {
        val work = temp.resolve("暮光之馆/本篇").toFile()
        val ai6 = fixture(work, "AI6WIN.exe")
        val ai6Cn = fixture(work, "AI6WIN_CN.exe")
        val menu = fixture(work, "MENU.EXE")
        val regTool = fixture(work, "注册表修复工具.exe")
        val cfg3d = fixture(work, "3DCONFIG.exe")
        assertEquals("暮光之馆 · 本篇", GameDirectoryScanner.deriveDisplayTitle(work, ai6Cn))
        val underDownload = temp.resolve("Download/本篇").toFile().apply { mkdirs() }
        assertEquals("本篇", GameDirectoryScanner.deriveDisplayTitle(underDownload))
        val discSub = temp.resolve("WinterTale/Disc1").toFile().apply { mkdirs() }
        assertEquals("WinterTale · Disc1", GameDirectoryScanner.deriveDisplayTitle(discSub))

        val primary = GameDirectoryScanner.discoverPrimaryExecutables(work)
        assertEquals(listOf(ai6, ai6Cn, menu, regTool), primary)
        assertFalse(cfg3d in primary)
        assertEquals("注册表工具", GameDirectoryScanner.classifyExecutableLabel(regTool, work))
        assertEquals("启动菜单", GameDirectoryScanner.classifyExecutableLabel(menu, work))
        assertEquals("配置工具", GameDirectoryScanner.classifyExecutableLabel(cfg3d, work))
        assertEquals("注册表修复工具.exe", GameDirectoryScanner.findRegistryHelperName(work))

        val chnWork = temp.resolve("冬日物语").toFile()
        val chnExe = fixture(chnWork, "WinterStoryChn.exe")
        val mojibakeCfg = fixture(chnWork, "僄儞僕儞愝掕.exe")
        fixture(chnWork, "data.xp3")
        assertEquals(listOf(chnExe), GameDirectoryScanner.discoverPrimaryExecutables(chnWork))
        assertEquals("汉化版", GameDirectoryScanner.classifyExecutableLabel(chnExe, chnWork))
        assertEquals("配置工具", GameDirectoryScanner.classifyExecutableLabel(mojibakeCfg, chnWork))
        assertEquals(GameLocale.ZH_CN, GameDirectoryScanner.inspectGame(chnWork, chnExe).recommendedPreset.recommendedLocale)

        // Nested launcher must still outrank root-level menu and registry helpers, and plain .reg files are never recommended as launchable helpers.
        val nestedWork = temp.resolve("NestedWork").toFile()
        val nestedLauncher = fixture(nestedWork, "bin/StoryLauncher.exe")
        val rootMenu = fixture(nestedWork, "MENU.EXE")
        val rootRegFix = fixture(nestedWork, "RegFix.exe")
        assertEquals(listOf(nestedLauncher, rootMenu, rootRegFix), GameDirectoryScanner.discoverPrimaryExecutables(nestedWork))
        assertEquals("RegFix.exe", GameDirectoryScanner.findRegistryHelperName(nestedLauncher.parentFile, nestedWork))

        val regFileOnly = temp.resolve("RegFileOnly").toFile()
        fixture(regFileOnly, "backup.reg")
        assertNull(GameDirectoryScanner.findRegistryHelperName(regFileOnly))
    }

    private fun fixture(dir: File, path: String) = File(dir, path).apply { parentFile.mkdirs(); writeText("fixture") }

    private fun crash() = CrashContext(1, 2500, GameLocale.JA_JP, WineRuntimeMode.WOW64_BOX64,
        RendererBackend.DXVK_MODERN, videoSafeMode = false)
}
