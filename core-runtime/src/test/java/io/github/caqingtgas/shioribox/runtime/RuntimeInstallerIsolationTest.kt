package io.github.caqingtgas.shioribox.runtime

import io.github.caqingtgas.shioribox.core.locale.CjkProfileGenerator
import io.github.caqingtgas.shioribox.core.manifest.RuntimeCatalog
import io.github.caqingtgas.shioribox.core.manifest.Sha256Verifier
import io.github.caqingtgas.shioribox.core.model.WineRuntimeMode
import io.github.caqingtgas.shioribox.core.rules.HotfixRulesBundle
import io.github.caqingtgas.shioribox.core.rules.HotfixRulesHolder
import io.github.caqingtgas.shioribox.core.rules.HotfixRuntimeComponentOverride
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

internal fun File.writeFixture(value: String = "fixture"): File = apply {
    parentFile!!.mkdirs()
    writeText(value)
}

internal fun File.writeTar(entries: Map<String, String>, hardLink: Pair<String, String>? = null): File = apply {
    parentFile!!.mkdirs()
    TarArchiveOutputStream(outputStream()).use { archive ->
        entries.forEach { (path, text) ->
            val data = text.toByteArray()
            archive.putArchiveEntry(TarArchiveEntry(path).apply { size = data.size.toLong() })
            archive.write(data)
            archive.closeArchiveEntry()
        }
        hardLink?.let { (path, target) ->
            archive.putArchiveEntry(TarArchiveEntry(path, TarArchiveEntry.LF_LINK).apply { linkName = target })
            archive.closeArchiveEntry()
        }
    }
}

internal fun File.writeZip(entries: Map<String, String>): File = apply {
    ZipOutputStream(outputStream()).use { archive ->
        for ((name, content) in entries) {
            archive.putNextEntry(ZipEntry(name))
            archive.write(content.toByteArray())
            archive.closeEntry()
        }
    }
}

class RuntimeInstallerIsolationTest {
    @get:Rule val temp = TemporaryFolder()
    private val manager by lazy { ShioriRuntimeManager(temp.newFolder("files"), temp.newFolder("cache")) }
    private val fs get() = manager.files

    @Test
    fun legacyWrapperNeedsMatchingVersionAndDigestForBothEnginePlans() {
        val spec = RuntimeCatalog.effectiveComponents().single { it.id == "vulkan-wrapper" }
        val library = File(fs.getImageFsRoot(), "usr/lib/libvulkan_wrapper.so").writeFixture("legacy")
        fun assertNeedsUpgrade() {
            val status = manager.getStatus()
            assertTrue(spec.id in status.outdatedIds && spec.id in status.missingRequiredIds)
            assertFalse(spec.id in status.installedIds || spec.id in status.unverifiedCustomIds)
            for (mode in listOf(WineRuntimeMode.ARM64EC_FEX, WineRuntimeMode.WOW64_BOX64)) {
                assertTrue(spec in manager.missingComponentsFor(mode))
            }
        }
        assertNeedsUpgrade()
        File(fs.filesRootDir, "runtime_state.json").writeText(
            """{"installedVersions":{"vulkan-wrapper":"cmod-26f65e9"}}"""
        )
        assertNeedsUpgrade()
        fs.recordInstalled(spec.id, spec.version, true)
        assertNeedsUpgrade()
        fs.recordInstalled(spec.id, spec.version, true, "0".repeat(64))
        assertNeedsUpgrade()
        fs.recordInstalled(spec.id, "older", true, spec.expectedSha256)
        assertNeedsUpgrade()
        fs.recordInstalled(spec.id, spec.version, true, spec.expectedSha256)
        assertTrue(spec.id in manager.getStatus().installedIds)
        library.delete()
        assertFalse(spec.id in manager.getStatus().outdatedIds)
        assertTrue(spec.id in manager.getStatus().missingRequiredIds)
    }

