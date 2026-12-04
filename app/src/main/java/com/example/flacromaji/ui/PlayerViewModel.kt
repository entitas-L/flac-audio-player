package com.example.flacromaji.ui

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.util.Log
import androidx.annotation.OptIn
import androidx.collection.LruCache
import androidx.compose.ui.graphics.Color
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.palette.graphics.Palette
import com.example.flacromaji.audio.EqualizerHelper
import com.example.flacromaji.audio.FlacTagReader
import com.example.flacromaji.audio.PlaybackService
import com.example.flacromaji.data.FlacLibraryScanner
import com.example.flacromaji.lyrics.LyricsRepository
import com.example.flacromaji.lyrics.RomajiConverter
import com.example.flacromaji.model.AppTab
import com.example.flacromaji.model.EqBandState
import com.example.flacromaji.model.FlacTrack
import com.example.flacromaji.model.LibraryFilter
import com.example.flacromaji.model.LyricLine
import com.example.flacromaji.model.LyricsData
import com.example.flacromaji.model.LyricsSource
import com.example.flacromaji.model.PlayerUiState
import com.example.flacromaji.model.RepeatMode
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream

internal data class PendingPlay(
    val track: FlacTrack,
    val autoPlay: Boolean
)

internal class PendingArtwork(
    val trackId: String,
    val jpegBytes: ByteArray
)

/**
 * Coordinates cold-start play/artwork races and controller state synchronization
 * independently of Android Binder / MediaController instances.
 */
internal class PlaybackSessionCoordinator {
    private var pendingPlay: PendingPlay? = null
    private var pendingArtwork: PendingArtwork? = null

    fun onTrackSelected(trackId: String) {
        if (pendingArtwork?.trackId != trackId) {
            pendingArtwork = null
        }
    }

    fun requestPlay(track: FlacTrack, autoPlay: Boolean, controllerConnected: Boolean): Boolean {
        if (!controllerConnected) {
            pendingPlay = PendingPlay(track, autoPlay)
            return false
        }
        pendingPlay = null
        return true
    }

    fun takePendingPlay(): PendingPlay? {
        val queued = pendingPlay
        pendingPlay = null
        return queued
    }

    fun handleEncodedArtwork(
        activeTrackId: String?,
        trackId: String,
        artBytes: ByteArray?,
        controllerConnected: Boolean
    ): ByteArray? {
        if (activeTrackId != trackId || artBytes == null || artBytes.isEmpty()) {
            return null
        }
        if (!controllerConnected) {
            pendingArtwork = PendingArtwork(trackId, artBytes)
            return null
        }
        if (pendingArtwork?.trackId == trackId) {
            pendingArtwork = null
        }
        return artBytes
    }

    fun consumePendingArtworkForStart(trackId: String): ByteArray? {
        val match = pendingArtwork?.takeIf { it.trackId == trackId }?.jpegBytes
        pendingArtwork = null
        return match
    }

    fun syncEqualizerSnapshot(
        state: PlayerUiState,
        available: Boolean,
        enabled: Boolean,
        preset: String,
        bands: List<EqBandState>
    ): PlayerUiState {
        return state.copy(
            eqAvailable = available,
            eqEnabled = enabled,
            eqPreset = preset,
            eqBands = bands
        )
    }

    fun resolveAudioBadge(
        track: FlacTrack,
        connectedMediaId: String?,
        sessionSpecs: String?,
        resetPosition: Boolean
    ): String {
        return if (!resetPosition && connectedMediaId == track.id && !sessionSpecs.isNullOrBlank()) {
            sessionSpecs
        } else {
            track.technicalBadge
        }
    }
}

class PlayerViewModel(application: Application) : AndroidViewModel(application) {

    companion object {
        private const val TAG = "PlayerViewModel"
        private const val THUMBNAIL_CACHE_KB = 8 * 1024

        internal fun findActiveLyricIndex(
            lines: List<LyricLine>,
            positionMs: Long,
            leadMs: Long = 150L
        ): Int {
            if (lines.isEmpty()) return -1
            val target = positionMs + leadMs
            var lo = 0
            var hi = lines.lastIndex
            var best = -1

            while (lo <= hi) {
                val mid = (lo + hi) ushr 1
                var probe = mid
                var t = lines[probe].timeMs
                if (t == null) {
                    var left = mid - 1
                    while (left >= lo && lines[left].timeMs == null) left--
                    if (left >= lo) {
                        probe = left
                        t = lines[probe].timeMs
                    } else {
                        var right = mid + 1
                        while (right <= hi && lines[right].timeMs == null) right++
                        if (right <= hi) {
                            probe = right
                            t = lines[probe].timeMs
                        } else {
                            break
                        }
                    }
                }
                val time = t ?: break
                if (time <= target) {
                    best = probe
                    lo = probe + 1
                } else {
                    hi = if (probe <= mid) probe - 1 else mid - 1
                }
            }
            return best
        }

        internal fun buildQueueSlice(
            pool: List<FlacTrack>,
            target: FlacTrack
        ): Pair<List<FlacTrack>, Int> {
            val existingIdx = pool.indexOfFirst { it.id == target.id }
            if (existingIdx >= 0) {
                return pool to existingIdx
            }
            return (listOf(target) + pool) to 0
        }
    }

