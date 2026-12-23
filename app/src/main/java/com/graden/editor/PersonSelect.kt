package com.graden.editor

import java.util.BitSet
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Picks the people the person tapped out of the AI's raw "everyone" matte and follows them through the clip, forwards and
 * backwards from each tap, the way a magic mask is stroked once and tracked. It works on the matte alone (no network
 * runs here), so a new tap shows its result in seconds, not minutes.
 *
 * How: each frame's matte is cut into separate bodies (connected pieces of matte). A tap chooses the body under it. From
 * a frame to the next, a body is still the chosen one if it sits where the chosen one was a moment ago (allowing for
 * movement), and bodies that touch the chosen one from outside are not taken along. The chosen bodies' soft edges and
 * hair are kept from the raw matte as the AI drew them.
 */
class PersonSelect(private val w: Int, private val h: Int) {
    /** A tap: on frame [frame] at ([x], [y]) of the picture (0..1, y down); [add] chooses what is there, else takes it out. */
    class Tap(val frame: Int, val x: Float, val y: Float, val add: Boolean)

    class Report {
        /** Taps that found nobody under them (and nobody close). */
        var missed = 0
        /** Frames where the chosen person was nowhere to be found. */
        val lost = ArrayList<Int>()
        /** Frames where the chosen person touched someone else, so the cut may have taken the other one too. */
        val touching = ArrayList<Int>()
    }

    private val cell = max(2, Math.ceil(max(w, h) / 256.0).toInt())
    private val lw = (w + cell - 1) / cell
    private val lh = (h + cell - 1) / cell
    private val minArea = max(6, (lw * lh * 0.0006).toInt())
    private val reach = max(2, (lw * 0.03f).roundToInt())

    /** One frame's separate bodies at low resolution. */
    private class Bodies(val label: IntArray, val count: Int, val area: IntArray)

    private fun bodies(a: ByteArray): Bodies {
        val on = BitSet(lw * lh)
        val step = if (cell >= 4) 2 else 1
        for (cy in 0 until lh) for (cx in 0 until lw) {
            var s = 0; var n = 0
            var y = cy * cell
            val ye = min(h, y + cell)
            while (y < ye) {
                var x = cx * cell
                val xe = min(w, x + cell)
                while (x < xe) { s += a[y * w + x].toInt() and 255; n++; x += step }
                y += step
            }
            if (n > 0 && s * 10 > n * 255 * 4) on.set(cy * lw + cx)
        }
        // Connected pieces (eight neighbours), by union-find over the cells that are on.
        val parent = IntArray(lw * lh) { it }
        fun find(v: Int): Int { var r = v; while (parent[r] != r) { parent[r] = parent[parent[r]]; r = parent[r] }; return r }
        fun join(p: Int, q: Int) { val a1 = find(p); val b1 = find(q); if (a1 != b1) parent[max(a1, b1)] = min(a1, b1) }
        for (cy in 0 until lh) for (cx in 0 until lw) {
            val i = cy * lw + cx
            if (!on[i]) continue
            if (cx > 0 && on[i - 1]) join(i, i - 1)
            if (cy > 0) {
                if (on[i - lw]) join(i, i - lw)
                if (cx > 0 && on[i - lw - 1]) join(i, i - lw - 1)
                if (cx < lw - 1 && on[i - lw + 1]) join(i, i - lw + 1)
            }
        }
        val label = IntArray(lw * lh)
        val ids = HashMap<Int, Int>()
        val areas = ArrayList<Int>().apply { add(0) }
        for (i in 0 until lw * lh) if (on[i]) {
            val r = find(i)
            val id = ids.getOrPut(r) { areas.add(0); areas.size - 1 }
            label[i] = id; areas[id] = areas[id] + 1
        }
        // Specks are not people.
        val keep = IntArray(areas.size)
        var n = 0
        for (id in 1 until areas.size) if (areas[id] >= minArea) keep[id] = ++n
        val outArea = IntArray(n + 1)
        for (i in label.indices) { val l = label[i]; label[i] = if (l == 0) 0 else keep[l]; if (label[i] > 0) outArea[label[i]]++ }
        return Bodies(label, n, outArea)
    }

