package com.vorthas.yusu.data.filemanager

import android.util.Log
import com.topjohnwu.superuser.Shell
import com.topjohnwu.superuser.io.SuFile
import com.topjohnwu.superuser.io.SuFileInputStream
import com.topjohnwu.superuser.io.SuFileOutputStream
import com.vorthas.yusu.ksuApp
import com.vorthas.yusu.ui.util.getRootShell
import org.apache.commons.compress.archivers.ArchiveEntry
import org.apache.commons.compress.archivers.ArchiveInputStream
import org.apache.commons.compress.archivers.ArchiveStreamFactory
import org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry
import org.apache.commons.compress.archivers.sevenz.SevenZFile
import org.apache.commons.compress.archivers.sevenz.SevenZOutputFile
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.Locale

/** A single row in a file-manager pane. */
data class FileEntry(
    val path: String,
    val name: String,
    val isDirectory: Boolean,
    val size: Long,
    val lastModified: Long,
    val mode: String,
    /** Raw symlink target (`ls -l` right-hand side) when this entry is a link. */
    val linkTarget: String? = null,
) {
    val isLink: Boolean get() = linkTarget != null
}

/** Result of an archive extraction, with the number of files written. */
data class ExtractResult(val files: Int, val skipped: Int)

/** Formats offered by the file manager's "compress" action. */
enum class CompressFormat(val extension: String) {
    ZIP(".zip"), TAR(".tar"), SEVEN_Z(".7z"),
}

/** Result of a compression run; a cancelled run deletes its partial output. */
data class CompressResult(val files: Int, val skipped: Int, val cancelled: Boolean)

/** One path to write into a new archive, with its sanitized relative name. */
internal data class CompressSource(
    val name: String,
    val path: String?,
    val isDirectory: Boolean,
    val size: Long,
)

/**
 * Content kind used to select a safe viewer. Sniffed from header bytes first; the file
 * name is only a fallback hint. Binary/archive files must never be handed to a text
 * field: replacing their NUL bytes produces millions of U+FFFD chars and Compose text
 * layout then blocks the main thread indefinitely.
 */
enum class FileKind {
    TEXT, ARCHIVE, ELF, DEX, IMAGE, VIDEO, PDF, SQLITE, BINARY,
}

/** One bounded read. Holds at most `bytes.size` bytes in memory. */
data class FilePage(
    val offset: Long,
    val totalBytes: Long,
    val bytes: ByteArray,
    val text: String,
    val kind: FileKind,
) {
    val atEnd: Boolean get() = offset + bytes.size >= totalBytes

    /** 16 bytes per row with an ASCII column; built only for binary pages. */
    fun hexDump(): String = buildString(bytes.size * 4) {
        for (rowStart in bytes.indices step 16) {
            append(String.format(Locale.ROOT, "%08X  ", offset + rowStart))
            for (i in 0 until 16) {
                val index = rowStart + i
                if (index < bytes.size) {
                    append(String.format(Locale.ROOT, "%02X", bytes[index].toInt() and 0xFF))
                } else {
                    append("  ")
                }
                append(' ')
                if (i == 7) append(' ')
            }
            append(" |")
            for (i in 0 until 16) {
                val index = rowStart + i
                if (index < bytes.size) {
                    val value = bytes[index].toInt() and 0xFF
                    append(if (value in 0x20..0x7E) value.toChar() else '.')
                } else {
                    append(' ')
                }
            }
            append("|\n")
        }
    }
}

/**
 * Root-aware file operations for the built-in file manager.
 *
 * Listing and stream IO go through libsu's SuFile/SuFileInputStream; mutations that would be
 * awkward through the File API (recursive delete, rename across mounts, chmod) go through the
 * existing privileged shell. Every path used in a shell command is single-quoted.
 */
object FileManagerRepository {
    private const val TAG = "FileManagerRepo"

    /** Canonical primary-storage path; avoid the /sdcard symlink so path-derived checks are stable. */
    fun defaultLeft(): String = "/storage/emulated/0"

    fun defaultRight(): String = "/data/adb"

    /** POSIX-style single-quote, safe for interpolation into a shell command. */
    private fun String.shellQuote(): String = "'" + replace("'", "'\\''") + "'"

    /**
     * Shell for all file-manager operations: KsuCli's self-healing root shell (`libysd.so debug su`,
     * falling back to `su` / `sh` only if unavailable). This keeps working even when `su_compat` is
     * disabled, while `exec()` always attaches explicit output lists for libsu 6.0.0.
     */
    private fun fmShell(): Shell = getRootShell()

    /** Bind SuFile to the default root shell so all checks/IO use a privileged session. */
    private fun rootFile(path: String): SuFile = SuFile(path).apply { setShell(fmShell()) }

    private fun modeOf(file: SuFile): String = buildString {
        append(if (file.isDirectory) 'd' else '-')
        append(if (file.canRead()) 'r' else '-')
        append(if (file.canWrite()) 'w' else '-')
        append(if (file.canExecute()) 'x' else '-')
    }

    fun joinPath(directory: String, name: String): String = directory.trimEnd('/') + "/" + name

    fun parent(path: String): String {
        val normalized = path.trimEnd('/').ifEmpty { "/" }
        val slash = normalized.lastIndexOf('/')
        return if (slash <= 0) "/" else normalized.substring(0, slash)
    }

    /** Raw `readlink` target, or null when [path] is not a symlink. */
    fun readLink(path: String): String? = runCatching {
        exec("readlink -- ${path.shellQuote()}").out.firstOrNull()?.trim()?.ifBlank { null }
    }.getOrDefault(null)

    /** Lexically resolve `.`/`..` without touching the filesystem. */
    private fun normalizePath(path: String): String {
        val absolute = path.startsWith("/")
        val parts = mutableListOf<String>()
        for (part in path.split('/')) {
            when (part) {
                "", "." -> Unit
                ".." -> if (parts.isNotEmpty() && parts.last() != "..") {
                    parts.removeAt(parts.lastIndex)
                } else if (!absolute) {
                    parts.add("..")
                }
                else -> parts.add(part)
            }
        }
        return (if (absolute) "/" else "") + parts.joinToString("/")
    }

