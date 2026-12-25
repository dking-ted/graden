package com.graden.editor

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/*
 * Key and Mask: everything that makes part of a picture see-through.
 *
 *   Chroma key   a green (or any colour) screen taken out: matte from the colour, cleaned (pedestal, choke, soften),
 *                the edge colour put right and the spill removed.
 *   Shapes       manual masks: ellipse, rectangle or a pen path, each with feather, expansion, opacity, invert and a way
 *                to combine with the others (add, subtract, intersect); they can move, grow and turn over time.
 *   Magic mask   an AI matte of the people in the clip (see MatteAnalyzer), tracked through the whole clip, then
 *                refined here: edge snap to the picture, clean black and white, shrink or grow, blur, invert.
 *
 * The three multiply into one alpha that the grade shader writes (premultiplied), so the preview and the export draw
 * the same picture. [KeyFx.pack] turns it into the shader's uniform block `uK` for one moment of the clip.
 */

private fun JSONObject.f(k: String, d: Float) = optDouble(k, d.toDouble()).toFloat()

/** A colour screen taken out. Amounts run 0..1 unless said otherwise. */
data class ChromaKey(
    val on: Boolean = false,
    /** The colour of the screen, ARGB. */
    val colour: Int = 0xFF1FBF3F.toInt(),
    /** How far from the screen colour still counts as screen. */
    val tolerance: Float = 0.15f,
    /** How wide the step from screen to picture is. */
    val softness: Float = 0.30f,
    /** Keeps bright parts of the picture that the key would take (shiny skin on a green screen). */
    val highlights: Float = 0f,
    /** Keeps dark parts of the picture (black hair, shadows). */
    val shadows: Float = 0f,
    /** Cleans faint noise left in the see-through area. */
    val pedestal: Float = 0f,
    /** -1..1: below 0 grows the picture's edge, above 0 shrinks it. */
    val choke: Float = 0f,
    /** Blurs the edge of the matte. */
    val soften: Float = 0f,
    /** How much of the screen colour is taken out of the picture. */
    val despill: Float = 0.7f,
    /** How wide a range of colours near the screen's counts as spill. */
    val spillRange: Float = 0.5f,
    /** How much the edge pixels' colour is worked out again without the screen behind them. */
    val edgeColour: Float = 0.6f,
) {
    fun toJson() = JSONObject().put("on", on).put("c", colour).put("t", tolerance.toDouble()).put("s", softness.toDouble())
        .put("hl", highlights.toDouble()).put("sh", shadows.toDouble()).put("pd", pedestal.toDouble()).put("ch", choke.toDouble())
        .put("so", soften.toDouble()).put("ds", despill.toDouble()).put("sr", spillRange.toDouble()).put("ec", edgeColour.toDouble())

    companion object {
        fun fromJson(o: JSONObject?): ChromaKey {
            if (o == null) return ChromaKey()
            val d = ChromaKey()
            return ChromaKey(
                o.optBoolean("on", false), o.optInt("c", d.colour), o.f("t", d.tolerance), o.f("s", d.softness), o.f("hl", 0f), o.f("sh", 0f),
                o.f("pd", 0f), o.f("ch", 0f), o.f("so", 0f), o.f("ds", d.despill), o.f("sr", d.spillRange), o.f("ec", d.edgeColour),
            )
        }
    }
}

/**
 * A shape at one moment: offsets are fractions of the picture, [scale] multiplies its size, [rot] is degrees. A pen path
 * can also carry its own outline here ([pts], x0, y0, x1, y1, …): rotoscoping, where every corner moves by itself.
 */
