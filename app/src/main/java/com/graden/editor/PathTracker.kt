package com.graden.editor

import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Follows what is inside an outline from one frame to the next, for moving a mask shape along with its subject.
 * Sharp corners inside the outline are followed by pyramidal Lucas-Kanade flow (checked there and back), and the move,
 * turn and change of size that fits most of them is applied to the outline. It does not bend the outline: that is what
 * the rotoscoping keys are for.
 */
class PathTracker {
    /** A grey picture, 0..1, row 0 at the top. */
    class Gray(val w: Int, val h: Int, val px: FloatArray)

    /** x' = a x - b y + tx, y' = b x + a y + ty. */
    class Move(val a: Float, val b: Float, val tx: Float, val ty: Float) {
        fun x(px: Float, py: Float) = a * px - b * py + tx
        fun y(px: Float, py: Float) = b * px + a * py + ty
    }

    private var prev: List<Gray> = emptyList()
    private var points = FloatArray(0)
    /** The outline in pixels of the newest frame: x0, y0, x1, y1, … */
    var outline = FloatArray(0)
        private set

    /** Begins on [frame] with [poly] (pixels). False when there is nothing inside to hold on to (a flat colour). */
    fun start(frame: Gray, poly: FloatArray): Boolean {
        prev = pyramid(frame)
        outline = poly.copyOf()
        points = corners(frame, outline)
        return points.size / 2 >= 5
    }

    /** The move from the last frame to [frame], applied to [outline]; null when the subject is lost. */
    fun next(frame: Gray): Move? {
        val cur = pyramid(frame)
        val from = ArrayList<Float>()
        val to = ArrayList<Float>()
        val there = FloatArray(2)
        val back = FloatArray(2)
        for (i in 0 until points.size / 2) {
            val x = points[i * 2]
            val y = points[i * 2 + 1]
            flow(prev, cur, x, y, there)
            if (there[0] < 0f || there[1] < 0f || there[0] >= frame.w || there[1] >= frame.h) continue
            flow(cur, prev, there[0], there[1], back)
            val ex = back[0] - x
            val ey = back[1] - y
            if (ex * ex + ey * ey < 1f) {
                from.add(x); from.add(y); to.add(there[0]); to.add(there[1])
            }
        }
        val (move, kept) = robust(from.toFloatArray(), to.toFloatArray()) ?: return null
        val scale = hypot(move.a, move.b)
        if (scale < 0.85f || scale > 1.18f) return null
        val next = FloatArray(outline.size)
        for (i in 0 until outline.size / 2) {
            next[i * 2] = move.x(outline[i * 2], outline[i * 2 + 1])
            next[i * 2 + 1] = move.y(outline[i * 2], outline[i * 2 + 1])
        }
        outline = next
        points = if (kept.size / 2 < 25) corners(frame, outline).let { if (it.size > kept.size) it else kept } else kept
        prev = cur
        return move
    }

    private fun pyramid(a: Gray): List<Gray> {
        val out = ArrayList<Gray>(LEVELS)
        out.add(a)
        for (l in 1 until LEVELS) {
            val p = out[l - 1]
            val w = max(2, p.w / 2)
            val h = max(2, p.h / 2)
            val px = FloatArray(w * h)
            for (y in 0 until h) for (x in 0 until w) {
                val y0 = min(p.h - 1, y * 2); val y1 = min(p.h - 1, y * 2 + 1)
                val x0 = min(p.w - 1, x * 2); val x1 = min(p.w - 1, x * 2 + 1)
                px[y * w + x] = (p.px[y0 * p.w + x0] + p.px[y0 * p.w + x1] + p.px[y1 * p.w + x0] + p.px[y1 * p.w + x1]) / 4f
            }
            out.add(Gray(w, h, px))
        }
        return out
    }

