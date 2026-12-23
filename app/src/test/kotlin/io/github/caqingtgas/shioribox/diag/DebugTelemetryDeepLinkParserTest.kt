package io.github.caqingtgas.shioribox.diag

import io.github.caqingtgas.shioribox.BuildConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DebugTelemetryDeepLinkParserTest {

    @Test
    fun parsesValidTelemetryLinkInDebugAndIgnoresInRelease() {
        val uri = "shioribox-debug://telemetry?url=https%3A%2F%2Ftelemetry.example.test%2Fdiag%2F&token=tok_abc+123_XYZ&enabled=true"
        val result = DebugTelemetryDeepLinkParser.parseUriString(uri)

        if (BuildConfig.TELEMETRY_CAPABLE) {
            assertTrue("Expected Valid, got $result", result is DeepLinkParseResult.Valid)
            val pending = (result as DeepLinkParseResult.Valid).pending
            assertEquals("https://telemetry.example.test/diag", pending.endpointUrl)
            assertEquals("tok_abc+123_XYZ", pending.bearerToken)
            assertTrue(pending.enableAfterApply)
        } else {
            assertEquals(DeepLinkParseResult.NotTelemetryLink, result)
        }
    }

    @Test
    fun supportsOptionalTokenAndFalseEnabledFlagsInDebug() {
        val uriNoToken = "shioribox-debug://telemetry?url=https://example.invalid/diag///&enabled=0"
        val res1 = DebugTelemetryDeepLinkParser.parseUriString(uriNoToken)

        val uriFalse = "shioribox-debug://telemetry?url=https://example.invalid/diag&token=&enabled=false"
        val res2 = DebugTelemetryDeepLinkParser.parseUriString(uriFalse)

        if (BuildConfig.TELEMETRY_CAPABLE) {
            val p1 = (res1 as DeepLinkParseResult.Valid).pending
            assertEquals("https://example.invalid/diag", p1.endpointUrl)
            assertNull(p1.bearerToken)
            assertFalse(p1.enableAfterApply)

            val p2 = (res2 as DeepLinkParseResult.Valid).pending
            assertEquals("https://example.invalid/diag", p2.endpointUrl)
            assertNull(p2.bearerToken)
            assertFalse(p2.enableAfterApply)
        } else {
            assertEquals(DeepLinkParseResult.NotTelemetryLink, res1)
            assertEquals(DeepLinkParseResult.NotTelemetryLink, res2)
        }
    }

    @Test
    fun rejectsInsecureMalformedAndInvalidLinksInDebug() {
        val invalidUris = listOf(
            "shioribox-debug://telemetry",
            "shioribox-debug://telemetry?token=abc123",
            "shioribox-debug://telemetry?url=http://example.invalid/diag",
            "shioribox-debug://telemetry?url=https://",
            "shioribox-debug://telemetry?url=https://example.invalid/diag%20space",
            "shioribox-debug://telemetry?url=https://example.invalid/diag%0Ainjected",
            "shioribox-debug://telemetry?url=https://example.invalid/diag&token=bad%20token",
            "shioribox-debug://telemetry?url=https://example.invalid/diag&enabled=maybe",
            "shioribox-debug://telemetry?url=https://example.invalid/%ZZ",
        )
        for (uri in invalidUris) {
            val result = DebugTelemetryDeepLinkParser.parseUriString(uri)
            if (BuildConfig.TELEMETRY_CAPABLE) {
                assertTrue("Expected Invalid for $uri, got $result", result is DeepLinkParseResult.Invalid)
            } else {
                assertEquals(DeepLinkParseResult.NotTelemetryLink, result)
            }
        }
    }

    @Test
    fun ignoresNonTelemetrySchemesAndHosts() {
        val otherUris = listOf(
            null,
            "",
            "https://example.invalid/telemetry?url=https://example.invalid/diag",
            "shioribox-debug://otherhost?url=https://example.invalid/diag",
        )
        for (uri in otherUris) {
            assertEquals(
                DeepLinkParseResult.NotTelemetryLink,
                DebugTelemetryDeepLinkParser.parseUriString(uri),
            )
        }
    }
}
