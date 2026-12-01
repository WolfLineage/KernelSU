package com.vorthas.yusu.data.filemanager

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

class FileManagerArchiveOperationsTest {

    private fun createZip(file: File, entries: Map<String, String?>) {
        ZipOutputStream(file.outputStream().buffered()).use { zos ->
            for ((name, content) in entries) {
                zos.putNextEntry(ZipEntry(name))
                if (content != null) {
                    zos.write(content.toByteArray(Charsets.UTF_8))
                }
                zos.closeEntry()
            }
        }
    }

    private fun readZipEntries(file: File): Map<String, String?> {
        val result = linkedMapOf<String, String?>()
        ZipFile(file).use { zip ->
            val en = zip.entries()
            while (en.hasMoreElements()) {
                val e = en.nextElement()
                result[e.name] = if (e.isDirectory) null else zip.getInputStream(e).bufferedReader().use { it.readText() }
            }
        }
        return result
    }

    @Test
    fun copySingleFileAndRecursiveFolderFromZip() {
        val root = Files.createTempDirectory("fm-arc-copy").toFile()
        try {
            val zipFile = File(root, "demo.zip")
            createZip(
                zipFile,
                mapOf(
                    "top.txt" to "top-content",
                    "docs/readme.md" to "hello-readme",
                    "docs/sub/deep.txt" to "deep-content",
                    "docs/empty/" to null,
                    "other/ignore.txt" to "ignore-me",
                ),
            )
            val destDir = File(root, "out").apply { mkdirs() }

            // 1. Copy single nested file -> lands directly at out/readme.md
            val single = ArchiveOperations.extractZipEntriesLocal(
                zipFile = zipFile,
                selectedInnerPaths = listOf("docs/readme.md"),
                targetDir = destDir,
            )
            assertEquals(1, single.files)
            assertEquals("hello-readme", File(destDir, "readme.md").readText())
            assertFalse(File(destDir, "docs/readme.md").exists())

            // 2. Copy recursive folder -> lands at out/docs/... preserving relative subpaths & empty dir
            val folder = ArchiveOperations.extractZipEntriesLocal(
                zipFile = zipFile,
                selectedInnerPaths = listOf("docs"),
                targetDir = destDir,
            )
            assertEquals(2, folder.files)
            assertEquals(1, folder.directories)
            assertEquals("hello-readme", File(destDir, "docs/readme.md").readText())
            assertEquals("deep-content", File(destDir, "docs/sub/deep.txt").readText())
            assertTrue(File(destDir, "docs/empty").isDirectory)
            assertFalse(File(destDir, "other").exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun moveEntriesOutOfZipExtractsAndRemovesCleanly() {
        val root = Files.createTempDirectory("fm-arc-move-out").toFile()
        try {
            val zipFile = File(root, "pack.zip")
            createZip(
                zipFile,
                mapOf(
                    "keep.txt" to "stay",
                    "move_me.txt" to "moved-file",
                    "folder/a.txt" to "a-data",
                    "folder/nested/b.txt" to "b-data",
                ),
            )
            val destDir = File(root, "dest").apply { mkdirs() }

            val res = ArchiveOperations.moveZipEntriesOutLocal(
                zipFile = zipFile,
                selectedInnerPaths = listOf("move_me.txt", "folder"),
                targetDir = destDir,
            )
            assertEquals(3, res.files)
            assertEquals(3, res.removedFromArchive)
            assertFalse(res.cancelled)

            // Extracted files exist in destination
            assertEquals("moved-file", File(destDir, "move_me.txt").readText())
            assertEquals("a-data", File(destDir, "folder/a.txt").readText())
            assertEquals("b-data", File(destDir, "folder/nested/b.txt").readText())

            // Remaining archive only contains keep.txt
            val remaining = readZipEntries(zipFile)
            assertEquals(mapOf("keep.txt" to "stay"), remaining)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun reverseCopyAndMoveFilesIntoZipSubpath() {
        val root = Files.createTempDirectory("fm-arc-move-in").toFile()
        try {
            val zipFile = File(root, "target.zip")
            createZip(
                zipFile,
                mapOf(
                    "existing.txt" to "old",
                    "sub/replace.txt" to "before",
                ),
            )
            val srcDir = File(root, "src").apply { mkdirs() }
            val replaceFile = File(srcDir, "replace.txt").apply { writeText("after") }
            val addedFolder = File(srcDir, "pkg").apply { mkdirs() }
            File(addedFolder, "one.txt").writeText("1")
            File(addedFolder, "inner").apply { mkdirs() }.let {
                File(it, "two.txt").writeText("2")
            }

            // Reverse copy into subpath "sub"
            val copyRes = ArchiveOperations.addFilesToZipLocal(
                zipFile = zipFile,
                targetSubdir = "sub",
                sources = listOf(replaceFile, addedFolder),
            )
            assertEquals(3, copyRes.files)
            assertTrue(replaceFile.exists())
            assertTrue(addedFolder.exists())

            val afterCopy = readZipEntries(zipFile)
            assertEquals("old", afterCopy["existing.txt"])
            assertEquals("after", afterCopy["sub/replace.txt"])
            assertEquals("1", afterCopy["sub/pkg/one.txt"])
            assertEquals("2", afterCopy["sub/pkg/inner/two.txt"])

            // Reverse move into archive root deletes source only after write succeeds
            val moveSrc = File(srcDir, "ephemeral.txt").apply { writeText("gone-after-move") }
            val moveRes = ArchiveOperations.moveFilesIntoZipLocal(
                zipFile = zipFile,
                targetSubdir = "",
                sources = listOf(moveSrc),
            )
            assertEquals(1, moveRes.files)
            assertFalse(moveSrc.exists())
            val afterMove = readZipEntries(zipFile)
            assertEquals("gone-after-move", afterMove["ephemeral.txt"])
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun rejectsAddingArchiveIntoItself() {
        val root = Files.createTempDirectory("fm-arc-self").toFile()
        try {
            val zipFile = File(root, "self.zip")
            createZip(zipFile, mapOf("a.txt" to "a"))
            try {
                ArchiveOperations.addFilesToZipLocal(zipFile, "", listOf(zipFile))
                fail("Expected IOException when adding archive into itself")
            } catch (_: IOException) {
                // expected
            }
            assertEquals(mapOf("a.txt" to "a"), readZipEntries(zipFile))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun rejectsZipSlipInEntryNamesAndSelections() {
        val root = Files.createTempDirectory("fm-arc-slip").toFile()
        try {
            assertNull(ArchiveOperations.normalizeArchiveEntryPath("../evil.txt"))
            assertNull(ArchiveOperations.normalizeArchiveEntryPath("dir/../../evil.txt"))
            assertNull(ArchiveOperations.normalizeArchiveEntryPath("/etc/passwd"))
            assertNull(ArchiveOperations.normalizeArchiveEntryPath("..\\evil.txt"))
            assertEquals("dir/ok.txt", ArchiveOperations.normalizeArchiveEntryPath("dir\\ok.txt"))

            val destDir = File(root, "safe").apply { mkdirs() }
            assertNull(ArchiveOperations.resolveSafeDestination(destDir, "../escape.txt"))
            assertNull(ArchiveOperations.resolveSafeDestination(destDir, "/abs/path"))

            // Malicious zip containing a traversal entry alongside a safe entry
            val zipFile = File(root, "malicious.zip")
            createZip(
                zipFile,
                mapOf(
                    "../escape.txt" to "pwned",
                    "safe/good.txt" to "ok",
                ),
            )
            val res = ArchiveOperations.extractZipEntriesLocal(
                zipFile = zipFile,
                selectedInnerPaths = listOf("safe"),
                targetDir = destDir,
            )
            assertEquals(1, res.files)
            assertEquals(1, res.skipped)
            assertEquals("ok", File(destDir, "safe/good.txt").readText())
            assertFalse(File(root, "escape.txt").exists())

            // Caller passing traversal in selectedInnerPaths must be rejected
            try {
                ArchiveOperations.extractZipEntriesLocal(zipFile, listOf("../escape.txt"), destDir)
                fail("Expected IllegalArgumentException for traversal selection")
            } catch (_: IllegalArgumentException) {
                // expected
            }

            // Caller passing traversal in targetSubdir must be rejected
            val normalFile = File(root, "n.txt").apply { writeText("n") }
            try {
                ArchiveOperations.addFilesToZipLocal(zipFile, "../../evil", listOf(normalFile))
                fail("Expected IllegalArgumentException for traversal targetSubdir")
            } catch (_: IllegalArgumentException) {
                // expected
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun writableArchiveDetectionAndDisplayFormatting() {
        assertTrue(ArchiveOperations.isWritableArchive("/sdcard/a.zip"))
        assertTrue(ArchiveOperations.isWritableArchive("/sdcard/app.apk"))
        assertFalse(ArchiveOperations.isWritableArchive("/sdcard/a.tar.gz"))
        assertFalse(ArchiveOperations.isWritableArchive("/sdcard/a.7z"))
        assertFalse(ArchiveOperations.isWritableArchive("/sdcard/a.rar"))

        val vRoot = FileViewerRepository.archiveVirtualPath("/sdcard/a.zip", "")
        val vSub = FileViewerRepository.archiveVirtualPath("/sdcard/a.zip", "dir/file.txt")
        assertEquals("/sdcard/a.zip!/", ArchiveOperations.formatDisplayPath(vRoot))
        assertEquals("/sdcard/a.zip!/dir/file.txt", ArchiveOperations.formatDisplayPath(vSub))
        assertEquals("file.txt", ArchiveOperations.displayEntryName(vSub))
        assertEquals("notes.txt", ArchiveOperations.displayEntryName("/sdcard/notes.txt"))
    }
}
