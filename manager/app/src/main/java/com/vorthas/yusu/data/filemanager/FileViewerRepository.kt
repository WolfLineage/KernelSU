package com.vorthas.yusu.data.filemanager

import android.database.sqlite.SQLiteDatabase
import java.io.File
import java.io.InputStream
import java.util.Locale
import java.util.UUID
import java.util.zip.ZipFile

/**
 * Native, bounded readers for the file viewer. Nothing here holds a whole large file in
 * memory: archives are streamed, SQLite databases are copied to a bounded cache file, and
 * binary headers are parsed from a fixed-size prefix.
 */
object FileViewerRepository {

    /**
     * Virtual path used when browsing inside an archive from the file manager panes:
     * "<archive real path>!\u0000!<directory inside archive>". The NUL separator can never
     * occur in a real path, so the two halves are unambiguous and the whole thing rides on
     * the existing pane history (back/forward/up) as a normal path string.
     */
    private const val ARCHIVE_SEP = "\u0000"
    fun archiveVirtualPath(archive: String, dir: String): String = archive + ARCHIVE_SEP + dir.trim('/')
    fun parseArchiveVirtual(path: String): Pair<String, String>? {
        val i = path.indexOf(ARCHIVE_SEP)
        return if (i >= 0) path.substring(0, i) to path.substring(i + 1) else null
    }

    data class ArchiveItem(val name: String, val size: Long, val directory: Boolean)

    enum class ArchiveKind { ZIP, TAR, GZIP, BZIP2, XZ, SEVENZ, RAR }

    private val archiveSuffixes: List<Pair<String, ArchiveKind>> = listOf(
        ".zip" to ArchiveKind.ZIP, ".apk" to ArchiveKind.ZIP, ".apks" to ArchiveKind.ZIP,
        ".apkm" to ArchiveKind.ZIP, ".jar" to ArchiveKind.ZIP, ".aar" to ArchiveKind.ZIP,
        ".war" to ArchiveKind.ZIP, ".xapk" to ArchiveKind.ZIP, ".mtz" to ArchiveKind.ZIP,
        ".tar.gz" to ArchiveKind.GZIP, ".tgz" to ArchiveKind.GZIP, ".tar" to ArchiveKind.TAR,
        ".gz" to ArchiveKind.GZIP, ".gzip" to ArchiveKind.GZIP,
        ".tar.bz2" to ArchiveKind.BZIP2, ".tbz2" to ArchiveKind.BZIP2, ".bz2" to ArchiveKind.BZIP2,
        ".tar.xz" to ArchiveKind.XZ, ".txz" to ArchiveKind.XZ, ".xz" to ArchiveKind.XZ,
        ".7z" to ArchiveKind.SEVENZ, ".rar" to ArchiveKind.RAR,
    )

    private val duplicateZipSuffixRegex =
        Regex("\\.(apk|apks|apkm|xapk|zip|jar|aar|mtz)(\\.\\d+|\\.bak|\\.orig|\\.tmp)+$")

    /** Suffixes directly recognized by the native Rust archive engine (`format.rs`). */
    private fun hasNativeArchiveSuffix(path: String): Boolean {
        val name = path.substringAfterLast('/').substringAfterLast('\\').lowercase()
        return archiveSuffixes.any { (suffix, _) -> suffix != ".apkm" && name.endsWith(suffix) }
    }

    fun archiveKind(path: String): ArchiveKind? {
        val name = path.substringAfterLast('/').substringAfterLast('\\').lowercase()
        archiveSuffixes.firstOrNull { name.endsWith(it.first) }?.second?.let { return it }
        if (duplicateZipSuffixRegex.containsMatchIn(name)) return ArchiveKind.ZIP
        return null
    }

    private fun sniffMagicBytes(head: ByteArray): ArchiveKind? {
        fun prefix(vararg values: Int): Boolean =
            head.size >= values.size && values.indices.all { (head[it].toInt() and 0xFF) == values[it] }
        return when {
            prefix(0x50, 0x4B, 0x03, 0x04) || prefix(0x50, 0x4B, 0x05, 0x06) ||
                prefix(0x50, 0x4B, 0x07, 0x08) -> ArchiveKind.ZIP
            prefix(0x37, 0x7A, 0xBC, 0xAF, 0x27, 0x1C) -> ArchiveKind.SEVENZ
            prefix(0x1F, 0x8B) -> ArchiveKind.GZIP
            prefix(0xFD, 0x37, 0x7A, 0x58, 0x5A, 0x00) -> ArchiveKind.XZ
            prefix(0x42, 0x5A, 0x68) -> ArchiveKind.BZIP2
            prefix(0x52, 0x61, 0x72, 0x21) -> ArchiveKind.RAR
            head.size >= 262 && String(head, 257, 5, Charsets.US_ASCII) == "ustar" -> ArchiveKind.TAR
            else -> null
        }
    }

