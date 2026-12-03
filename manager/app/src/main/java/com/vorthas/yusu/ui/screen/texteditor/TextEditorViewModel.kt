package com.vorthas.yusu.ui.screen.texteditor

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.vorthas.yusu.data.filemanager.AxmlDecoder
import com.vorthas.yusu.data.filemanager.DexSummaryDecoder
import com.vorthas.yusu.data.filemanager.FileKind
import com.vorthas.yusu.data.filemanager.FileManagerRepository
import com.vorthas.yusu.data.filemanager.FileViewerRepository
import com.vorthas.yusu.data.filemanager.IncrementalTextDecoder
import com.vorthas.yusu.data.filemanager.TextEncoding
import com.vorthas.yusu.ksuApp
import io.github.rosemoe.sora.text.Content
import io.github.rosemoe.sora.text.ContentIO
import java.io.FilterReader
import java.io.InputStreamReader
import java.io.Reader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** MT-style viewer modes. EDIT uses Sora CodeEditor for all text files; CONTINUOUS handles hex & decoded binary. */
enum class FileViewMode { EDIT, CONTINUOUS, ARCHIVE, IMAGE, VIDEO, AUDIO, FONT, APK_INFO, SQLITE, PDF }

data class TextEditorUiState(
    val path: String = "",
    val kind: FileKind = FileKind.TEXT,
    val mode: FileViewMode = FileViewMode.EDIT,
    /** Streaming-loaded Sora document for [FileViewMode.EDIT]. */
    val editorDocument: Content? = null,
    /** Incremented only when a brand-new document is loaded into CodeEditor. */
    val documentVersion: Int = 0,
    val detectedLang: SourceSyntax.Lang = SourceSyntax.Lang.PLAIN,
    val wordWrap: Boolean = true,
    val dirty: Boolean = false,
    val canUndo: Boolean = false,
    val canRedo: Boolean = false,
    val cursorLine: Int = 1,
    val cursorColumn: Int = 1,
    /** Accumulated display lines for hex or decoded AXML/DEX continuous browsing. */
    val lines: List<String> = emptyList(),
    val lineNumbers: List<Int> = emptyList(),
    val lineTexts: List<AnnotatedString> = emptyList(),
    val isHex: Boolean = false,
    val structuredBinary: Boolean = false,
    val loadedBytes: Long = 0L,
    val hasMore: Boolean = false,
    val loading: Boolean = true,
    val message: String? = null,
    val fileSize: Long = 0L,
    val archiveItems: List<FileViewerRepository.ArchiveItem> = emptyList(),
    val archiveDir: String = "",
    val sqliteTables: List<FileViewerRepository.SqliteTable> = emptyList(),
    val previewFile: java.io.File? = null,
    val pdfFile: java.io.File? = null,
    val videoFile: java.io.File? = null,
    val audioFile: java.io.File? = null,
    val fontFile: java.io.File? = null,
    val apkInfo: FileManagerRepository.ApkInfo? = null,
    val previewTitle: String = "",
    val displayName: String = "",
    val inArchive: Boolean = false,
    val userReadOnly: Boolean = false,
    /** Effective text encoding shown in the top bar; click to change it. */
    val encodingLabel: String = "自动",
) {
    val readOnly: Boolean get() = mode != FileViewMode.EDIT || userReadOnly
}

data class TextEditorActions(
    val onBack: () -> Unit,
    val onSave: (Content?) -> Unit,
    val onMessageShown: () -> Unit,
    val onLoadMore: () -> Unit,
    val onArchiveEntry: (String) -> Unit,
    val onArchiveDir: (String) -> Unit,
    val onArchiveUp: () -> Unit,
    val onArchiveBack: () -> Unit,
    val onSymbolInsert: (String) -> Unit = {},
    val onOpenWith: () -> Unit = {},
    val onToggleEdit: () -> Unit = {},
    val onSetEncoding: (String) -> Unit = {},
    val onEditorContentChanged: (canUndo: Boolean, canRedo: Boolean) -> Unit = { _, _ -> },
    val onCursorChanged: (line: Int, column: Int) -> Unit = { _, _ -> },
    val onReplaceInContinuous: (query: String, replacement: String, index: Int?, ignoreCase: Boolean, wholeWord: Boolean) -> Unit = { _, _, _, _, _ -> },
    val onNotify: (String) -> Unit = {},
)

