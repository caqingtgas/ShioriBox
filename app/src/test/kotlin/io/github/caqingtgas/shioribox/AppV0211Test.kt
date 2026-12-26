package io.github.caqingtgas.shioribox

import io.github.caqingtgas.shioribox.core.model.PeArchitecture
import io.github.caqingtgas.shioribox.core.model.PeInspectionResult
import io.github.caqingtgas.shioribox.core.model.RendererBackend
import io.github.caqingtgas.shioribox.core.model.WineRuntimeMode
import io.github.caqingtgas.shioribox.data.GameLibraryRepository
import io.github.caqingtgas.shioribox.diag.AppCrashTracker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.InputStream

class AppV0211Test {

    @Test
    fun readStreamHeadAndTailUtf8_smallAndExactInputsReturnUntouched() {
        assertEquals("", AppCrashTracker.readStreamHeadAndTailUtf8(ByteArrayInputStream(ByteArray(0))))

        val shortText = "\"main\" prio=5 tid=1 Runnable\nWaiting Channels: none\n"
        val shortResult = AppCrashTracker.readStreamHeadAndTailUtf8(
            ByteArrayInputStream(shortText.toByteArray(Charsets.UTF_8)),
            headBytes = 44 * 1024,
            tailBytes = 20 * 1024,
        )
        assertEquals(shortText, shortResult)
        assertFalse(shortResult.contains("omitted"))

        // Multi-byte CJK straddling the headBytes boundary when total <= headBytes + tailBytes must stay intact.
        val straddlingText = "A".repeat(10) + "栞匣测试" + "B".repeat(10)
        val straddlingBytes = straddlingText.toByteArray(Charsets.UTF_8)
        val exactResult = AppCrashTracker.readStreamHeadAndTailUtf8(
            ByteArrayInputStream(straddlingBytes),
            headBytes = 11, // Cuts inside first 3-byte CJK character
            tailBytes = straddlingBytes.size - 11,
        )
        assertEquals(straddlingText, exactResult)
        assertFalse(exactResult.contains("omitted"))
        assertFalse(exactResult.contains('\uFFFD'))
    }

    @Test
    fun readStreamHeadAndTailUtf8_largeTracePreservesHead44KiBAndTail20KiB() {
        val headBytes = 44 * 1024
        val tailBytes = 20 * 1024
        val mainHeader = "\"main\" prio=5 tid=1 Blocked\n  at android.os.BinderProxy.transactNative(Native Method)\n"
        val waitingFooter = "\nWaiting Channels:\n  1234 main -> futex_wait_queue\n"
        val headPayload = mainHeader + "H".repeat(headBytes - mainHeader.toByteArray(Charsets.UTF_8).size)
        val omittedMiddle = "M".repeat(50 * 1024)
        val tailPayload = "T".repeat(tailBytes - waitingFooter.toByteArray(Charsets.UTF_8).size) + waitingFooter
        val fullTrace = headPayload + omittedMiddle + tailPayload

        val result = AppCrashTracker.readStreamHeadAndTailUtf8(
            ByteArrayInputStream(fullTrace.toByteArray(Charsets.UTF_8)),
            headBytes = headBytes,
            tailBytes = tailBytes,
        )

        val expectedMarker = "\n[... omitted ${omittedMiddle.length} bytes ...]\n"
        assertTrue(result.startsWith(headPayload))
        assertTrue(result.contains(mainHeader))
        assertTrue(result.contains(expectedMarker))
        assertTrue(result.endsWith(tailPayload))
        assertTrue(result.contains("Waiting Channels:"))
        assertEquals(headPayload + expectedMarker + tailPayload, result)
    }

