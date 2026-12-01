/*
 * Ported and adapted from LyraVoid/FinaSU (GPL-3.0).
 */
package com.vorthas.yusu.ui.component

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material.icons.filled.TabletAndroid
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.vorthas.yusu.R
import com.vorthas.yusu.ui.theme.ContinuousCornerShape
import com.vorthas.yusu.wallpaper.PreparedTheme
import com.vorthas.yusu.wallpaper.ThemeImportService
import com.vorthas.yusu.wallpaper.ThemeMetadata
import com.vorthas.yusu.wallpaper.ThemePart
import com.vorthas.yusu.wallpaper.ThemeSelection
import kotlinx.coroutines.launch
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Decoupled handoff bridge for launching `ThemePreviewActivity` without a direct compile-time
 * class reference. Stores the live [PreparedTheme] and [ThemeSelection] by UUID token while also
 * forwarding directory path and part names as intent extras.
 */
object ThemePreviewBridge {
    const val ACTIVITY_CLASS_NAME = "com.vorthas.yusu.ui.themepreview.ThemePreviewActivity"
    const val EXTRA_DIRECTORY = "theme_directory"
    const val EXTRA_PARTS = "theme_parts"
    const val EXTRA_PREVIEW_TOKEN = "theme_preview_token"

    data class PreviewEntry(
        val theme: PreparedTheme,
        val selection: ThemeSelection,
    )

    private val entries = ConcurrentHashMap<String, PreviewEntry>()

    fun register(theme: PreparedTheme, selection: ThemeSelection): String {
        val token = UUID.randomUUID().toString()
        entries[token] = PreviewEntry(theme = theme, selection = selection)
        return token
    }

    fun peek(token: String?): PreviewEntry? = token?.let { entries[it] }

    fun remove(token: String?) {
        if (token != null) entries.remove(token)
    }

    fun startPreview(
        context: Context,
        theme: PreparedTheme,
        selection: ThemeSelection,
    ): String? {
        val token = register(theme, selection)
        val intent = Intent().setClassName(context, ACTIVITY_CLASS_NAME)
            .putExtra(EXTRA_DIRECTORY, theme.directory.absolutePath)
            .putStringArrayListExtra(EXTRA_PARTS, ArrayList(selection.parts.map { it.name }))
            .putExtra(EXTRA_PREVIEW_TOKEN, token)
        if (context !is Activity) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return try {
            context.startActivity(intent)
            token
        } catch (_: ActivityNotFoundException) {
            remove(token)
            null
        }
    }
}

/** Shared picker/store entry point; prepared resources belong to this UI lifetime. */
@Composable
fun rememberThemeImportRequest(onResult: (Result<Unit>) -> Unit): (Uri) -> Unit {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var pending by remember { mutableStateOf<PreparedTheme?>(null) }
    var previewToken by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var disposed by remember { mutableStateOf(false) }

    fun clearPreviewToken() {
        ThemePreviewBridge.remove(previewToken)
        previewToken = null
    }

    DisposableEffect(Unit) {
        onDispose {
            disposed = true
            clearPreviewToken()
            if (!busy) pending?.close()
        }
    }

    pending?.let { theme ->
        ThemeImportDialog(
            theme = theme,
            busy = busy,
            onDismiss = {
                if (!busy) {
                    clearPreviewToken()
                    pending = null
                    theme.close()
                }
            },
            onPreview = { selection ->
                clearPreviewToken()
                previewToken = ThemePreviewBridge.startPreview(context, theme, selection)
            },
            onApply = { selection ->
                if (!busy) scope.launch {
                    busy = true
                    try {
                        val result = ThemeImportService.apply(context.applicationContext, theme, selection)
                        onResult(result)
                        if (result.isSuccess && Build.VERSION.SDK_INT < 33) {
                            (context as? Activity)?.recreate()
                        }
                    } finally {
                        clearPreviewToken()
                        pending = null
                        theme.close()
                        busy = false
                    }
                }
            },
        )
    }

    return { uri ->
        if (!busy) scope.launch {
            busy = true
            try {
                ThemeImportService.prepare(context.applicationContext, uri).onSuccess { prepared ->
                    clearPreviewToken()
                    pending?.close()
                    pending = prepared
                }.onFailure { error ->
                    onResult(Result.failure(error))
                }
            } finally {
                busy = false
                if (disposed) {
                    clearPreviewToken()
                    pending?.close()
                    pending = null
                }
            }
        }
    }
}

