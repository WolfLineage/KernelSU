/*
 * Ported and adapted from LyraVoid/FinaSU and LyraVoid/FolkPatch (GPL-3.0).
 */
package com.vorthas.yusu.data.themestore

import com.vorthas.yusu.BuildConfig
import com.vorthas.yusu.ksuApp
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Public HTTP client and JSON index parser for the online Theme Store.
 *
 * Fetches the public FolkPatch-compatible index at [DEFAULT_THEMES_URL] (or a user-configured
 * source URL) without any private API token.
 */
object ThemeStoreHttp {

    const val DEFAULT_THEMES_URL = "https://folk.mysqil.com/api/themes"
    const val MAX_INDEX_BYTES = 16L * 1024L * 1024L

    private const val CONNECT_TIMEOUT_SEC = 20L
    private const val READ_TIMEOUT_SEC = 30L
    private const val BUFFER_SIZE = 8192
    private const val DEFAULT_TYPE_PHONE = "phone"
    private const val DEFAULT_SOURCE_THIRD_PARTY = "third_party"

    private val json = Json { ignoreUnknownKeys = true }

    private fun createDefaultClient(): OkHttpClient {
        val baseBuilder = runCatching { ksuApp.okhttpClient.newBuilder() }
            .getOrElse { OkHttpClient.Builder() }
        return baseBuilder
            .connectTimeout(CONNECT_TIMEOUT_SEC, TimeUnit.SECONDS)
            .readTimeout(READ_TIMEOUT_SEC, TimeUnit.SECONDS)
            .build()
    }

    /**
     * Fetches the raw JSON index from [url].
     *
     * Validates that [url] is an `http://` or `https://` URL, requires an HTTP 2xx status, and
     * caps the response body at [MAX_INDEX_BYTES] bytes.
     */
    suspend fun fetchIndexJson(
        url: String = DEFAULT_THEMES_URL,
        client: OkHttpClient? = null,
    ): Result<String> = withContext(Dispatchers.IO) {
        val normalizedUrl = normalizeStoreUrl(url)
        if (!isSafeStoreUrl(normalizedUrl)) {
            return@withContext Result.failure(
                IllegalArgumentException("Unsupported theme store URL: $url"),
            )
        }

        runCatching {
            val httpClient = client ?: createDefaultClient()
            val request = Request.Builder()
                .url(normalizedUrl)
                .header("User-Agent", "YuSU/${BuildConfig.VERSION_CODE}")
                .header("Accept", "application/json")
                .build()

            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    throw IOException("HTTP ${response.code} for $normalizedUrl")
                }
                val body = response.body
                val contentLength = body.contentLength()
                if (contentLength > MAX_INDEX_BYTES) {
                    throw IOException("Theme index exceeds maximum size of $MAX_INDEX_BYTES bytes")
                }
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(BUFFER_SIZE)
                var totalRead = 0L
                body.byteStream().use { input ->
                    while (true) {
                        val read = input.read(buffer)
                        if (read == -1) break
                        totalRead += read
                        if (totalRead > MAX_INDEX_BYTES) {
                            throw IOException("Theme index exceeds maximum size of $MAX_INDEX_BYTES bytes")
                        }
                        output.write(buffer, 0, read)
                    }
                }
                output.toString(Charsets.UTF_8.name())
            }
        }
    }

    /**
     * Parses a FolkPatch-compatible themes index JSON array into [RemoteTheme] entries.
     *
     * Supports both numeric and string `id` values, normalizes `folk.mysqil.com` HTTP URLs to
     * HTTPS, parses `download_mirrors` and `download_sha256`, deduplicates by `id` (keeping the
     * first entry), and skips entries with invalid download URLs.
     */
    fun parseThemesIndex(body: String): List<RemoteTheme> {
        val root = json.parseToJsonElement(body)
        val array = root as? JsonArray
            ?: throw IllegalArgumentException("Theme index root must be a JSON array")

        val result = LinkedHashMap<String, RemoteTheme>()
        for (element in array) {
            val item = element as? JsonObject ?: continue
            val id = item.optScalarString("id").trim()
            if (id.isEmpty() || result.containsKey(id)) continue

            val downloadUrl = normalizeStoreUrl(item.optScalarString("download_url"))
            if (downloadUrl.isBlank() || !isSafeStoreUrl(downloadUrl)) continue

            val rawPreview = normalizeStoreUrl(item.optScalarString("preview_url"))
            val previewUrl = if (rawPreview.isNotBlank() && isSafeStoreUrl(rawPreview)) {
                rawPreview
            } else {
                ""
            }

            val mirrors = parseMirrors(item["download_mirrors"])
            val sha256 = item.optScalarString("download_sha256").trim().lowercase()

            result[id] = RemoteTheme(
                id = id,
                name = item.optScalarString("name"),
                author = item.optScalarString("author"),
                description = item.optScalarString("description"),
                version = item.optScalarString("version"),
                previewUrl = previewUrl,
                downloadUrl = downloadUrl,
                type = item.optScalarString("type").ifBlank { DEFAULT_TYPE_PHONE },
                source = item.optScalarString("source").ifBlank { DEFAULT_SOURCE_THIRD_PARTY },
                downloadMirrors = mirrors,
                downloadSha256 = sha256,
            )
        }
        return result.values.toList()
    }

    private fun parseMirrors(element: kotlinx.serialization.json.JsonElement?): List<String> {
        val array = element as? JsonArray ?: return emptyList()
        val result = LinkedHashSet<String>()
        for (entry in array) {
            val primitive = entry as? JsonPrimitive ?: continue
            if (primitive is JsonNull) continue
            val normalized = normalizeStoreUrl(primitive.content)
            if (normalized.isNotBlank() && isSafeStoreUrl(normalized)) {
                result += normalized
            }
        }
        return result.toList()
    }

    private fun JsonObject.optScalarString(key: String): String {
        val primitive = this[key] as? JsonPrimitive ?: return ""
        if (primitive is JsonNull) return ""
        return primitive.content
    }
}
