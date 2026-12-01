package com.vorthas.yusu.ui.screen.about

import androidx.annotation.DrawableRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.AdminPanelSettings
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.Extension
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.Palette
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import com.vorthas.yusu.R
import com.vorthas.yusu.ui.theme.isInDarkTheme
import com.vorthas.yusu.wallpaper.LocalFolkWallpaperTokens
import kotlinx.coroutines.launch
import kotlin.math.hypot
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

@Immutable
private data class HoneycombBubble(
    val id: String,
    val q: Int,
    val r: Int,
    val name: String,
    val role: String,
    val description: String,
    val accentColor: Color,
    val secondaryColor: Color,
    @DrawableRes val avatarRes: Int? = null,
    @DrawableRes val drawableIconRes: Int? = null,
    val vectorIcon: ImageVector? = null,
    val url: String? = null,
    val isHero: Boolean = false,
)

private val SQRT3_OVER_2 = (sqrt(3.0) / 2.0).toFloat()

private fun hexToGridUnit(q: Int, r: Int): Pair<Float, Float> {
    val gx = q + r * 0.5f
    val gy = r * SQRT3_OVER_2
    return gx to gy
}

/**
 * Apple Watch (watchOS) inspired interactive honeycomb credits viewport.
 *
 * Displays Author (屿上星) and Special Thanks Contributor (苦涩) at the focal center
 * surrounded by YuSU project & capability bubbles, with spherical fisheye magnification,
 * 2D pan/drag gestures, spring snap-to-center, and an interactive detail bar.
 */