@Composable
private fun ThemeImportDialog(
    theme: PreparedTheme,
    busy: Boolean,
    onDismiss: () -> Unit,
    onPreview: (ThemeSelection) -> Unit,
    onApply: (ThemeSelection) -> Unit,
) {
    // Exclude LANGUAGE from default selection so importing an English/foreign theme never hijacks
    // the user's app locale unexpectedly; users can still tick it explicitly if desired.
    var selected by remember(theme) {
        mutableStateOf((theme.available - ThemePart.LANGUAGE).ifEmpty { theme.available })
    }
    val allSelected = selected.size == theme.available.size
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.fpt_import_title)) },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                theme.previewFile?.let { previewFile ->
                    AsyncImage(
                        model = previewFile,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(160.dp)
                            .clip(ContinuousCornerShape(20.dp)),
                    )
                }
                ThemeMetadataSummary(theme.metadata)
                Text(
                    stringResource(R.string.fpt_resources, theme.resourceCount),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (theme.available.isNotEmpty()) {
                    Column(
                        Modifier.selectableGroup(),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                stringResource(R.string.fpt_parts),
                                modifier = Modifier.weight(1f),
                                style = MaterialTheme.typography.titleSmall,
                            )
                            TextButton(
                                onClick = {
                                    selected = if (allSelected) emptySet() else theme.available
                                },
                            ) {
                                Text(
                                    stringResource(
                                        if (allSelected) R.string.fpt_select_none else R.string.fpt_select_all,
                                    ),
                                )
                            }
                        }
                        ThemePartOrder.filter { it in theme.available }.forEach { part ->
                            ThemePartRow(part, part in selected) { checked ->
                                selected = if (checked) selected + part else selected - part
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onApply(ThemeSelection(selected)) },
                enabled = !busy && selected.isNotEmpty(),
            ) {
                Text(stringResource(R.string.theme_store_apply))
            }
        },
        dismissButton = {
            Row {
                TextButton(onClick = onDismiss, enabled = !busy) {
                    Text(stringResource(R.string.theme_store_cancel))
                }
                TextButton(onClick = { onPreview(ThemeSelection(selected)) }, enabled = !busy) {
                    Text(stringResource(R.string.theme_preview_action))
                }
            }
        },
    )
}

private val ThemePartOrder = listOf(
    ThemePart.COLORS,
    ThemePart.INTERFACE,
    ThemePart.MAIN_BACKGROUND,
    ThemePart.PAGE_BACKGROUNDS,
    ThemePart.SURFACES,
    ThemePart.FONT,
    ThemePart.HOME_LAYOUT,
    ThemePart.NAV_ICONS,
    ThemePart.MUSIC,
    ThemePart.SOUND,
    ThemePart.LANGUAGE,
)

@Composable
private fun ThemePartRow(part: ThemePart, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .clip(ContinuousCornerShape(12.dp))
            .selectable(selected = checked, role = Role.Checkbox) { onChange(!checked) }
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(part.labelRes), style = MaterialTheme.typography.bodyLarge)
            part.noteRes?.let {
                Text(
                    stringResource(it),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Checkbox(checked = checked, onCheckedChange = null)
    }
}

private val ThemePart.labelRes: Int
    get() = when (this) {
        ThemePart.MAIN_BACKGROUND -> R.string.fpt_part_main_background
        ThemePart.PAGE_BACKGROUNDS -> R.string.fpt_part_page_backgrounds
        ThemePart.SURFACES -> R.string.fpt_part_surfaces
        ThemePart.FONT -> R.string.fpt_part_font
        ThemePart.HOME_LAYOUT -> R.string.fpt_part_home_layout
        ThemePart.NAV_ICONS -> R.string.fpt_part_nav_icons
        ThemePart.MUSIC -> R.string.fpt_part_music
        ThemePart.SOUND -> R.string.fpt_part_sound
        ThemePart.COLORS -> R.string.fpt_part_colors
        ThemePart.INTERFACE -> R.string.fpt_part_interface
        ThemePart.LANGUAGE -> R.string.fpt_part_language
    }

private val ThemePart.noteRes: Int?
    get() = when (this) {
        ThemePart.FONT, ThemePart.HOME_LAYOUT -> R.string.fpt_part_replace_note
        ThemePart.LANGUAGE -> R.string.fpt_part_language_note
        else -> null
    }