    /** The body at ([x], [y]), or else the nearest one within a short way of it; 0 if there is none. */
    private fun bodyAt(b: Bodies, x: Float, y: Float): Int {
        val cx = (x * lw).toInt().coerceIn(0, lw - 1)
        val cy = (y * lh).toInt().coerceIn(0, lh - 1)
        b.label[cy * lw + cx].let { if (it > 0) return it }
        val r = max(3, (lw * 0.07f).roundToInt())
        var best = 0; var bd = Int.MAX_VALUE
        for (yy in max(0, cy - r)..min(lh - 1, cy + r)) for (xx in max(0, cx - r)..min(lw - 1, cx + r)) {
            val l = b.label[yy * lw + xx]
            if (l > 0) { val d = (xx - cx) * (xx - cx) + (yy - cy) * (yy - cy); if (d < bd && d <= r * r) { bd = d; best = l } }
        }
        return best
    }

    private fun maskOf(b: Bodies, chosen: BooleanArray): BitSet {
        val m = BitSet(lw * lh)
        for (i in b.label.indices) { val l = b.label[i]; if (l > 0 && chosen[l]) m.set(i) }
        return m
    }

    /** [m] grown by [r] cells in every direction. */
    private fun grow(m: BitSet, r: Int): BitSet {
        if (m.isEmpty) return BitSet(lw * lh)
        val tmp = BitSet(lw * lh)
        for (y in 0 until lh) {
            var run = -1000
            // Left to right: set where a set cell lies within r to the left.
            for (x in 0 until lw) { if (m[y * lw + x]) run = x; if (x - run <= r) tmp.set(y * lw + x) }
            run = 100000
            for (x in lw - 1 downTo 0) { if (m[y * lw + x]) run = x; if (run - x <= r) tmp.set(y * lw + x) }
        }
        val out = BitSet(lw * lh)
        for (x in 0 until lw) {
            var run = -1000
            for (y in 0 until lh) { if (tmp[y * lw + x]) run = y; if (y - run <= r) out.set(y * lw + x) }
            run = 100000
            for (y in lh - 1 downTo 0) { if (tmp[y * lw + x]) run = y; if (run - y <= r) out.set(y * lw + x) }
        }
        return out
    }

    private class Step(val mask: BitSet, val touching: Boolean, val lost: Boolean)

    /** The chosen bodies of the next frame [b], given where the chosen ones were ([prev]) and the others were ([others]). */
    private fun follow(b: Bodies, prev: BitSet, others: BitSet, memory: BitSet): Step {
        val chosen = BooleanArray(b.count + 1)
        var from = prev
        var lost = false
        if (from.isEmpty) { from = memory; lost = true }
        if (from.isEmpty) return Step(BitSet(lw * lh), false, true)
        val near = grow(from, if (lost) reach * 3 else reach)
        val nearOther = grow(others, reach)
        val hits = IntArray(b.count + 1)
        val hitsOther = IntArray(b.count + 1)
        for (i in b.label.indices) {
            val l = b.label[i]
            if (l == 0) continue
            if (near[i]) hits[l]++
            if (nearOther[i]) hitsOther[l]++
        }
        val before = max(1, from.cardinality())
        var any = false
        var touching = false
        for (l in 1..b.count) {
            val inside = hits[l]
            if (inside == 0) continue
            // Mostly where the chosen one was, or a good part of what the chosen one was.
            if (inside * 2 >= b.area[l] || inside * 100 >= before * 55) {
                chosen[l] = true; any = true
                if (hitsOther[l] * 6 >= b.area[l]) touching = true
            }
        }
        if (!any) return Step(BitSet(lw * lh), false, true)
        return Step(maskOf(b, chosen), touching, false)
    }

    /** What is left of [b] outside [m]: the bodies the chosen one is not. */
    private fun rest(b: Bodies, m: BitSet): BitSet {
        val o = BitSet(lw * lh)
        for (i in b.label.indices) if (b.label[i] > 0 && !m[i]) o.set(i)
        return o
    }

