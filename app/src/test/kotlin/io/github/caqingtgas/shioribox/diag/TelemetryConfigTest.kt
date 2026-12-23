package io.github.caqingtgas.shioribox.diag

import io.github.caqingtgas.shioribox.data.resolveTelemetryConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TelemetryConfigTest {

    @Test
    fun telemetryConfigValidatesHttpsUrlAndMasksTokens() {
        val valid = TelemetryConfig(
            enabled = true,
            endpointUrl = "https://telemetry.example.test/diag",
            bearerToken = "tok_1234567890abcdef",
        )
        assertTrue(valid.isConfigured)
        assertEquals("tok_****cdef", valid.maskedToken())

        val shortToken = valid.copy(bearerToken = "short8")
        assertTrue(shortToken.isConfigured)
        assertEquals("****", shortToken.maskedToken())

        val mediumToken = valid.copy(bearerToken = "abcdefghij")
        assertEquals("ab****ij", mediumToken.maskedToken())

        val emptyToken = valid.copy(bearerToken = "")
        assertFalse(emptyToken.isConfigured)
        assertEquals("未设置", emptyToken.maskedToken())

        assertFalse(valid.copy(endpointUrl = "http://example.invalid/diag").isConfigured)
        assertFalse(valid.copy(endpointUrl = "https://").isConfigured)
        assertFalse(valid.copy(endpointUrl = "https://example.invalid/diag with space").isConfigured)
    }

    @Test
    fun releaseBuildAlwaysResolvesToDisabledEmptyConfig() {
        val resolved = resolveTelemetryConfig(
            telemetryCapable = false,
            defaultUrl = "https://telemetry.example.test/diag",
            defaultToken = "tok_1234567890abcdef",
            userOverridden = true,
            storedEnabled = true,
            storedUrl = "https://example.invalid/diag",
            storedToken = "tok_override_12345678",
        )
        assertFalse(resolved.enabled)
        assertEquals("", resolved.endpointUrl)
        assertEquals("", resolved.bearerToken)
        assertFalse(resolved.isUsingBuildDefault)
        assertFalse(resolved.isConfigured)
    }

    @Test
    fun debugBuildUsesBuildDefaultsWhenNotOverriddenAndRespectsUserOverrides() {
        val withDefault = resolveTelemetryConfig(
            telemetryCapable = true,
            defaultUrl = "https://telemetry.example.test/diag/",
            defaultToken = "tok_default_12345678",
            userOverridden = false,
            storedEnabled = false,
            storedUrl = "",
            storedToken = "",
        )
        assertTrue(withDefault.enabled)
        assertTrue(withDefault.isUsingBuildDefault)
        assertEquals("https://telemetry.example.test/diag", withDefault.endpointUrl)
        assertEquals("tok_default_12345678", withDefault.bearerToken)

        val withoutDefault = resolveTelemetryConfig(
            telemetryCapable = true,
            defaultUrl = "",
            defaultToken = "",
            userOverridden = false,
            storedEnabled = false,
            storedUrl = "",
            storedToken = "",
        )
        assertFalse(withoutDefault.enabled)
        assertFalse(withoutDefault.isUsingBuildDefault)
        assertFalse(withoutDefault.isConfigured)

        val invalidHttpDefault = resolveTelemetryConfig(
            telemetryCapable = true,
            defaultUrl = "http://example.invalid/diag",
            defaultToken = "tok_default_12345678",
            userOverridden = false,
            storedEnabled = false,
            storedUrl = "",
            storedToken = "",
        )
        assertFalse(invalidHttpDefault.enabled)
        assertFalse(invalidHttpDefault.isUsingBuildDefault)

        val userOverridden = resolveTelemetryConfig(
            telemetryCapable = true,
            defaultUrl = "https://telemetry.example.test/diag",
            defaultToken = "tok_default_12345678",
            userOverridden = true,
            storedEnabled = false,
            storedUrl = "https://example.invalid/custom/",
            storedToken = "tok_custom_98765432",
        )
        assertFalse(userOverridden.enabled)
        assertFalse(userOverridden.isUsingBuildDefault)
        assertEquals("https://example.invalid/custom", userOverridden.endpointUrl)
        assertEquals("tok_custom_98765432", userOverridden.bearerToken)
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
