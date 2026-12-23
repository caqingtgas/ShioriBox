package io.github.caqingtgas.shioribox.diag

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TelemetryQueueStoreTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun createQueuedZip(store: TelemetryQueueStore, bundleId: String, byteSize: Int): QueuedTelemetryItem {
        val zipFile = store.allocateZipFile(bundleId)
        zipFile.writeBytes(ByteArray(byteSize) { (it % 251).toByte() })
        return QueuedTelemetryItem(
            bundleId = bundleId,
            sessionId = "sess_$bundleId",
            trigger = "session_exit",
            zipFileName = zipFile.name,
            sizeBytes = byteSize.toLong(),
            sha256Hex = "a".repeat(64),
            appVersion = "0.2.9-debug",
            deviceLabel = "TestPhone ModelX",
            createdAtEpochMs = System.currentTimeMillis(),
        )
    }

    @Test
    fun evictsOldestBundlesFifoByMaxCountAndDeletesEvictedFiles() {
        val dir = tempFolder.newFolder("queue_count")
        val store = TelemetryQueueStore(queueDir = dir, maxBundles = 3, maxTotalBytes = 1024 * 1024)

        val item1 = createQueuedZip(store, "bundle_0001", 100)
        val item2 = createQueuedZip(store, "bundle_0002", 100)
        val item3 = createQueuedZip(store, "bundle_0003", 100)
        val item4 = createQueuedZip(store, "bundle_0004", 100)

        assertTrue(store.enqueue(item1))
        assertTrue(store.enqueue(item2))
        assertTrue(store.enqueue(item3))
        assertTrue(store.enqueue(item4))

        val remaining = store.peekEligible(ignoreBackoff = true)
        assertEquals(listOf("bundle_0002", "bundle_0003", "bundle_0004"), remaining.map { it.bundleId })
        assertFalse(store.resolveZipFile(item1).exists())
        assertTrue(store.resolveZipFile(item4).exists())

        val status = store.snapshotStatus()
        assertEquals(3, status.pendingCount)
        assertEquals(300L, status.pendingBytes)
    }

    @Test
    fun evictsOldestBundlesFifoByMaxTotalBytes() {
        val dir = tempFolder.newFolder("queue_bytes")
        val store = TelemetryQueueStore(queueDir = dir, maxBundles = 20, maxTotalBytes = 500L)

        val item1 = createQueuedZip(store, "bytes_0001", 220)
        val item2 = createQueuedZip(store, "bytes_0002", 220)
        val item3 = createQueuedZip(store, "bytes_0003", 220)

        assertTrue(store.enqueue(item1))
        assertTrue(store.enqueue(item2))
        assertTrue(store.enqueue(item3))

        val remaining = store.peekEligible(ignoreBackoff = true)
        assertEquals(listOf("bytes_0002", "bytes_0003"), remaining.map { it.bundleId })
        assertFalse(store.resolveZipFile(item1).exists())
        assertEquals(440L, store.snapshotStatus().pendingBytes)
    }

    @Test
    fun preventsLocalDuplicateUploadAndPersistsAcrossReload() {
        val dir = tempFolder.newFolder("queue_dedup")
        val store1 = TelemetryQueueStore(queueDir = dir, maxBundles = 20, maxUploadedHistory = 5)
        val item = createQueuedZip(store1, "dup_bundle_1", 128)
        assertTrue(store1.enqueue(item))
        // Duplicate while pending
        assertFalse(store1.enqueue(item))

        store1.markUploaded("dup_bundle_1", "已上传", nowEpochMs = 123456L)
        assertFalse(store1.resolveZipFile(item).exists())
        assertTrue(store1.isAlreadyUploaded("dup_bundle_1"))

        // Reload fresh instance from disk and verify history persists & blocks re-enqueue.
        val store2 = TelemetryQueueStore(queueDir = dir, maxBundles = 20, maxUploadedHistory = 5)
        assertTrue(store2.isAlreadyUploaded("dup_bundle_1"))
        val replay = createQueuedZip(store2, "dup_bundle_1", 128)
        assertFalse(store2.enqueue(replay))
        assertEquals(0, store2.snapshotStatus().pendingCount)
        assertEquals("已上传", store2.snapshotStatus().lastUploadStatus)
    }

    @Test
    fun supportsRetryBackoffDropAndClearAll() {
        val dir = tempFolder.newFolder("queue_retry")
        val store = TelemetryQueueStore(queueDir = dir)
        val item1 = createQueuedZip(store, "retry_0001", 100)
        val item2 = createQueuedZip(store, "retry_0002", 150)

        assertTrue(store.enqueue(item1))
        assertTrue(store.enqueue(item2))

        store.recordRetryableFailure(
            bundleId = "retry_0001",
            errorText = "HTTP 503",
            nextRetryAfterEpochMs = 10_000L,
            nowEpochMs = 5_000L,
        )
        assertEquals(listOf("retry_0002"), store.peekEligible(nowEpochMs = 6_000L).map { it.bundleId })
        assertEquals(listOf("retry_0001", "retry_0002"), store.peekEligible(nowEpochMs = 10_000L).map { it.bundleId })
        assertEquals(1, store.peekEligible(ignoreBackoff = true).first().attempts)

        store.dropUnretryable("retry_0002", "HTTP 400")
        assertFalse(store.isAlreadyUploaded("retry_0002"))
        assertFalse(store.resolveZipFile(item2).exists())

        val cleared = store.clearAll()
        assertEquals(1, cleared)
        assertEquals(0, store.snapshotStatus().pendingCount)
        assertFalse(store.resolveZipFile(item1).exists())
    }

    @Test
    fun adoptsOrphanedValidBundleZipAndFindsById() {
        val dir = tempFolder.newFolder("queue_adopt")
        val store = TelemetryQueueStore(queueDir = dir)
        val orphanZip = store.allocateZipFile("exit_orphan_01")
        val packed = IncrementalTelemetryPacker.pack(
            input = TelemetryBundleInput(
                bundleId = "exit_orphan_01",
                sessionId = "sess_orphan",
                trigger = "session_exit",
                metadataJson = """{"bundleId":"exit_orphan_01","sessionId":"sess_orphan","trigger":"session_exit","appVersionName":"0.2.9-debug","device":"TestPhone"}""",
            ),
            outputZip = orphanZip,
        )
        // Simulate process death before queue_state.json was updated: reload fresh store without enqueue().
        val recoveredStore = TelemetryQueueStore(queueDir = dir)
        val found = recoveredStore.findPendingById("exit_orphan_01")
        assertEquals("exit_orphan_01", found?.bundleId)
        assertEquals("sess_orphan", found?.sessionId)
        assertEquals(packed.sha256Hex, found?.sha256Hex)
        assertEquals(packed.sizeBytes, found?.sizeBytes)
        assertEquals(1, recoveredStore.snapshotStatus().pendingCount)
        assertEquals(0L, recoveredStore.earliestNextRetryEpochMs())
    }

    @Test
    fun realPackThenEnqueueReturnsTrueAndCrossOriginHoldPersistsAcrossReload() {
        val dir = tempFolder.newFolder("queue_real_pack_and_hold")
        val store = TelemetryQueueStore(queueDir = dir)
        val outZip = store.allocateZipFile("crash_real_01")
        val packed = IncrementalTelemetryPacker.pack(
            input = TelemetryBundleInput(
                bundleId = "crash_real_01",
                sessionId = "sess_crash_01",
                trigger = "app_crash",
                metadataJson = """{"bundleId":"crash_real_01","sessionId":"sess_crash_01","trigger":"app_crash"}""",
                crashReportText = "java.lang.RuntimeException: boom",
            ),
            outputZip = outZip,
        )
        // Normal flow: pack -> enqueue MUST return true (never self-collide with orphan adoption).
        val enqueued = store.enqueue(
            QueuedTelemetryItem(
                bundleId = packed.bundleId,
                sessionId = packed.sessionId,
                trigger = packed.trigger,
                zipFileName = packed.zipFile.name,
                sizeBytes = packed.sizeBytes,
                sha256Hex = packed.sha256Hex,
                appVersion = "0.2.9-debug",
                deviceLabel = "TestPhone",
                createdAtEpochMs = 1_000L,
            ),
        )
        assertTrue("pack -> enqueue must return true", enqueued)
        assertEquals(1, store.snapshotStatus().pendingCount)

        // Cross-origin switch holds historical bundles across restart while allowing new bundles to auto-upload.
        assertEquals(1, store.markAllPendingManualOnly())
        val reloaded = TelemetryQueueStore(queueDir = dir)
        assertTrue(reloaded.peekEligible(ignoreBackoff = true, includeManualOnly = false).isEmpty())
        assertEquals(listOf("crash_real_01"), reloaded.peekEligible(ignoreBackoff = true, includeManualOnly = true).map { it.bundleId })
        assertEquals(null, reloaded.earliestNextRetryEpochMs(includeManualOnly = false))

        // New bundle created after origin switch is eligible for automatic drain.
        val newZip = reloaded.allocateZipFile("exit_new_origin_01")
        val newPacked = IncrementalTelemetryPacker.pack(
            input = TelemetryBundleInput(
                bundleId = "exit_new_origin_01",
                sessionId = "sess_new",
                trigger = "session_exit",
                metadataJson = """{"bundleId":"exit_new_origin_01","sessionId":"sess_new","trigger":"session_exit"}""",
            ),
            outputZip = newZip,
        )
        assertTrue(
            reloaded.enqueue(
                QueuedTelemetryItem(
                    bundleId = newPacked.bundleId,
                    sessionId = newPacked.sessionId,
                    trigger = newPacked.trigger,
                    zipFileName = newPacked.zipFile.name,
                    sizeBytes = newPacked.sizeBytes,
                    sha256Hex = newPacked.sha256Hex,
                    appVersion = "0.2.9-debug",
                    deviceLabel = "TestPhone",
                    createdAtEpochMs = 2_000L,
                ),
            ),
        )
        assertEquals(listOf("exit_new_origin_01"), reloaded.peekEligible(ignoreBackoff = true, includeManualOnly = false).map { it.bundleId })
        assertEquals(
            listOf("crash_real_01", "exit_new_origin_01"),
            reloaded.peekEligible(ignoreBackoff = true, includeManualOnly = true).map { it.bundleId },
        )
    }
}
