/*
 * Ported and adapted from LyraVoid/FinaSU and LyraVoid/FolkPatch (GPL-3.0).
 */
package com.vorthas.yusu.data.themestore

import android.content.Context
import android.util.Log
import com.vorthas.yusu.BuildConfig
import com.vorthas.yusu.ksuApp
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

/**
 * Downloads online themes into `filesDir/themes/<author>/<name>/`.
 *
 * The `.fpt` payload counts for 70% of the progress and the `Theme.webp` preview for the remaining
 * 30%; the preview failing is not fatal. Downloads race non-throttled mirrors (GitHub accelerator
 * proxy + direct GitHub) with a 1-byte Range probe, use 4-thread parallel HTTP Range chunking when
 * supported, fall back to `folk.mysqil.com` last, verify optional SHA-256 (`downloadSha256`), and
 * support instant socket cancellation plus `theme_meta.json` persistence for offline listing.
 */
class ThemeDownloader(
    private val context: Context,
    httpClient: OkHttpClient? = null,
    private val githubProxyProvider: () -> String = { DEFAULT_GITHUB_PROXY },
) {

    private val client: OkHttpClient = httpClient ?: run {
        val baseBuilder = runCatching { ksuApp.okhttpClient.newBuilder() }
            .getOrElse { OkHttpClient.Builder() }
        baseBuilder
            // Large .fpt binaries must bypass the 10 MiB OkHttp response cache.
            .cache(null)
            .connectTimeout(CONNECT_TIMEOUT_SEC, TimeUnit.SECONDS)
            .readTimeout(READ_TIMEOUT_SEC, TimeUnit.SECONDS)
            .writeTimeout(READ_TIMEOUT_SEC, TimeUnit.SECONDS)
            .build()
    }

    private val probeClient: OkHttpClient = client.newBuilder()
        .connectTimeout(PROBE_TIMEOUT_SEC, TimeUnit.SECONDS)
        .readTimeout(PROBE_TIMEOUT_SEC, TimeUnit.SECONDS)
        .build()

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
        downloadTasks[themeId]?.let { task ->
            task.isPaused = true
            task.cancelActiveCall()
        }
    }

    suspend fun cancelDownload(themeId: String) {
        val task = downloadTasks.remove(themeId)
        // Signal and abort any in-flight OkHttp socket immediately so semaphore permits are freed.
        task?.isCancelled = true
        task?.cancelActiveCall()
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

        val candidates = buildCandidateDownloadUrls(theme, githubProxyProvider())
        if (candidates.isEmpty()) {
            updateProgress(themeId, 0f, 0f, 0f, DownloadStatus.FAILED, "Invalid download URL")
            emit(_downloadProgress.value.getValue(themeId))
            return@flow
        }

        val task = existing ?: DownloadTask(theme).also { downloadTasks[themeId] = it }
        task.isPaused = false
        task.isCancelled = false

        updateProgress(themeId, 0f, 0f, 0f, DownloadStatus.DOWNLOADING)
        emit(_downloadProgress.value.getValue(themeId))

        semaphore.withPermit {
            try {
                val targetFile = getThemeFilePath(theme.author, theme.name)
                val expectedSha256 = normalizeSha256(theme.downloadSha256)
                var themeResult = DownloadFileResult(false, "Download failed")

                // Race up to 4 non-folk candidates with a 64 KiB Range probe so the highest-throughput
                // live mirror wins (avoiding a low-latency but bandwidth-throttled host).
                val raceCandidates = candidates.filterNot(::isFolkUrl).take(4)
                val winner = if (raceCandidates.size >= 2) {
                    probeFastestMirror(raceCandidates, task)
                } else {
                    raceCandidates.firstOrNull()?.let { probeMirror(it, task) }
                }

                val orderedCandidates = buildList {
                    if (winner != null) add(winner.originalUrl)
                    for (c in candidates) {
                        if (c !in this) add(c)
                    }
                }

                // Rotate across mirrors each round so a slow/blocked host fails over quickly.
                outer@ for (round in 0 until MAX_ROUNDS) {
                    if (round > 0) {
                        delay(RETRY_DELAY_MS)
                    }
                    for ((index, candidateUrl) in orderedCandidates.withIndex()) {
                        if (task.isCancelled) {
                            themeResult = DownloadFileResult(false, "Download cancelled", cancelled = true)
                            break@outer
                        }
                        if (task.isPaused) {
                            themeResult = DownloadFileResult(false, paused = true)
                            break@outer
                        }
                        val host = extractUrlHost(candidateUrl)
                        if (round > 0 || index > 0) {
                            updateProgress(
                                themeId, 0f, 0f, 0f, DownloadStatus.RETRYING,
                                activeHost = host,
                            )
                            emit(_downloadProgress.value.getValue(themeId))
                        } else {
                            updateProgress(
                                themeId, 0f, 0f, 0f, DownloadStatus.DOWNLOADING,
                                totalBytes = winner?.totalBytes ?: -1L,
                                activeHost = host,
                            )
                        }

                        val probe = if (round == 0 && winner != null && winner.originalUrl == candidateUrl) {
                            winner
                        } else if (!isFolkUrl(candidateUrl)) {
                            probeMirror(candidateUrl, task)
                        } else {
                            null
                        }

                        themeResult = downloadSingleAttempt(
                            url = candidateUrl,
                            probe = probe,
                            file = targetFile,
                            task = task,
                            isThemeFile = true,
                            expectedSha256 = expectedSha256,
                        ) { progress, downloaded, total, speed ->
                            updateProgress(
                                themeId = themeId,
                                fileProgress = progress,
                                imageProgress = 0f,
                                overallProgress = progress * 0.7f,
                                status = DownloadStatus.DOWNLOADING,
                                downloadedBytes = downloaded,
                                totalBytes = total,
                                speedBytesPerSec = speed,
                                activeHost = host,
                            )
                        }
                        if (themeResult.success || themeResult.paused || themeResult.cancelled) {
                            break@outer
                        }
                        Log.w(TAG, "Theme $themeId mirror failed ($candidateUrl): ${themeResult.error}")
                    }
                }

                if (themeResult.cancelled || task.isCancelled) {
                    downloadTasks.remove(themeId)
                    return@withPermit
                }
                if (themeResult.paused || task.isPaused) {
                    val prev = _downloadProgress.value[themeId]
                    updateProgress(
                        themeId,
                        prev?.fileProgress ?: 0f,
                        0f,
                        prev?.overallProgress ?: 0f,
                        DownloadStatus.PAUSED,
                        downloadedBytes = prev?.downloadedBytes ?: 0L,
                        totalBytes = prev?.totalBytes ?: -1L,
                        speedBytesPerSec = 0L,
                        activeHost = prev?.activeHost.orEmpty(),
                    )
                    emit(_downloadProgress.value.getValue(themeId))
                    return@withPermit
                }
                if (!themeResult.success) {
                    updateProgress(themeId, 0f, 0f, 0f, DownloadStatus.FAILED, themeResult.error)
                    emit(_downloadProgress.value.getValue(themeId))
                    downloadTasks.remove(themeId)
                    return@withPermit
                }

                val previewUrl = normalizeStoreUrl(theme.previewUrl)
                if (previewUrl.isNotBlank() && isSafeDownloadUrl(previewUrl)) {
                    val previewHost = extractUrlHost(previewUrl)
                    val previewResult = downloadFileWithRetry(
                        url = previewUrl,
                        file = getPreviewImagePath(theme.author, theme.name),
                        task = task,
                        isThemeFile = false,
                        expectedSha256 = null,
                    ) { progress, downloaded, total, speed ->
                        updateProgress(
                            themeId = themeId,
                            fileProgress = 1f,
                            imageProgress = progress,
                            overallProgress = 0.7f + progress * 0.3f,
                            status = DownloadStatus.DOWNLOADING,
                            downloadedBytes = downloaded,
                            totalBytes = total,
                            speedBytesPerSec = speed,
                            activeHost = previewHost,
                        )
                    }
                    if (previewResult.paused || task.isPaused) {
                        updateProgress(themeId, 1f, 0f, 0.7f, DownloadStatus.PAUSED)
                        emit(_downloadProgress.value.getValue(themeId))
                        return@withPermit
                    }
                    // A failed preview is not fatal; the theme file is what matters.
                }

                saveThemeMetadata(theme)
                val finalSize = targetFile.length()
                updateProgress(
                    themeId, 1f, 1f, 1f, DownloadStatus.COMPLETED,
                    downloadedBytes = finalSize,
                    totalBytes = finalSize,
                )
                emit(_downloadProgress.value.getValue(themeId))
                downloadTasks.remove(themeId)
            } catch (e: CancellationException) {
                task.cancelActiveCall()
                if (!task.isPaused) {
                    downloadTasks.remove(themeId)
                }
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Theme $themeId download error", e)
                updateProgress(theme.id, 0f, 0f, 0f, DownloadStatus.FAILED, describeException(e))
                emit(_downloadProgress.value.getValue(theme.id))
                downloadTasks.remove(theme.id)
            } finally {
                task.cancelActiveCall()
            }
        }
    }.flowOn(Dispatchers.IO)

    private suspend fun probeFastestMirror(
        urls: List<String>,
        task: DownloadTask,
    ): MirrorProbe? = coroutineScope {
        val channel = Channel<MirrorProbe?>(urls.size)
        val probeCalls = CopyOnWriteArrayList<Call>()
        val jobs = urls.map { url ->
            launch(Dispatchers.IO) {
                val res = probeMirror(url, task, probeCalls)
                channel.trySend(res)
            }
        }
        var winner: MirrorProbe? = null
        try {
            repeat(urls.size) {
                if (task.isCancelled || task.isPaused) return@coroutineScope null
                val result = channel.receive()
                if (result != null && winner == null) {
                    winner = result
                    probeCalls.forEach { it.cancel() }
                    jobs.forEach { it.cancel() }
                    return@coroutineScope winner
                }
            }
        } finally {
            probeCalls.forEach { it.cancel() }
            jobs.forEach { it.cancel() }
            channel.close()
        }
        winner
    }

    private fun probeMirror(
        url: String,
        task: DownloadTask,
        extraCalls: CopyOnWriteArrayList<Call>? = null,
    ): MirrorProbe? {
        if (task.isCancelled || task.isPaused) return null
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", "YuSU/${BuildConfig.VERSION_CODE}")
            .header("Range", "bytes=0-${PROBE_RANGE_BYTES - 1}")
            .build()
        val call = probeClient.newCall(request)
        task.registerCall(call)
        extraCalls?.add(call)
        return try {
            call.execute().use { response ->
                if (!response.isSuccessful) return null
                // Drain the 64 KiB probe body so throughput (not just 1-byte edge latency) picks the winner.
                val probeBuf = ByteArray(8192)
                var drained = 0L
                response.body.byteStream().use { input ->
                    while (drained < PROBE_RANGE_BYTES) {
                        if (task.isCancelled || task.isPaused) return null
                        val n = input.read(probeBuf)
                        if (n <= 0) break
                        drained += n
                    }
                }
                if (drained == 0L) return null
                val resolvedUrl = response.request.url.toString()
                val supportsRange = response.code == 206
                val total = if (supportsRange) {
                    parseContentRangeTotal(response.header("Content-Range"))
                } else {
                    response.body.contentLength()
                }
                MirrorProbe(
                    originalUrl = url,
                    resolvedUrl = resolvedUrl,
                    totalBytes = total,
                    supportsRange = supportsRange && total > 0L,
                )
            }
        } catch (_: Exception) {
            null
        } finally {
            task.unregisterCall(call)
            extraCalls?.remove(call)
        }
    }

    private suspend fun downloadFileWithRetry(
        url: String,
        file: File,
        task: DownloadTask,
        isThemeFile: Boolean,
        expectedSha256: String?,
        onProgress: (Float, Long, Long, Long) -> Unit,
    ): DownloadFileResult {
        var lastResult = DownloadFileResult(false, "Download failed")
        for (attempt in 0 until MAX_ROUNDS) {
            if (attempt > 0) delay(RETRY_DELAY_MS)
            lastResult = downloadSingleAttempt(url, null, file, task, isThemeFile, expectedSha256, onProgress)
            if (lastResult.success || lastResult.paused || lastResult.cancelled) {
                return lastResult
            }
        }
        return lastResult
    }

    private suspend fun downloadSingleAttempt(
        url: String,
        probe: MirrorProbe?,
        file: File,
        task: DownloadTask,
        isThemeFile: Boolean,
        expectedSha256: String?,
        onProgress: (Float, Long, Long, Long) -> Unit,
    ): DownloadFileResult {
        if (url.isBlank()) return DownloadFileResult(false, "Empty url")
        val temp = File(file.parentFile, file.name + TEMP_SUFFIX)
        return try {
            val useParallel = isThemeFile &&
                probe != null &&
                probe.supportsRange &&
                probe.totalBytes >= PARALLEL_MIN_BYTES &&
                !isFolkUrl(url) &&
                temp.length() == 0L

            val expected = if (useParallel) {
                try {
                    downloadParallelChunks(probe.resolvedUrl, probe.totalBytes, temp, task, onProgress)
                    probe.totalBytes
                } catch (e: DownloadPausedException) {
                    temp.delete()
                    throw e
                } catch (e: Exception) {
                    if (task.isPaused || task.isCancelled) {
                        temp.delete()
                        throw e
                    }
                    Log.w(TAG, "Parallel download fell back to single stream ($url): ${describeException(e)}")
                    temp.delete()
                    downloadOnce(probe.resolvedUrl, temp, task, onProgress)
                }
            } else {
                downloadOnce(probe?.resolvedUrl ?: url, temp, task, onProgress)
            }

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
            DownloadFileResult(true)
        } catch (_: DownloadPausedException) {
            DownloadFileResult(false, paused = true)
        } catch (e: Sha256MismatchException) {
            temp.delete()
            if (isThemeFile && file.exists()) file.delete()
            DownloadFileResult(false, error = describeException(e))
        } catch (e: Exception) {
            if (task.isPaused) return DownloadFileResult(false, paused = true)
            if (task.isCancelled) {
                temp.delete()
                return DownloadFileResult(false, "Download cancelled", cancelled = true)
            }
            if (temp.length() == 0L || isThemeFile) temp.delete()
            DownloadFileResult(false, describeException(e))
        }
    }

    private suspend fun downloadParallelChunks(
        resolvedUrl: String,
        totalBytes: Long,
        temp: File,
        task: DownloadTask,
        onProgress: (Float, Long, Long, Long) -> Unit,
    ) = coroutineScope {
        ensureDirectory(temp.parentFile ?: throw IOException("No parent directory for $temp"))
        if (temp.isDirectory) temp.deleteRecursively()
        RandomAccessFile(temp, "rw").use { it.setLength(totalBytes) }

        val ranges = splitIntoRanges(totalBytes, PARALLEL_CHUNKS)
        val written = AtomicLong(0L)
        val startedAt = System.nanoTime()
        val lastEmitAt = AtomicLong(0L)

        val jobs = ranges.map { (start, end) ->
            async(Dispatchers.IO) {
                val request = Request.Builder()
                    .url(resolvedUrl)
                    .header("User-Agent", "YuSU/${BuildConfig.VERSION_CODE}")
                    .header("Range", "bytes=$start-$end")
                    .build()
                val call = client.newCall(request)
                task.registerCall(call)
                try {
                    if (task.isCancelled) throw IOException("Download cancelled")
                    if (task.isPaused) throw DownloadPausedException()
                    call.execute().use { response ->
                        if (response.code != 206) throw IOException("Expected HTTP 206, got ${response.code}")
                        val expectedChunk = end - start + 1L
                        var chunkWritten = 0L
                        RandomAccessFile(temp, "rw").use { raf ->
                            raf.seek(start)
                            response.body.byteStream().use { input ->
                                val buffer = ByteArray(BUFFER_SIZE)
                                while (chunkWritten < expectedChunk) {
                                    if (task.isCancelled) throw IOException("Download cancelled")
                                    if (task.isPaused) throw DownloadPausedException()
                                    val toRead = minOf(buffer.size.toLong(), expectedChunk - chunkWritten).toInt()
                                    val read = input.read(buffer, 0, toRead)
                                    if (read == -1) break
                                    raf.write(buffer, 0, read)
                                    chunkWritten += read
                                    val totalDone = written.addAndGet(read.toLong())
                                    val now = System.nanoTime()
                                    val prev = lastEmitAt.get()
                                    if (totalDone >= totalBytes || (now - prev) >= PROGRESS_THROTTLE_NS) {
                                        if (lastEmitAt.compareAndSet(prev, now)) {
                                            val elapsedNs = (now - startedAt).coerceAtLeast(1L)
                                            val speed = (totalDone * 1_000_000_000L) / elapsedNs
                                            onProgress(
                                                (totalDone.toFloat() / totalBytes).coerceIn(0f, 1f),
                                                totalDone,
                                                totalBytes,
                                                speed,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                        if (chunkWritten != expectedChunk) {
                            throw IOException("Short chunk read: $chunkWritten/$expectedChunk")
                        }
                    }
                } finally {
                    task.unregisterCall(call)
                }
            }
        }
        try {
            jobs.awaitAll()
            val finalDone = written.get()
            if (finalDone != totalBytes) {
                throw IOException("Incomplete parallel download: $finalDone/$totalBytes")
            }
            val elapsedNs = (System.nanoTime() - startedAt).coerceAtLeast(1L)
            onProgress(1f, finalDone, totalBytes, (finalDone * 1_000_000_000L) / elapsedNs)
        } catch (e: Exception) {
            task.cancelActiveCall()
            jobs.forEach { it.cancel() }
            throw e
        }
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
        task: DownloadTask,
        onProgress: (Float, Long, Long, Long) -> Unit,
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

        val call = client.newCall(requestBuilder.build())
        task.registerCall(call)
        try {
            if (task.isCancelled) throw IOException("Download cancelled")
            if (task.isPaused) throw DownloadPausedException()
            call.execute().use { response ->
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

                val startedAt = System.nanoTime()
                var sessionBytes = 0L
                FileOutputStream(file, resume).use { output ->
                    response.body.byteStream().use { input ->
                        val buffer = ByteArray(BUFFER_SIZE)
                        var written = if (resume) downloadedBytes else 0L
                        var lastEmitAt = 0L
                        var lastProgress = -1f
                        while (true) {
                            if (task.isCancelled) throw IOException("Download cancelled")
                            if (task.isPaused) throw DownloadPausedException()
                            val read = input.read(buffer)
                            if (read == -1) break
                            output.write(buffer, 0, read)
                            written += read
                            sessionBytes += read
                            val progress = (
                                if (total > 0) written.toFloat() / total else estimateUnknownProgress(written)
                            ).coerceIn(0f, 1f)
                            val now = System.nanoTime()
                            if (lastProgress < 0f || progress >= 1f ||
                                (now - lastEmitAt) >= PROGRESS_THROTTLE_NS ||
                                (progress - lastProgress) >= 0.01f
                            ) {
                                lastEmitAt = now
                                lastProgress = progress
                                val elapsedNs = (now - startedAt).coerceAtLeast(1L)
                                val speed = (sessionBytes * 1_000_000_000L) / elapsedNs
                                onProgress(progress, written, total, speed)
                            }
                        }
                    }
                }
                return total
            }
        } finally {
            task.unregisterCall(call)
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
        downloadedBytes: Long = 0L,
        totalBytes: Long = -1L,
        speedBytesPerSec: Long = 0L,
        activeHost: String = "",
    ) {
        _downloadProgress.update { current ->
            current + (themeId to DownloadProgress(
                themeId = themeId,
                fileProgress = fileProgress,
                imageProgress = imageProgress,
                overallProgress = overallProgress,
                status = status,
                errorMessage = errorMessage,
                downloadedBytes = downloadedBytes,
                totalBytes = totalBytes,
                speedBytesPerSec = speedBytesPerSec,
                activeHost = activeHost,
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

    private data class MirrorProbe(
        val originalUrl: String,
        val resolvedUrl: String,
        val totalBytes: Long,
        val supportsRange: Boolean,
    )

    private data class DownloadFileResult(
        val success: Boolean,
        val error: String? = null,
        val paused: Boolean = false,
        val cancelled: Boolean = false,
    )

    private class DownloadTask(val theme: RemoteTheme) {
        @Volatile var isCancelled = false
        @Volatile var isPaused = false
        private val activeCalls = CopyOnWriteArrayList<Call>()

        fun registerCall(call: Call) {
            activeCalls.add(call)
        }

        fun unregisterCall(call: Call) {
            activeCalls.remove(call)
        }

        fun cancelActiveCall() {
            val snapshot = activeCalls.toList()
            activeCalls.clear()
            snapshot.forEach { it.cancel() }
        }
    }

    private class DownloadPausedException : IOException("Download paused")

    private class Sha256MismatchException(message: String) : IOException(message)

    companion object {
        const val DEFAULT_GITHUB_PROXY = "https://hk.gh-proxy.com/"
        internal val BUILTIN_GITHUB_PROXIES = listOf(
            "https://hk.gh-proxy.com/",
            "https://gh-proxy.org/",
            "https://v6.gh-proxy.org/",
        )
        private const val TAG = "ThemeDownloader"
        private const val THEMES_DIR_NAME = "themes"
        private const val META_FILE_NAME = "theme_meta.json"
        private const val PREVIEW_FILE_NAME = "Theme.webp"
        private const val PROBE_TIMEOUT_SEC = 8L
        private const val PROBE_RANGE_BYTES = 64L * 1024L
        private const val CONNECT_TIMEOUT_SEC = 15L
        private const val READ_TIMEOUT_SEC = 25L
        private const val BUFFER_SIZE = 32 * 1024
        private const val PARALLEL_MIN_BYTES = 512L * 1024L
        private const val PARALLEL_CHUNKS = 4
        private const val MAX_ROUNDS = 2
        private const val RETRY_DELAY_MS = 1500L
        private const val MAX_CONCURRENT = 3
        private const val PROGRESS_THROTTLE_NS = 100_000_000L
        private const val TEMP_SUFFIX = ".tmp"
    }
}

internal fun sanitizeFilename(name: String): String {
    val cleaned = name
        .replace(Regex("""[<>:"/\\|?*\u0000-\u001f]"""), "_")
        .trim()
        .trim('.')
    return cleaned.ifBlank { "unnamed" }
}

internal fun extractUrlHost(url: String): String =
    url.substringAfter("://", "")
        .substringBefore('/').substringBefore('?').substringBefore('#')
        .substringAfter('@').substringBefore(':')
        .lowercase()

internal fun isFolkUrl(url: String): Boolean {
    val host = extractUrlHost(url)
    return host == "folk.mysqil.com" || host.endsWith(".folk.mysqil.com")
}

internal fun isGithubUrl(url: String): Boolean {
    val host = extractUrlHost(url)
    return host == "github.com" || host == "raw.githubusercontent.com"
}

internal fun parseContentRangeTotal(header: String?): Long {
    if (header.isNullOrBlank()) return -1L
    val totalPart = header.substringAfter('/', "").trim()
    return totalPart.toLongOrNull()?.takeIf { it > 0L } ?: -1L
}

internal fun splitIntoRanges(totalBytes: Long, chunks: Int): List<Pair<Long, Long>> {
    require(totalBytes > 0L) { "totalBytes must be positive" }
    val count = chunks.coerceAtLeast(1).coerceAtMost(totalBytes.toInt())
    val base = totalBytes / count
    val remainder = totalBytes % count
    val result = ArrayList<Pair<Long, Long>>(count)
    var cursor = 0L
    for (i in 0 until count) {
        val len = base + if (i < remainder) 1L else 0L
        result += cursor to (cursor + len - 1L)
        cursor += len
    }
    return result
}

internal fun buildCandidateDownloadUrls(
    theme: RemoteTheme,
    githubProxyPrefix: String = ThemeDownloader.DEFAULT_GITHUB_PROXY,
): List<String> = buildCandidateDownloadUrls(theme.downloadUrl, theme.downloadMirrors, githubProxyPrefix)

internal fun buildCandidateDownloadUrls(
    primaryUrl: String,
    mirrors: List<String>,
    githubProxyPrefix: String = "",
): List<String> {
    val primaryProxy = githubProxyPrefix.trim()
        .takeIf { it.startsWith("https://") || it.startsWith("http://") }
        ?.trimEnd('/')
    val proxyPrefixes = if (primaryProxy != null) {
        LinkedHashSet<String>().apply {
            add(primaryProxy)
            ThemeDownloader.BUILTIN_GITHUB_PROXIES.forEach { add(it.trimEnd('/')) }
        }.toList()
    } else {
        emptyList()
    }
    val fast = LinkedHashSet<String>()
    val fallbackFolk = LinkedHashSet<String>()
    for (raw in listOf(primaryUrl) + mirrors) {
        val normalized = normalizeStoreUrl(raw)
        if (normalized.isBlank() || !isSafeStoreUrl(normalized)) continue
        if (isFolkUrl(normalized)) {
            fallbackFolk += normalized
        } else {
            if (isGithubUrl(normalized)) {
                for (prefix in proxyPrefixes) {
                    fast += "$prefix/$normalized"
                }
            }
            fast += normalized
        }
    }
    return (fast + fallbackFolk).toList()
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