/**
 * Viewer/editor state for files opened from the file manager.
 *
 * All text files (small or multi-MB) open into a single continuous Sora [Content] document
 * with zero pagination. Large files start in smooth read-only browse mode so scrolling does
 * not summon the keyboard; tapping the pencil icon silently enables editing in place.
 */
class TextEditorViewModel : ViewModel() {
    private val _state = MutableStateFlow(TextEditorUiState())
    val state: StateFlow<TextEditorUiState> = _state.asStateFlow()

    companion object {
        private const val CHUNK_BYTES = 128 * 1024
        /** Files above this size open read-only first (MT style); pencil enables editing instantly. */
        private const val MAX_AUTO_EDIT_BYTES = 256L * 1024
        /** Disable soft-wrap for very large or minified files so layout stays O(1) instant. */
        private const val MAX_WORDWRAP_BYTES = 2L * 1024 * 1024
        private const val MAX_WORDWRAP_LINE_CHARS = 4_000
        private const val MAX_REPLACE_BYTES = 64L * 1024 * 1024
        private const val MAX_WRAP_CHARS = 400
    }

    private var pendingLine = ""
    private var loadingMore = false
    private var forceHex = false
    private var logicalLine = 1
    private var archiveEntriesPath: String? = null
    private var allArchiveItems: List<FileViewerRepository.ArchiveItem> = emptyList()

    /** True while no save has occurred since document load (so undoing to empty stack clears dirty). */
    private var savedAtInitial = true
    private var encodingOverride: String? = null
    private var detected: TextEncoding.Detected = TextEncoding.Detected(Charsets.UTF_8, "UTF-8", 0)
    private var textDecoder: IncrementalTextDecoder? = null
    private var lastOpenPath = ""
    private var lastOpenAs: String? = null

    private fun resetDecoder(label: String) {
        detected = TextEncoding.Detected(Charsets.UTF_8, label, 0)
        textDecoder = null
    }

    private fun prepareDecoder(value: TextEncoding.Detected) {
        detected = value
        textDecoder = IncrementalTextDecoder(value.charset)
        _state.update {
            it.copy(encodingLabel = if (encodingOverride == null) "自动 · ${value.label}" else value.label)
        }
    }

    private fun childrenOf(dir: String): List<FileViewerRepository.ArchiveItem> {
        val prefix = if (dir.isEmpty()) "" else "$dir/"
        return allArchiveItems.mapNotNull { item ->
            val rest = item.name.removePrefix(prefix)
            if (!item.name.startsWith(prefix) || rest.isEmpty()) return@mapNotNull null
            val slash = rest.indexOf('/')
            if (slash < 0) {
                item.copy(name = rest)
            } else {
                FileViewerRepository.ArchiveItem(rest.substring(0, slash), -1L, true)
            }
        }.distinctBy { it.name }.sortedWith(
            compareByDescending<FileViewerRepository.ArchiveItem> { it.directory }.thenBy { it.name }
        )
    }

