package io.github.caqingtgas.shioribox.core

import io.github.caqingtgas.shioribox.core.locale.CjkProfileGenerator
import io.github.caqingtgas.shioribox.core.manifest.RuntimeCatalog
import io.github.caqingtgas.shioribox.core.manifest.RuntimeComponentType
import io.github.caqingtgas.shioribox.core.manifest.Sha256Verifier
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class RuntimeCatalogTest {
    @TempDir lateinit var temp: Path

    @Test
    fun catalogIdsMatchOfflinePackAndRendererPresets() {
        val catalog = RuntimeCatalog.defaultComponents()
        assertEquals(19, catalog.size)
        assertEquals(19, catalog.map { it.id }.toSet().size)
        val required = catalog.filter { it.requiredForMvp }.map { it.id }.toSet()
        assertEquals(
            setOf(
                "bionic-imagefs",
                "noto-sans-cjk",
                "noto-serif-cjk",
                "biz-ud-gothic",
                "biz-udp-gothic",
                "biz-ud-mincho",
                "biz-udp-mincho",
                "lavfilters-0.79.2-x86",
                "vulkan-wrapper",
                "mesa-zink-gl",
            ),
            required,
        )
        assertEquals(RuntimeCatalog.REQUIRED_BASE_IDS, required)
        assertEquals(setOf("proton-wine-11.0-7-arm64ec", "fexcore-2605"), RuntimeCatalog.ARM64EC_STACK_IDS)
        assertEquals(setOf("proton-10.0-4-x86_64", "box64-0.4.4"), RuntimeCatalog.WOW64_STACK_IDS)
        assertFalse(RuntimeCatalog.isWindowsRuntimeReady(required))
        assertFalse(RuntimeCatalog.isWindowsRuntimeReady(required + "fexcore-2605" + "proton-10.0-4-x86_64"))
        for (stack in listOf(RuntimeCatalog.ARM64EC_STACK_IDS, RuntimeCatalog.WOW64_STACK_IDS)) {
            assertTrue(RuntimeCatalog.isWindowsRuntimeReady(required + stack))
            assertFalse(RuntimeCatalog.isWindowsRuntimeReady(required + stack - "vulkan-wrapper"))
        }
        val fonts = catalog.filter { it.type == RuntimeComponentType.FONT_CJK }
        assertEquals(CjkProfileGenerator.OPEN_SOURCE_FONT_FILES, fonts.associate { it.id to it.urls.single().substringAfterLast('/') })
        assertTrue(fonts.all { it.requiredForMvp && it.licenseSpdx == "OFL-1.1" })
        assertEquals("1.11.0-sarek", catalog.single { it.id == "dxvk-1.11.1-sarek" }.version)
        assertEquals("tar-zst", catalog.single { it.id == "turnip" }.archiveFormat)
        val imagefs = catalog.single { it.type == RuntimeComponentType.IMAGEFS }
        assertEquals("split-tar-zst", imagefs.archiveFormat)
        assertTrue(imagefs.urls[0].endsWith(".00") && imagefs.urls[1].endsWith(".01"))
        val fexCore = catalog.single { it.type == RuntimeComponentType.FEXCORE }
        assertEquals("fexcore-2605", fexCore.id)
        assertFalse(fexCore.requiredForMvp)
        assertEquals("proton-wine-11.0-7-arm64ec", catalog[catalog.indexOf(fexCore) - 1].id)
        assertTrue(catalog.all { it.expectedSha256?.matches(Regex("[a-f0-9]{64}")) == true && it.urls.isNotEmpty() })

        // Optional DirectX 9.0c entry: strictly optional, pinned official Microsoft CDN URL, proprietary license.
        val dx9 = catalog.single { it.type == RuntimeComponentType.DIRECTX9 }
        assertEquals("directx9-jun2010", dx9.id)
        assertFalse(dx9.requiredForMvp)
        assertEquals(1, dx9.urls.size)
        assertTrue(dx9.urls.single().startsWith("https://download.microsoft.com/"))
        assertEquals("053f76dcbb28802e23341b6a787e3b0791c0fa5c8d4d011b1044172dbf89c73b", dx9.expectedSha256)
        assertEquals(100_275_120L, dx9.approxSizeBytes)
        assertEquals("Proprietary (Microsoft)", dx9.licenseSpdx)
        assertEquals("dx9-redist-exe", dx9.archiveFormat)

        // The separate Microsoft download is never part of the offline package.
        val openSource = catalog.filter { it.type != RuntimeComponentType.DIRECTX9 }
        assertEquals(18, openSource.size)
        assertTrue(openSource.flatMap { it.urls }.all { it.startsWith("https://") && "microsoft.com" !in it })
        assertTrue(openSource.none { "Proprietary" in it.licenseSpdx })
        assertEquals(setOf("dxvk-1.11.1-sarek", "dxvk-2.4.1"), catalog.filter { it.type == RuntimeComponentType.DXVK }.map { it.id }.toSet())
    }

    @Test
    fun sha256MatchesKnownAnswerAndRejectsBadOrMissingFile() {
        val bytes = "abc".toByteArray()
        val file = temp.resolve("fixture.bin").toFile().apply { writeBytes(bytes) }
        val digest = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        assertEquals(digest, Sha256Verifier.sha256Hex(bytes))
        assertEquals(digest, Sha256Verifier.sha256Hex(file))
        assertTrue(Sha256Verifier.verify(file, digest.uppercase()))
        assertFalse(Sha256Verifier.verify(file, ""))
        assertFalse(Sha256Verifier.verify(file, "0".repeat(64)))
        assertFalse(Sha256Verifier.verify(temp.resolve("missing").toFile(), digest))
        file.appendText("x")
        assertFalse(Sha256Verifier.verify(file, digest))
    }
}