@Composable
fun ThemeMetadataSummary(metadata: ThemeMetadata, modifier: Modifier = Modifier) {
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (metadata.name.isNotBlank()) {
            Text(
                metadata.name,
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onSurface,
            )
        }
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val typeLabel = when (metadata.type) {
                "phone" -> stringResource(R.string.theme_type_phone)
                "tablet" -> stringResource(R.string.theme_type_tablet)
                else -> metadata.type
            }
            Surface(
                shape = ContinuousCornerShape(12.dp),
                color = MaterialTheme.colorScheme.secondaryContainer,
            ) {
                Row(
                    Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (metadata.type == "phone" || metadata.type == "tablet") {
                        Icon(
                            if (metadata.type == "tablet") Icons.Default.TabletAndroid else Icons.Default.PhoneAndroid,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                    Text(typeLabel, style = MaterialTheme.typography.labelMedium)
                }
            }
            if (metadata.version.isNotBlank()) {
                Text(
                    stringResource(R.string.theme_store_version, metadata.version),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (metadata.author.isNotBlank()) {
            ThemeMetadataRow(stringResource(R.string.fpt_author), metadata.author)
        }
        if (metadata.description.isNotBlank()) {
            Text(
                metadata.description,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun ThemeMetadataRow(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        Text(
            label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            value,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}

@Composable
fun ThemeMetadataEditor(
    initial: ThemeMetadata,
    onDismiss: () -> Unit,
    onExport: (ThemeMetadata) -> Unit,
) {
    var metadata by remember(initial) { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.wallpaper_export)) },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = metadata.name,
                    onValueChange = { metadata = metadata.copy(name = it) },
                    label = { Text(stringResource(R.string.fpt_name)) },
                    singleLine = true,
                )
                ThemeDeviceTypeSelector(metadata.type) { metadata = metadata.copy(type = it) }
                OutlinedTextField(
                    value = metadata.version,
                    onValueChange = { metadata = metadata.copy(version = it) },
                    label = { Text(stringResource(R.string.fpt_version)) },
                    singleLine = true,
                )
                OutlinedTextField(
                    value = metadata.author,
                    onValueChange = { metadata = metadata.copy(author = it) },
                    label = { Text(stringResource(R.string.fpt_author)) },
                    singleLine = true,
                )
                OutlinedTextField(
                    value = metadata.description,
                    onValueChange = { metadata = metadata.copy(description = it) },
                    label = { Text(stringResource(R.string.fpt_description)) },
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onExport(metadata) },
                enabled = metadata.name.isNotBlank(),
            ) {
                Text(stringResource(R.string.wallpaper_export))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.theme_store_cancel))
            }
        },
    )
}

@Composable
private fun ThemeDeviceTypeSelector(type: String, onSelect: (String) -> Unit) {
    Row(Modifier.fillMaxWidth().selectableGroup()) {
        listOf(
            Triple("phone", Icons.Default.PhoneAndroid, R.string.theme_type_phone),
            Triple("tablet", Icons.Default.TabletAndroid, R.string.theme_type_tablet),
        ).forEachIndexed { index, (value, icon, label) ->
            val isSelected = type == value
            Surface(
                onClick = { onSelect(value) },
                modifier = Modifier
                    .weight(1f)
                    .height(56.dp)
                    .semantics {
                        role = Role.RadioButton
                        selected = isSelected
                    },
                shape = if (index == 0) {
                    ContinuousCornerShape(topStart = 16.dp, bottomStart = 16.dp)
                } else {
                    ContinuousCornerShape(topEnd = 16.dp, bottomEnd = 16.dp)
                },
                color = if (isSelected) {
                    MaterialTheme.colorScheme.secondaryContainer
                } else {
                    MaterialTheme.colorScheme.surface
                },
                contentColor = if (isSelected) {
                    MaterialTheme.colorScheme.onSecondaryContainer
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
                border = BorderStroke(
                    1.dp,
                    if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,
                ),
            ) {
                Row(
                    Modifier.fillMaxSize(),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(icon, contentDescription = null, modifier = Modifier.size(20.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(label), style = MaterialTheme.typography.labelLarge)
                    if (isSelected) {
                        Spacer(Modifier.width(8.dp))
                        Icon(Icons.Default.Check, contentDescription = null, modifier = Modifier.size(18.dp))
                    }
                }
            }
        }
    }
}

@Preview(showBackground = true)
@Composable
private fun MetadataPreview() {
    ThemeMetadataSummary(ThemeMetadata("Sample", author = "Author"))
}

@Preview(showBackground = true, uiMode = android.content.res.Configuration.UI_MODE_NIGHT_YES)
@Composable
private fun MetadataDarkPreview() {
    ThemeMetadataSummary(ThemeMetadata("Sample", type = "tablet"))
}

@Preview
@Composable
private fun EditorPreview() {
    ThemeMetadataEditor(ThemeMetadata("Sample"), {}, {})
}
