package com.rs.dexgravador.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import com.rs.dexgravador.model.DrawingTool
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Full-screen transparent overlay canvas supporting:
 * - Brush (smooth Bezier)
 * - Highlighter (semi-transparent wide marker)
 * - Arrow (shaft + filled crisp arrowhead)
 * - Line (straight)
 * - Circle/Ellipse (outline or soft fill)
 * - Rectangle (rounded corner, outline or soft fill)
 * - Text annotation callback
 * - Laser pointer (glowing fading trail)
 * - Object-level stroke eraser
 * - Mouse hover cursor preview for Samsung DeX
 */
class DrawingOverlayView(context: Context) : View(context) {

    var activeTool: DrawingTool = DrawingTool.POINTER
        set(value) {
            field = value
            if (value != DrawingTool.LASER) {
                laserSamples.clear()
            }
            activeItem = null
            activePoints.clear()
            invalidate()
        }

    var brushColor: Int = Color.parseColor("#FF3B5C")
    var strokeWidthPx: Float = 8f
    var fillShapes: Boolean = false
    var drawingsVisible: Boolean = true
        set(value) {
            field = value
            invalidate()
        }

    var onHistoryChanged: ((canUndo: Boolean, canRedo: Boolean, count: Int) -> Unit)? = null
    var onRequestTextInput: ((x: Float, y: Float) -> Unit)? = null

    private val history = AnnotationHistory(maxSteps = 60)
    private val activePoints = mutableListOf<Vec2>()
    private var dragStart: Vec2? = null
    private var activeItem: AnnotationItem? = null

