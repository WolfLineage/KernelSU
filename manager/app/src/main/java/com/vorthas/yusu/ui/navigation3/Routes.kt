package com.vorthas.yusu.ui.navigation3

import android.os.Parcelable
import kotlinx.parcelize.Parcelize
import kotlinx.serialization.Serializable
import com.vorthas.yusu.ui.screen.flash.FlashIt
import com.vorthas.yusu.ui.screen.modulerepo.RepoModuleArg
import com.vorthas.yusu.ui.screen.scriptrun.ScriptRunArg
import com.vorthas.yusu.ui.util.FlashItSerializer
import com.vorthas.yusu.ui.util.RepoModuleArgSerializer
import com.vorthas.yusu.ui.util.ScriptRunArgSerializer
import com.vorthas.yusu.ui.util.TemplateInfoSerializer
import com.vorthas.yusu.ui.viewmodel.TemplateViewModel
import top.yukonga.miuix.kmp.nav.core.NavKey

/**
 * Type-safe navigation keys for miuix-nav.
 * Each destination is a NavKey (data object/data class) and can be saved/restored in the back stack.
 */
@Serializable
sealed interface Route : NavKey, Parcelable {
    @Parcelize
    @Serializable
    data object Main : Route

    @Parcelize
    @Serializable
    data object Home : Route

    @Parcelize
    @Serializable
    data object SuperUser : Route

    @Parcelize
    @Serializable
    data object Module : Route

    @Parcelize
    @Serializable
    data object Settings : Route

    @Parcelize
    @Serializable
    data object About : Route

    @Parcelize
    @Serializable
    data object Sulog : Route

    @Parcelize
    @Serializable
    data object Susfs : Route

    @Parcelize
    @Serializable
    data object ColorPalette : Route

    @Parcelize
    @Serializable
    data object ThemeStore : Route

    @Parcelize
    @Serializable
    data object MyThemes : Route

    @Parcelize
    @Serializable
    data object Wallpaper : Route

    @Parcelize
    @Serializable
    data object WallpaperGallery : Route

    @Parcelize
    @Serializable
    data object AppProfileTemplate : Route

    @Parcelize
    @Serializable
    data class TemplateEditor(
        @Serializable(with = TemplateInfoSerializer::class) val template: TemplateViewModel.TemplateInfo,
        val readOnly: Boolean
    ) : Route

    @Parcelize
    @Serializable
    data class AppProfile(val uid: Int) : Route

    @Parcelize
    @Serializable
    data object Install : Route

    @Parcelize
    @Serializable
    data class ModuleRepoDetail(@Serializable(with = RepoModuleArgSerializer::class) val module: RepoModuleArg) : Route

    @Parcelize
    @Serializable
    data object ModuleRepo : Route

    @Parcelize
    @Serializable
    data class Flash(@Serializable(with = FlashItSerializer::class) val flashIt: FlashIt) : Route

    @Parcelize
    @Serializable
    data class ExecuteModuleAction(val moduleId: String, val fromShortcut: Boolean = false) : Route

    @Parcelize
    @Serializable
    data class ScriptRun(@Serializable(with = ScriptRunArgSerializer::class) val arg: ScriptRunArg) : Route

    @Parcelize
    @Serializable
    data class FileManager(
        val initialPath: String? = null,
        val requestId: Long = 0L,
    ) : Route

    @Parcelize
    @Serializable
    data class InstalledApps(val targetDir: String? = null) : Route

    @Parcelize
    @Serializable
    data class Terminal(val path: String? = null, val initialCommand: String? = null) : Route

    @Parcelize
    @Serializable
    data class TextEditor(val path: String, val openAs: String? = null, val displayName: String? = null) : Route
}
