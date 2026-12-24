package io.github.caqingtgas.shioribox.runtime

import io.github.caqingtgas.shioribox.core.locale.CjkProfileGenerator
import io.github.caqingtgas.shioribox.core.locale.WineRegistryEntry
import io.github.caqingtgas.shioribox.core.locale.WineRegistryPatcher
import io.github.caqingtgas.shioribox.core.manifest.RuntimeCatalog
import io.github.caqingtgas.shioribox.core.manifest.RuntimeComponentSpec
import io.github.caqingtgas.shioribox.core.manifest.RuntimeComponentType
import io.github.caqingtgas.shioribox.core.manifest.Sha256Verifier
import io.github.caqingtgas.shioribox.core.model.GameLocale
import io.github.caqingtgas.shioribox.core.model.RendererBackend
import io.github.caqingtgas.shioribox.core.model.TranslatorPreset
import io.github.caqingtgas.shioribox.core.model.VulkanDriverMode
import io.github.caqingtgas.shioribox.core.model.WineRuntimeMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.concurrent.thread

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

    @Test
    fun onlineDirectX9InstallRequiresCabextractAndInitializedPrefixBeforeDownload() = runBlocking {
        val manager = ShioriRuntimeManager(temp.newFolder("files_dx9_prereq"), temp.newFolder("cache_dx9_prereq"))
        val spec = RuntimeCatalog.defaultComponents().single { it.type == RuntimeComponentType.DIRECTX9 }

        // Missing imagefs / cabextract must fail immediately without touching network.
        val missingCab = manager.installComponentOnline(spec) {}
        assertTrue(missingCab.isFailure)
        assertTrue(missingCab.exceptionOrNull()?.message?.contains("cabextract") == true)

        // Present cabextract but uninitialized prefix must fail before download too.
        File(manager.getImageFsRoot(), "usr/bin/cabextract").apply {
            parentFile!!.mkdirs()
            writeText("#!/bin/sh\nexit 0\n")
            setExecutable(true)
        }
        val missingPrefix = manager.installComponentOnline(spec) {}
        assertTrue(missingPrefix.isFailure)
        assertTrue(missingPrefix.exceptionOrNull()?.message?.contains("容器初始化") == true)
    }

    @Test
    fun onlineDirectX9InstallDownloadsVerifiesSha256ExtractsD3dx9AndD3dx10CompilerAndCleansTemp() = runBlocking {
        val filesDir = temp.newFolder("files_dx9_online")
        val cacheDir = temp.newFolder("cache_dx9_online")
        val manager = ShioriRuntimeManager(filesDir, cacheDir)
        seedInitializedPrefix(manager)

        val payloadBytes = "synthetic-dx9-redist-payload-v0212".toByteArray(Charsets.UTF_8)
        val payloadSha = Sha256Verifier.sha256Hex(payloadBytes)
        val fixturesDir = temp.newFolder("dx9_stub_fixtures")
        File(fixturesDir, "d3dx9_35_x86.dll").writeBytes(createMinimalPeBytes(is64Bit = false))
        File(fixturesDir, "d3dx9_35_x64.dll").writeBytes(createMinimalPeBytes(is64Bit = true))
        File(fixturesDir, "d3dcompiler_35_x86.dll").writeBytes(createMinimalPeBytes(is64Bit = false))
        File(fixturesDir, "d3dcompiler_43_x64.dll").writeBytes(createMinimalPeBytes(is64Bit = true))
        installStubCabextract(manager, fixturesDir)

        withLocalHttpServer(
            contentLength = payloadBytes.size.toLong(),
            writeBody = { out -> out.write(payloadBytes); out.flush() },
        ) { port ->
            val baseUrl = "http://127.0.0.1:$port/directx_Jun2010_redist.exe"
            val spec = RuntimeComponentSpec(
                id = ShioriRuntimeManager.DIRECTX9_COMPONENT_ID,
                type = RuntimeComponentType.DIRECTX9,
                displayNameZh = "Microsoft DirectX 9.0c (D3DX9)",
                version = "Jun2010",
                requiredForMvp = false,
                urls = listOf(baseUrl),
                expectedSha256 = payloadSha,
                approxSizeBytes = payloadBytes.size.toLong(),
                licenseSpdx = "Proprietary (Microsoft)",
                archiveFormat = "dx9-redist-exe",
            )
            val progressList = mutableListOf<RuntimeProgress>()
            val result = manager.installComponentOnline(spec) { progressList += it }
            assertTrue("Expected success but got ${result.exceptionOrNull()}", result.isSuccess)
            assertTrue(progressList.any { it.percent in 1..75 })
            assertEquals(100, progressList.last().percent)

            assertEquals(
                listOf(
                    "system32/d3dcompiler_43.dll",
                    "system32/d3dx9_35.dll",
                    "syswow64/d3dcompiler_35.dll",
                    "syswow64/d3dx9_35.dll",
                ),
                manager.listUserDirectX9InstalledFiles(),
            )
            val status = manager.getStatus()
            assertTrue(ShioriRuntimeManager.DIRECTX9_COMPONENT_ID in status.installedIds)
            assertFalse(ShioriRuntimeManager.DIRECTX9_COMPONENT_ID in status.unverifiedCustomIds)
            assertEquals(listOf("d3dcompiler_35.dll", "d3dcompiler_43.dll", "d3dx9_35.dll"), status.userDirectX9Dlls)
            assertEquals(4, status.userDirectX9FileCount)

            // Temporary download files must be cleaned up.
            val leftoverParts = File(cacheDir, "runtime_dl").listFiles().orEmpty()
            assertTrue("Expected zero leftover .part files, found ${leftoverParts.map { it.name }}", leftoverParts.isEmpty())

            // Clearing removes DX9 from both installedIds and unverifiedCustomIds.
            assertEquals(4, manager.clearUserDirectX9DllsBlocking())
            val afterClear = manager.getStatus()
            assertFalse(ShioriRuntimeManager.DIRECTX9_COMPONENT_ID in afterClear.installedIds)
            assertFalse(ShioriRuntimeManager.DIRECTX9_COMPONENT_ID in afterClear.unverifiedCustomIds)
        }
    }

    @Test
    fun onlineDirectX9InstallRejectsSha256MismatchAndCleansPartFile() = runBlocking {
        val filesDir = temp.newFolder("files_dx9_badsha")
        val cacheDir = temp.newFolder("cache_dx9_badsha")
        val manager = ShioriRuntimeManager(filesDir, cacheDir)
        seedInitializedPrefix(manager)
        File(manager.getImageFsRoot(), "usr/bin/cabextract").apply {
            parentFile!!.mkdirs()
            writeText("#!/bin/sh\nexit 0\n")
            setExecutable(true)
        }

        val payloadBytes = "tampered-payload".toByteArray(Charsets.UTF_8)
        withLocalHttpServer(
            contentLength = payloadBytes.size.toLong(),
            writeBody = { out -> out.write(payloadBytes); out.flush() },
        ) { port ->
            val spec = RuntimeComponentSpec(
                id = ShioriRuntimeManager.DIRECTX9_COMPONENT_ID,
                type = RuntimeComponentType.DIRECTX9,
                displayNameZh = "Microsoft DirectX 9.0c (D3DX9)",
                version = "Jun2010",
                requiredForMvp = false,
                urls = listOf("http://127.0.0.1:$port/bad.exe"),
                expectedSha256 = "0".repeat(64),
                approxSizeBytes = payloadBytes.size.toLong(),
                licenseSpdx = "Proprietary (Microsoft)",
                archiveFormat = "dx9-redist-exe",
            )
            val res = manager.installComponentOnline(spec) {}
            assertTrue(res.isFailure)
            assertTrue(res.exceptionOrNull()?.message?.contains("SHA-256") == true)
            assertFalse(ShioriRuntimeManager.DIRECTX9_COMPONENT_ID in manager.getStatus().installedIds)
            assertTrue(File(cacheDir, "runtime_dl").listFiles().orEmpty().isEmpty())
        }
    }

    @Test
    fun onlineDirectX9InstallCancelsCleanlyMidStreamAndRemovesPartFile() = runBlocking {
        val filesDir = temp.newFolder("files_dx9_cancel")
        val cacheDir = temp.newFolder("cache_dx9_cancel")
        val manager = ShioriRuntimeManager(filesDir, cacheDir)
        seedInitializedPrefix(manager)
        File(manager.getImageFsRoot(), "usr/bin/cabextract").apply {
            parentFile!!.mkdirs()
            writeText("#!/bin/sh\nexit 0\n")
            setExecutable(true)
        }

        val releaseServer = CountDownLatch(1)
        val chunk = ByteArray(32 * 1024) { 0x41 }
        try {
            withLocalHttpServer(
                contentLength = (chunk.size * 10).toLong(),
                writeBody = { out ->
                    out.write(chunk)
                    out.flush()
                    releaseServer.await(5, TimeUnit.SECONDS)
                    out.write(chunk)
                    out.flush()
                },
            ) { port ->
                val spec = RuntimeComponentSpec(
                    id = ShioriRuntimeManager.DIRECTX9_COMPONENT_ID,
                    type = RuntimeComponentType.DIRECTX9,
                    displayNameZh = "Microsoft DirectX 9.0c (D3DX9)",
                    version = "Jun2010",
                    requiredForMvp = false,
                    urls = listOf("http://127.0.0.1:$port/slow.exe"),
                    expectedSha256 = "0".repeat(64),
                    approxSizeBytes = 320 * 1024L,
                    licenseSpdx = "Proprietary (Microsoft)",
                    archiveFormat = "dx9-redist-exe",
                )
                val caughtCancel = AtomicBoolean(false)
                val sawProgress = CountDownLatch(1)
                val job = launch(Dispatchers.Default) {
                    try {
                        manager.installComponentOnline(spec) { p ->
                            if (p.percent > 0) sawProgress.countDown()
                        }
                    } catch (_: CancellationException) {
                        caughtCancel.set(true)
                    }
                }
                assertTrue("Expected initial progress before cancel", sawProgress.await(5, TimeUnit.SECONDS))
                // Keep server stalled on releaseServer while cancelling to prove Call.cancel() interrupts blocked read() immediately.
                val cancelStartNs = System.nanoTime()
                job.cancel()
                job.join()
                val cancelElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - cancelStartNs)

                assertTrue("Expected immediate cancel while server stalled, took ${cancelElapsedMs}ms", cancelElapsedMs < 2_500L)
                assertTrue("CancellationException must propagate cleanly", caughtCancel.get())
                assertFalse(ShioriRuntimeManager.DIRECTX9_COMPONENT_ID in manager.getStatus().installedIds)
                assertTrue(File(cacheDir, "runtime_dl").listFiles().orEmpty().isEmpty())
            }
        } finally {
            releaseServer.countDown()
        }
    }

    @Test
    fun localImportCopyEnforcesTypeSpecificStreamingLimitsAndMixedProvenance() = runBlocking {
        val filesDir = temp.newFolder("files_limits_prov")
        val cacheDir = temp.newFolder("cache_limits_prov")
        val manager = ShioriRuntimeManager(filesDir, cacheDir)

        // Streaming cap lookup: all .dll files (whitelisted or non-whitelisted) cap at 32 MiB,
        // .exe/.cab cap at 256 MiB, and .shioripack allows > 256 MiB up to 1024 MiB.
        assertEquals(32L * 1024 * 1024, manager.maxLocalImportCopyBytes("d3dx9_35.dll").first)
        assertEquals(32L * 1024 * 1024, manager.maxLocalImportCopyBytes("kernel32.dll").first)
        assertEquals(32L * 1024 * 1024, manager.maxLocalImportCopyBytes("unrelated_plugin.DLL").first)
        assertEquals(256L * 1024 * 1024, manager.maxLocalImportCopyBytes("directx_Jun2010_redist.exe").first)
        assertEquals(256L * 1024 * 1024, manager.maxLocalImportCopyBytes("aug2007_d3dx9_35_x86.cab").first)
        assertEquals(1024L * 1024 * 1024, manager.maxLocalImportCopyBytes("golden.shioripack").first)

        val dst = temp.newFile("stream_cap.tmp")
        val err = runCatching {
            manager.copyStreamWithLimit(ByteArrayInputStream(ByteArray(1024)), dst, maxBytes = 512L, limitLabel = "512 B")
        }.exceptionOrNull()
        assertTrue(err is IllegalArgumentException)
        assertTrue(err?.message?.contains("512 B") == true)

        // Legacy/unrecorded native DLL on disk (e.g. upgraded from v0.2.11) shows as custom until cleanly replaced.
        seedInitializedPrefix(manager)
        val syswow64 = File(manager.getPrefixDir(), ".wine/drive_c/windows/syswow64").apply { mkdirs() }
        File(syswow64, "d3dcompiler_47.dll").writeBytes(createMinimalPeBytes(is64Bit = false))
        val legacyStatus = manager.getStatus()
        assertTrue(ShioriRuntimeManager.DIRECTX9_COMPONENT_ID in legacyStatus.installedIds)
        assertTrue(ShioriRuntimeManager.DIRECTX9_COMPONENT_ID in legacyStatus.unverifiedCustomIds)

        // Official online install does not touch d3dcompiler_47.dll -> stays marked unverified/custom because mixed slot remains.
        val payloadBytes = "official-dx9-mixed-check".toByteArray(Charsets.UTF_8)
        val payloadSha = Sha256Verifier.sha256Hex(payloadBytes)
        val fixturesDir = temp.newFolder("dx9_mixed_fixtures")
        File(fixturesDir, "d3dx9_35_x86.dll").writeBytes(createMinimalPeBytes(is64Bit = false))
        File(fixturesDir, "d3dx9_35_x64.dll").writeBytes(createMinimalPeBytes(is64Bit = true))
        File(fixturesDir, "d3dcompiler_35_x86.dll").writeBytes(createMinimalPeBytes(is64Bit = false))
        File(fixturesDir, "d3dcompiler_43_x64.dll").writeBytes(createMinimalPeBytes(is64Bit = true))
        installStubCabextract(manager, fixturesDir)

        withLocalHttpServer(
            contentLength = payloadBytes.size.toLong(),
            writeBody = { out -> out.write(payloadBytes); out.flush() },
        ) { port ->
            val spec = RuntimeComponentSpec(
                id = ShioriRuntimeManager.DIRECTX9_COMPONENT_ID,
                type = RuntimeComponentType.DIRECTX9,
                displayNameZh = "Microsoft DirectX 9.0c (D3DX9)",
                version = "Jun2010",
                requiredForMvp = false,
                urls = listOf("http://127.0.0.1:$port/official.exe"),
                expectedSha256 = payloadSha,
                approxSizeBytes = payloadBytes.size.toLong(),
                licenseSpdx = "Proprietary (Microsoft)",
                archiveFormat = "dx9-redist-exe",
            )
            assertTrue(manager.installComponentOnline(spec) {}.isSuccess)
            val mixedStatus = manager.getStatus()
            assertTrue(ShioriRuntimeManager.DIRECTX9_COMPONENT_ID in mixedStatus.installedIds)
            assertTrue(
                "Extra local d3dcompiler_47.dll remaining must keep custom provenance marker",
                ShioriRuntimeManager.DIRECTX9_COMPONENT_ID in mixedStatus.unverifiedCustomIds,
            )
        }
    }

    private suspend fun withLocalHttpServer(
        contentLength: Long,
        writeBody: (OutputStream) -> Unit,
        block: suspend (Int) -> Unit,
    ) {
        val server = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val worker = thread(isDaemon = true, name = "dx9-test-http") {
            while (!server.isClosed) {
                val client = runCatching { server.accept() }.getOrNull() ?: break
                runCatching {
                    client.use { sock ->
                        val reader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.US_ASCII))
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                        }
                        val out = sock.getOutputStream()
                        val headers = "HTTP/1.1 200 OK\r\n" +
                            "Content-Type: application/octet-stream\r\n" +
                            "Content-Length: $contentLength\r\n" +
                            "Connection: close\r\n\r\n"
                        out.write(headers.toByteArray(Charsets.US_ASCII))
                        out.flush()
                        writeBody(out)
                    }
                }
            }
        }
        try {
            block(server.localPort)
        } finally {
            runCatching { server.close() }
            worker.join(1_000)
        }
    }

    @Test
    fun unifiedLocalImportRoutesDx9FilesMarksCustomAndShioriPackRejectsDirectX9() {
        val filesDir = temp.newFolder("files_local_dx9")
        val cacheDir = temp.newFolder("cache_local_dx9")
        val manager = ShioriRuntimeManager(filesDir, cacheDir)

        val singleDll = temp.newFile("local_d3dx9_35.dll").apply { writeBytes(createMinimalPeBytes(is64Bit = false)) }
        val dllLabel = manager.importLocalPackageFileBlocking(singleDll, "d3dx9_35.dll")
        assertTrue(dllLabel.contains("DirectX 9.0c"))
        assertTrue(ShioriRuntimeManager.DIRECTX9_COMPONENT_ID in manager.getStatus().installedIds)
        assertTrue(ShioriRuntimeManager.DIRECTX9_COMPONENT_ID in manager.getStatus().unverifiedCustomIds)

        val zipFile = temp.newFile("custom_dx9_bundle.zip")
        writeZip(zipFile, listOf("x64/d3dcompiler_43.dll" to createMinimalPeBytes(is64Bit = true)))
        val zipLabel = manager.importLocalPackageFileBlocking(zipFile, "custom_dx9_bundle.zip")
        assertTrue(zipLabel.contains("DirectX 9.0c"))
        assertEquals(
            listOf("system32/d3dcompiler_43.dll", "syswow64/d3dx9_35.dll"),
            manager.listUserDirectX9InstalledFiles(),
        )

        // Open-source .shioripack must reject bundling proprietary DirectX 9.0c.
        val fakeDx9Payload = "not-allowed-in-shioripack".toByteArray(Charsets.UTF_8)
        val fakeSha = Sha256Verifier.sha256Hex(fakeDx9Payload)
        val badPack = temp.newFile("bad.shioripack")
        writeZip(
            badPack,
            listOf(
                "shioripack.json" to """{"schemaVersion":1,"packName":"bad","entries":[{"id":"directx9-jun2010","fileName":"dx9.exe","sizeBytes":${fakeDx9Payload.size},"sha256":"$fakeSha"}]}""".toByteArray(),
                "dx9.exe" to fakeDx9Payload,
            ),
        )
        val packErr = runCatching { manager.importLocalPackageFileBlocking(badPack, "bad.shioripack") }.exceptionOrNull()
        assertTrue(packErr is IllegalArgumentException)
        assertTrue(packErr?.message?.contains("开源离线底座包不支持打包专有 DirectX 9.0c") == true)
    }

    private fun seedInitializedPrefix(manager: ShioriRuntimeManager) {
        val imageFs = manager.getImageFsRoot()
        File(imageFs, "usr/lib").mkdirs()
        File(imageFs, "usr/etc/fonts/fonts.conf").apply { parentFile!!.mkdirs(); writeText("<fontconfig/>") }
        val winePrefix = File(manager.getPrefixDir(), ".wine")
        File(winePrefix, "drive_c/windows/Fonts/${CjkProfileGenerator.NOTO_CJK_FILENAME}").apply {
            parentFile!!.mkdirs()
            writeBytes(ByteArray(128))
        }
        File(winePrefix, "drive_c/windows/system32/kernel32.dll").apply { parentFile!!.mkdirs(); writeBytes(ByteArray(16)) }
        File(winePrefix, "drive_c/windows/syswow64/kernel32.dll").apply { parentFile!!.mkdirs(); writeBytes(ByteArray(16)) }
        File(winePrefix, "drive_c/windows/system32/locale.nls").apply { parentFile!!.mkdirs(); writeBytes(ByteArray(16)) }
        File(winePrefix, "user.reg").writeText("WINE REGISTRY Version 2\n")
        File(winePrefix, "system.reg").writeBytes(ByteArray(100_000) { 0x20 })
        File(winePrefix, ".update-timestamp").writeText("disable\n")
    }

    private fun installStubCabextract(manager: ShioriRuntimeManager, fixturesDir: File) {
        val bin = File(manager.getImageFsRoot(), "usr/bin/cabextract").apply { parentFile!!.mkdirs() }
        val script = """
            #!/bin/sh
            set -e
            if [ "${'$'}1" = "-l" ]; then
              target="${'$'}2"
              case "${'$'}target" in
                *.cab)
                  base=${'$'}(basename "${'$'}target")
                  case "${'$'}base" in
                    *d3dx9_35_x86*) printf "   1024 | 02.06.2010 05:21:16 | d3dx9_35.dll\n" ;;
                    *d3dx9_35_x64*) printf "   1024 | 02.06.2010 05:21:16 | d3dx9_35.dll\n" ;;
                    *d3dx10_35_x86*)
                      printf "   1024 | 02.06.2010 05:21:16 | d3dx10_35.dll\n"
                      printf "   1024 | 02.06.2010 05:21:16 | d3dcompiler_35.dll\n"
                      ;;
                    *d3dcompiler_43_x64*) printf "   1024 | 02.06.2010 05:21:16 | d3dcompiler_43.dll\n" ;;
                  esac
                  ;;
                *)
                  printf "   1024 | 02.06.2010 05:21:16 | AUG2007_d3dx9_35_x86.cab\n"
                  printf "   1024 | 02.06.2010 05:21:16 | AUG2007_d3dx9_35_x64.cab\n"
                  printf "   1024 | 02.06.2010 05:21:16 | AUG2007_d3dx10_35_x86.cab\n"
                  printf "   1024 | 02.06.2010 05:21:16 | Jun2010_D3DCompiler_43_x64.cab\n"
                  ;;
              esac
              exit 0
            fi
            outDir=""
            filter=""
            archive=""
            while [ "${'$'}#" -gt 0 ]; do
              case "${'$'}1" in
                -q|-L) shift ;;
                -d) outDir="${'$'}2"; shift 2 ;;
                -F) filter="${'$'}2"; shift 2 ;;
                *) archive="${'$'}1"; shift ;;
              esac
            done
            case "${'$'}archive" in
              *.cab)
                base=${'$'}(basename "${'$'}archive")
                case "${'$'}base" in
                  *d3dx9_35_x86*) cp "${fixturesDir.absolutePath}/d3dx9_35_x86.dll" "${'$'}outDir/d3dx9_35.dll" ;;
                  *d3dx9_35_x64*) cp "${fixturesDir.absolutePath}/d3dx9_35_x64.dll" "${'$'}outDir/d3dx9_35.dll" ;;
                  *d3dx10_35_x86*)
                    if [ "${'$'}filter" = "*d3dcompiler*.dll" ]; then
                      cp "${fixturesDir.absolutePath}/d3dcompiler_35_x86.dll" "${'$'}outDir/d3dcompiler_35.dll"
                    fi
                    ;;
                  *d3dcompiler_43_x64*) cp "${fixturesDir.absolutePath}/d3dcompiler_43_x64.dll" "${'$'}outDir/d3dcompiler_43.dll" ;;
                esac
                ;;
              *)
                touch "${'$'}outDir/aug2007_d3dx9_35_x86.cab"
                touch "${'$'}outDir/aug2007_d3dx9_35_x64.cab"
                touch "${'$'}outDir/aug2007_d3dx10_35_x86.cab"
                touch "${'$'}outDir/jun2010_d3dcompiler_43_x64.cab"
                ;;
            esac
            exit 0
        """.trimIndent() + "\n"
        bin.writeText(script, Charsets.UTF_8)
        bin.setExecutable(true)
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