    @Test
    fun onlineWrapperRepairStampsOnlyVerifiedDeploymentAndSurvivesRestart() = runBlocking {
        val id = "vulkan-wrapper"
        val path = "usr/lib/libvulkan_wrapper.so"
        fs.seedBase()
        fs.seedStack(true)
        fs.recordInstalled(id, "cmod-26f65e9", true)
        val archive = temp.newFile("wrapper.tar").writeTar(mapOf(path to "fixed"))
        val sha = Sha256Verifier.sha256Hex(archive)
        val previous = HotfixRulesHolder.current()
        try {
            HotfixRulesHolder.update(HotfixRulesBundle(
                rulesVersion = 2026122604,
                runtimeCatalogOverrides = listOf(HotfixRuntimeComponentOverride(id, expectedSha256 = sha)),
            ))
            assertFalse(manager.getStatus().isReadyToLaunch)
            withLocalHttpServer(archive.length(), { it.write(archive.readBytes()) }) { port ->
                val spec = manager.missingComponentsFor(WineRuntimeMode.ARM64EC_FEX).single()
                    .copy(urls = listOf("http://127.0.0.1:$port/wrapper"))
                assertEquals(id, spec.id)
                assertTrue(manager.installComponentOnline(spec.copy(expectedSha256 = "0".repeat(64))) {}.isFailure)
                assertEquals("fixture", File(fs.getImageFsRoot(), path).readText())
                assertTrue(id in manager.getStatus().outdatedIds)
                manager.installComponentOnline(spec) {}.getOrThrow()
            }
            val restarted = ShioriRuntimeManager(fs.filesRootDir, fs.cacheRootDir)
            assertEquals("fixed", File(fs.getImageFsRoot(), path).readText())
            assertEquals("fixed", File(fs.runtimes, "graphics/$id/$path").readText())
            assertEquals(sha, restarted.files.readState().installedSha256[id])
            assertTrue(restarted.getStatus().isReadyToLaunch)
            assertTrue(restarted.missingComponentsFor(WineRuntimeMode.ARM64EC_FEX).isEmpty())
            HotfixRulesHolder.update(previous)
            assertEquals(setOf(id), restarted.getStatus().outdatedIds)
        } finally {
            HotfixRulesHolder.update(previous)
        }
    }

    @Test
    fun legacyCustomWrapperSurvivesBaseReplacementAndIsExcludedFromRepair() {
        val id = "vulkan-wrapper"
        val path = "usr/lib/libvulkan_wrapper.so"
        val library = File(fs.getImageFsRoot(), path).writeFixture("custom")
        File(fs.filesRootDir, "runtime_state.json").writeText(
            """{"installedVersions":{"vulkan-wrapper":"local-custom"},"unverifiedCustomIds":["vulkan-wrapper"]}"""
        )
        val image = temp.newFile("imagefs.tar").writeTar(mapOf(path to "bundled"))
        manager.importLocalPackageFileBlocking(image, image.name)
        assertEquals("custom", library.readText())
        val status = manager.getStatus()
        assertTrue(id in status.installedIds && id in status.unverifiedCustomIds)
        assertFalse(id in status.outdatedIds)
        assertFalse(manager.missingComponentsFor(WineRuntimeMode.ARM64EC_FEX).any { it.id == id })
    }

    @Test
    fun imageReplacementFiltersProprietaryEntriesAndPreservesWineAndOverlays() = runBlocking {
        val image = temp.newFile("imagefs.tar").writeTar(mapOf(
            "usr/lib/base.so" to "new",
            "usr/share/fonts/truetype/ms/fake.ttf" to "skip",
            "usr/share/fonts/other/msyh.ttc" to "skip",
            "usr/share/fonts/other/OFL.ttf" to "keep",
            "opt/unrelated" to "not proton",
        ))
        for (arm in listOf(true, false)) File(manager.getWineRoot(arm), "bin/wine").writeFixture(archName(arm))
        fs.box64.writeFixture()
        val overlay = temp.newFile("wrapper.tar").writeTar(mapOf(
            "usr/lib/libvulkan_wrapper.so" to "wrapper", "usr/lib/libmain_hook.so" to "hook",
        ))
        manager.importLocalPackageFileBlocking(overlay, overlay.name)
        assertFalse("bionic-imagefs" in manager.getStatus().installedIds)
        manager.importLocalPackageFileBlocking(image, image.name)
        val root = manager.getImageFsRoot()
        assertFalse(File(root, "usr/share/fonts/truetype/ms").exists())
        assertFalse(File(root, "usr/share/fonts/other/msyh.ttc").exists())
        assertEquals("keep", File(root, "usr/share/fonts/other/OFL.ttf").readText())
        assertEquals("hook", File(root, "usr/lib/libmain_hook.so").readText())
        assertTrue(fs.box64.isFile)
        for (arm in listOf(true, false)) assertEquals(archName(arm), File(manager.getWineRoot(arm), "bin/wine").readText())
        fs.seedStack(false)
        val old = File(root, "usr/share/fonts/truetype/ms/old.ttf").writeFixture()
        manager.initializePrefixIfNeeded {}.getOrThrow()
        assertFalse(old.parentFile!!.exists())
    }

