package com.example.flacromaji

import com.example.flacromaji.model.EqBandState
import com.example.flacromaji.model.FlacTrack
import com.example.flacromaji.model.LyricLine
import com.example.flacromaji.model.PlayerUiState
import com.example.flacromaji.ui.PlaybackSessionCoordinator
import com.example.flacromaji.ui.PlayerViewModel
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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

    @Test
    fun playbackSessionCoordinator_retainsColdStartArtworkUntilControllerConnects_andDropsStaleTrack() {
        val coordinator = PlaybackSessionCoordinator()
        val trackA = track("uri_10")
        val trackB = track("uri_20")
        val artA = byteArrayOf(1, 2, 3, 4)

        // Cold-start play before MediaController connects buffers pending play
        assertFalse(coordinator.requestPlay(trackA, autoPlay = true, controllerConnected = false))

        // Cover extraction finishes before MediaController connects -> retained in coordinator
        assertNull(
            coordinator.handleEncodedArtwork(
                activeTrackId = trackA.id,
                trackId = trackA.id,
                artBytes = artA,
                controllerConnected = false
            )
        )

        // When controller connects, queued track starts with retained artwork
        val queued = coordinator.takePendingPlay()
        assertEquals(trackA.id, queued?.track?.id)
        assertArrayEquals(artA, coordinator.consumePendingArtworkForStart(trackA.id))
        assertNull(coordinator.consumePendingArtworkForStart(trackA.id))

        // Rapid track switch A -> B before controller connects must discard A's buffered artwork
        assertFalse(coordinator.requestPlay(trackA, autoPlay = true, controllerConnected = false))
        coordinator.handleEncodedArtwork(trackA.id, trackA.id, artA, controllerConnected = false)
        coordinator.onTrackSelected(trackB.id)
        assertFalse(coordinator.requestPlay(trackB, autoPlay = true, controllerConnected = false))
        assertNull(coordinator.consumePendingArtworkForStart(trackA.id))
        assertNull(coordinator.consumePendingArtworkForStart(trackB.id))
    }

    @Test
    fun playbackSessionCoordinator_syncsEqUnavailabilityOnConnect_andPreservesLiveAudioSpecsOnReattach() {
        val coordinator = PlaybackSessionCoordinator()

        // Default PlayerUiState has eqAvailable=true; connecting with failed/0-band EQ must update UI state
        val initial = PlayerUiState()
        assertTrue(initial.eqAvailable)
        val synced = coordinator.syncEqualizerSnapshot(
            state = initial,
            available = false,
            enabled = false,
            preset = "Flat",
            bands = listOf(EqBandState(0, "60 Hz", 0, -1500, 1500))
        )
        assertFalse(synced.eqAvailable)

        // Scan reconciliation (resetPosition = false) for the currently playing mediaId keeps PlaybackService specs
        val track = track("ms_12").copy(sampleRateHz = 44100, bitDepth = 16, channels = 2)
        val preserved = coordinator.resolveAudioBadge(
            track = track,
            connectedMediaId = track.id,
            sessionSpecs = "96 kHz • 24-bit • Stereo",
            resetPosition = false
        )
        assertEquals("96 kHz • 24-bit • Stereo", preserved)

        // Explicit track tap (resetPosition = true) or different mediaId uses target track badge initially
        assertEquals(
            track.technicalBadge,
            coordinator.resolveAudioBadge(
                track = track,
                connectedMediaId = track.id,
                sessionSpecs = "96 kHz • 24-bit • Stereo",
                resetPosition = true
            )
        )
        assertEquals(
            track.technicalBadge,
            coordinator.resolveAudioBadge(
                track = track,
                connectedMediaId = "ms_other",
                sessionSpecs = "96 kHz • 24-bit • Stereo",
                resetPosition = false
            )
        )
    }
}
