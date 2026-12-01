package com.vorthas.yusu.ui.component.bottombar

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ShortNavigationBar
import androidx.compose.material3.ShortNavigationBarItem
import androidx.compose.material3.ShortNavigationBarItemDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import com.vorthas.yusu.Natives
import com.vorthas.yusu.media.MediaFeedback
import com.vorthas.yusu.ui.LocalMainPagerState
import com.vorthas.yusu.ui.component.material.ChromeEdge
import com.vorthas.yusu.ui.component.material.WallpaperChromeZone
import com.vorthas.yusu.wallpaper.LocalFolkWallpaperTokens

@Composable
fun BottomBarMaterial(
    navigationBadge: NavigationBadgeState,
    enableFileManager: Boolean,
    enableTerminal: Boolean,
) {
    val fullFeatured = Natives.isFullFeatured()
    if (!fullFeatured) return

    val mainPagerState = LocalMainPagerState.current
    val items = visibleDestinations(enableFileManager, enableTerminal)
    val wallpaperTokens = LocalFolkWallpaperTokens.current

    WallpaperChromeZone(edge = ChromeEdge.Bottom, material = wallpaperTokens?.chrome) {
        ShortNavigationBar(
            containerColor = if (wallpaperTokens != null) {
                Color.Transparent
            } else {
                MaterialTheme.colorScheme.surfaceContainer
            },
            windowInsets = WindowInsets.systemBars.union(WindowInsets.displayCutout).only(
                WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom
            )
        ) {
            items.forEach { item ->
                val page = item.page
                val destination = item.destination
                val selected = mainPagerState.selectedPage == page
                ShortNavigationBarItem(
                    selected = selected,
                    onClick = {
                        if (!selected) {
                            MediaFeedback.navigation()
                            mainPagerState.animateToPage(page)
                        }
                    },
                    icon = {
                        NavigationIconWithBadge(
                            destination = destination,
                            selected = selected,
                            badge = badgeFor(page, navigationBadge),
                        )
                    },
                    label = {},
                    colors = if (wallpaperTokens != null) {
                        ShortNavigationBarItemDefaults.colors(
                            selectedIndicatorColor = Color.Transparent,
                        )
                    } else {
                        ShortNavigationBarItemDefaults.colors()
                    },
                )
            }
        }
    }
}

@Composable
internal fun NavigationIconWithBadge(
    destination: BottomBarDestination,
    selected: Boolean,
    badge: NavBadge?,
) {
    if (badge != null) {
        BadgedBox(
            badge = {
                when (badge.tone) {
                    BadgeTone.Alert -> Badge {
                        Text(badge.count.toString())
                    }

                    BadgeTone.Accent -> Badge(
                        containerColor = MaterialTheme.colorScheme.primary,
                        contentColor = MaterialTheme.colorScheme.onPrimary,
                    ) {
                        Text(badge.count.toString())
                    }
                }
            }
        ) {
            NavBarIcon(destination = destination, isSelected = selected)
        }
    } else {
        NavBarIcon(destination = destination, isSelected = selected)
    }
}
