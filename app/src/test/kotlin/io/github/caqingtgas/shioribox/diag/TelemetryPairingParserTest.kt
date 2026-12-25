package io.github.caqingtgas.shioribox.diag

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TelemetryPairingParserTest {

    @Test
    fun parsesValidPairingStringWithEncodedUrlAndToken() {
        val uri = "shioribox-pair://v1?url=https%3A%2F%2Ftelemetry.example.test%2Fdiag%2F&token=tok_abc+123_XYZ&enabled=true"
        val result = TelemetryPairingParser.parse(uri)
        assertTrue("Expected Valid, got $result", result is PairingParseResult.Valid)
        val payload = (result as PairingParseResult.Valid).payload
        assertEquals("https://telemetry.example.test/diag", payload.endpointUrl)
        assertEquals("tok_abc+123_XYZ", payload.bearerToken)
        assertTrue(payload.enableAfterApply)
    }

    @Test
    fun supportsExplicitDisabledFlagAndTrailingSlashAfterV1() {
        val uri = "shioribox-pair://v1/?url=https://example.invalid/diag///&token=tok_secret_98765&enabled=0"
        val result = TelemetryPairingParser.parse(uri)
        assertTrue("Expected Valid, got $result", result is PairingParseResult.Valid)
        val payload = (result as PairingParseResult.Valid).payload
        assertEquals("https://example.invalid/diag", payload.endpointUrl)
        assertEquals("tok_secret_98765", payload.bearerToken)
        assertFalse(payload.enableAfterApply)
    }

    @Test
    fun rejectsLegacySchemesMissingTokenInsecureHttpAndMalformedInputs() {
        val invalidInputs = listOf(
            null,
            "",
            "shioribox-debug://telemetry?url=https://example.invalid/diag&token=abc123",
            "https://example.invalid/diag?token=abc123",
            "shioribox-pair://v2?url=https://example.invalid/diag&token=abc123",
            "shioribox-pair://v1/extra?url=https://example.invalid/diag&token=abc123",
            "shioribox-pair://v1",
            "shioribox-pair://v1?url=https://example.invalid/diag",
            "shioribox-pair://v1?url=https://example.invalid/diag&token=",
            "shioribox-pair://v1?token=abc123",
            "shioribox-pair://v1?url=http://example.invalid/diag&token=abc123",
            "shioribox-pair://v1?url=https://&token=abc123",
            "shioribox-pair://v1?url=https://example.invalid/diag%20space&token=abc123",
            "shioribox-pair://v1?url=https://example.invalid/diag%0Ainjected&token=abc123",
            "shioribox-pair://v1?url=https://example.invalid/diag&token=bad%20token",
            "shioribox-pair://v1?url=https://example.invalid/diag&token=abc123&enabled=maybe",
            "shioribox-pair://v1?url=https://example.invalid/%ZZ&token=abc123",
        )
        for (input in invalidInputs) {
            val result = TelemetryPairingParser.parse(input)
            assertTrue("Expected Invalid for '$input', got $result", result is PairingParseResult.Invalid)
        }
    }
}
