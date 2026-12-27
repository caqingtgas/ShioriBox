package io.github.caqingtgas.shioribox.runtime

import io.github.caqingtgas.shioribox.core.doctor.CrashContext
import io.github.caqingtgas.shioribox.core.doctor.RepairActionType
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SessionMonitorTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun visibleSystemHelpersCannotSatisfyTheFirstGameWindowCheck() {
        for (helper in listOf("TabTip.exe", "rundll32.exe", "control.exe", "wineboot.exe", "msiexec.exe")) {
            assertFalse(helper, SessionMonitor.isVisibleGameWindow("Wine\u0000$helper", "Dialog", 800, 600))
        }
        assertTrue(SessionMonitor.isVisibleGameWindow("game.exe\u0000Dialog", "Game", 800, 600))
    }

    @Test fun launchDiagnosisUsesRealWebDependenciesAndMountedDrive() {
        val request = testRequest(temp.newFolder())
        File(request.gameDir, "index.html").writeText("<html>play</html>")
        val context = CrashContext(5, 2000, request.locale, request.wineRuntime, request.renderer, false)
        fun actions(mounted: Boolean) = SessionMonitor.diagnoseLaunch(
            request.copy(mountVirtualCdRom = mounted), "No usable CD-ROM drives", context,
        ).map { it.actionType }
        assertTrue(RepairActionType.ENABLE_VIRTUAL_CDROM in actions(false))
        assertFalse(RepairActionType.ENABLE_VIRTUAL_CDROM in actions(true))
        assertTrue(RepairActionType.SWITCH_TRACK_WEBVIEW in actions(true))
        File(request.gameDir, "plugin.node").writeText("native")
        assertFalse(RepairActionType.SWITCH_TRACK_WEBVIEW in actions(true))
    }

    @Test fun manualExitKeepsRealFailuresAndClearsOnlyCleanUndiagnosedStops() {
        val request = testRequest(temp.newFolder())
        val context = CrashContext(143, 2000, request.locale, request.wineRuntime, request.renderer, false,
            terminatedByUser = true, lastCanvasBlackRatio = 1f)
        val findings = SessionMonitor.diagnoseLaunch(
            request, "err:d3dcompiler:D3DCompile2 Failed to compile shader", context,
        )
        assertTrue(findings.isNotEmpty())
        assertEquals(0, SessionMonitor.sessionResultCode(143, true, true, emptyList()))
        assertEquals(143, SessionMonitor.sessionResultCode(143, false, true, emptyList()))
        assertEquals(143, SessionMonitor.sessionResultCode(143, true, true, findings))
        assertEquals(-1, SessionMonitor.sessionResultCode(-1, true, false, emptyList()))
    }

    @Test fun readsBothPresentFormatsAndAllAlsaClients() {
        val log = temp.newFile()
        log.writeText("00:00 [Present] presentPixmap #33 win=3\n")
        assertEquals("lastLoggedPresent=33" to null, SessionMonitor.readSessionMetrics(log, null))
        log.appendText("""
            00:01 [ALSA] Client connected fd=3
            00:02 [ALSA] rate=44100 capacityFrames=256 xruns=2 acceptedFrames=330
            00:03 [ALSA] Client disconnected fd=3
            00:04 [Present] present=120 zeroCopy=118 copy=1 skip=1
            00:05 [ALSA] Client connected fd=4
            00:06 [ALSA] rate=48000 capacityFrames=128 xruns=3 acceptedFrames=999
            00:07 [ALSA] Client disconnected fd=4
            00:08 [PresentMetrics] present=169 zeroCopy=140 copy=25 skip=4
        """.trimIndent())
        val (present, audio) = SessionMonitor.readSessionMetrics(log, null)
        assertEquals("lastLoggedPresent=169 | present=169 zeroCopy=140 copy=25 skip=4", present)
        assertTrue(audio.orEmpty().contains("connections=2 disconnections=2"))
        assertTrue(audio.orEmpty().contains("rate=44100 capacityFrames=256 xruns=2 acceptedFrames=330"))
        assertTrue(audio.orEmpty().contains("rate=48000 capacityFrames=128 xruns=3 acceptedFrames=999"))
        assertTrue(SessionMonitor.readSessionMetrics(log, "present=175 skip=5").first.contains("lastLoggedPresent=175"))
    }
}
