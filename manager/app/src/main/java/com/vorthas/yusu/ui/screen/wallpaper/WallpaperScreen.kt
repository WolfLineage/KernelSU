/*
 * Ported and adapted from LyraVoid/FinaSU and LyraVoid/FolkPatch (GPL-3.0).
 */
package com.vorthas.yusu.ui.screen.wallpaper

import android.app.Activity
import android.net.Uri
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.BlurOn
import androidx.compose.material.icons.filled.Brightness6
import androidx.compose.material.icons.filled.Collections
import androidx.compose.material.icons.filled.Contrast
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.FileDownload
import androidx.compose.material.icons.filled.FileUpload
import androidx.compose.material.icons.filled.FontDownload
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Opacity
import androidx.compose.material.icons.filled.Palette
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Repeat
import androidx.compose.material.icons.filled.RestartAlt
import androidx.compose.material.icons.filled.Storefront
import androidx.compose.material.icons.filled.TouchApp
import androidx.compose.material.icons.filled.Vibration
import androidx.compose.material.icons.filled.Wallpaper
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderState
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberTopAppBarState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.dropUnlessResumed
import com.vorthas.yusu.R
import com.vorthas.yusu.data.repository.SettingsRepositoryImpl
import com.vorthas.yusu.media.MusicConfig
import com.vorthas.yusu.media.MusicManager
import com.vorthas.yusu.media.SoundEffectConfig
import com.vorthas.yusu.media.VibrationConfig
import com.vorthas.yusu.media.VisualMediaConfig
import com.vorthas.yusu.ui.component.ImageCropPickerHost
import com.vorthas.yusu.ui.component.SurfaceImagePickerHost
import com.vorthas.yusu.ui.component.ThemeMetadataEditor
import com.vorthas.yusu.ui.component.bottombar.BottomBarDestination
import com.vorthas.yusu.ui.component.bottombar.BottomBarIconConfig
import com.vorthas.yusu.ui.component.material.ExpressiveScaffold
import com.vorthas.yusu.ui.component.material.FolkWallpaperSurface
import com.vorthas.yusu.ui.component.material.SegmentedColumn
import com.vorthas.yusu.ui.component.material.SegmentedListItem
import com.vorthas.yusu.ui.component.material.SegmentedSwitchItem
import com.vorthas.yusu.ui.component.material.SliderCommitEffect
import com.vorthas.yusu.ui.component.material.SliderTrackConfig
import com.vorthas.yusu.ui.component.material.SnackBarHost
import com.vorthas.yusu.ui.component.material.TopBarBackButton
import com.vorthas.yusu.ui.component.material.expressiveTopAppBarColors
import com.vorthas.yusu.ui.component.material.snapToPercent
import com.vorthas.yusu.ui.component.rememberThemeImportRequest
import com.vorthas.yusu.ui.navigation3.LocalNavigator
import com.vorthas.yusu.ui.navigation3.Route
import com.vorthas.yusu.ui.screen.settings.ClearMediaRow
import com.vorthas.yusu.ui.screen.settings.MediaFileRow
import com.vorthas.yusu.ui.screen.settings.MediaSlider
import com.vorthas.yusu.ui.theme.FontConfig
import com.vorthas.yusu.ui.theme.FontMode
import com.vorthas.yusu.wallpaper.FolkThemeIO
import com.vorthas.yusu.wallpaper.ThemeExportService
import com.vorthas.yusu.wallpaper.ThemeMetadata
import com.vorthas.yusu.wallpaper.WallpaperConfig
import com.vorthas.yusu.wallpaper.WallpaperManager
import com.vorthas.yusu.wallpaper.WallpaperSurfaceRole
import com.vorthas.yusu.wallpaper.surface.SurfaceConfig
import com.vorthas.yusu.wallpaper.surface.SurfaceField
import com.vorthas.yusu.wallpaper.surface.SurfaceFlag
import com.vorthas.yusu.wallpaper.surface.SurfaceId
import com.vorthas.yusu.wallpaper.surface.SurfaceRegistry
import com.vorthas.yusu.wallpaper.surface.SurfaceStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/** Sentinel for "no per-page background is being picked". */
private const val NO_PAGE = -1

@Immutable
data class WallpaperUiState(
    val enabled: Boolean,
    val hasImage: Boolean,
    val uri: String?,
    val opacity: Float,
    val blur: Float,
    val dim: Float,
    val dualDimEnabled: Boolean,
    val dayDim: Float,
    val nightDim: Float,
    val useWallpaperColor: Boolean,
    val multiBackgroundEnabled: Boolean,
    val homeBackgroundSelected: Boolean,
    val pluginBackgroundSelected: Boolean,
    val superuserBackgroundSelected: Boolean,
    val moduleBackgroundSelected: Boolean,
    val settingsBackgroundSelected: Boolean,
    val homeLayoutStyle: String,
    val statsTopLayout: String,
    val videoEnabled: Boolean,
    val videoFilename: String?,
    val videoVolume: Float,
    val fontMode: FontMode,
    val customFontFilename: String?,
    val navIconsEnabled: Boolean,
    val navIconRevision: Int,
    val musicEnabled: Boolean,
    val musicFilename: String?,
    val musicPlaying: Boolean,
    val musicAutoPlay: Boolean,
    val musicLooping: Boolean,
    val musicVolume: Float,
    val soundEffectEnabled: Boolean,
    val soundEffectFilename: String?,
    val vibrationEnabled: Boolean,
    val vibrationIntensity: Float,
    val isSaving: Boolean,
) {
    /** The config of the surface [id], or null when no surface uses it. */
    fun surfaceFor(id: SurfaceId): SurfaceConfig? =
        if (SurfaceRegistry.descriptor(id) != null) SurfaceStore.config(id) else null
}

