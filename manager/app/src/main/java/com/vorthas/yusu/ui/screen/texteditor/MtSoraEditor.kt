package com.vorthas.yusu.ui.screen.texteditor

import android.graphics.Color
import android.graphics.Typeface
import android.view.View
import io.github.rosemoe.sora.lang.EmptyLanguage
import io.github.rosemoe.sora.lang.analysis.AnalyzeManager
import io.github.rosemoe.sora.lang.analysis.AsyncIncrementalAnalyzeManager
import io.github.rosemoe.sora.lang.analysis.IncrementalAnalyzeManager
import io.github.rosemoe.sora.lang.styling.CodeBlock
import io.github.rosemoe.sora.lang.styling.Span
import io.github.rosemoe.sora.lang.styling.SpanFactory
import io.github.rosemoe.sora.lang.styling.TextStyle
import io.github.rosemoe.sora.text.Content
import io.github.rosemoe.sora.widget.CodeEditor
import io.github.rosemoe.sora.widget.component.EditorAutoCompletion
import io.github.rosemoe.sora.widget.schemes.EditorColorScheme

/**
 * MT Manager 2 inspired [EditorColorScheme] adapting to YuSU's current light/dark
 * Material or Miuix theme while keeping the exact MT2 Darcula/Light syntax palette.
 */
internal class MtSoraColorScheme(
    private val dark: Boolean,
    private val bgColor: Int,
    private val surfaceColor: Int,
    private val textColor: Int,
    private val accentColor: Int,
) : EditorColorScheme(dark) {

    init {
        applyPalette()
    }

    private fun applyPalette() {
        val gutterText = if (dark) Color.parseColor("#606366") else Color.parseColor("#8C959F")
        val activeGutterText = if (dark) Color.parseColor("#A9B7C6") else Color.parseColor("#24292F")
        val divider = if (dark) Color.parseColor("#2B2D30") else Color.parseColor("#E5E7EB")
        val currentLine = if (dark) Color.parseColor("#14FFFFFF") else Color.parseColor("#0A000000")
        val selectionBg = Color.argb(
            if (dark) 0x55 else 0x3D,
            Color.red(accentColor),
            Color.green(accentColor),
            Color.blue(accentColor),
        )
        val thumb = if (dark) Color.parseColor("#668A94A6") else Color.parseColor("#666E7781")

        setColor(WHOLE_BACKGROUND, bgColor)
        setColor(LINE_NUMBER_BACKGROUND, bgColor)
        setColor(LINE_NUMBER, gutterText)
        setColor(LINE_NUMBER_CURRENT, activeGutterText)
        setColor(LINE_DIVIDER, divider)
        setColor(CURRENT_LINE, currentLine)
        setColor(TEXT_NORMAL, textColor)
        setColor(SELECTION_INSERT, accentColor)
        setColor(SELECTION_HANDLE, accentColor)
        setColor(SELECTED_TEXT_BACKGROUND, selectionBg)
        setColor(MATCHED_TEXT_BACKGROUND, Color.parseColor("#664FA3FF"))
        setColor(MATCHED_TEXT_BORDER, Color.parseColor("#FFFFB300"))
        setColor(SCROLL_BAR_THUMB, thumb)
        setColor(SCROLL_BAR_THUMB_PRESSED, accentColor)
        setColor(SCROLL_BAR_TRACK, Color.TRANSPARENT)
        setColor(LINE_NUMBER_PANEL, surfaceColor)
        setColor(LINE_NUMBER_PANEL_TEXT, textColor)
        setColor(TEXT_ACTION_WINDOW_BACKGROUND, surfaceColor)
        setColor(TEXT_ACTION_WINDOW_ICON_COLOR, textColor)
        setColor(HIGHLIGHTED_DELIMITERS_BACKGROUND, selectionBg)
        setColor(HIGHLIGHTED_DELIMITERS_FOREGROUND, accentColor)

        for (kind in ShellToken.entries) {
            setColor(colorIdFor(kind), SourceSyntax.style(kind, dark).color)
        }
    }

    companion object {
        private val TOKEN_COLOR_BASE = END_COLOR_ID + 16

        fun colorIdFor(kind: ShellToken): Int = TOKEN_COLOR_BASE + kind.ordinal
    }
}

/**
 * Line-incremental Sora [io.github.rosemoe.sora.lang.Language] backed by [SourceSyntax].
 * Runs strictly off the main thread per line, so multi-megabyte scripts/XML/logs stay fluid.
 */
