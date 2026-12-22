package com.graden.editor

import org.json.JSONArray
import kotlin.math.PI
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/**
 * A picture or text placed in 3D, like an After Effects 3D layer: [depth] is how far behind the canvas it sits (in
 * units of the camera's standing distance: 0 is on the canvas, 1 is twice as far, negative is nearer), [rx] tips its
 * top edge away (degrees), [ry] turns its right edge away. Its own turn on the screen stays [Tf.rot]. A clip with no
 * P3 is flat and the camera does not move it.
 */
data class P3(
    val depth: Float = 0f,
    val rx: Float = 0f,
    val ry: Float = 0f,
    /** Moves it sideways and up/down in the scene, on top of the clip's own position (fractions of the canvas). */
    val x: Float = 0f,
    val y: Float = 0f,
    /** Turns it on the screen (degrees), on top of the clip's own turn. */
    val rz: Float = 0f,
) {
    fun toJson(): JSONArray = JSONArray().put(depth.toDouble()).put(rx.toDouble()).put(ry.toDouble()).put(x.toDouble()).put(y.toDouble()).put(rz.toDouble())

    companion object {
        fun fromJson(a: JSONArray?): P3? = if (a == null || a.length() < 3) null else P3(
            a.optDouble(0, 0.0).toFloat(), a.optDouble(1, 0.0).toFloat(), a.optDouble(2, 0.0).toFloat(),
            a.optDouble(3, 0.0).toFloat(), a.optDouble(4, 0.0).toFloat(), a.optDouble(5, 0.0).toFloat(),
        )
    }
}

/**
 * The camera at one moment of the timeline ([us]): [x] and [y] move it sideways (fractions of the canvas), [z] moves
 * it forward into the scene (in the same units as [P3.depth]: a layer at depth 1 is passed when z reaches 1), [yaw]
 * turns it right, [pitch] tips it down, [roll] turns it clockwise (degrees), [zoom] is the lens (1 = normal).
 */
data class CamKey(
    val us: Long,
    val x: Float = 0f,
    val y: Float = 0f,
    val z: Float = 0f,
    val yaw: Float = 0f,
    val pitch: Float = 0f,
    val roll: Float = 0f,
    val zoom: Float = 1f,
    val ease: Int = Ease.SMOOTH,
) {
    fun toJson(): JSONArray = JSONArray().put(us).put(x.toDouble()).put(y.toDouble()).put(z.toDouble()).put(yaw.toDouble())
        .put(pitch.toDouble()).put(roll.toDouble()).put(zoom.toDouble()).put(ease)

    companion object {
        fun fromJson(a: JSONArray): CamKey = CamKey(
            a.optLong(0, 0L), a.optDouble(1, 0.0).toFloat(), a.optDouble(2, 0.0).toFloat(), a.optDouble(3, 0.0).toFloat(),
            a.optDouble(4, 0.0).toFloat(), a.optDouble(5, 0.0).toFloat(), a.optDouble(6, 0.0).toFloat(), a.optDouble(7, 1.0).toFloat(),
            a.optInt(8, Ease.SMOOTH),
        )
    }
}

/** The project's one camera: keyframes over the timeline; none means the camera stands still, square on the canvas. */
data class Camera3(val keys: List<CamKey> = emptyList()) {
    val isEmpty: Boolean get() = keys.isEmpty()

    /** The camera at timeline time [us]: held before the first key and after the last, eased between. */
    fun at(us: Long): CamKey {
        if (keys.isEmpty()) return CamKey(us)
        val first = keys.first()
        if (us <= first.us) return first.copy(us = us)
        val last = keys.last()
        if (us >= last.us) return last.copy(us = us)
        var i = 0
        while (i < keys.size - 2 && keys[i + 1].us <= us) i++
        val a = keys[i]
        val b = keys[i + 1]
        val span = (b.us - a.us).coerceAtLeast(1L)
        val e = Ease.apply(a.ease, (us - a.us).toFloat() / span)
        fun mix(p: Float, q: Float) = p + (q - p) * e
        return CamKey(us, mix(a.x, b.x), mix(a.y, b.y), mix(a.z, b.z), mix(a.yaw, b.yaw), mix(a.pitch, b.pitch), mix(a.roll, b.roll), mix(a.zoom, b.zoom), a.ease)
    }

