package io.github.caqingtgas.shioribox.core

import io.github.caqingtgas.shioribox.core.engine.GameDirectoryScanner
import io.github.caqingtgas.shioribox.core.model.ConfigValueSource
import io.github.caqingtgas.shioribox.core.model.GameInspectionReport
import io.github.caqingtgas.shioribox.core.model.LaunchTrack
import io.github.caqingtgas.shioribox.core.model.PeArchitecture
import io.github.caqingtgas.shioribox.core.model.WebGameKind
import io.github.caqingtgas.shioribox.core.model.WebGameProbeResult
import io.github.caqingtgas.shioribox.core.web.AsarArchiveReader
import io.github.caqingtgas.shioribox.core.web.WebGameDetector
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder.LITTLE_ENDIAN
import java.nio.file.Files
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class WebGameTest {
    @TempDir lateinit var dir: File

    private fun fixture(path: String, content: String = "<html></html>") =
        File(dir, path).apply { parentFile.mkdirs(); writeText(content) }

    private fun archive(json: String, body: String = "012<html>", path: String = "resources/app.asar"): File {
        val bytes = json.toByteArray()
        val headerSize = 8 + (bytes.size + 3) / 4 * 4
        val header = ByteBuffer.allocate(8 + headerSize).order(LITTLE_ENDIAN)
            .putInt(4).putInt(headerSize).putInt(headerSize - 4).putInt(bytes.size).put(bytes)
        return fixture(path).apply { writeBytes(header.array() + body.toByteArray()) }
    }

    @Test
    fun legacyReportsDecodeWithWindowsDefaultsAndNewWebFieldsRoundTrip() {
        val old = """
            {
              "gameDirPath":"library/sample","executableName":"sample.exe",
              "pe":{"isValidPe":true,"architecture":"X86_32"},
              "engine":{"engineId":"generic-win32","displayName":"Sample","confidence":0,"matchedSignals":[]},
              "hookDlls":[{"fileName":"version.dll","dllBaseName":"version","safeToAutoOverride":true,"reasonZh":"代理库"}],
              "recommendedPreset":{
                "wineRuntime":"WOW64_BOX64","renderer":"WINED3D","vulkanDriver":"SYSTEM",
                "translatorPreset":"COMPATIBILITY","recommendedLocale":"JA_JP"
              }
            }
        """.trimIndent()
        val serializer = GameInspectionReport.serializer()
        val report = Json.decodeFromString(serializer, old)
        assertTrue(report.pe.delayImportedDlls.isEmpty())
        assertEquals(PeArchitecture.UNKNOWN, report.hookDlls.single().peArchitecture)
        assertEquals(LaunchTrack.WINDOWS_WINE, report.recommendedPreset.launchTrack)
        assertEquals(WebGameProbeResult(), report.webProbe)
        val updated = report.copy(
            recommendedPreset = report.recommendedPreset.copy(launchTrack = LaunchTrack.NATIVE_WEBVIEW),
            webProbe = WebGameProbeResult(kind = WebGameKind.HTML5, entryRelativePath = "index.html",
                canRunInNativeWebView = true),
        )
        assertEquals(updated, Json.decodeFromString(serializer, Json.encodeToString(serializer, updated)))
        assertEquals("\"MANUAL\"", Json.encodeToString(ConfigValueSource.serializer(), ConfigValueSource.MANUAL))
    }

    @Test
    fun indexesNestedUnicodeEntriesAndReturnsAbsoluteSlicesWithoutExtracting() {
        val file = archive("""{"files":{"www":{"files":{"index.html":{"offset":"3","size":6},"画.png":{"offset":"0","size":3}}}}}""")
        val index = AsarArchiveReader.inspectIndex(file)
        assertFalse(index.hasEncryptedOrInvalidHeader || index.hasNativeNodeAddon)
        assertEquals(file.length() - 9, index.dataOffset)
        assertEquals(index.dataOffset + 3 to 6L, AsarArchiveReader.openEntrySlice(file, index, "www/index.html"))
        assertArrayEquals("<html>".toByteArray(), AsarArchiveReader.readEntryBytes(file, index, "www/index.html", 6))
        assertNull(AsarArchiveReader.readEntryBytes(file, index, "www/index.html", 5))
        assertArrayEquals("012".toByteArray(), AsarArchiveReader.readEntryBytes(file, index, "www/画.png"))
        assertEquals(listOf(file), GameDirectoryScanner.discoverPrimaryExecutables(dir))
        val report = GameDirectoryScanner.inspectGame(dir, File("resources/app.asar"))
        assertEquals(WebGameKind.ELECTRON_ASAR, report.webProbe.kind)
        assertEquals("resources/app.asar", report.webProbe.asarRelativePath)
        assertEquals("www/index.html", report.webProbe.entryRelativePath)
        assertEquals("www", report.webProbe.webRootRelativePath)
        assertEquals(LaunchTrack.NATIVE_WEBVIEW, report.recommendedPreset.launchTrack)
        assertEquals(1, file.parentFile.listFiles()!!.size)
        file.writeBytes(file.readBytes().dropLast(1).toByteArray())
        assertNull(AsarArchiveReader.openEntrySlice(file, index, "www/index.html"))
    }

    @Test
    fun checksOuterAndInnerPickleLengthsBeforeAllocation() {
        val file = archive("""{"files":{}}""")
        val valid = file.readBytes()
        for ((offset, value) in listOf(0 to 8, 4 to -1, 4 to Int.MAX_VALUE, 8 to 9, 12 to 1, 12 to -1, 12 to Int.MAX_VALUE)) {
            file.writeBytes(ByteBuffer.wrap(valid.clone()).order(LITTLE_ENDIAN).putInt(offset, value).array())
            assertTrue(AsarArchiveReader.inspectIndex(file).hasEncryptedOrInvalidHeader, "$offset=$value")
        }
        file.writeBytes(valid.copyOf(15))
        assertTrue(AsarArchiveReader.inspectIndex(file).hasEncryptedOrInvalidHeader)
        file.writeBytes(valid.clone().also { it[17] = 0xff.toByte() })
        assertTrue(AsarArchiveReader.inspectIndex(file).hasEncryptedOrInvalidHeader)
        val nested = "[".repeat(2000) + "]".repeat(2000)
        assertTrue(AsarArchiveReader.inspectIndex(archive("""{"files":{},"extra":$nested}""")).hasEncryptedOrInvalidHeader)
    }

    @Test
    fun rejectsInvalidTablesOffsetsAndTraversal() {
        for (entry in listOf("""{"offset":"9223372036854775807","size":10}""", """{"offset":"1","size":-1}""",
            """{"offset":"9","size":1}""", """{"size":2}""", """{"offset":"0","size":"1"}""",
            """{"link":"../../outside"}""", """{"files":[]}""", """{"unpacked":"yes","size":1}""")) {
            val file = archive("""{"files":{"index.html":$entry}}""")
            assertTrue(AsarArchiveReader.inspectIndex(file).hasEncryptedOrInvalidHeader, entry)
        }
        for (bad in listOf("", ".", "..", "a/b", """a\\b""", """a\u0000b""", "C:")) {
            val file = archive("""{"files":{"$bad":{"offset":"0","size":1}}}""")
            assertTrue(AsarArchiveReader.inspectIndex(file).hasEncryptedOrInvalidHeader, bad)
        }
        val file = archive("""{"files":{"entry":{"offset":"0","size":1}}}""")
        val index = AsarArchiveReader.inspectIndex(file)
        for (bad in listOf("/entry", "../entry", ".//entry", "a\\entry", "a\u0000entry")) {
            val forged = index.copy(files = mapOf(bad to index.files.getValue("entry").copy(path = bad)))
            assertNull(AsarArchiveReader.openEntrySlice(file, forged, bad))
            assertNull(AsarArchiveReader.readEntryBytes(file, forged, bad))
        }
    }

    @Test
    fun unpackedEntriesNeverPointIntoArchiveAndCannotFollowSymlinks() {
        val file = archive("""{"files":{"js":{"files":{"app.js":{"size":3,"unpacked":true}}}}}""")
        val index = AsarArchiveReader.inspectIndex(file)
        assertTrue(index.files.getValue("js/app.js").unpacked)
        assertNull(AsarArchiveReader.openEntrySlice(file, index, "js/app.js"))
        assertNull(AsarArchiveReader.readEntryBytes(file, index, "js/app.js"))
        val js = fixture("resources/app.asar.unpacked/js/app.js", "123")
        assertArrayEquals("123".toByteArray(), AsarArchiveReader.readEntryBytes(file, index, "js/app.js"))
        js.delete()
        Files.createSymbolicLink(js.toPath(), fixture("other", "123").toPath())
        assertNull(AsarArchiveReader.readEntryBytes(file, index, "js/app.js"))
    }

    @Test
    fun nodeModulesAndDamagedPackagesTakePriorityOverDecoyHtml() {
        fixture("index.html")
        val exe = fixture("game.exe")
        val base = """"index.html":{"offset":"3","size":6}"""
        val archive = archive("""{"files":{$base,"native.NODE":{"unpacked":true,"size":1024}}}""")
        assertTrue(AsarArchiveReader.inspectIndex(archive).hasNativeNodeAddon)
        fun fallback(marker: String) {
            val report = GameDirectoryScanner.inspectGame(dir, exe)
            assertEquals(LaunchTrack.WINDOWS_WINE, report.recommendedPreset.launchTrack)
            assertTrue(report.webProbe.requiresWindowsFallback)
            assertFalse(report.webProbe.canRunInNativeWebView)
            assertTrue(report.webProbe.fallbackReasonZh!!.contains(marker))
        }
        fallback(".node")
        archive.writeText("unrecognized")
        fallback("加密")
        archive("""{"encrypted":true,"files":{$base}}""")
        fallback("加密")
        archive("""{"files":{}}""")
        fallback("index.html")
        archive("""{"files":{$base}}""")
        fixture("resources/app.asar.unpacked/node_modules/plugin/lib/native.node")
        fallback(".node")
    }

    @Test
    fun handlesPlainWebRootsAndRecognizesScriptFamiliesWithoutExe() {
        for ((path, marker, expected) in listOf(
            Triple("index.html", "", WebGameKind.HTML5),
            Triple("index.html", "tyrano/boot.js", WebGameKind.TYRANO),
            Triple("index.html", "data/scenario/main.ks", WebGameKind.TYRANO),
            Triple("www/index.html", "www/js/rpg_sprites.js", WebGameKind.RPG_MAKER_MV),
            Triple("index.html", "JS/RMMZ_scenes.JS", WebGameKind.RPG_MAKER_MZ),
            Triple("resources/app/index.html", "", WebGameKind.HTML5),
            Triple("chs/index.html", "chs/js/rpg_core.js", WebGameKind.RPG_MAKER_MV),
        )) {
            val game = Files.createTempDirectory(dir.toPath(), "web").toFile()
            val html = fixture(game.name + "/" + path)
            if (marker.isNotEmpty()) fixture(game.name + "/" + marker)
            assertEquals(listOf(html), GameDirectoryScanner.discoverPrimaryExecutables(game))
            val report = GameDirectoryScanner.inspectGame(game, html)
            assertEquals(expected, report.webProbe.kind)
            assertEquals(path, report.webProbe.entryRelativePath)
            assertEquals(path.substringBeforeLast('/', ""), report.webProbe.webRootRelativePath)
            assertEquals(LaunchTrack.NATIVE_WEBVIEW, report.recommendedPreset.launchTrack)
            assertFalse(report.pe.isValidPe || report.webProbe.requiresWindowsFallback)
            assertNull(report.pe.errorMessage)
        }
    }

    @Test
    fun inspectingNestedEntryCannotBypassNativeDependencyAtTheGameRoot() {
        val html = fixture("www/index.html")
        fixture("node_modules/extension/module.node")
        val nested = GameDirectoryScanner.inspectGame(dir, html)
        assertEquals(LaunchTrack.WINDOWS_WINE, nested.recommendedPreset.launchTrack)
        assertTrue(nested.webProbe.requiresWindowsFallback)
        assertTrue(nested.webProbe.fallbackReasonZh!!.contains(".node"))
    }

    @Test
    fun nestedElectronAndHtmlKeepTheirFilesystemAndVirtualPathsSeparate() {
        val file = archive("""{"files":{"index.html":{"offset":"3","size":6}}}""", path = "Edition/chs/resources/app.asar")
        assertEquals(listOf(file), GameDirectoryScanner.discoverExecutables(dir))
        val report = GameDirectoryScanner.inspectGame(dir, file)
        assertEquals("electron-asar", report.engine.engineId)
        assertEquals("Edition/chs/resources/app.asar", report.webProbe.asarRelativePath)
        assertEquals("index.html", report.webProbe.entryRelativePath)
        assertEquals("", report.webProbe.webRootRelativePath)
        assertEquals(LaunchTrack.NATIVE_WEBVIEW, report.recommendedPreset.launchTrack)
        file.delete()
        val page = fixture("Edition/chs/www/index.html")
        assertEquals(listOf(page), GameDirectoryScanner.discoverExecutables(dir))
        val plain = GameDirectoryScanner.inspectGame(dir, page)
        assertEquals("html5", plain.engine.engineId)
        assertEquals("Edition/chs/www/index.html", plain.webProbe.entryRelativePath)
        assertEquals("Edition/chs/www", plain.webProbe.webRootRelativePath)
    }

    @Test
    fun rejectsUnreadableHtmlAndNativeDirectoryButNotUnrelatedWindowsGames() {
        assertEquals(WebGameKind.NONE, WebGameDetector.probe(dir).kind)
        fixture("www/js/rmmz_core.js")
        assertTrue(WebGameDetector.probe(dir).requiresWindowsFallback)
        val entry = fixture("www/index.html", "\u0000")
        assertTrue(WebGameDetector.probe(dir).requiresWindowsFallback)
        entry.writeText("<body>test</body>")
        fixture("www/native/plugin.node")
        assertTrue(WebGameDetector.probe(dir).fallbackReasonZh!!.contains(".node"))
        assertTrue(GameDirectoryScanner.discoverExecutables(dir).isEmpty())
    }
}
