package com.vorthas.yusu.data.filemanager

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/** Outcome of an MT2-style copy/move/extract operation involving an archive. */
data class ArchiveTransferResult(
    val files: Int = 0,
    val directories: Int = 0,
    val skipped: Int = 0,
    val removedFromArchive: Int = 0,
    val cancelled: Boolean = false,
)

/**
 * Pure JVM + root-bridge archive entry operations supporting MT2 Manager dual-pane semantics:
 * - Extract/Copy single files or recursive folders from an archive to a directory
 * - Move entries out of a writable ZIP archive (extract first, then atomically rewrite ZIP)
 * - Copy/Move normal files and folders into a writable ZIP archive at any subpath
 * - Delete entries inside a writable ZIP archive
 *
 * All entry paths are validated against zip-slip (`..`, leading `/`, canonical path escape).
 */
object ArchiveOperations {

    private const val COPY_BUFFER_SIZE = 64 * 1024

    /** True when the archive format supports safe in-place rewrite (ZIP family, including APKs). */
    fun isWritableArchive(archivePath: String): Boolean {
        val byName = FileViewerRepository.archiveKind(archivePath)
        if (byName != null) return byName == FileViewerRepository.ArchiveKind.ZIP
        return FileViewerRepository.sniffArchiveKind(archivePath) == FileViewerRepository.ArchiveKind.ZIP
    }

    /**
     * Format a pane path for UI display: replaces the internal NUL archive separator with `!/`.
     */
    fun formatDisplayPath(path: String): String {
        val virtual = FileViewerRepository.parseArchiveVirtual(path) ?: return path
        val (archive, inner) = virtual
        return if (inner.isEmpty()) "$archive!/" else "$archive!/$inner"
    }

    /**
     * Return the leaf display name of either a normal path or a virtual archive entry path.
     */
    fun displayEntryName(path: String): String {
        val virtual = FileViewerRepository.parseArchiveVirtual(path)
        val effective = virtual?.second?.ifEmpty { virtual.first } ?: path
        return effective.trimEnd('/').substringAfterLast('/').ifEmpty { effective }
    }

    /**
     * Strictly normalize an archive-relative path. Rejects absolute paths and any `..`
     * traversal component (returning null) so untrusted archive entries cannot escape.
     */
    fun normalizeArchiveEntryPath(raw: String): String? {
        val unified = raw.replace('\\', '/')
        if (unified.startsWith('/')) return null
        val segments = unified.split('/')
        val out = ArrayList<String>(segments.size)
        for (segment in segments) {
            when (segment) {
                "", "." -> continue
                ".." -> return null
                else -> out += segment
            }
        }
        return if (out.isEmpty()) null else out.joinToString("/")
    }

    /**
     * Normalize an optional archive subdirectory (empty string means archive root).
     * Returns null only when [raw] is non-empty and unsafe (e.g. contains `..` or starts with `/`).
     */
    fun normalizeArchiveSubdir(raw: String): String? {
        val trimmed = raw.trim().replace('\\', '/').trimEnd('/')
        if (trimmed.isEmpty()) return ""
        return normalizeArchiveEntryPath(trimmed)
    }

    /**
     * Resolve [relativePath] inside [targetDir] while proving the canonical destination stays
     * strictly within [targetDir]. Returns null on any zip-slip attempt.
     */
    fun resolveSafeDestination(targetDir: File, relativePath: String): File? {
        val safeRel = normalizeArchiveEntryPath(relativePath) ?: return null
        val rootCanon = targetDir.canonicalFile.toPath()
        val dest = File(targetDir, safeRel)
        val destCanon = dest.canonicalFile.toPath()
        return if (destCanon.startsWith(rootCanon) && destCanon != rootCanon) dest else null
    }

