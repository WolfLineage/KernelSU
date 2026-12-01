/*
 * Ported and adapted from LyraVoid/FinaSU (GPL-3.0).
 */
package com.vorthas.yusu.ui.navigation3

import com.vorthas.yusu.ui.component.bottombar.BottomBarDestination
import com.vorthas.yusu.ui.screen.flash.FlashIt
import com.vorthas.yusu.wallpaper.WallpaperConfig
import org.junit.Assert.assertEquals
import org.junit.Test

class WallpaperPageTest {
    @Test
    fun childRouteUsesItsOwnSectionInsteadOfTheVisibleMainPage() {
        assertEquals(
            WallpaperConfig.PAGE_SETTINGS,
            wallpaperPageFor(
                listOf(Route.Main, Route.ThemeStore),
                WallpaperConfig.PAGE_HOME,
            ),
        )
        assertEquals(
            WallpaperConfig.PAGE_SETTINGS,
            wallpaperPageFor(
                listOf(Route.Main, Route.MyThemes),
                WallpaperConfig.PAGE_HOME,
            ),
        )
        assertEquals(
            WallpaperConfig.PAGE_SETTINGS,
            wallpaperPageFor(
                listOf(Route.Main, Route.Wallpaper),
                WallpaperConfig.PAGE_HOME,
            ),
        )
        assertEquals(
            WallpaperConfig.PAGE_SETTINGS,
            wallpaperPageFor(
                listOf(Route.Main, Route.WallpaperGallery),
                WallpaperConfig.PAGE_HOME,
            ),
        )
        assertEquals(
            WallpaperConfig.PAGE_MODULE,
            wallpaperPageFor(listOf(Route.Main, Route.ModuleRepo), WallpaperConfig.PAGE_HOME),
        )
        assertEquals(
            WallpaperConfig.PAGE_SUPERUSER,
            wallpaperPageFor(listOf(Route.Main, Route.AppProfile(1000)), WallpaperConfig.PAGE_HOME),
        )
        assertEquals(
            WallpaperConfig.PAGE_HOME,
            wallpaperPageFor(listOf(Route.Main, Route.Susfs), WallpaperConfig.PAGE_SETTINGS),
        )
        assertEquals(
            WallpaperConfig.PAGE_PLUGIN,
            wallpaperPageFor(listOf(Route.Main, Route.FileManager()), WallpaperConfig.PAGE_HOME),
        )
        assertEquals(
            WallpaperConfig.PAGE_PLUGIN,
            wallpaperPageFor(listOf(Route.Main, Route.Terminal()), WallpaperConfig.PAGE_HOME),
        )
    }

    @Test
    fun childWithoutASectionInheritsTheNearestParent() {
        val flash = Route.Flash(FlashIt.FlashModules(emptyList()))
        val editor = Route.TextEditor(path = "/data/adb/test.conf")
        assertEquals(
            WallpaperConfig.PAGE_SETTINGS,
            wallpaperPageFor(
                listOf(Route.Main, Route.Wallpaper, flash),
                WallpaperConfig.PAGE_HOME,
            ),
        )
        assertEquals(
            WallpaperConfig.PAGE_PLUGIN,
            wallpaperPageFor(
                listOf(Route.Main, Route.FileManager(), editor),
                WallpaperConfig.PAGE_HOME,
            ),
        )
        assertEquals(
            WallpaperConfig.PAGE_HOME,
            wallpaperPageFor(listOf(Route.Main, flash), WallpaperConfig.PAGE_HOME),
        )
    }

    @Test
    fun mainPagerIndexMapsYuSuBottomBarDestinations() {
        assertEquals(
            WallpaperConfig.PAGE_HOME,
            wallpaperPageForMainIndex(BottomBarDestination.Home.ordinal),
        )
        assertEquals(
            WallpaperConfig.PAGE_SUPERUSER,
            wallpaperPageForMainIndex(BottomBarDestination.SuperUser.ordinal),
        )
        assertEquals(
            WallpaperConfig.PAGE_MODULE,
            wallpaperPageForMainIndex(BottomBarDestination.Module.ordinal),
        )
        assertEquals(
            WallpaperConfig.PAGE_PLUGIN,
            wallpaperPageForMainIndex(BottomBarDestination.FileManager.ordinal),
        )
        assertEquals(
            WallpaperConfig.PAGE_PLUGIN,
            wallpaperPageForMainIndex(BottomBarDestination.Terminal.ordinal),
        )
        assertEquals(
            WallpaperConfig.PAGE_SETTINGS,
            wallpaperPageForMainIndex(BottomBarDestination.Setting.ordinal),
        )
        assertEquals(WallpaperConfig.PAGE_HOME, wallpaperPageForMainIndex(-1))
        assertEquals(WallpaperConfig.PAGE_HOME, wallpaperPageForMainIndex(99))
    }
}