@Immutable
data class WallpaperScreenActions(
    val onBack: () -> Unit,
    val onOpenGallery: () -> Unit,
    val onOpenThemeStore: () -> Unit,
    val onToggleEnabled: (Boolean) -> Unit,
    val onPickImage: () -> Unit,
    val onClear: () -> Unit,
    val onSetOpacity: (Float) -> Unit,
    val onSetBlur: (Float) -> Unit,
    val onSetDim: (Float) -> Unit,
    val onToggleDualDim: (Boolean) -> Unit,
    val onSetDayDim: (Float) -> Unit,
    val onSetNightDim: (Float) -> Unit,
    val onToggleUseWallpaperColor: (Boolean) -> Unit,
    val onToggleMultiBackground: (Boolean) -> Unit,
    val onPickHomeBackground: () -> Unit,
    val onPickPluginBackground: () -> Unit,
    val onPickSuperuserBackground: () -> Unit,
    val onPickModuleBackground: () -> Unit,
    val onPickSettingsBackground: () -> Unit,
    val onToggleVideo: (Boolean) -> Unit,
    val onPickVideo: () -> Unit,
    val onClearVideo: () -> Unit,
    val onSetVideoVolume: (Float) -> Unit,
    val onSetSurfaceToggle: (SurfaceId, SurfaceField, Boolean) -> Unit,
    val onSetSurfaceFlag: (SurfaceId, SurfaceFlag, Boolean) -> Unit,
    val onSetSurfaceScalar: (SurfaceId, SurfaceField, Float) -> Unit,
    /** Persists the wallpaper (and its surfaces) after a live drag; the setters above only touch memory. */
    val onCommitWallpaper: () -> Unit,
    /** The video volume lives in [VisualMediaConfig], not in the wallpaper store. */
    val onCommitVideoVolume: () -> Unit,
    val onPickSurfaceImage: (SurfaceId) -> Unit,
    val onClearSurfaceImage: (SurfaceId) -> Unit,
    val onPickFont: () -> Unit,
    val onClearFont: () -> Unit,
    val onToggleNavIcons: (Boolean) -> Unit,
    val onPickNavIcon: (BottomBarDestination) -> Unit,
    val onClearNavIcon: (BottomBarDestination) -> Unit,
    val onToggleMusic: (Boolean) -> Unit,
    val onPickMusic: () -> Unit,
    val onToggleMusicPlay: () -> Unit,
    val onToggleMusicAutoPlay: (Boolean) -> Unit,
    val onToggleMusicLoop: (Boolean) -> Unit,
    val onSetMusicVolume: (Float) -> Unit,
    val onCommitMusicVolume: () -> Unit,
    val onClearMusic: () -> Unit,
    val onToggleSoundEffect: (Boolean) -> Unit,
    val onPickSoundEffect: () -> Unit,
    val onClearSoundEffect: () -> Unit,
    val onToggleVibration: (Boolean) -> Unit,
    val onSetVibrationIntensity: (Float) -> Unit,
    val onCommitVibrationIntensity: () -> Unit,
    val onExport: () -> Unit,
    val onImport: () -> Unit,
    val onResetTheme: () -> Unit,
)