    /** [k] in place of the key within a few frames of it, or added in its order. */
    fun withKey(k: CamKey): Camera3 {
        val rest = keys.filter { kotlin.math.abs(it.us - k.us) > NEAR_US }
        return Camera3((rest + k).sortedBy { it.us })
    }

    /** Takes out the key at (within a few frames of) [us]. */
    fun without(us: Long): Camera3 = Camera3(keys.filter { kotlin.math.abs(it.us - us) > NEAR_US })

    fun hasKeyAt(us: Long): Boolean = keys.any { kotlin.math.abs(it.us - us) <= NEAR_US }

    fun toJson(): JSONArray = JSONArray().apply { keys.forEach { put(it.toJson()) } }

    companion object {
        const val NEAR_US = 40_000L

        fun fromJson(a: JSONArray?): Camera3 {
            if (a == null) return Camera3()
            val list = ArrayList<CamKey>()
            for (i in 0 until a.length()) a.optJSONArray(i)?.let { list += CamKey.fromJson(it) }
            return Camera3(list.sortedBy { it.us })
        }

        val PRESETS = listOf("Push in", "Pull out", "Orbit", "Fly through", "Drift", "Tilt down")

        /** Two keys over [fromUs]..[toUs] making the named move. */
        fun preset(name: String, fromUs: Long, toUs: Long): Camera3 {
            val to = if (toUs <= fromUs) fromUs + 3_000_000L else toUs
            val a = CamKey(fromUs)
            val b = CamKey(to)
            val keys = when (name) {
                "Push in" -> listOf(a, b.copy(z = 0.8f))
                "Pull out" -> listOf(a.copy(z = 0.8f), b)
                "Orbit" -> listOf(a.copy(x = -0.15f, yaw = -16f), b.copy(x = 0.15f, yaw = 16f))
                "Fly through" -> listOf(a.copy(z = -0.2f), b.copy(z = 1.8f))
                "Drift" -> listOf(a.copy(x = -0.06f, y = 0.03f, roll = -2f), b.copy(x = 0.06f, y = -0.03f, roll = 2f, z = 0.15f))
                else -> listOf(a.copy(pitch = -12f), b.copy(pitch = 12f))
            }
            return Camera3(keys)
        }
    }
}

/**
 * The maths of the 3D scene, in canvas pixels. The world has x right, y down, z away from the viewer; the camera
 * stands [FOCAL_PER_HEIGHT] canvas heights in front of the canvas plane, so a flat layer at depth 0 is drawn exactly
 * as it would be without any 3D, and everything else follows from a pinhole camera.
 */
object Scene3D {
    const val FOCAL_PER_HEIGHT = 1.5f

    /** Nearest a point may be to the camera (as a fraction of the standing distance) before it is not drawn. */
    private const val NEAR = 0.05

    /** A layer fades out as the camera comes up to it: whole at this distance (in standing distances)... */
    private const val FADE_START = 0.6

    /** ...and gone at this one. */
    private const val FADE_END = 0.25

    /** Preview only: Android's own sense of rotationX / rotationY against this scene's (flip one here if a tilt looks reversed). */
    const val ANDROID_RX = 1f
    const val ANDROID_RY = 1f

    private fun rad(deg: Float) = deg.toDouble() * PI / 180.0

    private fun mul(a: DoubleArray, b: DoubleArray): DoubleArray {
        val r = DoubleArray(9)
        for (i in 0..2) for (j in 0..2) r[i * 3 + j] = a[i * 3] * b[j] + a[i * 3 + 1] * b[3 + j] + a[i * 3 + 2] * b[6 + j]
        return r
    }

