package io.github.caqingtgas.shioribox.runtime

import android.os.Process as AndroidProcess
import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import io.github.caqingtgas.shioribox.core.locale.WineRegistryEntry
import io.github.caqingtgas.shioribox.core.model.GameLocale
import io.github.caqingtgas.shioribox.core.model.RendererBackend
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.BasicFileAttributes
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

internal data class WarmServerSignature(
    val useArm64Ec: Boolean,
    val locale: GameLocale,
    val effectiveRenderer: RendererBackend,
    val virtualDesktop: Boolean,
    val virtualDesktopResolution: String?,
    val mountVirtualCdRom: Boolean,
    val cdRomDirPath: String?,
    val rendererRegistryPatches: List<WineRegistryEntry> = emptyList(),
    val runtimeRevision: List<String> = emptyList(),
    val prefixPath: String = "",
    val videoSafeMode: Boolean = false,
    val lavRevision: String = "",
    val fontRevision: String = "",
) {
    fun canReuse(previous: WarmServerSignature?, serverAlive: Boolean): Boolean = serverAlive && this == previous

    fun changedFields(previous: WarmServerSignature): List<String> = buildList {
        if (useArm64Ec != previous.useArm64Ec) add("useArm64Ec")
        if (locale != previous.locale) add("locale")
        if (effectiveRenderer != previous.effectiveRenderer) add("effectiveRenderer")
        if (virtualDesktop != previous.virtualDesktop) add("virtualDesktop")
        if (virtualDesktopResolution != previous.virtualDesktopResolution) add("virtualDesktopResolution")
        if (mountVirtualCdRom != previous.mountVirtualCdRom) add("mountVirtualCdRom")
        if (cdRomDirPath != previous.cdRomDirPath) add("cdRomDirPath")
        if (rendererRegistryPatches != previous.rendererRegistryPatches) add("rendererRegistryPatches")
        if (runtimeRevision != previous.runtimeRevision) add("runtimeRevision")
        if (prefixPath != previous.prefixPath) add("prefixPath")
        if (videoSafeMode != previous.videoSafeMode) add("videoSafeMode")
        if (lavRevision != previous.lavRevision) add("lavRevision")
        if (fontRevision != previous.fontRevision) add("fontRevision")
    }
}

internal data class WineContainer(
    val useArm64Ec: Boolean,
    val wineRoot: File,
    val imageFsRoot: File,
    val prefixRoot: File,
) {
    val winePrefix = File(prefixRoot, ".wine")
    val tmpDir = File(imageFsRoot, "usr/tmp")
    val wineBin = File(wineRoot, "bin/wine")
    val wineServerBin = File(wineRoot, "bin/wineserver")
    val box64Bin = File(imageFsRoot.parentFile, "runtimes/box64/box64")

    fun baseEnvironment(): MutableMap<String, String> {
        val env = linkedMapOf<String, String>()
        env["HOME"] = prefixRoot.absolutePath
        env["USER"] = "xuser"
        env["WINEPREFIX"] = winePrefix.absolutePath
        env["WINEARCH"] = "win64"
        env["WINEESYNC"] = "1"
        env["WINELOADER"] = wineBin.absolutePath
        env["WINESERVER"] = File(wineRoot, "bin/wineserver").absolutePath
        val wineNativeLibDir = if (useArm64Ec) "aarch64-windows" else "x86_64-windows"
        val wineUnixLibDir = if (useArm64Ec) "aarch64-unix" else "x86_64-unix"
        env["WINEDLLPATH"] = listOf(
            File(wineRoot, "lib/wine/$wineNativeLibDir").absolutePath,
            File(wineRoot, "lib/wine/i386-windows").absolutePath,
            File(wineRoot, "lib/wine/$wineUnixLibDir").absolutePath,
        ).joinToString(":")

        env["TMPDIR"] = File(imageFsRoot, "usr/tmp").apply { mkdirs() }.absolutePath
        env["PREFIX"] = File(imageFsRoot, "usr").absolutePath
        env["DISPLAY"] = ":0"
        env["PATH"] = "${File(wineRoot, "bin").absolutePath}:${File(imageFsRoot, "usr/bin").absolutePath}:/system/bin"
        if (!useArm64Ec) env["PATH"] = "${box64Bin.parent}:${env["PATH"]}"
        env["LD_LIBRARY_PATH"] = "${File(imageFsRoot, "usr/lib").absolutePath}:/system/lib64"
        env["XDG_DATA_DIRS"] = File(imageFsRoot, "usr/share").absolutePath
        env["XDG_CONFIG_DIRS"] = File(imageFsRoot, "usr/etc/xdg").absolutePath
        env["FONTCONFIG_PATH"] = File(imageFsRoot, "usr/etc/fonts").absolutePath
        env["FONTCONFIG_FILE"] = File(imageFsRoot, "usr/etc/fonts/fonts.conf").absolutePath
        return env
    }

    fun serverCommand(option: String): List<String> =
        (if (useArm64Ec) emptyList() else listOf(box64Bin.absolutePath)) + wineServerBin.absolutePath + option
}

internal data class WineProcessIdentity(val pid: Int, val startTicks: Long)

internal enum class WineStopState { STOPPED, RUNNING, UNCONFIRMED, FORCED }

internal data class WineClientObservation(
    val game: WineStopState,
    val body: WineStopState,
)