    /**
     * Validate and normalize a list of user-selected inner archive paths.
     * Throws [IllegalArgumentException] if any selected path attempts path traversal.
     */
    internal fun validateSelectedInnerPaths(selectedInnerPaths: List<String>): List<String> {
        val normalized = ArrayList<String>(selectedInnerPaths.size)
        for (raw in selectedInnerPaths) {
            val safe = normalizeArchiveEntryPath(raw)
                ?: throw IllegalArgumentException("非法归档条目路径：$raw")
            if (safe !in normalized) normalized += safe
        }
        // Sort shortest first so an ancestor folder selection takes precedence over a nested item.
        return normalized.sortedBy { it.length }
    }

    /**
     * Given a normalized archive entry name and normalized selections, return the output
     * path relative to the target directory, or null if the entry is not selected.
     *
     * Examples:
     * - selection `docs/a.txt`, entry `docs/a.txt` -> `a.txt`
     * - selection `docs`, entry `docs/sub/b.txt` -> `docs/sub/b.txt`
     * - selection `a/b/dir`, entry `a/b/dir/x.txt` -> `dir/x.txt`
     */
    internal fun matchSelectedOutputRelativePath(
        normalizedEntry: String,
        normalizedSelections: List<String>,
    ): String? {
        for (sel in normalizedSelections) {
            val baseName = sel.substringAfterLast('/')
            if (normalizedEntry == sel) {
                return baseName
            }
            if (normalizedEntry.startsWith("$sel/")) {
                val suffix = normalizedEntry.removePrefix("$sel/")
                return "$baseName/$suffix"
            }
        }
        return null
    }

    /**
     * Extract selected entries (single files and/or recursive folders) from a local ZIP file
     * directly into [targetDir], preserving relative subpaths for folders and rejecting zip-slip.
     */
    fun extractZipEntriesLocal(
        zipFile: File,
        selectedInnerPaths: List<String>,
        targetDir: File,
        cancelled: () -> Boolean = { false },
        onProgress: (Int) -> Unit = {},
    ): ArchiveTransferResult {
        if (selectedInnerPaths.isEmpty()) return ArchiveTransferResult()
        val selections = validateSelectedInnerPaths(selectedInnerPaths)
        if (!targetDir.exists()) targetDir.mkdirs()

        var files = 0
        var dirs = 0
        var skipped = 0
        val buffer = ByteArray(COPY_BUFFER_SIZE)

        ZipFile(zipFile).use { zip ->
            val entries = zip.entries()
            while (entries.hasMoreElements()) {
                if (cancelled()) {
                    return ArchiveTransferResult(files, dirs, skipped, cancelled = true)
                }
                val entry = entries.nextElement()
                val safeEntry = normalizeArchiveEntryPath(entry.name)
                if (safeEntry == null) {
                    skipped++
                    continue
                }
                val relOut = matchSelectedOutputRelativePath(safeEntry, selections) ?: continue
                val dest = resolveSafeDestination(targetDir, relOut)
                if (dest == null) {
                    skipped++
                    continue
                }
                if (entry.isDirectory) {
                    if (dest.mkdirs() || dest.isDirectory) dirs++
                } else {
                    dest.parentFile?.mkdirs()
                    zip.getInputStream(entry).use { input ->
                        dest.outputStream().buffered().use { output ->
                            while (true) {
                                if (cancelled()) {
                                    output.close()
                                    runCatching { dest.delete() }
                                    return ArchiveTransferResult(files, dirs, skipped, cancelled = true)
                                }
                                val read = input.read(buffer)
                                if (read <= 0) break
                                output.write(buffer, 0, read)
                            }
                        }
                    }
                    if (entry.time > 0) runCatching { dest.setLastModified(entry.time) }
                    files++
                    onProgress(files)
                }
            }
        }
        return ArchiveTransferResult(files = files, directories = dirs, skipped = skipped)
    }