internal class MtSoraLanguage(
    val lang: SourceSyntax.Lang,
    private val dark: Boolean,
) : EmptyLanguage() {

    private val analyzer = MtAnalyzeManager(lang, dark)

    override fun getAnalyzeManager(): AnalyzeManager = analyzer

    override fun destroy() {
        analyzer.destroy()
        super.destroy()
    }
}

private class MtAnalyzeManager(
    private val lang: SourceSyntax.Lang,
    private val dark: Boolean,
) : AsyncIncrementalAnalyzeManager<Int, ShellSyntax.Token>() {

    override fun getInitialState(): Int = 0

    override fun stateEquals(state: Int?, another: Int?): Boolean = true

    override fun tokenizeLine(
        line: CharSequence,
        state: Int,
        lineIndex: Int,
    ): IncrementalAnalyzeManager.LineTokenizeResult<Int, ShellSyntax.Token> {
        if (lang == SourceSyntax.Lang.PLAIN || line.isEmpty() || line.length > MAX_TOKENIZE_LINE_CHARS) {
            return IncrementalAnalyzeManager.LineTokenizeResult(0, emptyList())
        }
        val tokens = SourceSyntax.tokenize(line.toString(), lang)
        return IncrementalAnalyzeManager.LineTokenizeResult(0, tokens)
    }

    override fun generateSpansForLine(
        lineResult: IncrementalAnalyzeManager.LineTokenizeResult<Int, ShellSyntax.Token>,
    ): List<Span> {
        val tokens = lineResult.tokens
        val normalStyle = TextStyle.makeStyle(EditorColorScheme.TEXT_NORMAL)
        if (tokens.isNullOrEmpty()) {
            return listOf(SpanFactory.obtainNoExt(0, normalStyle))
        }
        val ordered = if (tokens.size > 1) tokens.sortedBy { it.start } else tokens
        val spans = ArrayList<Span>(ordered.size * 2 + 1)
        var cursor = 0
        for (token in ordered) {
            if (token.start < cursor || token.end <= token.start) continue
            if (token.start > cursor) {
                spans += SpanFactory.obtainNoExt(cursor, normalStyle)
            }
            val tokenStyle = SourceSyntax.style(token.kind, dark)
            val styleBits = TextStyle.makeStyle(
                MtSoraColorScheme.colorIdFor(token.kind),
                0,
                tokenStyle.bold,
                tokenStyle.italic,
                false,
            )
            spans += SpanFactory.obtainNoExt(token.start, styleBits)
            cursor = token.end
        }
        if (spans.isEmpty()) {
            spans += SpanFactory.obtainNoExt(0, normalStyle)
        } else {
            spans += SpanFactory.obtainNoExt(cursor, normalStyle)
        }
        return spans
    }

    override fun computeBlocks(
        text: Content,
        delegate: CodeBlockAnalyzeDelegate,
    ): List<CodeBlock> = emptyList()

    companion object {
        private const val MAX_TOKENIZE_LINE_CHARS = 16 * 1024
    }
}

/** Configure a [CodeEditor] instance with MT Manager ergonomics and smooth overscroll rebound. */
internal fun configureMtCodeEditor(
    editor: CodeEditor,
    dark: Boolean,
    bgColor: Int,
    surfaceColor: Int,
    textColor: Int,
    accentColor: Int,
) {
    editor.typefaceText = Typeface.MONOSPACE
    editor.typefaceLineNumber = Typeface.MONOSPACE
    editor.setTextSize(13f)
    editor.isLineNumberEnabled = true
    editor.setPinLineNumber(true)
    editor.isScalable = true
    editor.isUndoEnabled = true
    // Disable Sora's built-in rubbery EdgeEffect stretch (which distorts text, leaves
    // pinned line numbers stationary during pull, and triggers unwanted horizontal bounce
    // on L-gestures). Vertical pull-and-rebound is handled uniformly by the container.
    editor.overScrollMode = View.OVER_SCROLL_NEVER
    editor.props.apply {
        overScrollEnabled = false
        scrollFling = true
        cacheRenderNodeForLongLines = true
        symbolPairAutoCompletion = false
        disallowSuggestions = true
        stickyScroll = false
        autoIndent = true
        deleteEmptyLineFast = true
    }
    editor.getComponent(EditorAutoCompletion::class.java).isEnabled = false
    editor.colorScheme = MtSoraColorScheme(dark, bgColor, surfaceColor, textColor, accentColor)
}