    fun load(path: String) = viewModelScope.launch(Dispatchers.IO) {
        val size = runCatching { FileManagerRepository.fileSize(path) }.getOrDefault(0L)
        val kind = runCatching { FileManagerRepository.sniff(path) }.getOrDefault(FileKind.BINARY)
        val mode = when (kind) {
            FileKind.ARCHIVE -> FileViewMode.ARCHIVE
            FileKind.IMAGE -> FileViewMode.IMAGE
            FileKind.VIDEO -> FileViewMode.VIDEO
            FileKind.SQLITE -> FileViewMode.SQLITE
            FileKind.PDF -> FileViewMode.PDF
            else -> FileViewMode.EDIT
        }
        pendingLine = ""
        loadingMore = false
        forceHex = false
        logicalLine = 1
        lastOpenPath = path
        lastOpenAs = null
        savedAtInitial = true
        resetDecoder(encodingOverride ?: "自动")
        _state.update {
            it.copy(
                path = path, kind = kind, mode = mode, fileSize = size, loading = true, message = null,
                editorDocument = null, dirty = false, canUndo = false, canRedo = false,
                cursorLine = 1, cursorColumn = 1, userReadOnly = false, structuredBinary = false,
                lines = emptyList(), lineNumbers = emptyList(), lineTexts = emptyList(),
                loadedBytes = 0L, hasMore = false,
                archiveItems = emptyList(), sqliteTables = emptyList(),
                previewFile = null, pdfFile = null, videoFile = null, audioFile = null, fontFile = null,
                previewTitle = "", inArchive = false,
                encodingLabel = encodingOverride ?: "自动",
                isHex = false,
            )
        }
        when (mode) {
            FileViewMode.EDIT -> {
                if (tryLoadStructuredBinary(path, size)) return@launch
                loadSoraDocument(path, size, startReadOnly = size > MAX_AUTO_EDIT_BYTES)
            }
            FileViewMode.CONTINUOUS -> readChunk(path, kind, size, reset = true)
            FileViewMode.ARCHIVE -> {
                archiveEntriesPath = path
                val result = runCatching { FileViewerRepository.listArchive(path, ksuApp.cacheDir) }
                result.fold(
                    onSuccess = { items ->
                        allArchiveItems = items
                        _state.update {
                            it.copy(archiveDir = "", archiveItems = childrenOf(""), loading = false)
                        }
                    },
                    onFailure = { error -> fail(path, size, error) },
                )
            }
            FileViewMode.IMAGE -> _state.update { it.copy(loading = false) }
            FileViewMode.VIDEO -> {
                val result = runCatching {
                    FileViewerRepository.copyToCache(
                        path, ksuApp.cacheDir, "video",
                        extension = path.substringAfterLast('.', "mp4").takeIf { it.length <= 5 } ?: "mp4",
                    )
                }
                result.fold(
                    onSuccess = { file -> _state.update { it.copy(videoFile = file, loading = false) } },
                    onFailure = { error -> fail(path, size, error) },
                )
            }
            FileViewMode.SQLITE -> {
                val result = runCatching { FileViewerRepository.sqlitePreview(path, ksuApp.cacheDir) }
                result.fold(
                    onSuccess = { tables -> _state.update { it.copy(sqliteTables = tables, loading = false) } },
                    onFailure = { error -> fail(path, size, error) },
                )
            }
            FileViewMode.PDF -> {
                val result = runCatching { FileViewerRepository.copyToCache(path, ksuApp.cacheDir, "pdf") }
                result.fold(
                    onSuccess = { file -> _state.update { it.copy(pdfFile = file, loading = false) } },
                    onFailure = { error -> fail(path, size, error) },
                )
            }
            FileViewMode.AUDIO, FileViewMode.FONT, FileViewMode.APK_INFO ->
                _state.update { it.copy(loading = false) }
        }
    }

    /**
     * Stream any text file straight into a Sora [Content] buffer off the main thread.
     * Falls back gracefully to the chunked viewer only if heap allocation fails on gigantic blobs.
     */
    private suspend fun loadSoraDocument(path: String, size: Long, startReadOnly: Boolean) {
        val result = runCatching {
            val head = runCatching { FileManagerRepository.readHeader(path, 64 * 1024) }
                .getOrDefault(ByteArray(0))
            val encoding = TextEncoding.detect(head, encodingOverride)
            prepareDecoder(encoding)
            val sample = if (head.isNotEmpty()) {
                String(head, encoding.bomLength.coerceAtMost(head.size), (head.size - encoding.bomLength).coerceAtLeast(0), encoding.charset)
            } else {
                ""
            }
            val lang = SourceSyntax.langFor(path, sample)
            val content = FileManagerRepository.openFastStream(path).buffered(64 * 1024).use { stream ->
                var toSkip = encoding.bomLength.toLong()
                while (toSkip > 0) {
                    val skipped = stream.skip(toSkip)
                    if (skipped <= 0) {
                        if (stream.read() < 0) break
                        toSkip--
                    } else {
                        toSkip -= skipped
                    }
                }
                val reader = SanitizingReader(InputStreamReader(stream, encoding.charset))
                ContentIO.createFrom(reader)
            }
            val hasHugeLine = (0 until minOf(content.lineCount, 200)).any {
                content.getColumnCount(it) > MAX_WORDWRAP_LINE_CHARS
            }
            val wrap = size <= MAX_WORDWRAP_BYTES && !hasHugeLine
            Triple(content, lang, wrap)
        }
        result.fold(
            onSuccess = { (content, lang, wrap) ->
                savedAtInitial = true
                _state.update {
                    it.copy(
                        mode = FileViewMode.EDIT,
                        editorDocument = content,
                        documentVersion = it.documentVersion + 1,
                        detectedLang = lang,
                        wordWrap = wrap,
                        dirty = false,
                        canUndo = false,
                        canRedo = false,
                        cursorLine = 1,
                        cursorColumn = 1,
                        userReadOnly = startReadOnly || it.inArchive,
                        structuredBinary = false,
                        isHex = false,
                        loading = false,
                        message = null,
                    )
                }
            },
            onFailure = { error ->
                if (error is OutOfMemoryError) {
                    logicalLine = 1
                    pendingLine = ""
                    _state.update {
                        it.copy(
                            mode = FileViewMode.CONTINUOUS,
                            editorDocument = null,
                            lines = emptyList(),
                            lineNumbers = emptyList(),
                            lineTexts = emptyList(),
                            loadedBytes = 0L,
                            loading = true,
                        )
                    }
                    readChunk(path, FileKind.TEXT, size, reset = true)
                } else {
                    fail(path, size, error)
                }
            },
        )
    }

