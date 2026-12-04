package com.example.flacromaji

import com.example.flacromaji.lyrics.LyricsRepository
import com.example.flacromaji.lyrics.RomajiConverter
import com.example.flacromaji.model.FlacTrack
import com.example.flacromaji.model.LyricsSource
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets

class RomajiAndLyricsTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun sampleTrack(
        id: String = "ms_77",
        embeddedLyrics: String = "[00:01.00] 埋め込み歌詞"
    ) = FlacTrack(
        id = id,
        uriString = "content://media/external/audio/media/77",
        fileName = "song.flac",
        filePath = "",
        title = "Song",
        artist = "Artist",
        album = "Album",
        embeddedLyrics = embeddedLyrics
    )

    @Test
    fun romajiConverter_leavesIsReadyFalseWhenStreamFailsOrEmpty() {
        val store = RomajiConverter.DictionaryStore()
        assertFalse(store.isReady())

        store.ensureLoadedFromStream { throw IOException("corrupt asset") }
        assertFalse(store.isReady())

        store.ensureLoadedFromStream { ByteArrayInputStream(ByteArray(0)) }
        assertFalse(store.isReady())

        val validTsv = "桜\tサクラ\t2214\t名詞\n".toByteArray(StandardCharsets.UTF_8)
        store.ensureLoadedFromStream { ByteArrayInputStream(validTsv) }
        assertTrue(store.isReady())
        assertEquals("sakura", store.convertLoadedLine("桜").romaji)
    }

    @Test
    fun validateImportedLrc_rejectsBinaryAndBlankText_acceptsNormalAndLrcText() {
        assertNull(LyricsRepository.validateImportedLrc("   \n\t "))
        assertNull(LyricsRepository.validateImportedLrc("abc\u0000def"))
        val oversized = "a".repeat(600 * 1024)
        assertNull(LyricsRepository.validateImportedLrc(oversized))

        val normalized = LyricsRepository.validateImportedLrc("[00:10.00] 桜\r\n[00:12.00] さくら\r\n")
        assertNotNull(normalized)
        assertEquals("[00:10.00] 桜\n[00:12.00] さくら", normalized)
    }

    @Test
    fun resolveLyrics_prioritizesImportedSidecarAboveEmbeddedAndLrclib_andBelowManual() {
        val cacheDir = tempFolder.newFolder("lyrics_cache")
        val track = sampleTrack(embeddedLyrics = "[00:01.00] Embedded Line")
        val store = RomajiConverter.DictionaryStore().apply {
            ensureLoadedFromStream {
                ByteArrayInputStream("桜\tサクラ\t2214\t名詞\n".toByteArray(StandardCharsets.UTF_8))
            }
        }
        val converter: (String) -> RomajiConverter.ConvertedLine = { store.convertLoadedLine(it) }

        // 1. Cached LRCLIB is overridden when user imports SIDECAR_LRC via OpenDocument
        LyricsRepository.saveCachedLyricsInDir(cacheDir, track.id, LyricsSource.LRCLIB, "[00:02.00] LRCLIB Line")
        LyricsRepository.saveCachedLyricsInDir(cacheDir, track.id, LyricsSource.SIDECAR_LRC, "[00:03.00] Imported LRC")
        val fromSidecar = LyricsRepository.resolveLyricsInDir(
            cacheDir = cacheDir,
            track = track,
            autoFetchOnline = false,
            translateLang = "",
            convertLine = converter
        )
        assertEquals(LyricsSource.SIDECAR_LRC, fromSidecar.source)
        assertEquals("Imported LRC", fromSidecar.lines.first().original)

        // 2. Cached MANUAL overrides imported SIDECAR_LRC
        LyricsRepository.saveCachedLyricsInDir(cacheDir, track.id, LyricsSource.MANUAL, "[00:04.00] Manual Edit")
        val fromManual = LyricsRepository.resolveLyricsInDir(
            cacheDir = cacheDir,
            track = track,
            autoFetchOnline = false,
            translateLang = "",
            convertLine = converter
        )
        assertEquals(LyricsSource.MANUAL, fromManual.source)
        assertEquals("Manual Edit", fromManual.lines.first().original)

        // 3. Clearing cache falls back to EMBEDDED
        LyricsRepository.clearCachedLyricsInDir(cacheDir, track.id)
        val fromEmbedded = LyricsRepository.resolveLyricsInDir(
            cacheDir = cacheDir,
            track = track,
            autoFetchOnline = false,
            translateLang = "",
            convertLine = converter
        )
        assertEquals(LyricsSource.EMBEDDED, fromEmbedded.source)
        assertEquals("Embedded Line", fromEmbedded.lines.first().original)
    }

    @Test
    fun pruneLyricsCache_evictsOldestLrclibAndTranslationsOnly_preservingManualAndImportedSidecar() {
        val cacheDir = tempFolder.newFolder("prune_cache")

        fun writeJson(name: String, content: String, modifiedMs: Long): File {
            return File(cacheDir, name).apply {
                writeText(content, StandardCharsets.UTF_8)
                setLastModified(modifiedMs)
            }
        }

        val manual = writeJson(
            "m1_lyrics.json",
            JSONObject().put("source", LyricsSource.MANUAL.name).put("raw", "manual").toString(),
            1_000L
        )
        val sidecar = writeJson(
            "s1_lyrics.json",
            JSONObject().put("source", LyricsSource.SIDECAR_LRC.name).put("raw", "sidecar").toString(),
            2_000L
        )
        val lrclibOld = writeJson(
            "l1_lyrics.json",
            JSONObject().put("source", LyricsSource.LRCLIB.name).put("raw", "old lrc").toString(),
            3_000L
        )
        val translationOld = writeJson("l1_tr_id_abc.json", "[\"arti lama\"]", 4_000L)
        val lrclibNew = writeJson(
            "l2_lyrics.json",
            JSONObject().put("source", LyricsSource.LRCLIB.name).put("raw", "new lrc").toString(),
            5_000L
        )

        LyricsRepository.pruneLyricsCache(cacheDir, maxFiles = 3, maxBytes = 10_000L)

        assertTrue("MANUAL must survive pruning", manual.isFile)
        assertTrue("Imported SIDECAR_LRC must survive pruning", sidecar.isFile)
        assertFalse("Oldest LRCLIB should be evicted", lrclibOld.isFile)
        assertFalse("Oldest translation should be evicted", translationOld.isFile)
        assertTrue("Newest LRCLIB should remain within maxFiles=3", lrclibNew.isFile)
    }
}
