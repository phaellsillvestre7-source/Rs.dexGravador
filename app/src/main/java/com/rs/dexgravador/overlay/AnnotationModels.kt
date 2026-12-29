package com.rs.dexgravador.overlay

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

data class Vec2(val x: Float, val y: Float)

sealed class AnnotationItem {
    abstract val color: Int
    abstract val strokeWidth: Float

    data class Freehand(
        val points: List<Vec2>,
        override val color: Int,
        override val strokeWidth: Float,
        val isHighlighter: Boolean
    ) : AnnotationItem()

    data class Arrow(
        val start: Vec2,
        val end: Vec2,
        override val color: Int,
        override val strokeWidth: Float
    ) : AnnotationItem()

    data class Line(
        val start: Vec2,
        val end: Vec2,
        override val color: Int,
        override val strokeWidth: Float
    ) : AnnotationItem()

    data class Circle(
        val start: Vec2,
        val end: Vec2,
        override val color: Int,
        override val strokeWidth: Float,
        val filled: Boolean
    ) : AnnotationItem()

    data class Rectangle(
        val start: Vec2,
        val end: Vec2,
        override val color: Int,
        override val strokeWidth: Float,
        val filled: Boolean
    ) : AnnotationItem()

    data class TextLabel(
        val position: Vec2,
        val text: String,
        override val color: Int,
        override val strokeWidth: Float
    ) : AnnotationItem()
}

data class LaserSample(
    val x: Float,
    val y: Float,
    val timestampMs: Long
)

/**
 * Pure geometry and hit-testing helpers (unit-testable without Android framework).
 */
object AnnotationGeometry {

    /**
     * Computes left and right arrowhead wing endpoints for a vector start -> end.
     */
    fun computeArrowHead(
        start: Vec2,
        end: Vec2,
        headLength: Float,
        angleRad: Double = Math.toRadians(28.0)
    ): Pair<Vec2, Vec2> {
        val dx = end.x - start.x
        val dy = end.y - start.y
        val length = hypot(dx, dy)
        val effectiveLen = min(headLength, max(12f, length * 0.45f))
        val theta = atan2(dy.toDouble(), dx.toDouble())
        val left = Vec2(
            (end.x - effectiveLen * cos(theta - angleRad)).toFloat(),
            (end.y - effectiveLen * sin(theta - angleRad)).toFloat()
        )
        val right = Vec2(
            (end.x - effectiveLen * cos(theta + angleRad)).toFloat(),
            (end.y - effectiveLen * sin(theta + angleRad)).toFloat()
        )
        return left to right
    }

    /**
     * Shortest distance from point P to segment AB.
     */
    fun distanceToSegment(p: Vec2, a: Vec2, b: Vec2): Float {
        val dx = b.x - a.x
        val dy = b.y - a.y
        val lenSq = dx * dx + dy * dy
        if (lenSq < 1e-4f) return hypot(p.x - a.x, p.y - a.y)
        val t = (((p.x - a.x) * dx + (p.y - a.y) * dy) / lenSq).coerceIn(0f, 1f)
        val projX = a.x + t * dx
        val projY = a.y + t * dy
        return hypot(p.x - projX, p.y - projY)
    }

