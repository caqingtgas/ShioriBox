package io.github.caqingtgas.shioribox.core.pe

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream

data class IconExtractionDiagnostic(val pngBytes: ByteArray?, val reason: String)

/** Reads icon resources from the file on disk; neither loads nor executes the PE. */
object PeIconExtractor {
    fun extractBestIconPng(exeFile: File): ByteArray? = extractBestIconWithDiagnostic(exeFile).pngBytes

    fun extractBestIconWithDiagnostic(file: File): IconExtractionDiagnostic = guarded {
        if (!file.isFile) return@guarded failure("file-unreadable")
        RandomAccessFile(file, "r").use { input ->
            extract(Source(input.length()) { offset, length ->
                input.seek(offset)
                ByteArray(length).also { input.readFully(it) }
            })
        }
    }

    fun extractBestIconPng(bytes: ByteArray): ByteArray? = guarded {
        extract(Source(bytes.size.toLong()) { offset, length ->
            bytes.copyOfRange(offset.toInt(), offset.toInt() + length)
        })
    }.pngBytes

    private fun failure(reason: String) = IconExtractionDiagnostic(null, reason)

    private inline fun guarded(block: () -> IconExtractionDiagnostic): IconExtractionDiagnostic = try {
        block()
    } catch (_: InvalidPe) {
        failure("not-pe-or-truncated")
    } catch (_: EOFException) {
        failure("not-pe-or-truncated")
    } catch (_: IOException) {
        failure("file-unreadable")
    } catch (_: SecurityException) {
        failure("file-unreadable")
    }

    private fun extract(source: Source): IconExtractionDiagnostic {
        val dos = source.read(0, 64)
        if (dos.u16(0) != 0x5a4d) throw InvalidPe()
        val peOffset = dos.u32(0x3c)
        if (peOffset < 64) throw InvalidPe()
        val coff = source.read(peOffset, 24)
        if (coff.u32(0) != 0x4550L) throw InvalidPe()
        val sectionCount = coff.u16(6)
        val optionalSize = coff.u16(20)
        if (sectionCount !in 1..96 || optionalSize < 2) throw InvalidPe()
        val optional = source.read(peOffset + 24, optionalSize)
        val directories = when (optional.u16(0)) {
            0x010b -> 96
            0x020b -> 112
            else -> throw InvalidPe()
        }
        if (optionalSize < directories) throw InvalidPe()
        if (optional.u32(directories - 4) <= 2) return failure("no-rsrc-directory")
        if (optionalSize < directories + 24) throw InvalidPe()
        val resourceRva = optional.u32(directories + 16)
        val resourceSize = optional.u32(directories + 20)
        if (resourceRva == 0L || resourceSize < 16) return failure("no-rsrc-directory")

        val tableOffset = peOffset + 24 + optionalSize
        val table = source.read(tableOffset, sectionCount * 40)
        val headerEnd = tableOffset + table.size
        val sections = List(sectionCount) { i ->
            val p = i * 40
            val name = String(table, p, 8, Charsets.US_ASCII).trimEnd('\u0000')
            Section(name, table.u32(p + 12), table.u32(p + 20), table.u32(p + 16))
        }.filter { it.raw >= headerEnd && it.size > 0 && it.raw + it.size <= source.size }
            .sortedBy { section ->
                when {
                    section.name.equals(".rsrc", true) -> 0
                    section.name.startsWith(".enigma", true) || section.name.startsWith("enigma", true) -> 2
                    else -> 1
                }
            }
        // Resolve only file-backed resource addresses; unrelated virtual sections may overlap.
        val resourceSection = sections.firstOrNull { it.offset(resourceRva, resourceSize) != null }
            ?: return failure("no-rsrc-directory")
        val resourceOffset = resourceSection.offset(resourceRva, resourceSize) ?: return failure("no-rsrc-directory")
        val resources = ResourceTree(source, resourceOffset, resourceSize) { rva, size ->
            resourceSection.offset(rva, size) ?: sections.firstNotNullOfOrNull { it.offset(rva, size) }
        }
        return resources.bestIcon()
    }

