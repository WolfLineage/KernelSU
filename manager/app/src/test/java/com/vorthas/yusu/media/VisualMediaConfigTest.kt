/*
 * Ported and adapted from LyraVoid/FinaSU and LyraVoid/FolkPatch (GPL-3.0).
 */
package com.vorthas.yusu.media

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class VisualMediaConfigTest {
    @After
    fun reset() {
        VisualMediaConfig.applySettings(JSONObject())
        MusicConfig.setVolumeValue(1.0f)
        SoundEffectConfig.setScopeValue(SoundEffectConfig.SCOPE_GLOBAL)
        SoundEffectConfig.setSourceTypeValue(SoundEffectConfig.SOURCE_TYPE_LOCAL)
        SoundEffectConfig.setPresetNameValue(SoundEffectConfig.PRESETS.first())
        SoundEffectConfig.setStartupSourceTypeValue(SoundEffectConfig.SOURCE_TYPE_LOCAL)
        SoundEffectConfig.setStartupPresetNameValue(SoundEffectConfig.STARTUP_PRESETS.first())
        VibrationConfig.setIntensityValue(0.5f)
        VibrationConfig.setScopeValue(VibrationConfig.SCOPE_GLOBAL)
    }

    @Test
    fun folkPatchFieldsKeepNormalizedTitleOffsetDuringRoundTrip() {
        val source = JSONObject()
            .put("isVideoBackgroundEnabled", true)
            .put("videoVolume", 0.25)
            .put("isAdvancedTitleStyleEnabled", true)
            .put("titleImageDayOpacity", 0.8)
            .put("titleImageNightOpacity", 0.4)
            .put("titleImageDim", 0.3)
            .put("titleImageOffsetX", 1.5)
        VisualMediaConfig.applySettings(source)
        val exported = JSONObject().also(VisualMediaConfig::writeConfig)
        for (key in source.keys()) {
            if (source.get(key) is Number) {
                assertEquals(source.getDouble(key), exported.getDouble(key), 0.00001)
            } else {
                assertEquals(source.get(key), exported.get(key))
            }
        }
        assertEquals(1.5f, VisualMediaConfig.titleOffsetX, 0f)
    }

    @Test
    fun imageOnlyThemeClearsPreviousVisualMediaSettings() {
        VisualMediaConfig.videoEnabled = true
        VisualMediaConfig.titleEnabled = true
        VisualMediaConfig.titleOffsetX = 1f
        VisualMediaConfig.applySettings(JSONObject())
        assertFalse(VisualMediaConfig.videoEnabled)
        assertFalse(VisualMediaConfig.titleEnabled)
        assertEquals(0f, VisualMediaConfig.videoVolume, 0f)
        assertEquals(1f, VisualMediaConfig.titleDayOpacity, 0f)
        assertEquals(0f, VisualMediaConfig.titleOffsetX, 0f)
    }

    @Test
    fun malformedRangesAreClampedBeforeRendering() {
        VisualMediaConfig.applySettings(
            JSONObject()
                .put("videoVolume", 5)
                .put("titleImageDim", -1)
                .put("titleImageOffsetX", -200)
        )
        assertEquals(1f, VisualMediaConfig.videoVolume, 0f)
        assertEquals(0f, VisualMediaConfig.titleDim, 0f)
        assertEquals(-2f, VisualMediaConfig.titleOffsetX, 0f)
    }

    @Test
    fun titleTextModeFallsBackToDefaultForUnknownKeys() {
        assertEquals(TitleTextMode.DEFAULT, TitleTextMode.fromKey(null))
        assertEquals(TitleTextMode.DEFAULT, TitleTextMode.fromKey("unknown"))
        assertEquals(TitleTextMode.KERNELSU, TitleTextMode.fromKey("kernelsu"))
        assertEquals(TitleTextMode.CUSTOM, TitleTextMode.fromKey("custom"))
    }

    @Test
    fun audioAndVibrationConfigsClampValuesAndFallbackInvalidEnums() {
        MusicConfig.setVolumeValue(2.5f)
        assertEquals(1.0f, MusicConfig.volume, 0f)
        MusicConfig.setVolumeValue(-0.5f)
        assertEquals(0.0f, MusicConfig.volume, 0f)

        SoundEffectConfig.setScopeValue("invalid")
        assertEquals(SoundEffectConfig.SCOPE_GLOBAL, SoundEffectConfig.scope)
        SoundEffectConfig.setScopeValue(SoundEffectConfig.SCOPE_BOTTOM_BAR)
        assertEquals(SoundEffectConfig.SCOPE_BOTTOM_BAR, SoundEffectConfig.scope)
        SoundEffectConfig.setSourceTypeValue("invalid")
        assertEquals(SoundEffectConfig.SOURCE_TYPE_LOCAL, SoundEffectConfig.sourceType)
        SoundEffectConfig.setPresetNameValue("NonExistentPreset")
        assertEquals(SoundEffectConfig.PRESETS.first(), SoundEffectConfig.presetName)
        SoundEffectConfig.setStartupPresetNameValue("NonExistentPreset")
        assertEquals(SoundEffectConfig.STARTUP_PRESETS.first(), SoundEffectConfig.startupPresetName)

        VibrationConfig.setIntensityValue(9.0f)
        assertEquals(1.0f, VibrationConfig.vibrationIntensity, 0f)
        VibrationConfig.setIntensityValue(-1.0f)
        assertEquals(0.0f, VibrationConfig.vibrationIntensity, 0f)
        VibrationConfig.setScopeValue("invalid")
        assertEquals(VibrationConfig.SCOPE_GLOBAL, VibrationConfig.scope)
        VibrationConfig.setScopeValue(VibrationConfig.SCOPE_BOTTOM_BAR)
        assertEquals(VibrationConfig.SCOPE_BOTTOM_BAR, VibrationConfig.scope)
    }
}
