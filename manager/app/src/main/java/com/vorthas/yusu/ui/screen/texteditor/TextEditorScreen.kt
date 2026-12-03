package com.vorthas.yusu.ui.screen.texteditor

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Typeface
import android.graphics.pdf.PdfRenderer
import android.media.MediaPlayer
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.widget.MediaController
import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.vorthas.yusu.R
import com.vorthas.yusu.data.filemanager.FileKind
import com.vorthas.yusu.data.filemanager.FileManagerRepository
import com.vorthas.yusu.ui.LocalUiMode
import com.vorthas.yusu.ui.UiMode
import com.vorthas.yusu.ui.navigation3.LocalNavigator
import io.github.rosemoe.sora.event.ContentChangeEvent
import io.github.rosemoe.sora.event.PublishSearchResultEvent
import io.github.rosemoe.sora.event.SelectionChangeEvent
import io.github.rosemoe.sora.widget.CodeEditor
import io.github.rosemoe.sora.widget.EditorSearcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.roundToInt
import top.yukonga.miuix.kmp.basic.InfiniteProgressIndicator
import top.yukonga.miuix.kmp.basic.Scaffold as MiuixScaffold
import top.yukonga.miuix.kmp.basic.TopAppBar as MiuixTopAppBar
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** Miuix mode has no MaterialTheme, so Material3 Text must be given an explicit color. */
@Composable
private fun viewerTextColor(): Color = when (LocalUiMode.current) {
    UiMode.Miuix -> MiuixTheme.colorScheme.onBackground
    UiMode.Material -> MaterialTheme.colorScheme.onSurface
}

/** Editor background follows the app's current theme (material / miuix, light / dark). */
@Composable
private fun editorBackground(): Color = when (LocalUiMode.current) {
    UiMode.Miuix -> MiuixTheme.colorScheme.background
    UiMode.Material -> MaterialTheme.colorScheme.surface
}

@Composable
private fun editorSurface(): Color = when (LocalUiMode.current) {
    UiMode.Miuix -> MiuixTheme.colorScheme.surface
    UiMode.Material -> MaterialTheme.colorScheme.surfaceContainer
}

@Composable
private fun editorAccent(): Color = when (LocalUiMode.current) {
    UiMode.Miuix -> MiuixTheme.colorScheme.primary
    UiMode.Material -> MaterialTheme.colorScheme.primary
}

/** One find hit for the fallback ContinuousViewer (hex / decoded binary). */
private data class FindHit(val row: Int, val start: Int, val end: Int)

/**
 * MT-style shell: one shared top bar + content + bottom symbol bar. The same frame is used
 * for the editor, hex viewer and archive browser so every file type feels identical.
 */