    private data class Section(val name: String, val rva: Long, val raw: Long, val size: Long) {
        fun offset(address: Long, length: Long): Long? {
            val delta = address - rva
            return if (delta >= 0 && length <= size - delta && address + length <= RVA_LIMIT) raw + delta else null
        }
    }

    private class ResourceTree(
        private val source: Source,
        private val base: Long,
        private val size: Long,
        private val mapRva: (Long, Long) -> Long?
    ) {
        private var entriesLeft = MAX_RESOURCE_ENTRIES
        private var groupEntriesLeft = MAX_RESOURCE_ENTRIES

        fun bestIcon(): IconExtractionDiagnostic {
            val groups = mutableListOf<Leaf>()
            val icons = mutableMapOf<Int, MutableList<Leaf>>()
            val types = entries(0)
            if (types.none { it.id == RT_GROUP_ICON }) return failure("no-rt-group-icon")
            for (type in types) {
                if (!type.directory || type.target == 0L || (type.id != RT_GROUP_ICON && type.id != RT_ICON)) continue
                for (item in entries(type.target)) {
                    if (!item.directory || item.target == 0L || item.target == type.target) continue
                    if (type.id == RT_ICON && item.id == null) continue
                    for (language in entries(item.target)) {
                        if (language.directory || language.id == null) continue
                        val record = read(language.target, 16) ?: continue
                        val length = record.u32(4)
                        val limit = if (type.id == RT_GROUP_ICON) MAX_GROUP_BYTES else MAX_PAYLOAD
                        val dataRva = record.u32(0)
                        if (dataRva == 0L || length !in 1L..limit.toLong()) continue
                        val offset = mapRva(dataRva, length) ?: continue
                        val leaf = Leaf(language.id, offset, length.toInt())
                        if (type.id == RT_GROUP_ICON) groups.add(leaf)
                        else icons.getOrPut(item.id ?: continue) { mutableListOf() }.add(leaf)
                    }
                }
            }

            val candidates = groups.flatMap(::groupCandidates).sortedWith(
                compareByDescending<Candidate> { it.width in 48..256 && it.height in 48..256 }
                    .thenByDescending { it.bits }
                    .thenByDescending { it.width * it.height }
            )
            val triedIds = mutableSetOf<Int>()
            val triedPayloads = mutableSetOf<Pair<Long, Int>>()
            var remainingBytes = MAX_TOTAL_PAYLOAD
            for (candidate in candidates) {
                if (!triedIds.add(candidate.id)) continue
                val alternatives = icons[candidate.id].orEmpty().sortedBy {
                    when (it.language) { candidate.language -> 0; 0 -> 1; else -> 2 }
                }
                for (leaf in alternatives) {
                    if (leaf.length > remainingBytes || !triedPayloads.add(leaf.offset to leaf.length)) continue
                    remainingBytes -= leaf.length
                    val payload = source.read(leaf.offset, leaf.length)
                    if (payload.hasPngSignature()) {
                        if (validEmbeddedPng(payload)) return IconExtractionDiagnostic(payload, "ok-embedded-png")
                    } else {
                        dibToPng(payload)?.let { return IconExtractionDiagnostic(it, "ok-dib-to-png") }
                    }
                }
            }
            return failure("no-valid-icon-payload")
        }

        private fun entries(offset: Long): List<Entry> {
            val header = read(offset, 16) ?: return emptyList()
            val count = header.u16(12) + header.u16(14)
            if (count > entriesLeft) throw InvalidPe()
            entriesLeft -= count
            val rows = read(offset + 16, count * 8) ?: return emptyList()
            return List(count) { i ->
                val name = rows.u32(i * 8)
                val target = rows.u32(i * 8 + 4)
                Entry(name.takeIf { it <= 0xffffL }?.toInt(), target and 0x7fff_ffffL, target >= DIRECTORY_FLAG)
            }
        }

        private fun read(relative: Long, count: Int): ByteArray? =
            if (relative < 0 || count > size - relative) null else source.read(base + relative, count)

        private fun groupCandidates(leaf: Leaf): List<Candidate> {
            val data = source.read(leaf.offset, leaf.length)
            if (data.size < 6 || data.u16(0) != 0 || data.u16(2) != 1) return emptyList()
            val count = data.u16(4)
            if (count > MAX_GROUP_ENTRIES || count > (data.size - 6) / 14 || count > groupEntriesLeft) return emptyList()
            groupEntriesLeft -= count
            return (0 until count).mapNotNull { i ->
                val p = 6 + i * 14
                if (data.u32(p + 8) !in 1L..MAX_PAYLOAD.toLong()) null else Candidate(
                    data.u16(p + 12), leaf.language,
                    data.u8(p).let { if (it == 0) 256 else it },
                    data.u8(p + 1).let { if (it == 0) 256 else it },
                    data.u16(p + 6)
                )
            }
        }
    }

