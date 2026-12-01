/*
 * Ported and adapted from LyraVoid/FinaSU and LyraVoid/FolkPatch (GPL-3.0).
 */
package com.vorthas.yusu.data.themestore

import android.content.Context
import com.vorthas.yusu.BuildConfig
import com.vorthas.yusu.ksuApp
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.update
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

/**
 * Downloads online themes into `filesDir/themes/<author>/<name>/`.
 *
 * The `.fpt` payload counts for 70% of the progress and the `Theme.webp` preview for the remaining
 * 30%; the preview failing is not fatal. Downloads support mirror failover (`downloadMirrors`),
 * optional SHA-256 verification (`downloadSha256`), pause/resume (HTTP `Range`), cancellation, and
 * `theme_meta.json` persistence for offline listing.
 */
class ThemeDownloader(
    private val context: Context,
    httpClient: OkHttpClient? = null,
) {

    private val client: OkHttpClient = httpClient ?: run {
        val baseBuilder = runCatching { ksuApp.okhttpClient.newBuilder() }
            .getOrElse { OkHttpClient.Builder() }
        baseBuilder
            .connectTimeout(DOWNLOAD_TIMEOUT_SEC, TimeUnit.SECONDS)
            .readTimeout(DOWNLOAD_TIMEOUT_SEC, TimeUnit.SECONDS)
            .build()
    }

    private val semaphore = Semaphore(MAX_CONCURRENT)

    private val downloadTasks = ConcurrentHashMap<String, DownloadTask>()

    private val _downloadProgress = MutableStateFlow<Map<String, DownloadProgress>>(emptyMap())
    val downloadProgress: StateFlow<Map<String, DownloadProgress>> = _downloadProgress.asStateFlow()

    fun getThemesDir(): File = File(context.filesDir, THEMES_DIR_NAME)

    fun getThemePath(author: String, name: String): File =
        File(getThemesDir(), "${sanitizeFilename(author)}/${sanitizeFilename(name)}")

    fun getThemeFilePath(author: String, name: String): File =
        File(getThemePath(author, name), "${sanitizeFilename(name)}.fpt")

    fun getPreviewImagePath(author: String, name: String): File =
        File(getThemePath(author, name), PREVIEW_FILE_NAME)

    fun isSafeDownloadUrl(url: String): Boolean = isSafeStoreUrl(url)

    fun getProgress(themeId: String): DownloadProgress? = _downloadProgress.value[themeId]

    fun pauseDownload(themeId: String) {
        downloadTasks[themeId]?.isPaused = true
    }

    suspend fun cancelDownload(themeId: String) {
        val task = downloadTasks.remove(themeId)
        // Signal first so the running writer stops at its next chunk, then drop the partial files.
        task?.isCancelled = true
        if (task != null) {
            val dir = getThemePath(task.theme.author, task.theme.name)
            if (dir.exists()) dir.deleteRecursively()
        }
        _downloadProgress.update { it - themeId }
    }

    fun downloadTheme(theme: RemoteTheme): Flow<DownloadProgress> = flow {
        val themeId = theme.id
        val existing = downloadTasks[themeId]
        if (existing != null && !existing.isPaused) {
            emit(DownloadProgress(themeId, 0f, 0f, 0f, DownloadStatus.PENDING, "Already downloading"))
            return@flow
        }

        semaphore.acquire()
        try {
            val candidates = buildCandidateDownloadUrls(theme)
            if (candidates.isEmpty()) {
                emit(DownloadProgress(themeId, 0f, 0f, 0f, DownloadStatus.FAILED, "Invalid download URL"))
                return@flow
            }

            val task = existing ?: DownloadTask(theme).also { downloadTasks[themeId] = it }
            task.isPaused = false

            updateProgress(themeId, 0f, 0f, 0f, DownloadStatus.DOWNLOADING)
            emit(_downloadProgress.value.getValue(themeId))

            val targetFile = getThemeFilePath(theme.author, theme.name)
            val expectedSha256 = normalizeSha256(theme.downloadSha256)
            var themeResult = DownloadFileResult(false, "Download failed")

            for ((index, candidateUrl) in candidates.withIndex()) {
                if (index > 0) {
                    updateProgress(themeId, 0f, 0f, 0f, DownloadStatus.RETRYING)
                    emit(_downloadProgress.value.getValue(themeId))
                }
                themeResult = downloadFileWithRetry(
                    url = candidateUrl,
                    file = targetFile,
                    taskId = themeId,
                    isThemeFile = true,
                    expectedSha256 = expectedSha256,
                ) { progress ->
                    updateProgress(themeId, progress * 0.7f, 0f, progress * 0.7f, DownloadStatus.DOWNLOADING)
                }
                if (themeResult.success || themeResult.paused || themeResult.cancelled) {
                    break
                }
            }

            if (themeResult.paused) {
                updateProgress(themeId, 0f, 0f, 0f, DownloadStatus.PAUSED)
                emit(_downloadProgress.value.getValue(themeId))
                return@flow
            }
            if (!themeResult.success) {
                updateProgress(themeId, 0f, 0f, 0f, DownloadStatus.FAILED, themeResult.error)
                emit(_downloadProgress.value.getValue(themeId))
                // Drop the task so a later retry starts clean instead of reporting "already downloading".
                downloadTasks.remove(themeId)
                return@flow
            }

            val previewUrl = normalizeStoreUrl(theme.previewUrl)
            if (previewUrl.isNotBlank() && isSafeDownloadUrl(previewUrl)) {
                val previewResult = downloadFileWithRetry(
                    url = previewUrl,
                    file = getPreviewImagePath(theme.author, theme.name),
                    taskId = themeId,
                    isThemeFile = false,
                    expectedSha256 = null,
                ) { progress ->
                    updateProgress(themeId, 1f, progress, 0.7f + progress * 0.3f, DownloadStatus.DOWNLOADING)
                }
                if (previewResult.paused) {
                    updateProgress(themeId, 1f, 0f, 0.7f, DownloadStatus.PAUSED)
                    emit(_downloadProgress.value.getValue(themeId))
                    return@flow
                }
                // A failed preview is not fatal; the theme file is what matters.
            }

            saveThemeMetadata(theme)
            updateProgress(themeId, 1f, 1f, 1f, DownloadStatus.COMPLETED)
            emit(_downloadProgress.value.getValue(themeId))
            downloadTasks.remove(themeId)
        } catch (e: Exception) {
            updateProgress(theme.id, 0f, 0f, 0f, DownloadStatus.FAILED, describeException(e))
            emit(_downloadProgress.value.getValue(theme.id))
            downloadTasks.remove(theme.id)
        } finally {
            semaphore.release()
        }
    }.flowOn(Dispatchers.IO)

    private suspend fun downloadFileWithRetry(
        url: String,
        file: File,
        taskId: String,
        isThemeFile: Boolean,
        expectedSha256: String?,
        onProgress: (Float) -> Unit,
    ): DownloadFileResult {
        if (url.isBlank()) return DownloadFileResult(false, "Empty url")
        // Download to a temp sibling first: a killed process then leaves a `.tmp` that the local
        // scanner ignores, instead of a half-written `.fpt` that looks installed.
        val temp = File(file.parentFile, file.name + TEMP_SUFFIX)
        var lastError: String? = null
        var attempt = 0
        while (attempt < MAX_RETRIES) {
            try {
                val expected = downloadOnce(url, temp, taskId, onProgress)
                try {
                    validateDownloadedFile(temp, isThemeFile, expected)
                    if (isThemeFile && expectedSha256 != null) {
                        val actual = computeSha256(temp)
                        if (actual != expectedSha256) {
                            throw Sha256MismatchException(
                                "SHA-256 mismatch: expected $expectedSha256, got $actual",
                            )
                        }
                    }
                } catch (e: Exception) {
                    temp.delete()
                    if (isThemeFile && file.exists()) file.delete()
                    throw e
                }
                commitDownload(temp, file)
                return DownloadFileResult(true)
            } catch (e: DownloadPausedException) {
                // Keep the temp file so a resume can continue from its length.
                return DownloadFileResult(false, paused = true)
            } catch (e: Sha256MismatchException) {
                // Fail fast on hash mismatch so downloadTheme can immediately try the next mirror.
                temp.delete()
                if (isThemeFile && file.exists()) file.delete()
                return DownloadFileResult(false, error = describeException(e))
            } catch (e: Exception) {
                lastError = describeException(e)
                attempt++
                if (downloadTasks[taskId]?.isCancelled == true) {
                    temp.delete()
                    return DownloadFileResult(false, "Download cancelled", cancelled = true)
                }
                if (attempt < MAX_RETRIES) {
                    delay(RETRY_DELAY_MS)
                }
            }
        }
        temp.delete()
        return DownloadFileResult(false, lastError)
    }

    private fun commitDownload(temp: File, target: File) {
        ensureDirectory(target.parentFile ?: throw IOException("No parent directory for $target"))
        if (target.exists()) target.delete()
        if (temp.renameTo(target)) return
        temp.copyTo(target, overwrite = true)
        temp.delete()
    }

    private fun downloadOnce(
        url: String,
        file: File,
        taskId: String,
        onProgress: (Float) -> Unit,
    ): Long {
        ensureDirectory(file.parentFile ?: throw IOException("No parent directory for $file"))
        if (file.isDirectory) file.deleteRecursively()

        val downloadedBytes = file.length()
        val requestBuilder = Request.Builder()
            .url(url)
            .header("User-Agent", "YuSU/${BuildConfig.VERSION_CODE}")
        if (downloadedBytes > 0) {
            requestBuilder.header("Range", "bytes=$downloadedBytes-")
        }

        client.newCall(requestBuilder.build()).execute().use { response ->
            if (response.code == 416 && downloadedBytes > 0) {
                file.delete()
            }
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}")

            val resume = response.code == 206 && downloadedBytes > 0
            val contentLength = response.body.contentLength()
            val total = if (contentLength > 0) {
                if (resume) downloadedBytes + contentLength else contentLength
            } else {
                -1L
            }

            FileOutputStream(file, resume).use { output ->
                response.body.byteStream().use { input ->
                    val buffer = ByteArray(BUFFER_SIZE)
                    var written = if (resume) downloadedBytes else 0L
                    while (true) {
                        if (downloadTasks[taskId]?.isCancelled == true) throw IOException("Download cancelled")
                        if (downloadTasks[taskId]?.isPaused == true) throw DownloadPausedException()
                        val read = input.read(buffer)
                        if (read == -1) break
                        output.write(buffer, 0, read)
                        written += read
                        val progress =
                            if (total > 0) written.toFloat() / total else estimateUnknownProgress(written)
                        onProgress(progress.coerceIn(0f, 1f))
                    }
                }
            }
            return total
        }
    }

    private fun estimateUnknownProgress(downloaded: Long): Float =
        (1.0 - 1.0 / (1.0 + downloaded / 256.0 / 1024.0)).toFloat().coerceIn(0f, 0.99f)

    private fun updateProgress(
        themeId: String,
        fileProgress: Float,
        imageProgress: Float,
        overallProgress: Float,
        status: DownloadStatus,
        errorMessage: String? = null,
    ) {
        _downloadProgress.update { current ->
            current + (themeId to DownloadProgress(
                themeId, fileProgress, imageProgress, overallProgress, status, errorMessage,
            ))
        }
    }

    private fun saveThemeMetadata(theme: RemoteTheme) {
        val json = JSONObject().apply {
            put("id", theme.id)
            put("name", theme.name)
            put("author", theme.author)
            put("description", theme.description)
            put("version", theme.version)
            put("type", theme.type)
            put("source", theme.source)
            put("previewUrl", theme.previewUrl)
            put("downloadUrl", theme.downloadUrl)
            if (theme.downloadSha256.isNotBlank()) {
                put("downloadSha256", theme.downloadSha256)
            }
        }
        val metaFile = File(getThemePath(theme.author, theme.name), META_FILE_NAME)
        ensureDirectory(metaFile.parentFile ?: return)
        metaFile.writeText(json.toString(2))
    }

    private fun ensureDirectory(dir: File) {
        if (dir.isDirectory) return
        if (dir.exists()) dir.delete()
        if (!dir.mkdirs() && !dir.isDirectory) {
            throw IOException("Cannot create directory: ${dir.absolutePath}")
        }
    }

    private fun describeException(e: Exception): String =
        e.message ?: e::class.simpleName ?: "Unknown error"

    private data class DownloadFileResult(
        val success: Boolean,
        val error: String? = null,
        val paused: Boolean = false,
        val cancelled: Boolean = false,
    )

    private class DownloadTask(val theme: RemoteTheme) {
        @Volatile var isCancelled = false
        @Volatile var isPaused = false
    }

    private class DownloadPausedException : IOException("Download paused")

    private class Sha256MismatchException(message: String) : IOException(message)

    private companion object {
        const val THEMES_DIR_NAME = "themes"
        const val META_FILE_NAME = "theme_meta.json"
        const val PREVIEW_FILE_NAME = "Theme.webp"
        const val DOWNLOAD_TIMEOUT_SEC = 300L
        const val BUFFER_SIZE = 8192
        const val MAX_RETRIES = 3
        const val RETRY_DELAY_MS = 2000L
        const val MAX_CONCURRENT = 3
        const val TEMP_SUFFIX = ".tmp"
    }
}

