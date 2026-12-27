package io.github.caqingtgas.shioribox.diag

import io.github.caqingtgas.shioribox.data.AppPreferences
import io.github.caqingtgas.shioribox.data.AppPreferencesV4Test
import io.github.caqingtgas.shioribox.runtime.VnSessionOutcome
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.Closeable
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class TelemetryIsolationAndSecurityTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun launchAnchorRejectsGenerationAndOriginChangesIncludingLegacyCalls() {
        val cfg = TelemetryConfig(true, "https://example.test:443/inbox", "test-value", pairingGeneration = 4L)
        val prefix = tempFolder.newFolder("prefix_a")
        val anchor = SessionTelemetryAnchor.capture(cfg, prefix)
        assertTrue(anchor.matches(cfg))
        assertEquals("https://example.test", anchor.targetOrigin)
        assertFalse(anchor.matches(cfg.copy(endpointUrl = "https://second.example.test")))
        assertFalse(anchor.matches(cfg.copy(pairingGeneration = 5L)))
        assertFalse(anchor.matches(cfg.copy(enabled = false)))
        val inactive = SessionTelemetryAnchor.capture(cfg.copy(enabled = false), prefix)
        assertFalse(inactive.matches(cfg))
        assertEquals(null, inactive.regBaseline)
        assertEquals(null, anchor.baselineFor(tempFolder.newFolder("prefix_b")))
        val baseline = checkNotNull(anchor.baselineFor(prefix))
        val legacy = SessionTelemetryAnchor.fromBaseline(
            baseline.copy(pairingGeneration = cfg.pairingGeneration, targetOrigin = anchor.targetOrigin, prefixDir = prefix),
        )
        assertTrue(checkNotNull(legacy).matches(cfg))
        assertFalse(legacy.matches(cfg.copy(pairingGeneration = 5L)))
        assertEquals(null, SessionTelemetryAnchor.fromBaseline(baseline))
    }

    @Test
    fun explicitAppStatusAllowsPausedPairingButNeverGrantsSessionConsent() {
        val config = TelemetryConfig(false, "https://example.test:443/inbox", "test-value", pairingGeneration = 7L)
        val status = SessionTelemetryAnchor.captureAppStatus(config)
        assertTrue(status.matches(config, TRIGGER_APP_STATUS))
        assertFalse(status.matches(config))
        assertFalse(status.matches(config, "manual_capsule"))
        assertFalse(status.matches(config, "session_exit"))
        assertFalse(status.matches(config, "app_crash"))
        assertFalse(status.matches(config.copy(bearerToken = ""), TRIGGER_APP_STATUS))
        assertFalse(status.matches(config.copy(pairingGeneration = 8L), TRIGGER_APP_STATUS))
        assertFalse(status.matches(config.copy(endpointUrl = "https://other.example.test"), TRIGGER_APP_STATUS))
        assertFalse(SessionTelemetryAnchor.capture(config, null).matches(config, TRIGGER_APP_STATUS))
        assertFalse(SessionTelemetryAnchor.captureAppStatus(TelemetryConfig()).matches(config, TRIGGER_APP_STATUS))
    }

    @Test
    fun pausedManualSendIsLimitedToTheRequestedStatusBundleAndPinnedPairing() = runBlocking {
        val prefs = AppPreferences(AppPreferencesV4Test.Preferences().store, AppPreferencesV4Test.Preferences().store) {}
        val config = prefs.pairTelemetry("https://example.test", "test-value", enabled = false)
        val anchor = SessionTelemetryAnchor.captureAppStatus(config)
        val store = TelemetryQueueStore(tempFolder.newFolder("queue"))
        val requests = mutableListOf<String>()
        var switchAtRequestCreation = false
        val client = OkHttpClient.Builder().eventListenerFactory {
            if (switchAtRequestCreation) prefs.pairTelemetry(config.endpointUrl, "replacement-value", enabled = false)
            EventListener.NONE
        }.addInterceptor { chain ->
            val req = chain.request()
            val id = req.header("X-Shiori-Bundle-Id")
            val sha = req.header("X-Shiori-Sha256")
            val size = checkNotNull(req.body).contentLength()
            requests += "${req.header("X-Shiori-Trigger")}:$id"
            val receipt = """{"ok":true,"status":"accepted","bundleId":"$id","sha256":"$sha","bytes":$size}"""
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).message("Created").code(201)
                .body(receipt.toResponseBody()).build()
        }.build()
        val drain = TelemetryDrain(this, prefs, store, TelemetryUploader(client))
        fun stage(id: String, trigger: String) {
            val (item, file) = packAndStage(store, id, anchor.pairingGeneration, anchor.targetOrigin, trigger)
            assertTrue(store.enqueueStaged(item, file))
        }
        stage("current_status", TRIGGER_APP_STATUS)
        stage("old_capsule", "manual_capsule")
        drain.drainAutomatically()
        drain.sendManualBundle("old_capsule", anchor)
        assertTrue(requests.isEmpty())
        assertTrue(drain.sendManualBundle("current_status", anchor).contains("已上报"))
        assertTrue(store.isAlreadyUploaded("current_status"))
        assertEquals(1, store.snapshotStatus().pendingCount)
        stage("stale_status", TRIGGER_APP_STATUS)
        switchAtRequestCreation = true
        assertTrue(runCatching { drain.sendManualBundle("stale_status", anchor) }.isFailure)
        assertEquals(config.pairingGeneration + 1, prefs.telemetryConfig.value.pairingGeneration)
        prefs.unpairTelemetry()
        assertTrue(runCatching { drain.sendManualBundle("stale_status", anchor) }.isFailure)
        assertEquals(listOf("app_status:current_status"), requests)
    }

    @Test
    fun refusalHaltsAllAutomaticRetriesAcrossRestartButPreservesExplicitRetry() {
        for (code in listOf(401, 403)) {
            val hits = AtomicInteger()
            MockDiagServer { req ->
                if (hits.incrementAndGet() == 1) {
                    MockHttpResp(code, "{}")
                } else {
                    val id = req.headers.getValue("x-shiori-bundle-id")
                    val sha = req.headers.getValue("x-shiori-sha256")
                    MockHttpResp(201, """{"ok":true,"status":"accepted","bundleId":"$id","sha256":"$sha","bytes":${req.bodyBytes}}""")
                }
            }.use { server ->
                val dir = tempFolder.newFolder("auth_$code")
                val queue = TelemetryQueueStore(dir)
                val cfg = TelemetryConfig(true, server.baseUrl, "loopback-test", pairingGeneration = 2L)
                val origin = checkNotNull(normalizedUrlOrigin(server.baseUrl))
                repeat(2) {
                    val (item, zip) = packAndStage(queue, "denied_$it", cfg.pairingGeneration, origin)
                    assertTrue(queue.enqueueStaged(item, zip))
                }
                val uploader = TelemetryUploader(allowInsecureLoopbackForTest = true)
                fun drain(store: TelemetryQueueStore, auto: Boolean) = TelemetryCoordinator.drainQueueLockedCore(
                    queueStore = store,
                    uploader = uploader,
                    readLiveConfig = { cfg },
                    ignoreBackoff = true,
                    requireAutoEnabled = auto,
                    isConfigValid = { normalizedUrlOrigin(it.endpointUrl) == origin },
                )
                drain(queue, true)
                val restarted = TelemetryQueueStore(dir)
                assertEquals(code, restarted.snapshotStatus().authenticationErrorCode)
                assertTrue(restarted.snapshotStatus().lastUploadStatus.orEmpty().contains("HTTP $code"))
                assertEquals(null, restarted.earliestNextRetryEpochMs(expectedGeneration = 2L))
                assertEquals(2, restarted.snapshotStatus().pendingCount)
                assertTrue(restarted.peekEligible(includeManualOnly = true).all { it.attempts == 0 })
                drain(restarted, true)
                assertEquals(1, hits.get())
                assertEquals(2, drain(restarted, false).uploaded)
                assertEquals(null, restarted.snapshotStatus().authenticationErrorCode)
                assertEquals(0, restarted.snapshotStatus().pendingCount)
            }
        }
    }

    @Test
    fun queueReclaimsAbandonedTemporaryZipsOnlyOnStartupOrExplicitCleanup() {
        val dir = tempFolder.newFolder()
        val leftover = File(dir, ".tmp-bundle-1.zip").apply { writeText("partial") }
        val unrelated = File(dir, ".unrelated.zip").apply { writeText("keep") }
        val store = TelemetryQueueStore(dir)
        assertFalse(leftover.exists())
        leftover.writeText("busy")
        store.snapshotStatus()
        assertTrue(leftover.exists())
        store.clearAll()
        assertFalse(leftover.exists())
        leftover.writeText("cancelled")
        store.invalidateOnUnpair(3L)
        assertFalse(leftover.exists())
        assertTrue(unrelated.isFile)
    }

    @Test
    fun exitMetadataCarriesHardwareMetricsAndIndependentLauncherCode() {
        val outcome = VnSessionOutcome(
            sessionId = "session", exitCode = 0, durationMs = 2500, logFile = null,
            rawLogSnippet = "", findings = emptyList(), launcherExitCode = 42,
            presentationMetricsSummary = "frames=120", audioMetricsSummary = "writes=80",
        )
        val meta = TelemetryCollector.outcomeMetadata(outcome)
        assertEquals("0", meta.getValue("exitCode").jsonPrimitive.content)
        assertEquals("42", meta.getValue("launcherExitCode").jsonPrimitive.content)
        assertEquals("frames=120", meta.getValue("presentationMetricsSummary").jsonPrimitive.content)
        assertEquals("writes=80", meta.getValue("audioMetricsSummary").jsonPrimitive.content)
    }

    @Test
    fun crossOriginSwitchDuringMidPackAndMidSendDeliversZeroAutoBundlesToNewEndpointWhilePreservingManualFlush() {
        val serverAReceived = CopyOnWriteArrayList<String>()
        val serverBReceived = CopyOnWriteArrayList<String>()

        MockDiagServer { req ->
            if (req.path == "/v1/upload") {
                val bundleId = req.headers["x-shiori-bundle-id"].orEmpty()
                val sha = req.headers["x-shiori-sha256"].orEmpty()
                serverAReceived.add(bundleId)
                MockHttpResp(201, """{"ok":true,"status":"accepted","bundleId":"$bundleId","sha256":"$sha","bytes":${req.bodyBytes}}""")
            } else {
                MockHttpResp(200, """{"ok":true}""")
            }
        }.use { serverA ->
            MockDiagServer { req ->
                if (req.path == "/v1/upload") {
                    val bundleId = req.headers["x-shiori-bundle-id"].orEmpty()
                    val sha = req.headers["x-shiori-sha256"].orEmpty()
                    serverBReceived.add(bundleId)
                    MockHttpResp(201, """{"ok":true,"status":"accepted","bundleId":"$bundleId","sha256":"$sha","bytes":${req.bodyBytes}}""")
                } else {
                    MockHttpResp(200, """{"ok":true}""")
                }
            }.use { serverB ->
                val queueDir = tempFolder.newFolder("p0_switch_queue")
                val store = TelemetryQueueStore(queueDir)
                val uploader = TelemetryUploader(allowInsecureLoopbackForTest = true)

                val originA = normalizedUrlOrigin(serverA.baseUrl)!!
                val originB = normalizedUrlOrigin(serverB.baseUrl)!!

                val liveConfig = AtomicReference(
                    TelemetryConfig(
                        enabled = true,
                        endpointUrl = serverA.baseUrl,
                        bearerToken = "tok_server_a_123456",
                        pairingGeneration = 1L,
                        pairedAtEpochMs = 1_000L,
                    ),
                )

                val isLoopbackConfigured: (TelemetryConfig) -> Boolean = { cfg ->
                    normalizedUrlOrigin(cfg.endpointUrl) != null && isValidBearerToken(cfg.bearerToken)
                }

                // Bundle A-queued is already enqueued under generation 1 / origin A.
                val queuedA = packAndStage(store, "bundle_a_queued", pairingGeneration = 1L, targetOrigin = originA)
                assertTrue(
                    store.enqueueStaged(queuedA.first, queuedA.second) {
                        val c = liveConfig.get()
                        c.enabled && isLoopbackConfigured(c) &&
                            c.pairingGeneration == 1L && normalizedUrlOrigin(c.endpointUrl) == originA
                    },
                )

                // Bundle A-midpack is packed under generation 1 / origin A, PAUSED before enqueueStaged.
                val midPackA = packAndStage(store, "bundle_a_midpack", pairingGeneration = 1L, targetOrigin = originA)
                assertTrue(midPackA.second.isFile)

                // Start draining A-queued, PAUSE right after peekEligible (in onBeforeItemRecheck), switch A -> B!
                val switchedOnce = AtomicBoolean(false)
                TelemetryCoordinator.drainQueueLockedCore(
                    queueStore = store,
                    uploader = uploader,
                    readLiveConfig = { liveConfig.get() },
                    ignoreBackoff = false,
                    requireAutoEnabled = true,
                    isConfigValid = isLoopbackConfigured,
                    onBeforeItemRecheck = {
                        if (switchedOnce.compareAndSet(false, true)) {
                            liveConfig.set(
                                TelemetryConfig(
                                    enabled = true,
                                    endpointUrl = serverB.baseUrl,
                                    bearerToken = "tok_server_b_654321",
                                    pairingGeneration = 2L,
                                    pairedAtEpochMs = 2_000L,
                                ),
                            )
                            store.invalidateOnEndpointSwitch(newGeneration = 2L)
                        }
                    },
                )

                // Resume late mid-pack enqueue from generation 1: MUST be rejected & temp file deleted.
                val lateEnqueued = store.enqueueStaged(midPackA.first, midPackA.second) {
                    val c = liveConfig.get()
                    c.enabled && isLoopbackConfigured(c) &&
                        c.pairingGeneration == 1L && normalizedUrlOrigin(c.endpointUrl) == originA
                }
                assertFalse("Stale mid-pack bundle from endpoint A must not enqueue after switch to B", lateEnqueued)
                assertFalse("Staged temp file must be deleted on rejection", midPackA.second.exists())

                // Another automatic drain against B must also deliver 0 bundles from A.
                TelemetryCoordinator.drainQueueLockedCore(
                    queueStore = store,
                    uploader = uploader,
                    readLiveConfig = { liveConfig.get() },
                    ignoreBackoff = true,
                    requireAutoEnabled = true,
                    isConfigValid = isLoopbackConfigured,
                )
                assertEquals(emptyList<String>(), serverBReceived.toList())
                assertEquals(emptyList<String>(), serverAReceived.toList())

                // Explicit manual flush started under A MUST stop immediately if endpoint switches to B mid-flush.
                val manualSwitched = AtomicBoolean(false)
                TelemetryCoordinator.drainQueueLockedCore(
                    queueStore = store,
                    uploader = uploader,
                    readLiveConfig = { liveConfig.get() },
                    ignoreBackoff = true,
                    requireAutoEnabled = false,
                    isConfigValid = isLoopbackConfigured,
                    pinnedManualGeneration = 1L,
                    pinnedManualOrigin = originA,
                    onBeforeItemRecheck = { manualSwitched.set(true) },
                )
                assertFalse("Manual flush pinned to gen 1/A must refuse to send when live config is gen 2/B", manualSwitched.get())
                assertEquals(emptyList<String>(), serverBReceived.toList())

                // A fresh explicit manual flush clicked AFTER switching to B DOES upload the held bundle if user chooses.
                val manualResult = TelemetryCoordinator.drainQueueLockedCore(
                    queueStore = store,
                    uploader = uploader,
                    readLiveConfig = { liveConfig.get() },
                    ignoreBackoff = true,
                    requireAutoEnabled = false,
                    isConfigValid = isLoopbackConfigured,
                    pinnedManualGeneration = 2L,
                    pinnedManualOrigin = originB,
                )
                assertEquals(1, manualResult.uploaded)
                assertEquals(listOf("bundle_a_queued"), serverBReceived.toList())
            }
        }
    }

    @Test
    fun sameOriginRepairingExcludesPriorGenerationFromAutoRetrySchedule() {
        val queueDir = tempFolder.newFolder("p0_same_origin_repair")
        val store = TelemetryQueueStore(queueDir)
        val originA = "https://diag.example.test"

        val itemGen1 = packAndStage(store, "bundle_same_origin_g1", pairingGeneration = 1L, targetOrigin = originA)
        assertTrue(store.enqueueStaged(itemGen1.first, itemGen1.second))

        // Before re-pairing: eligible for auto retry under gen 1.
        assertEquals(1, store.peekEligible(ignoreBackoff = true, includeManualOnly = false, expectedGeneration = 1L).size)
        assertEquals(0L, store.earliestNextRetryEpochMs(includeManualOnly = false, expectedGeneration = 1L))

        // Same-origin re-pairing bumps generation 1 -> 2 and calls invalidateOnEndpointSwitch(2).
        assertEquals(1, store.invalidateOnEndpointSwitch(newGeneration = 2L))
        assertTrue(store.peekEligible(ignoreBackoff = true, includeManualOnly = false, expectedGeneration = 2L).isEmpty())
        assertEquals(null, store.earliestNextRetryEpochMs(includeManualOnly = false, expectedGeneration = 2L))
        // Still accessible for explicit manual flush if desired.
        assertEquals(1, store.peekEligible(ignoreBackoff = true, includeManualOnly = true).size)
    }

    @Test
    fun unpairDuringMidPackAndMidSendLeavesZeroBundlesAcrossProcessRestart() {
        val serverReceived = CopyOnWriteArrayList<String>()
        MockDiagServer { req ->
            if (req.path == "/v1/upload") {
                val bundleId = req.headers["x-shiori-bundle-id"].orEmpty()
                val sha = req.headers["x-shiori-sha256"].orEmpty()
                serverReceived.add(bundleId)
                MockHttpResp(201, """{"ok":true,"status":"accepted","bundleId":"$bundleId","sha256":"$sha","bytes":${req.bodyBytes}}""")
            } else {
                MockHttpResp(200, """{"ok":true}""")
            }
        }.use { serverA ->
            val queueDir = tempFolder.newFolder("p0_unpair_queue")
            val store = TelemetryQueueStore(queueDir)
            val uploader = TelemetryUploader(allowInsecureLoopbackForTest = true)
            val originA = normalizedUrlOrigin(serverA.baseUrl)!!

            val liveConfig = AtomicReference(
                TelemetryConfig(
                    enabled = true,
                    endpointUrl = serverA.baseUrl,
                    bearerToken = "tok_server_a_123456",
                    pairingGeneration = 1L,
                    pairedAtEpochMs = 1_000L,
                ),
            )

            val isLoopbackConfigured: (TelemetryConfig) -> Boolean = { cfg ->
                normalizedUrlOrigin(cfg.endpointUrl) != null && isValidBearerToken(cfg.bearerToken)
            }

            // Queue bundle 1 and pause bundle 2 mid-pack.
            val queued1 = packAndStage(store, "bundle_pre_unpair_1", pairingGeneration = 1L, targetOrigin = originA)
            assertTrue(store.enqueueStaged(queued1.first, queued1.second) {
                val c = liveConfig.get()
                c.enabled && isLoopbackConfigured(c)
            })
            val midPack2 = packAndStage(store, "bundle_pre_unpair_2", pairingGeneration = 1L, targetOrigin = originA)

            // Pause mid-send of bundle 1 and unpair (generation 1 -> 2).
            val unpaired = AtomicBoolean(false)
            TelemetryCoordinator.drainQueueLockedCore(
                queueStore = store,
                uploader = uploader,
                readLiveConfig = { liveConfig.get() },
                ignoreBackoff = true,
                requireAutoEnabled = true,
                isConfigValid = isLoopbackConfigured,
                onBeforeItemRecheck = {
                    if (unpaired.compareAndSet(false, true)) {
                        liveConfig.set(TelemetryConfig(enabled = false, pairingGeneration = 2L))
                        store.invalidateOnUnpair(newGeneration = 2L)
                    }
                },
            )

            // Old pack task completes after unpair returns -> MUST fail & delete staged file.
            assertFalse(
                store.enqueueStaged(midPack2.first, midPack2.second) {
                    val c = liveConfig.get()
                    c.enabled && isLoopbackConfigured(c) && c.pairingGeneration == 1L
                },
            )
            assertFalse(midPack2.second.exists())
            assertEquals(emptyList<String>(), serverReceived.toList())
            assertEquals(0, store.snapshotStatus().pendingCount)

            // Even if a pre-unpair orphan zip (pairingGeneration=1) remained on disk, process restart MUST NOT adopt it.
            val staleOrphanZip = store.allocateZipFile("bundle_orphan_gen1")
            IncrementalTelemetryPacker.pack(
                input = TelemetryBundleInput(
                    bundleId = "bundle_orphan_gen1",
                    sessionId = "sess_orphan_1",
                    trigger = "session_exit",
                    metadataJson = """{"bundleId":"bundle_orphan_gen1","sessionId":"sess_orphan_1","trigger":"session_exit","pairingGeneration":1,"targetOrigin":"$originA"}""",
                ),
                outputZip = staleOrphanZip,
            )
            val restartedStore = TelemetryQueueStore(queueDir)
            assertEquals(0, restartedStore.snapshotStatus().pendingCount)
            assertFalse("Stale pre-unpair orphan must be cleaned on restart", staleOrphanZip.exists())
        }
    }

    @Test
    fun networkSubscriptionGateUnregistersOnPauseOrUnpairAndRegistersOnceOnReenable() {
        val activeRegistrations = AtomicInteger(0)
        val totalRegisters = AtomicInteger(0)
        val totalUnregisters = AtomicInteger(0)

        val gate = TelemetryCoordinator.NetworkSubscriptionGate(
            onRegister = {
                activeRegistrations.incrementAndGet()
                totalRegisters.incrementAndGet()
                true
            },
            onUnregister = {
                activeRegistrations.decrementAndGet()
                totalUnregisters.incrementAndGet()
            },
        )

        assertEquals(0, activeRegistrations.get())
        assertTrue(gate.ensureRegistered())
        assertEquals(1, activeRegistrations.get())
        // Idempotent duplicate enable must not double-register.
        assertFalse(gate.ensureRegistered())
        assertEquals(1, activeRegistrations.get())
        assertEquals(1, totalRegisters.get())

        // Pause / unpair unregisters cleanly to 0.
        assertTrue(gate.ensureUnregistered())
        assertEquals(0, activeRegistrations.get())
        assertEquals(1, totalUnregisters.get())
        assertFalse(gate.ensureUnregistered())
        assertEquals(0, activeRegistrations.get())

        // Re-enable registers exactly once.
        assertTrue(gate.ensureRegistered())
        assertEquals(1, activeRegistrations.get())
        assertEquals(2, totalRegisters.get())
    }

    @Test
    fun appCrashTrackerExcludesPrePairingExitEventsEvenWhenLastSeenCursorIsZero() {
        val abnormalReasons = setOf(4, 5, 6) // CRASH, CRASH_NATIVE, ANR
        val pairedAt = 10_000L
        val records = listOf(
            AppCrashTracker.HistoricalExitRecord(timestampEpochMs = 5_000L, reason = 6),
            AppCrashTracker.HistoricalExitRecord(timestampEpochMs = 10_000L, reason = 4),
            AppCrashTracker.HistoricalExitRecord(timestampEpochMs = 10_001L, reason = 4),
            AppCrashTracker.HistoricalExitRecord(timestampEpochMs = 12_000L, reason = 1), // normal exit
            AppCrashTracker.HistoricalExitRecord(timestampEpochMs = 15_000L, reason = 6),
        )

        val authorized = AppCrashTracker.filterAuthorizedAbnormalExitRecords(
            records = records,
            lastSeenExitTs = 0L,
            minAllowedTimestampMs = pairedAt,
            abnormalReasons = abnormalReasons,
        )
        assertEquals(listOf(10_001L, 15_000L), authorized.map { it.timestampEpochMs })
    }

    @Test
    fun telemetryUploaderRejectsCrossOriginRedirectOnHealthCheckAndUpload() {
        val targetUploads = AtomicInteger(0)
        MockDiagServer { req ->
            when (req.path) {
                "/v1/healthz" -> MockHttpResp(200, """{"ok":true}""")
                "/v1/upload" -> {
                    targetUploads.incrementAndGet()
                    MockHttpResp(201, """{"ok":true,"status":"accepted"}""")
                }
                else -> MockHttpResp(404, "{}")
            }
        }.use { redirectTarget ->
            MockDiagServer { req ->
                when (req.path) {
                    "/v1/healthz" -> MockHttpResp(
                        status = 302,
                        body = "",
                        headers = mapOf("Location" to "${redirectTarget.baseUrl}/v1/healthz"),
                    )
                    "/v1/upload" -> MockHttpResp(
                        status = 307,
                        body = "",
                        headers = mapOf("Location" to "${redirectTarget.baseUrl}/v1/upload"),
                    )
                    else -> MockHttpResp(404, "{}")
                }
            }.use { redirector ->
                // 1. Default client (followRedirects = false): rejects 302 healthz & 307 upload without contacting target.
                val defaultUploader = TelemetryUploader(allowInsecureLoopbackForTest = true)
                val healthDefault = defaultUploader.healthCheck(redirector.baseUrl)
                assertFalse("302 redirect must not be accepted as verified healthz", healthDefault.reachable)
                assertEquals(302, healthDefault.httpCode)

                // 2. Even if a custom client follows redirects, cross-origin final URL MUST still be rejected!
                val followingClient = OkHttpClient.Builder()
                    .connectTimeout(3, TimeUnit.SECONDS)
                    .readTimeout(3, TimeUnit.SECONDS)
                    .followRedirects(true)
                    .followSslRedirects(true)
                    .build()
                val followingUploader = TelemetryUploader(
                    httpClient = followingClient,
                    allowInsecureLoopbackForTest = true,
                )
                val healthFollowed = followingUploader.healthCheck(redirector.baseUrl)
                assertFalse("Cross-origin redirected 200 ok=true must be rejected", healthFollowed.reachable)

                // 3. Upload 307 redirect rejected without leaking Bearer token to redirectTarget.
                val dummyZip = tempFolder.newFile("dummy_bundle.zip").apply { writeBytes(ByteArray(64) { 0x50 }) }
                val dummyItem = QueuedTelemetryItem(
                    bundleId = "redir_test_1",
                    sessionId = "sess_redir",
                    trigger = "session_exit",
                    zipFileName = dummyZip.name,
                    sizeBytes = dummyZip.length(),
                    sha256Hex = "a".repeat(64),
                    appVersion = "0.3.0",
                    deviceLabel = "TestDevice",
                    createdAtEpochMs = 1_000L,
                )
                val uploadRes = defaultUploader.uploadBundle(
                    endpointUrl = redirector.baseUrl,
                    bearerToken = "tok_secret_no_leak_123",
                    item = dummyItem,
                    zipFile = dummyZip,
                )
                assertTrue(uploadRes is UploadOutcome.RetryableFailure)
                assertEquals(0, targetUploads.get())
            }
        }
    }

    private fun packAndStage(
        store: TelemetryQueueStore,
        bundleId: String,
        pairingGeneration: Long,
        targetOrigin: String,
        trigger: String = "session_exit",
    ): Pair<QueuedTelemetryItem, File> {
        val stagedFile = store.allocateStagingZipFile(bundleId, pairingGeneration)
        val packed = IncrementalTelemetryPacker.pack(
            input = TelemetryBundleInput(
                bundleId = bundleId,
                sessionId = "sess_$bundleId",
                trigger = trigger,
                metadataJson = """{"bundleId":"$bundleId","sessionId":"sess_$bundleId","trigger":"$trigger","pairingGeneration":$pairingGeneration,"targetOrigin":"$targetOrigin"}""",
            ),
            outputZip = stagedFile,
        )
        val item = QueuedTelemetryItem(
            bundleId = packed.bundleId,
            sessionId = packed.sessionId,
            trigger = packed.trigger,
            zipFileName = store.allocateZipFile(bundleId).name,
            sizeBytes = packed.sizeBytes,
            sha256Hex = packed.sha256Hex,
            appVersion = "0.3.0",
            deviceLabel = "TestDevice",
            createdAtEpochMs = System.currentTimeMillis(),
            pairingGeneration = pairingGeneration,
            targetOrigin = targetOrigin,
        )
        return item to packed.zipFile
    }

    private data class MockHttpReq(
        val path: String,
        val headers: Map<String, String>,
        val bodyBytes: Int,
    )

    private data class MockHttpResp(
        val status: Int,
        val body: String,
        val headers: Map<String, String> = emptyMap(),
    )

    private class MockDiagServer(
        private val handler: (MockHttpReq) -> MockHttpResp,
    ) : Closeable {
        private val serverSocket = ServerSocket(0, 20, InetAddress.getLoopbackAddress())
        val baseUrl: String = "http://127.0.0.1:${serverSocket.localPort}"

        @Volatile
        private var closed = false

        private val acceptThread = Thread({
            while (!closed) {
                val socket = try {
                    serverSocket.accept()
                } catch (_: SocketException) {
                    break
                } catch (_: Exception) {
                    if (closed) break else continue
                }
                Thread({
                    socket.use { s ->
                        s.soTimeout = 5000
                        val input = s.getInputStream()
                        val headerBuf = StringBuilder()
                        while (true) {
                            val b = input.read()
                            if (b < 0) return@use
                            headerBuf.append(b.toChar())
                            val len = headerBuf.length
                            if (len >= 4 &&
                                headerBuf[len - 4] == '\r' &&
                                headerBuf[len - 3] == '\n' &&
                                headerBuf[len - 2] == '\r' &&
                                headerBuf[len - 1] == '\n'
                            ) {
                                break
                            }
                        }
                        val lines = headerBuf.toString().split("\r\n").filter { it.isNotEmpty() }
                        val firstLine = lines.firstOrNull() ?: return@use
                        val path = firstLine.split(' ').getOrNull(1) ?: "/"
                        val headers = linkedMapOf<String, String>()
                        for (line in lines.drop(1)) {
                            val idx = line.indexOf(':')
                            if (idx > 0) {
                                headers[line.substring(0, idx).trim().lowercase(Locale.ROOT)] =
                                    line.substring(idx + 1).trim()
                            }
                        }
                        val contentLength = headers["content-length"]?.toIntOrNull() ?: 0
                        var remaining = contentLength
                        val sink = ByteArray(4096)
                        while (remaining > 0) {
                            val n = input.read(sink, 0, minOf(sink.size, remaining))
                            if (n <= 0) break
                            remaining -= n
                        }

                        val resp = handler(MockHttpReq(path, headers, contentLength - remaining))
                        val bodyBytes = resp.body.toByteArray(Charsets.UTF_8)
                        val reason = when (resp.status) {
                            200 -> "OK"
                            201 -> "Created"
                            302 -> "Found"
                            307 -> "Temporary Redirect"
                            else -> "Status"
                        }
                        val out = s.getOutputStream()
                        val rawHeader = buildString {
                            append("HTTP/1.1 ${resp.status} $reason\r\n")
                            append("Content-Type: application/json\r\n")
                            append("Content-Length: ${bodyBytes.size}\r\n")
                            for ((k, v) in resp.headers) {
                                append("$k: $v\r\n")
                            }
                            append("Connection: close\r\n")
                            append("\r\n")
                        }
                        out.write(rawHeader.toByteArray(Charsets.US_ASCII))
                        if (bodyBytes.isNotEmpty()) {
                            out.write(bodyBytes)
                        }
                        out.flush()
                    }
                }, "mock-diag-conn").apply {
                    isDaemon = true
                    start()
                }
            }
        }, "mock-diag-accept").apply {
            isDaemon = true
            start()
        }

        override fun close() {
            closed = true
            runCatching { serverSocket.close() }
            runCatching { acceptThread.join(1000) }
        }
    }
}
