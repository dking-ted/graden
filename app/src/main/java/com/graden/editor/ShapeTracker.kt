package com.graden.editor

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Follows a shape through a clip by what is inside it. The picture inside the shape is the template; each frame, the
 * move, turn and size change that make that picture match the new frame are found (coarse to fine, Gauss-Newton on a
 * handful of thousand sample points, tolerant of brightness changes and of the odd bad pixel). The template is renewed
 * as the view of the thing changes, and held to the first frame's picture so it does not drift.
 *
 * The motion is a similarity: u (pixels from the shape's centre) goes to centre + t + M u, M = [[1+a, -b], [b, 1+a]].
 * Scale is sqrt((1+a)^2 + b^2) and the turn is atan2(b, 1+a): the same move, turn and size a [ShapeKey] holds.
 */
class ShapeTracker(private val w: Int, private val h: Int) {
    class P(var a: Float = 0f, var b: Float = 0f, var tx: Float = 0f, var ty: Float = 0f) {
        fun copy() = P(a, b, tx, ty)
        val scale: Float get() = sqrt((1 + a) * (1 + a) + b * b)
        val turnDeg: Float get() = (atan2(b, 1 + a) * 180.0 / Math.PI).toFloat()
    }

    private class Pyr(val img: Array<FloatArray>, val pw: IntArray, val ph: IntArray)
    private class Template(val v: Array<FloatArray>, val mean: FloatArray, val sd: FloatArray)

    private val levels = 3
    private var cx = 0f
    private var cy = 0f
    private var ux = FloatArray(0)
    private var uy = FloatArray(0)
    private var n = 0
    private var anchor: Template? = null
    private var tmpl: Template? = null
    private var sinceSnap = 0
    private var snapP = P()
    private var prev = P()
    private var prev2: P? = null
    /** The pose the template was taken at, so renewals can tell how far the view has changed. */
    val current: P get() = prev.copy()

    private fun pyramid(gray: ByteArray): Pyr {
        val img = arrayOfNulls<FloatArray>(levels)
        val pw = IntArray(levels); val ph = IntArray(levels)
        pw[0] = w; ph[0] = h
        img[0] = FloatArray(w * h) { (gray[it].toInt() and 255).toFloat() }
        for (l in 1 until levels) {
            pw[l] = max(2, pw[l - 1] / 2); ph[l] = max(2, ph[l - 1] / 2)
            val s = img[l - 1]!!; val o = FloatArray(pw[l] * ph[l])
            for (y in 0 until ph[l]) for (x in 0 until pw[l]) {
                val x0 = min(x * 2, pw[l - 1] - 1); val y0 = min(y * 2, ph[l - 1] - 1)
                val x1 = min(x0 + 1, pw[l - 1] - 1); val y1 = min(y0 + 1, ph[l - 1] - 1)
                o[y * pw[l] + x] = (s[y0 * pw[l - 1] + x0] + s[y0 * pw[l - 1] + x1] + s[y1 * pw[l - 1] + x0] + s[y1 * pw[l - 1] + x1]) * 0.25f
            }
            img[l] = o
        }
        @Suppress("UNCHECKED_CAST")
        return Pyr(img as Array<FloatArray>, pw, ph)
    }

    private fun bil(im: FloatArray, iw: Int, ih: Int, x: Float, y: Float): Float {
        val x0 = floor(x).toInt(); val y0 = floor(y).toInt()
        val fx = x - x0; val fy = y - y0
        val xa = x0.coerceIn(0, iw - 1); val xb = (x0 + 1).coerceIn(0, iw - 1)
        val ya = y0.coerceIn(0, ih - 1); val yb = (y0 + 1).coerceIn(0, ih - 1)
        val top = im[ya * iw + xa] * (1 - fx) + im[ya * iw + xb] * fx
        val bot = im[yb * iw + xa] * (1 - fx) + im[yb * iw + xb] * fx
        return top * (1 - fy) + bot * fy
    }

    /** Where u lands in this level's pixels under [p]. */
    private fun inside(ix: Float, iy: Float, iw: Int, ih: Int) = ix >= 1f && iy >= 1f && ix <= iw - 2f && iy <= ih - 2f

    private fun snapshot(py: Pyr, p: P): Template {
        val v = Array(levels) { FloatArray(n) }
        val mean = FloatArray(levels); val sd = FloatArray(levels)
        for (l in 0 until levels) {
            val f = 1f / (1 shl l)
            var s = 0f; var s2 = 0f; var c = 0
            for (i in 0 until n) {
                val x = f * (cx + (1 + p.a) * ux[i] - p.b * uy[i] + p.tx)
                val y = f * (cy + p.b * ux[i] + (1 + p.a) * uy[i] + p.ty)
                val t = bil(py.img[l], py.pw[l], py.ph[l], x, y)
                v[l][i] = t
                if (inside(x, y, py.pw[l], py.ph[l])) { s += t; s2 += t * t; c++ }
            }
            mean[l] = if (c > 0) s / c else 0f
            sd[l] = if (c > 1) sqrt(max(s2 / c - mean[l] * mean[l], 0f)) else 0f
        }
        return Template(v, mean, sd)
    }

    private class Fit(var ok: Boolean, var ratio: Float, var valid: Float)

    /** Moves [p] to the pose that best matches [t] in [py]; [from]..0 are the levels used. */
    private fun solve(py: Pyr, p: P, t: Template, from: Int, iters: Int): Fit {
        var ratio = 9f; var valid = 0f
        val H = DoubleArray(16); val g = DoubleArray(4); val d = DoubleArray(4)
        for (l in from downTo 0) {
            val f = 1f / (1 shl l)
            val stride = if (l >= 2) 4 else if (l == 1) 2 else 1
            val im = py.img[l]; val iw = py.pw[l]; val ih = py.ph[l]
            val tv = t.v[l]
            for (it in 0 until iters) {
                java.util.Arrays.fill(H, 0.0); java.util.Arrays.fill(g, 0.0)
                // Pass 1: brightness of the picture where the template lies, to match its level and contrast.
                var s = 0f; var s2 = 0f; var c = 0
                var i = 0
                while (i < n) {
                    val x = f * (cx + (1 + p.a) * ux[i] - p.b * uy[i] + p.tx)
                    val y = f * (cy + p.b * ux[i] + (1 + p.a) * uy[i] + p.ty)
                    if (inside(x, y, iw, ih)) { val v = bil(im, iw, ih, x, y); s += v; s2 += v * v; c++ }
                    i += stride
                }
                if (c < 12) return Fit(false, 9f, 0f)
                val mi = s / c; val si = sqrt(max(s2 / c - mi * mi, 1e-4f))
                val gain = if (t.sd[l] > 1e-3f) (t.sd[l] / si).coerceIn(0.5f, 2f) else 1f
                var rs = 0.0; var rc = 0
                i = 0
                val res = FloatArray((n + stride - 1) / stride)
                var k = 0
                while (i < n) {
                    val x = f * (cx + (1 + p.a) * ux[i] - p.b * uy[i] + p.tx)
                    val y = f * (cy + p.b * ux[i] + (1 + p.a) * uy[i] + p.ty)
                    if (inside(x, y, iw, ih)) {
                        val v = (bil(im, iw, ih, x, y) - mi) * gain + t.mean[l]
                        res[k] = v - tv[i]
                        rs += res[k] * res[k]; rc++
                    } else res[k] = Float.NaN
                    k++; i += stride
                }
                // Huber weights from the spread of the residual.
                val rms = sqrt(rs / max(rc, 1)).toFloat()
                val delta = max(1.5f * rms, 2f)
                i = 0; k = 0
                while (i < n) {
                    val r = res[k]
                    if (!r.isNaN()) {
                        val x = f * (cx + (1 + p.a) * ux[i] - p.b * uy[i] + p.tx)
                        val y = f * (cy + p.b * ux[i] + (1 + p.a) * uy[i] + p.ty)
                        val gx = (bil(im, iw, ih, x + 1f, y) - bil(im, iw, ih, x - 1f, y)) * 0.5f * gain
                        val gy = (bil(im, iw, ih, x, y + 1f) - bil(im, iw, ih, x, y - 1f)) * 0.5f * gain
                        val j0 = (gx * ux[i] + gy * uy[i]) * f
                        val j1 = (-gx * uy[i] + gy * ux[i]) * f
                        val j2 = gx * f
                        val j3 = gy * f
                        val wt = if (abs(r) <= delta) 1f else delta / abs(r)
                        val jj = doubleArrayOf(j0.toDouble(), j1.toDouble(), j2.toDouble(), j3.toDouble())
                        for (a in 0..3) { g[a] += wt * jj[a] * r; for (b in 0..3) H[a * 4 + b] += wt * jj[a] * jj[b] }
                    }
                    k++; i += stride
                }
                ratio = if (t.sd[l] > 1e-3f) rms / t.sd[l] else 9f
                valid = rc.toFloat() / res.size
                val lam = 1e-3 * (H[0] + H[5] + H[10] + H[15]) / 4 + 1e-9
                for (a in 0..3) H[a * 4 + a] += lam
                if (!gauss(H, g, d)) return Fit(false, ratio, valid)
                // The step is capped so one bad iteration cannot throw the pose away.
                val cap = 0.08
                p.a = (p.a - d[0].coerceIn(-cap, cap)).toFloat(); p.b = (p.b - d[1].coerceIn(-cap, cap)).toFloat()
                p.tx = (p.tx - d[2].coerceIn(-12.0 / f, 12.0 / f)).toFloat(); p.ty = (p.ty - d[3].coerceIn(-12.0 / f, 12.0 / f)).toFloat()
                if (abs(d[2]) < 0.01 && abs(d[3]) < 0.01 && abs(d[0]) < 2e-4 && abs(d[1]) < 2e-4) break
            }
        }
        return Fit(true, ratio, valid)
    }

    private fun gauss(Hm: DoubleArray, g: DoubleArray, out: DoubleArray): Boolean {
        val m = Array(4) { r -> DoubleArray(5) { c -> if (c < 4) Hm[r * 4 + c] else g[r] } }
        for (c in 0..3) {
            var piv = c
            for (r in c + 1..3) if (abs(m[r][c]) > abs(m[piv][c])) piv = r
            if (abs(m[piv][c]) < 1e-12) return false
            val tmp = m[c]; m[c] = m[piv]; m[piv] = tmp
            for (r in c + 1..3) { val f = m[r][c] / m[c][c]; for (k in c..4) m[r][k] -= f * m[c][k] }
        }
        for (r in 3 downTo 0) { var s = m[r][4]; for (k in r + 1..3) s -= m[r][k] * out[k]; out[r] = s / m[r][r] }
        return true
    }

    /**
     * Begins on [gray] (the first frame, [w] × [h] luma). The shape's centre is ([centreX], [centreY]) in pixels and
     * [isInside] says whether a pixel is inside the shape.
     */
    fun start(gray: ByteArray, centreX: Float, centreY: Float, isInside: (Float, Float) -> Boolean): Boolean {
        cx = centreX; cy = centreY
        var cnt = 0
        for (y in 0 until h) for (x in 0 until w) if (isInside(x + 0.5f, y + 0.5f)) cnt++
        if (cnt < 40) return false
        val step = max(1f, sqrt(cnt / 2600f))
        val xs = ArrayList<Float>(); val ys = ArrayList<Float>()
        var yy = step / 2
        while (yy < h) {
            var xx = step / 2
            while (xx < w) { if (isInside(xx, yy)) { xs += xx - cx; ys += yy - cy }; xx += step }
            yy += step
        }
        n = xs.size
        if (n < 30) return false
        ux = xs.toFloatArray(); uy = ys.toFloatArray()
        val py = pyramid(gray)
        prev = P(); prev2 = null
        tmpl = snapshot(py, prev); anchor = tmpl
        snapP = prev.copy(); sinceSnap = 0
        // A flat patch (a blank wall, the sky) has nothing to hold on to.
        return (tmpl!!.sd[0] > 3f)
    }

    class Step(val pose: P, val lost: Boolean)

    /** The pose of the shape in the next frame, relative to the first. */
    fun next(gray: ByteArray): Step {
        val py = pyramid(gray)
        val t = tmpl ?: return Step(prev.copy(), true)
        fun attempt(init: P): Pair<P, Fit> {
            val p = init.copy()
            val f = solve(py, p, t, levels - 1, 14)
            return p to f
        }
        val guess = prev.copy()
        val p2 = prev2
        if (p2 != null) {
            guess.tx = (prev.tx + (prev.tx - p2.tx)).coerceIn(prev.tx - 0.15f * w, prev.tx + 0.15f * w)
            guess.ty = (prev.ty + (prev.ty - p2.ty)).coerceIn(prev.ty - 0.15f * h, prev.ty + 0.15f * h)
        }
        var (pose, fit) = attempt(guess)
        fun good(f: Fit) = f.ok && f.ratio < 0.8f && f.valid > 0.5f
        if (!good(fit) && p2 != null) { val r = attempt(prev); pose = r.first; fit = r.second }
        if (!good(fit) || pose.scale !in 0.25f..4f) {
            prev2 = prev.copy()
            return Step(prev.copy(), true)
        }
        // Held to the first picture, so small errors do not add up.
        val an = anchor
        if (an != null && an !== t) {
            val q = pose.copy()
            val f2 = solve(py, q, an, 0, 8)
            if (f2.ok && f2.ratio < 0.6f && f2.valid > 0.5f && abs(q.tx - pose.tx) < 4f && abs(q.ty - pose.ty) < 4f && abs(q.a - pose.a) < 0.04f && abs(q.b - pose.b) < 0.04f) pose = q
        }
        prev2 = prev; prev = pose.copy()
        sinceSnap++
        // Renew the template when the view of the thing has changed enough, or after a while.
        val dS = abs(kotlin.math.ln(pose.scale / snapP.scale)); val dT = abs(pose.turnDeg - snapP.turnDeg)
        if (sinceSnap >= 25 || dS > 0.12f || dT > 10f) { tmpl = snapshot(py, pose); snapP = pose.copy(); sinceSnap = 0 }
        return Step(pose.copy(), false)
    }
}
