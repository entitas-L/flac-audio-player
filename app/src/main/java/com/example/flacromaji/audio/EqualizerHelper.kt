package com.example.flacromaji.audio

import android.content.Context
import android.content.SharedPreferences
import android.media.audiofx.Equalizer
import android.util.Log
import com.example.flacromaji.model.EqBandState
import java.util.Locale
import kotlin.math.roundToInt

object EqualizerHelper {
    private const val TAG = "EqualizerHelper"
    private const val PREFS_NAME = "flac_romaji_prefs"
    private const val KEY_EQ_ENABLED = "eq_enabled"
    private const val KEY_EQ_PRESET = "eq_preset"
    private const val KEY_EQ_BAND_LEVELS = "eq_band_levels"
    private const val DEFAULT_MIN_MB: Short = -1200
    private const val DEFAULT_MAX_MB: Short = 1200

    private var prefs: SharedPreferences? = null
    private var equalizer: Equalizer? = null
    private var currentSessionId: Int = -1
    private var enabledState: Boolean = false
    private var activePreset: String = "Flat"
    private var hardwareAvailable: Boolean = true
    private val bandLevelsMb = mutableMapOf<Short, Short>()

    val presets: Map<String, List<Int>> = linkedMapOf(
        "Flat" to listOf(0, 0, 0, 0, 0),
        "Bass Boost" to listOf(500, 350, 0, 0, 100),
        "Vocal / J-Pop" to listOf(-150, 100, 350, 300, 150),
        "Rock / Metal" to listOf(400, 200, -100, 300, 400),
        "Clear Treble" to listOf(0, 0, 100, 350, 550)
    )

    fun init(context: Context) {
        if (prefs != null) return
        val appPrefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        initWithPrefs(appPrefs)
    }

    internal fun initWithPrefs(sharedPreferences: SharedPreferences) {
        prefs = sharedPreferences
        enabledState = sharedPreferences.getBoolean(KEY_EQ_ENABLED, false)
        activePreset = sharedPreferences.getString(KEY_EQ_PRESET, "Flat").orEmpty().ifBlank { "Flat" }
        bandLevelsMb.clear()
        val rawLevels = sharedPreferences.getString(KEY_EQ_BAND_LEVELS, "").orEmpty()
        val parsed = parseBandLevels(rawLevels)
        if (parsed.isNotEmpty()) {
            bandLevelsMb.putAll(parsed)
        } else if (activePreset != "Flat") {
            val defaults = presetLevelsForBandCount(activePreset, 5, DEFAULT_MIN_MB, DEFAULT_MAX_MB)
            defaults.forEachIndexed { idx, level -> bandLevelsMb[idx.toShort()] = level }
        }
        hardwareAvailable = true
        equalizer?.let { eq ->
            try {
                val range = eq.bandLevelRange
                val minMb = range[0]
                val maxMb = range[1]
                bandLevelsMb.forEach { (band, level) ->
                    if (band < eq.numberOfBands) {
                        eq.setBandLevel(band, clampBandLevel(level, minMb, maxMb))
                    }
                }
                eq.enabled = enabledState
            } catch (e: Exception) {
                Log.w(TAG, "Failed applying persisted EQ state to active session", e)
            }
        }
    }

    fun isAvailable(): Boolean = hardwareAvailable

    fun isEnabled(): Boolean = enabledState

    fun currentPreset(): String = activePreset

    fun attachSession(audioSessionId: Int) {
        attachWithFactory(audioSessionId) { sid -> Equalizer(0, sid) }
    }

    internal fun attachWithFactory(audioSessionId: Int, createEqualizer: (Int) -> Equalizer) {
        if (audioSessionId <= 0 || audioSessionId == currentSessionId) return
        releaseEffectOnly()
        var candidate: Equalizer? = null
        try {
            val eq = createEqualizer(audioSessionId)
            candidate = eq
            val count = eq.numberOfBands.toInt()
            if (count <= 0) {
                throw IllegalStateException("Equalizer reported $count bands")
            }
            val range = eq.bandLevelRange
            val minMb = minOf(range[0], range[1])
            val maxMb = maxOf(range[0], range[1])
            if (bandLevelsMb.isEmpty() && activePreset != "Flat") {
                presetLevelsForBandCount(activePreset, count, minMb, maxMb)
                    .forEachIndexed { idx, level -> bandLevelsMb[idx.toShort()] = level }
            }
            bandLevelsMb.forEach { (band, level) ->
                if (band < eq.numberOfBands) {
                    val clamped = clampBandLevel(level, minMb, maxMb)
                    bandLevelsMb[band] = clamped
                    eq.setBandLevel(band, clamped)
                }
            }
            eq.enabled = enabledState
            equalizer = eq
            currentSessionId = audioSessionId
            hardwareAvailable = true
        } catch (e: Exception) {
            Log.w(TAG, "Equalizer init failed for session $audioSessionId", e)
            try {
                candidate?.release()
            } catch (releaseEx: Exception) {
                Log.w(TAG, "Failed releasing unusable equalizer", releaseEx)
            }
            hardwareAvailable = false
            equalizer = null
            currentSessionId = -1
        }
    }