    /** Append the next bounded chunk for hex / fallback continuous viewer. */
    fun loadMore() = viewModelScope.launch(Dispatchers.IO) {
        val current = _state.value
        if (current.mode != FileViewMode.CONTINUOUS || loadingMore || !current.hasMore) return@launch
        readChunk(
            current.path,
            if (forceHex) FileKind.BINARY else FileKind.TEXT,
            current.fileSize,
            reset = false,
        )
    }

    /** Decode compiled Android Binary XML or Dalvik DEX into highlighted read-only lines. */
    private fun tryLoadStructuredBinary(path: String, size: Long, forceDex: Boolean = false): Boolean {
        val head = runCatching { FileManagerRepository.readHeader(path, 16) }.getOrDefault(ByteArray(0))
        val isAxml = !forceDex && AxmlDecoder.isBinaryXml(head) && size in 8L..(16L * 1024 * 1024)
        val isDex = DexSummaryDecoder.isDex(head) && size in 112L..(64L * 1024 * 1024)
        if (!isAxml && !isDex) return false

        val bytes = runCatching { FileManagerRepository.readBytesCapped(path, size.toInt()) }.getOrNull() ?: return false
        val decoded = if (isAxml) AxmlDecoder.decode(bytes) else DexSummaryDecoder.summarize(bytes)
        if (decoded.isNullOrEmpty()) return false

        val lang = if (isAxml) SourceSyntax.Lang.XML else SourceSyntax.Lang.C_LIKE
        var lineNo = 1
        val rows = decoded.lineSequence().flatMap { raw ->
            val num = lineNo++
            wrapLongLine(raw).map { piece ->
                val styled = buildAnnotatedString {
                    append(piece)
                    SourceSyntax.tokenize(piece, lang).forEach { token ->
                        if (token.start < token.end && token.end <= piece.length) {
                            val tokenStyle = SourceSyntax.style(token.kind)
                            addStyle(
                                SpanStyle(
                                    color = Color(tokenStyle.color),
                                    fontWeight = if (tokenStyle.bold) FontWeight.Bold else null,
                                    fontStyle = if (tokenStyle.italic) FontStyle.Italic else null,
                                ),
                                token.start,
                                token.end,
                            )
                        }
                    }
                }
                Triple(piece, num, styled)
            }
        }.toList()

        _state.update { state ->
            state.copy(
                mode = FileViewMode.CONTINUOUS,
                loading = false,
                isHex = false,
                structuredBinary = true,
                lines = rows.map { it.first },
                lineNumbers = rows.map { it.second },
                lineTexts = rows.map { it.third },
                loadedBytes = size,
                hasMore = false,
                message = null,
            )
        }
        return true
    }

