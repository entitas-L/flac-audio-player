package com.example.flacromaji

import com.example.flacromaji.data.FlacLibraryScanner
import com.example.flacromaji.model.FlacTrack
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class FlacLibraryScannerCacheTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun sampleRow(
        id: String = "ms_10",
        sizeBytes: Long = 30_000_000L,
        dateModifiedSec: Long = 1_700_000_000L,
        titleNum: Int = 1
    ) = FlacLibraryScanner.MediaRow(
        id = id,
        uriString = "content://media/external/audio/media/${id.removePrefix("ms_")}",
        displayName = "track_$titleNum.flac",
        filePath = "/storage/emulated/0/Music/track_$titleNum.flac",
        sizeBytes = sizeBytes,
        dateModifiedSec = dateModifiedSec
    )

    private fun sampleTrack(row: FlacLibraryScanner.MediaRow, titleSuffix: String = ""): FlacTrack {
        return FlacTrack(
            id = row.id,
            uriString = row.uriString,
            fileName = row.displayName,
            filePath = row.filePath,
            title = "Song ${row.id}$titleSuffix",
            artist = "Aimer",
            album = "Sun Dance",
            albumArtist = "Aimer",
            date = "2019",
            genre = "J-Pop",
            trackNumber = "01",
            discNumber = "1",
            sampleRateHz = 96000,
            bitDepth = 24,
            channels = 2,
            durationMs = 245_000L,
            fileSizeBytes = row.sizeBytes,
            bitrateKbps = 2900,
            hasCover = true,
            coverMime = "image/jpeg",
            embeddedLyrics = "[00:01.00] 碧い瞳"
        )
    }

    @Test
    fun scanWithCache_reusesCachedTrackWhenSizeAndDateModifiedMatch() {
        val indexFile = File(tempFolder.root, "library_index_v1.json")
        val row = sampleRow()
        var parseCalls = 0

        val first = FlacLibraryScanner.scanWithCache(listOf(row), indexFile) { r ->
            parseCalls++
            sampleTrack(r)
        }
        assertEquals(1, parseCalls)
        assertEquals(1, first.size)
        assertTrue(indexFile.isFile)

        var secondParseCalls = 0
        val second = FlacLibraryScanner.scanWithCache(listOf(row), indexFile) { r ->
            secondParseCalls++
            sampleTrack(r)
        }
        assertEquals(0, secondParseCalls)
        assertEquals(1, second.size)
        assertEquals("Song ms_10", second[0].title)
        assertEquals("Aimer", second[0].artist)
        assertEquals(96000, second[0].sampleRateHz)
        assertEquals(24, second[0].bitDepth)
        assertEquals("[00:01.00] 碧い瞳", second[0].embeddedLyrics)
        assertTrue(second[0].hasCover)
    }

    @Test
    fun scanWithCache_reparsesTrackWhenDateModifiedOrSizeChanges() {
        val indexFile = File(tempFolder.root, "library_index_v1.json")
        val rowA = sampleRow(id = "ms_1", dateModifiedSec = 100L, sizeBytes = 1000L)
        val rowB = sampleRow(id = "ms_2", dateModifiedSec = 100L, sizeBytes = 2000L, titleNum = 2)

        FlacLibraryScanner.scanWithCache(listOf(rowA, rowB), indexFile) { r ->
            sampleTrack(r)
        }

        val modifiedB = rowB.copy(dateModifiedSec = 200L)
        val parsedIds = mutableListOf<String>()
        val result = FlacLibraryScanner.scanWithCache(listOf(rowA, modifiedB), indexFile) { r ->
            parsedIds.add(r.id)
            sampleTrack(r, titleSuffix = " v2")
        }

        assertEquals(listOf("ms_2"), parsedIds)
        assertEquals("Song ms_1", result.first { it.id == "ms_1" }.title)
        assertEquals("Song ms_2 v2", result.first { it.id == "ms_2" }.title)
    }

    @Test
    fun scanWithCache_prunesDeletedTracksAndRecoversFromCorruptIndex() {
        val indexFile = File(tempFolder.root, "library_index_v1.json")
        val row1 = sampleRow(id = "ms_1")
        val row2 = sampleRow(id = "ms_2", titleNum = 2)

        FlacLibraryScanner.scanWithCache(listOf(row1, row2), indexFile) { r -> sampleTrack(r) }
        val afterPrune = FlacLibraryScanner.scanWithCache(listOf(row1), indexFile) { r -> sampleTrack(r) }
        assertEquals(listOf("ms_1"), afterPrune.map { it.id })
        assertFalse(indexFile.readText().contains("ms_2"))

        indexFile.writeText("{corrupt json!!!")
        var reparsed = 0
        val recovered = FlacLibraryScanner.scanWithCache(listOf(row1), indexFile) { r ->
            reparsed++
            sampleTrack(r)
        }
        assertEquals(1, reparsed)
        assertEquals(1, recovered.size)
        assertEquals("Song ms_1", recovered[0].title)
    }
}
