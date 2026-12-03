package com.vorthas.yusu.ui.screen.texteditor

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.vorthas.yusu.ui.LocalUiMode
import com.vorthas.yusu.ui.UiMode
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** MT-style find/replace strip anchored above the editor's symbol bar. */
@Composable
internal fun MtFindReplaceBar(
    query: String,
    onQueryChange: (String) -> Unit,
    replacement: String,
    onReplacementChange: (String) -> Unit,
    expanded: Boolean,
    onToggleExpanded: () -> Unit,
    ignoreCase: Boolean,
    onToggleCase: () -> Unit,
    wholeWord: Boolean,
    onToggleWord: () -> Unit,
    matchIndex: Int,
    matchCount: Int,
    replaceEnabled: Boolean,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
    onReplace: () -> Unit,
    onReplaceAll: () -> Unit,
) {
    val surface = when (LocalUiMode.current) {
        UiMode.Miuix -> MiuixTheme.colorScheme.background
        UiMode.Material -> MaterialTheme.colorScheme.surfaceContainer
    }
    val textColor = when (LocalUiMode.current) {
        UiMode.Miuix -> MiuixTheme.colorScheme.onBackground
        UiMode.Material -> MaterialTheme.colorScheme.onSurface
    }
    val muted = when (LocalUiMode.current) {
        UiMode.Miuix -> MiuixTheme.colorScheme.onBackground.copy(alpha = 0.7f)
        UiMode.Material -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    val accent = when (LocalUiMode.current) {
        UiMode.Miuix -> MiuixTheme.colorScheme.primary
        UiMode.Material -> MaterialTheme.colorScheme.primary
    }
    val fieldStyle = TextStyle(color = textColor, fontSize = 14.sp)

    Column(Modifier.fillMaxWidth().background(surface).padding(horizontal = 10.dp, vertical = 4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            Icon(Icons.Default.Search, null, tint = muted, modifier = Modifier.size(18.dp))
            BoxField(
                value = query,
                onValueChange = onQueryChange,
                placeholder = "搜索",
                style = fieldStyle,
                cursorColor = accent,
                modifier = Modifier.weight(1f).padding(horizontal = 8.dp),
            )
            Text(
                text = if (matchCount == 0) "0/0" else "${matchIndex + 1}/$matchCount",
                color = muted,
                fontSize = 11.sp,
                modifier = Modifier.padding(end = 4.dp),
            )
            ToggleChip(text = "Aa", active = ignoreCase, color = accent, muted = muted, onClick = onToggleCase)
            ToggleChip(text = "全词", active = wholeWord, color = accent, muted = muted, onClick = onToggleWord)
            IconButton(onClick = onPrevious, modifier = Modifier.size(36.dp)) {
                Icon(Icons.Default.KeyboardArrowUp, "上一个", tint = textColor)
            }
            IconButton(onClick = onNext, modifier = Modifier.size(36.dp)) {
                Icon(Icons.Default.KeyboardArrowDown, "下一个", tint = textColor)
            }
            IconButton(onClick = onToggleExpanded, modifier = Modifier.size(36.dp)) {
                Icon(Icons.Default.SwapHoriz, "替换", tint = if (expanded) accent else textColor)
            }
        }
        AnimatedVisibility(
            visible = expanded,
            enter = expandVertically(
                animationSpec = tween(durationMillis = 180, easing = FastOutSlowInEasing),
                expandFrom = Alignment.Top,
            ) + fadeIn(animationSpec = tween(durationMillis = 150)),
            exit = shrinkVertically(
                animationSpec = tween(durationMillis = 150, easing = FastOutSlowInEasing),
                shrinkTowards = Alignment.Top,
            ) + fadeOut(animationSpec = tween(durationMillis = 120)),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Icon(Icons.Default.SwapHoriz, null, tint = muted, modifier = Modifier.size(18.dp))
                BoxField(
                    value = replacement,
                    onValueChange = onReplacementChange,
                    placeholder = "替换为",
                    style = fieldStyle,
                    cursorColor = accent,
                    modifier = Modifier.weight(1f).padding(horizontal = 8.dp),
                )
                TextButton(onClick = onReplace, enabled = replaceEnabled) { Text("替换", color = accent, fontSize = 12.sp) }
                TextButton(onClick = onReplaceAll, enabled = replaceEnabled) { Text("全部", color = accent, fontSize = 12.sp) }
            }
        }
    }
}

@Composable
private fun BoxField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    style: TextStyle,
    cursorColor: androidx.compose.ui.graphics.Color,
    modifier: Modifier = Modifier,
) {
    androidx.compose.foundation.layout.Box(modifier = modifier) {
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            singleLine = true,
            textStyle = style,
            cursorBrush = SolidColor(cursorColor),
            modifier = Modifier.fillMaxWidth(),
        )
        if (value.isEmpty()) Text(placeholder, color = style.color.copy(alpha = 0.5f), fontSize = 14.sp)
    }
}

@Composable
private fun ToggleChip(
    text: String,
    active: Boolean,
    color: androidx.compose.ui.graphics.Color,
    muted: androidx.compose.ui.graphics.Color,
    onClick: () -> Unit,
) {
    Text(
        text = text,
        color = if (active) color else muted,
        fontSize = 11.sp,
        modifier = Modifier
            .clickable(onClick = onClick)
            .padding(horizontal = 5.dp, vertical = 4.dp),
    )
}