    private suspend fun readChunk(path: String, kind: FileKind, size: Long, reset: Boolean) {
        loadingMore = true
        val start = if (reset) 0L else _state.value.loadedBytes
        val result = runCatching {
            FileManagerRepository.readPage(path, start, CHUNK_BYTES, kind)
        }
        result.fold(
            onSuccess = { page ->
                val isHex = forceHex
                val reachedEnd = start + page.bytes.size >= size
                val decodedText = if (isHex) {
                    page.text
                } else {
                    val decoder = if (reset || textDecoder == null) {
                        val encoding = TextEncoding.detect(page.bytes, encodingOverride)
                        prepareDecoder(encoding)
                        textDecoder!!
                    } else {
                        textDecoder!!
                    }
                    decoder.decode(page.bytes, if (reset) detected.bomLength else 0, reachedEnd)
                }
                val language = SourceSyntax.langFor(path, if (reset) decodedText else "")
                fun row(text: String, number: Int): Triple<String, Int, AnnotatedString> {
                    val styled = buildAnnotatedString {
                        append(text)
                        if (!isHex && language != SourceSyntax.Lang.PLAIN) {
                            SourceSyntax.tokenize(text, language).forEach { token ->
                                if (token.start < token.end && token.end <= text.length) {
                                    val tokenStyle = SourceSyntax.style(token.kind)
                                    addStyle(
                                        SpanStyle(
                                            color = Color(tokenStyle.color),
                                            fontWeight = if (tokenStyle.bold) FontWeight.Bold else null,
                                            fontStyle = if (tokenStyle.italic) FontStyle.Italic else null,
                                        ),
                                        token.start,
                                        token.end,
                                    )
                                }
                            }
                        }
                    }
                    return Triple(text, number, styled)
                }
                val newRows: List<Triple<String, Int, AnnotatedString>> = if (isHex) {
                    page.hexDump().lineSequence().map { row(it, 0) }.toList()
                } else {
                    val combined = pendingLine + decodedText
                    val parts = combined.split('\n')
                    pendingLine = parts.lastOrNull().orEmpty().takeLast(MAX_WRAP_CHARS)
                    parts.dropLast(1).flatMap { line ->
                        val number = logicalLine++
                        wrapLongLine(line).map { row(it, number) }
                    }
                }
                val tailRows: List<Triple<String, Int, AnnotatedString>> =
                    if (!isHex && reachedEnd && pendingLine.isNotEmpty()) {
                        val number = logicalLine++
                        wrapLongLine(pendingLine).map { row(it, number) }.also { pendingLine = "" }
                    } else emptyList()
                val rows = newRows + tailRows
                _state.update { state ->
                    state.copy(
                        loading = false,
                        isHex = isHex,
                        lines = if (reset) rows.map { it.first } else state.lines + rows.map { it.first },
                        lineNumbers = if (reset) rows.map { it.second }
                        else state.lineNumbers + rows.map { it.second },
                        lineTexts = if (reset) rows.map { it.third }
                        else state.lineTexts + rows.map { it.third },
                        loadedBytes = start + page.bytes.size,
                        hasMore = !reachedEnd && page.bytes.isNotEmpty(),
                        message = null,
                    )
                }
            },
            onFailure = { error -> fail(path, size, error) },
        )
        loadingMore = false
    }

    private fun wrapLongLine(line: String): List<String> {
        if (line.length <= MAX_WRAP_CHARS) return listOf(line)
        val result = ArrayList<String>((line.length + MAX_WRAP_CHARS - 1) / MAX_WRAP_CHARS)
        var i = 0
        while (i < line.length) {
            val end = minOf(i + MAX_WRAP_CHARS, line.length)
            result += line.substring(i, end)
            i = end
        }
        return result
    }

    fun openArchiveDir(name: String) {
        val current = _state.value.archiveDir
        val next = if (current.isEmpty()) name else "$current/$name"
        _state.update { it.copy(archiveDir = next, archiveItems = childrenOf(next)) }
    }

    fun archiveUp() {
        val current = _state.value.archiveDir
        val parent = current.substringBeforeLast('/', "")
        _state.update { it.copy(archiveDir = parent, archiveItems = childrenOf(parent)) }
    }