    /**
     * Follow a symlink chain to its final path. Relative targets are resolved against the
     * link's parent directory. Bounded depth protects against link loops.
     */
    fun resolveLink(path: String, maxDepth: Int = 16): String {
        var current = path
        repeat(maxDepth) {
            val target = readLink(current) ?: return normalizePath(current)
            current = if (target.startsWith("/")) target
            else parent(current).trimEnd('/') + "/" + target
            current = normalizePath(current)
        }
        return current
    }

    /**
     * Run a command on the file-manager shell.
     *
     * IMPORTANT: libsu 6.0.0's `Job.exec()` WITHOUT external output lists loses stdout in
     * this environment (returns code=0 with EMPTY output for every command, even `echo`),
     * while the `Job.to(out, err)` variant works reliably. All shell access in this
     * repository MUST go through this helper.
     */
    private fun exec(vararg cmd: String): Shell.Result {
        val out = mutableListOf<String>()
        val err = mutableListOf<String>()
        return fmShell().newJob().add(*cmd).to(out, err).exec()
    }

    fun list(path: String): List<FileEntry> {
        // Fast path: ONE shell round-trip parses every entry (permissions, size, date,
        // type). The naive per-file SuFile.isDirectory/length/lastModified/canX approach
        // costs ~6 shell round-trips PER ENTRY, which made large folders take seconds.
        // A trailing slash is REQUIRED: `ls -l` does not follow a symlinked argument
        // (/sdcard -> /storage/...), but `/sdcard/` forces traversal into the target.
        val lsTarget = if (path == "/") "/" else path.trimEnd('/') + "/"
        val result = runCatching { exec("ls -Apl -- ${lsTarget.shellQuote()}") }
            .onFailure { Log.d(TAG, "list exec threw: $it") }
            .getOrNull()
        if (result != null) {
            val parsed = result.out.mapNotNull { line -> parseLsLine(line, path) }
            if (result.isSuccess && parsed.isNotEmpty()) return parsed.sortedWith(
                compareBy<FileEntry> { !it.isDirectory }.thenBy { it.name.lowercase() }
            )
        }
        // Fallback: SuFile per-file queries (slow but robust).
        return listFallback(path)
    }

    private val lsLineRegex = Regex(
        // Char class covers every POSIX ls permission letter: x, -, s/S (setgid/setuid),
        // t/T (sticky). Missing lowercase 's' silently dropped every FUSE setgid folder
        // (drwxrws---) on /sdcard.
        "^([\\-dlbcps][rwxstSTxX-]{9})\\s+(\\d+)\\s+(\\S+)\\s+(\\S+)\\s+(\\d+)\\s+(\\d{4}-\\d{2}-\\d{2})\\s+(\\d{2}:\\d{2})\\s+(.+)$"
    )

    /** Parse one `ls -Apl` line relative to [directory]; null for headers/total lines. */
    private fun parseLsLine(line: String, directory: String): FileEntry? {
        val match = lsLineRegex.find(line) ?: return null
        val (perms, links, owner, group, size, date, time, tail) = match.destructured
        // Symlinks render as "name -> target"; keep both the link name and its target.
        val separator = " -> "
        val isLink = perms.startsWith('l')
        val rawName = tail.substringBefore(separator).trim()
        if (rawName.isEmpty()) return null
        val name = rawName.trimEnd('/')
        if (name.isEmpty() || name == "." || name == "..") return null
        val linkTarget = if (isLink && tail.contains(separator)) {
            tail.substringAfter(separator).trim().ifBlank { null }
        } else null
        val isDir = perms.startsWith('d') || rawName.endsWith('/')
        return FileEntry(
            path = directory.trimEnd('/') + "/" + name,
            name = name,
            isDirectory = isDir,
            size = if (isDir) 0L else size.toLongOrNull() ?: 0L,
            lastModified = parseLsDate(date, time),
            mode = perms,
            linkTarget = linkTarget,
        )
    }

    private fun parseLsDate(date: String, time: String): Long = runCatching {
        val localDate = java.time.LocalDate.parse(date)
        val localTime = runCatching { java.time.LocalTime.parse(time) }
            .getOrElse { java.time.LocalTime.MIN }
        java.time.ZonedDateTime.of(localDate, localTime, java.time.ZoneId.systemDefault())
            .toInstant().toEpochMilli()
    }.getOrDefault(0L)

    private fun listFallback(path: String): List<FileEntry> {
        val directory = rootFile(path)
        if (!directory.isDirectory) return emptyList()
        val files = runCatching { directory.listFiles() }.getOrNull() ?: return emptyList()
        return files
            .map { file ->
                FileEntry(
                    path = file.path,
                    name = file.name.ifEmpty { file.path },
                    isDirectory = file.isDirectory,
                    size = if (file.isDirectory) 0L else runCatching { file.length() }.getOrDefault(0L),
                    lastModified = runCatching { file.lastModified() }.getOrDefault(0L),
                    mode = runCatching { modeOf(file) }.getOrDefault("----"),
                    linkTarget = readLink(file.path),
                )
            }
            .sortedWith(compareBy<FileEntry> { !it.isDirectory }.thenBy { it.name.lowercase() })
    }

    /** A search hit with its type pre-resolved, so the UI needs no follow-up stat. */
    data class SearchResult(val path: String, val isDir: Boolean)

