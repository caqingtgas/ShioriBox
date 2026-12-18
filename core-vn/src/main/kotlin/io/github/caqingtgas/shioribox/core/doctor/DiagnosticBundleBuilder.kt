package io.github.caqingtgas.shioribox.core.doctor

import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

object DiagnosticBundleBuilder {
    const val MAX_TOTAL_LOG_BYTES: Long = 32L * 1024L * 1024L
    const val MAX_RETENTION_DAYS: Int = 7
    private const val DAY_MS = 24L * 60 * 60 * 1000
    private const val MAX_EXPORTED_LOGS = 32
    private const val MAX_LOG_CHARS = 4 * 1024 * 1024
    private const val MAX_METADATA_CHARS = 128 * 1024
    private val fileName = Regex("[a-zA-Z0-9][a-zA-Z0-9._-]{0,63}")

    fun enforceLogQuota(logsDir: File, nowEpochMs: Long = System.currentTimeMillis()) {
        val root = logsDir.toPath()
        if (!Files.isDirectory(root, NOFOLLOW_LINKS)) return
        val age = MAX_RETENTION_DAYS * DAY_MS
        val cutoff = nowEpochMs.coerceAtLeast(Long.MIN_VALUE + age) - age
        val files = Files.walk(root).use { stream ->
            stream.filter { Files.isRegularFile(it, NOFOLLOW_LINKS) }
                .map { LogFile(it, Files.size(it), Files.getLastModifiedTime(it, NOFOLLOW_LINKS).toMillis()) }
                .iterator().asSequence().toList()
        }

        var bytes = files.sumOf { it.bytes }
        for (log in files.sortedWith(compareBy({ it.modified }, { it.path.toString() }))) {
            if (log.modified < cutoff || bytes > MAX_TOTAL_LOG_BYTES) {
                Files.deleteIfExists(log.path)
                bytes -= log.bytes
            }
        }
    }