    fun openArchiveEntry(name: String) = viewModelScope.launch(Dispatchers.IO) {
        val dir = _state.value.archiveDir
        val fullName = if (dir.isEmpty()) name else "$dir/$name"
        val archive = archiveEntriesPath ?: _state.value.path
        archiveEntriesPath = archive
        _state.update { it.copy(loading = true, message = null) }
        val result = runCatching { FileViewerRepository.extractEntry(archive, fullName, ksuApp.cacheDir) }
        result.fold(
            onSuccess = { file ->
                _state.update { it.copy(previewFile = file, previewTitle = name, inArchive = true) }
                load(file.path)
            },
            onFailure = { error ->
                _state.update { it.copy(loading = false, message = "无法预览条目：$name（${error.message}）") }
            },
        )
    }

    fun backToArchive() = viewModelScope.launch(Dispatchers.IO) {
        val parent = archiveEntriesPath ?: return@launch
        _state.update { it.copy(previewFile = null, previewTitle = "", inArchive = false) }
        load(parent)
    }

    private fun fail(path: String, size: Long, error: Throwable) {
        FileManagerRepository.logFailure("read $path", error)
        _state.update {
            it.copy(path = path, loading = false, fileSize = size, message = "无法打开文件：${error.message ?: "未知错误"}")
        }
    }

    fun onEditorContentChanged(canUndo: Boolean, canRedo: Boolean) {
        val isDirty = !(savedAtInitial && !canUndo)
        _state.update { it.copy(dirty = isDirty, canUndo = canUndo, canRedo = canRedo) }
    }

    fun onCursorChanged(line: Int, column: Int) {
        if (_state.value.cursorLine == line && _state.value.cursorColumn == column) return
        _state.update { it.copy(cursorLine = line, cursorColumn = column) }
    }

    /** File-level replace used only when fallback continuous text view is active. */
    fun replaceInContinuous(
        query: String,
        replacement: String,
        index: Int?,
        ignoreCase: Boolean,
        wholeWord: Boolean,
    ) = viewModelScope.launch(Dispatchers.IO) {
        val current = _state.value
        if (current.mode != FileViewMode.CONTINUOUS || current.isHex || current.inArchive || current.path.isBlank()) {
            postMessage("当前视图不支持替换")
            return@launch
        }
        if (current.fileSize <= 0 || current.fileSize > MAX_REPLACE_BYTES) {
            postMessage("文件过大，暂不支持整篇替换")
            return@launch
        }
        val bytes = runCatching {
            FileManagerRepository.readBytesCapped(current.path, current.fileSize.toInt())
        }.getOrNull()
        if (bytes == null) {
            postMessage("读取文件失败，无法替换")
            return@launch
        }
        val fullText = TextEncoding.decodeAll(bytes, detected)
        val updated: String
        val count: Int
        if (index == null) {
            val result = TextFind.replaceAll(fullText, query, replacement, ignoreCase, wholeWord)
            updated = result.first
            count = result.second
        } else {
            val one = TextFind.replaceOne(fullText, query, replacement, index, ignoreCase, wholeWord)
            if (one == null) {
                postMessage("没有找到匹配内容")
                return@launch
            }
            updated = one
            count = 1
        }
        if (count == 0) {
            postMessage("没有找到匹配内容")
            return@launch
        }
        val bom = if (detected.bomLength > 0) "\uFEFF" else ""
        val written = bom + updated
        val error = runCatching {
            FileManagerRepository.writeText(current.path, written, detected.charset)
        }.exceptionOrNull()
        if (error != null) {
            FileManagerRepository.logFailure("replace ${current.path}", error)
            postMessage("替换失败：${error.message ?: "未知错误"}")
            return@launch
        }
        pendingLine = ""
        logicalLine = 1
        textDecoder = null
        val newSize = written.toByteArray(detected.charset).size.toLong()
        _state.update {
            it.copy(
                fileSize = newSize, lines = emptyList(), lineNumbers = emptyList(), lineTexts = emptyList(),
                loadedBytes = 0L, hasMore = false, loading = true,
            )
        }
        readChunk(current.path, FileKind.TEXT, newSize, reset = true)
        postMessage("已替换 $count 处")
    }

