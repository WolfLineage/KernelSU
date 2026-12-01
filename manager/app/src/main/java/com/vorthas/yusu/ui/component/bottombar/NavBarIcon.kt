/*
 * Ported and adapted from LyraVoid/FinaSU and LyraVoid/FolkPatch (GPL-3.0).
 */
package com.vorthas.yusu.ui.component.bottombar

import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.vorthas.yusu.ui.theme.LocalThemePreview
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Resolves the active custom icon URI for [destination], respecting live theme previews first
 * and falling back to [BottomBarIconConfig] when custom icons are enabled.
 */
@Composable
fun rememberCustomNavIconUri(destination: BottomBarDestination): String? {
    val previewIcons = LocalThemePreview.current?.navIcons
    val revision by BottomBarIconConfig.revision.collectAsState()
    return remember(revision, destination, previewIcons) {
        when {
            previewIcons != null -> previewIcons[destination]?.let { Uri.fromFile(it).toString() }
            BottomBarIconConfig.isEnabled -> BottomBarIconConfig.getCustomIconUri(destination.name)
            else -> null
        }
    }
}

/**
 * Renders a navigation destination icon. Prefers the custom PNG icon from [BottomBarIconConfig]
 * (or the active [LocalThemePreview]) when enabled and available, falling back cleanly to the
 * stock vector icon.
 */
@Composable
fun NavBarIcon(
    destination: BottomBarDestination,
    isSelected: Boolean,
    modifier: Modifier = Modifier,
    tint: Color = LocalContentColor.current,
    fallbackVector: ImageVector = if (isSelected) destination.selectedIcon else destination.unselectedIcon,
    customIconSize: Dp = 24.dp,
) {
    val customUri = rememberCustomNavIconUri(destination)
    if (customUri != null) {
        val cached = remember(customUri) { BottomBarIconConfig.getCachedBitmap(customUri) }
        val bitmap by produceState<Bitmap?>(initialValue = cached, customUri) {
            value = BottomBarIconConfig.getCachedBitmap(customUri) ?: withContext(Dispatchers.IO) {
                BottomBarIconConfig.loadIconBitmap(customUri)
            }
        }
        val loaded = bitmap
        if (loaded != null) {
            Image(
                bitmap = loaded.asImageBitmap(),
                contentDescription = stringResource(destination.label),
                modifier = modifier.size(customIconSize),
                contentScale = ContentScale.Fit,
            )
            return
        }
    }

    Icon(
        imageVector = fallbackVector,
        contentDescription = stringResource(destination.label),
        modifier = modifier,
        tint = tint,
    )
}
