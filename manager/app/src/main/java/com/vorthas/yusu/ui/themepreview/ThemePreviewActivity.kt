/*
 * Ported and adapted from LyraVoid/FinaSU and LyraVoid/FolkPatch (GPL-3.0).
 */
package com.vorthas.yusu.ui.themepreview

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.vorthas.yusu.data.repository.SettingsRepositoryImpl
import com.vorthas.yusu.ui.LocalMainPagerState
import com.vorthas.yusu.ui.LocalUiMode
import com.vorthas.yusu.ui.UiMode
import com.vorthas.yusu.ui.component.ThemePreviewBridge
import com.vorthas.yusu.ui.component.bottombar.BottomBar
import com.vorthas.yusu.ui.component.bottombar.BottomBarDestination
import com.vorthas.yusu.ui.component.bottombar.NavigationBadgeState
import com.vorthas.yusu.ui.component.bottombar.rememberMainPagerState
import com.vorthas.yusu.ui.navigation3.LocalNavigator
import com.vorthas.yusu.ui.navigation3.Route
import com.vorthas.yusu.ui.navigation3.rememberNavigator
import com.vorthas.yusu.ui.screen.home.HomePager
import com.vorthas.yusu.ui.screen.home.LocalHomeLayoutStyle
import com.vorthas.yusu.ui.screen.module.ModulePager
import com.vorthas.yusu.ui.screen.settings.SettingPager
import com.vorthas.yusu.ui.screen.superuser.SuperUserPager
import com.vorthas.yusu.ui.theme.KernelSUTheme
import com.vorthas.yusu.ui.theme.LocalColorMode
import com.vorthas.yusu.ui.theme.LocalEnableBlur
import com.vorthas.yusu.ui.theme.LocalEnableFloatingBottomBar
import com.vorthas.yusu.ui.theme.LocalEnableFloatingBottomBarBlur
import com.vorthas.yusu.ui.theme.LocalEnableNavigationBadge
import com.vorthas.yusu.ui.theme.LocalModuleDescriptionMaxLines
import com.vorthas.yusu.ui.theme.LocalThemePreview
import com.vorthas.yusu.ui.theme.LocalThemePreviewBack
import com.vorthas.yusu.ui.theme.ThemePreviewSnapshot
import com.vorthas.yusu.ui.theme.themePreviewSnapshot
import com.vorthas.yusu.ui.util.rememberBlurBackdrop
import com.vorthas.yusu.wallpaper.LocalFolkWallpaperTokens
import com.vorthas.yusu.wallpaper.LocalWallpaperPage
import com.vorthas.yusu.wallpaper.ThemePart
import com.vorthas.yusu.wallpaper.ThemeSelection
import com.vorthas.yusu.wallpaper.WallpaperBackgroundLayer
import com.vorthas.yusu.wallpaper.isVideoWallpaperActive
import java.io.File
import org.json.JSONObject
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.blur.rememberLayerBackdrop
import top.yukonga.miuix.kmp.theme.MiuixTheme

class ThemePreviewActivity : ComponentActivity() {
    companion object {
        fun start(context: Context, directory: File, selection: ThemeSelection) {
            context.startActivity(
                Intent(context, ThemePreviewActivity::class.java)
                    .putExtra(ThemePreviewBridge.EXTRA_DIRECTORY, directory.absolutePath)
                    .putStringArrayListExtra(
                        ThemePreviewBridge.EXTRA_PARTS,
                        ArrayList(selection.parts.map { it.name }),
                    ),
            )
        }
    }

    private var previewToken: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        previewToken = intent.getStringExtra(ThemePreviewBridge.EXTRA_PREVIEW_TOKEN)
        val directory = intent.getStringExtra(ThemePreviewBridge.EXTRA_DIRECTORY)
        val parts = intent.getStringArrayListExtra(ThemePreviewBridge.EXTRA_PARTS).orEmpty()
            .mapNotNull { name -> ThemePart.entries.firstOrNull { it.name == name } }
            .toSet()