internal fun sanitizeFilename(name: String): String {
    val cleaned = name
        .replace(Regex("""[<>:"/\\|?*\u0000-\u001f]"""), "_")
        .trim()
        .trim('.')
    return cleaned.ifBlank { "unnamed" }
}

internal fun buildCandidateDownloadUrls(theme: RemoteTheme): List<String> =
    buildCandidateDownloadUrls(theme.downloadUrl, theme.downloadMirrors)

internal fun buildCandidateDownloadUrls(
    primaryUrl: String,
    mirrors: List<String>,
): List<String> {
    val result = LinkedHashSet<String>()
    for (raw in listOf(primaryUrl) + mirrors) {
        val normalized = normalizeStoreUrl(raw)
        if (normalized.isNotBlank() && isSafeStoreUrl(normalized)) {
            result += normalized
        }
    }
    return result.toList()
}

internal fun normalizeSha256(raw: String?): String? {
    val cleaned = raw?.trim()?.lowercase() ?: return null
    if (cleaned.length != 64) return null
    if (!cleaned.all { it in '0'..'9' || it in 'a'..'f' }) return null
    return cleaned
}

internal fun computeSha256(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val buffer = ByteArray(8192)
        while (true) {
            val read = input.read(buffer)
            if (read == -1) break
            digest.update(buffer, 0, read)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

internal fun verifySha256(file: File, expectedSha256: String): Boolean {
    val normalized = normalizeSha256(expectedSha256) ?: return false
    if (!file.isFile) return false
    return computeSha256(file) == normalized
}

internal fun validateDownloadedFile(file: File, isThemeFile: Boolean, expectedSize: Long) {
    val size = file.length()
    if (!file.isFile || size == 0L) throw IOException("Downloaded file is empty")
    if (expectedSize > 0 && size != expectedSize) throw IOException("Size mismatch")
    if (isThemeFile) {
        if (size < 32L) throw IOException("Theme file too small")
        // FPT starts with an unrestricted 16-byte IV, followed by AES-CBC ciphertext.
        // Only check framing here; import validates the decrypted ZIP and theme.json.
        if ((size - 16L) % 16L != 0L) throw IOException("Invalid theme file length")
    }
}