@Composable
internal fun TextEditorContent(
    state: TextEditorUiState,
    actions: TextEditorActions,
    modifier: Modifier,
) {
    val focusManager = LocalFocusManager.current
    var editorRef by remember { mutableStateOf<CodeEditor?>(null) }
    var findOpen by remember(state.path) { mutableStateOf(false) }
    var query by remember(state.path) { mutableStateOf("") }
    var replacement by remember(state.path) { mutableStateOf("") }
    var replaceExpanded by remember(state.path) { mutableStateOf(false) }
    var ignoreCase by remember(state.path) { mutableStateOf(false) }
    var wholeWord by remember(state.path) { mutableStateOf(false) }
    var matchIndex by remember(state.path) { mutableIntStateOf(0) }
    var soraMatchCount by remember(state.path) { mutableIntStateOf(0) }
    var soraMatchIndex by remember(state.path) { mutableIntStateOf(0) }
    var encodingOpen by remember(state.path) { mutableStateOf(false) }
    var continuousHits by remember(state.path) { mutableStateOf<List<FindHit>>(emptyList()) }
    // Wait for the screen enter transition to finish before mounting the heavy editor view
    // so navigating into large files never stutters mid-animation. File I/O still starts
    // immediately on Dispatchers.IO while the lightweight spinner animates smoothly.
    var transitionSettled by remember(state.path) { mutableStateOf(false) }
    LaunchedEffect(state.path) {
        delay(280)
        transitionSettled = true
    }
    val viewerListState = rememberLazyListState()

    // Drive Sora's built-in background searcher for EDIT mode.
    LaunchedEffect(editorRef, findOpen, query, ignoreCase, wholeWord, state.mode, state.documentVersion) {
        val editor = editorRef ?: return@LaunchedEffect
        if (state.mode != FileViewMode.EDIT) return@LaunchedEffect
        if (!findOpen || query.isEmpty()) {
            if (editor.searcher.hasQuery()) {
                runCatching { editor.searcher.stopSearch() }
            }
            soraMatchCount = 0
            soraMatchIndex = 0
            return@LaunchedEffect
        }
        delay(80)
        val searchType = if (wholeWord) {
            EditorSearcher.SearchOptions.TYPE_WHOLE_WORD
        } else {
            EditorSearcher.SearchOptions.TYPE_NORMAL
        }
        runCatching {
            editor.searcher.search(query, EditorSearcher.SearchOptions(searchType, ignoreCase))
        }
    }

    // Background search for CONTINUOUS mode (hex / decoded AXML / DEX).
    LaunchedEffect(findOpen, state.lines, state.mode, query, ignoreCase, wholeWord) {
        if (!findOpen || query.isEmpty() || state.mode != FileViewMode.CONTINUOUS) {
            continuousHits = emptyList()
            return@LaunchedEffect
        }
        if (state.lines.size > 500) delay(100)
        continuousHits = withContext(Dispatchers.Default) {
            state.lines.flatMapIndexed { row, line ->
                TextFind.find(line, query, ignoreCase, wholeWord).map { FindHit(row, it.start, it.end) }
            }
        }
    }

    LaunchedEffect(continuousHits.size) {
        matchIndex = if (continuousHits.isEmpty()) 0 else matchIndex.coerceIn(0, continuousHits.lastIndex)
    }
    LaunchedEffect(matchIndex, state.mode, continuousHits) {
        val hit = continuousHits.getOrNull(matchIndex)
        if (state.mode == FileViewMode.CONTINUOUS && hit != null) {
            viewerListState.animateScrollToItem(hit.row.coerceAtLeast(0))
        }
    }

    val contentActions = actions.copy(
        onSymbolInsert = { symbol ->
            if (state.mode == FileViewMode.EDIT && !state.readOnly) {
                editorRef?.commitText(symbol)
            }
        },
    )
    val title = state.displayName.ifEmpty { state.path.substringAfterLast('/') }

    val activeMatchCount = if (state.mode == FileViewMode.EDIT) soraMatchCount else continuousHits.size
    val activeMatchIndex = if (state.mode == FileViewMode.EDIT) soraMatchIndex else matchIndex

    fun gotoPreviousMatch() {
        if (state.mode == FileViewMode.EDIT) {
            val editor = editorRef ?: return
            runCatching {
                if (editor.searcher.hasQuery() && editor.searcher.matchedPositionCount > 0) {
                    editor.searcher.gotoPrevious()
                    soraMatchIndex = editor.searcher.currentMatchedPositionIndex.coerceAtLeast(0)
                    soraMatchCount = editor.searcher.matchedPositionCount
                }
            }
        } else if (continuousHits.isNotEmpty()) {
            matchIndex = ((matchIndex - 1) % continuousHits.size + continuousHits.size) % continuousHits.size
        }
    }

    fun gotoNextMatch() {
        if (state.mode == FileViewMode.EDIT) {
            val editor = editorRef ?: return
            runCatching {
                if (editor.searcher.hasQuery() && editor.searcher.matchedPositionCount > 0) {
                    editor.searcher.gotoNext()
                    soraMatchIndex = editor.searcher.currentMatchedPositionIndex.coerceAtLeast(0)
                    soraMatchCount = editor.searcher.matchedPositionCount
                }
            }
        } else if (continuousHits.isNotEmpty()) {
            matchIndex = (matchIndex + 1) % continuousHits.size
        }
    }

    fun replaceCurrent() {
        if (state.mode == FileViewMode.EDIT) {
            if (state.readOnly) {
                actions.onNotify("当前为只读模式，请点击铅笔启用编辑")
                return
            }
            val editor = editorRef ?: return
            runCatching {
                if (!editor.searcher.hasQuery() || editor.searcher.matchedPositionCount <= 0) {
                    actions.onNotify("没有找到匹配内容")
                    return
                }
                if (!editor.searcher.isMatchedPositionSelected) {
                    editor.searcher.gotoNext()
                }
                editor.searcher.replaceCurrentMatch(replacement)
            }
        } else {
            actions.onReplaceInContinuous(query, replacement, matchIndex, ignoreCase, wholeWord)
        }
    }

    fun replaceAll() {
        if (state.mode == FileViewMode.EDIT) {
            if (state.readOnly) {
                actions.onNotify("当前为只读模式，请点击铅笔启用编辑")
                return
            }
            val editor = editorRef ?: return
            runCatching {
                if (!editor.searcher.hasQuery() || editor.searcher.matchedPositionCount <= 0) {
                    actions.onNotify("没有找到匹配内容")
                    return
                }
                val count = editor.searcher.matchedPositionCount
                editor.searcher.replaceAll(replacement) {
                    actions.onNotify("已替换 $count 处")
                }
            }
        } else {
            actions.onReplaceInContinuous(query, replacement, null, ignoreCase, wholeWord)
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(editorBackground())
            .windowInsetsPadding(WindowInsets.statusBars)
            .windowInsetsPadding(WindowInsets.navigationBars)
            // Keep the editor body, search bar and symbol bar above the IME.
            .imePadding(),
    ) {
        if (state.mode == FileViewMode.ARCHIVE) {
            MtArchiveTopBar(
                title = title,
                info = "文件夹: ${state.archiveItems.count { it.directory }}  文件: ${state.archiveItems.count { !it.directory }}",
                onBack = actions.onBack,
                onMenu = actions.onOpenWith,
            )
        } else {
            MtEditorTopBar(
                title = title,
                statusLine = when (state.mode) {
                    FileViewMode.IMAGE -> "图片"
                    FileViewMode.VIDEO -> "视频"
                    FileViewMode.AUDIO -> "音乐"
                    FileViewMode.FONT -> "字体"
                    FileViewMode.APK_INFO -> "APK"
                    FileViewMode.CONTINUOUS -> "${if (state.isHex) "十六进制" else "文本"} · ${state.encodingLabel}"
                    FileViewMode.EDIT -> "${state.cursorLine}:${state.cursorColumn}  ${state.encodingLabel}"
                    else -> "1:1  ${state.encodingLabel}"
                },
                onBack = actions.onBack,
                onSave = { actions.onSave(editorRef?.text) },
                canSave = state.dirty && !state.readOnly && !state.inArchive,
                onMenu = actions.onOpenWith,
                onUndo = { editorRef?.let { if (it.canUndo()) it.undo() } },
                canUndo = state.mode == FileViewMode.EDIT && !state.readOnly && state.canUndo,
                onRedo = { editorRef?.let { if (it.canRedo()) it.redo() } },
                canRedo = state.mode == FileViewMode.EDIT && !state.readOnly && state.canRedo,
                onToggleEdit = {
                    if (!state.readOnly) focusManager.clearFocus()
                    actions.onToggleEdit()
                },
                editing = !state.readOnly,
                findOpen = findOpen,
                onFind = {
                    if (state.mode == FileViewMode.EDIT || state.mode == FileViewMode.CONTINUOUS) {
                        val next = !findOpen
                        findOpen = next
                        if (!next) {
                            editorRef?.searcher?.let { s -> if (s.hasQuery()) runCatching { s.stopSearch() } }
                            soraMatchCount = 0
                            soraMatchIndex = 0
                            focusManager.clearFocus()
                        }
                    } else {
                        actions.onNotify("当前预览不支持文本搜索")
                    }
                },
                onEncoding = { encodingOpen = true },
            )
        }
        Box(Modifier.weight(1f).fillMaxWidth().clipToBounds()) {
            val showSpinner = !transitionSettled || (state.loading &&
                ((state.mode == FileViewMode.EDIT && state.editorDocument == null) ||
                    (state.mode != FileViewMode.EDIT && state.lines.isEmpty())))
            if (showSpinner) {
                Box(Modifier.align(Alignment.Center)) {
                    when (LocalUiMode.current) {
                        UiMode.Miuix -> InfiniteProgressIndicator()
                        UiMode.Material -> LoadingIndicator()
                    }
                }
            } else {
                when (state.mode) {
                    FileViewMode.EDIT -> EditableText(
                        state = state,
                        actions = contentActions,
                        onEditorReady = { editorRef = it },
                        onSearchResult = { count, index ->
                            soraMatchCount = count
                            soraMatchIndex = index
                        },
                    )
                    FileViewMode.CONTINUOUS -> ContinuousViewer(
                        state, contentActions, viewerListState, continuousHits, matchIndex,
                    )
                    FileViewMode.ARCHIVE -> ArchiveViewer(state, contentActions)
                    FileViewMode.IMAGE -> ImageViewer(state)
                    FileViewMode.VIDEO -> VideoViewer(state)
                    FileViewMode.AUDIO -> AudioViewer(state)
                    FileViewMode.FONT -> FontViewer(state)
                    FileViewMode.APK_INFO -> ApkInfoViewer(state)
                    FileViewMode.SQLITE -> SqliteViewer(state)
                    FileViewMode.PDF -> PdfViewer(state)
                }
            }
        }
        AnimatedVisibility(
            visible = findOpen && state.mode != FileViewMode.ARCHIVE,
            enter = expandVertically(
                animationSpec = tween(durationMillis = 220, easing = FastOutSlowInEasing),
                expandFrom = Alignment.Top,
            ) + fadeIn(animationSpec = tween(durationMillis = 180)),
            exit = shrinkVertically(
                animationSpec = tween(durationMillis = 190, easing = FastOutSlowInEasing),
                shrinkTowards = Alignment.Top,
            ) + fadeOut(animationSpec = tween(durationMillis = 150)),
        ) {
            MtFindReplaceBar(
                query = query,
                onQueryChange = { query = it; matchIndex = 0; soraMatchIndex = 0 },
                replacement = replacement,
                onReplacementChange = { replacement = it },
                expanded = replaceExpanded,
                onToggleExpanded = { replaceExpanded = !replaceExpanded },
                ignoreCase = ignoreCase,
                onToggleCase = { ignoreCase = !ignoreCase },
                wholeWord = wholeWord,
                onToggleWord = { wholeWord = !wholeWord },
                matchIndex = activeMatchIndex,
                matchCount = activeMatchCount,
                replaceEnabled = query.isNotEmpty() && activeMatchCount > 0 &&
                    ((state.mode == FileViewMode.EDIT && !state.readOnly) ||
                        (state.mode == FileViewMode.CONTINUOUS && !state.isHex)),
                onPrevious = { gotoPreviousMatch() },
                onNext = { gotoNextMatch() },
                onReplace = { replaceCurrent() },
                onReplaceAll = { replaceAll() },
            )
        }
        when (state.mode) {
            FileViewMode.ARCHIVE -> MtArchiveBottomBar(onUp = actions.onArchiveUp, onBack = actions.onBack)
            FileViewMode.IMAGE, FileViewMode.VIDEO, FileViewMode.AUDIO, FileViewMode.FONT,
            FileViewMode.APK_INFO, FileViewMode.PDF, FileViewMode.SQLITE -> { /* viewer-specific bars */ }
            else -> MtSymbolBar(onInsert = { contentActions.onSymbolInsert(it) })
        }
        if (encodingOpen) {
            MtEncodingDialog(
                current = if (state.encodingLabel.startsWith("自动")) "自动" else state.encodingLabel,
                onSelect = actions.onSetEncoding,
                onDismiss = { encodingOpen = false },
            )
        }
    }
}

@Composable
private fun EditableText(
    state: TextEditorUiState,
    actions: TextEditorActions,
    onEditorReady: (CodeEditor) -> Unit = {},
    onSearchResult: (count: Int, index: Int) -> Unit = { _, _ -> },
) {
    val bgColor = editorBackground()
    val surfaceColor = editorSurface()
    val textColor = viewerTextColor()
    val accentColor = editorAccent()
    val isDark = bgColor.luminance() < 0.5f
    val bgArgb = bgColor.toArgb()
    val surfaceArgb = surfaceColor.toArgb()
    val textArgb = textColor.toArgb()
    val accentArgb = accentColor.toArgb()

    val latestActions by rememberUpdatedState(actions)
    val latestSearchResult by rememberUpdatedState(onSearchResult)
    val holder = remember {
        object {
            var editor: CodeEditor? = null
            var appliedVersion = -1
            var appliedLang: SourceSyntax.Lang? = null
            var appliedDark: Boolean? = null
            var appliedBg = 0
            var appliedAccent = 0
            var appliedWrap: Boolean? = null
        }
    }

    // Damped vertical overscroll translation (matching File Manager's rebound feel):
    // moves the entire CodeEditor (line numbers + text together) immediately on edge
    // pull with zero stretch distortion and zero horizontal bounce, then rebounds smoothly.
    val bounceOffset = remember { Animatable(0f) }
    val bounceScope = rememberCoroutineScope()
    var bounceJob by remember { mutableStateOf<Job?>(null) }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .clipToBounds()
            .pointerInput(state.path) {
                val damping = 0.45f
                val maxBouncePx = 150f
                awaitEachGesture {
                    val down = awaitFirstDown(pass = PointerEventPass.Initial, requireUnconsumed = false)
                    var pullingEdge = 0 // 0 = none, 1 = top pull down, -1 = bottom pull up
                    var accumulated = 0f
                    do {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        val editor = holder.editor
                        // Yield immediately to multi-touch pinch zoom, selection handles, or long-press drag selection.
                        if (event.changes.size > 1 || editor == null ||
                            editor.eventHandler.hasAnyHeldHandle() ||
                            editor.eventHandler.isDragSelecting
                        ) {
                            if (pullingEdge != 0) {
                                pullingEdge = 0
                                bounceJob?.cancel()
                                bounceJob = bounceScope.launch {
                                    bounceOffset.animateTo(0f, tween(240, easing = LinearOutSlowInEasing))
                                }
                            }
                            continue
                        }
                        val change = event.changes.firstOrNull { it.id == down.id } ?: continue
                        val delta = change.positionChange()
                        val dx = delta.x
                        val dy = delta.y
                        if (dy == 0f) continue

                        if (pullingEdge == 0) {
                            // Only engage on predominantly vertical drags at the exact top or bottom edge,
                            // so horizontal scrolling and L-gestures never trigger vertical/horizontal bounce.
                            if (abs(dy) > abs(dx)) {
                                val atTop = editor.offsetY <= 0
                                val atBottom = editor.offsetY >= editor.scrollMaxY
                                if (atTop && dy > 0f) {
                                    pullingEdge = 1
                                    accumulated = dy
                                    val target = (accumulated * damping).coerceIn(0f, maxBouncePx)
                                    bounceJob?.cancel()
                                    bounceJob = bounceScope.launch { bounceOffset.snapTo(target) }
                                    change.consume()
                                } else if (atBottom && dy < 0f) {
                                    pullingEdge = -1
                                    accumulated = dy
                                    val target = (accumulated * damping).coerceIn(-maxBouncePx, 0f)
                                    bounceJob?.cancel()
                                    bounceJob = bounceScope.launch { bounceOffset.snapTo(target) }
                                    change.consume()
                                }
                            }
                        } else {
                            accumulated += dy
                            val clamped = if (pullingEdge == 1) {
                                accumulated.coerceAtLeast(0f)
                            } else {
                                accumulated.coerceAtMost(0f)
                            }
                            if (clamped == 0f) {
                                pullingEdge = 0
                                bounceJob?.cancel()
                                bounceJob = bounceScope.launch { bounceOffset.snapTo(0f) }
                            } else {
                                val target = (clamped * damping).coerceIn(-maxBouncePx, maxBouncePx)
                                bounceJob?.cancel()
                                bounceJob = bounceScope.launch { bounceOffset.snapTo(target) }
                                change.consume()
                            }
                        }
                    } while (event.changes.any { it.pressed })

                    if (pullingEdge != 0 || bounceOffset.value != 0f) {
                        bounceJob?.cancel()
                        bounceJob = bounceScope.launch {
                            bounceOffset.animateTo(0f, tween(280, easing = LinearOutSlowInEasing))
                        }
                    }
                }
            },
    ) {
        AndroidView(
            modifier = Modifier
                .fillMaxSize()
                .offset { IntOffset(0, bounceOffset.value.roundToInt()) },
            factory = { context ->
                CodeEditor(context).apply {
                    holder.editor = this
                    configureMtCodeEditor(this, isDark, bgArgb, surfaceArgb, textArgb, accentArgb)
                    subscribeEvent(ContentChangeEvent::class.java) { event, _ ->
                        if (event.action == ContentChangeEvent.ACTION_SET_NEW_TEXT) return@subscribeEvent
                        latestActions.onEditorContentChanged(canUndo(), canRedo())
                    }
                    subscribeEvent(SelectionChangeEvent::class.java) { event, _ ->
                        latestActions.onCursorChanged(event.left.line + 1, event.left.column + 1)
                    }
                    subscribeEvent(PublishSearchResultEvent::class.java) { _, _ ->
                        val s = searcher
                        if (!s.hasQuery()) {
                            latestSearchResult(0, 0)
                            return@subscribeEvent
                        }
                        runCatching {
                            latestSearchResult(
                                s.matchedPositionCount.coerceAtLeast(0),
                                s.currentMatchedPositionIndex.coerceAtLeast(0),
                            )
                        }.onFailure {
                            latestSearchResult(0, 0)
                        }
                    }
                    onEditorReady(this)
                }
            },
            update = { view ->
                holder.editor = view
                if (holder.appliedDark != isDark || holder.appliedBg != bgArgb || holder.appliedAccent != accentArgb) {
                    holder.appliedDark = isDark
                    holder.appliedBg = bgArgb
                    holder.appliedAccent = accentArgb
                    view.colorScheme = MtSoraColorScheme(isDark, bgArgb, surfaceArgb, textArgb, accentArgb)
                    holder.appliedLang = null // rebind language so bold/italic styles match theme
                }
                if (holder.appliedLang != state.detectedLang) {
                    holder.appliedLang = state.detectedLang
                    view.setEditorLanguage(MtSoraLanguage(state.detectedLang, isDark))
                }
                if (holder.appliedWrap != state.wordWrap) {
                    holder.appliedWrap = state.wordWrap
                    view.isWordwrap = state.wordWrap
                }
                // Use isEditable (never isEnabled = false) so read-only scrolling, flinging,
                // pinch zoom and vertical bounce stay 100% responsive.
                if (view.isEditable != !state.readOnly) {
                    view.isEditable = !state.readOnly
                }
                val doc = state.editorDocument
                if (doc != null && holder.appliedVersion != state.documentVersion) {
                    holder.appliedVersion = state.documentVersion
                    view.setText(doc, true, null)
                }
            },
            onRelease = { view ->
                if (holder.editor === view) holder.editor = null
                view.release()
            },
        )
    }
}