    private data class Entry(val id: Int?, val target: Long, val directory: Boolean)
    private data class Leaf(val language: Int, val offset: Long, val length: Int)
    private data class Candidate(val id: Int, val language: Int, val width: Int, val height: Int, val bits: Int)

    private fun ByteArray.hasPngSignature() =
        size >= PNG_SIGNATURE.size && PNG_SIGNATURE.indices.all { this[it] == PNG_SIGNATURE[it] }

    private fun validEmbeddedPng(data: ByteArray): Boolean {
        if (data.size < 33 || data.be32(8) != 13L || data.be32(12) != IHDR) return false
        if (data.be32(16) !in 1L..MAX_DIMENSION.toLong() || data.be32(20) !in 1L..MAX_DIMENSION.toLong()) return false
        val depth = data.u8(24)
        val validDepth = when (data.u8(25)) {
            0 -> depth in setOf(1, 2, 4, 8, 16)
            3 -> depth in setOf(1, 2, 4, 8)
            2, 4, 6 -> depth == 8 || depth == 16
            else -> false
        }
        if (!validDepth || data.u8(26) != 0 || data.u8(27) != 0 || data.u8(28) > 1) return false
        val crc = CRC32().also { it.update(data, 12, 17) }
        if (data.be32(29) != crc.value) return false

        // Verify every chunk's CRC32 and the first IDAT zlib header so corrupt embedded PNGs fall back cleanly.
        var p = 33
        var hasPixels = false
        var zlibHeaderChecked = false
        var sawIdat = false
        var idatEnded = false
        while (p <= data.size - 12) {
            val length = data.be32(p)
            if (length > data.size - p - 12) return false
            val lenInt = length.toInt()
            val chunkType = data.be32(p + 4)
            crc.reset()
            crc.update(data, p + 4, 4 + lenInt)
            if (data.be32(p + 8 + lenInt) != crc.value) return false
            when (chunkType) {
                IHDR -> return false
                IDAT -> {
                    if (idatEnded) return false
                    sawIdat = true
                    if (lenInt > 0) {
                        hasPixels = true
                        if (!zlibHeaderChecked && lenInt >= 2) {
                            val cmf = data.u8(p + 8)
                            val flg = data.u8(p + 9)
                            if ((cmf and 0x0F) != 8 || (cmf ushr 4) > 7 || ((cmf shl 8) or flg) % 31 != 0) {
                                return false
                            }
                            zlibHeaderChecked = true
                        }
                    }
                }
                IEND -> return lenInt == 0 && hasPixels && p + 12 == data.size
                else -> if (sawIdat) idatEnded = true
            }
            p += lenInt + 12
        }
        return false
    }