    @Test
    fun readStreamHeadAndTailUtf8_handlesMultiByteUtf8BoundariesCleanly() {
        // Test all 3 cut offsets for 3-byte CJK chars and 4-byte supplementary emoji chars.
        val cjkBlock = "栞".repeat(120) // 360 bytes
        for (headBudget in listOf(10, 11, 12)) {
            for (tailBudget in listOf(10, 11, 12)) {
                val out = AppCrashTracker.readStreamHeadAndTailUtf8(
                    ByteArrayInputStream(cjkBlock.toByteArray(Charsets.UTF_8)),
                    headBytes = headBudget,
                    tailBytes = tailBudget,
                )
                assertFalse("Unexpected replacement char for head=$headBudget tail=$tailBudget", out.contains('\uFFFD'))
                assertTrue(out.contains("\n[... omitted "))
                assertTrue(out.contains(" bytes ...]\n"))
                val parts = out.split(Regex("\n\\[\\.\\.\\. omitted \\d+ bytes \\.\\.\\.]\n"))
                assertEquals(2, parts.size)
                assertTrue(parts[0].all { it == '栞' })
                assertTrue(parts[1].all { it == '栞' })
                assertEquals((headBudget / 3), parts[0].length)
                assertEquals((tailBudget / 3), parts[1].length)
            }
        }

        val emojiBlock = "\uD83D\uDCDA".repeat(80) // 4 bytes each = 320 bytes
        for (headBudget in listOf(9, 10, 11, 12)) {
            for (tailBudget in listOf(9, 10, 11, 12)) {
                val out = AppCrashTracker.readStreamHeadAndTailUtf8(
                    ByteArrayInputStream(emojiBlock.toByteArray(Charsets.UTF_8)),
                    headBytes = headBudget,
                    tailBytes = tailBudget,
                )
                assertFalse("Unexpected replacement char for emoji head=$headBudget tail=$tailBudget", out.contains('\uFFFD'))
                assertTrue(out.contains("\n[... omitted "))
            }
        }
    }

    @Test
    fun readStreamHeadAndTailUtf8_enforcesBoundedScanOverFourMiB() {
        val totalStreamSize = 5 * 1024 * 1024
        val prefix = "\"main\" prio=5 tid=1 Native\n".toByteArray(Charsets.UTF_8)
        var bytesDelivered = 0
        val streaming = object : InputStream() {
            override fun read(): Int {
                if (bytesDelivered >= totalStreamSize) return -1
                val b = if (bytesDelivered < prefix.size) prefix[bytesDelivered].toInt() and 0xFF else 'Z'.code
                bytesDelivered++
                return b
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (bytesDelivered >= totalStreamSize) return -1
                val count = minOf(len, totalStreamSize - bytesDelivered)
                for (i in 0 until count) {
                    val pos = bytesDelivered + i
                    b[off + i] = if (pos < prefix.size) prefix[pos] else 'Z'.code.toByte()
                }
                bytesDelivered += count
                return count
            }
        }

        val result = AppCrashTracker.readStreamHeadAndTailUtf8(
            input = streaming,
            headBytes = 64,
            tailBytes = 32,
        )
        assertTrue(bytesDelivered <= 4 * 1024 * 1024 + 1)
        assertTrue(result.startsWith("\"main\" prio=5 tid=1 Native\n"))
        assertTrue(result.contains("+ bytes ...]"))
        assertTrue(result.endsWith("Z".repeat(32)))
    }

    @Test
    fun shouldBackfillUnityVirtualDesktop_appliesOnceToUnityOnlyAndRespectsUserOverride() {
        assertTrue(
            GameLibraryRepository.shouldBackfillUnityVirtualDesktop(
                engineId = "unity",
                currentVirtualDesktop = false,
                alreadyMigratedIds = emptySet(),
                entryId = "game-unity-1",
            ),
        )
        assertTrue(
            GameLibraryRepository.shouldBackfillUnityVirtualDesktop(
                engineId = "Unity",
                currentVirtualDesktop = false,
                alreadyMigratedIds = setOf("other-game"),
                entryId = "game-unity-2",
            ),
        )

        // Non-Unity entries must never be touched.
        for (nonUnityEngine in listOf("kirikiri", "krkrz", "generic-win32", "renpy", "rpgmaker-mv", "")) {
            assertFalse(
                "Expected false for engine=$nonUnityEngine",
                GameLibraryRepository.shouldBackfillUnityVirtualDesktop(
                    engineId = nonUnityEngine,
                    currentVirtualDesktop = false,
                    alreadyMigratedIds = emptySet(),
                    entryId = "game-non-unity",
                ),
            )
        }

        // Already migrated (or explicitly toggled off by user) must stay untouched.
        assertFalse(
            GameLibraryRepository.shouldBackfillUnityVirtualDesktop(
                engineId = "unity",
                currentVirtualDesktop = false,
                alreadyMigratedIds = setOf("game-unity-1"),
                entryId = "game-unity-1",
            ),
        )

        // Already enabled needs no backfill write.
        assertFalse(
            GameLibraryRepository.shouldBackfillUnityVirtualDesktop(
                engineId = "unity",
                currentVirtualDesktop = true,
                alreadyMigratedIds = emptySet(),
                entryId = "game-unity-1",
            ),
        )
    }

