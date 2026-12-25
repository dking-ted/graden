package com.graden.editor

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Ready-made shapes for masks: splits (a straight cut across the picture, a band), the plain figures, and a few
 * fun ones. Each is a corner list (at most [MAX] corners, what the Key page's pen shapes allow), so once added it is a
 * free shape whose corners can be moved, added and taken away like any other.
 */
object ShapeLib {
    /** The most corners a shape has: what a pen shape can hold on the Key page. */
    const val MAX = 16

    /**
     * One shape. [onFrame]: the corners are fractions of the picture itself (a split; they reach past the edges so the
     * cut runs right to them); otherwise they are about the middle in units of the shape's size, drawn about a third of
     * the picture's shorter side from the middle outward.
     */
    class Entry(val name: String, val onFrame: Boolean, val unit: List<Pair<Float, Float>>) {
        /** The corners for a picture of shape [aspect] (width over height): x, y, x, y, … as fractions of the picture. */
        fun points(aspect: Float): List<Float> {
            if (onFrame) return unit.flatMap { listOf(it.first, it.second) }
            val a = if (aspect.isFinite() && aspect > 0.05f) aspect else 1f
            val s = 0.34f
            val dx = if (a >= 1f) s / a else s
            val dy = if (a >= 1f) s else s * a
            return unit.flatMap { (x, y) -> listOf(0.5f + x * dx, 0.5f + y * dy) }
        }

        /** The corners as they are drawn in a square icon (0..1 both ways). */
        fun glyph(): List<Pair<Float, Float>> =
            if (onFrame) unit else unit.map { (x, y) -> Pair(0.5f + x * 0.42f, 0.5f + y * 0.42f) }
    }

    private fun at(deg: Float, r: Float = 1f): Pair<Float, Float> {
        val a = deg.toDouble() * PI / 180.0
        return Pair(r * cos(a).toFloat(), r * sin(a).toFloat())
    }

    private fun ngon(n: Int, startDeg: Float) = (0 until n).map { at(startDeg + it * 360f / n) }

    private val star = (0 until 10).map { at(-90f + it * 36f, if (it % 2 == 0) 1f else 0.42f) }

    /** A wedge like a slice of pizza: its point at the bottom, a curved top. */
    private val slice = listOf(Pair(0f, 0.6f)) + (0..10).map { k ->
        val p = at(-140f + k * 10f, 1.3f)
        Pair(p.first, 0.6f + p.second)
    }

    private val heart = (0 until 16).map { k ->
        val t = 2.0 * PI * k / 16.0
        val x = 16.0 * sin(t) * sin(t) * sin(t)
        val y = 13.0 * cos(t) - 5.0 * cos(2 * t) - 2.0 * cos(3 * t) - cos(4 * t)
        Pair((x / 17.0).toFloat(), (-y / 17.0 - 0.15).toFloat())
    }

    private val arrow = listOf(
        Pair(-1f, -0.35f), Pair(0.2f, -0.35f), Pair(0.2f, -0.8f), Pair(1f, 0f), Pair(0.2f, 0.8f), Pair(0.2f, 0.35f), Pair(-1f, 0.35f),
    )

    private val cross = listOf(
        Pair(-0.33f, -1f), Pair(0.33f, -1f), Pair(0.33f, -0.33f), Pair(1f, -0.33f), Pair(1f, 0.33f), Pair(0.33f, 0.33f),
        Pair(0.33f, 1f), Pair(-0.33f, 1f), Pair(-0.33f, 0.33f), Pair(-1f, 0.33f), Pair(-1f, -0.33f), Pair(-0.33f, -0.33f),
    )

    private val bolt = listOf(Pair(0.2f, -1f), Pair(-0.6f, 0.1f), Pair(-0.05f, 0.1f), Pair(-0.25f, 1f), Pair(0.65f, -0.2f), Pair(0.05f, -0.2f))

    /**
     * Splits: the picture cut by a straight line. Their other sides lie far outside the picture, so the line can be
     * dragged and turned with the fingers and only the cut ever shows. Invert keeps the other side.
     */
    val splits = listOf(
        Entry("Split left", true, listOf(Pair(-3f, -3f), Pair(0.5f, -3f), Pair(0.5f, 4f), Pair(-3f, 4f))),
        Entry("Split right", true, listOf(Pair(0.5f, -3f), Pair(4f, -3f), Pair(4f, 4f), Pair(0.5f, 4f))),
        Entry("Split top", true, listOf(Pair(-3f, -3f), Pair(4f, -3f), Pair(4f, 0.5f), Pair(-3f, 0.5f))),
        Entry("Split bottom", true, listOf(Pair(-3f, 0.5f), Pair(4f, 0.5f), Pair(4f, 4f), Pair(-3f, 4f))),
        Entry("Slant up", true, listOf(Pair(-3f, -3f), Pair(4f, -3f), Pair(-3f, 4f))),
        Entry("Slant down", true, listOf(Pair(-3f, -3f), Pair(4f, 4f), Pair(-3f, 4f))),
        Entry("V band", true, listOf(Pair(0.33f, -3f), Pair(0.67f, -3f), Pair(0.67f, 4f), Pair(0.33f, 4f))),
        Entry("H band", true, listOf(Pair(-3f, 0.33f), Pair(4f, 0.33f), Pair(4f, 0.67f), Pair(-3f, 0.67f))),
    )

    val basic = listOf(
        Entry("Triangle", false, ngon(3, -90f)),
        Entry("Right triangle", false, listOf(Pair(-0.9f, 0.8f), Pair(-0.9f, -0.8f), Pair(0.9f, 0.8f))),
        Entry("Diamond", false, listOf(Pair(0f, -1f), Pair(0.8f, 0f), Pair(0f, 1f), Pair(-0.8f, 0f))),
        Entry("Trapezoid", false, listOf(Pair(-0.6f, -0.7f), Pair(0.6f, -0.7f), Pair(1f, 0.7f), Pair(-1f, 0.7f))),
        Entry("Parallelogram", false, listOf(Pair(-0.5f, -0.7f), Pair(1f, -0.7f), Pair(0.5f, 0.7f), Pair(-1f, 0.7f))),
        Entry("Pentagon", false, ngon(5, -90f)),
        Entry("Hexagon", false, ngon(6, -90f)),
        Entry("Octagon", false, ngon(8, -67.5f)),
    )

    val fun_ = listOf(
        Entry("Star", false, star),
        Entry("Slice", false, slice),
        Entry("Heart", false, heart),
        Entry("Arrow", false, arrow),
        Entry("Cross", false, cross),
        Entry("Bolt", false, bolt),
    )

    val groups: List<Pair<String, List<Entry>>> = listOf("Split" to splits, "Shapes" to basic, "More" to fun_)
}
