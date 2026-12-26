package io.github.caqingtgas.shioribox.diag

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import androidx.annotation.RequiresApi
import io.github.caqingtgas.shioribox.BuildConfig
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.PrintWriter
import java.io.StringWriter
import java.nio.file.Files
import java.nio.file.LinkOption
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicBoolean

data class PendingCrashReport(
    val crashReportText: String?,
    val exitReasonsText: String?,
    val crashTimestampEpochMs: Long,
    internal val sourceCrashFiles: List<File> = emptyList(),
    internal val candidateLastExitTs: Long = 0L,
)

object AppCrashTracker {
    private const val PREFS_NAME = "shioribox_crash_tracker"
    private const val KEY_LAST_SEEN_EXIT_TS = "last_seen_exit_ts"
    private const val PENDING_PREFIX = "pending_crash_"
    private const val PENDING_SUFFIX = ".txt"
    private const val MAX_STACK_CHARS = 64 * 1024
    private const val MAX_COMBINED_CRASH_CHARS = 128 * 1024
    private const val HEAD_EXIT_TRACE_BYTES = 44 * 1024
    private const val TAIL_EXIT_TRACE_BYTES = 20 * 1024
    private const val MAX_EXIT_TRACE_BYTES = HEAD_EXIT_TRACE_BYTES + TAIL_EXIT_TRACE_BYTES
    private const val MAX_TRACE_SCAN_BYTES = 4 * 1024 * 1024

    private val installed = AtomicBoolean(false)
    private val consumeLock = Any()
    @Volatile
    private var telemetryActiveProvider: () -> Boolean = { false }
    @Volatile
    private var onUncaughtCrashHook: (() -> Unit)? = null