data class ShapeKey(val us: Long, val dx: Float = 0f, val dy: Float = 0f, val scale: Float = 1f, val rot: Float = 0f, val feather: Float = -1f, val pts: List<Float> = emptyList()) {
    fun toJson(): JSONObject {
        val o = JSONObject().put("u", us).put("x", dx.toDouble()).put("y", dy.toDouble()).put("s", scale.toDouble()).put("r", rot.toDouble()).put("f", feather.toDouble())
        if (pts.isNotEmpty()) o.put("p", JSONArray().apply { pts.forEach { put(it.toDouble()) } })
        return o
    }
    companion object {
        fun fromJson(o: JSONObject): ShapeKey {
            val p = o.optJSONArray("p")?.let { a -> (0 until min(a.length(), MaskShape.MAX_POINTS * 2)).map { a.optDouble(it).toFloat() } } ?: emptyList()
            return ShapeKey(o.optLong("u"), o.f("x", 0f), o.f("y", 0f), o.f("s", 1f), o.f("r", 0f), o.f("f", -1f), p)
        }
    }
}

/**
 * One manual mask. Places are fractions of the picture, y down; sizes ([rx], [ry]) are fractions of its HEIGHT, so a
 * circle stays round in any picture. [points] (x0, y0, x1, y1, …) is a pen path, at most [MAX_POINTS] corners.
 * [feather] is the half width of the soft edge (fraction of height), [expand] grows (+) or shrinks (-) the shape.
 * [keys] move the shape by source time, joined smoothly; empty: it stays where it is.
 */
