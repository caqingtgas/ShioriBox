package io.github.caqingtgas.shioribox.core.pe

import io.github.caqingtgas.shioribox.core.model.PeArchitecture
import io.github.caqingtgas.shioribox.core.model.PeInspectionResult
import io.github.caqingtgas.shioribox.core.rules.HotfixRulesHolder
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.Locale

/**
 * Inspect on-disk structures only; this does not load the executable or resolve its imports.
 * See https://learn.microsoft.com/en-us/windows/win32/debug/pe-format.
 */
object PeInspector {
    fun inspect(file: File): PeInspectionResult = guarded {
        if (!file.isFile) malformed("executable is not a regular file")
        RandomAccessFile(file, "r").use { parse(DiskSource(it)) }
    }

    fun inspect(bytes: ByteArray): PeInspectionResult = guarded { parse(ByteSource(bytes)) }

    /**
     * Lightweight COFF section-name check for Enigma Virtual Box single-file containers (`.enigma1` / `.enigma2`),
     * tolerating the overlapping virtual RVA ranges that cause strict PE import validation to reject EVB executables.
     */
    fun isEnigmaVirtualBox(file: File): Boolean = runCatching {
        if (!file.isFile || file.length() < 128L) return false
        RandomAccessFile(file, "r").use { raf ->
            val dos = ByteArray(64)
            raf.readFully(dos)
            if (dos.u16(0) != 0x5a4d) return false
            val peOffset = dos.u32(0x3c)
            if (peOffset < 64L || peOffset + 24L > raf.length()) return false
            raf.seek(peOffset)
            val coff = ByteArray(24)
            raf.readFully(coff)
            if (coff.u32(0) != 0x4550L) return false
            val sectionCount = coff.u16(6)
            val optionalSize = coff.u16(20)
            if (sectionCount !in 1..96 || optionalSize < 2) return false
            val tableOffset = peOffset + 24L + optionalSize.toLong()
            val tableSize = sectionCount * 40
            if (tableOffset + tableSize > raf.length()) return false
            raf.seek(tableOffset)
            val table = ByteArray(tableSize)
            raf.readFully(table)
            for (i in 0 until sectionCount) {
                val base = i * 40
                var len = 0
                while (len < 8 && table[base + len].toInt() != 0) len++
                val name = String(table, base, len, Charsets.US_ASCII).lowercase(Locale.ROOT)
                if (name.startsWith(".enigma") || name == "enigma1" || name == "enigma2") {
                    return true
                }
            }
            false
        }
    }.getOrDefault(false)

    private inline fun guarded(block: () -> PeInspectionResult): PeInspectionResult = try {
        block()
    } catch (e: MalformedPe) {
        PeInspectionResult(
            isValidPe = false,
            architecture = e.architecture,
            errorMessage = e.message,
            isPacked = e.isPacked,
            entryPointVa = e.entryPointVa,
        )
    } catch (_: IOException) {
        PeInspectionResult(isValidPe = false, errorMessage = "unable to read complete PE data")
    } catch (_: SecurityException) {
        PeInspectionResult(isValidPe = false, errorMessage = "unable to access executable")
    }