    /**
     * Safely remove selected entries (and all descendants of selected folders) from a local ZIP
     * file via a temp file + atomic replace. Original file is untouched on error or cancellation.
     */
    fun removeZipEntriesLocal(
        zipFile: File,
        selectedInnerPaths: List<String>,
        cancelled: () -> Boolean = { false },
    ): Int {
        if (selectedInnerPaths.isEmpty()) return 0
        val selections = validateSelectedInnerPaths(selectedInnerPaths)
        val parentDir = zipFile.parentFile ?: throw IOException("无法定位归档目录：${zipFile.path}")
        val tempFile = File.createTempFile(".yusu_zip_rm_", ".tmp", parentDir)
        var removed = 0
        var completed = false
        try {
            val buffer = ByteArray(COPY_BUFFER_SIZE)
            ZipFile(zipFile).use { zip ->
                ZipOutputStream(tempFile.outputStream().buffered()).use { zos ->
                    val entries = zip.entries()
                    while (entries.hasMoreElements()) {
                        if (cancelled()) {
                            return 0
                        }
                        val entry = entries.nextElement()
                        val safeEntry = normalizeArchiveEntryPath(entry.name)
                        if (safeEntry != null && matchSelectedOutputRelativePath(safeEntry, selections) != null) {
                            removed++
                            continue
                        }
                        copyZipEntry(zip, entry, zos, buffer)
                    }
                }
            }
            if (!cancelled()) {
                replaceFileAtomically(tempFile, zipFile)
                completed = true
            }
        } finally {
            if (!completed) runCatching { tempFile.delete() }
        }
        return if (completed) removed else 0
    }

    /**
     * Move selected entries out of a local ZIP file into [targetDir]:
     * extracts first, and removes from the ZIP only after extraction succeeds cleanly.
     */
    fun moveZipEntriesOutLocal(
        zipFile: File,
        selectedInnerPaths: List<String>,
        targetDir: File,
        cancelled: () -> Boolean = { false },
        onProgress: (Int) -> Unit = {},
    ): ArchiveTransferResult {
        val extracted = extractZipEntriesLocal(zipFile, selectedInnerPaths, targetDir, cancelled, onProgress)
        if (extracted.cancelled || cancelled()) return extracted
        if (extracted.files == 0 && extracted.directories == 0) return extracted
        val removed = removeZipEntriesLocal(zipFile, selectedInnerPaths, cancelled)
        return extracted.copy(removedFromArchive = removed, cancelled = cancelled())
    }

    private data class StagedZipInput(
        val entryName: String,
        val file: File,
        val isDirectory: Boolean,
    )

