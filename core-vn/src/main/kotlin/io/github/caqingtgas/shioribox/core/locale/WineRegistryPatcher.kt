package io.github.caqingtgas.shioribox.core.locale

import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.Locale

/** Sections are paths relative to the hive (e.g. Software\Wine). DELETE ignores [value]. */
data class WineRegistryEntry(val section: String, val name: String, val value: String, val type: RegValueType = RegValueType.SZ)

enum class RegValueType { SZ, DWORD, MULTI_SZ, DELETE, BINARY }

/** Patches Wine's prefix files, not the Windows Regedit export format. Run while wineserver is stopped. */
object WineRegistryPatcher {
    private const val HEADER = "WINE REGISTRY Version 2"
    private val digits = "0123456789abcdef"

    fun patchContent(existingContent: String, patches: List<WineRegistryEntry>): String {
        if (patches.isEmpty()) return existingContent
        val source = existingContent.ifBlank { "$HEADER\n\n#arch=win64\n" }
        val lines = splitPhysicalLines(source)
        require(lines.firstOrNull()?.text == HEADER) { "not a Wine registry Version 2 file" }
        val eol = lines.firstNotNullOfOrNull { it.eol.takeIf(String::isNotEmpty) } ?: "\n"
        val patchesBySection = linkedMapOf<String, Group>()
        for (p in patches) {
            val logicalSection = p.section.trim()
                .replace("\\\\", "\\")
                .removeHivePrefix()
            require(logicalSection.isNotEmpty() && logicalSection.split('\\').none(String::isEmpty) &&
                '\u0000' !in logicalSection && '\u0000' !in p.name
            ) { "invalid Wine registry path or value name" }
            val group = patchesBySection.getOrPut(logicalSection.key()) { Group(logicalSection) }
            group.entries[p.name.key()] = render(p)
        }

        // Compute last locations first: Wine resolves case-insensitive duplicate values in file order.
        val headers = lines.mapIndexedNotNull { i, line ->
            sectionName(line.text)?.let { Section(i, it.key()) }
        }
        val lastSection = headers.associateBy { it.key }
        val seen = mutableMapOf<Pair<String, String>, Int>()
        val records = mutableMapOf<Int, Value>()
        headers.forEachIndexed { index, section ->
            if (section.key !in patchesBySection) return@forEachIndexed
            var i = section.line + 1
            val end = headers.getOrNull(index + 1)?.line ?: lines.size
            while (i < end) {
                val value = valueAt(lines, i, end)
                if (value != null) {
                    val id = section.key to value.name.key()
                    if (id.second in patchesBySection.getValue(id.first).entries) {
                        records[i] = value
                        seen[id] = i
                    }
                    i = value.end
                } else i++
            }
        }

        val addAfter = mutableMapOf<Int, List<String>>()
        val newSections = mutableListOf<Pair<String, List<String>>>()
        for ((key, group) in patchesBySection) {
            val missing = group.entries.mapNotNull { (name, replacement) ->
                replacement?.takeIf { (key to name) !in seen }
            }
            if (missing.isEmpty()) continue
            val where = lastSection[key]
            if (where == null) newSections.add(group.section to missing)
            else {
                // Preserve key header, #time, #class and other per-key metadata verbatim.
                var after = where.line
                while (lines.getOrNull(after + 1)?.text?.trimStart()?.startsWith('#') == true) after++
                addAfter[after] = missing
            }
        }
        if (records.isEmpty() && addAfter.isEmpty() && newSections.isEmpty()) return existingContent

        return buildString(source.length + 4096) {
            var i = 0
            var sectionKey: String? = null
            val keysAt = headers.associate { it.line to it.key }
            while (i < lines.size) {
                if (i in keysAt) sectionKey = keysAt[i]
                val record = records[i]
                if (record == null) {
                    append(lines[i].text).append(lines[i].eol)
                    addAfter[i]?.forEach {
                        if (isNotEmpty() && last() != '\n' && last() != '\r') append(eol)
                        append(it).append(eol)
                    }
                    i++
                } else {
                    val key = checkNotNull(sectionKey)
                    val name = record.name.key()
                    if (seen[key to name] == i) {
                        val replacement = patchesBySection.getValue(key).entries.getValue(name)
                        if (replacement != null) append(replacement).append(lines[record.end - 1].eol)
                    }
                    i = record.end
                }
            }
            for ((section, entries) in newSections) {
                if (isNotEmpty() && last() != '\n' && last() != '\r') append(eol)
                append(eol).append('[').append(escaped(section, section = true)).append(']').append(eol)
                entries.forEach { append(it).append(eol) }
            }
        }
    }