/**
 * MT-style continuous viewer: the file's raw lines are displayed from byte 0 in one
 * scrollable list. More data is appended automatically near the end; no page controls.
 */
@Composable
private fun ContinuousViewer(
    state: TextEditorUiState,
    actions: TextEditorActions,
    listState: LazyListState,
    findHits: List<FindHit>,
    currentHitIndex: Int,
) {
    val lines = state.lines
    val hitsByRow = remember(findHits) { findHits.filter { it.row >= 0 }.groupBy { it.row } }
    val activeHit = findHits.getOrNull(currentHitIndex)
    Box(Modifier.fillMaxSize()) {
        LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
            itemsIndexed(lines, key = { index, _ -> index }) { index, line ->
                val number = state.lineNumbers.getOrNull(index) ?: (index + 1)
                val showNumber = !state.isHex &&
                    (index == 0 || state.lineNumbers.getOrNull(index - 1) != number)
                val base = state.lineTexts.getOrNull(index) ?: AnnotatedString(line)
                val rowHits = hitsByRow[index].orEmpty()
                val styled = if (rowHits.isEmpty()) base else buildAnnotatedString {
                    append(base)
                    rowHits.forEach { hit ->
                        if (hit.start < hit.end && hit.end <= line.length) {
                            addStyle(
                                SpanStyle(
                                    background = if (hit == activeHit) Color(0xFFFFB300) else Color(0x664FA3FF),
                                ),
                                hit.start,
                                hit.end,
                            )
                        }
                    }
                }
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                    verticalAlignment = Alignment.Top,
                ) {
                    Text(
                        text = if (showNumber) number.toString() else "",
                        color = Color(0xFF6E7681),
                        style = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 11.sp, lineHeight = 17.sp),
                        modifier = Modifier.width(40.dp),
                    )
                    Text(
                        text = styled,
                        color = viewerTextColor(),
                        style = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 12.sp, lineHeight = 17.sp),
                        modifier = Modifier.weight(1f),
                    )
                }
            }
            item {
                if (state.hasMore) {
                    LaunchedEffect(state.loadedBytes) { actions.onLoadMore() }
                    Text(
                        "继续载入…",
                        color = Color(0xFF64B5F6),
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    )
                } else if (lines.isEmpty()) {
                    Text("（空文件）", color = viewerTextColor(), modifier = Modifier.padding(12.dp))
                }
            }
        }
        // Isolated so per-frame scroll state only recomposes this small bar, not the rows.
        Box(Modifier.align(Alignment.TopEnd)) { ContinuousScrollbar(listState) }
    }
}

