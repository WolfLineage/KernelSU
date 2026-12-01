package com.vorthas.yusu.ui.navigation3

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.core.net.toUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.vorthas.yusu.Natives
import com.vorthas.yusu.R
import com.vorthas.yusu.data.repository.SettingsRepositoryImpl
import com.vorthas.yusu.data.script.ScriptRepository
import com.vorthas.yusu.ksuApp
import com.vorthas.yusu.ui.LocalPickResult
import com.vorthas.yusu.ui.screen.flash.FlashIt
import com.vorthas.yusu.ui.screen.scriptrun.ScriptRunArg
import com.vorthas.yusu.ui.util.DownloadService
import com.vorthas.yusu.ui.util.UriPathResolver
import com.vorthas.yusu.ui.util.getFileName
import com.vorthas.yusu.ui.webui.WebUIActivity

private const val SCHEME_KSU = "yusu"
private const val HOST_ACTION = "action"
private const val HOST_WEBUI = "webui"
private const val PARAM_ID = "id"
private const val PARAM_TOKEN = "token"
private const val EXTENSION_THEME_PACKAGE = ".fpt"

/**
 * Resolved intent action to execute after validation.
 */
private sealed interface PendingAction {
    /** Install module(s) from URI — triggered by DownloadService notification or ZIP file open. */
    data class InstallModule(
        val uri: Uri,
        val displayName: String,
        val requiresConfirmation: Boolean,
    ) : PendingAction {
        companion object {
            val InstallModuleSaver = listSaver<InstallModule?, Any>(
                save = { module ->
                    if (module == null) {
                        emptyList()
                    } else {
                        listOf(
                            module.uri,
                            module.displayName,
                            module.requiresConfirmation
                        )
                    }
                },
                restore = { list ->
                    if (list.isEmpty()) {
                        null
                    } else {
                        InstallModule(
                            uri = list[0] as Uri,
                            displayName = list[1] as String,
                            requiresConfirmation = list[2] as Boolean
                        )
                    }
                }
            )
        }
    }

    /** Execute a module's action script — triggered by shortcut or deep link. */
    data class ExecuteAction(val moduleId: String) : PendingAction

    /** Open a module's WebUI — triggered by shortcut. */
    data class OpenWebUI(val moduleId: String) : PendingAction

    /** Import a theme package (.fpt) opened from another app or file manager. */
    data class ImportTheme(val uri: Uri) : PendingAction

    /** Open any file from another app — reveal it in the file manager. */
    data class RevealFile(val uri: Uri, val displayName: String) : PendingAction

    /** Launched by another app to pick a file for upload. */
    data object StartPick : PendingAction
}

private sealed interface KsuDeepLink {
    data class Action(val moduleId: String) : KsuDeepLink
    data class WebUi(val moduleId: String) : KsuDeepLink
}

private fun buildInternalWebUiUri(moduleId: String): Uri {
    return Uri.Builder()
        .scheme(SCHEME_KSU)
        .authority(HOST_WEBUI)
        .appendQueryParameter(PARAM_ID, moduleId)
        .build()
}

fun getDisplayName(uri: Uri): String {
    return uri.getFileName(ksuApp) ?: uri.lastPathSegment ?: "Unknown"
}

/** Prefer intent.data, then EXTRA_STREAM (ACTION_SEND), then the first content/file Uri in ClipData. */
@Suppress("DEPRECATION")
private fun firstFileUri(intent: Intent): Uri? {
    intent.data?.let { uri ->
        if (uri.scheme == "content" || uri.scheme == "file") return uri
    }
    if (intent.action == Intent.ACTION_SEND) {
        val streamUri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        } else {
            intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
        }
        if (streamUri != null && (streamUri.scheme == "content" || streamUri.scheme == "file")) {
            return streamUri
        }
    }
    intent.clipData?.let { clip ->
        for (index in 0 until clip.itemCount) {
            val uri = clip.getItemAt(index).uri ?: continue
            if (uri.scheme == "content" || uri.scheme == "file") return uri
        }
    }
    return null
}

private fun isThemePackage(uri: Uri, displayName: String = getDisplayName(uri)): Boolean =
    displayName.endsWith(EXTENSION_THEME_PACKAGE, ignoreCase = true) ||
        (uri.lastPathSegment?.endsWith(EXTENSION_THEME_PACKAGE, ignoreCase = true) == true) ||
        (uri.path?.endsWith(EXTENSION_THEME_PACKAGE, ignoreCase = true) == true)

/**
 * Resolve an intent snapshot into a [PendingAction].
 * Returns null if the intent carries no recognized action.
 */