    private fun parse(source: Source): PeInspectionResult {
        val dos = source.read(0, 64)
        checkPe(dos.u16(0) == 0x5a4d, "missing MZ signature")
        val peOffset = dos.u32(0x3c)
        checkPe(peOffset >= 64, "invalid e_lfanew")
        val coff = source.read(peOffset, 24)
        checkPe(coff.u32(0) == 0x4550L, "missing PE signature")
        val arch = when (coff.u16(4)) {
            0x014c -> PeArchitecture.X86_32
            0x8664 -> PeArchitecture.X86_64
            0xaa64 -> PeArchitecture.ARM64
            else -> PeArchitecture.UNKNOWN
        }
        val sectionCount = coff.u16(6)
        checkPe(sectionCount in 1..96, "invalid section count")
        val optionalSize = coff.u16(20)
        checkPe(optionalSize >= 2, "missing optional header")
        val optional = source.read(peOffset + 24, optionalSize)
        val dirOffset = when (optional.u16(0)) {
            0x010b -> {
                checkPe(arch != PeArchitecture.X86_64 && arch != PeArchitecture.ARM64, "machine/PE32 mismatch")
                96
            }
            0x020b -> {
                checkPe(arch != PeArchitecture.X86_32, "machine/PE32+ mismatch")
                112
            }
            else -> malformed("unrecognized optional header magic")
        }
        checkPe(optionalSize >= dirOffset, "truncated optional header")
        // Header + machine/PE magic are mutually validated; preserve architecture and entry point VA
        // if later section/import-table checks reject a fan-patched or packed binary.
        val verifiedArch = arch
        val entryPointRva = optional.u32(16)
        val imageBase = if (dirOffset == 112) optional.u64(24) else optional.u32(28)
        val verifiedEntryPointVa = if (entryPointRva > 0L && imageBase > 0L && entryPointRva <= Long.MAX_VALUE - imageBase) {
            imageBase + entryPointRva
        } else null
        var detectedPacked = false
        try {
            val dirCount = optional.u32(dirOffset - 4)
            checkPe(dirCount <= (optionalSize - dirOffset) / 8, "truncated data directory table")
            val headerSize = optional.u32(60)
            val sectionTableOffset = peOffset + 24 + optionalSize
            val sectionTableSize = sectionCount * 40
            checkPe(headerSize >= sectionTableOffset + sectionTableSize && headerSize <= source.size, "invalid SizeOfHeaders")
            val table = source.read(sectionTableOffset, sectionTableSize)
            val extraPackerSections = HotfixRulesHolder.current()?.packerSectionNames
                .orEmpty()
                .mapNotNull { it.trim().lowercase(Locale.ROOT).takeIf(String::isNotEmpty) }
                .toSet()
            detectedPacked = (0 until sectionCount).any { index ->
                val base = index * 40
                var len = 0
                while (len < 8 && table[base + len].toInt() != 0) len++
                isPackerSectionName(
                    String(table, base, len, Charsets.US_ASCII).lowercase(Locale.ROOT),
                    extraPackerSections,
                )
            }
            val sections = (0 until sectionCount).map { index ->
                val base = index * 40
                Section(
                    table.u32(base + 12), table.u32(base + 8), table.u32(base + 20), table.u32(base + 16)
                ).also {
                    checkPe(it.rva + it.size <= RVA_SPACE, "section RVA range wraps")
                    if (it.rawSize > 0) {
                        checkPe(it.rawOffset >= headerSize, "section raw data overlaps headers")
                        source.checkRange(it.rawOffset, it.rawSize)
                    }
                }
            }.filter { it.size > 0 }.sortedBy { it.rva }
            var previousEnd = headerSize
            for (s in sections) {
                checkPe(s.rva >= previousEnd, "ambiguous section RVA ranges")
                previousEnd = s.rva + s.size
            }
            val map = RvaMap(headerSize, sections)
            fun directory(index: Int): Directory? {
                if (index >= dirCount) return null
                val pos = dirOffset + index * 8
                val rva = optional.u32(pos)
                val size = optional.u32(pos + 4)
                if (rva == 0L && size == 0L) return null
                checkPe(rva != 0L && size != 0L, "incomplete directory #$index")
                return Directory(map.offset(rva, size), size)
            }

            val imports = directory(1)?.let { readImports(source, map, it) }.orEmpty()
            val delayed = directory(13)?.let { readImports(source, map, it, delayImageBase = imageBase) }.orEmpty()
            val dependencies = imports + delayed
            val isDotNet = directory(14)?.let { clr ->
                checkPe(clr.size >= CLR_HEADER_SIZE, "truncated CLR header")
                val cb = source.read(clr.offset, 4).u32(0)
                checkPe(cb >= CLR_HEADER_SIZE && cb <= clr.size, "invalid CLR header size")
                true
            } ?: false
            return PeInspectionResult(
                isValidPe = true,
                architecture = arch,
                isDotNet = isDotNet,
                importedDlls = imports,
                delayImportedDlls = delayed,
                requiresVcRedist = dependencies.any { it.startsWith("msvcp") || it.startsWith("vcruntime") || it.startsWith("msvcr") },
                requiresD3dx9 = dependencies.any { it.startsWith("d3dx9_") },
                usesDirectDraw = "ddraw.dll" in dependencies,
                usesDirect3d9 = "d3d9.dll" in dependencies,
                usesDirect3d11 = "d3d11.dll" in dependencies,
                isPacked = detectedPacked,
                entryPointVa = verifiedEntryPointVa,
            )
        } catch (e: MalformedPe) {
            throw MalformedPe(e.message ?: "malformed PE structure", verifiedArch, detectedPacked, verifiedEntryPointVa)
        }
    }