@Composable
private fun ContinuousScrollbar(listState: LazyListState) {
    val layoutInfo = listState.layoutInfo
    val total = layoutInfo.totalItemsCount
    if (total <= 0) return
    val first = listState.firstVisibleItemIndex.toFloat() +
        listState.firstVisibleItemScrollOffset.toFloat() /
        (layoutInfo.visibleItemsInfo.firstOrNull()?.size?.toFloat() ?: 1f)
    val thumb = (layoutInfo.visibleItemsInfo.size.toFloat() / total).coerceIn(0.04f, 1f)
    val progress = (first / total).coerceIn(0f, 1f - thumb)
    Box(
        Modifier
            .fillMaxHeight()
            .width(5.dp)
            .drawBehind {
                drawRoundRect(
                    color = Color(0xFF8A94A6).copy(alpha = 0.55f),
                    topLeft = androidx.compose.ui.geometry.Offset(1f, progress * size.height),
                    size = androidx.compose.ui.geometry.Size(3f, thumb * size.height),
                    cornerRadius = androidx.compose.ui.geometry.CornerRadius(1.5f),
                )
            },
    )
}

@Composable
private fun ArchiveViewer(state: TextEditorUiState, actions: TextEditorActions) {
    Column(Modifier.fillMaxSize()) {
        // MT-style path bar: tap to go up, directories are browsable like normal folders.
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "/${state.archiveDir}".trimEnd('/'),
                color = Color(0xFFFFB74D),
                style = MaterialTheme.typography.labelSmall,
                modifier = Modifier
                    .weight(1f)
                    .clickable(enabled = state.archiveDir.isNotEmpty()) { actions.onArchiveUp() },
            )
            if (state.inArchive) {
                Button(onClick = actions.onArchiveBack) { Text("返回条目预览") }
            }
        }
        LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
            // MT always shows a ".." parent entry at the top of each directory.
            if (state.archiveDir.isNotEmpty()) {
                item {
                    MtArchiveRow(name = "..", isDirectory = true, info = "", onClick = actions.onArchiveUp)
                }
            }
            items(state.archiveItems) { item ->
                MtArchiveRow(
                    name = item.name,
                    isDirectory = item.directory,
                    info = if (item.directory) "" else FileManagerRepository.formatSize(item.size),
                    onClick = {
                        if (item.directory) actions.onArchiveDir(item.name)
                        else actions.onArchiveEntry(item.name)
                    },
                )
            }
        }
    }
}

