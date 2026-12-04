package com.example.flacromaji

import android.content.SharedPreferences
import com.example.flacromaji.audio.EqualizerHelper
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class EqualizerHelperTest {

    private class FakeSharedPreferences : SharedPreferences {
        val data = linkedMapOf<String, Any?>()

        override fun getAll(): MutableMap<String, *> = data.toMutableMap()
        override fun getString(key: String?, defValue: String?): String? =
            (data[key] as? String) ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (data[key] as? MutableSet<String>) ?: defValues
        override fun getInt(key: String?, defValue: Int): Int = (data[key] as? Int) ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = (data[key] as? Long) ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = (data[key] as? Float) ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean =
            (data[key] as? Boolean) ?: defValue
        override fun contains(key: String?): Boolean = data.containsKey(key)

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = linkedMapOf<String, Any?>()
            private var clearAll = false

            override fun putString(key: String?, value: String?): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }
            override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = values?.toMutableSet()
            }
            override fun putInt(key: String?, value: Int): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }
            override fun putLong(key: String?, value: Long): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }
            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }
            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = value
            }
            override fun remove(key: String?): SharedPreferences.Editor = apply {
                if (key != null) pending[key] = null
            }
            override fun clear(): SharedPreferences.Editor = apply { clearAll = true }

            override fun commit(): Boolean {
                apply()
                return true
            }

            override fun apply() {
                if (clearAll) data.clear()
                pending.forEach { (k, v) ->
                    if (v == null) data.remove(k) else data[k] = v
                }
            }
        }

        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
    }

    @Before
    fun resetEqualizer() {
        EqualizerHelper.release()
    }

    @Test
    fun orgJsonReferenceImplementation_isActiveInJvmUnitTests() {
        assertTrue(JSONObject("{\"ok\":true}").getBoolean("ok"))
    }

    @Test
    fun serializeAndParseBandLevels_roundTripsValuesAndIgnoresMalformedTokens() {
        val original = linkedMapOf<Short, Short>(
            0.toShort() to 500.toShort(),
            2.toShort() to (-250).toShort(),
            4.toShort() to 100.toShort()
        )
        val encoded = EqualizerHelper.serializeBandLevels(original)
        assertEquals(original, EqualizerHelper.parseBandLevels(encoded))

        val noisy = EqualizerHelper.parseBandLevels("0:350,bad,1:abc,-1:200,3:-400")
        assertEquals(
            mapOf(0.toShort() to 350.toShort(), 3.toShort() to (-400).toShort()),
            noisy
        )
    }

    @Test
    fun clampBandLevel_enforcesHardwareMinAndMaxBounds() {
        assertEquals((-1000).toShort(), EqualizerHelper.clampBandLevel((-1500).toShort(), (-1000).toShort(), 1000.toShort()))
        assertEquals(1000.toShort(), EqualizerHelper.clampBandLevel(1400.toShort(), (-1000).toShort(), 1000.toShort()))
        assertEquals(300.toShort(), EqualizerHelper.clampBandLevel(300.toShort(), (-1000).toShort(), 1000.toShort()))
    }

    @Test
    fun presetLevelsForBandCount_adaptsToThreeAndSevenBands_andClampsBounds() {
        val threeBands = EqualizerHelper.presetLevelsForBandCount(
            presetName = "Bass Boost",
            bandCount = 3,
            minMb = (-400).toShort(),
            maxMb = 400.toShort()
        )
        assertEquals(3, threeBands.size)
        assertEquals(400.toShort(), threeBands[0])
        assertTrue(threeBands.all { it in -400..400 })

        val sevenBands = EqualizerHelper.presetLevelsForBandCount(
            presetName = "Vocal / J-Pop",
            bandCount = 7,
            minMb = (-1200).toShort(),
            maxMb = 1200.toShort()
        )
        assertEquals(7, sevenBands.size)
        assertTrue(sevenBands.all { it in -1200..1200 })
    }

    @Test
    fun initWithPrefs_restoresSavedEnabledPresetAndBandLevels_andPersistsUpdates() {
        val prefs = FakeSharedPreferences().apply {
            data["eq_enabled"] = true
            data["eq_preset"] = "Bass Boost"
            data["eq_band_levels"] = "0:500,1:350,2:0,3:0,4:100"
        }

        EqualizerHelper.initWithPrefs(prefs)
        assertTrue(EqualizerHelper.isEnabled())
        assertEquals("Bass Boost", EqualizerHelper.currentPreset())
        assertEquals(500.toShort(), EqualizerHelper.getBands()[0].levelMb)

        EqualizerHelper.setBandLevel(2.toShort(), 250.toShort())
        assertEquals("Custom", EqualizerHelper.currentPreset())
        assertEquals("Custom", prefs.data["eq_preset"])
        assertEquals(250.toShort(), EqualizerHelper.parseBandLevels(prefs.data["eq_band_levels"] as String)[2.toShort()])

        EqualizerHelper.setEnabled(false)
        assertFalse(EqualizerHelper.isEnabled())
        assertEquals(false, prefs.data["eq_enabled"])
    }

    @Test
    fun attachFailure_marksEqualizerUnavailable() {
        EqualizerHelper.attachWithFactory(99) {
            throw UnsupportedOperationException("No hardware EQ")
        }
        assertFalse(EqualizerHelper.isAvailable())
    }
}