    private fun sample(a: Gray, x: Float, y: Float): Float {
        val cx = x.coerceIn(0f, a.w - 1.001f)
        val cy = y.coerceIn(0f, a.h - 1.001f)
        val xi = floor(cx).toInt()
        val yi = floor(cy).toInt()
        val fx = cx - xi
        val fy = cy - yi
        val i = yi * a.w + xi
        return a.px[i] * (1 - fx) * (1 - fy) + a.px[i + 1] * fx * (1 - fy) + a.px[i + a.w] * (1 - fx) * fy + a.px[i + a.w + 1] * fx * fy
    }

    private val patch = FloatArray(SIDE * SIDE)
    private val gradX = FloatArray(SIDE * SIDE)
    private val gradY = FloatArray(SIDE * SIDE)

    /** Where the patch at ([x], [y]) of [p] is in [q], into [out]. */
    private fun flow(p: List<Gray>, q: List<Gray>, x: Float, y: Float, out: FloatArray) {
        var gx = 0f
        var gy = 0f
        for (l in LEVELS - 1 downTo 0) {
            val s = (1 shl l).toFloat()
            val px = (x + 0.5f) / s - 0.5f
            val py = (y + 0.5f) / s - 0.5f
            val i0 = p[l]
            var a = 0f
            var b = 0f
            var c = 0f
            var k = 0
            for (dy in -R..R) for (dx in -R..R) {
                val u = px + dx
                val v = py + dy
                patch[k] = sample(i0, u, v)
                val ix = (sample(i0, u + 1, v) - sample(i0, u - 1, v)) / 2f
                val iy = (sample(i0, u, v + 1) - sample(i0, u, v - 1)) / 2f
                gradX[k] = ix
                gradY[k] = iy
                a += ix * ix; b += ix * iy; c += iy * iy
                k++
            }
            val det = a * c - b * b
            if (det >= 1e-7f) {
                var mx = 0f
                var my = 0f
                for (step in 0 until 10) {
                    var bx = 0f
                    var by = 0f
                    var n = 0
                    for (dy in -R..R) for (dx in -R..R) {
                        val d = sample(q[l], px + dx + gx + mx, py + dy + gy + my) - patch[n]
                        bx += d * gradX[n]
                        by += d * gradY[n]
                        n++
                    }
                    val ux = -(c * bx - b * by) / det
                    val uy = -(a * by - b * bx) / det
                    mx += ux
                    my += uy
                    if (ux * ux + uy * uy < 0.0009f) break
                }
                gx += mx
                gy += my
            }
            if (l > 0) { gx *= 2f; gy *= 2f }
        }
        out[0] = x + gx
        out[1] = y + gy
    }

    private fun inside(poly: FloatArray, x: Float, y: Float): Boolean {
        var r = false
        val n = poly.size / 2
        var j = n - 1
        for (i in 0 until n) {
            val xi = poly[i * 2]; val yi = poly[i * 2 + 1]
            val xj = poly[j * 2]; val yj = poly[j * 2 + 1]
            if ((yi > y) != (yj > y) && x < (xj - xi) * (y - yi) / (yj - yi) + xi) r = !r
            j = i
        }
        return r
    }