    private fun rotZ(a: Double) = doubleArrayOf(cos(a), -sin(a), 0.0, sin(a), cos(a), 0.0, 0.0, 0.0, 1.0)

    /** A layer's turn: Z (clockwise on the screen), then Y (right edge away), then X (top edge away); row-major. */
    fun layerRot(rxDeg: Float, ryDeg: Float, rzDeg: Float): DoubleArray {
        val a = rad(rxDeg); val b = rad(ryDeg); val g = rad(rzDeg)
        val rx = doubleArrayOf(1.0, 0.0, 0.0, 0.0, cos(a), sin(a), 0.0, -sin(a), cos(a))
        val ry = doubleArrayOf(cos(b), 0.0, -sin(b), 0.0, 1.0, 0.0, sin(b), 0.0, cos(b))
        return mul(rotZ(g), mul(ry, rx))
    }

    /** The camera's turn, camera axes to world axes: yaw (right), pitch (down), then roll (clockwise). */
    fun camRot(yawDeg: Float, pitchDeg: Float, rollDeg: Float): DoubleArray {
        val y = rad(yawDeg); val p = rad(pitchDeg)
        val yw = doubleArrayOf(cos(y), 0.0, sin(y), 0.0, 1.0, 0.0, -sin(y), 0.0, cos(y))
        val pt = doubleArrayOf(1.0, 0.0, 0.0, 0.0, cos(p), sin(p), 0.0, -sin(p), cos(p))
        return mul(yw, mul(pt, rotZ(rad(rollDeg))))
    }

    /**
     * The point ([u], [v]) of a layer (pixels from its middle, on its own plane) in the world, written to [out] at [i]:
     * the layer's middle is [tx], [ty] from the canvas centre and [depth] behind it, turned by [rx], [ry], [rz] degrees.
     * [ch] is the canvas height the units are in.
     */
    fun worldPoint(ch: Float, tx: Float, ty: Float, depth: Float, rx: Float, ry: Float, rz: Float, u: Float, v: Float, out: FloatArray, i: Int) {
        val r = layerRot(rx, ry, rz)
        out[i] = (tx + r[0] * u + r[1] * v).toFloat()
        out[i + 1] = (ty + r[3] * u + r[4] * v).toFloat()
        out[i + 2] = (depth.toDouble() * FOCAL_PER_HEIGHT * ch + r[6] * u + r[7] * v).toFloat()
    }

    /** Where a layer's middle lands, how much it is scaled there, and its turn as the camera sees it (degrees). */
    class Pose(val sx: Float, val sy: Float, val k: Float, val zc: Float, val rx: Float, val ry: Float, val rz: Float, val fade: Float = 1f)

    /**
     * One layer in one camera. The layer's middle is [tx], [ty] pixels from the canvas centre, [depth] behind it, turned by
     * [rx], [ry], [rz] degrees; points on it are given in pixels from that middle, on the layer's own plane.
     */
    class Frame3(val cw: Float, val ch: Float, cam: CamKey, tx: Float, ty: Float, depth: Float, rx: Float, ry: Float, rz: Float) {
        private val f0 = FOCAL_PER_HEIGHT.toDouble() * ch
        private val lr = layerRot(rx, ry, rz)
        private val cr = camRot(cam.yaw, cam.pitch, cam.roll)
        private val cx = cam.x.toDouble() * cw
        private val cy = cam.y.toDouble() * ch
        private val cz = (-1.0 + cam.z) * f0
        private val f = f0 * cam.zoom.coerceIn(0.1f, 10f)
        private val px = tx.toDouble()
        private val py = ty.toDouble()
        private val pz = depth.toDouble() * f0

