package io.github.caqingtgas.shioribox.runtime.web

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import io.github.caqingtgas.shioribox.core.model.WebGameKind
import io.github.caqingtgas.shioribox.core.model.WebGameProbeResult
import io.github.caqingtgas.shioribox.core.web.AsarArchiveReader
import io.github.caqingtgas.shioribox.core.web.WebGameDetector
import java.io.ByteArrayInputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.SequenceInputStream
import java.net.URI
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardOpenOption.READ
import java.util.Locale

/**
 * A single title mounted at one HTTPS origin. No socket, file URL, network fallback or ASAR
 * extraction. Construct on an I/O dispatcher; each request gets an independent seekable channel.
 */
class WebVnAssetServer(
    gameDir: File,
    webProbe: WebGameProbeResult = WebGameDetector.probe(gameDir),
) {
    constructor(config: WebVnLaunchConfig) : this(config.gameDir, config.webProbe)

    private val root = gameDir.absoluteFile.toPath().normalize()
    private val entry = requireNotNull(webProbe.entryRelativePath) { "缺少网页入口" }
    private val webRoot = webProbe.webRootRelativePath ?: entry.substringBeforeLast('/', "")
    private val archivePath = webProbe.asarRelativePath
    private val archiveIndex = archivePath?.let { rel ->
        require(safePath(rel))
        val file = requireNotNull(physical(rel)) { "找不到作品封包" }
        AsarArchiveReader.inspectIndex(file).also {
            require(!it.hasEncryptedOrInvalidHeader && !it.hasNativeNodeAddon) { "封包需要 Windows 兼容层" }
        }
    }

    init {
        require(webProbe.canRunInNativeWebView && !webProbe.requiresWindowsFallback) { "该作品无法在网页运行舱启动" }
        require((webProbe.kind == WebGameKind.ELECTRON_ASAR) == (archiveIndex != null))
        require(Files.isDirectory(root, NOFOLLOW_LINKS) && safePath(entry))
        require(webRoot.isEmpty() || (safePath(webRoot) && entry.startsWith("$webRoot/")))
    }

    private val entryName = if (webRoot.isEmpty()) entry else entry.removePrefix("$webRoot/")
    val entryUrl: String = ORIGIN + URI(null, null, "/$entryName", null).toASCIIString()

    private data class Slice(val file: File, val offset: Long, val size: Long)

    /** Mount both plain www/ and ASAR web roots at /. Never search siblings of that root. */
    private fun locate(name: String): Slice? {
        val path = when {
            name.isEmpty() -> entry
            webRoot.isEmpty() || name.startsWith("$webRoot/") -> name
            else -> "$webRoot/$name"
        }
        if (archivePath == null) {
            val file = physical(path) ?: return null
            return Slice(file, 0, file.length())
        }

        val archive = physical(archivePath) ?: return null
        val index = checkNotNull(archiveIndex)
        val item = index.files[path] ?: return null
        if (item.unpacked) {
            // Only the index can authorize a sibling read; a missing packed entry never does.
            val sibling = physical("$archivePath.unpacked/$path") ?: return null
            if (sibling.length() != item.size) return null
            return Slice(sibling, 0, item.size)
        }
        val (offset, size) = AsarArchiveReader.openEntrySlice(archive, index, path) ?: return null
        return Slice(archive, offset, size)
    }

    private fun physical(relative: String): File? {
        require(safePath(relative) && Files.isDirectory(root, NOFOLLOW_LINKS))
        var cursor = root
        for (part in relative.split('/')) {
            cursor = cursor.resolve(part)
            if (Files.isSymbolicLink(cursor)) throw SecurityException("资源路径包含链接")
        }
        if (!Files.isRegularFile(cursor, NOFOLLOW_LINKS)) return null
        return cursor.toFile()
    }

    /** Pure JVM entry point. The caller closes the response or its stream. */
    fun resolveRequest(url: String, rangeHeader: String? = null): WebVnAssetResponse {
        val name = localPath(url) ?: return errorResponse(403)
        return try {
            val slice = locate(name) ?: return errorResponse(404)
            val range = if (rangeHeader == null) null else parseRange(rangeHeader, slice.size)
                ?: return errorResponse(416, mapOf("Content-Range" to "bytes */${slice.size}"))
            val length = if (range == null) slice.size else range.last - range.first + 1
            val headers = standardHeaders + buildMap {
                put("Content-Length", length.toString())
                put("Accept-Ranges", "bytes")
                if (range != null) put("Content-Range", "bytes ${range.first}-${range.last}/${slice.size}")
            }
            val body = openSlice(slice, range?.first ?: 0L, length)
            WebVnAssetResponse(mimeType(name.ifEmpty { entry }), if (range == null) 200 else 206, headers, length, body)
        } catch (_: SecurityException) {
            errorResponse(403)
        } catch (_: IllegalArgumentException) {
            errorResponse(403)
        } catch (_: IOException) {
            errorResponse(404)
        }
    }

    private fun openSlice(slice: Slice, start: Long, length: Long): InputStream {
        val channel = Files.newByteChannel(slice.file.toPath(), READ, NOFOLLOW_LINKS)
        try {
            if (slice.offset > channel.size() || slice.size > channel.size() - slice.offset) throw EOFException()
            channel.position(slice.offset + start)
            return SliceStream(channel, length)
        } catch (e: Exception) {
            channel.close()
            throw e
        }
    }

    private class SliceStream(
        private val channel: SeekableByteChannel,
        private var remaining: Long,
    ) : InputStream() {
        private val single = ByteArray(1)

        override fun read(): Int = if (read(single) < 0) -1 else single[0].toInt() and 0xff

        override fun read(b: ByteArray): Int = read(b, 0, b.size)

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (off < 0 || len < 0 || off > b.size - len) throw IndexOutOfBoundsException()
            if (len == 0) return 0
            if (remaining == 0L) return -1
            val read = channel.read(ByteBuffer.wrap(b, off, minOf(remaining, len.toLong()).toInt()))
            if (read < 0) throw EOFException("资源读取时被截断")
            remaining -= read
            return read
        }

        override fun skip(n: Long): Long {
            val skipped = n.coerceIn(0, remaining)
            channel.position(channel.position() + skipped)
            remaining -= skipped
            return skipped
        }

        override fun available(): Int = minOf(remaining, Int.MAX_VALUE.toLong()).toInt()
        override fun close() = channel.close()
    }

    /** The first parser-blocking script must run before the first game script, including on reload. */
    internal fun resolveForWebView(url: String, range: String?, method: String = "GET"): WebVnAssetResponse {
        if (method != "GET" && method != "HEAD") return errorResponse(403)
        val path = localPath(url) ?: return errorResponse(403)
        val isHtml = mimeType(path.ifEmpty { entry }) == "text/html"
        // Do not allow a Range navigation to start the document beyond the storage bootstrap.
        val raw = resolveRequest(url, if (isHtml) null else range)
        val response = if (isHtml && raw.statusCode == 200) {
            try {
                bootstrap(raw)
            } catch (_: IOException) {
                raw.close()
                return errorResponse(500)
            }
        } else raw
        if (method != "HEAD") return response
        response.close()
        return response.copy(inputStream = ByteArrayInputStream(byteArrayOf()))
    }

    private fun bootstrap(raw: WebVnAssetResponse): WebVnAssetResponse {
        // Preserve a leading BOM / HTML doctype (standards mode) and stream the rest unchanged.
        // A bounded prefix is enough even for games shipping a multi-megabyte inline script.
        val input = raw.inputStream
        val prefix = ByteArray(minOf(raw.contentLength, 8192L).toInt())
        var count = 0
        while (count < prefix.size) {
            val n = input.read(prefix, count, prefix.size - count)
            if (n < 0) throw EOFException()
            count += n
        }
        val charset = when {
            prefix.size >= 2 && prefix[0] == (-1).toByte() && prefix[1] == (-2).toByte() -> Charsets.UTF_16LE
            prefix.size >= 2 && prefix[0] == (-2).toByte() && prefix[1] == (-1).toByte() -> Charsets.UTF_16BE
            else -> Charsets.UTF_8
        }
        // In an ASCII-compatible legacy encoding each byte must keep its original position,
        // including non-ASCII comments before the charset declaration.
        val wide = charset != Charsets.UTF_8
        val html = String(prefix, if (wide) charset else Charsets.ISO_8859_1)
        // Keep an early charset declaration in the browser's first 1024 bytes. Inserting a
        // long script in front of it would garble non-UTF-8 titles.
        var end = when {
            wide && html.startsWith('\uFEFF') -> 1
            !wide && html.startsWith("\u00ef\u00bb\u00bf") -> 3
            else -> 0
        }
        while (end < html.length) {
            val token = HTML_PREAMBLE.matchAt(html, end) ?: break
            end += token.value.length
        }
        val at = if (wide) end * 2 else end
        val injection = "<script>${WebVnSaveBridge.bootstrapScript}</script>".toByteArray(charset)
        val first = prefix.copyOfRange(0, at) + injection + prefix.copyOfRange(at, prefix.size)
        val length = raw.contentLength + injection.size
        return raw.copy(headers = raw.headers + ("Content-Length" to length.toString()), contentLength = length,
            inputStream = SequenceInputStream(ByteArrayInputStream(first), input))
    }

    fun intercept(request: WebResourceRequest): WebResourceResponse {
        val range = request.requestHeaders.entries.firstOrNull { it.key.equals("range", true) }?.value
        val response = resolveForWebView(request.url.toString(), range, request.method)
        val reason = when (response.statusCode) {
            200 -> "OK"
            206 -> "Partial Content"
            403 -> "Forbidden"
            404 -> "Not Found"
            416 -> "Range Not Satisfiable"
            else -> "Internal Server Error"
        }
        // Leave the charset unset for binary data and for games using BOM / meta charset detection.
        return WebResourceResponse(response.mimeType, null, response.statusCode, reason,
            response.headers, response.inputStream)
    }

    /**
     * Install on a fresh, dedicated WebView on the main thread, before loadUrl(entryUrl).
     * The save bridge supplies isolated localStorage, so the shared WebView DOM store is disabled.
     */
    @SuppressLint("SetJavaScriptEnabled")
    @Suppress("DEPRECATION")
    fun attachTo(
        webView: WebView,
        bridge: WebVnSaveBridge,
        onEvent: (WebVnRuntimeEvent) -> Unit = {},
    ) {
        webView.settings.apply {
            allowFileAccess = false
            allowContentAccess = false
            allowFileAccessFromFileURLs = false
            allowUniversalAccessFromFileURLs = false
            blockNetworkLoads = true
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            javaScriptCanOpenWindowsAutomatically = false
            setSupportMultipleWindows(false)
            setGeolocationEnabled(false)
            cacheMode = WebSettings.LOAD_NO_CACHE
            domStorageEnabled = false
            mediaPlaybackRequiresUserGesture = false
            javaScriptEnabled = true
        }
        webView.webViewClient = object : WebViewClient() {
            private var failed = false

            override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                failed = false
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                localPath(request.url.toString()) == null

            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse =
                intercept(request)

            override fun onPageFinished(view: WebView, url: String) {
                if (!failed && localPath(url) != null) onEvent(WebVnRuntimeEvent.PageLoaded(url))
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (request.isForMainFrame) {
                    failed = true
                    onEvent(WebVnRuntimeEvent.LoadFailed(error.errorCode))
                }
            }

            override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, errorResponse: WebResourceResponse) {
                if (request.isForMainFrame) {
                    failed = true
                    onEvent(WebVnRuntimeEvent.LoadFailed(errorResponse.statusCode))
                }
            }
        }
        webView.addJavascriptInterface(bridge, WebVnSaveBridge.INTERFACE_NAME)
    }

    companion object {
        const val ORIGIN = "https://appassets.shioribox.local"
        private const val HOST = "appassets.shioribox.local"
        private val RANGE = Regex("""bytes=([0-9]*)-([0-9]*)""", RegexOption.IGNORE_CASE)
        private val ENCODED_SEPARATOR = Regex("""%(?:2f|5c)""", RegexOption.IGNORE_CASE)
        private val NESTED_ESCAPE = Regex("""%[a-fA-F0-9]{2}""")
        private val HTML_PREAMBLE = Regex(
            """\s+|<!--.*?-->|<!doctype\s+html[^>]*>|<(?:html|head)\b[^>]*>|<meta\b[^>]*charset\s*=[^>]*>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
        )
        private val standardHeaders = mapOf(
            "Access-Control-Allow-Origin" to ORIGIN,
            "Access-Control-Expose-Headers" to "Content-Range, Content-Length, Accept-Ranges",
            "Cross-Origin-Resource-Policy" to "same-origin",
            "Cache-Control" to "no-store",
            "Referrer-Policy" to "no-referrer",
            "X-DNS-Prefetch-Control" to "off",
            "X-Content-Type-Options" to "nosniff",
            "Content-Security-Policy" to (
                "default-src 'self' data: blob:; base-uri 'self'; object-src 'none'; form-action 'none'; " +
                    "script-src 'self' 'unsafe-inline' 'unsafe-eval' blob:; style-src 'self' 'unsafe-inline'; " +
                    "connect-src $ORIGIN data: blob:; worker-src blob:; frame-src 'self'; frame-ancestors 'self'"
                ),
        )

        private fun errorResponse(code: Int, extra: Map<String, String> = emptyMap()) = WebVnAssetResponse(
            "text/plain", code, standardHeaders + extra + ("Content-Length" to "0"), 0L, ByteArrayInputStream(byteArrayOf()),
        )

        private fun safePath(name: String): Boolean = name.length in 1..4096 &&
            name.split('/').all { segment ->
                segment.isNotEmpty() && segment != "." && segment != ".." &&
                    segment.none { it == '\\' || it == ':' || it == '\ufffd' || it.isISOControl() } &&
                    !segment.startsWith(".shiori", true)
            }

        internal fun localPath(url: String): String? {
            val uri = try { URI(url) } catch (_: java.net.URISyntaxException) { return null }
            if (!uri.scheme.equals("https", true) ||
                !(uri.rawAuthority.equals(HOST, true) || uri.rawAuthority.equals("$HOST:443", true))
            ) return null
            val raw = uri.rawPath ?: return null
            if (raw.isEmpty() || raw == "/") return ""
            if (!raw.startsWith('/') || ENCODED_SEPARATOR.containsMatchIn(raw)) return null
            // URI.path decodes UTF-8 once without interpreting literal '+' as a form-encoded space.
            val path = uri.path.removePrefix("/")
            return path.takeIf { safePath(it) && !NESTED_ESCAPE.containsMatchIn(it) }
        }

        private fun parseRange(header: String, size: Long): LongRange? {
            if (size == 0L) return null
            val (first, last) = RANGE.matchEntire(header.trim())?.destructured ?: return null
            if (first.isEmpty()) {
                val suffix = last.toLongOrNull()?.takeIf { it > 0 } ?: return null
                return (size - minOf(size, suffix))..(size - 1)
            }
            val start = first.toLongOrNull()?.takeIf { it < size } ?: return null
            val end = if (last.isEmpty()) size - 1 else last.toLongOrNull() ?: return null
            return if (end < start) null else start..minOf(end, size - 1)
        }

        internal fun mimeType(path: String) = when (path.substringAfterLast('.', "").lowercase(Locale.ROOT)) {
            "html", "htm" -> "text/html"
            "js", "mjs", "cjs" -> "application/javascript"
            "css" -> "text/css"
            "json", "map" -> "application/json"
            "wasm" -> "application/wasm"
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "gif" -> "image/gif"
            "webp" -> "image/webp"
            "avif" -> "image/avif"
            "bmp" -> "image/bmp"
            "svg" -> "image/svg+xml"
            "ico" -> "image/x-icon"
            "ogg", "oga", "opus" -> "audio/ogg"
            "mp3" -> "audio/mpeg"
            "m4a" -> "audio/mp4"
            "aac" -> "audio/aac"
            "flac" -> "audio/flac"
            "wav" -> "audio/wav"
            "mp4", "m4v" -> "video/mp4"
            "webm" -> "video/webm"
            "ogv" -> "video/ogg"
            "woff" -> "font/woff"
            "woff2" -> "font/woff2"
            "ttf" -> "font/ttf"
            "otf" -> "font/otf"
            "xml" -> "application/xml"
            "vtt" -> "text/vtt"
            "ks", "tjs", "txt", "csv", "ini" -> "text/plain"
            else -> "application/octet-stream"
        }
    }
}
