package com.example.flacromaji.lyrics

import android.content.Context
import android.util.Log
import com.example.flacromaji.model.FlacTrack
import com.example.flacromaji.model.LyricLine
import com.example.flacromaji.model.LyricsData
import com.example.flacromaji.model.LyricsSource
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicLong

object LyricsRepository {

    private const val TAG = "LyricsRepository"
    private const val MAX_IMPORTED_LRC_BYTES = 512 * 1024
    private const val DEFAULT_MAX_CACHE_FILES = 150
    private const val DEFAULT_MAX_CACHE_BYTES = 5L * 1024L * 1024L

    private val LRC_TIME_REGEX = Regex("""\[(\d{1,3}):(\d{2})(?:[.:](\d{1,3}))?]""")
    private val LRC_META_REGEX = Regex("""^\[(ti|ar|al|au|by|length|offset|re|ve):(.*)]$""", RegexOption.IGNORE_CASE)

    private data class ParsedLine(val timeMs: Long?, val text: String)

    data class FetchResult(
        val found: Boolean,
        val data: LyricsData,
        val errorMessage: String = ""
    )

    private sealed class HttpResult {
        data class Ok(val body: String) : HttpResult()
        data class HttpError(val code: Int) : HttpResult()
        data class NetworkError(val message: String) : HttpResult()
    }

    internal sealed class LrclibLookup {
        data class Found(val text: String) : LrclibLookup()
        data object NotFound : LrclibLookup()
        data class Failed(val userMessage: String) : LrclibLookup()
    }

    sealed interface ImportedLrcReadResult {
        data class Valid(val text: String) : ImportedLrcReadResult
        data object TooLarge : ImportedLrcReadResult
        data object InvalidFormat : ImportedLrcReadResult
    }

    private val cacheLock = Any()
    private val cacheWriteGeneration = AtomicLong(0L)

    private fun cacheDir(context: Context): File {
        return File(context.filesDir, "lyrics_cache").apply { mkdirs() }
    }

    private fun lyricsFile(cacheDir: File, trackId: String): File {
        return File(cacheDir, "${trackId}_lyrics.json")
    }

    private fun translationFile(cacheDir: File, trackId: String, lang: String, rawText: String): File {
        val hash = sha1Short(rawText)
        return File(cacheDir, "${trackId}_tr_${lang}_$hash.json")
    }

    private fun sha1Short(text: String): String {
        val digest = MessageDigest.getInstance("SHA-1").digest(text.toByteArray(StandardCharsets.UTF_8))
        return digest.take(8).joinToString("") { "%02x".format(it) }
    }

