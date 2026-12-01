/*
 * Ported and adapted from LyraVoid/FinaSU and LyraVoid/FolkPatch (GPL-3.0).
 */
package com.vorthas.yusu.ui.screen.home

import android.animation.ValueAnimator
import android.graphics.Bitmap
import android.util.LruCache
import android.widget.ImageView
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Extension
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material.icons.rounded.Block
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.contentColorFor
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.graphics.ColorUtils
import androidx.core.net.toUri
import com.vorthas.yusu.Natives
import com.vorthas.yusu.R
import com.vorthas.yusu.data.model.HomeLayoutStyle
import com.vorthas.yusu.ui.component.statustag.StatusTag
import com.vorthas.yusu.ui.theme.LocalThemePreview
import com.vorthas.yusu.ui.theme.isInDarkTheme
import com.vorthas.yusu.wallpaper.AnimatedFileImage
import com.vorthas.yusu.wallpaper.LocalFolkWallpaperTokens
import com.vorthas.yusu.wallpaper.WallpaperConfig
import com.vorthas.yusu.wallpaper.WallpaperManager
import com.vorthas.yusu.wallpaper.isAnimatedImageFile
import com.vorthas.yusu.wallpaper.surface.SurfaceBounds
import com.vorthas.yusu.wallpaper.surface.SurfaceConfig
import com.vorthas.yusu.wallpaper.surface.SurfaceFlag
import com.vorthas.yusu.wallpaper.surface.SurfaceRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Card as MiuixCard
import top.yukonga.miuix.kmp.basic.CardDefaults as MiuixCardDefaults
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.io.File

@Immutable
internal data class SurfacePhoto(
    val uri: String?,
    val animatedFile: File?,
    val bitmap: ImageBitmap?,
    val averageLuminance: Float?,
    val ready: Boolean,
) {
    companion object {
        val None = SurfacePhoto(null, null, null, null, false)
    }
}

private val PhotoForegroundDark = Color(0xFF141218)
private val surfacePhotoCache = LruCache<String, SurfacePhoto>(4)

@Composable
internal fun rememberActiveWorkCardSurface(): SurfaceConfig =
    LocalThemePreview.current?.surfaces?.get(SurfaceRegistry.GRID_WORK_CARD)
        ?: WallpaperConfig.workCardSurface

@Composable
internal fun shouldUseGridStatusLayout(workCardSurface: SurfaceConfig): Boolean =
    LocalHomeLayoutStyle.current == HomeLayoutStyle.GRID || workCardSurface.hasImage

@Composable
internal fun rememberSurfacePhoto(uri: String?): SurfacePhoto {
    if (uri.isNullOrEmpty()) return SurfacePhoto.None

    val path = remember(uri) { uri.toUri().path }
    val file = remember(path) { path?.let { File(it) } }
    val animatedFile = file?.takeIf { isAnimatedImageFile(it) }
    if (animatedFile != null) {
        return remember(uri, animatedFile) {
            SurfacePhoto(uri, animatedFile, null, null, ready = true)
        }
    }

    val cached = remember(uri) { surfacePhotoCache[uri] }
    val decoded by produceState<SurfacePhoto?>(initialValue = cached, uri) {
        val hit = surfacePhotoCache[uri]
        if (hit != null) {
            value = hit
        } else {
            val result = withContext(Dispatchers.IO) {
                val bitmap = path?.let { WallpaperManager.decodeSampled(File(it), 1600) }
                SurfacePhoto(
                    uri = uri,
                    animatedFile = null,
                    bitmap = bitmap?.asImageBitmap(),
                    averageLuminance = bitmap?.let { computeAverageLuminance(it) },
                    ready = bitmap != null,
                )
            }
            if (result.ready) {
                surfacePhotoCache.put(uri, result)
            }
            value = result
        }
    }
    return decoded ?: SurfacePhoto(uri, null, null, null, ready = false)
}