    /**
     * Hit-tests whether touch/mouse point hits an annotation within eraser tolerance.
     */
    fun hitsItem(item: AnnotationItem, p: Vec2, tolerancePx: Float): Boolean {
        val tol = max(tolerancePx, item.strokeWidth * 1.25f)
        return when (item) {
            is AnnotationItem.Freehand -> {
                if (item.points.isEmpty()) return false
                if (item.points.size == 1) {
                    val pt = item.points.first()
                    return hypot(p.x - pt.x, p.y - pt.y) <= tol
                }
                for (i in 0 until item.points.size - 1) {
                    if (distanceToSegment(p, item.points[i], item.points[i + 1]) <= tol) {
                        return true
                    }
                }
                false
            }

            is AnnotationItem.Line -> distanceToSegment(p, item.start, item.end) <= tol

            is AnnotationItem.Arrow -> {
                if (distanceToSegment(p, item.start, item.end) <= tol) return true
                val (left, right) = computeArrowHead(item.start, item.end, max(24f, item.strokeWidth * 3.8f))
                distanceToSegment(p, item.end, left) <= tol ||
                    distanceToSegment(p, item.end, right) <= tol
            }

            is AnnotationItem.Rectangle -> {
                val left = min(item.start.x, item.end.x)
                val right = max(item.start.x, item.end.x)
                val top = min(item.start.y, item.end.y)
                val bottom = max(item.start.y, item.end.y)
                if (item.filled) {
                    p.x in (left - tol)..(right + tol) && p.y in (top - tol)..(bottom + tol)
                } else {
                    val tl = Vec2(left, top)
                    val tr = Vec2(right, top)
                    val br = Vec2(right, bottom)
                    val bl = Vec2(left, bottom)
                    distanceToSegment(p, tl, tr) <= tol ||
                        distanceToSegment(p, tr, br) <= tol ||
                        distanceToSegment(p, br, bl) <= tol ||
                        distanceToSegment(p, bl, tl) <= tol
                }
            }

            is AnnotationItem.Circle -> {
                val left = min(item.start.x, item.end.x)
                val right = max(item.start.x, item.end.x)
                val top = min(item.start.y, item.end.y)
                val bottom = max(item.start.y, item.end.y)
                val cx = (left + right) / 2f
                val cy = (top + bottom) / 2f
                val rx = max(1f, (right - left) / 2f)
                val ry = max(1f, (bottom - top) / 2f)
                val nx = (p.x - cx) / rx
                val ny = (p.y - cy) / ry
                val normDist = hypot(nx, ny)
                if (item.filled) {
                    normDist <= 1.0f + tol / min(rx, ry)
                } else {
                    val approxEdgeTol = tol / max(1f, min(rx, ry))
                    abs(normDist - 1.0f) <= approxEdgeTol.coerceAtLeast(0.18f)
                }
            }

            is AnnotationItem.TextLabel -> {
                val approxTextWidth = max(60f, item.text.length * (16f + item.strokeWidth * 1.4f))
                val approxHeight = 40f + item.strokeWidth * 2.6f
                p.x in (item.position.x - tol)..(item.position.x + approxTextWidth + tol) &&
                    p.y in (item.position.y - approxHeight - tol)..(item.position.y + tol)
            }
        }
    }
}

/**
 * Manages committed annotations with clean snapshot-based undo/redo history.
 */
class AnnotationHistory(private val maxSteps: Int = 50) {

    private val currentItems = mutableListOf<AnnotationItem>()
    private val undoStack = ArrayDeque<List<AnnotationItem>>()
    private val redoStack = ArrayDeque<List<AnnotationItem>>()

    val items: List<AnnotationItem>
        get() = currentItems

    val canUndo: Boolean
        get() = undoStack.isNotEmpty()

    val canRedo: Boolean
        get() = redoStack.isNotEmpty()

    fun addItem(item: AnnotationItem) {
        pushUndoSnapshot()
        currentItems.add(item)
        redoStack.clear()
    }

    fun eraseAt(point: Vec2, tolerancePx: Float): Boolean {
        val index = currentItems.indexOfLast { AnnotationGeometry.hitsItem(it, point, tolerancePx) }
        if (index >= 0) {
            pushUndoSnapshot()
            currentItems.removeAt(index)
            redoStack.clear()
            return true
        }
        return false
    }

    fun clearAll(): Boolean {
        if (currentItems.isEmpty()) return false
        pushUndoSnapshot()
        currentItems.clear()
        redoStack.clear()
        return true
    }

    fun undo(): Boolean {
        if (undoStack.isEmpty()) return false
        redoStack.addLast(currentItems.toList())
        val prev = undoStack.removeLast()
        currentItems.clear()
        currentItems.addAll(prev)
        return true
    }

    fun redo(): Boolean {
        if (redoStack.isEmpty()) return false
        undoStack.addLast(currentItems.toList())
        val next = redoStack.removeLast()
        currentItems.clear()
        currentItems.addAll(next)
        return true
    }

    private fun pushUndoSnapshot() {
        undoStack.addLast(currentItems.toList())
        while (undoStack.size > maxSteps) {
            undoStack.removeFirst()
        }
    }
}