    private val sessionCoordinator = PlaybackSessionCoordinator()

    private val prefs = application.getSharedPreferences("flac_romaji_prefs", Context.MODE_PRIVATE).also {
        EqualizerHelper.init(application)
    }

    private val _uiState = MutableStateFlow(
        PlayerUiState(
            showRomaji = prefs.getBoolean("showRomaji", true),
            showFurigana = prefs.getBoolean("showFurigana", true),
            romajiFirst = prefs.getBoolean("romajiFirst", false),
            autoFetchOnline = prefs.getBoolean("autoFetchOnline", true),
            translateLang = prefs.getString("translateLang", "") ?: "",
            eqAvailable = EqualizerHelper.isAvailable(),
            eqEnabled = EqualizerHelper.isEnabled(),
            eqPreset = EqualizerHelper.currentPreset(),
            eqBands = EqualizerHelper.getBands()
        )
    )
    val uiState: StateFlow<PlayerUiState> = _uiState.asStateFlow()

    private var controllerFuture: ListenableFuture<MediaController>? = null
    private var mediaController: MediaController? = null
    private var tickerJob: Job? = null
    private var lyricsJob: Job? = null
    private var artworkJob: Job? = null
    private val attemptedAutoFetchIds = mutableSetOf<String>()
    private val pickedTracks = mutableListOf<FlacTrack>()

    private val thumbLock = Any()
    private val thumbnailCache = object : LruCache<String, Bitmap>(THUMBNAIL_CACHE_KB) {
        override fun sizeOf(key: String, value: Bitmap): Int {
            return (value.allocationByteCount / 1024).coerceAtLeast(1)
        }
    }
    private val missingThumbnailIds = mutableSetOf<String>()

    private val controllerListener = object : MediaController.Listener {
        override fun onExtrasChanged(controller: MediaController, extras: Bundle) {
            val specs = extras.getString(PlaybackService.KEY_AUDIO_SPECS).orEmpty()
            _uiState.update { state ->
                state.copy(
                    decodedAudioBadge = specs.ifEmpty { state.currentTrack?.technicalBadge.orEmpty() }
                )
            }
        }
    }

