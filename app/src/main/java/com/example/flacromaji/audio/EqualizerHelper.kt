package com.example.flacromaji.audio

import android.media.audiofx.Equalizer
import android.util.Log
import com.example.flacromaji.model.EqBandState

object EqualizerHelper {
    private const val TAG = "EqualizerHelper"
    private var equalizer: Equalizer? = null
    private var currentSessionId: Int = -1
    private var isEnabled: Boolean = false
    private val bandLevelsMb = mutableMapOf<Short, Short>()

    val presets: Map<String, List<Int>> = linkedMapOf(
        "Flat" to listOf(0, 0, 0, 0, 0),
        "Bass Boost" to listOf(500, 350, 0, 0, 100),
        "Vocal / J-Pop" to listOf(-150, 100, 350, 300, 150),
        "Rock / Metal" to listOf(400, 200, -100, 300, 400),
        "Clear Treble" to listOf(0, 0, 100, 350, 550)
    )

    fun attachSession(audioSessionId: Int) {
        if (audioSessionId <= 0 || audioSessionId == currentSessionId) return
        release()
        try {
            val eq = Equalizer(0, audioSessionId)
            eq.enabled = isEnabled
            bandLevelsMb.forEach { (band, level) ->
                if (band < eq.numberOfBands) {
                    eq.setBandLevel(band, level)
                }
            }
            equalizer = eq
            currentSessionId = audioSessionId
        } catch (e: Exception) {
            Log.w(TAG, "Equalizer init failed for session $audioSessionId: ${e.message}")
        }
    }

    fun setEnabled(enabled: Boolean) {
        isEnabled = enabled
        try {
            equalizer?.enabled = enabled
        } catch (_: Exception) {
        }
    }

    fun setBandLevel(band: Short, levelMb: Short) {
        bandLevelsMb[band] = levelMb
        try {
            equalizer?.setBandLevel(band, levelMb)
        } catch (_: Exception) {
        }
    }

    fun applyPreset(presetName: String): List<EqBandState> {
        val values = presets[presetName] ?: presets["Flat"]!!
        val eq = equalizer
        val count = eq?.numberOfBands?.toInt() ?: 5
        for (i in 0 until count) {
            val level = values.getOrElse(i) { 0 }.toShort()
            setBandLevel(i.toShort(), level)
        }
        return getBands()
    }

    fun getBands(): List<EqBandState> {
        val eq = equalizer
        if (eq == null) {
            val defaultFreqs = listOf("60 Hz", "230 Hz", "910 Hz", "3.6 kHz", "14 kHz")
            return defaultFreqs.mapIndexed { idx, label ->
                val band = idx.toShort()
                EqBandState(
                    index = band,
                    freqLabel = label,
                    levelMb = bandLevelsMb[band] ?: 0,
                    minMb = -1200,
                    maxMb = 1200
                )
            }
        }
        val range = eq.bandLevelRange
        val minMb = range[0]
        val maxMb = range[1]
        val count = eq.numberOfBands.toInt()
        return (0 until count).map { idx ->
            val band = idx.toShort()
            val hz = eq.getCenterFreq(band) / 1000
            val label = if (hz >= 1000) {
                String.format(java.util.Locale.US, "%.1f kHz", hz / 1000f)
            } else {
                "$hz Hz"
            }
            EqBandState(
                index = band,
                freqLabel = label,
                levelMb = eq.getBandLevel(band),
                minMb = minMb,
                maxMb = maxMb
            )
        }
    }

    fun release() {
        try {
            equalizer?.release()
        } catch (_: Exception) {
        }
        equalizer = null
        currentSessionId = -1
    }
}
