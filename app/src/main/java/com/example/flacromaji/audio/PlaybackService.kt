package com.example.flacromaji.audio

import android.app.PendingIntent
import android.content.Intent
import android.os.Bundle
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.example.flacromaji.MainActivity
import java.util.Locale

class PlaybackService : MediaSessionService() {

    private var mediaSession: MediaSession? = null

    companion object {
        const val KEY_AUDIO_SPECS = "audio_specs"

        @Deprecated("Replaced by KEY_AUDIO_SPECS in MediaSession extras")
        @Volatile
        var latestAudioSpecs: String = ""

        @OptIn(UnstableApi::class)
        internal fun formatAudioSpecs(
            sampleRateHz: Int,
            pcmEncoding: Int,
            channelCount: Int
        ): String {
            if (sampleRateHz <= 0) return ""
            val khz = String.format(Locale.US, "%.1f kHz", sampleRateHz / 1000f)
            val bitDepth = when (pcmEncoding) {
                C.ENCODING_PCM_16BIT -> "16-bit"
                C.ENCODING_PCM_24BIT -> "24-bit"
                C.ENCODING_PCM_32BIT -> "32-bit"
                C.ENCODING_PCM_FLOAT -> "32-bit Float"
                else -> "Lossless"
            }
            val ch = if (channelCount > 1) "Stereo" else "Mono"
            return "FLAC • $bitDepth / $khz • $ch"
        }
    }

    @OptIn(UnstableApi::class)
    override fun onCreate() {
        super.onCreate()
        EqualizerHelper.init(this)

        val player = ExoPlayer.Builder(this)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .build(),
                true
            )
            .setHandleAudioBecomingNoisy(true)
            .build()

        player.addListener(object : Player.Listener {
            override fun onAudioSessionIdChanged(audioSessionId: Int) {
                EqualizerHelper.attachSession(audioSessionId)
                updateAudioSpecs(player)
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_READY) {
                    updateAudioSpecs(player)
                }
            }

            override fun onTracksChanged(tracks: Tracks) {
                updateAudioSpecs(player)
            }

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                updateAudioSpecs(player)
            }
        })

        if (player.audioSessionId != C.AUDIO_SESSION_ID_UNSET) {
            EqualizerHelper.attachSession(player.audioSessionId)
        }

        val sessionActivityIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        mediaSession = MediaSession.Builder(this, player)
            .setSessionActivity(sessionActivityIntent)
            .build()
        updateAudioSpecs(player)
    }

    @OptIn(UnstableApi::class)
    private fun updateAudioSpecs(player: ExoPlayer) {
        val format = player.audioFormat
        val specs = if (format != null) {
            formatAudioSpecs(format.sampleRate, format.pcmEncoding, format.channelCount)
        } else {
            ""
        }
        @Suppress("DEPRECATION")
        latestAudioSpecs = specs
        val extras = Bundle().apply { putString(KEY_AUDIO_SPECS, specs) }
        mediaSession?.setSessionExtras(extras)
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = mediaSession

    override fun onTaskRemoved(rootIntent: Intent?) {
        val player = mediaSession?.player
        if (player == null || !player.playWhenReady || player.mediaItemCount == 0) {
            stopSelf()
        }
    }

    override fun onDestroy() {
        EqualizerHelper.release()
        mediaSession?.run {
            player.release()
            release()
            mediaSession = null
        }
        super.onDestroy()
    }
}