    /**
     * Makes the chosen people's matte for frames 0 until [n]. [raw] gives frame i's everyone-matte ([w] × [h] bytes);
     * [emit] gets each finished frame, in order. With no taps, everyone found is kept. [consistency] (0..1) calms a
     * matte that flickers from frame to frame by leaning on its neighbours.
     */
    fun run(
        n: Int, raw: (Int) -> ByteArray, taps: List<Tap>, consistency: Float,
        cancelled: () -> Boolean = { false }, progress: (Float) -> Unit = {}, emit: (Int, ByteArray) -> Unit,
    ): Report {
        val report = Report()
        val sel = arrayOfNulls<BitSet>(n)
        val tapFrames = taps.map { it.frame.coerceIn(0, n - 1) }.distinct().sorted()
        if (taps.isEmpty()) {
            for (i in 0 until n) {
                if (cancelled()) return report
                val b = bodies(raw(i)); val all = BooleanArray(b.count + 1) { it > 0 }
                sel[i] = maskOf(b, all)
                progress(0.4f * (i + 1) / n)
            }
        } else {
            // The chosen bodies on each tapped frame, carried in from the previous tap's frame.
            val atTap = HashMap<Int, BitSet>()
            var carry: BitSet? = null
            var memory = BitSet(lw * lh)
            // Forward from tap to tap first, so a later tap starts from what the earlier one made.
            val fwd = arrayOfNulls<BitSet>(n)
            for ((ti, k) in tapFrames.withIndex()) {
                if (cancelled()) return report
                val bk = bodies(raw(k))
                // Where the carried selection stands on this frame.
                var base = BitSet(lw * lh)
                if (carry != null) {
                    // Carried up to the frame before; this frame was reached by the walk below.
                    base = fwd[k] ?: BitSet(lw * lh)
                }
                val chosen = BooleanArray(bk.count + 1)
                for (l in 1..bk.count) chosen[l] = base.isEmpty.not() && hasAny(bk, base, l)
                val mine = taps.filter { it.frame.coerceIn(0, n - 1) == k }
                // Only taking away, nothing chosen yet: start from everyone.
                if (base.isEmpty && mine.none { it.add }) for (l in 1..bk.count) chosen[l] = true
                for (t in mine) {
                    val body = bodyAt(bk, t.x, t.y)
                    if (body == 0) { report.missed++; continue }
                    chosen[body] = t.add
                }
                val here = maskOf(bk, chosen)
                atTap[k] = here
                fwd[k] = here
                if (!here.isEmpty) memory = here
                // Walk on to the next tapped frame (or the end).
                val last = if (ti + 1 < tapFrames.size) tapFrames[ti + 1] else n - 1
                var prev = here
                var others = rest(bk, here)
                for (f in k + 1..last) {
                    if (cancelled()) return report
                    val b = bodies(raw(f))
                    val st = follow(b, prev, others, memory)
                    fwd[f] = st.mask
                    if (st.lost) report.lost.add(f)
                    if (st.touching) report.touching.add(f)
                    if (!st.mask.isEmpty) memory = st.mask
                    prev = st.mask; others = rest(b, st.mask)
                }
                carry = here
                progress(0.2f * (ti + 1) / tapFrames.size)
            }
            // Backwards from each tap, to the tap before it (or the start).
            val bwd = arrayOfNulls<BitSet>(n)
            for ((ti, k) in tapFrames.withIndex()) {
                val stop = if (ti > 0) tapFrames[ti - 1] else -1
                if (k - 1 <= stop) continue
                val bk = bodies(raw(k))
                var prev = atTap[k] ?: continue
                var others = rest(bk, prev)
                var memory = prev
                for (f in k - 1 downTo stop + 1) {
                    if (cancelled()) return report
                    val b = bodies(raw(f))
                    val st = follow(b, prev, others, memory)
                    bwd[f] = st.mask
                    if (!st.mask.isEmpty) memory = st.mask
                    prev = st.mask; others = rest(b, st.mask)
                }
                progress(0.2f + 0.2f * (ti + 1) / tapFrames.size)
            }
            // Each frame takes whichever walk started nearer to it.
            for (f in 0 until n) {
                val before = tapFrames.lastOrNull { it <= f }
                val after = tapFrames.firstOrNull { it > f }
                sel[f] = when {
                    before == null -> bwd[f]
                    after == null -> fwd[f]
                    f == before -> fwd[f]
                    f - before <= after - f -> fwd[f]
                    else -> bwd[f]
                } ?: BitSet(lw * lh)
            }
            // A frame the person tapped on is not one that was lost.
            report.lost.removeAll(tapFrames.toSet())
            report.touching.removeAll(tapFrames.toSet())
        }
        emitFrames(n, raw, sel, consistency, cancelled, progress, emit)
        return report
    }

