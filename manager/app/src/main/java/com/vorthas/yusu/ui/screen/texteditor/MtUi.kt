package com.vorthas.yusu.ui.screen.texteditor

import androidx.compose.material3.MaterialTheme
import com.vorthas.yusu.data.filemanager.FileTypeClassifier
import com.vorthas.yusu.data.filemanager.TextEncoding
import com.vorthas.yusu.ui.LocalUiMode
import com.vorthas.yusu.ui.UiMode
import top.yukonga.miuix.kmp.theme.MiuixTheme
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.automirrored.filled.InsertDriveFile
import androidx.compose.material.icons.automirrored.filled.Redo
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.Android
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.FolderZip
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material.icons.filled.TextFields
import androidx.compose.material.icons.filled.VideoLibrary
import androidx.compose.material3.BasicAlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Colours sampled from MT Manager's dark theme. */
object MtColors {
    val background = Color(0xFF1B1B1B)
    val surface = Color(0xFF2C2C2C)
    val surfaceLight = Color(0xFF373737)
    val dialog = Color(0xFF3B3B3B)
    val text = Color(0xFFE8E8E8)
    val muted = Color(0xFF9E9E9E)
    val accent = Color(0xFF4FA3FF)
    val folder = Color(0xFF42A5F5)
    val script = Color(0xFF3F72D6)
    val image = Color(0xFF26A69A)
    val archive = Color(0xFF9C6B3F)
    val keyword = Color(0xFF79B8FF)
    val string = Color(0xFFE8C07D)
    val comment = Color(0xFF6B7785)
}

/** Theme-aware chrome colours: the MT shell adapts to the app's material/miuix theme. */
@Composable
private fun mtSurface(): Color = when (LocalUiMode.current) {
    UiMode.Miuix -> MiuixTheme.colorScheme.background
    UiMode.Material -> MaterialTheme.colorScheme.surfaceContainer
}

@Composable
private fun mtSurfaceLight(): Color = when (LocalUiMode.current) {
    UiMode.Miuix -> MiuixTheme.colorScheme.surface
    UiMode.Material -> MaterialTheme.colorScheme.surfaceContainerHigh
}

@Composable
private fun mtText(): Color = when (LocalUiMode.current) {
    UiMode.Miuix -> MiuixTheme.colorScheme.onBackground
    UiMode.Material -> MaterialTheme.colorScheme.onSurface
}

@Composable
private fun mtMuted(): Color = when (LocalUiMode.current) {
    UiMode.Miuix -> MiuixTheme.colorScheme.onBackground.copy(alpha = 0.7f)
    UiMode.Material -> MaterialTheme.colorScheme.onSurfaceVariant
}

@Composable
private fun mtAccent(): Color = when (LocalUiMode.current) {
    UiMode.Miuix -> MiuixTheme.colorScheme.primary
    UiMode.Material -> MaterialTheme.colorScheme.primary
}

@Composable
private fun mtDialog(): Color = when (LocalUiMode.current) {
    UiMode.Miuix -> MiuixTheme.colorScheme.background
    UiMode.Material -> MaterialTheme.colorScheme.surfaceContainerHigh
}

/** MT archive page top bar: hamburger, truncated archive name + counts, overflow. */
@Composable
internal fun MtArchiveTopBar(title: String, info: String, onBack: () -> Unit, onMenu: () -> Unit) {
    Column(Modifier.fillMaxWidth().background(mtSurface())) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp)) {
            IconButton(onClick = onBack) { Icon(Icons.Default.Menu, null, tint = mtText()) }
            Column(Modifier.weight(1f)) {
                Text(title, color = mtText(), fontSize = 17.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(info, color = mtMuted(), fontSize = 11.sp)
            }
            IconButton(onClick = onMenu) { Icon(Icons.Default.MoreVert, null, tint = mtText()) }
        }
    }
}

/** Evenly spaced icon action inside the editor top bar so narrow screens never crush the overflow menu. */
@Composable
private fun RowScope.MtTopBarAction(
    icon: ImageVector,
    contentDescription: String?,
    tint: Color,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .weight(1f)
            .height(44.dp)
            .clip(RoundedCornerShape(10.dp))
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, contentDescription = contentDescription, tint = tint, modifier = Modifier.size(22.dp))
    }
}

