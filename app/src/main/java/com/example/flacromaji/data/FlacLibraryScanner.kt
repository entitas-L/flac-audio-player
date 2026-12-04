package com.example.flacromaji.data

import android.content.ContentUris
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Log
import com.example.flacromaji.audio.FlacTagReader
import com.example.flacromaji.model.FlacTrack
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

object FlacLibraryScanner {

    private const val TAG = "FlacLibraryScanner"
    private const val INDEX_FILE_NAME = "library_index_v1.json"

    internal data class MediaRow(
        val id: String,
        val uriString: String,
        val displayName: String,
        val filePath: String,
        val sizeBytes: Long,
        val dateModifiedSec: Long
    )

    internal data class CachedTrackRecord(
        val sizeBytes: Long,
        val dateModifiedSec: Long,
        val track: FlacTrack
    )

    fun scanDeviceFlac(context: Context): List<FlacTrack> {
        val rows = mutableListOf<MediaRow>()
        val projection = arrayOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.DISPLAY_NAME,
            MediaStore.Audio.Media.SIZE,
            MediaStore.Audio.Media.DATE_MODIFIED,
            MediaStore.Audio.Media.DATA,
            MediaStore.Audio.Media.MIME_TYPE
        )
        val selection = "(${MediaStore.Audio.Media.MIME_TYPE} = ? OR ${MediaStore.Audio.Media.DISPLAY_NAME} LIKE ?)"
        val selectionArgs = arrayOf("audio/flac", "%.flac")