    private fun readImports(source: Source, map: RvaMap, table: Directory, delayImageBase: Long? = null): List<String> {
        val names = linkedSetOf<String>()
        val byRva = mutableMapOf<Long, String>()
        val stride = if (delayImageBase == null) 20 else 32
        val descriptorCount = minOf(table.size / stride, MAX_IMPORTS.toLong() + 1).toInt()
        // One bounded read even for a malformed Directory.Size advertising gigabytes.
        val descriptors = source.read(table.offset, descriptorCount * stride)
        for (i in 0 until descriptorCount) {
            val p = i * stride
            if ((0 until stride step 4).all { descriptors.u32(p + it) == 0L }) return names.toList()
            checkPe(i < MAX_IMPORTS, "import descriptor limit exceeded")
            val nameRva = if (delayImageBase == null) {
                descriptors.u32(p + 12)
            } else {
                // ImgDelayDescr uses DWORDs even in PE32+. Old descriptors contain a VA.
                val name = descriptors.u32(p + 4)
                when (descriptors.u32(p)) {
                    1L -> name
                    0L -> {
                        checkPe(delayImageBase in 0 until name, "invalid delay import name VA")
                        name - delayImageBase
                    }
                    else -> malformed("unsupported delay import attributes")
                }
            }
            checkPe(nameRva != 0L, "import descriptor has no DLL name")
            names.add(byRva.getOrPut(nameRva) {
                val span = map.span(nameRva)
                val data = source.read(span.offset, minOf(span.size, MAX_DLL_NAME.toLong() + 1).toInt())
                val end = data.indexOf(0)
                checkPe(end > 0, "empty or unterminated import DLL name")
                checkPe((0 until end).all { data[it].toInt() in 32..126 }, "invalid import DLL name")
                String(data, 0, end, Charsets.US_ASCII).lowercase(Locale.ROOT)
            })
        }
        malformed("import descriptor table has no terminator")
    }

    private class RvaMap(private val headerSize: Long, private val sections: List<Section>) {
        fun span(rva: Long): Directory {
            if (rva < headerSize) return Directory(rva, headerSize - rva)
            val s = sections.firstOrNull { rva >= it.rva && rva - it.rva < it.rawSize }
                ?: malformed("RVA has no file-backed bytes")
            val relative = rva - s.rva
            return Directory(s.rawOffset + relative, s.rawSize - relative)
        }

        fun offset(rva: Long, length: Long): Long {
            val span = span(rva)
            checkPe(length <= span.size, "directory exceeds file-backed RVA range")
            return span.offset
        }
    }

    private data class Section(val rva: Long, val virtualSize: Long, val rawOffset: Long, val rawSize: Long) {
        val size: Long get() = maxOf(virtualSize, rawSize)
    }

    private data class Directory(val offset: Long, val size: Long)

    private interface Source {
        val size: Long
        fun read(offset: Long, length: Int): ByteArray
        fun checkRange(offset: Long, length: Long) {
            checkPe(offset >= 0 && length >= 0 && offset <= size && length <= size - offset, "truncated or out-of-bounds PE data")
        }
    }

    private class ByteSource(private val data: ByteArray) : Source {
        override val size = data.size.toLong()
        override fun read(offset: Long, length: Int): ByteArray {
            checkRange(offset, length.toLong())
            return data.copyOfRange(offset.toInt(), offset.toInt() + length)
        }
    }

    private class DiskSource(private val file: RandomAccessFile) : Source {
        override val size = file.length()
        override fun read(offset: Long, length: Int): ByteArray {
            checkRange(offset, length.toLong())
            file.seek(offset)
            return ByteArray(length).also { file.readFully(it) }
        }
    }

    private fun isPackerSectionName(lowerName: String, extraPackerSections: Set<String> = emptySet()): Boolean =
        lowerName in extraPackerSections ||
            lowerName.startsWith(".enigma") ||
            lowerName == "enigma1" ||
            lowerName == "enigma2" ||
            lowerName.startsWith(".upx") ||
            lowerName == "upx0" ||
            lowerName == "upx1" ||
            lowerName == "upx2" ||
            lowerName == ".aspack" ||
            lowerName == ".adata" ||
            lowerName.startsWith(".mpress") ||
            lowerName.startsWith(".vmp") ||
            lowerName == ".themida" ||
            lowerName == "pec1" ||
            lowerName == "pec2" ||
            lowerName == ".petite"

    private fun ByteArray.u8(at: Int) = this[at].toInt() and 0xff
    private fun ByteArray.u16(at: Int) = u8(at) or (u8(at + 1) shl 8)
    private fun ByteArray.u32(at: Int) = u16(at).toLong() or (u16(at + 2).toLong() shl 16)
    private fun ByteArray.u64(at: Int) = u32(at) or (u32(at + 4) shl 32)
    private fun checkPe(condition: Boolean, reason: String) { if (!condition) malformed(reason) }
    private fun malformed(reason: String): Nothing = throw MalformedPe(reason)
    private class MalformedPe(
        reason: String,
        val architecture: PeArchitecture = PeArchitecture.UNKNOWN,
        val isPacked: Boolean = false,
        val entryPointVa: Long? = null,
    ) : RuntimeException(reason)

    private const val RVA_SPACE = 0x1_0000_0000L
    private const val CLR_HEADER_SIZE = 72L
    private const val MAX_IMPORTS = 4096
    private const val MAX_DLL_NAME = 4096
}
