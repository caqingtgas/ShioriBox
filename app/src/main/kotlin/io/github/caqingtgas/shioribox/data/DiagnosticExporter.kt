package io.github.caqingtgas.shioribox.data

import android.os.Build
import android.os.Process as AndroidProcess
import com.winlator.cmod.core.XServerTelemetry
import io.github.caqingtgas.shioribox.BuildConfig
import io.github.caqingtgas.shioribox.core.doctor.CrashDoctorEngine
import io.github.caqingtgas.shioribox.core.doctor.DiagnosticBundleBuilder
import io.github.caqingtgas.shioribox.core.rules.HotfixRulesConstants
import io.github.caqingtgas.shioribox.core.rules.HotfixRulesHolder
import io.github.caqingtgas.shioribox.core.rules.HotfixRulesStore
import io.github.caqingtgas.shioribox.data.GameLibraryRepository.LogcatCaptureResult
import io.github.caqingtgas.shioribox.diag.MultiEngineLogCollector
import io.github.caqingtgas.shioribox.runtime.ArchiveExtractor
import io.github.caqingtgas.shioribox.runtime.FastGameCopyPhase
import io.github.caqingtgas.shioribox.runtime.FastGameStorageManager
import io.github.caqingtgas.shioribox.runtime.FastGameStorageState
import io.github.caqingtgas.shioribox.runtime.FastSessionPhase
import io.github.caqingtgas.shioribox.runtime.LauncherLogger
import io.github.caqingtgas.shioribox.runtime.RuntimeInstallStatus
import io.github.caqingtgas.shioribox.runtime.ShioriRuntimeManager
import java.io.BufferedReader
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