/** MT editor top bar: 7 evenly distributed actions so the rightmost overflow menu always has breathing room. */
@Composable
internal fun MtEditorTopBar(
    title: String,
    statusLine: String,
    onBack: () -> Unit,
    onSave: () -> Unit,
    canSave: Boolean,
    onMenu: () -> Unit,
    onUndo: () -> Unit,
    canUndo: Boolean,
    onRedo: () -> Unit,
    canRedo: Boolean,
    onToggleEdit: () -> Unit,
    editing: Boolean,
    findOpen: Boolean,
    onFind: () -> Unit,
    onEncoding: () -> Unit,
) {
    val disabledTint = mtMuted().copy(alpha = 0.38f)
    Column(Modifier.fillMaxWidth().background(mtSurface())) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 2.dp),
        ) {
            MtTopBarAction(Icons.Default.Menu, "返回", mtText(), onClick = onBack)
            MtTopBarAction(
                Icons.Default.Search,
                if (findOpen) "关闭搜索" else "搜索",
                if (findOpen) mtAccent() else mtText(),
                onClick = onFind,
            )
            MtTopBarAction(
                Icons.AutoMirrored.Filled.Undo,
                "撤销",
                if (canUndo) mtText() else disabledTint,
                enabled = canUndo,
                onClick = onUndo,
            )
            MtTopBarAction(
                Icons.AutoMirrored.Filled.Redo,
                "重做",
                if (canRedo) mtText() else disabledTint,
                enabled = canRedo,
                onClick = onRedo,
            )
            MtTopBarAction(
                Icons.Default.Save,
                "保存",
                if (canSave) mtAccent() else disabledTint,
                enabled = canSave,
                onClick = onSave,
            )
            MtTopBarAction(
                Icons.Default.Edit,
                if (editing) "切换只读" else "启用编辑",
                if (editing) mtAccent() else mtText(),
                onClick = onToggleEdit,
            )
            MtTopBarAction(Icons.Default.MoreVert, "更多", mtText(), onClick = onMenu)
        }
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                title,
                color = mtText(),
                fontSize = 13.sp,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                statusLine,
                color = mtAccent(),
                fontSize = 12.sp,
                maxLines = 1,
                modifier = Modifier.clickable(onClick = onEncoding),
            )
        }
    }
}

/** MT editor symbol bar: glyphs sit directly on the bar with no button chrome. */
@Composable
internal fun MtSymbolBar(onInsert: (String) -> Unit) {
    Row(
        Modifier.fillMaxWidth().background(mtSurface()).padding(horizontal = 10.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.SpaceEvenly,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        listOf("→", "/", "+", "-", "*", "=", "<").forEach { symbol ->
            Text(
                text = symbol,
                color = mtAccent(),
                fontSize = 24.sp,
                textAlign = TextAlign.Center,
                modifier = Modifier
                    .weight(1f)
                    .clickable { onInsert(symbol) }
                    .padding(vertical = 6.dp),
            )
        }
    }
}

/** MT archive page bottom toolbar: back, forward, new, swap panes, up. */
@Composable
internal fun MtArchiveBottomBar(onUp: () -> Unit, onBack: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().background(mtSurface()).padding(horizontal = 12.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, null, tint = mtAccent()) }
        IconButton(onClick = onUp) { Icon(Icons.Default.ArrowUpward, null, tint = mtAccent()) }
    }
}

/** MT archive list row: coloured type square, name and secondary info. */
@Composable
internal fun MtArchiveRow(name: String, isDirectory: Boolean, info: String, onClick: () -> Unit) {
    // Same classifier as the main file list: a .txt entry keeps its type tile in archives too.
    val category = FileTypeClassifier.of(name, isDirectory)
    val color = FileTypeClassifier.tintFor(category)
    val icon = when (category) {
        FileTypeClassifier.Category.FOLDER -> Icons.Default.Folder
        FileTypeClassifier.Category.APK -> Icons.Default.Android
        FileTypeClassifier.Category.ARCHIVE -> Icons.Default.FolderZip
        FileTypeClassifier.Category.IMAGE -> Icons.Default.Image
        FileTypeClassifier.Category.AUDIO -> Icons.Default.MusicNote
        FileTypeClassifier.Category.VIDEO -> Icons.Default.VideoLibrary
        FileTypeClassifier.Category.TEXT -> Icons.Default.TextFields
        FileTypeClassifier.Category.DOCUMENT, FileTypeClassifier.Category.SHEET,
        FileTypeClassifier.Category.SLIDES -> Icons.Default.Description
        else -> Icons.AutoMirrored.Filled.InsertDriveFile
    }
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 10.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.size(40.dp).background(mtSurfaceLight(), RoundedCornerShape(9.dp)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, null, tint = color, modifier = Modifier.size(22.dp))
        }
        Column(Modifier.padding(start = 10.dp)) {
            Text(name, color = mtText(), fontSize = 14.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (info.isNotEmpty()) Text(info, color = mtMuted(), fontSize = 11.sp)
        }
    }
}