internal class WineProcessScope(
    val container: WineContainer,
    private val sessionStartTicks: Long? = null,
    private val proc: File = File("/proc"),
    private val myPid: Int = AndroidProcess.myPid(),
    private val myUid: Int = AndroidProcess.myUid(),
    private val uidOf: (File) -> Int = { Os.stat(it.absolutePath).st_uid },
    private val signalProcess: (Int, Int) -> Unit = { pid, signal -> Os.kill(pid, signal) },
) {
    private data class WineProcess(
        val identity: WineProcessIdentity,
        val isServer: Boolean,
        val isCoreHeadless: Boolean,
        val isGameClient: Boolean,
        val exeName: String?,
    )

    private data class Snapshot(val processes: List<WineProcess>, val complete: Boolean) {
        fun stateOf(matches: (WineProcess) -> Boolean): WineStopState = when {
            processes.any(matches) -> WineStopState.RUNNING
            complete -> WineStopState.STOPPED
            else -> WineStopState.UNCONFIRMED
        }
    }

    private val known = ConcurrentHashMap<Int, WineProcess>()
    private val prefixPaths = container.winePrefix.pathSpellings()
    private val runtimePaths = container.imageFsRoot.pathSpellings() + container.wineRoot.pathSpellings() +
        container.box64Bin.parentFile!!.pathSpellings()
    private val trustedSystemPaths = listOf("c:\\windows\\system32\\", "c:\\windows\\syswow64\\")
    private val headless = setOf("services.exe", "explorer.exe", "winedevice.exe", "rpcss.exe", "plugplay.exe", "mountmgr.exe", "nsi.exe", "svchost.exe")
    private val sessionHelpers = headless + setOf("wineboot.exe", "start.exe", "wineconsole.exe",
        "conhost.exe", "winedbg.exe", "winemenubuilder.exe", "regsvr32.exe",
        "tabtip.exe", "rundll32.exe", "control.exe", "msiexec.exe")
    private val servers = setOf("wineserver", "wineserver32", "wineserver64")
    private val loaders = setOf("box64", "wine", "wine64", "wine-preloader", "wine64-preloader")

    fun findServer(): WineProcessIdentity? = snapshot().processes.firstOrNull(WineProcess::isServer)?.identity

    fun observeClients(launcher: File): WineClientObservation {
        val name = launcher.name.lowercase(Locale.ROOT)
        val current = snapshot(name)
        return WineClientObservation(
            current.stateOf(WineProcess::isGameClient),
            current.stateOf { it.isGameClient && it.exeName != name },
        )
    }

    fun gameClientState(gameExecutable: File) = observeClients(gameExecutable).game

    fun gameBodyState(launcher: File) = observeClients(launcher).body

    fun activitySummary(): String {
        val snap = snapshot()
        val procs = snap.processes
        return "processes=${procs.size} games=${procs.count { it.isGameClient }} " +
            "services=${procs.count { it.isCoreHeadless }} servers=${procs.count { it.isServer }} complete=${snap.complete}"
    }

    fun stopClients(gameExecutable: File, logsDir: File): Boolean {
        val gameName = gameExecutable.name.lowercase(Locale.ROOT)
        // A bare service name on ARM64EC is ambiguous in /proc. Keep it alive too.
        val matches: (WineProcess) -> Boolean = {
            !it.isServer && !it.isCoreHeadless && (it.isGameClient || it.exeName !in headless)
        }
        var stopped = 0
        repeat(2) {
            val observed = snapshot(gameName)
            val clients = observed.processes.filter(matches)
            if (clients.isEmpty()) {
                if (stopped > 0) LauncherLogger.info(logsDir, "WarmServer", "Stopped $stopped Wine clients, retaining headless services")
                return observed.stateOf(matches) == WineStopState.STOPPED
            }
            stopped += clients.size
            val identities = clients.map(WineProcess::identity)
            identities.forEach { sendSignal(it, 15) }
            waitForExit(identities, 150)
            identities.forEach { sendSignal(it, 9) }
            waitForExit(identities, 200)
        }
        return snapshot(gameName).stateOf(matches) == WineStopState.STOPPED
    }

    fun stopAll(
        logsDir: File,
        alternates: List<WineContainer> = emptyList(),
        requestFlush: Boolean = false,
    ): WineStopState {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(4_000)
        val candidates = (listOf(container) + alternates).distinct()
        val before = snapshot()
        val beforeLocks = lockState(candidates)
        // A cold/missing prefix needs no knock on wineserver. If locks/inspection are unknown,
        // a command exit status alone can never turn that into a successful cleanup.
        if (!requestFlush && before.stateOf { true } == WineStopState.STOPPED && beforeLocks == WineStopState.STOPPED) {
            return WineStopState.STOPPED
        }

        val serverPidBefore = before.processes.firstOrNull(WineProcess::isServer)?.identity?.pid
        val regBefore = regFilesSummary(container.winePrefix)
        LauncherLogger.info(
            logsDir,
            "Cleanup",
            "Stopping wineserver (pid=$serverPidBefore, clients=${before.processes.count { !it.isServer }}, $regBefore)",
        )

        // Signal wineserver FIRST via `wineserver -k15` (SIGTERM -> sigterm_callback() ->
        // flush_registry(); exit(1)) BEFORE touching non-server Wine processes. Mass-killing
        // Box64 services first can crash Box64-emulated wineserver before it flushes, whereas
        // SIGTERM flushes system.reg/user.reg immediately (~10-50ms) without waiting on clients.
        var commandChecked = false
        for (candidate in candidates) {
            val result = runKill(candidate, deadline, logsDir) ?: continue
            // Wine returns 1 when there is no lock owner, but also for failures. In that case
            // only a complete process scan AND an independent unlocked server path prove a stop.
            if (result == 0 || result == 1) {
                commandChecked = true
                // `wineserver -k15` returns 0 immediately after kill(pid, SIGTERM) while wineserver
                // is still executing flush_registry(); wait until the server exits & unlocks.
                val flushPollUntil = if (result == 0) {
                    minOf(deadline, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(400))
                } else 0L
                var serverGone = false
                while (true) {
                    val afterSnap = snapshot()
                    val afterLock = lockState(candidates)
                    if (afterSnap.stateOf { true } == WineStopState.STOPPED && afterLock == WineStopState.STOPPED) {
                        if (result == 0) {
                            LauncherLogger.info(logsDir, "Cleanup", "Registry flush confirmed (${regFilesSummary(container.winePrefix)})")
                        }
                        return WineStopState.STOPPED
                    }
                    if (afterSnap.stateOf(WineProcess::isServer) == WineStopState.STOPPED && afterLock == WineStopState.STOPPED) {
                        serverGone = true
                        if (result == 0) {
                            LauncherLogger.info(logsDir, "Cleanup", "wineserver exited cleanly (${regFilesSummary(container.winePrefix)})")
                        }
                        break
                    }
                    if (result != 0 || System.nanoTime() >= flushPollUntil) break
                    Thread.sleep(25)
                }
                if (serverGone) break
            }
        }

        // Only after wineserver itself has flushed and released its lock, sweep any lingering
        // non-server Wine processes so they cannot hold sockets or pipes open.
        val afterServer = snapshot()
        if (afterServer.stateOf(WineProcess::isServer) == WineStopState.STOPPED && lockState(candidates) == WineStopState.STOPPED) {
            stopNonServerProcesses(afterServer.processes, logsDir)
            if (snapshot().stateOf { true } == WineStopState.STOPPED && lockState(candidates) == WineStopState.STOPPED) {
                return WineStopState.STOPPED
            }
        }
        val firstSignaled = HashMap<WineProcessIdentity, Long>()
        var forcedServer = false
        var result: WineStopState
        do {
            val observed = snapshot()
            val lock = lockState(candidates)
            val process = observed.stateOf { true }
            result = when {
                process == WineStopState.RUNNING || lock == WineStopState.RUNNING -> WineStopState.RUNNING
                process == WineStopState.STOPPED && lock == WineStopState.STOPPED -> WineStopState.STOPPED
                else -> WineStopState.UNCONFIRMED
            }
            // In particular this requires findServer()'s snapshot to have no live server PID
            // without mistaking an unreadable /proc listing for an empty process list.
            if (result == WineStopState.STOPPED) return if (forcedServer) WineStopState.FORCED else result
            val now = System.nanoTime()
            // Signal wineserver exclusively until it has flushed and exited; only then sweep clients,
            // preventing mass client SIGKILL from crashing Box64 wineserver mid-flush on the fallback path.
            val servers = observed.processes.filter(WineProcess::isServer)
            if (servers.isEmpty() && (lock != WineStopState.STOPPED || !observed.complete)) {
                LauncherLogger.error(logsDir, "Cleanup", "No visible server; lock=$lock scanComplete=${observed.complete}, clients untouched")
                return WineStopState.UNCONFIRMED
            }
            val targets = servers.ifEmpty { observed.processes }
            for (wine in targets) {
                val identity = wine.identity
                val first = firstSignaled.putIfAbsent(identity, now)
                if (first == null) {
                    // Send SIGTERM (15) so wineserver runs sigterm_callback() -> flush_registry() immediately.
                    sendSignal(identity, 15)
                } else {
                    val graceMs = if (wine.isServer) 900L else 150L
                    if (now - first >= TimeUnit.MILLISECONDS.toNanos(graceMs)) {
                        if (wine.isServer && !forcedServer) {
                            forcedServer = true
                            LauncherLogger.error(logsDir, "Cleanup", "Forced server recovery pid=${identity.pid}; registry flush NOT confirmed")
                        }
                        sendSignal(identity, 9)
                    }
                }
            }
            if (now < deadline) Thread.sleep(35)
        } while (System.nanoTime() < deadline)
        LauncherLogger.error(logsDir, "Cleanup", "Wine shutdown not proved: $result (kill status checked=$commandChecked)")
        return result
    }

    private fun regFilesSummary(winePrefix: File): String = listOf("system.reg", "user.reg").joinToString(" ") { name ->
        val f = File(winePrefix, name)
        if (f.isFile) "$name=${f.length()}@${f.lastModified()}" else "$name=missing"
    }

    private fun stopNonServerProcesses(initial: List<WineProcess>, logsDir: File) {
        val clients = initial.filterNot(WineProcess::isServer).map(WineProcess::identity)
        if (clients.isEmpty()) return
        clients.forEach { sendSignal(it, 15) }
        waitForExit(clients, 150)
        val remaining = clients.filter { runCatching { readIdentity(it.pid) == it }.getOrDefault(false) }
        if (remaining.isNotEmpty()) {
            remaining.forEach { sendSignal(it, 9) }
            waitForExit(remaining, 150)
        }
        LauncherLogger.info(logsDir, "Cleanup", "Cleaned ${clients.size} lingering non-server Wine process(es) after wineserver exit")
    }

    private fun runKill(candidate: WineContainer, deadline: Long, logsDir: File): Int? {
        if (!candidate.wineServerBin.isFile || (!candidate.useArm64Ec && !candidate.box64Bin.isFile)) return null
        val remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()).coerceAtMost(1_000L)
        if (remaining <= 0) return null
        return try {
            // `-k15` sends SIGTERM to wineserver (`kill_lock_owner(15)`) so sigterm_callback()
            // immediately executes flush_registry() -> exit(1) (~10-50ms), avoiding both
            // `-k9`'s SIGKILL registry data loss and bare `-k` (SIGINT)'s 2000ms idle timer.
            val process = ProcessBuilder(candidate.serverCommand("-k15"))
                .redirectErrorStream(true)
                .apply {
                    environment()["HOME"] = candidate.prefixRoot.absolutePath
                    environment()["WINEPREFIX"] = candidate.winePrefix.absolutePath
                    environment()["TMPDIR"] = candidate.tmpDir.absolutePath
                    environment()["LD_LIBRARY_PATH"] = "${candidate.imageFsRoot.absolutePath}/usr/lib:/system/lib64"
                    environment()["BOX64_NOBANNER"] = "1"
                    environment()["BOX64_NORCFILES"] = "1"
                    if (!candidate.useArm64Ec) {
                        environment()["BOX64_DYNAREC_SAFEFLAGS"] = "2"
                        environment()["BOX64_DYNAREC_STRONGMEM"] = "2"
                        environment()["BOX64_DYNAREC_BIGBLOCK"] = "0"
                        environment()["BOX64_DYNAREC_CALLRET"] = "0"
                        environment()["BOX64_DYNAREC_FASTNAN"] = "0"
                        environment()["BOX64_DYNAREC_FASTROUND"] = "0"
                        environment()["BOX64_DYNAREC_WAIT"] = "0"
                    }
                }.start()
            val output = StringBuilder(KILL_OUTPUT_CHARS)
            // Drain stdout/stderr even after the capture is full so a noisy child cannot fill its pipe and stall.
            val drain = thread(isDaemon = true, name = "wineserver-k15-output") {
                try {
                    process.inputStream.reader(Charsets.UTF_8).use { stream ->
                        val buffer = CharArray(1024)
                        while (true) {
                            val count = stream.read(buffer)
                            if (count < 0) break
                            synchronized(output) {
                                val keep = minOf(count, KILL_OUTPUT_CHARS - output.length)
                                if (keep > 0) output.append(buffer, 0, keep)
                            }
                        }
                    }
                } catch (_: IOException) {
                    // Forcing the command to exit may close its pipe while it is being read.
                }
            }
            val exit = try {
                if (process.waitFor(remaining, TimeUnit.MILLISECONDS)) process.exitValue() else null
            } finally {
                if (process.isAlive) {
                    process.destroyForcibly()
                    process.waitFor(100, TimeUnit.MILLISECONDS)
                }
                drain.join(100)
            }
            val status = exit?.let { "exit=$it" } ?: "timed out"
            val detail = if (exit != 0) {
                synchronized(output) { output.toString() }.replace(Regex("[\\r\\n]+"), " ").trim()
                    .takeIf { it.isNotEmpty() }?.let { ": $it" }.orEmpty()
            } else ""
            LauncherLogger.info(logsDir, "Cleanup", "wineserver -k15 $status (ARM64EC=${candidate.useArm64Ec})$detail")
            exit
        } catch (interrupted: InterruptedException) {
            throw interrupted
        } catch (failure: Exception) {
            LauncherLogger.info(logsDir, "Cleanup", "wineserver -k15 failed: ${failure.message}")
            null
        }
    }

    /**
     * Captures a compact, bounded `/proc/<pid>/task/<tid>` snapshot (prioritizing game and
     * `wineserver` processes, sorting threads by CPU ticks descending, and resolving hot threads'
     * `/proc/<pid>/task/<tid>/syscall`, `pc -> module+offset` via `/proc/<pid>/maps`, and context
     * switches plus a single bounded delta probe) right before termination so hangs and busy-spins
     * can be pinpointed directly from real-device logs.
     */
    fun captureLiveThreadSnapshot(
        maxProcesses: Int = 12,
        maxThreadsPerProcess: Int = 64,
        sampleDeltaMs: Long = 100L,
        onDeltaWait: (Long) -> Unit = Thread::sleep,
        onBurstWait: (Long) -> Unit = Thread::sleep,
    ): String {
        val observed = snapshot().processes
            .sortedWith(
                compareBy<WineProcess>(
                    { !it.isGameClient },
                    { !it.isServer },
                    { it.isCoreHeadless },
                    { it.identity.pid },
                ),
            )
            .take(maxProcesses)
        if (observed.isEmpty()) return ""
        data class ThreadRow(
            val tid: Int,
            val comm: String,
            val state: String,
            val utime: String,
            val stime: String,
            val totalTicks: Long,
            val wchan: String,
            val tidDir: File,
        )
        data class HotTarget(
            val pid: Int,
            val tid: Int,
            val procDir: File,
            val tidDir: File,
            val isServer: Boolean,
            val running: Boolean,
            val totalTicks: Long,
            val u0: Long,
            val s0: Long,
            val vcs0: Long?,
            val nvcs0: Long?,
            val maps: List<ProcMapEntry>,
        )
        var hotGame: HotTarget? = null
        var hotServer: HotTarget? = null
        val body = buildString {
            val ticks = runCatching { Os.sysconf(OsConstants._SC_CLK_TCK) }.getOrNull()?.takeIf { it > 0 }
            appendLine("_SC_CLK_TCK=${ticks ?: "unknown"} processes=${observed.size}")
            for (wine in observed) {
                val pid = wine.identity.pid
                val procDir = File(proc, pid.toString())
                val cmd = runCatching {
                    File(procDir, "cmdline").readText()
                        .split('\u0000')
                        .filter(String::isNotBlank)
                        .take(5)
                        .joinToString(" ") { it.substringAfterLast('/').substringAfterLast('\\') }
                }.getOrDefault("?").ifBlank { "?" }
                val role = when {
                    wine.isServer -> "server"
                    wine.isGameClient -> "game"
                    wine.isCoreHeadless -> "service"
                    else -> "helper"
                }
                val taskDir = File(procDir, "task")
                val tids = runCatching {
                    taskDir.list().orEmpty().mapNotNull(String::toIntOrNull).sorted()
                }.getOrDefault(emptyList())
                val rows = tids.map { tid ->
                    val tidDir = File(taskDir, tid.toString())
                    val comm = runCatching { File(tidDir, "comm").readText().trim() }.getOrDefault("?")
                    val statRaw = runCatching { File(tidDir, "stat").readText() }.getOrNull()
                    val (state, utime, stime) = parseThreadStat(statRaw)
                    val wchan = runCatching { File(tidDir, "wchan").readText().trim().ifBlank { "-" } }.getOrDefault("?")
                    val total = (utime.toLongOrNull() ?: 0L) + (stime.toLongOrNull() ?: 0L)
                    ThreadRow(tid, comm, state, utime, stime, total, wchan, tidDir)
                }.sortedWith(compareByDescending<ThreadRow> { it.totalTicks }.thenBy { it.tid })

                val hasHot = rows.any {
                    it.state == "R" || it.totalTicks >= 50L || (wine.isServer && isActiveServerWaitChannel(it.wchan))
                }
                val mapsResult = if (hasHot) readProcMaps(procDir) else ProcMapsResult(emptyList())
                val maps = mapsResult.entries
                val mapsErrSuffix = mapsResult.error?.let { " mapsErr=$it" }.orEmpty()
                var hotDetails = 0
                appendLine("PID=$pid role=$role cmd=$cmd threads=${tids.size}$mapsErrSuffix")
                for (row in rows.take(maxThreadsPerProcess)) {
                    val isHot = row.state == "R" || row.totalTicks >= 50L ||
                        (wine.isServer && isActiveServerWaitChannel(row.wchan))
                    val extra = if (isHot && hotDetails < 6) {
                        hotDetails++
                        val detail = buildHotThreadDetail(row.tidDir, maps)
                        if (wine.isGameClient || wine.isServer) {
                            val isRunning = row.state == "R"
                            val candidate = HotTarget(
                                pid = pid,
                                tid = row.tid,
                                procDir = procDir,
                                tidDir = row.tidDir,
                                isServer = wine.isServer,
                                running = isRunning,
                                totalTicks = row.totalTicks,
                                u0 = row.utime.toLongOrNull() ?: 0L,
                                s0 = row.stime.toLongOrNull() ?: 0L,
                                vcs0 = detail.vcs,
                                nvcs0 = detail.nvcs,
                                maps = maps,
                            )
                            if (wine.isGameClient) {
                                val current = hotGame
                                if (current == null ||
                                    (isRunning && !current.running) ||
                                    (isRunning == current.running && candidate.totalTicks > current.totalTicks)
                                ) {
                                    hotGame = candidate
                                }
                            } else {
                                val current = hotServer
                                if (current == null ||
                                    (isRunning && !current.running) ||
                                    (isRunning == current.running && candidate.totalTicks > current.totalTicks)
                                ) {
                                    hotServer = candidate
                                }
                            }
                        }
                        detail.formatted
                    } else ""
                    appendLine("  tid=${row.tid} [${row.comm}] state=${row.state} utime=${row.utime} stime=${row.stime} wchan=${row.wchan}$extra")
                }
                if (tids.size > maxThreadsPerProcess) {
                    appendLine("  ... (+${tids.size - maxThreadsPerProcess} more threads)")
                }
            }
        }.trimEnd()

        val hotTargets = listOfNotNull(hotGame, hotServer)
        val deltaMs = sampleDeltaMs.coerceAtMost(250L)
        if (hotTargets.isEmpty() || deltaMs <= 0L) return body
        val deltaBlock = runCatching {
            val preIoByTarget = hotTargets.map { it to readProcIo(it.procDir) }
            onDeltaWait(deltaMs)
            // Pass 1: capture endpoint stat + IO + FDs for ALL targets right at deltaMs so
            // target 1's 20ms syscall burst never skews target 2's HotDelta/HotIo window.
            data class CapturedTarget(
                val hot: HotTarget,
                val lines: MutableList<String>,
                val captureSyscallBurst: Boolean,
            )
            val captured = ArrayList<CapturedTarget>(preIoByTarget.size)
            for ((hot, io0) in preIoByTarget) {
                runCatching {
                    val targetLines = ArrayList<String>(4)
                    val (state2, u2s, s2s) = parseThreadStat(File(hot.tidDir, "stat").readText())
                    val dU = (u2s.toLongOrNull() ?: hot.u0) - hot.u0
                    val dS = (s2s.toLongOrNull() ?: hot.s0) - hot.s0
                    val w2 = runCatching { File(hot.tidDir, "wchan").readText().trim().ifBlank { "-" } }.getOrDefault("?")
                    val detail2 = buildHotThreadDetail(hot.tidDir, hot.maps)
                    targetLines.add("HotDelta(${deltaMs}ms) pid=${hot.pid} tid=${hot.tid} state=$state2 dU=+$dU dS=+$dS wchan=$w2${detail2.formatted}")
                    val vcs2 = detail2.vcs
                    val nvcs2 = detail2.nvcs
                    val deltaCs = if (hot.vcs0 != null && vcs2 != null) {
                        val dVcs = (vcs2 - hot.vcs0).coerceAtLeast(0L)
                        val dNvcs = if (hot.nvcs0 != null && nvcs2 != null) (nvcs2 - hot.nvcs0).coerceAtLeast(0L) else 0L
                        dVcs + dNvcs
                    } else null
                    val shouldCaptureIo = (deltaCs != null && deltaCs > HOT_CS_DELTA_THRESHOLD) ||
                        (hot.isServer && isActiveServerWaitChannel(w2))
                    if (shouldCaptureIo) {
                        val csLabel = deltaCs?.let { "+$it" } ?: "?"
                        val io1 = readProcIo(hot.procDir)
                        val hotIoLine = if (io0.rchar != null && io0.syscr != null && io1.rchar != null && io1.syscr != null) {
                            val dRchar = (io1.rchar - io0.rchar).coerceAtLeast(0L)
                            val dSyscr = (io1.syscr - io0.syscr).coerceAtLeast(0L)
                            val writeSuffix = if (io0.wchar != null && io0.syscw != null && io1.wchar != null && io1.syscw != null) {
                                val dWchar = (io1.wchar - io0.wchar).coerceAtLeast(0L)
                                val dSyscw = (io1.syscw - io0.syscw).coerceAtLeast(0L)
                                " dWchar=+$dWchar dSyscw=+$dSyscw wchar=${io1.wchar} syscw=${io1.syscw}"
                            } else {
                                ""
                            }
                            "HotIo(${deltaMs}ms) pid=${hot.pid} dCs=$csLabel dRchar=+$dRchar dSyscr=+$dSyscr rchar=${io1.rchar} syscr=${io1.syscr}$writeSuffix"
                        } else {
                            "HotIo(${deltaMs}ms) pid=${hot.pid} dCs=$csLabel ioErr=${io1.error ?: io0.error ?: "unavailable"}"
                        }
                        targetLines.add(hotIoLine)
                        targetLines.add("HotFds pid=${hot.pid} ${summarizeActiveStorageFds(hot.procDir)}")
                    }
                    captured.add(CapturedTarget(hot, targetLines, shouldCaptureIo))
                }
            }
            // Pass 2: run bounded 10x2ms syscall bursts after all endpoint deltas have been recorded.
            val lines = ArrayList<String>(captured.size * 4)
            for (item in captured) {
                lines.addAll(item.lines)
                if (item.captureSyscallBurst) {
                    lines.add(
                        "HotSyscalls(${HOT_SYSCALL_BURST_SAMPLES}x${HOT_SYSCALL_BURST_INTERVAL_MS}ms) " +
                            "pid=${item.hot.pid} tid=${item.hot.tid} ${sampleHotSyscallBurst(item.hot.tidDir, onBurstWait)}",
                    )
                }
            }
            lines.joinToString("\n")
        }.getOrNull()
        return if (deltaBlock.isNullOrBlank()) body else "$body\n$deltaBlock"
    }

    private data class HotThreadDetail(
        val formatted: String,
        val vcs: Long?,
        val nvcs: Long?,
    )

    private fun readProcIo(procDir: File): ProcIoStats = try {
        parseProcIo(File(procDir, "io").readText())
    } catch (t: Throwable) {
        ProcIoStats(error = formatProcReadError(t))
    }

    internal fun sampleHotSyscallBurst(
        tidDir: File,
        onBurstWait: (Long) -> Unit = Thread::sleep,
    ): String {
        val counts = LinkedHashMap<String, Int>()
        val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(HOT_SYSCALL_BURST_MAX_MS)
        var samplesTaken = 0
        for (i in 0 until HOT_SYSCALL_BURST_SAMPLES) {
            if (i > 0) {
                if (System.nanoTime() >= deadlineNs) break
                onBurstWait(HOT_SYSCALL_BURST_INTERVAL_MS)
            }
            val sysTag = try {
                val raw = File(tidDir, "syscall").readText().trim()
                val nr = raw.split(WHITESPACE, limit = 2).firstOrNull().orEmpty()
                if (nr.isEmpty()) "empty" else nr
            } catch (t: Throwable) {
                "err(${formatProcReadError(t)})"
            }
            val wchan = try {
                File(tidDir, "wchan").readText().trim().ifBlank { "-" }
            } catch (t: Throwable) {
                "err(${formatProcReadError(t)})"
            }
            val bucket = "sys=$sysTag($wchan)"
            counts[bucket] = (counts[bucket] ?: 0) + 1
            samplesTaken++
        }
        val summary = counts.entries
            .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
            .take(8)
            .joinToString(", ") { "${it.key}x${it.value}" }
        return "n=$samplesTaken [$summary]"
    }

    internal fun summarizeActiveStorageFds(procDir: File): String {
        val fdDir = File(procDir, "fd")
        data class StorageFd(val fdNum: Int, val displayPath: String, val sizeBytes: Long, val isDirectory: Boolean)
        return try {
            val matched = ArrayList<StorageFd>()
            var scanned = 0
            var deniedCount = 0
            var firstDeniedErr: String? = null
            Files.newDirectoryStream(fdDir.toPath()).use { stream ->
                for (entry in stream) {
                    if (scanned >= MAX_FD_SCAN_ENTRIES) break
                    scanned++
                    val fdNum = entry.fileName?.toString()?.toIntOrNull() ?: continue
                    val target = try {
                        Files.readSymbolicLink(entry).toString()
                    } catch (t: Throwable) {
                        val err = formatProcReadError(t)
                        if (err != "ENOENT" && err != "ESRCH") {
                            deniedCount++
                            if (firstDeniedErr == null) firstDeniedErr = err
                        }
                        continue
                    }
                    if (!isActiveStorageFdTarget(target)) continue
                    val cleanTarget = target.removeSuffix(" (deleted)")
                    val attrs = runCatching {
                        Files.readAttributes(File(cleanTarget).toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
                    }.getOrNull()
                    if (attrs != null && !attrs.isRegularFile && !attrs.isDirectory) continue
                    val isDir = attrs?.isDirectory == true
                    val size = if (isDir) -2L else (attrs?.size() ?: -1L)
                    matched.add(StorageFd(fdNum, formatFdDisplayPath(cleanTarget), size, isDir))
                }
            }
            val top = matched
                .sortedWith(compareBy<StorageFd> { it.isDirectory }.thenByDescending { it.sizeBytes }.thenBy { it.fdNum })
                .take(MAX_REPORTED_STORAGE_FDS)
                .joinToString(", ") { fd ->
                    if (fd.isDirectory) {
                        "fd${fd.fdNum}=${fd.displayPath}/(dir)"
                    } else {
                        val sizeStr = if (fd.sizeBytes >= 0L) "${fd.sizeBytes}B" else "?B"
                        "fd${fd.fdNum}=${fd.displayPath}($sizeStr)"
                    }
                }
            val deniedSuffix = if (deniedCount > 0) " denied=$deniedCount(${firstDeniedErr ?: "err"})" else ""
            "storageFds=${matched.size} [$top]$deniedSuffix"
        } catch (t: Throwable) {
            "fdErr=${formatProcReadError(t)}"
        }
    }

    private fun isActiveServerWaitChannel(wchan: String): Boolean =
        wchan.isNotBlank() && wchan !in IDLE_SERVER_WCHANS

    private fun isActiveStorageFdTarget(target: String): Boolean {
        if (!target.startsWith("/")) return false
        val clean = target.removeSuffix(" (deleted)")
        if (EXCLUDED_FD_PREFIXES.any { clean.startsWith(it) }) return false
        if (runtimePaths.any { clean == it || clean.startsWith("$it/") }) return false
        if (STORAGE_FD_PREFIXES.any { clean.startsWith(it) }) return true
        val lower = clean.lowercase(Locale.ROOT)
        return ASSET_FD_EXTENSIONS.any { lower.endsWith(it) }
    }

    private fun formatFdDisplayPath(path: String): String {
        val file = File(path)
        val name = file.name
        val parent = file.parentFile?.name?.takeIf { it.isNotEmpty() }
        val combined = if (parent != null) "$parent/$name" else name
        return combined.replace(Regex("[\\r\\n\\t\\[\\]]+"), "_").trim().ifEmpty { "?" }
    }

    private data class ProcMapEntry(val start: Long, val end: Long, val offset: Long, val perms: String, val label: String)

    private data class ProcMapsResult(
        val entries: List<ProcMapEntry>,
        val error: String? = null,
    )

    private fun readProcMaps(procDir: File): ProcMapsResult = try {
        val out = ArrayList<ProcMapEntry>(128)
        File(procDir, "maps").bufferedReader().useLines { lines ->
            for (line in lines) {
                if (out.size >= 4096) break
                val parts = line.trim().split(WHITESPACE, limit = 6)
                if (parts.size < 3) continue
                val perms = parts[1]
                if (!perms.contains('x')) continue
                val dash = parts[0].indexOf('-')
                if (dash <= 0) continue
                val start = parts[0].substring(0, dash).toULongOrNull(16)?.toLong() ?: continue
                val end = parts[0].substring(dash + 1).toULongOrNull(16)?.toLong() ?: continue
                val off = parts[2].toULongOrNull(16)?.toLong() ?: 0L
                val rawPath = parts.getOrNull(5)?.trim().orEmpty()
                val label = when {
                    rawPath.isEmpty() -> "anon[$perms]"
                    rawPath.startsWith("[") -> rawPath
                    else -> rawPath.substringAfterLast('/')
                }
                out.add(ProcMapEntry(start, end, off, perms, label))
            }
        }
        ProcMapsResult(out, null)
    } catch (t: Throwable) {
        ProcMapsResult(emptyList(), formatProcReadError(t))
    }

    private fun resolvePc(pcHex: String, maps: List<ProcMapEntry>): String {
        val addr = pcHex.removePrefix("0x").removePrefix("0X").toULongOrNull(16)?.toLong() ?: return pcHex
        val hit = maps.firstOrNull { addr.toULong() >= it.start.toULong() && addr.toULong() < it.end.toULong() }
            ?: return pcHex
        val rel = (addr.toULong() - hit.start.toULong()) + hit.offset.toULong()
        return "${hit.label}+0x${rel.toString(16)}"
    }

    private fun buildHotThreadDetail(tidDir: File, maps: List<ProcMapEntry>): HotThreadDetail {
        val parts = ArrayList<String>(3)
        try {
            val raw = File(tidDir, "syscall").readText().trim()
            if (raw.isNotEmpty()) {
                val tok = raw.split(WHITESPACE)
                val nr = tok.getOrNull(0) ?: "?"
                val nrNum = nr.toIntOrNull()
                when {
                    nr == "running" -> parts.add("sys=running")
                    nrNum != null && nrNum < 0 && tok.size >= 3 -> {
                        parts.add("sys=$nr pc=${resolvePc(tok[2], maps)}")
                    }
                    tok.size >= 9 -> {
                        parts.add("sys=$nr(${tok[1]},${tok[2]}) pc=${resolvePc(tok[8], maps)}")
                    }
                    else -> {
                        val args = if (tok.size >= 3) "(${tok[1]},${tok[2]})" else ""
                        parts.add("sys=$nr$args")
                    }
                }
            }
        } catch (t: Throwable) {
            parts.add("sys=err(${formatProcReadError(t)})")
        }
        var vcsNum: Long? = null
        var nvcsNum: Long? = null
        try {
            var vcs: String? = null
            var nvcs: String? = null
            File(tidDir, "status").useLines { lines ->
                for (line in lines) {
                    if (line.startsWith("voluntary_ctxt_switches:")) vcs = line.substringAfter(':').trim()
                    else if (line.startsWith("nonvoluntary_ctxt_switches:")) nvcs = line.substringAfter(':').trim()
                }
            }
            vcsNum = vcs?.toLongOrNull()
            nvcsNum = nvcs?.toLongOrNull()
            if (vcs != null || nvcs != null) parts.add("cs=${vcs ?: "?"}/${nvcs ?: "?"}")
        } catch (t: Throwable) {
            parts.add("cs=err(${formatProcReadError(t)})")
        }
        val formatted = if (parts.isEmpty()) "" else " " + parts.joinToString(" ")
        return HotThreadDetail(formatted, vcsNum, nvcsNum)
    }

    private fun parseThreadStat(stat: String?): Triple<String, String, String> {
        if (stat.isNullOrBlank()) return Triple("?", "?", "?")
        val after = stat.substringAfterLast(") ", "").trim()
        if (after.isEmpty()) return Triple("?", "?", "?")
        val fields = after.split(WHITESPACE)
        val state = fields.getOrNull(0) ?: "?"
        val utime = fields.getOrNull(11) ?: "?"
        val stime = fields.getOrNull(12) ?: "?"
        return Triple(state, utime, stime)
    }

    private fun lockState(candidates: List<WineContainer>): WineStopState {
        var confirmed = true
        for (candidate in candidates) {
            // Wine uses a POSIX writer lock on the first byte (server/request.c). The
            // Android layout lives under WINEPREFIX; bundled builds can use TMPDIR instead.
            val lockPaths = try {
                val roots = listOf(File(candidate.winePrefix, ".wineserver"), candidate.tmpDir)
                // Some builds put lock/socket directly inside .wineserver; others use server-*.
                val serverDirs = linkedSetOf(File(candidate.winePrefix, ".wineserver"))
                for (root in roots) {
                    val children = safeDirectories(root)
                    serverDirs.addAll(children.filter { it.name.startsWith("server-") })
                    for (base in children.filter { it.name.startsWith(".wine-") || it.name.startsWith("wine-") }) {
                        serverDirs.add(base)
                        serverDirs.addAll(safeDirectories(base).filter { it.name.startsWith("server-") })
                    }
                }
                serverDirs
            } catch (_: Exception) {
                confirmed = false
                continue
            }
            for (server in lockPaths) {
                when (checkWineLock(server)) {
                    WineStopState.RUNNING -> return WineStopState.RUNNING
                    WineStopState.UNCONFIRMED, WineStopState.FORCED -> confirmed = false
                    WineStopState.STOPPED -> Unit
                }
            }
        }
        return if (confirmed) WineStopState.STOPPED else WineStopState.UNCONFIRMED
    }

    private fun safeDirectories(path: File): List<File> {
        val attrs = readAttributes(path) ?: return emptyList()
        check(attrs.isDirectory) { "Wine socket directory is not an ordinary directory" }
        return Files.newDirectoryStream(path.toPath()).use { entries ->
            entries.mapNotNull { entry ->
                val a = readAttributes(entry.toFile()) ?: return@mapNotNull null
                if (a.isSymbolicLink && (entry.fileName.toString().let {
                        it.startsWith("server-") || it.startsWith(".wine-") || it.startsWith("wine-")
                    })) error("Wine socket directory may not be a symlink")
                entry.toFile().takeIf { a.isDirectory }
            }
        }
    }

    private fun sendSignal(target: WineProcessIdentity, signal: Int) {
        if (runCatching { readIdentity(target.pid) }.getOrNull() == target) runCatching { signalProcess(target.pid, signal) }
    }

    private fun waitForExit(targets: List<WineProcessIdentity>, timeoutMs: Long) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (System.nanoTime() < deadline && targets.any {
                runCatching { readIdentity(it.pid) == it }.getOrDefault(true)
            }) Thread.sleep(15)
    }

    private fun readIdentity(pid: Int): WineProcessIdentity? {
        if (pid <= 1 || pid == myPid) return null
        val dir = File(proc, pid.toString())
        val uid = uidOf(dir)
        if (uid != myUid) {
            if (uid != 0) return null
            // A non-dumpable process can have a root-owned /proc/PID directory. Read
            // its own UID from status instead of assuming that it belongs to a different app.
            val statusUid = File(dir, "status").useLines { lines ->
                lines.firstOrNull { it.startsWith("Uid:") }?.substringAfter(':')?.trim()
                    ?.substringBefore('\t')?.substringBefore(' ')?.toIntOrNull()
            } ?: error("Unable to verify process UID")
            if (statusUid != myUid) return null
        }
        return parseIdentity(pid, File(dir, "stat").readText())
    }

    private fun snapshot(gameName: String = ""): Snapshot {
        val pids = try {
            proc.list() ?: return Snapshot(emptyList(), false)
        } catch (_: Exception) {
            return Snapshot(emptyList(), false)
        }
        var complete = true
        val found = ArrayList<WineProcess>()
        for (id in pids) {
            val pid = id.toIntOrNull() ?: continue
            if (pid <= 1 || pid == myPid) continue
            val dir = File(proc, id)
            try {
                val identity = readIdentity(pid) ?: continue
                val recorded = known[pid]?.takeIf { it.identity == identity }
                if (recorded == null) known.remove(pid)
                val args = try {
                    File(dir, "cmdline").readText().split('\u0000').filter(String::isNotBlank)
                } catch (failure: Exception) {
                    if (readIdentity(pid) != identity) continue
                    if (recorded == null) throw failure
                    found.add(recorded)
                    continue
                }
                if (args.isEmpty()) {
                    if (recorded != null && readIdentity(pid) == identity) found.add(recorded)
                    continue
                }
                val exe = args.firstNotNullOfOrNull { arg ->
                    arg.trim().trim('"').lowercase(Locale.ROOT).replace('/', '\\')
                        .removePrefix("\\??\\").removePrefix("\\\\?\\").takeIf { it.endsWith(".exe") }
                }
                val names = args.take(3).map { it.substringAfterLast('/').substringAfterLast('\\').lowercase(Locale.ROOT) }
                val isServer = names.any { it in servers }
                if (!isServer && exe == null && names.none { it in loaders }) continue
                val env = runCatching { File(dir, "environ").readText() }.getOrNull()
                val envPrefix = env?.split('\u0000')?.firstOrNull { it.startsWith("WINEPREFIX=") }?.substringAfter('=')
                val pathMatches = args.take(3).any { arg ->
                    runtimePaths.any { arg.startsWith("$it/") } || prefixPaths.any { arg.startsWith("$it/") }
                }
                if (envPrefix != null && envPrefix !in prefixPaths) continue
                if (envPrefix == null && !pathMatches && recorded == null) {
                    val withinSession = sessionStartTicks?.let { identity.startTicks >= it } == true
                    if (env != null || exe == null || !withinSession) {
                        if (env == null && (sessionStartTicks == null || withinSession)) complete = false
                        continue
                    }
                }
                if (readIdentity(pid) != identity) continue
                val exeName = exe?.substringAfterLast('\\')?.substringAfterLast('/')
                val systemExe = exeName != null && (trustedSystemPaths.any { prefix -> exe == prefix + exeName } ||
                    exe == "c:\\windows\\$exeName" || prefixPaths.any { prefix ->
                        val windows = prefix.lowercase(Locale.ROOT).replace('/', '\\') + "\\drive_c\\windows\\"
                        exe == windows + exeName || exe == windows + "system32\\$exeName" || exe == windows + "syswow64\\$exeName"
                    })
                // Box64 also exposes bare service names with no DOS directory in argv.
                val explicitlyLaunched = exeName != null && exeName == gameName && !systemExe
                val systemOrBare = systemExe || (exeName != null && exe == exeName && !explicitlyLaunched)
                val coreHeadless = (systemExe || (!container.useArm64Ec && systemOrBare)) && exeName in headless
                val sessionHelper = systemOrBare && exeName in sessionHelpers
                val gameClient = !isServer && exeName != null && (explicitlyLaunched || !sessionHelper)
                val result = WineProcess(identity, isServer, coreHeadless, gameClient, exeName)
                known[pid] = result
                found.add(result)
            } catch (failure: Exception) {
                // Exiting processes commonly disappear mid-scan. Permission/parse failures
                // do not prove absence, even if File.exists would report false on Android.
                if (failure is ErrnoException && (failure.errno == OsConstants.ENOENT || failure.errno == OsConstants.ESRCH)) continue
                val disappeared = runCatching { readAttributes(dir) == null }.getOrDefault(false)
                if (!disappeared) complete = false
            }
        }
        known.keys.retainAll(pids.mapNotNull(String::toIntOrNull).toSet())
        return Snapshot(found, complete)
    }

    private fun File.pathSpellings(): Set<String> =
        setOf(absolutePath, runCatching { canonicalPath }.getOrDefault(absolutePath))

    internal companion object {
        private const val KILL_OUTPUT_CHARS = 512
        internal const val HOT_CS_DELTA_THRESHOLD = 150L
        internal const val HOT_SYSCALL_BURST_SAMPLES = 10
        internal const val HOT_SYSCALL_BURST_INTERVAL_MS = 2L
        private const val HOT_SYSCALL_BURST_MAX_MS = 150L
        private val IDLE_SERVER_WCHANS = setOf("do_epoll_wait", "ep_poll", "poll_schedule_timeout", "-", "?")
        private const val MAX_FD_SCAN_ENTRIES = 512
        private const val MAX_REPORTED_STORAGE_FDS = 8
        private val EXCLUDED_FD_PREFIXES = listOf("/proc/", "/dev/", "/system/", "/apex/", "/vendor/")
        private val STORAGE_FD_PREFIXES = listOf("/storage/", "/sdcard/", "/mnt/media_rw/", "/mnt/user/", "/data/media/")
        private val ASSET_FD_EXTENSIONS = listOf(
            ".ress", ".assets", ".resource", ".arc", ".xp3", ".pck", ".pak",
            ".mp4", ".wmv", ".mpg", ".ogg", ".dat", ".bin", ".cpk", ".int", ".nsa", ".sar", ".rpa",
        )
        private val WHITESPACE = Regex("\\s+")

        fun sessionStartTicks(): Long? = runCatching {
            val ticksPerSecond = Os.sysconf(OsConstants._SC_CLK_TCK).takeIf { it > 0 } ?: return null
            SystemClock.elapsedRealtime() * ticksPerSecond / 1000L
        }.getOrNull()

        fun parseIdentity(pid: Int, stat: String): WineProcessIdentity? {
            // The comm field itself can contain spaces and parentheses; starttime is field 22.
            val fields = stat.substringAfterLast(") ", "").trim().split(Regex("\\s+"))
            if (fields.firstOrNull() == "Z" || fields.firstOrNull() == "X") return null
            val startTicks = fields.getOrNull(19)?.toLongOrNull() ?: error("Unable to read /proc stat starttime")
            return WineProcessIdentity(pid, startTicks)
        }

        private fun readAttributes(path: File): BasicFileAttributes? = try {
            Files.readAttributes(path.toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        } catch (_: NoSuchFileException) {
            null
        }

        fun checkWineLock(serverDir: File): WineStopState = try {
            val lock = File(serverDir, "lock")
            val attrs = readAttributes(lock)
            if (attrs == null) {
                if (readAttributes(File(serverDir, "socket")) == null) WineStopState.STOPPED else WineStopState.UNCONFIRMED
            } else if (!attrs.isRegularFile) WineStopState.UNCONFIRMED
            else FileChannel.open(lock.toPath(), WRITE, NOFOLLOW_LINKS).use { channel ->
                channel.tryLock(0, 1, false)?.use { WineStopState.STOPPED } ?: WineStopState.RUNNING
            }
        } catch (_: OverlappingFileLockException) {
            WineStopState.RUNNING
        } catch (_: Exception) {
            WineStopState.UNCONFIRMED
        }
    }
}