    /**
     * Recursive case-insensitive name search under [path], capped at 200 results.
     * Runs find twice (dirs, then everything else) so each hit carries its type —
     * the result consumer may disappear (dialog dismissed) before a follow-up
     * stat could run, which silently cancelled some result taps.
     */
    fun search(path: String, query: String): List<SearchResult> {
        if (query.isBlank()) return emptyList()
        // Sanitize the glob: keep letters/digits/CJK/spaces/dots/dashes/underscores only.
        val escaped = query.filter { it.isLetterOrDigit() || it in " .-_（）()中文" || it.code > 0x2E7F }.trim()
        if (escaped.isEmpty()) return emptyList()
        // toybox find does NOT follow a symlinked starting point (/sdcard -> /storage/...),
        // so resolve the real path first and search there.
        val realPath = runCatching {
            exec("realpath ${path.shellQuote()}").out.firstOrNull()?.trim().orEmpty()
        }.getOrElse {
            logFailure("realpath $path", it)
            ""
        }.ifBlank { path.trimEnd('/') }
        val cap = "head -n 200"
        val dirCmd = "find ${realPath.shellQuote()} -maxdepth 6 -type d -iname '*$escaped*' 2>/dev/null | $cap"
        val fileCmd = "find ${realPath.shellQuote()} -maxdepth 6 ! -type d -iname '*$escaped*' 2>/dev/null | $cap"
        val dirs = runCatching { exec(dirCmd).out }.getOrElse { logFailure("search '$query'", it); return emptyList() }
        val files = runCatching { exec(fileCmd).out }.getOrDefault(emptyList())
        // Map results back to the user-facing path (e.g. keep /sdcard prefix instead of
        // /storage/emulated/0) so result rows read the same as the file list.
        val display = path.trimEnd('/')
        fun rewrite(list: List<String>) = if (realPath != display) {
            list.map { it.replaceFirst(realPath, display) }
        } else list
        return (rewrite(dirs).map { SearchResult(it, true) } +
            rewrite(files).map { SearchResult(it, false) })
            .filter { it.path.isNotBlank() }
            .take(200)
    }

/** Structured outcome of an APK install, so the UI can react per failure type. */
sealed class InstallResult {
    data object Success : InstallResult()
    /** System server could not read the file (FUSE/private dir). */
    data class Unreadable(val detail: String) : InstallResult()
    /** Installed version is newer than the APK; pass [allowDowngrade] to retry with -d. */
    data class Downgrade(val detail: String, val allowDowngrade: Boolean = false) : InstallResult()
    /** Target app is currently running; [forceStop] retries after stopping it. */
    data class AppRunning(val packageName: String, val detail: String, val forceStop: Boolean = false) : InstallResult()
    data class SignatureMismatch(val detail: String) : InstallResult()
    data class InsufficientStorage(val detail: String) : InstallResult()
    data class ParseFailed(val detail: String) : InstallResult()
    data class Failed(val code: String?, val detail: String) : InstallResult()
}

    /** Install an APK through the root package manager. */
    fun installApk(path: String, allowDowngrade: Boolean = false, forceStop: Boolean = false): InstallResult {
        // system_server cannot read APKs from FUSE paths (/sdcard, Android/data/...):
        // "System server has no access to read file context u:object_r:fuse:s0".
        // Copy into /data/local/tmp (which pm can read) and install from there.
        val staged = "/data/local/tmp/yusu_install_${System.currentTimeMillis()}.apk"
        val stagedOk = runCatching {
            exec("cp -- ${path.shellQuote()} ${staged.shellQuote()} && chmod 0644 ${staged.shellQuote()}")
        }.getOrNull()?.isSuccess == true
        if (!stagedOk) {
            exec("rm -f ${staged.shellQuote()}")
            return InstallResult.Unreadable("Cannot read APK (FUSE/private dir)")
        }

        // Stop the target app when requested, so an in-use APK can be replaced.
        if (forceStop) {
            apkInfo(path, ksuApp.cacheDir, ksuApp.packageManager)?.packageName?.let { pkg ->
                if (pkg.isNotBlank()) runCatching { exec("am force-stop ${pkg.shellQuote()}") }
            }
        }

        val flag = if (allowDowngrade) "-d" else ""
        val command = buildString {
            append("pm install -r --user 0 ")
            if (flag.isNotEmpty()) append("$flag ")
            append("-- ${staged.shellQuote()} 2>&1")
        }
        val result = runCatching { exec(command) }
            .getOrElse { return InstallResult.Failed(null, it.message ?: "Install failed") }
        exec("rm -f ${staged.shellQuote()}")

        val output = (result.out + result.err).joinToString("\n").trim()
        val code = Regex("Failure\\s*\\[(INSTALL_FAILED_[A-Z0-9_]+)\\]", RegexOption.IGNORE_CASE)
            .find(output)?.groupValues?.get(1)
        val detail = output.lineSequence().lastOrNull { it.isNotBlank() }?.take(300) ?: ""
        return when {
            output.contains("Success", ignoreCase = true) && result.isSuccess -> InstallResult.Success
            code == "INSTALL_FAILED_VERSION_DOWNGRADE" -> InstallResult.Downgrade(detail)
            code == "INSTALL_FAILED_UPDATE_INCOMPATIBLE" || code == "INSTALL_FAILED_SIGNATURE_MISMATCH" ->
                InstallResult.SignatureMismatch(detail)
            code == "INSTALL_FAILED_INSUFFICIENT_STORAGE" -> InstallResult.InsufficientStorage(detail)
            code?.contains("PARSE") == true || code == "INSTALL_FAILED_INVALID_APK" -> InstallResult.ParseFailed(detail)
            code == "INSTALL_FAILED_USER_RESTRICTED" || code == "INSTALL_FAILED_VERIFICATION_FAILURE" ->
                InstallResult.Failed(code, detail)
            else -> InstallResult.Failed(code, detail)
        }
    }

    /**
     * Parse APK metadata. Package archives in privileged locations are not readable by
     * the app process, so the file is first streamed into [cacheDir] and parsed there.
     * Returns null when the archive cannot be read/parsed.
     */
    fun apkInfo(path: String, cacheDir: File, pm: android.content.pm.PackageManager): ApkInfo? =
        runCatching {
            val tmp = File.createTempFile("ysu_apk", ".apk", cacheDir.apply { mkdirs() })
            try {
                SuFileInputStream.open(rootFile(path)).use { input ->
                    tmp.outputStream().use { output -> input.copyTo(output) }
                }
                val packageInfo = pm.getPackageArchiveInfo(tmp.absolutePath, 0) ?: return null
                val app = packageInfo.applicationInfo ?: return null
                app.sourceDir = tmp.absolutePath
                ApkInfo(
                    label = pm.getApplicationLabel(app).toString(),
                    packageName = packageInfo.packageName,
                    versionName = packageInfo.versionName ?: "",
                    versionCode = packageInfo.longVersionCode,
                )
            } finally {
                tmp.delete()
            }
        }.getOrNull()

    data class ApkInfo(
        val label: String,
        val packageName: String,
        val versionName: String,
        val versionCode: Long,
    )

    /** Open a root-aware stream for callers that need to parse a file incrementally. */
    fun openStream(path: String): java.io.InputStream = SuFileInputStream.open(rootFile(path))