    /** Whether any cell of body [l] of [b] lies in [m]. */
    private fun hasAny(b: Bodies, m: BitSet, l: Int): Boolean {
        var inside = 0
        for (i in b.label.indices) if (b.label[i] == l && m[i]) { inside++; if (inside * 2 >= b.area[l]) return true }
        return false
    }

    /** The finished mattes: each raw matte where its frame's chosen bodies are (and a little round them, for soft edges). */
    private fun emitFrames(
        n: Int, raw: (Int) -> ByteArray, sel: Array<BitSet?>, consistency: Float, cancelled: () -> Boolean,
        progress: (Float) -> Unit, emit: (Int, ByteArray) -> Unit,
    ) {
        val lean = consistency.coerceIn(0f, 1f)
        var a0: ByteArray? = null
        var a1: ByteArray? = null
        var a2: ByteArray? = null
        fun cut(f: Int): ByteArray {
            val a = raw(f)
            val m = grow(sel[f] ?: BitSet(lw * lh), 1)
            val out = ByteArray(w * h)
            if (m.isEmpty) return out
            // Bilinear weight of the low-resolution mask at each picture pixel; most of a frame has no matte at all.
            for (y in 0 until h) {
                val fy = (y + 0.5f) / cell - 0.5f
                val y0 = fy.toInt().coerceIn(0, lh - 1); val y1 = min(lh - 1, y0 + 1)
                val ty = (fy - y0).coerceIn(0f, 1f)
                for (x in 0 until w) {
                    val v = a[y * w + x].toInt() and 255
                    if (v == 0) continue
                    val fx = (x + 0.5f) / cell - 0.5f
                    val x0 = fx.toInt().coerceIn(0, lw - 1); val x1 = min(lw - 1, x0 + 1)
                    val tx = (fx - x0).coerceIn(0f, 1f)
                    val p00 = if (m[y0 * lw + x0]) 1f else 0f; val p10 = if (m[y0 * lw + x1]) 1f else 0f
                    val p01 = if (m[y1 * lw + x0]) 1f else 0f; val p11 = if (m[y1 * lw + x1]) 1f else 0f
                    val wgt = (p00 * (1 - tx) + p10 * tx) * (1 - ty) + (p01 * (1 - tx) + p11 * tx) * ty
                    // Fully inside keeps the raw matte; the ramp at the rim keeps its fine edge from leaking out.
                    val k = if (wgt >= 0.999f) 1f else (wgt * wgt * (3f - 2f * wgt))
                    out[y * w + x] = (v * k + 0.5f).toInt().toByte()
                }
            }
            return out
        }
        fun median(a: Int, b: Int, c: Int) = max(min(a, b), min(max(a, b), c))
        fun flush(prev: ByteArray?, cur: ByteArray, next: ByteArray?, f: Int) {
            if (lean <= 0.001f || prev == null || next == null) { emit(f, cur); return }
            val o = ByteArray(cur.size)
            for (i in cur.indices) {
                val c = cur[i].toInt() and 255
                val m = median(prev[i].toInt() and 255, c, next[i].toInt() and 255)
                o[i] = (c + (m - c) * lean + 0.5f).toInt().coerceIn(0, 255).toByte()
            }
            emit(f, o)
        }
        for (f in 0 until n) {
            if (cancelled()) return
            val c = cut(f)
            a0 = a1; a1 = a2; a2 = c
            // a1 is frame f-1 once a2 exists.
            if (f >= 1) flush(a0, a1!!, a2, f - 1)
            progress(0.4f + 0.6f * (f + 1) / n)
        }
        if (n >= 1) flush(a1, a2!!, null, n - 1)
    }
}
