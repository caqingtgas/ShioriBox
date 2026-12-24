package io.github.caqingtgas.shioribox.core

import io.github.caqingtgas.shioribox.core.dll.DirectX9DllValidator
import io.github.caqingtgas.shioribox.core.dll.DirectX9TargetArch
import io.github.caqingtgas.shioribox.core.dll.ValidatedDirectX9Dll
import io.github.caqingtgas.shioribox.core.pe.PeInspector
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder.LITTLE_ENDIAN
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class DirectX9DllValidatorTest {
    @TempDir lateinit var temp: Path

    @Test
    fun whitelistsOnlyFlatD3dx9AndD3dcompilerTwoDigitDllNames() {
        for (valid in listOf("d3dx9_24.dll", "d3dx9_35.dll", "D3DX9_43.DLL", "d3dcompiler_43.dll", "D3DCompiler_47.dll", " d3dx9_35.dll ")) {
            assertTrue(DirectX9DllValidator.isWhitelistedDllName(valid), valid)
        }
        assertEquals("d3dx9_35", DirectX9DllValidator.normalizedBaseName("D3DX9_35.DLL"))
        assertEquals("d3dcompiler_47", DirectX9DllValidator.normalizedBaseName("D3DCompiler_47.dll"))

        val rejected = listOf(
            "", "   ", "d3d9.dll", "d3d11.dll", "dxgi.dll", "ddraw.dll", "kernel32.dll",
            "d3dx9_43.exe", "d3dx9_4.dll", "d3dx9_100.dll", "d3dcompiler.dll",
            "sub/d3dx9_35.dll", "sub\\d3dx9_35.dll", "../d3dx9_35.dll", "..\\d3dx9_35.dll",
            "C:d3dx9_35.dll", "d3dx9_35.dll\u0000", "d3dx9_35.dll\n", "d3dx9_35..dll",
        )
        for (bad in rejected) {
            assertFalse(DirectX9DllValidator.isWhitelistedDllName(bad), bad)
            assertNull(DirectX9DllValidator.normalizedBaseName(bad), bad)
        }
    }

    @Test
    fun validatesSyntheticNativePe32AndPe64WhitelistedDlls() {
        val dx9Pe32 = temp.resolve("D3DX9_35.DLL").toFile().apply { writeBytes(pe(bits = 32, machine = 0x014c)) }
        val compilerPe64 = temp.resolve("D3DCompiler_47.dll").toFile().apply { writeBytes(pe(bits = 64, machine = 0x8664)) }

        assertFalse(DirectX9DllValidator.isWineBuiltinPe(dx9Pe32))
        assertEquals(
            ValidatedDirectX9Dll("d3dx9_35.dll", "d3dx9_35", DirectX9TargetArch.X86_32),
            DirectX9DllValidator.validateNativeDll(dx9Pe32),
        )
        assertEquals(
            ValidatedDirectX9Dll("d3dcompiler_47.dll", "d3dcompiler_47", DirectX9TargetArch.X86_64),
            DirectX9DllValidator.validateNativeDll(compilerPe64),
        )

        val staged = temp.resolve("import-staging.tmp").toFile().apply { writeBytes(pe(bits = 32, machine = 0x014c)) }
        assertNull(DirectX9DllValidator.validateNativeDll(staged))
        assertEquals(
            ValidatedDirectX9Dll("d3dx9_43.dll", "d3dx9_43", DirectX9TargetArch.X86_32),
            DirectX9DllValidator.validateNativeDll(staged, expectedFileName = "D3DX9_43.DLL"),
        )
    }

    @Test
    fun rejectsNonWhitelistedCoreDllsAndPathTraversalEvenWithValidPeBytes() {
        val validBytes = pe(bits = 32, machine = 0x014c)
        for (name in listOf("d3d9.dll", "d3d11.dll", "dxgi.dll", "ddraw.dll", "kernel32.dll")) {
            val file = temp.resolve(name).toFile().apply { writeBytes(validBytes) }
            assertNull(DirectX9DllValidator.validateNativeDll(file), name)
        }
        val cleanFile = temp.resolve("d3dx9_35.dll").toFile().apply { writeBytes(validBytes) }
        assertNull(DirectX9DllValidator.validateNativeDll(cleanFile, expectedFileName = "../d3dx9_35.dll"))
        assertNull(DirectX9DllValidator.validateNativeDll(cleanFile, expectedFileName = "sub/d3dx9_35.dll"))
    }

    @Test
    fun rejectsWineBuiltinAndPlaceholderPeStubs() {
        val builtin = temp.resolve("d3dx9_35.dll").toFile().apply {
            writeBytes(pe(bits = 32, machine = 0x014c, dosStubText = "Wine builtin DLL"))
        }
        assertTrue(PeInspector.inspect(builtin).isValidPe)
        assertTrue(DirectX9DllValidator.isWineBuiltinPe(builtin))
        assertNull(DirectX9DllValidator.validateNativeDll(builtin))

        val placeholder = temp.resolve("d3dcompiler_47.dll").toFile().apply {
            writeBytes(pe(bits = 64, machine = 0x8664, dosStubText = "wine placeholder dll"))
        }
        assertTrue(PeInspector.inspect(placeholder).isValidPe)
        assertTrue(DirectX9DllValidator.isWineBuiltinPe(placeholder))
        assertNull(DirectX9DllValidator.validateNativeDll(placeholder))
    }

    @Test
    fun rejectsSymlinksWithoutFollowingTargets() {
        val validTarget = temp.resolve("target-native.bin").toFile().apply { writeBytes(pe(bits = 32, machine = 0x014c)) }
        val wineTarget = temp.resolve("target-wine.bin").toFile().apply {
            writeBytes(pe(bits = 32, machine = 0x014c, dosStubText = "Wine builtin DLL"))
        }
        val nativeLink = temp.resolve("d3dx9_35.dll")
        val wineLink = temp.resolve("d3dcompiler_47.dll")
        assumeTrue(runCatching {
            Files.createSymbolicLink(nativeLink, validTarget.toPath())
            Files.createSymbolicLink(wineLink, wineTarget.toPath())
            true
        }.getOrDefault(false), "host cannot create symbolic links")
        assertNull(DirectX9DllValidator.validateNativeDll(nativeLink.toFile()))
        assertFalse(DirectX9DllValidator.isWineBuiltinPe(wineLink.toFile()))
        assertNull(DirectX9DllValidator.validateNativeDll(wineLink.toFile()))
    }

    @Test
    fun rejectsDirectoriesInvalidSizesCorruptFilesAndUnsupportedArchitectures() {
        val dirAsDll = temp.resolve("d3dx9_42.dll").toFile().apply { mkdir() }
        assertFalse(DirectX9DllValidator.isWineBuiltinPe(dirAsDll))
        assertNull(DirectX9DllValidator.validateNativeDll(dirAsDll))
        assertNull(DirectX9DllValidator.validateNativeDll(File(temp.toFile(), "d3dx9_41.dll")))

        val tiny = temp.resolve("d3dx9_25.dll").toFile().apply { writeBytes(ByteArray(64)) }
        assertNull(DirectX9DllValidator.validateNativeDll(tiny))

        val oversized = temp.resolve("d3dx9_26.dll").toFile().apply {
            RandomAccessFile(this, "rw").use { it.setLength(DirectX9DllValidator.MAX_SINGLE_DLL_BYTES + 1) }
        }
        assertNull(DirectX9DllValidator.validateNativeDll(oversized))

        val corrupt = temp.resolve("d3dx9_27.dll").toFile().apply { writeBytes(ByteArray(512) { 0x42 }) }
        assertNull(DirectX9DllValidator.validateNativeDll(corrupt))

        val arm64Pe = temp.resolve("d3dx9_28.dll").toFile().apply { writeBytes(pe(bits = 64, machine = 0xaa64)) }
        assertTrue(PeInspector.inspect(arm64Pe).isValidPe)
        assertNull(DirectX9DllValidator.validateNativeDll(arm64Pe))

        val unknownMachinePe = temp.resolve("d3dx9_29.dll").toFile().apply { writeBytes(pe(bits = 32, machine = 0x01c4)) }
        assertTrue(PeInspector.inspect(unknownMachinePe).isValidPe)
        assertNull(DirectX9DllValidator.validateNativeDll(unknownMachinePe))

        // Valid PE executable without IMAGE_FILE_DLL (0x2000) must be rejected even if renamed to d3dx9_*.dll.
        val renamedExe = temp.resolve("d3dx9_30.dll").toFile().apply {
            writeBytes(pe(bits = 32, machine = 0x014c, characteristics = 0x0102))
        }
        assertTrue(PeInspector.inspect(renamedExe).isValidPe)
        assertNull(DirectX9DllValidator.validateNativeDll(renamedExe))
    }

    private fun pe(
        bits: Int = 32,
        machine: Int = 0x014c,
        dosStubText: String? = null,
        characteristics: Int = 0x2002,
    ): ByteArray {
        val bytes = ByteArray(0xa00)
        val b = ByteBuffer.wrap(bytes).order(LITTLE_ENDIAN)
        val pe = 0x80
        val optional = pe + 24
        val optionalSize = if (bits == 64) 0xf0 else 0xe0
        val dirs = optional + if (bits == 64) 112 else 96
        val section = optional + optionalSize
        fun ascii(offset: Int, value: String) = value.toByteArray(Charsets.US_ASCII).copyInto(bytes, offset)
        b.putShort(0, 0x5a4d.toShort())
        b.putInt(0x3c, pe)
        if (dosStubText != null) ascii(0x40, dosStubText)
        b.putInt(pe, 0x4550)
        b.putShort(pe + 4, machine.toShort())
        b.putShort(pe + 6, 2)
        b.putShort(pe + 20, optionalSize.toShort())
        b.putShort(pe + 22, characteristics.toShort())
        b.putShort(optional, (if (bits == 64) 0x020b else 0x010b).toShort())
        b.putInt(optional + 16, 0x2000)
        b.putInt(optional + 20, 0x2000)
        if (bits == 64) b.putLong(optional + 24, 0x1_4000_0000L)
        else { b.putInt(optional + 24, 0x1000); b.putInt(optional + 28, 0x400000) }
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
        return bytes
    }
}
