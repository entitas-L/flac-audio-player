package com.example.flacromaji

import com.example.flacromaji.model.FlacTrack
import com.example.flacromaji.model.LyricLine
import com.example.flacromaji.ui.PlayerViewModel
import org.junit.Assert.assertEquals
import org.junit.Test

class PlayerLogicTest {

    private fun line(idx: Int, timeMs: Long?, text: String = "line $idx") = LyricLine(
        index = idx,
        timeMs = timeMs,
        original = text,
        romaji = "",
        hiragana = "",
        segments = emptyList(),
        isJapanese = false
    )

    private fun track(id: String) = FlacTrack(
        id = id,
        uriString = "content://media/external/audio/media/${id.removePrefix("ms_")}",
        fileName = "$id.flac",
        title = "Title $id",
        artist = "Artist",
        album = "Album"
    )

    @Test
    fun findActiveLyricIndex_handlesEmptyUnsyncedLeadWindowDuplicatesAndBoundaries() {
        assertEquals(-1, PlayerViewModel.findActiveLyricIndex(emptyList(), 5000L))

        val unsynced = listOf(line(0, null), line(1, null))
        assertEquals(-1, PlayerViewModel.findActiveLyricIndex(unsynced, 5000L))

        val mixedWithDuplicates = listOf(
            line(0, null, "Intro"),
            line(1, 1000L),
            line(2, 2000L),
            line(3, 2000L),
            line(4, null, "Break"),
            line(5, 5000L)
        )

        // Before first timestamp minus 150ms lead
        assertEquals(-1, PlayerViewModel.findActiveLyricIndex(mixedWithDuplicates, 800L))
        // Within 150ms lead window of 1000ms
        assertEquals(1, PlayerViewModel.findActiveLyricIndex(mixedWithDuplicates, 850L))
        // Duplicate timestamp chooses last matching line
        assertEquals(3, PlayerViewModel.findActiveLyricIndex(mixedWithDuplicates, 2000L))
        // Between duplicate and 5000ms (with intervening null)
        assertEquals(3, PlayerViewModel.findActiveLyricIndex(mixedWithDuplicates, 4800L))
        // Past last timestamp
        assertEquals(5, PlayerViewModel.findActiveLyricIndex(mixedWithDuplicates, 10_000L))
    }

    @Test
    fun buildQueueSlice_includesTargetTrackEvenWhenFilteredOutAndComputesStartIndex() {
        val t1 = track("ms_1")
        val t2 = track("ms_2")
        val t3 = track("ms_3")

        val (existingQueue, idxExisting) = PlayerViewModel.buildQueueSlice(listOf(t1, t2, t3), t2)
        assertEquals(listOf(t1, t2, t3), existingQueue)
        assertEquals(1, idxExisting)

        val picked = track("uri_99")
        val (prependedQueue, idxPicked) = PlayerViewModel.buildQueueSlice(listOf(t1, t2), picked)
        assertEquals(listOf(picked, t1, t2), prependedQueue)
        assertEquals(0, idxPicked)
    }
}
