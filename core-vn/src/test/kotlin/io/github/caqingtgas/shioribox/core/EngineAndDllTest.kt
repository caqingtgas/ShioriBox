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
            "catsystem2" to listOf("scene.int"),
            "qlie" to listOf("data0.pack"),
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
        assertEquals(WineRuntimeMode.WOW64_BOX64, draw.wineRuntime)
        assertFalse(draw.virtualDesktop)
        val generic32 = AdrenoPresetRouter.recommendPreset(generic, x86, "Adreno 740")
        assertEquals(WineRuntimeMode.WOW64_BOX64, generic32.wineRuntime)
        assertFalse(generic32.virtualDesktop)
        val unity32 = AdrenoPresetRouter.recommendPreset(unity, x86.copy(usesDirect3d9 = true), "Adreno 740")
        assertEquals(RendererBackend.WINED3D, unity32.renderer)
        assertEquals(WineRuntimeMode.WOW64_BOX64, unity32.wineRuntime)
        assertTrue(unity32.virtualDesktop)
        val arm64Generic = AdrenoPresetRouter.recommendPreset(generic, arm64, "Adreno 740")
        assertEquals(WineRuntimeMode.ARM64EC_FEX, arm64Generic.wineRuntime)
        assertTrue(arm64Generic.virtualDesktop)
    }
}