    /** Sniff archive kind from a local file's magic header bytes. */
    fun sniffArchiveKind(file: File): ArchiveKind? = runCatching {
        if (!file.isFile || !file.canRead()) return@runCatching null
        val buf = ByteArray(264)
        val n = file.inputStream().use { it.read(buf) }
        if (n <= 0) null else sniffMagicBytes(buf.copyOf(n))
    }.getOrNull()

    /** Sniff archive kind from any path (including root-only paths). */
    fun sniffArchiveKind(path: String): ArchiveKind? = runCatching {
        val direct = File(path)
        if (direct.isFile && direct.canRead()) return@runCatching sniffArchiveKind(direct)
        val head = FileManagerRepository.readHeader(path, 264)
        if (head.isEmpty()) null else sniffMagicBytes(head)
    }.getOrNull()

    private fun canonicalHintFor(kind: ArchiveKind): String = when (kind) {
        ArchiveKind.ZIP -> "archive.zip"
        ArchiveKind.TAR -> "archive.tar"
        ArchiveKind.GZIP -> "archive.gz"
        ArchiveKind.BZIP2 -> "archive.bz2"
        ArchiveKind.XZ -> "archive.xz"
        ArchiveKind.SEVENZ -> "archive.7z"
        ArchiveKind.RAR -> "archive.rar"
    }

    private fun resolveNativeHint(local: File, pathHint: String): Pair<ArchiveKind?, String> {
        val kind = archiveKind(pathHint) ?: sniffArchiveKind(local)
        val effectiveHint = when {
            hasNativeArchiveSuffix(pathHint) -> pathHint
            kind != null -> canonicalHintFor(kind)
            else -> pathHint
        }
        return kind to effectiveHint
    }

    private fun listZipJvm(local: File, limit: Int): List<ArchiveItem> {
        ZipFile(local).use { zip ->
            val out = ArrayList<ArchiveItem>()
            val entries = zip.entries()
            while (entries.hasMoreElements() && out.size < limit) {
                val e = entries.nextElement()
                out += ArchiveItem(e.name, e.size, e.isDirectory)
            }
            return out
        }
    }

    private fun extractZipEntryJvm(local: File, entryName: String, target: File, maxBytes: Int) {
        ZipFile(local).use { zip ->
            val entry = zip.getEntry(entryName)
                ?: error("归档中找不到条目：$entryName")
            if (entry.isDirectory) error("条目是目录：$entryName")
            zip.getInputStream(entry).use { input ->
                target.outputStream().use { output -> copyBounded(input, output, maxBytes) }
            }
        }
    }

    internal fun isTarVariant(path: String): Boolean {
        val name = path.substringAfterLast('/').lowercase()
        return listOf(".tar.gz", ".tgz", ".tar.bz2", ".tbz2", ".tar.xz", ".txz").any { name.endsWith(it) }
    }

    /** Archive file name without its (possibly compound) extension, e.g. `a.tar.gz` -> `a`. */
    internal fun archiveBaseName(path: String): String {
        val base = path.substringAfterLast('/').substringAfterLast('\\')
        val lower = base.lowercase()
        val suffix = archiveSuffixes.firstOrNull { lower.endsWith(it.first) }?.first
        val stripped = (if (suffix != null) base.dropLast(suffix.length) else base).trim()
        return if (stripped.isBlank() || stripped == "." || stripped == "..") "archive" else stripped
    }

    internal fun singleEntryName(path: String): String = archiveBaseName(path).ifBlank { "entry.bin" }

    internal fun isSingleCompressed(path: String): Boolean =
        archiveKind(path) in setOf(ArchiveKind.GZIP, ArchiveKind.BZIP2, ArchiveKind.XZ) && !isTarVariant(path)