    fun exists(path: String): Boolean = runCatching { rootFile(path).exists() }.getOrDefault(false)

    fun isDirectory(path: String): Boolean = runCatching { rootFile(path).isDirectory }.getOrDefault(false)

    /** Change permissions with an octal mode such as 0755, including 4-digit special bits. */
    fun chmod(path: String, mode: String, recursive: Boolean): String? {
        if (!mode.matches(Regex("[0-7]{3,4}"))) return "Invalid mode"
        val cmd = "chmod ${if (recursive) "-R " else ""}$mode -- ${path.shellQuote()}"
        val result = exec(cmd)
        return if (result.isSuccess) null else result.err.joinToString("\n").ifBlank { "chmod failed" }
    }

    /**
     * Convert an `ls -l` symbolic permission string (e.g. "drwxrws---") to a
     * 4-digit octal mode ("2770") for editing in the properties dialog.
     * Returns null when the input is not a 10-character ls mode.
     */
    fun symbolicToOctal(mode: String): String? {
        if (mode.length != 10) return null
        // Position of each triad's execute character: user=3, group=6, other=9.
        // Lowercase s/t means setuid/setgid/sticky WITH execute; uppercase means
        // WITHOUT execute — only the lowercase form contributes the x bit.
        fun triadValue(xPos: Int): Int {
            var value = 0
            if (mode[xPos - 2] == 'r') value += 4
            if (mode[xPos - 1] == 'w') value += 2
            if (mode[xPos] == 'x' || mode[xPos] == 's' || mode[xPos] == 't') value += 1
            return value
        }
        val special = (if (mode[3] == 's' || mode[3] == 'S') 4 else 0) +
            (if (mode[6] == 's' || mode[6] == 'S') 2 else 0) +
            (if (mode[9] == 't' || mode[9] == 'T') 1 else 0)
        return "$special${triadValue(3)}${triadValue(6)}${triadValue(9)}"
    }

    /**
     * Build a 4-digit octal mode from the MT-style permission checkbox matrix:
     * [read]/[write]/[execute] each have three entries for owner/group/other.
     * setUid/setGid/sticky map to the leading special digit (4/2/1).
     */
    fun modeFromChecks(
        read: BooleanArray,
        write: BooleanArray,
        execute: BooleanArray,
        setUid: Boolean,
        setGid: Boolean,
        sticky: Boolean,
    ): String {
        fun triad(i: Int): Int = (if (read.getOrNull(i) == true) 4 else 0) +
            (if (write.getOrNull(i) == true) 2 else 0) +
            (if (execute.getOrNull(i) == true) 1 else 0)
        val special = (if (setUid) 4 else 0) + (if (setGid) 2 else 0) + (if (sticky) 1 else 0)
        return "$special${triad(0)}${triad(1)}${triad(2)}"
    }

    /** Inverse of [modeFromChecks]: expand a 4-digit octal mode into the MT checkbox matrix. */
    fun checksFromOctal(octal: String): PermissionChecks {
        val full = octal.padStart(4, '0').takeLast(4)
        val special = full[0] - '0'
        val digits = full.drop(1).map { it - '0' }
        if (special !in 0..7 || digits.size != 3 || digits.any { it !in 0..7 }) return PermissionChecks()
        return PermissionChecks(
            read = booleanArrayOf(*digits.map { it and 4 != 0 }.toBooleanArray()),
            write = booleanArrayOf(*digits.map { it and 2 != 0 }.toBooleanArray()),
            execute = booleanArrayOf(*digits.map { it and 1 != 0 }.toBooleanArray()),
            setUid = special and 4 != 0,
            setGid = special and 2 != 0,
            sticky = special and 1 != 0,
        )
    }

    data class PermissionChecks(
        val read: BooleanArray = booleanArrayOf(false, false, false),
        val write: BooleanArray = booleanArrayOf(false, false, false),
        val execute: BooleanArray = booleanArrayOf(false, false, false),
        val setUid: Boolean = false,
        val setGid: Boolean = false,
        val sticky: Boolean = false,
    )

    /** Display form used by MT: symbolic bits without the type char, plus the octal in parentheses. */
    fun octalToDisplay(octal: String): String {
        // Normalize to 4 digits so the leading special bit is always at index 0.
        val full = octal.padStart(4, '0').takeLast(4)
        val special = full[0] - '0'
        val digits = full.drop(1).map { it - '0' }
        if (special !in 0..7 || digits.any { it !in 0..7 }) return octal
        val chars = digits.mapIndexed { i, d ->
            val base = if (d and 4 != 0) "r" else "-"
            val mid = if (d and 2 != 0) "w" else "-"
            val hasX = d and 1 != 0
            val hasSpecial = (i == 0 && special and 4 != 0) ||
                (i == 1 && special and 2 != 0) ||
                (i == 2 && special and 1 != 0)
            val last = when {
                hasX && hasSpecial -> if (i == 2) "t" else "s"
                hasX -> "x"
                hasSpecial -> if (i == 2) "T" else "S"
                else -> "-"
            }
            base + mid + last
        }.joinToString("")
        // MT shows the 3 permission digits in parentheses (e.g. rw-r--r--(644)).
        return "$chars(${full.drop(1)})"
    }

    /** First bytes of a file, used to tell ELF binaries from shell scripts. */
    fun readHeader(path: String, count: Int = 4): ByteArray =
        SuFileInputStream.open(rootFile(path)).use { input ->
            val buffer = ByteArray(count)
            var read = 0
            while (read < count) {
                val n = input.read(buffer, read, count - read)
                if (n <= 0) break
                read += n
            }
            buffer.copyOf(read)
        }

    private fun ByteArray.prefix(vararg values: Int): Boolean =
        size >= values.size && values.indices.all { this[it].toInt() and 0xFF == values[it] }

    private fun ByteArray.ascii(value: String): Boolean =
        size >= value.length && value.indices.all { this[it].toInt().toChar() == value[it] }

    /**
     * Identify the real content type from an 8 KB header (extension is only a hint).
     * Mirrors the reference tool's `SmartFileOpener`: binary and archive files are
     * routed to a hex/chunk viewer instead of the whole-file text editor.
     */
    /** APK detection shared by the file manager and external "Open with" handling.
     *  IM apps and downloaders append numeric suffixes to duplicates (foo.apk.1). */
    fun isApkPath(path: String): Boolean {
        val name = path.substringAfterLast('/')
        val lower = name.lowercase()
        if (lower.endsWith(".apk") || lower.endsWith(".apks")) return true
        return Regex("\\.apk\\.\\d+$").containsMatchIn(lower)
    }