/** One MT "open with" grid action; [available] marks features this build does not implement yet. */
data class MtOpenAction(
    val label: String,
    val symbol: String,
    val color: Color,
    val key: String,
    val available: Boolean = true,
)

private val mtOpenActions = listOf(
    MtOpenAction("编辑文本", "T", Color(0xFF3F72D6), "text"),
    MtOpenAction("浏览压缩包", "▣", Color(0xFF9C6B3F), "archive"),
    MtOpenAction("查看图片", "▧", Color(0xFF26A69A), "image"),
    MtOpenAction("十六进制", "01", Color(0xFF607D8B), "hex"),
    MtOpenAction("播放音乐", "♪", Color(0xFFD32F2F), "audio"),
    MtOpenAction("播放视频", "▶", Color(0xFFEF6C00), "video"),
    MtOpenAction("Xml功能", "<>", Color(0xFF3F72D6), "xml"),
    MtOpenAction("Dex功能", "01", Color(0xFF3C9E9E), "dex"),
    MtOpenAction("Arsc功能", "≣", Color(0xFFC77A17), "arsc", available = false),
    MtOpenAction("Apk信息", "A", Color(0xFF3AA83A), "apk_info"),
    MtOpenAction("Apks功能", "A", Color(0xFF9C6B3F), "apks"),
    MtOpenAction("Linux脚本", ">_", Color(0xFF3F72D6), "script"),
    MtOpenAction("查看字体", "Tt", Color(0xFF7E57C2), "font"),
    MtOpenAction("导入签名", "⚿", Color(0xFF5C7C8A), "sign", available = false),
    MtOpenAction("插件信息", "⊞", Color(0xFF2E9E7B), "plugin", available = false),
    MtOpenAction("HTML功能", "◎", Color(0xFF2196F3), "html"),
    MtOpenAction("Svg功能", "▧", Color(0xFF26A69A), "svg"),
    MtOpenAction("点九编辑", ".9", Color(0xFF26A69A), "ninepatch"),
)