    /**
     * List entries of an archive via the Rust `yscore` archive engine. Directly readable
     * files are opened in-place; privileged paths are staged to cache first.
     */
    fun listArchive(path: String, cacheDir: File, limit: Int = 2000): List<ArchiveItem> {
        if (archiveKind(path) == ArchiveKind.RAR) error("当前构建不支持 RAR 格式")
        if (isSingleCompressed(path)) return listOf(ArchiveItem(singleEntryName(path), -1L, false))
        val direct = File(path)
        if (direct.isFile && direct.canRead()) {
            return listArchiveLocal(direct, path, limit)
        }
        val local = copyToCache(path, cacheDir, "arc", 512L * 1024 * 1024)
        return try {
            listArchiveLocal(local, path, limit)
        } finally {
            runCatching { local.delete() }
        }
    }

    internal fun listArchiveLocal(local: File, pathHint: String, limit: Int = 2000): List<ArchiveItem> {
        val (kind, effectiveHint) = resolveNativeHint(local, pathHint)
        if (kind == ArchiveKind.RAR) error("当前构建不支持 RAR 格式")
        return runCatching {
            NativeArchive.nativeListLocal(local.absolutePath, effectiveHint, limit)
                .map { ArchiveItem(it.name, it.size, it.isDirectory) }
        }.recoverCatching { nativeErr ->
            if (kind == ArchiveKind.ZIP) listZipJvm(local, limit) else throw nativeErr
        }.getOrThrow()
    }

    private fun safeFileName(name: String): String {
        val base = name.replace('\\', '/')
            .substringAfterLast('/')
            .filter { it.isLetterOrDigit() || it in ".-_" }
        if (base.isBlank()) return "entry.bin"
        if (base.length <= 80) return base
        val dot = base.lastIndexOf('.')
        if (dot > 0 && base.length - dot <= 16) {
            val ext = base.substring(dot)
            return base.take(80 - ext.length) + ext
        }
        return base.take(80)
    }

    /**
     * Extract one entry into the app cache, bounded to 32 MB. The returned file can be fed
     * to the ordinary text/image viewers, so archive preview reuses the native viewers.
     */
    fun extractEntry(path: String, entryName: String, cacheDir: File, maxBytes: Int = 32 * 1024 * 1024): File {
        if (archiveKind(path) == ArchiveKind.RAR) error("当前构建不支持 RAR 格式")
        val target = File(cacheDir, "fm-archive/${UUID.randomUUID()}/${safeFileName(entryName)}")
        target.parentFile?.mkdirs()
        val direct = File(path)
        if (direct.isFile && direct.canRead()) {
            return extractEntryLocal(direct, path, entryName, target, maxBytes)
        }
        val local = copyToCache(path, cacheDir, "arc", 512L * 1024 * 1024)
        return try {
            extractEntryLocal(local, path, entryName, target, maxBytes)
        } finally {
            runCatching { local.delete() }
        }
    }

    internal fun extractEntryLocal(
        local: File,
        pathHint: String,
        entryName: String,
        target: File,
        maxBytes: Int = 32 * 1024 * 1024,
    ): File {
        val (kind, effectiveHint) = resolveNativeHint(local, pathHint)
        if (kind == ArchiveKind.RAR) error("当前构建不支持 RAR 格式")
        runCatching {
            NativeArchive.nativeExtractEntryLocal(
                local.absolutePath,
                effectiveHint,
                entryName,
                target.absolutePath,
                maxBytes.toLong(),
            )
        }.recoverCatching { nativeErr ->
            if (kind == ArchiveKind.ZIP) extractZipEntryJvm(local, entryName, target, maxBytes)
            else throw nativeErr
        }.getOrThrow()
        return target
    }

    private fun copyBounded(input: InputStream, output: java.io.OutputStream, maxBytes: Int) {
        val buffer = ByteArray(64 * 1024)
        var total = 0
        while (total < maxBytes) {
            val want = minOf(buffer.size, maxBytes - total)
            val read = input.read(buffer, 0, want)
            if (read <= 0) break
            output.write(buffer, 0, read)
            total += read
        }
    }

    /** Random-access consumers (SQLite, PdfRenderer) need a local copy. */
    fun copyToCache(
        path: String,
        cacheDir: File,
        prefix: String,
        maxBytes: Long = 256L * 1024 * 1024,
        extension: String = prefix,
    ): File {
        val work = File(cacheDir, "fm-$prefix/${UUID.randomUUID()}.$extension")
        work.parentFile?.mkdirs()
        FileManagerRepository.openStream(path).use { input ->
            work.outputStream().use { output -> copyBounded(input, output, maxBytes.toInt()) }
        }
        return work
    }