    /** Up to 60 points inside [poly] that can be followed (Shi-Tomasi), spread at least 6 pixels apart. */
    private fun corners(a: Gray, poly: FloatArray): FloatArray {
        var x0 = a.w.toFloat(); var y0 = a.h.toFloat(); var x1 = 0f; var y1 = 0f
        for (i in 0 until poly.size / 2) {
            x0 = min(x0, poly[i * 2]); x1 = max(x1, poly[i * 2])
            y0 = min(y0, poly[i * 2 + 1]); y1 = max(y1, poly[i * 2 + 1])
        }
        val found = ArrayList<Triple<Float, Int, Int>>()
        var y = max(R, y0.toInt())
        while (y < min(a.h - R, y1.toInt() + 1)) {
            var x = max(R, x0.toInt())
            while (x < min(a.w - R, x1.toInt() + 1)) {
                if (inside(poly, x.toFloat(), y.toFloat())) {
                    var xx = 0f; var xy = 0f; var yy = 0f
                    for (v in y - 3..y + 3) for (u in x - 3..x + 3) {
                        val ix = (a.px[v * a.w + u + 1] - a.px[v * a.w + u - 1]) / 2f
                        val iy = (a.px[(v + 1) * a.w + u] - a.px[(v - 1) * a.w + u]) / 2f
                        xx += ix * ix; xy += ix * iy; yy += iy * iy
                    }
                    val score = (xx + yy - sqrt((xx - yy) * (xx - yy) + 4f * xy * xy)) / 2f
                    found.add(Triple(score, x, y))
                }
                x += 2
            }
            y += 2
        }
        found.sortByDescending { it.first }
        val top = found.firstOrNull()?.first ?: 0f
        val out = ArrayList<Float>()
        for ((score, x, yy) in found) {
            if (score < top * 0.02f || score < 1e-4f || out.size >= 120) break
            var clear = true
            var i = 0
            while (i < out.size) {
                val dx = out[i] - x; val dy = out[i + 1] - yy
                if (dx * dx + dy * dy < 36f) { clear = false; break }
                i += 2
            }
            if (clear) { out.add(x.toFloat()); out.add(yy.toFloat()) }
        }
        return out.toFloatArray()
    }

    /** The least-squares move, turn and size change taking the kept points of [p] to those of [q]. */
    private fun fit(p: FloatArray, q: FloatArray, keep: BooleanArray): Move? {
        var n = 0
        var px = 0f; var py = 0f; var qx = 0f; var qy = 0f
        for (i in keep.indices) if (keep[i]) { n++; px += p[i * 2]; py += p[i * 2 + 1]; qx += q[i * 2]; qy += q[i * 2 + 1] }
        if (n < 4) return null
        px /= n; py /= n; qx /= n; qy /= n
        var d = 0f; var a = 0f; var b = 0f
        for (i in keep.indices) if (keep[i]) {
            val ux = p[i * 2] - px; val uy = p[i * 2 + 1] - py
            val vx = q[i * 2] - qx; val vy = q[i * 2 + 1] - qy
            d += ux * ux + uy * uy
            a += ux * vx + uy * vy
            b += ux * vy - uy * vx
        }
        if (abs(d) < 1e-3f) return null
        a /= d; b /= d
        return Move(a, b, qx - (a * px - b * py), qy - (b * px + a * py))
    }

    private fun median(v: List<Float>): Float = v.sorted()[v.size / 2]

    /** The move most points agree on, and those points (in the new frame). */
    private fun robust(p: FloatArray, q: FloatArray): Pair<Move, FloatArray>? {
        val n = p.size / 2
        if (n < 4) return null
        val mx = median((0 until n).map { q[it * 2] - p[it * 2] })
        val my = median((0 until n).map { q[it * 2 + 1] - p[it * 2 + 1] })
        val keep = BooleanArray(n) { hypot(q[it * 2] - p[it * 2] - mx, q[it * 2 + 1] - p[it * 2 + 1] - my) < 6f }
        repeat(4) {
            val t = fit(p, q, keep) ?: return null
            val r = FloatArray(n) { i -> hypot(t.x(p[i * 2], p[i * 2 + 1]) - q[i * 2], t.y(p[i * 2], p[i * 2 + 1]) - q[i * 2 + 1]) }
            val kept = (0 until n).filter { keep[it] }.map { r[it] }
            if (kept.size < 4) return null
            val limit = max(0.8f, 2.5f * median(kept))
            for (i in 0 until n) keep[i] = r[i] < limit
        }
        val move = fit(p, q, keep) ?: return null
        val out = ArrayList<Float>()
        for (i in 0 until n) if (keep[i]) { out.add(q[i * 2]); out.add(q[i * 2 + 1]) }
        return move to out.toFloatArray()
    }

    private companion object {
        const val LEVELS = 4
        const val R = 7
        const val SIDE = 2 * R + 1
    }
}