private fun computeAverageLuminance(bitmap: Bitmap): Float {
    val stepX = (bitmap.width / 16).coerceAtLeast(1)
    val stepY = (bitmap.height / 16).coerceAtLeast(1)
    var sum = 0.0
    var count = 0
    var y = 0
    while (y < bitmap.height) {
        var x = 0
        while (x < bitmap.width) {
            sum += ColorUtils.calculateLuminance(bitmap.getPixel(x, y))
            count++
            x += stepX
        }
        y += stepY
    }
    return if (count == 0) 0f else (sum / count).toFloat()
}

private fun SurfacePhoto.usesDarkContent(surface: SurfaceConfig, isDark: Boolean): Boolean {
    val luminance = averageLuminance ?: return false
    val scrim = surface.effectiveDim(isDark).coerceIn(0f, 1f)
    return luminance * (1f - scrim) > 0.5f
}

private fun SurfacePhoto.contentColor(surface: SurfaceConfig, isDark: Boolean): Color =
    if (usesDarkContent(surface, isDark)) PhotoForegroundDark else Color.White

@Composable
internal fun SurfaceBackgroundImage(
    photo: SurfacePhoto,
    surface: SurfaceConfig,
    modifier: Modifier = Modifier,
    contentScale: ContentScale = ContentScale.Crop,
) {
    val isDark = isInDarkTheme()
    val opacity = surface.effectiveOpacity(isDark).coerceIn(0f, 1f)
    val animatedFile = photo.animatedFile
    val bitmap = photo.bitmap
    if (animatedFile != null) {
        AnimatedFileImage(
            file = animatedFile,
            revision = photo.uri.orEmpty(),
            modifier = modifier.alpha(opacity),
            scaleType = when (contentScale) {
                ContentScale.FillWidth, ContentScale.Fit -> ImageView.ScaleType.FIT_CENTER
                else -> ImageView.ScaleType.CENTER_CROP
            },
        )
    } else if (bitmap != null) {
        Image(
            bitmap = bitmap,
            contentDescription = null,
            contentScale = contentScale,
            modifier = modifier.alpha(opacity),
        )
    }

    if (photo.ready) {
        val scrimAlpha = surface.effectiveDim(isDark).coerceIn(0f, 1f)
        if (scrimAlpha > 0f) {
            val scrim = if (photo.usesDarkContent(surface, isDark)) Color.White else Color.Black
            Box(modifier = modifier.background(scrim.copy(alpha = scrimAlpha)))
        }
    }
}

/**
 * FinaSU-compatible two-column grid top section: work card (with optional custom image and
 * hide_text / hide_icon / hide_mode flags) on the left, superuser & module count tiles stacked
 * on the right. Adapts seamlessly to both Miuix and Material modes.
 */
