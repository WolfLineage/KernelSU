/*
 * Ported and adapted from LyraVoid/FinaSU (GPL-3.0).
 */
package com.vorthas.yusu.ui.screen.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.vorthas.yusu.R
import kotlin.math.roundToInt

@Composable
fun MediaFileRow(
    filename: String?,
    icon: ImageVector? = null,
    onClick: () -> Unit,
) {
    ListItem(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        leadingContent = icon?.let { { Icon(it, contentDescription = null) } },
        headlineContent = { Text(stringResource(R.string.media_select_file)) },
        supportingContent = { Text(filename ?: stringResource(R.string.media_no_file)) },
    )
}

@Composable
fun ClearMediaRow(onClick: () -> Unit) {
    var confirm by remember { mutableStateOf(false) }
    ListItem(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { confirm = true },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        headlineContent = { Text(stringResource(R.string.media_clear)) },
    )
    if (confirm) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text(stringResource(R.string.media_clear)) },
            text = { Text(stringResource(R.string.media_clear_confirm)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirm = false
                        onClick()
                    },
                ) {
                    Text(stringResource(R.string.media_clear))
                }
            },
            dismissButton = {
                TextButton(onClick = { confirm = false }) {
                    Text(stringResource(android.R.string.cancel))
                }
            },
        )
    }
}

/**
 * A media setting driven by a 0%..100% slider.
 *
 * A drag updates the setting on every frame so a volume move is heard while the thumb travels;
 * [onCommit] persists once the gesture settles. Values snap to whole percents so the label
 * always matches the stored value.
 */
@Composable
fun MediaSlider(
    title: String,
    value: Float,
    icon: ImageVector? = null,
    onValueChange: (Float) -> Unit,
    onCommit: () -> Unit,
) {
    val clamped = value.coerceIn(0f, 1f)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (icon != null) {
                Icon(icon, contentDescription = null)
            }
            Text(
                text = title,
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.bodyLarge,
            )
            Text(
                text = "${(clamped * 100f).roundToInt()}%",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Slider(
            value = clamped,
            valueRange = 0f..1f,
            onValueChange = { onValueChange(snapToPercent(it)) },
            onValueChangeFinished = onCommit,
        )
    }
}

private fun snapToPercent(value: Float): Float =
    (value.coerceIn(0f, 1f) * 100f).roundToInt() / 100f