    fun patchFile(regFile: File, patches: List<WineRegistryEntry>) {
        if (patches.isEmpty()) return
        updateFile(regFile) { patchContent(it, patches) }
    }

    /** Drop only stale records, even if another record with the same name points to a valid font. */
    fun pruneStaleExternalFontEntries(userReg: File): Int {
        var removed = 0
        updateFile(userReg) { source ->
            if (!source.contains("External Fonts", ignoreCase = true)) return@updateFile source
            val lines = splitPhysicalLines(source)
            var external = false
            val kept = lines.filterIndexed { index, line ->
                if (line.text.trimStart().startsWith('[')) {
                    external = sectionName(line.text).equals("Software\\Wine\\Fonts\\External Fonts", ignoreCase = true)
                }
                if (!external) return@filterIndexed true
                val value = valueAt(lines, index, lines.size) ?: return@filterIndexed true
                val path = value.assignment.replace("\\\\", "\\").replace('\\', '/')
                !path.contains("com.termux", ignoreCase = true) && !path.contains("/system/fonts/", ignoreCase = true)
            }
            removed = lines.size - kept.size
            if (removed == 0) source else buildString {
                for (line in kept) append(line.text).append(line.eol)
            }
        }
        return removed
    }

    private fun updateFile(regFile: File, transform: (String) -> String) {
        val file = regFile.toPath().toAbsolutePath()
        require(!Files.isSymbolicLink(file)) { "registry file cannot be a symbolic link" }
        val exists = Files.exists(file, NOFOLLOW_LINKS)
        require(!exists || Files.isRegularFile(file, NOFOLLOW_LINKS)) { "registry file must be regular" }
        val old = if (exists) file.toFile().readText(Charsets.UTF_8) else ""
        val patched = transform(old)
        if (patched == old) return
        Files.createDirectories(file.parent)
        val temp = Files.createTempFile(file.parent, ".shioribox-reg-", ".tmp")
        try {
            temp.toFile().writeText(patched, Charsets.UTF_8)
            if (exists) {
                try {
                    Files.setPosixFilePermissions(temp, Files.getPosixFilePermissions(file, NOFOLLOW_LINKS))
                } catch (_: UnsupportedOperationException) {
                    // The non-POSIX provider will use its default file permissions.
                }
            }
            try {
                Files.move(temp, file, ATOMIC_MOVE, REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temp, file, REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(temp)
        }
    }

    private data class Line(val text: String, val eol: String)
    private data class Section(val line: Int, val key: String)
    // A null replacement removes all matching records and never creates a value.
    private data class Group(val section: String, val entries: MutableMap<String, String?> = linkedMapOf())
    private data class Value(val name: String, val end: Int, val assignment: String)

    private fun sectionName(line: String): String? {
        val text = line.trimStart()
        if (!text.startsWith('[')) return null
        // key timestamp and #time stay in the original text, not in the parsed name.
        return parsed(text, 1, ']')?.first
    }

    private fun valueAt(lines: List<Line>, i: Int, limit: Int): Value? {
        val text = lines[i].text.trimStart()
        val name = when {
            text.startsWith('@') -> "" to 1
            text.startsWith('"') -> parsed(text, 1, '"') ?: return null
            else -> return null
        }
        val rest = text.substring(name.second).trimStart()
        if (!rest.startsWith('=')) return null
        var end = i + 1
        if (isHexValueStart(rest, 1)) {
            while (end < limit && lines[end - 1].text.trimEnd().endsWith('\\')) end++
        }
        return Value(name.first, end, rest)
    }

    /**
     * Linear O(N) physical line splitter avoiding Kotlin Regex.findAll(), which on Android ART
     * instantiates a new ICU4C Matcher per match and copies the entire input buffer O(N^2) times.
     */
    private fun splitPhysicalLines(source: String): List<Line> {
        val len = source.length
        val result = ArrayList<Line>((len / 48).coerceAtLeast(16))
        var i = 0
        while (i < len) {
            var lineEnd = i
            while (lineEnd < len) {
                val c = source[lineEnd]
                if (c == '\n' || c == '\r') break
                lineEnd++
            }
            val text = source.substring(i, lineEnd)
            val eol = if (lineEnd < len) {
                if (source[lineEnd] == '\r' && lineEnd + 1 < len && source[lineEnd + 1] == '\n') {
                    i = lineEnd + 2
                    "\r\n"
                } else {
                    val ch = source[lineEnd]
                    i = lineEnd + 1
                    if (ch == '\n') "\n" else "\r"
                }
            } else {
                i = len
                ""
            }
            result.add(Line(text, eol))
        }
        return result
    }

    private fun isHexValueStart(text: String, startIndex: Int): Boolean {
        val len = text.length
        var i = startIndex
        while (i < len && text[i].isWhitespace()) i++
        if (i + 3 > len || text[i] != 'h' || text[i + 1] != 'e' || text[i + 2] != 'x') return false
        i += 3
        if (i < len && text[i] == '(') {
            i++
            val hexStart = i
            while (i < len && text[i].lowercaseChar() in digits) i++
            if (i == hexStart || i >= len || text[i] != ')') return false
            i++
        }
        while (i < len && text[i].isWhitespace()) i++
        return i < len && text[i] == ':'
    }

    private fun parsed(text: String, from: Int, delimiter: Char): Pair<String, Int>? {
        val value = StringBuilder()
        var i = from
        while (i < text.length) {
            val ch = text[i++]
            if (ch == delimiter) return value.toString() to i
            if (ch != '\\' || i == text.length) {
                value.append(ch)
                continue
            }
            val c = text[i++]
            when (c) {
                'x' -> {
                    val start = i
                    while (i < text.length && i - start < 4 && text[i].lowercaseChar() in digits) i++
                    value.append(if (i == start) 'x' else text.substring(start, i).toInt(16).toChar())
                }
                in '0'..'7' -> {
                    val start = i - 1
                    while (i < text.length && i - start < 3 && text[i] in '0'..'7') i++
                    value.append(text.substring(start, i).toInt(8).toChar())
                }
                'a' -> value.append('\u0007')
                'b' -> value.append('\b')
                'e' -> value.append('\u001b')
                'f' -> value.append('\u000c')
                'n' -> value.append('\n')
                'r' -> value.append('\r')
                't' -> value.append('\t')
                'v' -> value.append('\u000b')
                else -> value.append(c)
            }
        }
        return null
    }

    private fun render(patch: WineRegistryEntry): String? {
        val value = when (patch.type) {
            RegValueType.DELETE -> return null
            RegValueType.SZ -> {
                require('\u0000' !in patch.value) { "REG_SZ cannot contain a null" }
                "\"${escaped(patch.value)}\""
            }
            RegValueType.DWORD -> {
                val input = patch.value.trim()
                val number = when {
                    input.startsWith("dword:", true) -> input.substring(6).toLongOrNull(16)
                    input.startsWith("0x", true) -> input.substring(2).toLongOrNull(16)
                    else -> input.toLongOrNull() ?: input.toLongOrNull(16)
                }
                require(number != null && number in 0L..0xffff_ffffL) { "invalid Wine registry DWORD" }
                "dword:" + number.toString(16).padStart(8, '0')
            }
            RegValueType.BINARY -> {
                val hex = patch.value.trim().lowercase(Locale.ROOT).removePrefix("hex:")
                val bytes = if (',' in hex) hex.split(',').map { it.trim() } else hex.chunked(2)
                require(bytes.all { it.length == 2 && it.all { ch -> ch in digits } }) { "invalid REG_BINARY hex bytes" }
                bytes.joinToString(",", prefix = "hex:")
            }
            RegValueType.MULTI_SZ -> {
                // The contract carries strings separated by NUL, with newline also accepted for callers.
                val text = patch.value.trimEnd('\u0000', '\n', '\r')
                val parts = if ('\u0000' in text) text.split('\u0000') else text.lines()
                require(text.isEmpty() || parts.none(String::isEmpty)) { "REG_MULTI_SZ cannot contain an empty item" }
                val bytes = (parts.joinToString("\u0000") + "\u0000\u0000").toByteArray(Charsets.UTF_16LE)
                buildString {
                    append("hex(7):")
                    for ((index, b) in bytes.withIndex()) {
                        if (index > 0) append(',')
                        append(digits[(b.toInt() ushr 4) and 15]).append(digits[b.toInt() and 15])
                    }
                }
            }
        }
        val name = if (patch.name.isEmpty()) "@" else "\"${escaped(patch.name)}\""
        return "$name=$value"
    }

    private fun escaped(text: String, section: Boolean = false): String = buildString {
        for (c in text) {
            when {
                c == '\\' || (!section && c == '"') || (section && (c == '[' || c == ']')) -> append('\\').append(c)
                c < ' ' || c > '~' -> append("\\x").append(c.code.toString(16).padStart(4, '0'))
                else -> append(c)
            }
        }
    }

    private fun String.key() = lowercase(Locale.ROOT)
    private fun String.removeHivePrefix(): String {
        val first = substringBefore('\\').key()
        return if (first in setOf("hkcu", "hkey_current_user", "hklm", "hkey_local_machine")) substringAfter('\\', "") else this
    }
}
