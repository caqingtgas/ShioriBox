package io.github.caqingtgas.shioribox.update

import io.github.caqingtgas.shioribox.core.manifest.Sha256Verifier
import io.github.caqingtgas.shioribox.core.rules.HotfixRulesBundle
import io.github.caqingtgas.shioribox.core.rules.HotfixRulesConstants
import io.github.caqingtgas.shioribox.core.rules.HotfixRulesHolder
import io.github.caqingtgas.shioribox.core.rules.HotfixRulesStore
import io.github.caqingtgas.shioribox.rules.HotfixRulesSyncer
import io.github.caqingtgas.shioribox.rules.RulesSyncOutcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.BufferedReader
import java.io.Closeable
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import java.nio.file.Files
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class AppUpdateAndRulesSyncTest {

    private val json = Json { encodeDefaults = true }
    private val tempDirs = mutableListOf<File>()

    @Before
    fun setUp() {
        HotfixRulesHolder.update(null)
    }

    @After
    fun tearDown() {
        HotfixRulesHolder.update(null)
        for (dir in tempDirs) {
            dir.deleteRecursively()
        }
        tempDirs.clear()
    }

    // -------------------------------------------------------------------------
    // 1. ReleaseManifestValidator
    // -------------------------------------------------------------------------

    @Test
    fun manifestValidator_acceptsValidUpgradeAndHandlesVersionComparison() {
        val manifest = sampleManifest(versionCode = 22)
        val raw = json.encodeToString(manifest).toByteArray(Charsets.UTF_8)

        val upgrade = ReleaseManifestValidator.parseAndValidate(
            rawBytes = raw,
            currentVersionCode = 21,
            deviceSdkInt = 35,
        )
        assertTrue(upgrade is UpdateCheckResult.UpdateAvailable)
        assertEquals(manifest, (upgrade as UpdateCheckResult.UpdateAvailable).manifest)

        val sameVersion = ReleaseManifestValidator.parseAndValidate(
            rawBytes = raw,
            currentVersionCode = 22,
            deviceSdkInt = 35,
        )
        assertEquals(UpdateCheckResult.UpToDate, sameVersion)

        val lowerVersion = ReleaseManifestValidator.parseAndValidate(
            rawBytes = raw,
            currentVersionCode = 25,
            deviceSdkInt = 35,
        )
        assertEquals(UpdateCheckResult.UpToDate, lowerVersion)
    }

    @Test
    fun manifestValidator_rejectsUntrustedUrlTraversalSizeAndMinSdk() {
        val badUrlManifest = sampleManifest(
            apkUrl = "https://evil.example.com/releases/download/v0.3.1/ShioriBox-v0.3.1.apk",
        )
        assertTrue(
            ReleaseManifestValidator.parseAndValidate(
                rawBytes = json.encodeToString(badUrlManifest).toByteArray(Charsets.UTF_8),
                currentVersionCode = 21,
                deviceSdkInt = 35,
            ) is UpdateCheckResult.Failed,
        )

        val traversalUrlManifest = sampleManifest(
            apkUrl = "${ReleaseManifestValidator.ALLOWED_APK_URL_PREFIX}v0.3.1/../../../other/repo/app.apk",
        )
        assertTrue(
            ReleaseManifestValidator.parseAndValidate(
                rawBytes = json.encodeToString(traversalUrlManifest).toByteArray(Charsets.UTF_8),
                currentVersionCode = 21,
                deviceSdkInt = 35,
            ) is UpdateCheckResult.Failed,
        )

        val whitespaceUrlManifest = sampleManifest(
            apkUrl = "${ReleaseManifestValidator.ALLOWED_APK_URL_PREFIX}v0.3.1/Shiori Box.apk",
        )
        assertTrue(
            ReleaseManifestValidator.parseAndValidate(
                rawBytes = json.encodeToString(whitespaceUrlManifest).toByteArray(Charsets.UTF_8),
                currentVersionCode = 21,
                deviceSdkInt = 35,
            ) is UpdateCheckResult.Failed,
        )

        for (badName in listOf("../evil.apk", "sub/evil.apk", "sub\\evil.apk", "..apk", "release.zip", ".apk")) {
            val badFileManifest = sampleManifest(apkFileName = badName)
            assertTrue(
                "Expected rejection for apkFileName=$badName",
                ReleaseManifestValidator.parseAndValidate(
                    rawBytes = json.encodeToString(badFileManifest).toByteArray(Charsets.UTF_8),
                    currentVersionCode = 21,
                    deviceSdkInt = 35,
                ) is UpdateCheckResult.Failed,
            )
        }

        for (badSize in listOf(0L, -10L, ReleaseManifestValidator.MAX_APK_BYTES + 1L)) {
            val badSizeManifest = sampleManifest(apkSizeBytes = badSize)
            assertTrue(
                "Expected rejection for apkSizeBytes=$badSize",
                ReleaseManifestValidator.parseAndValidate(
                    rawBytes = json.encodeToString(badSizeManifest).toByteArray(Charsets.UTF_8),
                    currentVersionCode = 21,
                    deviceSdkInt = 35,
                ) is UpdateCheckResult.Failed,
            )
        }

        val badShaManifest = sampleManifest(apkSha256 = "A".repeat(64))
        assertTrue(
            ReleaseManifestValidator.parseAndValidate(
                rawBytes = json.encodeToString(badShaManifest).toByteArray(Charsets.UTF_8),
                currentVersionCode = 21,
                deviceSdkInt = 35,
            ) is UpdateCheckResult.Failed,
        )

        val highSdkManifest = sampleManifest(minAndroidSdk = 36)
        assertTrue(
            ReleaseManifestValidator.parseAndValidate(
                rawBytes = json.encodeToString(highSdkManifest).toByteArray(Charsets.UTF_8),
                currentVersionCode = 21,
                deviceSdkInt = 35,
            ) is UpdateCheckResult.Failed,
        )

        val oversizedBytes = ByteArray(ReleaseManifestValidator.MAX_MANIFEST_BYTES + 1) { ' '.code.toByte() }
        assertTrue(
            ReleaseManifestValidator.parseAndValidate(
                rawBytes = oversizedBytes,
                currentVersionCode = 21,
                deviceSdkInt = 35,
            ) is UpdateCheckResult.Failed,
        )
    }

    @Test
    fun manifestValidator_verifiesP256SignatureAndRejectsTamperedPayload() {
        val keyPair = generateP256KeyPair()
        val pubB64 = Base64.getEncoder().encodeToString(keyPair.public.encoded)
        val raw = json.encodeToString(sampleManifest(versionCode = 23)).toByteArray(Charsets.UTF_8)
        val sig = signP256Base64(keyPair, raw)

        val valid = ReleaseManifestValidator.parseAndValidate(
            rawBytes = raw,
            currentVersionCode = 21,
            deviceSdkInt = 35,
            signatureBase64 = sig,
            publicKeySpkiBase64 = pubB64,
        )
        assertTrue(valid is UpdateCheckResult.UpdateAvailable)

        val tampered = raw.copyOf().apply { this[this.lastIndex] = ' '.code.toByte() }
        val rejected = ReleaseManifestValidator.parseAndValidate(
            rawBytes = tampered,
            currentVersionCode = 21,
            deviceSdkInt = 35,
            signatureBase64 = sig,
            publicKeySpkiBase64 = pubB64,
        )
        assertTrue(rejected is UpdateCheckResult.Failed)
    }

    // -------------------------------------------------------------------------
    // 2. AppUpdateChecker
    // -------------------------------------------------------------------------

    @Test
    fun updateChecker_usesCooldownCacheAndHandlesEtag304AndOptionalSignature(): Unit = runBlocking {
        val manifestHits = AtomicInteger(0)
        val lastIfNoneMatch = AtomicReference<String?>(null)
        val keyPair = generateP256KeyPair()
        val pubB64 = Base64.getEncoder().encodeToString(keyPair.public.encoded)
        val sigMode = AtomicReference("valid") // "404", "valid", "bad"

        LocalHttpServer { req ->
            when (req.path) {
                "/release-manifest.json" -> {
                    manifestHits.incrementAndGet()
                    lastIfNoneMatch.set(req.headers["if-none-match"])
                    if (req.headers["if-none-match"] == "\"rel-v22\"") {
                        HttpResponseSpec(
                            status = 304,
                            reason = "Not Modified",
                            headers = mapOf("ETag" to "\"rel-v22\""),
                            body = ByteArray(0),
                        )
                    } else {
                        val payload = json.encodeToString(
                            sampleManifest(
                                versionCode = 22,
                                apkUrl = "http://127.0.0.1:${req.serverPort}/downloads/ShioriBox-v0.3.1.apk",
                            ),
                        ).toByteArray(Charsets.UTF_8)
                        HttpResponseSpec(
                            status = 200,
                            headers = mapOf(
                                "Content-Type" to "application/json",
                                "ETag" to "\"rel-v22\"",
                            ),
                            body = payload,
                        )
                    }
                }

                "/release-manifest.json.sig" -> {
                    when (sigMode.get()) {
                        "valid" -> {
                            val payload = json.encodeToString(
                                sampleManifest(
                                    versionCode = 22,
                                    apkUrl = "http://127.0.0.1:${req.serverPort}/downloads/ShioriBox-v0.3.1.apk",
                                ),
                            ).toByteArray(Charsets.UTF_8)
                            HttpResponseSpec(
                                status = 200,
                                body = signP256Base64(keyPair, payload).toByteArray(Charsets.UTF_8),
                            )
                        }

                        "bad" -> HttpResponseSpec(
                            status = 200,
                            body = "INVALID_BASE64_SIGNATURE".toByteArray(Charsets.UTF_8),
                        )

                        else -> HttpResponseSpec(status = 404, reason = "Not Found")
                    }
                }

                else -> HttpResponseSpec(status = 404, reason = "Not Found")
            }
        }.use { server ->
            val metaStore = InMemoryUpdateCheckMetaStore()
            val checker = AppUpdateChecker(
                metaStore = metaStore,
                manifestUrl = "${server.baseUrl}/release-manifest.json",
                allowedApkUrlPrefix = "${server.baseUrl}/downloads/",
                client = testHttpClient(),
                cooldownMs = AppUpdateChecker.DEFAULT_COOLDOWN_MS,
                publicKeySpkiBase64 = pubB64,
            )

            val t0 = 1_700_000_000_000L
            // 1. Initial fetch stores a complete signed response.
            val first = checker.checkForUpdate(force = false, currentVersionCode = 21, deviceSdkInt = 35, nowEpochMs = t0)
            assertTrue(first is UpdateCheckResult.UpdateAvailable)
            assertEquals(1, manifestHits.get())
            assertEquals("\"rel-v22\"", metaStore.load().lastEtag)

            // 2. Within 6h cooldown -> zero network calls, returns cached UpdateAvailable
            val cached = checker.checkForUpdate(
                force = false,
                currentVersionCode = 21,
                deviceSdkInt = 35,
                nowEpochMs = t0 + 60_000L,
            )
            assertTrue(cached is UpdateCheckResult.UpdateAvailable)
            assertEquals(1, manifestHits.get())

            // Same cooldown cache when already on version 22 -> UpToDate with zero network calls
            val cachedUpToDate = checker.checkForUpdate(
                force = false,
                currentVersionCode = 22,
                deviceSdkInt = 35,
                nowEpochMs = t0 + 120_000L,
            )
            assertEquals(UpdateCheckResult.UpToDate, cachedUpToDate)
            assertEquals(1, manifestHits.get())

            // 3. Force check -> sends If-None-Match, gets 304 Not Modified, reuses cache
            val t1 = t0 + 180_000L
            val notModified = checker.checkForUpdate(
                force = true,
                currentVersionCode = 21,
                deviceSdkInt = 35,
                nowEpochMs = t1,
            )
            assertTrue(notModified is UpdateCheckResult.UpdateAvailable)
            assertEquals(2, manifestHits.get())
            assertEquals("\"rel-v22\"", lastIfNoneMatch.get())
            assertEquals(t1, metaStore.load().lastCheckEpochMs)
            val cachedMeta = metaStore.load()
            assertFalse(cachedMeta.cachedManifestSignature.isNullOrBlank())

            // 4. Fresh fetch with HTTP 200 bad .sig MUST be rejected
            sigMode.set("bad")
            metaStore.save(UpdateCheckMeta())
            val badSigResult = checker.checkForUpdate(
                force = true,
                currentVersionCode = 21,
                deviceSdkInt = 35,
                nowEpochMs = t1 + 1000L,
            )
            assertTrue(badSigResult is UpdateCheckResult.Failed)

            // 5. Fresh fetch with HTTP 200 valid .sig passes
            sigMode.set("valid")
            val validSigResult = checker.checkForUpdate(
                force = true,
                currentVersionCode = 21,
                deviceSdkInt = 35,
                nowEpochMs = t1 + 2000L,
            )
            assertTrue(validSigResult is UpdateCheckResult.UpdateAvailable)

            // A 304 must authenticate the original bytes. Even trailing whitespace changes the signature.
            metaStore.save(cachedMeta.copy(cachedManifestJson = cachedMeta.cachedManifestJson + " "))
            assertTrue(checker.checkForUpdate(true, 21, 35, t1 + 3000) is UpdateCheckResult.Failed)
            assertEquals(UpdateCheckMeta(), metaStore.load())

            // No silent fallback to the old unsigned production protocol.
            sigMode.set("404")
            assertTrue(checker.checkForUpdate(true, 21, 35, t1 + 4000) is UpdateCheckResult.Failed)
            assertEquals(UpdateCheckMeta(), metaStore.load())
            val unsignedDevelopmentChecker = AppUpdateChecker(
                metaStore = metaStore,
                manifestUrl = "${server.baseUrl}/release-manifest.json",
                allowedApkUrlPrefix = "${server.baseUrl}/downloads/",
                client = testHttpClient(),
                requireSignature = false,
            )
            assertTrue(unsignedDevelopmentChecker.checkForUpdate(true, 21, 35, t1 + 5000) is UpdateCheckResult.UpdateAvailable)
            assertEquals(UpdateCheckMeta(), metaStore.load())
        }
    }

    @Test
    fun cooldownChecksExactUtf8PayloadAndRejectsDamagedOrUnsignedCache(): Unit = runBlocking {
        val key = generateP256KeyPair()
        val manifest = json.encodeToString(sampleManifest()) + "\n"
        val valid = UpdateCheckMeta(1000L, "v1", manifest, signP256Base64(key, manifest.toByteArray()))
        val store = InMemoryUpdateCheckMetaStore(valid)
        val checker = AppUpdateChecker(
            metaStore = store,
            publicKeySpkiBase64 = Base64.getEncoder().encodeToString(key.public.encoded),
        )
        assertTrue(checker.checkForUpdate(false, 21, 35, 1001L) is UpdateCheckResult.UpdateAvailable)
        val invalidJson = "incomplete"
        for (broken in listOf(
            valid.copy(cachedManifestJson = manifest.trimEnd()),
            valid.copy(cachedManifestSignature = "invalid"),
            valid.copy(cachedManifestSignature = null),
            valid.copy(cachedManifestJson = null),
            valid.copy(cachedManifestJson = invalidJson, cachedManifestSignature = signP256Base64(key, invalidJson.toByteArray())),
        )) {
            store.save(broken)
            assertTrue(checker.checkForUpdate(false, 21, 35, 1001L) is UpdateCheckResult.Failed)
            assertEquals(UpdateCheckMeta(), store.load())
        }
    }

    @Test
    fun updateChecker_degradesGracefullyOnNetworkFailure(): Unit = runBlocking {
        // Allocate and immediately close a local port so connection is refused cleanly without external I/O.
        val closedPort = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }
        val checker = AppUpdateChecker(
            metaStore = InMemoryUpdateCheckMetaStore(),
            manifestUrl = "http://127.0.0.1:$closedPort/release-manifest.json",
            allowedApkUrlPrefix = "http://127.0.0.1:$closedPort/downloads/",
            client = testHttpClient(),
        )
        val result = checker.checkForUpdate(force = true, currentVersionCode = 21, deviceSdkInt = 35)
        assertTrue(result is UpdateCheckResult.Failed)
        assertTrue((result as UpdateCheckResult.Failed).messageZh.isNotBlank())
    }

    // -------------------------------------------------------------------------
    // 3. AppUpdateDownloader
    // -------------------------------------------------------------------------

    @Test
    fun downloader_streamsVerifiesReusesAndCleansUpPartOnMismatch(): Unit = runBlocking {
        val payload = ByteArray(192 * 1024) { idx -> (idx * 31 + 7).toByte() }
        val payloadSha = Sha256Verifier.sha256Hex(payload)
        val downloadHits = AtomicInteger(0)

        LocalHttpServer { req ->
            when (req.path) {
                "/downloads/ShioriBox-v0.3.1.apk" -> {
                    downloadHits.incrementAndGet()
                    HttpResponseSpec(
                        status = 200,
                        headers = mapOf("Content-Type" to "application/vnd.android.package-archive"),
                        body = payload,
                    )
                }

                else -> HttpResponseSpec(status = 404, reason = "Not Found")
            }
        }.use { server ->
            val cacheDir = createTempDir("update-dl")
            val downloader = AppUpdateDownloader(client = testHttpClient())
            val manifest = sampleManifest(
                apkFileName = "ShioriBox-v0.3.1.apk",
                apkUrl = "${server.baseUrl}/downloads/ShioriBox-v0.3.1.apk",
                apkSha256 = payloadSha,
                apkSizeBytes = payload.size.toLong(),
            )

            // 1. Streaming download + progress + SHA-256 verification
            val progressList = CopyOnWriteArrayList<UpdateDownloadProgress>()
            val firstResult = downloader.downloadVerifiedApk(
                cacheDir = cacheDir,
                manifest = manifest,
                allowedApkUrlPrefix = "${server.baseUrl}/downloads/",
                onProgress = { progressList.add(it) },
            )
            assertTrue("Download should succeed: ${firstResult.exceptionOrNull()}", firstResult.isSuccess)
            val apkFile = firstResult.getOrThrow()
            assertTrue(apkFile.isFile)
            assertArrayEquals(payload, apkFile.readBytes())
            assertEquals(1, downloadHits.get())
            assertTrue(progressList.isNotEmpty())
            assertEquals(100, progressList.last().percent)
            assertFalse(apkFile.parentFile!!.listFiles().orEmpty().any { it.extension == "part" })

            // 2. Reuse verified APK without hitting network again
            val reuseResult = downloader.downloadVerifiedApk(
                cacheDir = cacheDir,
                manifest = manifest,
                allowedApkUrlPrefix = "${server.baseUrl}/downloads/",
            )
            assertTrue(reuseResult.isSuccess)
            assertEquals(apkFile.absolutePath, reuseResult.getOrThrow().absolutePath)
            assertEquals(1, downloadHits.get())

            // 3. SHA-256 mismatch deletes .part and fails without leaving final .apk
            val badManifest = manifest.copy(
                apkFileName = "ShioriBox-bad.apk",
                apkSha256 = "0".repeat(64),
            )
            val badResult = downloader.downloadVerifiedApk(
                cacheDir = cacheDir,
                manifest = badManifest,
                allowedApkUrlPrefix = "${server.baseUrl}/downloads/",
            )
            assertTrue(badResult.isFailure)
            val updatesDir = File(cacheDir, AppUpdateDownloader.UPDATES_SUBDIR)
            assertFalse(updatesDir.listFiles().orEmpty().any { it.extension == "part" })
            assertFalse(File(updatesDir, "ShioriBox-bad.apk").exists())
        }
    }

    @Test
    fun downloader_cancelsPromptlyAndDeletesPartFile(): Unit = runBlocking {
        val totalSize = 512 * 1024
        val firstChunkWritten = CountDownLatch(1)
        val releaseServer = CountDownLatch(1)

        LocalStreamingHttpServer(
            onStream = { _, out ->
                val header = buildString {
                    append("HTTP/1.1 200 OK\r\n")
                    append("Content-Length: $totalSize\r\n")
                    append("Connection: close\r\n")
                    append("\r\n")
                }
                out.write(header.toByteArray(Charsets.US_ASCII))
                out.write(ByteArray(32 * 1024) { 0x42 })
                out.flush()
                firstChunkWritten.countDown()
                // Hold open until test cancels the coroutine or releases the latch.
                releaseServer.await(10, TimeUnit.SECONDS)
            },
        ).use { server ->
            val cacheDir = createTempDir("update-cancel")
            val downloader = AppUpdateDownloader(client = testHttpClient())
            val manifest = sampleManifest(
                apkFileName = "ShioriBox-cancel.apk",
                apkUrl = "${server.baseUrl}/downloads/ShioriBox-cancel.apk",
                apkSha256 = "a".repeat(64),
                apkSizeBytes = totalSize.toLong(),
            )
            val sawNonZeroProgress = CountDownLatch(1)
            val caughtCancellation = AtomicReference<Throwable?>(null)

            val job = launch(Dispatchers.IO) {
                try {
                    downloader.downloadVerifiedApk(
                        cacheDir = cacheDir,
                        manifest = manifest,
                        allowedApkUrlPrefix = "${server.baseUrl}/downloads/",
                        onProgress = { progress ->
                            if (progress.downloadedBytes > 0L) {
                                sawNonZeroProgress.countDown()
                            }
                        },
                    )
                } catch (ce: CancellationException) {
                    caughtCancellation.set(ce)
                    throw ce
                }
            }

            assertTrue("Expected server to send initial chunk", firstChunkWritten.await(5, TimeUnit.SECONDS))
            assertTrue("Expected downloader to receive initial bytes", sawNonZeroProgress.await(5, TimeUnit.SECONDS))

            val updatesDir = File(cacheDir, AppUpdateDownloader.UPDATES_SUBDIR)
            assertEquals(0, downloader.cleanupStaleUpdates(cacheDir, currentVersionCode = 21))
            assertTrue(updatesDir.listFiles().orEmpty().any { it.extension == "part" })

            val cancelStartNanos = System.nanoTime()
            job.cancelAndJoin()
            val cancelElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - cancelStartNanos)
            releaseServer.countDown()

            assertTrue("Expected prompt cancellation (< 1500ms) while server stalls, took ${cancelElapsedMs}ms", cancelElapsedMs < 1_500L)
            assertNotNull("Expected cooperative CancellationException", caughtCancellation.get())
            assertFalse(updatesDir.listFiles().orEmpty().any { it.extension == "part" })
            assertFalse(File(updatesDir, "ShioriBox-cancel.apk").exists())
        }
    }

    @Test
    fun purgeRejectedApkOnlyTouchesTheSelectedRegularFile() {
        val root = createTempDir("purge")
        val dir = File(root, AppUpdateDownloader.UPDATES_SUBDIR).apply { mkdirs() }
        val manifest = sampleManifest()
        val apk = File(dir, manifest.apkFileName).apply { writeText("broken") }
        val other = File(dir, "other.apk").apply { writeText("other") }
        val outside = File(root, "outside.apk").apply { writeText("keep") }
        val downloader = AppUpdateDownloader()
        assertFalse(downloader.purgeCachedApk(root, manifest.copy(apkFileName = "../outside.apk")))
        assertFalse(AppUpdateDownloader.purgeCachedFile(root, outside))
        assertTrue(downloader.purgeCachedApk(root, manifest))
        assertFalse(apk.exists())
        assertTrue(other.isFile)
        Files.createSymbolicLink(apk.toPath(), outside.toPath())
        assertFalse(downloader.purgeCachedApk(root, manifest))
        assertTrue(outside.isFile)
    }

    @Test
    fun downloader_cleanupStaleUpdatesRemovesPartExpiredAndObsoleteApks() {
        val cacheDir = createTempDir("update-cleanup")
        val updatesDir = File(cacheDir, AppUpdateDownloader.UPDATES_SUBDIR).apply { mkdirs() }
        val now = 1_700_000_000_000L

        val partFile = File(updatesDir, "in-progress.apk.part").apply { writeText("partial") }
        val expiredApk = File(updatesDir, "expired.apk").apply {
            writeText("old")
            setLastModified(now - AppUpdateDownloader.STALE_APK_MAX_AGE_MS - 5_000L)
        }
        val obsoleteApk = File(updatesDir, "installed-v21.apk").apply {
            writeText("v21")
            setLastModified(now - 1_000L)
        }
        val freshNewerApk = File(updatesDir, "fresh-v22.apk").apply {
            writeText("v22")
            setLastModified(now - 1_000L)
        }

        val downloader = AppUpdateDownloader()
        val deleted = downloader.cleanupStaleUpdates(
            cacheDir = cacheDir,
            currentVersionCode = 21,
            nowEpochMs = now,
            archiveVersionReader = { file ->
                when (file.name) {
                    "installed-v21.apk" -> 21
                    "fresh-v22.apk" -> 22
                    else -> null
                }
            },
        )

        assertEquals(3, deleted)
        assertFalse(partFile.exists())
        assertFalse(expiredApk.exists())
        assertFalse(obsoleteApk.exists())
        assertTrue(freshNewerApk.exists())
    }

    // -------------------------------------------------------------------------
    // 4. AppUpdateInstaller.verifyApkArchiveIdentity
    // -------------------------------------------------------------------------

    @Test
    fun installer_verifyApkArchiveIdentityEnforcesPackageVersionAndCerts() {
        val certA = "1234567890abcdef".repeat(4)
        val certAColons = certA.chunked(2).joinToString(":").uppercase(Locale.ROOT)
        val certB = "fedcba0987654321".repeat(4)

        // Matching package, higher version, matching cert + manifest cert passes
        assertEquals(
            UpdateInstallPrecheckResult.Valid,
            AppUpdateInstaller.verifyApkArchiveIdentity(
                expectedPackageName = "io.github.caqingtgas.shioribox",
                candidatePackageName = "io.github.caqingtgas.shioribox",
                currentVersionCode = 21L,
                candidateVersionCode = 22L,
                expectedCertSha256s = setOf(certA),
                candidateCertSha256s = setOf(certA.uppercase(Locale.ROOT)),
                manifestExpectedCertSha256 = certAColons,
            ),
        )

        // Package mismatch rejected
        assertTrue(
            AppUpdateInstaller.verifyApkArchiveIdentity(
                expectedPackageName = "io.github.caqingtgas.shioribox",
                candidatePackageName = "io.github.caqingtgas.shioribox.debug",
                currentVersionCode = 21L,
                candidateVersionCode = 22L,
                expectedCertSha256s = setOf(certA),
                candidateCertSha256s = setOf(certA),
            ) is UpdateInstallPrecheckResult.Rejected,
        )

        // Same version or downgrade rejected
        for (ver in listOf(21L, 20L)) {
            assertTrue(
                AppUpdateInstaller.verifyApkArchiveIdentity(
                    expectedPackageName = "io.github.caqingtgas.shioribox",
                    candidatePackageName = "io.github.caqingtgas.shioribox",
                    currentVersionCode = 21L,
                    candidateVersionCode = ver,
                    expectedCertSha256s = setOf(certA),
                    candidateCertSha256s = setOf(certA),
                ) is UpdateInstallPrecheckResult.Rejected,
            )
        }

        // Certificate fingerprint mismatch rejected
        assertTrue(
            AppUpdateInstaller.verifyApkArchiveIdentity(
                expectedPackageName = "io.github.caqingtgas.shioribox",
                candidatePackageName = "io.github.caqingtgas.shioribox",
                currentVersionCode = 21L,
                candidateVersionCode = 22L,
                expectedCertSha256s = setOf(certA),
                candidateCertSha256s = setOf(certB),
            ) is UpdateInstallPrecheckResult.Rejected,
        )

        // Manifest expected cert mismatch rejected
        assertTrue(
            AppUpdateInstaller.verifyApkArchiveIdentity(
                expectedPackageName = "io.github.caqingtgas.shioribox",
                candidatePackageName = "io.github.caqingtgas.shioribox",
                currentVersionCode = 21L,
                candidateVersionCode = 22L,
                expectedCertSha256s = setOf(certA),
                candidateCertSha256s = setOf(certA),
                manifestExpectedCertSha256 = certB,
            ) is UpdateInstallPrecheckResult.Rejected,
        )

        // Empty candidate certificates rejected
        assertTrue(
            AppUpdateInstaller.verifyApkArchiveIdentity(
                expectedPackageName = "io.github.caqingtgas.shioribox",
                candidatePackageName = "io.github.caqingtgas.shioribox",
                currentVersionCode = 21L,
                candidateVersionCode = 22L,
                expectedCertSha256s = setOf(certA),
                candidateCertSha256s = emptySet(),
            ) is UpdateInstallPrecheckResult.Rejected,
        )

        // Downloaded v22 MUST be rejected when currently selected manifest is v23
        assertTrue(
            AppUpdateInstaller.verifyApkArchiveIdentity(
                expectedPackageName = "io.github.caqingtgas.shioribox",
                candidatePackageName = "io.github.caqingtgas.shioribox",
                currentVersionCode = 21L,
                candidateVersionCode = 22L,
                expectedCertSha256s = setOf(certA),
                candidateCertSha256s = setOf(certA),
                manifestExpectedCertSha256 = certA,
                expectedVersionCode = 23L,
            ) is UpdateInstallPrecheckResult.Rejected,
        )

        // Exact match with selected manifest v23 passes
        assertEquals(
            UpdateInstallPrecheckResult.Valid,
            AppUpdateInstaller.verifyApkArchiveIdentity(
                expectedPackageName = "io.github.caqingtgas.shioribox",
                candidatePackageName = "io.github.caqingtgas.shioribox",
                currentVersionCode = 21L,
                candidateVersionCode = 23L,
                expectedCertSha256s = setOf(certA),
                candidateCertSha256s = setOf(certA),
                manifestExpectedCertSha256 = certA,
                expectedVersionCode = 23L,
            ),
        )
    }

    @Test
    fun updateTargetMatcher_rejectsStaleDownloadedV22WhenV23ManifestArrives() {
        val dir = createTempDir("update-target-match")
        val v22File = File(dir, "ShioriBox-v0.3.1.apk").apply { writeText("v22") }
        val manifest22 = sampleManifest(versionCode = 22, versionName = "0.3.1", apkSha256 = "a".repeat(64))
        val manifest23 = sampleManifest(versionCode = 23, versionName = "0.3.2", apkSha256 = "b".repeat(64))

        val downloaded22 = io.github.caqingtgas.shioribox.ui.DownloadedUpdateArtifact(
            versionCode = 22,
            tagName = "v0.3.1",
            apkSha256 = "a".repeat(64),
            apkFile = v22File,
        )

        assertTrue(io.github.caqingtgas.shioribox.ui.UpdateTargetMatcher.isMatchingDownload(manifest22, downloaded22))
        assertFalse(io.github.caqingtgas.shioribox.ui.UpdateTargetMatcher.isMatchingDownload(manifest23, downloaded22))
        assertFalse(
            io.github.caqingtgas.shioribox.ui.UpdateTargetMatcher.isMatchingDownload(
                manifest22.copy(apkSha256 = "c".repeat(64)),
                downloaded22,
            ),
        )
    }

    // -------------------------------------------------------------------------
    // 5. HotfixRulesSyncer
    // -------------------------------------------------------------------------

    @Test
    fun resetSupersedesAnInFlightSignedFetch(): Unit = runBlocking {
        val key = generateP256KeyPair()
        val raw = json.encodeToString(HotfixRulesBundle(
            schemaVersion = HotfixRulesConstants.SUPPORTED_SCHEMA_VERSION,
            rulesVersion = HotfixRulesConstants.BUILTIN_RULES_VERSION + 3L,
            minAppVersionCode = 21,
            notesZh = "测试更新",
        )).toByteArray()
        val signature = signP256Base64(key, raw).toByteArray()
        val signatureRequested = CountDownLatch(1)
        val releaseResponse = CountDownLatch(1)
        LocalHttpServer { req ->
            if (req.path.endsWith(".sig")) {
                signatureRequested.countDown()
                releaseResponse.await(5, TimeUnit.SECONDS)
                HttpResponseSpec(status = 200, body = signature)
            } else {
                HttpResponseSpec(status = 200, body = raw)
            }
        }.use { server ->
            val store = HotfixRulesStore(
                createTempDir("rules-in-flight"), appVersionCode = 21,
                publicKeySpkiBase64 = Base64.getEncoder().encodeToString(key.public.encoded),
            )
            val syncer = HotfixRulesSyncer(
                store, "${server.baseUrl}/rules", "${server.baseUrl}/rules.sig", testHttpClient(),
            )
            val job = launch(Dispatchers.IO) { syncer.syncIfDue(force = true) }
            try {
                assertTrue(signatureRequested.await(5, TimeUnit.SECONDS))
                syncer.resetToBuiltin()
                syncer.markGamePrepareHealthy()
                syncer.markBootHealthy()
            } finally {
                releaseResponse.countDown()
            }
            job.join()
            assertNull(HotfixRulesHolder.current())
            assertNull(store.loadState().activeBundle)
            assertEquals(store.loadState(), syncer.state.value)
            assertTrue(syncer.syncIfDue(force = true) is RulesSyncOutcome.Updated)
            assertEquals(store.loadState().activeBundle, HotfixRulesHolder.current())
        }
    }

    @Test
    fun rulesSyncer_fetchesApplies304RejectsTamperingQuarantinesAndResets(): Unit = runBlocking {
        val keyPair = generateP256KeyPair()
        val pubB64 = Base64.getEncoder().encodeToString(keyPair.public.encoded)
        val v2Version = HotfixRulesConstants.BUILTIN_RULES_VERSION + 1L
        val v3Version = HotfixRulesConstants.BUILTIN_RULES_VERSION + 2L

        val v2Json = json.encodeToString(
            HotfixRulesBundle(
                schemaVersion = HotfixRulesConstants.SUPPORTED_SCHEMA_VERSION,
                rulesVersion = v2Version,
                minAppVersionCode = 21,
                notesZh = "热更规则 v2",
            ),
        ).toByteArray(Charsets.UTF_8)
        val v2Sig = signP256Base64(keyPair, v2Json)

        val v3Json = json.encodeToString(
            HotfixRulesBundle(
                schemaVersion = HotfixRulesConstants.SUPPORTED_SCHEMA_VERSION,
                rulesVersion = v3Version,
                minAppVersionCode = 21,
                notesZh = "热更规则 v3",
            ),
        ).toByteArray(Charsets.UTF_8)
        val v3Sig = signP256Base64(keyPair, v3Json)

        val currentEtag = AtomicReference("\"rules-v2\"")
        val currentJson = AtomicReference(v2Json)
        val currentSig = AtomicReference(v2Sig)
        val rulesHits = AtomicInteger(0)

        LocalHttpServer { req ->
            when (req.path) {
                "/rules/v1/rules-bundle.json" -> {
                    rulesHits.incrementAndGet()
                    val etag = currentEtag.get()
                    if (req.headers["if-none-match"] == etag) {
                        HttpResponseSpec(
                            status = 304,
                            reason = "Not Modified",
                            headers = mapOf("ETag" to etag),
                        )
                    } else {
                        HttpResponseSpec(
                            status = 200,
                            headers = mapOf(
                                "Content-Type" to "application/json",
                                "ETag" to etag,
                            ),
                            body = currentJson.get(),
                        )
                    }
                }

                "/rules/v1/rules-bundle.json.sig" -> HttpResponseSpec(
                    status = 200,
                    body = currentSig.get().toByteArray(Charsets.UTF_8),
                )

                else -> HttpResponseSpec(status = 404, reason = "Not Found")
            }
        }.use { server ->
            val rulesDir = createTempDir("hotfix-rules")
            val store = HotfixRulesStore(
                rulesDir = rulesDir,
                appVersionCode = 21,
                publicKeySpkiBase64 = pubB64,
            )
            val syncer = HotfixRulesSyncer(
                store = store,
                rulesUrl = "${server.baseUrl}/rules/v1/rules-bundle.json",
                sigUrl = "${server.baseUrl}/rules/v1/rules-bundle.json.sig",
                client = testHttpClient(),
                cooldownMs = HotfixRulesSyncer.DEFAULT_COOLDOWN_MS,
            )

            // 1. Initial sync applies v2 immediately to disk and HotfixRulesHolder
            val t0 = 1_700_000_000_000L
            val firstSync = syncer.syncIfDue(force = false, nowEpochMs = t0)
            assertEquals(RulesSyncOutcome.Updated(v2Version, "热更规则 v2"), firstSync)
            assertEquals(v2Version, HotfixRulesHolder.current()?.rulesVersion)
            assertEquals(v2Version, syncer.state.value.activeBundle?.rulesVersion)
            assertEquals(1, rulesHits.get())

            // Reload from disk on a fresh syncer instance verifies persistence + HotfixRulesHolder sync
            HotfixRulesHolder.update(null)
            val reloaded = syncer.initializeFromDisk()
            assertEquals(v2Version, reloaded.activeBundle?.rulesVersion)
            assertEquals(v2Version, HotfixRulesHolder.current()?.rulesVersion)

            // 2. Cooldown skips network completely
            val cooldownSkip = syncer.syncIfDue(force = false, nowEpochMs = t0 + 30_000L)
            assertEquals(RulesSyncOutcome.UpToDate, cooldownSkip)
            assertEquals(1, rulesHits.get())

            // 3. Force sync with matching ETag returns 304 -> UpToDate
            val notModified = syncer.syncIfDue(force = true, nowEpochMs = t0 + 60_000L)
            assertEquals(RulesSyncOutcome.UpToDate, notModified)
            assertEquals(2, rulesHits.get())
            assertEquals(v2Version, HotfixRulesHolder.current()?.rulesVersion)

            // 4. Tampered JSON bytes rejected while preserving previously active v2 rules
            currentEtag.set("\"rules-v2-tampered\"")
            currentJson.set(v3Json.copyOf().apply { this[this.lastIndex] = ' '.code.toByte() })
            currentSig.set(v3Sig)
            val tamperedOutcome = syncer.syncIfDue(force = true, nowEpochMs = t0 + 120_000L)
            assertTrue(tamperedOutcome is RulesSyncOutcome.Failed)
            assertEquals(v2Version, HotfixRulesHolder.current()?.rulesVersion)
            assertEquals(v2Version, syncer.state.value.activeBundle?.rulesVersion)

            // 5. 1 prepare crash + healthy prepare resets counter;
            //    prepare crash -> cold boot home screen (markBootHealthy) -> same-content 200 refetch -> 2nd prepare crash MUST quarantine!
            assertNull(syncer.recordGamePrepareCrash())
            assertEquals(v2Version, HotfixRulesHolder.current()?.rulesVersion)
            syncer.markGamePrepareHealthy(v2Version)

            // 1st game prepare crash
            assertNull(syncer.recordGamePrepareCrash())
            assertEquals(v2Version, HotfixRulesHolder.current()?.rulesVersion)

            // Simulate cold start reaching home screen (marks APP_BOOT healthy only)
            val syncerAfterRestart = HotfixRulesSyncer(
                store = HotfixRulesStore(rulesDir, appVersionCode = 21, publicKeySpkiBase64 = pubB64),
                rulesUrl = "${server.baseUrl}/rules/v1/rules-bundle.json",
                sigUrl = "${server.baseUrl}/rules/v1/rules-bundle.json.sig",
                client = testHttpClient(),
                cooldownMs = HotfixRulesSyncer.DEFAULT_COOLDOWN_MS,
            )
            val bootState = syncerAfterRestart.initializeFromDisk()
            syncerAfterRestart.markBootHealthy(bootState.activeBundle?.rulesVersion)

            // Simulate HTTP 200 refetch of identical v2 rules (ETag changed on CDN, body identical)
            currentEtag.set("\"rules-v2-refetched\"")
            currentJson.set(v2Json)
            currentSig.set(v2Sig)
            val refetchOutcome = syncerAfterRestart.syncIfDue(force = true, nowEpochMs = t0 + 150_000L)
            assertEquals(RulesSyncOutcome.UpToDate, refetchOutcome)

            // 2nd game prepare crash MUST quarantine v2, blocklist it, and restore builtin!
            val quarantined = syncerAfterRestart.recordGamePrepareCrash()
            assertEquals(v2Version, quarantined)
            assertNull(HotfixRulesHolder.current())
            assertNull(syncerAfterRestart.state.value.activeBundle)
            assertTrue(v2Version in syncerAfterRestart.state.value.blockedVersions)
            assertEquals(v2Version, syncerAfterRestart.state.value.quarantinedVersion)

            // Higher valid version v3 recovers cleanly after v2 quarantine
            currentEtag.set("\"rules-v3\"")
            currentJson.set(v3Json)
            currentSig.set(v3Sig)
            val v3Outcome = syncerAfterRestart.syncIfDue(force = true, nowEpochMs = t0 + 180_000L)
            assertEquals(RulesSyncOutcome.Updated(v3Version, "热更规则 v3"), v3Outcome)
            assertEquals(v3Version, HotfixRulesHolder.current()?.rulesVersion)

            // 6. One-click resetToBuiltin clears active rules & HotfixRulesHolder
            val afterResetKeepBlocked = syncerAfterRestart.resetToBuiltin(clearBlockedVersions = false)
            assertNull(afterResetKeepBlocked.activeBundle)
            assertNull(HotfixRulesHolder.current())
            assertTrue(v2Version in afterResetKeepBlocked.blockedVersions)

            val afterResetClearBlocked = syncerAfterRestart.resetToBuiltin(clearBlockedVersions = true)
            assertNull(afterResetClearBlocked.activeBundle)
            assertTrue(afterResetClearBlocked.blockedVersions.isEmpty())
            assertNull(afterResetClearBlocked.quarantinedVersion)
        }
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private fun createTempDir(prefix: String): File {
        val dir = Files.createTempDirectory("shioribox-$prefix-").toFile()
        tempDirs.add(dir)
        return dir
    }

    private fun sampleManifest(
        versionCode: Int = 22,
        versionName: String = "0.3.1",
        apkFileName: String = "ShioriBox-v0.3.1-arm64.apk",
        apkUrl: String = "${ReleaseManifestValidator.ALLOWED_APK_URL_PREFIX}v0.3.1/ShioriBox-v0.3.1-arm64.apk",
        apkSha256: String = "a".repeat(64),
        apkSizeBytes: Long = 10L * 1024 * 1024,
        minAndroidSdk: Int = 26,
    ): ReleaseManifest = ReleaseManifest(
        schemaVersion = 1,
        tagName = "v$versionName",
        versionCode = versionCode,
        versionName = versionName,
        apkFileName = apkFileName,
        apkUrl = apkUrl,
        apkSha256 = apkSha256,
        apkSizeBytes = apkSizeBytes,
        minAndroidSdk = minAndroidSdk,
        releaseNotesZh = "修复与优化",
    )

    private fun testHttpClient(): OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private fun generateP256KeyPair(): KeyPair {
        val gen = KeyPairGenerator.getInstance("EC")
        gen.initialize(ECGenParameterSpec("secp256r1"))
        return gen.generateKeyPair()
    }

    private fun signP256Base64(keyPair: KeyPair, payload: ByteArray): String {
        val sig = Signature.getInstance("SHA256withECDSA")
        sig.initSign(keyPair.private)
        sig.update(payload)
        return Base64.getEncoder().encodeToString(sig.sign())
    }

    private data class ParsedHttpRequest(
        val method: String,
        val path: String,
        val headers: Map<String, String>,
        val serverPort: Int,
    )

    private data class HttpResponseSpec(
        val status: Int,
        val reason: String = "OK",
        val headers: Map<String, String> = emptyMap(),
        val body: ByteArray = ByteArray(0),
    )

    private class LocalHttpServer(
        private val handler: (ParsedHttpRequest) -> HttpResponseSpec,
    ) : Closeable {
        private val serverSocket = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
        val port: Int = serverSocket.localPort
        val baseUrl: String = "http://127.0.0.1:$port"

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
                        val reader = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.ISO_8859_1))
                        val requestLine = reader.readLine() ?: return@use
                        val parts = requestLine.split(' ')
                        if (parts.size < 2) return@use
                        val method = parts[0]
                        val path = parts[1]
                        val headers = linkedMapOf<String, String>()
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                            val sep = line.indexOf(':')
                            if (sep > 0) {
                                headers[line.substring(0, sep).trim().lowercase(Locale.ROOT)] =
                                    line.substring(sep + 1).trim()
                            }
                        }
                        val spec = handler(ParsedHttpRequest(method, path, headers, port))
                        val out = s.getOutputStream()
                        val headerText = buildString {
                            append("HTTP/1.1 ${spec.status} ${spec.reason}\r\n")
                            for ((k, v) in spec.headers) {
                                append("$k: $v\r\n")
                            }
                            if (spec.status != 304) {
                                append("Content-Length: ${spec.body.size}\r\n")
                            }
                            append("Connection: close\r\n")
                            append("\r\n")
                        }
                        out.write(headerText.toByteArray(Charsets.US_ASCII))
                        if (spec.status != 304 && spec.body.isNotEmpty()) {
                            out.write(spec.body)
                        }
                        out.flush()
                    }
                }, "test-http-conn").apply {
                    isDaemon = true
                    start()
                }
            }
        }, "test-http-accept").apply {
            isDaemon = true
            start()
        }

        override fun close() {
            closed = true
            runCatching { serverSocket.close() }
            runCatching { acceptThread.join(1000) }
        }
    }

    private class LocalStreamingHttpServer(
        private val onStream: (String, OutputStream) -> Unit,
    ) : Closeable {
        private val serverSocket = ServerSocket(0, 10, InetAddress.getLoopbackAddress())
        val port: Int = serverSocket.localPort
        val baseUrl: String = "http://127.0.0.1:$port"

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
                        val reader = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.ISO_8859_1))
                        val requestLine = reader.readLine() ?: return@use
                        val path = requestLine.split(' ').getOrNull(1) ?: "/"
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                        }
                        runCatching { onStream(path, s.getOutputStream()) }
                    }
                }, "test-stream-conn").apply {
                    isDaemon = true
                    start()
                }
            }
        }, "test-stream-accept").apply {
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
