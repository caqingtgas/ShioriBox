package io.github.caqingtgas.shioribox.core

import io.github.caqingtgas.shioribox.core.manifest.RuntimeCatalog
import io.github.caqingtgas.shioribox.core.manifest.RuntimeComponentType
import java.io.File
import java.net.URI
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class RuntimeNoticesConsistencyTest {
    private val root = generateSequence(File("").absoluteFile) { it.parentFile }
        .first { File(it, "THIRD_PARTY_NOTICES.md").isFile }

    private data class Notice(
        val id: String,
        val version: String,
        val urls: List<String>,
        val sha256: String,
        val license: String,
    )

    private fun license(value: String) = when (val normalized = value.trim().lowercase()) {
        "sil open font license 1.1" -> "ofl-1.1"
        else -> normalized
    }

    private fun markdown(text: String): List<Notice> = text.lineSequence()
        .filter { it.startsWith("| `") }.map { line ->
            val fields = line.trim('|').split('|').map { it.trim().replace("`", "") }
            assertEquals(5, fields.size, line)
            Notice(fields[0], fields[1], fields[3].split("<br>"), fields[4], license(fields[2]))
        }.toList()

    private fun plain(text: String): List<Notice> = text.substringAfter("4. Separately Fetched")
        .split(Regex("""\r?\n\r?\n""")).filter { it.startsWith("[") }.map { block ->
            val lines = block.trim().lines()
            val id = lines.first().substringAfter('[').substringBefore(']')
            val version = lines.first().substringAfter("] ")
            val urls = lines.filter { it.startsWith("URL = ") }.map { it.removePrefix("URL = ") }
            val hash = lines.single { it.startsWith("SHA-256 = ") }.removePrefix("SHA-256 = ")
            val license = lines.single { it.startsWith("License = ") }.removePrefix("License = ")
            Notice(id, version, urls, hash, license(license))
        }

    @Test
    fun bothPublishedNoticesMatchEveryCatalogRecordAndSeparateMicrosoftDownload() {
        val expected = RuntimeCatalog.defaultComponents().map {
            Notice(it.id, it.version, it.urls, requireNotNull(it.expectedSha256), license(it.licenseSpdx))
        }.sortedBy { it.id }
        assertEquals(19, expected.size)
        val md = File(root, "THIRD_PARTY_NOTICES.md").readText()
        val txt = File(root, "app/src/main/assets/THIRD_PARTY_NOTICES.txt").readText()
        assertEquals(expected, markdown(md).sortedBy { it.id })
        assertEquals(expected, plain(txt).sortedBy { it.id })
        for ((text, heading) in listOf(md to "## 4. Optional", txt to "5. Optional")) {
            assertFalse(text.substringBefore(heading).contains("directx9-jun2010"))
            assertTrue(text.substringAfter(heading).contains("directx9-jun2010"))
        }
    }

    @Test
    fun offlineSanitizedDigestIsScopedToPinnedImageAndCannotReplaceOnlineDigest() {
        val script = File(root, "scripts/fetch-runtime-pack.sh").readText()
        val hash = RuntimeCatalog.CLEAN_IMAGEFS_SHA256
        val name = RuntimeCatalog.CLEAN_IMAGEFS_FILENAME
        val catalog = RuntimeCatalog.defaultComponents()
        val image = catalog.single { it.id == "bionic-imagefs" }
        assertTrue(script.contains("CLEAN_IMAGEFS_SHA256=$hash"))
        assertTrue(script.contains("clean_name=$name"))
        assertNotEquals(image.expectedSha256, hash)
        assertTrue(RuntimeCatalog.matchesOfflineDigest(image, name, hash))
        assertFalse(RuntimeCatalog.matchesOfflineDigest(image.copy(expectedSha256 = "f".repeat(64)), name, hash))
        assertFalse(RuntimeCatalog.matchesOfflineDigest(image, "imagefs.tar.zst", hash))
        assertFalse(RuntimeCatalog.matchesOfflineDigest(image, name, requireNotNull(image.expectedSha256)))
        for (spec in catalog.filterNot { it == image }) {
            assertFalse(RuntimeCatalog.matchesOfflineDigest(spec, name, hash))
        }
    }

    @Test
    fun githubRevisionsArePinnedAndOfflineInputsMatchTheCatalog() {
        val script = File(root, "scripts/fetch-runtime-pack.sh").readText()
        val inputs = script.lines().filter { it.startsWith("fetch_component ") }
        val components = RuntimeCatalog.defaultComponents().filterNot { it.type == RuntimeComponentType.DIRECTX9 }
        assertEquals(components.size, inputs.size)
        assertFalse(script.contains("download.microsoft.com"))
        for (component in components) {
            val line = inputs.single { it.startsWith("fetch_component " + component.id + " ") }
            val fields = line.split(' ')
            val group = when (component.id) {
                in RuntimeCatalog.REQUIRED_BASE_IDS -> "base"
                in RuntimeCatalog.ARM64EC_STACK_IDS -> "arm64ec"
                in RuntimeCatalog.WOW64_STACK_IDS -> "wow64"
                else -> "graphics"
            }
            assertEquals(group, fields[2], component.id)
            val name = component.urls.first().substringAfterLast('/').removeSuffix(".00")
            assertEquals(name, fields[3], component.id)
            assertEquals(component.expectedSha256, fields[4], component.id)
            assertEquals(component.urls, fields.drop(5), component.id)
            for (url in component.urls) {
                val uri = URI(url)
                val parts = uri.path.trimStart('/').split('/')
                when (uri.host) {
                    "raw.githubusercontent.com" -> assertTrue(parts[2].matches(Regex("[a-f0-9]{40}")), url)
                    "github.com" -> {
                        assertEquals(listOf("releases", "download"), parts.subList(2, 4))
                        assertFalse(parts[4] in setOf("main", "master", "latest"))
                    }
                    "downloads.gamenative.app" -> assertTrue(parts.last().any(Char::isDigit), url)
                    else -> fail<Unit>(url)
                }
            }
        }
    }
}
