package io.github.caqingtgas.shioribox.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption.WRITE

class WineProcessScopeTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun dosOnlySameUidChildUsesSessionStartAndRemembersPidIdentity() {
        val base = temp.newFolder("container")
        val proc = temp.newFolder("proc")
        val container = WineContainer(true, File(base, "wine"), File(base, "fs"), base)
        val scope = WineProcessScope(container, 100, proc, 10, 111, uidOf = { 111 })
        val recent = fakeProcess(proc, 12, 101, "D:\\game\\main.exe")
        fakeProcess(proc, 13, 95, "D:\\other\\old.exe")
        fakeProcess(proc, 14, 105, "C:\\windows\\system32\\explorer.exe")
        assertEquals(WineStopState.RUNNING, scope.gameClientState(File("main.exe")))
        File(recent, "stat").writeText(stat(12, 201, "Z"))
        assertEquals(WineStopState.STOPPED, scope.gameClientState(File("main.exe")))

        val known = fakeProcess(proc, 15, 97, "D:\\game\\known.exe")
        File(known, "environ").writeText("WINEPREFIX=${container.winePrefix.absolutePath}\u0000")
        assertEquals(WineStopState.RUNNING, scope.gameClientState(File("known.exe")))
        Files.delete(File(known, "environ").toPath())
        assertEquals(WineStopState.RUNNING, scope.gameClientState(File("known.exe")))
        File(known, "stat").writeText(stat(15, 98))
        assertEquals(WineStopState.STOPPED, scope.gameClientState(File("known.exe")))
    }

    @Test
    fun incompleteProcOrUnreadableLiveIdentityIsNotProofOfExit() {
        val base = temp.newFolder("container")
        val container = WineContainer(true, File(base, "wine"), File(base, "fs"), base)
        val proc = temp.newFolder("proc")
        val scope = WineProcessScope(container, 100, proc, 10, 111, uidOf = { 111 })
        assertEquals(WineStopState.STOPPED, scope.gameClientState(File("main.exe")))
        val dir = fakeProcess(proc, 12, 101, "D:\\game\\main.exe")
        File(dir, "stat").writeText("garbled")
        assertEquals(WineStopState.UNCONFIRMED, scope.gameClientState(File("main.exe")))
        val missing = WineProcessScope(container, 100, File(base, "unavailable"), 10, 111, uidOf = { 111 })
        assertEquals(WineStopState.UNCONFIRMED, missing.gameClientState(File("main.exe")))
    }

    @Test
    fun confirmsReleasedLockButNotMissingLockWithSocket() {
        val server = temp.newFolder("server")
        val lock = File(server, "lock")
        lock.writeText("")
        FileChannel.open(lock.toPath(), WRITE).use { channel ->
            channel.lock(0, 1, false).use {
                assertEquals(WineStopState.RUNNING, WineProcessScope.checkWineLock(server))
            }
        }
        assertEquals(WineStopState.STOPPED, WineProcessScope.checkWineLock(server))
        Files.delete(lock.toPath())
        File(server, "socket").writeText("")
        assertEquals(WineStopState.UNCONFIRMED, WineProcessScope.checkWineLock(server))
    }

    @Test
    fun stopAllConfirmsFallbackAfterNonzeroKillAndDrainsBoundedOutput() {
        assertStoppedByFallback(
            """printf 'kill stdout\n'; printf 'kill stderr\n' >&2; printf '%0131072d' 0; exit 2""",
            "exit=2",
        )
    }

    @Test
    fun stopAllConfirmsFallbackAfterKillTimeoutAndCapturesOutput() {
        assertStoppedByFallback(
            """printf 'kill stdout\n'; printf 'kill stderr\n' >&2; exec sleep 10""",
            "timed out",
        )
    }

    @Test
    fun stopAllWithSuccessfulKillStillRequiresBothIndependentProbes() {
        val base = temp.newFolder("container")
        val container = WineContainer(true, File(base, "wine"), File(base, "fs"), base)
        val logs = temp.newFolder("logs")
        writeKillCommand(container, "exit 0")
        val missingProc = File(base, "missing-proc")
        val unknownProcesses = WineProcessScope(container, proc = missingProc, myPid = 10, myUid = 111, uidOf = { 111 })
        assertEquals(WineStopState.UNCONFIRMED, unknownProcesses.stopAll(logs))

        val proc = temp.newFolder("proc")
        val serverDir = File(container.winePrefix, ".wineserver/server-test").apply { mkdirs() }
        File(serverDir, "socket").writeText("")
        val unknownLock = WineProcessScope(container, proc = proc, myPid = 10, myUid = 111, uidOf = { 111 })
        assertEquals(WineStopState.UNCONFIRMED, unknownLock.stopAll(logs))
    }

    private fun assertStoppedByFallback(command: String, status: String) {
        val base = temp.newFolder("container")
        val proc = temp.newFolder("proc")
        val logs = temp.newFolder("logs")
        val container = WineContainer(true, File(base, "wine"), File(base, "fs"), base)
        writeKillCommand(container, command)
        val server = fakeProcess(proc, 12, 101, container.wineServerBin.absolutePath)
        val serverDir = File(container.winePrefix, ".wineserver/server-test").apply { mkdirs() }
        val lock = File(serverDir, "lock").apply { writeText("") }
        val signals = mutableListOf<Pair<Int, Int>>()
        FileChannel.open(lock.toPath(), WRITE).use { channel ->
            channel.lock(0, 1, false).use { held ->
                val scope = WineProcessScope(
                    container, proc = proc, myPid = 10, myUid = 111, uidOf = { 111 },
                    signalProcess = { pid, signal ->
                        signals.add(pid to signal)
                        if (signal == 9) {
                            File(server, "stat").writeText(stat(pid, 101, "Z"))
                            held.release()
                        }
                    },
                )
                assertEquals(WineProcessIdentity(12, 101), scope.findServer())
                assertEquals(WineStopState.RUNNING, WineProcessScope.checkWineLock(serverDir))
                assertEquals(WineStopState.STOPPED, scope.stopAll(logs))
                assertEquals(listOf(12 to 15, 12 to 9), signals)
                assertEquals(WineStopState.STOPPED, WineProcessScope.checkWineLock(serverDir))
            }
        }
        val prefix = "wineserver -k15 $status (ARM64EC=true): "
        val line = logs.walkTopDown().filter { it.isFile }.flatMap { it.readLines().asSequence() }
            .first { prefix in it }
        val detail = line.substringAfter(prefix)
        assertTrue(detail.startsWith("kill stdout kill stderr"))
        assertTrue(detail.length <= 512)
    }

    private fun writeKillCommand(container: WineContainer, command: String) {
        container.wineServerBin.apply {
            requireNotNull(parentFile).mkdirs()
            writeText("#!/bin/sh\n$command\n")
            assertTrue(setExecutable(true))
        }
    }

    @Test
    fun handoffWaitsForDescendantsAndUserStopOverridesBothSignals() {
        val tracker = LauncherHandoff(quietNanos = 10)
        assertTrue(tracker.shouldWait(0, 0, false, false))
        assertTrue(tracker.shouldWait(6, 0, false, true))
        assertTrue(tracker.shouldWait(100, 0, false, true))
        assertTrue(tracker.shouldWait(101, 0, false, false))
        assertFalse(tracker.shouldWait(111, 0, false, false))
        assertFalse(tracker.shouldWait(112, 0, true, true))
        assertFalse(tracker.shouldWait(113, 1, false, true))

        assertFalse(ShioriLaunchOrchestrator.isVisibleGameWindow("explorer.exe\u0000desktop", "Default", 1280, 720))
        assertFalse(ShioriLaunchOrchestrator.isVisibleGameWindow("probe", "", 1, 1))
        assertTrue(ShioriLaunchOrchestrator.isVisibleGameWindow("game.exe", "Main", 320, 240))
    }

    @Test
    fun stopAllSignalsWineserverFirstThenSweepsLingeringClients() {
        val base = temp.newFolder("container")
        val proc = temp.newFolder("proc")
        val logs = temp.newFolder("logs")
        val container = WineContainer(true, File(base, "wine"), File(base, "fs"), base)
        val killArgsFile = File(base, "kill_args.txt")
        val server = fakeProcess(proc, 12, 101, container.wineServerBin.absolutePath)
        val service = fakeProcess(proc, 13, 102, "C:\\windows\\system32\\services.exe")
        File(service, "environ").writeText("WINEPREFIX=${container.winePrefix.absolutePath}\u0000")
        val serverStat = File(server, "stat")
        val serviceStat = File(service, "stat")
        val sawAliveClientFile = File(base, "saw_alive_client.txt")
        // Stub wineserver -k15 checks that the non-server service is STILL alive when -k15 runs
        // (proving we never mass-kill clients before wineserver flushes!), then marks wineserver exited.
        writeKillCommand(
            container,
            "printf '%s' \"\$*\" > '${killArgsFile.absolutePath}'; " +
                "cat '${serviceStat.absolutePath}' > '${sawAliveClientFile.absolutePath}'; " +
                "printf '%s' '${stat(12, 101, "Z")}' > '${serverStat.absolutePath}'; exit 0",
        )
        val signals = mutableListOf<Pair<Int, Int>>()
        val scope = WineProcessScope(
            container, proc = proc, myPid = 10, myUid = 111, uidOf = { 111 },
            signalProcess = { pid, signal ->
                signals.add(pid to signal)
                if (pid == 13 && signal == 15) serviceStat.writeText(stat(pid, 102, "Z"))
            },
        )
        assertEquals(WineStopState.STOPPED, scope.stopAll(logs))
        assertEquals("-k15", killArgsFile.readText())
        assertTrue(sawAliveClientFile.readText().contains(") S "))
        // Lingering service is swept ONLY AFTER wineserver -k15 flushed & exited; wineserver itself never receives SIGKILL.
        assertEquals(listOf(13 to 15), signals)
    }

    @Test
    fun stopAllFallbackSignalingWaitsForWineserverExitBeforeSignalingClients() {
        val base = temp.newFolder("container-fb")
        val proc = temp.newFolder("proc-fb")
        val logs = temp.newFolder("logs-fb")
        val container = WineContainer(true, File(base, "wine"), File(base, "fs"), base)
        writeKillCommand(container, "exit 2")
        val server = fakeProcess(proc, 12, 101, container.wineServerBin.absolutePath)
        val service = fakeProcess(proc, 13, 102, "C:\\windows\\system32\\services.exe")
        File(service, "environ").writeText("WINEPREFIX=${container.winePrefix.absolutePath}\u0000")
        val signals = mutableListOf<Pair<Int, Int>>()
        val scope = WineProcessScope(
            container, proc = proc, myPid = 10, myUid = 111, uidOf = { 111 },
            signalProcess = { pid, signal ->
                signals.add(pid to signal)
                if (pid == 12 && signal == 9) File(server, "stat").writeText(stat(pid, 101, "Z"))
                if (pid == 13 && signal == 15) File(service, "stat").writeText(stat(pid, 102, "Z"))
            },
        )
        assertEquals(WineStopState.STOPPED, scope.stopAll(logs))
        // Fallback loop must finish signaling wineserver (15 -> 9) BEFORE ever touching services.exe (13).
        assertEquals(listOf(12 to 15, 12 to 9, 13 to 15), signals)
    }

    @Test
    fun stopAllTwoAlternatesTimeoutStillReachesFallbackSigkillWithinBudget() {
        val base = temp.newFolder("container-dual")
        val proc = temp.newFolder("proc-dual")
        val logs = temp.newFolder("logs-dual")
        val primary = WineContainer(true, File(base, "wine-arm64ec"), File(base, "fs"), base)
        val alternate = WineContainer(true, File(base, "wine-wow64"), File(base, "fs"), base)
        writeKillCommand(primary, "sleep 5")
        writeKillCommand(alternate, "sleep 5")
        val server = fakeProcess(proc, 12, 101, primary.wineServerBin.absolutePath)
        val signals = mutableListOf<Pair<Int, Int>>()
        val scope = WineProcessScope(
            primary, proc = proc, myPid = 10, myUid = 111, uidOf = { 111 },
            signalProcess = { pid, signal ->
                signals.add(pid to signal)
                if (pid == 12 && signal == 9) File(server, "stat").writeText(stat(pid, 101, "Z"))
            },
        )
        assertEquals(WineStopState.STOPPED, scope.stopAll(logs, alternates = listOf(alternate)))
        assertEquals(listOf(12 to 15, 12 to 9), signals)
    }

    @Test
    fun captureLiveThreadSnapshotPrioritizesGameAndServerSortsHotThreadsAndResolvesPc() {
        val base = temp.newFolder("container")
        val proc = temp.newFolder("proc")
        val container = WineContainer(true, File(base, "wine"), File(base, "fs"), base)
        val game = fakeProcess(proc, 20, 105, "D:\\Download\\SampleUnity64\\SampleUnity64.exe")
        File(game, "environ").writeText("WINEPREFIX=${container.winePrefix.absolutePath}\u0000")
        File(game, "maps").writeText(
            "7000100000-7000200000 r-xp 00001000 00:00 0 /opt/proton/lib/wine/aarch64-unix/ntdll.so\n"
        )
        val taskDir = File(game, "task").apply { mkdirs() }
        for (row in listOf(
            listOf("20", "IdleWorker", "S", "0", "0", "do_sys_poll"),
            listOf("21", "SampleUnity64.e", "R", "511", "1581", "do_sys_poll"),
            listOf("22", "PreemptedSpin", "R", "200", "300", "0"),
            listOf("23", "ActiveUser", "R", "150", "100", "0"),
        )) {
            val (tid, name, st, ut, stime) = row
            val wchan = row[5]
            val td = File(taskDir, tid).apply { mkdir() }
            File(td, "comm").writeText("$name\n")
            File(td, "stat").writeText("$tid ($name) $st 0 0 0 0 0 0 0 0 0 0 $ut $stime 0 0 0 0 0 0 105\n")
            File(td, "wchan").writeText("$wchan\n")
            when (tid) {
                "21" -> {
                    File(td, "syscall").writeText("73 0x7f123400 0x1 0x0 0x0 0x0 0x0 0x7ff000 0x7000104abc\n")
                    File(td, "status").writeText("Name:\tSampleUnity64.e\nvoluntary_ctxt_switches:\t91234\nnonvoluntary_ctxt_switches:\t420\n")
                }
                "22" -> File(td, "syscall").writeText("-1 0x7ffcf52115d0 0x7000104abc\n")
                "23" -> File(td, "syscall").writeText("running\n")
            }
        }
        val server = fakeProcess(proc, 12, 101, container.wineServerBin.absolutePath)
        File(server, "task/12").apply {
            mkdirs()
            File(this, "comm").writeText("wineserver\n")
            File(this, "stat").writeText("12 (wineserver) S 0 0 0 0 0 0 0 0 0 0 110 121 0 0 0 0 0 0 101\n")
            File(this, "wchan").writeText("do_epoll_wait\n")
        }
        val scope = WineProcessScope(container, proc = proc, myPid = 10, myUid = 111, uidOf = { 111 })
        val snap = scope.captureLiveThreadSnapshot(maxProcesses = 2, maxThreadsPerProcess = 3, sampleDeltaMs = 15L)
        assertTrue(snap.indexOf("PID=20 role=game") < snap.indexOf("PID=12 role=server"))
        // Hot threads sorted descending; 9-token syscall, 3-token `-1 sp pc`, `running`, and HotDelta all formatted cleanly.
        assertTrue(snap.contains("tid=21 [SampleUnity64.e] state=R utime=511 stime=1581 wchan=do_sys_poll sys=73(0x7f123400,0x1) pc=ntdll.so+0x5abc cs=91234/420"))
        assertTrue(snap.contains("tid=22 [PreemptedSpin] state=R utime=200 stime=300 wchan=0 sys=-1 pc=ntdll.so+0x5abc"))
        assertTrue(snap.contains("tid=23 [ActiveUser] state=R utime=150 stime=100 wchan=0 sys=running"))
        assertTrue(snap.contains("(+1 more threads)"))
        assertTrue(snap.contains("PID=12 role=server"))
        assertTrue(snap.contains("HotDelta(15ms) pid=20 tid=21 state=R dU=+0 dS=+0 wchan=do_sys_poll sys=73(0x7f123400,0x1) pc=ntdll.so+0x5abc"))
    }

    private fun fakeProcess(proc: File, pid: Int, ticks: Long, command: String): File =
        File(proc, pid.toString()).apply {
            mkdir()
            File(this, "stat").writeText(stat(pid, ticks))
            File(this, "cmdline").writeText("$command\u0000")
        }

    private fun stat(pid: Int, ticks: Long, state: String = "S"): String =
        "$pid (foo with ) punctuation) $state " + (List(18) { "0" } + ticks).joinToString(" ")
}
