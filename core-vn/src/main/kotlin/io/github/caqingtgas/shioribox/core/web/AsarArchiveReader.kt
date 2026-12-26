package io.github.caqingtgas.shioribox.core.web

import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.Collections
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Packed offsets are relative to AsarIndex.dataOffset. Unpacked files have no archive slice. */
data class AsarFileEntry(val path: String, val size: Long, val offset: Long, val unpacked: Boolean = false)

data class AsarIndex(
    val dataOffset: Long,
    val files: Map<String, AsarFileEntry>,
    val hasNativeNodeAddon: Boolean,
    val hasEncryptedOrInvalidHeader: Boolean,
)

object AsarArchiveReader {
    private const val MAX_HEADER = 8 * 1024 * 1024
    private const val MAX_PATH = 4096
    private const val MAX_ENTRIES = 80_000
    private val invalid = AsarIndex(0, emptyMap(), false, true)

    fun inspectIndex(asarFile: File): AsarIndex = try {
        require(Files.isRegularFile(asarFile.toPath(), NOFOLLOW_LINKS))
        RandomAccessFile(asarFile, "r").use { input ->
            // Two little-endian Chromium Pickles: a uint32 buffer length, then a padded UTF-8 string.
            require(Integer.reverseBytes(input.readInt()) == 4)
            val headerSize = Integer.reverseBytes(input.readInt())
            val payloadSize = Integer.reverseBytes(input.readInt())
            val jsonSize = Integer.reverseBytes(input.readInt())
            require(headerSize in 12..MAX_HEADER && payloadSize == headerSize - 4)
            require(jsonSize in 1..MAX_HEADER && payloadSize == 4 + ((jsonSize + 3) and -4))
            val dataOffset = 8L + headerSize
            val remaining = input.length() - dataOffset
            require(remaining >= 0)
            val bytes = ByteArray(jsonSize)
            input.readFully(bytes)
            val header = bytes.decodeToString(throwOnInvalidSequence = true)
            checkJsonBudget(header)
            val root = Json.parseToJsonElement(header).jsonObject
            require(root["encrypted"]?.jsonPrimitive?.content != "true")
            indexFiles(root.getValue("files").jsonObject, dataOffset, remaining)
        }
    } catch (_: Exception) {
        invalid
    }

    // Limit nesting and node count *before* materializing a JSON tree, including ignored metadata.
    private fun checkJsonBudget(header: String) {
        var quoted = false
        var escaped = false
        var depth = 0
        var nodes = 0
        for (ch in header) {
            when {
                escaped -> escaped = false
                quoted && ch == '\\' -> escaped = true
                ch == '"' -> quoted = !quoted
                quoted -> require(ch >= ' ')
                ch == '{' || ch == '[' -> {
                    require(++depth <= 96)
                    nodes++
                }
                ch == '}' || ch == ']' -> require(--depth >= 0)
                ch == ',' || ch == ':' -> nodes++
            }
            require(nodes <= 500_000)
        }
        require(!quoted && depth == 0)
    }

    private fun indexFiles(root: JsonObject, dataOffset: Long, remaining: Long): AsarIndex {
        val files = linkedMapOf<String, AsarFileEntry>()
        var native = false
        var totalPathChars = 0
        var count = 0
        fun visit(children: JsonObject, parent: String, parentUnpacked: Boolean) {
            for ((name, value) in children) {
                require(++count <= MAX_ENTRIES && safeSegment(name))
                val path = if (parent.isEmpty()) name else "$parent/$name"
                totalPathChars += path.length
                require(path.length <= MAX_PATH && totalPathChars <= MAX_HEADER)
                val entry = value.jsonObject
                require(entry["encrypted"]?.jsonPrimitive?.content != "true")
                val unpacked = entry["unpacked"]?.jsonPrimitive?.let {
                    require(!it.isString)
                    it.content.toBooleanStrict()
                } ?: parentUnpacked
                if ("files" in entry) {
                    require("link" !in entry && "size" !in entry && "offset" !in entry)
                    visit(entry.getValue("files").jsonObject, path, unpacked)
                    continue
                }
                if (name.endsWith(".node", ignoreCase = true)) native = true
                if ("link" in entry) {
                    // Links are never followed, even when the target happens to be in this archive.
                    val link = entry.getValue("link").jsonPrimitive
                    require(link.isString && safePath(link.content) && "size" !in entry && "offset" !in entry)
                    continue
                }
                val size = unsigned(entry.getValue("size").jsonPrimitive, string = false)
                val offset = if (unpacked) 0L else unsigned(entry.getValue("offset").jsonPrimitive, string = true)
                require(unpacked || (offset <= remaining && size <= remaining - offset))
                files[path] = AsarFileEntry(path, size, offset, unpacked)
            }
        }
        visit(root, "", false)
        return AsarIndex(dataOffset, Collections.unmodifiableMap(files), native, false)
    }

