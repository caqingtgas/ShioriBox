package io.github.caqingtgas.shioribox.diag

import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.Locale

object MultiEngineLogCollector {
    const val MAX_SINGLE_FILE_BYTES: Int = 256 * 1024
    const val MAX_TOTAL_BYTES: Int = 2 * 1024 * 1024
    private const val SESSION_TIME_TOLERANCE_MS: Long = 10_000L
    private const val MAX_PER_SUBDIR_MANIFEST_ENTRIES: Int = 25

    private val COMMON_MANIFEST_SUBDIRS = setOf(
        "bin", "chs", "cht", "cn", "jp", "en",
        "patch", "patches", "plugin", "plugins", "bepinex",
        "save", "saves", "savedata", "save_data", "userdata",
        "www", "game", "system", "data", "script", "scripts",
        "movie", "movies", "video", "dll", "dlls", "x86", "x64",
    )

    private data class CandidateLog(
        val key: String,
        val file: File,
        val priority: Int,
        val modifiedMs: Long,
        val freshForSession: Boolean,
    )

    fun collectEngineLogs(
        gameDir: File?,
        prefixDir: File?,
        sessionStartEpochMs: Long,
    ): Map<String, String> {
        val candidates = mutableListOf<CandidateLog>()
        val seenPaths = hashSetOf<String>()

        fun addCandidate(key: String, file: File, priority: Int) {
            val path = file.toPath()
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) return
            val len = runCatching { Files.size(path) }.getOrDefault(0L)
            if (len <= 0L) return
            val normalizedPath = path.toAbsolutePath().normalize().toString()
            if (!seenPaths.add(normalizedPath)) return
            val mtime = runCatching { Files.getLastModifiedTime(path, LinkOption.NOFOLLOW_LINKS).toMillis() }
                .getOrDefault(0L)
            val fresh = sessionStartEpochMs <= 0L || mtime >= sessionStartEpochMs - SESSION_TIME_TOLERANCE_MS
            candidates.add(
                CandidateLog(
                    key = key,
                    file = file,
                    priority = priority,
                    modifiedMs = mtime,
                    freshForSession = fresh,
                ),
            )
        }

        if (prefixDir != null) collectUnityCandidates(prefixDir, sessionStartEpochMs, ::addCandidate)
        if (gameDir != null && Files.isDirectory(gameDir.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            collectGameDirCandidates(gameDir, ::addCandidate)
        }

        val ordered = candidates.sortedWith(
            compareByDescending<CandidateLog> { it.freshForSession }
                .thenBy { it.priority }
                .thenByDescending { it.modifiedMs }
                .thenBy { it.key },
        )

        val result = linkedMapOf<String, String>()
        var remainingBytes = MAX_TOTAL_BYTES
        for (item in ordered) {
            if (remainingBytes <= 0) break
            val maxRead = minOf(MAX_SINGLE_FILE_BYTES, remainingBytes)
            val text = readRegularFileTailUtf8(item.file, maxRead) ?: continue
            if (text.isEmpty()) continue
            val byteLen = text.toByteArray(Charsets.UTF_8).size
            val finalText = if (byteLen <= remainingBytes) {
                text
            } else {
                truncateUtf8HeadBytes(text, remainingBytes)
            }
            if (finalText.isEmpty()) continue
            val uniqueKey = deduplicateKey(item.key, result.keys)
            result[uniqueKey] = finalText
            remainingBytes -= finalText.toByteArray(Charsets.UTF_8).size
        }
        return result
    }

