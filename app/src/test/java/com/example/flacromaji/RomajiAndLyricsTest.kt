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
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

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

    @Test
    fun resolveLyrics_andForceFetch_doNotOverwriteImportedSidecarWrittenDuringInFlightFetch() {
        val cacheDir = tempFolder.newFolder("race_cache")
        val track = sampleTrack(id = "ms_91", embeddedLyrics = "")
        val store = RomajiConverter.DictionaryStore()
        val converter: (String) -> RomajiConverter.ConvertedLine = { store.convertLoadedLine(it) }
        val pool = Executors.newSingleThreadExecutor()

        try {
            val fetchStarted = CountDownLatch(1)
            val releaseFetch = CountDownLatch(1)

            val future = pool.submit<com.example.flacromaji.model.LyricsData> {
                LyricsRepository.resolveLyricsInDir(
                    cacheDir = cacheDir,
                    track = track,
                    autoFetchOnline = true,
                    translateLang = "",
                    convertLine = converter,
                    fetchOnline = {
                        fetchStarted.countDown()
                        releaseFetch.await(5, TimeUnit.SECONDS)
                        LyricsRepository.LrclibLookup.Found("[00:01.00] Stale LRCLIB Result")
                    }
                )
            }

            assertTrue(fetchStarted.await(5, TimeUnit.SECONDS))
            // User imports .lrc while LRCLIB HTTP call is still blocking
            LyricsRepository.saveCachedLyricsInDir(
                cacheDir = cacheDir,
                trackId = track.id,
                source = LyricsSource.SIDECAR_LRC,
                rawText = "[00:02.00] User Imported LRC"
            )
            releaseFetch.countDown()

            val resolved = future.get(5, TimeUnit.SECONDS)
            assertEquals(LyricsSource.SIDECAR_LRC, resolved.source)
            assertEquals("User Imported LRC", resolved.lines.first().original)

            // Subsequent load without network must still return SIDECAR_LRC
            val reloaded = LyricsRepository.resolveLyricsInDir(
                cacheDir = cacheDir,
                track = track,
                autoFetchOnline = false,
                translateLang = "",
                convertLine = converter
            )
            assertEquals(LyricsSource.SIDECAR_LRC, reloaded.source)
            assertEquals("User Imported LRC", reloaded.lines.first().original)

            // Cancelled auto-fetch when cache is empty must not persist LRCLIB on disk
            val emptyTrack = sampleTrack(id = "ms_92", embeddedLyrics = "")
            val cancelled = LyricsRepository.resolveLyricsInDir(
                cacheDir = cacheDir,
                track = emptyTrack,
                autoFetchOnline = true,
                translateLang = "",
                convertLine = converter,
                fetchOnline = { LyricsRepository.LrclibLookup.Found("[00:01.00] Cancelled Online") },
                shouldPersist = { false }
            )
            assertEquals(LyricsSource.NONE, cancelled.source)
            assertFalse(File(cacheDir, "${emptyTrack.id}_lyrics.json").exists())

            // forceFetchOnlineInDir must also respect user write that arrived mid-request
            val forceStarted = CountDownLatch(1)
            val releaseForce = CountDownLatch(1)
            val forceFuture = pool.submit<LyricsRepository.FetchResult> {
                LyricsRepository.forceFetchOnlineInDir(
                    cacheDir = cacheDir,
                    track = emptyTrack,
                    translateLang = "",
                    convertLine = converter,
                    fetchOnline = {
                        forceStarted.countDown()
                        releaseForce.await(5, TimeUnit.SECONDS)
                        LyricsRepository.LrclibLookup.Found("[00:01.00] Late Force Online")
                    }
                )
            }
            assertTrue(forceStarted.await(5, TimeUnit.SECONDS))
            LyricsRepository.saveCachedLyricsInDir(
                cacheDir = cacheDir,
                trackId = emptyTrack.id,
                source = LyricsSource.MANUAL,
                rawText = "[00:03.00] Manual Override"
            )
            releaseForce.countDown()

            val forceResult = forceFuture.get(5, TimeUnit.SECONDS)
            assertFalse(forceResult.found)
            assertEquals(LyricsSource.MANUAL, forceResult.data.source)
            assertEquals("Manual Override", forceResult.data.lines.first().original)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun readAndValidateImportedLrc_stopsReadingStreamBeyondLimitWithoutReadingEntireFile() {
        val totalStreamBytes = 5 * 1024 * 1024 // 5 MB pseudo-binary file
        val bytesRead = AtomicInteger(0)
        val guardStream = object : InputStream() {
            override fun read(): Int {
                val b = ByteArray(1)
                val n = read(b, 0, 1)
                return if (n < 0) -1 else (b[0].toInt() and 0xFF)
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                val current = bytesRead.get()
                if (current >= totalStreamBytes) return -1
                if (current > 600 * 1024) {
                    throw AssertionError("Stream reader consumed too many bytes without aborting: $current")
                }
                val chunk = minOf(len, totalStreamBytes - current)
                java.util.Arrays.fill(b, off, off + chunk, 'a'.code.toByte())
                bytesRead.addAndGet(chunk)
                return chunk
            }
        }

        val largeResult = LyricsRepository.readAndValidateImportedLrc(guardStream)
        assertEquals(LyricsRepository.ImportedLrcReadResult.TooLarge, largeResult)
        assertTrue("Expected bounded read <= 540 KB, got ${bytesRead.get()}", bytesRead.get() <= 540 * 1024)

        val validBytes = "[00:10.00] 桜\r\n".toByteArray(StandardCharsets.UTF_8)
        assertEquals(
            LyricsRepository.ImportedLrcReadResult.Valid("[00:10.00] 桜"),
            LyricsRepository.readAndValidateImportedLrc(ByteArrayInputStream(validBytes))
        )

        val binaryBytes = byteArrayOf(0x41, 0x00, 0x42)
        assertEquals(
            LyricsRepository.ImportedLrcReadResult.InvalidFormat,
            LyricsRepository.readAndValidateImportedLrc(ByteArrayInputStream(binaryBytes))
        )
    }
}