    fun sniff(path: String): FileKind {
        val head = runCatching { readHeader(path, 8 * 1024) }.getOrDefault(ByteArray(0))
        val byMagic = when {
            head.prefix(0x50, 0x4B, 0x03, 0x04) || head.prefix(0x50, 0x4B, 0x05, 0x06) ||
                head.prefix(0x50, 0x4B, 0x07, 0x08) || head.prefix(0x1F, 0x8B) ||
                head.prefix(0xFD, 0x37, 0x7A, 0x58, 0x5A, 0x00) ||
                head.prefix(0x37, 0x7A, 0xBC, 0xAF, 0x27, 0x1C) ||
                head.prefix(0x52, 0x61, 0x72, 0x21) -> FileKind.ARCHIVE
            head.prefix(0x7F, 0x45, 0x4C, 0x46) -> FileKind.ELF
            head.ascii("dex\n") -> FileKind.DEX
            head.prefix(0x89, 0x50, 0x4E, 0x47) || head.prefix(0xFF, 0xD8, 0xFF) ||
                head.ascii("GIF8") || head.ascii("BM") ||
                (head.ascii("RIFF") && head.size >= 12 && head.asciiAt(8, "WEBP")) -> FileKind.IMAGE
            head.asciiAt(4, "ftyp") -> FileKind.VIDEO
            head.prefix(0x1A, 0x45, 0xDF, 0xA3) -> FileKind.VIDEO
            head.ascii("%PDF") -> FileKind.PDF
            head.ascii("SQLite format 3") -> FileKind.SQLITE
            head.prefix(0xFF, 0xFE) || head.prefix(0xFE, 0xFF) ||
                head.prefix(0xEF, 0xBB, 0xBF) -> FileKind.TEXT
            else -> null
        }
        if (byMagic != null) return byMagic

        val name = path.substringAfterLast('/').lowercase()
        val byName = when {
            FileViewerRepository.archiveKind(path) != null -> FileKind.ARCHIVE
            listOf("so", "o", "elf").any { name.endsWith(".$it") } -> FileKind.ELF
            name.endsWith(".dex") -> FileKind.DEX
            listOf("png", "jpg", "jpeg", "gif", "webp", "bmp").any { name.endsWith(".$it") } -> FileKind.IMAGE
            listOf("mp4", "mkv", "webm", "mov", "avi", "flv", "3gp", "ts", "m4v")
                .any { name.endsWith(".$it") } -> FileKind.VIDEO
            name.endsWith(".pdf") -> FileKind.PDF
            listOf("db", "sqlite", "sqlite3").any { name.endsWith(".$it") } -> FileKind.SQLITE
            else -> null
        }
        if (byName != null) return byName

        // NUL / C0 controls (excluding tab, LF, CR, FF) are a reliable binary signal.
        var suspicious = 0
        for (byte in head) {
            val value = byte.toInt() and 0xFF
            if (value == 0 || (value < 0x20 && value !in intArrayOf(9, 10, 12, 13))) suspicious++
        }
        return if (head.isNotEmpty() && suspicious * 20 > head.size) FileKind.BINARY else FileKind.TEXT
    }

    private fun ByteArray.asciiAt(index: Int, value: String): Boolean =
        size >= index + value.length && value.indices.all { this[index + it].toInt().toChar() == value[it] }

    private fun sanitizeText(text: String): String {
        val needsWork = text.any {
            (it.code < 0x20 && it != '\n' && it != '\r' && it != '\t') || it.code == 0x7F
        }
        if (!needsWork) return text
        val result = StringBuilder(text.length)
        for (char in text) {
            result.append(
                if ((char.code < 0x20 && char != '\n' && char != '\r' && char != '\t') || char.code == 0x7F) {
                    '\uFFFD'
                } else {
                    char
                }
            )
        }
        return result.toString()
    }

    private fun decodePageText(bytes: ByteArray): String {
        if (bytes.isEmpty()) return ""
        val (charset, skip) = when {
            bytes.prefix(0xEF, 0xBB, 0xBF) -> Charsets.UTF_8 to 3
            bytes.prefix(0xFF, 0xFE) -> Charsets.UTF_16LE to 2
            bytes.prefix(0xFE, 0xFF) -> Charsets.UTF_16BE to 2
            else -> Charsets.UTF_8 to 0
        }
        val decoder = charset.newDecoder()
            .onMalformedInput(CodingErrorAction.REPLACE)
            .onUnmappableCharacter(CodingErrorAction.REPLACE)
        return sanitizeText(decoder.decode(ByteBuffer.wrap(bytes, skip, bytes.size - skip)).toString())
    }

    /**
     * Read a single bounded window at [offset] (64 KiB at most in practice). Never reads
     * the whole file, so binary blobs and GB-sized logs cannot stall text layout. The
     * libsu stream is a pipe, so random access is implemented by bounded skip reads.
     */
    fun readPage(path: String, offset: Long, maxBytes: Int, kind: FileKind): FilePage {
        val total = fileSize(path)
        val start = offset.coerceAtLeast(0L).coerceAtMost(maxOf(0L, total - 1))
        val bytes = SuFileInputStream.open(rootFile(path)).buffered().use { input ->
            var skipped = 0L
            val scratch = ByteArray(16 * 1024)
            while (skipped < start) {
                val want = minOf(scratch.size.toLong(), start - skipped).toInt()
                val count = input.read(scratch, 0, want)
                if (count <= 0) break
                skipped += count
            }
            val want = minOf(maxBytes.toLong(), maxOf(0L, total - skipped)).toInt()
            val buffer = ByteArray(want)
            var read = 0
            while (read < want) {
                val count = input.read(buffer, read, want - read)
                if (count <= 0) break
                read += count
            }
            buffer.copyOf(read)
        }
        return FilePage(start, total, bytes, if (kind == FileKind.TEXT) decodePageText(bytes) else "", kind)
    }