    fun collectShallowDirectoryManifest(gameDir: File?, maxEntries: Int = 200): String {
        if (gameDir == null || !Files.isDirectory(gameDir.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            return "(gameDir unavailable)"
        }
        val cap = maxEntries.coerceAtLeast(1)
        val lines = mutableListOf<String>()
        var truncated = false

        fun push(line: String): Boolean {
            if (lines.size >= cap) {
                truncated = true
                return false
            }
            lines.add(line)
            return true
        }

        val rootChildren = listChildrenSorted(gameDir)
        for (child in rootChildren) {
            val childPath = child.toPath()
            when {
                Files.isSymbolicLink(childPath) -> {
                    if (!push("${child.name} -> [symlink]")) break
                }
                Files.isDirectory(childPath, LinkOption.NOFOLLOW_LINKS) -> {
                    if (!push("${child.name}/")) break
                    if (shouldExpandSubdir(child.name)) {
                        val subChildren = listChildrenSorted(child)
                        var shownInSubdir = 0
                        for (sub in subChildren) {
                            if (shownInSubdir >= MAX_PER_SUBDIR_MANIFEST_ENTRIES) {
                                val hidden = subChildren.size - shownInSubdir
                                push("  ${child.name}/... (+$hidden more)")
                                break
                            }
                            val subPath = sub.toPath()
                            val entryLine = when {
                                Files.isSymbolicLink(subPath) -> "  ${child.name}/${sub.name} -> [symlink]"
                                Files.isDirectory(subPath, LinkOption.NOFOLLOW_LINKS) -> "  ${child.name}/${sub.name}/"
                                Files.isRegularFile(subPath, LinkOption.NOFOLLOW_LINKS) -> {
                                    val size = runCatching { Files.size(subPath) }.getOrDefault(0L)
                                    "  ${child.name}/${sub.name} ($size B)"
                                }
                                else -> "  ${child.name}/${sub.name}"
                            }
                            if (!push(entryLine)) break
                            shownInSubdir++
                        }
                        if (truncated) break
                    }
                }
                Files.isRegularFile(childPath, LinkOption.NOFOLLOW_LINKS) -> {
                    val size = runCatching { Files.size(childPath) }.getOrDefault(0L)
                    if (!push("${child.name} ($size B)")) break
                }
                else -> {
                    if (!push(child.name)) break
                }
            }
        }

        return buildString {
            appendLine("# Shallow Directory Manifest (depth=1, maxEntries=$cap)")
            if (lines.isEmpty()) {
                appendLine("(empty directory)")
            } else {
                for (line in lines) {
                    appendLine(line)
                }
            }
            if (truncated) {
                appendLine("... (truncated at $cap entries)")
            }
        }
    }

    private fun collectUnityCandidates(
        prefixDir: File,
        sessionStartEpochMs: Long,
        addCandidate: (key: String, file: File, priority: Int) -> Unit,
    ) {
        val usersDir = resolveWineUsersDir(prefixDir) ?: return
        data class UnityProductLogs(
            val vendor: String,
            val product: String,
            val playerLog: File?,
            val playerPrevLog: File?,
            val latestMtime: Long,
        )

        val products = mutableListOf<UnityProductLogs>()
        for (userDir in listDirsNoFollow(usersDir)) {
            val appData = findChildDirNoFollow(userDir, "AppData") ?: continue
            val localLow = findChildDirNoFollow(appData, "LocalLow") ?: continue
            for (vendorDir in listDirsNoFollow(localLow)) {
                for (productDir in listDirsNoFollow(vendorDir)) {
                    var playerLog: File? = null
                    var playerPrevLog: File? = null
                    for (child in productDir.listFiles().orEmpty()) {
                        if (!Files.isRegularFile(child.toPath(), LinkOption.NOFOLLOW_LINKS)) continue
                        if (child.length() <= 0L) continue
                        when {
                            child.name.equals("Player.log", ignoreCase = true) -> playerLog = child
                            child.name.equals("Player-prev.log", ignoreCase = true) -> playerPrevLog = child
                        }
                    }
                    if (playerLog != null || playerPrevLog != null) {
                        val latestMtime = maxOf(
                            playerLog?.let { mtimeNoFollow(it) } ?: 0L,
                            playerPrevLog?.let { mtimeNoFollow(it) } ?: 0L,
                        )
                        products.add(
                            UnityProductLogs(
                                vendor = vendorDir.name,
                                product = productDir.name,
                                playerLog = playerLog,
                                playerPrevLog = playerPrevLog,
                                latestMtime = latestMtime,
                            ),
                        )
                    }
                }
            }
        }

        val selected = if (sessionStartEpochMs > 0L) {
            val threshold = sessionStartEpochMs - SESSION_TIME_TOLERANCE_MS
            products.filter { it.latestMtime >= threshold }.sortedByDescending { it.latestMtime }
        } else {
            products.sortedByDescending { it.latestMtime }.take(2)
        }

        for (prod in selected) {
            val folder = "${sanitizeSegment(prod.vendor)}_${sanitizeSegment(prod.product)}"
            prod.playerLog?.let { addCandidate("unity/$folder/Player.log", it, 1) }
            prod.playerPrevLog?.let { addCandidate("unity/$folder/Player-prev.log", it, 2) }
        }
    }

    private fun collectGameDirCandidates(
        gameDir: File,
        addCandidate: (key: String, file: File, priority: Int) -> Unit,
    ) {
        val rootChildren = gameDir.listFiles().orEmpty()
        for (child in rootChildren) {
            val path = child.toPath()
            if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                val lower = child.name.lowercase(Locale.ROOT)
                when {
                    lower == "krkr.console.log" || lower.endsWith(".console.log") ->
                        addCandidate("kirikiri/${sanitizeFileName(child.name)}", child, 1)
                    lower == "traceback.txt" || lower == "log.txt" ->
                        addCandidate("renpy/${sanitizeFileName(child.name)}", child, 1)
                    lower == "debug.log" || lower == "console.log" || lower == "error.log" ->
                        addCandidate("web_engine/${sanitizeFileName(child.name)}", child, 2)
                    isDxvkOrPatchLog(lower) ->
                        addCandidate("dxvk_patch/${sanitizeFileName(child.name)}", child, 2)
                }
            } else if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
                val dirLower = child.name.lowercase(Locale.ROOT)
                when (dirLower) {
                    "savedata" -> {
                        for (sub in listRegularFilesNoFollow(child)) {
                            if (sub.name.lowercase(Locale.ROOT).endsWith(".log")) {
                                addCandidate("kirikiri/savedata_${sanitizeFileName(sub.name)}", sub, 1)
                            }
                        }
                    }
                    "save", "userdata" -> {
                        for (sub in listRegularFilesNoFollow(child)) {
                            val subLower = sub.name.lowercase(Locale.ROOT)
                            if (subLower.endsWith(".console.log") || subLower.startsWith("krkr") && subLower.endsWith(".log")) {
                                addCandidate("kirikiri/${dirLower}_${sanitizeFileName(sub.name)}", sub, 2)
                            }
                        }
                    }
                    "game" -> {
                        for (sub in listRegularFilesNoFollow(child)) {
                            val subLower = sub.name.lowercase(Locale.ROOT)
                            if (subLower == "log.txt" || subLower == "traceback.txt") {
                                addCandidate("renpy/game_${sanitizeFileName(sub.name)}", sub, 1)
                            }
                        }
                    }
                    "www" -> {
                        for (sub in listRegularFilesNoFollow(child)) {
                            val subLower = sub.name.lowercase(Locale.ROOT)
                            if (subLower == "debug.log" || subLower == "console.log" || subLower == "error.log") {
                                addCandidate("web_engine/www_${sanitizeFileName(sub.name)}", sub, 2)
                            }
                        }
                    }
                    "bepinex" -> {
                        for (sub in listRegularFilesNoFollow(child)) {
                            if (sub.name.equals("LogOutput.log", ignoreCase = true)) {
                                addCandidate("bepinex/LogOutput.log", sub, 1)
                            }
                        }
                    }
                }
            }
        }
    }

    private fun isDxvkOrPatchLog(lowerName: String): Boolean {
        if (!lowerName.endsWith(".log")) return false
        return lowerName.endsWith("_d3d11.log") ||
            lowerName.endsWith("_d3d9.log") ||
            lowerName.endsWith("_dxgi.log") ||
            lowerName.endsWith("_d3d10.log") ||
            lowerName.endsWith("_d3d8.log") ||
            lowerName.startsWith("dxvk") ||
            lowerName.startsWith("hook") ||
            lowerName.startsWith("universal_patch")
    }

    private fun resolveWineUsersDir(prefixDir: File): File? {
        if (!Files.isDirectory(prefixDir.toPath(), LinkOption.NOFOLLOW_LINKS)) return null
        val dotWine = File(prefixDir, ".wine")
        val wineBase = if (Files.isDirectory(dotWine.toPath(), LinkOption.NOFOLLOW_LINKS)) dotWine else prefixDir
        val driveC = File(wineBase, "drive_c")
        if (!Files.isDirectory(driveC.toPath(), LinkOption.NOFOLLOW_LINKS)) return null
        val users = File(driveC, "users")
        return if (Files.isDirectory(users.toPath(), LinkOption.NOFOLLOW_LINKS)) users else null
    }

    private fun listDirsNoFollow(dir: File): List<File> =
        dir.listFiles().orEmpty()
            .filter { Files.isDirectory(it.toPath(), LinkOption.NOFOLLOW_LINKS) }
            .sortedBy { it.name.lowercase(Locale.ROOT) }

    private fun listRegularFilesNoFollow(dir: File): List<File> =
        dir.listFiles().orEmpty()
            .filter { Files.isRegularFile(it.toPath(), LinkOption.NOFOLLOW_LINKS) }
            .sortedBy { it.name.lowercase(Locale.ROOT) }

    private fun findChildDirNoFollow(parent: File, exactName: String): File? =
        parent.listFiles().orEmpty().firstOrNull {
            it.name.equals(exactName, ignoreCase = true) &&
                Files.isDirectory(it.toPath(), LinkOption.NOFOLLOW_LINKS)
        }

    private fun listChildrenSorted(dir: File): List<File> =
        dir.listFiles().orEmpty().sortedWith(
            compareBy<File> { !Files.isDirectory(it.toPath(), LinkOption.NOFOLLOW_LINKS) }
                .thenBy { it.name.lowercase(Locale.ROOT) },
        )

    private fun shouldExpandSubdir(name: String): Boolean {
        val lower = name.lowercase(Locale.ROOT)
        return lower in COMMON_MANIFEST_SUBDIRS || lower.endsWith("_data")
    }

    private fun mtimeNoFollow(file: File): Long =
        runCatching { Files.getLastModifiedTime(file.toPath(), LinkOption.NOFOLLOW_LINKS).toMillis() }
            .getOrDefault(0L)

    internal fun readRegularFileTailUtf8(file: File, maxBytes: Int): String? {
        if (maxBytes <= 0) return null
        val path = file.toPath()
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) return null
        return runCatching {
            RandomAccessFile(file, "r").use { raf ->
                val totalLen = raf.length()
                if (totalLen <= 0L) return@use ""
                val truncated = totalLen > maxBytes.toLong()
                if (!truncated) {
                    val bytes = ByteArray(totalLen.toInt())
                    raf.readFully(bytes)
                    return@use String(bytes, Charsets.UTF_8)
                }
                val headerTemplate = "# [truncated: last $maxBytes of $totalLen bytes]\n"
                val headerReserve = headerTemplate.toByteArray(Charsets.UTF_8).size + 8
                val bodyBudget = (maxBytes - headerReserve).coerceAtLeast(0)
                if (bodyBudget == 0) {
                    val bytes = ByteArray(maxBytes)
                    raf.seek(totalLen - maxBytes)
                    raf.readFully(bytes)
                    var start = 0
                    while (start < bytes.size && (bytes[start].toInt() and 0xC0) == 0x80) {
                        start++
                    }
                    return@use String(bytes, start, bytes.size - start, Charsets.UTF_8)
                }
                raf.seek(totalLen - bodyBudget.toLong())
                val bytes = ByteArray(bodyBudget)
                raf.readFully(bytes)
                var start = 0
                while (start < bytes.size && (bytes[start].toInt() and 0xC0) == 0x80) {
                    start++
                }
                val bodyLen = bytes.size - start
                val header = "# [truncated: last $bodyLen of $totalLen bytes]\n"
                header + String(bytes, start, bodyLen, Charsets.UTF_8)
            }
        }.getOrNull()
    }

    private fun truncateUtf8HeadBytes(text: String, maxBytes: Int): String {
        val bytes = text.toByteArray(Charsets.UTF_8)
        if (bytes.size <= maxBytes) return text
        var end = maxBytes
        while (end > 0 && (bytes[end].toInt() and 0xC0) == 0x80) {
            end--
        }
        return if (end <= 0) "" else String(bytes, 0, end, Charsets.UTF_8)
    }

    private fun sanitizeSegment(name: String): String =
        name.replace(Regex("[^A-Za-z0-9._-]"), "_").trim('_').ifBlank { "unknown" }.take(32)

    private fun sanitizeFileName(name: String): String =
        name.replace(Regex("[^A-Za-z0-9._-]"), "_").trim('_').ifBlank { "engine.log" }.take(48)

    private fun deduplicateKey(baseKey: String, existing: Set<String>): String {
        if (baseKey !in existing) return baseKey
        var idx = 2
        while ("${baseKey}_$idx" in existing) idx++
        return "${baseKey}_$idx"
    }
}