    @Test
    fun extractionBudgetsCountSkippedEntriesAndActualHardLinkBytes() {
        val data = mapOf("font" to "abc", "base" to "12345")
        val tar = temp.newFile("test.tar").writeTar(data, "alias" to "base")
        val zip = temp.newFile("test.zip").writeZip(data)
        assertTrue(runCatching {
            ArchiveExtractor.extractTarSafely(tar, temp.newFolder(), entryPathFilter = { it != "font" }, maxExtractedBytes = 12)
        }.exceptionOrNull() is IllegalArgumentException)
        assertTrue(runCatching {
            ArchiveExtractor.extractTarSafely(tar, temp.newFolder(), maxEntries = 2)
        }.exceptionOrNull() is IllegalArgumentException)
        assertTrue(runCatching {
            ArchiveExtractor.extractZipSafely(zip, temp.newFolder(), entryPathFilter = { it != "font" }, maxExtractedBytes = 7)
        }.exceptionOrNull() is IllegalArgumentException)
        assertTrue(runCatching {
            ArchiveExtractor.extractZipSafely(zip, temp.newFolder(), maxEntries = 1)
        }.exceptionOrNull() is IllegalArgumentException)
        val dest = temp.newFolder()
        ArchiveExtractor.extractTarSafely(tar, dest, entryPathFilter = { it != "font" }, maxExtractedBytes = 13)
        assertFalse(File(dest, "font").exists())
        assertEquals("12345", File(dest, "alias").readText())
        assertFalse(Files.isSameFile(File(dest, "base").toPath(), File(dest, "alias").toPath()))
    }

    @Test
    fun replacingAnOldHardlinkedTargetNeverTruncatesTheOriginal() {
        val root = temp.newFolder()
        val original = File(root, "template").writeFixture("clean")
        val overlay = File(root, "overlay")
        Files.createLink(overlay.toPath(), original.toPath())
        ArchiveExtractor.safeWriteBytesNoFollow(root, overlay, "changed".toByteArray())
        assertEquals("clean", original.readText())
        assertFalse(Files.isSameFile(original.toPath(), overlay.toPath()))
    }

    @Test
    fun eachOfSixFontFilesHasItsOwnVerifiedSlotAndCanGoMissing() {
        val fonts = CjkProfileGenerator.OPEN_SOURCE_FONT_FILES
        val payloads = fonts.keys.associateWith { id -> id.repeat(10_000) }
        val previous = HotfixRulesHolder.current()
        try {
            useFontDigests(payloads)
            for ((id, name) in fonts) {
                val font = temp.newFile(name).writeFixture(payloads.getValue(id))
                manager.importLocalPackageFileBlocking(font, name)
                val managed = File(fs.fonts, name)
                assertEquals(font.readText(), managed.readText())
                assertFalse(File(manager.getImageFsRoot(), "usr/share/fonts/$name").exists())
            }
            assertEquals(fonts.keys, manager.getStatus().installedFontIds)
            assertTrue(manager.getStatus().openSourceFontsReady)
            File(fs.fonts, fonts.getValue("biz-ud-mincho")).delete()
            assertEquals(fonts.keys - "biz-ud-mincho", manager.getStatus().installedFontIds)
            assertFalse(manager.getStatus().openSourceFontsReady)
            val fake = temp.newFile("unknown.ttf").writeFixture("not a pinned font")
            assertTrue(runCatching { manager.importLocalPackageFileBlocking(fake, fake.name) }.isFailure)
            assertEquals(payloads.getValue("noto-sans-cjk"), File(fs.fonts, fonts.getValue("noto-sans-cjk")).readText())
        } finally {
            HotfixRulesHolder.update(previous)
        }
    }

