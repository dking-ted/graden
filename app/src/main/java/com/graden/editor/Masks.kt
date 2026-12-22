package com.graden.editor

import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RectF
import android.opengl.GLES20
import android.opengl.GLUtils
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * A mask on a clip: a shape that decides which part of the picture is seen. Shapes are kept as fractions of the
 * picture (0..1 across and down, as the picture is before the clip is moved, turned or cropped), so a mask stays on
 * the same part of the picture wherever the clip goes, and means the same in the preview and in the export.
 *
 * Several masks on one clip combine in order: [ADD] shows more, [SUBTRACT] cuts a hole, [INTERSECT] keeps only what
 * both show.
 */
data class Mask(
    val id: Long,
    val kind: Int = RECT,
    /** Rectangle and ellipse: the centre, and half the width and height, as fractions of the picture. */
    val cx: Float = 0.5f,
    val cy: Float = 0.5f,
    val hw: Float = 0.3f,
    val hh: Float = 0.3f,
    /** Rectangle and ellipse: turned by this many degrees about the centre. */
    val rot: Float = 0f,
    /** Rectangle: how round the corners are, 0 (square) to 1 (as round as the shape allows). */
    val corner: Float = 0f,
    /** Free shape: the corner points, x then y, as fractions of the picture. */
    val pts: List<Float> = emptyList(),
    /** Free shape: a smooth curve through the points rather than straight sides. */
    val smooth: Boolean = false,
    /** How soft the edge is, 0 (hard) to 1 (very soft). */
    val feather: Float = 0f,
    /** How far the edge is moved out (+) or in (-), -1 to 1. */
    val grow: Float = 0f,
    val opacity: Float = 1f,
    val invert: Boolean = false,
    val mode: Int = ADD,
    val on: Boolean = true,
    /** What to call it in the list (the ready-made shapes are named); empty: named after its kind. */
    val name: String = "",
) {
    val label: String get() = name.ifBlank { when (kind) { RECT -> "Rectangle"; ELLIPSE -> "Ellipse"; else -> "Shape" } }

    companion object {
        const val RECT = 0
        const val ELLIPSE = 1
        const val PATH = 2
        const val ADD = 0
        const val SUBTRACT = 1
        const val INTERSECT = 2
        const val MAX_MASKS = 8
        val MODE_NAMES = listOf("Add", "Subtract", "Intersect")

        fun toJson(list: List<Mask>): JSONArray? = if (list.isEmpty()) null else JSONArray().apply {
            for (m in list) put(
                JSONObject().put("id", m.id).put("k", m.kind).put("cx", m.cx.toDouble()).put("cy", m.cy.toDouble())
                    .put("hw", m.hw.toDouble()).put("hh", m.hh.toDouble()).put("r", m.rot.toDouble()).put("cn", m.corner.toDouble())
                    .put("p", JSONArray().apply { m.pts.forEach { put(it.toDouble()) } }).put("sm", m.smooth)
                    .put("f", m.feather.toDouble()).put("g", m.grow.toDouble()).put("o", m.opacity.toDouble())
                    .put("inv", m.invert).put("m", m.mode).put("on", m.on).put("nm", m.name)
            )
        }

        fun fromJson(a: JSONArray?): List<Mask> {
            if (a == null) return emptyList()
            val out = ArrayList<Mask>()
            for (i in 0 until a.length()) {
                val o = a.optJSONObject(i) ?: continue
                val p = o.optJSONArray("p")
                out += Mask(
                    id = o.optLong("id", i.toLong() + 1),
                    kind = o.optInt("k", RECT).coerceIn(RECT, PATH),
                    cx = o.optDouble("cx", 0.5).toFloat(), cy = o.optDouble("cy", 0.5).toFloat(),
                    hw = o.optDouble("hw", 0.3).toFloat(), hh = o.optDouble("hh", 0.3).toFloat(),
                    rot = o.optDouble("r", 0.0).toFloat(), corner = o.optDouble("cn", 0.0).toFloat(),
                    pts = if (p == null) emptyList() else (0 until p.length()).map { p.optDouble(it, 0.0).toFloat() },
                    smooth = o.optBoolean("sm", false),
                    feather = o.optDouble("f", 0.0).toFloat(), grow = o.optDouble("g", 0.0).toFloat(),
                    opacity = o.optDouble("o", 1.0).toFloat(), invert = o.optBoolean("inv", false),
                    mode = o.optInt("m", ADD).coerceIn(ADD, INTERSECT), on = o.optBoolean("on", true),
                    name = o.optString("nm", ""),
                )
            }
            return out
        }
    }
}

