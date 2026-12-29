package io.github.caqingtgas.shioribox.core

import io.github.caqingtgas.shioribox.core.dll.HookDllScanner
import io.github.caqingtgas.shioribox.core.engine.AdrenoPresetRouter
import io.github.caqingtgas.shioribox.core.engine.EngineFingerprinter
import io.github.caqingtgas.shioribox.core.engine.GameDirectoryScanner
import io.github.caqingtgas.shioribox.core.model.*
import java.io.File
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class EngineAndDllTest {
    @TempDir lateinit var temp: Path
    private val unknown = PeInspectionResult(false)
    private val x86 = PeInspectionResult(true, PeArchitecture.X86_32)
    private val x64 = PeInspectionResult(true, PeArchitecture.X86_64)
    private val arm64 = PeInspectionResult(true, PeArchitecture.ARM64)

    @Test
    fun discoversLocalizedGameDirectoryAndOnlyOverridesExpectedDlls() {
        val game = temp.resolve("物語").toFile().apply { mkdir() }
        fun file(relative: String) = File(game, relative).apply { parentFile.mkdirs(); writeText("fixture") }
        file("setup.EXE")
        file("unins000.exe")
        file("vcredist_64.exe")
        file("UnityCrashHandler64.exe")
        val main = file("物語.exe")
        file("COVER.PnG")
        file("Folder.jpg")
        file("Data/Save/slot.sav")
        listOf("VERSION.DLL", "WinMM.dll", "d3d9.dll", "kernel32.DLL", "game-lib.dll").forEach { file(it) }

        assertEquals(main, GameDirectoryScanner.discoverExecutables(game).first())
        val report = GameDirectoryScanner.inspectGame(game, main)
        assertEquals("COVER.PnG", report.detectedCoverRelativePath)
        assertEquals(listOf("Data/Save"), report.detectedSaveSubdirs)
        assertTrue(report.hookDlls.single { it.dllBaseName == "kernel32" }.blockedAsCoreSystem)
        assertFalse(report.hookDlls.single { it.dllBaseName == "game-lib" }.safeToAutoOverride)
        assertTrue(HookDllScanner.SAFE_PROXY_WHITELIST.size >= 25)
        assertEquals(
            "quartz=b;version=n,b;winmm=n,b",
            HookDllScanner.buildWineDllOverrides(report.hookDlls, setOf("D3D9.DLL"), mapOf(
                "quartz" to "b", "KERNEL32.dll" to "n", "d3d9" to "n", "invalid;" to "n", "x" to "n;kernel32=n"
            ))
        )
    }

    @Test
    fun identifiesEverySupportedEngineFromRealDirectorySignatures() {
        val fixtures = linkedMapOf(
            "kirikiri" to listOf("data.XP3"),
            "kirikiri-z" to listOf("krkrz.exe", "data.xp3"),
            "artemis" to listOf("Root.pfs"),
            "bgi" to listOf("data.arc", "sysgrp.arc"),
            "siglus" to listOf("Scene.pck", "Gameexe.dat"),
            "catsystem2" to listOf("cs2conf.dll", "scene.int"),
            "qlie" to listOf("qlie.exe", "data0.pack"),
            "yu-ris" to listOf("pac/game.ypf"),
            "reallive" to listOf("SEEN.TXT", "Gameexe.ini"),
            "avg32" to listOf("AVG3217.EXE", "SEEN.TXT"),
            "advhd" to listOf("Rio.arc", "Chip.arc"),
            "ai6win" to listOf("AI6WIN.exe", "mes.arc", "ev08a.VSD"),
            "majiro" to listOf("Majiro.exe", "data00.arc"),
            "softpal" to listOf("Script.src", "archive.dat"),
            "cmvs" to listOf("script.cpz"),
            "fvp" to listOf("scenario.hcb"),
            "system3" to listOf("GameA.ald"),
            "system4" to listOf("System40.ini"),
            "systemnnn" to listOf("spt/sys.spt"),
            "nscripter" to listOf("nscript.dat", "arc.nsa"),
            "onscripter" to listOf("onscripter-en.exe", "arc.nsa"),
            "unity" to listOf("UnityPlayer.dll"),
            "rpg-maker-mv" to listOf("nw.dll", "www/js/app.js"),
            "rpg-maker-mz" to listOf("nw.dll", "www/js/rmmz_core.js"),
            "rpg-maker-rgss" to listOf("System/RGSS301.dll"),
            "rpg-maker-200x" to listOf("RPG_RT.ldb"),
            "renpy" to listOf("RenPy/__init__.py"),
            "tyrano" to listOf("tyrano/tyrano.js"),
            "unreal" to listOf("Engine/Binaries/tool.exe"),
            "wolf-rpg" to listOf("Data/BasicData/Game.dat")
        )
        assertEquals(fixtures.keys, EngineFingerprinter.listSupportedEngineIds().toSet())
        assertTrue(fixtures.size >= 24)
        for ((engine, paths) in fixtures) {
            val root = temp.resolve(engine).toFile().apply { mkdir() }
            paths.forEach { File(root, it).apply { parentFile.mkdirs(); writeText("") } }
            val found = EngineFingerprinter.identify(root, unknown)
            assertEquals(engine, found.engineId, "$engine: $found")
            assertTrue(found.matchedSignals.isNotEmpty())
        }
        assertEquals("generic-win32", EngineFingerprinter.identify(temp.resolve("blank").toFile(), unknown).engineId)
        assertEquals("unity", EngineFingerprinter.identify(temp.resolve("blank").toFile(), x64.copy(importedDlls = listOf("UnityPlayer.DLL"))).engineId)
    }

    @Test
    fun routesByAdrenoGenerationAndPeArchitecture() {
        val unity = EngineMatch("unity", "Unity", 98, emptyList())
        val generic = EngineMatch("generic-win32", "", 0, emptyList())
        for (model in listOf("710", "720", "732")) {
            val gpu = "Qualcomm Adreno (TM) $model"
            assertEquals(AdrenoGeneration.ADRENO_710_720_732, AdrenoPresetRouter.detectAdrenoGeneration(gpu))
            val preset = AdrenoPresetRouter.recommendPreset(unity, x64, gpu)
            assertEquals(RendererBackend.DXVK_MODERN, preset.renderer)
            assertEquals(VulkanDriverMode.SYSTEM, preset.vulkanDriver)
            assertEquals(WineRuntimeMode.ARM64EC_FEX, preset.wineRuntime)
            assertTrue(preset.virtualDesktop)
        }
        val older = AdrenoPresetRouter.recommendPreset(unity, x64, "Adreno(TM) 650")
        assertEquals(RendererBackend.DXVK_SAREK, older.renderer)
        assertEquals(VulkanDriverMode.TURNIP, older.vulkanDriver)
        assertTrue(older.virtualDesktop)
        assertEquals(AdrenoGeneration.ADRENO_7XX_TURNIP, AdrenoPresetRouter.detectAdrenoGeneration("Adreno™ 740"))
        assertEquals(AdrenoGeneration.ADRENO_8XX, AdrenoPresetRouter.detectAdrenoGeneration("Adreno-830"))
        assertEquals(RendererBackend.DXVK_MODERN, AdrenoPresetRouter.recommendPreset(unity, x64, "Adreno (TM) 830").renderer)
        assertEquals(AdrenoGeneration.OTHER_GPU, AdrenoPresetRouter.detectAdrenoGeneration("Mali 740"))
        assertEquals(AdrenoGeneration.OTHER_GPU, AdrenoPresetRouter.detectAdrenoGeneration("Adreno 7100"))
        val draw = AdrenoPresetRouter.recommendPreset(generic, x86.copy(usesDirectDraw = true), "Adreno 740")
        assertEquals(RendererBackend.CNC_DDRAW, draw.renderer)
        assertEquals(WineRuntimeMode.ARM64EC_FEX, draw.wineRuntime)
        assertFalse(draw.virtualDesktop)
        val generic32 = AdrenoPresetRouter.recommendPreset(generic, x86, "Adreno 740")
        assertEquals(RendererBackend.WINED3D, generic32.renderer)
        assertEquals(WineRuntimeMode.ARM64EC_FEX, generic32.wineRuntime)
        assertFalse(generic32.virtualDesktop)
        val unity32 = AdrenoPresetRouter.recommendPreset(unity, x86.copy(usesDirect3d9 = true), "Adreno 740")
        assertEquals(RendererBackend.DXVK_SAREK, unity32.renderer)
        assertEquals(WineRuntimeMode.ARM64EC_FEX, unity32.wineRuntime)
        assertTrue(unity32.virtualDesktop)

        // SystemNNN uses a windowed 32-bit surface even with a DirectDraw import.
        val systemNnnDir = temp.resolve("sysnnn-native").toFile().apply {
            mkdir()
            File(this, "spt/sys.spt").apply { parentFile.mkdirs(); writeText("") }
        }
        val systemNnnMatch = EngineFingerprinter.identify(systemNnnDir, x86, hotfixRules = null)
        assertEquals("systemnnn", systemNnnMatch.engineId)
        assertEquals(RendererBackend.WINED3D, systemNnnMatch.preferredRenderer)
        assertEquals(
            RendererBackend.WINED3D,
            AdrenoPresetRouter.recommendPreset(systemNnnMatch, x86, "Adreno (TM) 740", hotfixRules = null).renderer,
        )
        val draw32 = x86.copy(usesDirectDraw = true)
        fun systemRenderer(pe: PeInspectionResult) =
            AdrenoPresetRouter.recommendPreset(systemNnnMatch, pe, "Adreno 740", hotfixRules = null).renderer
        assertEquals(RendererBackend.WINED3D, systemRenderer(draw32))
        assertEquals(RendererBackend.DXVK_SAREK, systemRenderer(draw32.copy(usesDirect3d9 = true)))
        assertEquals(RendererBackend.DXVK_MODERN, systemRenderer(draw32.copy(usesDirect3d11 = true)))

        // Pure 32-bit D3D9 uses Sarek independently of the Vulkan driver selection.
        val d3d9Game = x86.copy(usesDirect3d9 = true, requiresD3dx9 = true)
        assertEquals(RendererBackend.DXVK_SAREK, AdrenoPresetRouter.recommendPreset(generic, d3d9Game, "Adreno (TM) 735").renderer)
        assertEquals(RendererBackend.DXVK_SAREK, AdrenoPresetRouter.recommendPreset(generic, d3d9Game, "Adreno (TM) 830").renderer)
        assertEquals(RendererBackend.DXVK_SAREK, AdrenoPresetRouter.recommendPreset(generic, d3d9Game, "Adreno(TM) 650").renderer)
        val other = AdrenoPresetRouter.recommendPreset(generic, d3d9Game, "Mali-G715")
        assertEquals(RendererBackend.DXVK_SAREK, other.renderer)
        assertEquals(VulkanDriverMode.SYSTEM, other.vulkanDriver)
        assertEquals(RendererBackend.DXVK_MODERN, AdrenoPresetRouter.recommendPreset(generic, x86.copy(usesDirect3d11 = true), "Adreno 740").renderer)
        assertEquals(RendererBackend.DXVK_SAREK, AdrenoPresetRouter.recommendPreset(generic, x86.copy(requiresD3dx9 = true), "Adreno 740").renderer)
        assertEquals(
            RendererBackend.DXVK_SAREK,
            AdrenoPresetRouter.recommendPreset(generic, x86.copy(usesDirectDraw = true, usesDirect3d9 = true), "Adreno 740").renderer,
        )

        val ai6win = EngineMatch("ai6win", "AI6WIN / elf", 96, listOf("ai6win.exe"))
        val packed32 = PeInspectionResult(isValidPe = false, architecture = PeArchitecture.X86_32)
        assertEquals(RendererBackend.DXVK_SAREK, AdrenoPresetRouter.recommendPreset(ai6win, packed32, "Adreno (TM) 735").renderer)
        assertEquals(RendererBackend.DXVK_SAREK, AdrenoPresetRouter.recommendPreset(ai6win, packed32, "Adreno 650").renderer)
        assertEquals(RendererBackend.WINED3D, AdrenoPresetRouter.recommendPreset(ai6win, packed32, "Mali-G78").renderer)

        // Chromium / NW.js engines always stay on WineD3D (software compositor) even if importing D3D DLLs.
        for (chromiumId in listOf("tyrano", "rpg-maker-mv", "rpg-maker-mz")) {
            val chromium = EngineMatch(chromiumId, chromiumId, 95, emptyList())
            assertEquals(
                RendererBackend.WINED3D,
                AdrenoPresetRouter.recommendPreset(chromium, x86.copy(usesDirect3d9 = true, usesDirect3d11 = true), "Adreno 740").renderer,
                chromiumId,
            )
        }

        // Registry helper inside an ai6win directory must remain on WINED3D even when packed/unparseable,
        // while a valid parseable packed PE32 ai6win binary with no static D3D imports routes to DXVK_SAREK.
        val ai6Dir = temp.resolve("ai6-sample").toFile().apply { mkdir() }
        val packedMain = File(ai6Dir, "AI6WIN.exe").apply { writeBytes(buildMinimalPe32WithSection("UPX0")) }
        val regHelper = File(ai6Dir, "regfix.exe").apply { writeBytes(buildMinimalPe32WithSection(".enigma1")) }
        val inspectedPacked = io.github.caqingtgas.shioribox.core.pe.PeInspector.inspect(packedMain)
        assertTrue(inspectedPacked.isValidPe)
        assertTrue(inspectedPacked.isPacked)
        assertFalse(inspectedPacked.usesDirect3d9)
        assertEquals(
            RendererBackend.WINED3D,
            GameDirectoryScanner.inspectGame(ai6Dir, regHelper, "Adreno (TM) 740").recommendedPreset.renderer,
        )
        assertEquals(
            RendererBackend.DXVK_SAREK,
            GameDirectoryScanner.inspectGame(ai6Dir, packedMain, "Adreno (TM) 740").recommendedPreset.renderer,
        )
        assertEquals(
            RendererBackend.DXVK_SAREK,
            GameDirectoryScanner.inspectGame(ai6Dir, packedMain, "Adreno (TM) 650").recommendedPreset.renderer,
        )
        assertEquals(
            RendererBackend.WINED3D,
            GameDirectoryScanner.inspectGame(ai6Dir, packedMain, "Mali-G715").recommendedPreset.renderer,
        )
        // Packed ai6win PE that explicitly imports ddraw.dll without D3D9 keeps CNC_DDRAW.
        assertEquals(
            RendererBackend.CNC_DDRAW,
            AdrenoPresetRouter.recommendPreset(ai6win, x86.copy(isPacked = true, usesDirectDraw = true), "Adreno 740").renderer,
        )

        val arm64Generic = AdrenoPresetRouter.recommendPreset(generic, arm64, "Adreno 740")
        assertEquals(WineRuntimeMode.ARM64EC_FEX, arm64Generic.wineRuntime)
        assertTrue(arm64Generic.virtualDesktop)
    }

    @Test
    fun classicPe32DefaultsFollowInstalledStacksIndependentlyOfVirtualDesktop() {
        val chromium = setOf("tyrano", "rpg-maker-mv", "rpg-maker-mz", "electron-asar")
        for (id in EngineFingerprinter.listSupportedEngineIds() + listOf("generic-win32", "electron-asar")) {
            val engine = EngineMatch(id, id, 100, emptyList())
            for (ready in listOf(true, false)) {
                val preset = AdrenoPresetRouter.recommendPreset(
                    engine, x86.copy(usesDirectDraw = true), null, hotfixRules = null, arm64EcReady = ready,
                )
                val expected = if (ready && id !in chromium) WineRuntimeMode.ARM64EC_FEX else WineRuntimeMode.WOW64_BOX64
                assertEquals(expected, preset.wineRuntime, "$id ready=$ready")
                assertEquals(id == "unity", preset.virtualDesktop, id)
                if (id in chromium) assertEquals(RendererBackend.WINED3D, preset.renderer, id)
            }
        }
    }

    @Test
    fun classicX64AndUnidentifiedAi6winFollowStackAvailabilityWithoutVirtualDesktop() {
        val cases = listOf("cmvs", "kirikiri-z", "artemis", "renpy", "generic-win32").map { it to x64 } +
            listOf("ai6win" to unknown, "ai6win" to unknown.copy(isPacked = true))
        for ((id, pe) in cases) {
            val engine = EngineMatch(id, id, 100, emptyList())
            for (ready in listOf(true, false)) {
                val preset = AdrenoPresetRouter.recommendPreset(engine, pe, null, hotfixRules = null, arm64EcReady = ready)
                val case = "$id ${pe.architecture} packed=${pe.isPacked} ready=$ready"
                assertEquals(if (ready) WineRuntimeMode.ARM64EC_FEX else WineRuntimeMode.WOW64_BOX64, preset.wineRuntime, case)
                assertFalse(preset.virtualDesktop, case)
            }
        }
    }

    @Test
    fun modernX64AndArm64KeepTheirArchitectureDefaultsWithOnlyWow64Installed() {
        for ((id, pe) in listOf("unity" to x64, "unreal" to x64, "generic-win32" to arm64)) {
            val preset = AdrenoPresetRouter.recommendPreset(
                EngineMatch(id, id, 100, emptyList()), pe, null, hotfixRules = null, arm64EcReady = false,
            )
            assertEquals(WineRuntimeMode.ARM64EC_FEX, preset.wineRuntime, id)
            assertTrue(preset.virtualDesktop, id)
        }
    }

    @Test
    fun directoryMarkersKeepChromiumFallbackOnWow64AndWineD3d() {
        for (marker in listOf("chrome_elf.dll", "bin/NW.DLL", "electron.asar", "resources/app.asar")) {
            val root = temp.resolve(marker.substringAfterLast('/')).toFile().apply { mkdir() }
            val exe = File(root, "bin/game.exe").apply {
                parentFile.mkdirs()
                writeBytes(buildSyntheticPe32WithImports(listOf("D3D9.dll")))
            }
            File(root, marker).apply { parentFile.mkdirs(); writeText("fixture") }
            val preset = GameDirectoryScanner.inspectGame(root, exe, "Adreno 740").recommendedPreset
            assertEquals(LaunchTrack.WINDOWS_WINE, preset.launchTrack, marker)
            assertEquals(WineRuntimeMode.WOW64_BOX64, preset.wineRuntime, marker)
            assertEquals(RendererBackend.WINED3D, preset.renderer, marker)
        }
    }

    @Test
    fun auxiliaryNamesNeedNoFileAndDoNotInheritUnityDesktop() {
        val names = listOf("reg_fix.EXE", "注册表工具.exe", "Config.exe", "環境設定.exe", "配置工具.exe")
        for (name in names) assertTrue(GameDirectoryScanner.isAuxiliaryTool(File("bin", name)), name)
        for (name in listOf("config.dll", "regfix.txt", "game.exe", "menu.exe", "index.html")) {
            assertFalse(GameDirectoryScanner.isAuxiliaryTool(File(name)), name)
        }
        val root = temp.toFile()
        File(root, "UnityPlayer.dll").writeText("fixture")
        for (name in names) {
            val exe = File(root, name).apply { writeBytes(buildMinimalPe32WithSection(".text")) }
            assertFalse(GameDirectoryScanner.inspectGame(root, exe).recommendedPreset.virtualDesktop, name)
        }
    }

    @Test
    fun crossProcessLauncherRoutesToArm64EcWithoutForcingVirtualDesktop() {
        // 1. Generic 32-bit psapi.dll non-graphics launcher + sibling 32-bit game exe + companion dll.
        val dir1 = temp.resolve("cross-proc-psapi").toFile().apply { mkdir() }
        val launcher1 = File(dir1, "loader_cn.exe").apply {
            writeBytes(buildSyntheticPe32WithImports(listOf("KERNEL32.dll", "PSAPI.DLL")))
        }
        val mainExe1 = File(dir1, "sample.exe").apply {
            writeBytes(buildSyntheticPe32WithImports(listOf("KERNEL32.dll", "DDRAW.dll")))
        }
        File(dir1, "hook_mod.dll").writeBytes(ByteArray(32))
        File(dir1, "spt").apply { mkdir() }
        File(dir1, "spt/sys.spt").writeBytes(ByteArray(16))

        assertTrue(GameDirectoryScanner.isCrossProcessLauncher(launcher1, dir1))
        assertFalse(GameDirectoryScanner.isCrossProcessLauncher(mainExe1, dir1))

        val launcherReport = GameDirectoryScanner.inspectGame(dir1, launcher1, "Adreno (TM) 735")
        assertEquals(WineRuntimeMode.ARM64EC_FEX, launcherReport.recommendedPreset.wineRuntime)
        assertEquals(RendererBackend.WINED3D, launcherReport.recommendedPreset.renderer)
        assertTrue(launcherReport.recommendedPreset.notesZh.any { "跨进程启动器" in it })
        assertFalse(launcherReport.recommendedPreset.virtualDesktop)

        val mainReport = GameDirectoryScanner.inspectGame(dir1, mainExe1, "Adreno (TM) 735")
        assertTrue(mainReport.pe.usesDirectDraw)
        assertEquals(WineRuntimeMode.ARM64EC_FEX, mainReport.recommendedPreset.wineRuntime)
        assertEquals(RendererBackend.WINED3D, mainReport.recommendedPreset.renderer)
        assertFalse(mainReport.recommendedPreset.virtualDesktop)
        val wowOnly = GameDirectoryScanner.inspectGame(dir1, launcher1, arm64EcReady = false).recommendedPreset
        assertEquals(WineRuntimeMode.ARM64EC_FEX, wowOnly.wineRuntime)
        assertTrue(wowOnly.notesZh.any { "跨进程启动器" in it && "自动回退" in it })
        assertEquals(
            WineRuntimeMode.WOW64_BOX64,
            GameDirectoryScanner.inspectGame(dir1, mainExe1, arm64EcReady = false).recommendedPreset.wineRuntime,
        )

        // 2. Small (< 512 KiB) non-graphics launcher without psapi.dll also matches.
        val dir2 = temp.resolve("cross-proc-small").toFile().apply { mkdir() }
        val smallLauncher = File(dir2, "start_patch.exe").apply {
            writeBytes(buildSyntheticPe32WithImports(listOf("KERNEL32.dll", "USER32.dll")))
        }
        File(dir2, "game.exe").apply {
            writeBytes(buildSyntheticPe32WithImports(listOf("KERNEL32.dll", "D3D9.dll")))
        }
        File(dir2, "patch.dll").writeBytes(ByteArray(16))
        assertTrue(GameDirectoryScanner.isCrossProcessLauncher(smallLauncher, dir2))
        val smallReport = GameDirectoryScanner.inspectGame(dir2, smallLauncher, "Adreno (TM) 735")
        assertEquals(WineRuntimeMode.ARM64EC_FEX, smallReport.recommendedPreset.wineRuntime)
        assertFalse(smallReport.recommendedPreset.virtualDesktop)

        // 3. Negative cases: registry helper, graphics-importing exe, missing companion dll, missing 32-bit sibling.
        val regTool = File(dir1, "regfix.exe").apply {
            writeBytes(buildSyntheticPe32WithImports(listOf("KERNEL32.dll", "PSAPI.DLL")))
        }
        assertFalse(GameDirectoryScanner.isCrossProcessLauncher(regTool, dir1))
        val glExe = File(dir1, "game_gl.exe").apply {
            writeBytes(buildSyntheticPe32WithImports(listOf("KERNEL32.dll", "OPENGL32.dll")))
        }
        assertFalse(GameDirectoryScanner.isCrossProcessLauncher(glExe, dir1))

        val dirNoDll = temp.resolve("cross-proc-nodll").toFile().apply { mkdir() }
        val noDllLauncher = File(dirNoDll, "boot.exe").apply {
            writeBytes(buildSyntheticPe32WithImports(listOf("KERNEL32.dll", "PSAPI.DLL")))
        }
        File(dirNoDll, "sibling.exe").apply {
            writeBytes(buildSyntheticPe32WithImports(listOf("KERNEL32.dll")))
        }
        assertFalse(GameDirectoryScanner.isCrossProcessLauncher(noDllLauncher, dirNoDll))

        // 4. Auxiliary tools (config/uninstall/menu) are excluded both as candidate and as sibling.
        val dirAuxOnly = temp.resolve("cross-proc-aux-only").toFile().apply { mkdir() }
        val smallGdiGame = File(dirAuxOnly, "novel.exe").apply {
            writeBytes(buildSyntheticPe32WithImports(listOf("KERNEL32.dll", "USER32.dll", "GDI32.dll")))
        }
        val configTool = File(dirAuxOnly, "config.exe").apply {
            writeBytes(buildSyntheticPe32WithImports(listOf("KERNEL32.dll", "USER32.dll")))
        }
        File(dirAuxOnly, "helper.dll").writeBytes(ByteArray(16))
        assertFalse(GameDirectoryScanner.isCrossProcessLauncher(smallGdiGame, dirAuxOnly))
        assertFalse(GameDirectoryScanner.isCrossProcessLauncher(configTool, dirAuxOnly))
    }

    @Test
    fun localizedLauncherRequiresALargerMatchingPe32SiblingInItsOwnDirectory() {
        val dir = temp.toFile()
        val pe = buildSyntheticPe32WithImports(listOf("kernel32.dll", "user32.dll"))
        val launcher = File(dir, "novel_cn.exe").apply { writeBytes(pe) }
        val main = File(dir, "Novel.EXE").apply { writeBytes(pe.copyOf(pe.size + 1)) }
        File(dir, "support.dll").writeText("fixture")
        assertTrue(GameDirectoryScanner.isCrossProcessLauncher(launcher, dir))
        assertEquals(WineRuntimeMode.ARM64EC_FEX, GameDirectoryScanner.inspectGame(dir, launcher).recommendedPreset.wineRuntime)
        assertFalse(GameDirectoryScanner.isCrossProcessLauncher(main, dir))

        val standalone = File(dir, "engine_cn.exe").apply { writeBytes(pe) }
        File(dir, "other/engine.exe").apply { parentFile.mkdirs(); writeBytes(pe.copyOf(pe.size + 1)) }
        assertFalse(GameDirectoryScanner.isCrossProcessLauncher(standalone, dir))
        assertEquals(
            WineRuntimeMode.WOW64_BOX64,
            GameDirectoryScanner.inspectGame(dir, standalone, arm64EcReady = false).recommendedPreset.wineRuntime,
        )
        main.writeBytes(pe)
        assertFalse(GameDirectoryScanner.isCrossProcessLauncher(launcher, dir))
        main.writeBytes(ByteArray(pe.size + 1))
        assertFalse(GameDirectoryScanner.isCrossProcessLauncher(launcher, dir))
    }

    @Test
    fun weakFileExtensionsDoNotSelectEnginesAlone() {
        val game = temp.toFile()
        for (weak in listOf("scene.int", "data.pack", "archive.dat")) {
            File(game, weak).writeText("data")
            val result = EngineFingerprinter.identify(game, unknown)
            assertEquals("generic-win32", result.engineId)
            assertTrue(result.confidence < 50 && weak in result.matchedSignals)
        }
        File(game, "cs2.exe").writeText("data")
        assertTrue("scene.int" in EngineFingerprinter.identify(game, unknown).matchedSignals)
    }

    @Test
    fun scansOnlyTwoLaunchLevelsAndKeepsStableOrder() {
        val game = temp.toFile()
        val paths = listOf("原版/Game.exe", "汉化版/Game.exe", "jp/Game.exe", "Disc1/patch/Game.exe", "chs/Game.exe")
        for (name in paths + listOf("Disc1/chs/bin/Game.exe", "unrelated/Game.exe")) {
            File(game, name).apply { parentFile.mkdirs(); writeText("fixture") }
        }
        assertEquals(paths.sortedBy { it.lowercase() }, GameDirectoryScanner.discoverExecutables(game)
            .map { it.relativeTo(game).invariantSeparatorsPath })
    }

    @Test
    fun rejectsSmallNonLauncherAndSiblingWithKnownArchitectureButInvalidSections() {
        val game = temp.toFile()
        val exe = File(game, "story.exe")
        val sibling = File(game, "game.exe")
        File(game, "audio.dll").writeText("fixture")
        exe.writeBytes(buildSyntheticPe32WithImports(listOf("user32.dll")))
        sibling.writeBytes(buildSyntheticPe32WithImports(listOf("d3d9.dll")))
        assertFalse(GameDirectoryScanner.isCrossProcessLauncher(exe, game))
        exe.writeBytes(buildSyntheticPe32WithImports(listOf("psapi.dll")))
        assertTrue(GameDirectoryScanner.isCrossProcessLauncher(exe, game))
        sibling.writeBytes(sibling.readBytes().copyOf(sibling.length().toInt() - 1))
        assertFalse(GameDirectoryScanner.isCrossProcessLauncher(exe, game))
    }

    @Test
    fun checksProxyArchitectureAndRestrictsSingleDisableModeToManagedHelpers() {
        val game = temp.toFile()
        File(game, "version.dll").writeBytes(buildSyntheticPe32WithImports(listOf("user32.dll")))
        val candidate = HookDllScanner.scanDirectory(game, PeArchitecture.X86_64).single()
        assertEquals(PeArchitecture.X86_32, candidate.peArchitecture)
        assertFalse(candidate.safeToAutoOverride)
        assertTrue(HookDllScanner.scanDirectory(game, PeArchitecture.X86_32).single().safeToAutoOverride)
        File(game, "winmm.dll").writeText("unknown")
        assertFalse(HookDllScanner.scanDirectory(game, PeArchitecture.X86_32)
            .single { it.dllBaseName == "winmm" }.safeToAutoOverride)
        assertEquals("tabtip.exe=d;winedbg.exe=d", HookDllScanner.buildWineDllOverrides(
            listOf(candidate), extraOverrides = mapOf(
                "winedbg.exe" to "D", "d3d9" to "d", "kernel32" to "d", "*winedbg.exe" to "d",
                "fake.exe" to "d", "conhost.exe.dll" to "d", "TabTip.exe" to "d",
            ),
        ))
    }

    private fun buildSyntheticPe32WithImports(imports: List<String>): ByteArray {
        val bytes = ByteArray(0xa00)
        val b = java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        val pe = 0x80
        val optional = pe + 24
        val optionalSize = 0xe0
        val dirs = optional + 96
        val section = optional + optionalSize
        fun ascii(offset: Int, value: String) = value.toByteArray(Charsets.US_ASCII).copyInto(bytes, offset)
        b.putShort(0, 0x5a4d.toShort())
        b.putInt(0x3c, pe)
        b.putInt(pe, 0x4550)
        b.putShort(pe + 4, 0x014c.toShort())
        b.putShort(pe + 6, 2)
        b.putShort(pe + 20, optionalSize.toShort())
        b.putShort(pe + 22, 0x0002.toShort())
        b.putShort(optional, 0x010b.toShort())
        b.putInt(optional + 16, 0x2000)
        b.putInt(optional + 20, 0x2000)
        b.putInt(optional + 24, 0x1000)
        b.putInt(optional + 28, 0x400000)
        b.putInt(optional + 32, 0x1000)
        b.putInt(optional + 36, 0x200)
        b.putInt(optional + 56, 0x3000)
        b.putInt(optional + 60, 0x200)
        b.putShort(optional + 68, 2)
        b.putInt(dirs - 4, 16)
        ascii(section, ".idata")
        b.putInt(section + 8, 0x500)
        b.putInt(section + 12, 0x1000)
        b.putInt(section + 16, 0x400)
        b.putInt(section + 20, 0x200)
        b.putInt(section + 36, 0x40000040)
        ascii(section + 40, ".text")
        b.putInt(section + 48, 0x400)
        b.putInt(section + 52, 0x2000)
        b.putInt(section + 56, 0x400)
        b.putInt(section + 60, 0x600)
        b.putInt(section + 76, 0x60000020)
        bytes[0x600] = 0xc3.toByte()
        if (imports.isNotEmpty()) {
            b.putInt(dirs + 8, 0x1000)
            b.putInt(dirs + 12, (imports.size + 1) * 20)
            var names = 0x200
            imports.forEachIndexed { i, name ->
                val p = 0x200 + i * 20
                val thunk = 0x100 + i * 0x20
                b.putInt(p, 0x1000 + thunk)
                b.putInt(p + 12, 0x1000 + names)
                b.putInt(p + 16, 0x1000 + thunk + 0x10)
                val hintName = 0x1300 + i * 0x10
                b.putInt(0x200 + thunk, hintName)
                b.putInt(0x210 + thunk, hintName)
                ascii(0x200 + names, name)
                ascii(0x200 + hintName - 0x1000 + 2, "Sample")
                names += name.length + 1
            }
        }
        return bytes
    }

    private fun buildMinimalPe32WithSection(sectionName: String): ByteArray {
        val buf = java.nio.ByteBuffer.allocate(0x400).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        buf.putShort(0, 0x5a4d) // MZ
        buf.putInt(0x3c, 0x80) // e_lfanew
        buf.putInt(0x80, 0x00004550) // PE\0\0
        buf.putShort(0x84, 0x014c) // IMAGE_FILE_MACHINE_I386
        buf.putShort(0x86, 1) // NumberOfSections
        buf.putShort(0x94, 224) // SizeOfOptionalHeader (PE32)
        buf.putShort(0x98, 0x010b) // PE32 magic
        buf.putInt(0x98 + 60, 0x200) // SizeOfHeaders
        buf.putInt(0x98 + 92, 16) // NumberOfRvaAndSizes
        val secOff = 0x80 + 24 + 224
        val nameBytes = sectionName.toByteArray(Charsets.US_ASCII)
        for (i in 0 until minOf(8, nameBytes.size)) {
            buf.put(secOff + i, nameBytes[i])
        }
        buf.putInt(secOff + 8, 0x100) // VirtualSize
        buf.putInt(secOff + 12, 0x1000) // VirtualAddress
        buf.putInt(secOff + 16, 0x200) // SizeOfRawData
        buf.putInt(secOff + 20, 0x200) // PointerToRawData
        return buf.array()
    }
}
