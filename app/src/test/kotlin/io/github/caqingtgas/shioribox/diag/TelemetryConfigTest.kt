package io.github.caqingtgas.shioribox.diag

import io.github.caqingtgas.shioribox.data.resolveTelemetryConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TelemetryConfigTest {

    @Test
    fun telemetryConfigValidatesHttpsUrlActiveStateAndMasksTokens() {
        val valid = TelemetryConfig(
            enabled = true,
            endpointUrl = "https://telemetry.example.test/diag",
            bearerToken = "tok_1234567890abcdef",
        )
        assertTrue(valid.isConfigured)
        assertTrue(valid.isActive)
        assertEquals("tok_****cdef", valid.maskedToken())

        val disabled = valid.copy(enabled = false)
        assertTrue(disabled.isConfigured)
        assertFalse(disabled.isActive)

        val shortToken = valid.copy(bearerToken = "short8")
        assertTrue(shortToken.isConfigured)
        assertEquals("****", shortToken.maskedToken())

        val mediumToken = valid.copy(bearerToken = "abcdefghij")
        assertEquals("ab****ij", mediumToken.maskedToken())

        val emptyToken = valid.copy(bearerToken = "")
        assertFalse(emptyToken.isConfigured)
        assertFalse(emptyToken.isActive)
        assertEquals("未设置", emptyToken.maskedToken())

        assertFalse(valid.copy(endpointUrl = "http://example.invalid/diag").isConfigured)
        assertFalse(valid.copy(endpointUrl = "https://").isConfigured)
        assertFalse(valid.copy(endpointUrl = "https://example.invalid/diag with space").isConfigured)
    }

    @Test
    fun unpairedOrMalformedStoredValuesAlwaysResolveFailClosedThreeZeros() {
        val empty = resolveTelemetryConfig(storedEnabled = true, storedUrl = "", storedToken = "")
        assertFalse(empty.enabled)
        assertFalse(empty.isConfigured)
        assertFalse(empty.isActive)
        assertEquals("", empty.endpointUrl)
        assertEquals("", empty.bearerToken)

        val httpOnly = resolveTelemetryConfig(
            storedEnabled = true,
            storedUrl = "http://example.invalid/diag",
            storedToken = "tok_valid_123456",
        )
        assertFalse(httpOnly.enabled)
        assertFalse(httpOnly.isActive)

        val pairedActive = resolveTelemetryConfig(
            storedEnabled = true,
            storedUrl = "https://telemetry.example.test/diag/",
            storedToken = "  tok_paired_123456  ",
        )
        assertTrue(pairedActive.enabled)
        assertTrue(pairedActive.isConfigured)
        assertTrue(pairedActive.isActive)
        assertEquals("https://telemetry.example.test/diag", pairedActive.endpointUrl)
        assertEquals("tok_paired_123456", pairedActive.bearerToken)

        val pairedPaused = resolveTelemetryConfig(
            storedEnabled = false,
            storedUrl = "https://telemetry.example.test/diag/",
            storedToken = "tok_paired_123456",
        )
        assertFalse(pairedPaused.enabled)
        assertTrue(pairedPaused.isConfigured)
        assertFalse(pairedPaused.isActive)
    }

    @Test
    fun phenomenonTagsMatchFrozenContractIds() {
        val ids = ReportPhenomenonTag.entries.map { it.id }
        assertEquals(
            listOf("black_screen", "freeze", "garbled_text", "no_audio", "layout_misalign", "other"),
            ids,
        )
    }

    @Test
    fun endpointOriginAndSharedValidationMatchSenderRules() {
        assertEquals("https://telemetry.example.test", endpointOrigin("https://TELEMETRY.example.test/diag/"))
        assertEquals("https://telemetry.example.test", endpointOrigin("https://telemetry.example.test:443/v1"))
        assertEquals("https://telemetry.example.test:8443", endpointOrigin("https://telemetry.example.test:8443/diag"))
        assertEquals(null, endpointOrigin("http://telemetry.example.test/diag"))

        assertEquals(null, validateEndpointUrlError(""))
        assertEquals(null, validateEndpointUrlError("https://telemetry.example.test/diag"))
        assertTrue(validateEndpointUrlError("https://telemetry.example.test/diag?foo=bar") != null)
        assertTrue(validateEndpointUrlError("https://user@telemetry.example.test/diag") != null)
        assertTrue(validateEndpointUrlError("HTTPS://telemetry.example.test/diag") != null)

        assertEquals(null, validateBearerTokenError(""))
        assertEquals(null, validateBearerTokenError("tok_abc123"))
        assertTrue(validateBearerTokenError("tok with space") != null)
    }
}