    private val laserSamples = mutableListOf<LaserSample>()
    private var hoverPoint: Vec2? = null

    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        isFakeBoldText = true
    }

    private val textBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.argb(185, 16, 18, 26)
    }

    private val laserGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val hoverPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f
    }

    private val scratchPath = Path()
    private val scratchRect = RectF()
    private val arrowPath = Path()

    private val laserCleanupRunnable = object : Runnable {
        override fun run() {
            val now = SystemClock.uptimeMillis()
            val removed = laserSamples.removeAll { now - it.timestampMs > LASER_TTL_MS }
            if (removed || laserSamples.isNotEmpty()) {
                invalidate()
            }
            if (laserSamples.isNotEmpty()) {
                postDelayed(this, 16L)
            }
        }
    }

    init {
        isClickable = false
        isFocusable = false
        setWillNotDraw(false)
    }

    fun undo() {
        if (history.undo()) {
            notifyHistory()
            invalidate()
        }
    }

    fun redo() {
        if (history.redo()) {
            notifyHistory()
            invalidate()
        }
    }

    fun clearAll() {
        if (history.clearAll()) {
            notifyHistory()
            invalidate()
        }
    }

    fun addTextAnnotation(x: Float, y: Float, text: String) {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return
        history.addItem(
            AnnotationItem.TextLabel(
                position = Vec2(x, y),
                text = trimmed,
                color = brushColor,
                strokeWidth = strokeWidthPx
            )
        )
        notifyHistory()
        invalidate()
    }

    private fun notifyHistory() {
        onHistoryChanged?.invoke(history.canUndo, history.canRedo, history.items.size)
    }

    override fun onHoverEvent(event: MotionEvent): Boolean {
        if (activeTool == DrawingTool.POINTER) {
            hoverPoint = null
            return false
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_HOVER_ENTER,
            MotionEvent.ACTION_HOVER_MOVE -> {
                hoverPoint = Vec2(event.x, event.y)
                invalidate()
                return true
            }
            MotionEvent.ACTION_HOVER_EXIT -> {
                hoverPoint = null
                invalidate()
                return true
            }
        }
        return super.onHoverEvent(event)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (activeTool == DrawingTool.POINTER) return false

        val x = event.x
        val y = event.y
        val point = Vec2(x, y)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                hoverPoint = null
                when (activeTool) {
                    DrawingTool.TEXT -> {
                        onRequestTextInput?.invoke(x, y)
                        return true
                    }
                    DrawingTool.ERASER -> {
                        eraseNearby(point)
                        return true
                    }
                    DrawingTool.LASER -> {
                        addLaserSample(x, y)
                        return true
                    }
                    DrawingTool.BRUSH, DrawingTool.HIGHLIGHTER -> {
                        activePoints.clear()
                        activePoints.add(point)
                        activeItem = AnnotationItem.Freehand(
                            points = activePoints.toList(),
                            color = brushColor,
                            strokeWidth = strokeWidthPx,
                            isHighlighter = activeTool == DrawingTool.HIGHLIGHTER
                        )
                        invalidate()
                        return true
                    }
                    DrawingTool.ARROW, DrawingTool.LINE, DrawingTool.CIRCLE, DrawingTool.RECTANGLE -> {
                        dragStart = point
                        activeItem = buildShapeItem(point, point)
                        invalidate()
                        return true
                    }
                    DrawingTool.POINTER -> return false
                }
            }

            MotionEvent.ACTION_MOVE -> {
                when (activeTool) {
                    DrawingTool.ERASER -> {
                        eraseNearby(point)
                        return true
                    }
                    DrawingTool.LASER -> {
                        addLaserSample(x, y)
                        return true
                    }
                    DrawingTool.BRUSH, DrawingTool.HIGHLIGHTER -> {
                        val last = activePoints.lastOrNull()
                        if (last == null || abs(x - last.x) >= 1.5f || abs(y - last.y) >= 1.5f) {
                            activePoints.add(point)
                            activeItem = AnnotationItem.Freehand(
                                points = activePoints.toList(),
                                color = brushColor,
                                strokeWidth = strokeWidthPx,
                                isHighlighter = activeTool == DrawingTool.HIGHLIGHTER
                            )
                            invalidate()
                        }
                        return true
                    }
                    DrawingTool.ARROW, DrawingTool.LINE, DrawingTool.CIRCLE, DrawingTool.RECTANGLE -> {
                        val start = dragStart ?: point
                        activeItem = buildShapeItem(start, point)
                        invalidate()
                        return true
                    }
                    else -> return false
                }
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                when (activeTool) {
                    DrawingTool.BRUSH, DrawingTool.HIGHLIGHTER -> {
                        val current = activeItem
                        if (current != null && activePoints.isNotEmpty()) {
                            history.addItem(current)
                            notifyHistory()
                        }
                    }
                    DrawingTool.ARROW, DrawingTool.LINE, DrawingTool.CIRCLE, DrawingTool.RECTANGLE -> {
                        val start = dragStart
                        val current = activeItem
                        if (start != null && current != null) {
                            val dist = kotlin.math.hypot(x - start.x, y - start.y)
                            if (dist >= 4f) {
                                history.addItem(current)
                                notifyHistory()
                            }
                        }
                    }
                    else -> Unit
                }
                dragStart = null
                activeItem = null
                activePoints.clear()
                invalidate()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun buildShapeItem(start: Vec2, end: Vec2): AnnotationItem? {
        return when (activeTool) {
            DrawingTool.ARROW -> AnnotationItem.Arrow(start, end, brushColor, strokeWidthPx)
            DrawingTool.LINE -> AnnotationItem.Line(start, end, brushColor, strokeWidthPx)
            DrawingTool.CIRCLE -> AnnotationItem.Circle(start, end, brushColor, strokeWidthPx, fillShapes)
            DrawingTool.RECTANGLE -> AnnotationItem.Rectangle(start, end, brushColor, strokeWidthPx, fillShapes)
            else -> null
        }
    }

    private fun eraseNearby(point: Vec2) {
        val tol = max(28f, strokeWidthPx * 2.5f)
        if (history.eraseAt(point, tol)) {
            notifyHistory()
            invalidate()
        }
    }

    private fun addLaserSample(x: Float, y: Float) {
        val now = SystemClock.uptimeMillis()
        laserSamples.add(LaserSample(x, y, now))
        removeCallbacks(laserCleanupRunnable)
        postDelayed(laserCleanupRunnable, 16L)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        if (drawingsVisible) {
            for (item in history.items) {
                drawAnnotation(canvas, item)
            }
            activeItem?.let { drawAnnotation(canvas, it) }
        }

        drawLaserTrail(canvas)
        drawHoverCursor(canvas)
    }

    private fun drawAnnotation(canvas: Canvas, item: AnnotationItem) {
        when (item) {
            is AnnotationItem.Freehand -> drawFreehand(canvas, item)
            is AnnotationItem.Line -> drawLine(canvas, item)
            is AnnotationItem.Arrow -> drawArrow(canvas, item)
            is AnnotationItem.Circle -> drawCircle(canvas, item)
            is AnnotationItem.Rectangle -> drawRectangle(canvas, item)
            is AnnotationItem.TextLabel -> drawTextLabel(canvas, item)
        }
    }

    private fun drawFreehand(canvas: Canvas, item: AnnotationItem.Freehand) {
        val pts = item.points
        if (pts.isEmpty()) return

        if (item.isHighlighter) {
            strokePaint.color = withAlpha(item.color, 95)
            strokePaint.strokeWidth = item.strokeWidth * 3.0f
            strokePaint.strokeCap = Paint.Cap.SQUARE
        } else {
            strokePaint.color = item.color
            strokePaint.strokeWidth = item.strokeWidth
            strokePaint.strokeCap = Paint.Cap.ROUND
        }

        if (pts.size == 1) {
            fillPaint.color = strokePaint.color
            canvas.drawCircle(pts[0].x, pts[0].y, strokePaint.strokeWidth / 2f, fillPaint)
            return
        }

        scratchPath.reset()
        scratchPath.moveTo(pts[0].x, pts[0].y)
        for (i in 1 until pts.size - 1) {
            val midX = (pts[i].x + pts[i + 1].x) / 2f
            val midY = (pts[i].y + pts[i + 1].y) / 2f
            scratchPath.quadTo(pts[i].x, pts[i].y, midX, midY)
        }
        val last = pts.last()
        scratchPath.lineTo(last.x, last.y)
        canvas.drawPath(scratchPath, strokePaint)
    }

    private fun drawLine(canvas: Canvas, item: AnnotationItem.Line) {
        strokePaint.color = item.color
        strokePaint.strokeWidth = item.strokeWidth
        strokePaint.strokeCap = Paint.Cap.ROUND
        canvas.drawLine(item.start.x, item.start.y, item.end.x, item.end.y, strokePaint)
    }

    private fun drawArrow(canvas: Canvas, item: AnnotationItem.Arrow) {
        val headLength = max(24f, item.strokeWidth * 3.8f)
        val (left, right) = AnnotationGeometry.computeArrowHead(item.start, item.end, headLength)

        strokePaint.color = item.color
        strokePaint.strokeWidth = item.strokeWidth
        strokePaint.strokeCap = Paint.Cap.ROUND
        // Pull shaft slightly back so it joins cleanly inside the filled arrowhead
        val shaftEndX = (left.x + right.x) / 2f
        val shaftEndY = (left.y + right.y) / 2f
        canvas.drawLine(item.start.x, item.start.y, shaftEndX, shaftEndY, strokePaint)

        arrowPath.reset()
        arrowPath.moveTo(item.end.x, item.end.y)
        arrowPath.lineTo(left.x, left.y)
        arrowPath.lineTo(right.x, right.y)
        arrowPath.close()

        fillPaint.color = item.color
        canvas.drawPath(arrowPath, fillPaint)
    }

    private fun drawCircle(canvas: Canvas, item: AnnotationItem.Circle) {
        scratchRect.set(
            min(item.start.x, item.end.x),
            min(item.start.y, item.end.y),
            max(item.start.x, item.end.x),
            max(item.start.y, item.end.y)
        )
        if (item.filled) {
            fillPaint.color = withAlpha(item.color, 72)
            canvas.drawOval(scratchRect, fillPaint)
        }
        strokePaint.color = item.color
        strokePaint.strokeWidth = item.strokeWidth
        canvas.drawOval(scratchRect, strokePaint)
    }

    private fun drawRectangle(canvas: Canvas, item: AnnotationItem.Rectangle) {
        scratchRect.set(
            min(item.start.x, item.end.x),
            min(item.start.y, item.end.y),
            max(item.start.x, item.end.x),
            max(item.start.y, item.end.y)
        )
        val cornerRadius = min(16f, min(scratchRect.width(), scratchRect.height()) * 0.15f)
        if (item.filled) {
            fillPaint.color = withAlpha(item.color, 72)
            canvas.drawRoundRect(scratchRect, cornerRadius, cornerRadius, fillPaint)
        }
        strokePaint.color = item.color
        strokePaint.strokeWidth = item.strokeWidth
        canvas.drawRoundRect(scratchRect, cornerRadius, cornerRadius, strokePaint)
    }

    private fun drawTextLabel(canvas: Canvas, item: AnnotationItem.TextLabel) {
        val textSize = (22f + item.strokeWidth * 2.1f).coerceIn(24f, 76f)
        textPaint.textSize = textSize
        textPaint.color = item.color

        val padX = textSize * 0.42f
        val padY = textSize * 0.28f
        val fm = textPaint.fontMetrics
        val textW = textPaint.measureText(item.text)

        scratchRect.set(
            item.position.x - padX,
            item.position.y + fm.ascent - padY,
            item.position.x + textW + padX,
            item.position.y + fm.descent + padY
        )
        canvas.drawRoundRect(scratchRect, 14f, 14f, textBgPaint)
        canvas.drawText(item.text, item.position.x, item.position.y, textPaint)
    }

    private fun drawLaserTrail(canvas: Canvas) {
        if (laserSamples.isEmpty()) return
        val now = SystemClock.uptimeMillis()

        for (i in 1 until laserSamples.size) {
            val prev = laserSamples[i - 1]
            val curr = laserSamples[i]
            val age = (now - curr.timestampMs).coerceAtLeast(0L)
            if (age > LASER_TTL_MS) continue
            val life = 1f - age.toFloat() / LASER_TTL_MS.toFloat()

            // Outer glowing halo
            laserGlowPaint.color = Color.argb((life * 120).toInt(), 255, 45, 75)
            laserGlowPaint.strokeWidth = 22f * life + 4f
            canvas.drawLine(prev.x, prev.y, curr.x, curr.y, laserGlowPaint)

            // Crisp bright core
            laserGlowPaint.color = Color.argb((life * 255).toInt(), 255, 225, 230)
            laserGlowPaint.strokeWidth = 6f * life + 1.5f
            canvas.drawLine(prev.x, prev.y, curr.x, curr.y, laserGlowPaint)
        }

        // Bright dot at latest laser tip
        val tip = laserSamples.last()
        val tipAge = (now - tip.timestampMs).coerceAtLeast(0L)
        if (tipAge <= LASER_TTL_MS) {
            val life = 1f - tipAge.toFloat() / LASER_TTL_MS.toFloat()
            fillPaint.color = Color.argb((life * 140).toInt(), 255, 30, 60)
            canvas.drawCircle(tip.x, tip.y, 18f, fillPaint)
            fillPaint.color = Color.argb((life * 255).toInt(), 255, 255, 255)
            canvas.drawCircle(tip.x, tip.y, 6f, fillPaint)
        }
    }

    private fun drawHoverCursor(canvas: Canvas) {
        val hp = hoverPoint ?: return
        if (activeTool == DrawingTool.POINTER || activeTool == DrawingTool.TEXT) return

        val radius = when (activeTool) {
            DrawingTool.HIGHLIGHTER -> strokeWidthPx * 1.5f
            DrawingTool.ERASER -> max(24f, strokeWidthPx * 2.2f)
            DrawingTool.LASER -> 12f
            else -> max(6f, strokeWidthPx / 2f)
        }

        hoverPaint.color = when (activeTool) {
            DrawingTool.ERASER -> Color.argb(220, 255, 255, 255)
            DrawingTool.LASER -> Color.argb(230, 255, 60, 85)
            else -> withAlpha(brushColor, 220)
        }
        canvas.drawCircle(hp.x, hp.y, radius, hoverPaint)
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(laserCleanupRunnable)
        super.onDetachedFromWindow()
    }

    private fun withAlpha(color: Int, alpha: Int): Int {
        return Color.argb(alpha.coerceIn(0, 255), Color.red(color), Color.green(color), Color.blue(color))
    }

    companion object {
        private const val LASER_TTL_MS = 1400L
    }
}