    /** Stream Sora [Content] directly to disk preserving the original charset and BOM. */
    fun save(liveContent: Content?) = viewModelScope.launch(Dispatchers.IO) {
        val state = _state.value
        val content = liveContent ?: state.editorDocument ?: return@launch
        if (state.path.isBlank() || !state.dirty) return@launch
        if (state.inArchive) {
            _state.update { it.copy(message = "归档内条目为只读预览，无法保存回原压缩包") }
            return@launch
        }
        val error = runCatching {
            FileManagerRepository.openWriteStream(state.path).buffered(64 * 1024).use { out ->
                if (detected.bomLength > 0) {
                    val bomBytes = when (detected.charset) {
                        Charsets.UTF_16LE -> byteArrayOf(0xFF.toByte(), 0xFE.toByte())
                        Charsets.UTF_16BE -> byteArrayOf(0xFE.toByte(), 0xFF.toByte())
                        else -> byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
                    }
                    out.write(bomBytes)
                }
                ContentIO.writeTo(content, out, detected.charset, false)
            }
        }.exceptionOrNull()
        if (error == null) {
            savedAtInitial = false
            val newSize = runCatching { FileManagerRepository.fileSize(state.path) }.getOrDefault(state.fileSize)
            _state.update { it.copy(dirty = false, fileSize = newSize, message = "已保存") }
        } else {
            FileManagerRepository.logFailure("save ${state.path}", error)
            _state.update { it.copy(message = "保存失败：${error.message ?: "未知错误"}") }
        }
    }

    fun openAs(choice: String, explicitPath: String? = null) {
        val path = explicitPath ?: _state.value.path
        if (path.isBlank()) return
        lastOpenPath = path
        lastOpenAs = choice
        loadAs(path, choice)
    }

    private fun loadAs(path: String, choice: String) = viewModelScope.launch(Dispatchers.IO) {
        val size = runCatching { FileManagerRepository.fileSize(path) }.getOrDefault(0L)
        val mode = when (choice) {
            "archive", "apks" -> FileViewMode.ARCHIVE
            "image" -> FileViewMode.IMAGE
            "video" -> FileViewMode.VIDEO
            "audio" -> FileViewMode.AUDIO
            "font" -> FileViewMode.FONT
            "apk_info" -> FileViewMode.APK_INFO
            "hex" -> FileViewMode.CONTINUOUS
            else -> FileViewMode.EDIT
        }
        pendingLine = ""
        loadingMore = false
        forceHex = choice == "hex"
        logicalLine = 1
        savedAtInitial = true
        resetDecoder(encodingOverride ?: "自动")
        _state.update {
            it.copy(
                path = path, mode = mode, fileSize = size, loading = true, message = null,
                editorDocument = null, dirty = false, canUndo = false, canRedo = false,
                cursorLine = 1, cursorColumn = 1, userReadOnly = false, structuredBinary = false,
                lines = emptyList(), lineNumbers = emptyList(), lineTexts = emptyList(),
                loadedBytes = 0L, hasMore = false,
                isHex = forceHex,
                archiveItems = emptyList(), archiveDir = "",
                previewFile = null, pdfFile = null, videoFile = null, audioFile = null,
                fontFile = null, apkInfo = null, inArchive = false,
                encodingLabel = encodingOverride ?: "自动",
            )
        }
        when (mode) {
            FileViewMode.CONTINUOUS -> {
                readChunk(
                    path,
                    if (forceHex) FileKind.BINARY else FileKind.TEXT,
                    size,
                    reset = true,
                )
            }
            FileViewMode.ARCHIVE -> {
                archiveEntriesPath = path
                val result = runCatching { FileViewerRepository.listArchive(path, ksuApp.cacheDir) }
                result.fold(
                    onSuccess = { items ->
                        allArchiveItems = items
                        _state.update { it.copy(archiveDir = "", archiveItems = childrenOf(""), loading = false) }
                    },
                    onFailure = { error -> fail(path, size, error) },
                )
            }
            FileViewMode.EDIT -> {
                if (choice == "xml" || choice == "dex" || choice == "text" ||
                    choice == "script" || choice == "html" || choice == "svg" || choice == "ninepatch"
                ) {
                    if (tryLoadStructuredBinary(path, size, forceDex = choice == "dex")) return@launch
                }
                val startReadOnly = choice != "edit" && size > MAX_AUTO_EDIT_BYTES
                loadSoraDocument(path, size, startReadOnly = startReadOnly)
            }
            FileViewMode.IMAGE -> _state.update { it.copy(loading = false) }
            FileViewMode.VIDEO -> {
                val result = runCatching {
                    FileViewerRepository.copyToCache(
                        path, ksuApp.cacheDir, "video",
                        extension = path.substringAfterLast('.', "mp4").takeIf { it.length <= 5 } ?: "mp4",
                    )
                }
                result.fold(
                    onSuccess = { file -> _state.update { it.copy(videoFile = file, loading = false) } },
                    onFailure = { error -> fail(path, size, error) },
                )
            }
            FileViewMode.AUDIO, FileViewMode.FONT -> {
                val prefix = if (mode == FileViewMode.AUDIO) "audio" else "font"
                val extension = path.substringAfterLast('.', prefix).takeIf { it.length <= 5 } ?: prefix
                val result = runCatching {
                    FileViewerRepository.copyToCache(path, ksuApp.cacheDir, prefix, extension = extension)
                }
                result.fold(
                    onSuccess = { file ->
                        _state.update {
                            it.copy(
                                audioFile = file.takeIf { mode == FileViewMode.AUDIO },
                                fontFile = file.takeIf { mode == FileViewMode.FONT },
                                loading = false,
                            )
                        }
                    },
                    onFailure = { error -> fail(path, size, error) },
                )
            }
            FileViewMode.APK_INFO -> {
                val result = runCatching {
                    FileManagerRepository.apkInfo(path, ksuApp.cacheDir, ksuApp.packageManager)
                }
                result.fold(
                    onSuccess = { info ->
                        if (info == null) fail(path, size, IllegalStateException("不是有效的 APK"))
                        else _state.update { it.copy(apkInfo = info, loading = false) }
                    },
                    onFailure = { error -> fail(path, size, error) },
                )
            }
            else -> _state.update { it.copy(loading = false) }
        }
    }