    fun readText(path: String): String =
        SuFileInputStream.open(rootFile(path)).bufferedReader(Charsets.UTF_8).use { it.readText() }

    /** File size in bytes via a single stat shell call. */
    fun fileSize(path: String): Long = runCatching {
        rootFile(path).length()
    }.getOrDefault(0L)

    /**
     * Stream the first [maxBytes] of a file as UTF-8 text. Used by the text editor for
     * huge files: reading them whole blows the heap (the reported crash) and a multi-MB
     * string cannot be rendered by a text field anyway. The read stops on a char boundary
     * so the tail never ends mid-surrogate.
     */
    fun readTextCapped(path: String, maxBytes: Int): String =
        SuFileInputStream.open(rootFile(path)).buffered().use { input ->
            val buffer = ByteArray(maxBytes)
            var read = 0
            while (read < maxBytes) {
                val n = input.read(buffer, read, maxBytes - read)
                if (n <= 0) break
                read += n
            }
            var text = String(buffer, 0, read, Charsets.UTF_8)
            // Trim an incomplete multi-byte sequence at the cut point (last byte(s) of a
            // truncated UTF-8 char decode as U+FFFD replacement chars).
            while (text.isNotEmpty() && text.last() == '�') {
                // Drop replacement chars at the very end (up to 3 per truncated char).
                text = text.dropLast(1)
                if (text.length < read / 3) break // safety net, never strip the whole file
            }
            text
        }

    fun writeText(path: String, text: String) {
        val file = File(path)
        file.parent?.let { rootFile(it).mkdirs() }
        SuFileOutputStream.open(rootFile(path)).bufferedWriter(Charsets.UTF_8).use { it.write(text) }
    }

    fun mkdir(path: String): Boolean = runCatching { rootFile(path).mkdirs() }.getOrDefault(false)

    fun createFile(path: String): Boolean = runCatching {
        exec("touch -- ${path.shellQuote()}").isSuccess
    }.getOrDefault(false)

    fun delete(path: String): Boolean {
        if (path == "/" || path.isBlank()) return false
        return exec("rm -rf -- ${path.shellQuote()}").isSuccess
    }

    fun rename(from: String, to: String): String? {
        if (from == to || from.isBlank() || to.isBlank()) return "Invalid path"
        val result = exec("mv -f -- ${from.shellQuote()} ${to.shellQuote()}")
        return if (result.isSuccess) null else result.err.joinToString("\n").ifBlank { "Rename failed" }
    }

    fun copy(from: String, to: String): String? {
        if (from == to) return "Source and destination are the same"
        val cmd = buildString {
            append("cp -a -- ${from.shellQuote()} ${to.shellQuote()}")
        }
        val result = exec(cmd)
        return if (result.isSuccess) null else result.err.joinToString("\n").ifBlank { "Copy failed" }
    }

    fun move(from: String, to: String): String? {
        if (from == to) return "Source and destination are the same"
        val result = exec("mv -f -- ${from.shellQuote()} ${to.shellQuote()}")
        return if (result.isSuccess) null else result.err.joinToString("\n").ifBlank { "Move failed" }
    }

    internal class ExtractTarget(
        val mkdirs: (String) -> Unit,
        val openOutput: (String) -> OutputStream,
        val deleteFile: (String) -> Unit,
    )

    private fun writeStreamEntry(
        input: InputStream,
        outputPath: String,
        io: ExtractTarget,
        cancelled: () -> Boolean,
    ): Boolean {
        File(outputPath).parentFile?.let { io.mkdirs(it.path) }
        io.openOutput(outputPath).use { out ->
            val buffer = ByteArray(64 * 1024)
            while (!cancelled()) {
                val read = input.read(buffer)
                if (read <= 0) break
                out.write(buffer, 0, read)
            }
        }
        // A cancelled mid-file write leaves a partial file; remove it so
        // the destination never ends up with corrupt data.
        return if (cancelled()) {
            io.deleteFile(outputPath)
            false
        } else {
            true
        }
    }

    /**
     * Extract an archive into `<target>/<archive base name>`. MT Manager creates a folder
     * named after the archive instead of scattering its entries into the destination; the
     * same rule is applied here for every supported format. Entry names are sanitized:
     * absolute paths, '..' components and backslash separators are rejected/normalized so
     * an untrusted archive cannot write outside that folder.
     */
    fun extract(
        archivePath: String,
        target: String,
        cancelled: () -> Boolean = { false },
    ): ExtractResult {
        val kind = FileViewerRepository.archiveKind(archivePath)
        if (kind == FileViewerRepository.ArchiveKind.RAR) {
            throw UnsupportedOperationException("当前构建不支持 RAR 格式")
        }
        val destination = extractionDestination(target, archivePath)
        val io = ExtractTarget(
            mkdirs = { path -> rootFile(path).mkdirs() },
            openOutput = { path -> SuFileOutputStream.open(rootFile(path)) },
            deleteFile = { path -> runCatching { rootFile(path).delete() } },
        )
        if (kind == FileViewerRepository.ArchiveKind.SEVENZ) {
            val local = FileViewerRepository.copyToCache(
                archivePath,
                ksuApp.cacheDir,
                "arc",
                512L * 1024 * 1024,
            )
            return try {
                extractSevenZ(local, destination, io, cancelled)
            } finally {
                runCatching { local.delete() }
            }
        }
        return SuFileInputStream.open(rootFile(archivePath)).use { raw ->
            extractStream(raw, archivePath, destination, io, cancelled)
        }
    }

    /** Destination directory used by [extract]: one folder per archive, named after it. */
    internal fun extractionDestination(target: String, archivePath: String): String =
        joinPath(target.trimEnd('/'), FileViewerRepository.archiveBaseName(archivePath))

    internal fun extractSevenZ(
        local: File,
        target: String,
        io: ExtractTarget,
        cancelled: () -> Boolean = { false },
    ): ExtractResult {
        val directory = File(target)
        io.mkdirs(target)
        var count = 0
        var skipped = 0
        SevenZFile.builder().setFile(local).get().use { sevenZ ->
            var entry = sevenZ.nextEntry
            while (entry != null && !cancelled()) {
                val safeName = sanitizeEntry(entry.name)
                if (safeName == null) {
                    skipped++
                } else {
                    val output = File(directory, safeName)
                    if (entry.isDirectory) {
                        io.mkdirs(output.path)
                    } else {
                        sevenZ.getInputStream(entry).use { entryIn ->
                            if (writeStreamEntry(entryIn, output.path, io, cancelled)) count++
                        }
                    }
                }
                entry = sevenZ.nextEntry
            }
        }
        return ExtractResult(count, skipped)
    }

