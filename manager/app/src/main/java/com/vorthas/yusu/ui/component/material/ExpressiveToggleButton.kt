package com.vorthas.yusu.ui.component.material

import androidx.compose.foundation.layout.RowScope
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ToggleButton
import androidx.compose.material3.ToggleButtonColors
import androidx.compose.material3.ToggleButtonDefaults
import androidx.compose.material3.ToggleButtonShapes
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import com.vorthas.yusu.wallpaper.LocalFolkWallpaperTokens

@Composable
fun ExpressiveToggleButton(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    shapes: ToggleButtonShapes,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    colors: ToggleButtonColors = expressiveToggleButtonColors(),
    content: @Composable RowScope.() -> Unit,
) {
    ToggleButton(
        checked = checked,
        onCheckedChange = onCheckedChange,
        modifier = modifier,
        enabled = enabled,
        colors = colors,
        shapes = shapes,
        content = content,
    )
}

@Composable
fun expressiveToggleButtonColors(
    checkedContainerColor: Color = LocalFolkWallpaperTokens.current?.selection?.fill ?: MaterialTheme.colorScheme.primary,
    checkedContentColor: Color = LocalFolkWallpaperTokens.current?.selection?.contentColor ?: MaterialTheme.colorScheme.onPrimary,
    containerColor: Color = LocalFolkWallpaperTokens.current?.group?.fill ?: MaterialTheme.colorScheme.surfaceContainerHighest,
    contentColor: Color = LocalFolkWallpaperTokens.current?.group?.contentColor ?: MaterialTheme.colorScheme.onSurface,
): ToggleButtonColors = ToggleButtonDefaults.colors(
    checkedContainerColor = checkedContainerColor,
    checkedContentColor = checkedContentColor,
    containerColor = containerColor,
    contentColor = contentColor,
)
