package com.vorthas.yusu.ui.screen.filemanager

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.vorthas.yusu.R
import com.vorthas.yusu.data.filemanager.FileManagerRepository
import com.vorthas.yusu.ui.LocalUiMode
import com.vorthas.yusu.ui.UiMode
import androidx.compose.material3.MaterialTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * MT2 Manager style APK action & metadata dialog:
 * - Real APK icon + App Name + Package Name header
 * - Version (with installed-version comparison when already installed), Min/Target SDK, Size, Path
 * - Left-aligned "查看" (browses inside the APK right in the active pane) + right-aligned "取消 / 安装"
 */
@Composable
internal fun ApkDetailDialog(
    path: String,
    displayPath: String = path,
    onDismiss: () -> Unit,
    onBrowse: () -> Unit,
    onInstall: () -> Unit,
) {
    val context = LocalContext.current
    var info by remember(path) { mutableStateOf<FileManagerRepository.ApkInfo?>(null) }
    var loading by remember(path) { mutableStateOf(true) }
    var fallbackSize by remember(path) { mutableStateOf(0L) }

    LaunchedEffect(path) {
        loading = true
        val loaded = withContext(Dispatchers.IO) {
            val parsed = FileManagerRepository.apkInfo(path, context.cacheDir, context.packageManager)
            val size = parsed?.fileSize ?: FileManagerRepository.fileSize(path)
            parsed to size
        }
        info = loaded.first
        fallbackSize = loaded.second
        loading = false
    }

    val primaryColor = when (LocalUiMode.current) {
        UiMode.Miuix -> MiuixTheme.colorScheme.primary
        UiMode.Material -> MaterialTheme.colorScheme.primary
    }
    val mutedColor = when (LocalUiMode.current) {
        UiMode.Miuix -> MiuixTheme.colorScheme.onBackground.copy(alpha = 0.68f)
        UiMode.Material -> MaterialTheme.colorScheme.onSurfaceVariant
    }

    fun copyField(label: String, value: String) {
        if (value.isBlank()) return
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("yusu-apk-$label", value))
        Toast.makeText(context, "已复制 $label", Toast.LENGTH_SHORT).show()
    }

    val fileName = displayPath.substringAfterLast('/')
    val isBundle = fileName.endsWith(".apks", true) || fileName.endsWith(".xapk", true)

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = dialogSurface(),
        titleContentColor = dialogText(),
        textContentColor = dialogText(),
        title = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth(),
            ) {
                ApkArchiveHeaderIcon(path = path)
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        text = info?.label?.takeIf { it.isNotBlank() } ?: fileName,
                        color = dialogText(),
                        fontSize = 17.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val subtitle = when {
                        loading -> "正在解析安装包信息…"
                        info != null -> info!!.packageName
                        isBundle -> "Split APKs 安装包合集"
                        else -> fileName
                    }
                    Text(
                        text = subtitle,
                        color = mutedColor,
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                HorizontalDivider(color = mutedColor.copy(alpha = 0.16f))
                val parsed = info
                if (parsed != null) {
                    ApkMetaRow("应用名", parsed.label, mutedColor) { copyField("应用名", parsed.label) }
                    ApkMetaRow("包名", parsed.packageName, mutedColor) { copyField("包名", parsed.packageName) }
                    val verText = buildString {
                        val cur = "${parsed.versionName.ifBlank { "?" }} (${parsed.versionCode})"
                        val instCode = parsed.installedVersionCode
                        if (instCode != null) {
                            val inst = "${parsed.installedVersionName.orEmpty().ifBlank { "?" }} ($instCode)"
                            append("$inst  →  $cur")
                        } else {
                            append("$cur（未安装）")
                        }
                    }
                    ApkMetaRow("版本", verText, mutedColor) { copyField("版本", verText) }
                    if (parsed.minSdk > 0 || parsed.targetSdk > 0) {
                        val sdkText = "MinSDK ${parsed.minSdk}  ·  TargetSDK ${parsed.targetSdk}"
                        ApkMetaRow("SDK", sdkText, mutedColor) { copyField("SDK", sdkText) }
                    }
                    val sizeText = FileManagerRepository.formatSize(parsed.fileSize)
                    ApkMetaRow("大小", sizeText, mutedColor) { copyField("大小", sizeText) }
                } else if (!loading) {
                    val sizeText = FileManagerRepository.formatSize(fallbackSize)
                    ApkMetaRow("文件名", fileName, mutedColor) { copyField("文件名", fileName) }
                    ApkMetaRow("大小", sizeText, mutedColor) { copyField("大小", sizeText) }
                    Text(
                        text = if (isBundle) "可点击「查看」浏览内部各分包，或直接点击「安装」合并安装。"
                        else "可点击「查看」以压缩包方式浏览内部文件，或尝试直接安装。",
                        color = mutedColor,
                        fontSize = 12.sp,
                    )
                }
                ApkMetaRow("路径", displayPath, mutedColor) { copyField("路径", displayPath) }
            }
        },
        confirmButton = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = onBrowse) {
                    Text("查看", color = primaryColor, fontWeight = FontWeight.Medium)
                }
                Spacer(Modifier.weight(1f))
                TextButton(onClick = onDismiss) {
                    Text(stringResource(android.R.string.cancel), color = mutedColor)
                }
                TextButton(onClick = onInstall) {
                    Text("安装", color = primaryColor, fontWeight = FontWeight.SemiBold)
                }
            }
        },
        dismissButton = null,
    )
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ApkMetaRow(
    label: String,
    value: String,
    mutedColor: Color,
    onCopy: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .combinedClickable(onClick = onCopy, onLongClick = onCopy)
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Text(
            text = label,
            color = mutedColor,
            fontSize = 13.sp,
            modifier = Modifier.width(56.dp),
        )
        Text(
            text = value,
            color = dialogText(),
            fontSize = 13.sp,
            modifier = Modifier.weight(1f),
        )
    }
}