    private fun dibToPng(data: ByteArray): ByteArray? {
        if (data.size < 40) return null
        val headerSize = data.u32(0)
        if (headerSize !in 40L..data.size.toLong()) return null
        val width = data.u32(4).toInt()
        val signedHeight = data.u32(8).toInt().toLong()
        val doubleHeight = kotlin.math.abs(signedHeight)
        if (width !in 1..MAX_DIMENSION || doubleHeight !in 2L..(2L * MAX_DIMENSION) || doubleHeight % 2 != 0L) return null
        val height = (doubleHeight / 2).toInt()
        val bits = data.u16(14)
        if (data.u16(12) != 1 || bits !in setOf(1, 4, 8, 24, 32)) return null

        var paletteOffset = headerSize.toInt()
        val channels = when (data.u32(16)) {
            0L -> null // BI_RGB
            3L -> { // BI_BITFIELDS; the three masks follow a 40-byte header or are inline in later headers.
                if (bits != 32 || data.size < 52 || (headerSize != 40L && headerSize < 52L)) return null
                if (headerSize == 40L) paletteOffset += 12
                ChannelMasks.read(data, headerSize >= 56L) ?: return null
            }
            else -> return null
        }

        val clrUsed = data.u32(32)
        val paletteSize = if (bits <= 8) {
            val maxColors = 1 shl bits
            if (clrUsed > maxColors) return null
            if (clrUsed == 0L) maxColors.toLong() else clrUsed
        } else clrUsed
        val xorStart = paletteOffset + paletteSize * 4
        val xorStride = (width * bits + 31) / 32 * 4
        val andStride = (width + 31) / 32 * 4
        val andStart = xorStart + xorStride * height
        if (andStart > data.size) return null
        val hasMask = andStart + andStride * height <= data.size
        if (!hasMask && (bits != 32 || andStart != data.size.toLong())) return null

        val pngStride = width * 4 + 1 // Filter byte 0 at the start of every row.
        val rows = ByteArray(pngStride * height)
        var hasAlpha = false
        for (y in 0 until height) {
            val storedY = if (signedHeight < 0) y else height - 1 - y
            val start = xorStart.toInt() + storedY * xorStride
            for (x in 0 until width) {
                val output = y * pngStride + 1 + x * 4
                if (bits == 32 && channels != null) {
                    val pixel = data.u32(start + x * 4)
                    rows[output] = channels.red.extract(pixel)
                    rows[output + 1] = channels.green.extract(pixel)
                    rows[output + 2] = channels.blue.extract(pixel)
                    val alpha = channels.alpha?.extract(pixel) ?: 0.toByte()
                    rows[output + 3] = alpha
                    if (alpha != 0.toByte()) hasAlpha = true
                } else {
                    val pixel = when (bits) {
                        32 -> start + x * 4
                        24 -> start + x * 3
                        else -> {
                            val index = when (bits) {
                                8 -> data.u8(start + x)
                                4 -> (data.u8(start + x / 2) shr (4 * (1 - x % 2))) and 15
                                else -> (data.u8(start + x / 8) shr (7 - x % 8)) and 1
                            }
                            if (index >= paletteSize) return null
                            paletteOffset + 4 * index
                        }
                    }
                    rows[output] = data[pixel + 2]
                    rows[output + 1] = data[pixel + 1]
                    rows[output + 2] = data[pixel]
                    if (bits == 32) {
                        rows[output + 3] = data[pixel + 3]
                        if (data[pixel + 3] != 0.toByte()) hasAlpha = true
                    }
                }
            }
        }
        // A zero alpha plane means older 0RGB icon data; derive opacity from the 1bpp AND mask.
        if (!hasAlpha) {
            if (!hasMask) return null
            for (y in 0 until height) {
                val storedY = if (signedHeight < 0) y else height - 1 - y
                val start = andStart.toInt() + storedY * andStride
                for (x in 0 until width) {
                    if (data.u8(start + x / 8) and (0x80 shr (x % 8)) == 0) {
                        rows[y * pngStride + 4 + x * 4] = 0xff.toByte()
                    }
                }
            }
        }
        return rgbaPng(width, height, rows)
    }

