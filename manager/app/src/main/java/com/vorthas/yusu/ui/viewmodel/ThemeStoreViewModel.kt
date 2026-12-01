/*
 * Ported and adapted from LyraVoid/FinaSU and LyraVoid/FolkPatch (GPL-3.0).
 */
package com.vorthas.yusu.ui.viewmodel

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.vorthas.yusu.data.repository.SettingsRepositoryImpl
import com.vorthas.yusu.data.themestore.DownloadProgress
import com.vorthas.yusu.data.themestore.DownloadStatus
import com.vorthas.yusu.data.themestore.LocalTheme
import com.vorthas.yusu.data.themestore.RemoteTheme
import com.vorthas.yusu.data.themestore.ThemeDownloader
import com.vorthas.yusu.data.themestore.ThemeStoreHttp
import com.vorthas.yusu.data.themestore.ThemeStoreMode
import com.vorthas.yusu.data.themestore.normalizeStoreUrl
import com.vorthas.yusu.ksuApp
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * Backs the online theme store and the local "my themes" list.
 *
 * Remote themes are listed from the public FolkPatch-compatible index at [themeStoreUrl] (defaulting
 * to [ThemeStoreHttp.DEFAULT_THEMES_URL]). A downloaded `.fpt` package lands in
 * `filesDir/themes/<author>/<name>/` and uses the shared theme confirmation flow. Downloads are
 * delegated to [ThemeDownloader], which exposes progress as a [StateFlow].
 */
class ThemeStoreViewModel : ViewModel() {

    private val context: Context = ksuApp
    private val settingsRepository = SettingsRepositoryImpl()
    private val themeDownloader = ThemeDownloader(
        context = context,
        githubProxyProvider = { settingsRepository.themeGithubProxy },
    )
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /**
     * How a theme reaches the user: downloaded in the app ([ThemeStoreMode.BUILTIN]), or handed to
     * the browser ([ThemeStoreMode.COMPAT]) for devices where the in-app download or import trips
     * over. [ThemeStoreMode.UNSET] means the user has not chosen yet and the screen shows its
     * onboarding.
     */
    var themeStoreMode by mutableStateOf(settingsRepository.themeStoreMode)
        private set

    var themeStoreUrl by mutableStateOf(settingsRepository.themeStoreUrl)
        private set

    var themeGithubProxy by mutableStateOf(settingsRepository.themeGithubProxy)
        private set

    val isCompatMode: Boolean
        get() = ThemeStoreMode.isCompat(themeStoreMode)

    /** Re-reads the persisted mode and URL, because the store can be revisited after settings change. */
    fun syncThemeStoreMode() {
        themeStoreMode = settingsRepository.themeStoreMode
        themeStoreUrl = settingsRepository.themeStoreUrl
        themeGithubProxy = settingsRepository.themeGithubProxy
    }

    fun updateThemeStoreMode(mode: String) {
        settingsRepository.themeStoreMode = mode
        themeStoreMode = mode
    }

    fun updateThemeStoreUrl(url: String) {
        val resolved = url.trim().ifEmpty { ThemeStoreHttp.DEFAULT_THEMES_URL }
        settingsRepository.themeStoreUrl = resolved
        themeStoreUrl = settingsRepository.themeStoreUrl
        fetchThemes()
    }

    fun updateThemeGithubProxy(prefix: String) {
        settingsRepository.themeGithubProxy = prefix.trim()
        themeGithubProxy = settingsRepository.themeGithubProxy
    }

    private var allThemes: List<RemoteTheme> = emptyList()

    var themes by mutableStateOf<List<RemoteTheme>>(emptyList())
        private set
    var searchQuery by mutableStateOf("")
        private set
    var filterAuthor by mutableStateOf("")
        private set
    var filterSource by mutableStateOf(SOURCE_ALL)
        private set
    var filterTypePhone by mutableStateOf(true)
        private set
    var filterTypeTablet by mutableStateOf(true)
        private set
    var localThemes by mutableStateOf<List<LocalTheme>>(emptyList())
        private set
    var localSearchQuery by mutableStateOf("")
        private set
    var isRefreshing by mutableStateOf(false)
        private set
    var isRefreshingLocal by mutableStateOf(false)
        private set
    var errorMessage by mutableStateOf<String?>(null)
        private set

    private val downloadJobs = mutableMapOf<String, Job>()

    val downloadProgress: StateFlow<Map<String, DownloadProgress>> = themeDownloader.downloadProgress