data class MaskShape(
    val kind: Int = ELLIPSE,
    val mode: Int = ADD,
    val invert: Boolean = false,
    val opacity: Float = 1f,
    val feather: Float = 0.02f,
    val expand: Float = 0f,
    /** Rectangle corners, 0 square .. 1 as round as it goes. */
    val round: Float = 0.12f,
    val cx: Float = 0.5f,
    val cy: Float = 0.5f,
    val rx: Float = 0.25f,
    val ry: Float = 0.25f,
    val angle: Float = 0f,
    val points: List<Float> = emptyList(),
    val keys: List<ShapeKey> = emptyList(),
) {
    val corners: Int get() = points.size / 2
    val usable: Boolean get() = kind != PATH || corners >= 3

    fun toJson(): JSONObject {
        val o = JSONObject().put("k", kind).put("m", mode).put("iv", invert).put("op", opacity.toDouble()).put("f", feather.toDouble())
            .put("e", expand.toDouble()).put("rd", round.toDouble()).put("x", cx.toDouble()).put("y", cy.toDouble())
            .put("rx", rx.toDouble()).put("ry", ry.toDouble()).put("a", angle.toDouble())
        if (points.isNotEmpty()) o.put("p", JSONArray().apply { points.forEach { put(it.toDouble()) } })
        if (keys.isNotEmpty()) o.put("ks", JSONArray().apply { keys.forEach { put(it.toJson()) } })
        return o
    }

    /** This path's corners at key [k]: its own if it carries them (a rotoscoped key), else the outline moved as the key says. */
    fun posed(k: ShapeKey, aspect: Float): List<Float> {
        if (k.pts.size == points.size) return k.pts
        val n = corners
        if (n == 0) return points
        var mx = 0f; var my = 0f
        for (i in 0 until n) { mx += points[i * 2]; my += points[i * 2 + 1] }
        mx /= n; my /= n
        val r = (k.rot * PI / 180.0).toFloat()
        val cr = cos(r); val sr = sin(r)
        val out = ArrayList<Float>(points.size)
        for (i in 0 until n) {
            // Turned in a space where x and y have the same length, then put back.
            val px = (points[i * 2] - mx) * aspect * k.scale
            val py = (points[i * 2 + 1] - my) * k.scale
            out += mx + k.dx + (px * cr - py * sr) / aspect
            out += my + k.dy + (px * sr + py * cr)
        }
        return out
    }

    /** Every key carrying its own outline, so corners can be added and removed in all of them alike. */
    private fun baked(aspect: Float): MaskShape =
        copy(keys = keys.map { if (it.pts.size == points.size) it else ShapeKey(it.us, feather = it.feather, pts = posed(it, aspect)) })

    /** A new corner on the edge after corner [after], [t] of the way along it, in the outline and in every key. */
    fun withCorner(after: Int, t: Float, aspect: Float): MaskShape {
        val n = corners
        if (after !in 0 until n || n >= MAX_POINTS) return this
        fun inserted(p: List<Float>): List<Float> {
            val j = (after + 1) % n
            val x = p[after * 2] + (p[j * 2] - p[after * 2]) * t
            val y = p[after * 2 + 1] + (p[j * 2 + 1] - p[after * 2 + 1]) * t
            val out = ArrayList(p)
            out.add((after + 1) * 2, x)
            out.add((after + 1) * 2 + 1, y)
            return out
        }
        val b = baked(aspect)
        return b.copy(points = inserted(b.points), keys = b.keys.map { it.copy(pts = inserted(it.pts)) })
    }

    /** Corner [i] taken out of the outline and of every key; a path keeps at least three. */
    fun withoutCorner(i: Int, aspect: Float): MaskShape {
        if (i !in 0 until corners || corners <= 3) return this
        fun removed(p: List<Float>): List<Float> = p.filterIndexed { j, _ -> j / 2 != i }
        val b = baked(aspect)
        return b.copy(points = removed(b.points), keys = b.keys.map { it.copy(pts = removed(it.pts)) })
    }

    /** The shape as it is at source time [us]: moved, scaled and turned by its keys. [aspect] is the picture's width over its height. */
    fun at(us: Long, aspect: Float): MaskShape {
        if (keys.isEmpty()) return this
        val ks = keys.sortedBy { it.us }
        // Rotoscoped: the corners themselves go from key to key, at a steady pace so many close keys do not stutter.
        if (kind == PATH && corners > 0 && ks.any { it.pts.size == points.size }) {
            var i = 0
            while (i < ks.size - 2 && us >= ks[i + 1].us) i++
            val a = ks[i]; val b = ks[if (ks.size == 1) 0 else i + 1]
            val t = ((us - a.us).toFloat() / (b.us - a.us).coerceAtLeast(1L)).coerceIn(0f, 1f)
            val from = posed(a, aspect); val to = posed(b, aspect)
            val out = from.mapIndexed { j, v -> v + (to[j] - v) * t }
            val fa = if (a.feather < 0f) feather else a.feather
            val fb = if (b.feather < 0f) feather else b.feather
            return copy(points = out, feather = fa + (fb - fa) * t, keys = emptyList())
        }
        val k: ShapeKey = when {
            us <= ks.first().us -> ks.first()
            us >= ks.last().us -> ks.last()
            else -> {
                var i = 0
                while (i < ks.size - 2 && us >= ks[i + 1].us) i++
                val a = ks[i]; val b = ks[i + 1]
                val t = ((us - a.us).toFloat() / (b.us - a.us).coerceAtLeast(1L)).coerceIn(0f, 1f)
                val e = t * t * (3f - 2f * t)
                fun l(p: Float, q: Float) = p + (q - p) * e
                ShapeKey(us, l(a.dx, b.dx), l(a.dy, b.dy), l(a.scale, b.scale), l(a.rot, b.rot), l(if (a.feather < 0f) feather else a.feather, if (b.feather < 0f) feather else b.feather))
            }
        }
        val fe = if (k.feather >= 0f) k.feather else feather
        if (kind != PATH) return copy(cx = cx + k.dx, cy = cy + k.dy, rx = rx * k.scale, ry = ry * k.scale, angle = angle + k.rot, feather = fe, keys = emptyList())
        return copy(points = posed(k, aspect), feather = fe, keys = emptyList())
    }

    companion object {
        const val ELLIPSE = 0
        const val RECT = 1
        const val PATH = 2
        const val ADD = 0
        const val SUBTRACT = 1
        const val INTERSECT = 2
        const val MAX_POINTS = 32
        val KINDS = listOf("Ellipse", "Rectangle", "Pen")
        val MODES = listOf("Add", "Subtract", "Intersect")

        fun fromJson(o: JSONObject?): MaskShape? {
            if (o == null) return null
            val d = MaskShape()
            val pts = o.optJSONArray("p")?.let { a -> (0 until min(a.length(), MAX_POINTS * 2)).map { a.optDouble(it).toFloat() } } ?: emptyList()
            val ks = o.optJSONArray("ks")?.let { a -> (0 until a.length()).mapNotNull { a.optJSONObject(it)?.let(ShapeKey::fromJson) } } ?: emptyList()
            return MaskShape(
                o.optInt("k", ELLIPSE).coerceIn(0, 2), o.optInt("m", ADD).coerceIn(0, 2), o.optBoolean("iv"), o.f("op", 1f), o.f("f", d.feather), o.f("e", 0f),
                o.f("rd", d.round), o.f("x", 0.5f), o.f("y", 0.5f), o.f("rx", d.rx), o.f("ry", d.ry), o.f("a", 0f), if (pts.size % 2 == 0) pts else pts.dropLast(1), ks,
            )
        }
    }
}