@Composable
private fun ImageViewer(state: TextEditorUiState) {
    var bitmap by remember(state.path) { mutableStateOf<Bitmap?>(null) }
    var message by remember(state.path) { mutableStateOf<String?>(null) }
    LaunchedEffect(state.path) {
        val result = withContext(Dispatchers.IO) {
            runCatching {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                FileManagerRepository.openStream(state.path).use { BitmapFactory.decodeStream(it, null, bounds) }
                val scale = maxOf(1, kotlin.math.ceil(maxOf(bounds.outWidth, bounds.outHeight) / 2048f).toInt())
                val options = BitmapFactory.Options().apply { inSampleSize = scale }
                FileManagerRepository.openStream(state.path).use { BitmapFactory.decodeStream(it, null, options) }
            }
        }
        result.fold(
            onSuccess = { bitmap = it; message = if (it == null) "无法解码该图片" else null },
            onFailure = { message = "无法读取图片：${it.message}" },
        )
    }
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        val image = bitmap
        if (image != null) {
            AndroidView(
                modifier = Modifier.fillMaxSize().background(Color.Black),
                factory = { context -> ZoomableImageView(context) },
                update = { view -> view.setZoomBitmap(image) },
            )
        } else {
            Text(message ?: "正在解码图片…", color = viewerTextColor())
        }
    }
}