    fun install(
        context: Context,
        isTelemetryActive: () -> Boolean = { false },
        onUncaughtCrash: (() -> Unit)? = null,
    ) {
        telemetryActiveProvider = isTelemetryActive
        onUncaughtCrashHook = onUncaughtCrash
        if (!installed.compareAndSet(false, true)) return
        val appContext = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                runCatching { onUncaughtCrashHook?.invoke() }
                if (runCatching { telemetryActiveProvider() }.getOrDefault(false)) {
                    writePendingCrashSafely(appContext, thread, throwable)
                }
            } catch (_: Throwable) {
                // Never throw from the crash handler or swallow the original crash.
            } finally {
                previous?.uncaughtException(thread, throwable)
            }
        }
    }

    /**
     * Reads pending crash files and new historical exit reasons WITHOUT deleting source files or
     * advancing the cursor yet. Call [acknowledgePendingCrashReport] only after the bundle has been
     * durably enqueued into [TelemetryQueueStore].
     */
    fun peekPendingCrashReport(
        context: Context,
        telemetryActive: Boolean = true,
        minAllowedTimestampMs: Long = 0L,
    ): PendingCrashReport? {
        if (!telemetryActive) return null
        synchronized(consumeLock) {
            val appContext = context.applicationContext
            val crashPeek = peekPendingCrashFiles(appContext, minAllowedTimestampMs)
            val exitPeek = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                runCatching { peekHistoricalExitReasonsApi30(appContext, minAllowedTimestampMs) }.getOrNull()
            } else {
                null
            }
            val crashText = crashPeek.text
            val exitText = exitPeek?.text

            if (crashText.isNullOrBlank() && exitText.isNullOrBlank()) {
                // Still advance cursor if there were only benign or pre-pairing exits since last boot.
                if (exitPeek != null && exitPeek.maxSeenTs > exitPeek.previousSeenTs) {
                    advanceExitCursorLocked(appContext, exitPeek.maxSeenTs)
                }
                return null
            }
            val ts = maxOf(crashPeek.latestTs, exitPeek?.latestAbnormalTs ?: 0L)
                .takeIf { it > 0L } ?: System.currentTimeMillis()
            return PendingCrashReport(
                crashReportText = crashText?.takeIf { it.isNotBlank() },
                exitReasonsText = exitText?.takeIf { it.isNotBlank() },
                crashTimestampEpochMs = ts,
                sourceCrashFiles = crashPeek.files,
                candidateLastExitTs = exitPeek?.maxSeenTs ?: 0L,
            )
        }
    }

    /**
     * Commits consumption of a previously peeked [PendingCrashReport] after durable enqueue.
     */
    fun acknowledgePendingCrashReport(context: Context, report: PendingCrashReport) {
        synchronized(consumeLock) {
            val appContext = context.applicationContext
            for (file in report.sourceCrashFiles) {
                runCatching { Files.deleteIfExists(file.toPath()) }
            }
            if (report.candidateLastExitTs > 0L) {
                advanceExitCursorLocked(appContext, report.candidateLastExitTs)
            }
        }
    }

    fun clearPendingCrashFiles(
        context: Context,
        advanceCursorToEpochMs: Long = System.currentTimeMillis(),
    ) {
        synchronized(consumeLock) {
            val appContext = context.applicationContext
            val logsDir = File(appContext.filesDir, "logs")
            if (Files.isDirectory(logsDir.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                logsDir.listFiles { f ->
                    Files.isRegularFile(f.toPath(), LinkOption.NOFOLLOW_LINKS) &&
                        f.name.startsWith(PENDING_PREFIX) &&
                        f.name.endsWith(PENDING_SUFFIX)
                }.orEmpty().forEach { f ->
                    runCatching { Files.deleteIfExists(f.toPath()) }
                }
            }
            if (advanceCursorToEpochMs > 0L) {
                advanceExitCursorLocked(appContext, advanceCursorToEpochMs)
            }
        }
    }

    /**
     * Advances the historical exit cursor to at least [minEpochMs] (used when pairing is
     * authorized or revoked so pre-pairing OS exit records are never retroactively uploaded).
     */
    fun advanceExitCursor(context: Context, minEpochMs: Long = System.currentTimeMillis()) {
        synchronized(consumeLock) {
            advanceExitCursorLocked(context.applicationContext, minEpochMs)
        }
    }

    fun consumePendingCrashReport(context: Context): PendingCrashReport? {
        val report = peekPendingCrashReport(context) ?: return null
        acknowledgePendingCrashReport(context, report)
        return report
    }

    private fun advanceExitCursorLocked(appContext: Context, candidateTs: Long) {
        val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val existing = prefs.getLong(KEY_LAST_SEEN_EXIT_TS, 0L)
        if (candidateTs > existing) {
            check(prefs.edit().putLong(KEY_LAST_SEEN_EXIT_TS, candidateTs).commit()) {
                "无法保存系统退出记录的时间边界"
            }
        }
    }

    private fun writePendingCrashSafely(appContext: Context, thread: Thread, throwable: Throwable) {
        val nowMs = System.currentTimeMillis()
        val logsDir = File(appContext.filesDir, "logs")
        if (!logsDir.exists()) {
            logsDir.mkdirs()
        }
        val target = File(logsDir, "$PENDING_PREFIX$nowMs$PENDING_SUFFIX")
        val sw = StringWriter(4096)
        PrintWriter(sw).use { pw ->
            throwable.printStackTrace(pw)
            pw.flush()
        }
        val stack = sw.toString().let {
            if (it.length > MAX_STACK_CHARS) it.take(MAX_STACK_CHARS) + "\n... [stack trace truncated]\n" else it
        }
        val content = buildString {
            appendLine("=== ShioriBox Uncaught Exception ===")
            appendLine("timestampUtc=${formatUtc(nowMs)}")
            appendLine("timestampEpochMs=$nowMs")
            appendLine("appVersion=${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
            appendLine("device=${Build.MANUFACTURER} ${Build.MODEL}")
            appendLine("android=${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
            appendLine("abi=${Build.SUPPORTED_ABIS.joinToString(",")}")
            appendLine("thread=${thread.name} (id=${thread.id})")
            appendLine("exception=${throwable.javaClass.name}: ${throwable.message.orEmpty()}")
            appendLine("--- Stack Trace ---")
            append(stack)
            if (!stack.endsWith('\n')) append('\n')
        }
        FileOutputStream(target).use { fos ->
            fos.write(content.toByteArray(Charsets.UTF_8))
            fos.flush()
            runCatching { fos.fd.sync() }
        }
    }

    private data class CrashFilePeek(val text: String?, val latestTs: Long, val files: List<File>)

    internal data class HistoricalExitRecord(
        val timestampEpochMs: Long,
        val reason: Int,
    )

    internal fun filterAuthorizedAbnormalExitRecords(
        records: List<HistoricalExitRecord>,
        lastSeenExitTs: Long,
        minAllowedTimestampMs: Long,
        abnormalReasons: Set<Int>,
    ): List<HistoricalExitRecord> {
        val effectiveFloor = maxOf(lastSeenExitTs, minAllowedTimestampMs)
        return records
            .filter { it.timestampEpochMs > effectiveFloor && it.reason in abnormalReasons }
            .sortedBy { it.timestampEpochMs }
    }

    private fun peekPendingCrashFiles(
        appContext: Context,
        minAllowedTimestampMs: Long = 0L,
    ): CrashFilePeek {
        val logsDir = File(appContext.filesDir, "logs")
        if (!Files.isDirectory(logsDir.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            return CrashFilePeek(null, 0L, emptyList())
        }
        val pendingFiles = logsDir.listFiles { f ->
            f.name.startsWith(PENDING_PREFIX) &&
                f.name.endsWith(PENDING_SUFFIX) &&
                Files.isRegularFile(f.toPath(), LinkOption.NOFOLLOW_LINKS)
        }?.sortedBy { it.lastModified() }.orEmpty()
        if (pendingFiles.isEmpty()) return CrashFilePeek(null, 0L, emptyList())

        val combined = StringBuilder()
        var latestTs = 0L
        val includedFiles = mutableListOf<File>()
        for (file in pendingFiles) {
            val parsedTs = file.name
                .removePrefix(PENDING_PREFIX)
                .removeSuffix(PENDING_SUFFIX)
                .toLongOrNull()
                ?: file.lastModified()
            if (minAllowedTimestampMs > 0L && parsedTs < minAllowedTimestampMs) {
                // Pre-pairing crash file: discard without uploading.
                runCatching { Files.deleteIfExists(file.toPath()) }
                continue
            }
            includedFiles.add(file)
            if (parsedTs > latestTs) latestTs = parsedTs

            val text = runCatching { file.readText(Charsets.UTF_8) }.getOrDefault("")
            if (text.isNotBlank() && combined.length < MAX_COMBINED_CRASH_CHARS) {
                if (combined.isNotEmpty()) combined.append("\n")
                val remaining = MAX_COMBINED_CRASH_CHARS - combined.length
                if (text.length <= remaining) {
                    combined.append(text)
                } else {
                    combined.append(text.take(remaining)).append("\n... [crash report truncated]\n")
                }
            }
        }
        val result = combined.toString().takeIf { it.isNotBlank() }
        return CrashFilePeek(result, latestTs, includedFiles)
    }

    private data class ExitReasonsPeek(
        val text: String?,
        val latestAbnormalTs: Long,
        val previousSeenTs: Long,
        val maxSeenTs: Long,
    )

    @RequiresApi(Build.VERSION_CODES.R)
    private fun peekHistoricalExitReasonsApi30(
        appContext: Context,
        minAllowedTimestampMs: Long = 0L,
    ): ExitReasonsPeek? {
        val am = appContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return null
        val history = am.getHistoricalProcessExitReasons(appContext.packageName, 0, 5)
        if (history.isEmpty()) return null

        val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val lastSeenTs = prefs.getLong(KEY_LAST_SEEN_EXIT_TS, 0L)
        val effectiveFloorTs = maxOf(lastSeenTs, minAllowedTimestampMs)

        var maxSeenTs = effectiveFloorTs
        for (info in history) {
            if (info.timestamp > maxSeenTs) {
                maxSeenTs = info.timestamp
            }
        }

        val abnormalReasons = setOf(
            ApplicationExitInfo.REASON_CRASH,
            ApplicationExitInfo.REASON_CRASH_NATIVE,
            ApplicationExitInfo.REASON_ANR,
            ApplicationExitInfo.REASON_LOW_MEMORY,
            ApplicationExitInfo.REASON_SIGNALED,
            ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE,
        )
        val matched = history
            .filter { it.timestamp > effectiveFloorTs && it.reason in abnormalReasons }
            .sortedBy { it.timestamp }
        if (matched.isEmpty()) {
            return ExitReasonsPeek(null, 0L, lastSeenTs, maxSeenTs)
        }

        val sb = StringBuilder()
        sb.appendLine("=== Historical Process Exit Reasons (API ${Build.VERSION.SDK_INT}) ===")
        sb.appendLine("package=${appContext.packageName} count=${matched.size}")
        for (info in matched) {
            sb.appendLine()
            sb.appendLine("--- Exit Event ---")
            sb.appendLine("timestampUtc=${formatUtc(info.timestamp)}")
            sb.appendLine("timestampEpochMs=${info.timestamp}")
            sb.appendLine("pid=${info.pid} process=${info.processName}")
            sb.appendLine("reason=${exitReasonLabelApi30(info.reason)} (${info.reason})")
            sb.appendLine("status=${info.status} importance=${info.importance}")
            sb.appendLine("pssKiB=${info.pss} rssKiB=${info.rss}")
            sb.appendLine("description=${info.description.orEmpty()}")
            val trace = runCatching {
                info.traceInputStream?.use { stream ->
                    readStreamHeadAndTailUtf8(stream, HEAD_EXIT_TRACE_BYTES, TAIL_EXIT_TRACE_BYTES)
                }
            }.getOrNull()
            if (!trace.isNullOrBlank()) {
                sb.appendLine("--- Trace Head+Tail (<= 64 KiB) ---")
                sb.append(trace)
                if (!trace.endsWith('\n')) sb.append('\n')
            }
        }
        return ExitReasonsPeek(sb.toString(), matched.last().timestamp, lastSeenTs, maxSeenTs)
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun exitReasonLabelApi30(reason: Int): String = when (reason) {
        ApplicationExitInfo.REASON_CRASH -> "REASON_CRASH"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "REASON_CRASH_NATIVE"
        ApplicationExitInfo.REASON_ANR -> "REASON_ANR"
        ApplicationExitInfo.REASON_LOW_MEMORY -> "REASON_LOW_MEMORY"
        ApplicationExitInfo.REASON_SIGNALED -> "REASON_SIGNALED"
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "REASON_EXCESSIVE_RESOURCE_USAGE"
        else -> "REASON_$reason"
    }

    internal fun readStreamHeadAndTailUtf8(
        input: InputStream,
        headBytes: Int = HEAD_EXIT_TRACE_BYTES,
        tailBytes: Int = TAIL_EXIT_TRACE_BYTES,
    ): String {
        val safeHead = headBytes.coerceAtLeast(0)
        val safeTail = tailBytes.coerceAtLeast(0)
        if (safeHead == 0 && safeTail == 0) return ""

        val headBuf = ByteArray(safeHead)
        var headLen = 0
        val tailRing = ByteArray(safeTail)
        var tailWritePos = 0
        var tailTotal = 0L
        var totalRead = 0L
        var scanCapped = false
        val buf = ByteArray(8192)

        while (true) {
            val remainingScan = MAX_TRACE_SCAN_BYTES.toLong() - totalRead
            if (remainingScan <= 0L) {
                if (input.read() != -1) {
                    scanCapped = true
                }
                break
            }
            val toRead = minOf(buf.size.toLong(), remainingScan).toInt()
            val n = input.read(buf, 0, toRead)
            if (n <= 0) break

            var offset = 0
            var remaining = n
            if (headLen < safeHead) {
                val headChunk = minOf(remaining, safeHead - headLen)
                System.arraycopy(buf, offset, headBuf, headLen, headChunk)
                headLen += headChunk
                offset += headChunk
                remaining -= headChunk
            }
            if (remaining > 0) {
                tailTotal += remaining
                if (safeTail > 0) {
                    while (remaining > 0) {
                        val chunk = minOf(remaining, safeTail - tailWritePos)
                        System.arraycopy(buf, offset, tailRing, tailWritePos, chunk)
                        tailWritePos = (tailWritePos + chunk) % safeTail
                        offset += chunk
                        remaining -= chunk
                    }
                }
            }
            totalRead += n
        }

        if (totalRead == 0L) return ""

        if (!scanCapped && totalRead <= (safeHead.toLong() + safeTail.toLong())) {
            val combined = ByteArray(totalRead.toInt())
            if (headLen > 0) {
                System.arraycopy(headBuf, 0, combined, 0, headLen)
            }
            if (tailTotal > 0L && safeTail > 0) {
                System.arraycopy(tailRing, 0, combined, headLen, tailTotal.toInt())
            }
            return String(combined, Charsets.UTF_8)
        }

        val headValidLen = trimIncompleteTrailingUtf8Length(headBuf, headLen)
        val headText = if (headValidLen > 0) String(headBuf, 0, headValidLen, Charsets.UTF_8) else ""

        val tailOrdered = when {
            safeTail == 0 || tailTotal == 0L -> ByteArray(0)
            tailTotal <= safeTail.toLong() -> tailRing.copyOf(tailTotal.toInt())
            else -> ByteArray(safeTail).also { out ->
                val firstLen = safeTail - tailWritePos
                System.arraycopy(tailRing, tailWritePos, out, 0, firstLen)
                System.arraycopy(tailRing, 0, out, firstLen, tailWritePos)
            }
        }
        var tailStart = 0
        if (tailTotal > safeTail.toLong() || headValidLen < headLen) {
            while (tailStart < tailOrdered.size && (tailOrdered[tailStart].toInt() and 0xC0) == 0x80) {
                tailStart++
            }
        }
        val tailEnd = if (scanCapped) {
            trimIncompleteTrailingUtf8Length(tailOrdered, tailOrdered.size).coerceAtLeast(tailStart)
        } else {
            tailOrdered.size
        }
        val tailValidLen = (tailEnd - tailStart).coerceAtLeast(0)
        val tailText = if (tailValidLen > 0) {
            String(tailOrdered, tailStart, tailValidLen, Charsets.UTF_8)
        } else {
            ""
        }

        val omittedBytes = (totalRead - headValidLen.toLong() - tailValidLen.toLong()).coerceAtLeast(0L)
        val marker = if (scanCapped) {
            "[... omitted ${omittedBytes}+ bytes ...]"
        } else {
            "[... omitted $omittedBytes bytes ...]"
        }
        return when {
            headText.isNotEmpty() && tailText.isNotEmpty() -> "$headText\n$marker\n$tailText"
            headText.isNotEmpty() -> "$headText\n$marker"
            tailText.isNotEmpty() -> "$marker\n$tailText"
            else -> marker
        }
    }

    private fun trimIncompleteTrailingUtf8Length(bytes: ByteArray, length: Int): Int {
        if (length <= 0) return 0
        val last = bytes[length - 1].toInt() and 0xFF
        if ((last and 0x80) == 0) return length

        var idx = length - 1
        while (idx >= 0 && (bytes[idx].toInt() and 0xC0) == 0x80) {
            idx--
        }
        if (idx < 0) return 0

        val lead = bytes[idx].toInt() and 0xFF
        val expectedLen = when {
            (lead and 0x80) == 0 -> 1
            (lead and 0xE0) == 0xC0 -> 2
            (lead and 0xF0) == 0xE0 -> 3
            (lead and 0xF8) == 0xF0 -> 4
            else -> return idx
        }
        val actualLen = length - idx
        return if (actualLen < expectedLen) idx else length
    }

    internal fun readStreamTailUtf8(input: InputStream, maxBytes: Int = MAX_EXIT_TRACE_BYTES): String {
        if (maxBytes <= 0) return ""
        val ring = ByteArray(maxBytes)
        val buf = ByteArray(8192)
        var writePos = 0
        var totalRead = 0L
        var truncated = false
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            var offset = 0
            var remaining = n
            while (remaining > 0) {
                val chunk = minOf(remaining, maxBytes - writePos)
                System.arraycopy(buf, offset, ring, writePos, chunk)
                writePos = (writePos + chunk) % maxBytes
                offset += chunk
                remaining -= chunk
            }
            totalRead += n
            if (totalRead >= MAX_TRACE_SCAN_BYTES) {
                truncated = true
                break
            }
        }
        if (totalRead == 0L) return ""
        val ordered = if (totalRead <= maxBytes) {
            ring.copyOf(totalRead.toInt())
        } else {
            truncated = true
            ByteArray(maxBytes).also { out ->
                val tailLen = maxBytes - writePos
                System.arraycopy(ring, writePos, out, 0, tailLen)
                System.arraycopy(ring, 0, out, tailLen, writePos)
            }
        }
        var start = 0
        if (truncated) {
            // Skip any leading UTF-8 continuation bytes after tail slice.
            while (start < ordered.size && (ordered[start].toInt() and 0xC0) == 0x80) {
                start++
            }
        }
        val body = String(ordered, start, ordered.size - start, Charsets.UTF_8)
        return if (truncated) "[earlier trace omitted; tail ${ordered.size - start}B]\n$body" else body
    }

    private fun formatUtc(epochMs: Long): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.ROOT)
        fmt.timeZone = TimeZone.getTimeZone("UTC")
        return fmt.format(Date(epochMs))
    }
}