/** A stroke the person drew on the picture to say who to cut out: at source time [us], at (x, y), adding or taking away. */
data class Seed(val us: Long, val x: Float, val y: Float, val add: Boolean = true) {
    fun toJson() = JSONObject().put("u", us).put("x", x.toDouble()).put("y", y.toDouble()).put("a", add)
    companion object { fun fromJson(o: JSONObject) = Seed(o.optLong("u"), o.f("x", 0.5f), o.f("y", 0.5f), o.optBoolean("a", true)) }
}

/**
 * The magic mask: an AI matte of the people in the clip, made once by the analysis ([id] names the saved matte, [fromUs]
 * to [toUs] is the part of the source it covers), then shaped here. Quality picks the size the AI looks at.
 */
data class MagicMask(
    val on: Boolean = false,
    val id: String = "",
    val fromUs: Long = 0L,
    val toUs: Long = 0L,
    /** 0 Faster, 1 Better, 2 Enhanced. */
    val quality: Int = 1,
    /** Who is cut out: strokes. None: everyone found. */
    val seeds: List<Seed> = emptyList(),
    /** How much each frame's matte leans on its neighbours, 0 none .. 1 the most. */
    val consistency: Float = 0.4f,
    /** How much the matte's edge is snapped to the edges of the picture itself. */
    val refine: Float = 0.6f,
    /** The matte below this is cut to 0, and above [cleanWhite] to 1. */
    val cleanBlack: Float = 0f,
    val cleanWhite: Float = 1f,
    /** -1..1: shrinks (below 0) or grows (above 0) the cut-out. */
    val grow: Float = 0f,
    val blur: Float = 0f,
    val invert: Boolean = false,
    val opacity: Float = 1f,
) {
    val ready: Boolean get() = on && id.isNotEmpty()

    fun toJson() = JSONObject().put("on", on).put("id", id).put("fr", fromUs).put("to", toUs).put("q", quality)
        .put("sd", JSONArray().apply { seeds.forEach { put(it.toJson()) } }).put("cs", consistency.toDouble()).put("rf", refine.toDouble())
        .put("cb", cleanBlack.toDouble()).put("cw", cleanWhite.toDouble()).put("g", grow.toDouble()).put("bl", blur.toDouble())
        .put("iv", invert).put("op", opacity.toDouble())

    companion object {
        val QUALITY = listOf("Faster", "Better", "Enhanced")
        fun fromJson(o: JSONObject?): MagicMask {
            if (o == null) return MagicMask()
            val d = MagicMask()
            val sd = o.optJSONArray("sd")?.let { a -> (0 until a.length()).mapNotNull { a.optJSONObject(it)?.let(Seed::fromJson) } } ?: emptyList()
            return MagicMask(
                o.optBoolean("on"), o.optString("id", ""), o.optLong("fr"), o.optLong("to"), o.optInt("q", 1).coerceIn(0, 2), sd,
                o.f("cs", d.consistency), o.f("rf", d.refine), o.f("cb", 0f), o.f("cw", 1f), o.f("g", 0f), o.f("bl", 0f), o.optBoolean("iv"), o.f("op", 1f),
            )
        }
    }
}

