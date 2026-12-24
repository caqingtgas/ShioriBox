package io.github.caqingtgas.shioribox.runtime

import io.github.caqingtgas.shioribox.core.locale.WineRegistryEntry
import io.github.caqingtgas.shioribox.core.locale.WineRegistryPatcher
import io.github.caqingtgas.shioribox.core.model.GameLocale
import io.github.caqingtgas.shioribox.core.model.RendererBackend
import io.github.caqingtgas.shioribox.core.model.TranslatorPreset
import io.github.caqingtgas.shioribox.core.model.VulkanDriverMode
import io.github.caqingtgas.shioribox.core.model.WineRuntimeMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class DirectX9ImporterAndLaunchTest {

    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun importSingleDllPlacesPe32InSyswow64AndPe64InSystem32AndReplacesSymlinkSafely() {
        val filesDir = temp.newFolder("files_single")
        val cacheDir = temp.newFolder("cache_single")
        val manager = ShioriRuntimeManager(filesDir, cacheDir)

        val wineRoot = manager.getWineRoot(isArm64Ec = false)
        val builtin32 = File(wineRoot, "lib/wine/i386-windows/d3dx9_35.dll").apply {
            parentFile!!.mkdirs()
            writeBytes(createMinimalPeBytes(is64Bit = false, wineBuiltinMarker = "Wine builtin DLL"))
        }
        val syswow64 = File(manager.getPrefixDir(), ".wine/drive_c/windows/syswow64").apply { mkdirs() }
        val system32 = File(manager.getPrefixDir(), ".wine/drive_c/windows/system32").apply { mkdirs() }
        Files.createSymbolicLink(File(syswow64, "d3dx9_35.dll").toPath(), builtin32.toPath())

        val nativePe32 = temp.newFile("native32.dll").apply { writeBytes(createMinimalPeBytes(is64Bit = false)) }
        val nativePe64 = temp.newFile("native64.dll").apply { writeBytes(createMinimalPeBytes(is64Bit = true)) }
        val compiler32 = temp.newFile("compiler32.dll").apply { writeBytes(createMinimalPeBytes(is64Bit = false)) }

        val sum1 = manager.importUserDirectX9FileBlocking(nativePe32, "D3DX9_35.DLL")
        assertEquals(listOf("d3dx9_35.dll"), sum1.importedDllNames)
        assertEquals(1, sum1.installedFileCount)
        assertEquals(0, sum1.skippedCount)

        val installed32 = File(syswow64, "d3dx9_35.dll")
        assertFalse("Must replace symlink with regular file", Files.isSymbolicLink(installed32.toPath()))
        assertTrue(Files.isRegularFile(installed32.toPath(), LinkOption.NOFOLLOW_LINKS))
        // Original Wine builtin target must remain completely untouched.
        assertTrue(builtin32.readBytes().toString(Charsets.US_ASCII).contains("Wine builtin DLL"))

        val sum2 = manager.importUserDirectX9FileBlocking(nativePe64, "d3dx9_35.dll")
        assertEquals(listOf("d3dx9_35.dll"), sum2.importedDllNames)
        assertEquals(1, sum2.installedFileCount)
        assertTrue(Files.isRegularFile(File(system32, "d3dx9_35.dll").toPath(), LinkOption.NOFOLLOW_LINKS))

        // Importing a second DLL preserves earlier imports cumulatively.
        val sum3 = manager.importUserDirectX9FileBlocking(compiler32, "d3dcompiler_47.dll")
        assertEquals(listOf("d3dcompiler_47.dll"), sum3.importedDllNames)
        assertEquals(1, sum3.installedFileCount)

        assertEquals(
            listOf("system32/d3dx9_35.dll", "syswow64/d3dcompiler_47.dll", "syswow64/d3dx9_35.dll"),
            manager.listUserDirectX9InstalledFiles(),
        )
        val status = manager.getStatus()
        assertEquals(listOf("d3dcompiler_47.dll", "d3dx9_35.dll"), status.userDirectX9Dlls)
        assertEquals(3, status.userDirectX9FileCount)
    }

    @Test
    fun importSingleDllRejectsWineBuiltinCoreDllAndCorruptPe() {
        val manager = ShioriRuntimeManager(temp.newFolder("files_reject"), temp.newFolder("cache_reject"))
        val wineStub = temp.newFile("wine_stub.dll").apply {
            writeBytes(createMinimalPeBytes(is64Bit = false, wineBuiltinMarker = "Wine builtin DLL"))
        }
        val nativePe32 = temp.newFile("valid32.dll").apply { writeBytes(createMinimalPeBytes(is64Bit = false)) }
        val corrupt = temp.newFile("corrupt.dll").apply { writeText("not a PE binary at all") }

        val stubErr = runCatching { manager.importUserDirectX9FileBlocking(wineStub, "d3dx9_43.dll") }.exceptionOrNull()
        assertTrue(stubErr is IllegalArgumentException)
        assertTrue(stubErr?.message?.contains("Wine 内置占位库") == true)

        val coreErr = runCatching { manager.importUserDirectX9FileBlocking(nativePe32, "kernel32.dll") }.exceptionOrNull()
        assertTrue(coreErr is IllegalArgumentException)

        val d3d9Err = runCatching { manager.importUserDirectX9FileBlocking(nativePe32, "d3d9.dll") }.exceptionOrNull()
        assertTrue(d3d9Err is IllegalArgumentException)

        val corruptErr = runCatching { manager.importUserDirectX9FileBlocking(corrupt, "d3dx9_43.dll") }.exceptionOrNull()
        assertTrue(corruptErr is IllegalArgumentException)
        assertTrue(manager.listUserDirectX9InstalledFiles().isEmpty())
    }

    @Test
    fun importZipFiltersValidNativeDllsAndRejectsZipSlip() {
        val manager = ShioriRuntimeManager(temp.newFolder("files_zip"), temp.newFolder("cache_zip"))
        val mixedZip = temp.newFile("dx9_mixed.zip")
        writeZip(
            mixedZip,
            listOf(
                "x86/d3dx9_35.dll" to createMinimalPeBytes(is64Bit = false),
                "x64/D3DX9_35.DLL" to createMinimalPeBytes(is64Bit = true),
                "x86/d3dcompiler_43.dll" to createMinimalPeBytes(is64Bit = false),
                "x86/d3dx9_42.dll" to createMinimalPeBytes(is64Bit = false, wineBuiltinMarker = "Wine placeholder DLL"),
                "x86/d3dx9_41.dll" to "corrupt-bytes".toByteArray(),
                "x86/kernel32.dll" to createMinimalPeBytes(is64Bit = false),
                "x86/d3d9.dll" to createMinimalPeBytes(is64Bit = false),
                "README.txt" to "ignore me".toByteArray(),
            ),
        )

        val summary = manager.importUserDirectX9FileBlocking(mixedZip, "dx9_mixed.zip")
        assertEquals(listOf("d3dcompiler_43.dll", "d3dx9_35.dll"), summary.importedDllNames)
        assertEquals(3, summary.installedFileCount)
        assertEquals(5, summary.skippedCount)
        assertEquals(
            listOf("system32/d3dx9_35.dll", "syswow64/d3dcompiler_43.dll", "syswow64/d3dx9_35.dll"),
            manager.listUserDirectX9InstalledFiles(),
        )
        val syswow64 = File(manager.getPrefixDir(), ".wine/drive_c/windows/syswow64")
        assertFalse(File(syswow64, "kernel32.dll").exists())
        assertFalse(File(syswow64, "d3d9.dll").exists())
        assertFalse(File(syswow64, "d3dx9_42.dll").exists())
        assertFalse(File(syswow64, "d3dx9_41.dll").exists())

        // Zip Slip via relative traversal and absolute path must be strictly rejected.
        val traversalZip = temp.newFile("zip_slip_rel.zip")
        writeZip(traversalZip, listOf("../d3dx9_35.dll" to createMinimalPeBytes(is64Bit = false)))
        try {
            manager.importUserDirectX9FileBlocking(traversalZip, "zip_slip_rel.zip")
            fail("Expected SecurityException for relative Zip Slip")
        } catch (_: SecurityException) {
            // expected
        }

        val absZip = temp.newFile("zip_slip_abs.zip")
        writeZip(absZip, listOf("/etc/d3dx9_35.dll" to createMinimalPeBytes(is64Bit = false)))
        try {
            manager.importUserDirectX9FileBlocking(absZip, "zip_slip_abs.zip")
            fail("Expected SecurityException for absolute Zip Slip")
        } catch (_: SecurityException) {
            // expected
        }
    }

    @Test
    fun clearUserDirectX9DllsDeletesRegularFilesRestoresSymlinksAndCleansUserReg() {
        val filesDir = temp.newFolder("files_clear")
        val cacheDir = temp.newFolder("cache_clear")
        val manager = ShioriRuntimeManager(filesDir, cacheDir)

        val wineRoot = manager.getWineRoot(isArm64Ec = false)
        File(wineRoot, "bin/wine").apply { parentFile!!.mkdirs(); writeText("wine-bin") }
        val builtin32 = File(wineRoot, "lib/wine/i386-windows/d3dx9_35.dll").apply {
            parentFile!!.mkdirs()
            writeBytes(createMinimalPeBytes(is64Bit = false, wineBuiltinMarker = "Wine builtin DLL"))
        }
        val builtin64 = File(wineRoot, "lib/wine/x86_64-windows/d3dx9_35.dll").apply {
            parentFile!!.mkdirs()
            writeBytes(createMinimalPeBytes(is64Bit = true, wineBuiltinMarker = "Wine builtin DLL"))
        }

        val nativePe32 = temp.newFile("clr32.dll").apply { writeBytes(createMinimalPeBytes(is64Bit = false)) }
        val nativePe64 = temp.newFile("clr64.dll").apply { writeBytes(createMinimalPeBytes(is64Bit = true)) }
        manager.importUserDirectX9FileBlocking(nativePe32, "d3dx9_35.dll")
        manager.importUserDirectX9FileBlocking(nativePe64, "d3dx9_35.dll")

        // Also simulate a manually dropped native DLL not in JSON state.
        val syswow64 = File(manager.getPrefixDir(), ".wine/drive_c/windows/syswow64")
        val system32 = File(manager.getPrefixDir(), ".wine/drive_c/windows/system32")
        File(syswow64, "d3dcompiler_47.dll").writeBytes(createMinimalPeBytes(is64Bit = false))

        // Populate user.reg with app-managed DX9 overrides plus unrelated/unmanaged user overrides.
        val prefixRoot = manager.getPrefixDir()
        val winePrefix = File(prefixRoot, ".wine")
        val userReg = File(winePrefix, "user.reg")
        WineRegistryPatcher.patchFile(
            userReg,
            listOf(
                WineRegistryEntry("Software\\Wine\\DllOverrides", "d3dx9_35", "n,b"),
                WineRegistryEntry("Software\\Wine\\DllOverrides", "d3dcompiler_47", "n,b"),
                WineRegistryEntry("Software\\Wine\\DllOverrides", "*d3dx9_35", "native"),
                WineRegistryEntry("Software\\Wine\\DllOverrides", "d3dx9_42", "native"),
                WineRegistryEntry("Software\\Wine\\DllOverrides", "d3d11", "native"),
            ),
        )
        ShioriLaunchOrchestrator.writeManagedDirectX9Overrides(
            prefixRoot,
            winePrefix,
            setOf("d3dx9_35", "d3dcompiler_47"),
        )

        val removed = manager.clearUserDirectX9DllsBlocking()
        assertEquals(3, removed)

        assertTrue(Files.isSymbolicLink(File(syswow64, "d3dx9_35.dll").toPath()))
        assertEquals(builtin32.toPath(), Files.readSymbolicLink(File(syswow64, "d3dx9_35.dll").toPath()))
        assertTrue(Files.isSymbolicLink(File(system32, "d3dx9_35.dll").toPath()))
        assertEquals(builtin64.toPath(), Files.readSymbolicLink(File(system32, "d3dx9_35.dll").toPath()))
        assertFalse(File(syswow64, "d3dcompiler_47.dll").exists())
        assertFalse(File(winePrefix, ".shiori_user_dx9_dlls.json").exists())
        assertFalse(File(winePrefix, ShioriLaunchOrchestrator.MANAGED_DX9_OVERRIDES_MARKER).exists())

        val cleanedReg = userReg.readText()
        assertFalse("\"d3dx9_35\"=" in cleanedReg)
        assertFalse("\"d3dcompiler_47\"=" in cleanedReg)
        assertTrue("\"*d3dx9_35\"=\"native\"" in cleanedReg)
        assertTrue("\"d3dx9_42\"=\"native\"" in cleanedReg)
        assertTrue("\"d3d11\"=\"native\"" in cleanedReg)

        assertTrue(manager.listUserDirectX9InstalledFiles().isEmpty())
        assertEquals(0, manager.getStatus().userDirectX9FileCount)
        assertTrue(manager.getStatus().userDirectX9Dlls.isEmpty())
    }

    @Test
    fun orchestratorDetectsNativeDx9AppliesOverridesAndInvalidatesWarmServerSignature() {
        val gameDir = temp.newFolder("game_root")
        val workingDir = File(gameDir, "bin").apply { mkdirs() }
        val syswow64 = temp.newFolder("syswow64")
        val system32 = temp.newFolder("system32")

        val dx935 = File(syswow64, "d3dx9_35.dll").apply { writeBytes(createMinimalPeBytes(is64Bit = false)) }
        val comp47 = File(system32, "d3dcompiler_47.dll").apply { writeBytes(createMinimalPeBytes(is64Bit = true)) }
        val dx943 = File(workingDir, "D3DX9_43.DLL").apply { writeBytes(createMinimalPeBytes(is64Bit = false)) }
        val dx936GameRoot = File(gameDir, "d3dx9_36.dll").apply { writeBytes(createMinimalPeBytes(is64Bit = false)) }

        // Entries that MUST be ignored: symlink, Wine builtin stub, non-whitelisted DLL, nested subdir DLL.
        val externalTarget = temp.newFile("external_dx9.dll").apply { writeBytes(createMinimalPeBytes(is64Bit = false)) }
        Files.createSymbolicLink(File(syswow64, "d3dx9_42.dll").toPath(), externalTarget.toPath())
        File(syswow64, "d3dx9_41.dll").writeBytes(
            createMinimalPeBytes(is64Bit = false, wineBuiltinMarker = "Wine builtin DLL"),
        )
        File(workingDir, "kernel32.dll").writeBytes(createMinimalPeBytes(is64Bit = false))
        File(workingDir, "nested/d3dx9_40.dll").apply {
            parentFile!!.mkdirs()
            writeBytes(createMinimalPeBytes(is64Bit = false))
        }

        val detected = ShioriLaunchOrchestrator.detectUserNativeDirectX9Dlls(
            gameDir = gameDir,
            workingDir = workingDir,
            syswow64Dir = syswow64,
            system32Dir = system32,
        )
        assertEquals(
            listOf("d3dcompiler_47", "d3dx9_35", "d3dx9_36", "d3dx9_43"),
            detected.map { it.dllBaseName },
        )
        assertEquals(
            setOf(dx935.absolutePath, comp47.absolutePath, dx943.absolutePath, dx936GameRoot.absolutePath),
            detected.map { it.file.absolutePath }.toSet(),
        )

        val withoutDx9 = ShioriLaunchOrchestrator.buildRendererDllOverrides(
            renderer = RendererBackend.WINED3D,
            stagedDxvk = DxvkStageSummary(),
            candidates = emptyList(),
            disabledHookDlls = emptySet(),
        )
        assertFalse("d3dx9_35=" in withoutDx9.wineDllOverrides)
        assertFalse(withoutDx9.registryPatches.any { it.name == "d3dx9_35" })

        val withDx9 = ShioriLaunchOrchestrator.buildRendererDllOverrides(
            renderer = RendererBackend.WINED3D,
            stagedDxvk = DxvkStageSummary(),
            candidates = emptyList(),
            disabledHookDlls = setOf("d3dx9_36"),
            nativeDirectX9BaseNames = detected.mapTo(linkedSetOf()) { it.dllBaseName } + setOf("d3d9"),
        )
        val envMap = withDx9.wineDllOverrides.split(';').filter(String::isNotBlank)
            .associate { it.substringBefore('=') to it.substringAfter('=') }
        assertEquals("n,b", envMap["d3dx9_35"])
        assertEquals("n,b", envMap["d3dx9_43"])
        assertEquals("n,b", envMap["d3dcompiler_47"])
        assertFalse("Disabled DX9 DLL must not be overridden", "d3dx9_36" in envMap)
        assertEquals("Core renderer DLL must stay builtin under WINED3D", "b", envMap["d3d9"])
        assertTrue(withDx9.registryPatches.any { it.section == "Software\\Wine\\DllOverrides" && it.name == "d3dx9_35" && it.value == "n,b" })
        assertTrue(withDx9.registryPatches.any { it.section == "Software\\Wine\\DllOverrides" && it.name == "d3dcompiler_47" && it.value == "n,b" })
        assertFalse(withDx9.registryPatches.any { it.name == "d3dx9_36" })

        val req = VnLaunchRequest(
            gameId = "dx9-warm",
            gameTitle = "DX9 Test",
            gameDir = gameDir,
            executableFile = File(workingDir, "game.exe"),
            locale = GameLocale.JA_JP,
            wineRuntime = WineRuntimeMode.WOW64_BOX64,
            renderer = RendererBackend.WINED3D,
            vulkanDriver = VulkanDriverMode.SYSTEM,
            translatorPreset = TranslatorPreset.COMPATIBILITY,
            hookDllCandidates = emptyList(),
            disabledHookDlls = emptySet(),
            videoSafeMode = false,
        )
        val sigBefore = ShioriLaunchOrchestrator.buildWarmServerSignature(
            request = req,
            useArm64Ec = false,
            effectiveLocale = GameLocale.JA_JP,
            effectiveRenderer = RendererBackend.WINED3D,
            safeResolution = "1280x720",
            cdRomDir = null,
            rendererRegistryPatches = withoutDx9.registryPatches,
            runtimeRevision = listOf("wine:1"),
        )
        val sigAfter = ShioriLaunchOrchestrator.buildWarmServerSignature(
            request = req,
            useArm64Ec = false,
            effectiveLocale = GameLocale.JA_JP,
            effectiveRenderer = RendererBackend.WINED3D,
            safeResolution = "1280x720",
            cdRomDir = null,
            rendererRegistryPatches = withDx9.registryPatches,
            runtimeRevision = listOf("wine:1", "${dx935.absolutePath}:${dx935.length()}:${dx935.lastModified()}"),
        )
        assertFalse(sigAfter.canReuse(sigBefore, serverAlive = true))
        assertTrue("rendererRegistryPatches" in sigAfter.changedFields(sigBefore))
        assertTrue("runtimeRevision" in sigAfter.changedFields(sigBefore))
    }

    @Test
    fun consecutiveLaunchesRevokeStaleManagedDx9OverridesWhilePreservingUserOverrides() {
        val prefixRoot = temp.newFolder("prefix_consecutive")
        val winePrefix = File(prefixRoot, ".wine").apply { mkdirs() }
        val userReg = File(winePrefix, "user.reg").apply {
            writeText(
                "WINE REGISTRY Version 2\n\n" +
                    "[Software\\\\Wine\\\\DllOverrides] 1700000000\n" +
                    "\"custom_user_dll\"=\"native\"\n" +
                    "\"*d3dx9_35\"=\"native\"\n",
                Charsets.UTF_8,
            )
        }

        // Launch 1: game-local d3dx9_35 is detected -> written to user.reg & tracked as managed.
        val prev1 = ShioriLaunchOrchestrator.readManagedDirectX9Overrides(prefixRoot, winePrefix)
        val overrides1 = ShioriLaunchOrchestrator.buildRendererDllOverrides(
            renderer = RendererBackend.WINED3D,
            stagedDxvk = DxvkStageSummary(),
            candidates = emptyList(),
            disabledHookDlls = emptySet(),
            nativeDirectX9BaseNames = setOf("d3dx9_35", "d3dcompiler_47"),
            previouslyManagedDirectX9BaseNames = prev1,
        )
        WineRegistryPatcher.patchFile(userReg, overrides1.registryPatches)
        ShioriLaunchOrchestrator.writeManagedDirectX9Overrides(prefixRoot, winePrefix, setOf("d3dx9_35", "d3dcompiler_47"))

        val regAfter1 = userReg.readText(Charsets.UTF_8)
        assertTrue("\"d3dx9_35\"=\"n,b\"" in regAfter1)
        assertTrue("\"d3dcompiler_47\"=\"n,b\"" in regAfter1)
        assertTrue("\"custom_user_dll\"=\"native\"" in regAfter1)

        // Launch 2: switched to another game without d3dx9_35 (and d3dcompiler_47 explicitly disabled).
        val prev2 = ShioriLaunchOrchestrator.readManagedDirectX9Overrides(prefixRoot, winePrefix)
        val overrides2 = ShioriLaunchOrchestrator.buildRendererDllOverrides(
            renderer = RendererBackend.WINED3D,
            stagedDxvk = DxvkStageSummary(),
            candidates = emptyList(),
            disabledHookDlls = setOf("d3dcompiler_47"),
            nativeDirectX9BaseNames = setOf("d3dcompiler_47"),
            previouslyManagedDirectX9BaseNames = prev2,
        )
        WineRegistryPatcher.patchFile(userReg, overrides2.registryPatches)
        ShioriLaunchOrchestrator.writeManagedDirectX9Overrides(prefixRoot, winePrefix, emptySet())

        val regAfter2 = userReg.readText(Charsets.UTF_8)
        assertFalse("Stale managed d3dx9_35 override must be deleted from user.reg", "\"d3dx9_35\"" in regAfter2)
        assertFalse("Disabled managed d3dcompiler_47 override must be deleted from user.reg", "\"d3dcompiler_47\"" in regAfter2)
        assertTrue("Unrelated user-configured override must remain intact", "\"custom_user_dll\"=\"native\"" in regAfter2)
        assertTrue("User-configured wildcard *d3dx9_35 not written by app must remain intact", "\"*d3dx9_35\"=\"native\"" in regAfter2)
    }

    @Test
    fun clearUserDx9RespectsActiveArm64EcArchAndDoesNotDeleteUnvalidatedCorruptFiles() {
        val filesDir = temp.newFolder("files_arm64_clear")
        val cacheDir = temp.newFolder("cache_arm64_clear")
        val manager = ShioriRuntimeManager(filesDir, cacheDir)

        // Both x86_64 and ARM64EC Proton installed, but active prefix is ARM64EC!
        val x64Builtin64 = File(manager.getWineRoot(false), "lib/wine/x86_64-windows/d3dx9_35.dll").apply {
            parentFile!!.mkdirs()
            writeBytes(createMinimalPeBytes(is64Bit = true, wineBuiltinMarker = "Wine builtin DLL"))
        }
        val arm64Builtin64 = File(manager.getWineRoot(true), "lib/wine/aarch64-windows/d3dx9_35.dll").apply {
            parentFile!!.mkdirs()
            writeBytes(createMinimalPeBytes(is64Bit = true, wineBuiltinMarker = "Wine builtin DLL"))
        }
        val arm64Builtin32 = File(manager.getWineRoot(true), "lib/wine/i386-windows/d3dx9_35.dll").apply {
            parentFile!!.mkdirs()
            writeBytes(createMinimalPeBytes(is64Bit = false, wineBuiltinMarker = "Wine builtin DLL"))
        }
        val winePrefix = File(manager.getPrefixDir(), ".wine").apply { mkdirs() }
        File(winePrefix, ".shiori_dll_links").writeText("v2|/opt/proton-arm64ec|1|/opt/proton-arm64ec/bin/wine|1|true")

        // Place an unvalidated corrupt file named d3dx9_42.dll in syswow64 — NOT shown in status, must NOT be deleted.
        val syswow64 = File(winePrefix, "drive_c/windows/syswow64").apply { mkdirs() }
        val system32 = File(winePrefix, "drive_c/windows/system32").apply { mkdirs() }
        val corruptUntracked = File(syswow64, "d3dx9_42.dll").apply { writeText("corrupt unrelated payload") }

        val valid64 = temp.newFile("native64_arm.dll").apply { writeBytes(createMinimalPeBytes(is64Bit = true)) }
        manager.importUserDirectX9FileBlocking(valid64, "d3dx9_35.dll")
        assertEquals(listOf("system32/d3dx9_35.dll"), manager.listUserDirectX9InstalledFiles())

        val cleared = manager.clearUserDirectX9DllsBlocking()
        assertEquals("Clear count must match preview count exactly", 1, cleared)
        assertTrue("Unvalidated file not shown in preview must stay untouched", corruptUntracked.isFile)

        val restored64 = File(system32, "d3dx9_35.dll").toPath()
        assertTrue(Files.isSymbolicLink(restored64))
        assertEquals(arm64Builtin64.absolutePath, Files.readSymbolicLink(restored64).toString())
        assertFalse(Files.readSymbolicLink(restored64).toString() == x64Builtin64.absolutePath)
        // Only system32/d3dx9_35.dll was imported & cleared; untouched syswow64 slot must not be clobbered.
        val untouched32 = File(syswow64, "d3dx9_35.dll").toPath()
        assertFalse(Files.exists(untouched32, LinkOption.NOFOLLOW_LINKS))
        assertTrue(arm64Builtin32.isFile)
    }

    @Test
    fun importExeNeverExecutesUntrustedBinaryWhenCabextractMissingOrNotCab() {
        val manager = ShioriRuntimeManager(temp.newFolder("files_exe_reject"), temp.newFolder("cache_exe_reject"))
        val fakeExe = temp.newFile("fake_redist.exe").apply { writeBytes(createMinimalPeBytes(is64Bit = false)) }
        val err = runCatching { manager.importUserDirectX9FileBlocking(fakeExe, "fake_redist.exe") }.exceptionOrNull()
        assertTrue("Must refuse arbitrary .exe without executing Wine", err != null)
        assertTrue(manager.listUserDirectX9InstalledFiles().isEmpty())
    }

    private fun writeZip(target: File, entries: List<Pair<String, ByteArray>>) {
        ZipOutputStream(FileOutputStream(target)).use { zos ->
            for ((name, data) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(data)
                zos.closeEntry()
            }
        }
    }

    /**
     * Synthesizes a minimal structurally-valid PE32 or PE32+ DLL matching PeInspector and DirectX9DllValidator.
     */
    private fun createMinimalPeBytes(is64Bit: Boolean, wineBuiltinMarker: String? = null): ByteArray {
        val bytes = ByteArray(1024)
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        // DOS Header
        buf.putShort(0, 0x5A4D.toShort()) // "MZ"
        val peOffset = 128
        buf.putInt(0x3C, peOffset)
        if (wineBuiltinMarker != null) {
            val markerBytes = (wineBuiltinMarker + "\u0000").toByteArray(Charsets.US_ASCII)
            System.arraycopy(markerBytes, 0, bytes, 0x40, minOf(markerBytes.size, peOffset - 0x40))
        }

        // PE Signature + COFF Header (24 bytes)
        buf.putInt(peOffset, 0x00004550) // "PE\0\0"
        buf.putShort(peOffset + 4, (if (is64Bit) 0x8664 else 0x014C).toShort()) // Machine
        buf.putShort(peOffset + 6, 1.toShort()) // NumberOfSections
        val optionalSize = if (is64Bit) 240 else 224
        buf.putShort(peOffset + 20, optionalSize.toShort()) // SizeOfOptionalHeader
        buf.putShort(peOffset + 22, (if (is64Bit) 0x2022 else 0x2102).toShort()) // Characteristics (IMAGE_FILE_DLL)

        // Optional Header
        val optOffset = peOffset + 24
        buf.putShort(optOffset, (if (is64Bit) 0x020B else 0x010B).toShort()) // PE32+ or PE32 magic
        buf.putInt(optOffset + 60, 512) // SizeOfHeaders
        val dirCountOffset = optOffset + (if (is64Bit) 108 else 92)
        buf.putInt(dirCountOffset, 16) // NumberOfRvaAndSizes

        // Section Header #0 (.text)
        val secOffset = optOffset + optionalSize
        val secName = ".text".toByteArray(Charsets.US_ASCII)
        System.arraycopy(secName, 0, bytes, secOffset, secName.size)
        buf.putInt(secOffset + 8, 0x100) // VirtualSize
        buf.putInt(secOffset + 12, 0x1000) // VirtualAddress
        buf.putInt(secOffset + 16, 0x200) // SizeOfRawData
        buf.putInt(secOffset + 20, 0x200) // PointerToRawData
        return bytes
    }
}
