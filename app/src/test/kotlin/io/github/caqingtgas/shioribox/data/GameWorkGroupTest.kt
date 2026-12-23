package io.github.caqingtgas.shioribox.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class GameWorkGroupTest {

    private fun entry(
        id: String,
        dir: String,
        exe: String,
        title: String = "SampleStory",
        primary: Boolean = false,
        playSec: Long = 0L,
        lastPlayed: Long = 0L,
        addedAt: Long = 100L,
        cover: String? = null,
        icon: String? = null,
        label: String = "",
    ) = GameEntryEntity(
        id = id,
        title = title,
        gameDirPath = dir,
        executableName = exe,
        engineId = "catsystem2",
        engineDisplayName = "CatSystem2",
        playTimeSeconds = playSec,
        lastPlayedEpochMs = lastPlayed,
        addedAtEpochMs = addedAt,
        coverRelativePath = cover,
        extractedIconPath = icon,
        variantLabel = label,
        isPrimaryLaunch = primary,
    )

    @Test
    fun mergesSameDirectoryVariantsIntoSingleCardAndRespectsPrimary() {
        val orig = entry(
            id = "e1",
            dir = "/storage/emulated/0/Download/SampleStory",
            exe = "Story.exe",
            primary = false,
            playSec = 120L,
            lastPlayed = 500L,
            icon = "icons/story.png",
            label = "原版",
        )
        val chs = entry(
            id = "e2",
            dir = "/storage/emulated/0/Download/SampleStory",
            exe = "Story_CHS_release1.1.exe",
            primary = true,
            playSec = 91L,
            lastPlayed = 900L,
            icon = null,
            label = "汉化版",
        )
        val other = entry(
            id = "e3",
            dir = "/storage/emulated/0/Download/SecondStory",
            exe = "second.exe",
            title = "SecondStory",
            playSec = 30L,
            lastPlayed = 200L,
            cover = "cover.png",
        )

        val groups = GameWorkGroup.groupEntries(listOf(orig, chs, other))
        assertEquals(2, groups.size)

        val first = groups[0]
        assertEquals("SampleStory", first.title)
        assertEquals("e2", first.activeEntry.id)
        assertEquals(2, first.variants.size)
        assertEquals(211L, first.totalPlayTimeSeconds)
        assertEquals(900L, first.latestPlayedEpochMs)
        assertEquals("icons/story.png", first.extractedIconPath)
        assertNull(first.coverRelativePath)

        val second = groups[1]
        assertEquals("SecondStory", second.title)
        assertEquals("cover.png", second.coverRelativePath)
    }

    @Test
    fun fallsBackToMostRecentlyPlayedWhenNoPrimaryMarked() {
        val older = entry("a", "/g/a", "a.exe", lastPlayed = 100L, primary = false)
        val newer = entry("b", "/g/a", "b_chs.exe", lastPlayed = 300L, primary = false)

        val groups = GameWorkGroup.groupEntries(listOf(older, newer))
        assertEquals(1, groups.size)
        assertEquals("b", groups[0].activeEntry.id)
    }
}