/** Everything that cuts a clip's picture out, and how to look at it. */
data class KeyFx(
    val chroma: ChromaKey = ChromaKey(),
    val shapes: List<MaskShape> = emptyList(),
    val magic: MagicMask = MagicMask(),
    /** 0 the result, 1 the matte alone (white is kept), 2 the result over a chequerboard. */
    val view: Int = 0,
) {
    /** Anything here that changes the picture. */
    val active: Boolean get() = chroma.on || shapes.any { it.usable } || magic.ready
    /** The same, ignoring how it is viewed: what to save. */
    val isDefault: Boolean get() = this == KeyFx()

    fun toJson(): JSONObject {
        val o = JSONObject()
        if (chroma != ChromaKey()) o.put("ck", chroma.toJson())
        if (shapes.isNotEmpty()) o.put("sh", JSONArray().apply { shapes.forEach { put(it.toJson()) } })
        if (magic != MagicMask()) o.put("mg", magic.toJson())
        return o
    }

    /** The block for the shader at source time [us] of a picture [aspect] wide over high. Fills [out] (size [SIZE] × 4). */
    fun pack(us: Long, aspect: Float, out: FloatArray, matteW: Int = 0, matteH: Int = 0): FloatArray {
        java.util.Arrays.fill(out, 0f)
        fun v(i: Int, a: Float, b: Float, c: Float, d: Float) { out[i * 4] = a; out[i * 4 + 1] = b; out[i * 4 + 2] = c; out[i * 4 + 3] = d }
        val ck = chroma
        val live = shapes.filter { it.usable }.take(MAX_SHAPES)
        val mg = magic.takeIf { it.ready && matteW > 0 }
        v(0, if (ck.on) 1f else 0f, live.size.toFloat(), view.toFloat(), if (mg != null) 1f else 0f)
        if (ck.on) {
            val r = ((ck.colour shr 16) and 255) / 255f
            val g = ((ck.colour shr 8) and 255) / 255f
            val b = (ck.colour and 255) / 255f
            val y = 0.299f * r + 0.587f * g + 0.114f * b
            v(1, (b - y) * 0.564f, (r - y) * 0.713f, y, ck.despill)
            v(2, ck.tolerance, ck.softness, ck.highlights, ck.shadows)
            v(3, ck.pedestal, ck.choke, ck.soften, ck.edgeColour)
            v(4, r, g, b, ck.spillRange)
        }
        if (mg != null) {
            v(5, if (mg.invert) 1f else 0f, mg.refine, mg.cleanBlack, max(mg.cleanWhite, mg.cleanBlack + 0.01f))
            v(6, mg.grow, mg.blur, mg.opacity, 0f)
            v(7, 1f / matteW, 1f / matteH, 0f, 0f)
        }
        for ((s, raw) in live.withIndex()) {
            val sh = raw.at(us, aspect)
            val at = 8 + s * 20
            v(at, sh.kind.toFloat(), if (sh.invert) 1f else 0f, sh.mode.toFloat(), sh.opacity)
            v(at + 1, sh.cx, sh.cy, sh.rx, sh.ry)
            v(at + 2, (sh.angle * PI / 180.0).toFloat(), sh.feather, sh.expand, sh.round)
            v(at + 3, sh.corners.toFloat(), 0f, 0f, 0f)
            if (sh.kind == MaskShape.PATH) for (i in 0 until min(sh.corners, MaskShape.MAX_POINTS)) {
                out[(at + 4 + i / 2) * 4 + (i % 2) * 2] = sh.points[i * 2]
                out[(at + 4 + i / 2) * 4 + (i % 2) * 2 + 1] = sh.points[i * 2 + 1]
            }
        }
        return out
    }

    companion object {
        const val MAX_SHAPES = 3
        /** vec4s in the shader's uK block. */
        const val SIZE = 68
        val NONE = KeyFx()

        fun fromJson(o: JSONObject?): KeyFx? {
            if (o == null) return null
            val sh = o.optJSONArray("sh")?.let { a -> (0 until a.length()).mapNotNull { MaskShape.fromJson(a.optJSONObject(it)) } } ?: emptyList()
            val fx = KeyFx(ChromaKey.fromJson(o.optJSONObject("ck")), sh.take(MAX_SHAPES), MagicMask.fromJson(o.optJSONObject("mg")))
            return fx.takeIf { !it.isDefault }
        }

        /** A new shape of [kind], sized and placed sensibly in a picture of [aspect]. */
        fun newShape(kind: Int, aspect: Float, mode: Int = MaskShape.ADD): MaskShape = when (kind) {
            MaskShape.RECT -> MaskShape(kind = kind, mode = mode, rx = 0.28f * 1f, ry = 0.2f)
            MaskShape.PATH -> {
                val w = 0.18f / aspect; val h = 0.2f
                MaskShape(kind = kind, mode = mode, points = listOf(0.5f, 0.5f - h, 0.5f + w, 0.5f + h * 0.6f, 0.5f - w, 0.5f + h * 0.6f))
            }
            else -> MaskShape(kind = kind, mode = mode)
        }
    }
}

