package io.github.caqingtgas.shioribox.runtime.web

import io.github.caqingtgas.shioribox.core.model.WebGameProbeResult
import io.github.caqingtgas.shioribox.core.web.WebGameDetector
import java.io.Closeable
import java.io.File
import java.io.InputStream

data class WebVnLaunchConfig(
    val gameId: String,
    val workKey: String,
    val gameTitle: String,
    val gameDir: File,
    val webProbe: WebGameProbeResult,
    val saveDataDir: File,
) {
    companion object {
        /** Use the same work key for every entry point of a title, including on another device. */
        fun forWork(
            filesDir: File,
            gameId: String,
            workKey: String,
            gameTitle: String,
            gameDir: File,
            webProbe: WebGameProbeResult = WebGameDetector.probe(gameDir),
        ) = WebVnLaunchConfig(
            gameId, workKey, gameTitle, gameDir, webProbe,
            WebVnSaveBridge.saveDirectory(filesDir, workKey),
        )
    }
}

/** The consumer owns the body. WebView takes ownership when the response is intercepted. */
data class WebVnAssetResponse(
    val mimeType: String,
    val statusCode: Int,
    val headers: Map<String, String>,
    val contentLength: Long,
    val inputStream: InputStream,
) : Closeable {
    override fun close() = inputStream.close()
}

sealed interface WebVnRuntimeEvent {
    data class PageLoaded(val url: String) : WebVnRuntimeEvent
    data class LoadFailed(val statusCode: Int) : WebVnRuntimeEvent
    data class SaveFailed(val message: String) : WebVnRuntimeEvent
}
