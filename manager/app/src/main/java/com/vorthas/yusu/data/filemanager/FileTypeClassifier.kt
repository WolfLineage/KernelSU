package com.vorthas.yusu.data.filemanager

import androidx.compose.ui.graphics.Color

/**
 * MT2-like extension classification shared by the file list and archive browser.
 * Keeping the suffix table in one place means a `.txt` or `.log` tile looks the same
 * everywhere instead of falling back to the generic document icon.
 */
object FileTypeClassifier {
    enum class Category {
        FOLDER, APK, ARCHIVE, IMAGE, AUDIO, VIDEO, PDF, DOCUMENT, SHEET, SLIDES,
        TEXT, CODE, DATA, FONT, SCRIPT, OTHER,
    }

    /** Tint sampled from MT Manager's type tiles. */
    private val Category.tint: Color
        get() = when (this) {
            Category.FOLDER -> Color(0xFF4A4A4A)
            Category.APK -> Color(0xFF3AA83A)
            Category.ARCHIVE -> Color(0xFF9C6B3F)
            Category.IMAGE -> Color(0xFF26A69A)
            Category.AUDIO -> Color(0xFFD32F2F)
            Category.VIDEO -> Color(0xFFEF6C00)
            Category.PDF -> Color(0xFFC62828)
            Category.DOCUMENT -> Color(0xFF1976D2)
            Category.SHEET -> Color(0xFF2E7D32)
            Category.SLIDES -> Color(0xFFEF6C00)
            Category.TEXT -> Color(0xFF3F72D6)
            Category.CODE -> Color(0xFF5C6BC0)
            Category.DATA -> Color(0xFF00838F)
            Category.FONT -> Color(0xFF7E57C2)
            Category.SCRIPT -> Color(0xFF3F72D6)
            Category.OTHER -> Color(0xFF607D8B)
        }

    fun tintFor(category: Category): Color = category.tint

    fun of(name: String, isDirectory: Boolean = false): Category {
        if (isDirectory) return Category.FOLDER
        val lower = name.lowercase()
        val suffix = lower.substringAfterLast('.', "")
        // Split APKs and multi-part APK expansions are still APKs.
        if (suffix == "apk" || Regex("\\.apk\\.\\d+$").containsMatchIn(lower)) return Category.APK
        return when (suffix) {
            "zip", "rar", "7z", "tar", "gz", "tgz", "bz2", "xz", "zst", "iso" -> Category.ARCHIVE
            "png", "jpg", "jpeg", "gif", "webp", "bmp", "heic", "svg", "9.png" -> Category.IMAGE
            "mp3", "wav", "flac", "ogg", "m4a", "aac", "opus", "mid", "amr" -> Category.AUDIO
            "mp4", "mkv", "webm", "mov", "avi", "flv", "3gp", "ts", "m4v", "wmv" -> Category.VIDEO
            "pdf" -> Category.PDF
            "doc", "docx", "odt", "rtf", "md", "markdown", "epub", "txt", "text", "log" ->
                if (suffix in setOf("txt", "text", "log", "md", "markdown")) Category.TEXT else Category.DOCUMENT
            "xls", "xlsx", "csv", "ods", "tsv" -> Category.SHEET
            "ppt", "pptx", "odp" -> Category.SLIDES
            "ini", "cfg", "conf", "properties", "toml", "yaml", "yml", "prop", "sh", "bash",
            "zsh", "ksh", "bat", "cmd", "lua", "py", "rb", "pl", "php" -> Category.SCRIPT
            "json", "xml", "html", "htm", "css", "js", "ts", "jsx", "tsx", "java", "kt", "kts",
            "c", "cc", "cpp", "cxx", "h", "hpp", "go", "rs", "cs", "swift", "smali", "dex",
            "sql", "axml", "arsc" -> Category.CODE
            "db", "sqlite", "sqlite3", "db3", "dat", "bin", "so", "o", "elf", "class", "jar" -> Category.DATA
            "ttf", "otf", "ttc", "woff", "woff2" -> Category.FONT
            else -> Category.OTHER
        }
    }
}