@Composable
fun WallpaperScreen() {
    val navigator = LocalNavigator.current
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    val snackbarHost = remember { SnackbarHostState() }

    val navIconRevision by BottomBarIconConfig.revision.collectAsState()
    val musicPlaying by MusicManager.isPlaying.collectAsState()

    var isSaving by remember { mutableStateOf(false) }
    var pendingSurface by remember { mutableStateOf<SurfaceId?>(null) }
    // Page index and crop tokens survive a config change so an in-flight pick is not dropped.
    var pendingPage by rememberSaveable { mutableIntStateOf(NO_PAGE) }
    var pendingNavIconDest by rememberSaveable { mutableStateOf<String?>(null) }
    var mainPickToken by rememberSaveable { mutableIntStateOf(0) }
    var pagePickToken by rememberSaveable { mutableIntStateOf(0) }
    var showResetDialog by remember { mutableStateOf(false) }
    var showExportDialog by remember { mutableStateOf(false) }

    val persist: (Uri) -> Unit = { picked ->
        scope.launch {
            isSaving = true
            val ok = WallpaperManager.save(context, picked)
            isSaving = false
            snackbarHost.showSnackbar(
                resources.getString(if (ok) R.string.wallpaper_saved else R.string.wallpaper_save_failed)
            )
        }
    }

    // The video is background media too, so it shares the wallpaper page's save/feedback flow.
    val persistVideo: (Uri) -> Unit = { picked ->
        scope.launch {
            isSaving = true
            val ok = VisualMediaConfig.select(context, picked, true)
            isSaving = false
            if (!ok) {
                Toast.makeText(context, R.string.media_import_failed, Toast.LENGTH_SHORT).show()
            }
        }
    }

    val persistSurface: (SurfaceId, Uri) -> Unit = { id, picked ->
        scope.launch {
            isSaving = true
            val ok = WallpaperManager.saveSurfaceImage(context, id, picked)
            isSaving = false
            val savedRes = if (id == SurfaceRegistry.GRID_WORK_CARD) {
                R.string.wallpaper_work_card_saved
            } else {
                R.string.wallpaper_saved
            }
            val failedRes = if (id == SurfaceRegistry.GRID_WORK_CARD) {
                R.string.wallpaper_work_card_save_failed
            } else {
                R.string.wallpaper_save_failed
            }
            snackbarHost.showSnackbar(resources.getString(if (ok) savedRes else failedRes))
        }
    }

    val persistPage: (Int, Uri) -> Unit = { page, picked ->
        scope.launch {
            isSaving = true
            val ok = WallpaperManager.savePageBackground(context, page, picked)
            isSaving = false
            snackbarHost.showSnackbar(
                resources.getString(if (ok) R.string.wallpaper_saved else R.string.wallpaper_save_failed)
            )
        }
    }

    val resetTheme: () -> Unit = {
        scope.launch {
            val ok = FolkThemeIO.resetTheme(context)
            // Android 12 and older only pick the restored locale up on recreation, matching import.
            if (ok && Build.VERSION.SDK_INT < 33) (context as? Activity)?.recreate()
            snackbarHost.showSnackbar(
                resources.getString(
                    if (ok) R.string.wallpaper_theme_reset else R.string.wallpaper_theme_reset_failed
                )
            )
        }
    }

    // Wallpapers fill the app window with ContentScale.Crop, so the crop frame is locked to the
    // window aspect: whatever the user frames is exactly what the wallpaper shows.
    val configuration = LocalConfiguration.current
    val windowAspect = remember(configuration.screenWidthDp, configuration.screenHeightDp) {
        if (configuration.screenWidthDp > 0 && configuration.screenHeightDp > 0) {
            configuration.screenWidthDp.toFloat() / configuration.screenHeightDp.toFloat()
        } else {
            1f
        }
    }

    ImageCropPickerHost(
        trigger = mainPickToken.takeIf { it > 0 },
        aspect = windowAspect,
        // A wallpaper is a full-screen picture: never re-encode it lossily.
        lossless = true,
        onDismissRequest = { mainPickToken = 0 },
        onPicked = { cropped ->
            mainPickToken = 0
            persist(cropped)
        },
    )

    ImageCropPickerHost(
        trigger = pagePickToken.takeIf { it > 0 },
        aspect = windowAspect,
        lossless = true,
        onDismissRequest = {
            pagePickToken = 0
            pendingPage = NO_PAGE
        },
        onPicked = { cropped ->
            val page = pendingPage
            pagePickToken = 0
            pendingPage = NO_PAGE
            if (page != NO_PAGE) persistPage(page, cropped)
        },
    )

    val requestImport = rememberThemeImportRequest { result ->
        scope.launch {
            snackbarHost.showSnackbar(
                resources.getString(
                    if (result.isSuccess) R.string.wallpaper_import_success else R.string.wallpaper_import_failed
                ) + (result.exceptionOrNull()?.message?.let { ": $it" } ?: "")
            )
        }
    }
    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        uri?.let(requestImport)
    }
    val videoLauncher = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        uri?.let(persistVideo)
    }
    val fontLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            scope.launch {
                isSaving = true
                val ok = withContext(Dispatchers.IO) { FontConfig.saveFontFile(context, uri) }
                isSaving = false
                snackbarHost.showSnackbar(
                    resources.getString(if (ok) R.string.font_applied else R.string.font_apply_failed)
                )
            }
        }
    }
    val navIconLauncher = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        val destName = pendingNavIconDest
        pendingNavIconDest = null
        if (uri != null && destName != null) {
            scope.launch {
                isSaving = true
                val ok = withContext(Dispatchers.IO) {
                    BottomBarIconConfig.saveCustomIcon(context, destName, uri)
                }
                isSaving = false
                snackbarHost.showSnackbar(
                    resources.getString(if (ok) R.string.nav_icon_set else R.string.nav_icon_set_failed)
                )
            }
        }
    }
    val musicLauncher = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) {
            scope.launch {
                isSaving = true
                val ok = MusicConfig.saveMusicFile(context, uri)
                isSaving = false
                if (ok) {
                    MusicManager.reload()
                } else {
                    Toast.makeText(context, R.string.media_import_failed, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }
    val soundEffectLauncher = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) {
            scope.launch {
                isSaving = true
                val ok = SoundEffectConfig.saveSoundEffectFile(context, uri)
                isSaving = false
                if (ok) {
                    SoundEffectConfig.setSourceTypeValue(SoundEffectConfig.SOURCE_TYPE_LOCAL)
                    SoundEffectConfig.save(context)
                } else {
                    Toast.makeText(context, R.string.media_import_failed, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    if (showExportDialog) {
        ThemeMetadataEditor(
            initial = ThemeMetadata.current(context).let { if (it.name.isBlank()) it.copy(name = "YuSU") else it },
            onDismiss = { showExportDialog = false },
            onExport = { metadata ->
                showExportDialog = false
                scope.launch {
                    val fileName = "${metadata.name.replace(Regex("[^\\p{L}\\p{N}_ -]"), "_")}.fpt"
                    val result = ThemeExportService.exportToDownloads(context, metadata, fileName)
                    snackbarHost.showSnackbar(
                        resources.getString(
                            if (result.isSuccess) R.string.wallpaper_export_success else R.string.wallpaper_export_failed
                        ) + if (result.isSuccess) {
                            ": ${ThemeExportService.DOWNLOAD_DIR}/$fileName"
                        } else {
                            result.exceptionOrNull()?.message?.let { ": $it" } ?: ""
                        }
                    )
                }
            },
        )
    }

    SurfaceImagePickerHost(
        request = pendingSurface,
        onDismissRequest = { pendingSurface = null },
        onPicked = { id, uri ->
            pendingSurface = null
            persistSurface(id, uri)
        },
    )

    if (showResetDialog) {
        AlertDialog(
            onDismissRequest = { showResetDialog = false },
            title = { Text(stringResource(R.string.wallpaper_reset_theme)) },
            text = { Text(stringResource(R.string.wallpaper_reset_theme_confirm)) },
            confirmButton = {
                TextButton(onClick = {
                    showResetDialog = false
                    resetTheme()
                }) {
                    Text(stringResource(R.string.wallpaper_reset_theme))
                }
            },
            dismissButton = {
                TextButton(onClick = { showResetDialog = false }) {
                    Text(stringResource(android.R.string.cancel))
                }
            },
        )
    }

    val settingsRepository = remember { SettingsRepositoryImpl() }
    val state = WallpaperUiState(
        enabled = WallpaperConfig.enabled,
        hasImage = !WallpaperConfig.uri.isNullOrEmpty(),
        uri = WallpaperConfig.uri,
        opacity = WallpaperConfig.opacity,
        blur = WallpaperConfig.blur,
        dim = WallpaperConfig.dim,
        dualDimEnabled = WallpaperConfig.dualDimEnabled,
        dayDim = WallpaperConfig.dayDim,
        nightDim = WallpaperConfig.nightDim,
        useWallpaperColor = WallpaperConfig.useWallpaperColor,
        multiBackgroundEnabled = WallpaperConfig.multiBackgroundEnabled,
        homeBackgroundSelected = !WallpaperConfig.homeBackgroundUri.isNullOrEmpty(),
        pluginBackgroundSelected = !WallpaperConfig.pluginBackgroundUri.isNullOrEmpty(),
        superuserBackgroundSelected = !WallpaperConfig.superuserBackgroundUri.isNullOrEmpty(),
        moduleBackgroundSelected = !WallpaperConfig.moduleBackgroundUri.isNullOrEmpty(),
        settingsBackgroundSelected = !WallpaperConfig.settingsBackgroundUri.isNullOrEmpty(),
        homeLayoutStyle = settingsRepository.homeLayoutStyle,
        // The Stats grid header draws the grid work card, so its settings belong to this page too.
        statsTopLayout = settingsRepository.statsTopLayout,
        videoEnabled = VisualMediaConfig.videoEnabled,
        videoFilename = VisualMediaConfig.videoFilename,
        videoVolume = VisualMediaConfig.videoVolume,
        fontMode = FontConfig.fontMode,
        customFontFilename = FontConfig.customFontFilename,
        navIconsEnabled = BottomBarIconConfig.isEnabled,
        navIconRevision = navIconRevision,
        musicEnabled = MusicConfig.isMusicEnabled,
        musicFilename = MusicConfig.musicFilename,
        musicPlaying = musicPlaying,
        musicAutoPlay = MusicConfig.isAutoPlayEnabled,
        musicLooping = MusicConfig.isLoopingEnabled,
        musicVolume = MusicConfig.volume,
        soundEffectEnabled = SoundEffectConfig.isSoundEffectEnabled,
        soundEffectFilename = SoundEffectConfig.soundEffectFilename,
        vibrationEnabled = VibrationConfig.isVibrationEnabled,
        vibrationIntensity = VibrationConfig.vibrationIntensity,
        isSaving = isSaving,
    )

    val actions = WallpaperScreenActions(
        onBack = dropUnlessResumed { navigator.pop() },
        onOpenGallery = { navigator.push(Route.WallpaperGallery) },
        onOpenThemeStore = { navigator.push(Route.ThemeStore) },
        onToggleEnabled = {
            WallpaperConfig.updateEnabled(it)
            WallpaperConfig.save(context, durable = true)
        },
        onPickImage = { mainPickToken += 1 },
        onClear = {
            WallpaperManager.clear(context)
            scope.launch { snackbarHost.showSnackbar(resources.getString(R.string.wallpaper_removed)) }
        },
        onSetOpacity = {
            WallpaperConfig.updateOpacity(snapToPercent(it))
        },
        onSetBlur = {
            WallpaperConfig.updateBlur(it.roundToInt().toFloat())
        },
        onSetDim = {
            WallpaperConfig.updateDim(snapToPercent(it))
        },
        onToggleDualDim = {
            WallpaperConfig.updateDualDimEnabled(it)
            WallpaperConfig.save(context)
        },
        onSetDayDim = {
            WallpaperConfig.updateDayDim(snapToPercent(it))
        },
        onSetNightDim = {
            WallpaperConfig.updateNightDim(snapToPercent(it))
        },
        onToggleUseWallpaperColor = { enabled ->
            WallpaperConfig.updateUseWallpaperColor(enabled)
            WallpaperConfig.save(context)
            if (enabled) {
                scope.launch(Dispatchers.IO) { WallpaperManager.refreshDerivedIfMissing(context) }
            }
        },
        onToggleMultiBackground = { enabled ->
            WallpaperConfig.updateMultiBackgroundEnabled(enabled)
            WallpaperConfig.save(context)
        },
        onPickHomeBackground = {
            pendingPage = WallpaperConfig.PAGE_HOME
            pagePickToken += 1
        },
        onPickPluginBackground = {
            pendingPage = WallpaperConfig.PAGE_PLUGIN
            pagePickToken += 1
        },
        onPickSuperuserBackground = {
            pendingPage = WallpaperConfig.PAGE_SUPERUSER
            pagePickToken += 1
        },
        onPickModuleBackground = {
            pendingPage = WallpaperConfig.PAGE_MODULE
            pagePickToken += 1
        },
        onPickSettingsBackground = {
            pendingPage = WallpaperConfig.PAGE_SETTINGS
            pagePickToken += 1
        },
        onToggleVideo = { enabled ->
            VisualMediaConfig.videoEnabled = enabled
            VisualMediaConfig.save(context)
        },
        onPickVideo = { videoLauncher.launch("video/*") },
        onClearVideo = { scope.launch { VisualMediaConfig.clear(context, true) } },
        onSetVideoVolume = {
            VisualMediaConfig.videoVolume = it
        },
        onSetSurfaceToggle = { id, field, value ->
            SurfaceStore.update(id) { it.withToggle(field, value) }
            WallpaperConfig.save(context)
        },
        onSetSurfaceFlag = { id, flag, value ->
            SurfaceStore.update(id) { it.withFlag(flag, value) }
            WallpaperConfig.save(context)
        },
        onSetSurfaceScalar = { id, field, value ->
            SurfaceStore.update(id) { it.withScalar(field, value.coerceIn(0f, 1f)) }
        },
        onCommitWallpaper = { WallpaperConfig.save(context) },
        onCommitVideoVolume = { VisualMediaConfig.save(context) },
        onPickSurfaceImage = { id ->
            pendingSurface = id
        },
        onClearSurfaceImage = { id ->
            val removedRes = if (id == SurfaceRegistry.GRID_WORK_CARD) {
                R.string.wallpaper_work_card_removed
            } else {
                R.string.wallpaper_removed
            }
            scope.launch {
                WallpaperManager.clearSurfaceImage(context, id)
                snackbarHost.showSnackbar(resources.getString(removedRes))
            }
        },
        onPickFont = { fontLauncher.launch(arrayOf("*/*")) },
        onClearFont = {
            FontConfig.clearFont(context)
            scope.launch { snackbarHost.showSnackbar(resources.getString(R.string.font_restored)) }
        },
        onToggleNavIcons = { enabled ->
            BottomBarIconConfig.isEnabled = enabled
        },
        onPickNavIcon = { dest ->
            pendingNavIconDest = dest.name
            navIconLauncher.launch("image/*")
        },
        onClearNavIcon = { dest ->
            BottomBarIconConfig.clearCustomIcon(dest.name)
        },
        onToggleMusic = { enabled ->
            MusicConfig.setMusicEnabledState(enabled)
            MusicConfig.save(context)
            if (enabled) MusicManager.reload() else MusicManager.stop()
        },
        onPickMusic = { musicLauncher.launch("audio/*") },
        onToggleMusicPlay = { MusicManager.toggle() },
        onToggleMusicAutoPlay = { enabled ->
            MusicConfig.setAutoPlayEnabledState(enabled)
            MusicConfig.save(context)
        },
        onToggleMusicLoop = { enabled ->
            MusicConfig.setLoopingEnabledState(enabled)
            MusicConfig.save(context)
            MusicManager.updateLooping(enabled)
        },
        onSetMusicVolume = { value ->
            MusicConfig.setVolumeValue(value)
            MusicManager.updateVolume(value)
        },
        onCommitMusicVolume = { MusicConfig.save(context) },
        onClearMusic = {
            MusicManager.stop()
            MusicConfig.clearMusic(context)
        },
        onToggleSoundEffect = { enabled ->
            SoundEffectConfig.setEnabledState(enabled)
            SoundEffectConfig.save(context)
        },
        onPickSoundEffect = { soundEffectLauncher.launch("audio/*") },
        onClearSoundEffect = { SoundEffectConfig.clearSoundEffect(context) },
        onToggleVibration = { enabled ->
            VibrationConfig.setEnabledState(enabled)
            VibrationConfig.save(context)
        },
        onSetVibrationIntensity = { value ->
            VibrationConfig.setIntensityValue(value)
        },
        onCommitVibrationIntensity = { VibrationConfig.save(context) },
        onExport = { showExportDialog = true },
        onImport = { importLauncher.launch("*/*") },
        onResetTheme = { showResetDialog = true },
    )

    WallpaperScreenMaterial(state, actions, snackbarHost)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WallpaperScreenMaterial(
    state: WallpaperUiState,
    actions: WallpaperScreenActions,
    snackbarHostState: SnackbarHostState,
) {
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior(rememberTopAppBarState())

    ExpressiveScaffold(
        topBar = {
            LargeFlexibleTopAppBar(
                navigationIcon = { TopBarBackButton(onClick = actions.onBack) },
                title = { Text(stringResource(R.string.wallpaper_title)) },
                colors = expressiveTopAppBarColors(),
                scrollBehavior = scrollBehavior,
            )
        },
        snackbarHost = { SnackBarHost(hostState = snackbarHostState) },
    ) { paddingValues ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .nestedScroll(scrollBehavior.nestedScrollConnection)
                .padding(paddingValues)
                .verticalScroll(rememberScrollState()),
        ) {
            SegmentedColumn(
                modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 13.dp),
                content = buildList {
                    add {
                        SegmentedSwitchItem(
                            icon = Icons.Filled.Wallpaper,
                            title = stringResource(R.string.wallpaper_enable),
                            summary = stringResource(R.string.wallpaper_enable_summary),
                            checked = state.enabled,
                            onCheckedChange = actions.onToggleEnabled,
                        )
                    }
                    // The master switch gates every mode, so the video/image choice and its pickers
                    // stay hidden until the background is on. Video takes the slot over entirely —
                    // it replaces the image, matching the render priority (video > image).
                    if (state.enabled) {
                        add {
                            SegmentedSwitchItem(
                                icon = Icons.Filled.Movie,
                                title = stringResource(R.string.media_video),
                                checked = state.videoEnabled,
                                onCheckedChange = actions.onToggleVideo,
                            )
                        }
                        if (state.videoEnabled) {
                            add { MediaFileRow(state.videoFilename) { actions.onPickVideo() } }
                            add {
                                MediaSlider(
                                    title = stringResource(R.string.media_volume),
                                    value = state.videoVolume,
                                    onValueChange = { actions.onSetVideoVolume(it) },
                                    onCommit = actions.onCommitVideoVolume,
                                )
                            }
                            if (state.videoFilename != null) {
                                add { ClearMediaRow { actions.onClearVideo() } }
                            }
                        }
                    }
                    if (state.enabled && !state.videoEnabled) {
                        add {
                            SegmentedSwitchItem(
                                icon = Icons.Filled.GridView,
                                title = stringResource(R.string.wallpaper_multi_background_mode),
                                summary = stringResource(R.string.wallpaper_multi_background_mode_summary),
                                checked = state.multiBackgroundEnabled,
                                onCheckedChange = actions.onToggleMultiBackground,
                            )
                        }
                        if (state.multiBackgroundEnabled) {
                            add {
                                WallpaperPagePickItem(
                                    titleRes = R.string.wallpaper_select_home_background,
                                    selected = state.homeBackgroundSelected,
                                    enabled = !state.isSaving,
                                    onClick = actions.onPickHomeBackground,
                                )
                            }
                            add {
                                WallpaperPagePickItem(
                                    titleRes = R.string.wallpaper_select_plugin_background,
                                    selected = state.pluginBackgroundSelected,
                                    enabled = !state.isSaving,
                                    onClick = actions.onPickPluginBackground,
                                )
                            }
                            add {
                                WallpaperPagePickItem(
                                    titleRes = R.string.wallpaper_select_superuser_background,
                                    selected = state.superuserBackgroundSelected,
                                    enabled = !state.isSaving,
                                    onClick = actions.onPickSuperuserBackground,
                                )
                            }
                            add {
                                WallpaperPagePickItem(
                                    titleRes = R.string.wallpaper_select_module_background,
                                    selected = state.moduleBackgroundSelected,
                                    enabled = !state.isSaving,
                                    onClick = actions.onPickModuleBackground,
                                )
                            }
                            add {
                                WallpaperPagePickItem(
                                    titleRes = R.string.wallpaper_select_settings_background,
                                    selected = state.settingsBackgroundSelected,
                                    enabled = !state.isSaving,
                                    onClick = actions.onPickSettingsBackground,
                                )
                            }
                        } else {
                            add {
                                SegmentedListItem(
                                    onClick = actions.onPickImage,
                                    enabled = !state.isSaving,
                                    headlineContent = {
                                        Text(stringResource(if (state.hasImage) R.string.wallpaper_change else R.string.wallpaper_pick))
                                    },
                                    leadingContent = { Icon(Icons.Filled.Image, null) },
                                    trailingContent = {
                                        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null)
                                    },
                                )
                            }
                            if (state.hasImage) {
                                add {
                                    SegmentedListItem(
                                        onClick = actions.onClear,
                                        headlineContent = { Text(stringResource(R.string.wallpaper_clear)) },
                                        leadingContent = { Icon(Icons.Filled.Delete, null) },
                                    )
                                }
                            }
                        }
                    }
                },
            )

            // The appearance controls apply to every page, so they must stay reachable in multi mode
            // even though the single wallpaper is unused there. Video keeps the dim control (its
            // layer honors it) but drops opacity/blur, which only apply to a still image.
            val mediaVisible = state.videoEnabled || state.hasImage || state.multiBackgroundEnabled
            if (state.enabled && mediaVisible) {
                FolkWallpaperSurface(
                    role = WallpaperSurfaceRole.Group,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 16.dp, end = 16.dp, bottom = 13.dp),
                    shape = MaterialTheme.shapes.large,
                    fallbackColor = MaterialTheme.colorScheme.surfaceBright,
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.wallpaper_section_appearance),
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        if (!state.videoEnabled) {
                            SliderSetting(
                                icon = Icons.Filled.Opacity,
                                title = stringResource(R.string.wallpaper_opacity),
                                summary = stringResource(R.string.wallpaper_opacity_summary),
                                value = state.opacity,
                                range = 0f..1f,
                                onValueChange = actions.onSetOpacity,
                                onCommit = actions.onCommitWallpaper,
                            )
                            SliderSetting(
                                icon = Icons.Filled.BlurOn,
                                title = stringResource(R.string.wallpaper_blur),
                                summary = stringResource(R.string.wallpaper_blur_summary),
                                value = state.blur,
                                range = 0f..50f,
                                onValueChange = actions.onSetBlur,
                                onCommit = actions.onCommitWallpaper,
                                format = { "${it.roundToInt()} dp" },
                            )
                        }
                        if (state.dualDimEnabled) {
                            SliderSetting(
                                icon = Icons.Filled.Contrast,
                                title = stringResource(R.string.wallpaper_day_dim),
                                value = state.dayDim,
                                range = 0f..1f,
                                onValueChange = actions.onSetDayDim,
                                onCommit = actions.onCommitWallpaper,
                            )
                            SliderSetting(
                                icon = Icons.Filled.Contrast,
                                title = stringResource(R.string.wallpaper_night_dim),
                                value = state.nightDim,
                                range = 0f..1f,
                                onValueChange = actions.onSetNightDim,
                                onCommit = actions.onCommitWallpaper,
                            )
                        } else {
                            SliderSetting(
                                icon = Icons.Filled.Brightness6,
                                title = stringResource(R.string.wallpaper_dim),
                                summary = stringResource(R.string.wallpaper_dim_summary),
                                value = state.dim,
                                range = 0f..1f,
                                onValueChange = actions.onSetDim,
                                onCommit = actions.onCommitWallpaper,
                            )
                        }
                    }
                }

                SegmentedColumn(
                    modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 13.dp),
                    content = buildList {
                        // The accent colour comes from the image, so it means nothing while video
                        // owns the background.
                        if (!state.videoEnabled) {
                            add {
                                SegmentedSwitchItem(
                                    icon = Icons.Filled.Palette,
                                    title = stringResource(R.string.wallpaper_use_color),
                                    summary = stringResource(R.string.wallpaper_use_color_summary),
                                    checked = state.useWallpaperColor,
                                    onCheckedChange = actions.onToggleUseWallpaperColor,
                                )
                            }
                        }
                        add {
                            SegmentedSwitchItem(
                                icon = Icons.Filled.Contrast,
                                title = stringResource(R.string.wallpaper_dual_dim),
                                summary = stringResource(R.string.wallpaper_dual_dim_summary),
                                checked = state.dualDimEnabled,
                                onCheckedChange = actions.onToggleDualDim,
                            )
                        }
                    },
                )
            }

            SurfaceSettingsHost(state = state, actions = actions)

            // Custom Font section
            SegmentedColumn(
                modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 13.dp),
                title = stringResource(R.string.font_title),
                content = buildList {
                    add {
                        val fontSummary = when {
                            state.fontMode == FontMode.CUSTOM && !state.customFontFilename.isNullOrBlank() ->
                                state.customFontFilename
                            state.fontMode == FontMode.CUSTOM -> stringResource(R.string.font_mode_custom)
                            state.fontMode == FontMode.APP_DEFAULT -> stringResource(R.string.font_mode_app)
                            else -> stringResource(R.string.font_mode_system)
                        }
                        SegmentedListItem(
                            onClick = actions.onPickFont,
                            enabled = !state.isSaving,
                            headlineContent = { Text(stringResource(R.string.font_select_file)) },
                            supportingContent = { Text(fontSummary) },
                            leadingContent = { Icon(Icons.Filled.FontDownload, null) },
                            trailingContent = { Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null) },
                        )
                    }
                    if (state.fontMode == FontMode.CUSTOM || state.customFontFilename != null) {
                        add {
                            SegmentedListItem(
                                onClick = actions.onClearFont,
                                headlineContent = { Text(stringResource(R.string.font_restore_default)) },
                                leadingContent = { Icon(Icons.Filled.RestartAlt, null) },
                            )
                        }
                    }
                },
            )

            // Custom Bottom Bar Icons section
            SegmentedColumn(
                modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 13.dp),
                title = stringResource(R.string.settings_nav_custom_icons),
                content = buildList {
                    add {
                        SegmentedSwitchItem(
                            icon = Icons.Filled.Apps,
                            title = stringResource(R.string.settings_nav_custom_icons),
                            summary = stringResource(R.string.settings_nav_custom_icons_summary),
                            checked = state.navIconsEnabled,
                            onCheckedChange = actions.onToggleNavIcons,
                        )
                    }
                    if (state.navIconsEnabled) {
                        // Read navIconRevision so the list recomposes whenever an icon changes.
                        val revision = state.navIconRevision
                        BottomBarDestination.entries.forEach { dest ->
                            val hasCustom = remember(dest.name, revision) {
                                BottomBarIconConfig.hasCustomIcon(dest.name)
                            }
                            add {
                                SegmentedListItem(
                                    onClick = { actions.onPickNavIcon(dest) },
                                    enabled = !state.isSaving,
                                    headlineContent = { Text(stringResource(dest.label)) },
                                    supportingContent = {
                                        Text(
                                            stringResource(
                                                if (hasCustom) R.string.nav_icon_custom_selected else R.string.nav_icon_default
                                            )
                                        )
                                    },
                                    leadingContent = { Icon(dest.icon, null) },
                                    trailingContent = {
                                        if (hasCustom) {
                                            IconButton(onClick = { actions.onClearNavIcon(dest) }) {
                                                Icon(
                                                    imageVector = Icons.Filled.Delete,
                                                    contentDescription = stringResource(R.string.nav_icon_clear),
                                                )
                                            }
                                        } else {
                                            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null)
                                        }
                                    },
                                )
                            }
                        }
                    }
                },
            )

            // Multimedia section (Background Music, Touch Sound, Touch Vibration)
            SegmentedColumn(
                modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 13.dp),
                title = stringResource(R.string.settings_category_multimedia),
                content = buildList {
                    add {
                        SegmentedSwitchItem(
                            icon = Icons.Filled.MusicNote,
                            title = stringResource(R.string.media_music),
                            checked = state.musicEnabled,
                            onCheckedChange = actions.onToggleMusic,
                        )
                    }
                    if (state.musicEnabled) {
                        add { MediaFileRow(state.musicFilename) { actions.onPickMusic() } }
                        if (state.musicFilename != null) {
                            add {
                                SegmentedListItem(
                                    onClick = actions.onToggleMusicPlay,
                                    headlineContent = {
                                        Text(
                                            stringResource(
                                                if (state.musicPlaying) R.string.media_pause else R.string.media_play
                                            )
                                        )
                                    },
                                    leadingContent = {
                                        Icon(
                                            if (state.musicPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                                            null,
                                        )
                                    },
                                )
                            }
                        }
                        add {
                            SegmentedSwitchItem(
                                icon = Icons.Filled.PlayArrow,
                                title = stringResource(R.string.media_autoplay),
                                checked = state.musicAutoPlay,
                                onCheckedChange = actions.onToggleMusicAutoPlay,
                            )
                        }
                        add {
                            SegmentedSwitchItem(
                                icon = Icons.Filled.Repeat,
                                title = stringResource(R.string.media_loop),
                                checked = state.musicLooping,
                                onCheckedChange = actions.onToggleMusicLoop,
                            )
                        }
                        add {
                            MediaSlider(
                                title = stringResource(R.string.media_volume),
                                value = state.musicVolume,
                                icon = Icons.AutoMirrored.Filled.VolumeUp,
                                onValueChange = actions.onSetMusicVolume,
                                onCommit = actions.onCommitMusicVolume,
                            )
                        }
                        if (state.musicFilename != null) {
                            add { ClearMediaRow { actions.onClearMusic() } }
                        }
                    }
                    add {
                        SegmentedSwitchItem(
                            icon = Icons.Filled.TouchApp,
                            title = stringResource(R.string.media_sound),
                            checked = state.soundEffectEnabled,
                            onCheckedChange = actions.onToggleSoundEffect,
                        )
                    }
                    if (state.soundEffectEnabled) {
                        add { MediaFileRow(state.soundEffectFilename) { actions.onPickSoundEffect() } }
                        if (state.soundEffectFilename != null) {
                            add { ClearMediaRow { actions.onClearSoundEffect() } }
                        }
                    }
                    add {
                        SegmentedSwitchItem(
                            icon = Icons.Filled.Vibration,
                            title = stringResource(R.string.media_vibration),
                            checked = state.vibrationEnabled,
                            onCheckedChange = actions.onToggleVibration,
                        )
                    }
                    if (state.vibrationEnabled) {
                        add {
                            MediaSlider(
                                title = stringResource(R.string.media_intensity),
                                value = state.vibrationIntensity,
                                icon = Icons.Filled.Vibration,
                                onValueChange = actions.onSetVibrationIntensity,
                                onCommit = actions.onCommitVibrationIntensity,
                            )
                        }
                    }
                },
            )

            // Online Wallpaper Gallery & Theme Store shortcuts
            SegmentedColumn(
                modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 13.dp),
                title = stringResource(R.string.settings_theme_options),
                content = listOf(
                    {
                        SegmentedListItem(
                            onClick = actions.onOpenGallery,
                            headlineContent = { Text(stringResource(R.string.settings_wallpaper_gallery)) },
                            leadingContent = { Icon(Icons.Filled.Collections, null) },
                            trailingContent = { Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null) },
                        )
                    },
                    {
                        SegmentedListItem(
                            onClick = actions.onOpenThemeStore,
                            headlineContent = { Text(stringResource(R.string.theme_store_title)) },
                            supportingContent = { Text(stringResource(R.string.theme_store_subtitle)) },
                            leadingContent = { Icon(Icons.Filled.Storefront, null) },
                            trailingContent = { Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null) },
                        )
                    },
                ),
            )

            // Theme Package Interop (.fpt export/import/reset)
            SegmentedColumn(
                modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 13.dp),
                title = stringResource(R.string.wallpaper_section_interop),
                content = buildList {
                    add {
                        SegmentedListItem(
                            onClick = actions.onExport,
                            headlineContent = { Text(stringResource(R.string.wallpaper_export)) },
                            supportingContent = { Text(stringResource(R.string.wallpaper_export_summary)) },
                            leadingContent = { Icon(Icons.Filled.FileDownload, null) },
                        )
                    }
                    add {
                        SegmentedListItem(
                            onClick = actions.onImport,
                            headlineContent = { Text(stringResource(R.string.wallpaper_import)) },
                            supportingContent = { Text(stringResource(R.string.wallpaper_import_summary)) },
                            leadingContent = { Icon(Icons.Filled.FileUpload, null) },
                        )
                    }
                    add {
                        SegmentedListItem(
                            onClick = actions.onResetTheme,
                            headlineContent = { Text(stringResource(R.string.wallpaper_reset_theme)) },
                            supportingContent = { Text(stringResource(R.string.wallpaper_reset_theme_summary)) },
                            leadingContent = { Icon(Icons.Filled.RestartAlt, null) },
                        )
                    }
                },
            )

            Spacer(Modifier.height(24.dp))
        }
    }
}

