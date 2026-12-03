package com.example.flacromaji

import android.app.UiModeManager
import com.example.flacromaji.lyrics.RomajiConverter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.FileInputStream

class FoundationFixesTest {

    private fun resolveAssetsDir(): File {
        val candidates = listOf(File("src/main/assets"), File("app/src/main/assets"))
        return candidates.firstOrNull { it.isDirectory }
            ?: error("Could not locate src/main/assets from ${File(".").absolutePath}")
    }

    @Test
    fun romajiConverter_loadsUnstrippedDictionaryAsset_andConvertsKanji() {
        val assetsDir = resolveAssetsDir()
        assertFalse(
            "AGP strips .gz from assets; RomajiConverter must open an unstripped asset name",
            RomajiConverter.DICT_ASSET_NAME.endsWith(".gz")
        )
        val assetFile = File(assetsDir, RomajiConverter.DICT_ASSET_NAME)
        assertTrue("Expected asset file ${assetFile.path} to exist", assetFile.isFile)

        RomajiConverter.ensureLoadedFromStream { assetName ->
            FileInputStream(File(assetsDir, assetName))
        }
        assertTrue(RomajiConverter.isReady())

        val sakura = RomajiConverter.convertLoadedLine("桜")
        assertTrue(sakura.isJapanese)
        assertEquals("sakura", sakura.romaji)
        assertEquals("さくら", sakura.hiragana)

        val blueEyes = RomajiConverter.convertLoadedLine("碧い瞳")
        assertTrue(blueEyes.isJapanese)
        assertEquals("aoi hitomi", blueEyes.romaji)
        assertEquals("あおい ひとみ", blueEyes.hiragana)
    }

    @Test
    fun mainActivity_edgeToEdgeBarStyle_enforcesDarkModeEvenOnLightTheme() {
        val style = MainActivity.darkEdgeToEdgeBarStyle()
        val nightModeField = style.javaClass.getDeclaredField("nightMode").apply { isAccessible = true }
        val nightMode = nightModeField.getInt(style)
        assertEquals(UiModeManager.MODE_NIGHT_YES, nightMode)

        val darkScrimField = style.javaClass.getDeclaredField("darkScrim").apply { isAccessible = true }
        assertEquals(0, darkScrimField.getInt(style))
    }
}