    val filteredLocalThemes: List<LocalTheme>
        get() = if (localSearchQuery.isBlank()) {
            localThemes
        } else {
            localThemes.filter { it.matches(localSearchQuery) }
        }

    init {
        // The local library lives on disk, so load it first and let the network refresh follow.
        loadLocalThemes()
        fetchThemes()
    }

    fun refresh() {
        fetchThemes()
    }

    fun fetchThemes() {
        // Always rescan the local library so "my themes" works offline / after a failed refresh.
        loadLocalThemes()
        val url = settingsRepository.themeStoreUrl.ifBlank { ThemeStoreHttp.DEFAULT_THEMES_URL }
        themeStoreUrl = url
        viewModelScope.launch {
            isRefreshing = true
            errorMessage = null
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val body = ThemeStoreHttp.fetchIndexJson(url).getOrThrow()
                    ThemeStoreHttp.parseThemesIndex(body)
                }
            }
            result.onSuccess { remote ->
                allThemes = remote
                applyFilters()
            }.onFailure { error ->
                errorMessage = error.message ?: error::class.java.simpleName
            }
            isRefreshing = false
        }
    }

    fun onSearchQueryChange(query: String) {
        searchQuery = query
        applyFilters()
    }

    fun updateFilters(
        author: String = filterAuthor,
        source: String = filterSource,
        phone: Boolean = filterTypePhone,
        tablet: Boolean = filterTypeTablet,
    ) {
        filterAuthor = author
        filterSource = source
        filterTypePhone = phone
        filterTypeTablet = tablet
        applyFilters()
    }

    fun onLocalSearchQueryChange(query: String) {
        localSearchQuery = query
    }

    fun startDownload(theme: RemoteTheme) {
        val id = theme.id
        if (downloadJobs.containsKey(id) || isThemeDownloaded(id)) return
        downloadJobs[id] = viewModelScope.launch {
            try {
                themeDownloader.downloadTheme(theme).collect { progress ->
                    when (progress.status) {
                        DownloadStatus.COMPLETED -> addLocalTheme(theme)
                        DownloadStatus.FAILED, DownloadStatus.PAUSED -> Unit
                        else -> Unit
                    }
                }
            } finally {
                downloadJobs.remove(id)
            }
        }
    }

    fun cancelDownload(id: String) {
        downloadJobs.remove(id)?.cancel()
        viewModelScope.launch { themeDownloader.cancelDownload(id) }
    }

    fun pauseDownload(id: String) {
        themeDownloader.pauseDownload(id)
    }

    fun getDownloadProgress(id: String): DownloadProgress? = themeDownloader.getProgress(id)

    fun isThemeDownloaded(id: String): Boolean = localThemes.any { it.id == id }

    fun isThemeDownloading(id: String): Boolean = downloadJobs.containsKey(id)

    fun deleteTheme(localTheme: LocalTheme) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                val file = File(localTheme.localPath)
                val directory = file.parentFile
                file.delete()
                if (directory != null) {
                    directory.listFiles()?.forEach { it.delete() }
                    directory.delete()
                }
            }
            localThemes = localThemes.filterNot { it.id == localTheme.id }
            saveDownloadedThemes()
        }
    }

    private fun applyFilters() {
        val query = searchQuery.trim()
        themes = allThemes.filter { theme ->
            val matchesQuery = query.isEmpty() ||
                theme.name.contains(query, ignoreCase = true) ||
                theme.author.contains(query, ignoreCase = true) ||
                theme.description.contains(query, ignoreCase = true)
            val matchesAuthor = filterAuthor.isBlank() ||
                theme.author.contains(filterAuthor, ignoreCase = true)
            val matchesSource = when (filterSource) {
                SOURCE_OFFICIAL -> theme.source.equals(SOURCE_OFFICIAL, ignoreCase = true)
                SOURCE_GITHUB -> theme.source.equals(SOURCE_GITHUB, ignoreCase = true)
                SOURCE_THIRD_PARTY -> theme.source.equals(SOURCE_THIRD_PARTY, ignoreCase = true)
                else -> true
            }
            val matchesType = (filterTypePhone && theme.type.equals(TYPE_PHONE, ignoreCase = true)) ||
                (filterTypeTablet && theme.type.equals(TYPE_TABLET, ignoreCase = true))
            matchesQuery && matchesAuthor && matchesSource && matchesType
        }
    }

    fun loadLocalThemes() {
        viewModelScope.launch {
            isRefreshingLocal = true
            try {
                val scanned = withContext(Dispatchers.IO) { scanLocalThemes() }
                localThemes = scanned
                saveDownloadedThemes()
            } finally {
                isRefreshingLocal = false
            }
        }
    }

    private fun scanLocalThemes(): List<LocalTheme> {
        val themesDir = themeDownloader.getThemesDir()
        if (!themesDir.exists()) return emptyList()
        val result = mutableListOf<LocalTheme>()
        themesDir.listFiles()?.forEach { authorDir ->
            if (!authorDir.isDirectory) return@forEach
            authorDir.listFiles()?.forEach { themeDir ->
                if (!themeDir.isDirectory) return@forEach
                val themeFile = themeDir.listFiles()
                    ?.firstOrNull { it.isFile && it.name.endsWith(".fpt") }
                    ?: return@forEach
                val previewFile = File(themeDir, PREVIEW_FILE_NAME)
                result += readLocalTheme(
                    themeFile = themeFile,
                    previewFile = previewFile.takeIf { it.exists() },
                    author = authorDir.name,
                )
            }
        }
        return result.distinctBy { it.id }
    }

    private fun readLocalTheme(themeFile: File, previewFile: File?, author: String): LocalTheme {
        val name = themeFile.nameWithoutExtension
        val metaFile = File(themeFile.parentFile, META_FILE_NAME)
        if (metaFile.exists()) {
            runCatching {
                val json = JSONObject(metaFile.readText())
                return LocalTheme(
                    id = json.optString("id", "${author}_$name"),
                    name = json.optString("name", name),
                    author = json.optString("author", author),
                    description = json.optString("description", ""),
                    version = json.optString("version", "unknown"),
                    previewUrl = normalizeStoreUrl(json.optString("previewUrl", "")),
                    downloadUrl = normalizeStoreUrl(json.optString("downloadUrl", "")),
                    type = json.optString("type", TYPE_PHONE),
                    source = json.optString("source", SOURCE_THIRD_PARTY),
                    localPath = themeFile.absolutePath,
                    previewImagePath = previewFile?.absolutePath ?: "",
                )
            }
        }
        return LocalTheme(
            id = "${author}_$name",
            name = name,
            author = author,
            description = "",
            version = "unknown",
            previewUrl = "",
            downloadUrl = "",
            type = TYPE_PHONE,
            source = SOURCE_THIRD_PARTY,
            localPath = themeFile.absolutePath,
            previewImagePath = previewFile?.absolutePath ?: "",
        )
    }

    private fun addLocalTheme(remoteTheme: RemoteTheme) {
        val file = themeDownloader.getThemeFilePath(remoteTheme.author, remoteTheme.name)
        val preview = themeDownloader.getPreviewImagePath(remoteTheme.author, remoteTheme.name)
        val local = LocalTheme(
            id = remoteTheme.id,
            name = remoteTheme.name,
            author = remoteTheme.author,
            description = remoteTheme.description,
            version = remoteTheme.version,
            previewUrl = remoteTheme.previewUrl,
            downloadUrl = remoteTheme.downloadUrl,
            type = remoteTheme.type,
            source = remoteTheme.source,
            localPath = file.absolutePath,
            previewImagePath = if (preview.exists()) preview.absolutePath else "",
        )
        localThemes = localThemes.filterNot { it.id == local.id } + local
        saveDownloadedThemes()
    }

    private fun saveDownloadedThemes() {
        prefs.edit()
            .putStringSet(KEY_DOWNLOADED_THEMES, localThemes.map { it.id }.toSet())
            .apply()
    }

    private fun LocalTheme.matches(query: String): Boolean =
        name.contains(query, ignoreCase = true) ||
            author.contains(query, ignoreCase = true) ||
            description.contains(query, ignoreCase = true)

    companion object {
        private const val PREFS_NAME = "theme_store"
        private const val KEY_DOWNLOADED_THEMES = "downloaded_themes"
        private const val PREVIEW_FILE_NAME = "Theme.webp"
        private const val META_FILE_NAME = "theme_meta.json"

        const val SOURCE_ALL = "all"
        const val SOURCE_OFFICIAL = "official"
        const val SOURCE_GITHUB = "github"
        const val SOURCE_THIRD_PARTY = "third_party"
        const val TYPE_PHONE = "phone"
        const val TYPE_TABLET = "tablet"
    }
}