/** A mask picture ready for the screen: its coverage (0 = hidden, 255 = shown) and a number that changes with it. */
class MaskRun(val bmp: Bitmap, val key: Int)

/**
 * Draws masks into a picture of coverage values. One drawing is used by the preview and the export alike, at the
 * size each needs, and sizes are relative (the feather and the growing are fractions of the long side), so the
 * look does not depend on the resolution.
 */
object MaskRaster {
    /** Feather 1 is a blur reaching this fraction of the long side; growing 1 moves the edge this far. */
    private const val FEATHER_K = 0.15f
    private const val GROW_K = 0.10f

    /** The picture size for a picture of shape [aspect] (width / height) whose long side is [longSide]. */
    fun size(aspect: Float, longSide: Int): Pair<Int, Int> {
        val a = if (aspect.isFinite() && aspect > 0.02f) aspect.coerceAtMost(50f) else 1f
        val w: Int
        val h: Int
        if (a >= 1f) { w = longSide; h = (longSide / a).roundToInt() } else { h = longSide; w = (longSide * a).roundToInt() }
        // Rows of a whole number of 4 bytes, which every GPU takes.
        return (((max(w, 4) + 3) / 4) * 4) to max(h, 4)
    }

    /** The outline of [m] in picture pixels, before growing. Empty when a free shape has fewer than 3 points. */
    fun outline(m: Mask, w: Int, h: Int): Path {
        val path = Path()
        when (m.kind) {
            Mask.PATH -> {
                val n = m.pts.size / 2
                if (n < 3) return path
                fun x(i: Int) = m.pts[((i % n + n) % n) * 2] * w
                fun y(i: Int) = m.pts[((i % n + n) % n) * 2 + 1] * h
                path.moveTo(x(0), y(0))
                if (m.smooth) {
                    // A closed Catmull-Rom curve, as cubic pieces through every point.
                    for (i in 0 until n) {
                        path.cubicTo(
                            x(i) + (x(i + 1) - x(i - 1)) / 6f, y(i) + (y(i + 1) - y(i - 1)) / 6f,
                            x(i + 1) - (x(i + 2) - x(i)) / 6f, y(i + 1) - (y(i + 2) - y(i)) / 6f,
                            x(i + 1), y(i + 1),
                        )
                    }
                } else {
                    for (i in 1 until n) path.lineTo(x(i), y(i))
                }
                path.close()
            }
            else -> {
                val box = RectF((m.cx - m.hw) * w, (m.cy - m.hh) * h, (m.cx + m.hw) * w, (m.cy + m.hh) * h)
                if (m.kind == Mask.ELLIPSE) path.addOval(box, Path.Direction.CW)
                else {
                    val r = m.corner.coerceIn(0f, 1f) * min(box.width(), box.height()) / 2f
                    path.addRoundRect(box, r, r, Path.Direction.CW)
                }
                if (m.rot != 0f) path.transform(Matrix().apply { setRotate(m.rot, m.cx * w, m.cy * h) })
            }
        }
        return path
    }