    private fun unsigned(value: JsonPrimitive, string: Boolean): Long {
        require(value.isString == string && value.content.all { it in '0'..'9' })
        return value.content.toLong()
    }

    private fun safeSegment(name: String) = name.isNotEmpty() && name != "." && name != ".." &&
        name.none { it == '/' || it == '\\' || it == '\u0000' || it == ':' }

    private fun safePath(path: String) = path.length <= MAX_PATH && path.split('/').all(::safeSegment)

    private fun lookup(index: AsarIndex, path: String): AsarFileEntry? {
        if (index.hasEncryptedOrInvalidHeader || !safePath(path)) return null
        return index.files[path]?.takeIf { it.path == path && it.size >= 0 && it.offset >= 0 }
    }

    /** Absolute offset and length in the current archive. Recheck bounds even with a cached index. */
    fun openEntrySlice(asarFile: File, index: AsarIndex, normalizedPath: String): Pair<Long, Long>? {
        val entry = lookup(index, normalizedPath) ?: return null
        if (entry.unpacked || !Files.isRegularFile(asarFile.toPath(), NOFOLLOW_LINKS)) return null
        if (index.dataOffset !in 20L..(MAX_HEADER + 8L)) return null
        val remaining = asarFile.length() - index.dataOffset
        if (entry.offset > remaining || entry.size > remaining - entry.offset) return null
        return (index.dataOffset + entry.offset) to entry.size
    }

    /** Resolve a physical sibling of the archive only for an explicitly unpacked entry. */
    private fun unpackedFile(archive: File, entry: AsarFileEntry): File? {
        var file = File(archive.path + ".unpacked")
        for (segment in entry.path.split('/')) {
            if (!Files.isDirectory(file.toPath(), NOFOLLOW_LINKS)) return null
            file = File(file, segment)
        }
        return file.takeIf { Files.isRegularFile(it.toPath(), NOFOLLOW_LINKS) && it.length() == entry.size }
    }

    fun readEntryBytes(
        asarFile: File,
        index: AsarIndex,
        normalizedPath: String,
        maxBytes: Long = 32L * 1024 * 1024,
    ): ByteArray? {
        val entry = lookup(index, normalizedPath) ?: return null
        if (entry.size > maxBytes || entry.size > Int.MAX_VALUE) return null
        return readBytes(asarFile, index, entry, entry.size.toInt())
    }

    internal fun readPrefix(archive: File, index: AsarIndex, path: String, limit: Int): ByteArray? {
        val entry = lookup(index, path) ?: return null
        return readBytes(archive, index, entry, minOf(entry.size, limit.toLong()).toInt())
    }

    private fun readBytes(archive: File, index: AsarIndex, entry: AsarFileEntry, count: Int): ByteArray? {
        return try {
            val source = if (entry.unpacked) unpackedFile(archive, entry) ?: return null else archive
            val start = if (entry.unpacked) 0L else openEntrySlice(archive, index, entry.path)?.first ?: return null
            RandomAccessFile(source, "r").use { input ->
                input.seek(start)
                ByteArray(count).also { input.readFully(it) }
            }
        } catch (_: java.io.IOException) {
            null
        }
    }
}
