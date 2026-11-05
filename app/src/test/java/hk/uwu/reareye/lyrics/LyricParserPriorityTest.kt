package hk.uwu.reareye.lyrics

import io.github.proify.lyricon.lyric.model.RichLyricLine
import io.github.proify.lyricon.lyric.model.Song
import org.junit.Assert.*
import org.junit.Test

class LyricParserPriorityTest {
    private fun render(translation: String?, priority: Int = 1): String {
        val line = RichLyricLine().apply {
            begin = 1000L
            text = "original lyric"
            this.translation = translation
            roma = "romanized lyric"
        }
        return LyricParser().toLrc(
            Song().apply { lyrics = listOf(line) },
            displayMode = 7,
            displayPriority = priority,
        )
    }

    @Test fun translatedLineContainsOnlyTranslation() {
        val lrc = render("translated lyric")
        assertTrue(lrc.contains("[00:01.00]translated lyric"))
        assertFalse(lrc.contains("original lyric"))
        assertFalse(lrc.contains("romanized lyric"))
    }

    @Test fun missingOrBlankTranslationFallsBackToOriginal() {
        for (translation in listOf(null, "", "  ")) {
            val lrc = render(translation)
            assertTrue(lrc.contains("[00:01.00]original lyric"))
            assertFalse(lrc.contains("romanized lyric"))
        }
    }

    @Test fun mixedSongFallsBackPerLine() {
        val song = Song().apply {
            lyrics = listOf(
                RichLyricLine().apply { begin = 1000L; text = "first original"; translation = "first translation" },
                RichLyricLine().apply { begin = 2000L; text = "second original"; translation = " " },
            )
        }
        val lrc = LyricParser().toLrc(song, displayMode = 4, displayPriority = 1)
        assertTrue(lrc.contains("[00:01.00]first translation"))
        assertTrue(lrc.contains("[00:02.00]second original"))
        assertFalse(lrc.contains("first original"))
    }

    @Test fun originalPriorityIgnoresAvailableTranslation() {
        val lrc = render("translated lyric", 2)
        assertTrue(lrc.contains("original lyric"))
        assertFalse(lrc.contains("translated lyric"))
    }

    @Test fun manualModePreservesExistingSelections() {
        val lrc = render("translated lyric", 0)
        assertTrue(lrc.contains("original lyric"))
        assertTrue(lrc.contains("translated lyric"))
        assertTrue(lrc.contains("romanized lyric"))
    }
}
