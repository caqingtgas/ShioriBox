package io.github.caqingtgas.shioribox.diag

import java.io.BufferedOutputStream
import java.io.File
import java.io.FilterOutputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

data class TelemetryBundleInput(
    val bundleId: String,
    val sessionId: String,
    val trigger: String,
    val metadataJson: String,
    val sessionLogFile: File? = null,
    val sessionLogFallbackText: String? = null,
    val wineserverLogFile: File? = null,
    val xserverLogFile: File? = null,
    val vulkanWrapperLogFile: File? = null,
    val launcherLogFile: File? = null,
    val logcatText: String? = null,
    val x11WindowsText: String? = null,
    val hangXrayText: String? = null,
    val regDiffText: String? = null,
    val gameDirManifestText: String? = null,
    val envSnapshotText: String? = null,
    val engineLogs: Map<String, String> = emptyMap(),
    val canvasSnapshotJpeg: ByteArray? = null,
    val crashReportText: String? = null,
    val exitReasonsText: String? = null,
    val lavRegisterWow64LogFile: File? = null,
    val lavRegisterArm64EcLogFile: File? = null,
)

data class PackedTelemetryBundle(
    val bundleId: String,
    val sessionId: String,
    val trigger: String,
    val zipFile: File,
    val sizeBytes: Long,
    val sha256Hex: String,
    val entryNames: List<String>,
)

object IncrementalTelemetryPacker {
    const val MAX_ZIP_BYTES: Long = 14L * 1024L * 1024L

    private const val CAP_CRASH_BYTES = 256 * 1024
    private const val CAP_EXIT_REASONS_BYTES = 256 * 1024
    private const val CAP_CANVAS_BYTES = 1024 * 1024
    private const val CAP_X11_BYTES = 256 * 1024
    private const val CAP_HANG_XRAY_BYTES = 512 * 1024
    private const val CAP_REG_DIFF_BYTES = 128 * 1024
    private const val CAP_ENV_SNAPSHOT_BYTES = 256 * 1024
    private const val CAP_MANIFEST_BYTES = 128 * 1024
    private const val CAP_LAUNCHER_TAIL_BYTES = 128 * 1024
    private const val CAP_LAV_REGISTER_BYTES = 64 * 1024
    private const val CAP_LOGCAT_BYTES = 512 * 1024
    private const val CAP_WINESERVER_BYTES = 1024 * 1024
    private const val CAP_XSERVER_BYTES = 1024 * 1024
    private const val CAP_VULKAN_WRAPPER_BYTES = 2 * 1024 * 1024
    private const val CAP_SESSION_LOG_BYTES = 6 * 1024 * 1024
    private const val CAP_ENGINE_LOG_BYTES = 256 * 1024
    private const val BUNDLE_ID_MAX_LEN = 80

    private val BUNDLE_ID_REGEX = Regex("^[A-Za-z0-9._-]{4,80}$")

    fun generateBundleId(
        trigger: String,
        sessionId: String,
        nowEpochMs: Long = System.currentTimeMillis(),
    ): String {
        val prefix = when (trigger) {
            "session_exit" -> "exit"
            "manual_capsule" -> "cap"
            "app_crash" -> "crash"
            TRIGGER_APP_STATUS -> "status"
            "smoke_test" -> "smoke"
            else -> "diag"
        }
        val shortSid = sessionId
            .replace(Regex("[^A-Za-z0-9]"), "")
            .take(8)
            .ifEmpty { "nosid" }
        val rand = UUID.randomUUID().toString().replace("-", "").take(6)
        return "${prefix}_${nowEpochMs}_${shortSid}_$rand".take(BUNDLE_ID_MAX_LEN)
    }

    fun sanitizeBundleId(raw: String): String {
        if (BUNDLE_ID_REGEX.matches(raw)) return raw
        val cleaned = raw.replace(Regex("[^A-Za-z0-9._-]"), "_").take(BUNDLE_ID_MAX_LEN)
        return if (cleaned.length >= 4) cleaned else "${cleaned}_${System.currentTimeMillis()}".take(BUNDLE_ID_MAX_LEN)
    }