@Composable
private fun VideoViewer(state: TextEditorUiState) {
    val file = state.videoFile
    AndroidView(
        modifier = Modifier.fillMaxSize().background(Color.Black),
        factory = { context ->
            val view = ControlledVideoView(context)
            val controller = MediaController(context)
            view.playerController = controller
            view.setMediaController(controller)
            controller.setAnchorView(view)
            view
        },
        update = { view ->
            if (file != null && view.tag != file.path) {
                view.tag = file.path
                view.setVideoURI(Uri.fromFile(file))
                view.setOnPreparedListener { player ->
                    player.start()
                    view.playerController?.show()
                }
            }
        },
    )
}

/** Minimal music preview: play/pause/stop through MediaPlayer on the cached file. */
@Composable
private fun AudioViewer(state: TextEditorUiState) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val file = state.audioFile
    var playing by remember(file) { mutableStateOf(false) }
    var message by remember(file) { mutableStateOf<String?>(null) }
    var playerRef by remember(file) { mutableStateOf<MediaPlayer?>(null) }

    DisposableEffect(file) {
        val player = MediaPlayer()
        playerRef = player
        if (file != null) {
            runCatching {
                player.setDataSource(file.path)
                player.setOnPreparedListener {
                    it.start()
                    playing = true
                }
                player.setOnCompletionListener { playing = false }
                player.setOnErrorListener { _, _, _ -> message = "无法播放该音频"; playing = false; true }
                player.prepareAsync()
            }.onFailure { message = "无法播放音频：${it.message}" }
        }
        onDispose {
            runCatching { player.stop() }
            player.release()
            if (playerRef === player) playerRef = null
        }
    }

    Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.Center) {
        Text(
            text = file?.name ?: "无音频文件",
            color = viewerTextColor(),
            style = MaterialTheme.typography.titleMedium,
        )
        message?.let { Text(it, color = Color(0xFFFF8A80), modifier = Modifier.padding(top = 8.dp)) }
        Row(Modifier.padding(top = 16.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Button(onClick = {
                runCatching {
                    if (playing) playerRef?.pause() else playerRef?.start()
                    playing = !playing && playerRef != null
                }.onFailure { message = "播放失败：${it.message}" }
            }) { Text(if (playing) "暂停" else "播放") }
            Button(onClick = {
                runCatching { playerRef?.seekTo(0); playerRef?.pause(); playing = false }
            }) { Text("停止") }
        }
        Text("音频预览请root环境外放音量；本页仅提供基础播放控制。", color = Color(0xFF8A94A6), fontSize = 11.sp,
            modifier = Modifier.padding(top = 16.dp))
    }
}