/**
 * A wallpaper setting driven by a slider.
 *
 * The caller owns [value], so a drag updates the setting on every frame and the whole app previews
 * it live; [onCommit] only persists once the gesture has settled. [format] is what the row shows, so
 * the value is snapped to the same grid before it is stored.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SliderSetting(
    title: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    onValueChange: (Float) -> Unit,
    onCommit: () -> Unit,
    icon: ImageVector? = null,
    summary: String? = null,
    format: (Float) -> String = { "${(it * 100).roundToInt()}%" },
) {
    val steps = SliderTrackConfig.steps
    val sliderState = remember(range, steps) { SliderState(value = value, steps = steps, trackRange = range) }
    if (sliderState.value != value) sliderState.value = value
    SliderCommitEffect(value, onCommit)
    Column {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (icon != null) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.width(16.dp))
            }
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = format(value),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (summary != null) {
            Text(
                text = summary,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Slider(
            state = sliderState,
            onValueChange = onValueChange,
            onValueChangeFinished = { onCommit() },
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

/** A row that picks the background image for one main page. */
@Composable
private fun WallpaperPagePickItem(
    titleRes: Int,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    SegmentedListItem(
        onClick = onClick,
        enabled = enabled,
        headlineContent = { Text(stringResource(titleRes)) },
        supportingContent = if (selected) {
            { Text(stringResource(R.string.wallpaper_background_selected)) }
        } else {
            null
        },
        leadingContent = { Icon(Icons.Filled.Image, null) },
        trailingContent = { Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null) },
    )
}