    /**
     * Add local files and/or recursive folders into [zipFile] under [targetSubdir] (empty string
     * for archive root). Replaces existing entries with the same archive path without duplicates.
     * Uses a temp file + atomic replace so the original archive is never corrupted on failure.
     */
    fun addFilesToZipLocal(
        zipFile: File,
        targetSubdir: String,
        sources: List<File>,
        cancelled: () -> Boolean = { false },
        onProgress: (Int) -> Unit = {},
    ): ArchiveTransferResult {
        if (sources.isEmpty()) return ArchiveTransferResult()
        val safeSubdir = normalizeArchiveSubdir(targetSubdir)
            ?: throw IllegalArgumentException("非法归档目标子路径：$targetSubdir")
        val prefix = if (safeSubdir.isEmpty()) "" else "$safeSubdir/"
        val zipCanon = zipFile.canonicalFile

        val inputs = mutableListOf<StagedZipInput>()
        val visited = HashSet<File>()
        var skipped = 0

        fun collect(file: File, relPath: String) {
            if (cancelled()) return
            if (Files.isSymbolicLink(file.toPath())) {
                skipped++
                return
            }
            val canon = file.canonicalFile
            if (canon == zipCanon) {
                throw IOException("不能将归档文件添加到其自身中")
            }
            if (!visited.add(canon)) {
                skipped++
                return
            }
            val safeEntry = normalizeArchiveEntryPath(prefix + relPath)
            if (safeEntry == null) {
                skipped++
                return
            }
            if (file.isDirectory) {
                inputs += StagedZipInput("$safeEntry/", file, isDirectory = true)
                val children = file.listFiles()?.sortedBy { it.name.lowercase() }.orEmpty()
                for (child in children) {
                    if (cancelled()) return
                    collect(child, "$relPath/${child.name}")
                }
            } else if (file.isFile) {
                inputs += StagedZipInput(safeEntry, file, isDirectory = false)
            } else {
                skipped++
            }
        }

        for (src in sources) {
            if (cancelled()) return ArchiveTransferResult(skipped = skipped, cancelled = true)
            if (!src.exists()) {
                skipped++
                continue
            }
            collect(src, src.name)
        }
        if (cancelled()) return ArchiveTransferResult(skipped = skipped, cancelled = true)
        if (inputs.isEmpty()) return ArchiveTransferResult(skipped = skipped)

        val overwrittenKeys = inputs.map { it.entryName.trimEnd('/') }.toHashSet()
        val parentDir = zipFile.parentFile ?: throw IOException("无法定位归档目录：${zipFile.path}")
        val tempFile = File.createTempFile(".yusu_zip_add_", ".tmp", parentDir)
        var filesAdded = 0
        var dirsAdded = 0
        var completed = false

        try {
            val buffer = ByteArray(COPY_BUFFER_SIZE)
            ZipFile(zipFile).use { zip ->
                ZipOutputStream(tempFile.outputStream().buffered()).use { zos ->
                    // 1. Copy existing entries that are not being replaced.
                    val existing = zip.entries()
                    while (existing.hasMoreElements()) {
                        if (cancelled()) return ArchiveTransferResult(skipped = skipped, cancelled = true)
                        val entry = existing.nextElement()
                        val key = normalizeArchiveEntryPath(entry.name)
                        if (key != null && key in overwrittenKeys) continue
                        copyZipEntry(zip, entry, zos, buffer)
                    }
                    // 2. Write newly added directories and files.
                    for (item in inputs) {
                        if (cancelled()) return ArchiveTransferResult(skipped = skipped, cancelled = true)
                        val newEntry = ZipEntry(item.entryName).apply {
                            val mtime = item.file.lastModified()
                            if (mtime > 0) time = mtime
                        }
                        zos.putNextEntry(newEntry)
                        if (item.isDirectory) {
                            zos.closeEntry()
                            dirsAdded++
                        } else {
                            item.file.inputStream().buffered().use { input ->
                                while (true) {
                                    if (cancelled()) {
                                        return ArchiveTransferResult(skipped = skipped, cancelled = true)
                                    }
                                    val read = input.read(buffer)
                                    if (read <= 0) break
                                    zos.write(buffer, 0, read)
                                }
                            }
                            zos.closeEntry()
                            filesAdded++
                            onProgress(filesAdded)
                        }
                    }
                }
            }
            if (!cancelled()) {
                replaceFileAtomically(tempFile, zipFile)
                completed = true
            }
        } finally {
            if (!completed) runCatching { tempFile.delete() }
        }
        return ArchiveTransferResult(
            files = filesAdded,
            directories = dirsAdded,
            skipped = skipped,
            cancelled = !completed,
        )
    }

    /**
     * Move local files/folders into [zipFile] at [targetSubdir]:
     * deletes sources ONLY after the ZIP write and atomic replace succeed completely.
     */
    fun moveFilesIntoZipLocal(
        zipFile: File,
        targetSubdir: String,
        sources: List<File>,
        cancelled: () -> Boolean = { false },
        onProgress: (Int) -> Unit = {},
    ): ArchiveTransferResult {
        val result = addFilesToZipLocal(zipFile, targetSubdir, sources, cancelled, onProgress)
        if (result.cancelled || cancelled()) return result
        if (result.files > 0 || result.directories > 0) {
            for (src in sources) {
                runCatching { src.deleteRecursively() }
            }
        }
        return result
    }