    fun pack(
        input: TelemetryBundleInput,
        outputZip: File,
        maxZipBytes: Long = MAX_ZIP_BYTES,
    ): PackedTelemetryBundle {
        require(maxZipBytes >= 512L) { "maxZipBytes must be at least 512 bytes" }
        val safeBundleId = sanitizeBundleId(input.bundleId)
        val outPath = outputZip.toPath().toAbsolutePath()
        outPath.parent?.let { Files.createDirectories(it) }

        val preparedEntries = buildOrderedEntries(input)
        // Try full pack first; if compressed ZIP still exceeds maxZipBytes (e.g. incompressible data),
        // progressively drop lower-priority optional entries and shrink remaining text payloads.
        var maxOptionalCount = preparedEntries.size
        var textScale = 1.0
        var finalTemp: File? = null
        var finalSha = ""
        var finalSize = 0L
        var finalEntryNames: List<String> = emptyList()

        try {
            for (attempt in 0 until 8) {
                val tempPath = Files.createTempFile(outPath.parent, ".tmp-$safeBundleId-", ".zip")
                val tempFile = tempPath.toFile()
                var keepTemp = false
                try {
                    val attemptEntries = selectEntriesForPass(preparedEntries, maxOptionalCount, textScale)
                    val (sha, size, names) = writeZipTemp(tempFile, attemptEntries)
                    if (size <= maxZipBytes) {
                        finalTemp = tempFile
                        finalSha = sha
                        finalSize = size
                        finalEntryNames = names
                        keepTemp = true
                        break
                    }
                } finally {
                    if (!keepTemp) {
                        runCatching { Files.deleteIfExists(tempPath) }
                    }
                }
                if (maxOptionalCount > 1) {
                    maxOptionalCount = (maxOptionalCount * 2) / 3
                    if (maxOptionalCount < 1) maxOptionalCount = 1
                }
                textScale *= 0.4
            }

            if (finalTemp == null) {
                // Absolute minimal fallback: metadata.json only (always valid ZIP <= maxZipBytes).
                val tempPath = Files.createTempFile(outPath.parent, ".tmp-$safeBundleId-", ".zip")
                val tempFile = tempPath.toFile()
                var keepTemp = false
                try {
                    val metaOnly = preparedEntries.take(1)
                    val (sha, size, names) = writeZipTemp(tempFile, metaOnly)
                    check(size <= maxZipBytes) {
                        "metadata.json alone ($size B) exceeds maxZipBytes ($maxZipBytes B)"
                    }
                    finalTemp = tempFile
                    finalSha = sha
                    finalSize = size
                    finalEntryNames = names
                    keepTemp = true
                } finally {
                    if (!keepTemp) {
                        runCatching { Files.deleteIfExists(tempPath) }
                    }
                }
            }

            val completedPath = checkNotNull(finalTemp).toPath()
            try {
                Files.move(
                    completedPath,
                    outPath,
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(completedPath, outPath, StandardCopyOption.REPLACE_EXISTING)
            }
            finalTemp = null

            return PackedTelemetryBundle(
                bundleId = safeBundleId,
                sessionId = input.sessionId,
                trigger = input.trigger,
                zipFile = outputZip,
                sizeBytes = finalSize,
                sha256Hex = finalSha,
                entryNames = finalEntryNames,
            )
        } finally {
            finalTemp?.let { runCatching { Files.deleteIfExists(it.toPath()) } }
        }
    }

    private data class ZipEntryData(
        val name: String,
        val bytes: ByteArray,
        val isBinary: Boolean,
        val required: Boolean,
    )

    private fun buildOrderedEntries(input: TelemetryBundleInput): List<ZipEntryData> {
        val entries = mutableListOf<ZipEntryData>()
        val usedNames = hashSetOf<String>()

        fun addBytes(name: String, bytes: ByteArray?, isBinary: Boolean, required: Boolean = false) {
            if (bytes == null || bytes.isEmpty()) return
            if (!usedNames.add(name)) return
            entries.add(ZipEntryData(name = name, bytes = bytes, isBinary = isBinary, required = required))
        }

        fun addText(name: String, text: String?, maxBytes: Int, required: Boolean = false) {
            if (text.isNullOrBlank()) return
            val bytes = boundedTailUtf8Bytes(text, maxBytes)
            addBytes(name, bytes, isBinary = false, required = required)
        }

        fun addFileTail(name: String, file: File?, maxBytes: Int, fallbackText: String? = null, capWithHeader: Boolean = false) {
            val fileBytes = file?.let { readFileTailBytesNoFollow(it, maxBytes) }
            if (fileBytes != null && fileBytes.isNotEmpty()) {
                addBytes(name, if (capWithHeader) tailSliceUtf8Bytes(fileBytes, maxBytes) else fileBytes, isBinary = false)
            } else if (!fallbackText.isNullOrBlank()) {
                addText(name, fallbackText, maxBytes)
            }
        }

        // Priority order: metadata & crash evidence -> canvas & live diagnostics -> session logs -> engine logs.
        val metaBytes = input.metadataJson.ifBlank { "{}" }.toByteArray(Charsets.UTF_8)
        addBytes("metadata.json", metaBytes, isBinary = false, required = true)

        addText("crash_report.txt", input.crashReportText, CAP_CRASH_BYTES)
        addText("exit_reasons.txt", input.exitReasonsText, CAP_EXIT_REASONS_BYTES)

        val canvasBytes = input.canvasSnapshotJpeg
        if (canvasBytes != null && canvasBytes.isNotEmpty() && canvasBytes.size <= CAP_CANVAS_BYTES) {
            addBytes("canvas_snapshot.jpg", canvasBytes, isBinary = true)
        }

        addText("x11_windows.txt", input.x11WindowsText, CAP_X11_BYTES)
        addText("hang_xray.txt", input.hangXrayText, CAP_HANG_XRAY_BYTES)
        addText("reg_diff.txt", input.regDiffText, CAP_REG_DIFF_BYTES)
        addText("env_snapshot.txt", input.envSnapshotText, CAP_ENV_SNAPSHOT_BYTES)
        addText("game_dir_manifest.txt", input.gameDirManifestText, CAP_MANIFEST_BYTES)
        addFileTail("launcher_tail.log", input.launcherLogFile, CAP_LAUNCHER_TAIL_BYTES)
        addFileTail("lav-register-wow64.log", input.lavRegisterWow64LogFile, CAP_LAV_REGISTER_BYTES, capWithHeader = true)
        addFileTail("lav-register-arm64ec.log", input.lavRegisterArm64EcLogFile, CAP_LAV_REGISTER_BYTES, capWithHeader = true)
        addText("logcat.log", input.logcatText, CAP_LOGCAT_BYTES)
        addFileTail("wineserver.log", input.wineserverLogFile, CAP_WINESERVER_BYTES)
        addFileTail("xserver.log", input.xserverLogFile, CAP_XSERVER_BYTES)
        addFileTail("vulkan_wrapper.log", input.vulkanWrapperLogFile, CAP_VULKAN_WRAPPER_BYTES)
        addFileTail(
            name = "session.log",
            file = input.sessionLogFile,
            maxBytes = CAP_SESSION_LOG_BYTES,
            fallbackText = input.sessionLogFallbackText,
        )

        for ((rawRelPath, content) in input.engineLogs) {
            if (content.isBlank()) continue
            val safeEntryPath = sanitizeEngineLogZipPath(rawRelPath, usedNames)
            val bytes = boundedTailUtf8Bytes(content, CAP_ENGINE_LOG_BYTES)
            if (bytes.isNotEmpty() && usedNames.add(safeEntryPath)) {
                entries.add(ZipEntryData(name = safeEntryPath, bytes = bytes, isBinary = false, required = false))
            }
        }

        return entries
    }

    private fun selectEntriesForPass(
        allEntries: List<ZipEntryData>,
        maxCount: Int,
        textScale: Double,
    ): List<ZipEntryData> {
        val chosen = allEntries.take(maxCount.coerceAtLeast(1))
        if (textScale >= 0.999) return chosen
        return chosen.map { entry ->
            if (entry.required || entry.isBinary) {
                entry
            } else {
                val targetLen = (entry.bytes.size * textScale).toInt().coerceAtLeast(256)
                if (entry.bytes.size <= targetLen) {
                    entry
                } else {
                    entry.copy(bytes = tailSliceUtf8Bytes(entry.bytes, targetLen))
                }
            }
        }
    }

    private fun writeZipTemp(
        tempFile: File,
        entries: List<ZipEntryData>,
    ): Triple<String, Long, List<String>> {
        val digest = MessageDigest.getInstance("SHA-256")
        val names = mutableListOf<String>()
        var bytesWritten = 0L
        tempFile.outputStream().use { fos ->
            val counting = CountingOutputStream(fos)
            DigestOutputStream(counting, digest).use { dos ->
                ZipOutputStream(BufferedOutputStream(dos, 32 * 1024)).use { zos ->
                    zos.setLevel(Deflater.DEFAULT_COMPRESSION)
                    for (entry in entries) {
                        val ze = ZipEntry(entry.name)
                        zos.putNextEntry(ze)
                        zos.write(entry.bytes)
                        zos.closeEntry()
                        names.add(entry.name)
                    }
                    zos.finish()
                    zos.flush()
                }
                dos.flush()
            }
            bytesWritten = counting.count
        }
        val actualSize = tempFile.length()
        val shaHex = digest.digest().joinToString("") { "%02x".format(it) }
        return Triple(shaHex, if (actualSize > 0L) actualSize else bytesWritten, names)
    }

    private fun readFileTailBytesNoFollow(file: File, maxBytes: Int): ByteArray? {
        if (maxBytes <= 0) return null
        val path = file.toPath()
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) return null
        return runCatching {
            RandomAccessFile(file, "r").use { raf ->
                val totalLen = raf.length()
                if (totalLen <= 0L) return@use ByteArray(0)
                val toRead = minOf(totalLen, maxBytes.toLong()).toInt()
                val truncated = totalLen > toRead
                if (truncated) {
                    raf.seek(totalLen - toRead)
                }
                val raw = ByteArray(toRead)
                raf.readFully(raw)
                if (!truncated) return@use raw
                var start = 0
                while (start < raw.size && (raw[start].toInt() and 0xC0) == 0x80) {
                    start++
                }
                val prefix = "# [truncated: last ${raw.size - start} of $totalLen bytes]\n".toByteArray(Charsets.UTF_8)
                val bodyLen = raw.size - start
                ByteArray(prefix.size + bodyLen).also { out ->
                    System.arraycopy(prefix, 0, out, 0, prefix.size)
                    System.arraycopy(raw, start, out, prefix.size, bodyLen)
                }
            }
        }.getOrNull()
    }