/**
 * MT "Open with..." chooser: title + search/help icons, a scrollable 3-column grid of
 * coloured function tiles, and a bottom "类型 / 关闭" button row. The search icon now
 * actually filters the actions; previously every button besides the tiles was a no-op.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MtOpenWithDialog(
    fileName: String,
    onDismiss: () -> Unit,
    onAction: (String) -> Unit,
    onHelp: () -> Unit,
    onType: () -> Unit,
    onUnsupported: (String) -> Unit,
) {
    var searchOpen by remember { mutableStateOf(false) }
    var filter by remember { mutableStateOf("") }
    val visibleActions = mtOpenActions.filter {
        filter.isBlank() || it.label.contains(filter, ignoreCase = true) || it.key.contains(filter, ignoreCase = true)
    }
    BasicAlertDialog(onDismissRequest = onDismiss) {
        Surface(shape = RoundedCornerShape(6.dp), color = mtDialog()) {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("打开方式...", color = mtText(), fontSize = 20.sp, modifier = Modifier.weight(1f))
                    IconButton(onClick = { searchOpen = !searchOpen; if (!searchOpen) filter = "" }) {
                        Icon(Icons.Default.Search, "搜索功能", tint = mtText())
                    }
                    TextButton(onClick = onHelp) { Text("?", color = mtMuted(), fontSize = 18.sp) }
                }
                if (searchOpen) {
                    androidx.compose.foundation.text.BasicTextField(
                        value = filter,
                        onValueChange = { filter = it },
                        singleLine = true,
                        textStyle = androidx.compose.ui.text.TextStyle(color = mtText(), fontSize = 14.sp),
                        cursorBrush = androidx.compose.ui.graphics.SolidColor(mtAccent()),
                        modifier = Modifier.fillMaxWidth()
                            .background(mtSurfaceLight(), RoundedCornerShape(6.dp))
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                    )
                }
                Column(Modifier.fillMaxWidth().height(460.dp).verticalScroll(rememberScrollState())) {
                    if (visibleActions.isEmpty()) {
                        Text("没有匹配的功能", color = mtMuted(), fontSize = 13.sp, modifier = Modifier.padding(16.dp))
                    }
                    visibleActions.chunked(3).forEach { row ->
                        Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
                            row.forEach { action ->
                                Column(
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    // Equal-width cells first, then centre the icon inside each
                                    // cell. Variable-length labels must not shift the tiles.
                                    modifier = Modifier
                                        .weight(1f)
                                        .clickable {
                                            if (action.available) onAction(action.key)
                                            else onUnsupported(action.label)
                                        }
                                        .padding(horizontal = 2.dp, vertical = 4.dp),
                                ) {
                                    Box(
                                        Modifier.size(52.dp).background(
                                            if (action.available) action.color else mtSurfaceLight(),
                                            RoundedCornerShape(12.dp),
                                        ),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Text(
                                            action.symbol,
                                            color = if (action.available) Color.White else mtMuted(),
                                            fontSize = 20.sp,
                                            textAlign = TextAlign.Center,
                                        )
                                    }
                                    // Keep labels identical for grid alignment; unsupported
                                    // actions are signalled purely by muted grey colour.
                                    Text(
                                        action.label,
                                        color = if (action.available) mtText() else mtMuted(),
                                        fontSize = 12.sp,
                                        textAlign = TextAlign.Center,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }
                }
                Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                    TextButton(onClick = onType) { Text("类型", color = mtAccent()) }
                    TextButton(onClick = onDismiss) { Text("关闭", color = mtAccent()) }
                }
            }
        }
    }
}

/** Explains what the open-with tiles do instead of leaving the "?" button inert. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MtOpenHelpDialog(onDismiss: () -> Unit) {
    BasicAlertDialog(onDismissRequest = onDismiss) {
        Surface(shape = RoundedCornerShape(6.dp), color = mtDialog()) {
            Column(Modifier.padding(20.dp)) {
                Text("打开方式说明", color = mtText(), fontSize = 18.sp)
                listOf(
                    "编辑文本 / Linux脚本 / HTML / Svg / 点九：按文本格式打开，可搜索、替换并保存。",
                    "浏览压缩包 / Apks：按 ZIP 结构浏览内部条目。",
                    "十六进制：以原始字节查看，不会做文本解码。",
                    "Xml / Dex：把二进制 Android 格式解码为可读文本。",
                    "播放音乐 / 视频 / 查看图片 / 查看字体 / Apk信息：调用对应的预览器。",
                    "顶栏放大镜打开查找栏；状态行点击可切换文件编码。",
                ).forEach {
                    Text("• $it", color = mtText(), fontSize = 13.sp, modifier = Modifier.padding(top = 8.dp))
                }
                TextButton(onClick = onDismiss, modifier = Modifier.align(Alignment.End)) {
                    Text("知道了", color = mtAccent())
                }
            }
        }
    }
}

/** Real "类型" action: reports the detected viewer mode and encoding of the current file. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MtTypeDialog(
    fileName: String,
    sizeLabel: String,
    modeLabel: String,
    encodingLabel: String,
    onDismiss: () -> Unit,
) {
    BasicAlertDialog(onDismissRequest = onDismiss) {
        Surface(shape = RoundedCornerShape(6.dp), color = mtDialog()) {
            Column(Modifier.padding(20.dp)) {
                Text("文件类型", color = mtText(), fontSize = 18.sp)
                listOf(
                    "名称" to fileName,
                    "大小" to sizeLabel,
                    "当前方式" to modeLabel,
                    "编码" to encodingLabel,
                ).forEach { (label, value) ->
                    Row(Modifier.fillMaxWidth().padding(top = 10.dp)) {
                        Text("$label：", color = mtMuted(), fontSize = 13.sp, modifier = Modifier.weight(0.35f))
                        Text(value, color = mtText(), fontSize = 13.sp, modifier = Modifier.weight(0.65f))
                    }
                }
                TextButton(onClick = onDismiss, modifier = Modifier.align(Alignment.End)) {
                    Text("关闭", color = mtAccent())
                }
            }
        }
    }
}

/** Encoding chooser opened from the editor status line. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MtEncodingDialog(current: String, onSelect: (String) -> Unit, onDismiss: () -> Unit) {
    BasicAlertDialog(onDismissRequest = onDismiss) {
        Surface(shape = RoundedCornerShape(6.dp), color = mtDialog()) {
            Column(Modifier.padding(16.dp).verticalScroll(rememberScrollState())) {
                Text("文件编码", color = mtText(), fontSize = 18.sp, modifier = Modifier.padding(bottom = 8.dp))
                TextEncoding.choices.forEach { label ->
                    Text(
                        text = if (label == current) "✓  $label" else "    $label",
                        color = if (label == current) mtAccent() else mtText(),
                        fontSize = 15.sp,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onSelect(label); onDismiss() }
                            .padding(horizontal = 6.dp, vertical = 11.dp),
                    )
                }
                TextButton(onClick = onDismiss, modifier = Modifier.align(Alignment.End)) {
                    Text("取消", color = mtAccent())
                }
            }
        }
    }
}