    private val playerListener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            _uiState.update { it.copy(isPlaying = isPlaying) }
            syncTickerWithPlayingState(isPlaying)
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            val mediaId = mediaItem?.mediaId ?: return
            val currentId = _uiState.value.currentTrack?.id
            if (mediaId == currentId && reason == Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED) {
                return
            }
            val matched = findTrackById(mediaId) ?: return
            if (matched.id != currentId) {
                onActiveTrackChanged(matched)
            }
        }

        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int
        ) {
            syncSinglePositionSnapshot()
        }

        override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) {
            _uiState.update { it.copy(shuffle = shuffleModeEnabled) }
        }

        override fun onRepeatModeChanged(repeatMode: Int) {
            _uiState.update { it.copy(repeatMode = fromPlayerRepeatMode(repeatMode)) }
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            val ctrl = mediaController ?: return
            if (playbackState == Player.STATE_READY) {
                val pos = ctrl.currentPosition.coerceAtLeast(0L)
                _uiState.update { state ->
                    sessionCoordinator.syncEqualizerSnapshot(
                        state = state.copy(
                            positionMs = pos,
                            durationMs = ctrl.duration.takeIf { it > 0L } ?: state.currentTrack?.durationMs ?: 0L,
                            activeLyricIndex = findActiveLyricIndex(state.lyrics.lines, pos)
                        ),
                        available = EqualizerHelper.isAvailable(),
                        enabled = EqualizerHelper.isEnabled(),
                        preset = EqualizerHelper.currentPreset(),
                        bands = EqualizerHelper.getBands()
                    )
                }
            } else if (playbackState == Player.STATE_ENDED) {
                val pos = ctrl.currentPosition.coerceAtLeast(0L)
                _uiState.update { it.copy(isPlaying = false, positionMs = pos) }
                syncTickerWithPlayingState(false)
            }
        }
    }

    init {
        viewModelScope.launch(Dispatchers.IO) {
            RomajiConverter.ensureLoaded(getApplication())
            _uiState.update { it.copy(dictionaryReady = RomajiConverter.isReady()) }
        }
        scanLibrary()
    }

    @OptIn(UnstableApi::class)
    fun initController(context: Context) {
        if (controllerFuture != null) return
        val sessionToken = SessionToken(context, ComponentName(context, PlaybackService::class.java))
        val future = MediaController.Builder(context, sessionToken)
            .setListener(controllerListener)
            .buildAsync()
        controllerFuture = future
        future.addListener({
            try {
                val ctrl = future.get()
                mediaController = ctrl
                ctrl.addListener(playerListener)
                val extrasSpecs = ctrl.sessionExtras.getString(PlaybackService.KEY_AUDIO_SPECS).orEmpty()
                syncEqualizerUiState()
                val queued = sessionCoordinator.takePendingPlay()
                if (queued != null) {
                    startPlaybackOnController(ctrl, queued.track, queued.autoPlay)
                } else if (ctrl.mediaItemCount > 0) {
                    restoreFromConnectedController(ctrl, extrasSpecs)
                }
                syncTickerWithPlayingState(ctrl.isPlaying)
            } catch (e: Exception) {
                Log.w(TAG, "Failed connecting MediaController to PlaybackService", e)
                controllerFuture = null
                _uiState.update { it.copy(statusBanner = "Gagal terhubung ke layanan pemutar audio.") }
            }
        }, ContextCompat.getMainExecutor(context))
    }

    private fun restoreFromConnectedController(ctrl: MediaController, extrasSpecs: String) {
        val pos = ctrl.currentPosition.coerceAtLeast(0L)
        val dur = ctrl.duration.takeIf { it > 0L } ?: 0L
        val activeId = ctrl.currentMediaItem?.mediaId
        val track = activeId?.let { findTrackById(it) }
        _uiState.update { state ->
            sessionCoordinator.syncEqualizerSnapshot(
                state = state.copy(
                    currentTrack = track ?: state.currentTrack,
                    isPlaying = ctrl.isPlaying,
                    shuffle = ctrl.shuffleModeEnabled,
                    repeatMode = fromPlayerRepeatMode(ctrl.repeatMode),
                    positionMs = pos,
                    durationMs = dur.takeIf { it > 0L } ?: track?.durationMs ?: state.durationMs,
                    decodedAudioBadge = extrasSpecs.ifEmpty { track?.technicalBadge ?: state.decodedAudioBadge }
                ),
                available = EqualizerHelper.isAvailable(),
                enabled = EqualizerHelper.isEnabled(),
                preset = EqualizerHelper.currentPreset(),
                bands = EqualizerHelper.getBands()
            )
        }
        if (track != null) {
            extractAndApplyCoverAndMetadata(track)
            loadLyricsForTrack(track)
        }
    }

    private fun syncSinglePositionSnapshot() {
        val ctrl = mediaController ?: return
        val pos = ctrl.currentPosition.coerceAtLeast(0L)
        val dur = ctrl.duration.takeIf { it > 0L } ?: _uiState.value.currentTrack?.durationMs ?: 0L
        _uiState.update { state ->
            state.copy(
                positionMs = pos,
                durationMs = dur,
                activeLyricIndex = findActiveLyricIndex(state.lyrics.lines, pos)
            )
        }
    }

    private fun syncTickerWithPlayingState(isPlaying: Boolean) {
        if (!isPlaying) {
            tickerJob?.cancel()
            tickerJob = null
            syncSinglePositionSnapshot()
            return
        }
        if (tickerJob?.isActive == true) return
        tickerJob = viewModelScope.launch {
            while (isActive) {
                val ctrl = mediaController
                if (ctrl == null || !ctrl.isPlaying) {
                    break
                }
                syncSinglePositionSnapshot()
                delay(200L)
            }
            tickerJob = null
        }
    }

    private fun findTrackById(trackId: String): FlacTrack? {
        return pickedTracks.firstOrNull { it.id == trackId }
            ?: _uiState.value.tracks.firstOrNull { it.id == trackId }
    }

    fun switchTab(tab: AppTab) {
        _uiState.update { it.copy(activeTab = tab) }
    }

    fun setSearchQuery(query: String) {
        _uiState.update { it.copy(searchQuery = query) }
    }

    fun setFilter(filter: LibraryFilter) {
        _uiState.update { it.copy(filter = filter) }
    }

    fun clearStatusBanner() {
        _uiState.update { it.copy(statusBanner = null) }
    }

    fun scanLibrary() {
        viewModelScope.launch {
            _uiState.update { it.copy(isScanning = true) }
            synchronized(thumbLock) {
                missingThumbnailIds.clear()
            }
            val scanned = withContext(Dispatchers.IO) {
                FlacLibraryScanner.scanDeviceFlac(getApplication())
            }
            val merged = (pickedTracks + scanned).distinctBy { it.id }
            _uiState.update { it.copy(tracks = merged, isScanning = false) }

            val ctrl = mediaController
            val activeId = ctrl?.currentMediaItem?.mediaId
            if (_uiState.value.currentTrack == null && ctrl != null && activeId != null) {
                val matched = merged.firstOrNull { it.id == activeId }
                if (matched != null) {
                    onActiveTrackChanged(matched)
                }
            }
        }
    }

    fun handlePickedUri(uri: Uri, autoPlay: Boolean = true) {
        viewModelScope.launch {
            val app = getApplication<Application>()
            val track = withContext(Dispatchers.IO) {
                FlacLibraryScanner.readPickedFlac(app, uri)
            }
            if (track == null) {
                _uiState.update { it.copy(statusBanner = "File yang dipilih bukan FLAC yang valid.") }
                return@launch
            }
            pickedTracks.removeAll { it.id == track.id }
            pickedTracks.add(0, track)
            val updated = (listOf(track) + _uiState.value.tracks).distinctBy { it.id }
            _uiState.update { it.copy(tracks = updated) }
            if (autoPlay) {
                playTrack(track)
            }
        }
    }

    suspend fun loadThumbnail(track: FlacTrack): Bitmap? {
        if (!track.hasCover) return null
        synchronized(thumbLock) {
            thumbnailCache[track.id]?.let { return it }
            if (track.id in missingThumbnailIds) return null
        }
        val bmp = withContext(Dispatchers.IO) {
            FlacLibraryScanner.getOrCacheThumbnail(getApplication(), track)
        }
        synchronized(thumbLock) {
            if (bmp != null) {
                thumbnailCache.put(track.id, bmp)
            } else {
                missingThumbnailIds.add(track.id)
            }
        }
        return bmp
    }

    fun playTrack(track: FlacTrack) {
        onActiveTrackChanged(track, resetPosition = true)
        val ctrl = mediaController
        if (!sessionCoordinator.requestPlay(track, autoPlay = true, controllerConnected = ctrl != null) || ctrl == null) {
            return
        }
        startPlaybackOnController(ctrl, track, autoPlay = true)
    }

    @OptIn(UnstableApi::class)
    private fun onActiveTrackChanged(track: FlacTrack, resetPosition: Boolean = false) {
        sessionCoordinator.onTrackSelected(track.id)
        val ctrl = mediaController
        val pos = if (resetPosition) 0L else (ctrl?.currentPosition?.coerceAtLeast(0L) ?: 0L)
        val dur = if (resetPosition) track.durationMs else (ctrl?.duration?.takeIf { it > 0L } ?: track.durationMs)
        val badge = sessionCoordinator.resolveAudioBadge(
            track = track,
            connectedMediaId = ctrl?.currentMediaItem?.mediaId,
            sessionSpecs = ctrl?.sessionExtras?.getString(PlaybackService.KEY_AUDIO_SPECS),
            resetPosition = resetPosition
        )
        _uiState.update {
            it.copy(
                currentTrack = track,
                coverBitmap = null,
                positionMs = pos,
                durationMs = dur,
                decodedAudioBadge = badge,
                activeLyricIndex = -1
            )
        }
        extractAndApplyCoverAndMetadata(track)
        loadLyricsForTrack(track)
    }

    private fun startPlaybackOnController(ctrl: MediaController, track: FlacTrack, autoPlay: Boolean) {
        val initialArt = sessionCoordinator.consumePendingArtworkForStart(track.id)
        val pool = filteredTracks().ifEmpty { _uiState.value.tracks }
        val (queue, startIndex) = buildQueueSlice(pool, track)
        val items = queue.map { item ->
            val art = if (item.id == track.id) initialArt else null
            buildMediaItem(item, artworkBytes = art)
        }
        ctrl.setMediaItems(items, startIndex, 0L)
        ctrl.shuffleModeEnabled = _uiState.value.shuffle
        ctrl.repeatMode = toPlayerRepeatMode(_uiState.value.repeatMode)
        ctrl.prepare()
        if (autoPlay) {
            ctrl.play()
        }
    }

    private fun buildMediaItem(track: FlacTrack, artworkBytes: ByteArray?): MediaItem {
        val metaBuilder = MediaMetadata.Builder()
            .setTitle(track.title)
            .setArtist(track.artist)
            .setAlbumTitle(track.album)
        if (artworkBytes != null && artworkBytes.isNotEmpty()) {
            metaBuilder.setArtworkData(artworkBytes, MediaMetadata.PICTURE_TYPE_FRONT_COVER)
        }
        return MediaItem.Builder()
            .setUri(track.uri)
            .setMediaId(track.id)
            .setMediaMetadata(metaBuilder.build())
            .build()
    }

    private fun extractAndApplyCoverAndMetadata(track: FlacTrack) {
        artworkJob?.cancel()
        artworkJob = viewModelScope.launch {
            val app = getApplication<Application>()
            val coverBmp = withContext(Dispatchers.IO) {
                FlacTagReader.extractCoverBitmap(app, track.uri, maxSizePx = 720)
            }
            if (_uiState.value.currentTrack?.id != track.id) return@launch

            val (accent, glow) = extractPaletteColors(coverBmp)
            _uiState.update {
                it.copy(
                    coverBitmap = coverBmp,
                    accentColor = accent,
                    glowColor = glow
                )
            }

            val artBytes = withContext(Dispatchers.IO) {
                coverBmp?.let { bmp ->
                    ByteArrayOutputStream().use { out ->
                        bmp.compress(Bitmap.CompressFormat.JPEG, 85, out)
                        out.toByteArray()
                    }
                }
            }
            if (_uiState.value.currentTrack?.id != track.id) return@launch

            val ctrl = mediaController
            val readyBytes = sessionCoordinator.handleEncodedArtwork(
                activeTrackId = _uiState.value.currentTrack?.id,
                trackId = track.id,
                artBytes = artBytes,
                controllerConnected = ctrl != null
            ) ?: return@launch

            if (ctrl != null) {
                val targetIndex = (0 until ctrl.mediaItemCount).firstOrNull { idx ->
                    ctrl.getMediaItemAt(idx).mediaId == track.id
                }
                if (targetIndex != null) {
                    ctrl.replaceMediaItem(targetIndex, buildMediaItem(track, readyBytes))
                }
            }
        }
    }

    private fun extractPaletteColors(bitmap: Bitmap?): Pair<Color, Color> {
        val defaultAccent = Color(0xFF7C6CFF)
        val defaultGlow = Color(0xFF3E3591)
        if (bitmap == null) return defaultAccent to defaultGlow
        return try {
            val palette = Palette.from(bitmap).generate()
            val vibrant = palette.vibrantSwatch?.rgb
                ?: palette.lightVibrantSwatch?.rgb
                ?: palette.dominantSwatch?.rgb
            val dark = palette.darkVibrantSwatch?.rgb
                ?: palette.darkMutedSwatch?.rgb
                ?: vibrant
            val accent = if (vibrant != null) Color(vibrant) else defaultAccent
            val glow = if (dark != null) Color(dark) else defaultGlow
            accent to glow
        } catch (e: Exception) {
            Log.w(TAG, "Palette extraction failed", e)
            defaultAccent to defaultGlow
        }
    }

    fun togglePlayPause() {
        val ctrl = mediaController ?: return
        if (_uiState.value.currentTrack == null) {
            val first = filteredTracks().firstOrNull() ?: _uiState.value.tracks.firstOrNull()
            if (first != null) playTrack(first)
            return
        }
        if (ctrl.isPlaying) {
            ctrl.pause()
        } else {
            if (ctrl.playbackState == Player.STATE_ENDED) {
                ctrl.seekTo(0L)
            }
            ctrl.play()
        }
    }

    fun seekTo(positionMs: Long) {
        val clamped = positionMs.coerceAtLeast(0L)
        val ctrl = mediaController ?: return
        ctrl.seekTo(clamped)
        _uiState.update {
            it.copy(
                positionMs = clamped,
                activeLyricIndex = findActiveLyricIndex(it.lyrics.lines, clamped)
            )
        }
    }

    fun playNext() {
        val ctrl = mediaController
        if (ctrl != null && ctrl.mediaItemCount > 0) {
            if (ctrl.hasNextMediaItem()) {
                ctrl.seekToNextMediaItem()
            } else {
                ctrl.seekToDefaultPosition(0)
                ctrl.play()
            }
            return
        }
        val pool = filteredTracks().ifEmpty { _uiState.value.tracks }
        if (pool.isEmpty()) return
        val current = _uiState.value.currentTrack
        val next = if (_uiState.value.shuffle && pool.size > 1) {
            pool.filter { it.id != current?.id }.random()
        } else if (current == null) {
            pool.first()
        } else {
            val idx = pool.indexOfFirst { it.id == current.id }
            pool[(idx + 1).mod(pool.size)]
        }
        playTrack(next)
    }

    fun playPrevious() {
        val ctrl = mediaController
        if (ctrl != null && ctrl.mediaItemCount > 0) {
            if (ctrl.currentPosition > 3000L || ctrl.hasPreviousMediaItem()) {
                ctrl.seekToPrevious()
            } else if (ctrl.mediaItemCount > 1) {
                ctrl.seekToDefaultPosition(ctrl.mediaItemCount - 1)
                ctrl.play()
            } else {
                ctrl.seekTo(0L)
            }
            return
        }
        val pool = filteredTracks().ifEmpty { _uiState.value.tracks }
        if (pool.isEmpty()) return
        val current = _uiState.value.currentTrack
        val prev = if (_uiState.value.shuffle && pool.size > 1) {
            pool.filter { it.id != current?.id }.random()
        } else if (current == null) {
            pool.first()
        } else {
            val idx = pool.indexOfFirst { it.id == current.id }
            pool[(idx - 1).mod(pool.size)]
        }
        playTrack(prev)
    }

    fun toggleShuffle() {
        val next = !_uiState.value.shuffle
        mediaController?.shuffleModeEnabled = next
        _uiState.update {
            it.copy(
                shuffle = next,
                statusBanner = if (next) "Mode acak aktif" else "Mode acak mati"
            )
        }
    }

    fun cycleRepeat() {
        val next = when (_uiState.value.repeatMode) {
            RepeatMode.OFF -> RepeatMode.ALL
            RepeatMode.ALL -> RepeatMode.ONE
            RepeatMode.ONE -> RepeatMode.OFF
        }
        mediaController?.repeatMode = toPlayerRepeatMode(next)
        val msg = when (next) {
            RepeatMode.OFF -> "Ulangi mati"
            RepeatMode.ALL -> "Ulangi semua lagu"
            RepeatMode.ONE -> "Ulangi 1 lagu"
        }
        _uiState.update { it.copy(repeatMode = next, statusBanner = msg) }
    }

    private fun toPlayerRepeatMode(mode: RepeatMode): Int = when (mode) {
        RepeatMode.OFF -> Player.REPEAT_MODE_OFF
        RepeatMode.ALL -> Player.REPEAT_MODE_ALL
        RepeatMode.ONE -> Player.REPEAT_MODE_ONE
    }

    private fun fromPlayerRepeatMode(mode: Int): RepeatMode = when (mode) {
        Player.REPEAT_MODE_ALL -> RepeatMode.ALL
        Player.REPEAT_MODE_ONE -> RepeatMode.ONE
        else -> RepeatMode.OFF
    }

    fun filteredTracks(): List<FlacTrack> {
        val s = _uiState.value
        val q = s.searchQuery.trim().lowercase()
        return s.tracks.filter { t ->
            if (s.filter == LibraryFilter.WITH_LYRICS && !t.hasEmbeddedLyrics) return@filter false
            if (q.isEmpty()) return@filter true
            t.title.lowercase().contains(q) ||
                t.artist.lowercase().contains(q) ||
                t.album.lowercase().contains(q) ||
                t.fileName.lowercase().contains(q)
        }
    }

    // --- Lyrics & Romaji Settings ---
    fun setShowRomaji(enabled: Boolean) {
        prefs.edit().putBoolean("showRomaji", enabled).apply()
        _uiState.update { it.copy(showRomaji = enabled) }
    }

    fun setShowFurigana(enabled: Boolean) {
        prefs.edit().putBoolean("showFurigana", enabled).apply()
        _uiState.update { it.copy(showFurigana = enabled) }
    }

    fun setRomajiFirst(enabled: Boolean) {
        prefs.edit().putBoolean("romajiFirst", enabled).apply()
        _uiState.update { it.copy(romajiFirst = enabled) }
    }

    fun setAutoFetchOnline(enabled: Boolean) {
        prefs.edit().putBoolean("autoFetchOnline", enabled).apply()
        _uiState.update { it.copy(autoFetchOnline = enabled) }
    }

    fun setTranslateLang(lang: String) {
        prefs.edit().putString("translateLang", lang).apply()
        _uiState.update { it.copy(translateLang = lang) }
        _uiState.value.currentTrack?.let { loadLyricsForTrack(it, allowAutoFetch = false) }
    }

    private fun resolveBanner(data: LyricsData): String? {
        if (data.translationError.isNotBlank()) return data.translationError
        if (!RomajiConverter.isReady() && data.hasJapanese) {
            return "Kamus Romaji gagal dimuat; menampilkan teks asli."
        }
        return null
    }

    fun loadLyricsForTrack(track: FlacTrack, allowAutoFetch: Boolean = true) {
        lyricsJob?.cancel()
        lyricsJob = viewModelScope.launch {
            _uiState.update { it.copy(lyricsLoading = true) }
            val state = _uiState.value
            val shouldAutoFetch = allowAutoFetch &&
                state.autoFetchOnline &&
                attemptedAutoFetchIds.add(track.id)

            val data = withContext(Dispatchers.IO) {
                RomajiConverter.ensureLoaded(getApplication())
                LyricsRepository.resolveLyrics(
                    context = getApplication(),
                    track = track,
                    autoFetchOnline = shouldAutoFetch,
                    translateLang = state.translateLang,
                    shouldPersist = { isActive }
                )
            }
            if (_uiState.value.currentTrack?.id == track.id && isActive) {
                val active = findActiveLyricIndex(data.lines, _uiState.value.positionMs)
                _uiState.update {
                    it.copy(
                        lyrics = data,
                        lyricsLoading = false,
                        activeLyricIndex = active,
                        dictionaryReady = RomajiConverter.isReady(),
                        statusBanner = resolveBanner(data)
                    )
                }
            }
        }
    }

    fun fetchOnlineLyricsNow() {
        val track = _uiState.value.currentTrack ?: return
        lyricsJob?.cancel()
        lyricsJob = viewModelScope.launch {
            _uiState.update { it.copy(lyricsLoading = true, statusBanner = "Mencari lirik di LRCLIB...") }
            val result = withContext(Dispatchers.IO) {
                RomajiConverter.ensureLoaded(getApplication())
                LyricsRepository.forceFetchOnline(
                    context = getApplication(),
                    track = track,
                    translateLang = _uiState.value.translateLang,
                    shouldPersist = { isActive }
                )
            }
            if (_uiState.value.currentTrack?.id == track.id && isActive) {
                val active = findActiveLyricIndex(result.data.lines, _uiState.value.positionMs)
                val banner = if (result.found) {
                    resolveBanner(result.data) ?: "Lirik ditemukan & dikonversi ke Romaji!"
                } else {
                    result.errorMessage.ifBlank { "Lirik tidak ditemukan di LRCLIB." }
                }
                _uiState.update {
                    it.copy(
                        lyrics = result.data,
                        lyricsLoading = false,
                        activeLyricIndex = active,
                        dictionaryReady = RomajiConverter.isReady(),
                        statusBanner = banner
                    )
                }
            }
        }
    }

    fun saveManualLyrics(rawText: String) {
        val track = _uiState.value.currentTrack ?: return
        lyricsJob?.cancel()
        lyricsJob = viewModelScope.launch {
            _uiState.update { it.copy(lyricsLoading = true) }
            val data = withContext(Dispatchers.IO) {
                RomajiConverter.ensureLoaded(getApplication())
                if (rawText.isBlank()) {
                    LyricsRepository.clearCachedLyrics(getApplication(), track.id)
                    LyricsRepository.resolveLyrics(
                        context = getApplication(),
                        track = track,
                        autoFetchOnline = false,
                        translateLang = _uiState.value.translateLang
                    )
                } else {
                    LyricsRepository.saveCachedLyrics(getApplication(), track.id, LyricsSource.MANUAL, rawText.trim())
                    LyricsRepository.buildLyricsData(
                        context = getApplication(),
                        trackId = track.id,
                        source = LyricsSource.MANUAL,
                        rawText = rawText.trim(),
                        translateLang = _uiState.value.translateLang
                    )
                }
            }
            if (_uiState.value.currentTrack?.id == track.id) {
                _uiState.update {
                    it.copy(
                        lyrics = data,
                        lyricsLoading = false,
                        activeLyricIndex = findActiveLyricIndex(data.lines, it.positionMs),
                        dictionaryReady = RomajiConverter.isReady(),
                        statusBanner = resolveBanner(data) ?: "Lirik disimpan & dikonversi ke Romaji."
                    )
                }
            }
        }
    }

    fun importLrcFromUri(uri: Uri) {
        val track = _uiState.value.currentTrack ?: return
        lyricsJob?.cancel()
        lyricsJob = viewModelScope.launch {
            _uiState.update { it.copy(lyricsLoading = true) }
            val app = getApplication<Application>()
            val readOutcome = withContext(Dispatchers.IO) {
                try {
                    app.contentResolver.openInputStream(uri)?.use { stream ->
                        LyricsRepository.readAndValidateImportedLrc(stream)
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Failed reading imported .lrc URI: $uri", e)
                    null
                }
            }
            if (!isActive || _uiState.value.currentTrack?.id != track.id) return@launch

            val validLrc = when (readOutcome) {
                is LyricsRepository.ImportedLrcReadResult.Valid -> readOutcome.text
                LyricsRepository.ImportedLrcReadResult.TooLarge -> {
                    _uiState.update {
                        it.copy(
                            lyricsLoading = false,
                            statusBanner = "File lirik terlalu besar (maks. 512 KB)."
                        )
                    }
                    return@launch
                }
                LyricsRepository.ImportedLrcReadResult.InvalidFormat -> {
                    _uiState.update {
                        it.copy(
                            lyricsLoading = false,
                            statusBanner = "File yang dipilih bukan file lirik .lrc yang valid."
                        )
                    }
                    return@launch
                }
                null -> {
                    _uiState.update {
                        it.copy(
                            lyricsLoading = false,
                            statusBanner = "Gagal membaca file .lrc yang dipilih."
                        )
                    }
                    return@launch
                }
            }

            val data = withContext(Dispatchers.IO) {
                RomajiConverter.ensureLoaded(app)
                LyricsRepository.saveCachedLyrics(app, track.id, LyricsSource.SIDECAR_LRC, validLrc)
                LyricsRepository.buildLyricsData(
                    context = app,
                    trackId = track.id,
                    source = LyricsSource.SIDECAR_LRC,
                    rawText = validLrc,
                    translateLang = _uiState.value.translateLang
                )
            }
            if (_uiState.value.currentTrack?.id == track.id && isActive) {
                _uiState.update {
                    it.copy(
                        lyrics = data,
                        lyricsLoading = false,
                        activeLyricIndex = findActiveLyricIndex(data.lines, it.positionMs),
                        dictionaryReady = RomajiConverter.isReady(),
                        statusBanner = resolveBanner(data) ?: "File .lrc diimpor & dikonversi ke Romaji."
                    )
                }
            }
        }
    }

    suspend fun convertStandaloneText(text: String, translateLang: String): LyricsData {
        return withContext(Dispatchers.IO) {
            RomajiConverter.ensureLoaded(getApplication())
            LyricsRepository.buildLyricsData(
                context = getApplication(),
                trackId = null,
                source = LyricsSource.MANUAL,
                rawText = text,
                translateLang = translateLang
            )
        }
    }

    // --- Equalizer ---
    private fun syncEqualizerUiState(bandsOverride: List<EqBandState>? = null) {
        _uiState.update { state ->
            sessionCoordinator.syncEqualizerSnapshot(
                state = state,
                available = EqualizerHelper.isAvailable(),
                enabled = EqualizerHelper.isEnabled(),
                preset = EqualizerHelper.currentPreset(),
                bands = bandsOverride ?: EqualizerHelper.getBands()
            )
        }
    }

    fun setEqEnabled(enabled: Boolean) {
        EqualizerHelper.setEnabled(enabled)
        syncEqualizerUiState()
    }

    fun applyEqPreset(preset: String) {
        val bands = EqualizerHelper.applyPreset(preset)
        syncEqualizerUiState(bands)
    }

    fun setEqBandLevel(band: Short, levelMb: Short) {
        EqualizerHelper.setBandLevel(band, levelMb)
        syncEqualizerUiState()
    }

    override fun onCleared() {
        tickerJob?.cancel()
        lyricsJob?.cancel()
        artworkJob?.cancel()
        mediaController?.removeListener(playerListener)
        controllerFuture?.let { MediaController.releaseFuture(it) }
        super.onCleared()
    }
}
