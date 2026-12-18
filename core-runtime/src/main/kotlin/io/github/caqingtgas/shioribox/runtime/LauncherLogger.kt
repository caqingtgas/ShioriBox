package io.github.caqingtgas.shioribox.runtime

import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Lightweight, bounded persistent event logger (`files/logs/launcher.log`) that captures
 * container initialization errors, pre-launch step timings, and teardown events so exported
 * diagnostic bundles are NEVER blind to pre-Wine failures.
 */
object LauncherLogger {
    const val LOG_FILENAME: String = "launcher.log"
    private const val MAX_BYTES = 256 * 1024L
    private const val TRIM_KEEP_BYTES = 128 * 1024
    private val lock = Any()

    fun info(logsDir: File, tag: String, message: String) {
        append(logsDir, "I", tag, message, null)
    }

    fun error(logsDir: File, tag: String, message: String, throwable: Throwable? = null) {
        append(logsDir, "E", tag, message, throwable)
    }

    private fun append(logsDir: File, level: String, tag: String, message: String, throwable: Throwable?) {
        synchronized(lock) {
            runCatching {
                logsDir.mkdirs()
                val logFile = File(logsDir, LOG_FILENAME)
                if (logFile.isFile && logFile.length() > MAX_BYTES) {
                    val text = logFile.readText(Charsets.UTF_8)
                    val trimmed = if (text.length > TRIM_KEEP_BYTES) {
                        val cut = text.indexOf('\n', text.length - TRIM_KEEP_BYTES)
                        if (cut >= 0) "[earlier launcher log trimmed]\n" + text.substring(cut + 1) else text.takeLast(TRIM_KEEP_BYTES)
                    } else text
                    logFile.writeText(trimmed, Charsets.UTF_8)
                }
                val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.ROOT).format(Date())
                val entry = buildString {
                    append(ts).append(" [").append(level).append('/').append(tag).append("] ").append(message).append('\n')
                    if (throwable != null) {
                        val sw = StringWriter()
                        throwable.printStackTrace(PrintWriter(sw))
                        // Keep stack trace concise (top 25 lines)
                        sw.toString().lineSequence().take(25).forEach { line ->
                            append("  ").append(line).append('\n')
                        }
                    }
                }
                logFile.appendText(entry, Charsets.UTF_8)
            }
        }
    }
}
