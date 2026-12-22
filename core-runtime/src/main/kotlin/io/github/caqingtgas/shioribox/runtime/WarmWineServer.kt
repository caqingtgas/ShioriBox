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
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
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
    val box64Bin = File(imageFsRoot, "usr/bin/box64")

    fun serverCommand(option: String): List<String> =
        (if (useArm64Ec) emptyList() else listOf(box64Bin.absolutePath)) + wineServerBin.absolutePath + option
}

internal data class WineProcessIdentity(val pid: Int, val startTicks: Long)

internal enum class WineStopState { STOPPED, RUNNING, UNCONFIRMED }

internal class WineProcessScope(
    private val container: WineContainer,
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
    private val runtimePaths = container.imageFsRoot.pathSpellings() + container.wineRoot.pathSpellings()
    private val trustedSystemPaths = listOf("c:\\windows\\system32\\", "c:\\windows\\syswow64\\")
    private val headless = setOf("services.exe", "winedevice.exe", "rpcss.exe", "plugplay.exe", "mountmgr.exe", "nsi.exe")
    private val sessionHelpers = headless + setOf("explorer.exe", "wineboot.exe", "start.exe", "wineconsole.exe")
    private val servers = setOf("wineserver", "wineserver32", "wineserver64")
    private val loaders = setOf("box64", "wine", "wine64", "wine-preloader", "wine64-preloader")

    fun findServer(): WineProcessIdentity? = snapshot().processes.firstOrNull(WineProcess::isServer)?.identity

    fun gameClientState(gameExecutable: File): WineStopState =
        snapshot(gameExecutable.name.lowercase(Locale.ROOT)).stateOf(WineProcess::isGameClient)

    fun stopClients(gameExecutable: File, logsDir: File): Boolean {
        val gameName = gameExecutable.name.lowercase(Locale.ROOT)
        val matches: (WineProcess) -> Boolean = { !it.isServer && !it.isCoreHeadless }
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

    fun stopAll(logsDir: File, alternates: List<WineContainer> = emptyList()): WineStopState {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(4_000)
        val candidates = (listOf(container) + alternates).distinct()
        val before = snapshot()
        val beforeLocks = lockState(candidates)
        // A cold/missing prefix needs no knock on wineserver. If locks/inspection are unknown,
        // a command exit status alone can never turn that into a successful cleanup.
        if (before.stateOf { true } == WineStopState.STOPPED && beforeLocks == WineStopState.STOPPED) {
            return WineStopState.STOPPED
        }

        // Terminate non-server Wine clients (including services.exe / winedevice.exe) BEFORE
        // signaling wineserver, then send SIGTERM (`wineserver -k15`) so Wine's sigterm_callback()
        // executes flush_registry() -> exit(1) immediately (~10-50ms) without hitting SIGINT's
        // 2000ms idle timer or losing dirty registry writes to SIGKILL (`wineserver -k9`).
        stopNonServerProcesses(before.processes, logsDir)

        var commandChecked = false
        for (candidate in candidates) {
            val result = runKill(candidate, deadline, logsDir) ?: continue
            // Wine returns 1 when there is no lock owner, but also for failures. In that case
            // only a complete process scan AND an independent unlocked server path prove a stop.
            if (result == 0 || result == 1) {
                commandChecked = true
                // `wineserver -k15` returns 0 immediately after kill(pid, SIGTERM) while wineserver
                // is still running flush_registry(); wait briefly so we avoid spawning alternates.
                val flushPollUntil = if (result == 0) {
                    minOf(deadline, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(250))
                } else 0L
                while (true) {
                    val afterKill = snapshot().stateOf { true }
                    val afterLock = lockState(candidates)
                    if (afterKill == WineStopState.STOPPED && afterLock == WineStopState.STOPPED) {
                        return WineStopState.STOPPED
                    }
                    if (System.nanoTime() >= flushPollUntil) break
                    Thread.sleep(25)
                }
            }
        }
        val firstSignaled = HashMap<WineProcessIdentity, Long>()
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
            if (result == WineStopState.STOPPED) return result
            val now = System.nanoTime()
            for (wine in observed.processes) {
                val identity = wine.identity
                val first = firstSignaled.putIfAbsent(identity, now)
                if (first == null) {
                    // Send SIGTERM (15) so wineserver runs sigterm_callback() -> flush_registry() immediately.
                    sendSignal(identity, 15)
                } else {
                    val graceMs = if (wine.isServer) 900L else 150L
                    if (now - first >= TimeUnit.MILLISECONDS.toNanos(graceMs)) sendSignal(identity, 9)
                }
            }
            if (now < deadline) Thread.sleep(35)
        } while (System.nanoTime() < deadline)
        LauncherLogger.error(logsDir, "Cleanup", "Wine shutdown not proved: $result (kill status checked=$commandChecked)")
        return result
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
        LauncherLogger.info(logsDir, "Cleanup", "Stopped ${clients.size} non-server Wine process(es) before graceful wineserver flush")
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
     * Captures a compact, bounded `/proc/<pid>/task/<tid>` snapshot (thread state, CPU ticks,
     * and kernel wait channel `wchan`) for live Wine processes right before termination so
     * hangs and deadlocks can be diagnosed directly from real-device logs.
     */
    fun captureLiveThreadSnapshot(maxProcesses: Int = 8, maxThreadsPerProcess: Int = 32): String {
        val observed = snapshot().processes
            .sortedWith(compareBy<WineProcess>({ it.isServer }, { it.isCoreHeadless }, { it.identity.pid }))
            .take(maxProcesses)
        if (observed.isEmpty()) return ""
        return buildString {
            for (wine in observed) {
                val pid = wine.identity.pid
                val procDir = File(proc, pid.toString())
                val cmd = runCatching {
                    File(procDir, "cmdline").readText()
                        .split('\u0000')
                        .filter(String::isNotBlank)
                        .take(3)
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
                appendLine("PID=$pid role=$role cmd=$cmd threads=${tids.size}")
                for (tid in tids.take(maxThreadsPerProcess)) {
                    val tidDir = File(taskDir, tid.toString())
                    val comm = runCatching { File(tidDir, "comm").readText().trim() }.getOrDefault("?")
                    val statRaw = runCatching { File(tidDir, "stat").readText() }.getOrNull()
                    val (state, utime, stime) = parseThreadStat(statRaw)
                    val wchan = runCatching { File(tidDir, "wchan").readText().trim().ifBlank { "-" } }.getOrDefault("?")
                    appendLine("  tid=$tid [$comm] state=$state utime=$utime stime=$stime wchan=$wchan")
                }
                if (tids.size > maxThreadsPerProcess) {
                    appendLine("  ... (+${tids.size - maxThreadsPerProcess} more threads)")
                }
            }
        }.trimEnd()
    }

    private fun parseThreadStat(stat: String?): Triple<String, String, String> {
        if (stat.isNullOrBlank()) return Triple("?", "?", "?")
        val after = stat.substringAfterLast(") ", "").trim()
        if (after.isEmpty()) return Triple("?", "?", "?")
        val fields = after.split(Regex("\\s+"))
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
                val serverDirs = linkedSetOf<File>()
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
                    WineStopState.UNCONFIRMED -> confirmed = false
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
                    arg.trim('"').lowercase(Locale.ROOT).takeIf { it.endsWith(".exe") }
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
                    exe == "c:\\windows\\$exeName")
                val explicitlyLaunched = exeName != null && exeName == gameName && !systemExe
                val coreHeadless = systemExe && exeName in headless
                val sessionHelper = (systemExe || exe == exeName) && exeName in sessionHelpers
                val gameClient = !isServer && exeName != null && (explicitlyLaunched || !sessionHelper)
                val result = WineProcess(identity, isServer, coreHeadless, gameClient)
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
