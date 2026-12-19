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
        val prefix = "wineserver -k9 $status (ARM64EC=true): "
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

    private fun fakeProcess(proc: File, pid: Int, ticks: Long, command: String): File =
        File(proc, pid.toString()).apply {
            mkdir()
            File(this, "stat").writeText(stat(pid, ticks))
            File(this, "cmdline").writeText("$command\u0000")
        }

    private fun stat(pid: Int, ticks: Long, state: String = "S"): String =
        "$pid (foo with ) punctuation) $state " + (List(18) { "0" } + ticks).joinToString(" ")
}