@Composable
internal fun HomeGridStatusSection(
    state: HomeUiState,
    actions: HomeActions,
    workCardSurface: SurfaceConfig,
    isMiuix: Boolean,
    modifier: Modifier = Modifier,
) {
    val countsAvailable = Natives.isFullFeatured() && state.isRootAvailable
    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(IntrinsicSize.Min),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        GridWorkCardTile(
            state = state,
            actions = actions,
            workCardSurface = workCardSurface,
            isMiuix = isMiuix,
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight(),
        )
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxHeight(),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            HomeCountTile(
                icon = Icons.Outlined.Person,
                label = stringResource(R.string.superuser),
                count = state.superuserCount,
                isMiuix = isMiuix,
                onClick = actions.onOpenSuperUser.takeIf { countsAvailable },
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
            )
            HomeCountTile(
                icon = Icons.Outlined.Extension,
                label = stringResource(R.string.module),
                count = state.moduleCount,
                isMiuix = isMiuix,
                onClick = actions.onOpenModule.takeIf { countsAvailable },
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun GridWorkCardTile(
    state: HomeUiState,
    actions: HomeActions,
    workCardSurface: SurfaceConfig,
    isMiuix: Boolean,
    modifier: Modifier = Modifier,
) {
    val ksuActive = state.ksuVersion != null
    val notInstalled = !ksuActive && state.kernelVersion.isGKI()
    val isDark = isInDarkTheme()
    val wpTokens = LocalFolkWallpaperTokens.current

    val workCardPhoto = rememberSurfacePhoto(workCardSurface.imageUri.takeIf { workCardSurface.hasImage })
    val hasPhoto = workCardSurface.hasImage && workCardPhoto.ready

    val fallbackContainerColor = if (ksuActive) {
        if (isMiuix) MiuixTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.secondaryContainer
    } else {
        if (isMiuix) MiuixTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.errorContainer
    }
    val containerColor = when {
        hasPhoto -> Color.Transparent
        wpTokens != null -> wpTokens.group.fill
        else -> fallbackContainerColor
    }
    val contentColor = when {
        hasPhoto -> workCardPhoto.contentColor(workCardSurface, isDark)
        wpTokens != null -> wpTokens.group.contentColor
        isMiuix -> MiuixTheme.colorScheme.onBackground
        else -> MaterialTheme.colorScheme.contentColorFor(fallbackContainerColor)
    }

    val interactionSource = remember { MutableInteractionSource() }
    val reduceMotion = !ValueAnimator.areAnimatorsEnabled()
    val pressed by interactionSource.collectIsPressedAsState()
    var longPressActive by remember { mutableStateOf(false) }
    var petCount by remember { mutableIntStateOf(0) }
    val petBounce = remember { Animatable(0f) }
    val heldDeformation by animateFloatAsState(
        targetValue = if (hasPhoto && !reduceMotion) {
            if (longPressActive) 0.16f else if (pressed) 0.045f else 0f
        } else 0f,
        animationSpec = spring(dampingRatio = 0.55f, stiffness = 300f),
        label = "workCardHeldDeformation",
    )

    LaunchedEffect(petCount, reduceMotion, hasPhoto) {
        if (petCount > 0 && !reduceMotion && hasPhoto) {
            petBounce.snapTo(0.14f)
            petBounce.animateTo(0f, spring(dampingRatio = 0.28f, stiffness = 180f))
        } else {
            petBounce.snapTo(0f)
        }
    }

    LaunchedEffect(interactionSource) {
        interactionSource.interactions.collect { interaction ->
            if (interaction is PressInteraction.Release || interaction is PressInteraction.Cancel) {
                longPressActive = false
            }
        }
    }

    val statusIcon = when {
        ksuActive -> Icons.Rounded.CheckCircle
        notInstalled -> Icons.Rounded.Warning
        else -> Icons.Rounded.Block
    }
    val statusTitle = when {
        ksuActive -> stringResource(R.string.home_working)
        notInstalled -> stringResource(R.string.home_not_installed)
        else -> stringResource(R.string.home_unsupported)
    }
    val workingMode = if (ksuActive) {
        when (state.lkmMode) {
            null -> ""
            true -> "LKM"
            else -> "GKI"
        }
    } else ""

    val cardShape = RoundedCornerShape(if (isMiuix) 16.dp else 20.dp)
    Box(
        modifier = modifier
            .heightIn(min = 160.dp)
            .clip(cardShape)
            .background(containerColor)
            .combinedClickable(
                interactionSource = interactionSource,
                indication = null,
                onClick = {
                    if (hasPhoto) {
                        petCount++
                    } else if (!state.isLateLoadMode) {
                        actions.onInstallClick()
                    }
                },
                onLongClick = {
                    longPressActive = true
                    if (!state.isLateLoadMode) {
                        actions.onInstallClick()
                    }
                },
            )
            .onSizeChanged { SurfaceBounds.report(SurfaceRegistry.GRID_WORK_CARD, it.width, it.height) },
    ) {
        if (hasPhoto) {
            SurfaceBackgroundImage(
                photo = workCardPhoto,
                surface = workCardSurface,
                modifier = Modifier
                    .matchParentSize()
                    .graphicsLayer {
                        val deformation = heldDeformation + petBounce.value
                        scaleX = 1f + deformation * 0.7f
                        scaleY = 1f - deformation
                    },
            )
        }

        Column(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (!workCardSurface.hasFlag(SurfaceFlag.HideText)) {
                Text(
                    text = statusTitle,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = contentColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (ksuActive) {
                    Text(
                        text = "${state.ksuVersion}-${state.kernelUAPIVersion}",
                        fontSize = 12.sp,
                        color = contentColor.copy(alpha = 0.78f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (ksuActive && workingMode.isNotEmpty()) {
                if (!workCardSurface.hasFlag(SurfaceFlag.HideMode)) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        StatusTag(
                            label = workingMode,
                            contentColor = if (isMiuix) MiuixTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onPrimary,
                            backgroundColor = if (isMiuix) MiuixTheme.colorScheme.primary else MaterialTheme.colorScheme.primary,
                        )
                        if (state.showCustomLkmBadge) {
                            StatusTag(
                                label = stringResource(R.string.home_lkm_custom),
                                contentColor = if (isMiuix) MiuixTheme.colorScheme.onTertiaryContainer else MaterialTheme.colorScheme.onTertiaryContainer,
                                backgroundColor = if (isMiuix) MiuixTheme.colorScheme.tertiaryContainer else MaterialTheme.colorScheme.tertiaryContainer,
                            )
                        }
                    }
                }
            } else if (notInstalled && state.isSELinuxPermissive) {
                Button(
                    onClick = actions.onJailbreakClick,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError,
                    ),
                ) {
                    Text(stringResource(R.string.home_jailbreak))
                }
            }
        }

        if (!workCardSurface.hasFlag(SurfaceFlag.HideIcon)) {
            Icon(
                imageVector = statusIcon,
                contentDescription = statusTitle,
                tint = contentColor,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(14.dp)
                    .size(36.dp),
            )
        }
    }
}

@Composable
private fun HomeCountTile(
    icon: ImageVector,
    label: String,
    count: Int,
    isMiuix: Boolean,
    onClick: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    val wpTokens = LocalFolkWallpaperTokens.current
    val primaryTextColor = when {
        wpTokens != null -> wpTokens.group.contentColor
        isMiuix -> MiuixTheme.colorScheme.onBackground
        else -> MaterialTheme.colorScheme.onSurface
    }
    val secondaryTextColor = when {
        wpTokens != null -> wpTokens.group.supportingColor
        isMiuix -> MiuixTheme.colorScheme.onSurfaceVariantSummary
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }

    val tileContent: @Composable () -> Unit = {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp),
                    tint = secondaryTextColor,
                )
                Spacer(Modifier.width(12.dp))
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = label,
                        fontSize = 12.sp,
                        color = secondaryTextColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = count.toString(),
                        fontSize = 18.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = primaryTextColor,
                        maxLines = 1,
                    )
                }
            }
        }
    }

    if (isMiuix) {
        val cardColors = wpTokens?.let { MiuixCardDefaults.defaultColors(color = it.group.fill) }
            ?: MiuixCardDefaults.defaultColors()
        if (onClick != null) {
            MiuixCard(
                modifier = modifier,
                colors = cardColors,
                onClick = onClick,
            ) { tileContent() }
        } else {
            MiuixCard(
                modifier = modifier,
                colors = cardColors,
            ) { tileContent() }
        }
    } else {
        val containerColor = wpTokens?.group?.fill ?: MaterialTheme.colorScheme.surfaceContainerLowest
        if (onClick != null) {
            Surface(
                modifier = modifier,
                shape = RoundedCornerShape(20.dp),
                color = containerColor,
                onClick = onClick,
            ) { tileContent() }
        } else {
            Surface(
                modifier = modifier,
                shape = RoundedCornerShape(20.dp),
                color = containerColor,
            ) { tileContent() }
        }
    }
}