    private data class ChannelMasks(val red: Channel, val green: Channel, val blue: Channel, val alpha: Channel?) {
        companion object {
            fun read(data: ByteArray, hasAlphaMask: Boolean): ChannelMasks? {
                val r = data.u32(40)
                val g = data.u32(44)
                val b = data.u32(48)
                val rgb = r or g or b
                val explicitAlpha = if (hasAlphaMask) data.u32(52) else 0L
                val a = if (explicitAlpha != 0L) explicitAlpha else if (rgb == 0xff_ffffL) 0xff_00_00_00L else 0L
                if (r and g != 0L || r and b != 0L || g and b != 0L || rgb and a != 0L) return null
                return ChannelMasks(Channel.from(r) ?: return null, Channel.from(g) ?: return null,
                    Channel.from(b) ?: return null, if (a == 0L) null else Channel.from(a) ?: return null)
            }
        }
    }

    private class Channel(private val mask: Long, private val shift: Int, private val max: Long) {
        fun extract(pixel: Long): Byte = ((((pixel and mask) ushr shift) * 255 + max / 2) / max).toByte()

        companion object {
            fun from(mask: Long): Channel? {
                if (mask == 0L) return null
                val shift = mask.countTrailingZeroBits()
                val max = mask ushr shift
                return if (max and (max + 1) == 0L) Channel(mask, shift, max) else null
            }
        }
    }

    private fun rgbaPng(width: Int, height: Int, rows: ByteArray): ByteArray {
        val compressed = ByteArrayOutputStream()
        val deflater = Deflater()
        try {
            DeflaterOutputStream(compressed, deflater).use { it.write(rows) }
        } finally {
            deflater.end()
        }
        val header = ByteArrayOutputStream(13)
        DataOutputStream(header).apply {
            writeInt(width)
            writeInt(height)
            write(byteArrayOf(8, 6, 0, 0, 0))
        }
        val png = ByteArrayOutputStream()
        DataOutputStream(png).apply {
            write(PNG_SIGNATURE)
            chunk(IHDR, header.toByteArray())
            chunk(IDAT, compressed.toByteArray())
            chunk(IEND, byteArrayOf())
        }
        return png.toByteArray()
    }

    private fun DataOutputStream.chunk(type: Long, data: ByteArray) {
        val tag = byteArrayOf((type shr 24).toByte(), (type shr 16).toByte(), (type shr 8).toByte(), type.toByte())
        val crc = CRC32().also { it.update(tag); it.update(data) }
        writeInt(data.size)
        write(tag)
        write(data)
        writeInt(crc.value.toInt())
    }

    private class Source(val size: Long, private val readBytes: (Long, Int) -> ByteArray) {
        fun read(offset: Long, length: Int): ByteArray {
            if (offset < 0 || length < 0 || length > size - offset) throw InvalidPe()
            return readBytes(offset, length)
        }
    }

    private class InvalidPe : RuntimeException(null, null, false, false)
    private fun ByteArray.u8(i: Int) = this[i].toInt() and 0xff
    private fun ByteArray.u16(i: Int) = u8(i) or (u8(i + 1) shl 8)
    private fun ByteArray.u32(i: Int) = u16(i).toLong() or (u16(i + 2).toLong() shl 16)
    private fun ByteArray.be32(i: Int) = (u8(i).toLong() shl 24) or (u8(i + 1).toLong() shl 16) or
        (u8(i + 2).toLong() shl 8) or u8(i + 3).toLong()

    private val PNG_SIGNATURE = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a)
    private const val IHDR = 0x49484452L
    private const val IDAT = 0x49444154L
    private const val IEND = 0x49454e44L
    private const val DIRECTORY_FLAG = 0x8000_0000L
    private const val RVA_LIMIT = 0x1_0000_0000L
    private const val RT_GROUP_ICON = 14
    private const val RT_ICON = 3
    private const val MAX_RESOURCE_ENTRIES = 4096
    private const val MAX_GROUP_ENTRIES = 256
    private const val MAX_GROUP_BYTES = 6 + MAX_GROUP_ENTRIES * 14
    private const val MAX_PAYLOAD = 4 * 1024 * 1024
    private const val MAX_TOTAL_PAYLOAD = 64 * 1024 * 1024
    private const val MAX_DIMENSION = 1024
}