/** Pen paths: fewer corners that keep a drawn line's shape. */
object PathMath {
    /** Douglas–Peucker: the line (x0, y0, x1, y1, …) cut down to at most [max] corners, as few as the shape allows. */
    fun simplify(line: List<Float>, max: Int = MaskShape.MAX_POINTS, aspect: Float = 1f): List<Float> {
        val n = line.size / 2
        if (n <= 3) return line
        var eps = 0.002f
        var best = line
        repeat(14) {
            val keep = BooleanArray(n)
            keep[0] = true; keep[n - 1] = true
            rdp(line, 0, n - 1, eps, aspect, keep)
            val out = ArrayList<Float>()
            for (i in 0 until n) if (keep[i]) { out += line[i * 2]; out += line[i * 2 + 1] }
            best = out
            if (out.size / 2 <= max) return out
            eps *= 1.6f
        }
        return best.take(max * 2)
    }

    private fun rdp(p: List<Float>, a: Int, b: Int, eps: Float, aspect: Float, keep: BooleanArray) {
        if (b <= a + 1) return
        var far = -1f; var at = a
        val ax = p[a * 2] * aspect; val ay = p[a * 2 + 1]; val bx = p[b * 2] * aspect; val by = p[b * 2 + 1]
        val dx = bx - ax; val dy = by - ay
        val len = hypot(dx, dy)
        for (i in a + 1 until b) {
            val px = p[i * 2] * aspect; val py = p[i * 2 + 1]
            val d = if (len < 1e-6f) hypot(px - ax, py - ay) else abs(dx * (ay - py) - (ax - px) * dy) / len
            if (d > far) { far = d; at = i }
        }
        if (far > eps) { keep[at] = true; rdp(p, a, at, eps, aspect, keep); rdp(p, at, b, eps, aspect, keep) }
    }

    /** Is (x, y) inside the pen path? (Even-odd.) */
    fun inside(points: List<Float>, x: Float, y: Float): Boolean {
        val n = points.size / 2
        var c = false
        var j = n - 1
        for (i in 0 until n) {
            val xi = points[i * 2]; val yi = points[i * 2 + 1]; val xj = points[j * 2]; val yj = points[j * 2 + 1]
            if ((yi > y) != (yj > y) && x < (xj - xi) * (y - yi) / (yj - yi) + xi) c = !c
            j = i
        }
        return c
    }

    /** The shape's reach, for hit tests: centre and radius in picture height units. */
    fun reach(s: MaskShape, aspect: Float): Float = when (s.kind) {
        MaskShape.PATH -> {
            val n = s.corners
            if (n == 0) 0f else {
                var mx = 0f; var my = 0f
                for (i in 0 until n) { mx += s.points[i * 2]; my += s.points[i * 2 + 1] }
                mx /= n; my /= n
                var r = 0f
                for (i in 0 until n) r = max(r, hypot((s.points[i * 2] - mx) * aspect, s.points[i * 2 + 1] - my))
                r
            }
        }
        else -> sqrt(s.rx * s.rx + s.ry * s.ry)
    }
}
