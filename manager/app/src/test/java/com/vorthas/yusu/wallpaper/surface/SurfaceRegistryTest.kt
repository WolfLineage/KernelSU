/*
 * Ported and adapted from LyraVoid/FinaSU and LyraVoid/FolkPatch (GPL-3.0).
 */
package com.vorthas.yusu.wallpaper.surface

import com.vorthas.yusu.data.model.HomeLayoutStyle
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SurfaceRegistryTest {
    private fun ids(layout: String, statsTop: String) =
        SurfaceRegistry.forLayout(layout, statsTop).map { it.id }

    @Test fun statsGridHeaderExposesTheGridWorkCard() {
        assertTrue(SurfaceRegistry.GRID_WORK_CARD in ids(HomeLayoutStyle.STATS, "grid"))
    }

    @Test fun statsListHeaderHidesTheGridWorkCard() {
        assertFalse(SurfaceRegistry.GRID_WORK_CARD in ids(HomeLayoutStyle.STATS, "list"))
    }

    @Test fun gridLayoutKeepsItsWorkCard() {
        assertTrue(SurfaceRegistry.GRID_WORK_CARD in ids(HomeLayoutStyle.GRID, "list"))
    }
}