    /** [m]'s outline moved out or in by [growPx] pixels. */
    private fun grown(path: Path, growPx: Float, sharp: Boolean): Path {
        if (kotlin.math.abs(growPx) < 0.4f) return path
        val edge = Path()
        val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = kotlin.math.abs(growPx) * 2f
            strokeJoin = if (sharp) Paint.Join.MITER else Paint.Join.ROUND
            strokeMiter = 4f
        }
        stroke.getFillPath(path, edge)
        val out = Path(path)
        val ok = out.op(edge, if (growPx > 0f) Path.Op.UNION else Path.Op.DIFFERENCE)
        return if (ok) out else path
    }

    /** One mask's own coverage, as an ARGB picture whose alpha is the coverage. */
    private fun shape(m: Mask, w: Int, h: Int): Bitmap {
        val long = max(w, h).toFloat()
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val outline = outline(m, w, h)
        if (outline.isEmpty) return bmp
        val sharp = m.kind == Mask.RECT || (m.kind == Mask.PATH && !m.smooth)
        val path = grown(outline, m.grow.coerceIn(-1f, 1f) * GROW_K * long, sharp)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; style = Paint.Style.FILL }
        val blur = m.feather.coerceIn(0f, 1f) * FEATHER_K * long
        if (blur >= 0.5f) paint.maskFilter = BlurMaskFilter(blur, BlurMaskFilter.Blur.NORMAL)
        Canvas(bmp).drawPath(path, paint)
        return bmp
    }

    /**
     * The coverage of all of [masks] together (those switched on), as a picture of [w] × [h]; null when none is on
     * (the whole picture shows). The result is an alpha-only bitmap.
     */
    fun render(masks: List<Mask>, w: Int, h: Int): Bitmap? {
        val live = masks.filter { it.on }
        if (live.isEmpty()) return null
        val acc = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val to = Canvas(acc)
        // Starting from a cut or a keep-only needs something to cut from.
        if (live.first().mode != Mask.ADD) to.drawColor(Color.WHITE)
        for (m in live) {
            var layer = shape(m, w, h)
            if (m.invert) {
                val inv = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                Canvas(inv).apply {
                    drawColor(Color.WHITE)
                    drawBitmap(layer, 0f, 0f, Paint().apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_OUT) })
                }
                layer.recycle()
                layer = inv
            }
            val o = m.opacity.coerceIn(0f, 1f)
            val paint = Paint().apply { alpha = (o * 255f).roundToInt() }
            when (m.mode) {
                Mask.SUBTRACT -> {
                    paint.xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_OUT)
                    to.drawBitmap(layer, 0f, 0f, paint)
                }
                Mask.INTERSECT -> {
                    // Opacity here is how strongly it keeps: the part outside it is cut by that much.
                    val kept = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                    Canvas(kept).apply {
                        drawColor(Color.argb(((1f - o) * 255f).roundToInt(), 255, 255, 255))
                        drawBitmap(layer, 0f, 0f, Paint().apply { alpha = (o * 255f).roundToInt(); xfermode = PorterDuffXfermode(PorterDuff.Mode.ADD) })
                    }
                    to.drawBitmap(kept, 0f, 0f, Paint().apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN) })
                    kept.recycle()
                }
                else -> to.drawBitmap(layer, 0f, 0f, paint)
            }
            layer.recycle()
        }
        val out = acc.extractAlpha()
        acc.recycle()
        return out
    }

    /** The mask as black and white (white: shown), for judging it on its own. */
    fun matte(coverage: Bitmap?, w: Int, h: Int): Bitmap {
        val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(b)
        c.drawColor(if (coverage == null) Color.WHITE else Color.BLACK)
        if (coverage != null) c.drawBitmap(coverage, 0f, 0f, Paint().apply { color = Color.WHITE })
        return b
    }

    /** A dimming picture for the editor: dark wherever the mask hides the picture, clear where it shows. */
    fun dimming(coverage: Bitmap?, w: Int, h: Int, strength: Float = 0.62f): Bitmap {
        val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(b)
        c.drawColor(Color.argb((strength * 255f).roundToInt(), 0, 0, 0))
        if (coverage != null) c.drawBitmap(coverage, 0f, 0f, Paint().apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_OUT) })
        return b
    }
}

/** Masks drawn for the preview, kept for as long as they do not change. */
object MaskCache {
    /** The long side of the pictures the preview uses: sharp enough for the screen, light enough to redraw at once. */
    const val PREVIEW_LONG = 960
    private val lru = object : LinkedHashMap<Int, MaskRun?>(12, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, MaskRun?>?) = size > 10
    }

    /** The coverage picture for [masks] on a picture of shape [aspect]; null when no mask is on. */
    @Synchronized
    fun get(masks: List<Mask>, aspect: Float): MaskRun? {
        if (masks.none { it.on }) return null
        val key = java.util.Objects.hash(masks, (aspect * 1000f).roundToInt())
        if (lru.containsKey(key)) return lru[key]
        val (w, h) = MaskRaster.size(aspect, PREVIEW_LONG)
        val run = runCatching { MaskRaster.render(masks, w, h) }.getOrNull()?.let { MaskRun(it, key) }
        lru[key] = run
        return run
    }
}

/** The GPU side of masks: the shader that applies a coverage picture, and putting one into a texture. */
internal object MaskGl {
    /**
     * Drawn over a picture already on the surface, with blending set to multiply what is there by this alpha: the
     * picture, and its alpha, are cut to the mask. The picture is placed by the same corners as the picture itself, so
     * a coverage picture (top row first) lines up with it.
     */
    const val FRAGMENT = """
precision highp float;
varying vec2 vUv;
uniform sampler2D uMask;
void main() {
    gl_FragColor = vec4(0.0, 0.0, 0.0, texture2D(uMask, vec2(vUv.x, 1.0 - vUv.y)).a);
}
"""

    /** Puts [bmp] (alpha only) into texture [tex] (made when 0) of the current context, and returns it. */
    fun upload(tex: Int, bmp: Bitmap): Int {
        val t = if (tex != 0) tex else IntArray(1).also { GLES20.glGenTextures(1, it, 0) }[0]
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, t)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1)
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bmp, 0)
        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 4)
        return t
    }
}
