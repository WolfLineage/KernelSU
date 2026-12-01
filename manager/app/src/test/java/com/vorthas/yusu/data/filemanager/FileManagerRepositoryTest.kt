package com.vorthas.yusu.data.filemanager

import org.apache.commons.compress.archivers.sevenz.SevenZFile
import org.apache.commons.compress.archivers.sevenz.SevenZOutputFile
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream
import org.apache.commons.compress.compressors.xz.XZCompressorOutputStream
import java.util.zip.ZipFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class FileManagerRepositoryTest {
    @Test
    fun parentPaths() {
        assertEquals("/sdcard", FileManagerRepository.parent("/sdcard/Download"))
        assertEquals("/", FileManagerRepository.parent("/"))
        assertEquals("/", FileManagerRepository.parent("/sdcard"))
    }

    @Test
    fun symbolicToOctalHandlesSpecialBits() {
        assertEquals("0755", FileManagerRepository.symbolicToOctal("-rwxr-xr-x"))
        assertEquals("0644", FileManagerRepository.symbolicToOctal("-rw-r--r--"))
        assertEquals("2770", FileManagerRepository.symbolicToOctal("drwxrws---"))
        // setuid+setgid+sticky together -> 7xxx
        assertEquals("7777", FileManagerRepository.symbolicToOctal("-rwsrwsrwt"))
        // uppercase S/T mark the special bit WITHOUT execute
        assertEquals("6744", FileManagerRepository.symbolicToOctal("-rwsr-Sr--"))
        assertEquals(null, FileManagerRepository.symbolicToOctal("bad"))
    }

    @Test
    fun mtPermissionChecksRoundTrip() {
        // 0755 -> owner rwx, group r-x, other r-x, no special bits
        val c = FileManagerRepository.checksFromOctal("0755")
        assertTrue(c.read.contentEquals(booleanArrayOf(true, true, true)))
        assertTrue(c.write.contentEquals(booleanArrayOf(true, false, false)))
        assertTrue(c.execute.contentEquals(booleanArrayOf(true, true, true)))
        assertEquals(
            "0755",
            FileManagerRepository.modeFromChecks(c.read, c.write, c.execute, c.setUid, c.setGid, c.sticky),
        )
        // setuid + setgid + sticky -> 7777
        val s = FileManagerRepository.checksFromOctal("7777")
        assertEquals(true, s.setUid); assertEquals(true, s.setGid); assertEquals(true, s.sticky)
        assertEquals(
            "7777",
            FileManagerRepository.modeFromChecks(s.read, s.write, s.execute, s.setUid, s.setGid, s.sticky),
        )
        assertEquals("rw-r--r--(644)", FileManagerRepository.octalToDisplay("0644"))
        assertEquals("rwSr--r--(644)", FileManagerRepository.octalToDisplay("4644"))
    }

    @Test
    fun homePathKeysAreIsolatedPerPane() {
        assertEquals("home_left", homePathKey(0))
        assertEquals("home_right", homePathKey(1))
        org.junit.Assert.assertNotEquals(homePathKey(0), homePathKey(1))
    }

    @Test
    fun formatSizeUsesReadableUnits() {
        assertEquals("0 B", FileManagerRepository.formatSize(0))
        assertEquals("1.0 KB", FileManagerRepository.formatSize(1024))
        assertEquals("2.0 KB", FileManagerRepository.formatSize(2048))
    }

    @Test
    fun hexDumpUsesOffsetAndAsciiColumns() {
        val page = FilePage(
            offset = 0x10,
            totalBytes = 32,
            bytes = byteArrayOf(0x50, 0x4B, 0x03, 0x04, 0x00, 0x00, 0x00, 0x00),
            text = "",
            kind = FileKind.ARCHIVE,
        )
        val dump = page.hexDump()
        assertTrue(dump.startsWith("00000010  50 4B 03 04"))
        assertTrue(dump.contains("|PK"))
        assertEquals(1, dump.count { it == '\n' })
    }

    @Test
    fun pageKnowsWhenItReachesEnd() {
        val page = FilePage(100L, 104L, ByteArray(4), "", FileKind.BINARY)
        assertTrue(page.atEnd)
    }

    @Test
    fun archiveKindPrefersLongestSuffix() {
        assertEquals(FileViewerRepository.ArchiveKind.GZIP, FileViewerRepository.archiveKind("/sdcard/a.tar.gz"))
        assertEquals(FileViewerRepository.ArchiveKind.GZIP, FileViewerRepository.archiveKind("/sdcard/a.tgz"))
        assertEquals(FileViewerRepository.ArchiveKind.BZIP2, FileViewerRepository.archiveKind("/sdcard/a.tar.bz2"))
        assertEquals(FileViewerRepository.ArchiveKind.XZ, FileViewerRepository.archiveKind("/sdcard/a.tar.xz"))
        assertEquals(FileViewerRepository.ArchiveKind.GZIP, FileViewerRepository.archiveKind("/sdcard/a.gz"))
        assertEquals(FileViewerRepository.ArchiveKind.ZIP, FileViewerRepository.archiveKind("/sdcard/a.apk"))
        assertEquals(FileViewerRepository.ArchiveKind.SEVENZ, FileViewerRepository.archiveKind("/sdcard/a.7z"))
    }

    @Test
    fun listExtractPreviewAndFullExtractWorkAcrossCompressedFormats() {
        val tempRoot = Files.createTempDirectory("fm-archive-test").toFile()
        try {
            val payload = "hello-yusu-archive\n".toByteArray()
            val localTarget = FileManagerRepository.ExtractTarget(
                mkdirs = { File(it).mkdirs() },
                openOutput = { path -> File(path).also { it.parentFile?.mkdirs() }.outputStream() },
                deleteFile = { File(it).delete() },
            )

            fun writeTar(out: java.io.OutputStream) {
                TarArchiveOutputStream(out).use { tar ->
                    val entry = TarArchiveEntry("dir/hello.txt")
                    entry.size = payload.size.toLong()
                    tar.putArchiveEntry(entry)
                    tar.write(payload)
                    tar.closeArchiveEntry()
                }
            }

            // 1. .tar.gz / .tgz
            val tarGz = File(tempRoot, "sample.tar.gz")
            GzipCompressorOutputStream(tarGz.outputStream()).use(::writeTar)
            assertEquals(listOf("dir/hello.txt"), FileViewerRepository.listArchiveLocal(tarGz, tarGz.path).map { it.name })
            val previewGz = FileViewerRepository.extractEntryLocal(tarGz, tarGz.path, "dir/hello.txt", File(tempRoot, "p-gz.txt"))
            assertEquals("hello-yusu-archive\n", previewGz.readText())
            val outTgzDir = File(tempRoot, "out-tgz")
            val resTgz = tarGz.inputStream().use { FileManagerRepository.extractStream(it, "/tmp/sample.tgz", outTgzDir.path, localTarget) }
            assertEquals(1, resTgz.files)
            assertEquals("hello-yusu-archive\n", File(outTgzDir, "dir/hello.txt").readText())

            // 2. .tar.bz2 and .tar.xz
            val tarBz2 = File(tempRoot, "sample.tar.bz2")
            BZip2CompressorOutputStream(tarBz2.outputStream()).use(::writeTar)
            val outBz2Dir = File(tempRoot, "out-bz2")
            tarBz2.inputStream().use { FileManagerRepository.extractStream(it, tarBz2.path, outBz2Dir.path, localTarget) }
            assertEquals("hello-yusu-archive\n", File(outBz2Dir, "dir/hello.txt").readText())

            val tarXz = File(tempRoot, "sample.tar.xz")
            XZCompressorOutputStream(tarXz.outputStream()).use(::writeTar)
            val outXzDir = File(tempRoot, "out-xz")
            tarXz.inputStream().use { FileManagerRepository.extractStream(it, tarXz.path, outXzDir.path, localTarget) }
            assertEquals("hello-yusu-archive\n", File(outXzDir, "dir/hello.txt").readText())

            // 3. standalone .gz / .xz
            val singleXz = File(tempRoot, "note.txt.xz")
            XZCompressorOutputStream(singleXz.outputStream()).use { it.write(payload) }
            val outSingle = File(tempRoot, "out-single")
            singleXz.inputStream().use { FileManagerRepository.extractStream(it, singleXz.path, outSingle.path, localTarget) }
            assertEquals("hello-yusu-archive\n", File(outSingle, "note.txt").readText())

            // 4. .7z preview + extract
            val sevenZ = File(tempRoot, "sample.7z")
            val srcFile = File(tempRoot, "hello.txt").apply { writeBytes(payload) }
            SevenZOutputFile(sevenZ).use { sz ->
                val entry = sz.createArchiveEntry(srcFile, "sub/hello.txt")
                sz.putArchiveEntry(entry)
                sz.write(payload)
                sz.closeArchiveEntry()
            }
            assertEquals(listOf("sub/hello.txt"), FileViewerRepository.listArchiveLocal(sevenZ, sevenZ.path).map { it.name })
            val preview7z = FileViewerRepository.extractEntryLocal(sevenZ, sevenZ.path, "sub/hello.txt", File(tempRoot, "p-7z.txt"))
            assertEquals("hello-yusu-archive\n", preview7z.readText())
            val out7zDir = File(tempRoot, "out-7z")
            val res7z = FileManagerRepository.extractSevenZ(sevenZ, out7zDir.path, localTarget)
            assertEquals(1, res7z.files)
            assertEquals("hello-yusu-archive\n", File(out7zDir, "sub/hello.txt").readText())

            // 5. .rar fails explicitly instead of silently falling through
            val rarErr = runCatching {
                FileManagerRepository.extractStream(byteArrayOf().inputStream(), "/tmp/a.rar", tempRoot.path, localTarget)
            }.exceptionOrNull()
            assertTrue(rarErr is UnsupportedOperationException)
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun compressionWritesFolderTreeInEverySupportedFormat() {
        val tempRoot = Files.createTempDirectory("fm-compress-test").toFile()
        try {
            val dir = File(tempRoot, "src").apply { mkdirs() }
            val nested = File(dir, "nested").apply { mkdirs() }
            val a = File(dir, "a.txt").apply { writeText("A") }
            val b = File(nested, "b.txt").apply { writeText("B") }
            val (entries, skipped) = FileManagerRepository.collectCompressSources(
                sources = listOf(dir.path),
                isDirectory = { File(it).isDirectory },
                isLink = { false },
                listChildren = { path ->
                    File(path).listFiles()?.map {
                        FileEntry(it.path, it.name, it.isDirectory, it.length(), it.lastModified(), "")
                    } ?: emptyList()
                },
                sizeOf = { File(it).length() },
                cancelled = { false },
            )
            assertEquals(0, skipped)
            assertEquals(
                listOf("src/", "src/a.txt", "src/nested/", "src/nested/b.txt"),
                entries.map { it.name },
            )
            assertEquals(
                setOf(a.path.replace('\\', '/'), b.path.replace('\\', '/')),
                entries.mapNotNull { it.path }.map { it.replace('\\', '/') }.toSet(),
            )

            fun localInput(path: String) = File(path).inputStream()
            val zip = File(tempRoot, "out.zip")
            val zipResult = zip.outputStream().use {
                FileManagerRepository.compressStream(entries, it, CompressFormat.ZIP, ::localInput, { false })
            }
            assertEquals(2, zipResult.files)
            assertEquals(false, zipResult.cancelled)
            ZipFile(zip).use { z ->
                assertEquals(4, z.size())
                assertEquals("B", z.getInputStream(z.getEntry("src/nested/b.txt")).bufferedReader().readText())
            }

            val tar = File(tempRoot, "out.tar")
            val tarResult = tar.outputStream().use {
                FileManagerRepository.compressStream(entries, it, CompressFormat.TAR, ::localInput, { false })
            }
            assertEquals(2, tarResult.files)
            TarArchiveInputStream(tar.inputStream()).use { input ->
                val names = mutableListOf<String>()
                var entry = input.nextEntry
                while (entry != null) {
                    names += entry.name
                    entry = input.nextEntry
                }
                assertEquals(listOf("src/", "src/a.txt", "src/nested/", "src/nested/b.txt"), names)
            }

            val sevenZ = File(tempRoot, "out.7z")
            val sevenZResult = FileManagerRepository.compressSevenZ(entries, sevenZ, ::localInput, { false })
            assertEquals(2, sevenZResult.files)
            SevenZFile.builder().setFile(sevenZ).get().use { input ->
                val names = mutableListOf<String>()
                var entry = input.nextEntry
                while (entry != null) {
                    names += entry.name
                    entry = input.nextEntry
                }
                assertEquals(listOf("src/", "src/a.txt", "src/nested/", "src/nested/b.txt"), names)
            }
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun compressionCancelsCleanlyMidFileAcrossFormats() {
        val tempRoot = Files.createTempDirectory("fm-compress-cancel").toFile()
        try {
            val payload = ByteArray(256 * 1024) { (it % 251).toByte() }
            val src = File(tempRoot, "large.bin").apply { writeBytes(payload) }
            val entries = listOf(CompressSource("large.bin", src.path, false, src.length()))

            // Pre-start cancel (ZIP)
            val preZip = File(tempRoot, "pre.zip")
            val preResult = preZip.outputStream().use {
                FileManagerRepository.compressStream(entries, it, CompressFormat.ZIP, { File(it).inputStream() }, { true })
            }
            assertEquals(true, preResult.cancelled)
            assertEquals(0, preResult.files)

            // Mid-entry cancel (TAR): must not throw truncated-entry IOException on close
            val midTar = File(tempRoot, "mid.tar")
            var tarChecks = 0
            val tarResult = midTar.outputStream().use {
                FileManagerRepository.compressStream(
                    entries, it, CompressFormat.TAR, { File(it).inputStream() },
                    cancelled = { ++tarChecks >= 3 },
                )
            }
            assertEquals(true, tarResult.cancelled)
            assertEquals(0, tarResult.files)

            // Mid-entry cancel (ZIP)
            val midZip = File(tempRoot, "mid.zip")
            var zipChecks = 0
            val zipResult = midZip.outputStream().use {
                FileManagerRepository.compressStream(
                    entries, it, CompressFormat.ZIP, { File(it).inputStream() },
                    cancelled = { ++zipChecks >= 3 },
                )
            }
            assertEquals(true, zipResult.cancelled)
            assertEquals(0, zipResult.files)
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun extractionCreatesArchiveNamedFolder() {
        assertEquals("/sdcard/Download/foo", FileManagerRepository.extractionDestination("/sdcard/Download/", "/sdcard/Download/foo.zip"))
        assertEquals("/sdcard/foo", FileManagerRepository.extractionDestination("/sdcard", "/tmp/foo.tar.gz"))
        assertEquals("/sdcard/foo", FileManagerRepository.extractionDestination("/sdcard", "/tmp/foo.tar.bz2"))
        assertEquals("/sdcard/foo", FileManagerRepository.extractionDestination("/sdcard", "/tmp/foo.7z"))
        assertEquals("/sdcard/foo.txt", FileManagerRepository.extractionDestination("/sdcard", "/tmp/foo.txt.xz"))
        assertEquals("/sdcard/archive", FileManagerRepository.extractionDestination("/sdcard", "/tmp/.zip"))
        assertEquals("/sdcard/archive", FileManagerRepository.extractionDestination("/sdcard", "/tmp/..zip"))
        assertEquals("/sdcard/archive", FileManagerRepository.extractionDestination("/sdcard", "/tmp/...zip"))
    }

    @Test
    fun archiveEntriesCannotEscapeTarget() {
        assertNull(FileManagerRepository.sanitizeEntry("/etc/passwd"))
        assertNull(FileManagerRepository.sanitizeEntry("../"))
        assertEquals("etc/passwd", FileManagerRepository.sanitizeEntry("../../etc/passwd"))
        assertEquals("dir/file.txt", FileManagerRepository.sanitizeEntry("dir\\file.txt"))
    }
}