internal data class ProcIoStats(
    val rchar: Long? = null,
    val syscr: Long? = null,
    val wchar: Long? = null,
    val syscw: Long? = null,
    val error: String? = null,
)

internal fun parseProcIo(raw: String): ProcIoStats {
    var rchar: Long? = null
    var syscr: Long? = null
    var wchar: Long? = null
    var syscw: Long? = null
    for (line in raw.lineSequence()) {
        when {
            line.startsWith("rchar:") -> rchar = line.substringAfter(':').trim().toLongOrNull()
            line.startsWith("syscr:") -> syscr = line.substringAfter(':').trim().toLongOrNull()
            line.startsWith("wchar:") -> wchar = line.substringAfter(':').trim().toLongOrNull()
            line.startsWith("syscw:") -> syscw = line.substringAfter(':').trim().toLongOrNull()
        }
    }
    val error = if (rchar == null || syscr == null) "missing_fields" else null
    return ProcIoStats(rchar = rchar, syscr = syscr, wchar = wchar, syscw = syscw, error = error)
}

internal fun formatProcReadError(t: Throwable): String {
    val msg = t.message.orEmpty()
    val errnoCause = (t as? ErrnoException) ?: (t.cause as? ErrnoException)
    val errnoName = errnoCause?.let { err ->
        runCatching { Os.strerror(err.errno) }.getOrNull()?.takeIf { it.isNotBlank() } ?: "errno=${err.errno}"
    }
    val raw = when {
        msg.contains("EACCES", ignoreCase = true) ||
            msg.contains("Permission denied", ignoreCase = true) ||
            t is AccessDeniedException -> "EACCES"
        msg.contains("EPERM", ignoreCase = true) ||
            msg.contains("Operation not permitted", ignoreCase = true) -> "EPERM"
        msg.contains("EISDIR", ignoreCase = true) ||
            msg.contains("Is a directory", ignoreCase = true) -> "EISDIR"
        msg.contains("ENOENT", ignoreCase = true) ||
            msg.contains("No such file", ignoreCase = true) ||
            t is NoSuchFileException -> "ENOENT"
        msg.contains("ESRCH", ignoreCase = true) ||
            msg.contains("No such process", ignoreCase = true) -> "ESRCH"
        t is FileNotFoundException -> "ENOENT"
        !errnoName.isNullOrBlank() -> errnoName
        else -> {
            val cls = t.javaClass.simpleName.ifBlank { "Error" }
            val snippet = msg.replace(Regex("[\\r\\n\\s]+"), "_").trim('_').take(32)
            if (snippet.isNotEmpty()) "$cls:$snippet" else cls
        }
    }
    return raw.replace(Regex("[\\r\\n\\s()]+"), "_").trim('_').take(48).ifEmpty { "Error" }
}
