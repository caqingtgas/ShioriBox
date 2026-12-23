package io.github.caqingtgas.shioribox.diag

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.security.MessageDigest

object RegistrySectionDiff {
    const val META_KEY: String = "_meta"
    private const val LARGE_SECTION_THRESHOLD_CHARS: Int = 8 * 1024
    private const val LARGE_SECTION_PREFIX: String = "__LARGE_SHA256__:"
    private const val MAX_LINES_PER_ADDED_SECTION: Int = 24
    private const val MAX_LINES_PER_REMOVED_SECTION: Int = 16
    private const val MAX_DIFF_LINES_PER_CHANGED_SECTION: Int = 32

    fun captureBaseline(winePrefixDir: File): RegistryBaselineSnapshot {
        val wineDir = resolveWineDir(winePrefixDir)
        return RegistryBaselineSnapshot(
            capturedAtEpochMs = System.currentTimeMillis(),
            userRegSections = parseRegistrySections(File(wineDir, "user.reg")),
            systemRegSections = parseRegistrySections(File(wineDir, "system.reg")),
        )
    }

    fun computeDiff(
        baseline: RegistryBaselineSnapshot,
        winePrefixDir: File,
        maxOutputChars: Int = 64_000,
    ): String {
        val limit = maxOutputChars.coerceAtLeast(256)
        val wineDir = resolveWineDir(winePrefixDir)
        val afterUser = parseRegistrySections(File(wineDir, "user.reg"))
        val afterSystem = parseRegistrySections(File(wineDir, "system.reg"))

        val sb = StringBuilder()
        var truncated = false

        fun appendLineBounded(line: String): Boolean {
            if (truncated) return false
            val reserve = 72
            if (sb.length + line.length + 1 > limit - reserve) {
                truncated = true
                return false
            }
            sb.append(line).append('\n')
            return true
        }

        appendLineBounded("# Wine Registry Section Diff (baselineEpochMs=${baseline.capturedAtEpochMs})")
        appendFileDiff(
            fileName = "user.reg",
            before = baseline.userRegSections,
            after = afterUser,
            emit = ::appendLineBounded,
        )
        if (!truncated) {
            appendLineBounded("")
            appendFileDiff(
                fileName = "system.reg",
                before = baseline.systemRegSections,
                after = afterSystem,
                emit = ::appendLineBounded,
            )
        }
        if (truncated) {
            sb.append("... [reg_diff truncated at ").append(limit).append(" chars]\n")
        }
        return sb.toString()
    }

    private fun appendFileDiff(
        fileName: String,
        before: Map<String, String>,
        after: Map<String, String>,
        emit: (String) -> Boolean,
    ) {
        if (!emit("=== $fileName ===")) return
        val beforeMeta = parseMeta(before[META_KEY])
        val afterMeta = parseMeta(after[META_KEY])
        val sizeDelta = afterMeta.length - beforeMeta.length
        val deltaSign = if (sizeDelta >= 0L) "+$sizeDelta" else "$sizeDelta"
        if (!emit(
                "file: before(exists=${beforeMeta.exists}, len=${beforeMeta.length}, mtime=${beforeMeta.lastModified}) " +
                    "-> after(exists=${afterMeta.exists}, len=${afterMeta.length}, mtime=${afterMeta.lastModified}, delta=${deltaSign}B)",
            )
        ) return

        val beforeKeys = before.keys.filterTo(linkedSetOf()) { it != META_KEY }
        val afterKeys = after.keys.filterTo(linkedSetOf()) { it != META_KEY }

        val added = (afterKeys - beforeKeys).sorted()
        val removed = (beforeKeys - afterKeys).sorted()
        val changed = (beforeKeys intersect afterKeys)
            .filter { before[it] != after[it] }
            .sorted()

        if (!emit("sections: added=${added.size}, removed=${removed.size}, changed=${changed.size}")) return
        if (added.isEmpty() && removed.isEmpty() && changed.isEmpty()) {
            emit("(no section content changes)")
            return
        }

        for (section in added) {
            if (!emit("+ $section")) return
            val body = after[section].orEmpty()
            if (body.startsWith(LARGE_SECTION_PREFIX)) {
                if (!emit("  (large section added: $body)")) return
            } else {
                val lines = body.lineSequence().filter { it.isNotEmpty() }.toList()
                for (line in lines.take(MAX_LINES_PER_ADDED_SECTION)) {
                    if (!emit("  + $line")) return
                }
                if (lines.size > MAX_LINES_PER_ADDED_SECTION) {
                    if (!emit("  + ... (+${lines.size - MAX_LINES_PER_ADDED_SECTION} more lines)")) return
                }
            }
        }

        for (section in removed) {
            if (!emit("- $section")) return
            val body = before[section].orEmpty()
            if (body.startsWith(LARGE_SECTION_PREFIX)) {
                if (!emit("  (large section removed: $body)")) return
            } else {
                val lines = body.lineSequence().filter { it.isNotEmpty() }.toList()
                for (line in lines.take(MAX_LINES_PER_REMOVED_SECTION)) {
                    if (!emit("  - $line")) return
                }
                if (lines.size > MAX_LINES_PER_REMOVED_SECTION) {
                    if (!emit("  - ... (+${lines.size - MAX_LINES_PER_REMOVED_SECTION} more lines)")) return
                }
            }
        }

        for (section in changed) {
            if (!emit("~ $section")) return
            val oldBody = before[section].orEmpty()
            val newBody = after[section].orEmpty()
            if (oldBody.startsWith(LARGE_SECTION_PREFIX) || newBody.startsWith(LARGE_SECTION_PREFIX)) {
                if (!emit("  (large section modified: before=${summarizeBody(oldBody)} -> after=${summarizeBody(newBody)})")) {
                    return
                }
                continue
            }
            val oldLines = oldBody.lineSequence().filter { it.isNotEmpty() }.toList()
            val newLines = newBody.lineSequence().filter { it.isNotEmpty() }.toList()
            val oldSet = oldLines.toSet()
            val newSet = newLines.toSet()
            val removedLines = oldLines.filter { it !in newSet }
            val addedLines = newLines.filter { it !in oldSet }

            var emitted = 0
            for (line in removedLines) {
                if (emitted >= MAX_DIFF_LINES_PER_CHANGED_SECTION) break
                if (!emit("  - $line")) return
                emitted++
            }
            for (line in addedLines) {
                if (emitted >= MAX_DIFF_LINES_PER_CHANGED_SECTION) break
                if (!emit("  + $line")) return
                emitted++
            }
            val totalDiff = removedLines.size + addedLines.size
            if (totalDiff > emitted) {
                if (!emit("  ... (+${totalDiff - emitted} more key/value changes)")) return
            } else if (totalDiff == 0) {
                // Identical line sets reordered.
                if (!emit("  (lines reordered; count=${newLines.size})")) return
            }
        }
    }

