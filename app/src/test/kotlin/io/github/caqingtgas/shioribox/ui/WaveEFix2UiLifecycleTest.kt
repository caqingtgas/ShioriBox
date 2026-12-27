package io.github.caqingtgas.shioribox.ui

import io.github.caqingtgas.shioribox.core.doctor.DiagnosisSeverity
import io.github.caqingtgas.shioribox.core.doctor.DiagnosticFinding
import io.github.caqingtgas.shioribox.core.doctor.RepairActionType
import io.github.caqingtgas.shioribox.core.manifest.RuntimeCatalog
import io.github.caqingtgas.shioribox.core.model.ConfigValueSource
import io.github.caqingtgas.shioribox.core.model.LaunchTrack
import io.github.caqingtgas.shioribox.core.model.WebGameKind
import io.github.caqingtgas.shioribox.core.model.WebGameProbeResult
import io.github.caqingtgas.shioribox.data.GameEntryEntity
import io.github.caqingtgas.shioribox.data.GameWorkGroup
import io.github.caqingtgas.shioribox.runtime.FastGameCopyPhase
import io.github.caqingtgas.shioribox.runtime.FastGameStorageManager
import io.github.caqingtgas.shioribox.runtime.TouchGestureConfig
import io.github.caqingtgas.shioribox.runtime.VnSessionOutcome
import io.github.caqingtgas.shioribox.ui.game.LaunchRouteDecision
import io.github.caqingtgas.shioribox.ui.game.SessionOccupancyStage
import io.github.caqingtgas.shioribox.ui.game.SessionOccupancyTracker
import io.github.caqingtgas.shioribox.ui.game.WebVnTouchGestureFilter
import io.github.caqingtgas.shioribox.ui.game.classifyWebSessionExit
import io.github.caqingtgas.shioribox.ui.game.findRunnableWindowsExecutable
import io.github.caqingtgas.shioribox.ui.game.resolveLaunchTrackDecision
import io.github.caqingtgas.shioribox.ui.game.resolveRecordedSessionExit
import io.github.caqingtgas.shioribox.ui.game.shouldShowCrashDoctor
import io.github.caqingtgas.shioribox.ui.library.computeArtworkCacheKey
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class WaveEFix2UiLifecycleTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    // -------------------------------------------------------------------------
    // P0-1: SAF large-save export & verified release
    // -------------------------------------------------------------------------

    @Test
    fun largeSaveExportRefusesReleaseWhenUnverifiedAndPreservesZipWhenReleaseFails() = runBlocking {
        val appRoot = tempFolder.newFolder("app_root")
        val fastRoot = File(appRoot, "fast_games")
        val extDir = tempFolder.newFolder("ext_game")
        File(extDir, "Game.exe").writeBytes(ByteArray(256) { 0x4D })
        File(extDir, "script.ks").writeText("hello")

        val manager = newFastStorageManager(fastRoot)
        val imported = manager.importToFastStorage(extDir.absolutePath, sessionActiveCheck = { false }).getOrThrow()
        assertEquals(FastGameCopyPhase.READY, imported.phase)

        // Create a >32 MiB modified save inside fast copy so sync marks it as skippedLargeFiles.
        val largeSave = File(imported.fastDirPath, "save/big.sav").apply {
            parentFile?.mkdirs()
            RandomAccessFile(this, "rw").use { raf ->
                raf.setLength(FastGameStorageManager.MAX_SYNC_FILE_BYTES + 4096L)
                raf.seek(0L)
                raf.write(byteArrayOf(1, 2, 3, 4))
            }
        }
        assertTrue(largeSave.length() > FastGameStorageManager.MAX_SYNC_FILE_BYTES)
        val syncRes = manager.syncModifiedFilesBackToExternal(extDir.absolutePath).getOrThrow()
        assertEquals(listOf("save/big.sav"), syncRes.skippedLargeFiles)

        // 1) Unverified stream export (verifyStreamProvider == null): must NEVER release fast copy.
        val unverifiedOut = File(tempFolder.newFolder("saf_out_1"), "unverified.zip")
        val releaseCalled1 = AtomicBoolean(false)
        val outcome1 = executeLargeSaveExportAndRelease(
            exportLargeSaves = {
                manager.exportLargeSavesToStream(
                    externalDirPath = extDir.absolutePath,
                    outputStreamProvider = { unverifiedOut.outputStream() },
                    verifyStreamProvider = null,
                    sessionActiveCheck = { false },
                )
            },
            releaseFastCopy = { verified ->
                releaseCalled1.set(true)
                manager.releaseFastCopy(extDir.absolutePath, verified, sessionActiveCheck = { false })
            },
        )
        assertFalse("Unverified export must NOT release fast copy", outcome1.releasedFastCopy)
        assertFalse("releaseFastCopy must not be called when verified=false", releaseCalled1.get())
        assertTrue("Fast copy must remain intact on disk", File(imported.fastDirPath).isDirectory)

        // 2) Export failure: must NEVER release fast copy.
        val releaseCalled2 = AtomicBoolean(false)
        val outcome2 = executeLargeSaveExportAndRelease(
            exportLargeSaves = { Result.failure(IllegalStateException("disk full")) },
            releaseFastCopy = { verified ->
                releaseCalled2.set(true)
                manager.releaseFastCopy(extDir.absolutePath, verified, sessionActiveCheck = { false })
            },
        )
        assertFalse(outcome2.exportedAndVerified)
        assertFalse(outcome2.releasedFastCopy)
        assertFalse(releaseCalled2.get())
        assertTrue(outcome2.userMessageZh.contains("高速副本已原样保留"))

        // 3) Verified export succeeds, but releaseFastCopy fails: exported ZIP must NOT be deleted!
        val safOut = File(tempFolder.newFolder("saf_out_2"), "verified.zip")
        val outcome3 = executeLargeSaveExportAndRelease(
            exportLargeSaves = {
                manager.exportLargeSavesToStream(
                    externalDirPath = extDir.absolutePath,
                    outputStreamProvider = { safOut.outputStream() },
                    verifyStreamProvider = { safOut.inputStream() },
                    sessionActiveCheck = { false },
                )
            },
            releaseFastCopy = {
                Result.failure(IllegalStateException("storage lock busy"))
            },
        )
        assertTrue(outcome3.exportedAndVerified)
        assertFalse(outcome3.releasedFastCopy)
        assertTrue("Verified SAF ZIP must remain intact when release fails", safOut.isFile && safOut.length() > 0L)
        assertTrue(outcome3.userMessageZh.contains("导出文件已保留"))
        assertTrue(File(imported.fastDirPath).isDirectory)

        // 4) Verified export succeeds AND releaseFastCopy succeeds: fast copy released & ZIP intact.
        val safOutFinal = File(tempFolder.newFolder("saf_out_3"), "verified_final.zip")
        val outcome4 = executeLargeSaveExportAndRelease(
            exportLargeSaves = {
                manager.exportLargeSavesToStream(
                    externalDirPath = extDir.absolutePath,
                    outputStreamProvider = { safOutFinal.outputStream() },
                    verifyStreamProvider = { safOutFinal.inputStream() },
                    sessionActiveCheck = { false },
                )
            },
            releaseFastCopy = { verified ->
                manager.releaseFastCopy(extDir.absolutePath, verified, sessionActiveCheck = { false })
            },
        )
        assertTrue(outcome4.exportedAndVerified)
        assertTrue(outcome4.releasedFastCopy)
        assertTrue(safOutFinal.isFile && safOutFinal.length() > 0L)
        assertFalse("Fast copy should be deleted after verified release", File(imported.fastDirPath).exists())
    }

    // -------------------------------------------------------------------------
    // P0-2: D7 unpair persistence failure feedback
    // -------------------------------------------------------------------------

    @Test
    fun telemetryUnpairFailureNeverReportsSuccessAndPromptsRetry() = runBlocking {
        val failure = executeTelemetryUnpair {
            throw IllegalStateException("无法保存诊断配对设置，本次运行已暂停回传，请检查可用空间后重试")
        }
        assertFalse(failure.succeeded)
        assertTrue(
            "Failure feedback must clearly tell user unpair is incomplete: ${failure.messageZh}",
            failure.messageZh.contains("解绑未完成，请释放空间后重试"),
        )
        assertFalse(
            "Failure feedback must NEVER report credentials cleared: ${failure.messageZh}",
            failure.messageZh.contains("已解除远程诊断配对并清除本地凭据"),
        )

        val okEmpty = executeTelemetryUnpair { 0 }
        assertTrue(okEmpty.succeeded)
        assertEquals("已解除远程诊断配对并清除本地凭据", okEmpty.messageZh)

        val okCleared = executeTelemetryUnpair { 4 }
        assertTrue(okCleared.succeeded)
        assertTrue(okCleared.messageZh.contains("清空 4 份待传包"))
    }

    // -------------------------------------------------------------------------
    // P0-3: Settings diagnostic export work target resolution
    // -------------------------------------------------------------------------

    @Test
    fun diagnosticExportTargetPrioritizesExplicitThenLibraryElseNullFallback() {
        val g1 = sampleEntity(id = "g1", exe = "game1.exe")
        val g2 = sampleEntity(id = "g2", exe = "game2.exe")

        assertEquals(g2, resolveDiagnosticExportTarget("g2", g1, listOf(g1, g2)))
        assertEquals(g1, resolveDiagnosticExportTarget("deleted-id", g1, listOf(g1, g2)))
        assertEquals(g1, resolveDiagnosticExportTarget(null, g1, listOf(g1, g2)))
        assertNull(resolveDiagnosticExportTarget(null, null, listOf(g1, g2)))
    }

    // -------------------------------------------------------------------------
    // P1-1: Launch track routing & real runnable .exe discovery
    // -------------------------------------------------------------------------

    @Test
    fun launchTrackRoutingRespectsSourceAndReprobesAutoAndManualWebView() {
        val autoWebExe = sampleEntity(
            id = "auto-web-exe",
            exe = "Game.exe",
            launchTrack = LaunchTrack.NATIVE_WEBVIEW.name,
            launchTrackSource = ConfigValueSource.AUTO.name,
        )
        val probeWebOk = WebGameProbeResult(kind = WebGameKind.TYRANO, canRunInNativeWebView = true, entryRelativePath = "index.html")
        val probeWebBlocked = WebGameProbeResult(
            kind = WebGameKind.NONE,
            canRunInNativeWebView = false,
            requiresWindowsFallback = true,
            fallbackReasonZh = "检测到原生 .node 扩展",
        )

        // AUTO re-probes: web blocked -> falls back to Windows with notice
        val autoFallback = resolveLaunchTrackDecision(autoWebExe, probeWebBlocked)
        assertTrue(autoFallback is LaunchRouteDecision.UseWindowsWine)
        assertTrue((autoFallback as LaunchRouteDecision.UseWindowsWine).fallbackNoticeZh.orEmpty().contains(".node"))

        // AUTO stored as WINDOWS_WINE, fresh probe web ok -> chooses WebView
        val autoWinExe = autoWebExe.copy(launchTrack = LaunchTrack.WINDOWS_WINE.name)
        assertEquals(LaunchRouteDecision.UseWebView, resolveLaunchTrackDecision(autoWinExe, probeWebOk))

        // MANUAL WINDOWS_WINE ignores web probe and runs Windows
        val manualWin = autoWebExe.copy(
            launchTrack = LaunchTrack.WINDOWS_WINE.name,
            launchTrackSource = ConfigValueSource.MANUAL.name,
        )
        assertEquals(LaunchRouteDecision.UseWindowsWine(), resolveLaunchTrackDecision(manualWin, probeWebOk))

        // MANUAL NATIVE_WEBVIEW only runs WebView while probe confirms runnable
        val manualWebExe = autoWebExe.copy(
            launchTrack = LaunchTrack.NATIVE_WEBVIEW.name,
            launchTrackSource = ConfigValueSource.MANUAL.name,
        )
        assertEquals(LaunchRouteDecision.UseWebView, resolveLaunchTrackDecision(manualWebExe, probeWebOk))
        val manualWebFallback = resolveLaunchTrackDecision(manualWebExe, probeWebBlocked)
        assertTrue(manualWebFallback is LaunchRouteDecision.UseWindowsWine)
        assertTrue((manualWebFallback as LaunchRouteDecision.UseWindowsWine).fallbackNoticeZh.orEmpty().contains("回落"))

        // Virtual index.html entry with failed probe -> cleanly Blocked (never passed to VnGameActivity)
        val virtualWeb = sampleEntity(
            id = "virt-web",
            exe = "index.html",
            launchTrack = LaunchTrack.NATIVE_WEBVIEW.name,
            launchTrackSource = ConfigValueSource.MANUAL.name,
        )
        assertTrue(resolveLaunchTrackDecision(virtualWeb, probeWebBlocked) is LaunchRouteDecision.Blocked)
    }

    @Test
    fun findRunnableWindowsExecutableExcludesAuxiliaryAndConfigTools() {
        val dirOnlyAux = tempFolder.newFolder("web_aux_only")
        File(dirOnlyAux, "index.html").writeText("<html></html>")
        File(dirOnlyAux, "unins000.exe").writeBytes(ByteArray(64))
        File(dirOnlyAux, "config.exe").writeBytes(ByteArray(64))
        File(dirOnlyAux, "regfix.exe").writeBytes(ByteArray(64))
        assertNull(findRunnableWindowsExecutable(dirOnlyAux))

        val dirWithMain = tempFolder.newFolder("web_with_main")
        File(dirWithMain, "index.html").writeText("<html></html>")
        File(dirWithMain, "unins000.exe").writeBytes(ByteArray(64))
        File(dirWithMain, "config.exe").writeBytes(ByteArray(64))
        val mainExe = File(dirWithMain, "NovelMain.exe").apply { writeBytes(ByteArray(64)) }
        assertEquals(mainExe.canonicalFile, findRunnableWindowsExecutable(dirWithMain)?.canonicalFile)
    }

    // -------------------------------------------------------------------------
    // P1-2: Atomic occupancy lifecycle & NonCancellable cleanup + real join
    // -------------------------------------------------------------------------

    @Test
    fun occupancyTrackerAbortsPrelaunchUnderCancellationWithoutDirtyBitAndJoinsStartedExit() = runBlocking {
        val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            // 1) Prelaunch abort runs inside NonCancellable and clears sessionDirty in real FastGameStorageManager
            val fastRoot = File(tempFolder.newFolder("occ_app"), "fast_games")
            val extDir = tempFolder.newFolder("occ_game")
            File(extDir, "Game.exe").writeBytes(ByteArray(128) { 0x4D })
            val manager = newFastStorageManager(fastRoot)
            manager.importToFastStorage(extDir.absolutePath, sessionActiveCheck = { false }).getOrThrow()

            val sid = "sess-prelaunch-cancel"
            assertTrue(manager.acquireSessionOccupancy(extDir.absolutePath, sid))
            val preTracker = SessionOccupancyTracker()
            assertTrue(preTracker.markAcquired(extDir.absolutePath, sid))
            assertEquals(SessionOccupancyStage.ACQUIRED_PRELAUNCH, preTracker.stage)

            val abortCalls = AtomicInteger(0)
            val callerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val cancellingJob = callerScope.launch {
                try {
                    delay(5_000L)
                } finally {
                    preTracker.abortIfPrelaunchAndJoin(appScope) { token ->
                        abortCalls.incrementAndGet()
                        assertTrue(manager.abortSessionOccupancy(token.dirPath, token.sessionId))
                    }
                }
            }
            delay(30L)
            cancellingJob.cancel()
            cancellingJob.join()
            callerScope.cancel()

            // Duplicate abort must be a no-op
            preTracker.abortIfPrelaunchAndJoin(appScope) { abortCalls.incrementAndGet() }
            assertEquals(1, abortCalls.get())
            assertEquals(SessionOccupancyStage.CLEANING_OR_CLEANED, preTracker.stage)
            val stateAfterAbort = manager.getStateForDir(extDir.absolutePath)
            assertFalse("Aborted prelaunch must NOT leave sessionDirty", stateAfterAbort?.sessionDirty == true)
            assertFalse(manager.isBusyForDir(extDir.absolutePath))

            // 2) Started session exit genuinely joins async sync job before returning
            val startedTracker = SessionOccupancyTracker()
            assertTrue(startedTracker.markAcquired(extDir.absolutePath, "sess-started"))
            assertTrue(startedTracker.markStarted())
            val pendingMarked = AtomicBoolean(false)
            val syncFinished = AtomicBoolean(false)
            val releaseGate = CompletableDeferred<Unit>()

            startedTracker.beginStartedExitCleanup(
                scope = appScope,
                markPendingSync = { pendingMarked.set(true) },
                syncAndReleaseAction = {
                    releaseGate.await()
                    syncFinished.set(true)
                },
            )
            assertTrue(pendingMarked.get())
            assertFalse(syncFinished.get())

            val waiterDone = AtomicBoolean(false)
            val waiter = launch {
                startedTracker.awaitCleanup()
                waiterDone.set(true)
            }
            delay(40L)
            assertFalse("awaitCleanup must wait until sync job finishes", waiterDone.get())
            releaseGate.complete(Unit)
            waiter.join()
            assertTrue(syncFinished.get())
            assertTrue(waiterDone.get())

            // 3) Cold-start exit/track-switch while ACQUIRED_PRELAUNCH waits for handover + full sync
            val coldTracker = SessionOccupancyTracker()
            assertTrue(coldTracker.markAcquired(extDir.absolutePath, "sess-cold-handover"))
            val coldWaiterDone = AtomicBoolean(false)
            val coldSyncDone = AtomicBoolean(false)
            val coldSyncGate = CompletableDeferred<Unit>()
            val coldWaiter = launch {
                coldTracker.awaitCleanup()
                coldWaiterDone.set(true)
            }
            delay(30L)
            assertFalse("awaitCleanup must wait for launch handover before releasing occupancy", coldWaiterDone.get())
            assertTrue(coldTracker.markStarted())
            coldTracker.beginStartedExitCleanup(
                scope = appScope,
                markPendingSync = {},
                syncAndReleaseAction = {
                    coldSyncGate.await()
                    coldSyncDone.set(true)
                },
            )
            coldTracker.completeLaunchHandover()
            delay(30L)
            assertFalse("awaitCleanup must continue waiting for started exit sync", coldWaiterDone.get())
            coldSyncGate.complete(Unit)
            coldWaiter.join()
            assertTrue(coldSyncDone.get())
            assertTrue(coldWaiterDone.get())
        } finally {
            appScope.cancel()
        }
    }

    // -------------------------------------------------------------------------
    // P1-5: userStopped & WebView exit classification
    // -------------------------------------------------------------------------

    @Test
    fun userStoppedNormalExitNeverRecordsAbnormalExitCodeOnBookshelf() {
        val normalStop = VnSessionOutcome(
            sessionId = "s1",
            exitCode = 143,
            durationMs = 12_000L,
            logFile = null,
            rawLogSnippet = "",
            findings = emptyList(),
            stopReason = "USER_SAFE_EXIT",
            userStopped = true,
        )
        assertEquals(0 to null, resolveRecordedSessionExit(normalStop))
        assertFalse(shouldShowCrashDoctor(normalStop))

        val finding = DiagnosticFinding(
            ruleId = "op-video-decode",
            severity = DiagnosisSeverity.HIGH,
            titleZh = "片头动画解码异常",
            explanationZh = "detail",
            actionLabelZh = "开启视频安全模式",
            actionType = RepairActionType.ENABLE_VIDEO_SAFE_MODE,
            matchedEvidence = "quartz.dll",
        )
        val realCrash = VnSessionOutcome(
            sessionId = "s2",
            exitCode = 139,
            durationMs = 4_000L,
            logFile = null,
            rawLogSnippet = "crash",
            findings = listOf(finding),
            stopReason = "PROCESS_EXITED",
            userStopped = false,
        )
        assertEquals(139 to "片头动画解码异常", resolveRecordedSessionExit(realCrash))
        assertTrue(shouldShowCrashDoctor(realCrash))
    }

    @Test
    fun registryHelperNormalizesOnlyCleanCompletionForTheBookshelf() {
        val outcome = VnSessionOutcome("tool", 137, 1_000L, null, "", emptyList())
        for (exit in listOf(0, 1, 137)) {
            val run = outcome.copy(exitCode = exit)
            assertEquals(0 to null, resolveRecordedSessionExit(run, isRegistryHelper = true))
            assertEquals(exit to null, resolveRecordedSessionExit(run))
            assertEquals(exit, run.exitCode)
            assertFalse(shouldShowCrashDoctor(run))
        }
        val fatal = DiagnosticFinding("early-exit", DiagnosisSeverity.INFO, "异常退出", "detail", "导出诊断包",
            RepairActionType.EXPORT_DIAGNOSTIC_BUNDLE, "Unhandled exception")
        val crashed = outcome.copy(findings = listOf(fatal))
        assertEquals(137 to fatal.titleZh, resolveRecordedSessionExit(crashed, isRegistryHelper = true))
        assertTrue(shouldShowCrashDoctor(crashed))
        val unconfirmed = outcome.copy(exitCode = -1)
        assertEquals(-1 to null, resolveRecordedSessionExit(unconfirmed, isRegistryHelper = true))
        assertEquals(-1 to null, resolveRecordedSessionExit(unconfirmed.copy(userStopped = true), isRegistryHelper = true))
        val stopped = outcome.copy(exitCode = 143, userStopped = true)
        assertEquals(0 to null, resolveRecordedSessionExit(stopped, isRegistryHelper = true))
    }

    @Test
    fun webSessionExitClassificationDistinguishesNormalFromFailures() {
        val normal = classifyWebSessionExit(
            loadFailureCode = null,
            runtimeFailureMessage = null,
            fatalScriptError = null,
            pageLoadedOnce = true,
            userRequestedExit = true,
            switchTrackExit = false,
        )
        assertEquals(0, normal.exitCode)
        assertTrue(normal.userStopped)
        assertNull(normal.diagnosisTitle)

        val loadFail = classifyWebSessionExit(
            loadFailureCode = 404,
            runtimeFailureMessage = "资源缺失",
            fatalScriptError = null,
            pageLoadedOnce = false,
            userRequestedExit = true,
            switchTrackExit = false,
        )
        assertEquals(404, loadFail.exitCode)
        assertFalse(loadFail.userStopped)
        assertEquals("资源缺失", loadFail.diagnosisTitle)

        val scriptFail = classifyWebSessionExit(
            loadFailureCode = null,
            runtimeFailureMessage = null,
            fatalScriptError = "ReferenceError: Tyranoscript is not defined",
            pageLoadedOnce = false,
            userRequestedExit = true,
            switchTrackExit = false,
        )
        assertEquals(2, scriptFail.exitCode)
        assertFalse(scriptFail.userStopped)

        val scriptFailAfterLoad = classifyWebSessionExit(
            loadFailureCode = null,
            runtimeFailureMessage = null,
            fatalScriptError = "ReferenceError: Tyranoscript is not defined",
            pageLoadedOnce = true,
            userRequestedExit = true,
            switchTrackExit = false,
        )
        assertEquals(2, scriptFailAfterLoad.exitCode)
        assertFalse(scriptFailAfterLoad.userStopped)
        assertEquals("WEB_SCRIPT_ERROR", scriptFailAfterLoad.stopReason)

        val benignConsoleAfterLoad = classifyWebSessionExit(
            loadFailureCode = null,
            runtimeFailureMessage = null,
            fatalScriptError = "Minor audio deprecation warning",
            pageLoadedOnce = true,
            userRequestedExit = true,
            switchTrackExit = false,
        )
        assertEquals(0, benignConsoleAfterLoad.exitCode)
        assertTrue(benignConsoleAfterLoad.userStopped)
    }

    // -------------------------------------------------------------------------
    // P1-6: WebView touch gesture filter
    // -------------------------------------------------------------------------

    @Test
    fun webViewTouchGestureFilterHandlesDebounceDragTwoFingerMenuAndScroll() {
        val filter = WebVnTouchGestureFilter(density = 2f)
        filter.updateConfig(
            TouchGestureConfig(
                twoFingerTapRightClick = true,
                twoFingerVerticalScroll = true,
                tapDebounceMs = 140L,
                enableSliderDrag = true,
            ),
        )

        // 1) Normal single tap forwarded; rapid second tap within 140ms debounced; third tap after 140ms forwarded
        assertEquals(WebVnTouchGestureFilter.Action.ForwardToWebView, filter.onDown(100f, 100f, 1_000L))
        assertEquals(WebVnTouchGestureFilter.Action.ForwardToWebView, filter.onUp(100f, 100f, 1_050L))

        assertEquals(WebVnTouchGestureFilter.Action.ConsumeOnly, filter.onDown(100f, 100f, 1_120L))
        assertEquals(WebVnTouchGestureFilter.Action.ConsumeOnly, filter.onUp(100f, 100f, 1_150L))

        assertEquals(WebVnTouchGestureFilter.Action.ForwardToWebView, filter.onDown(100f, 100f, 1_250L))
        assertEquals(WebVnTouchGestureFilter.Action.ForwardToWebView, filter.onUp(100f, 100f, 1_290L))

        // Editable HTML input active bypasses tap debounce
        assertEquals(
            WebVnTouchGestureFilter.Action.ForwardToWebView,
            filter.onDown(100f, 100f, 1_310L, editableInputActive = true),
        )
        assertEquals(WebVnTouchGestureFilter.Action.ForwardToWebView, filter.onUp(100f, 100f, 1_330L))

        // 2) Single-finger slider drag passes straight through to WebView
        assertEquals(WebVnTouchGestureFilter.Action.ForwardToWebView, filter.onDown(100f, 100f, 2_000L))
        assertEquals(WebVnTouchGestureFilter.Action.ForwardToWebView, filter.onMoveSingle(180f, 100f))
        assertEquals(WebVnTouchGestureFilter.Action.ForwardToWebView, filter.onUp(220f, 100f, 2_200L))

        // 3) Two-finger tap cancels single touch in WebView and triggers contextmenu/Escape
        assertEquals(WebVnTouchGestureFilter.Action.ForwardToWebView, filter.onDown(200f, 200f, 3_000L))
        assertEquals(WebVnTouchGestureFilter.Action.CancelWebViewAndConsume, filter.onPointerDown(2, 220f, 220f))
        assertEquals(WebVnTouchGestureFilter.Action.ConsumeOnly, filter.onPointerUp(2))
        val menuAction = filter.onUp(200f, 200f, 3_120L)
        assertTrue(menuAction is WebVnTouchGestureFilter.Action.TriggerContextMenuOrEscape)

        // 4) Two-finger vertical swipe triggers wheel scroll and suppresses right-click
        assertEquals(WebVnTouchGestureFilter.Action.ForwardToWebView, filter.onDown(200f, 300f, 4_000L))
        assertEquals(WebVnTouchGestureFilter.Action.CancelWebViewAndConsume, filter.onPointerDown(2, 220f, 300f))
        val scrollUpActions = filter.onMoveTwoFinger(220f, 300f - filter.scrollStepPx * 2.2f)
        assertEquals(2, scrollUpActions.count { it is WebVnTouchGestureFilter.Action.TriggerWheelScroll && it.scrollUp })
        assertEquals(WebVnTouchGestureFilter.Action.ConsumeOnly, filter.onUp(200f, 180f, 4_180L))

        // 5) Three-finger screenshot gesture triggers neither menu nor scroll
        assertEquals(WebVnTouchGestureFilter.Action.ForwardToWebView, filter.onDown(200f, 200f, 5_000L))
        filter.onPointerDown(2, 210f, 210f)
        filter.onPointerDown(3, 220f, 220f)
        assertEquals(WebVnTouchGestureFilter.Action.ConsumeOnly, filter.onUp(200f, 200f, 5_100L))

        // Verify JS fallback dispatches contextmenu and single Escape only if not canceled
        val js = WebVnTouchGestureFilter.buildContextMenuOrEscapeJs(200f, 100f, 2f)
        assertTrue(js.contains("new MouseEvent('contextmenu'"))
        assertTrue(js.contains("if (notCanceled)"))
        assertTrue(js.contains("key: 'Escape'"))
    }

    // -------------------------------------------------------------------------
    // P1-8 & P2: outdatedIds specs, download generation gate, cover cache key
    // -------------------------------------------------------------------------

    @Test
    fun runtimeUpgradeIncludesOutdatedIdsAndExcludesDirectX9() {
        val catalog = RuntimeCatalog.defaultComponents()
        val missingBase = catalog.filter { it.id == "bionic-imagefs" }
        val outdated = setOf("vulkan-wrapper", "turnip", "directx9-jun2010")

        val combined = computeInstallAndUpgradeSpecs(catalog, missingBase, outdated)
        val combinedIds = combined.map { it.id }
        assertTrue("bionic-imagefs" in combinedIds)
        assertTrue("vulkan-wrapper" in combinedIds)
        assertTrue("turnip" in combinedIds)
        assertFalse("directx9-jun2010" in combinedIds)

        val upgradeOnly = computeOutdatedUpgradeSpecs(catalog, setOf("vulkan-wrapper", "turnip"))
        assertEquals(listOf("vulkan-wrapper", "turnip"), upgradeOnly.map { it.id })
    }

    @Test
    fun monotonicDownloadGenerationPreventsCancelledJobFromClearingNewerSameVersionDownload() {
        val gate = MonotonicDownloadGeneration()
        val gen1 = gate.startNew()
        assertTrue(gate.isCurrent(gen1))

        gate.cancelCurrent()
        assertFalse(gate.isCurrent(gen1))

        // Immediately restart same version
        val gen2 = gate.startNew()
        assertTrue(gen2 > gen1)
        assertTrue(gate.isCurrent(gen2))

        // Late finally of gen1 must NOT clear gen2!
        assertFalse(gate.finishIfCurrent(gen1))
        assertTrue(gate.isCurrent(gen2))

        assertTrue(gate.finishIfCurrent(gen2))
        assertFalse(gate.isCurrent(gen2))
    }

    @Test
    fun coverArtworkCacheKeyInvalidatesWhenFileLastModifiedChanges() {
        val filesDir = tempFolder.newFolder("files_dir")
        val gameDir = tempFolder.newFolder("cover_game")
        val coverRel = "covers/abc123-manual.jpg"
        val coverFile = File(filesDir, coverRel).apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(32) { 1 })
            setLastModified(1_700_000_000_000L)
        }
        val entry = sampleEntity(id = "c1", dir = gameDir.absolutePath, exe = "Game.exe")
            .copy(customCoverPath = coverRel)
        val group = GameWorkGroup.groupEntries(listOf(entry)).single()

        val key1 = computeArtworkCacheKey(filesDir, group, entry)
        coverFile.writeBytes(ByteArray(32) { 2 })
        coverFile.setLastModified(1_700_000_005_000L)
        val key2 = computeArtworkCacheKey(filesDir, group, entry)

        assertNotEquals("Recapturing cover to same path must invalidate cache key", key1, key2)
    }

    private fun newFastStorageManager(fastRoot: File): FastGameStorageManager =
        FastGameStorageManager::class.java
            .getConstructor(File::class.java, Function0::class.java)
            .newInstance(fastRoot, { 16L * 1024L * 1024L * 1024L })

    private fun sampleEntity(
        id: String,
        dir: String = "/storage/emulated/0/Games/Test",
        exe: String = "Game.exe",
        launchTrack: String = LaunchTrack.WINDOWS_WINE.name,
        launchTrackSource: String = ConfigValueSource.AUTO.name,
    ): GameEntryEntity = GameEntryEntity(
        id = id,
        title = "测试作品",
        gameDirPath = dir,
        executableName = exe,
        engineId = "generic-win32",
        engineDisplayName = "Visual Novel",
        launchTrack = launchTrack,
        launchTrackSource = launchTrackSource,
        isPrimaryLaunch = true,
    )
}
