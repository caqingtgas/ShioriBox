package io.github.caqingtgas.shioribox.runtime

import android.webkit.JavascriptInterface
import io.github.caqingtgas.shioribox.core.model.WebGameKind
import io.github.caqingtgas.shioribox.core.saves.SaveArchiveManager
import io.github.caqingtgas.shioribox.core.saves.SaveLocator
import io.github.caqingtgas.shioribox.core.saves.SaveRootType
import io.github.caqingtgas.shioribox.core.web.WebGameDetector
import io.github.caqingtgas.shioribox.runtime.web.WebVnAssetResponse
import io.github.caqingtgas.shioribox.runtime.web.WebVnAssetServer
import io.github.caqingtgas.shioribox.runtime.web.WebVnLaunchConfig
import io.github.caqingtgas.shioribox.runtime.web.WebVnSaveBridge
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder.LITTLE_ENDIAN
import java.nio.file.Files
import java.util.Base64
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WebVnRuntimeTest {
    @get:Rule val temp = TemporaryFolder()
    private val origin = WebVnAssetServer.ORIGIN
    private val game by lazy { temp.newFolder("game") }
    private val files by lazy { temp.newFolder("phone") }

    private fun fixture(path: String, content: String) =
        File(game, path).apply { parentFile!!.mkdirs(); writeText(content) }

    private fun html() = fixture("index.html", "<!DOCTYPE html><script>start()</script>")
    private fun WebVnAssetResponse.text() = use { it.inputStream.readBytes().decodeToString() }
    private fun archive(json: String, body: String): File {
        val bytes = json.encodeToByteArray()
        val size = 8 + (bytes.size + 3) / 4 * 4
        val header = ByteBuffer.allocate(8 + size).order(LITTLE_ENDIAN)
            .putInt(4).putInt(size).putInt(size - 4).putInt(bytes.size).put(bytes).array()
        return fixture("resources/app.asar", "").apply { writeBytes(header + body.encodeToByteArray()) }
    }

    @Test fun plainHtmlRootUnicodeAndPlusNamesUseSameOriginWithoutNetworkFallback() {
        val page = html()
        fixture("data/scenario/栞+ 01.ks", "script")
        val config = WebVnLaunchConfig.forWork(files, "game", "title", "Sample", game)
        assertEquals(WebGameKind.TYRANO, config.webProbe.kind)
        assertEquals(File(files, "web_saves/title"), config.saveDataDir)
        val server = WebVnAssetServer(config)
        assertEquals("$origin/index.html", server.entryUrl)
        assertEquals(page.readText(), server.resolveRequest(origin).text())
        assertEquals(page.readText(), server.resolveRequest("$origin/").text())
        server.resolveRequest("$origin/data/scenario/%E6%A0%9E+%2001.ks?v=1#scene").use {
            assertEquals(200, it.statusCode)
            assertEquals("text/plain", it.mimeType)
            assertEquals(origin, it.headers["Access-Control-Allow-Origin"])
            assertEquals("no-store", it.headers["Cache-Control"])
            assertEquals("script", it.text())
        }
        assertEquals(404, server.resolveRequest("$origin/missing").use { it.statusCode })
    }

    @Test fun rpgMakerNestedRootCannotReadAnotherEdition() {
        fixture("www/Index.HTML", "<html>game</html>")
        fixture("www/js/rmmz_core.js", "boot")
        fixture("config.json", "outside")
        val probe = WebGameDetector.probe(game)
        assertEquals(WebGameKind.RPG_MAKER_MZ, probe.kind)
        val server = WebVnAssetServer(game, probe)
        assertEquals("$origin/Index.HTML", server.entryUrl)
        assertEquals("<html>game</html>", server.resolveRequest(server.entryUrl).text())
        assertEquals("boot", server.resolveRequest("$origin/js/rmmz_core.js").text())
        assertEquals("boot", server.resolveRequest("$origin/www/js/rmmz_core.js").text())
        assertEquals(404, server.resolveRequest("$origin/config.json").use { it.statusCode })
    }

    @Test fun mimeTableCoversEnginesMediaAndFonts() {
        val expected = mapOf("html" to "text/html", "js" to "application/javascript", "mjs" to "application/javascript",
            "css" to "text/css", "json" to "application/json", "wasm" to "application/wasm", "png" to "image/png",
            "jpg" to "image/jpeg", "webp" to "image/webp", "svg" to "image/svg+xml", "ogg" to "audio/ogg",
            "mp3" to "audio/mpeg", "m4a" to "audio/mp4", "wav" to "audio/wav", "mp4" to "video/mp4",
            "webm" to "video/webm", "woff2" to "font/woff2", "otf" to "font/otf", "ttf" to "font/ttf",
            "ks" to "text/plain", "tjs" to "text/plain", "txt" to "text/plain", "bin" to "application/octet-stream")
        expected.forEach { (ext, mime) -> assertEquals(ext, mime, WebVnAssetServer.mimeType("game.${ext.uppercase()}")) }
    }

    @Test fun singleRangesSupportEndClampSuffixOpenEndAndExactEof() {
        html()
        fixture("op.mp4", "0123456789")
        val server = WebVnAssetServer(game)
        for ((requested, expected, description) in listOf(
            Triple("bytes=2-4", "234", "2-4"),
            Triple("bytes=7-", "789", "7-9"),
            Triple("BYTES=-2", "89", "8-9"),
            Triple("bytes=8-99", "89", "8-9"),
            Triple("bytes=-100", "0123456789", "0-9"),
            Triple("bytes=0-0", "0", "0-0"),
        )) {
            server.resolveRequest("$origin/op.mp4", requested).use {
                assertEquals(206, it.statusCode)
                assertEquals("video/mp4", it.mimeType)
                assertEquals("bytes", it.headers["Accept-Ranges"])
                assertEquals("bytes $description/10", it.headers["Content-Range"])
                assertEquals(expected.length.toLong(), it.contentLength)
                assertEquals(expected.length.toString(), it.headers["Content-Length"])
                assertEquals(expected, it.inputStream.readBytes().decodeToString())
                assertEquals(-1, it.inputStream.read())
                assertEquals(0, it.inputStream.read(ByteArray(0)))
                assertEquals(0L, it.inputStream.skip(42L))
            }
        }
    }

    @Test fun invalidAndUnsatisfiableRangesReturn416IncludingZeroLengthAsset() {
        html()
        fixture("voice.ogg", "data")
        fixture("empty", "")
        val server = WebVnAssetServer(game)
        val invalid = listOf("bytes=4-", "bytes=3-2", "bytes=0-1,2-3", "bytes=-0", "bytes=-", "bytes=9x-",
            "bytes=0-99999999999999999999999", "other=1-2")
        for (header in invalid) server.resolveRequest("$origin/voice.ogg", header).use {
            assertEquals(header, 416, it.statusCode)
            assertEquals("bytes */4", it.headers["Content-Range"])
            assertEquals(0L, it.contentLength)
        }
        assertEquals(200, server.resolveRequest("$origin/empty").use { it.statusCode })
        assertEquals(416, server.resolveRequest("$origin/empty", "bytes=0-").use { it.statusCode })
    }

    @Test fun largeSeekDoesNotReadOrAllocateTheMoviePrefix() {
        html()
        val offset = 3L * 1024 * 1024 * 1024
        RandomAccessFile(fixture("movie.webm", ""), "rw").use { it.seek(offset); it.writeBytes("tail") }
        val server = WebVnAssetServer(game)
        assertEquals("tail", server.resolveRequest("$origin/movie.webm", "bytes=$offset-").text())
    }

    @Test fun asarPackedSlicesCannotReadTheirNeighboursAndUnpackedNeedsAnIndexEntry() {
        val archive = archive(
            """{"files":{"www":{"files":{"index.html":{"offset":"0","size":6},"voice.ogg":{"offset":"6","size":5},
                "next":{"offset":"11","size":4},"ext.js":{"unpacked":true,"size":5}}}}}""",
            "<html>voiceNEXT",
        )
        val sibling = fixture("resources/app.asar.unpacked/www/ext.js", "outer")
        fixture("resources/app.asar.unpacked/www/not-indexed.js", "no")
        val probe = WebGameDetector.probe(game)
        assertEquals(WebGameKind.ELECTRON_ASAR, probe.kind)
        val server = WebVnAssetServer(game, probe)
        assertEquals("<html>", server.resolveRequest("$origin/index.html").text())
        assertEquals("voice", server.resolveRequest("$origin/voice.ogg").text())
        assertEquals("oic", server.resolveRequest("$origin/voice.ogg", "bytes=1-3").text())
        server.resolveRequest("$origin/voice.ogg", "bytes=1-").use {
            assertEquals(3L, it.inputStream.skip(3))
            assertEquals('e'.code, it.inputStream.read())
            assertEquals(-1, it.inputStream.read())
        }
        assertEquals("out", server.resolveRequest("$origin/ext.js", "bytes=0-2").text())
        assertEquals(404, server.resolveRequest("$origin/not-indexed.js").use { it.statusCode })
        assertFalse(File(game, "www").exists())
        assertEquals(2, archive.parentFile!!.listFiles()!!.size)
        sibling.delete()
        Files.createSymbolicLink(sibling.toPath(), temp.newFile("escaped.js").apply { writeText("other") }.toPath())
        assertEquals(403, server.resolveRequest("$origin/ext.js").use { it.statusCode })
        RandomAccessFile(archive, "rw").use { it.setLength(archive.length() - 5) }
        assertEquals(404, server.resolveRequest("$origin/voice.ogg").use { it.statusCode })
    }

    @Test fun damagedArchiveAndNativeDependencyCannotBypassProbeFallback() {
        html()
        archive("""{"files":{"index.html":{"offset":"0","size":6},"native.node":{"unpacked":true,"size":1}}}""", "<html>")
        assertTrue(runCatching { WebVnAssetServer(game) }.isFailure)
        archive("""{"encrypted":true,"files":{}}""", "")
        assertTrue(runCatching { WebVnAssetServer(game) }.isFailure)
    }

    @Test fun externalOriginsTraversalAndSymlinksAreDeniedEvenWithRange() {
        html()
        val other = temp.newFolder("other")
        val secret = File(other, "file").apply { writeText("private") }
        Files.createSymbolicLink(File(game, "escape").toPath(), other.toPath())
        Files.createSymbolicLink(File(game, "leaf").toPath(), secret.toPath())
        val server = WebVnAssetServer(game)
        for (url in listOf(
            "http://appassets.shioribox.local/index.html", "https://example.invalid/", "$origin.evil/index.html",
            "$origin:8443/index.html", "$origin@other.invalid/index.html", "https://user@appassets.shioribox.local/",
            "file:///etc/hosts", "content://files/index.html", "data:text/html,foo", "javascript:alert(1)",
            "$origin/../file", "$origin/%2e%2E/file", "$origin/a/%252e%252e/file", "$origin/..%2Ffile",
            "$origin/..%5cfile", "$origin/a%00a", "$origin/a\\b", "$origin//file", "$origin/%zz",
            "$origin/%c0%ae%c0%ae/file", "$origin/escape/file", "$origin/leaf", "$origin/.shiori_copy_id",
        )) server.resolveRequest(url, "bytes=0-1").use {
            assertEquals(url, 403, it.statusCode)
            assertEquals(-1, it.inputStream.read())
        }
        assertEquals(403, server.resolveForWebView("$origin/index.html", null, "POST").use { it.statusCode })
    }

    @Test fun storageBootstrapRunsBeforeGameScriptAndKeepsDoctypeBomAndLongTail() {
        val html = html()
        val server = WebVnAssetServer(game)
        for (charset in listOf(Charsets.UTF_8, Charsets.UTF_16LE, Charsets.UTF_16BE)) {
            val head = "\uFEFF<!DOCTYPE html>"
            val tail = "<script>start()</script>" + "物語".repeat(5000)
            html.writeBytes((head + tail).toByteArray(charset))
            server.resolveForWebView(server.entryUrl, "bytes=99-").use {
                assertEquals(200, it.statusCode)
                val bytes = it.inputStream.readBytes()
                assertEquals(bytes.size.toLong(), it.contentLength)
                val injected = String(bytes, charset)
                assertTrue(injected.startsWith(head))
                assertTrue(injected.endsWith(tail))
                assertTrue(injected.indexOf("bridge.snapshot()") in 0 until injected.indexOf("start()"))
                assertTrue(it.headers.getValue("Content-Security-Policy").contains("connect-src $origin"))
                assertEquals("off", it.headers["X-DNS-Prefetch-Control"])
            }
            server.resolveForWebView(server.entryUrl, null, "HEAD").use {
                assertEquals(-1, it.inputStream.read())
                assertTrue(it.contentLength > html.length())
            }
        }
    }

    @Test fun legacyCharsetStaysBeforeBootstrapAndGameBytesSurvive() {
        val charset = charset("Shift_JIS")
        val preamble = "<!--栞-->\n<!DOCTYPE html><html><head><meta charset='Shift_JIS'>"
        val body = "<script>start('物語')</script>"
        html().writeBytes((preamble + body).toByteArray(charset))
        val server = WebVnAssetServer(game)
        val page = server.resolveForWebView(server.entryUrl, null).use { String(it.inputStream.readBytes(), charset) }
        assertTrue(page.startsWith(preamble))
        assertTrue(page.endsWith(body))
        assertTrue(page.indexOf("bridge.snapshot()") in preamble.length until page.indexOf("start("))
    }

    @Test fun configCannotMountAnotherWorkOrCreateAnUntrustedSaveDirectory() {
        html()
        val config = WebVnLaunchConfig.forWork(files, "game", "first", "Sample", game)
        val wrong = File(files, "web_saves/second")
        assertTrue(runCatching { WebVnSaveBridge(config.copy(saveDataDir = wrong)) }.isFailure)
        assertFalse(wrong.exists())
        val nested = File(game, "web_saves/first")
        assertTrue(runCatching { WebVnSaveBridge(config.copy(saveDataDir = nested)) }.isFailure)
        assertFalse(nested.exists())
    }

    @Test fun bridgeHasOnlyStorageMethodsAndLeavesSnapshotDataOutOfScript() {
        assertEquals("ShioriWebSaveBridge", WebVnSaveBridge.INTERFACE_NAME)
        val methods = WebVnSaveBridge::class.java.declaredMethods.filter {
            it.isAnnotationPresent(JavascriptInterface::class.java)
        }.map { it.name }.toSet()
        assertEquals(setOf("snapshot", "setItem", "removeItem", "clear", "writeFile", "readFile"), methods)
        WebVnSaveBridge(files, "one").use { bridge ->
            assertTrue(bridge.setItem("slot", "</script><script>injected()</script>"))
            assertFalse(WebVnSaveBridge.bootstrapScript.contains("injected()"))
            assertTrue(bridge.snapshot().contains("injected()"))
        }
    }

    @Test fun coalescedWritesSurviveReopenAndNeverCrossTitles() {
        val first = WebVnSaveBridge(files, "first")
        val dir = first.saveDataDir
        first.use { bridge ->
            for (n in 0..250) assertTrue(bridge.setItem("slot", "第 $n 章"))
            assertTrue(bridge.setItem("remove", "value"))
            assertTrue(bridge.removeItem("remove"))
            assertTrue(bridge.setItem("__proto__", "user data"))
            bridge.flush()
            assertEquals(bridge.snapshot(), File(dir, "local_storage.json").readText())
            assertEquals(listOf("local_storage.json"), dir.list()!!.toList())
        }
        assertFalse(first.setItem("closed", "bad"))
        WebVnSaveBridge(files, "second").use { other ->
            assertEquals("{}", other.snapshot())
            assertTrue(other.setItem("slot", "other"))
        }
        WebVnSaveBridge(files, "first").use {
            assertEquals(mapOf("slot" to "第 250 章", "__proto__" to "user data"),
                Json.decodeFromString<Map<String, String>>(it.snapshot()))
            assertTrue(it.clear())
        }
        WebVnSaveBridge(files, "first").use { assertEquals("{}", it.snapshot()) }
        WebVnSaveBridge(files, "second").use { assertTrue(it.snapshot().contains("other")) }
    }

    @Test fun webviewDataArchiveRoundTripsSnapshotAndEngineFileBetweenDevices() {
        html()
        val config = WebVnLaunchConfig.forWork(files, "game", "work1", "Sample", game)
        val bytes = ByteArray(257) { it.toByte() }
        val payload = Base64.getEncoder().encodeToString(bytes)
        val zip = File(temp.root, "save.vnsave.zip")
        WebVnSaveBridge(config).use { source ->
            assertTrue(source.setItem("栞", "第一章"))
            assertTrue(source.writeFile("save/data.bin", payload))
            source.flush()
            val locations = SaveLocator.locateSaves(game, File(files, "drive_c"), webViewDataDir = source.saveDataDir)
                .filter { it.rootType == SaveRootType.WEBVIEW_DATA }
            assertEquals(2, locations.size)
            val manifest = SaveArchiveManager.exportZip(zip, config.gameId, config.gameTitle, "mobile",
                locations, source.saveRoots)
            assertEquals(setOf("local_storage.json", "save/data.bin"), manifest.entries.map { it.relativePath }.toSet())
            assertTrue(manifest.entries.all { it.rootType == SaveRootType.WEBVIEW_DATA })
        }
        val tablet = temp.newFolder("tablet")
        val target = WebVnSaveBridge.saveDirectory(tablet, config.workKey)
        SaveArchiveManager.importZip(zip, mapOf(SaveRootType.WEBVIEW_DATA to target), File(tablet, "backups"))
        WebVnSaveBridge(tablet, config.workKey).use {
            assertEquals(mapOf("栞" to "第一章"), Json.decodeFromString<Map<String, String>>(it.snapshot()))
            assertArrayEquals(bytes, Base64.getDecoder().decode(it.readFile("save/data.bin")))
        }
    }

    @Test fun bridgeRejectsTraversalProtectedTargetsAmbiguousNamesAndLinks() {
        for (bad in listOf("..", ".", "a/b", "a\\b", "/tmp", "nul", "x.", ".shiori")) {
            assertTrue(bad, runCatching { WebVnSaveBridge(files, bad) }.isFailure)
        }
        val target = temp.newFolder("outside")
        val outside = File(target, "slot").apply { writeText("unchanged") }
        WebVnSaveBridge(files, "test").use { bridge ->
            val dir = bridge.saveDataDir
            Files.createSymbolicLink(File(dir, "folder").toPath(), target.toPath())
            Files.createSymbolicLink(File(dir, "link").toPath(), outside.toPath())
            for (rel in listOf("../slot", "folder/slot", "link", "local_storage.json", "LOCAL_STORAGE.JSON",
                ".shiori_copy_id", "x.dll", "x/a.EXE", "NUL.txt", "slot:a", "a\\b", "a/./b", "a/../b")
            ) {
                assertFalse(rel, bridge.writeFile(rel, "eA=="))
                assertNull(rel, bridge.readFile(rel))
            }
            assertTrue(bridge.writeFile("slot/É.bin", "eA=="))
            assertFalse(bridge.writeFile("SLOT/é.bin", "eQ=="))
            assertFalse(bridge.writeFile("slot/e\u0301.bin", "eQ=="))
            assertEquals("eA==", bridge.readFile("slot/É.bin"))
            assertFalse(bridge.writeFile("a", "!!!"))
        }
        assertEquals("unchanged", outside.readText())
    }

    @Test fun damagedSnapshotIsPreservedAndWriteFailuresSurfaceAtFlush() {
        val dir = WebVnSaveBridge.saveDirectory(files, "game").apply { mkdirs() }
        val json = File(dir, "local_storage.json").apply { writeText("bad") }
        assertTrue(runCatching { WebVnSaveBridge(dir) }.isFailure)
        assertEquals("bad", json.readText())
        json.delete()
        val bridge = WebVnSaveBridge(dir)
        val file = temp.newFile("unrelated").apply { writeText("intact") }
        Files.createSymbolicLink(json.toPath(), file.toPath())
        assertTrue(bridge.setItem("k", "v"))
        assertTrue(runCatching { bridge.flush() }.isFailure)
        assertTrue(runCatching { bridge.close() }.isFailure)
        assertEquals("intact", file.readText())
    }
}
