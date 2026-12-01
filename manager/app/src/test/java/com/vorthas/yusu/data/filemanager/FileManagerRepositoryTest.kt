package com.vorthas.yusu.data.filemanager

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
    fun collectCompressSourcesWalksFolderTreeAndSkipsSymlinks() {
        val tempRoot = Files.createTempDirectory("fm-compress-collect").toFile()
        try {
            val dir = File(tempRoot, "src").apply { mkdirs() }
            val nested = File(dir, "nested").apply { mkdirs() }
            val a = File(dir, "a.txt").apply { writeText("A") }
            val b = File(nested, "b.txt").apply { writeText("B") }
            val (entries, skipped) = FileManagerRepository.collectCompressSources(
                sources = listOf(dir.path, dir.path),
                isDirectory = { File(it).isDirectory },
                isLink = { false },
                listChildren = { path ->
                    val realChildren = File(path).listFiles()?.map {
                        FileEntry(it.path, it.name, it.isDirectory, it.length(), it.lastModified(), "")
                    } ?: emptyList()
                    if (path == dir.path) {
                        realChildren + FileEntry(
                            path = File(dir, "self-link").path,
                            name = "self-link",
                            isDirectory = false,
                            size = 0L,
                            lastModified = 0L,
                            mode = "lrwxrwxrwx",
                            linkTarget = dir.path,
                        )
                    } else {
                        realChildren
                    }
                },
                sizeOf = { File(it).length() },
                cancelled = { false },
            )
            // 1 duplicate root source + 1 symlink child skipped.
            assertEquals(2, skipped)
            assertEquals(
                listOf("src/", "src/a.txt", "src/nested/", "src/nested/b.txt"),
                entries.map { it.name },
            )
            assertEquals(
                setOf(a.path.replace('\\', '/'), b.path.replace('\\', '/')),
                entries.mapNotNull { it.path }.map { it.replace('\\', '/') }.toSet(),
            )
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
