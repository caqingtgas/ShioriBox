package io.github.caqingtgas.shioribox.core

import io.github.caqingtgas.shioribox.core.model.PeArchitecture
import io.github.caqingtgas.shioribox.core.pe.PeInspector
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder.LITTLE_ENDIAN
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class PeInspectorTest {
    @TempDir lateinit var dir: Path

    @Test
    fun pe32NormalizesImportsAndDerivesDependencyFlags() {
        val bytes = pe(imports = listOf("D3D9.DLL", "MSVCP140.dll", "ddraw.dll", "D3DX9_43.dll", "d3d9.dll", "VCRUNTIME140_1.dll"))
        val result = PeInspector.inspect(bytes)
        assertTrue(result.isValidPe, result.errorMessage)
        assertEquals(PeArchitecture.X86_32, result.architecture)
        assertEquals(0x402000L, result.entryPointVa)
        assertEquals(listOf("d3d9.dll", "msvcp140.dll", "ddraw.dll", "d3dx9_43.dll", "vcruntime140_1.dll"), result.importedDlls)
        assertTrue(result.requiresVcRedist && result.requiresD3dx9 && result.usesDirect3d9 && result.usesDirectDraw)
        assertFalse(result.isDotNet || result.usesDirect3d11)
        val executable = dir.resolve("game.exe").toFile().also { it.writeBytes(bytes) }
        assertEquals(result, PeInspector.inspect(executable))
    }

    @Test
    fun pe32PlusHasDifferentDirectoryOffsetAndValidClr() {
        val result = PeInspector.inspect(pe(64, 0x8664, listOf("D3D11.DLL", "UnityPlayer.dll"), clr = true))
        assertTrue(result.isValidPe, result.errorMessage)
        assertEquals(PeArchitecture.X86_64, result.architecture)
        assertEquals(0x1_4000_2000L, result.entryPointVa)
        assertTrue(result.isDotNet && result.usesDirect3d11)
        assertFalse(result.usesDirect3d9 || result.requiresVcRedist)
        assertEquals(PeArchitecture.ARM64, PeInspector.inspect(pe(64, 0xaa64)).architecture)
        assertEquals(PeArchitecture.UNKNOWN, PeInspector.inspect(pe(32, 0x01c4)).architecture)
        assertTrue(PeInspector.inspect(pe()).isValidPe)
    }

    @Test
    fun rejectsTruncationAndUnreadableFileAsStructuredErrors() {
        val clean = pe(imports = listOf("kernel32.dll"))
        listOf(byteArrayOf(), byteArrayOf(77, 90), ByteArray(100), clean.copyOf(0x88),
            clean.copyOf(0x125), clean.copyOf(0x1ff), clean.copyOf(clean.lastIndex)).forEach {
            assertInvalid(it)
        }
        assertFalse(PeInspector.inspect(File(dir.toFile(), "missing.exe")).isValidPe)
    }

    @Test
    fun rejectsInvalidHeaderAndOutOfBoundsOrUnterminatedImports() {
        val example = pe(imports = listOf("user32.dll"))
        fun mutated(edit: ByteBuffer.() -> Unit): ByteArray = example.clone().also { ByteBuffer.wrap(it).order(LITTLE_ENDIAN).edit() }
        assertInvalid(mutated { putInt(0x3c, -1) })
        assertInvalid(mutated { putInt(0x80, 0) })
        assertInvalid(mutated { putInt(0x80 + 24 + 92, 0x7fffffff) }) // Directory table capacity
        assertInvalid(mutated { putInt(0x80 + 24 + 96 + 12, 19) }) // Descriptor table too short
        assertInvalid(mutated { putInt(0x200 + 12, 0x1fff) }) // Unmapped or virtual-only name
        assertInvalid(mutated { putInt(0x200 + 12, 0) })
        assertInvalid(mutated { putInt(0x200 + 20 + 12, 0x1200) }) // Missing null descriptor
        assertInvalid(mutated {
            putInt(0x200 + 12, 0x13ff)
            put(0x5ff, 65)
        }) // No NUL within section's file-backed range
    }

    @Test
    fun preservesVerifiedArchitectureWhenPatchedSectionsFailStrictValidation() {
        val patched32 = pe(bits = 32, machine = 0x014c, imports = listOf("user32.dll")).also { bytes ->
            // Simulate a fan-translation patcher whose appended section overlaps the previous virtual range.
            ByteBuffer.wrap(bytes).order(LITTLE_ENDIAN).putInt(0x80 + 24 + 0xe0 + 40 + 12, 0x1200)
        }
        val res32 = PeInspector.inspect(patched32)
        assertFalse(res32.isValidPe)
        assertEquals(PeArchitecture.X86_32, res32.architecture)
        assertEquals(0x402000L, res32.entryPointVa)

        val mismatched = pe(bits = 32, machine = 0x014c).also { bytes ->
            ByteBuffer.wrap(bytes).order(LITTLE_ENDIAN).putShort(0x80 + 24, 0x020b.toShort())
        }
        val resMismatch = PeInspector.inspect(mismatched)
        assertFalse(resMismatch.isValidPe)
        assertEquals(PeArchitecture.UNKNOWN, resMismatch.architecture)
        assertNull(resMismatch.entryPointVa)
    }

    private fun delayed(bits: Int, va: Boolean): ByteArray {
        val bytes = pe(bits, if (bits == 64) 0x8664 else 0x14c, listOf("kernel32.dll"))
        val b = ByteBuffer.wrap(bytes).order(LITTLE_ENDIAN)
        val slot = 0x80 + 24 + (if (bits == 64) 112 else 96) + 13 * 8
        b.putInt(slot, 0x2100).putInt(slot + 4, 32 * 5)
        listOf("D3D9.DLL", "d3dx9_43.dll", "VCRUNTIME140.dll", "d3d9.dll").forEachIndexed { i, dll ->
            b.putInt(0x700 + 32 * i, if (va) 0 else 1)
            b.putInt(0x704 + 32 * i, (if (va) 0x402200 else 0x2200) + 32 * i)
            dll.toByteArray().copyInto(bytes, 0x800 + 32 * i)
        }
        return bytes
    }

    @Test
    fun separatesImportsAndCombinesDependencyFlagsForDelayRvaAndLegacyVa() {
        for ((bits, va) in listOf(32 to true, 32 to false, 64 to false)) {
            val result = PeInspector.inspect(delayed(bits, va))
            assertTrue(result.isValidPe, result.errorMessage)
            assertEquals(listOf("kernel32.dll"), result.importedDlls)
            assertEquals(listOf("d3d9.dll", "d3dx9_43.dll", "vcruntime140.dll"), result.delayImportedDlls)
            assertTrue(result.usesDirect3d9 && result.requiresD3dx9 && result.requiresVcRedist)
        }
    }

    @Test
    fun rejectsInvalidDelayVaAttributesAndTruncatedTerminatorWithoutLosingEntryPoint() {
        for ((offset, value) in listOf(0x704 to 42, 0x700 to 2, 0x704 to -1, (0x98 + 96 + 13 * 8 + 4) to 128)) {
            val bytes = delayed(32, true)
            ByteBuffer.wrap(bytes).order(LITTLE_ENDIAN).putInt(offset, value)
            val result = PeInspector.inspect(bytes)
            assertFalse(result.isValidPe)
            assertEquals(PeArchitecture.X86_32, result.architecture)
            assertEquals(0x402000L, result.entryPointVa)
        }
    }

    private fun assertInvalid(bytes: ByteArray) {
        val result = PeInspector.inspect(bytes)
        assertFalse(result.isValidPe)
        assertFalse(result.errorMessage.isNullOrBlank())
    }

    private fun pe(bits: Int = 32, machine: Int = 0x014c, imports: List<String> = emptyList(), clr: Boolean = false): ByteArray {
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
        b.putInt(pe, 0x4550)
        b.putShort(pe + 4, machine.toShort())
        b.putShort(pe + 6, 2)
        b.putShort(pe + 20, optionalSize.toShort())
        b.putShort(pe + 22, 0x0002.toShort())
        b.putShort(optional, (if (bits == 64) 0x020b else 0x010b).toShort())
        b.putInt(optional + 16, 0x2000) // AddressOfEntryPoint
        b.putInt(optional + 20, 0x2000)
        if (bits == 64) b.putLong(optional + 24, 0x1_4000_0000L)
        else { b.putInt(optional + 24, 0x1000); b.putInt(optional + 28, 0x400000) }
        b.putInt(optional + 32, 0x1000) // SectionAlignment
        b.putInt(optional + 36, 0x200) // FileAlignment
        b.putInt(optional + 56, 0x3000) // SizeOfImage
        b.putInt(optional + 60, 0x200) // SizeOfHeaders
        b.putShort(optional + 68, 2) // GUI
        b.putInt(dirs - 4, 16)
        ascii(section, ".idata")
        b.putInt(section + 8, 0x500) // A 0x100-byte virtual tail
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
                if (bits == 64) {
                    b.putLong(0x200 + thunk, hintName.toLong())
                    b.putLong(0x210 + thunk, hintName.toLong())
                } else {
                    b.putInt(0x200 + thunk, hintName)
                    b.putInt(0x210 + thunk, hintName)
                }
                ascii(0x200 + names, name)
                ascii(0x200 + hintName - 0x1000 + 2, "Sample")
                names += name.length + 1
            }
        }
        if (clr) {
            b.putInt(dirs + 14 * 8, 0x2080)
            b.putInt(dirs + 14 * 8 + 4, 72)
            b.putInt(0x680, 72)
            b.putShort(0x684, 2)
            b.putShort(0x686, 5)
            b.putInt(0x688, 0x20e0)
            b.putInt(0x68c, 32)
            b.putInt(0x690, 1)
            b.putInt(0x6e0, 0x424a5342) // ECMA metadata signature, not executed.
        }
        return bytes
    }
}