        setContent {
            val loaded = remember(previewToken, directory, parts) {
                loadSnapshot(previewToken, directory, ThemeSelection(parts))
            }
            val snapshot = loaded.getOrNull()
            if (snapshot == null) {
                KernelSUTheme {
                    Text(
                        text = loaded.exceptionOrNull()?.message.orEmpty(),
                        modifier = Modifier.padding(24.dp),
                    )
                }
            } else {
                val darkMode = snapshot.appSettings.colorMode.isDark ||
                    (snapshot.appSettings.colorMode.isSystem && isSystemInDarkTheme())
                DisposableEffect(darkMode) {
                    enableEdgeToEdge(
                        statusBarStyle = SystemBarStyle.auto(
                            android.graphics.Color.TRANSPARENT,
                            android.graphics.Color.TRANSPARENT,
                        ) { darkMode },
                        navigationBarStyle = SystemBarStyle.auto(
                            android.graphics.Color.TRANSPARENT,
                            android.graphics.Color.TRANSPARENT,
                        ) { darkMode },
                    )
                    window.isNavigationBarContrastEnforced = false
                    onDispose {}
                }
                ThemePreviewContent(snapshot, onBack = ::finish)
            }
        }
    }

    override fun onDestroy() {
        if (isFinishing) {
            ThemePreviewBridge.remove(previewToken)
        }
        super.onDestroy()
    }
}

private fun loadSnapshot(
    token: String?,
    directory: String?,
    selection: ThemeSelection,
): Result<ThemePreviewSnapshot> = runCatching {
    ThemePreviewBridge.peek(token)?.let { entry ->
        val name = entry.theme.metadata.name.ifBlank { entry.theme.json.optString("meta_name") }
        return@runCatching themePreviewSnapshot(
            name = name,
            json = entry.theme.json,
            files = entry.theme.files,
            selection = entry.selection,
        )
    }
    val dir = File(requireNotNull(directory) { "Missing theme directory" })
    val json = JSONObject(File(dir, "original.json").readText())
    val files = (dir.listFiles() ?: error("Theme files are missing"))
        .filter { it.isFile && it.name != "original.json" }
        .associateBy { it.name }
    themePreviewSnapshot(json.optString("meta_name"), json, files, selection = selection)
}

