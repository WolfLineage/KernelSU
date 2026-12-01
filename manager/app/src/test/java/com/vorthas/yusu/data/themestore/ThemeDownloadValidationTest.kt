/*
 * Ported and adapted from LyraVoid/FinaSU and LyraVoid/FolkPatch (GPL-3.0).
 */
package com.vorthas.yusu.data.themestore

import java.io.File
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ThemeDownloadValidationTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun normalizeStoreUrlUpgradesStoreHostOnly() {
        assertEquals(
            "https://folk.mysqil.com/api/themes",
            normalizeStoreUrl("http://folk.mysqil.com/api/themes"),
        )
        assertEquals(
            "https://cdn.folk.mysqil.com/previews/Theme.webp?v=2",
            normalizeStoreUrl("  http://cdn.folk.mysqil.com/previews/Theme.webp?v=2  "),
        )
        assertEquals(
            "https://FOLK.MYSQIL.COM/themes/1.fpt",
            normalizeStoreUrl("HTTP://FOLK.MYSQIL.COM/themes/1.fpt"),
        )
        assertEquals(
            "https://folk.mysqil.com/api/themes",
            normalizeStoreUrl("https://folk.mysqil.com/api/themes"),
        )
        assertEquals(
            "http://example.com/theme.fpt",
            normalizeStoreUrl("http://example.com/theme.fpt"),
        )
        assertEquals(
            "http://evilfolk.mysqil.com/theme.fpt",
            normalizeStoreUrl("http://evilfolk.mysqil.com/theme.fpt"),
        )
    }

    @Test
    fun isSafeStoreUrlAcceptsHttpAndHttpsWithHostOnly() {
        assertTrue(isSafeStoreUrl("https://folk.mysqil.com/api/themes"))
        assertTrue(isSafeStoreUrl("http://mirror.example.org/theme.fpt"))
        assertTrue(isSafeStoreUrl("  HTTPS://EXAMPLE.COM/a  "))
        assertFalse(isSafeStoreUrl(""))
        assertFalse(isSafeStoreUrl("https://"))
        assertFalse(isSafeStoreUrl("http:///path"))
        assertFalse(isSafeStoreUrl("file:///etc/passwd"))
        assertFalse(isSafeStoreUrl("javascript:alert(1)"))
        assertFalse(isSafeStoreUrl("ftp://example.com/theme.fpt"))
    }

    @Test
    fun themeStoreModeNormalization() {
        assertEquals(ThemeStoreMode.BUILTIN, ThemeStoreMode.normalize(null))
        assertEquals(ThemeStoreMode.BUILTIN, ThemeStoreMode.normalize(ThemeStoreMode.UNSET))
        assertEquals(ThemeStoreMode.BUILTIN, ThemeStoreMode.normalize(ThemeStoreMode.BUILTIN))
        assertEquals(ThemeStoreMode.BUILTIN, ThemeStoreMode.normalize("unexpected"))
        assertEquals(ThemeStoreMode.COMPAT, ThemeStoreMode.normalize(ThemeStoreMode.COMPAT))

        assertTrue(ThemeStoreMode.isCompat(ThemeStoreMode.COMPAT))
        assertFalse(ThemeStoreMode.isCompat(ThemeStoreMode.BUILTIN))
        assertFalse(ThemeStoreMode.isCompat(ThemeStoreMode.UNSET))
        assertFalse(ThemeStoreMode.isCompat(null))
    }

    @Test
    fun sanitizeFilenameStripsForbiddenCharactersAndDots() {
        assertEquals("My_Theme_v1", sanitizeFilename("My:Theme/v1"))
        assertEquals("a_b_c", sanitizeFilename("a<b>c"))
        assertEquals("trimmed", sanitizeFilename("  ..trimmed..  "))
        assertEquals("unnamed", sanitizeFilename("   ...   "))
        assertEquals("unnamed", sanitizeFilename(""))
        assertEquals("hello_world", sanitizeFilename("hello\u0000world"))
    }

    @Test
    fun buildCandidateDownloadUrlsOrdersNormalizesAndDeduplicates() {
        // Without proxy: direct GitHub comes before throttled folk.mysqil.com fallback.
        val direct = buildCandidateDownloadUrls(
            primaryUrl = "https://github.com/org/repo/releases/download/v1/a.fpt",
            mirrors = listOf(
                "https://github.com/org/repo/releases/download/v1/a.fpt",
                "http://folk.mysqil.com/themes/a.fpt",
                "https://folk.mysqil.com/themes/a.fpt",
                "file:///data/local/tmp/evil.fpt",
                "http://cdn.folk.mysqil.com/themes/a.fpt",
                "   ",
            ),
            githubProxyPrefix = "",
        )
        assertEquals(
            listOf(
                "https://github.com/org/repo/releases/download/v1/a.fpt",
                "https://folk.mysqil.com/themes/a.fpt",
                "https://cdn.folk.mysqil.com/themes/a.fpt",
            ),
            direct,
        )

        // With GitHub proxy: user proxy + built-in fast mirrors + direct GitHub precede folk.mysqil.com.
        val proxied = buildCandidateDownloadUrls(
            primaryUrl = "https://github.com/org/repo/releases/download/v1/a.fpt",
            mirrors = listOf("http://folk.mysqil.com/themes/a.fpt"),
            githubProxyPrefix = "https://hk.gh-proxy.com/",
        )
        assertEquals(
            listOf(
                "https://hk.gh-proxy.com/https://github.com/org/repo/releases/download/v1/a.fpt",
                "https://gh-proxy.org/https://github.com/org/repo/releases/download/v1/a.fpt",
                "https://v6.gh-proxy.org/https://github.com/org/repo/releases/download/v1/a.fpt",
                "https://github.com/org/repo/releases/download/v1/a.fpt",
                "https://folk.mysqil.com/themes/a.fpt",
            ),
            proxied,
        )
    }

    @Test
    fun parseContentRangeTotalAndSplitIntoRangesAreExact() {
        assertEquals(26776240L, parseContentRangeTotal("bytes 0-0/26776240"))
        assertEquals(-1L, parseContentRangeTotal("bytes 0-0/*"))
        assertEquals(-1L, parseContentRangeTotal(null))

        assertEquals(
            listOf(0L to 2L, 3L to 5L, 6L to 7L, 8L to 9L),
            splitIntoRanges(10L, 4),
        )
        assertEquals(listOf(0L to 2L), splitIntoRanges(3L, 1))
    }

    @Test
    fun sha256NormalizationAndVerification() {
        val sample = temporary.newFile("sample.fpt")
        sample.writeBytes("hello yusu theme store".toByteArray(Charsets.UTF_8))
        val actualHash = computeSha256(sample)
        assertEquals(64, actualHash.length)

        assertEquals(actualHash, normalizeSha256("  ${actualHash.uppercase()}  "))
        assertNull(normalizeSha256(""))
        assertNull(normalizeSha256("abc123"))
        assertNull(normalizeSha256("g".repeat(64)))

        assertTrue(verifySha256(sample, actualHash))
        assertTrue(verifySha256(sample, actualHash.uppercase()))

        // Tamper one byte and confirm rejection.
        sample.writeBytes("hello yusu theme storE".toByteArray(Charsets.UTF_8))
        assertFalse(verifySha256(sample, actualHash))
        assertFalse(verifySha256(File(temporary.root, "missing.fpt"), actualHash))
        assertFalse(verifySha256(sample, "not-a-hash"))
    }

    @Test
    fun validateDownloadedFileChecksFramingAndSize() {
        val validTheme = temporary.newFile("valid.fpt")
        validTheme.writeBytes(ByteArray(48) { it.toByte() })
        validateDownloadedFile(validTheme, true, 48L)
        validateDownloadedFile(validTheme, true, -1L)

        // All-zero IV and every possible first IV byte with 16-byte aligned ciphertext.
        val zeroIv = temporary.newFile("zero-iv.fpt")
        zeroIv.writeBytes(ByteArray(32))
        validateDownloadedFile(zeroIv, true, 32L)

        // Missing, empty, and undersized files are rejected.
        assertThrows(IOException::class.java) {
            validateDownloadedFile(File(temporary.root, "missing.fpt"), true, -1L)
        }
        val small = temporary.newFile("small.fpt")
        for (size in listOf(0, 16, 31)) {
            small.writeBytes(ByteArray(size))
            assertThrows(IOException::class.java) {
                validateDownloadedFile(small, true, -1L)
            }
        }

        // Size mismatch is rejected.
        assertThrows(IOException::class.java) {
            validateDownloadedFile(validTheme, true, 64L)
        }

        // Truncated / non-block-aligned .fpt files are rejected.
        val misaligned = temporary.newFile("misaligned.fpt")
        for (size in listOf(33, 47, 56)) {
            misaligned.writeBytes(ByteArray(size))
            assertThrows(IOException::class.java) {
                validateDownloadedFile(misaligned, true, -1L)
            }
        }

        // Previews do not require AES block alignment.
        val preview = temporary.newFile("Theme.webp")
        preview.writeBytes(ByteArray(33))
        validateDownloadedFile(preview, false, 33L)
    }

    @Test
    fun parseThemesIndexHandlesNumericAndStringIdsMirrorsSha256AndDedup() {
        val hash = "a".repeat(64)
        val payload = """
            [
              {
                "id": 374,
                "name": "Neon Glass",
                "author": "Alice",
                "description": "Glassmorphism theme",
                "version": "1.2",
                "preview_url": "http://folk.mysqil.com/previews/374.webp",
                "download_url": "http://folk.mysqil.com/themes/374.fpt",
                "download_mirrors": [
                  "https://github.com/example/themes/releases/download/v1/374.fpt",
                  "http://cdn.folk.mysqil.com/themes/374.fpt",
                  "file:///etc/hosts"
                ],
                "download_sha256": "${hash.uppercase()}",
                "type": "phone",
                "source": "official"
              },
              {
                "id": "374",
                "name": "Duplicate Should Be Ignored",
                "author": "Dup",
                "download_url": "https://example.com/dup.fpt"
              },
              {
                "id": "custom-1",
                "name": "Tablet Dark",
                "author": "Bob",
                "download_url": "https://example.com/tablet.fpt",
                "preview_url": "javascript:alert(1)",
                "type": "tablet"
              },
              {
                "id": 999,
                "name": "Invalid Download",
                "download_url": "ftp://example.com/bad.fpt"
              }
            ]
        """.trimIndent()

        val themes = ThemeStoreHttp.parseThemesIndex(payload)
        assertEquals(2, themes.size)

        val first = themes[0]
        assertEquals("374", first.id)
        assertEquals("Neon Glass", first.name)
        assertEquals("Alice", first.author)
        assertEquals("https://folk.mysqil.com/previews/374.webp", first.previewUrl)
        assertEquals("https://folk.mysqil.com/themes/374.fpt", first.downloadUrl)
        assertEquals(
            listOf(
                "https://github.com/example/themes/releases/download/v1/374.fpt",
                "https://cdn.folk.mysqil.com/themes/374.fpt",
            ),
            first.downloadMirrors,
        )
        assertEquals(hash, first.downloadSha256)
        assertEquals("phone", first.type)
        assertEquals("official", first.source)

        val second = themes[1]
        assertEquals("custom-1", second.id)
        assertEquals("", second.previewUrl)
        assertEquals("tablet", second.type)
        assertEquals("third_party", second.source)
        assertTrue(second.downloadMirrors.isEmpty())
    }
}