    private fun boundedTailUtf8Bytes(text: String, maxBytes: Int): ByteArray {
        val raw = text.toByteArray(Charsets.UTF_8)
        if (raw.size <= maxBytes) return raw
        return tailSliceUtf8Bytes(raw, maxBytes)
    }

    private fun tailSliceUtf8Bytes(raw: ByteArray, maxBytes: Int): ByteArray {
        if (raw.size <= maxBytes) return raw
        val prefix = "[earlier content truncated]\n".toByteArray(Charsets.UTF_8)
        val keep = (maxBytes - prefix.size).coerceAtLeast(64)
        var start = (raw.size - keep).coerceAtLeast(0)
        while (start < raw.size && (raw[start].toInt() and 0xC0) == 0x80) {
            start++
        }
        val bodyLen = raw.size - start
        return ByteArray(prefix.size + bodyLen).also { out ->
            System.arraycopy(prefix, 0, out, 0, prefix.size)
            System.arraycopy(raw, start, out, prefix.size, bodyLen)
        }
    }

    private fun sanitizeEngineLogZipPath(rawRelPath: String, usedNames: Set<String>): String {
        val segments = rawRelPath
            .replace('\\', '/')
            .split('/')
            .mapNotNull { seg ->
                val trimmed = seg.trim()
                if (trimmed.isEmpty() || trimmed == "." || trimmed == "..") {
                    null
                } else {
                    trimmed.replace(Regex("[^A-Za-z0-9._-]"), "_").take(48).ifEmpty { null }
                }
            }
        val rel = if (segments.isEmpty()) "engine.log" else segments.joinToString("/")
        val base = "engine_logs/$rel"
        if (base !in usedNames) return base
        var idx = 2
        while ("engine_logs/${idx}_$rel" in usedNames) idx++
        return "engine_logs/${idx}_$rel"
    }

    private class CountingOutputStream(out: OutputStream) : FilterOutputStream(out) {
        var count: Long = 0L
            private set

        override fun write(b: Int) {
            out.write(b)
            count++
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            out.write(b, off, len)
            count += len
        }
    }
}
