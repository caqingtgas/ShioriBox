package io.github.caqingtgas.shioribox.core

import io.github.caqingtgas.shioribox.core.engine.GameDirectoryScanner
import io.github.caqingtgas.shioribox.core.pe.PeIconExtractor
import io.github.caqingtgas.shioribox.core.pe.PeInspector
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder.LITTLE_ENDIAN
import java.nio.file.Path
import java.util.zip.CRC32
import java.util.zip.DeflaterOutputStream
import java.util.zip.InflaterInputStream
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class PeIconExtractorTest {
    @TempDir lateinit var temp: Path

    @Test
    fun passesThroughExactPngFromPe32UsingEitherOverload() {
        val png = solidPng(48, 64)
        val exe = pe(listOf(Icon(5, 48, 64, 32, png)), rootBias = 32)
        val file = temp.resolve("game.exe").toFile().apply { writeBytes(exe) }
        assertArrayEquals(png, PeIconExtractor.extractBestIconPng(exe))
        val output = PeIconExtractor.extractBestIconPng(file)
        assertArrayEquals(png, output)
        assertEquals(48 to 64, decodePng(output).let { it.width to it.height })
    }

    @Test
    fun pe32PlusPreservesMeaningfulBgraAlphaAndBottomUpOrder() {
        val pixels = listOf(intArrayOf(0x00112233, 0x80445566.toInt()), intArrayOf(0xff778899.toInt(), 0x21aabbcc))
        val payload = dib(32, pixels, andRows = intArrayOf(0xc0, 0xc0))
        val icon = Icon(9, 2, 2, 32, payload)
        val output = decodePng(PeIconExtractor.extractBestIconPng(pe(listOf(icon), plus = true)))
        assertEquals(2 to 2, output.width to output.height)
        assertArrayEquals(pixels.flatMap { it.toList() }.toIntArray(), output.argb)
    }

    @Test
    fun pe32PlusUsesAndMaskWhenBgraAlphaIsAllZero() {
        val payload = dib(32, listOf(intArrayOf(0x00112233, 0x00445566), intArrayOf(0x00778899, 0x00aabbcc)),
            andRows = intArrayOf(0x80, 0x40), topDown = true)
        val output = decodePng(PeIconExtractor.extractBestIconPng(pe(listOf(Icon(9, 2, 2, 32, payload)), plus = true)))
        assertArrayEquals(intArrayOf(0x00112233, 0xff445566.toInt(), 0xff778899.toInt(), 0x00aabbcc), output.argb)
    }

    @Test
    fun decodesPadded24BitXorAndAndRows() {
        val payload = dib(24, listOf(intArrayOf(0xee1010, 0x10ee10, 0x1010ee), intArrayOf(0x334455, 0x123456, 0xa0b0c0)),
            andRows = intArrayOf(0x40, 0x80))
        val output = decodePng(PeIconExtractor.extractBestIconPng(pe(listOf(Icon(1, 3, 2, 24, payload)))))
        assertEquals(3 to 2, output.width to output.height)
        assertArrayEquals(intArrayOf(0xffee1010.toInt(), 0x0010ee10, 0xff1010ee.toInt(), 0x00334455,
            0xff123456.toInt(), 0xffa0b0c0.toInt()), output.argb)
    }

    @Test
    fun decodesOneFourAndEightBitPalettesWithAndMask() {
        val colors = intArrayOf(0x003366, 0xf08044)
        for (bits in listOf(1, 4, 8)) {
            val pixels = listOf(intArrayOf(1, 0, 1, 1, 0, 1, 0, 0, 1))
            val payload = dib(bits, pixels, andRows = intArrayOf(0x80), palette = colors)
            val output = decodePng(PeIconExtractor.extractBestIconPng(pe(listOf(Icon(6, 9, 1, bits, payload)))))
            assertArrayEquals(intArrayOf(0x00f08044, 0xff003366.toInt(), 0xfff08044.toInt(), 0xfff08044.toInt(),
                0xff003366.toInt(), 0xfff08044.toInt(), 0xff003366.toInt(), 0xff003366.toInt(), 0xfff08044.toInt()),
                output.argb, "palette depth " + bits)
        }
    }

    @Test
    fun honorsBitfieldChannelMasksInsteadOfAssumingBgra() {
        val payload = dib(32, listOf(intArrayOf(0x7f332211)), bitFields = intArrayOf(0xff, 0xff00, 0xff0000))
        val output = decodePng(PeIconExtractor.extractBestIconPng(pe(listOf(Icon(5, 1, 1, 32, payload)))))
        assertArrayEquals(intArrayOf(0x7f112233), output.argb)
    }

    @Test
    fun usesFileBackedResourceSectionDespiteEnigmaRvaOverlap() {
        val png = solidPng(16, 16)
        val exe = pe(listOf(Icon(8, 16, 16, 32, png)), overlap = true)
        val file = temp.resolve("packed.exe").toFile().apply { writeBytes(exe) }
        assertTrue(PeInspector.isEnigmaVirtualBox(file))
        assertArrayEquals(png, PeIconExtractor.extractBestIconPng(file))
        assertEquals("封包版", GameDirectoryScanner.classifyExecutableLabel(file, temp.toFile()))
    }

    @Test
    fun rejectsNonPeTruncationMissingResourcesAndCorruptDirectory() {
        val exe = pe(listOf(Icon(5, 16, 16, 32, solidPng(16, 16))))
        val noResources = exe.clone().also { ByteBuffer.wrap(it).order(LITTLE_ENDIAN).putInt(PE_OFFSET + 24 + 96 + 16, 0) }
        val badCount = exe.clone().also { ByteBuffer.wrap(it).order(LITTLE_ENDIAN).putShort(RAW_OFFSET + 14, -1) }
        for (bytes in listOf(byteArrayOf(), byteArrayOf(77, 90), exe.copyOf(200), exe.copyOf(RAW_OFFSET + 31),
            noResources, badCount)) {
            assertNull(PeIconExtractor.extractBestIconPng(bytes))
        }
        assertNull(PeIconExtractor.extractBestIconPng(temp.resolve("missing.exe").toFile()))
    }

    @Test
    fun diagnosticDistinguishesUnreadablePeResourceAndPayloadFailures() {
        fun diagnose(name: String, bytes: ByteArray) =
            PeIconExtractor.extractBestIconWithDiagnostic(temp.resolve(name).toFile().apply { writeBytes(bytes) })
        val complete = pe(listOf(Icon(5, 16, 16, 32, solidPng(16, 16))))
        val noResources = complete.clone().also {
            ByteBuffer.wrap(it).order(LITTLE_ENDIAN).putInt(PE_OFFSET + 24 + 96 + 16, 0)
        }
        val noGroup = complete.clone().also {
            ByteBuffer.wrap(it).order(LITTLE_ENDIAN).putInt(RAW_OFFSET + 16 + 8, 15)
        }
        val noPayload = pe(listOf(Icon(5, 16, 16, 32, byteArrayOf(1, 2, 3))))
        val diagnoses = listOf(
            "file-unreadable" to PeIconExtractor.extractBestIconWithDiagnostic(temp.resolve("missing.exe").toFile()),
            "not-pe-or-truncated" to diagnose("truncated.exe", complete.copyOf(32)),
            "no-rsrc-directory" to diagnose("no-resource.exe", noResources),
            "no-rt-group-icon" to diagnose("no-group.exe", noGroup),
            "no-valid-icon-payload" to diagnose("no-payload.exe", noPayload),
        )
        for ((reason, diagnostic) in diagnoses) {
            assertEquals(reason, diagnostic.reason)
            assertNull(diagnostic.pngBytes)
        }
    }

    @Test
    fun diagnosticKeepsTheExactEmbeddedPngAndIdentifiesDibConversion() {
        val png = solidPng(48, 48)
        val pngFile = temp.resolve("embedded.exe").toFile().apply {
            writeBytes(pe(listOf(Icon(5, 48, 48, 32, png))))
        }
        val embedded = PeIconExtractor.extractBestIconWithDiagnostic(pngFile)
        assertEquals("ok-embedded-png", embedded.reason)
        assertArrayEquals(png, embedded.pngBytes)
        assertArrayEquals(PeIconExtractor.extractBestIconPng(pngFile), embedded.pngBytes)

        val dibFile = temp.resolve("dib.exe").toFile().apply {
            writeBytes(pe(listOf(Icon(7, 1, 1, 32, dib(32, listOf(intArrayOf(0xff112233.toInt())))))))
        }
        val converted = PeIconExtractor.extractBestIconWithDiagnostic(dibFile)
        assertEquals("ok-dib-to-png", converted.reason)
        assertArrayEquals(intArrayOf(0xff112233.toInt()), decodePng(converted.pngBytes).argb)
        assertArrayEquals(PeIconExtractor.extractBestIconPng(dibFile), converted.pngBytes)
    }

    @Test
    fun rejectsOversizedPayloadAndDimensions() {
        val tooWide = Icon(5, 64, 64, 32, solidPng(1025, 1))
        val tooLarge = Icon(6, 64, 64, 32, solidPng(64, 64).copyOf(4 * 1024 * 1024 + 1),
            declaredSize = 1024)
        assertNull(PeIconExtractor.extractBestIconPng(pe(listOf(tooWide))))
        assertNull(PeIconExtractor.extractBestIconPng(pe(listOf(tooLarge))))
    }

    @Test
    fun picksPreferredSizeAndBitDepthIncludingZeroFor256() {
        val chosen = solidPng(256, 256, red = 90)
        val icons = listOf(
            Icon(1, 32, 32, 32, solidPng(32, 32)),
            Icon(2, 256, 256, 24, solidPng(256, 256, red = 100)),
            Icon(3, 64, 64, 32, solidPng(64, 64)),
            Icon(4, 256, 256, 32, chosen)
        )
        assertArrayEquals(chosen, PeIconExtractor.extractBestIconPng(pe(icons)))
    }

    @Test
    fun fallsBackWhenHigherRankedPngOrDibIsTruncated() {
        val intact = solidPng(64, 64)
        val highPng = Icon(1, 256, 256, 32, solidPng(256, 256).copyOf(33))
        val highDib = Icon(2, 128, 128, 32, dib(32, listOf(intArrayOf(0x123456))).copyOf(43))
        assertArrayEquals(intact, PeIconExtractor.extractBestIconPng(pe(listOf(highPng, highDib, Icon(3, 64, 64, 32, intact)))))
    }

    @Test
    fun fallsBackWhenHigherRankedPngHasCorruptIdatCrc() {
        val intact = solidPng(64, 64)
        val corrupt = solidPng(256, 256).clone().also { bytes ->
            // Corrupt a byte inside the IDAT payload without touching IHDR or chunk framing
            bytes[33 + 8] = (bytes[33 + 8].toInt() xor 0xFF).toByte()
        }
        val highCorrupt = Icon(1, 256, 256, 32, corrupt)
        val fallback = Icon(2, 64, 64, 32, intact)
        assertArrayEquals(intact, PeIconExtractor.extractBestIconPng(pe(listOf(highCorrupt, fallback))))
    }

    @Test
    fun prefersTheGroupLanguageWhenAnIconIdHasMultipleLeaves() {
        val english = Icon(1, 64, 64, 32, solidPng(64, 64, red = 100), language = 0x409)
        val japanese = Icon(1, 64, 64, 32, solidPng(64, 64, red = 200), language = 0x411)
        assertArrayEquals(japanese.bytes, PeIconExtractor.extractBestIconPng(pe(listOf(english, japanese),
            group = listOf(japanese), groupLanguage = 0x411)))
    }

    private data class Icon(
        val id: Int, val width: Int, val height: Int, val bits: Int, val bytes: ByteArray,
        val language: Int = 0x409, val declaredSize: Int = bytes.size
    )

    private fun pe(
        icons: List<Icon>, plus: Boolean = false, overlap: Boolean = false, rootBias: Int = 0,
        group: List<Icon> = icons, groupLanguage: Int = 0x409
    ): ByteArray {
        val rsrc = ByteBuffer.allocate(4096 + 14 * group.size + icons.sumOf { it.bytes.size }).order(LITTLE_ENDIAN)
        var used = 0
        fun reserve(size: Int) = used.also { used += size }
        fun directory(count: Int) = reserve(16 + 8 * count).also { rsrc.putShort(it + 14, count.toShort()) }
        fun entry(dir: Int, i: Int, id: Int, target: Int, branch: Boolean) {
            val p = dir + 16 + i * 8
            rsrc.putInt(p, id)
            rsrc.putInt(p + 4, if (branch) target or Int.MIN_VALUE else target)
        }
        fun leaf(payload: ByteArray): Int {
            val descriptor = reserve(16)
            val start = reserve(payload.size)
            rsrc.putInt(descriptor, RESOURCE_RVA + rootBias + start)
            rsrc.putInt(descriptor + 4, payload.size)
            payload.copyInto(rsrc.array(), start)
            return descriptor
        }
        val root = directory(2)
        val byId = icons.groupBy { it.id }
        val iconType = directory(byId.size)
        val groupType = directory(1)
        val groupName = directory(1)
        entry(root, 0, 3, iconType, true)
        entry(root, 1, 14, groupType, true)
        entry(groupType, 0, 99, groupName, true)
        val groupData = ByteBuffer.allocate(6 + 14 * group.size).order(LITTLE_ENDIAN)
        groupData.putShort(0).putShort(1).putShort(group.size.toShort())
        for (icon in group) {
            groupData.put(icon.width.toByte()).put(icon.height.toByte()).put(0).put(0)
            groupData.putShort(1).putShort(icon.bits.toShort()).putInt(icon.declaredSize).putShort(icon.id.toShort())
        }
        entry(groupName, 0, groupLanguage, leaf(groupData.array()), false)
        byId.entries.forEachIndexed { i, (id, languages) ->
            val name = directory(languages.size)
            entry(iconType, i, id, name, true)
            languages.forEachIndexed { j, icon -> entry(name, j, icon.language, leaf(icon.bytes), false) }
        }

        val rawSize = (used + rootBias + 511) / 512 * 512
        val resourceRaw = RAW_OFFSET + if (overlap) rawSize else 0
        val exe = ByteBuffer.allocate(resourceRaw + rawSize).order(LITTLE_ENDIAN)
        exe.putShort(0, 0x5a4d)
        exe.putInt(0x3c, PE_OFFSET)
        exe.putInt(PE_OFFSET, 0x4550)
        exe.putShort(PE_OFFSET + 4, if (plus) 0x8664.toShort() else 0x014c)
        exe.putShort(PE_OFFSET + 6, if (overlap) 2 else 1)
        val optional = PE_OFFSET + 24
        val optionalSize = if (plus) 240 else 224
        exe.putShort(PE_OFFSET + 20, optionalSize.toShort())
        exe.putShort(optional, if (plus) 0x020b else 0x010b)
        exe.putInt(optional + 60, RAW_OFFSET)
        val directories = optional + if (plus) 112 else 96
        exe.putInt(directories - 4, 16)
        exe.putInt(directories + 16, RESOURCE_RVA + rootBias)
        exe.putInt(directories + 20, used)
        val sections = optional + optionalSize
        fun section(offset: Int, name: String, raw: Int, virtualSize: Int) {
            name.toByteArray(Charsets.US_ASCII).copyInto(exe.array(), offset)
            exe.putInt(offset + 8, virtualSize)
            exe.putInt(offset + 12, RESOURCE_RVA)
            exe.putInt(offset + 16, rawSize)
            exe.putInt(offset + 20, raw)
        }
        if (overlap) section(sections, ".enigma1", RAW_OFFSET, maxOf(0x4000, rawSize))
        section(sections + (if (overlap) 40 else 0), ".rsrc", resourceRaw, used + rootBias)
        rsrc.array().copyInto(exe.array(), resourceRaw + rootBias, 0, used)
        return exe.array()
    }

    private fun dib(
        bits: Int, pixels: List<IntArray>, andRows: IntArray = IntArray(pixels.size),
        topDown: Boolean = false, palette: IntArray = intArrayOf(), bitFields: IntArray = intArrayOf()
    ): ByteArray {
        val width = pixels.first().size
        val height = pixels.size
        val xorStride = (width * bits + 31) / 32 * 4
        val andStride = (width + 31) / 32 * 4
        val xorStart = 40 + 4 * (palette.size + bitFields.size)
        val andStart = xorStart + xorStride * height
        val out = ByteBuffer.allocate(andStart + andStride * height).order(LITTLE_ENDIAN)
        out.putInt(40).putInt(width).putInt(height * if (topDown) -2 else 2)
        out.putShort(1).putShort(bits.toShort()).putInt(if (bitFields.isEmpty()) 0 else 3)
        out.putInt(32, palette.size)
        out.position(40)
        bitFields.forEach { out.putInt(it) }
        palette.forEach { out.putInt(it) }
        for (y in pixels.indices) {
            val row = if (topDown) y else height - 1 - y
            val start = xorStart + row * xorStride
            for ((x, pixel) in pixels[y].withIndex()) {
                when (bits) {
                    32 -> out.putInt(start + 4 * x, pixel)
                    24 -> for (b in 0..2) out.put(start + 3 * x + b, (pixel shr (8 * b)).toByte())
                    8 -> out.put(start + x, pixel.toByte())
                    else -> {
                        val p = start + x * bits / 8
                        out.put(p, (out.get(p).toInt() or (pixel shl (8 - bits - x * bits % 8))).toByte())
                    }
                }
            }
            out.put(andStart + row * andStride, andRows[y].toByte())
        }
        return out.array()
    }

    private fun solidPng(width: Int, height: Int, red: Int = 21): ByteArray {
        val header = ByteBuffer.allocate(13).putInt(width).putInt(height).put(byteArrayOf(8, 6, 0, 0, 0)).array()
        val stride = 1 + width * 4
        val rows = ByteArray(stride * height)
        for (y in 0 until height) for (x in 0 until width) {
            rows[y * stride + x * 4 + 1] = red.toByte()
            rows[y * stride + x * 4 + 4] = 0xff.toByte()
        }
        val compressed = ByteArrayOutputStream()
        DeflaterOutputStream(compressed).use { it.write(rows) }
        val png = ByteArrayOutputStream()
        DataOutputStream(png).use { output ->
            output.write(PNG_SIGNATURE)
            for ((name, data) in listOf("IHDR" to header, "IDAT" to compressed.toByteArray(), "IEND" to byteArrayOf())) {
                val tag = name.toByteArray(Charsets.US_ASCII)
                output.writeInt(data.size)
                output.write(tag)
                output.write(data)
                output.writeInt(CRC32().also { it.update(tag); it.update(data) }.value.toInt())
            }
        }
        return png.toByteArray()
    }

    private data class Image(val width: Int, val height: Int, val argb: IntArray)

    private fun decodePng(bytes: ByteArray?): Image {
        val png = requireNotNull(bytes) { "extractor returned no PNG" }
        assertArrayEquals(PNG_SIGNATURE, png.copyOfRange(0, 8))
        val buffer = ByteBuffer.wrap(png)
        buffer.position(8)
        var width = 0
        var height = 0
        val chunks = mutableListOf<String>()
        val idat = ByteArrayOutputStream()
        while (buffer.hasRemaining()) {
            val length = buffer.int
            val start = buffer.position()
            val tag = ByteArray(4).also { buffer.get(it) }.toString(Charsets.US_ASCII)
            val data = ByteArray(length).also { buffer.get(it) }
            assertEquals(CRC32().also { it.update(png, start, length + 4) }.value.toInt(), buffer.int, tag + " CRC")
            chunks.add(tag)
            when (tag) {
                "IHDR" -> {
                    assertEquals(13, length)
                    val header = ByteBuffer.wrap(data)
                    width = header.int
                    height = header.int
                    assertArrayEquals(byteArrayOf(8, 6, 0, 0, 0), data.copyOfRange(8, 13))
                }
                "IDAT" -> idat.write(data)
                "IEND" -> assertEquals(0, length)
            }
        }
        assertEquals(listOf("IHDR", "IDAT", "IEND"), chunks)
        val rows = InflaterInputStream(idat.toByteArray().inputStream()).use { it.readBytes() }
        val stride = 1 + width * 4
        assertEquals(stride * height, rows.size)
        val pixels = IntArray(width * height)
        for (y in 0 until height) {
            assertEquals(0, rows[y * stride].toInt())
            for (x in 0 until width) {
                val i = y * stride + 1 + x * 4
                pixels[y * width + x] = ((rows[i + 3].toInt() and 0xff) shl 24) or
                    ((rows[i].toInt() and 0xff) shl 16) or ((rows[i + 1].toInt() and 0xff) shl 8) or
                    (rows[i + 2].toInt() and 0xff)
            }
        }
        return Image(width, height, pixels)
    }

    private companion object {
        const val PE_OFFSET = 0x80
        const val RAW_OFFSET = 0x400
        const val RESOURCE_RVA = 0x2000
        val PNG_SIGNATURE = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a)
    }
}