@Composable
fun HoneycombCreditsCard(
    onOpenLink: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val isDark = isInDarkTheme()
    val wpTokens = LocalFolkWallpaperTokens.current

    val titleText = stringResource(R.string.about_honeycomb_title)
    val hintText = stringResource(R.string.about_honeycomb_hint)
    val roleAuthor = stringResource(R.string.about_role_author)
    val roleContributor = stringResource(R.string.about_role_contributor)
    val roleProject = stringResource(R.string.about_role_project)
    val roleFeature = stringResource(R.string.about_role_feature)
    val roleCommunity = stringResource(R.string.about_role_community)
    val roleLicense = stringResource(R.string.about_role_license)
    val openLabel = stringResource(R.string.about_bubble_open_link)
    val telegramUrl = stringResource(R.string.home_telegram_channel_url)
    val appName = stringResource(R.string.app_name)

    val authorName = stringResource(R.string.about_author_name)
    val authorDesc = stringResource(R.string.about_author_desc)
    val contributorName = stringResource(R.string.about_contributor_name)
    val contributorDesc = stringResource(R.string.about_contributor_desc)
    val yusuDesc = stringResource(R.string.about_bubble_yusu_desc)
    val githubDesc = stringResource(R.string.about_bubble_github_desc)
    val telegramDesc = stringResource(R.string.about_bubble_telegram_desc)
    val gplDesc = stringResource(R.string.about_bubble_gpl_desc)
    val kernelTitle = stringResource(R.string.about_bubble_kernel)
    val kernelDesc = stringResource(R.string.about_bubble_kernel_desc)
    val modulesTitle = stringResource(R.string.about_bubble_modules)
    val modulesDesc = stringResource(R.string.about_bubble_modules_desc)
    val themesTitle = stringResource(R.string.about_bubble_themes)
    val themesDesc = stringResource(R.string.about_bubble_themes_desc)
    val filesTitle = stringResource(R.string.about_bubble_files)
    val filesDesc = stringResource(R.string.about_bubble_files_desc)
    val terminalTitle = stringResource(R.string.about_bubble_terminal)
    val terminalDesc = stringResource(R.string.about_bubble_terminal_desc)
    val selinuxTitle = stringResource(R.string.about_bubble_selinux)
    val selinuxDesc = stringResource(R.string.about_bubble_selinux_desc)
    val superuserTitle = stringResource(R.string.about_bubble_superuser)
    val superuserDesc = stringResource(R.string.about_bubble_superuser_desc)

    val bubbles = remember(
        authorName, authorDesc, contributorName, contributorDesc,
        appName, yusuDesc, githubDesc, telegramDesc, gplDesc, telegramUrl,
        kernelTitle, kernelDesc, modulesTitle, modulesDesc, themesTitle, themesDesc,
        filesTitle, filesDesc, terminalTitle, terminalDesc, selinuxTitle, selinuxDesc,
        superuserTitle, superuserDesc,
        roleAuthor, roleContributor, roleProject, roleFeature, roleCommunity, roleLicense,
    ) {
        listOf(
            // Ring 0 — Center Hero: Author 屿上星 (Avatar #1)
            HoneycombBubble(
                id = "author_yushangxing",
                q = 0,
                r = 0,
                name = authorName,
                role = roleAuthor,
                description = authorDesc,
                accentColor = Color(0xFFFF6B9D),
                secondaryColor = Color(0xFFFFB86C),
                avatarRes = R.drawable.avatar_yushangxing,
                isHero = true,
            ),
            // Ring 1 — Adjacent Hero: Contributor 苦涩 (Avatar #2)
            HoneycombBubble(
                id = "contributor_kuse",
                q = 1,
                r = 0,
                name = contributorName,
                role = roleContributor,
                description = contributorDesc,
                accentColor = Color(0xFF64B5F6),
                secondaryColor = Color(0xFF9575CD),
                avatarRes = R.drawable.avatar_kuse,
                isHero = true,
            ),
            HoneycombBubble(
                id = "yusu_app",
                q = -1,
                r = 0,
                name = appName,
                role = roleProject,
                description = yusuDesc,
                accentColor = Color(0xFF4F8CFF),
                secondaryColor = Color(0xFF2855D6),
                drawableIconRes = R.drawable.ic_launcher_foreground,
            ),
            HoneycombBubble(
                id = "github_repo",
                q = 0,
                r = -1,
                name = "GitHub",
                role = roleProject,
                description = githubDesc,
                accentColor = Color(0xFF3A3F4B),
                secondaryColor = Color(0xFF1F232A),
                vectorIcon = Icons.Rounded.Code,
                url = "https://github.com/WolfLineage/KernelSU",
            ),
            HoneycombBubble(
                id = "telegram_channel",
                q = 1,
                r = -1,
                name = "Telegram",
                role = roleCommunity,
                description = telegramDesc,
                accentColor = Color(0xFF29B6F6),
                secondaryColor = Color(0xFF0288D1),
                vectorIcon = Icons.AutoMirrored.Rounded.Send,
                url = telegramUrl,
            ),
            HoneycombBubble(
                id = "kernel_core",
                q = -1,
                r = 1,
                name = kernelTitle,
                role = roleFeature,
                description = kernelDesc,
                accentColor = Color(0xFF26A69A),
                secondaryColor = Color(0xFF00796B),
                vectorIcon = Icons.Rounded.Memory,
            ),
            HoneycombBubble(
                id = "theme_engine",
                q = 0,
                r = 1,
                name = themesTitle,
                role = roleFeature,
                description = themesDesc,
                accentColor = Color(0xFFAB47BC),
                secondaryColor = Color(0xFF7B1FA2),
                vectorIcon = Icons.Rounded.Palette,
            ),
            // Ring 2 — Symmetric outer watchOS ring (4-5-4 stadium)
            HoneycombBubble(
                id = "superuser",
                q = -2,
                r = 0,
                name = superuserTitle,
                role = roleFeature,
                description = superuserDesc,
                accentColor = Color(0xFFFFA726),
                secondaryColor = Color(0xFFEF6C00),
                vectorIcon = Icons.Rounded.AdminPanelSettings,
            ),
            HoneycombBubble(
                id = "modules",
                q = 2,
                r = 0,
                name = modulesTitle,
                role = roleFeature,
                description = modulesDesc,
                accentColor = Color(0xFF66BB6A),
                secondaryColor = Color(0xFF2E7D32),
                vectorIcon = Icons.Rounded.Extension,
            ),
            HoneycombBubble(
                id = "selinux",
                q = -1,
                r = -1,
                name = selinuxTitle,
                role = roleFeature,
                description = selinuxDesc,
                accentColor = Color(0xFFEF5350),
                secondaryColor = Color(0xFFC62828),
                vectorIcon = Icons.Rounded.Security,
            ),
            HoneycombBubble(
                id = "gpl_license",
                q = 2,
                r = -1,
                name = "GPL-3.0",
                role = roleLicense,
                description = gplDesc,
                accentColor = Color(0xFF78909C),
                secondaryColor = Color(0xFF455A64),
                vectorIcon = Icons.Rounded.Description,
                url = "https://github.com/WolfLineage/KernelSU/blob/main/LICENSE",
            ),
            HoneycombBubble(
                id = "terminal",
                q = -2,
                r = 1,
                name = terminalTitle,
                role = roleFeature,
                description = terminalDesc,
                accentColor = Color(0xFF5C6BC0),
                secondaryColor = Color(0xFF283593),
                vectorIcon = Icons.Rounded.Terminal,
            ),
            HoneycombBubble(
                id = "file_manager",
                q = 1,
                r = 1,
                name = filesTitle,
                role = roleFeature,
                description = filesDesc,
                accentColor = Color(0xFFFFCA28),
                secondaryColor = Color(0xFFF57F17),
                vectorIcon = Icons.Rounded.Folder,
            ),
        )
    }

    var selectedId by remember { mutableStateOf("author_yushangxing") }
    val selectedBubble = bubbles.firstOrNull { it.id == selectedId } ?: bubbles.first()

    val coroutineScope = rememberCoroutineScope()
    val panX = remember { Animatable(0f) }
    val panY = remember { Animatable(0f) }

    val cardContainerColor = when {
        wpTokens != null -> wpTokens.group.fill
        isDark -> Color(0xFF17191E)
        else -> Color(0xFFF5F6FA)
    }
    val bezelGradient = when {
        wpTokens != null -> Brush.radialGradient(
            colors = listOf(
                wpTokens.raised.tint.copy(alpha = (wpTokens.raised.alpha * 0.45f).coerceIn(0.08f, 0.45f)),
                wpTokens.group.tint.copy(alpha = (wpTokens.group.alpha * 0.65f).coerceIn(0.14f, 0.65f)),
            ),
        )
        isDark -> Brush.radialGradient(
            colors = listOf(Color(0xFF1F232C), Color(0xFF0E1014)),
        )
        else -> Brush.radialGradient(
            colors = listOf(Color(0xFFFFFFFF), Color(0xFFE9ECF4)),
        )
    }
    val bezelBorderColor = when {
        wpTokens != null -> wpTokens.group.contentColor.copy(alpha = 0.14f)
        isDark -> Color.White.copy(alpha = 0.10f)
        else -> Color.Black.copy(alpha = 0.08f)
    }
    val primaryTextColor = when {
        wpTokens != null -> wpTokens.group.contentColor
        isDark -> Color(0xFFF3F4F6)
        else -> Color(0xFF151821)
    }
    val secondaryTextColor = when {
        wpTokens != null -> wpTokens.group.supportingColor
        isDark -> Color(0xFFA0A7B4)
        else -> Color(0xFF606776)
    }
    val detailPillColor = when {
        wpTokens != null -> wpTokens.raised.fill
        isDark -> Color(0xFF21252E)
        else -> Color(0xFFFFFFFF)
    }

    val density = LocalDensity.current
    val spacingPx = with(density) { 68.dp.toPx() }
    val baseBubbleDp = 56.dp
    val baseBubblePx = with(density) { baseBubbleDp.toPx() }

    fun focusBubble(bubble: HoneycombBubble) {
        selectedId = bubble.id
        val (gx, gy) = hexToGridUnit(bubble.q, bubble.r)
        val targetX = -gx * spacingPx
        val targetY = -gy * spacingPx
        val animSpec = spring<Float>(
            dampingRatio = Spring.DampingRatioMediumBouncy,
            stiffness = Spring.StiffnessMediumLow,
        )
        coroutineScope.launch { panX.animateTo(targetX, animSpec) }
        coroutineScope.launch { panY.animateTo(targetY, animSpec) }
    }

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(24.dp),
        color = cardContainerColor,
        border = BorderStroke(1.dp, bezelBorderColor),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 14.dp),
        ) {
            // Header row: title + quick-focus contributor pills
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = titleText,
                        color = primaryTextColor,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = hintText,
                        color = secondaryTextColor,
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Spacer(Modifier.width(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    bubbles.filter { it.isHero }.forEach { hero ->
                        val isSelected = hero.id == selectedId
                        Surface(
                            shape = CircleShape,
                            color = if (isSelected) {
                                hero.accentColor.copy(alpha = if (isDark) 0.28f else 0.18f)
                            } else {
                                detailPillColor.copy(alpha = 0.85f)
                            },
                            border = BorderStroke(
                                width = 1.dp,
                                color = if (isSelected) hero.accentColor else bezelBorderColor,
                            ),
                            modifier = Modifier.clickable { focusBubble(hero) },
                        ) {
                            Row(
                                modifier = Modifier.padding(start = 3.dp, end = 8.dp, top = 3.dp, bottom = 3.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                            ) {
                                hero.avatarRes?.let { res ->
                                    Image(
                                        painter = painterResource(res),
                                        contentDescription = hero.name,
                                        contentScale = ContentScale.Crop,
                                        modifier = Modifier
                                            .size(20.dp)
                                            .clip(CircleShape),
                                    )
                                }
                                Text(
                                    text = hero.name,
                                    color = primaryTextColor,
                                    fontSize = 11.sp,
                                    fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                                    maxLines = 1,
                                )
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.height(12.dp))

            // Apple Watch (watchOS) curved-lens Honeycomb Viewport
            BoxWithConstraints(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(248.dp)
                    .clip(RoundedCornerShape(22.dp))
                    .background(bezelGradient)
                    .border(1.dp, bezelBorderColor, RoundedCornerShape(22.dp))
                    .clipToBounds()
                    .pointerInput(bubbles, spacingPx) {
                        val maxPanX = spacingPx * 2.05f
                        val maxPanY = spacingPx * 1.15f
                        detectDragGestures(
                            onDrag = { change, dragAmount ->
                                change.consume()
                                coroutineScope.launch {
                                    val curX = panX.value
                                    val curY = panY.value
                                    val dampX = if (kotlin.math.abs(curX) > maxPanX) 0.3f else 1f
                                    val dampY = if (kotlin.math.abs(curY) > maxPanY) 0.3f else 1f
                                    panX.snapTo((curX + dragAmount.x * dampX).coerceIn(-maxPanX * 1.35f, maxPanX * 1.35f))
                                    panY.snapTo((curY + dragAmount.y * dampY).coerceIn(-maxPanY * 1.35f, maxPanY * 1.35f))
                                }
                            },
                            onDragEnd = {
                                val clampedX = panX.value.coerceIn(-maxPanX, maxPanX)
                                val clampedY = panY.value.coerceIn(-maxPanY, maxPanY)
                                // Select the bubble closest to the focal center
                                val nearest = bubbles.minByOrNull { b ->
                                    val (gx, gy) = hexToGridUnit(b.q, b.r)
                                    hypot(gx * spacingPx + clampedX, gy * spacingPx + clampedY)
                                }
                                if (nearest != null) {
                                    selectedId = nearest.id
                                }
                                if (clampedX != panX.value || clampedY != panY.value) {
                                    val bounce = spring<Float>(
                                        dampingRatio = Spring.DampingRatioMediumBouncy,
                                        stiffness = Spring.StiffnessMedium,
                                    )
                                    coroutineScope.launch { panX.animateTo(clampedX, bounce) }
                                    coroutineScope.launch { panY.animateTo(clampedY, bounce) }
                                }
                            },
                            onDragCancel = {
                                val clampedX = panX.value.coerceIn(-maxPanX, maxPanX)
                                val clampedY = panY.value.coerceIn(-maxPanY, maxPanY)
                                coroutineScope.launch { panX.animateTo(clampedX) }
                                coroutineScope.launch { panY.animateTo(clampedY) }
                            },
                        )
                    },
            ) {
                val vpWidthPx = constraints.maxWidth.toFloat()
                val vpHeightPx = constraints.maxHeight.toFloat()
                val centerX = vpWidthPx / 2f
                val centerY = vpHeightPx / 2f
                val maxLensRadius = hypot(vpWidthPx * 0.48f, vpHeightPx * 0.56f).coerceAtLeast(1f)

                val currentPanX = panX.value
                val currentPanY = panY.value

                bubbles.forEach { bubble ->
                    val (gx, gy) = hexToGridUnit(bubble.q, bubble.r)
                    val dx = gx * spacingPx + currentPanX
                    val dy = gy * spacingPx + currentPanY
                    val dist = hypot(dx, dy)
                    val normDist = (dist / maxLensRadius).coerceIn(0f, 1.5f)

                    // Spherical curved-glass fisheye projection
                    val lensPull = 1f / (1f + 0.20f * normDist * normDist)
                    val screenX = centerX + dx * lensPull
                    val screenY = centerY + dy * lensPull

                    // watchOS radial magnification curve
                    val radialT = (normDist / 1.25f).coerceIn(0f, 1f)
                    val baseScale = 1.15f - 0.68f * radialT.pow(1.30f)
                    val heroBonus = if (bubble.isHero) 0.05f else 0f
                    val scale = (baseScale + heroBonus).coerceIn(0.42f, 1.22f)
                    val bubbleAlpha = (1f - ((normDist - 0.85f).coerceAtLeast(0f) / 0.58f)).coerceIn(0.28f, 1f)
                    val isSelected = bubble.id == selectedId

                    Box(
                        modifier = Modifier
                            .offset {
                                IntOffset(
                                    x = (screenX - baseBubblePx / 2f).roundToInt(),
                                    y = (screenY - baseBubblePx / 2f).roundToInt(),
                                )
                            }
                            .size(baseBubbleDp)
                            .zIndex(if (isSelected) scale + 0.5f else scale)
                            .graphicsLayer {
                                scaleX = scale
                                scaleY = scale
                                alpha = bubbleAlpha
                            }
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                                onClick = { focusBubble(bubble) },
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        HoneycombBubbleNode(
                            bubble = bubble,
                            isSelected = isSelected,
                            isDark = isDark,
                        )
                    }
                }
            }

            Spacer(Modifier.height(12.dp))

            // Interactive Focus Info Pill
            AnimatedContent(
                targetState = selectedBubble,
                transitionSpec = { fadeIn() togetherWith fadeOut() },
                label = "HoneycombFocusInfo",
            ) { current ->
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(16.dp),
                    color = detailPillColor,
                    border = BorderStroke(
                        width = 1.dp,
                        color = if (current.isHero) current.accentColor.copy(alpha = 0.45f) else bezelBorderColor,
                    ),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(42.dp)
                                .clip(CircleShape)
                                .background(
                                    Brush.linearGradient(
                                        listOf(current.accentColor, current.secondaryColor),
                                    ),
                                )
                                .border(
                                    width = 1.5.dp,
                                    color = if (current.isHero) current.accentColor else Color.White.copy(alpha = 0.35f),
                                    shape = CircleShape,
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                            when {
                                current.avatarRes != null -> {
                                    Image(
                                        painter = painterResource(current.avatarRes),
                                        contentDescription = current.name,
                                        contentScale = ContentScale.Crop,
                                        modifier = Modifier
                                            .fillMaxSize()
                                            .clip(CircleShape),
                                    )
                                }
                                current.drawableIconRes != null -> {
                                    Image(
                                        painter = painterResource(current.drawableIconRes),
                                        contentDescription = current.name,
                                        colorFilter = ColorFilter.tint(Color.White),
                                        modifier = Modifier.size(34.dp),
                                    )
                                }
                                current.vectorIcon != null -> {
                                    Icon(
                                        imageVector = current.vectorIcon,
                                        contentDescription = current.name,
                                        tint = Color.White,
                                        modifier = Modifier.size(22.dp),
                                    )
                                }
                            }
                        }

                        Spacer(Modifier.width(12.dp))

                        Column(modifier = Modifier.weight(1f)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    text = current.name,
                                    color = primaryTextColor,
                                    fontSize = 15.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Surface(
                                    shape = RoundedCornerShape(6.dp),
                                    color = current.accentColor.copy(alpha = if (isDark) 0.24f else 0.14f),
                                ) {
                                    Text(
                                        text = current.role,
                                        color = if (isDark) {
                                            current.accentColor.copy(alpha = 0.95f)
                                        } else {
                                            current.secondaryColor
                                        },
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                        maxLines = 1,
                                    )
                                }
                            }
                            Spacer(Modifier.height(2.dp))
                            Text(
                                text = current.description,
                                color = secondaryTextColor,
                                fontSize = 12.sp,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }

                        if (current.url != null) {
                            Spacer(Modifier.width(8.dp))
                            Surface(
                                shape = CircleShape,
                                color = current.accentColor.copy(alpha = if (isDark) 0.25f else 0.15f),
                                modifier = Modifier.clickable { onOpenLink(current.url) },
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    Text(
                                        text = openLabel,
                                        color = if (isDark) Color.White else current.secondaryColor,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                    Icon(
                                        imageVector = Icons.AutoMirrored.Rounded.OpenInNew,
                                        contentDescription = openLabel,
                                        tint = if (isDark) Color.White else current.secondaryColor,
                                        modifier = Modifier.size(13.dp),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun HoneycombBubbleNode(
    bubble: HoneycombBubble,
    isSelected: Boolean,
    isDark: Boolean,
) {
    val ringBrush = Brush.linearGradient(
        colors = listOf(bubble.accentColor, bubble.secondaryColor),
    )
    val ringWidth = when {
        isSelected -> 2.5.dp
        bubble.isHero -> 2.dp
        else -> 1.dp
    }
    val shadowElevation = if (isSelected || bubble.isHero) 6.dp else 2.dp

    Box(
        modifier = Modifier
            .fillMaxSize()
            .shadow(elevation = shadowElevation, shape = CircleShape, clip = false)
            .clip(CircleShape)
            .background(
                if (bubble.avatarRes != null) {
                    Brush.radialGradient(listOf(bubble.accentColor, bubble.secondaryColor))
                } else {
                    Brush.linearGradient(listOf(bubble.accentColor, bubble.secondaryColor))
                },
            )
            .border(
                width = ringWidth,
                brush = if (isSelected || bubble.isHero) {
                    ringBrush
                } else {
                    Brush.linearGradient(
                        listOf(
                            Color.White.copy(alpha = if (isDark) 0.30f else 0.65f),
                            Color.White.copy(alpha = 0.08f),
                        ),
                    )
                },
                shape = CircleShape,
            ),
        contentAlignment = Alignment.Center,
    ) {
        when {
            bubble.avatarRes != null -> {
                Image(
                    painter = painterResource(bubble.avatarRes),
                    contentDescription = bubble.name,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(ringWidth)
                        .clip(CircleShape),
                )
            }
            bubble.drawableIconRes != null -> {
                Image(
                    painter = painterResource(bubble.drawableIconRes),
                    contentDescription = bubble.name,
                    colorFilter = ColorFilter.tint(Color.White),
                    modifier = Modifier.size(44.dp),
                )
            }
            bubble.vectorIcon != null -> {
                Icon(
                    imageVector = bubble.vectorIcon,
                    contentDescription = bubble.name,
                    tint = Color.White,
                    modifier = Modifier.size(25.dp),
                )
            }
        }
    }
}