        /** The point ([u], [v]) of the layer on the canvas, written to [out] at [i]; false when it is behind the camera. */
        fun point(u: Float, v: Float, out: FloatArray, i: Int): Boolean {
            val wx = px + lr[0] * u + lr[1] * v
            val wy = py + lr[3] * u + lr[4] * v
            val wz = pz + lr[6] * u + lr[7] * v
            val dx = wx - cx; val dy = wy - cy; val dz = wz - cz
            val qx = cr[0] * dx + cr[3] * dy + cr[6] * dz
            val qy = cr[1] * dx + cr[4] * dy + cr[7] * dz
            val qz = cr[2] * dx + cr[5] * dy + cr[8] * dz
            if (qz <= NEAR * f0) return false
            out[i] = (cw / 2.0 + f * qx / qz).toFloat()
            out[i + 1] = (ch / 2.0 + f * qy / qz).toFloat()
            return true
        }

        /** How much of the layer shows (1 whole, 0 gone): it fades smoothly as the camera nears its middle. */
        fun fade(): Float {
            val dx = px - cx; val dy = py - cy; val dz = pz - cz
            val qz = cr[2] * dx + cr[5] * dy + cr[8] * dz
            val t = ((qz - FADE_END * f0) / ((FADE_START - FADE_END) * f0)).coerceIn(0.0, 1.0)
            return (t * t * (3.0 - 2.0 * t)).toFloat()
        }

        /** The layer's middle as the preview's flat layer can show it; null when behind the camera. */
        fun pose(): Pose? {
            val o = FloatArray(2)
            if (!point(0f, 0f, o, 0)) return null
            val dx = px - cx; val dy = py - cy; val dz = pz - cz
            val qz = cr[2] * dx + cr[5] * dy + cr[8] * dz
            // The layer's turn seen from the camera: camera-to-world transposed, then the layer's.
            val m = DoubleArray(9)
            for (i in 0..2) for (j in 0..2) m[i * 3 + j] = cr[i] * lr[j] + cr[3 + i] * lr[3 + j] + cr[6 + i] * lr[6 + j]
            val b = asin(m[6].coerceIn(-1.0, 1.0))
            val a = atan2(-m[7], m[8])
            val g = atan2(m[3], m[0])
            val d = 180.0 / PI
            return Pose(o[0], o[1], (f / qz).toFloat(), qz.toFloat(), (a * d).toFloat(), (b * d).toFloat(), (g * d).toFloat(), fade())
        }
    }

    /**
     * The 3×3 (column-major, for GL) that carries the four points [src] (x, y pairs) onto the four points [dst], with
     * perspective; null when the four points make no quadrilateral.
     */
    fun homography(src: FloatArray, dst: FloatArray): FloatArray? {
        val a = Array(8) { DoubleArray(9) }
        for (i in 0..3) {
            val x = src[i * 2].toDouble(); val y = src[i * 2 + 1].toDouble()
            val u = dst[i * 2].toDouble(); val v = dst[i * 2 + 1].toDouble()
            a[i * 2] = doubleArrayOf(x, y, 1.0, 0.0, 0.0, 0.0, -x * u, -y * u, u)
            a[i * 2 + 1] = doubleArrayOf(0.0, 0.0, 0.0, x, y, 1.0, -x * v, -y * v, v)
        }
        for (c in 0 until 8) {
            var p = c
            for (r in c + 1 until 8) if (kotlin.math.abs(a[r][c]) > kotlin.math.abs(a[p][c])) p = r
            if (kotlin.math.abs(a[p][c]) < 1e-12) return null
            val t = a[c]; a[c] = a[p]; a[p] = t
            for (r in 0 until 8) {
                if (r == c) continue
                val k = a[r][c] / a[c][c]
                if (k != 0.0) for (j in c..8) a[r][j] -= k * a[c][j]
            }
        }
        val h = DoubleArray(8) { a[it][8] / a[it][it] }
        // Row-major h0 h1 h2 / h3 h4 h5 / h6 h7 1, handed over column by column.
        return floatArrayOf(
            h[0].toFloat(), h[3].toFloat(), h[6].toFloat(),
            h[1].toFloat(), h[4].toFloat(), h[7].toFloat(),
            h[2].toFloat(), h[5].toFloat(), 1f,
        )
    }
}
