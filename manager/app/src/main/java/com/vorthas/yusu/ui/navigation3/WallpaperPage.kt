/*
 * Ported and adapted from LyraVoid/FinaSU (GPL-3.0).
 */
package com.vorthas.yusu.ui.navigation3

import com.vorthas.yusu.ui.component.bottombar.BottomBarDestination
import com.vorthas.yusu.wallpaper.WallpaperConfig
import top.yukonga.miuix.kmp.nav.core.NavKey

/**
 * Maps a YuSU main-pager index (aligned with [BottomBarDestination]) to its corresponding
 * [WallpaperConfig] page slot.
 */
fun wallpaperPageForMainIndex(pageIndex: Int): Int =
    BottomBarDestination.entries.getOrNull(pageIndex)?.let(::wallpaperPageForDestination)
        ?: WallpaperConfig.PAGE_HOME

/**
 * Maps a [BottomBarDestination] tab to its [WallpaperConfig] page slot.
 */
fun wallpaperPageForDestination(destination: BottomBarDestination): Int = when (destination) {
    BottomBarDestination.Home -> WallpaperConfig.PAGE_HOME
    BottomBarDestination.SuperUser -> WallpaperConfig.PAGE_SUPERUSER
    BottomBarDestination.Module -> WallpaperConfig.PAGE_MODULE
    BottomBarDestination.FileManager,
    BottomBarDestination.Terminal,
    -> WallpaperConfig.PAGE_PLUGIN

    BottomBarDestination.Setting -> WallpaperConfig.PAGE_SETTINGS
}

/**
 * The wallpaper page owned by the current navigation destination.
 *
 * Routes without a section of their own inherit the nearest route below them, so editors,
 * script runners, and flash flows keep their parent page's wallpaper.
 */
fun wallpaperPageFor(backStack: List<NavKey>, fallback: Int): Int =
    backStack.asReversed().firstNotNullOfOrNull { it.wallpaperPage } ?: fallback

private val NavKey.wallpaperPage: Int?
    get() = when (this) {
        Route.Home,
        Route.Susfs,
        Route.Install,
        -> WallpaperConfig.PAGE_HOME

        Route.SuperUser,
        Route.Sulog,
        is Route.AppProfile,
        Route.AppProfileTemplate,
        is Route.TemplateEditor,
        -> WallpaperConfig.PAGE_SUPERUSER

        Route.Module,
        Route.ModuleRepo,
        is Route.ModuleRepoDetail,
        is Route.ExecuteModuleAction,
        -> WallpaperConfig.PAGE_MODULE

        is Route.FileManager,
        is Route.InstalledApps,
        is Route.Terminal,
        -> WallpaperConfig.PAGE_PLUGIN

        Route.Settings,
        Route.About,
        Route.ColorPalette,
        Route.ThemeStore,
        Route.MyThemes,
        Route.Wallpaper,
        Route.WallpaperGallery,
        -> WallpaperConfig.PAGE_SETTINGS

        else -> null
    }