@Composable
private fun ThemePreviewContent(snapshot: ThemePreviewSnapshot, onBack: () -> Unit) {
    val repository = remember { SettingsRepositoryImpl() }
    val uiMode = remember { UiMode.fromValue(repository.uiMode) }
    val systemDensity = LocalDensity.current
    val density = remember(systemDensity) {
        Density(systemDensity.density * repository.pageScale, systemDensity.fontScale)
    }
    val destinations = remember { BottomBarDestination.entries }
    val pagerState = rememberPagerState(pageCount = { destinations.size })
    val scope = rememberCoroutineScope()
    val mainPagerState = rememberMainPagerState(pagerState, scope)
    val navigator = rememberNavigator(Route.Main)
    val layout = remember(snapshot.homeLayout) {
        snapshot.homeLayout ?: repository.homeLayoutStyle
    }
    val wallpaperPage = when (destinations.getOrNull(pagerState.currentPage)) {
        BottomBarDestination.Home -> 0
        BottomBarDestination.SuperUser -> 2
        BottomBarDestination.Module -> 3
        BottomBarDestination.Setting -> 4
        else -> 0
    }

    LaunchedEffect(pagerState.currentPage) {
        mainPagerState.syncPage()
    }

    CompositionLocalProvider(
        LocalUiMode provides uiMode,
        LocalWallpaperPage provides wallpaperPage,
        LocalDensity provides density,
        LocalColorMode provides snapshot.appSettings.colorMode.value,
        LocalEnableBlur provides repository.enableBlur,
        LocalEnableFloatingBottomBar provides repository.enableFloatingBottomBar,
        LocalEnableFloatingBottomBarBlur provides repository.enableFloatingBottomBarBlur,
        LocalEnableNavigationBadge provides repository.enableNavigationBadge,
        LocalModuleDescriptionMaxLines provides repository.moduleDescriptionMaxLines,
    ) {
        KernelSUTheme(appSettings = snapshot.appSettings, uiMode = uiMode, preview = snapshot) {
            val enableBlur = LocalEnableBlur.current
            val enableFloatingBottomBar = LocalEnableFloatingBottomBar.current
            val enableFloatingBottomBarBlur = LocalEnableFloatingBottomBarBlur.current
            val surfaceColor = when (uiMode) {
                UiMode.Material -> MaterialTheme.colorScheme.surface
                UiMode.Miuix -> MiuixTheme.colorScheme.surface
            }
            val wallpaperActive = LocalFolkWallpaperTokens.current != null
            val blurBackdrop = rememberBlurBackdrop(enableBlur)
            val backdrop = rememberLayerBackdrop {
                if (!wallpaperActive) {
                    drawRect(surfaceColor)
                }
                drawContent()
            }

            CompositionLocalProvider(
                LocalThemePreview provides snapshot,
                LocalThemePreviewBack provides onBack,
                LocalHomeLayoutStyle provides layout,
                LocalMainPagerState provides mainPagerState,
                LocalNavigator provides navigator,
            ) {
                val videoWallpaperActive = isVideoWallpaperActive()
                Box(Modifier.fillMaxSize()) {
                    if (wallpaperActive && videoWallpaperActive) {
                        WallpaperBackgroundLayer()
                    }
                    Scaffold(
                        bottomBar = {
                            Box(modifier = Modifier.fillMaxWidth()) {
                                BottomBar(
                                    blurBackdrop = blurBackdrop,
                                    backdrop = backdrop,
                                    navigationBadge = NavigationBadgeState(),
                                    enableFileManager = false,
                                    enableTerminal = false,
                                    modifier = Modifier.align(Alignment.BottomCenter),
                                )
                            }
                        },
                        containerColor = if (wallpaperActive) {
                            Color.Transparent
                        } else if (uiMode == UiMode.Miuix) {
                            MiuixTheme.colorScheme.surface
                        } else {
                            MaterialTheme.colorScheme.surfaceContainer
                        },
                    ) { innerPadding ->
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .then(if (blurBackdrop != null) Modifier.layerBackdrop(blurBackdrop) else Modifier)
                                .then(
                                    if (enableFloatingBottomBar && enableFloatingBottomBarBlur) {
                                        Modifier.layerBackdrop(backdrop)
                                    } else {
                                        Modifier
                                    },
                                ),
                        ) {
                            if (wallpaperActive && !videoWallpaperActive) {
                                WallpaperBackgroundLayer()
                            }
                            HorizontalPager(
                                state = pagerState,
                                beyondViewportPageCount = 1,
                                userScrollEnabled = false,
                            ) { page ->
                                val current = page == pagerState.settledPage
                                val bottomPadding = innerPadding.calculateBottomPadding()
                                Box(Modifier.fillMaxSize()) {
                                    when (destinations[page]) {
                                        BottomBarDestination.Home ->
                                            HomePager(navigator, bottomPadding, current)
                                        BottomBarDestination.SuperUser ->
                                            SuperUserPager(navigator, bottomPadding, current)
                                        BottomBarDestination.Module ->
                                            ModulePager(bottomPadding, current)
                                        BottomBarDestination.Setting ->
                                            SettingPager(navigator, bottomPadding, current)
                                        BottomBarDestination.FileManager,
                                        BottomBarDestination.Terminal,
                                        -> Unit
                                    }
                                    PreviewTouchBlocker(onBack)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * The preview is a render target, so page content cannot mutate settings or navigate.
 * The leading toolbar area is routed back because the real back control sits below this guard.
 */
@Composable
private fun PreviewTouchBlocker(onBack: () -> Unit) {
    val statusBarTop = with(LocalDensity.current) { WindowInsets.statusBars.getTop(this).toFloat() }
    Box(
        Modifier
            .fillMaxSize()
            .pointerInput(onBack, statusBarTop) {
                val backWidth = 76.dp.toPx()
                val backBottom = statusBarTop + 76.dp.toPx()
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val closesPreview = down.position.x <= backWidth && down.position.y <= backBottom
                    down.consume()
                    val up = waitForUpOrCancellation()
                    up?.consume()
                    if (closesPreview && up != null) onBack()
                }
            },
    )
}