internal class DiagnosticExporter(
    private val filesDir: File,
    private val nativeLibraryDir: String,
    private val gameDao: GameEntryDao,
    private val runtimeManager: ShioriRuntimeManager,
    private val hotfixRulesStore: HotfixRulesStore?,
    private val fastGameStorageManager: FastGameStorageManager?,
    private val resolveEffectiveGameDir: (GameEntryEntity) -> File,
) {
    @Serializable
    private data class WindowsSession(val gameId: String, val workKey: String, val useArm64Ec: Boolean)
    private val lastWindowsSession = File(filesDir, "last_windows_session.json")

    fun recordLastWindowsSession(gameId: String, prefixDir: File, useArm64Ec: Boolean) {
        val key = requireNotNull(prefixDir.parentFile).name
        require(prefixDir == runtimeManager.getPrefixDir(key, useArm64Ec))
        val record = WindowsSession(gameId, key, useArm64Ec)
        ArchiveExtractor.writeTextIfChangedNoFollow(filesDir, lastWindowsSession, Json.encodeToString(record))
    }

    /** Rebuild the path from the current library row. A stale/deleted work cannot redirect inspection. */
    private suspend fun diagnosticTarget(
        selected: GameEntryEntity?,
        status: RuntimeInstallStatus,
    ): Pair<GameEntryEntity, File>? {
        val last = runCatching {
            if (Files.isRegularFile(lastWindowsSession.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                Json.decodeFromString<WindowsSession>(lastWindowsSession.readText())
            } else null
        }.getOrNull()
        val recorded = last?.let { record ->
            (selected ?: gameDao.getById(record.gameId))?.takeIf {
                it.id == record.gameId && it.workKey() == record.workKey
            }
        }
        val entry = selected ?: recorded ?: gameDao.listAll()
            .filter { it.lastPlayedEpochMs > 0 && !it.isWebEntry() && it.executableName.endsWith(".exe", true) }
            .maxByOrNull { it.lastPlayedEpochMs } ?: return null
        val key = entry.workKey()
        val preferred = if (recorded != null) last.useArm64Ec else status.useArm64EcFor(entry.parsedWineRuntime())
        val home = runtimeManager.getPrefixDir(key, preferred)
        val alternate = runtimeManager.getPrefixDir(key, !preferred)
        val prefix = when {
            recorded != null -> home
            selected == null && runtimeManager.getPrefixDir() == alternate -> alternate
            !File(home, ".wine").isDirectory && File(alternate, ".wine").isDirectory -> alternate
            else -> home
        }
        ArchiveExtractor.assertNoSymlinkAncestors(filesDir, File(prefix, ".wine/drive_c/users"))
        return entry to prefix
    }

    suspend fun getDiagnosticLogStats(): Pair<Int, Long> = withContext(Dispatchers.IO) {
        val logsDir = runtimeManager.getLogsDir()
        if (!Files.isDirectory(logsDir.toPath(), LinkOption.NOFOLLOW_LINKS)) return@withContext 0 to 0L
        var count = 0
        var bytes = 0L
        logsDir.listFiles().orEmpty().forEach { f ->
            if (Files.isRegularFile(f.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                count++
                bytes += f.length()
            }
        }
        count to bytes
    }

    suspend fun clearDiagnosticLogs(): Int = withContext(Dispatchers.IO) {
        val logsDir = runtimeManager.getLogsDir()
        if (!Files.isDirectory(logsDir.toPath(), LinkOption.NOFOLLOW_LINKS)) return@withContext 0
        var removed = 0
        logsDir.listFiles().orEmpty().forEach { f ->
            val p = f.toPath()
            if (Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS) &&
                (f.extension.equals("log", true) || f.extension.equals("txt", true))
            ) {
                if (runCatching { Files.deleteIfExists(p) }.getOrDefault(false)) {
                    removed++
                }
            }
        }
        removed
    }

    suspend fun exportDiagnosticBundle(
        sessionId: String,
        game: GameEntryEntity?,
        extraLogs: Map<String, String> = emptyMap(),
        rawDebugMode: Boolean = false,
    ): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val logsDir = runtimeManager.getLogsDir()
            DiagnosticBundleBuilder.enforceLogQuota(logsDir)
            val exportsDir = File(filesDir, "exports").apply { mkdirs() }
            val safeId = sessionId.take(12).replace(Regex("[^A-Za-z0-9_-]"), "_")
            val outZip = File(exportsDir, "shioribox-diag-$safeId.zip")
            val collected = linkedMapOf<String, String>()
            collected.putAll(extraLogs)

            val pinnedLogNames = listOf(
                LauncherLogger.LOG_FILENAME,
                XServerTelemetry.LOG_FILENAME,
                "vulkan_wrapper.log",
                "lav-register-wow64.log",
                "lav-register-arm64ec.log",
            )
            for (name in pinnedLogNames) {
                val f = File(logsDir, name)
                if (f.isFile && f.length() > 0L) {
                    collected[name] = runCatching { f.readText() }.getOrDefault("")
                }
            }

            val allLogFiles = logsDir.listFiles { f ->
                f.isFile && f.extension == "log" && f.length() > 0L && f.name !in pinnedLogNames
            }?.sortedByDescending { it.lastModified() }.orEmpty()

            val shortReqId = sessionId.take(8).replace(Regex("[^A-Za-z0-9]"), "_")
            val selectedPerSession = linkedSetOf<File>()
            if (shortReqId.isNotBlank()) {
                selectedPerSession.addAll(allLogFiles.filter { it.name.contains(shortReqId, ignoreCase = true) })
            }
            // Keep main session logs separate from *_wineserver.log so tiny wineserver startup logs never crowd out game sessions.
            selectedPerSession.addAll(
                allLogFiles.filter { it.name.startsWith("session_") && !it.name.endsWith("_wineserver.log") }.take(10),
            )
            selectedPerSession.addAll(allLogFiles.filter { it.name.startsWith("xserver_") }.take(10))
            selectedPerSession.addAll(allLogFiles.filter { it.name.startsWith("vulkan_wrapper_") }.take(10))
            selectedPerSession.addAll(
                allLogFiles.filter { it.name.startsWith("session_") && it.name.endsWith("_wineserver.log") }.take(4),
            )
            selectedPerSession.addAll(allLogFiles.filterNot { it in selectedPerSession }.take(4))

            val status = runtimeManager.getStatus()
            val target = if (rawDebugMode) diagnosticTarget(game, status) else null
            val entry = target?.first ?: game
            if (rawDebugMode) {
                // Insert snapshot and logcat early so they always stay pinned ahead of older per-session logs.
                val prefix = target?.second
                collected["env_snapshot.txt"] = buildEnvironmentSnapshot(statusOverride = status, prefixDir = prefix)
                collected["logcat.log"] = captureProcessLogcat()
                prefix?.let(::collectLatestUnityPlayerLog)?.let { (label, content) ->
                    collected[label] = content
                }
                val gameDir = entry?.let { resolveEffectiveGameDir(it) }
                val engineLogs = runCatching {
                    MultiEngineLogCollector.collectEngineLogs(
                        gameDir = gameDir,
                        prefixDir = prefix,
                        sessionStartEpochMs = 0L,
                    )
                }.getOrDefault(emptyMap())
                for ((relPath, content) in engineLogs) {
                    val flatKey = flattenEngineLogKeyForExport(relPath)
                    if (flatKey !in collected && content.isNotBlank()) {
                        collected[flatKey] = content
                    }
                }
            }

            for (f in selectedPerSession) {
                collected[f.name] = runCatching { f.readText() }.getOrDefault("")
            }

            val meta = buildString {
                appendLine("{")
                appendLine("""  "app": "ShioriBox",""")
                appendLine("""  "appVersionName": "${BuildConfig.VERSION_NAME}",""")
                appendLine("""  "sessionId": "$sessionId",""")
                appendLine("""  "device": "${Build.MANUFACTURER} ${Build.MODEL}",""")
                appendLine("""  "androidSdk": ${Build.VERSION.SDK_INT},""")
                appendLine("""  "gpuRenderer": "${runtimeManager.getGpuRendererString().replace("\"", "'")}",""")
                appendLine("""  "engine": "${entry?.engineId ?: "none"}",""")
                appendLine("""  "locale": "${entry?.selectedLocale ?: "none"}",""")
                appendLine("""  "renderer": "${entry?.rendererBackend ?: "none"}",""")
                appendLine("""  "runtimeReady": ${status.isReadyToLaunch}""")
                appendLine("}")
            }
            DiagnosticBundleBuilder.createSanitizedZip(
                outputZip = outZip,
                sessionId = sessionId,
                metadataJson = meta,
                rawLogs = collected,
                gameDirPath = entry?.gameDirPath,
                sanitizePaths = !rawDebugMode,
            )
            outZip
        }
    }

    internal suspend fun buildEnvironmentSnapshotForTelemetry(
        statusOverride: RuntimeInstallStatus? = null,
        includeLivePrefixInspection: Boolean = true,
        prefixInspectionSkippedNote: String? = null,
        prefixDir: File? = null,
    ): String = withContext(Dispatchers.IO) {
        buildEnvironmentSnapshot(
            statusOverride = statusOverride,
            includeLivePrefixInspection = includeLivePrefixInspection,
            prefixInspectionSkippedNote = prefixInspectionSkippedNote,
            prefixDir = prefixDir,
        )
    }

    internal fun captureProcessLogcatForTelemetry(): String = captureProcessLogcat()

    private fun flattenEngineLogKeyForExport(relPath: String): String {
        val cleaned = relPath.replace(Regex("[^A-Za-z0-9._-]"), "_").trim('_').ifBlank { "engine.log" }
        val ext = when {
            cleaned.endsWith(".txt", ignoreCase = true) -> ".txt"
            else -> ".log"
        }
        val rawStem = if (cleaned.endsWith(".txt", ignoreCase = true) || cleaned.endsWith(".log", ignoreCase = true)) {
            cleaned.dropLast(4)
        } else {
            cleaned
        }
        val stem = rawStem.trim('_').ifBlank { "log" }
        val prefix = "engine_"
        val maxStem = (63 - prefix.length - ext.length).coerceAtLeast(8)
        return "$prefix${stem.take(maxStem)}$ext"
    }

    private fun runBoundedLogcatCommand(
        command: List<String>,
        timeoutMs: Long,
        maxLines: Int,
        maxBytes: Int,
    ): LogcatCaptureResult {
        val proc = ProcessBuilder(command)
            .redirectErrorStream(true)
            .start()
        runCatching { proc.outputStream.close() }
        val outputRef = AtomicReference("")
        val readerThread = Thread({
            runCatching {
                proc.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                    outputRef.set(readBoundedTail(reader, maxLines = maxLines, maxBytes = maxBytes))
                }
            }
        }, "shioribox-logcat-reader").apply {
            isDaemon = true
            start()
        }
        val finished = proc.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        val exitCode = if (finished) {
            proc.exitValue()
        } else {
            proc.destroyForcibly()
            runCatching { proc.waitFor(200, TimeUnit.MILLISECONDS) }
            runCatching { proc.inputStream.close() }
            -1
        }
        runCatching { readerThread.join(if (finished) 1_000L else 200L) }
        return LogcatCaptureResult(
            output = outputRef.get().orEmpty(),
            exitCode = exitCode,
            timedOut = !finished,
        )
    }

    private fun captureProcessLogcat(): String = runCatching {
        val pid = AndroidProcess.myPid().toString()
        val main = runBoundedLogcatCommand(
            command = listOf("logcat", "-d", "-b", "main,system,crash", "-v", "threadtime", "--pid=$pid"),
            timeoutMs = 3_000L,
            maxLines = 1500,
            maxBytes = 256 * 1024,
        )
        formatLogcatCapture(pid = pid, main = main) {
            runBoundedLogcatCommand(
                command = listOf("logcat", "-d", "-b", "crash", "-v", "threadtime", "-t", "80"),
                timeoutMs = 2_000L,
                maxLines = 80,
                maxBytes = 64 * 1024,
            )
        }
    }.getOrElse { err ->
        "logcat capture failed: ${err.message}"
    }

    private suspend fun buildEnvironmentSnapshot(
        statusOverride: RuntimeInstallStatus? = null,
        includeLivePrefixInspection: Boolean = true,
        prefixInspectionSkippedNote: String? = null,
        prefixDir: File? = null,
    ): String = buildString {
        val status = statusOverride ?: runtimeManager.getStatus()
        val imageFs = runtimeManager.getImageFsRoot()
        appendLine("=== Runtime Status ===")
        appendLine("ready=${status.isReadyToLaunch} prefixInit=${status.prefixInitialized} installed=${status.installedIds.sorted()}")
        appendLine("missing=${status.missingRequiredIds} wine=${status.wineBinaryPath} box64=${status.box64BinaryPath}")
        appendLine("outdated=${status.outdatedIds.sorted()} custom=${status.unverifiedCustomIds.sorted()}")
        appendLine(
            formatHotfixRulesStatusLine(
                activeVersion = HotfixRulesHolder.current()?.rulesVersion,
                builtinBaseline = HotfixRulesConstants.BUILTIN_RULES_VERSION,
                quarantinedVersion = runCatching { hotfixRulesStore?.loadState()?.quarantinedVersion }.getOrNull(),
            ),
        )
        appendLine("userDx9Dlls=${status.userDirectX9Dlls.size} files=${status.userDirectX9FileCount}")
        appendLine("stacks: arm64ec=${status.hasArm64EcStack} wow64=${status.hasWow64Stack}")
        appendLine("runtimes=${runtimeManager.getRuntimesDir()} fontsReady=${status.openSourceFontsReady}")
        appendLine("Turnip HAL: installed=${status.turnipInstalled} library=${status.turnipLibraryName ?: "none"}")
        appendLine("LAV registered=${status.lavRegisteredArchs.sorted()}")
        for (arm in listOf(true, false)) {
            val template = runtimeManager.getTemplateDir(arm)
            val meta = File(template, ".wine/.shiori_template_meta.json")
            appendLine("template=$template meta=${meta.isFile} wine=${runtimeManager.getWineRoot(arm)}")
        }
        appendLine("isolatedPrefix=${prefixDir ?: "none"}")
        appendLine("nativeLibraryDir=$nativeLibraryDir")
        appendLine("filesDir=${filesDir.absolutePath}")

        appendLine("\n=== Games DB ===")
        runCatching { gameDao.listAll() }.getOrDefault(emptyList()).forEach { g ->
            // Verification can publish a corrupt state, so read the state afterwards.
            val resolvedFastReady = fastGameStorageManager?.resolveReadyExecutable(g.gameDirPath, g.executableName) != null
            val storageLocation = formatGameStorageLabel(resolvedFastReady, fastGameStorageManager?.getStateForDir(g.gameDirPath))
            appendLine(
                "- title=${g.title} [${g.variantLabel}] primary=${g.isPrimaryLaunch} autoFit=${g.autoFitWindow} " +
                    "| engine=${g.engineId}(${g.peArchitecture}) | locale=${g.selectedLocale}/${g.recommendedLocale} " +
                    "| track=${g.launchTrack}/${g.launchTrackSource} | runtime=${g.wineRuntimeMode}/${g.wineRuntimeSource} " +
                    "| renderer=${g.rendererBackend}/${g.rendererSource} | vk=${g.vulkanDriverMode} " +
                    "| vd=${g.virtualDesktop}:${g.resolution} | cdrom=${g.mountVirtualCdRom} | storage=$storageLocation | icon=${g.extractedIconPath != null} | lastExit=${g.lastExitCode} " +
                    "| path=${g.gameDirPath}/${g.executableName}",
            )
        }

        val fastStates = fastGameStorageManager?.states?.value.orEmpty()
        appendLine("\n=== Fast Internal Storage ===")
        if (fastStates.isEmpty()) {
            appendLine("  (none)")
        } else {
            fastStates.values.sortedBy { it.dirKey }.forEach { st ->
                appendLine(
                    "  key=${st.dirKey} phase=${st.phase} bytes=${st.totalBytes} files=${st.fileCount} " +
                        "session=${st.sessionPhase} dirty=${st.sessionDirty} conflicts=${st.conflicts.size} " +
                        "pendingRefresh=${st.pendingRefreshFiles.size} skippedLarge=${st.skippedLargeFiles.size} " +
                        "sync=${st.syncOutcome} lastSyncErr=${st.lastSyncErrorZh ?: "none"}",
                )
            }
        }

        appendLine("\n=== User DirectX 9.0c Native DLLs ===")
        val userDx9Files = runCatching { runtimeManager.listUserDirectX9InstalledFiles() }
            .getOrDefault(emptyList())
        if (userDx9Files.isEmpty()) {
            appendLine("  (none)")
        } else {
            userDx9Files.forEach { rel ->
                appendLine("  $rel")
            }
        }

        appendLine("\n=== Key ImageFS Graphics/Audio Libs ===")
        listOf(
            "usr/lib/libvulkan_wrapper.so",
            "usr/lib/libvulkan.so.1",
            "usr/lib/libGL.so.1",
            "usr/lib/libGL.so.1.5.0",
            "usr/lib/libglapi.so.0",
            "usr/lib/libandroid-sysvshm.so",
            "usr/lib/libasound.so.2",
            "usr/lib/alsa-lib/libasound_module_pcm_android_aserver.so",
        ).forEach { rel ->
            val f = File(imageFs, rel)
            val sym = runCatching {
                if (Files.isSymbolicLink(f.toPath())) " -> ${Files.readSymbolicLink(f.toPath())}" else ""
            }.getOrDefault("")
            appendLine("  $rel: exists=${f.exists()} len=${f.length()} exec=${f.canExecute()}$sym")
        }

        appendLine("\n=== wrapper_icd.aarch64.json ===")
        val icd = File(imageFs, "usr/share/vulkan/icd.d/wrapper_icd.aarch64.json")
        appendLine(if (icd.isFile) runCatching { icd.readText() }.getOrDefault("(read err)") else "(missing)")

        appendLine("=== fonts.conf ===")
        val fc = File(imageFs, "usr/etc/fonts/fonts.conf")
        appendLine(if (fc.isFile) runCatching { fc.readText() }.getOrDefault("(read err)") else "(missing)")

        if (!includeLivePrefixInspection || prefixDir == null) {
            appendLine("\n=== Prefix Inspection Skipped ===")
            appendLine("  ${prefixInspectionSkippedNote ?: "no current work prefix"}")
            return@buildString
        }

        appendLine("\n=== Dosdevices ===")
        val winePrefix = File(prefixDir, ".wine")
        File(winePrefix, "dosdevices").listFiles()?.sortedBy { it.name }?.forEach { f ->
            val target = runCatching { Files.readSymbolicLink(f.toPath()).toString() }.getOrElse { "(not symlink)" }
            appendLine("  ${f.name} -> $target")
        }

        appendLine("\n=== Key Prefix & Renderer DLLs ===")
        val timestamp = File(winePrefix, ".update-timestamp")
        val content = if (Files.isRegularFile(timestamp.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            runCatching {
                Files.newInputStream(timestamp.toPath(), LinkOption.NOFOLLOW_LINKS).bufferedReader().use { reader ->
                    val chars = CharArray(16)
                    String(chars, 0, reader.read(chars).coerceAtLeast(0)).replace("\r", "").replace("\n", "")
                }
            }.getOrDefault("(read err)")
        } else ""
        appendLine("  .update-timestamp: exists=${timestamp.exists()} len=${timestamp.length()} content=$content")
        listOf(
            File(winePrefix, "drive_c/windows/system32/kernel32.dll"),
            File(winePrefix, "drive_c/windows/system32/wow64.dll"),
            File(winePrefix, "drive_c/windows/system32/dxgi.dll"),
            File(winePrefix, "drive_c/windows/system32/d3d11.dll"),
            File(winePrefix, "drive_c/windows/system32/d3d9.dll"),
            File(winePrefix, "drive_c/windows/system32/libarm64ecfex.dll"),
            File(winePrefix, "drive_c/windows/system32/libwow64fex.dll"),
            File(winePrefix, "drive_c/windows/system32/drivers/mountmgr.sys"),
            File(winePrefix, "drive_c/windows/system32/drivers/sharedgpures.sys"),
            File(winePrefix, "drive_c/windows/syswow64/kernel32.dll"),
            File(winePrefix, "drive_c/windows/syswow64/dxgi.dll"),
            File(winePrefix, "drive_c/windows/syswow64/d3d11.dll"),
            File(winePrefix, "drive_c/windows/syswow64/d3d9.dll"),
            File(winePrefix, "drive_c/windows/syswow64/ddraw.dll"),
            File(winePrefix, "drive_c/windows/system32/locale.nls"),
            File(winePrefix, ".shiori_dll_links"),
            File(winePrefix, "system.reg"),
            File(winePrefix, "user.reg"),
        ).forEach { f ->
            val sym = runCatching {
                if (Files.isSymbolicLink(f.toPath())) " -> ${Files.readSymbolicLink(f.toPath())}" else ""
            }.getOrDefault("")
            val mtime = if (f.name.endsWith(".reg")) " mtime=${f.lastModified()}" else ""
            appendLine("  ${f.relativeTo(winePrefix).path}: exists=${f.exists()} len=${f.length()}$mtime$sym")
        }

        appendLine("=== drive_c/windows/Fonts symlinks ===")
        val fonts = File(winePrefix, "drive_c/windows/Fonts")
        if (Files.isDirectory(fonts.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            for (font in fonts.listFiles().orEmpty().sortedBy { it.name }) {
                if (!Files.isSymbolicLink(font.toPath())) continue
                val target = runCatching { Files.readSymbolicLink(font.toPath()).toString() }.getOrDefault("(read err)")
                appendLine("  ${font.name} -> $target exists=${font.exists()}")
            }
        }

        appendLine("=== user.reg [Software\\\\Wine\\\\Explorer|Drivers|X11 Driver|Fonts|Fonts\\\\Replacements|DllOverrides] ===")
        val userReg = File(winePrefix, "user.reg")
        if (userReg.isFile) {
            runCatching {
                var capture = false
                userReg.useLines { seq ->
                    for (line in seq) {
                        if (line.startsWith("[")) {
                            capture = line.contains("Software\\\\Wine\\\\Explorer", ignoreCase = true) ||
                                line.contains("Software\\\\Wine\\\\Drivers", ignoreCase = true) ||
                                line.contains("Software\\\\Wine\\\\X11 Driver]", ignoreCase = true) ||
                                line.contains("Software\\\\Wine\\\\Fonts]", ignoreCase = true) ||
                                line.startsWith("[Software\\\\Wine\\\\Fonts\\\\Replacements]", ignoreCase = true) ||
                                line.contains("Software\\\\Wine\\\\DllOverrides]", ignoreCase = true)
                        }
                        if (capture) appendLine("  $line")
                    }
                }
            }
        }

        appendLine("=== system.reg [Software\\\\Wine\\\\Drives & Wow64] ===")
        val systemReg = File(winePrefix, "system.reg")
        if (systemReg.isFile) {
            runCatching {
                var capture = false
                systemReg.useLines { seq ->
                    for (line in seq) {
                        if (line.startsWith("[")) {
                            capture = line.contains("Software\\\\Wine\\\\Drives]", ignoreCase = true) ||
                                line.contains("Software\\\\Microsoft\\\\Wow64\\\\amd64]", ignoreCase = true) ||
                                line.contains("Software\\\\Microsoft\\\\Wow64\\\\x86]", ignoreCase = true)
                        }
                        if (capture) appendLine("  $line")
                    }
                }
            }
        }

        appendLine("=== user.reg [Third-Party Software Sections (names only)] ===")
        val userThirdPartySections = extractThirdPartySoftwareSections(userReg)
        if (userThirdPartySections.isEmpty()) {
            appendLine("  (none)")
        } else {
            for (sec in userThirdPartySections) {
                appendLine("  $sec")
            }
        }

        appendLine("=== system.reg [Third-Party Software Sections (names only)] ===")
        val systemThirdPartySections = extractThirdPartySoftwareSections(systemReg)
        if (systemThirdPartySections.isEmpty()) {
            appendLine("  (none)")
        } else {
            for (sec in systemThirdPartySections) {
                appendLine("  $sec")
            }
        }
    }

    private fun collectLatestUnityPlayerLog(prefixDir: File): Pair<String, String>? = runCatching {
        val usersDir = File(prefixDir, ".wine/drive_c/users")
        if (!Files.isDirectory(usersDir.toPath(), LinkOption.NOFOLLOW_LINKS)) return@runCatching null
        val candidates = mutableListOf<File>()
        for (userDir in usersDir.listFiles().orEmpty()) {
            val localLow = File(userDir, "AppData/LocalLow")
            if (!Files.isDirectory(userDir.toPath(), LinkOption.NOFOLLOW_LINKS) ||
                !Files.isDirectory(File(userDir, "AppData").toPath(), LinkOption.NOFOLLOW_LINKS) ||
                !Files.isDirectory(localLow.toPath(), LinkOption.NOFOLLOW_LINKS)
            ) continue
            for (vendorDir in localLow.listFiles().orEmpty()) {
                if (!Files.isDirectory(vendorDir.toPath(), LinkOption.NOFOLLOW_LINKS)) continue
                for (productDir in vendorDir.listFiles().orEmpty()) {
                    if (!Files.isDirectory(productDir.toPath(), LinkOption.NOFOLLOW_LINKS)) continue
                    val playerLog = File(productDir, "Player.log")
                    if (Files.isRegularFile(playerLog.toPath(), LinkOption.NOFOLLOW_LINKS) && playerLog.length() > 0L) {
                        candidates.add(playerLog)
                    }
                }
            }
        }
        val latest = candidates.maxByOrNull { it.lastModified() } ?: return@runCatching null
        val maxBytes = 256 * 1024
        val content = java.io.RandomAccessFile(latest, "r").use { raf ->
            val len = raf.length()
            val toRead = minOf(len, maxBytes.toLong()).toInt()
            if (len > toRead) raf.seek(len - toRead)
            val buf = ByteArray(toRead)
            raf.readFully(buf)
            val prefix = "# Unity Player.log: ${latest.parentFile?.parentFile?.name}/${latest.parentFile?.name}/Player.log (${len}B)\n"
            prefix + buf.toString(Charsets.UTF_8)
        }
        "unity_player.log" to content
    }.getOrNull()

    companion object {
        internal fun formatGameStorageLabel(resolvedFastReady: Boolean, state: FastGameStorageState?): String = when {
            resolvedFastReady || (state?.phase == FastGameCopyPhase.READY &&
                state.sessionPhase == FastSessionPhase.RUNNING) -> "FAST_INTERNAL"
            state == null || state.phase == FastGameCopyPhase.NOT_IMPORTED -> "EXTERNAL"
            state.phase == FastGameCopyPhase.CORRUPT -> "CORRUPT_FAST(FALLBACK_EXT)"
            state.phase == FastGameCopyPhase.SYNCING || state.sessionPhase == FastSessionPhase.SYNCING ||
                state.sessionPhase == FastSessionPhase.PENDING_SYNC -> "FAST_SYNCING"
            state.phase == FastGameCopyPhase.READY && state.pendingRefreshFiles.isNotEmpty() &&
                !state.hasPendingIssues && state.sessionPhase == null -> "FAST_REFRESH_ON_LAUNCH"
            else -> "FAST_PENDING(FALLBACK_EXT)"
        }

        internal fun formatHotfixRulesStatusLine(
            activeVersion: Long?,
            builtinBaseline: Long = HotfixRulesConstants.BUILTIN_RULES_VERSION,
            quarantinedVersion: Long? = null,
        ): String =
            "hotfixRulesVersion=${activeVersion ?: "builtin"} " +
                "builtinBaseline=$builtinBaseline " +
                "quarantinedVersion=${quarantinedVersion ?: "none"}"

        private val BUILTIN_SOFTWARE_ROOTS = setOf(
            "microsoft",
            "wine",
            "classes",
            "policies",
            "clients",
            "registeredapplications",
            "odbc",
            "khronos",
            "vulkan",
        )

        internal fun extractThirdPartySoftwareSections(
            regFile: File,
            maxSections: Int = 80,
        ): List<String> {
            if (maxSections <= 0) return emptyList()
            val path = regFile.toPath()
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) return emptyList()

            val discovered = linkedSetOf<String>()
            runCatching {
                regFile.bufferedReader(Charsets.UTF_8).use { reader ->
                    while (true) {
                        val rawLine = reader.readLine() ?: break
                        val trimmed = rawLine.trim()
                        if (!trimmed.startsWith("[")) continue
                        val closeIdx = findClosingBracket(trimmed)
                        if (closeIdx <= 1) continue
                        val rawHeader = trimmed.substring(1, closeIdx)
                        val normalizedPath = when {
                            rawHeader.startsWith("Software\\\\", ignoreCase = true) -> unescapeWineRegSection(rawHeader)
                            rawHeader.startsWith("Software\\", ignoreCase = true) -> rawHeader
                            else -> continue
                        }
                        val allSegments = normalizedPath.split('\\')
                            .map { it.trim() }
                            .filter { it.isNotEmpty() }
                        if (allSegments.size < 2 || !allSegments[0].equals("Software", ignoreCase = true)) continue
                        val underSoftware = allSegments.subList(1, allSegments.size)
                        val isWow64 = underSoftware[0].equals("Wow6432Node", ignoreCase = true)
                        val effectiveSegments = if (isWow64) {
                            if (underSoftware.size < 2) continue
                            underSoftware.subList(1, underSoftware.size)
                        } else {
                            underSoftware
                        }
                        val root = effectiveSegments[0].lowercase(Locale.ROOT)
                        if (root in BUILTIN_SOFTWARE_ROOTS) continue

                        val kept = effectiveSegments.take(2)
                        val candidate = if (isWow64) {
                            "Wow6432Node\\${kept.joinToString("\\")}"
                        } else {
                            kept.joinToString("\\")
                        }
                        val sanitized = sanitizeSectionName(candidate)
                        if (sanitized.isNotEmpty()) {
                            discovered.add(sanitized)
                        }
                    }
                }
            }
            return discovered
                .sorted()
                .distinctBy { it.lowercase(Locale.ROOT) }
                .take(maxSections)
        }

        internal fun readBoundedTail(
            reader: BufferedReader,
            maxLines: Int = 1500,
            maxBytes: Int = 256 * 1024,
        ): String {
            if (maxLines <= 0 || maxBytes <= 0) return ""
            val lines = ArrayDeque<String>(minOf(maxLines, 256))
            val lineByteSizes = ArrayDeque<Int>(minOf(maxLines, 256))
            var totalBytes = 0

            fun pushLine(line: String, lineBytes: Int) {
                if (lines.isNotEmpty()) totalBytes += 1
                lines.addLast(line)
                lineByteSizes.addLast(lineBytes)
                totalBytes += lineBytes
                while (lines.size > maxLines || (totalBytes > maxBytes && lines.size > 1)) {
                    lines.removeFirst()
                    val removedBytes = lineByteSizes.removeFirst()
                    totalBytes -= removedBytes
                    if (lines.isNotEmpty()) totalBytes -= 1
                }
            }

            val lineBuf = StringBuilder(256)
            var lineBytes = 0
            var lineClipped = false
            var pendingHighSurrogate = '\u0000'
            var hasPendingHigh = false
            var skipNextLf = false
            var sawAnyCharInLine = false

            fun flushPendingHighSurrogate() {
                if (!hasPendingHigh) return
                hasPendingHigh = false
                if (!lineClipped) {
                    if (lineBytes + 3 <= maxBytes) {
                        lineBuf.append(pendingHighSurrogate)
                        lineBytes += 3
                    } else {
                        lineClipped = true
                    }
                }
            }

            fun finishLine() {
                flushPendingHighSurrogate()
                pushLine(lineBuf.toString(), lineBytes)
                lineBuf.setLength(0)
                lineBytes = 0
                lineClipped = false
                sawAnyCharInLine = false
            }

            val charBuf = CharArray(4096)
            while (true) {
                val read = reader.read(charBuf)
                if (read == -1) break
                for (idx in 0 until read) {
                    val ch = charBuf[idx]
                    if (skipNextLf) {
                        skipNextLf = false
                        if (ch == '\n') continue
                    }
                    if (ch == '\r') {
                        finishLine()
                        skipNextLf = true
                        continue
                    }
                    if (ch == '\n') {
                        finishLine()
                        continue
                    }
                    sawAnyCharInLine = true
                    if (lineClipped) continue
                    if (hasPendingHigh) {
                        if (Character.isLowSurrogate(ch)) {
                            hasPendingHigh = false
                            if (lineBytes + 4 <= maxBytes) {
                                lineBuf.append(pendingHighSurrogate).append(ch)
                                lineBytes += 4
                            } else {
                                lineClipped = true
                            }
                            continue
                        } else {
                            flushPendingHighSurrogate()
                            if (lineClipped) continue
                        }
                    }
                    if (Character.isHighSurrogate(ch)) {
                        pendingHighSurrogate = ch
                        hasPendingHigh = true
                    } else {
                        val charBytes = when {
                            ch.code <= 0x7F -> 1
                            ch.code <= 0x7FF -> 2
                            else -> 3
                        }
                        if (lineBytes + charBytes <= maxBytes) {
                            lineBuf.append(ch)
                            lineBytes += charBytes
                        } else {
                            lineClipped = true
                        }
                    }
                }
            }
            if (sawAnyCharInLine || hasPendingHigh) {
                finishLine()
            }
            return lines.joinToString("\n")
        }

        private fun findClosingBracket(line: String): Int {
            val isWineEscaped = line.regionMatches(1, "Software\\\\", 0, 10, ignoreCase = true)
            if (!isWineEscaped) {
                return line.indexOf(']', startIndex = 1)
            }
            var i = 1
            while (i < line.length) {
                val ch = line[i]
                if (ch == '\\' && i + 1 < line.length) {
                    i += 2
                    continue
                }
                if (ch == ']') return i
                i += 1
            }
            return -1
        }

        private fun unescapeWineRegSection(raw: String): String {
            val out = StringBuilder(raw.length)
            var i = 0
            val len = raw.length
            while (i < len) {
                val ch = raw[i++]
                if (ch != '\\' || i >= len) {
                    out.append(ch)
                    continue
                }
                val next = raw[i++]
                when (next) {
                    '\\' -> out.append('\\')
                    '[' -> out.append('[')
                    ']' -> out.append(']')
                    'x' -> {
                        val start = i
                        while (i < len && i - start < 4 && isHexDigit(raw[i])) i++
                        if (i == start) {
                            out.append('x')
                        } else {
                            out.append(raw.substring(start, i).toInt(16).toChar())
                        }
                    }
                    in '0'..'7' -> {
                        val start = i - 1
                        while (i < len && i - start < 3 && raw[i] in '0'..'7') i++
                        out.append(raw.substring(start, i).toInt(8).toChar())
                    }
                    'a' -> out.append('\u0007')
                    'b' -> out.append('\b')
                    'e' -> out.append('\u001b')
                    'f' -> out.append('\u000c')
                    'n' -> out.append('\n')
                    'r' -> out.append('\r')
                    't' -> out.append('\t')
                    'v' -> out.append('\u000b')
                    else -> out.append(next)
                }
            }
            return out.toString()
        }

        private fun isHexDigit(ch: Char): Boolean =
            ch in '0'..'9' || ch in 'a'..'f' || ch in 'A'..'F'

        private fun stripControlChars(text: String): String = buildString(text.length) {
            for (ch in text) {
                if (ch >= ' ' && ch != '\u007F') {
                    append(ch)
                }
            }
        }

        private fun sanitizeSectionName(raw: String): String {
            val noControls = stripControlChars(raw)
            val scrubbed = CrashDoctorEngine.scrubSensitivePaths(noControls)
            return stripControlChars(scrubbed).trim().take(120).trimEnd()
        }

        internal fun formatLogcatCapture(
            pid: String,
            main: LogcatCaptureResult,
            fallbackCrash: () -> LogcatCaptureResult,
        ): String {
            if (main.exitCode == 0 && !main.timedOut && main.output.isNotBlank()) {
                return main.output
            }
            val crash = fallbackCrash()
            val statusSuffix = "exit=${main.exitCode}${if (main.timedOut) ", timedOut=true" else ""}"
            val mainHeader = if (main.output.isBlank()) {
                "(logcat empty for pid=$pid, $statusSuffix)"
            } else {
                "(logcat error/incomplete for pid=$pid, $statusSuffix)\n${main.output}"
            }
            val crashSection = if (crash.output.isNotBlank()) {
                "\n--- crash buffer (tail 80) ---\n${crash.output}"
            } else {
                "\n(crash buffer empty, exit=${crash.exitCode}${if (crash.timedOut) ", timedOut=true" else ""})"
            }
            return mainHeader + crashSection
        }
    }
}