    @Test
    fun resolveD3d9DxvkBackfillTarget_upgradesD3d9OnceOnAdrenoAndRespectsExclusions() {
        val d3d9Pe = PeInspectionResult(
            isValidPe = true,
            architecture = PeArchitecture.X86_32,
            usesDirect3d9 = true,
            requiresD3dx9 = true,
        )
        val pureGdiPe = PeInspectionResult(isValidPe = true, architecture = PeArchitecture.X86_32)
        val packed32Pe = PeInspectionResult(isValidPe = false, architecture = PeArchitecture.X86_32)
        val validPacked32Pe = PeInspectionResult(isValidPe = true, architecture = PeArchitecture.X86_32, isPacked = true)
        val unity64Pe = PeInspectionResult(isValidPe = true, architecture = PeArchitecture.X86_64, usesDirect3d11 = true)
        val unrealArm64Pe = PeInspectionResult(isValidPe = true, architecture = PeArchitecture.ARM64)

        // Pre-upgrade 64-bit Unity/Unreal entries manually set to WINED3D must NEVER be switched back to DXVK.
        assertNull(
            GameLibraryRepository.resolveD3d9DxvkBackfillTarget(
                engineId = "unity",
                currentRenderer = RendererBackend.WINED3D.name,
                pe = unity64Pe,
                isRegistryHelper = false,
                gpuRenderer = "Adreno (TM) 740",
                alreadyMigratedIds = emptySet(),
                entryId = "entry-unity64-manual-wined3d",
            ),
        )
        assertNull(
            GameLibraryRepository.resolveD3d9DxvkBackfillTarget(
                engineId = "unreal",
                currentRenderer = RendererBackend.WINED3D.name,
                pe = unrealArm64Pe,
                isRegistryHelper = false,
                gpuRenderer = "Adreno (TM) 740",
                alreadyMigratedIds = emptySet(),
                entryId = "entry-unreal64-manual-wined3d",
            ),
        )

        assertEquals(
            RendererBackend.DXVK_SAREK,
            GameLibraryRepository.resolveD3d9DxvkBackfillTarget(
                engineId = "ai6win",
                currentRenderer = RendererBackend.WINED3D.name,
                pe = d3d9Pe,
                isRegistryHelper = false,
                gpuRenderer = "Adreno (TM) 735",
                alreadyMigratedIds = emptySet(),
                entryId = "entry-1",
            ),
        )
        assertEquals(
            RendererBackend.DXVK_SAREK,
            GameLibraryRepository.resolveD3d9DxvkBackfillTarget(
                engineId = "generic-win32",
                currentRenderer = RendererBackend.WINED3D.name,
                pe = d3d9Pe,
                isRegistryHelper = false,
                gpuRenderer = "Adreno (TM) 650",
                alreadyMigratedIds = emptySet(),
                entryId = "entry-2",
            ),
        )
        assertEquals(
            RendererBackend.DXVK_SAREK,
            GameLibraryRepository.resolveD3d9DxvkBackfillTarget(
                engineId = "ai6win",
                currentRenderer = RendererBackend.WINED3D.name,
                pe = packed32Pe,
                isRegistryHelper = false,
                gpuRenderer = "Adreno (TM) 735",
                alreadyMigratedIds = emptySet(),
                entryId = "entry-3",
            ),
        )
        assertEquals(
            RendererBackend.DXVK_SAREK,
            GameLibraryRepository.resolveD3d9DxvkBackfillTarget(
                engineId = "ai6win",
                currentRenderer = RendererBackend.WINED3D.name,
                pe = validPacked32Pe,
                isRegistryHelper = false,
                gpuRenderer = "Adreno (TM) 740",
                alreadyMigratedIds = emptySet(),
                entryId = "entry-4",
            ),
        )
        assertEquals(
            RendererBackend.DXVK_SAREK,
            GameLibraryRepository.resolveD3d9DxvkBackfillTarget(
                engineId = "ai6win",
                currentRenderer = RendererBackend.WINED3D.name,
                pe = validPacked32Pe,
                isRegistryHelper = false,
                gpuRenderer = "Adreno (TM) 650",
                alreadyMigratedIds = emptySet(),
                entryId = "entry-5",
            ),
        )
        assertNull(
            GameLibraryRepository.resolveD3d9DxvkBackfillTarget(
                engineId = "ai6win",
                currentRenderer = RendererBackend.WINED3D.name,
                pe = validPacked32Pe,
                isRegistryHelper = true,
                gpuRenderer = "Adreno (TM) 740",
                alreadyMigratedIds = emptySet(),
                entryId = "entry-6-reg",
            ),
        )

        // Mali GPU, pure GDI, registry helpers, Chromium, already migrated, or non-WINED3D entries stay untouched.
        assertNull(
            GameLibraryRepository.resolveD3d9DxvkBackfillTarget(
                engineId = "ai6win",
                currentRenderer = RendererBackend.WINED3D.name,
                pe = d3d9Pe,
                isRegistryHelper = false,
                gpuRenderer = "Mali-G715",
                alreadyMigratedIds = emptySet(),
                entryId = "entry-mali",
            ),
        )
        assertNull(
            GameLibraryRepository.resolveD3d9DxvkBackfillTarget(
                engineId = "kirikiri",
                currentRenderer = RendererBackend.WINED3D.name,
                pe = pureGdiPe,
                isRegistryHelper = false,
                gpuRenderer = "Adreno (TM) 735",
                alreadyMigratedIds = emptySet(),
                entryId = "entry-gdi",
            ),
        )
        assertNull(
            GameLibraryRepository.resolveD3d9DxvkBackfillTarget(
                engineId = "ai6win",
                currentRenderer = RendererBackend.WINED3D.name,
                pe = packed32Pe,
                isRegistryHelper = true,
                gpuRenderer = "Adreno (TM) 735",
                alreadyMigratedIds = emptySet(),
                entryId = "entry-reg",
            ),
        )
        assertNull(
            GameLibraryRepository.resolveD3d9DxvkBackfillTarget(
                engineId = "generic-win32",
                currentRenderer = RendererBackend.WINED3D.name,
                pe = d3d9Pe,
                isRegistryHelper = false,
                isChromium = true,
                gpuRenderer = "Adreno (TM) 735",
                alreadyMigratedIds = emptySet(),
                entryId = "entry-chromium",
            ),
        )
        assertNull(
            GameLibraryRepository.resolveD3d9DxvkBackfillTarget(
                engineId = "ai6win",
                currentRenderer = RendererBackend.WINED3D.name,
                pe = d3d9Pe,
                isRegistryHelper = false,
                gpuRenderer = "Adreno (TM) 735",
                alreadyMigratedIds = setOf("entry-1"),
                entryId = "entry-1",
            ),
        )
        assertNull(
            GameLibraryRepository.resolveD3d9DxvkBackfillTarget(
                engineId = "systemnnn",
                currentRenderer = RendererBackend.CNC_DDRAW.name,
                pe = d3d9Pe,
                isRegistryHelper = false,
                gpuRenderer = "Adreno (TM) 735",
                alreadyMigratedIds = emptySet(),
                entryId = "entry-ddraw",
            ),
        )
    }

