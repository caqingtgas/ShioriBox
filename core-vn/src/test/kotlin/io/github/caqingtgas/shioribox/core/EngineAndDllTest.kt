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
        assertEquals(RendererBackend.WINED3D, generic32.renderer)
        assertEquals(WineRuntimeMode.WOW64_BOX64, generic32.wineRuntime)
        assertFalse(generic32.virtualDesktop)
        val unity32 = AdrenoPresetRouter.recommendPreset(unity, x86.copy(usesDirect3d9 = true), "Adreno 740")
        assertEquals(RendererBackend.DXVK_SAREK, unity32.renderer)
        assertEquals(WineRuntimeMode.WOW64_BOX64, unity32.wineRuntime)
        assertTrue(unity32.virtualDesktop)

        // Built-in systemnnn fingerprint routes to CNC_DDRAW natively even without cloud hotfix rules.
        val systemNnnDir = temp.resolve("sysnnn-native").toFile().apply {
            mkdir()
            File(this, "spt/sys.spt").apply { parentFile.mkdirs(); writeText("") }
        }
        val systemNnnMatch = EngineFingerprinter.identify(systemNnnDir, x86, hotfixRules = null)
        assertEquals("systemnnn", systemNnnMatch.engineId)
        assertEquals(RendererBackend.CNC_DDRAW, systemNnnMatch.preferredRenderer)
        assertEquals(
            RendererBackend.CNC_DDRAW,
            AdrenoPresetRouter.recommendPreset(systemNnnMatch, x86, "Adreno (TM) 740", hotfixRules = null).renderer,
        )

        // 32-bit pure D3D9 / D3DX9 and packed ai6win default to DXVK_SAREK on all Adreno GPUs and WineD3D on Mali;
        // 32-bit D3D11 stays on DXVK_MODERN on Adreno 7xx/8xx.
        val d3d9Game = x86.copy(usesDirect3d9 = true, requiresD3dx9 = true)
        assertEquals(RendererBackend.DXVK_SAREK, AdrenoPresetRouter.recommendPreset(generic, d3d9Game, "Adreno (TM) 735").renderer)
        assertEquals(RendererBackend.DXVK_SAREK, AdrenoPresetRouter.recommendPreset(generic, d3d9Game, "Adreno (TM) 830").renderer)
        assertEquals(RendererBackend.DXVK_SAREK, AdrenoPresetRouter.recommendPreset(generic, d3d9Game, "Adreno(TM) 650").renderer)
        assertEquals(RendererBackend.WINED3D, AdrenoPresetRouter.recommendPreset(generic, d3d9Game, "Mali-G715").renderer)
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