    data class SqliteTable(val name: String, val columns: List<String>, val rows: List<List<String?>>)

    /** Copy to cache first: SQLite needs random access, which the root stream cannot provide. */
    fun sqlitePreview(path: String, cacheDir: File, maxBytes: Long = 128L * 1024 * 1024): List<SqliteTable> {
        val work = copyToCache(path, cacheDir, "sqlite", maxBytes)
        val db = SQLiteDatabase.openDatabase(work.path, null, SQLiteDatabase.OPEN_READONLY)
        return try {
            val tables = mutableListOf<String>()
            db.rawQuery(
                "SELECT name FROM sqlite_master WHERE type IN ('table','view') AND name NOT LIKE 'sqlite_%' ORDER BY name",
                null,
            ).use { cursor ->
                while (cursor.moveToNext()) cursor.getString(0)?.let { tables += it }
            }
            tables.take(40).map { table ->
                val columns = mutableListOf<String>()
                val rows = mutableListOf<List<String?>>()
                db.rawQuery("SELECT * FROM \"${table.replace("\"", "\"\"")}\" LIMIT 30", null).use { cursor ->
                    repeat(cursor.columnCount) { columns += cursor.getColumnName(it) }
                    while (cursor.moveToNext()) {
                        rows += List(cursor.columnCount) { index ->
                            if (cursor.isNull(index)) null else runCatching { cursor.getString(index) }.getOrNull()
                        }
                    }
                }
                SqliteTable(table, columns, rows)
            }
        } finally {
            db.close()
            runCatching { work.delete() }
        }
    }

    /** Header-level summary for binary formats; no whole-file read. */
    fun describeBinary(path: String, kind: FileKind): List<String> {
        val head = runCatching { FileManagerRepository.readHeader(path, 64) }.getOrDefault(ByteArray(0))
        fun u16(offset: Int): Int = if (offset + 1 < head.size) {
            (head[offset].toInt() and 0xFF) or ((head[offset + 1].toInt() and 0xFF) shl 8)
        } else 0
        fun u32(offset: Int): Long = if (offset + 3 < head.size) {
            (head[offset].toLong() and 0xFF) or ((head[offset + 1].toLong() and 0xFF) shl 8) or
                ((head[offset + 2].toLong() and 0xFF) shl 16) or ((head[offset + 3].toLong() and 0xFF) shl 24)
        } else 0L
        return when (kind) {
            FileKind.ELF -> {
                val is64 = head.getOrNull(4) == 2.toByte()
                val little = head.getOrNull(5) == 1.toByte()
                val machine = u16(if (is64) 18 else 18)
                listOf(
                    "格式：ELF ${if (is64) "64" else "32"} 位",
                    "字节序：${if (little) "小端 (LE)" else "大端 (BE)"}",
                    "目标架构：${elfMachine(machine)}",
                    "ELF 类型：${elfType(u16(16))}",
                    "程序头表偏移：${if (is64) u32(32) else u32(28)}",
                    "节区头表偏移：${if (is64) u32(40) else u32(32)}",
                )
            }
            FileKind.DEX -> listOf(
                "格式：Dalvik EXECUTABLE",
                "版本：${String(head, 4, minOf(3, maxOf(0, head.size - 4)), Charsets.US_ASCII)}",
                "文件大小：${u32(32)} B",
                "类定义数量：${u32(56)}",
                "方法定义数量：${u32(64)}",
            )
            FileKind.ARCHIVE -> listOf(
                "格式：压缩归档",
                "归档类型：${archiveKind(path)?.name ?: "未知"}",
                "请在归档视图中查看条目",
            )
            else -> listOf(
                "格式：${kind.name}",
                "文件大小：${FileManagerRepository.fileSize(path)} B",
                "下方为二进制十六进制视图（只读、分页）",
            )
        }
    }

    private fun elfMachine(value: Int): String = when (value) {
        0x03 -> "x86"; 0x3E -> "x86-64"; 0x28 -> "ARM"; 0xB7 -> "AArch64"
        0xF3 -> "RISC-V"; 0x08 -> "MIPS"; else -> "0x${value.toString(16).uppercase(Locale.ROOT)}"
    }

    private fun elfType(value: Int): String = when (value) {
        1 -> "可重定位 (REL)"; 2 -> "可执行 (EXEC)"; 3 -> "共享库 (DYN)"; 4 -> "核心转储 (CORE)"
        else -> "0x${value.toString(16).uppercase(Locale.ROOT)}"
    }
}