    @Test
    fun resolveSystemNnnCncAndD3d9SarekBackfillsRespectManualEditsAndScope() {
        val pureGdiPe = PeInspectionResult(isValidPe = true, architecture = PeArchitecture.X86_32)
        val d3d9Pe = PeInspectionResult(isValidPe = true, architecture = PeArchitecture.X86_32, usesDirect3d9 = true)
        val d3d11Pe32 = PeInspectionResult(isValidPe = true, architecture = PeArchitecture.X86_32, usesDirect3d11 = true)
        val d3d11Pe64 = PeInspectionResult(isValidPe = true, architecture = PeArchitecture.X86_64, usesDirect3d11 = true)
        val packedAi6Pe = PeInspectionResult(isValidPe = true, architecture = PeArchitecture.X86_32, isPacked = true)

        // SystemNNN legacy WINED3D migrates once to CNC_DDRAW and skips manual/prior/D3D/helper entries.
        assertEquals(
            RendererBackend.CNC_DDRAW,
            GameLibraryRepository.resolveSystemNnnCncBackfillTarget(
                engineId = "systemnnn",
                currentRenderer = RendererBackend.WINED3D.name,
                pe = pureGdiPe,
                isRegistryHelper = false,
                alreadyMigratedIds = emptySet(),
                priorManualOrBackfilledIds = emptySet(),
                entryId = "sys-1",
            ),
        )
        assertNull(
            GameLibraryRepository.resolveSystemNnnCncBackfillTarget(
                engineId = "systemnnn",
                currentRenderer = RendererBackend.WINED3D.name,
                pe = pureGdiPe,
                isRegistryHelper = false,
                alreadyMigratedIds = setOf("sys-1"),
                entryId = "sys-1",
            ),
        )
        assertNull(
            GameLibraryRepository.resolveSystemNnnCncBackfillTarget(
                engineId = "systemnnn",
                currentRenderer = RendererBackend.WINED3D.name,
                pe = pureGdiPe,
                isRegistryHelper = false,
                alreadyMigratedIds = emptySet(),
                priorManualOrBackfilledIds = setOf("sys-manual"),
                entryId = "sys-manual",
            ),
        )
        assertNull(
            GameLibraryRepository.resolveSystemNnnCncBackfillTarget(
                engineId = "systemnnn",
                currentRenderer = RendererBackend.WINED3D.name,
                pe = pureGdiPe,
                isRegistryHelper = false,
                isChromium = true,
                alreadyMigratedIds = emptySet(),
                entryId = "sys-chromium",
            ),
        )
        assertNull(
            GameLibraryRepository.resolveSystemNnnCncBackfillTarget(
                engineId = "systemnnn",
                currentRenderer = RendererBackend.WINED3D.name,
                pe = d3d9Pe,
                isRegistryHelper = false,
                alreadyMigratedIds = emptySet(),
                entryId = "sys-d3d9",
            ),
        )

        // Legacy 32-bit pure D3D9 / packed ai6win on DXVK_MODERN migrates once to DXVK_SAREK on Adreno,
        // while entries carrying the legacy v0.3.0 manual/backfill marker retain DXVK_MODERN.
        assertEquals(
            RendererBackend.DXVK_SAREK,
            GameLibraryRepository.resolveD3d9SarekBackfillTarget(
                engineId = "ai6win",
                currentRenderer = RendererBackend.DXVK_MODERN.name,
                pe = d3d9Pe,
                isRegistryHelper = false,
                gpuRenderer = "Adreno (TM) 740",
                alreadyMigratedIds = emptySet(),
                priorManualOrBackfilledIds = emptySet(),
                entryId = "d3d9-1",
            ),
        )
        assertNull(
            GameLibraryRepository.resolveD3d9SarekBackfillTarget(
                engineId = "ai6win",
                currentRenderer = RendererBackend.DXVK_MODERN.name,
                pe = d3d9Pe,
                isRegistryHelper = false,
                gpuRenderer = "Adreno (TM) 740",
                alreadyMigratedIds = emptySet(),
                priorManualOrBackfilledIds = setOf("d3d9-1"),
                entryId = "d3d9-1",
            ),
        )
        assertEquals(
            RendererBackend.DXVK_SAREK,
            GameLibraryRepository.resolveD3d9SarekBackfillTarget(
                engineId = "ai6win",
                currentRenderer = RendererBackend.DXVK_MODERN.name,
                pe = packedAi6Pe,
                isRegistryHelper = false,
                gpuRenderer = "Adreno (TM) 735",
                alreadyMigratedIds = emptySet(),
                entryId = "d3d9-packed",
            ),
        )
        assertNull(
            GameLibraryRepository.resolveD3d9SarekBackfillTarget(
                engineId = "ai6win",
                currentRenderer = RendererBackend.DXVK_MODERN.name,
                pe = d3d9Pe,
                isRegistryHelper = false,
                gpuRenderer = "Adreno (TM) 740",
                alreadyMigratedIds = setOf("d3d9-1"),
                entryId = "d3d9-1",
            ),
        )
        assertNull(
            GameLibraryRepository.resolveD3d9SarekBackfillTarget(
                engineId = "generic-win32",
                currentRenderer = RendererBackend.DXVK_MODERN.name,
                pe = d3d11Pe32,
                isRegistryHelper = false,
                gpuRenderer = "Adreno (TM) 740",
                alreadyMigratedIds = emptySet(),
                entryId = "d3d11-32",
            ),
        )
        assertNull(
            GameLibraryRepository.resolveD3d9SarekBackfillTarget(
                engineId = "unity",
                currentRenderer = RendererBackend.DXVK_MODERN.name,
                pe = d3d11Pe64,
                isRegistryHelper = false,
                gpuRenderer = "Adreno (TM) 740",
                alreadyMigratedIds = emptySet(),
                entryId = "d3d11-64",
            ),
        )
        assertNull(
            GameLibraryRepository.resolveD3d9SarekBackfillTarget(
                engineId = "ai6win",
                currentRenderer = RendererBackend.WINED3D.name,
                pe = d3d9Pe,
                isRegistryHelper = false,
                gpuRenderer = "Adreno (TM) 740",
                alreadyMigratedIds = emptySet(),
                entryId = "manual-wined3d",
            ),
        )

        // env_snapshot.txt hotfix status formatter.
        assertEquals(
            "hotfixRulesVersion=2026122502 builtinBaseline=2026122501 quarantinedVersion=none",
            GameLibraryRepository.formatHotfixRulesStatusLine(2026122502L, 2026122501L, null),
        )
        assertEquals(
            "hotfixRulesVersion=builtin builtinBaseline=2026122501 quarantinedVersion=2026122509",
            GameLibraryRepository.formatHotfixRulesStatusLine(null, 2026122501L, 2026122509L),
        )

        // Legacy 32-bit cross-process launcher migrates once from WOW64_BOX64 -> ARM64EC_FEX only when
        // ARM64EC+FEX is installed, respecting prior manual overrides and skipping registry helpers.
        assertEquals(
            WineRuntimeMode.ARM64EC_FEX,
            GameLibraryRepository.resolveCrossProcessLauncherArm64EcBackfillTarget(
                currentWineRuntime = WineRuntimeMode.WOW64_BOX64.name,
                isCrossProcessLauncher = true,
                isRegistryHelper = false,
                arm64EcReady = true,
                alreadyMigratedIds = emptySet(),
                entryId = "launcher-1",
            ),
        )
        assertNull(
            GameLibraryRepository.resolveCrossProcessLauncherArm64EcBackfillTarget(
                currentWineRuntime = WineRuntimeMode.WOW64_BOX64.name,
                isCrossProcessLauncher = true,
                isRegistryHelper = false,
                arm64EcReady = false,
                alreadyMigratedIds = emptySet(),
                entryId = "launcher-no-arm64",
            ),
        )
        assertNull(
            GameLibraryRepository.resolveCrossProcessLauncherArm64EcBackfillTarget(
                currentWineRuntime = WineRuntimeMode.WOW64_BOX64.name,
                isCrossProcessLauncher = true,
                isRegistryHelper = false,
                arm64EcReady = true,
                alreadyMigratedIds = setOf("launcher-manual"),
                entryId = "launcher-manual",
            ),
        )
        assertNull(
            GameLibraryRepository.resolveCrossProcessLauncherArm64EcBackfillTarget(
                currentWineRuntime = WineRuntimeMode.ARM64EC_FEX.name,
                isCrossProcessLauncher = true,
                isRegistryHelper = false,
                arm64EcReady = true,
                alreadyMigratedIds = emptySet(),
                entryId = "launcher-already-arm64",
            ),
        )
        assertNull(
            GameLibraryRepository.resolveCrossProcessLauncherArm64EcBackfillTarget(
                currentWineRuntime = WineRuntimeMode.WOW64_BOX64.name,
                isCrossProcessLauncher = false,
                isRegistryHelper = false,
                arm64EcReady = true,
                alreadyMigratedIds = emptySet(),
                entryId = "regular-game",
            ),
        )
        assertNull(
            GameLibraryRepository.resolveCrossProcessLauncherArm64EcBackfillTarget(
                currentWineRuntime = WineRuntimeMode.WOW64_BOX64.name,
                isCrossProcessLauncher = true,
                isRegistryHelper = true,
                arm64EcReady = true,
                alreadyMigratedIds = emptySet(),
                entryId = "reg-helper",
            ),
        )
    }
}