    private fun copyZipEntry(
        zip: ZipFile,
        entry: ZipEntry,
        zos: ZipOutputStream,
        buffer: ByteArray,
    ) {
        val copy = ZipEntry(entry.name).apply {
            if (entry.time > 0) time = entry.time
            entry.comment?.let { comment = it }
            entry.extra?.let { extra = it }
            if (entry.method == ZipEntry.STORED && entry.size >= 0 && entry.crc >= 0 &&
                entry.compressedSize == entry.size
            ) {
                method = ZipEntry.STORED
                size = entry.size
                compressedSize = entry.compressedSize
                crc = entry.crc
            }
        }
        zos.putNextEntry(copy)
        if (!entry.isDirectory) {
            zip.getInputStream(entry).use { input ->
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    zos.write(buffer, 0, read)
                }
            }
        }
        zos.closeEntry()
    }

    private fun replaceFileAtomically(tempFile: File, targetFile: File) {
        try {
            Files.move(
                tempFile.toPath(),
                targetFile.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (_: Exception) {
            Files.move(
                tempFile.toPath(),
                targetFile.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
            )
        }
    }

    // ---- Android root-aware bridges ----

    /**
     * Extract (or move) selected virtual entries from [archivePath] into [targetDir].
     * Works transparently for both directly accessible storage and root-only paths, and
     * supports both writable ZIP archives (copy + move) and read-only archives (copy only).
     */
    fun transferFromArchive(
        archivePath: String,
        selectedInnerPaths: List<String>,
        targetDir: String,
        move: Boolean,
        cacheDir: File,
        cancelled: () -> Boolean = { false },
        onProgress: (Int) -> Unit = {},
    ): ArchiveTransferResult {
        if (selectedInnerPaths.isEmpty()) return ArchiveTransferResult()
        val writable = isWritableArchive(archivePath)
        if (move && !writable) {
            throw UnsupportedOperationException("暂不支持从只读归档格式移动（请使用复制/解压）")
        }
        val kind = FileViewerRepository.archiveKind(archivePath)
        if (kind == FileViewerRepository.ArchiveKind.RAR) {
            throw UnsupportedOperationException("当前构建不支持 RAR 格式")
        }

        if (writable) {
            val directArchive = File(archivePath)
            val archiveDirectOk = directArchive.isFile && directArchive.canRead() && (!move || directArchive.canWrite())
            val directTarget = File(targetDir)
            val targetDirectOk = directTarget.isDirectory && directTarget.canWrite()

            if (archiveDirectOk && targetDirectOk) {
                return if (move) {
                    moveZipEntriesOutLocal(directArchive, selectedInnerPaths, directTarget, cancelled, onProgress)
                } else {
                    extractZipEntriesLocal(directArchive, selectedInnerPaths, directTarget, cancelled, onProgress)
                }
            }

            // Root-staged path: stage archive and/or output directory in app cache.
            val stagedArchive: File? = if (archiveDirectOk) null else {
                FileViewerRepository.copyToCache(archivePath, cacheDir, "arc-stage", 512L * 1024 * 1024, "zip")
            }
            val stagedOutDir: File? = if (targetDirectOk) null else {
                File(cacheDir, "fm-arc-out/${UUID.randomUUID()}").apply { mkdirs() }
            }
            val workZip = stagedArchive ?: directArchive
            val workOut = stagedOutDir ?: directTarget
            return try {
                val extracted = extractZipEntriesLocal(workZip, selectedInnerPaths, workOut, cancelled, onProgress)
                if (extracted.cancelled || cancelled()) return extracted

                if (stagedOutDir != null && (extracted.files > 0 || extracted.directories > 0)) {
                    val copyErr = copyDirectoryContentsRoot(stagedOutDir, targetDir)
                    if (copyErr != null) throw IOException("写入目标目录失败：$copyErr")
                }

                if (move && (extracted.files > 0 || extracted.directories > 0)) {
                    val removed = removeZipEntriesLocal(workZip, selectedInnerPaths, cancelled)
                    if (!cancelled() && stagedArchive != null) {
                        val replaceErr = replaceArchiveFileRoot(stagedArchive, archivePath)
                        if (replaceErr != null) throw IOException("更新归档文件失败：$replaceErr")
                    }
                    extracted.copy(removedFromArchive = removed, cancelled = cancelled())
                } else {
                    extracted
                }
            } finally {
                stagedArchive?.let { runCatching { it.delete() } }
                stagedOutDir?.let { runCatching { it.deleteRecursively() } }
            }
        }

        // Read-only non-ZIP archive (tar, tar.gz, tar.bz2, tar.xz, 7z, single compressed): copy/extract only.
        val selections = validateSelectedInnerPaths(selectedInnerPaths)
        val allItems = FileViewerRepository.listArchive(archivePath, cacheDir, limit = 100_000)
        val matched = allItems.mapNotNull { item ->
            val safeEntry = normalizeArchiveEntryPath(item.name) ?: return@mapNotNull null
            val relOut = matchSelectedOutputRelativePath(safeEntry, selections) ?: return@mapNotNull null
            Triple(item, safeEntry, relOut)
        }
        val directTarget = File(targetDir)
        val targetDirectOk = directTarget.isDirectory && directTarget.canWrite()
        val stagedOutDir = if (targetDirectOk) null else File(cacheDir, "fm-arc-out/${UUID.randomUUID()}").apply { mkdirs() }
        val workOut = stagedOutDir ?: directTarget
        var files = 0
        var dirs = 0
        var skipped = 0
        return try {
            for ((item, _, relOut) in matched) {
                if (cancelled()) return ArchiveTransferResult(files, dirs, skipped, cancelled = true)
                val dest = resolveSafeDestination(workOut, relOut)
                if (dest == null) {
                    skipped++
                    continue
                }
                if (item.directory) {
                    if (dest.mkdirs() || dest.isDirectory) dirs++
                } else {
                    dest.parentFile?.mkdirs()
                    val extractedTmp = FileViewerRepository.extractEntry(
                        path = archivePath,
                        entryName = item.name,
                        cacheDir = cacheDir,
                        maxBytes = 512 * 1024 * 1024,
                    )
                    try {
                        replaceFileAtomically(extractedTmp, dest)
                    } finally {
                        runCatching { extractedTmp.delete() }
                    }
                    files++
                    onProgress(files)
                }
            }
            if (stagedOutDir != null && (files > 0 || dirs > 0)) {
                val copyErr = copyDirectoryContentsRoot(stagedOutDir, targetDir)
                if (copyErr != null) throw IOException("写入目标目录失败：$copyErr")
            }
            ArchiveTransferResult(files = files, directories = dirs, skipped = skipped)
        } finally {
            stagedOutDir?.let { runCatching { it.deleteRecursively() } }
        }
    }

    /**
     * Copy or move normal filesystem [sourcePaths] into [destArchivePath] at [destSubdir].
     * For [move] == true, source files are deleted ONLY after the archive write succeeds.
     */
    fun transferIntoArchive(
        sourcePaths: List<String>,
        destArchivePath: String,
        destSubdir: String,
        move: Boolean,
        cacheDir: File,
        cancelled: () -> Boolean = { false },
        onProgress: (Int) -> Unit = {},
    ): ArchiveTransferResult {
        if (sourcePaths.isEmpty()) return ArchiveTransferResult()
        if (!isWritableArchive(destArchivePath)) {
            throw UnsupportedOperationException("仅支持向 ZIP 类归档写入文件")
        }
        val normalizedDestArchive = FileManagerRepository.resolveLink(destArchivePath)
        for (src in sourcePaths) {
            if (FileManagerRepository.resolveLink(src) == normalizedDestArchive) {
                throw IOException("不能将归档文件添加到其自身中")
            }
        }

        val directArchive = File(destArchivePath)
        val archiveDirectOk = directArchive.isFile && directArchive.canRead() && directArchive.canWrite()
        val directSources = sourcePaths.map { File(it) }
        val sourcesDirectOk = directSources.all { it.exists() && it.canRead() }

        if (archiveDirectOk && sourcesDirectOk) {
            val result = addFilesToZipLocal(directArchive, destSubdir, directSources, cancelled, onProgress)
            if (move && !result.cancelled && !cancelled() && (result.files > 0 || result.directories > 0)) {
                for (src in sourcePaths) {
                    FileManagerRepository.delete(src)
                }
            }
            return result
        }

        // Root-staged path: stage archive and/or unreadable sources in cache.
        val stagedArchive: File? = if (archiveDirectOk) null else {
            FileViewerRepository.copyToCache(destArchivePath, cacheDir, "arc-stage", 512L * 1024 * 1024, "zip")
        }
        val stagedSrcRoot: File? = if (sourcesDirectOk) null else {
            File(cacheDir, "fm-arc-in/${UUID.randomUUID()}").apply { mkdirs() }
        }
        return try {
            val effectiveSources = if (stagedSrcRoot == null) {
                directSources
            } else {
                sourcePaths.map { src ->
                    val name = src.trimEnd('/').substringAfterLast('/')
                    val stagedTarget = File(stagedSrcRoot, name)
                    val copyErr = FileManagerRepository.copy(src, stagedTarget.absolutePath)
                    if (copyErr != null) throw IOException("读取源文件失败：$copyErr")
                    stagedTarget
                }
            }
            val workZip = stagedArchive ?: directArchive
            val result = addFilesToZipLocal(workZip, destSubdir, effectiveSources, cancelled, onProgress)
            if (result.cancelled || cancelled()) return result

            if (stagedArchive != null && (result.files > 0 || result.directories > 0)) {
                val replaceErr = replaceArchiveFileRoot(stagedArchive, destArchivePath)
                if (replaceErr != null) throw IOException("写入归档文件失败：$replaceErr")
            }
            if (move && (result.files > 0 || result.directories > 0)) {
                for (src in sourcePaths) {
                    FileManagerRepository.delete(src)
                }
            }
            result
        } finally {
            stagedArchive?.let { runCatching { it.delete() } }
            stagedSrcRoot?.let { runCatching { it.deleteRecursively() } }
        }
    }

    /** Delete selected entries inside a writable ZIP archive (supports root-only paths too). */
    fun deleteArchiveEntries(
        archivePath: String,
        selectedInnerPaths: List<String>,
        cacheDir: File,
        cancelled: () -> Boolean = { false },
    ): Int {
        if (selectedInnerPaths.isEmpty()) return 0
        if (!isWritableArchive(archivePath)) {
            throw UnsupportedOperationException("暂不支持删除只读归档内的条目")
        }
        val directArchive = File(archivePath)
        if (directArchive.isFile && directArchive.canRead() && directArchive.canWrite()) {
            return removeZipEntriesLocal(directArchive, selectedInnerPaths, cancelled)
        }
        val staged = FileViewerRepository.copyToCache(archivePath, cacheDir, "arc-stage", 512L * 1024 * 1024, "zip")
        return try {
            val removed = removeZipEntriesLocal(staged, selectedInnerPaths, cancelled)
            if (!cancelled() && removed > 0) {
                val replaceErr = replaceArchiveFileRoot(staged, archivePath)
                if (replaceErr != null) throw IOException("更新归档文件失败：$replaceErr")
            }
            removed
        } finally {
            runCatching { staged.delete() }
        }
    }

    private fun copyDirectoryContentsRoot(stagedDir: File, targetDir: String): String? {
        FileManagerRepository.mkdir(targetDir)
        val children = stagedDir.listFiles().orEmpty()
        for (child in children) {
            val dest = FileManagerRepository.joinPath(targetDir, child.name)
            val err = FileManagerRepository.copy(child.absolutePath, dest)
            if (err != null) return err
        }
        return null
    }

    private fun replaceArchiveFileRoot(stagedZip: File, destArchivePath: String): String? {
        val parent = FileManagerRepository.parent(destArchivePath)
        val siblingTmp = FileManagerRepository.joinPath(parent, ".yusu_arc_${UUID.randomUUID()}.tmp")
        val copyErr = FileManagerRepository.copy(stagedZip.absolutePath, siblingTmp)
        if (copyErr != null) {
            FileManagerRepository.delete(siblingTmp)
            return copyErr
        }
        val moveErr = FileManagerRepository.move(siblingTmp, destArchivePath)
        if (moveErr != null) {
            FileManagerRepository.delete(siblingTmp)
            return moveErr
        }
        return null
    }
}
