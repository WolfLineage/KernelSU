/*
 * Ported and adapted from LyraVoid/FinaSU and LyraVoid/FolkPatch (GPL-3.0).
 */
package com.vorthas.yusu.data.themestore

/** Host whose plain-HTTP assets the store reports; only this one is safe to upgrade to HTTPS. */
private const val STORE_HTTP_HOST = "folk.mysqil.com"

/**
 * The store index advertises previews (and occasionally downloads) over plain HTTP, which Android
 * blocks for every host except localhost, so Coil fails to load them. Rewrite our own store's HTTP
 * links to HTTPS; leave other hosts untouched rather than silently changing third-party URLs.
 */
fun normalizeStoreUrl(url: String): String {
    val trimmed = url.trim()
    if (!trimmed.startsWith("http://", ignoreCase = true)) return trimmed
    val authority = trimmed.substring(7).substringBefore('/').substringBefore('?').substringBefore('#')
    val host = authority.substringAfter('@').substringBefore(':')
    if (host.equals(STORE_HTTP_HOST, ignoreCase = true) ||
        host.endsWith(".$STORE_HTTP_HOST", ignoreCase = true)
    ) {
        return "https://" + trimmed.substring(7)
    }
    return trimmed
}

/** Returns true only for HTTP(S) URLs with a non-empty host authority. */
fun isSafeStoreUrl(url: String): Boolean {
    val trimmed = url.trim()
    val schemeLength = when {
        trimmed.startsWith("https://", ignoreCase = true) -> 8
        trimmed.startsWith("http://", ignoreCase = true) -> 7
        else -> return false
    }
    val authority = trimmed.substring(schemeLength)
        .substringBefore('/')
        .substringBefore('?')
        .substringBefore('#')
    val host = authority.substringAfter('@').substringBefore(':')
    return host.isNotBlank()
}

/** A theme as advertised by the online store. */
data class RemoteTheme(
    val id: String,
    val name: String,
    val author: String,
    val description: String,
    val version: String,
    val previewUrl: String,
    val downloadUrl: String,
    val type: String,
    val source: String,
    val downloadMirrors: List<String> = emptyList(),
    val downloadSha256: String = "",
)

/** A theme already on disk, plus its live download state. */
data class LocalTheme(
    val id: String,
    val name: String,
    val author: String,
    val description: String,
    val version: String,
    val previewUrl: String,
    val downloadUrl: String,
    val type: String,
    val source: String,
    val localPath: String,
    val previewImagePath: String,
    val downloadProgress: Float = 1f,
    val isDownloading: Boolean = false,
    val downloadStatus: DownloadStatus = DownloadStatus.COMPLETED,
)

data class DownloadProgress(
    val themeId: String,
    val fileProgress: Float,
    val imageProgress: Float,
    val overallProgress: Float,
    val status: DownloadStatus,
    val errorMessage: String? = null,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = -1L,
    val speedBytesPerSec: Long = 0L,
    val activeHost: String = "",
)

enum class DownloadStatus {
    PENDING,
    DOWNLOADING,
    PAUSED,
    COMPLETED,
    FAILED,
    RETRYING,
}