    /** Pencil button: silently toggle edit/read-only mode in place (MT Manager style). */
    fun toggleEdit() {
        val current = _state.value
        when (current.mode) {
            FileViewMode.EDIT -> {
                if (current.inArchive) {
                    postMessage("归档内条目为只读预览，不支持编辑")
                    return
                }
                _state.update { it.copy(userReadOnly = !it.userReadOnly) }
            }
            FileViewMode.CONTINUOUS -> when {
                current.isHex -> postMessage("十六进制视图不支持文本编辑")
                current.inArchive -> postMessage("归档内条目为只读预览，不支持编辑")
                current.structuredBinary -> postMessage("二进制解码视图不支持直接编辑")
                else -> openAs("edit", current.path)
            }
            else -> postMessage("当前预览不支持文本编辑")
        }
    }

    fun setEncoding(label: String) {
        if (label == "自动") {
            if (encodingOverride == null) return
            encodingOverride = null
        } else {
            if (encodingOverride == label) return
            encodingOverride = label
        }
        val path = lastOpenPath.ifBlank { _state.value.path }
        if (path.isBlank()) return
        val choice = lastOpenAs
        if (choice == null) load(path) else loadAs(path, choice)
    }

    fun setDisplayName(name: String?) = _state.update { it.copy(displayName = name.orEmpty()) }

    fun postMessage(text: String) = _state.update { it.copy(message = text) }

    fun messageShown() = _state.update { it.copy(message = null) }
}

/**
 * Streaming reader that replaces non-printable ASCII control characters (including 0x00 NUL
 * and 0x7F DEL) with U+FFFD so binary/ELF files render as "ELF..." like MT Manager instead
 * of Sora's boxed [DEL]/[NUL] control-code badges.
 */
private class SanitizingReader(input: Reader) : FilterReader(input) {
    private fun sanitizeChar(c: Int): Int {
        if (c < 0) return c
        return if ((c < 0x20 && c != '\n'.code && c != '\r'.code && c != '\t'.code) || c == 0x7F) {
            '\uFFFD'.code
        } else {
            c
        }
    }

    override fun read(): Int = sanitizeChar(super.read())

    override fun read(cbuf: CharArray, off: Int, len: Int): Int {
        val count = super.read(cbuf, off, len)
        if (count <= 0) return count
        for (i in off until off + count) {
            val code = cbuf[i].code
            if ((code < 0x20 && code != '\n'.code && code != '\r'.code && code != '\t'.code) || code == 0x7F) {
                cbuf[i] = '\uFFFD'
            }
        }
        return count
    }
}
