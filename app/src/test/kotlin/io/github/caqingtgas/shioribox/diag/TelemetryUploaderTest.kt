package io.github.caqingtgas.shioribox.diag

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream

class TelemetryUploaderTest {

    @Test
    fun classifiesServerStatusCodesAndVerifiesReceiptJson() {
        val sha = "a".repeat(64)
        val ok201 = """{"ok":true,"status":"accepted","bundleId":"b1","sha256":"$sha","bytes":256}"""
        val c201 = TelemetryUploader.classifyUploadResponse(201, ok201, "b1", sha, 256L)
        assertTrue(c201 is UploadOutcome.Accepted && !c201.duplicate)

        val ok200 = """{"ok":true,"status":"duplicate","bundleId":"b1","sha256":"$sha","bytes":256}"""
        val c200 = TelemetryUploader.classifyUploadResponse(200, ok200, "b1", sha, 256L)
        assertTrue(c200 is UploadOutcome.Accepted && c200.duplicate)

        // Plain HTML 200 page from an unrelated reverse proxy MUST NOT delete the queued bundle.
        val bogusHtml200 = TelemetryUploader.classifyUploadResponse(200, "<html><body>OK</body></html>", "b1", sha, 256L)
        assertTrue(bogusHtml200 is UploadOutcome.RetryableFailure)

        // JSON 201 with mismatched bundleId or sha256 or bytes MUST NOT delete the queued bundle.
        val wrongBundle = """{"ok":true,"status":"accepted","bundleId":"other","sha256":"$sha","bytes":256}"""
        assertTrue(TelemetryUploader.classifyUploadResponse(201, wrongBundle, "b1", sha, 256L) is UploadOutcome.RetryableFailure)
        val wrongSha = """{"ok":true,"status":"accepted","bundleId":"b1","sha256":"${"b".repeat(64)}","bytes":256}"""
        assertTrue(TelemetryUploader.classifyUploadResponse(201, wrongSha, "b1", sha, 256L) is UploadOutcome.RetryableFailure)
        val wrongStatus = """{"ok":true,"status":"accepted","bundleId":"b1","sha256":"$sha","bytes":256}"""
        assertTrue(TelemetryUploader.classifyUploadResponse(200, wrongStatus, "b1", sha, 256L) is UploadOutcome.RetryableFailure)

        // Malformed nested JSON structures and missing local expectations MUST return RetryableFailure without throwing.
        val nestedMalformed = """{"ok":{},"status":[],"bundleId":123,"sha256":null,"bytes":"nan"}"""
        assertTrue(TelemetryUploader.classifyUploadResponse(201, nestedMalformed, "b1", sha, 256L) is UploadOutcome.RetryableFailure)
        assertTrue(TelemetryUploader.classifyUploadResponse(201, "[]", "b1", sha, 256L) is UploadOutcome.RetryableFailure)
        assertTrue(TelemetryUploader.classifyUploadResponse(201, ok201, "b1", "", 256L) is UploadOutcome.RetryableFailure)
        assertTrue(TelemetryUploader.classifyUploadResponse(201, ok201, "b1", sha, 0L) is UploadOutcome.RetryableFailure)

        val c400 = TelemetryUploader.classifyUploadResponse(400, """{"ok":false}""", "b1", sha, 256L)
        assertTrue(c400 is UploadOutcome.PermanentFailure)

        val c413 = TelemetryUploader.classifyUploadResponse(413, """{"ok":false}""", "b1", sha, 256L)
        assertTrue(c413 is UploadOutcome.PermanentFailure)

        for (code in listOf(401, 429, 500, 502, 503)) {
            val res = TelemetryUploader.classifyUploadResponse(code, "", "b1", sha, 256L)
            assertTrue("Expected RetryableFailure for HTTP $code", res is UploadOutcome.RetryableFailure)
        }
    }

    @Test
    fun rejectsNonHttpsEndpointBeforeNetworkCall() {
        val uploader = TelemetryUploader()
        val result = uploader.healthCheck("http://example.invalid/diag")
        assertFalse(result.reachable)
        assertEquals(null, result.httpCode)
    }

    @Test
    fun sanitizesHttpHeaderValuesAndComputesBoundedBackoff() {
        val clean = TelemetryUploader.sanitizeHeaderValue("Phone\r\nModel 測試 123")
        assertFalse(clean.contains('\r'))
        assertFalse(clean.contains('\n'))
        assertTrue(clean.all { it.code in 0x20..0x7E })

        assertEquals(5_000L, TelemetryCoordinator.computeBackoffMs(0))
        assertEquals(10_000L, TelemetryCoordinator.computeBackoffMs(1))
        assertEquals(300_000L, TelemetryCoordinator.computeBackoffMs(10))
    }

    @Test
    fun readsBoundedStreamTailSafely() {
        val data = ("prefix-".repeat(2000) + "TAIL_END_OK").toByteArray(Charsets.UTF_8)
        val tail = AppCrashTracker.readStreamTailUtf8(ByteArrayInputStream(data), maxBytes = 64)
        assertTrue(tail.contains("TAIL_END_OK"))
        assertTrue(tail.contains("earlier trace omitted"))
    }
}