private fun resolveIntent(intent: Intent): PendingAction? {
    // Upload picker launched by another app (classic, SAF, and legacy PICK).
    if (intent.action == Intent.ACTION_GET_CONTENT ||
        intent.action == Intent.ACTION_OPEN_DOCUMENT ||
        intent.action == Intent.ACTION_PICK
    ) {
        return PendingAction.StartPick
    }

    // DownloadService notification: install module
    if (intent.action == DownloadService.ACTION_INSTALL_MODULE) {
        val token = intent.getStringExtra(DownloadService.EXTRA_TOKEN)?.takeIf { it.isNotBlank() } ?: return null
        if (token != SettingsRepositoryImpl().intentToken) return null
        val uriString = intent.getStringExtra(DownloadService.EXTRA_MODULE_URI)
            ?: return null
        val uri = uriString.toUri()
        return PendingAction.InstallModule(
            uri = uri,
            displayName = getDisplayName(uri),
            requiresConfirmation = false,
        )
    }

    // External files ("Open with" / share): route .fpt theme packages directly to the
    // theme import flow before falling through to the generic file-manager reveal path.
    if (intent.action == Intent.ACTION_VIEW ||
        intent.action == Intent.ACTION_INSTALL_PACKAGE ||
        intent.action == Intent.ACTION_SEND
    ) {
        firstFileUri(intent)?.let { uri ->
            val displayName = getDisplayName(uri)
            if (isThemePackage(uri, displayName)) {
                return PendingAction.ImportTheme(uri)
            }
            return PendingAction.RevealFile(uri = uri, displayName = displayName)
        }
    }

    // Check deep links
    return when (val deepLink = parseValidatedDeepLink(intent.data)) {
        is KsuDeepLink.Action -> PendingAction.ExecuteAction(deepLink.moduleId)
        is KsuDeepLink.WebUi -> PendingAction.OpenWebUI(deepLink.moduleId)
        null -> null
    }
}

private fun parseValidatedDeepLink(uri: Uri?): KsuDeepLink? {
    if (uri?.scheme != SCHEME_KSU) return null

    val moduleId = uri.getQueryParameter(PARAM_ID)?.takeIf { it.isNotBlank() } ?: return null
    val token = uri.getQueryParameter(PARAM_TOKEN)?.takeIf { it.isNotBlank() } ?: return null
    if (token != SettingsRepositoryImpl().intentToken) return null

    return when (uri.host) {
        HOST_ACTION -> KsuDeepLink.Action(moduleId)
        HOST_WEBUI -> KsuDeepLink.WebUi(moduleId)
        else -> null
    }
}

@SuppressLint("StringFormatInvalid")
@Composable
fun IntentDispatcher(
    intentChannel: ReceiveChannel<Intent>,
    onThemeFile: ((Uri) -> Unit)? = null,
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val navigator = LocalNavigator.current
    val isSafeMode = Natives.isSafeMode
    val isManager = Natives.isManager
    val scope = rememberCoroutineScope()
    val activityViewModel = com.vorthas.yusu.ui.LocalActivityViewModel.current
    val settingsRepo = remember { SettingsRepositoryImpl() }
    val pickResult = LocalPickResult.current

    // A one-shot script ZIP opens the run page, which also offers installing it as a module.
    val openModuleZip: (Uri) -> Unit = { uri ->
        scope.launch {
            val script = ScriptRepository.peekOneshot(uri)
            if (script != null) {
                navigator.push(Route.ScriptRun(ScriptRunArg(uri, offerInstall = true, displayName = script.name)))
            } else {
                navigator.push(Route.Flash(FlashIt.FlashModules(listOf(uri))))
            }
        }
    }

    CollectIntentChannel(intentChannel) { intent ->
        if (!isManager) return@CollectIntentChannel
        val action = resolveIntent(intent) ?: return@CollectIntentChannel

        // Defense in depth: the manifest alias is disabled by default, but an
        // explicit intent can still reach MainActivity. Never expose a disabled feature.
        if (action is PendingAction.StartPick || action is PendingAction.RevealFile) {
            if (!settingsRepo.enableFileManager) {
                if (action is PendingAction.StartPick) pickResult(null)
                return@CollectIntentChannel
            }
        }

        when (action) {
            is PendingAction.InstallModule -> {
                if (isSafeMode) {
                    Toast.makeText(
                        context,
                        resources.getString(R.string.safe_mode_module_disabled),
                        Toast.LENGTH_SHORT
                    ).show()
                    return@CollectIntentChannel
                }
                openModuleZip(action.uri)
            }

            is PendingAction.StartPick -> {
                activityViewModel.startPick()
            }

            is PendingAction.ExecuteAction -> {
                navigator.push(Route.ExecuteModuleAction(action.moduleId, fromShortcut = true))
            }

            is PendingAction.RevealFile -> {
                // Resolve the Uri to a real path off the main thread, then return to
                // the main screen (which has the bottom bar) on the file-manager tab
                // and let it reveal the file. Push a bare Route.FileManager would
                // lose the bottom navigation and confuse users.
                scope.launch(Dispatchers.IO) {
                    val path = com.vorthas.yusu.ui.util.UriPathResolver.resolve(action.uri, action.displayName)
                    withContext(Dispatchers.Main) {
                        if (path == null) {
                            Toast.makeText(context, R.string.open_failed, Toast.LENGTH_SHORT).show()
                            return@withContext
                        }
                        activityViewModel.requestReveal(path)
                        if (navigator.backStack.any { it is Route.Main }) {
                            navigator.popUntil { it is Route.Main }
                        } else {
                            navigator.replaceAll(listOf(Route.Main))
                        }
                    }
                }
            }

            is PendingAction.OpenWebUI -> {
                val webIntent = Intent(context, WebUIActivity::class.java)
                    .setData(buildInternalWebUiUri(action.moduleId))
                context.startActivity(webIntent)
            }

            is PendingAction.ImportTheme -> {
                onThemeFile?.invoke(action.uri)
            }
        }
    }
}

/**
 * Receive intents inside a [LaunchedEffect] tied to the channel identity.
 * Each emitted intent is processed exactly once; no activity.intent mutation needed.
 */
@Composable
private fun CollectIntentChannel(intentChannel: ReceiveChannel<Intent>, onIntent: suspend (Intent) -> Unit) {
    LaunchedEffect(intentChannel) {
        for (intent in intentChannel) {
            onIntent(intent)
        }
    }
}