        try {
            context.contentResolver.query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                projection,
                selection,
                selectionArgs,
                "${MediaStore.Audio.Media.ALBUM} ASC, ${MediaStore.Audio.Media.TRACK} ASC"
            )?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
                val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DISPLAY_NAME)
                val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.SIZE)
                val modCol = cursor.getColumnIndex(MediaStore.Audio.Media.DATE_MODIFIED)
                val dataCol = cursor.getColumnIndex(MediaStore.Audio.Media.DATA)

                while (cursor.moveToNext()) {
                    val mediaId = cursor.getLong(idCol)
                    val displayName = cursor.getString(nameCol) ?: "track.flac"
                    if (displayName.startsWith("._")) continue

                    val sizeBytes = cursor.getLong(sizeCol)
                    val dateModified = if (modCol >= 0) cursor.getLong(modCol) else 0L
                    val path = if (dataCol >= 0) cursor.getString(dataCol).orEmpty() else ""
                    val uri = ContentUris.withAppendedId(
                        MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                        mediaId
                    )
                    rows.add(
                        MediaRow(
                            id = "ms_$mediaId",
                            uriString = uri.toString(),
                            displayName = displayName,
                            filePath = path,
                            sizeBytes = sizeBytes,
                            dateModifiedSec = dateModified
                        )
                    )
                }
            }
        } catch (e: SecurityException) {
            Log.w(TAG, "Audio permission denied while scanning FLAC library", e)
            return emptyList()
        } catch (e: Exception) {
            Log.w(TAG, "Failed querying MediaStore for FLAC files", e)
            return emptyList()
        }

        val indexFile = File(context.filesDir, INDEX_FILE_NAME)
        return scanWithCache(rows, indexFile) { row ->
            FlacTagReader.readTrack(
                context = context,
                id = row.id,
                uri = Uri.parse(row.uriString),
                fileName = row.displayName,
                filePath = row.filePath,
                fileSizeBytes = row.sizeBytes,
                extractCoverBytes = false
            )
        }
    }

    internal fun scanWithCache(
        rows: List<MediaRow>,
        indexFile: File,
        parser: (MediaRow) -> FlacTrack?
    ): List<FlacTrack> {
        val existingCache = readIndex(indexFile)
        val nextCache = LinkedHashMap<String, CachedTrackRecord>(rows.size)
        val tracks = mutableListOf<FlacTrack>()
        var dirty = !indexFile.isFile

        for (row in rows) {
            val cached = existingCache[row.id]
            val track = if (
                cached != null &&
                cached.sizeBytes == row.sizeBytes &&
                cached.dateModifiedSec == row.dateModifiedSec &&
                cached.track.uriString == row.uriString
            ) {
                cached.track
            } else {
                dirty = true
                parser(row)
            }
            if (track != null) {
                tracks.add(track)
                nextCache[row.id] = CachedTrackRecord(
                    sizeBytes = row.sizeBytes,
                    dateModifiedSec = row.dateModifiedSec,
                    track = track
                )
            }
        }

        if (nextCache.size != existingCache.size) {
            dirty = true
        }
        if (dirty) {
            writeIndex(indexFile, nextCache)
        }

        return tracks.sortedWith(
            compareBy<FlacTrack>(
                { it.album.lowercase() },
                { leadingInt(it.discNumber) },
                { leadingInt(it.trackNumber) },
                { it.title.lowercase() }
            )
        )
    }

    private fun readIndex(indexFile: File): Map<String, CachedTrackRecord> {
        if (!indexFile.isFile) return emptyMap()
        return try {
            val arr = JSONArray(indexFile.readText(StandardCharsets.UTF_8))
            val out = LinkedHashMap<String, CachedTrackRecord>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val id = obj.optString("id", "")
                val uriString = obj.optString("uriString", "")
                if (id.isBlank() || uriString.isBlank()) continue
                val sizeBytes = obj.optLong("sizeBytes", -1L)
                val dateModified = obj.optLong("dateModifiedSec", -1L)
                val track = FlacTrack(
                    id = id,
                    uriString = uriString,
                    fileName = obj.optString("fileName", "track.flac"),
                    filePath = obj.optString("filePath", ""),
                    title = obj.optString("title", ""),
                    artist = obj.optString("artist", "Unknown Artist"),
                    album = obj.optString("album", "Unknown Album"),
                    albumArtist = obj.optString("albumArtist", ""),
                    date = obj.optString("date", ""),
                    genre = obj.optString("genre", ""),
                    trackNumber = obj.optString("trackNumber", ""),
                    discNumber = obj.optString("discNumber", ""),
                    sampleRateHz = obj.optInt("sampleRateHz", 0),
                    bitDepth = obj.optInt("bitDepth", 0),
                    channels = obj.optInt("channels", 2),
                    durationMs = obj.optLong("durationMs", 0L),
                    fileSizeBytes = obj.optLong("fileSizeBytes", sizeBytes.coerceAtLeast(0L)),
                    bitrateKbps = obj.optInt("bitrateKbps", 0),
                    hasCover = obj.optBoolean("hasCover", false),
                    coverMime = obj.optString("coverMime", ""),
                    embeddedLyrics = obj.optString("embeddedLyrics", "")
                )
                out[id] = CachedTrackRecord(
                    sizeBytes = sizeBytes,
                    dateModifiedSec = dateModified,
                    track = track
                )
            }
            out
        } catch (e: Exception) {
            Log.w(TAG, "Failed reading library cache; rebuilding index", e)
            emptyMap()
        }
    }

    private fun writeIndex(indexFile: File, entries: Map<String, CachedTrackRecord>) {
        val parent = indexFile.parentFile
        if (parent != null && !parent.exists()) {
            parent.mkdirs()
        }
        val tmp = File(parent ?: File("."), "${indexFile.name}.tmp")
        try {
            val arr = JSONArray()
            entries.values.forEach { rec ->
                val t = rec.track
                arr.put(
                    JSONObject().apply {
                        put("id", t.id)
                        put("uriString", t.uriString)
                        put("sizeBytes", rec.sizeBytes)
                        put("dateModifiedSec", rec.dateModifiedSec)
                        put("fileName", t.fileName)
                        put("filePath", t.filePath)
                        put("title", t.title)
                        put("artist", t.artist)
                        put("album", t.album)
                        put("albumArtist", t.albumArtist)
                        put("date", t.date)
                        put("genre", t.genre)
                        put("trackNumber", t.trackNumber)
                        put("discNumber", t.discNumber)
                        put("sampleRateHz", t.sampleRateHz)
                        put("bitDepth", t.bitDepth)
                        put("channels", t.channels)
                        put("durationMs", t.durationMs)
                        put("fileSizeBytes", t.fileSizeBytes)
                        put("bitrateKbps", t.bitrateKbps)
                        put("hasCover", t.hasCover)
                        put("coverMime", t.coverMime)
                        put("embeddedLyrics", t.embeddedLyrics)
                    }
                )
            }
            tmp.writeText(arr.toString(), StandardCharsets.UTF_8)
            if (!tmp.renameTo(indexFile)) {
                indexFile.writeText(arr.toString(), StandardCharsets.UTF_8)
                tmp.delete()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed writing library cache index", e)
            tmp.delete()
        }
    }

    fun readPickedFlac(context: Context, uri: Uri): FlacTrack? {
        var displayName = uri.lastPathSegment?.substringAfterLast('/') ?: "picked.flac"
        var fileSize = 0L
        try {
            context.contentResolver.query(uri, null, null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val nameIdx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIdx = c.getColumnIndex(OpenableColumns.SIZE)
                    if (nameIdx >= 0) displayName = c.getString(nameIdx) ?: displayName
                    if (sizeIdx >= 0) fileSize = c.getLong(sizeIdx)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed reading OpenableColumns for $uri", e)
        }

        val trackId = "uri_" + sha1Short(uri.toString())
        return FlacTagReader.readTrack(
            context = context,
            id = trackId,
            uri = uri,
            fileName = displayName,
            filePath = "",
            fileSizeBytes = fileSize,
            extractCoverBytes = false
        )
    }

    fun getOrCacheThumbnail(context: Context, track: FlacTrack): Bitmap? {
        if (!track.hasCover) return null
        val dir = File(context.cacheDir, "covers").apply { mkdirs() }
        val file = File(dir, "${track.id}.jpg")
        if (file.isFile && file.length() > 0L) {
            val cached = BitmapFactory.decodeFile(file.absolutePath)
            if (cached != null) return cached
        }
        val bmp = FlacTagReader.extractCoverBitmap(context, track.uri, maxSizePx = 180) ?: return null
        val tmp = File(dir, "${track.id}.jpg.tmp")
        try {
            FileOutputStream(tmp).use { out ->
                bmp.compress(Bitmap.CompressFormat.JPEG, 82, out)
            }
            if (!tmp.renameTo(file)) {
                FileOutputStream(file).use { out ->
                    bmp.compress(Bitmap.CompressFormat.JPEG, 82, out)
                }
                tmp.delete()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed caching cover thumbnail for ${track.id}", e)
            tmp.delete()
        }
        return bmp
    }

    private fun leadingInt(raw: String): Int {
        val m = Regex("""^\s*(\d+)""").find(raw)
        return m?.groupValues?.get(1)?.toIntOrNull() ?: 9999
    }

    private fun sha1Short(text: String): String {
        val bytes = MessageDigest.getInstance("SHA-1").digest(text.toByteArray())
        return bytes.take(8).joinToString("") { "%02x".format(it) }
    }
}