    fun setEnabled(enabled: Boolean) {
        enabledState = enabled
        try {
            equalizer?.enabled = enabled
        } catch (e: Exception) {
            Log.w(TAG, "Failed setting equalizer enabled=$enabled", e)
        }
        persistState()
    }

    fun setBandLevel(band: Short, levelMb: Short) {
        val eq = equalizer
        val clamped = if (eq != null) {
            try {
                val range = eq.bandLevelRange
                val c = clampBandLevel(levelMb, range[0], range[1])
                if (band >= 0 && band < eq.numberOfBands) {
                    eq.setBandLevel(band, c)
                }
                c
            } catch (e: Exception) {
                Log.w(TAG, "Failed setting equalizer band $band to $levelMb", e)
                clampBandLevel(levelMb, DEFAULT_MIN_MB, DEFAULT_MAX_MB)
            }
        } else {
            clampBandLevel(levelMb, DEFAULT_MIN_MB, DEFAULT_MAX_MB)
        }
        bandLevelsMb[band] = clamped
        activePreset = "Custom"
        persistState()
    }

    fun applyPreset(presetName: String): List<EqBandState> {
        val eq = equalizer
        val range = try {
            eq?.bandLevelRange
        } catch (e: Exception) {
            Log.w(TAG, "Failed reading equalizer band range", e)
            null
        }
        val minMb = range?.getOrNull(0) ?: DEFAULT_MIN_MB
        val maxMb = range?.getOrNull(1) ?: DEFAULT_MAX_MB
        val count = try {
            eq?.numberOfBands?.toInt() ?: 5
        } catch (e: Exception) {
            Log.w(TAG, "Failed reading equalizer band count", e)
            5
        }

        val resolvedName = if (presets.containsKey(presetName)) presetName else "Flat"
        val levels = presetLevelsForBandCount(resolvedName, count, minMb, maxMb)
        bandLevelsMb.clear()
        levels.forEachIndexed { idx, level ->
            val band = idx.toShort()
            bandLevelsMb[band] = level
            if (eq != null) {
                try {
                    eq.setBandLevel(band, level)
                } catch (e: Exception) {
                    Log.w(TAG, "Failed applying preset $resolvedName to band $band", e)
                }
            }
        }
        activePreset = resolvedName
        persistState()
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
                    minMb = DEFAULT_MIN_MB,
                    maxMb = DEFAULT_MAX_MB
                )
            }
        }
        return try {
            val range = eq.bandLevelRange
            val minMb = range[0]
            val maxMb = range[1]
            val count = eq.numberOfBands.toInt()
            (0 until count).map { idx ->
                val band = idx.toShort()
                val hz = eq.getCenterFreq(band) / 1000
                val label = if (hz >= 1000) {
                    String.format(Locale.US, "%.1f kHz", hz / 1000f)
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
        } catch (e: Exception) {
            Log.w(TAG, "Failed reading equalizer bands", e)
            emptyList()
        }
    }

    fun release() {
        releaseEffectOnly()
        hardwareAvailable = true
    }

    private fun releaseEffectOnly() {
        try {
            equalizer?.release()
        } catch (e: Exception) {
            Log.w(TAG, "Failed releasing equalizer", e)
        }
        equalizer = null
        currentSessionId = -1
    }

    private fun persistState() {
        val target = prefs ?: return
        target.edit()
            .putBoolean(KEY_EQ_ENABLED, enabledState)
            .putString(KEY_EQ_PRESET, activePreset)
            .putString(KEY_EQ_BAND_LEVELS, serializeBandLevels(bandLevelsMb))
            .apply()
    }

    internal fun serializeBandLevels(levels: Map<Short, Short>): String {
        return levels.entries
            .sortedBy { it.key }
            .joinToString(",") { "${it.key}:${it.value}" }
    }

    internal fun parseBandLevels(raw: String): Map<Short, Short> {
        if (raw.isBlank()) return emptyMap()
        val parsed = linkedMapOf<Short, Short>()
        for (token in raw.split(',')) {
            val idx = token.indexOf(':')
            if (idx <= 0) continue
            val band = token.substring(0, idx).trim().toShortOrNull() ?: continue
            val level = token.substring(idx + 1).trim().toShortOrNull() ?: continue
            if (band >= 0) {
                parsed[band] = level
            }
        }
        return parsed
    }

    internal fun clampBandLevel(levelMb: Short, minMb: Short, maxMb: Short): Short {
        return levelMb.coerceIn(minMb, maxMb)
    }

    internal fun presetLevelsForBandCount(
        presetName: String,
        bandCount: Int,
        minMb: Short,
        maxMb: Short
    ): List<Short> {
        if (bandCount <= 0) return emptyList()
        val curve = presets[presetName] ?: presets["Flat"]!!
        if (bandCount == 1) {
            return listOf(clampBandLevel(curve[curve.size / 2].toShort(), minMb, maxMb))
        }
        return (0 until bandCount).map { idx ->
            val pos = idx.toFloat() * curve.lastIndex / (bandCount - 1)
            val lo = pos.toInt().coerceIn(0, curve.lastIndex)
            val hi = (lo + 1).coerceIn(0, curve.lastIndex)
            val frac = pos - lo
            val interpolated = (curve[lo] + (curve[hi] - curve[lo]) * frac).roundToInt().toShort()
            clampBandLevel(interpolated, minMb, maxMb)
        }
    }
}