    internal fun extractStream(
        raw: InputStream,
        archivePath: String,
        target: String,
        io: ExtractTarget,
        cancelled: () -> Boolean = { false },
    ): ExtractResult {
        val directory = File(target)
        io.mkdirs(target)
        val kind = FileViewerRepository.archiveKind(archivePath)
        if (kind == FileViewerRepository.ArchiveKind.RAR) {
            throw UnsupportedOperationException("当前构建不支持 RAR 格式")
        }
        if (FileViewerRepository.isSingleCompressed(archivePath)) {
            val safeName = sanitizeEntry(FileViewerRepository.singleEntryName(archivePath)) ?: "entry.bin"
            val output = File(directory, safeName)
            FileViewerRepository.compressorInputStream(kind, raw).use { decompressed ->
                val written = writeStreamEntry(decompressed, output.path, io, cancelled)
                return ExtractResult(if (written) 1 else 0, 0)
            }
        }
        val buffered = BufferedInputStream(raw)
        val archive: ArchiveInputStream<out ArchiveEntry> = when (kind) {
            FileViewerRepository.ArchiveKind.GZIP,
            FileViewerRepository.ArchiveKind.BZIP2,
            FileViewerRepository.ArchiveKind.XZ,
            -> ArchiveStreamFactory().createArchiveInputStream(
                ArchiveStreamFactory.TAR,
                FileViewerRepository.compressorInputStream(kind, buffered),
            )
            FileViewerRepository.ArchiveKind.ZIP ->
                ArchiveStreamFactory().createArchiveInputStream(ArchiveStreamFactory.ZIP, buffered)
            FileViewerRepository.ArchiveKind.TAR ->
                ArchiveStreamFactory().createArchiveInputStream(ArchiveStreamFactory.TAR, buffered)
            FileViewerRepository.ArchiveKind.SEVENZ ->
                error("7z archive requires local file extraction")
            FileViewerRepository.ArchiveKind.RAR ->
                throw UnsupportedOperationException("当前构建不支持 RAR 格式")
            null -> ArchiveStreamFactory().createArchiveInputStream(buffered)
        }
        var count = 0
        var skipped = 0
        archive.use { stream ->
            var entry: ArchiveEntry? = stream.nextEntry
            while (entry != null && !cancelled()) {
                val safeName = sanitizeEntry(entry.name)
                if (safeName == null) {
                    skipped++
                } else {
                    val output = File(directory, safeName)
                    if (entry.isDirectory) {
                        io.mkdirs(output.path)
                    } else if (writeStreamEntry(stream, output.path, io, cancelled)) {
                        count++
                    }
                }
                entry = archive.nextEntry
            }
        }
        return ExtractResult(count, skipped)
    }

    /**
     * Expand selected paths into archive entries. Symlinks and duplicate paths are skipped
     * so a selected directory tree cannot recurse into itself through a link.
     */
    internal fun collectCompressSources(
        sources: List<String>,
        isDirectory: (String) -> Boolean,
        isLink: (String) -> Boolean,
        listChildren: (String) -> List<FileEntry>,
        sizeOf: (String) -> Long,
        cancelled: () -> Boolean,
    ): Pair<List<CompressSource>, Int> {
        val entries = mutableListOf<CompressSource>()
        val visited = HashSet<String>()
        var skipped = 0

        fun visit(path: String, name: String, link: Boolean, size: Long) {
            if (cancelled()) return
            if (link || !visited.add(path.trimEnd('/').ifEmpty { "/" })) {
                skipped++
                return
            }
            val safe = sanitizeEntry(name) ?: run { skipped++; return }
            if (isDirectory(path)) {
                entries += CompressSource("$safe/", null, true, 0)
                for (child in listChildren(path).sortedBy { it.name.lowercase() }) {
                    if (cancelled()) break
                    visit(joinPath(path, child.name), "$safe/${child.name}", child.isLink, child.size)
                }
            } else {
                entries += CompressSource(safe, path, false, size.coerceAtLeast(0))
            }
        }

        for (source in sources) {
            if (cancelled()) break
            val name = source.trimEnd('/').trimEnd('\\').substringAfterLast('/').substringAfterLast('\\')
            if (name.isBlank()) {
                skipped++
                continue
            }
            visit(source, name, isLink(source), sizeOf(source))
        }
        return entries to skipped
    }

    private fun copyEntry(input: InputStream, out: OutputStream, cancelled: () -> Boolean): Boolean {
        val buffer = ByteArray(64 * 1024)
        while (!cancelled()) {
            val read = input.read(buffer)
            if (read <= 0) break
            out.write(buffer, 0, read)
        }
        return !cancelled()
    }

    /** Write collected entries into a seekable-free ZIP/TAR stream. */
    internal fun compressStream(
        sources: List<CompressSource>,
        out: OutputStream,
        format: CompressFormat,
        openInput: (String) -> InputStream,
        cancelled: () -> Boolean,
        onProgress: (Int) -> Unit = {},
    ): CompressResult {
        var files = 0
        var aborted = false
        when (format) {
            CompressFormat.ZIP -> ZipArchiveOutputStream(out).use { zip ->
                for (source in sources) {
                    if (cancelled()) { aborted = true; break }
                    val entry = ZipArchiveEntry(source.name)
                    if (!source.isDirectory) entry.size = source.size
                    zip.putArchiveEntry(entry)
                    if (!source.isDirectory) {
                        val complete = openInput(source.path ?: error("Missing source path")).use {
                            copyEntry(it, zip, cancelled)
                        }
                        if (!complete) {
                            aborted = true
                            zip.closeArchiveEntry()
                            break
                        }
                        files++
                        onProgress(files)
                    }
                    zip.closeArchiveEntry()
                }
            }
            CompressFormat.TAR -> {
                val tar = TarArchiveOutputStream(out)
                try {
                    tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
                    tar.setBigNumberMode(TarArchiveOutputStream.BIGNUMBER_POSIX)
                    for (source in sources) {
                        if (cancelled()) { aborted = true; break }
                        val entry = TarArchiveEntry(source.name)
                        // 0755 for directories, 0644 for files (Kotlin has no octal literals).
                        entry.mode = if (source.isDirectory) 0b111101101 else 0b110100100
                        if (!source.isDirectory) entry.size = source.size
                        tar.putArchiveEntry(entry)
                        if (!source.isDirectory) {
                            val complete = openInput(source.path ?: error("Missing source path")).use {
                                copyEntry(it, tar, cancelled)
                            }
                            if (!complete) {
                                aborted = true
                                break
                            }
                            files++
                            onProgress(files)
                        }
                        tar.closeArchiveEntry()
                    }
                    // On mid-entry cancellation TarArchiveOutputStream.close() throws because
                    // fewer bytes than declared were written; caller deletes the partial file.
                    if (aborted) runCatching { tar.close() } else tar.close()
                } catch (t: Throwable) {
                    runCatching { tar.close() }
                    throw t
                }
            }
            CompressFormat.SEVEN_Z -> error("7z requires a seekable local output file")
        }
        return CompressResult(files, 0, aborted || cancelled())
    }

