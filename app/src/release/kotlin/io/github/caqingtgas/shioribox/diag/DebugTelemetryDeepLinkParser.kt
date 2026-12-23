package io.github.caqingtgas.shioribox.diag

import android.content.Intent

object DebugTelemetryDeepLinkParser {
    fun parse(intent: Intent?): DeepLinkParseResult = DeepLinkParseResult.NotTelemetryLink

    internal fun parseUriString(rawUri: String?): DeepLinkParseResult = DeepLinkParseResult.NotTelemetryLink
}
