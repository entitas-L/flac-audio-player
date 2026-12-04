package com.example.flacromaji

import androidx.media3.common.C
import com.example.flacromaji.audio.PlaybackService
import org.junit.Assert.assertEquals
import org.junit.Test

class PlaybackServiceSpecsTest {

    @Test
    fun formatAudioSpecs_formatsBitDepthSampleRateAndChannels() {
        assertEquals("audio_specs", PlaybackService.KEY_AUDIO_SPECS)

        assertEquals(
            "FLAC • 16-bit / 44.1 kHz • Stereo",
            PlaybackService.formatAudioSpecs(44100, C.ENCODING_PCM_16BIT, 2)
        )
        assertEquals(
            "FLAC • 24-bit / 96.0 kHz • Stereo",
            PlaybackService.formatAudioSpecs(96000, C.ENCODING_PCM_24BIT, 2)
        )
        assertEquals(
            "FLAC • 32-bit / 192.0 kHz • Mono",
            PlaybackService.formatAudioSpecs(192000, C.ENCODING_PCM_32BIT, 1)
        )
        assertEquals(
            "FLAC • 32-bit Float / 48.0 kHz • Stereo",
            PlaybackService.formatAudioSpecs(48000, C.ENCODING_PCM_FLOAT, 2)
        )
        assertEquals(
            "FLAC • Lossless / 48.0 kHz • Stereo",
            PlaybackService.formatAudioSpecs(48000, C.ENCODING_INVALID, 2)
        )
        assertEquals("", PlaybackService.formatAudioSpecs(0, C.ENCODING_PCM_16BIT, 2))
    }
}