/** Preview TrueType/OpenType files with Typeface loaded from the cached copy. */
@Composable
private fun FontViewer(state: TextEditorUiState) {
    val file = state.fontFile
    var typeface by remember(file) { mutableStateOf<Typeface?>(null) }
    var message by remember(file) { mutableStateOf<String?>(null) }
    LaunchedEffect(file) {
        if (file == null) return@LaunchedEffect
        runCatching { Typeface.createFromFile(file) }
            .fold(onSuccess = { typeface = it }, onFailure = { message = "无法加载字体：${it.message}" })
    }
    Column(Modifier.fillMaxSize().padding(20.dp)) {
        Text(file?.name ?: "无字体文件", color = viewerTextColor(), style = MaterialTheme.typography.titleMedium)
        message?.let { Text(it, color = Color(0xFFFF8A80), modifier = Modifier.padding(top = 8.dp)) }
        Text(
            text = "YuSU 字体预览 ABC abc 123\n中文显示效果：天地玄黄，宇宙洪荒",
            color = viewerTextColor(),
            style = TextStyle(fontFamily = typeface?.let { FontFamily(it) } ?: FontFamily.Default, fontSize = 22.sp),
            modifier = Modifier.padding(top = 24.dp),
        )
    }
}

/** "Apk信息" tile: real metadata from PackageManager instead of a silent fallback. */
@Composable
private fun ApkInfoViewer(state: TextEditorUiState) {
    val info = state.apkInfo
    Column(Modifier.fillMaxSize().padding(20.dp).verticalScroll(rememberScrollState())) {
        Text(info?.label ?: "无法解析 APK", color = viewerTextColor(), style = MaterialTheme.typography.titleLarge)
        info?.let {
            listOf(
                "包名" to it.packageName,
                "版本" to "${it.versionName} (${it.versionCode})",
                "最小 SDK / 目标 SDK" to "${it.minSdk} / ${it.targetSdk}",
                "大小" to FileManagerRepository.formatSize(it.fileSize),
                "已安装版本" to (it.installedVersionName ?: "未安装"),
            ).forEach { (label, value) ->
                Text("$label：$value", color = viewerTextColor(), fontSize = 13.sp,
                    modifier = Modifier.padding(top = 12.dp))
            }
        }
    }
}

@Composable
private fun SqliteViewer(state: TextEditorUiState) {
    LazyColumn(Modifier.fillMaxSize()) {
        items(state.sqliteTables) { table ->
            Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp)) {
                Text("表：${table.name}", color = Color(0xFF42A5F5), style = MaterialTheme.typography.titleSmall)
                Text(table.columns.joinToString(" | "), color = viewerTextColor(), style = MaterialTheme.typography.labelSmall)
                table.rows.forEach { row ->
                    Text(
                        text = row.joinToString(" | ") { it ?: "NULL" },
                        color = viewerTextColor(),
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
            }
        }
    }
}