    fun createSanitizedZip(
        outputZip: File,
        sessionId: String,
        metadataJson: String,
        rawLogs: Map<String, String>,
        gameDirPath: String? = null,
        sanitizePaths: Boolean = true,
    ) {
        val safeSession = sessionId.takeIf(fileName::matches) ?: "session"
        val verifiedMeta = safeMetadata(metadataJson, gameDirPath, sanitizePaths)
        val metadata = JsonObject(linkedMapOf("sessionId" to JsonPrimitive(safeSession)) + verifiedMeta)
            .toString().toByteArray(Charsets.UTF_8)
        val output = outputZip.toPath().toAbsolutePath()
        Files.createDirectories(output.parent)
        val temp = Files.createTempFile(output.parent, ".shioribox-doctor-", ".tmp")
        try {
            ZipOutputStream(Files.newOutputStream(temp).buffered()).use { zip ->
                fun add(name: String, bytes: ByteArray) {
                    zip.putNextEntry(ZipEntry(name))
                    zip.write(bytes)
                    zip.closeEntry()
                }
                add("metadata.json", metadata)
                var remaining = (MAX_TOTAL_LOG_BYTES - metadata.size).toInt()
                val seenNames = hashSetOf<String>()
                for ((i, log) in rawLogs.entries.sortedBy { it.key }.take(MAX_EXPORTED_LOGS).withIndex()) {
                    if (remaining == 0) break
                    // Supplied labels are not paths to files; only package the supplied text.
                    val label = if (!sanitizePaths) {
                        log.key.takeIf(fileName::matches)?.lowercase(Locale.ROOT)
                    } else {
                        log.key.takeIf(fileName::matches)?.lowercase(Locale.ROOT)
                            ?.takeIf { it.substringBeforeLast('.') in STANDARD_LOG_NAMES }
                            ?.let { if (it.endsWith(".log") || it.endsWith(".txt")) it else "$it.log" }
                    }
                    val name = label?.takeIf { seenNames.add(it) } ?: "log-${i + 1}.log"
                    val sliced = boundedTail(log.value)
                    val payload = if (sanitizePaths) {
                        CrashDoctorEngine.scrubSensitivePaths(sliced, gameDirPath)
                    } else {
                        sliced
                    }
                    val bytes = payload.toByteArray(Charsets.UTF_8)
                    var size = minOf(remaining, bytes.size)
                    if (size < bytes.size) {
                        // Clip at a UTF-8 code point boundary.
                        while (size > 0 && (bytes[size].toInt() and 0xc0) == 0x80) size--
                    }
                    add("logs/$name", if (size == bytes.size) bytes else bytes.copyOf(size))
                    remaining -= size
                }
            }
            try {
                Files.move(temp, output, ATOMIC_MOVE, REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temp, output, REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(temp)
        }
    }

    private data class LogFile(val path: Path, val bytes: Long, val modified: Long)

    private fun boundedTail(log: String): String {
        if (log.length <= MAX_LOG_CHARS) return log
        val start = log.indexOf('\n', log.length - MAX_LOG_CHARS)
        return if (start < 0) "[oversize log line omitted]" else "[earlier log omitted]\n" + log.substring(start + 1)
    }

    private fun safeMetadata(metadataJson: String, gameDirPath: String?, sanitizePaths: Boolean): Map<String, JsonElement> {
        if (metadataJson.length > MAX_METADATA_CHARS) return emptyMap()
        val parsed = try {
            // Reject extremely deep data before handing it to the JSON parser.
            if (!boundedNesting(metadataJson)) return emptyMap()
            Json.parseToJsonElement(metadataJson) as? JsonObject ?: return emptyMap()
        } catch (_: IllegalArgumentException) { return emptyMap() }
        fun clean(value: JsonElement, depth: Int): JsonElement? = if (depth > 4) null else when (value) {
            is JsonPrimitive -> if (value.isString) JsonPrimitive(
                if (sanitizePaths) CrashDoctorEngine.scrubSensitivePaths(value.content, gameDirPath).take(400)
                else value.content.take(400)
            ) else value
            is JsonArray -> JsonArray(value.take(16).mapNotNull { clean(it, depth + 1) })
            is JsonObject -> JsonObject(value.entries.filter { it.key.lowercase(Locale.ROOT) in META_KEYS }
                .mapNotNull { (key, item) -> clean(item, depth + 1)?.let { key to it } }.toMap())
        }
        return (clean(parsed, 0) as? JsonObject).orEmpty()
    }

    private fun boundedNesting(json: String): Boolean {
        var depth = 0
        var quoted = false
        var escaped = false
        for (ch in json) {
            if (escaped) { escaped = false; continue }
            if (quoted && ch == '\\') { escaped = true; continue }
            if (ch == '"') { quoted = !quoted; continue }
            if (quoted) continue
            if (ch == '[' || ch == '{') { if (++depth > 12) return false }
            if (ch == ']' || ch == '}') { if (--depth < 0) return false }
        }
        return depth == 0 && !quoted
    }

    private val STANDARD_LOG_NAMES = setOf("wine", "box64", "fex", "launch", "launcher", "stdout", "stderr", "runtime", "session", "logcat")
    private val META_KEYS = setOf("app", "device", "gpu", "gpurenderer", "gpumodel", "android", "androidversion", "androidrelease", "androidsdk", "sdkinteger", "api",
        "sdkint", "model", "manufacturer", "appversion", "appversionname", "engine", "engineid", "enginefingerprint",
        "displayname", "confidence", "matchedsignals", "pearchitecture", "architecture", "container", "config", "preset",
        "recommendedpreset", "renderer", "rendererbackend", "vulkandriver", "driver", "wineruntime", "runtime",
        "runtimeready", "translatorpreset", "locale", "activelocale", "videosafemode", "virtualdesktop", "resolution",
        "exitcode", "rundurationms", "durationms", "version", "schemaversion", "format")
}