    /** 7z needs random access, so build it in cache and copy the result to the root path. */
    internal fun compressSevenZ(
        sources: List<CompressSource>,
        local: File,
        openInput: (String) -> InputStream,
        cancelled: () -> Boolean,
        onProgress: (Int) -> Unit = {},
    ): CompressResult {
        var files = 0
        var aborted = false
        SevenZOutputFile(local).use { sevenZ ->
            for (source in sources) {
                if (cancelled()) { aborted = true; break }
                val entry = SevenZArchiveEntry().apply {
                    name = source.name
                    setDirectory(source.isDirectory)
                    setHasStream(!source.isDirectory)
                    if (!source.isDirectory) size = source.size
                }
                sevenZ.putArchiveEntry(entry)
                if (!source.isDirectory) {
                    val complete = openInput(source.path ?: error("Missing source path")).use { input ->
                        val buffer = ByteArray(64 * 1024)
                        while (!cancelled()) {
                            val read = input.read(buffer)
                            if (read <= 0) break
                            sevenZ.write(buffer, 0, read)
                        }
                        !cancelled()
                    }
                    if (!complete) {
                        aborted = true
                        sevenZ.closeArchiveEntry()
                        break
                    }
                    files++
                    onProgress(files)
                }
                sevenZ.closeArchiveEntry()
            }
        }
        return CompressResult(files, 0, aborted || cancelled())
    }

    /**
     * Compress [sources] into [archivePath]. The archive is named by the caller (the
     * context-menu dialog) and placed in the current pane's directory. A cancelled run
     * removes its partial output so the destination never contains a corrupt archive.
     */
    fun compress(
        sources: List<String>,
        archivePath: String,
        format: CompressFormat,
        cancelled: () -> Boolean = { false },
        onTotal: (Int) -> Unit = {},
        onProgress: (Int) -> Unit = {},
    ): CompressResult {
        if (isDirectory(archivePath)) {
            throw java.io.IOException("目标路径已存在同名文件夹")
        }
        val (entries, skipped) = collectCompressSources(
            sources = sources,
            isDirectory = { isDirectory(it) },
            isLink = { readLink(it) != null },
            listChildren = { list(it) },
            sizeOf = { runCatching { rootFile(it).length() }.getOrDefault(0L) },
            cancelled = cancelled,
        )
        if (cancelled()) return CompressResult(0, skipped, true)
        if (entries.isEmpty()) throw java.io.IOException("没有可压缩的常规文件或目录")
        val normalizedArchive = normalizePath(archivePath)
        if (entries.any { it.path != null && normalizePath(it.path) == normalizedArchive }) {
            throw java.io.IOException("输出压缩包与待压缩文件重名")
        }
        onTotal(entries.count { !it.isDirectory })

        val openInput: (String) -> InputStream = { SuFileInputStream.open(rootFile(it)) }
        var createdOutput = false
        val result = try {
            when (format) {
                CompressFormat.SEVEN_Z -> {
                    val local = File.createTempFile("yusu-compress", ".7z", ksuApp.cacheDir)
                    try {
                        val sevenZ = compressSevenZ(entries, local, openInput, cancelled, onProgress)
                        if (!sevenZ.cancelled && !cancelled()) {
                            createdOutput = true
                            // Stream via SuFileOutputStream instead of `cp -a` so /sdcard FUSE
                            // does not fail trying to preserve cache uid/mode/SELinux xattrs.
                            val copied = local.inputStream().use { input ->
                                SuFileOutputStream.open(rootFile(archivePath)).use { out ->
                                    copyEntry(input, out, cancelled)
                                }
                            }
                            if (!copied) sevenZ.copy(cancelled = true) else sevenZ
                        } else {
                            sevenZ
                        }
                    } finally {
                        runCatching { local.delete() }
                    }
                }
                else -> {
                    createdOutput = true
                    SuFileOutputStream.open(rootFile(archivePath)).use { out ->
                        compressStream(entries, out, format, openInput, cancelled, onProgress)
                    }
                }
            }
        } catch (t: Throwable) {
            if (createdOutput) runCatching { rootFile(archivePath).delete() }
            throw t
        }
        if (result.cancelled && createdOutput) runCatching { rootFile(archivePath).delete() }
        return result.copy(skipped = result.skipped + skipped)
    }

    internal fun sanitizeEntry(raw: String): String? {
        val normalized = raw.replace('\\', '/')
        if (normalized.startsWith('/')) return null
        val parts = normalized.split('/').filter { it.isNotEmpty() && it != "." && it != ".." }
        return if (parts.isEmpty()) null else parts.joinToString("/")
    }

    fun formatSize(size: Long): String = when {
        size <= 0 -> "0 B"
        size < 1024 -> "$size B"
        size < 1024 * 1024 -> "%.1f KB".format(size / 1024.0)
        size < 1024L * 1024 * 1024 -> "%.1f MB".format(size / (1024.0 * 1024))
        else -> "%.2f GB".format(size / (1024.0 * 1024 * 1024))
    }

    fun logFailure(what: String, error: Throwable) {
        Log.w(TAG, "$what failed", error)
    }
}