@Composable
private fun PdfViewer(state: TextEditorUiState) {
    val file = state.pdfFile
    var page by remember(file) { mutableIntStateOf(0) }
    var pageCount by remember(file) { mutableIntStateOf(0) }
    var bitmap by remember(file) { mutableStateOf<Bitmap?>(null) }
    var message by remember(file) { mutableStateOf<String?>(null) }
    LaunchedEffect(file, page) {
        if (file == null) return@LaunchedEffect
        val result = withContext(Dispatchers.IO) {
            runCatching {
                ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { descriptor ->
                    PdfRenderer(descriptor).use { renderer ->
                        val total = renderer.pageCount
                        if (total == 0) error("PDF 没有可显示页面")
                        val index = page.coerceIn(0, total - 1)
                        renderer.openPage(index).use { pdfPage ->
                            val scale = minOf(1f, 1600f / maxOf(pdfPage.width, pdfPage.height))
                            val rendered = Bitmap.createBitmap(
                                (pdfPage.width * scale).toInt().coerceAtLeast(1),
                                (pdfPage.height * scale).toInt().coerceAtLeast(1),
                                Bitmap.Config.ARGB_8888,
                            )
                            pdfPage.render(rendered, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                            Pair(total, rendered)
                        }
                    }
                }
            }
        }
        result.fold(
            onSuccess = { pageCount = it.first; bitmap = it.second; message = null },
            onFailure = { message = "无法渲染 PDF：${it.message}" },
        )
    }
    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().padding(8.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Button(onClick = { page = (page - 1).coerceAtLeast(0) }, enabled = page > 0) { Text("上一页") }
            Text("第 ${page + 1} / ${pageCount} 页", color = viewerTextColor(), modifier = Modifier.weight(1f))
            Button(
                onClick = { page = (page + 1).coerceAtMost(pageCount - 1) },
                enabled = pageCount > 0 && page < pageCount - 1,
            ) { Text("下一页") }
        }
        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
            val image = bitmap
            if (image != null) {
                Image(bitmap = image.asImageBitmap(), contentDescription = "PDF 第 ${page + 1} 页")
            } else {
                Text(message ?: "正在渲染 PDF…", color = viewerTextColor())
            }
        }
    }
}

@Composable
fun TextEditorPage(path: String, openAs: String? = null, displayName: String? = null) {
    val navigator = LocalNavigator.current
    val context = androidx.compose.ui.platform.LocalContext.current
    val uiMode = LocalUiMode.current
    val viewModel = viewModel<TextEditorViewModel>(key = "text-editor-$path")
    val state by viewModel.state.collectAsStateWithLifecycle()
    // The file manager always passes an explicit openAs from type sniffing, so a tap opens
    // exactly one viewer. The "Open with" panel is opt-in from the editor's top menu only.
    var showOpenWith by remember(path) { mutableStateOf(false) }
    var showHelp by remember(path) { mutableStateOf(false) }
    var showType by remember(path) { mutableStateOf(false) }

    LaunchedEffect(path, openAs) {
        viewModel.setDisplayName(displayName)
        if (openAs != null) viewModel.openAs(openAs, path) else viewModel.load(path)
    }
    LaunchedEffect(state.message) {
        state.message?.let {
            Toast.makeText(context, it, Toast.LENGTH_SHORT).show()
            viewModel.messageShown()
        }
    }

    val actions = TextEditorActions(
        onBack = { navigator.pop() },
        onSave = viewModel::save,
        onMessageShown = viewModel::messageShown,
        onLoadMore = viewModel::loadMore,
        onArchiveEntry = viewModel::openArchiveEntry,
        onArchiveDir = viewModel::openArchiveDir,
        onArchiveUp = viewModel::archiveUp,
        onArchiveBack = viewModel::backToArchive,
        onOpenWith = { showOpenWith = true },
        onToggleEdit = viewModel::toggleEdit,
        onSetEncoding = viewModel::setEncoding,
        onEditorContentChanged = viewModel::onEditorContentChanged,
        onCursorChanged = viewModel::onCursorChanged,
        onReplaceInContinuous = viewModel::replaceInContinuous,
        onNotify = viewModel::postMessage,
    )

    when (uiMode) {
        UiMode.Miuix -> TextEditorContent(state, actions, Modifier.fillMaxSize())
        UiMode.Material -> TextEditorContent(state, actions, Modifier.fillMaxSize())
    }

    if (showOpenWith) {
        MtOpenWithDialog(
            fileName = path.substringAfterLast('/'),
            onDismiss = { showOpenWith = false },
            onAction = { choice ->
                showOpenWith = false
                viewModel.openAs(choice, path)
            },
            onHelp = { showHelp = true },
            onType = { showType = true },
            onUnsupported = { label ->
                viewModel.postMessage("$label 暂未实现，可用「编辑文本」或「十六进制」查看")
            },
        )
    }
    if (showHelp) MtOpenHelpDialog(onDismiss = { showHelp = false })
    if (showType) {
        MtTypeDialog(
            fileName = path.substringAfterLast('/'),
            sizeLabel = FileManagerRepository.formatSize(state.fileSize),
            modeLabel = when (state.mode) {
                FileViewMode.EDIT -> "文本编辑"
                FileViewMode.CONTINUOUS -> if (state.isHex) "十六进制" else "文本浏览"
                FileViewMode.ARCHIVE -> "压缩包浏览"
                FileViewMode.IMAGE -> "图片"
                FileViewMode.VIDEO -> "视频"
                FileViewMode.AUDIO -> "音乐"
                FileViewMode.FONT -> "字体"
                FileViewMode.APK_INFO -> "APK 信息"
                FileViewMode.SQLITE -> "数据库"
                FileViewMode.PDF -> "PDF"
            },
            encodingLabel = state.encodingLabel,
            onDismiss = { showType = false },
        )
    }
}
