package io.github.caqingtgas.shioribox

import io.github.caqingtgas.shioribox.data.GameLibraryRepository
import io.github.caqingtgas.shioribox.diag.AppCrashTracker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
}