    private fun useFontDigests(payloads: Map<String, String>) {
        HotfixRulesHolder.update(HotfixRulesBundle(
            rulesVersion = 2026122603,
            runtimeCatalogOverrides = payloads.map { (id, text) ->
                HotfixRuntimeComponentOverride(id, version = "1.2.3",
                    urls = listOf("https://github.com/test/fonts/releases/download/1.2.3/font.ttf"),
                    expectedSha256 = Sha256Verifier.sha256Hex(text.toByteArray()))
            },
        ))
    }

    @Test
    fun wholePackIsValidatedBeforeFirstDeployment() {
        val id = "noto-sans-cjk"
        val text = "a".repeat(70_000)
        val digest = Sha256Verifier.sha256Hex(text.toByteArray())
        fun entry(key: String, name: String, size: Int = text.length, sha: String = digest) =
            """{"id":"$key","fileName":"$name","sizeBytes":$size,"sha256":"$sha"}"""
        val first = entry(id, "first.ttc")
        val previous = HotfixRulesHolder.current()
        try {
            useFontDigests(mapOf(id to text))
            val pack = temp.newFile("base.shioripack")
            fun write(entries: String, schema: Int = 1) {
                pack.writeZip(mapOf(
                    "shioripack.json" to """{"schemaVersion":$schema,"entries":[$entries]}""",
                    "first.ttc" to text, "other.ttc" to text,
                ))
            }
            val second = "noto-serif-cjk"
            val bad = listOf(
                2 to first,
                1 to "$first,${entry(id, "other.ttc")}",
                1 to "$first,${entry(second, "first.ttc")}",
                1 to "$first,${entry("unknown", "other.ttc")}",
                1 to "$first,${entry(second, "other.ttc", 5)}",
                1 to "$first,${entry(second, "other.ttc", sha = "0".repeat(64))}",
                1 to "$first,${entry(second, "other.ttc")}",
            )
            for ((schema, entries) in bad) {
                write(entries, schema)
                assertTrue(runCatching { manager.importLocalPackageFileBlocking(pack, pack.name) }.isFailure)
                assertTrue(manager.getStatus().installedFontIds.isEmpty())
            }
            write(first)
            manager.importLocalPackageFileBlocking(pack, pack.name)
            assertEquals(setOf(id), manager.getStatus().installedFontIds)
        } finally {
            HotfixRulesHolder.update(previous)
        }
    }

    @Test
    fun aMislabelledCleanImageCannotFallBackToCustomInstallation() {
        val archive = temp.newFile("clean.tar").writeTar(mapOf("usr/lib/fake" to "fake"))
        assertTrue(runCatching {
            manager.importLocalPackageFileBlocking(archive, RuntimeCatalog.CLEAN_IMAGEFS_FILENAME)
        }.isFailure)
        assertFalse(File(manager.getImageFsRoot(), "usr/lib/fake").exists())
    }

    @Test
    fun verifiedCleanImageStampOnlyMatchesItsOriginalBasePin() {
        val base = RuntimeCatalog.defaultComponents().single { it.id == "bionic-imagefs" }
        fs.recordInstalled(base.id, base.version, true, RuntimeCatalog.CLEAN_IMAGEFS_SHA256)
        val state = fs.readState()
        assertTrue(state.matchesPin(base))
        assertFalse(state.matchesPin(base.copy(expectedSha256 = "0".repeat(64))))
    }

    @Test
    fun originalTrailingSkipPredicateAndNewIncludeFilterRemainDistinct() {
        val tar = temp.newFile("filter.tar").writeTar(mapOf("A" to "a", "B" to "b"))
        val old = temp.newFolder()
        val current = temp.newFolder()
        ArchiveExtractor.extractTarSafely(tar, old) { name -> name == "A" }
        ArchiveExtractor.extractTarSafely(tar, current, entryPathFilter = { name -> name == "B" })
        assertEquals(listOf("B"), old.list()!!.toList())
        assertEquals(listOf("B"), current.list()!!.toList())
    }
}
