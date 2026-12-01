package com.vorthas.yusu.ui.component.bottombar

import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.vorthas.yusu.Natives
import com.vorthas.yusu.R
import com.vorthas.yusu.data.repository.SettingsRepositoryImpl
import com.vorthas.yusu.media.MediaFeedback
import com.vorthas.yusu.ui.LocalMainPagerState
import com.vorthas.yusu.ui.component.material.ChromeEdge
import com.vorthas.yusu.ui.component.material.WallpaperChromeZone
import com.vorthas.yusu.ui.theme.LocalRailAnimating
import com.vorthas.yusu.wallpaper.LocalFolkWallpaperTokens
import kotlinx.coroutines.delay
import top.yukonga.miuix.kmp.basic.BadgedBox
import top.yukonga.miuix.kmp.basic.NavigationRail
import top.yukonga.miuix.kmp.basic.NavigationRailItem
import top.yukonga.miuix.kmp.basic.NavigationRailValue
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.rememberNavigationRailState
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
fun NavigationRailMiuix(
    navigationBadge: NavigationBadgeState,
    enableFileManager: Boolean,
    enableTerminal: Boolean,
    modifier: Modifier = Modifier,
) {
    val fullFeatured = Natives.isFullFeatured()
    if (!fullFeatured) return

    val mainState = LocalMainPagerState.current
    val wallpaperTokens = LocalFolkWallpaperTokens.current

    val visible = visibleDestinations(enableFileManager, enableTerminal)
    val items = visible.map { item ->
        Pair(stringResource(item.destination.label), item.destination.icon)
    }
    val settingsRepo = remember { SettingsRepositoryImpl() }
    val state = rememberNavigationRailState(
        initialValue = if (settingsRepo.navigationRailExpanded) {
            NavigationRailValue.Expanded
        } else {
            NavigationRailValue.Collapsed
        },
    )
    val railAnimating = LocalRailAnimating.current
    LaunchedEffect(state.currentValue) {
        settingsRepo.navigationRailExpanded = state.isExpanded
        // The rail morph spring settles in ~0.55s. Suspend the page-wide blur for
        // that window: the per-frame width change otherwise re-records the whole
        // page's backdrop and re-runs the 25f blur shader, which janks on tablets.
        // Keying on currentValue cancels the previous delay on rapid toggles.
        railAnimating.value = true
        delay(600)
        railAnimating.value = false
    }

    WallpaperChromeZone(
        edge = ChromeEdge.Start,
        modifier = modifier,
        material = wallpaperTokens?.chrome,
    ) {
        NavigationRail(
            state = state,
            color = if (wallpaperTokens != null) Color.Transparent else MiuixTheme.colorScheme.surface,
            expandContentDescription = stringResource(R.string.nav_rail_expand),
            collapseContentDescription = stringResource(R.string.nav_rail_collapse),
        ) {
            items.forEachIndexed { index, (label, icon) ->
                val visibleItem = visible[index]
                val page = visibleItem.page
                val destination = visibleItem.destination
                val selected = mainState.selectedPage == page
                val badge = navigationBadgeFor(page, navigationBadge)
                val hasCustomIcon = rememberCustomNavIconUri(destination) != null
                if (hasCustomIcon) {
                    val contentColor = if (selected) {
                        MiuixTheme.colorScheme.onBackground
                    } else {
                        MiuixTheme.colorScheme.onSurfaceVariantSummary
                    }
                    val iconSlot: @Composable () -> Unit = {
                        val iconContent: @Composable () -> Unit = {
                            NavBarIcon(
                                destination = destination,
                                isSelected = selected,
                                tint = contentColor,
                                fallbackVector = icon,
                            )
                        }
                        if (badge != null) {
                            BadgedBox(badge = { badge() }) { iconContent() }
                        } else {
                            iconContent()
                        }
                    }
                    if (state.isExpanded) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(56.dp)
                                .clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = null,
                                ) {
                                    if (!selected) {
                                        MediaFeedback.navigation()
                                        mainState.animateToPage(page)
                                    }
                                }
                                .padding(horizontal = 16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            iconSlot()
                            Text(
                                text = label,
                                color = contentColor,
                                fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    } else {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(56.dp)
                                .clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = null,
                                ) {
                                    if (!selected) {
                                        MediaFeedback.navigation()
                                        mainState.animateToPage(page)
                                    }
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            iconSlot()
                        }
                    }
                } else {
                    NavigationRailItem(
                        selected = selected,
                        onClick = {
                            if (!selected) {
                                MediaFeedback.navigation()
                            }
                            mainState.animateToPage(page)
                        },
                        icon = icon,
                        label = label,
                        badge = badge,
                    )
                }
            }
        }
    }
}
