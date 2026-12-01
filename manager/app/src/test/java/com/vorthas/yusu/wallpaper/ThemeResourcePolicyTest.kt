/*
 * Ported and adapted from LyraVoid/FinaSU and LyraVoid/FolkPatch (GPL-3.0).
 */
package com.vorthas.yusu.wallpaper

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ThemeResourcePolicyTest {
    @Test fun resourcePriorityDoesNotDependOnZipEntryOrder() {
        val files = linkedMapOf(
            "background.webp" to File("webp"),
            "background.png" to File("png"),
            "background.jpg" to File("jpg"),
            "video_background.mkv" to File("mkv"),
            "video_background.mp4" to File("mp4"),
            "font.otf" to File("otf"),
            "font.ttf" to File("ttf"),
        )
        assertEquals(File("jpg"), ThemeResourcePolicy.select("background", files))
        assertEquals(File("mp4"), ThemeResourcePolicy.select("video_background", files))
        assertEquals(File("ttf"), ThemeResourcePolicy.select("font", files))
        assertNull(ThemeResourcePolicy.select("missing", files))
    }

    @Test fun wantsImageHonorsExplicitPresenceKeyOverFeatureSwitch() {
        val json = JSONObject().put("hasDashboardCardBg", true)
        assertTrue(ThemeResourcePolicy.wantsImage(json, "hasDashboardCardBg", enabled = false, hasFile = false))

        json.put("hasDashboardCardBg", false)
        assertFalse(ThemeResourcePolicy.wantsImage(json, "hasDashboardCardBg", enabled = true, hasFile = true))

        assertFalse(ThemeResourcePolicy.wantsImage(JSONObject(), "hasFocusCardAppBg", enabled = true, hasFile = true))
    }

    @Test fun wantsImageFallsBackToEnabledAndFilePresenceWithoutPresenceKey() {
        val json = JSONObject()
        assertTrue(ThemeResourcePolicy.wantsImage(json, presenceKey = null, enabled = true, hasFile = true))
        assertFalse(ThemeResourcePolicy.wantsImage(json, presenceKey = null, enabled = true, hasFile = false))
        assertFalse(ThemeResourcePolicy.wantsImage(json, presenceKey = null, enabled = false, hasFile = true))
    }
}