    internal fun parseRegistrySections(regFile: File): Map<String, String> {
        val result = linkedMapOf<String, String>()
        val path = regFile.toPath()
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            result[META_KEY] = formatMeta(exists = false, length = 0L, lastModified = 0L)
            return result
        }
        val length = runCatching { Files.size(path) }.getOrDefault(0L)
        val mtime = runCatching { Files.getLastModifiedTime(path, LinkOption.NOFOLLOW_LINKS).toMillis() }
            .getOrDefault(0L)
        result[META_KEY] = formatMeta(exists = true, length = length, lastModified = mtime)

        var currentSection: String? = null
        val currentLines = StringBuilder()

        fun flushSection() {
            val sec = currentSection ?: return
            val normalized = currentLines.toString().trim()
            val value = if (normalized.length > LARGE_SECTION_THRESHOLD_CHARS) {
                "$LARGE_SECTION_PREFIX${sha256Hex(normalized)}:${normalized.length}"
            } else {
                normalized
            }
            val existing = result[sec]
            result[sec] = if (existing == null || existing.isEmpty()) {
                value
            } else if (value.isEmpty()) {
                existing
            } else {
                val merged = "$existing\n$value"
                if (merged.length > LARGE_SECTION_THRESHOLD_CHARS) {
                    "$LARGE_SECTION_PREFIX${sha256Hex(merged)}:${merged.length}"
                } else {
                    merged
                }
            }
            currentLines.setLength(0)
        }

        runCatching {
            regFile.bufferedReader(Charsets.UTF_8).use { reader ->
                while (true) {
                    val rawLine = reader.readLine() ?: break
                    val line = rawLine.trim()
                    if (line.isEmpty()) continue
                    if (line.startsWith("#time=", ignoreCase = true)) continue
                    if (line.startsWith("[")) {
                        val closeIdx = line.indexOf(']')
                        if (closeIdx > 0) {
                            flushSection()
                            currentSection = line.substring(0, closeIdx + 1).trim()
                            continue
                        }
                    }
                    if (currentSection != null) {
                        if (currentLines.isNotEmpty()) currentLines.append('\n')
                        currentLines.append(line)
                    }
                }
                flushSection()
            }
        }
        return result
    }

    private fun resolveWineDir(winePrefixDir: File): File {
        val nested = File(winePrefixDir, ".wine")
        return if (Files.isDirectory(nested.toPath(), LinkOption.NOFOLLOW_LINKS)) nested else winePrefixDir
    }

    private data class RegFileMeta(
        val exists: Boolean,
        val length: Long,
        val lastModified: Long,
    )

    private fun formatMeta(exists: Boolean, length: Long, lastModified: Long): String =
        "exists=$exists;length=$length;lastModified=$lastModified"

    private fun parseMeta(raw: String?): RegFileMeta {
        if (raw.isNullOrBlank()) return RegFileMeta(false, 0L, 0L)
        var exists = false
        var length = 0L
        var lastModified = 0L
        for (part in raw.split(';')) {
            val eq = part.indexOf('=')
            if (eq <= 0) continue
            val k = part.substring(0, eq)
            val v = part.substring(eq + 1)
            when (k) {
                "exists" -> exists = v.toBoolean()
                "length" -> length = v.toLongOrNull() ?: 0L
                "lastModified" -> lastModified = v.toLongOrNull() ?: 0L
            }
        }
        return RegFileMeta(exists, length, lastModified)
    }

    private fun summarizeBody(body: String): String =
        if (body.startsWith(LARGE_SECTION_PREFIX)) body else "len=${body.length}"

    private fun sha256Hex(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }
}
