package com.vorthas.yusu.ui.screen.texteditor

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.text.Editable
import android.text.InputType
import android.text.TextPaint
import android.text.TextWatcher
import android.text.style.CharacterStyle
import android.text.style.UpdateAppearance
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.VelocityTracker
import android.widget.EditText
import android.widget.OverScroller
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Native editor with decoration-only shell syntax spans. Using a real EditText keeps
 * selection, IME, undo/redo and long-paste behaviour intact; the spans only recolour
 * ranges and are rebuilt incrementally off the main thread.
 */
class SyntaxEditText(context: Context) : EditText(context) {
    var onDocumentChange: ((String) -> Unit)? = null

    private var mutating = false
    private var highlightJob: Job? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private class MtSyntaxSpan(
        private val color: Int,
        private val bold: Boolean,
        private val italic: Boolean,
    ) : CharacterStyle(), UpdateAppearance {
        override fun updateDrawState(tp: TextPaint) {
            tp.color = color
            if (bold) tp.isFakeBoldText = true
            if (italic) tp.textSkewX = -0.18f
        }
    }

    /** MT2-style line-number gutter, divider, and active-line highlight drawn on canvas. */
    private val gutterPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.MONOSPACE
        color = Color.parseColor("#606366")
        textSize = 26f
    }
    private val activeGutterPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.MONOSPACE
        color = Color.parseColor("#A9B7C6")
        isFakeBoldText = true
        textSize = 26f
    }
    private val gutterDividerPaint = Paint().apply {
        color = Color.parseColor("#2B2D30")
        strokeWidth = resources.displayMetrics.density
    }
    private val activeLinePaint = Paint().apply {
        color = Color.parseColor("#14FFFFFF")
    }
    private var gutterWidth = 0
    private var textSizeSp = 13f
    private var pinchActive = false
    private var isDarkTheme = true
    private var currentPath = ""
    private var language = SourceSyntax.Lang.PLAIN
    private var logicalStarts = intArrayOf(0)

    // TextView drags with the finger but does not fling when horizontally scrolling is
    // enabled. Track the release velocity and continue the gesture with an OverScroller
    // so fast swipes keep their momentum instead of stopping dead on ACTION_UP.
    private val scroller = OverScroller(context)
    private var velocityTracker: VelocityTracker? = null
    private val flingTick = object : Runnable {
        override fun run() {
            if (!scroller.computeScrollOffset()) return
            scrollTo(scroller.currX, scroller.currY)
            postOnAnimation(this)
        }
    }

    /** Two-finger pinch changes the text size without losing selection or scroll state. */
    private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            val next = (textSizeSp * detector.scaleFactor).coerceIn(8f, 40f)
            if (kotlin.math.abs(next - textSizeSp) < 0.01f) return true
            textSizeSp = next
            setTextSize(TypedValue.COMPLEX_UNIT_SP, textSizeSp)
            val gutterTextSize = textSizeSp * 0.76f * resources.displayMetrics.scaledDensity
            gutterPaint.textSize = gutterTextSize
            activeGutterPaint.textSize = gutterTextSize
            updateGutter()
            return true
        }
    })

    init {
        typeface = Typeface.MONOSPACE
        gravity = Gravity.TOP or Gravity.START
        setTextSize(TypedValue.COMPLEX_UNIT_SP, textSizeSp)
        setTextColor(SourceSyntax.DEFAULT_TEXT_DARK)
        setBackgroundColor(Color.TRANSPARENT)
        inputType = InputType.TYPE_CLASS_TEXT or
            InputType.TYPE_TEXT_FLAG_MULTI_LINE or
            InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        // Long logical lines wrap into several visual rows (MT behaviour). The gutter
        // maps each visual row back to its logical line, so wrapped rows do not add
        // line numbers.
        isVerticalScrollBarEnabled = true
        isHorizontalScrollBarEnabled = false
        setPadding(12, 8, 12, 24)
        val gutterTextSize = textSizeSp * 0.76f * resources.displayMetrics.scaledDensity
        gutterPaint.textSize = gutterTextSize
        activeGutterPaint.textSize = gutterTextSize
        post { updateGutter() }
        addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (mutating) return
                val content = s.toString()
                updateLogicalStarts(content)
                refreshDetectedLanguage(content)
                scheduleHighlight()
                onDocumentChange?.invoke(content)
            }
        })
        scheduleHighlight()
    }

    // TextView.undo()/redo() are hidden from the compile SDK; call them reflectively so
    // the toolbar buttons have real behaviour on supported devices.
    private fun invokeEditAction(name: String) {
        runCatching {
            val method = android.widget.TextView::class.java.getMethod(name)
            method.isAccessible = true
            method.invoke(this)
        }
    }

    fun undoEdit() = invokeEditAction("undo")

    fun redoEdit() = invokeEditAction("redo")

    /** Insert text at the current selection (used by the MT-style symbol bar). */
    fun insertAtCursor(value: String) {
        val start = selectionStart.coerceAtLeast(0)
        val end = selectionEnd.coerceAtLeast(0)
        text?.replace(minOf(start, end), maxOf(start, end), value)
        setSelection((minOf(start, end) + value.length).coerceAtMost(text?.length ?: 0))
    }

    fun setDarkMode(dark: Boolean) {
        if (isDarkTheme == dark) return
        isDarkTheme = dark
        setTextColor(if (dark) SourceSyntax.DEFAULT_TEXT_DARK else SourceSyntax.DEFAULT_TEXT_LIGHT)
        gutterPaint.color = Color.parseColor(if (dark) "#606366" else "#999999")
        activeGutterPaint.color = Color.parseColor(if (dark) "#A9B7C6" else "#24292F")
        gutterDividerPaint.color = Color.parseColor(if (dark) "#2B2D30" else "#E5E7EB")
        activeLinePaint.color = Color.parseColor(if (dark) "#14FFFFFF" else "#0A000000")
        scheduleHighlight()
        invalidate()
    }

    private fun refreshDetectedLanguage(sample: String = text?.toString().orEmpty()) {
        val next = SourceSyntax.langFor(currentPath, sample)
        if (next != language) {
            language = next
        }
    }

    fun setLanguage(path: String) {
        if (path == currentPath) return
        currentPath = path
        val prev = language
        refreshDetectedLanguage()
        if (language != prev) scheduleHighlight()
    }

    fun setDocument(value: String) {
        if (text?.toString() == value) return
        val position = selectionStart.coerceAtMost(value.length)
        mutating = true
        setText(value, BufferType.EDITABLE)
        setSelection(position)
        mutating = false
        updateLogicalStarts(value)
        refreshDetectedLanguage(value)
        updateGutter()
        scheduleHighlight()
    }

    private fun updateLogicalStarts(value: String) {
        val starts = ArrayList<Int>(16).apply { add(0) }
        for (i in value.indices) if (value[i] == '\n') starts.add(i + 1)
        logicalStarts = starts.toIntArray()
    }

    /** Largest logical-line start that is <= the visual row's first character offset. */
    private fun logicalLineFor(offset: Int): Int {
        var low = 0
        var high = logicalStarts.lastIndex
        var answer = 0
        while (low <= high) {
            val mid = (low + high) ushr 1
            if (logicalStarts[mid] <= offset) { answer = mid; low = mid + 1 } else high = mid - 1
        }
        return answer
    }

    private fun scheduleHighlight() {
        highlightJob?.cancel()
        val value = text?.toString().orEmpty()
        val syntax = language
        val dark = isDarkTheme
        highlightJob = scope.launch {
            delay(60)
            val tokens = SourceSyntax.tokenize(value, syntax)
            withContext(Dispatchers.Main) {
                if (text?.toString() != value || language != syntax || isDarkTheme != dark) return@withContext
                val editable = text ?: return@withContext
                editable.getSpans(0, editable.length, MtSyntaxSpan::class.java).forEach { editable.removeSpan(it) }
                tokens.forEach { token ->
                    val tokenStyle = SourceSyntax.style(token.kind, dark)
                    if (token.start < token.end && token.end <= editable.length) {
                        editable.setSpan(
                            MtSyntaxSpan(tokenStyle.color, tokenStyle.bold, tokenStyle.italic),
                            token.start,
                            token.end,
                            android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                        )
                    }
                }
            }
        }
    }

    private fun updateGutter() {
        val digits = maxOf(3, logicalStarts.size.toString().length)
        val sample = "9".repeat(digits)
        val density = resources.displayMetrics.density
        val width = (gutterPaint.measureText(sample) + 22f * density).toInt()
        if (width != gutterWidth) {
            gutterWidth = width
            setPadding(width, paddingTop, paddingRight, paddingBottom)
        }
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)
        val action = event.actionMasked
        if (action == MotionEvent.ACTION_DOWN) {
            pinchActive = false
            scroller.abortAnimation()
            velocityTracker?.recycle()
            velocityTracker = VelocityTracker.obtain()
        }
        if (event.pointerCount == 1) velocityTracker?.addMovement(event)

        if (pinchActive) {
            // The native EditText only saw the first DOWN. Send it a CANCEL when the
            // gesture ends so its touch/selection state is cleared; otherwise the next
            // single-finger drag is interpreted as a text selection and fling is lost.
            if (event.pointerCount <= 1 && (action == MotionEvent.ACTION_UP ||
                    action == MotionEvent.ACTION_CANCEL)) {
                val cancel = MotionEvent.obtain(event).apply { this.action = MotionEvent.ACTION_CANCEL }
                super.dispatchTouchEvent(cancel)
                cancel.recycle()
                pinchActive = false
                releaseVelocityTracker()
            }
            return true
        }
        if (event.pointerCount > 1) {
            pinchActive = true
            releaseVelocityTracker()
            return true
        }

        val handled = super.dispatchTouchEvent(event)
        if (action == MotionEvent.ACTION_UP) {
            velocityTracker?.computeCurrentVelocity(1000)
            val velocityY = velocityTracker?.yVelocity?.toInt() ?: 0
            if (kotlin.math.abs(velocityY) > 400) startFling(velocityY)
            releaseVelocityTracker()
        } else if (action == MotionEvent.ACTION_CANCEL) {
            releaseVelocityTracker()
        }
        return handled
    }

    private fun releaseVelocityTracker() {
        velocityTracker?.recycle()
        velocityTracker = null
    }

    private fun startFling(velocityY: Int) {
        val maxY = maxOf(0, computeVerticalScrollRange() - height)
        val maxX = maxOf(0, computeHorizontalScrollRange() - width)
        scroller.fling(scrollX, scrollY, 0, -velocityY, 0, maxX, 0, maxY, 0, 0)
        postOnAnimation(flingTick)
    }

    override fun onSelectionChanged(selStart: Int, selEnd: Int) {
        super.onSelectionChanged(selStart, selEnd)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val layout = layout
        val density = resources.displayMetrics.density
        if (layout != null && layout.lineCount > 0) {
            val activeLogical = if (isFocused && selectionStart >= 0) {
                logicalLineFor(selectionStart.coerceAtMost(text?.length ?: 0))
            } else {
                -1
            }
            val dividerX = scrollX + gutterWidth - 8f * density
            canvas.drawLine(dividerX, scrollY.toFloat(), dividerX, (scrollY + height).toFloat(), gutterDividerPaint)

            val top = (scrollY - totalPaddingTop).coerceAtLeast(0)
            val first = layout.getLineForVertical(top).coerceAtLeast(0)
            val last = layout.getLineForVertical(scrollY + height).coerceAtMost(layout.lineCount - 1)
            if (first <= last) {
                for (line in first..last) {
                    val rowStart = layout.getLineStart(line)
                    val logical = logicalLineFor(rowStart)
                    if (logical == activeLogical && selectionStart == selectionEnd) {
                        val lineTop = (layout.getLineTop(line) + totalPaddingTop).toFloat()
                        val lineBottom = (layout.getLineBottom(line) + totalPaddingTop).toFloat()
                        canvas.drawRect(dividerX, lineTop, (scrollX + width).toFloat(), lineBottom, activeLinePaint)
                    }
                    // Only the first visual row of a logical line gets a number; wrapped
                    // continuation rows stay blank just like MT2 Manager.
                    if (logicalStarts[logical] == rowStart) {
                        val baseline = (layout.getLineBaseline(line) + totalPaddingTop).toFloat()
                        val numStr = (logical + 1).toString()
                        val paint = if (logical == activeLogical) activeGutterPaint else gutterPaint
                        val numX = dividerX - 6f * density - paint.measureText(numStr)
                        canvas.drawText(numStr, numX.coerceAtLeast(scrollX + 4f * density), baseline, paint)
                    }
                }
            }
        }
        super.onDraw(canvas)
    }

    override fun onDetachedFromWindow() {
        highlightJob?.cancel()
        super.onDetachedFromWindow()
    }
}