    fun readAndValidateImportedLrc(
        input: InputStream,
        maxBytes: Int = MAX_IMPORTED_LRC_BYTES
    ): ImportedLrcReadResult {
        val buffer = ByteArray(8192)
        val out = ByteArrayOutputStream()
        var total = 0
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            if (read == 0) continue
            total += read
            if (total > maxBytes) {
                return ImportedLrcReadResult.TooLarge
            }
            out.write(buffer, 0, read)
        }
        val normalized = validateImportedLrc(out.toString(StandardCharsets.UTF_8.name()))
        return if (normalized != null) {
            ImportedLrcReadResult.Valid(normalized)
        } else {
            ImportedLrcReadResult.InvalidFormat
        }
    }

    fun validateImportedLrc(rawText: String): String? {
        if (rawText.toByteArray(StandardCharsets.UTF_8).size > MAX_IMPORTED_LRC_BYTES) {
            return null
        }
        val normalized = rawText
            .replace("\r\n", "\n")
            .replace('\r', '\n')
            .trim()
        if (normalized.isEmpty()) return null
        for (ch in normalized) {
            if (ch == '\u0000') return null
            if (ch.code < 0x20 && ch != '\n' && ch != '\t') return null
        }
        return normalized
    }

    fun parseLrcOrPlain(rawText: String): Pair<Boolean, List<Pair<Long?, String>>> {
        if (rawText.isBlank()) return false to emptyList()
        var offsetMs = 0L
        val synced = mutableListOf<ParsedLine>()
        val plain = mutableListOf<ParsedLine>()

        for (rawLine in rawText.lines()) {
            val line = rawLine.trimEnd('\r')
            val trimmed = line.trim()

            val metaMatch = LRC_META_REGEX.matchEntire(trimmed)
            if (metaMatch != null) {
                val tag = metaMatch.groupValues[1].lowercase()
                if (tag == "offset") {
                    offsetMs = metaMatch.groupValues[2].trim().toLongOrNull() ?: 0L
                }
                continue
            }

            val matches = LRC_TIME_REGEX.findAll(trimmed).toList()
            if (matches.isNotEmpty()) {
                val cleanText = LRC_TIME_REGEX.replace(trimmed, "").trim()
                for (m in matches) {
                    val mins = m.groupValues[1].toLong()
                    val secs = m.groupValues[2].toLong()
                    val fracStr = m.groupValues[3]
                    val fracMs = when (fracStr.length) {
                        0 -> 0L
                        1 -> fracStr.toLong() * 100L
                        2 -> fracStr.toLong() * 10L
                        else -> fracStr.substring(0, 3).toLong()
                    }
                    val ts = maxOf(0L, mins * 60_000L + secs * 1000L + fracMs + offsetMs)
                    synced.add(ParsedLine(ts, cleanText))
                }
            } else {
                plain.add(ParsedLine(null, line))
            }
        }

        if (synced.isNotEmpty()) {
            synced.sortBy { it.timeMs }
            return true to synced.map { it.timeMs to it.text }
        }

        while (plain.isNotEmpty() && plain.first().text.isBlank()) plain.removeAt(0)
        while (plain.isNotEmpty() && plain.last().text.isBlank()) plain.removeAt(plain.size - 1)
        return false to plain.map { null to it.text }
    }

    private fun readSidecarLrc(track: FlacTrack): String? {
        if (track.filePath.isBlank()) return null
        return try {
            val audioFile = File(track.filePath)
            val base = audioFile.nameWithoutExtension
            val parent = audioFile.parentFile ?: return null
            val candidate = listOf(File(parent, "$base.lrc"), File(parent, "$base.LRC"))
                .firstOrNull { it.isFile && it.canRead() }
            candidate?.readText(StandardCharsets.UTF_8)?.trim()?.takeIf { it.isNotEmpty() }
        } catch (e: SecurityException) {
            Log.d(TAG, "Scoped Storage denied sidecar .lrc read for ${track.fileName}", e)
            null
        } catch (e: Exception) {
            Log.w(TAG, "Failed reading sidecar .lrc for ${track.fileName}", e)
            null
        }
    }

    private fun loadCachedLyricsInDir(cacheDir: File, trackId: String): Pair<LyricsSource, String>? {
        return synchronized(cacheLock) {
            val file = lyricsFile(cacheDir, trackId)
            if (!file.isFile) return@synchronized null
            try {
                val obj = JSONObject(file.readText(StandardCharsets.UTF_8))
                val srcName = obj.optString("source", "")
                val raw = obj.optString("raw", "")
                val src = LyricsSource.entries.firstOrNull { it.name == srcName } ?: LyricsSource.MANUAL
                if (raw.isNotBlank()) src to raw else null
            } catch (e: Exception) {
                Log.w(TAG, "Failed parsing cached lyrics for $trackId", e)
                null
            }
        }
    }

    fun saveCachedLyrics(context: Context, trackId: String, source: LyricsSource, rawText: String) {
        saveCachedLyricsInDir(cacheDir(context), trackId, source, rawText)
    }

    internal fun saveCachedLyricsInDir(
        cacheDir: File,
        trackId: String,
        source: LyricsSource,
        rawText: String
    ) {
        synchronized(cacheLock) {
            val obj = JSONObject().apply {
                put("source", source.name)
                put("raw", rawText)
            }
            writeFileAtomically(lyricsFile(cacheDir, trackId), obj.toString())
            cacheWriteGeneration.incrementAndGet()
            pruneLyricsCache(cacheDir)
        }
    }

    fun clearCachedLyrics(context: Context, trackId: String) {
        clearCachedLyricsInDir(cacheDir(context), trackId)
    }

    internal fun clearCachedLyricsInDir(cacheDir: File, trackId: String) {
        synchronized(cacheLock) {
            try {
                lyricsFile(cacheDir, trackId).delete()
                cacheWriteGeneration.incrementAndGet()
            } catch (e: Exception) {
                Log.w(TAG, "Failed deleting cached lyrics for $trackId", e)
            }
        }
    }

    fun resolveLyrics(
        context: Context,
        track: FlacTrack,
        autoFetchOnline: Boolean,
        translateLang: String,
        shouldPersist: () -> Boolean = { true }
    ): LyricsData {
        return resolveLyricsInDir(
            cacheDir = cacheDir(context),
            track = track,
            autoFetchOnline = autoFetchOnline,
            translateLang = translateLang,
            convertLine = { line -> RomajiConverter.convertLine(context, line) },
            shouldPersist = shouldPersist
        )
    }

    internal fun resolveLyricsInDir(
        cacheDir: File,
        track: FlacTrack,
        autoFetchOnline: Boolean,
        translateLang: String,
        convertLine: (String) -> RomajiConverter.ConvertedLine,
        fetchOnline: (FlacTrack) -> LrclibLookup = ::fetchFromLrclib,
        shouldPersist: () -> Boolean = { true }
    ): LyricsData {
        val cached = loadCachedLyricsInDir(cacheDir, track.id)
        val embedded = track.embeddedLyrics.trim()
        val (embSynced, _) = if (embedded.isNotEmpty()) parseLrcOrPlain(embedded) else false to emptyList()
        val sidecar = readSidecarLrc(track)
        val (sideSynced, _) = if (!sidecar.isNullOrEmpty()) parseLrcOrPlain(sidecar) else false to emptyList()

        var chosenSource = LyricsSource.NONE
        var chosenRaw = ""

        if (cached != null && cached.first == LyricsSource.MANUAL) {
            chosenSource = LyricsSource.MANUAL
            chosenRaw = cached.second
        } else if (cached != null && cached.first == LyricsSource.SIDECAR_LRC) {
            chosenSource = LyricsSource.SIDECAR_LRC
            chosenRaw = cached.second
        } else if (cached != null && cached.first == LyricsSource.LRCLIB) {
            val (lrcSynced, _) = parseLrcOrPlain(cached.second)
            if (lrcSynced || (!embSynced && !sideSynced)) {
                chosenSource = LyricsSource.LRCLIB
                chosenRaw = cached.second
            }
        }

        if (chosenRaw.isEmpty()) {
            when {
                embSynced -> {
                    chosenSource = LyricsSource.EMBEDDED
                    chosenRaw = embedded
                }
                !sidecar.isNullOrEmpty() -> {
                    chosenSource = LyricsSource.SIDECAR_LRC
                    chosenRaw = sidecar
                }
                embedded.isNotEmpty() -> {
                    chosenSource = LyricsSource.EMBEDDED
                    chosenRaw = embedded
                }
            }
        }

        if (chosenRaw.isEmpty() && autoFetchOnline) {
            val lookup = fetchOnline(track)
            if (lookup is LrclibLookup.Found) {
                val resolvedAfterNetwork = synchronized(cacheLock) {
                    val newer = loadCachedLyricsInDir(cacheDir, track.id)
                    when {
                        newer != null && (newer.first == LyricsSource.MANUAL || newer.first == LyricsSource.SIDECAR_LRC) -> {
                            newer.first to newer.second
                        }
                        !shouldPersist() -> null
                        else -> {
                            saveCachedLyricsInDir(cacheDir, track.id, LyricsSource.LRCLIB, lookup.text)
                            LyricsSource.LRCLIB to lookup.text
                        }
                    }
                }
                if (resolvedAfterNetwork != null) {
                    chosenSource = resolvedAfterNetwork.first
                    chosenRaw = resolvedAfterNetwork.second
                }
            }
        }

        if (chosenRaw.isEmpty()) {
            return LyricsData(source = LyricsSource.NONE)
        }

        return buildLyricsDataInDir(cacheDir, track.id, chosenSource, chosenRaw, translateLang, convertLine)
    }

    fun forceFetchOnline(
        context: Context,
        track: FlacTrack,
        translateLang: String,
        shouldPersist: () -> Boolean = { true }
    ): FetchResult {
        return forceFetchOnlineInDir(
            cacheDir = cacheDir(context),
            track = track,
            translateLang = translateLang,
            convertLine = { line -> RomajiConverter.convertLine(context, line) },
            shouldPersist = shouldPersist
        )
    }

    internal fun forceFetchOnlineInDir(
        cacheDir: File,
        track: FlacTrack,
        translateLang: String,
        convertLine: (String) -> RomajiConverter.ConvertedLine,
        fetchOnline: (FlacTrack) -> LrclibLookup = ::fetchFromLrclib,
        shouldPersist: () -> Boolean = { true }
    ): FetchResult {
        val startGen = synchronized(cacheLock) { cacheWriteGeneration.get() }
        return when (val lookup = fetchOnline(track)) {
            is LrclibLookup.Found -> {
                val committed = synchronized(cacheLock) {
                    val currentGen = cacheWriteGeneration.get()
                    val latest = loadCachedLyricsInDir(cacheDir, track.id)
                    when {
                        currentGen != startGen -> latest?.let { it.first to it.second }
                        !shouldPersist() -> null
                        else -> {
                            saveCachedLyricsInDir(cacheDir, track.id, LyricsSource.LRCLIB, lookup.text)
                            LyricsSource.LRCLIB to lookup.text
                        }
                    }
                }
                if (committed == null) {
                    FetchResult(
                        found = false,
                        data = resolveLyricsInDir(
                            cacheDir = cacheDir,
                            track = track,
                            autoFetchOnline = false,
                            translateLang = translateLang,
                            convertLine = convertLine
                        )
                    )
                } else {
                    FetchResult(
                        found = committed.first == LyricsSource.LRCLIB,
                        data = buildLyricsDataInDir(
                            cacheDir = cacheDir,
                            trackId = track.id,
                            source = committed.first,
                            rawText = committed.second,
                            translateLang = translateLang,
                            convertLine = convertLine
                        )
                    )
                }
            }
            is LrclibLookup.NotFound -> {
                FetchResult(
                    found = false,
                    data = resolveLyricsInDir(
                        cacheDir = cacheDir,
                        track = track,
                        autoFetchOnline = false,
                        translateLang = translateLang,
                        convertLine = convertLine
                    ),
                    errorMessage = "Lirik tidak ditemukan di LRCLIB."
                )
            }
            is LrclibLookup.Failed -> {
                FetchResult(
                    found = false,
                    data = resolveLyricsInDir(
                        cacheDir = cacheDir,
                        track = track,
                        autoFetchOnline = false,
                        translateLang = translateLang,
                        convertLine = convertLine
                    ),
                    errorMessage = lookup.userMessage
                )
            }
        }
    }

    fun buildLyricsData(
        context: Context,
        trackId: String?,
        source: LyricsSource,
        rawText: String,
        translateLang: String
    ): LyricsData {
        return buildLyricsDataInDir(
            cacheDir = cacheDir(context),
            trackId = trackId,
            source = source,
            rawText = rawText,
            translateLang = translateLang,
            convertLine = { line -> RomajiConverter.convertLine(context, line) }
        )
    }

    internal fun buildLyricsDataInDir(
        cacheDir: File,
        trackId: String?,
        source: LyricsSource,
        rawText: String,
        translateLang: String,
        convertLine: (String) -> RomajiConverter.ConvertedLine
    ): LyricsData {
        val (synced, entries) = parseLrcOrPlain(rawText)
        var translations: List<String>? = null
        var translationError = ""

        val lang = translateLang.trim().lowercase()
        if ((lang == "id" || lang == "en") && entries.isNotEmpty()) {
            val cachedTr = trackId?.let { loadCachedTranslationInDir(cacheDir, it, lang, rawText) }
            if (cachedTr != null) {
                translations = cachedTr
            } else {
                try {
                    val tr = translateLines(entries.map { it.second }, lang)
                    if (tr.any { it.isNotBlank() }) {
                        translations = tr
                        if (trackId != null) {
                            saveCachedTranslationInDir(cacheDir, trackId, lang, rawText, tr)
                        }
                    } else {
                        translationError = "Terjemahan arti tidak tersedia saat ini."
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Translation failed for track=$trackId lang=$lang", e)
                    translationError = "Gagal menerjemahkan arti (${e.message ?: "offline"})."
                }
            }
        }

        val lines = entries.mapIndexed { idx, (timeMs, text) ->
            val conv = convertLine(text)
            LyricLine(
                index = idx,
                timeMs = timeMs,
                original = conv.original,
                romaji = conv.romaji,
                hiragana = conv.hiragana,
                segments = conv.segments,
                isJapanese = conv.isJapanese,
                translation = translations?.getOrNull(idx).orEmpty()
            )
        }

        return LyricsData(
            source = source,
            synced = synced,
            rawText = rawText,
            lines = lines,
            translationLang = if (translations != null) lang else "",
            translationError = translationError
        )
    }

    private fun loadCachedTranslationInDir(
        cacheDir: File,
        trackId: String,
        lang: String,
        rawText: String
    ): List<String>? {
        return synchronized(cacheLock) {
            val file = translationFile(cacheDir, trackId, lang, rawText)
            if (!file.isFile) return@synchronized null
            try {
                val arr = JSONArray(file.readText(StandardCharsets.UTF_8))
                (0 until arr.length()).map { arr.optString(it, "") }
            } catch (e: Exception) {
                Log.w(TAG, "Failed parsing cached translation for $trackId ($lang)", e)
                null
            }
        }
    }

    private fun saveCachedTranslationInDir(
        cacheDir: File,
        trackId: String,
        lang: String,
        rawText: String,
        items: List<String>
    ) {
        synchronized(cacheLock) {
            val arr = JSONArray()
            items.forEach { arr.put(it) }
            writeFileAtomically(translationFile(cacheDir, trackId, lang, rawText), arr.toString())
            pruneLyricsCache(cacheDir)
        }
    }

    private fun writeFileAtomically(target: File, content: String) {
        val parent = target.parentFile ?: File(".")
        if (!parent.exists()) {
            parent.mkdirs()
        }
        var tmp: File? = null
        try {
            tmp = File.createTempFile("${target.name}.", ".tmp", parent)
            tmp.writeText(content, StandardCharsets.UTF_8)
            if (!tmp.renameTo(target)) {
                target.writeText(content, StandardCharsets.UTF_8)
                tmp.delete()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed writing cache file ${target.name}", e)
            tmp?.delete()
        }
    }

    internal fun pruneLyricsCache(
        dir: File,
        maxFiles: Int = DEFAULT_MAX_CACHE_FILES,
        maxBytes: Long = DEFAULT_MAX_CACHE_BYTES
    ) {
        synchronized(cacheLock) {
            if (!dir.isDirectory) return
            val files = dir.listFiles { file ->
                file.isFile && !file.name.endsWith(".tmp")
            }?.toList() ?: return

            if (files.size <= maxFiles && files.sumOf { it.length() } <= maxBytes) return

            var totalFiles = files.size
            var totalBytes = files.sumOf { it.length() }

            val evictable = files
                .filterNot { isProtectedLyricsFile(it) }
                .sortedBy { it.lastModified() }

            for (file in evictable) {
                if (totalFiles <= maxFiles && totalBytes <= maxBytes) break
                val size = file.length()
                if (file.delete()) {
                    totalFiles--
                    totalBytes -= size
                }
            }
        }
    }

    private fun isProtectedLyricsFile(file: File): Boolean {
        if (!file.name.endsWith("_lyrics.json")) return false
        return try {
            val obj = JSONObject(file.readText(StandardCharsets.UTF_8))
            val source = obj.optString("source", "")
            source == LyricsSource.MANUAL.name || source == LyricsSource.SIDECAR_LRC.name
        } catch (e: Exception) {
            Log.w(TAG, "Corrupt lyrics cache metadata in ${file.name}; allowing eviction", e)
            false
        }
    }

    private fun httpGet(
        urlStr: String,
        timeoutMs: Int = 8000,
        userAgent: String = "FlacRomajiAndroid/1.0"
    ): HttpResult {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                setRequestProperty("User-Agent", userAgent)
            }
            val code = conn.responseCode
            if (code == 200) {
                HttpResult.Ok(conn.inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() })
            } else {
                Log.w(TAG, "HTTP $code from $urlStr")
                HttpResult.HttpError(code)
            }
        } catch (e: IOException) {
            Log.w(TAG, "Network error requesting $urlStr: ${e.message}")
            HttpResult.NetworkError(e.message ?: "offline")
        } catch (e: Exception) {
            Log.w(TAG, "Unexpected error requesting $urlStr", e)
            HttpResult.NetworkError(e.message ?: "error")
        } finally {
            conn?.disconnect()
        }
    }

    private fun fetchFromLrclib(track: FlacTrack): LrclibLookup {
        val cleanTitle = track.title.replace(Regex("""\s*\(Cover\)\s*$""", RegexOption.IGNORE_CASE), "").trim()
        val titleParam = URLEncoder.encode(cleanTitle.ifEmpty { track.title }, "UTF-8")
        val artistParam = URLEncoder.encode(track.artist, "UTF-8")
        val sb = StringBuilder("https://lrclib.net/api/get?track_name=$titleParam&artist_name=$artistParam")
        if (track.album.isNotBlank() && track.album != "Unknown Album") {
            sb.append("&album_name=").append(URLEncoder.encode(track.album, "UTF-8"))
        }
        if (track.durationMs > 1000L) {
            sb.append("&duration=").append((track.durationMs / 1000L).toInt())
        }

        var lastNetworkError: String? = null
        var lastServerErrorCode: Int? = null

        when (val getRes = httpGet(sb.toString())) {
            is HttpResult.Ok -> {
                try {
                    val obj = JSONObject(getRes.body)
                    val synced = obj.optString("syncedLyrics", "").trim()
                    if (synced.isNotEmpty()) return LrclibLookup.Found(synced)
                    val plain = obj.optString("plainLyrics", "").trim()
                    if (plain.isNotEmpty()) return LrclibLookup.Found(plain)
                } catch (e: Exception) {
                    Log.w(TAG, "Invalid JSON from LRCLIB /api/get", e)
                }
            }
            is HttpResult.HttpError -> if (getRes.code != 404) lastServerErrorCode = getRes.code
            is HttpResult.NetworkError -> lastNetworkError = getRes.message
        }

        val query = URLEncoder.encode("${track.artist} ${cleanTitle.ifEmpty { track.title }}".trim(), "UTF-8")
        return when (val searchRes = httpGet("https://lrclib.net/api/search?q=$query")) {
            is HttpResult.Ok -> {
                try {
                    val arr = JSONArray(searchRes.body)
                    var bestText: String? = null
                    var bestScore = -1
                    val durSec = track.durationMs / 1000.0
                    for (i in 0 until arr.length()) {
                        val item = arr.optJSONObject(i) ?: continue
                        val synced = item.optString("syncedLyrics", "").trim()
                        val plain = item.optString("plainLyrics", "").trim()
                        if (synced.isEmpty() && plain.isEmpty()) continue
                        var score = if (synced.isNotEmpty()) 10 else 5
                        val itemDur = item.optDouble("duration", 0.0)
                        if (durSec > 0 && itemDur > 0) {
                            val diff = kotlin.math.abs(itemDur - durSec)
                            if (diff < 3.0) score += 5 else if (diff < 10.0) score += 2
                        }
                        if (score > bestScore) {
                            bestScore = score
                            bestText = synced.ifEmpty { plain }
                        }
                    }
                    if (bestText != null) LrclibLookup.Found(bestText) else LrclibLookup.NotFound
                } catch (e: Exception) {
                    Log.w(TAG, "Invalid JSON from LRCLIB /api/search", e)
                    LrclibLookup.Failed("Respons LRCLIB tidak valid.")
                }
            }
            is HttpResult.HttpError -> {
                val code = searchRes.code
                if (code == 404) {
                    LrclibLookup.NotFound
                } else {
                    LrclibLookup.Failed("Server LRCLIB bermasalah (HTTP $code).")
                }
            }
            is HttpResult.NetworkError -> {
                val msg = lastNetworkError ?: searchRes.message
                if (lastServerErrorCode != null) {
                    LrclibLookup.Failed("Server LRCLIB bermasalah (HTTP $lastServerErrorCode).")
                } else {
                    Log.w(TAG, "LRCLIB unavailable: $msg")
                    LrclibLookup.Failed("Koneksi internet tidak tersedia atau waktu habis.")
                }
            }
        }
    }

    private fun translateLines(lines: List<String>, targetLang: String): List<String> {
        val result = MutableList(lines.size) { "" }
        val nonEmpty = lines.mapIndexedNotNull { idx, text ->
            val t = text.trim()
            if (t.isEmpty()) null else idx to t
        }
        if (nonEmpty.isEmpty()) return result

        val chunk = mutableListOf<Pair<Int, String>>()
        var chunkLen = 0

        fun flush(items: List<Pair<Int, String>>) {
            if (items.isEmpty()) return
            val joined = items.joinToString("\n") { it.second }
            val translated = translateTextWithFallback(joined, targetLang)
            val split = translated.lines()
            if (split.size == items.size) {
                items.zip(split).forEach { (orig, tr) ->
                    result[orig.first] = tr.trim()
                }
            } else {
                for ((origIdx, single) in items) {
                    try {
                        result[origIdx] = translateTextWithFallback(single, targetLang).trim()
                    } catch (e: Exception) {
                        Log.w(TAG, "Single-line translation failed at index $origIdx", e)
                    }
                }
            }
        }

        for (pair in nonEmpty) {
            if (chunk.isNotEmpty() && chunkLen + pair.second.length + 1 > 1100) {
                flush(chunk)
                chunk.clear()
                chunkLen = 0
            }
            chunk.add(pair)
            chunkLen += pair.second.length + 1
        }
        if (chunk.isNotEmpty()) flush(chunk)
        return result
    }

    private fun translateTextWithFallback(text: String, targetLang: String): String {
        val encoded = URLEncoder.encode(text, "UTF-8")
        when (val c5 = httpGet("https://clients5.google.com/translate_a/t?client=dict-chrome-ex&sl=auto&tl=$targetLang&q=$encoded", timeoutMs = 9000, userAgent = "Mozilla/5.0")) {
            is HttpResult.Ok -> {
                try {
                    val arr = JSONArray(c5.body)
                    if (arr.length() > 0) {
                        val first = arr.opt(0)
                        if (first is String && first.isNotBlank()) return first
                        if (first is JSONArray) {
                            val sb = StringBuilder()
                            for (i in 0 until arr.length()) {
                                sb.append(arr.optJSONArray(i)?.optString(0).orEmpty())
                            }
                            if (sb.isNotBlank()) return sb.toString()
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Unexpected JSON from primary translation endpoint", e)
                }
            }
            is HttpResult.HttpError -> Log.w(TAG, "Primary translation endpoint returned HTTP ${c5.code}")
            is HttpResult.NetworkError -> Log.w(TAG, "Primary translation endpoint failed: ${c5.message}")
        }

        when (val mm = httpGet("https://api.mymemory.translated.net/get?q=$encoded&langpair=ja|$targetLang", timeoutMs = 9000, userAgent = "Mozilla/5.0")) {
            is HttpResult.Ok -> {
                val obj = JSONObject(mm.body)
                val tr = obj.optJSONObject("responseData")?.optString("translatedText", "").orEmpty()
                if (tr.isNotBlank()) return tr
            }
            is HttpResult.HttpError -> throw IllegalStateException("HTTP ${mm.code}")
            is HttpResult.NetworkError -> throw IllegalStateException(mm.message)
        }
        throw IllegalStateException("offline")
    }
}
